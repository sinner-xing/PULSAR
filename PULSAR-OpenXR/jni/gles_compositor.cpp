#include "gles_compositor.h"

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <time.h>

#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#include "cv10_optics_xr.h"
#include "present_tracker.h"
#include "pulsar_log.h"

#ifndef EGL_TIMESTAMPS_ANDROID
#define EGL_TIMESTAMPS_ANDROID 0x3430
#endif
#ifndef EGL_DISPLAY_PRESENT_TIME_ANDROID
#define EGL_DISPLAY_PRESENT_TIME_ANDROID 0x343A
#endif
static_assert(EGL_DISPLAY_PRESENT_TIME_ANDROID == 0x343A,
              "EGL_DISPLAY_PRESENT_TIME_ANDROID must be 0x343A (not 0x3434 REQUESTED_PRESENT_TIME)");
#ifndef EGL_TIMESTAMP_PENDING_ANDROID
#define EGL_TIMESTAMP_PENDING_ANDROID (-2)
#endif
#ifndef EGL_TIMESTAMP_INVALID_ANDROID
#define EGL_TIMESTAMP_INVALID_ANDROID (-1)
#endif
#ifndef EGL_KHR_fence_sync
typedef uint64_t EGLuint64KHR;
#endif
#ifndef EGL_ANDROID_get_frame_timestamps
typedef int64_t EGLnsecsANDROID;
typedef EGLBoolean(EGLAPIENTRYP PFNEGLGETNEXTFRAMEIDANDROIDPROC)(
    EGLDisplay dpy, EGLSurface surface, EGLuint64KHR* frameId);
typedef EGLBoolean(EGLAPIENTRYP PFNEGLGETFRAMETIMESTAMPSANDROIDPROC)(
    EGLDisplay dpy, EGLSurface surface, EGLuint64KHR frameId,
    EGLint numTimestamps, const EGLint* timestamps, EGLnsecsANDROID* values);
typedef EGLBoolean(EGLAPIENTRYP PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC)(
    EGLDisplay dpy, EGLSurface surface, EGLint timestamp);
#else
typedef EGLBoolean(EGLAPIENTRYP PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC)(
    EGLDisplay dpy, EGLSurface surface, EGLint timestamp);
#endif

namespace pulsar_xr {
namespace {

int64_t monotonicNowNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

const char* eglErrName(EGLint err) {
    switch (err) {
        case EGL_SUCCESS: return "EGL_SUCCESS";
        case EGL_NOT_INITIALIZED: return "EGL_NOT_INITIALIZED";
        case EGL_BAD_ACCESS: return "EGL_BAD_ACCESS";
        case EGL_BAD_ALLOC: return "EGL_BAD_ALLOC";
        case EGL_BAD_ATTRIBUTE: return "EGL_BAD_ATTRIBUTE";
        case EGL_BAD_CONFIG: return "EGL_BAD_CONFIG";
        case EGL_BAD_CONTEXT: return "EGL_BAD_CONTEXT";
        case EGL_BAD_CURRENT_SURFACE: return "EGL_BAD_CURRENT_SURFACE";
        case EGL_BAD_DISPLAY: return "EGL_BAD_DISPLAY";
        case EGL_BAD_MATCH: return "EGL_BAD_MATCH";
        case EGL_BAD_NATIVE_WINDOW: return "EGL_BAD_NATIVE_WINDOW";
        case EGL_BAD_PARAMETER: return "EGL_BAD_PARAMETER";
        case EGL_BAD_SURFACE: return "EGL_BAD_SURFACE";
        case EGL_CONTEXT_LOST: return "EGL_CONTEXT_LOST";
        default: return "EGL_UNKNOWN";
    }
}

GLuint compileShader(GLenum type, const char* src, std::string& outErr) {
    GLuint sh = glCreateShader(type);
    if (!sh) {
        outErr = "glCreateShader returned 0";
        return 0;
    }
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = GL_FALSE;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[1024] = {};
        glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
        outErr = std::string("Shader compile failed: ") + log;
        PX_LOGE("[EGL] %s", outErr.c_str());
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

GLuint linkWarpProgram(std::string& outErr) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, kCv10WarpVertShader, outErr);
    if (!vs) return 0;
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, kCv10WarpFragShader, outErr);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    if (!prog) {
        glDeleteShader(vs);
        glDeleteShader(fs);
        outErr = "glCreateProgram returned 0";
        return 0;
    }
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = GL_FALSE;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[1024] = {};
        glGetProgramInfoLog(prog, sizeof(log), nullptr, log);
        outErr = std::string("Warp program link failed: ") + log;
        PX_LOGE("[EGL] %s", outErr.c_str());
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

// Strict EGLConfig resolution with NO arbitrary RGBA8 fallback:
// 1. If client supplied a non-null EGLConfig, require it to support EGL_WINDOW_BIT.
// 2. If client supplied EGLConfig=null (standard hello_xr path), query clientContext's
//    EGL_CONFIG_ID and require that exact config to support EGL_WINDOW_BIT.
EGLConfig resolveCompatibleConfig(EGLDisplay dpy, EGLConfig clientConfig, EGLContext clientContext,
                                  std::string& outErr) {
    if (clientConfig != nullptr) {
        EGLint surfType = 0;
        if (eglGetConfigAttrib(dpy, clientConfig, EGL_SURFACE_TYPE, &surfType) == EGL_TRUE &&
            (surfType & EGL_WINDOW_BIT) != 0) {
            PX_LOGI("[EGL] Using client-supplied EGLConfig=%p", clientConfig);
            return clientConfig;
        }
        char buf[160];
        std::snprintf(buf, sizeof(buf),
                      "Client EGLConfig=%p lacks EGL_WINDOW_BIT (surfaceType=0x%x err=%s)",
                      clientConfig, surfType, eglErrName(eglGetError()));
        outErr = buf;
        PX_LOGE("[EGL] %s", outErr.c_str());
        return nullptr;
    }

    PX_LOGI("[EGL] Client supplied EGLConfig=null (standard hello_xr path); querying client context EGL_CONFIG_ID");
    EGLint cfgId = 0;
    if (eglQueryContext(dpy, clientContext, EGL_CONFIG_ID, &cfgId) != EGL_TRUE || cfgId <= 0) {
        char buf[160];
        std::snprintf(buf, sizeof(buf),
                      "eglQueryContext(EGL_CONFIG_ID) failed (cfgId=%d err=%s)",
                      cfgId, eglErrName(eglGetError()));
        outErr = buf;
        PX_LOGE("[EGL] %s", outErr.c_str());
        return nullptr;
    }

    const EGLint idAttr[] = {EGL_CONFIG_ID, cfgId, EGL_NONE};
    EGLConfig found = nullptr;
    EGLint num = 0;
    if (eglChooseConfig(dpy, idAttr, &found, 1, &num) != EGL_TRUE || num < 1 || found == nullptr) {
        char buf[160];
        std::snprintf(buf, sizeof(buf),
                      "eglChooseConfig(EGL_CONFIG_ID=%d) failed (num=%d err=%s)",
                      cfgId, num, eglErrName(eglGetError()));
        outErr = buf;
        PX_LOGE("[EGL] %s", outErr.c_str());
        return nullptr;
    }

    EGLint surfType = 0;
    if (eglGetConfigAttrib(dpy, found, EGL_SURFACE_TYPE, &surfType) != EGL_TRUE ||
        (surfType & EGL_WINDOW_BIT) == 0) {
        char buf[160];
        std::snprintf(buf, sizeof(buf),
                      "Client context EGL_CONFIG_ID=%d config=%p lacks EGL_WINDOW_BIT (surfaceType=0x%x)",
                      cfgId, found, surfType);
        outErr = buf;
        PX_LOGE("[EGL] %s", outErr.c_str());
        return nullptr;
    }

    PX_LOGI("[EGL] Resolved EGLConfig=%p from client context EGL_CONFIG_ID=%d", found, cfgId);
    return found;
}

class GlesCompositor final : public ICompositor {
public:
    GlesCompositor(EGLDisplay clientDisplay, EGLConfig clientConfig, EGLContext clientContext)
        : dpy_(clientDisplay), clientConfig_(clientConfig), clientCtx_(clientContext) {}

