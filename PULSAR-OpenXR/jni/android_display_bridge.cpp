#include <memory>

#include "android_display_bridge.h"

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)

#include <android/native_window_jni.h>
#include <sys/system_properties.h>

#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <mutex>

#include "pulsar_log.h"
#include "plsr_tracker.h"

namespace pulsar_xr {
namespace {
struct LiveTracker final : ITrackingProvider {
    mutable std::mutex mu;
    PlsrTracker tracker;
    TrackingSample sample(int64_t displayNs) const override {
        std::lock_guard<std::mutex> lock(mu);
        const auto now = std::chrono::steady_clock::now().time_since_epoch();
        return tracker.sampleDisplay(displayNs, std::chrono::duration_cast<std::chrono::nanoseconds>(now).count());
    }
    bool tryHomeRecenter(int64_t nowNs, int64_t focusedSinceNs, XrPosef& previous) override {
        std::lock_guard<std::mutex> lock(mu);
        return tracker.tryHomeRecenter(nowNs, focusedSinceNs, previous);
    }
} live;
void receivePose(JNIEnv* env,jclass,jbyteArray bytes,jlong time){
    std::lock_guard<std::mutex> lock(live.mu);
    if(!bytes){
        live.tracker=PlsrTracker{};
        live.tracker.setExpiryNs(1200000000LL);
        return;
    }
    uint8_t packet[kPlsrPacketSize];
    env->GetByteArrayRegion(bytes,0,sizeof packet,reinterpret_cast<jbyte*>(packet));
    if(!env->ExceptionCheck())live.tracker.feedBytes(packet,sizeof packet,time);
}
}
ITrackingProvider* AndroidTrackingProvider(){return &live;}
namespace {

constexpr const char* kRuntimePackage = PULSAR_RUNTIME_PACKAGE;
jstring runtimePackage(JNIEnv* env, jclass) { return env->NewStringUTF(kRuntimePackage); }
constexpr const char* kHostClassName = "dev.pulsar.openxr.Cv10DisplayHost";
// Context.CONTEXT_INCLUDE_CODE (0x01) | Context.CONTEXT_IGNORE_SECURITY (0x02)
constexpr jint kCreatePkgCtxFlags = 0x01 | 0x02;

bool readPropBool(const char* key, bool defaultVal) {
    char buf[PROP_VALUE_MAX] = {};
    if (__system_property_get(key, buf) <= 0) {
        return defaultVal;
    }
    if (buf[0] == '0' || std::strcmp(buf, "false") == 0 || std::strcmp(buf, "FALSE") == 0) {
        return false;
    }
    if (buf[0] == '1' || std::strcmp(buf, "true") == 0 || std::strcmp(buf, "TRUE") == 0) {
        return true;
    }
    return defaultVal;
}

std::string jstringToUtf8(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* chars = env->GetStringUTFChars(js, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(js, chars);
    return out;
}

void logAndClearException(JNIEnv* env, const char* context) {
    if (!env->ExceptionCheck()) return;
    jthrowable ex = env->ExceptionOccurred();
    env->ExceptionClear();
    if (!ex) {
        PX_LOGE("[DISPLAY] JNI exception in %s", context);
        return;
    }
    jclass cls = env->GetObjectClass(ex);
    jmethodID midToStr = cls ? env->GetMethodID(cls, "toString", "()Ljava/lang/String;") : nullptr;
    if (midToStr) {
        auto jmsg = reinterpret_cast<jstring>(env->CallObjectMethod(ex, midToStr));
        if (!env->ExceptionCheck() && jmsg) {
            PX_LOGE("[DISPLAY] JNI exception in %s: %s", context, jstringToUtf8(env, jmsg).c_str());
            env->DeleteLocalRef(jmsg);
        } else {
            env->ExceptionClear();
            PX_LOGE("[DISPLAY] JNI exception in %s (toString failed)", context);
        }
    } else {
        PX_LOGE("[DISPLAY] JNI exception in %s", context);
    }
    if (cls) env->DeleteLocalRef(cls);
    env->DeleteLocalRef(ex);
}

class ScopedJniEnv {
public:
    explicit ScopedJniEnv(JavaVM* vm) : vm_(vm) {
        if (!vm_) return;
        jint rc = vm_->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if (vm_->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
                attached_ = true;
            } else {
                env_ = nullptr;
            }
        } else if (rc != JNI_OK) {
            env_ = nullptr;
        }
    }
    ~ScopedJniEnv() {
        if (attached_ && vm_) {
            vm_->DetachCurrentThread();
        }
    }
    JNIEnv* get() const { return env_; }

private:
    JavaVM* vm_ = nullptr;
    JNIEnv* env_ = nullptr;
    bool attached_ = false;
};

class AndroidDisplayBridge final : public IDisplayBridge {
public:
    AndroidDisplayBridge(JavaVM* vm, jobject activity) : vm_(vm) {
        ScopedJniEnv env(vm_);
        if (env.get() && activity) {
            activityRef_ = env.get()->NewGlobalRef(activity);
        }
    }

