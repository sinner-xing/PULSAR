#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <vector>

#include <openxr/openxr.h>
#ifdef PULSAR_HOST_TEST
#include <cstddef>
using JavaVM = void;
using jobject = void*;
using EGLDisplay = void*;
using EGLConfig = void*;
using EGLContext = void*;
using EGLSurface = void*;
using EGLenum = unsigned int;
#endif
#ifdef XR_USE_GRAPHICS_API_VULKAN
#include <vulkan/vulkan.h>
#endif
#include <openxr/openxr_platform.h>

#include "android_display_bridge.h"
#include "gles_compositor.h"

namespace pulsar_xr {

constexpr uint64_t kMagicInstance  = 0x50554C53494E5354ULL;  // "PULSINST"
constexpr uint64_t kMagicSession   = 0x50554C5353455353ULL;  // "PULSSESS"
constexpr uint64_t kMagicSpace     = 0x50554C5353504143ULL;  // "PULSSPAC"
constexpr uint64_t kMagicSwapchain = 0x50554C5353574150ULL;  // "PULSSWAP"
constexpr uint64_t kMagicActionSet = 0x50554C5341534554ULL;  // "PULSASET"
constexpr uint64_t kMagicAction    = 0x50554C534143544EULL;  // "PULSACTN"

constexpr XrSystemId kSystemIdHmd = 1;
constexpr uint32_t kSwapchainImageCount = 3;

struct PulsarInstance {
    uint64_t magic = kMagicInstance;
    bool extAndroidCreateInstance = false;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    bool vk1 = false, vk2 = false, vkRequirementsQueried = false;
    VkInstance createdInstance = nullptr, vkInstance = nullptr;
    VkPhysicalDevice physical = nullptr;
    VkDevice createdDevice = nullptr;
#endif
    bool extOpenGlEsEnable = false;
    bool extGenericController = false;
    bool extCylinder = false;
    bool graphicsRequirementsQueried = false;
    XrVersion requestedApiVersion = 0;
    std::string appName;
    std::string engineName;

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    JavaVM* javaVM = nullptr;
    jobject activityGlobalRef = nullptr;
#endif

    std::unique_ptr<IDisplayBridge> displayBridge;
    std::string probeSummary;

    std::mutex mu;
    XrPath nextPath = 1;
    std::map<std::string, XrPath> pathToId;
    std::map<XrPath, std::string> idToPath;
    std::vector<struct PulsarActionSet*> actionSets;
    struct PulsarSession* activeSession = nullptr;
    struct SuggestedBinding {
        XrPath profile;
        std::string path;
    };
    std::map<struct PulsarAction*, std::vector<SuggestedBinding>> suggestedActionBindings;
};

struct PulsarActionSet {
    uint64_t magic = kMagicActionSet;
    PulsarInstance* instance = nullptr;
    std::string name;
    std::string localizedName;
    uint32_t priority = 0;
    bool attached = false;
    std::vector<struct PulsarAction*> actions;
};

struct PulsarAction {
    uint64_t magic = kMagicAction;
    PulsarActionSet* actionSet = nullptr;
    XrActionType type = XR_ACTION_TYPE_MAX_ENUM;
    std::string name;
    std::string localizedName;
    std::vector<XrPath> subactionPaths;
};

struct PulsarSpace {
    uint64_t magic = kMagicSpace;
    struct PulsarSession* session = nullptr;
    bool isActionSpace = false;
    XrReferenceSpaceType refType = XR_REFERENCE_SPACE_TYPE_LOCAL;
    PulsarAction* action = nullptr;
    XrPath subactionPath = XR_NULL_PATH;
    XrPosef poseInSpace{};
};

struct SwapchainImageSlot {
#ifdef XR_USE_GRAPHICS_API_VULKAN
    std::shared_ptr<struct VulkanImage> vk;
#endif
    uint32_t glTexture = 0;
    void* writeDoneFence = nullptr;  // GLsync created in xrReleaseSwapchainImage
};

struct PulsarSwapchain {
    uint64_t magic = kMagicSwapchain;
    struct PulsarSession* session = nullptr;
    int64_t format = 0;
    uint32_t width = 0;
    uint32_t height = 0;
    uint32_t sampleCount = 1;
    uint32_t mipCount = 1;
    uint32_t faceCount = 1;
    uint32_t arraySize = 1;
    XrSwapchainUsageFlags usageFlags = 0;
    std::vector<SwapchainImageSlot> images;
    std::shared_ptr<SwapchainSyncState> syncState = std::make_shared<SwapchainSyncState>();

