#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <atomic>
#include <string>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PulsarMpvJni", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "PulsarMpvJni", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PulsarMpvJni", __VA_ARGS__)

// Minimal standard libmpv client.h v2 C ABI declarations (loaded dynamically via dlopen/dlsym)
typedef struct mpv_handle mpv_handle;

enum mpv_format {
    MPV_FORMAT_NONE        = 0,
    MPV_FORMAT_STRING      = 1,
    MPV_FORMAT_OSD_STRING  = 2,
    MPV_FORMAT_FLAG        = 3,
    MPV_FORMAT_INT64       = 4,
    MPV_FORMAT_DOUBLE      = 5,
    MPV_FORMAT_NODE        = 6,
};

enum mpv_event_id {
    MPV_EVENT_NONE               = 0,
    MPV_EVENT_SHUTDOWN           = 1,
    MPV_EVENT_LOG_MESSAGE        = 2,
    MPV_EVENT_START_FILE         = 6,
    MPV_EVENT_END_FILE           = 7,
    MPV_EVENT_FILE_LOADED        = 8,
    MPV_EVENT_VIDEO_RECONFIG     = 17,
    MPV_EVENT_AUDIO_RECONFIG     = 18,
    MPV_EVENT_SEEK               = 20,
    MPV_EVENT_PLAYBACK_RESTART   = 21,
    MPV_EVENT_PROPERTY_CHANGE    = 22,
};

struct mpv_event_end_file {
    int reason; // 0=EOF, 2=STOP, 3=QUIT, 4=ERROR, 5=REDIRECT
    int error;
};

struct mpv_event_log_message {
    const char* prefix;
    const char* level;
    const char* text;
    int log_level;
};

struct mpv_event {
    int event_id;
    int error;
    uint64_t reply_userdata;
    void* data;
};

// Dynamic function pointers resolved from libmpv.so & libavcodec.so
struct MpvApi {
    void* avcodecHandle = nullptr;
    void* mpvHandle = nullptr;
    bool loaded = false;

    int (*av_jni_set_java_vm)(void* vm, void* log_ctx) = nullptr;

    unsigned long (*mpv_client_api_version)(void) = nullptr;
    mpv_handle* (*mpv_create)(void) = nullptr;
    int (*mpv_initialize)(mpv_handle*) = nullptr;
    void (*mpv_terminate_destroy)(mpv_handle*) = nullptr;
    void (*mpv_destroy)(mpv_handle*) = nullptr;
    int (*mpv_set_option)(mpv_handle*, const char*, int, void*) = nullptr;
    int (*mpv_set_option_string)(mpv_handle*, const char*, const char*) = nullptr;
    int (*mpv_command)(mpv_handle*, const char**) = nullptr;
    int (*mpv_command_string)(mpv_handle*, const char*) = nullptr;
    int (*mpv_set_property)(mpv_handle*, const char*, int, void*) = nullptr;
    int (*mpv_set_property_string)(mpv_handle*, const char*, const char*) = nullptr;
    int (*mpv_get_property)(mpv_handle*, const char*, int, void*) = nullptr;
    char* (*mpv_get_property_string)(mpv_handle*, const char*) = nullptr;
    void (*mpv_free)(void*) = nullptr;
    mpv_event* (*mpv_wait_event)(mpv_handle*, double) = nullptr;
    void (*mpv_wakeup)(mpv_handle*) = nullptr;
    int (*mpv_request_log_messages)(mpv_handle*, const char*) = nullptr;
    const char* (*mpv_error_string)(int) = nullptr;
};

static JavaVM* gVm = nullptr;
static MpvApi gApi;
static pthread_mutex_t gInitMu = PTHREAD_MUTEX_INITIALIZER;

struct MpvInstance {
    mpv_handle* mpv = nullptr;
    jobject callbackObj = nullptr;
    jmethodID onEventMid = nullptr;
    jobject surfaceRef = nullptr;
    pthread_t eventThread{};
    std::atomic<bool> running{false};
    bool threadStarted = false;
};