    ~GlesCompositor() override { shutdown(); }

    bool initialize(IDisplayBridge* bridge) override {
        bridge_ = bridge;
        if (dpy_ == EGL_NO_DISPLAY || clientCtx_ == EGL_NO_CONTEXT) {
            recordFailureLocked("Invalid client EGLDisplay or EGLContext");
            PX_LOGE("[EGL] Invalid client EGL display=%p or context=%p", dpy_, clientCtx_);
            return false;
        }

        std::string cfgErr;
        compConfig_ = resolveCompatibleConfig(dpy_, clientConfig_, clientCtx_, cfgErr);
        if (!compConfig_) {
            std::lock_guard<std::mutex> lk(mu_);
            recordFailureLocked(cfgErr);
            return false;
        }

        // Create shared EGLContext synchronously inside xrCreateSession (client thread)
        // so texture sharing is established without racing client draws.
        const EGLint ctxAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        compCtx_ = eglCreateContext(dpy_, compConfig_, clientCtx_, ctxAttribs);
        if (compCtx_ == EGL_NO_CONTEXT) {
            char buf[160];
            std::snprintf(buf, sizeof(buf), "eglCreateContext(share_context=%p) failed: %s",
                          clientCtx_, eglErrName(eglGetError()));
            std::lock_guard<std::mutex> lk(mu_);
            recordFailureLocked(buf);
            PX_LOGE("[EGL] %s", buf);
            return false;
        }
        PX_LOGI("[EGL] Created shared compositor EGLContext=%p (clientCtx=%p dpy=%p cfg=%p)",
                compCtx_, clientCtx_, dpy_, compConfig_);

        {
            std::lock_guard<std::mutex> lk(mu_);
            running_ = true;
            stats_.outputStatus = OutputStatus::WAITING_SURFACE;
            stats_.firstError.clear();
        }
        thread_ = std::thread(&GlesCompositor::threadMain, this);
        return true;
    }

    void shutdown() override {
        CompositorFrameSubmit drained{};
        bool hadPending = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (!running_ && !thread_.joinable()) {
                flushDeferredSyncsLocked();
                if (compCtx_ != EGL_NO_CONTEXT && dpy_ != EGL_NO_DISPLAY) {
                    eglDestroyContext(dpy_, compCtx_);
                    compCtx_ = EGL_NO_CONTEXT;
                }
                return;
            }
            running_ = false;
            if (hasPendingFrame_) {
                drained = std::move(pendingFrame_);
                pendingFrame_ = CompositorFrameSubmit{};
                hasPendingFrame_ = false;
                hadPending = true;
            }
        }

        // Release any unconsumed pending frame's fences & swapchain locks cleanly
        // (runs before join so we never drop the pending frame's sync objects!).
        if (hadPending) {
            releaseFrameSlots(drained, nullptr, nullptr);
        }

        cv_.notify_all();
        if (thread_.joinable()) {
            thread_.join();
        }

        {
            std::lock_guard<std::mutex> lk(mu_);
            flushDeferredSyncsLocked();
        }

        // Destroy shared EGLContext after compositor thread has released it.
        if (compCtx_ != EGL_NO_CONTEXT && dpy_ != EGL_NO_DISPLAY) {
            eglDestroyContext(dpy_, compCtx_);
            compCtx_ = EGL_NO_CONTEXT;
            PX_LOGI("[EGL] Destroyed compositor EGLContext");
        }
        bridge_ = nullptr;
    }