    uint32_t nextAcquireIndex = 0;
    std::deque<uint32_t> acquiredQueue;
    std::deque<uint32_t> waitedQueue;
    uint32_t lastReleasedIndex = 0;
    bool hasReleasedImage = false;
};

struct QueuedSessionState {
    XrSessionState state = XR_SESSION_STATE_UNKNOWN;
    XrTime time = 0;
};

struct PulsarSession {
    uint64_t magic = kMagicSession;
    PulsarInstance* instance = nullptr;
    XrSystemId systemId = XR_NULL_SYSTEM_ID;

    std::mutex mu;
    XrSessionState state = XR_SESSION_STATE_IDLE;
    bool sessionRunning = false;
    bool exitRequested = false;
    bool exitingQueued = false;
    bool lifecycleStoppingHandled = false;
    bool outputFailedHandled = false;
    bool actionSetsAttached = false;
    XrPath controllerProfile[2]{};
    bool profileChangePending = false;
    XrTime focusedSinceNs = 0;
    XrEventDataReferenceSpaceChangePending pendingStageChange{};
    XrViewConfigurationType activeViewConfig = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;

    std::deque<QueuedSessionState> stateQueue;

    // Frame loop state machine (official Monado oxr_frame_sync.c-inspired permit separation)
    // Lock order rule: NEVER hold `mu` while waiting on `frameSyncCv`, and never nest `frameSyncMu` inside `mu`.
    std::mutex frameSyncMu;
    std::condition_variable frameSyncCv;
    bool frameSyncRunning = false;
    bool canWaitFrameReturn = false;

    uint64_t nextFrameId = 1;
    uint64_t waitedFrameId = 0;
    XrTime waitedPredictedDisplayTime = 0;
    XrTime waitedPredictedDisplayPeriod = 0;
    PeriodSource waitedPeriodSource = PeriodSource::WAITING_POLL;
    float waitedDisplayHz = 0.0f;
    int waitedDisplayModeId = -1;
    int waitedDisplayW = 0;
    int waitedDisplayH = 0;
    int waitedBridgeGen = 0;
    int waitedSurfaceW = 0;
    int waitedSurfaceH = 0;
    bool waitedCompSynced = true;
    float waitedCompHz = 0.0f;
    int waitedCompModeId = -1;
    int waitedCompBridgeGen = 0;
    uint64_t begunFrameId = 0;
    XrTime begunPredictedDisplayTime = 0;
    XrTime begunPredictedDisplayPeriod = 0;
    PeriodSource begunPeriodSource = PeriodSource::WAITING_POLL;
    float begunDisplayHz = 0.0f;
    int begunDisplayModeId = -1;
    int begunDisplayW = 0;
    int begunDisplayH = 0;
    int begunBridgeGen = 0;
    int begunSurfaceW = 0;
    int begunSurfaceH = 0;
    bool begunCompSynced = true;
    float begunCompHz = 0.0f;
    int begunCompModeId = -1;
    int begunCompBridgeGen = 0;
    bool hasLoggedFrameTiming = false;
    PeriodSource lastLoggedPeriodSource = PeriodSource::WAITING_POLL;
    float lastLoggedDisplayHz = -1.0f;
    int lastLoggedModeId = -2;
    int lastLoggedBridgeGen = -1;
    int lastLoggedCompGen = -1;
    int lastLoggedCompModeId = -2;
    bool lastLoggedShouldRender = false;
    bool lastLoggedCompSynced = true;
    uint64_t discardedFrameCount = 0;
    uint64_t invalidCallCount = 0;
    uint64_t frameCounter = 0;
    XrTime lastPredictedDisplayTime = 0;
    XrTime lastWaitWakeTimeNs = 0;
    // D2-R2 / Task C: Per-displayTime view-locate record with pinned slots for the active begun & waited frames.
    // Non-pinned custom displayTime queries live in a bounded deque so they can NEVER evict the active frame.
    struct LocatedViewRecord {
        bool hasRecord = false;
        XrTime displayTime = 0;
        uint64_t scopeFrameId = 0;
        ViewLocateStatus status = ViewLocateStatus::NOT_LOCATED;
        XrViewStateFlags flags = 0;
        XrResult errorResult = XR_SUCCESS;
    };
    static constexpr size_t kMaxExtraLocatedViews = 8;
    LocatedViewRecord begunPinnedView{};
    LocatedViewRecord waitedPinnedView{};
    std::deque<LocatedViewRecord> locatedViewsHistory;
    uint64_t emptyFrameCount = 0;
    uint64_t stereoFrameCount = 0;