static bool ensureMpvLoaded() {
    pthread_mutex_lock(&gInitMu);
    if (gApi.loaded) {
        pthread_mutex_unlock(&gInitMu);
        return true;
    }

    // Preload FFmpeg dependency chain cleanly before libmpv.so
    const char* deps[] = {
        "libavutil.so", "libswresample.so", "libswscale.so",
        "libavcodec.so", "libavformat.so", "libavfilter.so", "libavdevice.so"
    };
    for (const char* dep : deps) {
        void* h = dlopen(dep, RTLD_NOW | RTLD_GLOBAL);
        if (!h) {
            LOGW("dlopen(%s) note: %s", dep, dlerror());
        } else if (strcmp(dep, "libavcodec.so") == 0) {
            gApi.avcodecHandle = h;
        }
    }

    if (gApi.avcodecHandle) {
        gApi.av_jni_set_java_vm = reinterpret_cast<int (*)(void*, void*)>(
            dlsym(gApi.avcodecHandle, "av_jni_set_java_vm"));
        if (gApi.av_jni_set_java_vm && gVm) {
            gApi.av_jni_set_java_vm(gVm, nullptr);
            LOGI("av_jni_set_java_vm registered successfully");
        }
    }

    gApi.mpvHandle = dlopen("libmpv.so", RTLD_NOW | RTLD_GLOBAL);
    if (!gApi.mpvHandle) {
        LOGW("libmpv.so unavailable: %s", dlerror());
        pthread_mutex_unlock(&gInitMu);
        return false;
    }

    auto resolve = [&](const char* name) -> void* {
        void* sym = dlsym(gApi.mpvHandle, name);
        if (!sym) LOGE("Missing symbol in libmpv.so: %s", name);
        return sym;
    };

    gApi.mpv_client_api_version  = reinterpret_cast<unsigned long (*)()>(resolve("mpv_client_api_version"));
    gApi.mpv_create              = reinterpret_cast<mpv_handle* (*)()>(resolve("mpv_create"));
    gApi.mpv_initialize          = reinterpret_cast<int (*)(mpv_handle*)>(resolve("mpv_initialize"));
    gApi.mpv_terminate_destroy   = reinterpret_cast<void (*)(mpv_handle*)>(dlsym(gApi.mpvHandle, "mpv_terminate_destroy"));
    gApi.mpv_destroy             = reinterpret_cast<void (*)(mpv_handle*)>(resolve("mpv_destroy"));
    gApi.mpv_set_option          = reinterpret_cast<int (*)(mpv_handle*, const char*, int, void*)>(resolve("mpv_set_option"));
    gApi.mpv_set_option_string   = reinterpret_cast<int (*)(mpv_handle*, const char*, const char*)>(resolve("mpv_set_option_string"));
    gApi.mpv_command             = reinterpret_cast<int (*)(mpv_handle*, const char**)>(resolve("mpv_command"));
    gApi.mpv_command_string      = reinterpret_cast<int (*)(mpv_handle*, const char*)>(resolve("mpv_command_string"));
    gApi.mpv_set_property        = reinterpret_cast<int (*)(mpv_handle*, const char*, int, void*)>(resolve("mpv_set_property"));
    gApi.mpv_set_property_string = reinterpret_cast<int (*)(mpv_handle*, const char*, const char*)>(resolve("mpv_set_property_string"));
    gApi.mpv_get_property        = reinterpret_cast<int (*)(mpv_handle*, const char*, int, void*)>(resolve("mpv_get_property"));
    gApi.mpv_get_property_string = reinterpret_cast<char* (*)(mpv_handle*, const char*)>(resolve("mpv_get_property_string"));
    gApi.mpv_free                = reinterpret_cast<void (*)(void*)>(resolve("mpv_free"));
    gApi.mpv_wait_event          = reinterpret_cast<mpv_event* (*)(mpv_handle*, double)>(resolve("mpv_wait_event"));
    gApi.mpv_wakeup              = reinterpret_cast<void (*)(mpv_handle*)>(dlsym(gApi.mpvHandle, "mpv_wakeup"));
    gApi.mpv_request_log_messages= reinterpret_cast<int (*)(mpv_handle*, const char*)>(dlsym(gApi.mpvHandle, "mpv_request_log_messages"));
    gApi.mpv_error_string        = reinterpret_cast<const char* (*)(int)>(dlsym(gApi.mpvHandle, "mpv_error_string"));

    gApi.loaded = (gApi.mpv_create && gApi.mpv_initialize && gApi.mpv_destroy
        && gApi.mpv_set_option && gApi.mpv_set_option_string
        && gApi.mpv_command && gApi.mpv_set_property && gApi.mpv_set_property_string
        && gApi.mpv_get_property && gApi.mpv_get_property_string
        && gApi.mpv_free && gApi.mpv_wait_event);

    if (gApi.loaded && gApi.mpv_client_api_version) {
        LOGI("libmpv loaded! client API version = 0x%lx", gApi.mpv_client_api_version());
    }
    pthread_mutex_unlock(&gInitMu);
    return gApi.loaded;
}