    void submitFrame(const CompositorFrameSubmit& frame) override {
        CompositorFrameSubmit dropped{};
        bool hadDropped = false;
        bool accept = false;
        {
            std::lock_guard<std::mutex> lk(mu_);
            flushDeferredSyncsLocked();
            if (!running_) {
                dropped = frame;
                hadDropped = true;
            } else {
                if (hasPendingFrame_) {
                    dropped = std::move(pendingFrame_);
                    hadDropped = true;
                    stats_.replacedFrames++;
                }
                pendingFrame_ = frame;
                hasPendingFrame_ = true;
                stats_.submittedFrames++;
                if (frame.hasStereoLayer && frame.layerCount > 0) {
                    stats_.stereoFrames++;
                } else {
                    stats_.emptyFrames++;
                }
                accept = true;
            }
        }

        if (hadDropped) {
            // Release old unconsumed frame outside mu_ (and while clientCtx is current).
            releaseFrameSlots(dropped, nullptr, nullptr);
        }
        if (accept) {
            cv_.notify_one();
        }
    }

    void onSwapchainDestroying(const std::shared_ptr<SwapchainSyncState>& syncState) override {
        if (!syncState) return;
        CompositorFrameSubmit canceled{};
        bool hadCanceled = false;
        {
            std::unique_lock<std::mutex> lk(mu_);
            if (hasPendingFrame_ &&
                (pendingFrame_.eyes[0].syncState == syncState ||
                 pendingFrame_.eyes[1].syncState == syncState)) {
                canceled = std::move(pendingFrame_);
                pendingFrame_ = CompositorFrameSubmit{};
                hasPendingFrame_ = false;
                hadCanceled = true;
            }
            inFlightCv_.wait(lk, [this, &syncState] {
                return !(inFlight_ &&
                         (inFlightSync_[0] == syncState || inFlightSync_[1] == syncState));
            });
        }
        if (hadCanceled) {
            // Canceled before compositor thread picked it up; release both eyes cleanly
            // without creating any late readDoneFence.
            releaseFrameSlots(canceled, nullptr, nullptr);
        }
    }

    OutputStatus getOutputStatus(std::string* outError = nullptr) const override {
        std::lock_guard<std::mutex> lk(mu_);
        if (outError) *outError = stats_.firstError;
        return stats_.outputStatus;
    }

    CompositorStats getStats() const override {
        std::lock_guard<std::mutex> lk(mu_);
        return stats_;
    }

    float getRefreshHz() const override {
        return refreshHz_.load(std::memory_order_relaxed);
    }

    DisplayModeSnapshot getObservedDisplayMode() const override {
        std::lock_guard<std::mutex> lk(mu_);
        return observedMode_;
    }

private:
    void recordFailureLocked(const std::string& err) {
        if (stats_.firstError.empty()) {
            stats_.firstError = err;
        }
        stats_.outputStatus = OutputStatus::FAILED;
    }

    void deleteSyncWithDeferredQueue(void* syncPtr) {
        if (!syncPtr) return;
        if (eglGetCurrentContext() != EGL_NO_CONTEXT) {
            glDeleteSync(reinterpret_cast<GLsync>(syncPtr));
        } else {
            std::lock_guard<std::mutex> lk(mu_);
            deferredSyncs_.push_back(syncPtr);
        }
    }

    void flushDeferredSyncsLocked() {
        if (deferredSyncs_.empty() || eglGetCurrentContext() == EGL_NO_CONTEXT) return;
        for (void* syncPtr : deferredSyncs_) {
            if (syncPtr) glDeleteSync(reinterpret_cast<GLsync>(syncPtr));
        }
        deferredSyncs_.clear();
    }

    void releaseFrameSlots(CompositorFrameSubmit& frame, void* readDoneL, void* readDoneR) {
        void* readFences[2] = {readDoneL, readDoneR};
        for (int e = 0; e < 2; ++e) {
            CompositorViewSubmit& eye = frame.eyes[e];
            if (eye.writeDoneFence) {
                deleteSyncWithDeferredQueue(eye.writeDoneFence);
                eye.writeDoneFence = nullptr;
            }
            void* newReadFence = readFences[e];
            readFences[e] = nullptr;
            if (eye.syncState && eye.imageIndex < eye.syncState->slots.size()) {
                SlotSync& slot = eye.syncState->slots[eye.imageIndex];
                void* staleReadFence = nullptr;
                {
                    std::lock_guard<std::mutex> slk(slot.mu);
                    if (newReadFence) {
                        staleReadFence = slot.readDoneFence;
                        slot.readDoneFence = newReadFence;
                        newReadFence = nullptr;
                    }
                    if (slot.pendingRefs > 0) {
                        slot.pendingRefs--;
                    }
                    if (slot.pendingRefs == 0) {
                        slot.inUseByCompositor = false;
                        slot.cv.notify_all();
                    }
                }
                if (staleReadFence) {
                    deleteSyncWithDeferredQueue(staleReadFence);
                }
                eye.syncState.reset();
            }
            if (newReadFence) {
                deleteSyncWithDeferredQueue(newReadFence);
            }
        }
    }

    struct Uniforms {
        GLint uLeftEye = -1;
        GLint uRightEye = -1;
        GLint uTanBoundsL = -1;
        GLint uTanBoundsR = -1;
        GLint uUvRectL = -1;
        GLint uUvRectR = -1;
        GLint uHasFrame = -1;
        GLint uEnableDistort = -1;
        GLint uCv10Rotate = -1;
        GLint uEncodeSrgb = -1;
        GLint uDiagPattern = -1;
    };