    ~AndroidDisplayBridge() override {
        detach();
        ScopedJniEnv env(vm_);
        if (env.get()) {
            if (hostObj_) {
                env.get()->DeleteGlobalRef(hostObj_);
                hostObj_ = nullptr;
            }
            if (hostClass_) {
                env.get()->DeleteGlobalRef(hostClass_);
                hostClass_ = nullptr;
            }
            if (activityRef_) {
                env.get()->DeleteGlobalRef(activityRef_);
                activityRef_ = nullptr;
            }
        }
    }

    bool ensureHostClassLocked(JNIEnv* env) {
        if (hostClass_) return true;
        if (!activityRef_) {
            PX_LOGE("[DISPLAY] Missing client Activity reference");
            return false;
        }

        // Standard single loading path: createPackageContext(kRuntimePackage, CONTEXT_INCLUDE_CODE | CONTEXT_IGNORE_SECURITY).
        // No unverified DexClassLoader fallback is used; failures report directly.
        jclass activityCls = env->GetObjectClass(activityRef_);
        jmethodID midCreatePkgCtx = env->GetMethodID(
            activityCls, "createPackageContext", "(Ljava/lang/String;I)Landroid/content/Context;");
        jstring jPkg = env->NewStringUTF(kRuntimePackage);
        jobject runtimeCtx = nullptr;
        if (midCreatePkgCtx && jPkg) {
            runtimeCtx = env->CallObjectMethod(activityRef_, midCreatePkgCtx, jPkg, kCreatePkgCtxFlags);
            if (env->ExceptionCheck()) {
                logAndClearException(env, "createPackageContext");
                runtimeCtx = nullptr;
            }
        }

        jclass loadedCls = nullptr;
        if (runtimeCtx) {
            jclass ctxCls = env->GetObjectClass(runtimeCtx);
            jmethodID midGetLoader = env->GetMethodID(ctxCls, "getClassLoader", "()Ljava/lang/ClassLoader;");
            jobject loader = midGetLoader ? env->CallObjectMethod(runtimeCtx, midGetLoader) : nullptr;
            if (env->ExceptionCheck()) {
                logAndClearException(env, "runtimeCtx.getClassLoader");
                loader = nullptr;
            }
            if (loader) {
                jclass loaderCls = env->GetObjectClass(loader);
                jmethodID midLoadClass = env->GetMethodID(
                    loaderCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
                jstring jClsName = env->NewStringUTF(kHostClassName);
                if (midLoadClass && jClsName) {
                    loadedCls = reinterpret_cast<jclass>(env->CallObjectMethod(loader, midLoadClass, jClsName));
                    if (env->ExceptionCheck()) {
                        logAndClearException(env, "classLoader.loadClass");
                        loadedCls = nullptr;
                    } else if (loadedCls) {
                        PX_LOGI("[DISPLAY] Loaded %s via createPackageContext", kHostClassName);
                    }
                }
                if (jClsName) env->DeleteLocalRef(jClsName);
                if (loaderCls) env->DeleteLocalRef(loaderCls);
                env->DeleteLocalRef(loader);
            }
            if (ctxCls) env->DeleteLocalRef(ctxCls);
            env->DeleteLocalRef(runtimeCtx);
        }

        if (jPkg) env->DeleteLocalRef(jPkg);
        if (activityCls) env->DeleteLocalRef(activityCls);

        if (!loadedCls) {
            PX_LOGE("[DISPLAY] FAILED to load %s from %s via createPackageContext",
                    kHostClassName, kRuntimePackage);
            return false;
        }

        hostClass_ = reinterpret_cast<jclass>(env->NewGlobalRef(loadedCls));
        env->DeleteLocalRef(loadedCls);

        JNINativeMethod methods[] = {
            {const_cast<char*>("receivePose"), const_cast<char*>("([BJ)V"), reinterpret_cast<void*>(receivePose)},
            {const_cast<char*>("runtimePackage"), const_cast<char*>("()Ljava/lang/String;"), reinterpret_cast<void*>(runtimePackage)}
        };
        if(env->RegisterNatives(hostClass_,methods,2)!=JNI_OK){
            logAndClearException(env,"RegisterNatives Cv10DisplayHost");
            return false;
        }
        midCtor_ = env->GetMethodID(hostClass_, "<init>", "(Landroid/app/Activity;)V");
        midProbe_ = env->GetStaticMethodID(hostClass_, "probeClientEnvironment", "(Landroid/app/Activity;)Ljava/lang/String;");
        midAttach_ = env->GetMethodID(hostClass_, "attach", "()V");
        midDetach_ = env->GetMethodID(hostClass_, "detach", "()V");
        midGetSurface_ = env->GetMethodID(hostClass_, "getCurrentSurface", "()Landroid/view/Surface;");
        midGetStateSnap_ = env->GetMethodID(hostClass_, "getDisplayStateSnapshot", "()[I");
        midGetSummary_ = env->GetMethodID(hostClass_, "getDisplaySummary", "()Ljava/lang/String;");
        midGetFatalError_ = env->GetMethodID(hostClass_, "getFatalError", "()Ljava/lang/String;");
        midIsResumed_ = env->GetMethodID(hostClass_, "isActivityResumed", "()Z");
        midIsStopping_ = env->GetMethodID(hostClass_, "isActivityStopping", "()Z");
        midIsDestroyed_ = env->GetMethodID(hostClass_, "isActivityDestroyed", "()Z");

        if (!midCtor_ || !midAttach_ || !midDetach_ || !midGetSurface_ || !midGetStateSnap_) {
            logAndClearException(env, "GetMethodID(Cv10DisplayHost)");
            PX_LOGE("[DISPLAY] Required method lookup failed on %s", kHostClassName);
            return false;
        }
        return true;
    }

    std::string probeClientEnvironment() override {
        std::lock_guard<std::mutex> lk(mu_);
        ScopedJniEnv scoped(vm_);
        JNIEnv* env = scoped.get();
        if (!env || !ensureHostClassLocked(env) || !midProbe_) {
            return "PROBE_UNAVAILABLE(no_host_class)";
        }
        auto jres = reinterpret_cast<jstring>(env->CallStaticObjectMethod(hostClass_, midProbe_, activityRef_));
        if (env->ExceptionCheck()) {
            logAndClearException(env, "probeClientEnvironment");
            return "PROBE_EXCEPTION";
        }
        std::string out = jstringToUtf8(env, jres);
        if (jres) env->DeleteLocalRef(jres);
        return out;
    }

    void cleanupHostObjLocked(JNIEnv* env) {
        attached_ = false;
        if (hostObj_ && env) {
            if (midDetach_) {
                env->CallVoidMethod(hostObj_, midDetach_);
                if (env->ExceptionCheck()) {
                    logAndClearException(env, "Cv10DisplayHost.detach(cleanup)");
                }
            }
            env->DeleteGlobalRef(hostObj_);
            hostObj_ = nullptr;
        }
    }

    bool startTracking() override {
        std::lock_guard<std::mutex> lk(mu_);
        ScopedJniEnv scoped(vm_);
        JNIEnv* env=scoped.get();
        if(!env||!hostObj_)return false;
        jmethodID ready=env->GetMethodID(hostClass_,"startTracking","()Z");
        bool ok=ready && env->CallBooleanMethod(hostObj_,ready);
        if(env->ExceptionCheck()){
            logAndClearException(env,"startTracking");
            return false;
        }
        return ok;
    }
    bool attach() override {
        std::lock_guard<std::mutex> lk(mu_);
        ScopedJniEnv scoped(vm_);
        JNIEnv* env = scoped.get();
        if (!env || !ensureHostClassLocked(env)) {
            return false;
        }
        if (!hostObj_) {
            jobject localObj = env->NewObject(hostClass_, midCtor_, activityRef_);
            if (env->ExceptionCheck() || !localObj) {
                logAndClearException(env, "Cv10DisplayHost.<init>");
                return false;
            }
            hostObj_ = env->NewGlobalRef(localObj);
            env->DeleteLocalRef(localObj);
        }
        env->CallVoidMethod(hostObj_, midAttach_);
        if (env->ExceptionCheck()) {
            logAndClearException(env, "Cv10DisplayHost.attach");
            cleanupHostObjLocked(env);
            return false;
        }
        if (midGetFatalError_) {
            auto jerr = reinterpret_cast<jstring>(env->CallObjectMethod(hostObj_, midGetFatalError_));
            if (!env->ExceptionCheck() && jerr) {
                std::string err = jstringToUtf8(env, jerr);
                env->DeleteLocalRef(jerr);
                if (!err.empty()) {
                    PX_LOGE("[DISPLAY] attach() reported fatal error: %s", err.c_str());
                    cleanupHostObjLocked(env);
                    return false;
                }
            } else if (env->ExceptionCheck()) {
                logAndClearException(env, "getFatalError");
                cleanupHostObjLocked(env);
                return false;
            }
        }
        attached_ = true;
        PX_LOGI("[DISPLAY] AndroidDisplayBridge attached");
        return true;
    }

    void detach() override {
        std::lock_guard<std::mutex> lk(mu_);
        if (!hostObj_) {
            attached_ = false;
            return;
        }
        ScopedJniEnv scoped(vm_);
        JNIEnv* env = scoped.get();
        if (env) {
            cleanupHostObjLocked(env);
            PX_LOGI("[DISPLAY] AndroidDisplayBridge detached");
        } else {
            attached_ = false;
        }
    }

    DisplayState pollState(int knownGeneration) override {
        DisplayState st;
        std::lock_guard<std::mutex> lk(mu_);
        if (!attached_ || !hostObj_) {
            st.summary = "DETACHED";
            return st;
        }
        ScopedJniEnv scoped(vm_);
        JNIEnv* env = scoped.get();
        if (!env) return st;

        // Single atomic snapshot read: [hasSurface, generation, surfW, surfH, modeId, modeW, modeH, rawHzBits].
        // NEVER split-query individual getters on snapshot failure.
        auto jarr = reinterpret_cast<jintArray>(env->CallObjectMethod(hostObj_, midGetStateSnap_));
        const bool snapException = env->ExceptionCheck();
        if (snapException) {
            logAndClearException(env, "getDisplayStateSnapshot");
        }
        const jsize snapLen = (!snapException && jarr) ? env->GetArrayLength(jarr) : 0;
        if (snapException || !jarr || snapLen < 8) {
            if (jarr) env->DeleteLocalRef(jarr);
            PX_LOGE("[DISPLAY] getDisplayStateSnapshot FAILED (no split fallback)");
            st.modeSnapshotFailed = true;
            st.modeSnapshotError = snapException ? "getDisplayStateSnapshot threw exception"
                                                 : "getDisplayStateSnapshot returned null or short array";
            st.generation = knownGeneration;
            st.hasSurface = false;
            st.width = 0;
            st.height = 0;
            st.modeId = -1;
            st.modeWidth = 0;
            st.modeHeight = 0;
            st.refreshHz = 0.0f;
        } else {
            jint vals[8] = {0, 0, 0, 0, -1, 0, 0, 0};
            env->GetIntArrayRegion(jarr, 0, 8, vals);
            const bool copyErr = env->ExceptionCheck();
            env->DeleteLocalRef(jarr);
            if (copyErr) {
                logAndClearException(env, "GetIntArrayRegion(getDisplayStateSnapshot)");
                PX_LOGE("[DISPLAY] getDisplayStateSnapshot copy FAILED (no split fallback)");
                st.modeSnapshotFailed = true;
                st.modeSnapshotError = "GetIntArrayRegion failed";
                st.generation = knownGeneration;
                st.hasSurface = false;
                st.width = 0;
                st.height = 0;
                st.modeId = -1;
                st.modeWidth = 0;
                st.modeHeight = 0;
                st.refreshHz = 0.0f;
            } else {
                st.hasSurface = (vals[0] != 0);
                st.generation = vals[1];
                st.width = st.hasSurface ? vals[2] : 0;
                st.height = st.hasSurface ? vals[3] : 0;
                st.modeId = st.hasSurface ? vals[4] : -1;
                st.modeWidth = st.hasSurface ? vals[5] : 0;
                st.modeHeight = st.hasSurface ? vals[6] : 0;
                float decodedHz = 0.0f;
                std::memcpy(&decodedHz, &vals[7], sizeof(float));
                st.refreshHz = (st.hasSurface && std::isfinite(decodedHz) && decodedHz > 0.0f) ? decodedHz : 0.0f;
            }
        }
        st.activityResumed = midIsResumed_ ? (env->CallBooleanMethod(hostObj_, midIsResumed_) == JNI_TRUE) : false;
        st.activityStopping = midIsStopping_ ? (env->CallBooleanMethod(hostObj_, midIsStopping_) == JNI_TRUE) : false;
        st.activityDestroyed = midIsDestroyed_ ? (env->CallBooleanMethod(hostObj_, midIsDestroyed_) == JNI_TRUE) : false;

        if (midGetFatalError_) {
            auto jerr = reinterpret_cast<jstring>(env->CallObjectMethod(hostObj_, midGetFatalError_));
            if (!env->ExceptionCheck() && jerr) {
                st.fatalError = jstringToUtf8(env, jerr);
                env->DeleteLocalRef(jerr);
            } else {
                logAndClearException(env, "getFatalError");
            }
        }

        if (!st.modeSnapshotFailed && st.generation != knownGeneration) {
            if (midGetSummary_) {
                auto js = reinterpret_cast<jstring>(env->CallObjectMethod(hostObj_, midGetSummary_));
                if (!env->ExceptionCheck() && js) {
                    st.summary = jstringToUtf8(env, js);
                    env->DeleteLocalRef(js);
                } else {
                    logAndClearException(env, "getDisplaySummary");
                }
            }
            if (st.hasSurface) {
                jobject jSurf = env->CallObjectMethod(hostObj_, midGetSurface_);
                if (env->ExceptionCheck()) {
                    logAndClearException(env, "getCurrentSurface");
                    jSurf = nullptr;
                }
                if (jSurf) {
                    st.window = ANativeWindow_fromSurface(env, jSurf);
                    env->DeleteLocalRef(jSurf);
                }
            }
        }
        return st;
    }

    void releaseWindow(ANativeWindow* win) override {
        if (win) {
            ANativeWindow_release(win);
        }
    }

    DebugOverrides readDebugOverrides() const override {
        DebugOverrides o;
        o.diagPattern = readPropBool("debug.pulsar.openxr.pattern", false);
        o.enableDistort = readPropBool("debug.pulsar.openxr.distort", true);
        o.cv10Rotate = readPropBool("debug.pulsar.openxr.rotate", true);
        return o;
    }

private:
    JavaVM* vm_ = nullptr;
    std::mutex mu_;
    jobject activityRef_ = nullptr;
    jclass hostClass_ = nullptr;
    jobject hostObj_ = nullptr;
    bool attached_ = false;

    jmethodID midCtor_ = nullptr;
    jmethodID midProbe_ = nullptr;
    jmethodID midAttach_ = nullptr;
    jmethodID midDetach_ = nullptr;
    jmethodID midGetSurface_ = nullptr;
    jmethodID midGetStateSnap_ = nullptr;
    jmethodID midGetSummary_ = nullptr;
    jmethodID midGetFatalError_ = nullptr;
    jmethodID midIsResumed_ = nullptr;
    jmethodID midIsStopping_ = nullptr;
    jmethodID midIsDestroyed_ = nullptr;
};

}  // namespace

std::unique_ptr<IDisplayBridge> CreateAndroidDisplayBridge(JavaVM* vm, jobject activity) {
    return std::make_unique<AndroidDisplayBridge>(vm, activity);
}

}  // namespace pulsar_xr

#endif  // defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