static void* eventLoopFn(void* arg) {
    auto* inst = reinterpret_cast<MpvInstance*>(arg);
    JNIEnv* env = nullptr;
    if (!gVm || gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
        LOGE("eventLoopFn failed to attach JVM thread");
        return nullptr;
    }

    while (inst->running.load()) {
        mpv_event* ev = gApi.mpv_wait_event(inst->mpv, 0.25);
        if (!ev) continue;
        if (ev->event_id == MPV_EVENT_NONE) continue;
        if (ev->event_id == MPV_EVENT_SHUTDOWN) break;

        if (ev->event_id == MPV_EVENT_LOG_MESSAGE && ev->data) {
            auto* lm = reinterpret_cast<mpv_event_log_message*>(ev->data);
            if (lm->prefix && lm->text) {
                LOGI("[%s] %s", lm->prefix, lm->text);
            }
            continue;
        }

        if (inst->callbackObj && inst->onEventMid) {
            int arg1 = 0;
            int arg2 = 0;
            if (ev->event_id == MPV_EVENT_END_FILE && ev->data) {
                auto* ef = reinterpret_cast<mpv_event_end_file*>(ev->data);
                arg1 = ef->reason;
                arg2 = ef->error;
            }
            if (ev->event_id == MPV_EVENT_FILE_LOADED
                || ev->event_id == MPV_EVENT_VIDEO_RECONFIG
                || ev->event_id == MPV_EVENT_PLAYBACK_RESTART
                || ev->event_id == MPV_EVENT_END_FILE
                || ev->event_id == MPV_EVENT_START_FILE) {
                env->CallVoidMethod(inst->callbackObj, inst->onEventMid, ev->event_id, arg1, arg2);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                }
            }
        }
    }

    gVm->DetachCurrentThread();
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pulsar_home_MpvNative_nativeIsAvailable(JNIEnv*, jclass) {
    return ensureMpvLoaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_pulsar_home_MpvNative_nativeCreate(JNIEnv* env, jclass, jobject surface, jobject callback) {
    if (!ensureMpvLoaded()) return 0;

    mpv_handle* mpv = gApi.mpv_create();
    if (!mpv) {
        LOGE("mpv_create failed");
        return 0;
    }

    auto* inst = new MpvInstance();
    inst->mpv = mpv;
    if (callback) {
        inst->callbackObj = env->NewGlobalRef(callback);
        jclass cls = env->GetObjectClass(callback);
        inst->onEventMid = env->GetMethodID(cls, "onMpvEvent", "(III)V");
        env->DeleteLocalRef(cls);
    }

    // Core Android VR Cinema options
    gApi.mpv_set_option_string(mpv, "vo", "gpu");
    gApi.mpv_set_option_string(mpv, "gpu-context", "android");
    gApi.mpv_set_option_string(mpv, "opengl-es", "yes");
    // Prefer zero-copy MediaCodec (AImageReader/AHardwareBuffer -> EGLImage) for 8K60 HEVC;
    // automatically fall back to mediacodec-copy on older devices / unsupported streams.
    gApi.mpv_set_option_string(mpv, "hwdec", "mediacodec,mediacodec-copy");
    gApi.mpv_set_option_string(mpv, "hwdec-codecs", "all");
    gApi.mpv_set_option_string(mpv, "scale", "bilinear");
    gApi.mpv_set_option_string(mpv, "dscale", "bilinear");
    // Mitchell chroma upsampling sharpens 4:2:0 Half-SBS/OU color edges (480x540/eye) cleanly,
    // and auto dithering eliminates 10-bit HEVC -> 8-bit quantization banding.
    gApi.mpv_set_option_string(mpv, "cscale", "mitchell");
    gApi.mpv_set_option_string(mpv, "dither-depth", "auto");
    // Always fill the SurfaceTexture edge-to-edge; SpatialWindow owns the exact display aspect ratio.
    // Prevents double-pillarboxing/double-letterboxing on portrait 9:16 gallery videos, 21:9 movies, and 2:1 VR180/360.
    gApi.mpv_set_option_string(mpv, "keepaspect", "no");
    gApi.mpv_set_option_string(mpv, "ao", "audiotrack,opensles");
    gApi.mpv_set_option_string(mpv, "audio-pitch-correction", "yes");
    gApi.mpv_set_option_string(mpv, "tone-mapping", "bt.2390");
    gApi.mpv_set_option_string(mpv, "target-colorspace-hint", "no");
    gApi.mpv_set_option_string(mpv, "keep-open", "no");
    gApi.mpv_set_option_string(mpv, "idle", "yes");
    gApi.mpv_set_option_string(mpv, "sub-codepage", "auto");
    gApi.mpv_set_option_string(mpv, "sub-auto", "fuzzy");
    gApi.mpv_set_option_string(mpv, "sub-fonts-dir", "/system/fonts");
    gApi.mpv_set_option_string(mpv, "slang", "zh,chi,chs,cht,zh-cn,zh-hans,en");
    gApi.mpv_set_option_string(mpv, "demuxer-max-bytes", "64MiB");
    gApi.mpv_set_option_string(mpv, "demuxer-max-back-bytes", "16MiB");
    gApi.mpv_set_option_string(mpv, "cache", "yes");
    gApi.mpv_set_option_string(mpv, "osd-level", "0");
    gApi.mpv_set_option_string(mpv, "terminal", "no");
    if (gApi.mpv_request_log_messages) {
        gApi.mpv_request_log_messages(mpv, "warn");
    }

    if (surface) {
        inst->surfaceRef = env->NewGlobalRef(surface);
        int64_t wid = static_cast<int64_t>(reinterpret_cast<intptr_t>(inst->surfaceRef));
        gApi.mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid);
    }

    int rc = gApi.mpv_initialize(mpv);
    if (rc < 0) {
        LOGE("mpv_initialize failed: %d (%s)", rc, gApi.mpv_error_string ? gApi.mpv_error_string(rc) : "err");
        gApi.mpv_destroy(mpv);
        if (inst->surfaceRef) env->DeleteGlobalRef(inst->surfaceRef);
        if (inst->callbackObj) env->DeleteGlobalRef(inst->callbackObj);
        delete inst;
        return 0;
    }

    inst->running.store(true);
    if (pthread_create(&inst->eventThread, nullptr, eventLoopFn, inst) == 0) {
        inst->threadStarted = true;
    }
    return reinterpret_cast<jlong>(inst);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pulsar_home_MpvNative_nativeDestroy(JNIEnv* env, jclass, jlong handle) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst) return;
    inst->running.store(false);
    if (inst->mpv) {
        if (gApi.mpv_wakeup) gApi.mpv_wakeup(inst->mpv);
        if (inst->threadStarted) {
            pthread_join(inst->eventThread, nullptr);
            inst->threadStarted = false;
        }
        int64_t zeroWid = 0;
        gApi.mpv_set_property(inst->mpv, "wid", MPV_FORMAT_INT64, &zeroWid);
        if (gApi.mpv_terminate_destroy) {
            gApi.mpv_terminate_destroy(inst->mpv);
        } else {
            gApi.mpv_destroy(inst->mpv);
        }
        inst->mpv = nullptr;
    }
    if (inst->surfaceRef) {
        env->DeleteGlobalRef(inst->surfaceRef);
        inst->surfaceRef = nullptr;
    }
    if (inst->callbackObj) {
        env->DeleteGlobalRef(inst->callbackObj);
        inst->callbackObj = nullptr;
    }
    delete inst;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_pulsar_home_MpvNative_nativeCommand(JNIEnv* env, jclass, jlong handle, jobjectArray jargs) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jargs) return -1;
    jsize n = env->GetArrayLength(jargs);
    const char** argv = static_cast<const char**>(calloc(static_cast<size_t>(n) + 1, sizeof(char*)));
    jstring* jstrs = static_cast<jstring*>(calloc(static_cast<size_t>(n), sizeof(jstring)));
    for (jsize i = 0; i < n; i++) {
        jstrs[i] = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        argv[i] = jstrs[i] ? env->GetStringUTFChars(jstrs[i], nullptr) : "";
    }
    int rc = gApi.mpv_command(inst->mpv, argv);
    for (jsize i = 0; i < n; i++) {
        if (jstrs[i]) {
            env->ReleaseStringUTFChars(jstrs[i], argv[i]);
            env->DeleteLocalRef(jstrs[i]);
        }
    }
    free(argv);
    free(jstrs);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_pulsar_home_MpvNative_nativeSetPropertyString(JNIEnv* env, jclass, jlong handle, jstring jname, jstring jval) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname || !jval) return -1;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    const char* val = env->GetStringUTFChars(jval, nullptr);
    int rc = gApi.mpv_set_property_string(inst->mpv, name, val);
    env->ReleaseStringUTFChars(jname, name);
    env->ReleaseStringUTFChars(jval, val);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_pulsar_home_MpvNative_nativeSetPropertyDouble(JNIEnv* env, jclass, jlong handle, jstring jname, jdouble val) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return -1;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    double d = val;
    int rc = gApi.mpv_set_property(inst->mpv, name, MPV_FORMAT_DOUBLE, &d);
    env->ReleaseStringUTFChars(jname, name);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_pulsar_home_MpvNative_nativeSetPropertyFlag(JNIEnv* env, jclass, jlong handle, jstring jname, jboolean val) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return -1;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    int flag = val ? 1 : 0;
    int rc = gApi.mpv_set_property(inst->mpv, name, MPV_FORMAT_FLAG, &flag);
    env->ReleaseStringUTFChars(jname, name);
    return rc;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_pulsar_home_MpvNative_nativeGetPropertyString(JNIEnv* env, jclass, jlong handle, jstring jname) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return nullptr;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    char* res = gApi.mpv_get_property_string(inst->mpv, name);
    env->ReleaseStringUTFChars(jname, name);
    if (!res) return nullptr;
    jstring out = env->NewStringUTF(res);
    gApi.mpv_free(res);
    return out;
}