    void destroySurfaceAndGl() {
        if (prog_ != 0) {
            glDeleteProgram(prog_);
            prog_ = 0;
        }
        if (vao_ != 0) {
            glDeleteVertexArrays(1, &vao_);
            vao_ = 0;
        }
        if (dpy_ != EGL_NO_DISPLAY) {
            eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (compSurface_ != EGL_NO_SURFACE) {
                eglDestroySurface(dpy_, compSurface_);
                compSurface_ = EGL_NO_SURFACE;
                PX_LOGI("[EGL] Destroyed compositor EGLSurface");
            }
        }
        if (nativeWin_ && bridge_) {
            bridge_->releaseWindow(nativeWin_);
            nativeWin_ = nullptr;
        }
        surfW_ = 0;
        surfH_ = 0;
        attachedBridgeGen_ = 0;
        refreshHz_.store(0.0f, std::memory_order_relaxed);
        hasFrameTimestamps_ = false;
        pfnGetNextFrameId_ = nullptr;
        pfnGetFrameTimestamps_ = nullptr;
        presentTracker_.setSupported(false);
        presentTracker_.resetForSurfaceGen(0);
        logTracker_.reset(0);
        {
            std::lock_guard<std::mutex> lk(mu_);
            stats_.bridgeGeneration = 0;
            stats_.surfaceWidth = 0;
            stats_.surfaceHeight = 0;
            stats_.refreshHz = 0.0f;
            observedMode_ = DisplayModeSnapshot{};
            stats_.presentTimestampsSupported = false;
            stats_.histExpiredMissing = presentTracker_.counters().expiredMissingCount;
        }
    }

    bool attachSurface(ANativeWindow* win, int w, int h, int bridgeGen, std::string& outErr) {
        destroySurfaceAndGl();
        if (!win) {
            outErr = "attachSurface called with null ANativeWindow";
            return false;
        }

        nativeWin_ = win;
        EGLSurface surf = eglCreateWindowSurface(dpy_, compConfig_, nativeWin_, nullptr);
        if (surf == EGL_NO_SURFACE) {
            char buf[160];
            std::snprintf(buf, sizeof(buf), "eglCreateWindowSurface failed: %s", eglErrName(eglGetError()));
            outErr = buf;
            PX_LOGE("[EGL] %s", outErr.c_str());
            bridge_->releaseWindow(nativeWin_);
            nativeWin_ = nullptr;
            return false;
        }
        if (!eglMakeCurrent(dpy_, surf, surf, compCtx_)) {
            char buf[160];
            std::snprintf(buf, sizeof(buf), "eglMakeCurrent(compositor) failed: %s", eglErrName(eglGetError()));
            outErr = buf;
            PX_LOGE("[EGL] %s", outErr.c_str());
            eglDestroySurface(dpy_, surf);
            bridge_->releaseWindow(nativeWin_);
            nativeWin_ = nullptr;
            return false;
        }
        compSurface_ = surf;
        eglSwapInterval(dpy_, 1);

        EGLint actualW = 0, actualH = 0;
        const EGLBoolean qWOk = eglQuerySurface(dpy_, compSurface_, EGL_WIDTH, &actualW);
        const EGLBoolean qHOk = eglQuerySurface(dpy_, compSurface_, EGL_HEIGHT, &actualH);
        if (qWOk != EGL_TRUE || qHOk != EGL_TRUE || actualW <= 0 || actualH <= 0) {
            char buf[192];
            std::snprintf(buf, sizeof(buf),
                          "eglQuerySurface failed or invalid size (qW=%d w=%d qH=%d h=%d err=%s)",
                          qWOk, actualW, qHOk, actualH, eglErrName(eglGetError()));
            outErr = buf;
            PX_LOGE("[EGL] %s", outErr.c_str());
            destroySurfaceAndGl();
            return false;
        }
        surfW_ = actualW;
        surfH_ = actualH;

        surfaceGen_++;
        attachedBridgeGen_ = bridgeGen;
        presentTracker_.resetForSurfaceGen(surfaceGen_);
        logTracker_.reset(surfaceGen_);
        const char* eglExts = eglQueryString(dpy_, EGL_EXTENSIONS);
        const bool hasExt = (eglExts && std::strstr(eglExts, "EGL_ANDROID_get_frame_timestamps") != nullptr);
        PFNEGLGETNEXTFRAMEIDANDROIDPROC fnNext = nullptr;
        PFNEGLGETFRAMETIMESTAMPSANDROIDPROC fnTs = nullptr;
        PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC fnSup = nullptr;
        bool attribOk = false;
        EGLint attribErr = EGL_SUCCESS;
        bool supOk = false;
        EGLint supErr = EGL_SUCCESS;
        if (hasExt) {
            fnNext = reinterpret_cast<PFNEGLGETNEXTFRAMEIDANDROIDPROC>(
                eglGetProcAddress("eglGetNextFrameIdANDROID"));
            fnTs = reinterpret_cast<PFNEGLGETFRAMETIMESTAMPSANDROIDPROC>(
                eglGetProcAddress("eglGetFrameTimestampsANDROID"));
            fnSup = reinterpret_cast<PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC>(
                eglGetProcAddress("eglGetFrameTimestampSupportedANDROID"));
            if (fnNext && fnTs && fnSup) {
                attribOk = (eglSurfaceAttrib(dpy_, compSurface_, EGL_TIMESTAMPS_ANDROID, EGL_TRUE) == EGL_TRUE);
                if (!attribOk) {
                    attribErr = eglGetError();
                } else {
                    supOk = (fnSup(dpy_, compSurface_, EGL_DISPLAY_PRESENT_TIME_ANDROID) == EGL_TRUE);
                    if (!supOk) {
                        supErr = eglGetError();
                    }
                }
            }
        }
        const FrameTimestampSupportEval tsEval = evaluateFrameTimestampSupport(
            hasExt, fnNext != nullptr, fnTs != nullptr, fnSup != nullptr,
            attribOk, attribErr, supOk, supErr);
        if (tsEval.supported) {
            pfnGetNextFrameId_ = fnNext;
            pfnGetFrameTimestamps_ = fnTs;
            hasFrameTimestamps_ = true;
            presentTracker_.setSupported(true);
            PX_LOGI("[EGL] Frame timestamps ENABLED (0x343A DISPLAY_PRESENT_TIME_ANDROID supported) gen=%d",
                    surfaceGen_);
        } else {
            PX_LOGW("[EGL] Frame timestamps UNSUPPORTED gen=%d reason=%s err=%s(0x%x)",
                    surfaceGen_, tsEval.reason.c_str(),
                    eglErrName(tsEval.eglError), static_cast<unsigned int>(tsEval.eglError));
        }

        std::string shaderErr;
        prog_ = linkWarpProgram(shaderErr);
        if (prog_ == 0) {
            outErr = shaderErr.empty() ? "linkWarpProgram failed" : shaderErr;
            destroySurfaceAndGl();
            return false;
        }

        u_.uLeftEye = glGetUniformLocation(prog_, "uLeftEye");
        u_.uRightEye = glGetUniformLocation(prog_, "uRightEye");
        u_.uTanBoundsL = glGetUniformLocation(prog_, "uTanBoundsL");
        u_.uTanBoundsR = glGetUniformLocation(prog_, "uTanBoundsR");
        u_.uUvRectL = glGetUniformLocation(prog_, "uUvRectL");
        u_.uUvRectR = glGetUniformLocation(prog_, "uUvRectR");
        u_.uHasFrame = glGetUniformLocation(prog_, "uHasFrame");
        u_.uEnableDistort = glGetUniformLocation(prog_, "uEnableDistort");
        u_.uCv10Rotate = glGetUniformLocation(prog_, "uCv10Rotate");
        u_.uEncodeSrgb = glGetUniformLocation(prog_, "uEncodeSrgb");
        u_.uDiagPattern = glGetUniformLocation(prog_, "uDiagPattern");
        glGenVertexArrays(1, &vao_);

        {
            std::lock_guard<std::mutex> lk(mu_);
            stats_.surfaceGen = surfaceGen_;
            stats_.bridgeGeneration = attachedBridgeGen_;
            stats_.surfaceWidth = surfW_;
            stats_.surfaceHeight = surfH_;
            stats_.presentTimestampsSupported = hasFrameTimestamps_;
            stats_.outputStatus = OutputStatus::READY;
        }

        PX_LOGI("[EGL] Compositor surface READY gen=%d %dx%d (req=%dx%d) presTs=%d prog=%u",
                surfaceGen_, surfW_, surfH_, w, h, hasFrameTimestamps_ ? 1 : 0, prog_);
        return true;
    }

