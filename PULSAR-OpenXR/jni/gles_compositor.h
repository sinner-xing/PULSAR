#pragma once

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>

#include <openxr/openxr.h>

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#endif

#include "android_display_bridge.h"
#include "present_tracker.h"
#include "xr_math.h"

namespace pulsar_xr {

enum class OutputStatus {
    WAITING_SURFACE = 0,
    READY = 1,
    FAILED = 2,
};

enum class ViewLocateStatus {
    NOT_LOCATED = 0,
    CALL_FAILED = 1,
    INVALID = 2,
    VALID = 3,
};

inline const char* viewLocateStatusName(ViewLocateStatus s) {
    switch (s) {
        case ViewLocateStatus::NOT_LOCATED: return "not_located";
        case ViewLocateStatus::CALL_FAILED: return "call_failed";
        case ViewLocateStatus::INVALID:     return "invalid";
        case ViewLocateStatus::VALID:       return "valid";
    }
    return "not_located";
}

struct SlotSync {
    std::mutex mu;
    std::condition_variable cv;
    bool inUseByCompositor = false;
    bool gpuReadFaulted = false;
    uint64_t pendingRefs = 0;
    uint64_t writeGeneration = 0;
    void* readDoneFence = nullptr;  // GLsync created after compositor draw; waited & deleted once on client thread
};

struct SwapchainSyncState {
    std::array<SlotSync, 3> slots;
    // Preference only. The slot lock and fences govern actual read/write access.
    std::atomic<int> displayedIndex{-1};
};

struct CompositorViewSubmit {
    int32_t arrayLayer = -1;  // -1 for GL_TEXTURE_2D
#ifdef XR_USE_GRAPHICS_API_VULKAN
    std::shared_ptr<struct VulkanImage> vk;
#endif
    uint32_t glTexture = 0;
    int64_t format = 0;
    int32_t rectX = 0;
    int32_t rectY = 0;
    int32_t rectW = 0;
    int32_t rectH = 0;
    int32_t texW = 0;
    int32_t texH = 0;
    XrFovf fov{};
    uint32_t imageIndex = 0;
    uint64_t writeGeneration = 0;
    void* writeDoneFence = nullptr;  // GLsync owned by compositor after submission
    std::shared_ptr<SwapchainSyncState> syncState;
};

// Optional stereo projection and independently positioned quad/cylinder layers.
constexpr int kMaxPanels = XR_MIN_COMPOSITION_LAYERS_SUPPORTED;
constexpr int kPanelsPerPass = 4; // GLES 3.0 shader sampler array size
constexpr int kMaxFrameImages = 2 + kMaxPanels;
struct CompositorFrameSubmit {
    uint64_t frameIndex = 0;
    XrTime displayTime = 0;            // App-submitted displayTime in xrEndFrame
    XrTime predictedDisplayTime = 0;   // Runtime-predicted displayTime from xrWaitFrame
    XrTime predictedDisplayPeriod = 0; // Period returned by xrWaitFrame
    XrTime submitMonoNs = 0;           // Host CLOCK_MONOTONIC at xrEndFrame submission
    float displayRefreshHz = 0.0f;     // Actual display refresh Hz (0 when waiting/unknown)
    int displayModeId = -1;            // Actual Android Display.Mode id (-1 if unknown)
    int displayW = 0;                  // Physical Display.Mode width (0 if unknown)
    int displayH = 0;                  // Physical Display.Mode height (0 if unknown)
    int bridgeGeneration = 0;          // Bridge surface generation observed at xrWaitFrame
    int surfaceW = 0;                  // Actual Surface width (separate from physical mode size)
    int surfaceH = 0;                  // Actual Surface height
    float compositorRefreshHz = 0.0f;  // Compositor's last observed refresh Hz (separate from bridge)
    int compositorModeId = -1;         // Compositor's last observed Display.Mode id
    int compositorBridgeGen = 0;       // Bridge surface generation observed by compositor cache
    bool compositorModeSynced = true;  // True only when bridge & compositor match same gen/mode/size/Hz
    PeriodSource periodSource = PeriodSource::WAITING_POLL;
    bool hasStereoLayer = false;
    uint32_t layerCount = 0;
    bool viewLocated = false;          // True iff xrLocateViews returned VALID or INVALID for this displayTime
    ViewLocateStatus viewLocateStatus = ViewLocateStatus::NOT_LOCATED;
    XrResult viewLocateError = XR_SUCCESS;
    XrViewStateFlags viewStateFlags = 0;
    CompositorViewSubmit eyes[2]{};
    bool headLive = false;
    uint64_t trackingEpoch = 0;
    uint32_t recenterSeq = 0;
    XrQuaternionf sourceEye[2]{QuatIdentity(), QuatIdentity()};
    bool projectionViewSpace = false;
    struct Panel {
        CompositorViewSubmit image{};
        XrPosef eyeInQuad[2]{};
        XrExtent2Df size{};
        bool viewSpace = false;
        float radius = 0.0f;
        float centralAngle = 0.0f;
        XrPosef localToPanel = PoseIdentity();
        XrEyeVisibility visibility{};
        XrCompositionLayerFlags flags = 0;
    } panels[kMaxPanels]{};
    uint32_t projectionIndex = 0;
    CompositorViewSubmit& image(int i) { return i < 2 ? eyes[i] : panels[i-2].image; }
    XrCompositionLayerFlags projectionFlags = 0;
};

struct CompositorStats {
    OutputStatus outputStatus = OutputStatus::WAITING_SURFACE;
    std::string firstError;
    uint64_t submittedFrames = 0;
    uint64_t emptyFrames = 0;
    uint64_t stereoFrames = 0;
    uint64_t replacedFrames = 0;
    uint64_t droppedNoOutputFrames = 0;
    uint64_t swapOkCount = 0;
    uint64_t swapFailCount = 0;
    int64_t lastSwapDurationUs = 0;
    int64_t lastPresentTimeNs = -1;
    ScanoutTiming scanout{};
    int64_t lastPresentDeltaUs = -1;
    uint64_t lastHistPresentFrame = 0;
    uint64_t prevHistPresentFrame = 0;
    uint64_t histExpiredMissing = 0;
    bool presentTimestampsSupported = false;
    int surfaceGen = 0;
    int bridgeGeneration = 0;
    int surfaceWidth = 0;
    int surfaceHeight = 0;
    float refreshHz = 0.0f;
};

class ICompositor {
public:
    virtual ~ICompositor() = default;
    virtual bool initialize(IDisplayBridge* bridge) = 0;
    virtual void shutdown() = 0;
    virtual void stopReprojection() {}
    virtual void submitFrame(const CompositorFrameSubmit& frame) = 0;
    virtual void onSwapchainDestroying(const std::shared_ptr<SwapchainSyncState>& syncState) = 0;
    virtual OutputStatus getOutputStatus(std::string* outError = nullptr) const = 0;
    virtual CompositorStats getStats() const = 0;
    virtual float getRefreshHz() const = 0;
    virtual DisplayModeSnapshot getObservedDisplayMode() const {
        DisplayModeSnapshot m;
        m.refreshHz = getRefreshHz();
        return m;
    }
};

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
std::unique_ptr<ICompositor> CreateGlesCompositor(EGLDisplay clientDisplay,
                                                  EGLConfig clientConfig,
                                                  EGLContext clientContext);
#endif

}  // namespace pulsar_xr