extern "C" JNIEXPORT jdouble JNICALL
Java_dev_pulsar_home_MpvNative_nativeGetPropertyDouble(JNIEnv* env, jclass, jlong handle, jstring jname, jdouble fallback) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return fallback;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    double d = fallback;
    int rc = gApi.mpv_get_property(inst->mpv, name, MPV_FORMAT_DOUBLE, &d);
    env->ReleaseStringUTFChars(jname, name);
    return (rc >= 0) ? d : fallback;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_pulsar_home_MpvNative_nativeGetPropertyLong(JNIEnv* env, jclass, jlong handle, jstring jname, jlong fallback) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return fallback;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    int64_t v = fallback;
    int rc = gApi.mpv_get_property(inst->mpv, name, MPV_FORMAT_INT64, &v);
    env->ReleaseStringUTFChars(jname, name);
    return (rc >= 0) ? static_cast<jlong>(v) : fallback;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pulsar_home_MpvNative_nativeGetPropertyFlag(JNIEnv* env, jclass, jlong handle, jstring jname, jboolean fallback) {
    auto* inst = reinterpret_cast<MpvInstance*>(handle);
    if (!inst || !inst->mpv || !jname) return fallback;
    const char* name = env->GetStringUTFChars(jname, nullptr);
    int flag = fallback ? 1 : 0;
    int rc = gApi.mpv_get_property(inst->mpv, name, MPV_FORMAT_FLAG, &flag);
    env->ReleaseStringUTFChars(jname, name);
    return (rc >= 0) ? (flag != 0 ? JNI_TRUE : JNI_FALSE) : fallback;
}