    bool waitAndReleaseWriteFence(void*& syncPtr, uint64_t frameIndex, int eye, std::string& outErr) {
        if (!syncPtr) return true;
        GLsync sync = reinterpret_cast<GLsync>(syncPtr);
        syncPtr = nullptr;
        if (glIsSync(sync) != GL_TRUE) {
            char buf[192];
            std::snprintf(buf, sizeof(buf),
                          "glIsSync(writeDoneFence) invalid eye=%d (f=%llu)",
                          eye, static_cast<unsigned long long>(frameIndex));
            outErr = buf;
            return false;
        }
        // Drain stale GL errors so glWaitSync failure is accurately attributed.
        while (glGetError() != GL_NO_ERROR) {}
        glWaitSync(sync, 0, GL_TIMEOUT_IGNORED);
        const GLenum err = glGetError();
        glDeleteSync(sync);
        if (err != GL_NO_ERROR) {
            char buf[192];
            std::snprintf(buf, sizeof(buf),
                          "glWaitSync(writeDoneFence) failed eye=%d (f=%llu glErr=0x%x)",
                          eye, static_cast<unsigned long long>(frameIndex), err);
            outErr = buf;
            return false;
        }
        return true;
    }

    void renderFrame(CompositorFrameSubmit& frame, const DebugOverrides& ovr) {
        if (compSurface_ == EGL_NO_SURFACE || prog_ == 0) {
            uint64_t droppedCount = 0;
            {
                std::lock_guard<std::mutex> lk(mu_);
                stats_.droppedNoOutputFrames++;
                droppedCount = stats_.droppedNoOutputFrames;
            }
            PX_LOGW("[FRAME] DROPPED_NO_OUTPUT f=%llu t=%lld layers=%u droppedTotal=%llu",
                    static_cast<unsigned long long>(frame.frameIndex),
                    static_cast<long long>(frame.displayTime),
                    frame.layerCount,
                    static_cast<unsigned long long>(droppedCount));
            releaseFrameSlots(frame, nullptr, nullptr);
            return;
        }

        {
            std::lock_guard<std::mutex> lk(mu_);
            flushDeferredSyncsLocked();
        }
        std::string waitErr;
        if (!waitAndReleaseWriteFence(frame.eyes[0].writeDoneFence, frame.frameIndex, 0, waitErr) ||
            !waitAndReleaseWriteFence(frame.eyes[1].writeDoneFence, frame.frameIndex, 1, waitErr)) {
            PX_LOGE("[EGL] %s", waitErr.c_str());
            {
                std::lock_guard<std::mutex> lk(mu_);
                recordFailureLocked(waitErr);
                stats_.swapFailCount++;
            }
            // releaseFrameSlots cleans up any remaining writeDoneFence and releases slot locks.
            releaseFrameSlots(frame, nullptr, nullptr);
            return;
        }

        glViewport(0, 0, surfW_, surfH_);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);

        glUseProgram(prog_);
        glUniform1i(u_.uEnableDistort, ovr.enableDistort ? 1 : 0);
        glUniform1i(u_.uCv10Rotate, ovr.cv10Rotate ? 1 : 0);
        glUniform1i(u_.uDiagPattern, ovr.diagPattern ? 1 : 0);

        const bool validStereo = frame.hasStereoLayer && frame.layerCount > 0 &&
                                 frame.eyes[0].glTexture != 0 && frame.eyes[1].glTexture != 0;
        glUniform1i(u_.uHasFrame, validStereo ? 1 : 0);