    // Owned child handles
    std::vector<PulsarSpace*> spaces;
    std::vector<PulsarSwapchain*> swapchains;
    std::set<PulsarActionSet*> attachedActionSets;

    // Compositor backend
#ifdef XR_USE_GRAPHICS_API_VULKAN
    class VulkanCompositor* vulkan = nullptr; // owned by compositor
#endif
    std::unique_ptr<ICompositor> compositor;

    struct SyncedHandInput {
        bool live = false;
        int32_t state = 0;
        XrPosef aimPose{{0, 0, 0, 1}, {0, 0, 0}};
        bool hasInput = false;
        uint32_t buttons = 0;
        uint32_t prevButtons = 0;
        bool buttonsChanged = false;
        XrTime buttonsLastChangeTime = 0;
        float stickX = 0.0f;
        float stickY = 0.0f;
        float prevStickX = 0.0f;
        float prevStickY = 0.0f;
        bool stickChanged = false;
        XrTime stickLastChangeTime = 0;
    };
    struct SyncedBoolState {
        bool valid = false;
        bool current = false;
        bool prev = false;
        bool changed = false;
        XrTime lastChangeTime = 0;
    };
    struct SyncedFloatState {
        bool valid = false;
        float current = 0;
        bool changed = false;
        XrTime lastChangeTime = 0;
        void update(bool active, float value, XrTime now) {
            changed = valid && active && current != value;
            if (!active) lastChangeTime = 0;
            else if (!valid || changed) lastChangeTime = now;
            valid = active;
            current = active ? value : 0;
        }
    };
    struct SyncedVec2State {
        bool valid = false;
        XrVector2f current{0.0f, 0.0f};
        XrVector2f prev{0.0f, 0.0f};
        bool changed = false;
        XrTime lastChangeTime = 0;
    };
    bool hasSyncedTracking = false;
    bool hasSyncedTrackingEpoch = false;
    uint64_t syncedTrackingEpoch = 0;
    bool syncedFocused = false;
    std::vector<std::pair<PulsarActionSet*, XrPath>> activeSyncFilters;
    std::map<std::pair<PulsarAction*, int>, SyncedBoolState> syncedBoolStates;
    std::map<std::pair<PulsarAction*, int>, SyncedVec2State> syncedVec2States;
    std::map<PulsarAction*, SyncedBoolState> syncedCombinedBoolStates;
    std::map<PulsarAction*, SyncedVec2State> syncedCombinedVec2States;
    std::map<std::pair<PulsarAction*, int>, SyncedFloatState> syncedFloatStates;
    std::map<PulsarAction*, SyncedFloatState> syncedCombinedFloatStates;
    SyncedHandInput syncedHands[2]{};
};

enum class FenceWaitResult {
    SIGNALED = 0,
    TIMEOUT = 1,
    FAILED = 2,
};

// Host-test injection hooks (no-op on Android)
#ifdef PULSAR_HOST_TEST
using HostBridgeFactory = std::unique_ptr<IDisplayBridge>(*)();
using HostCompositorFactory = std::unique_ptr<ICompositor>(*)();

struct HostFenceOps {
    void* (*createFence)() = nullptr;
    void (*deleteFence)(void* fence) = nullptr;
    FenceWaitResult (*waitFence)(void* fence, int64_t timeoutNs) = nullptr;
};

struct HostTexOps {
    uint32_t (*createTexture)(uint32_t index) = nullptr;  // returns 0 on simulated allocation failure
    void (*deleteTexture)(uint32_t texId) = nullptr;
};

class ITrackingProvider;

void SetHostTestFactories(HostBridgeFactory bridgeFactory, HostCompositorFactory compFactory);
void SetHostFenceOps(const HostFenceOps* ops);
void SetHostTexOps(const HostTexOps* ops);
void SetHostTrackingProvider(ITrackingProvider* provider);
void SetHostTrackingNowNs(int64_t nowNs);
void SetHostTestButtonBitBinding(const std::string& path, uint32_t mask);
void ResetHostTestState();
#endif

}  // namespace pulsar_xr