        if (validStereo) {
            const bool isSrgb = (frame.eyes[0].format == GL_SRGB8_ALPHA8);
            glUniform1i(u_.uEncodeSrgb, isSrgb ? 1 : 0);

            for (int e = 0; e < 2; ++e) {
                const CompositorViewSubmit& eye = frame.eyes[e];
                glActiveTexture(e == 0 ? GL_TEXTURE0 : GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, eye.glTexture);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

                const float tanL = std::tan(eye.fov.angleLeft);
                const float tanR = std::tan(eye.fov.angleRight);
                const float tanD = std::tan(eye.fov.angleDown);
                const float tanU = std::tan(eye.fov.angleUp);
                glUniform4f(e == 0 ? u_.uTanBoundsL : u_.uTanBoundsR, tanL, tanR, tanD, tanU);

                const float invW = eye.texW > 0 ? (1.0f / static_cast<float>(eye.texW)) : 1.0f;
                const float invH = eye.texH > 0 ? (1.0f / static_cast<float>(eye.texH)) : 1.0f;
                glUniform4f(e == 0 ? u_.uUvRectL : u_.uUvRectR,
                            eye.rectX * invW, eye.rectY * invH,
                            eye.rectW * invW, eye.rectH * invH);
            }
            glUniform1i(u_.uLeftEye, 0);
            glUniform1i(u_.uRightEye, 1);
        } else {
            glUniform1i(u_.uEncodeSrgb, 0);
            glUniform4f(u_.uTanBoundsL, -Cv10OpticalParams::kTanHalfFov, Cv10OpticalParams::kTanHalfFov,
                        -Cv10OpticalParams::kTanHalfFov, Cv10OpticalParams::kTanHalfFov);
            glUniform4f(u_.uTanBoundsR, -Cv10OpticalParams::kTanHalfFov, Cv10OpticalParams::kTanHalfFov,
                        -Cv10OpticalParams::kTanHalfFov, Cv10OpticalParams::kTanHalfFov);
            glUniform4f(u_.uUvRectL, 0.0f, 0.0f, 1.0f, 1.0f);
            glUniform4f(u_.uUvRectR, 0.0f, 0.0f, 1.0f, 1.0f);
        }

        glBindVertexArray(vao_);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);

        // Insert per-eye read-done fences BEFORE eglSwapBuffers so client cannot overwrite
        // textures until the compositor GPU draw has finished sampling them.
        void* readDoneL = nullptr;
        void* readDoneR = nullptr;
        if (validStereo) {
            readDoneL = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            readDoneR = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (!readDoneL || !readDoneR) {
                const GLenum glErr = glGetError();
                if (readDoneL) {
                    glDeleteSync(reinterpret_cast<GLsync>(readDoneL));
                    readDoneL = nullptr;
                }
                if (readDoneR) {
                    glDeleteSync(reinterpret_cast<GLsync>(readDoneR));
                    readDoneR = nullptr;
                }
                char buf[192];
                std::snprintf(buf, sizeof(buf),
                              "glFenceSync(readDone) returned null (f=%llu glErr=0x%x)",
                              static_cast<unsigned long long>(frame.frameIndex), glErr);
                PX_LOGE("[EGL] %s", buf);
                {
                    std::lock_guard<std::mutex> lk(mu_);
                    recordFailureLocked(buf);
                    stats_.swapFailCount++;
                }
                // Wait synchronously on GPU so client textures are safe before releasing slots.
                glFinish();
                releaseFrameSlots(frame, nullptr, nullptr);
                // Do NOT call eglSwapBuffers or count this failed frame as swapOk.
                return;
            } else {
                glFlush();
            }
        }

        uint64_t nextFrameId = 0;
        bool gotNextId = false;
        if (hasFrameTimestamps_ && pfnGetNextFrameId_) {
            gotNextId = (pfnGetNextFrameId_(dpy_, compSurface_, &nextFrameId) == EGL_TRUE);
            if (!gotNextId) {
                PX_LOGW("[EGL] eglGetNextFrameIdANDROID failed: %s (f=%llu gen=%d)",
                        eglErrName(eglGetError()),
                        static_cast<unsigned long long>(frame.frameIndex), surfaceGen_);
            }
        }

        const int64_t swapStartNs = monotonicNowNs();
        const EGLBoolean swapOk = eglSwapBuffers(dpy_, compSurface_);
        const int64_t swapDurUs = (monotonicNowNs() - swapStartNs) / 1000LL;
        const EGLint swapErr = (swapOk == EGL_TRUE) ? EGL_SUCCESS : eglGetError();

        // Release compositor ownership AFTER recording read-done fences.
        releaseFrameSlots(frame, readDoneL, readDoneR);

        if (hasFrameTimestamps_ && gotNextId && swapOk == EGL_TRUE) {
            presentTracker_.recordSubmit(nextFrameId, frame.frameIndex,
                                         frame.predictedDisplayTime, frame.displayTime,
                                         frame.submitMonoNs,
                                         frame.predictedDisplayPeriod,
                                         frame.displayRefreshHz,
                                         frame.displayModeId,
                                         frame.displayW,
                                         frame.displayH,
                                         frame.periodSource);
        }

        PresentFeedbackResult fb = presentTracker_.pollFeedback([this](uint64_t eglId) {
            PresentQueryRawResult qr{};
            if (!pfnGetFrameTimestamps_) {
                qr.callOk = false;
                qr.eglError = EGL_BAD_ACCESS;
                return qr;
            }
            const EGLint tsType = EGL_DISPLAY_PRESENT_TIME_ANDROID;
            EGLnsecsANDROID tsVal = EGL_TIMESTAMP_INVALID_ANDROID;
            const EGLBoolean ok = pfnGetFrameTimestamps_(
                dpy_, compSurface_, static_cast<EGLuint64KHR>(eglId), 1, &tsType, &tsVal);
            if (ok != EGL_TRUE) {
                qr.callOk = false;
                qr.eglError = eglGetError();
                return qr;
            }
            qr.callOk = true;
            qr.timestampNs = static_cast<int64_t>(tsVal);
            return qr;
        });

        CompositorStats snap;
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (swapOk == EGL_TRUE) {
                stats_.swapOkCount++;
            } else {
                stats_.swapFailCount++;
                if (swapErr == EGL_CONTEXT_LOST || swapErr == EGL_BAD_SURFACE ||
                    swapErr == EGL_BAD_NATIVE_WINDOW) {
                    char buf[160];
                    std::snprintf(buf, sizeof(buf), "eglSwapBuffers failed: %s (f=%llu)",
                                  eglErrName(swapErr), static_cast<unsigned long long>(frame.frameIndex));
                    recordFailureLocked(buf);
                }
            }
            stats_.lastSwapDurationUs = swapDurUs;
            stats_.histExpiredMissing = presentTracker_.counters().expiredMissingCount;
            if (presentTracker_.hasLastValid()) {
                stats_.lastPresentTimeNs = presentTracker_.lastValidPresentNs();
                stats_.lastHistPresentFrame = presentTracker_.lastValidXrFrame();
            }
            if (fb.status == PresentQueryStatus::VALID_ADJACENT ||
                fb.status == PresentQueryStatus::VALID_SPAN) {
                stats_.lastPresentDeltaUs = fb.deltaUs;
                stats_.prevHistPresentFrame = fb.prevXrFrameIndex;
            }
            snap = stats_;
        }

        if (swapOk != EGL_TRUE) {
            PX_LOGE("[EGL] eglSwapBuffers FAILED: %s (f=%llu gen=%d)",
                    eglErrName(swapErr), static_cast<unsigned long long>(frame.frameIndex), surfaceGen_);
        }

        const bool forceLog = logTracker_.shouldLogComposited(
            frame.frameIndex, swapOk == EGL_TRUE, fb);
        if (forceLog) {
            char histBuf[192];
            char histMetaBuf[320];
            formatHistPres(fb, histBuf, sizeof(histBuf));
            formatHistMeta(fb, histMetaBuf, sizeof(histMetaBuf));
            PX_LOGI("[FRAME] COMPOSITED f=%llu surfGen=%d eglId=%llu predT=%lld predP=%lld appT=%lld submitNs=%lld "
                    "pSrc=%s hz=%.2f mode=%d:%dx%d bridgeGen=%d compSync=%d viewLocated=%d viewStatus=%s viewValid=0x%llx layers=%u stereo=%d imgL=%u imgR=%u "
                    "replaced=%llu droppedNoOut=%llu swapOk=%d swapUs=%lld histPres=%s histMeta=%s "
                    "surf=%dx%d pattern=%d distort=%d rot=%d",
                    static_cast<unsigned long long>(frame.frameIndex),
                    surfaceGen_,
                    static_cast<unsigned long long>(gotNextId ? nextFrameId : 0),
                    static_cast<long long>(frame.predictedDisplayTime),
                    static_cast<long long>(frame.predictedDisplayPeriod),
                    static_cast<long long>(frame.displayTime),
                    static_cast<long long>(frame.submitMonoNs),
                    periodSourceName(frame.periodSource),
                    frame.displayRefreshHz,
                    frame.displayModeId,
                    frame.displayW,
                    frame.displayH,
                    frame.bridgeGeneration,
                    frame.compositorModeSynced ? 1 : 0,
                    frame.viewLocated ? 1 : 0,
                    viewLocateStatusName(frame.viewLocateStatus),
                    static_cast<unsigned long long>(frame.viewStateFlags),
                    frame.layerCount, validStereo ? 1 : 0,
                    frame.eyes[0].imageIndex, frame.eyes[1].imageIndex,
                    static_cast<unsigned long long>(snap.replacedFrames),
                    static_cast<unsigned long long>(snap.droppedNoOutputFrames),
                    swapOk == EGL_TRUE ? 1 : 0,
                    static_cast<long long>(swapDurUs),
                    histBuf, histMetaBuf, surfW_, surfH_,
                    ovr.diagPattern ? 1 : 0, ovr.enableDistort ? 1 : 0, ovr.cv10Rotate ? 1 : 0);
        }
    }

    void threadMain() {
        PX_LOGI("[EGL] Compositor thread started");
        int knownGen = -1;
        DebugOverrides ovr{};
        int64_t lastOvrCheckNs = 0;

        while (true) {
            CompositorFrameSubmit frame{};
            bool gotFrame = false;
            bool shouldStop = false;

            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_.wait_for(lk, std::chrono::milliseconds(16), [this] {
                    return !running_ || hasPendingFrame_;
                });
                if (!running_) {
                    if (hasPendingFrame_) {
                        frame = std::move(pendingFrame_);
                        pendingFrame_ = CompositorFrameSubmit{};
                        hasPendingFrame_ = false;
                        gotFrame = true;
                    }
                    shouldStop = true;
                } else if (hasPendingFrame_) {
                    frame = std::move(pendingFrame_);
                    pendingFrame_ = CompositorFrameSubmit{};
                    hasPendingFrame_ = false;
                    inFlight_ = true;
                    inFlightSync_[0] = frame.eyes[0].syncState;
                    inFlightSync_[1] = frame.eyes[1].syncState;
                    gotFrame = true;
                }
            }

            if (shouldStop) {
                if (gotFrame) {
                    releaseFrameSlots(frame, nullptr, nullptr);
                }
                break;
            }

            if (bridge_) {
                DisplayState ds = bridge_->pollState(knownGen);
                // 1. Handle fatal error / surface generation transitions FIRST so attachSurface()
                //    sets attachedBridgeGen_ before we record observedMode_ (avoids wiping it).
                if (!ds.fatalError.empty()) {
                    if (ds.window) bridge_->releaseWindow(ds.window);
                    destroySurfaceAndGl();
                    std::lock_guard<std::mutex> lk(mu_);
                    recordFailureLocked(ds.fatalError);
                    PX_LOGE("[DISPLAY] Fatal display error observed: %s", ds.fatalError.c_str());
                } else if (ds.modeSnapshotFailed) {
                    // Snapshot failed: clear observed mode cache, keep EGLSurface draw path alive.
                    if (ds.window) bridge_->releaseWindow(ds.window);
                    PX_LOGW("[DISPLAY] Snapshot failed (%s); clearing observed mode while keeping draw path",
                            ds.modeSnapshotError.c_str());
                } else if (ds.generation != knownGen) {
                    knownGen = ds.generation;
                    PX_LOGI("[DISPLAY] Compositor observed surface gen=%d surf=%dx%d mode=%d:%dx%d@%.2fHz summary=\"%s\" win=%p",
                            ds.generation, ds.width, ds.height,
                            ds.modeId, ds.modeWidth, ds.modeHeight, ds.refreshHz,
                            ds.summary.c_str(), ds.window);
                    if (ds.window) {
                        std::string err;
                        if (!attachSurface(ds.window, ds.width, ds.height, ds.generation, err)) {
                            std::lock_guard<std::mutex> lk(mu_);
                            recordFailureLocked(err);
                            PX_LOGE("[DISPLAY] attachSurface FAILED: %s", err.c_str());
                        }
                    } else {
                        destroySurfaceAndGl();
                        std::lock_guard<std::mutex> lk(mu_);
                        if (stats_.outputStatus != OutputStatus::FAILED) {
                            stats_.outputStatus = OutputStatus::WAITING_SURFACE;
                        }
                    }
                } else if (ds.window) {
                    bridge_->releaseWindow(ds.window);
                }

                // 2. Update observedMode_ strictly from a coherent snapshot matching attachedBridgeGen_.
                const bool validModeSnapshot =
                    (compSurface_ != EGL_NO_SURFACE && ds.hasSurface && ds.fatalError.empty() &&
                     !ds.modeSnapshotFailed && ds.generation == attachedBridgeGen_);
                if (validModeSnapshot) {
                    const float obsHz =
                        (std::isfinite(ds.refreshHz) && ds.refreshHz >= 1.0f && ds.refreshHz <= 500.0f)
                            ? ds.refreshHz
                            : 0.0f;
                    refreshHz_.store(obsHz, std::memory_order_relaxed);
                    std::lock_guard<std::mutex> lk(mu_);
                    stats_.refreshHz = obsHz;
                    observedMode_.modeId = ds.modeId;
                    observedMode_.width = (ds.modeWidth > 0) ? ds.modeWidth : ds.width;
                    observedMode_.height = (ds.modeHeight > 0) ? ds.modeHeight : ds.height;
                    observedMode_.refreshHz = obsHz;
                    observedMode_.generation = ds.generation;
                } else {
                    refreshHz_.store(0.0f, std::memory_order_relaxed);
                    std::lock_guard<std::mutex> lk(mu_);
                    stats_.refreshHz = 0.0f;
                    observedMode_ = DisplayModeSnapshot{};
                }

                const int64_t nowNs = monotonicNowNs();
                if (nowNs - lastOvrCheckNs > 500000000LL) {
                    ovr = bridge_->readDebugOverrides();
                    lastOvrCheckNs = nowNs;
                }
            }

            if (gotFrame) {
                renderFrame(frame, ovr);
                {
                    std::lock_guard<std::mutex> lk(mu_);
                    inFlight_ = false;
                    inFlightSync_[0].reset();
                    inFlightSync_[1].reset();
                }
                inFlightCv_.notify_all();
            }
        }

        destroySurfaceAndGl();
        PX_LOGI("[EGL] Compositor thread exited cleanly");
    }

    EGLDisplay dpy_ = EGL_NO_DISPLAY;
    EGLConfig clientConfig_ = nullptr;
    EGLContext clientCtx_ = EGL_NO_CONTEXT;
    EGLConfig compConfig_ = nullptr;
    EGLContext compCtx_ = EGL_NO_CONTEXT;
    EGLSurface compSurface_ = EGL_NO_SURFACE;
    ANativeWindow* nativeWin_ = nullptr;
    int surfW_ = 0;
    int surfH_ = 0;

    IDisplayBridge* bridge_ = nullptr;
    std::atomic<float> refreshHz_{0.0f};

    bool hasFrameTimestamps_ = false;
    int surfaceGen_ = 0;         // Local EGL surface generation (PresentTracker scope)
    int attachedBridgeGen_ = 0;  // Bridge surface generation attached to compSurface_
    PFNEGLGETNEXTFRAMEIDANDROIDPROC pfnGetNextFrameId_ = nullptr;
    PFNEGLGETFRAMETIMESTAMPSANDROIDPROC pfnGetFrameTimestamps_ = nullptr;
    PresentTracker presentTracker_{};
    CompositedLogTracker logTracker_{};

    GLuint prog_ = 0;
    GLuint vao_ = 0;
    Uniforms u_{};

    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::condition_variable inFlightCv_;
    bool running_ = false;
    bool hasPendingFrame_ = false;
    bool inFlight_ = false;
    std::shared_ptr<SwapchainSyncState> inFlightSync_[2]{};
    std::vector<void*> deferredSyncs_;
    CompositorFrameSubmit pendingFrame_{};
    CompositorStats stats_{};
    DisplayModeSnapshot observedMode_{};
    std::thread thread_;
};

}  // namespace

std::unique_ptr<ICompositor> CreateGlesCompositor(EGLDisplay clientDisplay,
                                                  EGLConfig clientConfig,
                                                  EGLContext clientContext) {
    return std::make_unique<GlesCompositor>(clientDisplay, clientConfig, clientContext);
}

}  // namespace pulsar_xr

#endif  // defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
