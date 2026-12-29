#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <time.h>

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <jni.h>
#include <unistd.h>
#ifndef XR_USE_PLATFORM_ANDROID
#define XR_USE_PLATFORM_ANDROID 1
#endif
#ifndef XR_USE_GRAPHICS_API_OPENGL_ES
#define XR_USE_GRAPHICS_API_OPENGL_ES 1
#endif
#else
#ifndef GL_RGBA8
#define GL_RGBA8 0x8058
#endif
#ifndef GL_SRGB8_ALPHA8
#define GL_SRGB8_ALPHA8 0x8C43
#endif
#endif

#include <openxr/openxr.h>
#include <openxr/openxr_loader_negotiation.h>
#ifdef PULSAR_HOST_TEST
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
#include "cv10_optics_xr.h"
#include "gles_compositor.h"
#include "pulsar_log.h"
#include "runtime_state.h"
#ifdef XR_USE_GRAPHICS_API_VULKAN
#include "vulkan_backend.h"
#endif

#include "xr_math.h"
#include "plsr_tracker.h"

namespace pulsar_xr {
namespace {

constexpr const char* kRuntimeName = "PULSAR-OpenXR";
constexpr XrVersion kRuntimeVersion = XR_MAKE_VERSION(0, 1, 0);
constexpr XrVersion kSupportedApiMin = XR_MAKE_VERSION(1, 0, 0);
constexpr XrVersion kSupportedApiMax = XR_API_VERSION_1_1;
#ifndef PULSAR_XR01_ONLY
constexpr XrVersion kMinGlesVersion = XR_MAKE_VERSION(3, 0, 0);
constexpr XrVersion kMaxGlesVersion = XR_MAKE_VERSION(3, 2, 0);
#endif

std::mutex g_globalMu;
uint64_t g_liveInstances = 0;

#ifdef PULSAR_HOST_TEST
HostBridgeFactory g_hostBridgeFactory = nullptr;
HostCompositorFactory g_hostCompFactory = nullptr;
HostFenceOps g_hostFenceOps{};
HostTexOps g_hostTexOps{};
ITrackingProvider* g_hostTracking = nullptr;
int64_t g_hostTrackingNowNs = 0;
std::map<std::string, uint32_t> g_hostButtonBitBindings;
uint32_t g_mockNextTexId = 100;
#else
[[maybe_unused]] ITrackingProvider* g_hostTracking = nullptr;
#endif

// PLSR v1 packs Par-CG012 trigger, squeeze and digital bits exactly as in PoseBridge.
[[maybe_unused]] static uint32_t buttonMask(const std::string& path, int hand) {
#ifdef PULSAR_HOST_TEST
    const auto test = g_hostButtonBitBindings.find(path);
    if (test != g_hostButtonBitBindings.end()) return test->second;
#endif
    const auto input = path.substr(std::strlen(hand ? "/user/hand/right/" : "/user/hand/left/"));
    if (input == "input/select/click" || input == "input/trigger/click" || input == "input/trigger/value")
        return 0x0000ffffu;
    if (input == "input/squeeze/click" || input == "input/squeeze/value") return 0x00ff0000u;
    if (input == "input/thumbstick/click") return 0x08000000u;
    if (input == "input/primary/click" || input == (hand ? "input/a/click" : "input/x/click")) return 0x20000000u;
    if (input == "input/secondary/click" || input == (hand ? "input/b/click" : "input/y/click")) return 0x10000000u;
    return 0;
}

[[maybe_unused]] static bool isActionActiveInSyncLocked(const PulsarSession* sess, const PulsarInstance* inst,
                                       const PulsarAction* act, int handIdx) {
    if (!sess || !inst || !act || handIdx < 0 || handIdx > 1) return false;
    const char* handStr = (handIdx == 0) ? "/user/hand/left" : "/user/hand/right";
    for (const auto& f : sess->activeSyncFilters) {
        if (f.first != act->actionSet) continue;
        if (f.second == XR_NULL_PATH) return true;
        auto it = inst->idToPath.find(f.second);
        if (it != inst->idToPath.end() && it->second == handStr) {
            return true;
        }
    }
    return false;
}

#ifndef PULSAR_XR01_ONLY
XrTime nowMonotonicNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<XrTime>(ts.tv_sec) * 1000000000LL + static_cast<XrTime>(ts.tv_nsec);
}

XrTime trackingNowNs() {
#ifdef PULSAR_HOST_TEST
    return g_hostTrackingNowNs;
#else
    return nowMonotonicNs();
#endif
}

void sleepUntilMonotonicNs(XrTime targetNs) {
#if defined(PULSAR_HOST_TEST)
    (void)targetNs;
#else
    struct timespec ts{};
    ts.tv_sec = static_cast<time_t>(targetNs / 1000000000LL);
    ts.tv_nsec = static_cast<long>(targetNs % 1000000000LL);
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr) == EINTR) {
    }
#endif
}
#endif

template <typename T, typename H>
T* castHandle(H h, uint64_t expectedMagic) {
    if (h == XR_NULL_HANDLE) return nullptr;
    auto* ptr = reinterpret_cast<T*>(h);
    if (ptr->magic != expectedMagic) return nullptr;
    return ptr;
}

template <typename OutT, typename InT>
void copyCString(OutT* dst, size_t dstCap, const InT* src) {
    if (!dst || dstCap == 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }
    std::strncpy(dst, src, dstCap - 1);
    dst[dstCap - 1] = '\0';
}

[[maybe_unused]] const XrBaseInStructure* findNextStruct(const void* next, XrStructureType targetType) {
    auto* cur = reinterpret_cast<const XrBaseInStructure*>(next);
    while (cur) {
        if (cur->type == targetType) return cur;
        cur = cur->next;
    }
    return nullptr;
}

#ifndef PULSAR_XR01_ONLY
const char* sessionStateName(XrSessionState s) {
    switch (s) {
        case XR_SESSION_STATE_UNKNOWN: return "UNKNOWN";
        case XR_SESSION_STATE_IDLE: return "IDLE";
        case XR_SESSION_STATE_READY: return "READY";
        case XR_SESSION_STATE_SYNCHRONIZED: return "SYNCHRONIZED";
        case XR_SESSION_STATE_VISIBLE: return "VISIBLE";
        case XR_SESSION_STATE_FOCUSED: return "FOCUSED";
        case XR_SESSION_STATE_STOPPING: return "STOPPING";
        case XR_SESSION_STATE_LOSS_PENDING: return "LOSS_PENDING";
        case XR_SESSION_STATE_EXITING: return "EXITING";
        default: return "INVALID";
    }
}

const char* refSpaceName(XrReferenceSpaceType t) {
    switch (t) {
        case XR_REFERENCE_SPACE_TYPE_VIEW: return "VIEW";
        case XR_REFERENCE_SPACE_TYPE_LOCAL: return "LOCAL";
        case XR_REFERENCE_SPACE_TYPE_STAGE: return "STAGE";
        case XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR: return "LOCAL_FLOOR";
        default: return "UNSUPPORTED";
    }
}

void enqueueSessionStateLocked(PulsarSession* sess, XrSessionState newState) {
    if (!sess) return;
    if (!sess->stateQueue.empty() && sess->stateQueue.back().state == newState) {
        return;
    }
    if (sess->stateQueue.empty() && sess->state == newState) {
        return;
    }
    sess->stateQueue.push_back(QueuedSessionState{newState, nowMonotonicNs()});
}

XrPosef referenceSpaceInStage(XrReferenceSpaceType type) {
    // Static graphics-test reference poses (TEST_POSE_ONLY, no live tracking).
    switch (type) {
        case XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR:
        case XR_REFERENCE_SPACE_TYPE_STAGE:
            return PoseIdentity();
        case XR_REFERENCE_SPACE_TYPE_LOCAL:
            // Nominal seated/standing eye height 1.60m above stage floor
            return XrPosef{QuatIdentity(), XrVector3f{0.0f, 1.60f, 0.0f}};
        case XR_REFERENCE_SPACE_TYPE_VIEW:
            // Static test head pose at LOCAL origin looking down -Z
            return XrPosef{QuatIdentity(), XrVector3f{0.0f, 1.60f, 0.0f}};
        default:
            return PoseIdentity();
    }
}

bool isValidOpenXrPathSyntax(const char* s) {
    if (!s || s[0] != '/' || std::strlen(s) >= XR_MAX_PATH_LENGTH) return false;
    return true;
}
#endif

// -----------------------------------------------------------------------------
// Supported extensions (strictly what is implemented)
// -----------------------------------------------------------------------------
struct ExtDef {
    const char* name;
    uint32_t version;
};

constexpr ExtDef kSupportedExtensions[] = {
#ifdef XR_USE_GRAPHICS_API_VULKAN
    {XR_KHR_VULKAN_ENABLE_EXTENSION_NAME, XR_KHR_vulkan_enable_SPEC_VERSION},
    {XR_KHR_VULKAN_ENABLE2_EXTENSION_NAME, XR_KHR_vulkan_enable2_SPEC_VERSION},
#endif

    {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME, XR_KHR_android_create_instance_SPEC_VERSION},
    {XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME, XR_KHR_opengl_es_enable_SPEC_VERSION},
    {XR_KHR_GENERIC_CONTROLLER_EXTENSION_NAME, XR_KHR_generic_controller_SPEC_VERSION},
    {XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME, XR_KHR_composition_layer_cylinder_SPEC_VERSION},
};

XrResult DestroySessionInternal(PulsarSession* sess);

// -----------------------------------------------------------------------------
// XR-01 Core Functions
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateApiLayerProperties(
    uint32_t propertyCapacityInput,
    uint32_t* propertyCountOutput,
    XrApiLayerProperties* /*properties*/) {
    if (!propertyCountOutput) return XR_ERROR_VALIDATION_FAILURE;
    *propertyCountOutput = 0;
    (void)propertyCapacityInput;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateInstanceExtensionProperties(
    const char* layerName,
    uint32_t propertyCapacityInput,
    uint32_t* propertyCountOutput,
    XrExtensionProperties* properties) {
    if (!propertyCountOutput) return XR_ERROR_VALIDATION_FAILURE;
    if (layerName != nullptr && layerName[0] != '\0') {
        return XR_ERROR_API_LAYER_NOT_PRESENT;
    }

    const uint32_t count = static_cast<uint32_t>(std::size(kSupportedExtensions));
    *propertyCountOutput = count;
    if (propertyCapacityInput == 0) {
        return XR_SUCCESS;
    }
    if (propertyCapacityInput < count || !properties) {
        return XR_ERROR_SIZE_INSUFFICIENT;
    }

    for (uint32_t i = 0; i < count; ++i) {
        if (properties[i].type != XR_TYPE_EXTENSION_PROPERTIES) {
            return XR_ERROR_VALIDATION_FAILURE;
        }
        copyCString(properties[i].extensionName, XR_MAX_EXTENSION_NAME_SIZE, kSupportedExtensions[i].name);
        properties[i].extensionVersion = kSupportedExtensions[i].version;
    }
    PX_LOGI("[XR-01] xrEnumerateInstanceExtensionProperties -> %u extensions", count);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateInstance(
    const XrInstanceCreateInfo* createInfo,
    XrInstance* instance) {
    if (!createInfo || !instance || createInfo->type != XR_TYPE_INSTANCE_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    *instance = XR_NULL_HANDLE;

    const XrVersion apiVer = createInfo->applicationInfo.apiVersion;
    const uint16_t reqMajor = XR_VERSION_MAJOR(apiVer);
    const uint16_t reqMinor = XR_VERSION_MINOR(apiVer);
    if (reqMajor != 1 || reqMinor > 1) {
        PX_LOGE("[XR-01] xrCreateInstance rejected unsupported apiVersion=%u.%u.%u",
                reqMajor, reqMinor, XR_VERSION_PATCH(apiVer));
        return XR_ERROR_API_VERSION_UNSUPPORTED;
    }

    if (createInfo->enabledApiLayerCount > 0) {
        return XR_ERROR_API_LAYER_NOT_PRESENT;
    }

    bool enableAndroid = false;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    bool vk1 = false, vk2 = false;
#endif
    bool enableGles = false;
    bool enableGeneric = false;
    bool enableCylinder = false;
    std::string extLog;
    for (uint32_t i = 0; i < createInfo->enabledExtensionCount; ++i) {
        const char* name = createInfo->enabledExtensionNames ? createInfo->enabledExtensionNames[i] : nullptr;
        if (!name) return XR_ERROR_VALIDATION_FAILURE;
        if (std::strcmp(name, XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) == 0) {
            enableAndroid = true;
        } else if (std::strcmp(name, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME) == 0) {
            enableGles = true;
#ifdef XR_USE_GRAPHICS_API_VULKAN
        } else if (!strcmp(name, XR_KHR_VULKAN_ENABLE_EXTENSION_NAME)) {
            vk1 = true;
        } else if (!strcmp(name, XR_KHR_VULKAN_ENABLE2_EXTENSION_NAME)) {
            vk2 = true;
#endif
        } else if (std::strcmp(name, XR_KHR_GENERIC_CONTROLLER_EXTENSION_NAME) == 0) {
            enableGeneric = true;
        } else if (std::strcmp(name, XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME) == 0) {
            enableCylinder = true;
        } else {
            PX_LOGE("[XR-01] xrCreateInstance rejected unsupported extension: %s", name);
            return XR_ERROR_EXTENSION_NOT_PRESENT;
        }
        if (!extLog.empty()) extLog += ", ";
        extLog += name;
    }

    auto inst = std::make_unique<PulsarInstance>();
    inst->extAndroidCreateInstance = enableAndroid;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    inst->vk1 = vk1;
    inst->vk2 = vk2;
#endif
    inst->extOpenGlEsEnable = enableGles;
    inst->extGenericController = enableGeneric;
    inst->extCylinder = enableCylinder;
    inst->requestedApiVersion = apiVer;
    inst->appName = createInfo->applicationInfo.applicationName;
    inst->engineName = createInfo->applicationInfo.engineName;

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    if (enableAndroid) {
        auto* androidInfo = reinterpret_cast<const XrInstanceCreateInfoAndroidKHR*>(
            findNextStruct(createInfo->next, XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR));
        if (!androidInfo || !androidInfo->applicationVM || !androidInfo->applicationActivity) {
            PX_LOGE("[XR-01] Missing XrInstanceCreateInfoAndroidKHR fields");
            return XR_ERROR_VALIDATION_FAILURE;
        }
        inst->javaVM = reinterpret_cast<JavaVM*>(androidInfo->applicationVM);
        JNIEnv* env = nullptr;
        bool attached = false;
        jint rc = inst->javaVM->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if (inst->javaVM->AttachCurrentThread(&env, nullptr) == JNI_OK) {
                attached = true;
            }
        }
        if (!env) {
            PX_LOGE("[XR-01] Failed to acquire JNIEnv from applicationVM");
            return XR_ERROR_INITIALIZATION_FAILED;
        }
        inst->activityGlobalRef = env->NewGlobalRef(reinterpret_cast<jobject>(androidInfo->applicationActivity));
        if (attached) {
            inst->javaVM->DetachCurrentThread();
        }
        inst->displayBridge = CreateAndroidDisplayBridge(inst->javaVM, inst->activityGlobalRef);
    }
#elif defined(PULSAR_HOST_TEST)
    if (g_hostBridgeFactory) {
        inst->displayBridge = g_hostBridgeFactory();
    }
#endif

    // Identify the client and pose transport without requesting a session.
    if (inst->displayBridge) {
        inst->probeSummary = inst->displayBridge->probeClientEnvironment();
        PX_LOGI("[PROBE] Client environment: %s", inst->probeSummary.c_str());
    }

    {
        std::lock_guard<std::mutex> lk(g_globalMu);
        g_liveInstances++;
    }

    PulsarInstance* raw = inst.release();
    *instance = reinterpret_cast<XrInstance>(raw);
    PX_LOGI("[XR-01] xrCreateInstance SUCCESS instance=%p app=\"%s\" api=%u.%u.%u exts=[%s]",
            raw, raw->appName.c_str(), reqMajor, reqMinor, XR_VERSION_PATCH(apiVer), extLog.c_str());
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroyInstance(XrInstance instance) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;

    if (inst->activeSession) {
        PX_LOGW("[XR-01] xrDestroyInstance called while session still live; cleaning up");
        DestroySessionInternal(inst->activeSession);
    }

    for (auto* as : inst->actionSets) {
        for (auto* act : as->actions) {
            act->magic = 0;
            delete act;
        }
        as->magic = 0;
        delete as;
    }
    inst->actionSets.clear();

    inst->displayBridge.reset();

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    if (inst->javaVM && inst->activityGlobalRef) {
        JNIEnv* env = nullptr;
        bool attached = false;
        jint rc = inst->javaVM->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED && inst->javaVM->AttachCurrentThread(&env, nullptr) == JNI_OK) {
            attached = true;
        }
        if (env) {
            env->DeleteGlobalRef(inst->activityGlobalRef);
        }
        if (attached) {
            inst->javaVM->DetachCurrentThread();
        }
        inst->activityGlobalRef = nullptr;
    }
#endif

    inst->magic = 0;
    delete inst;
    {
        std::lock_guard<std::mutex> lk(g_globalMu);
        if (g_liveInstances > 0) g_liveInstances--;
    }
    PX_LOGI("[XR-01] xrDestroyInstance complete");
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetInstanceProperties(
    XrInstance instance,
    XrInstanceProperties* instanceProperties) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!instanceProperties || instanceProperties->type != XR_TYPE_INSTANCE_PROPERTIES) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    instanceProperties->runtimeVersion = kRuntimeVersion;
    // P5M gates its KHR simple_controller action setup on this substring
    // before suggesting any bindings. Keep our actual runtime identity.
    const char* name = inst->appName == "P5M" ?
        "PULSAR-OpenXR (Monado Simple Controller compatible)" : kRuntimeName;
    copyCString(instanceProperties->runtimeName, XR_MAX_RUNTIME_NAME_SIZE, name);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetSystem(
    XrInstance instance,
    const XrSystemGetInfo* getInfo,
    XrSystemId* systemId) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!getInfo || !systemId || getInfo->type != XR_TYPE_SYSTEM_GET_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (getInfo->formFactor != XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY) {
        PX_LOGW("[XR-01] xrGetSystem formFactor=%d not supported", static_cast<int>(getInfo->formFactor));
        return XR_ERROR_FORM_FACTOR_UNSUPPORTED;
    }
    *systemId = kSystemIdHmd;
    PX_LOGI("[XR-01] xrGetSystem SUCCESS formFactor=HMD systemId=%llu",
            static_cast<unsigned long long>(*systemId));
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetSystemProperties(
    XrInstance instance,
    XrSystemId systemId,
    XrSystemProperties* properties) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!properties || properties->type != XR_TYPE_SYSTEM_PROPERTIES) {
        return XR_ERROR_VALIDATION_FAILURE;
    }

    properties->systemId = kSystemIdHmd;
    properties->vendorId = 0x504C5352;  // 'PLSR' prototype ID
    copyCString(properties->systemName, XR_MAX_SYSTEM_NAME_SIZE,
                "PULSAR CV10");
    properties->graphicsProperties.maxSwapchainImageWidth = Cv10OpticalParams::kMaxSwapchainWidth;
    properties->graphicsProperties.maxSwapchainImageHeight = Cv10OpticalParams::kMaxEyeHeight;
    properties->graphicsProperties.maxLayerCount = kMaxPanels;
    // System capabilities are queried before xrCreateSession connects PLSR.
    // Per-frame validity is reported separately by xrLocateViews.
#if defined(__ANDROID__) && !defined(PULSAR_XR01_ONLY)
    properties->trackingProperties.orientationTracking = XR_TRUE;
    properties->trackingProperties.positionTracking = XR_TRUE;
#else
    properties->trackingProperties.orientationTracking = XR_FALSE;
    properties->trackingProperties.positionTracking = XR_FALSE;
#endif
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateViewConfigurations(
    XrInstance instance,
    XrSystemId systemId,
    uint32_t viewConfigurationTypeCapacityInput,
    uint32_t* viewConfigurationTypeCountOutput,
    XrViewConfigurationType* viewConfigurationTypes) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!viewConfigurationTypeCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    *viewConfigurationTypeCountOutput = 1;
    if (viewConfigurationTypeCapacityInput == 0) return XR_SUCCESS;
    if (viewConfigurationTypeCapacityInput < 1 || !viewConfigurationTypes) {
        return XR_ERROR_SIZE_INSUFFICIENT;
    }
    viewConfigurationTypes[0] = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetViewConfigurationProperties(
    XrInstance instance,
    XrSystemId systemId,
    XrViewConfigurationType viewConfigurationType,
    XrViewConfigurationProperties* configurationProperties) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (viewConfigurationType != XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO) {
        return XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED;
    }
    if (!configurationProperties || configurationProperties->type != XR_TYPE_VIEW_CONFIGURATION_PROPERTIES) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    configurationProperties->viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    configurationProperties->fovMutable = XR_FALSE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateViewConfigurationViews(
    XrInstance instance,
    XrSystemId systemId,
    XrViewConfigurationType viewConfigurationType,
    uint32_t viewCapacityInput,
    uint32_t* viewCountOutput,
    XrViewConfigurationView* views) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (viewConfigurationType != XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO) {
        return XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED;
    }
    if (!viewCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    *viewCountOutput = 2;
    if (viewCapacityInput == 0) return XR_SUCCESS;
    if (viewCapacityInput < 2 || !views) return XR_ERROR_SIZE_INSUFFICIENT;

    for (uint32_t i = 0; i < 2; ++i) {
        if (views[i].type != XR_TYPE_VIEW_CONFIGURATION_VIEW) {
            return XR_ERROR_VALIDATION_FAILURE;
        }
        views[i].recommendedImageRectWidth = Cv10OpticalParams::kRenderWidth;
        views[i].maxImageRectWidth = Cv10OpticalParams::kMaxEyeWidth;
        views[i].recommendedImageRectHeight = Cv10OpticalParams::kRenderHeight;
        views[i].maxImageRectHeight = Cv10OpticalParams::kMaxEyeHeight;
        views[i].recommendedSwapchainSampleCount = 1;
        views[i].maxSwapchainSampleCount = 1;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateEnvironmentBlendModes(
    XrInstance instance,
    XrSystemId systemId,
    XrViewConfigurationType viewConfigurationType,
    uint32_t environmentBlendModeCapacityInput,
    uint32_t* environmentBlendModeCountOutput,
    XrEnvironmentBlendMode* environmentBlendModes) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (viewConfigurationType != XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO) {
        return XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED;
    }
    if (!environmentBlendModeCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    *environmentBlendModeCountOutput = 1;
    if (environmentBlendModeCapacityInput == 0) return XR_SUCCESS;
    if (environmentBlendModeCapacityInput < 1 || !environmentBlendModes) {
        return XR_ERROR_SIZE_INSUFFICIENT;
    }
    environmentBlendModes[0] = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrResultToString(
    XrInstance /*instance*/,
    XrResult value,
    char buffer[XR_MAX_RESULT_STRING_SIZE]) {
    if (!buffer) return XR_ERROR_VALIDATION_FAILURE;
    const char* s = nullptr;
    switch (value) {
        case XR_SUCCESS: s = "XR_SUCCESS"; break;
        case XR_TIMEOUT_EXPIRED: s = "XR_TIMEOUT_EXPIRED"; break;
        case XR_SESSION_LOSS_PENDING: s = "XR_SESSION_LOSS_PENDING"; break;
        case XR_EVENT_UNAVAILABLE: s = "XR_EVENT_UNAVAILABLE"; break;
        case XR_SPACE_BOUNDS_UNAVAILABLE: s = "XR_SPACE_BOUNDS_UNAVAILABLE"; break;
        case XR_SESSION_NOT_FOCUSED: s = "XR_SESSION_NOT_FOCUSED"; break;
        case XR_FRAME_DISCARDED: s = "XR_FRAME_DISCARDED"; break;
        case XR_ERROR_VALIDATION_FAILURE: s = "XR_ERROR_VALIDATION_FAILURE"; break;
        case XR_ERROR_RUNTIME_FAILURE: s = "XR_ERROR_RUNTIME_FAILURE"; break;
        case XR_ERROR_OUT_OF_MEMORY: s = "XR_ERROR_OUT_OF_MEMORY"; break;
        case XR_ERROR_API_VERSION_UNSUPPORTED: s = "XR_ERROR_API_VERSION_UNSUPPORTED"; break;
        case XR_ERROR_INITIALIZATION_FAILED: s = "XR_ERROR_INITIALIZATION_FAILED"; break;
        case XR_ERROR_FUNCTION_UNSUPPORTED: s = "XR_ERROR_FUNCTION_UNSUPPORTED"; break;
        case XR_ERROR_HANDLE_INVALID: s = "XR_ERROR_HANDLE_INVALID"; break;
        case XR_ERROR_SYSTEM_INVALID: s = "XR_ERROR_SYSTEM_INVALID"; break;
        case XR_ERROR_FORM_FACTOR_UNSUPPORTED: s = "XR_ERROR_FORM_FACTOR_UNSUPPORTED"; break;
        case XR_ERROR_EXTENSION_NOT_PRESENT: s = "XR_ERROR_EXTENSION_NOT_PRESENT"; break;
        case XR_ERROR_API_LAYER_NOT_PRESENT: s = "XR_ERROR_API_LAYER_NOT_PRESENT"; break;
        case XR_ERROR_SIZE_INSUFFICIENT: s = "XR_ERROR_SIZE_INSUFFICIENT"; break;
        case XR_ERROR_LIMIT_REACHED: s = "XR_ERROR_LIMIT_REACHED"; break;
        case XR_ERROR_CALL_ORDER_INVALID: s = "XR_ERROR_CALL_ORDER_INVALID"; break;
        case XR_ERROR_SESSION_NOT_RUNNING: s = "XR_ERROR_SESSION_NOT_RUNNING"; break;
        case XR_ERROR_SESSION_RUNNING: s = "XR_ERROR_SESSION_RUNNING"; break;
        case XR_ERROR_SESSION_NOT_READY: s = "XR_ERROR_SESSION_NOT_READY"; break;
        case XR_ERROR_SESSION_NOT_STOPPING: s = "XR_ERROR_SESSION_NOT_STOPPING"; break;
        case XR_ERROR_SESSION_LOST: s = "XR_ERROR_SESSION_LOST"; break;
        case XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED: s = "XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED"; break;
        case XR_ERROR_SWAPCHAIN_RECT_INVALID: s = "XR_ERROR_SWAPCHAIN_RECT_INVALID"; break;
        case XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED: s = "XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED"; break;
        case XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED: s = "XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED"; break;
        case XR_ERROR_REFERENCE_SPACE_UNSUPPORTED: s = "XR_ERROR_REFERENCE_SPACE_UNSUPPORTED"; break;
        case XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING: s = "XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING"; break;
        case XR_ERROR_PATH_INVALID: s = "XR_ERROR_PATH_INVALID"; break;
        case XR_ERROR_PATH_FORMAT_INVALID: s = "XR_ERROR_PATH_FORMAT_INVALID"; break;
        case XR_ERROR_PATH_UNSUPPORTED: s = "XR_ERROR_PATH_UNSUPPORTED"; break;
        case XR_ERROR_NAME_DUPLICATED: s = "XR_ERROR_NAME_DUPLICATED"; break;
        case XR_ERROR_NAME_INVALID: s = "XR_ERROR_NAME_INVALID"; break;
        case XR_ERROR_ACTIONSET_NOT_ATTACHED: s = "XR_ERROR_ACTIONSET_NOT_ATTACHED"; break;
        case XR_ERROR_ACTIONSETS_ALREADY_ATTACHED: s = "XR_ERROR_ACTIONSETS_ALREADY_ATTACHED"; break;
        case XR_ERROR_LOCALIZED_NAME_DUPLICATED: s = "XR_ERROR_LOCALIZED_NAME_DUPLICATED"; break;
        case XR_ERROR_LOCALIZED_NAME_INVALID: s = "XR_ERROR_LOCALIZED_NAME_INVALID"; break;
        case XR_ERROR_LAYER_INVALID: s = "XR_ERROR_LAYER_INVALID"; break;
        case XR_ERROR_LAYER_LIMIT_EXCEEDED: s = "XR_ERROR_LAYER_LIMIT_EXCEEDED"; break;
        case XR_ERROR_TIME_INVALID: s = "XR_ERROR_TIME_INVALID"; break;
        case XR_ERROR_POSE_INVALID: s = "XR_ERROR_POSE_INVALID"; break;
        case XR_ERROR_ACTION_TYPE_MISMATCH: s = "XR_ERROR_ACTION_TYPE_MISMATCH"; break;
        default: break;
    }
    if (s) {
        copyCString(buffer, XR_MAX_RESULT_STRING_SIZE, s);
    } else {
        std::snprintf(buffer, XR_MAX_RESULT_STRING_SIZE, "XR_UNKNOWN_RESULT_%d", static_cast<int>(value));
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrStructureTypeToString(
    XrInstance /*instance*/,
    XrStructureType value,
    char buffer[XR_MAX_STRUCTURE_NAME_SIZE]) {
    if (!buffer) return XR_ERROR_VALIDATION_FAILURE;
    std::snprintf(buffer, XR_MAX_STRUCTURE_NAME_SIZE, "XR_TYPE_UNKNOWN_%d", static_cast<int>(value));
    return XR_SUCCESS;
}

// -----------------------------------------------------------------------------
// XR-02 Functions (or explicit XR-01-only unsupported stubs)
// -----------------------------------------------------------------------------

#ifdef PULSAR_XR01_ONLY

XRAPI_ATTR XrResult XRAPI_CALL px_xr01_stub_glesReq(
    XrInstance /*instance*/,
    XrSystemId /*systemId*/,
    XrGraphicsRequirementsOpenGLESKHR* /*reqs*/) {
    PX_LOGW("[XR-01] First unimplemented graphics call: xrGetOpenGLESGraphicsRequirementsKHR -> XR_ERROR_FUNCTION_UNSUPPORTED");
    return XR_ERROR_FUNCTION_UNSUPPORTED;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xr01_stub_createSession(
    XrInstance /*instance*/,
    const XrSessionCreateInfo* /*createInfo*/,
    XrSession* /*session*/) {
    PX_LOGW("[XR-01] Unimplemented call: xrCreateSession -> XR_ERROR_FUNCTION_UNSUPPORTED");
    return XR_ERROR_FUNCTION_UNSUPPORTED;
}

XrResult DestroySessionInternal(PulsarSession* /*sess*/) {
    return XR_SUCCESS;
}

#else  // Full XR-01 + XR-02

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetOpenGLESGraphicsRequirementsKHR(
    XrInstance instance,
    XrSystemId systemId,
    XrGraphicsRequirementsOpenGLESKHR* graphicsRequirements) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
    if (!inst->extOpenGlEsEnable) return XR_ERROR_FUNCTION_UNSUPPORTED;
    if (!graphicsRequirements || graphicsRequirements->type != XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    graphicsRequirements->minApiVersionSupported = kMinGlesVersion;
    graphicsRequirements->maxApiVersionSupported = kMaxGlesVersion;
    inst->graphicsRequirementsQueried = true;
    PX_LOGI("[XR-02] xrGetOpenGLESGraphicsRequirementsKHR -> min=3.0 max=3.2");
    return XR_SUCCESS;
}

#ifdef XR_USE_GRAPHICS_API_VULKAN
#include "vulkan_graphics.h"
#endif
static void deleteFenceSafe(void*& fencePtr) {
    if (!fencePtr) return;
    void* f = fencePtr;
    fencePtr = nullptr;
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    if (eglGetCurrentContext() != EGL_NO_CONTEXT) {
        glDeleteSync(reinterpret_cast<GLsync>(f));
    }
#elif defined(PULSAR_HOST_TEST)
    if (g_hostFenceOps.deleteFence) {
        g_hostFenceOps.deleteFence(f);
    }
#endif
}

static bool containsSpace(const PulsarSession* sess, const PulsarSpace* sp) {
    if (!sess || !sp) return false;
    return std::find(sess->spaces.begin(), sess->spaces.end(), sp) != sess->spaces.end();
}

static bool containsSwapchain(const PulsarSession* sess, const PulsarSwapchain* sc) {
    if (!sess || !sc) return false;
    return std::find(sess->swapchains.begin(), sess->swapchains.end(), sc) != sess->swapchains.end();
}

static bool isValidFov(const XrFovf& fov) {
    return std::isfinite(fov.angleLeft) && std::isfinite(fov.angleRight) &&
           std::isfinite(fov.angleDown) && std::isfinite(fov.angleUp) &&
           fov.angleLeft < fov.angleRight && fov.angleDown < fov.angleUp;
}

static XrSessionState effectiveSessionStateLocked(const PulsarSession* sess) {
    return sess->stateQueue.empty() ? sess->state : sess->stateQueue.back().state;
}

static void queryOutputState(PulsarSession* sess, DisplayState& outDs,
                             bool& outReady, bool& outFailed, std::string& outErr) {
    outReady = false;
    outFailed = false;
    outErr.clear();

    if (sess->instance && sess->instance->displayBridge) {
        outDs = sess->instance->displayBridge->pollState(0);
        if (outDs.window) {
            sess->instance->displayBridge->releaseWindow(outDs.window);
            outDs.window = nullptr;
        }
    } else {
        outDs = DisplayState{};
        outDs.fatalError = "DisplayBridge missing";
    }

    if (!outDs.fatalError.empty()) {
        outFailed = true;
        outErr = outDs.fatalError;
        return;
    }

    if (!sess->compositor) {
        outFailed = true;
        outErr = "Compositor missing";
        return;
    }

    std::string compErr;
    const OutputStatus st = sess->compositor->getOutputStatus(&compErr);
    if (st == OutputStatus::FAILED) {
        outFailed = true;
        outErr = compErr.empty() ? "Compositor reported OutputStatus::FAILED" : compErr;
        return;
    }
    outReady = (st == OutputStatus::READY) && (outDs.hasSurface || outDs.modeSnapshotFailed);
}

void destroySwapchainInternal(PulsarSwapchain* sc) {
    if (!sc) return;
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    std::vector<GLuint> textures;
    for (size_t i = 0; i < sc->images.size(); ++i) {
        deleteFenceSafe(sc->images[i].writeDoneFence);
        if (sc->syncState && i < sc->syncState->slots.size()) {
            std::lock_guard<std::mutex> slk(sc->syncState->slots[i].mu);
            deleteFenceSafe(sc->syncState->slots[i].readDoneFence);
        }
        if (sc->images[i].glTexture != 0) {
            textures.push_back(sc->images[i].glTexture);
            sc->images[i].glTexture = 0;
        }
    }
    if (!textures.empty() && eglGetCurrentContext() != EGL_NO_CONTEXT) {
        glDeleteTextures(static_cast<GLsizei>(textures.size()), textures.data());
    }
#elif defined(PULSAR_HOST_TEST)
    for (size_t i = 0; i < sc->images.size(); ++i) {
        deleteFenceSafe(sc->images[i].writeDoneFence);
        if (sc->syncState && i < sc->syncState->slots.size()) {
            std::lock_guard<std::mutex> slk(sc->syncState->slots[i].mu);
            deleteFenceSafe(sc->syncState->slots[i].readDoneFence);
        }
        if (sc->images[i].glTexture != 0) {
            if (g_hostTexOps.deleteTexture) {
                g_hostTexOps.deleteTexture(sc->images[i].glTexture);
            }
            sc->images[i].glTexture = 0;
        }
    }
#endif
    sc->images.clear();
    sc->magic = 0;
    delete sc;
}

XrResult DestroySessionInternal(PulsarSession* sess) {
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    PulsarInstance* inst = sess->instance;

    // Wake any blocked xrWaitFrame cleanly BEFORE tearing down compositor/swapchains.
    {
        std::lock_guard<std::mutex> fslk(sess->frameSyncMu);
        sess->frameSyncRunning = false;
        sess->canWaitFrameReturn = false;
    }
    sess->frameSyncCv.notify_all();

    if (sess->compositor) {
        // Shutdown FIRST so any pending or in-flight final frame settles before
        // logging cumulative session summary counts.
        sess->compositor->shutdown();
        CompositorStats st = sess->compositor->getStats();
        uint64_t discarded = 0;
        uint64_t invalidCalls = 0;
        {
            std::lock_guard<std::mutex> lk(sess->mu);
            discarded = sess->discardedFrameCount;
            invalidCalls = sess->invalidCallCount;
        }
        PX_LOGI("[XR-02] Session summary: status=%d surfGen=%d frames=%llu stereo=%llu empty=%llu "
                "replaced=%llu discarded=%llu invalidCalls=%llu droppedNoOut=%llu swapOk=%llu swapFail=%llu "
                "lastSwapUs=%lld histPres=f%llu(deltaUs=%lld from f%llu) histExpired=%llu presTs=%d firstErr=\"%s\"",
                static_cast<int>(st.outputStatus),
                st.surfaceGen,
                static_cast<unsigned long long>(st.submittedFrames),
                static_cast<unsigned long long>(st.stereoFrames),
                static_cast<unsigned long long>(st.emptyFrames),
                static_cast<unsigned long long>(st.replacedFrames),
                static_cast<unsigned long long>(discarded),
                static_cast<unsigned long long>(invalidCalls),
                static_cast<unsigned long long>(st.droppedNoOutputFrames),
                static_cast<unsigned long long>(st.swapOkCount),
                static_cast<unsigned long long>(st.swapFailCount),
                static_cast<long long>(st.lastSwapDurationUs),
                static_cast<unsigned long long>(st.lastHistPresentFrame),
                static_cast<long long>(st.lastPresentDeltaUs),
                static_cast<unsigned long long>(st.prevHistPresentFrame),
                static_cast<unsigned long long>(st.histExpiredMissing),
                st.presentTimestampsSupported ? 1 : 0,
                st.firstError.c_str());
        sess->compositor.reset();
    }

    if (inst && inst->displayBridge) {
#ifdef __ANDROID__
        g_hostTracking=nullptr;
#endif
        inst->displayBridge->detach();
    }

    for (auto* sc : sess->swapchains) {
        destroySwapchainInternal(sc);
    }
    sess->swapchains.clear();

    for (auto* sp : sess->spaces) {
        sp->magic = 0;
        delete sp;
    }
    sess->spaces.clear();

    if (inst) {
        std::lock_guard<std::mutex> lk(inst->mu);
        if (inst->activeSession == sess) {
            inst->activeSession = nullptr;
        }
    }

    sess->magic = 0;
    delete sess;
    PX_LOGI("[XR-02] xrDestroySession complete");
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateSession(
    XrInstance instance,
    const XrSessionCreateInfo* createInfo,
    XrSession* session) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !session || createInfo->type != XR_TYPE_SESSION_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    *session = XR_NULL_HANDLE;
    if (createInfo->systemId != kSystemIdHmd) return XR_ERROR_SYSTEM_INVALID;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    auto* bindingVk = reinterpret_cast<const XrGraphicsBindingVulkanKHR*>(
        findNextStruct(createInfo->next, XR_TYPE_GRAPHICS_BINDING_VULKAN_KHR));
    if (bindingVk) {
        if (!inst->vk1 && !inst->vk2) return XR_ERROR_EXTENSION_NOT_PRESENT;
        if (!inst->vkRequirementsQueried) return XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING;
        if (!bindingVk->device || !inst->physical || bindingVk->physicalDevice != inst->physical ||
            bindingVk->instance != inst->vkInstance ||
            (!inst->vk1 && bindingVk->device != inst->createdDevice) ||
            findNextStruct(createInfo->next, XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR))
            return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    } else
#endif
    {
        if (!inst->extOpenGlEsEnable) return XR_ERROR_EXTENSION_NOT_PRESENT;
        if (!inst->graphicsRequirementsQueried) {
            PX_LOGE("[XR-02] xrCreateSession called before xrGetOpenGLESGraphicsRequirementsKHR");
            return XR_ERROR_GRAPHICS_REQUIREMENTS_CALL_MISSING;
        }
    }
    if (inst->activeSession != nullptr) {
        return XR_ERROR_LIMIT_REACHED;
    }

    auto sess = std::make_unique<PulsarSession>();
    sess->instance = inst;
    sess->systemId = kSystemIdHmd;
    sess->state = XR_SESSION_STATE_IDLE;

    if (!inst->displayBridge) {
        PX_LOGE("[XR-02] xrCreateSession FAILED: DisplayBridge unavailable");
        return XR_ERROR_INITIALIZATION_FAILED;
    }

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    auto* binding = reinterpret_cast<const XrGraphicsBindingOpenGLESAndroidKHR*>(
        findNextStruct(createInfo->next, XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR));
    if (!bindingVk && (!binding || binding->display == EGL_NO_DISPLAY || binding->context == EGL_NO_CONTEXT)) {
        PX_LOGE("[XR-02] Invalid XrGraphicsBindingOpenGLESAndroidKHR");
        return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    }
    if (binding) PX_LOGI("[XR-02] xrCreateSession binding display=%p config=%p context=%p",
            binding->display, binding->config, binding->context);

    if (!inst->displayBridge->attach()) {
        PX_LOGE("[XR-02] xrCreateSession FAILED: DisplayBridge attach failed");
        return XR_ERROR_INITIALIZATION_FAILED;
    }

    if (bindingVk) {
        auto comp = CreateVulkanCompositor(*bindingVk);
        sess->vulkan = comp.get();
        sess->compositor = std::move(comp);
    } else {
        sess->compositor = CreateGlesCompositor(binding->display, binding->config, binding->context);
    }
    if (!sess->compositor || !sess->compositor->initialize(inst->displayBridge.get())) {
        std::string err;
        if (sess->compositor) sess->compositor->getOutputStatus(&err);
        sess->compositor.reset();
        inst->displayBridge->detach();
        PX_LOGE("[XR-02] Compositor initialization FAILED: %s", err.c_str());
        return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    }
    if(!inst->displayBridge->startTracking()){
        sess->compositor.reset();
        inst->displayBridge->detach();
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    g_hostTracking=AndroidTrackingProvider();
#elif defined(PULSAR_HOST_TEST)
    if (!inst->displayBridge->attach()) {
        PX_LOGE("[XR-02] xrCreateSession FAILED: DisplayBridge attach failed");
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    if (g_hostCompFactory) {
        sess->compositor = g_hostCompFactory();
        if (!sess->compositor || !sess->compositor->initialize(inst->displayBridge.get())) {
            std::string err;
            if (sess->compositor) sess->compositor->getOutputStatus(&err);
            sess->compositor.reset();
            inst->displayBridge->detach();
            PX_LOGE("[XR-02] GlesCompositor initialization FAILED: %s", err.c_str());
            return XR_ERROR_GRAPHICS_DEVICE_INVALID;
        }
    } else {
        inst->displayBridge->detach();
        PX_LOGE("[XR-02] xrCreateSession FAILED: Compositor factory missing");
        return XR_ERROR_GRAPHICS_DEVICE_INVALID;
    }
#endif

    enqueueSessionStateLocked(sess.get(), XR_SESSION_STATE_READY);

    PulsarSession* raw = sess.release();
    {
        std::lock_guard<std::mutex> lk(inst->mu);
        inst->activeSession = raw;
    }
    *session = reinterpret_cast<XrSession>(raw);
    PX_LOGI("[XR-02] xrCreateSession SUCCESS session=%p (queued IDLE->READY)", raw);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroySession(XrSession session) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    return DestroySessionInternal(sess);
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrBeginSession(
    XrSession session,
    const XrSessionBeginInfo* beginInfo) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!beginInfo || beginInfo->type != XR_TYPE_SESSION_BEGIN_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (beginInfo->primaryViewConfigurationType != XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO) {
        return XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED;
    }

    DisplayState ds;
    bool outputReady = false;
    bool outputFailed = false;
    std::string outErr;
    queryOutputState(sess, ds, outputReady, outputFailed, outErr);

    bool resumed = false;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (sess->sessionRunning) return XR_ERROR_SESSION_RUNNING;
        if (sess->state != XR_SESSION_STATE_READY) return XR_ERROR_SESSION_NOT_READY;

        if (outputFailed || sess->outputFailedHandled) {
            PX_LOGE("[XR-02] xrBeginSession rejected lost output: %s", outErr.c_str());
            return XR_ERROR_SESSION_LOST;
        }
        sess->activeViewConfig = beginInfo->primaryViewConfigurationType;
        sess->sessionRunning = true;
        sess->lifecycleStoppingHandled = false;
        sess->waitedFrameId = 0;
        sess->begunFrameId = 0;
        sess->lastWaitWakeTimeNs = 0;
        sess->begunPinnedView = {};
        sess->waitedPinnedView = {};
        sess->locatedViewsHistory.clear();
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);

        resumed = ds.activityResumed && !ds.activityStopping && !ds.activityDestroyed;
        if (resumed && outputReady) {
            enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
            enqueueSessionStateLocked(sess, XR_SESSION_STATE_FOCUSED);
        }
    }
    // Grant initial xrWaitFrame permit outside sess->mu (Monado oxr_frame_sync_begin_session pattern).
    {
        std::lock_guard<std::mutex> fslk(sess->frameSyncMu);
        sess->frameSyncRunning = true;
        sess->canWaitFrameReturn = true;
    }
    sess->frameSyncCv.notify_one();
    PX_LOGI("[XR-02] xrBeginSession SUCCESS (resumed=%d outputReady=%d outputFailed=%d)",
            resumed ? 1 : 0, outputReady ? 1 : 0, outputFailed ? 1 : 0);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEndSession(XrSession session) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;

    bool exitReq = false;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!sess->sessionRunning) {
            return XR_ERROR_SESSION_NOT_RUNNING;
        }
        if (sess->state != XR_SESSION_STATE_STOPPING) {
            return XR_ERROR_SESSION_NOT_STOPPING;
        }
        sess->sessionRunning = false;
        sess->waitedFrameId = 0;
        sess->begunFrameId = 0;
        sess->lastWaitWakeTimeNs = 0;
        sess->begunPinnedView = {};
        sess->waitedPinnedView = {};
        sess->locatedViewsHistory.clear();
        sess->hasSyncedTracking = false;
        sess->hasSyncedTrackingEpoch = false;
        sess->syncedTrackingEpoch = 0;
        sess->syncedFocused = false;
        sess->activeSyncFilters.clear();
        sess->syncedBoolStates.clear();
        sess->syncedFloatStates.clear();
        sess->syncedCombinedFloatStates.clear();
        sess->syncedVec2States.clear();
        sess->syncedCombinedBoolStates.clear();
        sess->syncedCombinedVec2States.clear();
        sess->syncedHands[0] = PulsarSession::SyncedHandInput{};
        sess->syncedHands[1] = PulsarSession::SyncedHandInput{};
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_IDLE);
        if (sess->exitRequested && !sess->exitingQueued) {
            sess->exitingQueued = true;
            enqueueSessionStateLocked(sess, XR_SESSION_STATE_EXITING);
        }
        if (sess->compositor) sess->compositor->stopReprojection();
        exitReq = sess->exitRequested;
    }
    // Wake any blocked xrWaitFrame outside sess->mu (Monado oxr_frame_sync_end_session pattern).
    {
        std::lock_guard<std::mutex> fslk(sess->frameSyncMu);
        sess->frameSyncRunning = false;
        sess->canWaitFrameReturn = false;
    }
    sess->frameSyncCv.notify_all();
    PX_LOGI("[XR-02] xrEndSession SUCCESS (exitRequested=%d)", exitReq ? 1 : 0);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrRequestExitSession(XrSession session) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;

    std::lock_guard<std::mutex> lk(sess->mu);
    if (!sess->sessionRunning) return XR_ERROR_SESSION_NOT_RUNNING;
    sess->exitRequested = true;
    const XrSessionState eff = effectiveSessionStateLocked(sess);
    if (eff == XR_SESSION_STATE_FOCUSED) {
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
    } else if (eff == XR_SESSION_STATE_VISIBLE) {
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
    } else if (eff == XR_SESSION_STATE_SYNCHRONIZED) {
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
    } else if (eff == XR_SESSION_STATE_READY) {
        enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
    }
    PX_LOGI("[XR-02] xrRequestExitSession queued shutdown from state=%s", sessionStateName(eff));
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrPollEvent(
    XrInstance instance,
    XrEventDataBuffer* eventData) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!eventData || eventData->type != XR_TYPE_EVENT_DATA_BUFFER) {
        return XR_ERROR_VALIDATION_FAILURE;
    }

    PulsarSession* sess = nullptr;
    {
        std::lock_guard<std::mutex> lk(inst->mu);
        sess = inst->activeSession;
    }
    if (!sess) return XR_EVENT_UNAVAILABLE;

    // Poll Activity lifecycle AND real compositor output state so session states
    // never falsely report VISIBLE/FOCUSED without an active ready output.
    DisplayState ds;
    bool outputReady = false;
    bool outputFailed = false;
    std::string outErr;
    queryOutputState(sess, ds, outputReady, outputFailed, outErr);

    {
        std::lock_guard<std::mutex> lk(sess->mu);
        const XrSessionState eff = effectiveSessionStateLocked(sess);

        if (outputFailed && !sess->outputFailedHandled) {
            sess->outputFailedHandled = true;
            sess->exitRequested = true;
            PX_LOGE("[XR-02] Fatal output error (%s); transitioning session to exit", outErr.c_str());
            if (sess->sessionRunning) {
                if (eff == XR_SESSION_STATE_FOCUSED) {
                    enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
                    enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
                } else if (eff == XR_SESSION_STATE_VISIBLE) {
                    enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
                }
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
            } else if (!sess->exitingQueued) {
                sess->exitingQueued = true;
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_LOSS_PENDING);
            }
        } else if ((ds.activityStopping || ds.activityDestroyed) &&
                   sess->sessionRunning && !sess->lifecycleStoppingHandled) {
            sess->lifecycleStoppingHandled = true;
            sess->exitRequested = sess->exitRequested || ds.activityDestroyed;
            if (eff == XR_SESSION_STATE_FOCUSED) {
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
            } else if (eff == XR_SESSION_STATE_VISIBLE) {
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
            }
            enqueueSessionStateLocked(sess, XR_SESSION_STATE_STOPPING);
            PX_LOGI("[XR-02] Activity lifecycle stop/destroy detected (stopping=%d destroyed=%d)",
                    ds.activityStopping ? 1 : 0, ds.activityDestroyed ? 1 : 0);
        } else if (ds.activityResumed && !ds.activityStopping && !ds.activityDestroyed &&
                   !sess->sessionRunning && eff == XR_SESSION_STATE_IDLE &&
                   !sess->exitRequested && !outputFailed) {
            sess->lifecycleStoppingHandled = false;
            enqueueSessionStateLocked(sess, XR_SESSION_STATE_READY);
            PX_LOGI("[XR-02] Activity resumed from IDLE; re-queued READY");
        } else if (sess->sessionRunning && !ds.activityStopping && !ds.activityDestroyed &&
                   !sess->exitRequested && !outputFailed) {
            if (outputReady && ds.activityResumed && eff == XR_SESSION_STATE_SYNCHRONIZED) {
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_FOCUSED);
                PX_LOGI("[XR-02] Output READY + Activity resumed; queued VISIBLE->FOCUSED");
            } else if ((!outputReady || !ds.activityResumed) &&
                       (eff == XR_SESSION_STATE_FOCUSED || eff == XR_SESSION_STATE_VISIBLE)) {
                if (eff == XR_SESSION_STATE_FOCUSED) {
                    enqueueSessionStateLocked(sess, XR_SESSION_STATE_VISIBLE);
                }
                enqueueSessionStateLocked(sess, XR_SESSION_STATE_SYNCHRONIZED);
                PX_LOGI("[XR-02] Output/Activity not ready (outputReady=%d resumed=%d); queued SYNCHRONIZED",
                        outputReady ? 1 : 0, ds.activityResumed ? 1 : 0);
            }
        }
    }

    std::lock_guard<std::mutex> lk(sess->mu);
    if (sess->stateQueue.empty()) {
        if (sess->profileChangePending) {
            sess->profileChangePending = false;
            auto* event = reinterpret_cast<XrEventDataInteractionProfileChanged*>(eventData);
            *event = {XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED, nullptr, reinterpret_cast<XrSession>(sess)};
            return XR_SUCCESS;
        }
        if (sess->pendingStageChange.type == XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING) {
            *reinterpret_cast<XrEventDataReferenceSpaceChangePending*>(eventData) = sess->pendingStageChange;
            sess->pendingStageChange = {};
            return XR_SUCCESS;
        }
        // Home is a runtime shortcut, independent of the application's action sets.
        if (sess->state == XR_SESSION_STATE_FOCUSED && g_hostTracking) {
            const XrTime now = trackingNowNs();
            XrPosef previous;
            if (g_hostTracking->tryHomeRecenter(now, sess->focusedSinceNs, previous)) {
                auto* event = reinterpret_cast<XrEventDataReferenceSpaceChangePending*>(eventData);
                *event = {XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING, nullptr,
                          reinterpret_cast<XrSession>(sess), XR_REFERENCE_SPACE_TYPE_LOCAL,
                          now, XR_TRUE, previous};
                // STAGE follows LOCAL with its floor offset, VIEW follows the head.
                const XrPosef stageInLocal = PoseInverse(referenceSpaceInStage(XR_REFERENCE_SPACE_TYPE_LOCAL));
                sess->pendingStageChange = *event;
                sess->pendingStageChange.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_STAGE;
                sess->pendingStageChange.poseInPreviousSpace =
                    PoseMultiply(PoseInverse(stageInLocal), PoseMultiply(previous, stageInLocal));
                PX_LOGI("[XR-02] Home long press: recentered LOCAL and STAGE");
                return XR_SUCCESS;
            }
        }
        return XR_EVENT_UNAVAILABLE;
    }
    const QueuedSessionState next = sess->stateQueue.front();
    sess->stateQueue.pop_front();
    const XrSessionState prev = sess->state;
    sess->state = next.state;
    if (next.state == XR_SESSION_STATE_FOCUSED) sess->focusedSinceNs = trackingNowNs();
    else sess->syncedFocused = false;

    auto* ev = reinterpret_cast<XrEventDataSessionStateChanged*>(eventData);
    std::memset(ev, 0, sizeof(*ev));
    ev->type = XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED;
    ev->session = reinterpret_cast<XrSession>(sess);
    ev->state = next.state;
    ev->time = next.time;
    PX_LOGI("[XR-02] SessionState %s -> %s", sessionStateName(prev), sessionStateName(next.state));
    return XR_SUCCESS;
}

// -----------------------------------------------------------------------------
// Reference Spaces & Views (TEST_POSE_ONLY — explicitly marked, no TRACKED bits)
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateReferenceSpaces(
    XrSession session,
    uint32_t spaceCapacityInput,
    uint32_t* spaceCountOutput,
    XrReferenceSpaceType* spaces) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!spaceCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    constexpr std::array<XrReferenceSpaceType, 4> kSpaces = {
        XR_REFERENCE_SPACE_TYPE_VIEW,
        XR_REFERENCE_SPACE_TYPE_LOCAL,
        XR_REFERENCE_SPACE_TYPE_STAGE,
        XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR,
    };
    *spaceCountOutput = XR_VERSION_MINOR(sess->instance->requestedApiVersion) >= 1 ? 4u : 3u;
    if (spaceCapacityInput == 0) return XR_SUCCESS;
    if (spaceCapacityInput < *spaceCountOutput || !spaces) return XR_ERROR_SIZE_INSUFFICIENT;
    for (size_t i = 0; i < *spaceCountOutput; ++i) spaces[i] = kSpaces[i];
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateReferenceSpace(
    XrSession session,
    const XrReferenceSpaceCreateInfo* createInfo,
    XrSpace* space) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !space || createInfo->type != XR_TYPE_REFERENCE_SPACE_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (createInfo->referenceSpaceType != XR_REFERENCE_SPACE_TYPE_VIEW &&
        createInfo->referenceSpaceType != XR_REFERENCE_SPACE_TYPE_LOCAL &&
        createInfo->referenceSpaceType != XR_REFERENCE_SPACE_TYPE_STAGE &&
        !(createInfo->referenceSpaceType == XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR && XR_VERSION_MINOR(sess->instance->requestedApiVersion) >= 1)) {
        return XR_ERROR_REFERENCE_SPACE_UNSUPPORTED;
    }
    if (!PoseIsValid(createInfo->poseInReferenceSpace)) {
        return XR_ERROR_POSE_INVALID;
    }

    auto* sp = new PulsarSpace();
    sp->session = sess;
    sp->isActionSpace = false;
    sp->refType = createInfo->referenceSpaceType;
    sp->poseInSpace = createInfo->poseInReferenceSpace;
    sp->poseInSpace.orientation = NormalizeQuat(sp->poseInSpace.orientation);

    {
        std::lock_guard<std::mutex> lk(sess->mu);
        sess->spaces.push_back(sp);
    }
    *space = reinterpret_cast<XrSpace>(sp);
    PX_LOGI("[XR-02] xrCreateReferenceSpace type=%s handle=%p", refSpaceName(sp->refType), sp);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetReferenceSpaceBoundsRect(
    XrSession session,
    XrReferenceSpaceType referenceSpaceType,
    XrExtent2Df* bounds) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!bounds) return XR_ERROR_VALIDATION_FAILURE;
    if (referenceSpaceType != XR_REFERENCE_SPACE_TYPE_VIEW &&
        referenceSpaceType != XR_REFERENCE_SPACE_TYPE_LOCAL &&
        referenceSpaceType != XR_REFERENCE_SPACE_TYPE_STAGE &&
        !(referenceSpaceType == XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR && XR_VERSION_MINOR(sess->instance->requestedApiVersion) >= 1)) {
        return XR_ERROR_REFERENCE_SPACE_UNSUPPORTED;
    }
    bounds->width = 0.0f;
    bounds->height = 0.0f;
    return XR_SPACE_BOUNDS_UNAVAILABLE;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroySpace(XrSpace space) {
    auto* sp = castHandle<PulsarSpace>(space, kMagicSpace);
    if (!sp) return XR_ERROR_HANDLE_INVALID;
    if (sp->session) {
        std::lock_guard<std::mutex> lk(sp->session->mu);
        auto& v = sp->session->spaces;
        v.erase(std::remove(v.begin(), v.end(), sp), v.end());
    }
    sp->magic = 0;
    delete sp;
    return XR_SUCCESS;
}

static void recordLocatedViewsLocked(PulsarSession* sess,
                                     XrTime displayTime,
                                     ViewLocateStatus status,
                                     XrViewStateFlags flags,
                                     XrResult errResult = XR_SUCCESS) {
    if (!sess || displayTime <= 0) return;
    const uint64_t activeScope = (sess->begunFrameId != 0) ? sess->begunFrameId : sess->waitedFrameId;
    const PulsarSession::LocatedViewRecord rec{
        true,
        displayTime,
        activeScope,
        status,
        (status == ViewLocateStatus::VALID) ? flags : 0,
        errResult,
    };
    // Protect active begun & waited frames in dedicated pinned slots so extra queries NEVER evict them.
    if (sess->begunFrameId != 0 && displayTime == sess->begunPredictedDisplayTime) {
        sess->begunPinnedView = rec;
        return;
    }
    if (sess->waitedFrameId != 0 && displayTime == sess->waitedPredictedDisplayTime) {
        sess->waitedPinnedView = rec;
        return;
    }
    for (auto& entry : sess->locatedViewsHistory) {
        if (entry.displayTime == displayTime) {
            entry = rec;
            return;
        }
    }
    sess->locatedViewsHistory.push_back(rec);
    while (sess->locatedViewsHistory.size() > PulsarSession::kMaxExtraLocatedViews) {
        sess->locatedViewsHistory.pop_front();
    }
}

// Use the same hand, profile and active-set rules for pose state and space location.
// Caller holds session and instance locks.
static int boundPoseHandLocked(const PulsarSession* sess, PulsarAction* action,
                               XrPath subaction, bool& grip) {
    const auto* inst = sess->instance;
    const auto bindings = inst->suggestedActionBindings.find(action);
    if (bindings == inst->suggestedActionBindings.end()) return -1;
    const auto sub = inst->idToPath.find(subaction);
    for (const auto& binding : bindings->second) {
        const auto& path = binding.path;
        int hand;
        if (path == "/user/hand/left/input/aim/pose" || path == "/user/hand/left/input/grip/pose") {
            hand = 0;
        } else if (path == "/user/hand/right/input/aim/pose" || path == "/user/hand/right/input/grip/pose") {
            hand = 1;
        } else {
            continue;
        }
        if (subaction != XR_NULL_PATH && (sub == inst->idToPath.end() ||
            sub->second != (hand ? "/user/hand/right" : "/user/hand/left"))) continue;
        if (sess->controllerProfile[hand] && binding.profile != sess->controllerProfile[hand]) continue;
        if (!isActionActiveInSyncLocked(sess, inst, action, hand)) continue;
        grip = path.find("/grip/") != std::string::npos;
        return hand;
    }
    return -1;
}

// Shared space resolver used by BOTH xrLocateSpace and xrLocateViews (D1 & D2-R1).
// Ensures reference spaces and active aim/grip action spaces resolve against the exact same
// TrackingSample snapshot and propagate VALID / TRACKED flags consistently.
static bool resolveHostSpaceInLocal(
    PulsarSpace* target,
    const TrackingSample& ts,
    bool& outValid,
    bool& outOriTracked,
    bool& outPosTracked,
    XrPosef& outPose) {
    outValid = false;
    outOriTracked = false;
    outPosTracked = false;
    outPose = PoseIdentity();
    if (!target) return false;
    if (!target->isActionSpace) {
        if (target->refType == XR_REFERENCE_SPACE_TYPE_LOCAL) {
            outPose = target->poseInSpace;
            outValid = true;
            outOriTracked = true;
            outPosTracked = true;
            return true;
        }
        if (target->refType == XR_REFERENCE_SPACE_TYPE_STAGE || target->refType == XR_REFERENCE_SPACE_TYPE_LOCAL_FLOOR) {
            const XrPosef stageOriginInLocal{QuatIdentity(), XrVector3f{0.0f, -1.60f, 0.0f}};
            outPose = PoseMultiply(stageOriginInLocal, target->poseInSpace);
            outValid = true;
            outOriTracked = true;
            outPosTracked = true;
            return true;
        }
        if (target->refType == XR_REFERENCE_SPACE_TYPE_VIEW) {
            if (!ts.headLive) return false;
            outPose = PoseMultiply(ts.headPose, target->poseInSpace);
            outValid = true;
            outOriTracked = true;
            outPosTracked = true;
            return true;
        }
        return false;
    }
    auto* sess = target->session;
    if (!sess || !sess->instance || !target->action) return false;
    std::lock_guard<std::mutex> slk(sess->mu);
    if (!sess->hasSyncedTracking || !sess->syncedFocused) return false;
    std::lock_guard<std::mutex> ilk(sess->instance->mu);
    bool grip = false;
    const int handIdx = boundPoseHandLocked(sess, target->action, target->subactionPath, grip);
    if (handIdx < 0) return false;
    const auto& hs = ts.hands[handIdx];
    if (!hs.live || hs.state <= 0) return false;
    // PoseBridge sends the controller model origin with forward-grip calibration.
    // The controller beam starts on the trigger in that calibrated frame
    // (PULSAR/docs/原厂手柄模型对齐与漂移回放.md, qAim column, metres).
    XrPosef pose = hs.aimPose;
    if (!grip && sess->controllerProfile[handIdx]) {
        constexpr XrVector3f trigger[2] = {{0.005448f, 0.000163f, -0.060261f},
                                          {-0.009874f, 0.001779f, -0.055869f}};
        pose = PoseMultiply(pose, {QuatIdentity(), trigger[handIdx]});
    }
    // Forward grip trace 132135244380738: the calibrated -Z is forward,
    // but local +Y points to the left. Roll about local -Z after placing
    // the physical trigger, so both the origin and pointing ray stay fixed.
    if (sess->controllerProfile[handIdx]) {
        constexpr float k = 0.7071067811865475f;
        pose.orientation = NormalizeQuat(QuatMultiply(pose.orientation, {0, 0, -k, k}));
    }
    outPose = PoseMultiply(pose, target->poseInSpace);
    outValid = true;
    outOriTracked = true;
    outPosTracked = (hs.state == 2);  // state=1 inertial hold has NO POSITION_TRACKED!
    return true;
}

static XrSpaceLocationData locateRelative(PulsarSpace* sp, PulsarSpace* base, const TrackingSample* ts) {
    XrSpaceLocationData result{0, PoseIdentity()};
    if (!ts) {
        if (sp->isActionSpace || base->isActionSpace) return result;
        const XrPosef a = PoseMultiply(referenceSpaceInStage(sp->refType), sp->poseInSpace);
        const XrPosef b = PoseMultiply(referenceSpaceInStage(base->refType), base->poseInSpace);
        return {XR_SPACE_LOCATION_ORIENTATION_VALID_BIT | XR_SPACE_LOCATION_POSITION_VALID_BIT,
                PoseMultiply(PoseInverse(b), a)};
    }
    bool vs, os, ps, vb, ob, pb;
    XrPosef a, b;
    if (!resolveHostSpaceInLocal(sp, *ts, vs, os, ps, a) || !vs ||
        !resolveHostSpaceInLocal(base, *ts, vb, ob, pb, b) || !vb) return result;
    result.pose = PoseMultiply(PoseInverse(b), a);
    result.locationFlags = XR_SPACE_LOCATION_ORIENTATION_VALID_BIT | XR_SPACE_LOCATION_POSITION_VALID_BIT;
    if (os && ob) result.locationFlags |= XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT;
    if (ps && pb) result.locationFlags |= XR_SPACE_LOCATION_POSITION_TRACKED_BIT;
    return result;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrLocateSpace(
    XrSpace space,
    XrSpace baseSpace,
    XrTime time,
    XrSpaceLocation* location) {
    auto* sp = castHandle<PulsarSpace>(space, kMagicSpace);
    auto* base = castHandle<PulsarSpace>(baseSpace, kMagicSpace);
    if (!sp || !base) return XR_ERROR_HANDLE_INVALID;
    if (!location || location->type != XR_TYPE_SPACE_LOCATION) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (time <= 0) return XR_ERROR_TIME_INVALID;

    if (sp->session != base->session) return XR_ERROR_HANDLE_INVALID;
    const auto ts = g_hostTracking ? g_hostTracking->sample(time) : TrackingSample{};
    const auto pose = locateRelative(sp, base, g_hostTracking ? &ts : nullptr);
    location->locationFlags = pose.locationFlags;
    location->pose = pose.pose;
    for (auto* next = static_cast<XrBaseOutStructure*>(location->next); next; next = next->next)
        if (next->type == XR_TYPE_SPACE_VELOCITY)
            reinterpret_cast<XrSpaceVelocity*>(next)->velocityFlags = 0;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrLocateSpaces(
    XrSession session, const XrSpacesLocateInfo* info, XrSpaceLocations* out) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!info || info->type != XR_TYPE_SPACES_LOCATE_INFO || !out || out->type != XR_TYPE_SPACE_LOCATIONS ||
        !info->spaceCount || !info->spaces || !out->locations || out->locationCount != info->spaceCount)
        return XR_ERROR_VALIDATION_FAILURE;
    if (info->time <= 0) return XR_ERROR_TIME_INVALID;
    XrSpaceVelocities* velocities = nullptr;
    for (auto* next = static_cast<XrBaseOutStructure*>(out->next); next; next = next->next)
        if (next->type == XR_TYPE_SPACE_VELOCITIES) velocities = reinterpret_cast<XrSpaceVelocities*>(next);
    if (velocities && (velocities->velocityCount != info->spaceCount || !velocities->velocities))
        return XR_ERROR_VALIDATION_FAILURE;
    auto* base = reinterpret_cast<PulsarSpace*>(info->baseSpace);
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!containsSpace(sess, base)) return XR_ERROR_HANDLE_INVALID;
        for (uint32_t i = 0; i < info->spaceCount; ++i)
            if (!containsSpace(sess, reinterpret_cast<PulsarSpace*>(info->spaces[i]))) return XR_ERROR_HANDLE_INVALID;
    }
    // Use a single tracking snapshot for all members of the batch.
    const auto ts = g_hostTracking ? g_hostTracking->sample(info->time) : TrackingSample{};
    for (uint32_t i = 0; i < info->spaceCount; ++i) {
        auto* sp = reinterpret_cast<PulsarSpace*>(info->spaces[i]);
        out->locations[i] = locateRelative(sp, base, g_hostTracking ? &ts : nullptr);
        if (velocities) velocities->velocities[i].velocityFlags = 0;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrLocateViews(
    XrSession session,
    const XrViewLocateInfo* viewLocateInfo,
    XrViewState* viewState,
    uint32_t viewCapacityInput,
    uint32_t* viewCountOutput,
    XrView* views) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!viewLocateInfo || viewLocateInfo->type != XR_TYPE_VIEW_LOCATE_INFO ||
        !viewState || viewState->type != XR_TYPE_VIEW_STATE || !viewCountOutput) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    auto recordFailure = [&](XrResult err) -> XrResult {
        if (viewLocateInfo->displayTime > 0) {
            std::lock_guard<std::mutex> lk(sess->mu);
            recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                     ViewLocateStatus::CALL_FAILED, 0, err);
        }
        return err;
    };
    if (viewLocateInfo->viewConfigurationType != XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO) {
        return recordFailure(XR_ERROR_VIEW_CONFIGURATION_TYPE_UNSUPPORTED);
    }
    if (viewLocateInfo->displayTime <= 0) {
        return XR_ERROR_TIME_INVALID;
    }
    auto* targetSpace = castHandle<PulsarSpace>(viewLocateInfo->space, kMagicSpace);
    if (!targetSpace) return recordFailure(XR_ERROR_HANDLE_INVALID);
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!containsSpace(sess, targetSpace)) {
            recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                     ViewLocateStatus::CALL_FAILED, 0, XR_ERROR_HANDLE_INVALID);
            return XR_ERROR_HANDLE_INVALID;
        }
    }

    *viewCountOutput = 2;
    if (viewCapacityInput == 0) return XR_SUCCESS;
    if (viewCapacityInput < 2 || !views) return recordFailure(XR_ERROR_SIZE_INSUFFICIENT);
    for (uint32_t i = 0; i < 2; ++i) {
        if (views[i].type != XR_TYPE_VIEW) return recordFailure(XR_ERROR_VALIDATION_FAILURE);
    }

    if (g_hostTracking) {
        const TrackingSample ts = g_hostTracking->sample(viewLocateInfo->displayTime);
        bool vBase = false, oBase = false, pBase = false;
        XrPosef targetInLocal = PoseIdentity();
        const bool baseOk = resolveHostSpaceInLocal(targetSpace, ts, vBase, oBase, pBase, targetInLocal);
        if (!ts.headLive || !baseOk || !vBase) {
            viewState->viewStateFlags = 0;
            for (uint32_t i = 0; i < 2; ++i) {
                views[i].pose = PoseIdentity();
            }
            std::lock_guard<std::mutex> lk(sess->mu);
            recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                     ViewLocateStatus::INVALID, 0, XR_SUCCESS);
            return XR_SUCCESS;
        }
        const XrPosef headInTarget = PoseMultiply(PoseInverse(targetInLocal), ts.headPose);
        const float halfIpd = Cv10OpticalParams::kIpdMeters * 0.5f;
        for (uint32_t i = 0; i < 2; ++i) {
            const XrPosef eyeOffset{QuatIdentity(), XrVector3f{i == 0 ? -halfIpd : halfIpd, 0.0f, 0.0f}};
            views[i].pose = PoseMultiply(headInTarget, eyeOffset);
            views[i].fov.angleLeft = -Cv10OpticalParams::kHalfFovRad;
            views[i].fov.angleRight = Cv10OpticalParams::kHalfFovRad;
            views[i].fov.angleDown = -Cv10OpticalParams::kHalfFovRad;
            views[i].fov.angleUp = Cv10OpticalParams::kHalfFovRad;
        }
        XrViewStateFlags flags = XR_VIEW_STATE_ORIENTATION_VALID_BIT |
                                 XR_VIEW_STATE_POSITION_VALID_BIT;
        if (oBase) flags |= XR_VIEW_STATE_ORIENTATION_TRACKED_BIT;
        if (pBase) flags |= XR_VIEW_STATE_POSITION_TRACKED_BIT;
        viewState->viewStateFlags = flags;
        {
            std::lock_guard<std::mutex> lk(sess->mu);
            recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                     flags != 0 ? ViewLocateStatus::VALID : ViewLocateStatus::INVALID,
                                     flags, XR_SUCCESS);
        }
        return XR_SUCCESS;
    }

    if (targetSpace->isActionSpace) {
        viewState->viewStateFlags = 0;
        for (uint32_t i = 0; i < 2; ++i) {
            views[i].pose = PoseIdentity();
        }
        std::lock_guard<std::mutex> lk(sess->mu);
        recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                 ViewLocateStatus::INVALID, 0, XR_SUCCESS);
        return XR_SUCCESS;
    }

    const XrPosef headInStage = referenceSpaceInStage(XR_REFERENCE_SPACE_TYPE_VIEW);
    const XrPosef targetInStage = PoseMultiply(referenceSpaceInStage(targetSpace->refType), targetSpace->poseInSpace);
    const XrPosef headInTarget = PoseMultiply(PoseInverse(targetInStage), headInStage);

    const float halfIpd = Cv10OpticalParams::kIpdMeters * 0.5f;
    for (uint32_t i = 0; i < 2; ++i) {
        const XrPosef eyeOffset{QuatIdentity(), XrVector3f{i == 0 ? -halfIpd : halfIpd, 0.0f, 0.0f}};
        views[i].pose = PoseMultiply(headInTarget, eyeOffset);
        views[i].fov.angleLeft = -Cv10OpticalParams::kHalfFovRad;
        views[i].fov.angleRight = Cv10OpticalParams::kHalfFovRad;
        views[i].fov.angleDown = -Cv10OpticalParams::kHalfFovRad;
        views[i].fov.angleUp = Cv10OpticalParams::kHalfFovRad;
    }

    // Explicitly TEST_POSE_ONLY: report VALID so hello_xr submits projection layers, NEVER TRACKED!
    viewState->viewStateFlags =
        XR_VIEW_STATE_ORIENTATION_VALID_BIT | XR_VIEW_STATE_POSITION_VALID_BIT;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        recordLocatedViewsLocked(sess, viewLocateInfo->displayTime,
                                 ViewLocateStatus::VALID, viewState->viewStateFlags, XR_SUCCESS);
    }
    return XR_SUCCESS;
}

// -----------------------------------------------------------------------------
// Swapchains
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateSwapchainFormats(
    XrSession session,
    uint32_t formatCapacityInput,
    uint32_t* formatCountOutput,
    int64_t* formats) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!formatCountOutput) return XR_ERROR_VALIDATION_FAILURE;

#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sess->vulkan) {
        const auto& available = sess->vulkan->formats();
        *formatCountOutput = available.size();
        if (!formatCapacityInput) return XR_SUCCESS;
        if (!formats || formatCapacityInput < available.size()) return XR_ERROR_SIZE_INSUFFICIENT;
        std::copy(available.begin(), available.end(), formats);
        return XR_SUCCESS;
    }
#endif
    constexpr std::array<int64_t, 2> kFormats = {GL_RGBA8, GL_SRGB8_ALPHA8};
    *formatCountOutput = static_cast<uint32_t>(kFormats.size());
    if (formatCapacityInput == 0) return XR_SUCCESS;
    if (formatCapacityInput < kFormats.size() || !formats) return XR_ERROR_SIZE_INSUFFICIENT;
    for (size_t i = 0; i < kFormats.size(); ++i) formats[i] = kFormats[i];
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateSwapchain(
    XrSession session,
    const XrSwapchainCreateInfo* createInfo,
    XrSwapchain* swapchain) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !swapchain || createInfo->type != XR_TYPE_SWAPCHAIN_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    *swapchain = XR_NULL_HANDLE;

#ifdef XR_USE_GRAPHICS_API_VULKAN
    const bool gles = !sess->vulkan;
    if (!gles && (createInfo->mipCount != 1 || createInfo->createFlags != 0))
        return XR_ERROR_FEATURE_UNSUPPORTED;
#else
    constexpr bool gles = true;
#endif
    if (gles && createInfo->format != GL_RGBA8 && createInfo->format != GL_SRGB8_ALPHA8) {
        PX_LOGE("[XR-02] Unsupported swapchain format=0x%llx",
                static_cast<unsigned long long>(createInfo->format));
        return XR_ERROR_SWAPCHAIN_FORMAT_UNSUPPORTED;
    }
    if (createInfo->width == 0 || createInfo->height == 0 ||
        createInfo->width > Cv10OpticalParams::kMaxSwapchainWidth ||
        createInfo->height > Cv10OpticalParams::kMaxEyeHeight) {
        PX_LOGE("[XR] Invalid swapchain size %ux%u, maximum %ux%u", createInfo->width, createInfo->height,
                Cv10OpticalParams::kMaxSwapchainWidth, Cv10OpticalParams::kMaxEyeHeight);
        return XR_ERROR_LIMIT_REACHED;
    }
    if ((createInfo->arraySize != 1 && createInfo->arraySize != 2) ||
        createInfo->faceCount != 1 || createInfo->sampleCount != 1) {
        PX_LOGE("[XR] Unsupported swapchain layers=%u faces=%u samples=%u",
                createInfo->arraySize, createInfo->faceCount, createInfo->sampleCount);
        return XR_ERROR_FEATURE_UNSUPPORTED;
    }

    auto sc = std::make_unique<PulsarSwapchain>();
    sc->session = sess;
    sc->format = createInfo->format;
    sc->width = createInfo->width;
    sc->height = createInfo->height;
    sc->sampleCount = createInfo->sampleCount;
    sc->mipCount = std::max(1u, createInfo->mipCount);
    sc->faceCount = createInfo->faceCount;
    sc->arraySize = createInfo->arraySize;
    PX_LOGI("[XR] Swapchain %ux%u layers=%u samples=%u", sc->width, sc->height, sc->arraySize, sc->sampleCount);
    sc->usageFlags = createInfo->usageFlags;
    sc->images.resize(kSwapchainImageCount);

#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sess->vulkan) {
        const XrResult result = sess->vulkan->allocate(*sc);
        if (XR_FAILED(result)) return result;
    } else
#endif
    {
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
        if (eglGetCurrentContext() == EGL_NO_CONTEXT) {
            PX_LOGE("[XR-02] xrCreateSwapchain called with no current EGLContext");
            return XR_ERROR_GRAPHICS_DEVICE_INVALID;
        }
        // Drain stale GL errors so we accurately catch allocation failures below.
        while (GLenum stale = glGetError()) {
            PX_LOGW("[XR-02] xrCreateSwapchain cleared stale GL error=0x%x", stale);
        }

        // Allocate textures on client's current EGLContext while restoring texture binding state.
        GLint prevActive = GL_TEXTURE0;
        GLint prevBinding = 0;
        glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActive);
        const bool layered = sc->arraySize == 2;
        const GLenum target = layered ? GL_TEXTURE_2D_ARRAY : GL_TEXTURE_2D;
        glGetIntegerv(layered ? GL_TEXTURE_BINDING_2D_ARRAY : GL_TEXTURE_BINDING_2D, &prevBinding);

        std::array<GLuint, kSwapchainImageCount> texIds{};
        glGenTextures(kSwapchainImageCount, texIds.data());
        GLenum failErr = GL_NO_ERROR;
        uint32_t createdCount = 0;
        for (uint32_t i = 0; i < kSwapchainImageCount; ++i) {
            if (texIds[i] == 0) {
                failErr = glGetError();
                if (failErr == GL_NO_ERROR) failErr = GL_OUT_OF_MEMORY;
                PX_LOGE("[XR-02] glGenTextures returned 0 at slot %u (glErr=0x%x)", i, failErr);
                break;
            }
            createdCount++;
            glBindTexture(target, texIds[i]);
            if (layered) {
                glTexStorage3D(target, sc->mipCount, sc->format, sc->width, sc->height, sc->arraySize);
            } else {
                glTexStorage2D(target, sc->mipCount, sc->format, sc->width, sc->height);
            }
            const GLenum texErr = glGetError();
            if (texErr != GL_NO_ERROR) {
                failErr = texErr;
                PX_LOGE("[XR-02] glTexStorage failed at slot %u (%ux%u fmt=0x%llx glErr=0x%x)",
                        i, sc->width, sc->height, static_cast<unsigned long long>(sc->format), texErr);
                break;
            }
            glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            sc->images[i].glTexture = texIds[i];
        }

        glBindTexture(target, static_cast<GLuint>(prevBinding));
        glActiveTexture(static_cast<GLenum>(prevActive));

        if (failErr != GL_NO_ERROR) {
            std::vector<GLuint> toDelete;
            for (uint32_t i = 0; i < kSwapchainImageCount; ++i) {
                if (texIds[i] != 0) toDelete.push_back(texIds[i]);
                sc->images[i].glTexture = 0;
            }
            if (!toDelete.empty()) {
                glDeleteTextures(static_cast<GLsizei>(toDelete.size()), toDelete.data());
            }
            PX_LOGE("[XR-02] xrCreateSwapchain cleaned up %zu partial textures after error 0x%x (created=%u)",
                    toDelete.size(), failErr, createdCount);
            return (failErr == GL_OUT_OF_MEMORY) ? XR_ERROR_OUT_OF_MEMORY : XR_ERROR_RUNTIME_FAILURE;
        }
        glFlush();
#elif defined(PULSAR_HOST_TEST)
        for (uint32_t i = 0; i < kSwapchainImageCount; ++i) {
            uint32_t texId = g_hostTexOps.createTexture ? g_hostTexOps.createTexture(i) : g_mockNextTexId++;
            if (texId == 0) {
                for (uint32_t j = 0; j < i; ++j) {
                    if (sc->images[j].glTexture != 0 && g_hostTexOps.deleteTexture) {
                        g_hostTexOps.deleteTexture(sc->images[j].glTexture);
                    }
                    sc->images[j].glTexture = 0;
                }
                PX_LOGE("[XR-02] xrCreateSwapchain mock texture allocation failed at slot %u; cleaned up %u", i, i);
                return XR_ERROR_OUT_OF_MEMORY;
            }
            sc->images[i].glTexture = texId;
        }
#endif
    }

    PulsarSwapchain* raw = sc.release();
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        sess->swapchains.push_back(raw);
    }
    *swapchain = reinterpret_cast<XrSwapchain>(raw);
#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sess->vulkan) {
        PX_LOGI("[VK] xrCreateSwapchain handle=%p %ux%u layers=%u fmt=%lld usage=0x%llx count=%u",
                raw, raw->width, raw->height, raw->arraySize, static_cast<long long>(raw->format),
                static_cast<unsigned long long>(raw->usageFlags), kSwapchainImageCount);
        return XR_SUCCESS;
    }
#endif
    PX_LOGI("[XR-02] xrCreateSwapchain handle=%p %ux%u fmt=0x%llx count=%u tex=[%u,%u,%u]",
            raw, raw->width, raw->height, static_cast<unsigned long long>(raw->format),
            kSwapchainImageCount, raw->images[0].glTexture, raw->images[1].glTexture, raw->images[2].glTexture);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroySwapchain(XrSwapchain swapchain) {
    auto* sc = castHandle<PulsarSwapchain>(swapchain, kMagicSwapchain);
    if (!sc) return XR_ERROR_HANDLE_INVALID;
    ICompositor* comp = nullptr;
    std::shared_ptr<SwapchainSyncState> syncState = sc->syncState;
    if (sc->session) {
        std::lock_guard<std::mutex> lk(sc->session->mu);
        auto& v = sc->session->swapchains;
        v.erase(std::remove(v.begin(), v.end(), sc), v.end());
        comp = sc->session->compositor.get();
    }
    // Cancel any pending frame referencing this swapchain and wait for any
    // in-flight compositor read to finish BEFORE deleting textures or fences.
    if (comp && syncState) {
        comp->onSwapchainDestroying(syncState);
    }
    destroySwapchainInternal(sc);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateSwapchainImages(
    XrSwapchain swapchain,
    uint32_t imageCapacityInput,
    uint32_t* imageCountOutput,
    XrSwapchainImageBaseHeader* images) {
    auto* sc = castHandle<PulsarSwapchain>(swapchain, kMagicSwapchain);
    if (!sc) return XR_ERROR_HANDLE_INVALID;
    if (!imageCountOutput) return XR_ERROR_VALIDATION_FAILURE;

    const uint32_t count = static_cast<uint32_t>(sc->images.size());
    *imageCountOutput = count;
    if (imageCapacityInput == 0) return XR_SUCCESS;
    if (imageCapacityInput < count || !images) return XR_ERROR_SIZE_INSUFFICIENT;

#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sc->session->vulkan) {
        auto* vi = reinterpret_cast<XrSwapchainImageVulkanKHR*>(images);
        for (uint32_t i = 0; i < count; ++i) {
            if (vi[i].type != XR_TYPE_SWAPCHAIN_IMAGE_VULKAN_KHR) return XR_ERROR_VALIDATION_FAILURE;
            vi[i].image = clientImage(*sc->images[i].vk);
        }
        return XR_SUCCESS;
    }
#endif
    auto* glImages = reinterpret_cast<XrSwapchainImageOpenGLESKHR*>(images);
    for (uint32_t i = 0; i < count; ++i) {
        if (glImages[i].type != XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR) {
            return XR_ERROR_VALIDATION_FAILURE;
        }
        glImages[i].image = sc->images[i].glTexture;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrAcquireSwapchainImage(
    XrSwapchain swapchain,
    const XrSwapchainImageAcquireInfo* /*acquireInfo*/,
    uint32_t* index) {
    auto* sc = castHandle<PulsarSwapchain>(swapchain, kMagicSwapchain);
    if (!sc) return XR_ERROR_HANDLE_INVALID;
    if (!index) return XR_ERROR_VALIDATION_FAILURE;

    if (sc->acquiredQueue.size() + sc->waitedQueue.size() >= sc->images.size()) {
        return XR_ERROR_CALL_ORDER_INVALID;
    }
    // Keep the image under continuous reprojection available until the next
    // submission. Never block acquire when the client needs every image.
    const uint32_t count = static_cast<uint32_t>(sc->images.size());
    const int displayed = sc->syncState->displayedIndex.load();
    uint32_t idx = count;
    for (uint32_t n = 0; n < count; ++n) {
        const uint32_t candidate = (sc->nextAcquireIndex + n) % count;
        if (std::find(sc->acquiredQueue.begin(),sc->acquiredQueue.end(),candidate) != sc->acquiredQueue.end() ||
            std::find(sc->waitedQueue.begin(),sc->waitedQueue.end(),candidate) != sc->waitedQueue.end()) continue;
        idx = candidate;
        if (static_cast<int>(idx) != displayed) break;
    }
    if (idx == count) return XR_ERROR_CALL_ORDER_INVALID;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sc->session->vulkan) {
        const XrResult result = sc->session->vulkan->acquire(*sc, idx);
        if (XR_FAILED(result)) return result;
    }
#endif
    sc->nextAcquireIndex = (idx + 1) % count;
    sc->acquiredQueue.push_back(idx);
    // Monado oxr_swapchain.c:177-182: if client re-acquires the last released slot,
    // invalidate its submittability so compositor never reads a texture being rewritten.
    if (sc->hasReleasedImage && sc->lastReleasedIndex == idx) {
        sc->hasReleasedImage = false;
    }
    *index = idx;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrWaitSwapchainImage(
    XrSwapchain swapchain,
    const XrSwapchainImageWaitInfo* waitInfo) {
    auto* sc = castHandle<PulsarSwapchain>(swapchain, kMagicSwapchain);
    if (!sc) return XR_ERROR_HANDLE_INVALID;
    if (!waitInfo || waitInfo->type != XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    // A1 (Monado oxr_swapchain_common.h:38-49): a swapchain may have multiple acquired
    // images queued, but MUST NOT wait on a second image until the currently waited one
    // has been released. Check BEFORE touching any slot, sync object, or queue!
    if (!sc->waitedQueue.empty()) {
        return XR_ERROR_CALL_ORDER_INVALID;
    }
    if (sc->acquiredQueue.empty()) {
        return XR_ERROR_CALL_ORDER_INVALID;
    }

    // Peek front slot; do NOT pop until compositor finishes reading & GPU read fence signals.
    const uint32_t idx = sc->acquiredQueue.front();
    const int64_t timeoutNs = waitInfo->timeout;
    const bool infinite = (timeoutNs == XR_INFINITE_DURATION);
    const XrTime startNs = nowMonotonicNs();

#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sc->session->vulkan) {
        const XrResult result = sc->session->vulkan->wait(*sc, idx, timeoutNs);
        if (result != XR_SUCCESS) return result;
    }
#endif
    void* readFence = nullptr;
    if (sc->syncState && idx < sc->syncState->slots.size()) {
        SlotSync& slot = sc->syncState->slots[idx];
        std::unique_lock<std::mutex> slk(slot.mu);
        if (slot.gpuReadFaulted) {
            PX_LOGE("[XR-02] xrWaitSwapchainImage slot=%u permanently faulted after unrecoverable GPU sync error", idx);
            return XR_ERROR_RUNTIME_FAILURE;
        }
        if (slot.inUseByCompositor) {
            if (timeoutNs <= 0) {
                return XR_TIMEOUT_EXPIRED;
            }
            if (infinite) {
                slot.cv.wait(slk, [&slot] { return !slot.inUseByCompositor; });
            } else {
                if (!slot.cv.wait_for(slk, std::chrono::nanoseconds(timeoutNs),
                                      [&slot] { return !slot.inUseByCompositor; })) {
                    return XR_TIMEOUT_EXPIRED;
                }
            }
        }
        if (slot.gpuReadFaulted) {
            PX_LOGE("[XR-02] xrWaitSwapchainImage slot=%u permanently faulted after wait", idx);
            return XR_ERROR_RUNTIME_FAILURE;
        }
        // Invalidate any cached warp source before handing the image back to the app.
        ++slot.writeGeneration;
        readFence = slot.readDoneFence;
        slot.readDoneFence = nullptr;
    }

    if (readFence != nullptr) {
        uint64_t remNs = 0;
        if (infinite) {
            remNs = static_cast<uint64_t>(XR_INFINITE_DURATION);
        } else if (timeoutNs > 0) {
            const XrTime elapsed = nowMonotonicNs() - startNs;
            remNs = (timeoutNs > elapsed) ? static_cast<uint64_t>(timeoutNs - elapsed) : 0ULL;
        }

        FenceWaitResult waitRes = FenceWaitResult::SIGNALED;
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
        if (eglGetCurrentContext() == EGL_NO_CONTEXT) {
            if (sc->syncState && idx < sc->syncState->slots.size()) {
                SlotSync& slot = sc->syncState->slots[idx];
                std::lock_guard<std::mutex> slk(slot.mu);
                slot.readDoneFence = readFence;
            }
            PX_LOGE("[XR-02] xrWaitSwapchainImage called with no current EGLContext while readDoneFence pending slot=%u", idx);
            return XR_ERROR_GRAPHICS_DEVICE_INVALID;
        }
        const GLuint64 glTimeout = infinite ? GL_TIMEOUT_IGNORED : remNs;
        const GLenum wr = glClientWaitSync(reinterpret_cast<GLsync>(readFence),
                                           GL_SYNC_FLUSH_COMMANDS_BIT, glTimeout);
        if (wr == GL_TIMEOUT_EXPIRED) {
            waitRes = FenceWaitResult::TIMEOUT;
        } else if (wr == GL_WAIT_FAILED) {
            PX_LOGE("[XR-02] glClientWaitSync(readDoneFence) FAILED slot=%u glErr=0x%x", idx, glGetError());
            waitRes = FenceWaitResult::FAILED;
        }
#elif defined(PULSAR_HOST_TEST)
        if (g_hostFenceOps.waitFence) {
            waitRes = g_hostFenceOps.waitFence(
                readFence, infinite ? XR_INFINITE_DURATION : static_cast<int64_t>(remNs));
        }
#endif
        if (waitRes == FenceWaitResult::TIMEOUT) {
            // Put fence back without losing ownership; slot remains at front of acquiredQueue.
            if (sc->syncState && idx < sc->syncState->slots.size()) {
                SlotSync& slot = sc->syncState->slots[idx];
                std::lock_guard<std::mutex> slk(slot.mu);
                slot.readDoneFence = readFence;
            }
            return XR_TIMEOUT_EXPIRED;
        }
        if (waitRes == FenceWaitResult::FAILED) {
            // NEVER hand the texture back to client on GPU wait failure!
            // Preserve valid sync object so subsequent waits continue failing/waiting
            // until completion is proved or swapchain teardown releases it once.
            // If sync object itself is no longer valid on Android GL, mark slot faulted.
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
            const bool stillValid = (glIsSync(reinterpret_cast<GLsync>(readFence)) == GL_TRUE);
            if (sc->syncState && idx < sc->syncState->slots.size()) {
                SlotSync& slot = sc->syncState->slots[idx];
                std::lock_guard<std::mutex> slk(slot.mu);
                if (stillValid) {
                    slot.readDoneFence = readFence;
                } else {
                    slot.gpuReadFaulted = true;
                }
            }
#else
            if (sc->syncState && idx < sc->syncState->slots.size()) {
                SlotSync& slot = sc->syncState->slots[idx];
                std::lock_guard<std::mutex> slk(slot.mu);
                slot.readDoneFence = readFence;
            }
#endif
            return XR_ERROR_RUNTIME_FAILURE;
        }
        deleteFenceSafe(readFence);
    }

    sc->acquiredQueue.pop_front();
    sc->waitedQueue.push_back(idx);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrReleaseSwapchainImage(
    XrSwapchain swapchain,
    const XrSwapchainImageReleaseInfo* /*releaseInfo*/) {
    auto* sc = castHandle<PulsarSwapchain>(swapchain, kMagicSwapchain);
    if (!sc) return XR_ERROR_HANDLE_INVALID;
    if (sc->waitedQueue.empty()) {
        return XR_ERROR_CALL_ORDER_INVALID;
    }
    const uint32_t idx = sc->waitedQueue.front();

    void* newFence = nullptr;
#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (sc->session->vulkan) {
        const XrResult result = sc->session->vulkan->release(*sc, idx);
        if (XR_FAILED(result)) return result;
    } else
#endif
    {
#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
        if (eglGetCurrentContext() == EGL_NO_CONTEXT) {
            PX_LOGE("[XR-02] xrReleaseSwapchainImage called with no current EGLContext slot=%u", idx);
            return XR_ERROR_GRAPHICS_DEVICE_INVALID;
        }
        newFence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (!newFence) {
            PX_LOGE("[XR-02] glFenceSync(writeDone) returned null slot=%u glErr=0x%x", idx, glGetError());
            return XR_ERROR_RUNTIME_FAILURE;
        }
        glFlush();
#elif defined(PULSAR_HOST_TEST)
        if (g_hostFenceOps.createFence) {
            newFence = g_hostFenceOps.createFence();
            if (!newFence) {
                PX_LOGE("[XR-02] createFence(writeDone) returned null slot=%u", idx);
                return XR_ERROR_RUNTIME_FAILURE;
            }
        }
#endif
    }

    sc->waitedQueue.pop_front();
    deleteFenceSafe(sc->images[idx].writeDoneFence);
    sc->images[idx].writeDoneFence = newFence;
    sc->lastReleasedIndex = idx;
    sc->hasReleasedImage = true;
    return XR_SUCCESS;
}

// -----------------------------------------------------------------------------
// Frame Loop
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrWaitFrame(
    XrSession session,
    const XrFrameWaitInfo* /*frameWaitInfo*/,
    XrFrameState* frameState) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!frameState || frameState->type != XR_TYPE_FRAME_STATE) {
        return XR_ERROR_VALIDATION_FAILURE;
    }

    // F1 (Monado oxr_frame_sync.c:40-64): block until previous frame has called xrBeginFrame
    // (or session stops), WITHOUT holding sess->mu so xrBeginFrame/xrEndSession never deadlock.
    {
        std::unique_lock<std::mutex> fslk(sess->frameSyncMu);
        sess->frameSyncCv.wait(fslk, [sess] {
            return !sess->frameSyncRunning || sess->canWaitFrameReturn;
        });
        if (!sess->frameSyncRunning) {
            return XR_ERROR_SESSION_NOT_RUNNING;
        }
        sess->canWaitFrameReturn = false;
    }

    DisplayState ds;
    bool outputReady = false;
    bool outputFailed = false;
    std::string outErr;
    queryOutputState(sess, ds, outputReady, outputFailed, outErr);

    // F2-R3 (Task A): Derive modeId, physical mode size, refreshHz, generation, and period strictly
    // from ONE coherent DisplayModeSnapshot. NEVER borrow stale compositor cache across generations
    // or when bridge Hz is unknown, and NEVER apply unverified Hz tolerances.
    constexpr XrTime kWaitingPollPeriodNs = 16666667LL;  // ~60Hz poll cadence while waiting/Hz unknown only
    const bool bridgeHasSurface = (!outputFailed && outputReady && ds.hasSurface && !ds.modeSnapshotFailed);
    const int bridgeModeW = (ds.modeWidth > 0) ? ds.modeWidth : ds.width;
    const int bridgeModeH = (ds.modeHeight > 0) ? ds.modeHeight : ds.height;
    const int surfW = bridgeHasSurface ? ds.width : 0;
    const int surfH = bridgeHasSurface ? ds.height : 0;
    const bool bridgeHzValid = (bridgeHasSurface &&
                                std::isfinite(ds.refreshHz) &&
                                ds.refreshHz >= 1.0f && ds.refreshHz <= 500.0f &&
                                bridgeModeW > 0 && bridgeModeH > 0);
    DisplayModeSnapshot bridgeMode{};
    if (bridgeHasSurface) {
        bridgeMode.modeId = ds.modeId;
        bridgeMode.width = bridgeModeW;
        bridgeMode.height = bridgeModeH;
        bridgeMode.refreshHz = bridgeHzValid ? ds.refreshHz : 0.0f;
        bridgeMode.generation = ds.generation;
    }
    DisplayModeSnapshot compMode{};
    XrSessionState curState = XR_SESSION_STATE_UNKNOWN;
    XrTime lastWake = 0;
    CompositorStats feedback{};
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!sess->sessionRunning) {
            return XR_ERROR_SESSION_NOT_RUNNING;
        }
        curState = sess->state;
        lastWake = sess->lastWaitWakeTimeNs;
        if (sess->compositor) {
            compMode = sess->compositor->getObservedDisplayMode();
            feedback = sess->compositor->getStats();
            if (!std::isfinite(compMode.refreshHz) || compMode.refreshHz < 1.0f || compMode.refreshHz > 500.0f) {
                compMode.refreshHz = 0.0f;
            }
        }
    }

    DisplayModeSnapshot chosenMode{};
    PeriodSource periodSource = PeriodSource::WAITING_POLL;
    bool compSynced = false;
    if (bridgeHasSurface && bridgeMode.valid()) {
        chosenMode = bridgeMode;
        periodSource = PeriodSource::MEASURED_MODE;
        compSynced = (bridgeMode.generation > 0 &&
                      compMode.generation == bridgeMode.generation &&
                      compMode.modeId == bridgeMode.modeId &&
                      compMode.width == bridgeMode.width &&
                      compMode.height == bridgeMode.height &&
                      compMode.valid() &&
                      compMode.refreshHz == bridgeMode.refreshHz);
    } else if (bridgeHasSurface) {
        // Current surface generation exists, but mode Hz is unknown/unavailable:
        // preserve current mode identity with Hz=0, NEVER borrow old compositor Hz!
        chosenMode = bridgeMode;
        periodSource = PeriodSource::WAITING_POLL;
        compSynced = (bridgeMode.generation > 0 &&
                      compMode.generation == bridgeMode.generation &&
                      compMode.modeId == bridgeMode.modeId &&
                      compMode.refreshHz == 0.0f);
    } else {
        chosenMode = DisplayModeSnapshot{};
        periodSource = PeriodSource::WAITING_POLL;
        compSynced = (!compMode.valid() && compMode.generation == 0 && compMode.refreshHz == 0.0f);
    }

    const float measuredHz = (periodSource == PeriodSource::MEASURED_MODE) ? chosenMode.refreshHz : 0.0f;
    const XrTime periodNs = (periodSource == PeriodSource::MEASURED_MODE)
                                ? static_cast<XrTime>(std::llround(1e9 / chosenMode.refreshHz))
                                : kWaitingPollPeriodNs;
    const bool shouldRender =
        (!outputFailed && outputReady &&
         (curState == XR_SESSION_STATE_VISIBLE || curState == XR_SESSION_STATE_FOCUSED));
    const XrTime nowNs = nowMonotonicNs();
    const bool timed = compSynced && bridgeHzValid &&
        feedback.bridgeGeneration == bridgeMode.generation &&
        feedback.scanout.current(nowNs, periodNs, chosenMode.modeId);
    XrTime targetWakeNs = nowNs;
    if (lastWake > 0) {
        targetWakeNs = lastWake + periodNs;
        // Align only to a measured, matching VSync. A 120 Hz primary can report
        // alternating 8/16 ms intervals while the headset runs at 90 Hz.
        if (timed && std::abs(feedback.lastPresentDeltaUs - periodNs / 1000) <= 1) {
            const int64_t phase = (targetWakeNs - feedback.lastPresentTimeNs) % periodNs;
            targetWakeNs += phase > periodNs / 2 ? periodNs - phase : -phase;
        }
        if (targetWakeNs > nowNs && (targetWakeNs - nowNs) <= periodNs * 2) {
            sleepUntilMonotonicNs(targetWakeNs);
        } else {
            targetWakeNs = nowNs;
        }
    }
    const XrTime wakeNs = nowMonotonicNs();
    XrTime predictedDisplay = wakeNs + periodNs;
    if (timed) {
        predictedDisplay += periodNs / 2 + feedback.scanout.offsetNs;
    }

    uint64_t frameId = 0;
    bool logTimingChange = false;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!sess->sessionRunning) {
            return XR_ERROR_SESSION_NOT_RUNNING;
        }
        // Guarantee strictly monotonic predictedDisplayTime within the same session
        // even across output transitions or refresh-rate mode changes.
        if (predictedDisplay <= sess->lastPredictedDisplayTime) {
            predictedDisplay = sess->lastPredictedDisplayTime + 1;
        }
        frameId = sess->nextFrameId++;
        sess->lastWaitWakeTimeNs = targetWakeNs;
        sess->lastPredictedDisplayTime = predictedDisplay;
        sess->waitedFrameId = frameId;
        sess->waitedPredictedDisplayTime = predictedDisplay;
        sess->waitedPredictedDisplayPeriod = periodNs;
        sess->waitedPeriodSource = periodSource;
        sess->waitedDisplayHz = measuredHz;
        sess->waitedDisplayModeId = chosenMode.modeId;
        sess->waitedDisplayW = chosenMode.width;
        sess->waitedDisplayH = chosenMode.height;
        sess->waitedBridgeGen = chosenMode.generation;
        sess->waitedSurfaceW = surfW;
        sess->waitedSurfaceH = surfH;
        sess->waitedCompSynced = compSynced;
        sess->waitedCompHz = compMode.refreshHz;
        sess->waitedCompModeId = compMode.modeId;
        sess->waitedCompBridgeGen = compMode.generation;
        if (!sess->hasLoggedFrameTiming ||
            sess->lastLoggedPeriodSource != periodSource ||
            sess->lastLoggedDisplayHz != measuredHz ||
            sess->lastLoggedModeId != chosenMode.modeId ||
            sess->lastLoggedBridgeGen != chosenMode.generation ||
            sess->lastLoggedCompGen != compMode.generation ||
            sess->lastLoggedCompModeId != compMode.modeId ||
            sess->lastLoggedShouldRender != shouldRender ||
            sess->lastLoggedCompSynced != compSynced) {
            sess->hasLoggedFrameTiming = true;
            sess->lastLoggedPeriodSource = periodSource;
            sess->lastLoggedDisplayHz = measuredHz;
            sess->lastLoggedModeId = chosenMode.modeId;
            sess->lastLoggedBridgeGen = chosenMode.generation;
            sess->lastLoggedCompGen = compMode.generation;
            sess->lastLoggedCompModeId = compMode.modeId;
            sess->lastLoggedShouldRender = shouldRender;
            sess->lastLoggedCompSynced = compSynced;
            logTimingChange = true;
        }
    }

    if (logTimingChange) {
        PX_LOGI("[XR-02] FrameTiming f=%llu shouldRender=%d pSrc=%s periodNs=%lld hz=%.2f "
                "mode=%d:%dx%d bridgeGen=%d surf=%dx%d compSync=%d compHz=%.2f compMode=%d compGen=%d predT=%lld",
                static_cast<unsigned long long>(frameId),
                shouldRender ? 1 : 0,
                periodSourceName(periodSource),
                static_cast<long long>(periodNs),
                measuredHz,
                chosenMode.modeId, chosenMode.width, chosenMode.height,
                chosenMode.generation, surfW, surfH,
                compSynced ? 1 : 0,
                compMode.refreshHz,
                compMode.modeId,
                compMode.generation,
                static_cast<long long>(predictedDisplay));
    }

    frameState->predictedDisplayTime = predictedDisplay;
    frameState->predictedDisplayPeriod = periodNs;
    frameState->shouldRender = shouldRender ? XR_TRUE : XR_FALSE;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrBeginFrame(
    XrSession session,
    const XrFrameBeginInfo* /*frameBeginInfo*/) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;

    XrResult ret = XR_SUCCESS;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!sess->sessionRunning) return XR_ERROR_SESSION_NOT_RUNNING;
        if (sess->waitedFrameId == 0) {
            sess->invalidCallCount++;
            return XR_ERROR_CALL_ORDER_INVALID;
        }
        if (sess->begunFrameId != 0) {
            // F1 (Khronos spec & Monado oxr_session.c:1202-1220):
            // Discard previously begun un-ended frame and begin the newly waited frame.
            const uint64_t discardedId = sess->begunFrameId;
            sess->discardedFrameCount++;
            sess->begunPinnedView = {};
            for (auto it = sess->locatedViewsHistory.begin(); it != sess->locatedViewsHistory.end();) {
                if (it->scopeFrameId <= discardedId) {
                    it = sess->locatedViewsHistory.erase(it);
                } else {
                    ++it;
                }
            }
            ret = XR_FRAME_DISCARDED;
        }
        sess->begunFrameId = sess->waitedFrameId;
        sess->begunPredictedDisplayTime = sess->waitedPredictedDisplayTime;
        sess->begunPredictedDisplayPeriod = sess->waitedPredictedDisplayPeriod;
        sess->begunPeriodSource = sess->waitedPeriodSource;
        sess->begunDisplayHz = sess->waitedDisplayHz;
        sess->begunDisplayModeId = sess->waitedDisplayModeId;
        sess->begunDisplayW = sess->waitedDisplayW;
        sess->begunDisplayH = sess->waitedDisplayH;
        sess->begunBridgeGen = sess->waitedBridgeGen;
        sess->begunSurfaceW = sess->waitedSurfaceW;
        sess->begunSurfaceH = sess->waitedSurfaceH;
        sess->begunCompSynced = sess->waitedCompSynced;
        sess->begunCompHz = sess->waitedCompHz;
        sess->begunCompModeId = sess->waitedCompModeId;
        sess->begunCompBridgeGen = sess->waitedCompBridgeGen;
        sess->begunPinnedView = sess->waitedPinnedView;
        sess->waitedPinnedView = {};
        if (!sess->begunPinnedView.hasRecord) {
            for (auto it = sess->locatedViewsHistory.begin(); it != sess->locatedViewsHistory.end(); ++it) {
                if (it->displayTime == sess->begunPredictedDisplayTime) {
                    sess->begunPinnedView = *it;
                    sess->locatedViewsHistory.erase(it);
                    break;
                }
            }
        }
        sess->waitedFrameId = 0;
        sess->waitedPredictedDisplayTime = 0;
        sess->waitedPredictedDisplayPeriod = 0;
        sess->waitedPeriodSource = PeriodSource::WAITING_POLL;
        sess->waitedDisplayHz = 0.0f;
        sess->waitedDisplayModeId = -1;
        sess->waitedDisplayW = 0;
        sess->waitedDisplayH = 0;
        sess->waitedBridgeGen = 0;
        sess->waitedSurfaceW = 0;
        sess->waitedSurfaceH = 0;
        sess->waitedCompSynced = true;
        sess->waitedCompHz = 0.0f;
        sess->waitedCompModeId = -1;
        sess->waitedCompBridgeGen = 0;
    }

    // Release next xrWaitFrame permit AFTER promoting waited -> begun (outside sess->mu).
    {
        std::lock_guard<std::mutex> fslk(sess->frameSyncMu);
        if (!sess->frameSyncRunning) {
            return XR_ERROR_SESSION_NOT_RUNNING;
        }
        sess->canWaitFrameReturn = true;
    }
    sess->frameSyncCv.notify_one();
    return ret;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEndFrame(
    XrSession session,
    const XrFrameEndInfo* frameEndInfo) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!frameEndInfo || frameEndInfo->type != XR_TYPE_FRAME_END_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (frameEndInfo->displayTime <= 0) {
        return XR_ERROR_TIME_INVALID;
    }
    if (frameEndInfo->environmentBlendMode != XR_ENVIRONMENT_BLEND_MODE_OPAQUE) {
        return XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED;
    }
    if (frameEndInfo->layerCount > kMaxPanels) {
        PX_LOGE("[LAYERS] submitted=%u maximum=%d",frameEndInfo->layerCount,kMaxPanels);
        return XR_ERROR_LAYER_LIMIT_EXCEEDED;
    }

    uint64_t frameIdx = 0;
    XrTime predictedDisplayTime = 0;
    XrTime predictedDisplayPeriod = 0;
    PeriodSource periodSource = PeriodSource::WAITING_POLL;
    float displayHz = 0.0f;
    int displayModeId = -1;
    int displayW = 0;
    int displayH = 0;
    int bridgeGen = 0;
    int surfaceW = 0;
    int surfaceH = 0;
    bool compSynced = true;
    float compHz = 0.0f;
    int compModeId = -1;
    int compBridgeGen = 0;
    bool viewLocated = false;
    ViewLocateStatus viewLocateStatus = ViewLocateStatus::NOT_LOCATED;
    XrResult viewLocateError = XR_SUCCESS;
    XrViewStateFlags viewValidFlags = 0;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        if (!sess->sessionRunning) return XR_ERROR_SESSION_NOT_RUNNING;
        if (sess->begunFrameId == 0) {
            sess->invalidCallCount++;
            return XR_ERROR_CALL_ORDER_INVALID;
        }
        frameIdx = sess->begunFrameId;
        predictedDisplayTime = sess->begunPredictedDisplayTime;
        predictedDisplayPeriod = sess->begunPredictedDisplayPeriod;
        periodSource = sess->begunPeriodSource;
        displayHz = sess->begunDisplayHz;
        displayModeId = sess->begunDisplayModeId;
        displayW = sess->begunDisplayW;
        displayH = sess->begunDisplayH;
        bridgeGen = sess->begunBridgeGen;
        surfaceW = sess->begunSurfaceW;
        surfaceH = sess->begunSurfaceH;
        compSynced = sess->begunCompSynced;
        compHz = sess->begunCompHz;
        compModeId = sess->begunCompModeId;
        compBridgeGen = sess->begunCompBridgeGen;
        sess->begunFrameId = 0;
        sess->begunPredictedDisplayTime = 0;
        sess->begunPredictedDisplayPeriod = 0;
        sess->begunPeriodSource = PeriodSource::WAITING_POLL;
        sess->begunDisplayHz = 0.0f;
        sess->begunDisplayModeId = -1;
        sess->begunDisplayW = 0;
        sess->begunDisplayH = 0;
        sess->begunBridgeGen = 0;
        sess->begunSurfaceW = 0;
        sess->begunSurfaceH = 0;
        sess->begunCompSynced = true;
        sess->begunCompHz = 0.0f;
        sess->begunCompModeId = -1;
        sess->begunCompBridgeGen = 0;
        // D2-R2 (Task C): Match strictly on frameEndInfo->displayTime (no cross-timestamp fallback).
        if (sess->begunPinnedView.hasRecord &&
            sess->begunPinnedView.displayTime == frameEndInfo->displayTime) {
            viewLocateStatus = sess->begunPinnedView.status;
            viewValidFlags = sess->begunPinnedView.flags;
            viewLocateError = sess->begunPinnedView.errorResult;
        } else {
            for (auto it = sess->locatedViewsHistory.begin(); it != sess->locatedViewsHistory.end(); ++it) {
                if (it->displayTime == frameEndInfo->displayTime) {
                    viewLocateStatus = it->status;
                    viewValidFlags = it->flags;
                    viewLocateError = it->errorResult;
                    sess->locatedViewsHistory.erase(it);
                    break;
                }
            }
        }
        viewLocated = (viewLocateStatus == ViewLocateStatus::VALID ||
                       viewLocateStatus == ViewLocateStatus::INVALID);
        // Clear ended frame's pinned slot and scoped extras; keep waitedPinnedView intact!
        sess->begunPinnedView = {};
        for (auto it = sess->locatedViewsHistory.begin(); it != sess->locatedViewsHistory.end();) {
            if (it->scopeFrameId <= frameIdx) {
                it = sess->locatedViewsHistory.erase(it);
            } else {
                ++it;
            }
        }
    }

    // Phase 1: Complete read-only validation BEFORE mutating any swapchain state,
    // transferring any fence, or enqueueing anything to the compositor.
    PulsarSwapchain* validatedSc[kMaxFrameImages]{};
    uint32_t validatedIdx[kMaxFrameImages]{};
    bool hasStereoLayer = false;
    const XrCompositionLayerProjection* projLayer = nullptr;
    CompositorFrameSubmit submit{};
    XrSwapchainSubImage panelImages[kMaxPanels]{};
    int panelCount = 0;
    const auto tracking = g_hostTracking ? g_hostTracking->sample(frameEndInfo->displayTime) : TrackingSample{};
    submit.headLive = tracking.headLive;
    submit.trackingEpoch = tracking.trackingSessionEpoch;
    submit.recenterSeq = tracking.recenterSeq;
    XrPosef projectionSpace = PoseIdentity();
    for (uint32_t i = 0; i < frameEndInfo->layerCount; ++i) {
        const auto* base = frameEndInfo->layers ? frameEndInfo->layers[i] : nullptr;
        if (!base) return XR_ERROR_LAYER_INVALID;
        const bool projection = base->type == XR_TYPE_COMPOSITION_LAYER_PROJECTION;
        const bool cylinder = base->type == XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR;
        if ((projection && projLayer) || (cylinder && !sess->instance->extCylinder) ||
            (!projection && !cylinder && base->type != XR_TYPE_COMPOSITION_LAYER_QUAD) ||
            (!projection && panelCount == kMaxPanels)) return XR_ERROR_LAYER_INVALID;
        auto* space = reinterpret_cast<PulsarSpace*>(base->space);
        {
            std::lock_guard<std::mutex> lk(sess->mu);
            if (!containsSpace(sess, space)) return XR_ERROR_HANDLE_INVALID;
        }
        const bool viewSpace = !space->isActionSpace && space->refType == XR_REFERENCE_SPACE_TYPE_VIEW;
        XrPosef spaceInLocal{};
        bool valid, orientation, position;
        if (viewSpace) {
            // A view-locked layer is defined even before the first head packet.
            spaceInLocal = space->poseInSpace;
        } else if (!resolveHostSpaceInLocal(space, tracking, valid, orientation, position, spaceInLocal) || !valid) {
            return XR_ERROR_LAYER_INVALID;
        }
        if (projection) {
            submit.projectionIndex = i;
            submit.projectionViewSpace = viewSpace;
            projectionSpace = spaceInLocal;
            projLayer = reinterpret_cast<const XrCompositionLayerProjection*>(base);
            if (projLayer->viewCount != 2 || !projLayer->views) return XR_ERROR_LAYER_INVALID;
            submit.projectionFlags = base->layerFlags;
            continue;
        }
        auto& panel = submit.panels[panelCount];
        XrPosef pose;
        if (cylinder) {
            const auto& cy = *reinterpret_cast<const XrCompositionLayerCylinderKHR*>(base);
            if (!std::isfinite(cy.radius) || cy.radius < 0 || !std::isfinite(cy.centralAngle) ||
                cy.centralAngle <= 0 || cy.centralAngle > 6.28318530718f ||
                !std::isfinite(cy.aspectRatio) || cy.aspectRatio <= 0) return XR_ERROR_VALIDATION_FAILURE;
            pose = cy.pose;
            panel.visibility = cy.eyeVisibility;
            panel.radius = cy.radius;
            panel.centralAngle = cy.centralAngle;
            // Radius zero denotes an infinitely distant cylinder. Use unit
            // angular coordinates and remove eye translation in the shader.
            const float arc = cy.centralAngle * (cy.radius == 0 ? 1.0f : cy.radius);
            panel.size = {arc, arc / cy.aspectRatio};
            panelImages[panelCount] = cy.subImage;
        } else {
            const auto& quad = *reinterpret_cast<const XrCompositionLayerQuad*>(base);
            pose = quad.pose;
            panel.visibility = quad.eyeVisibility;
            panel.size = quad.size;
            panelImages[panelCount] = quad.subImage;
        }
        if (!PoseIsValid(pose)) return XR_ERROR_POSE_INVALID;
        if (!std::isfinite(panel.size.width) || !std::isfinite(panel.size.height) ||
            panel.size.width <= 0 || panel.size.height <= 0 ||
            (panel.visibility != XR_EYE_VISIBILITY_BOTH && panel.visibility != XR_EYE_VISIBILITY_LEFT &&
             panel.visibility != XR_EYE_VISIBILITY_RIGHT)) return XR_ERROR_VALIDATION_FAILURE;
        panel.flags = base->layerFlags;
        panel.viewSpace = viewSpace;
        panel.localToPanel = PoseInverse(PoseMultiply(spaceInLocal, pose));
        ++panelCount;
    }
    if (frameEndInfo->layerCount) {
        for (int e = projLayer ? 0 : 2; e < 2 + panelCount; ++e) {
            if (e < 2) {
                const auto& v = projLayer->views[e];
                if (v.type != XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW) return XR_ERROR_VALIDATION_FAILURE;
                if (!PoseIsValid(v.pose)) return XR_ERROR_POSE_INVALID;
                if (!isValidFov(v.fov)) return XR_ERROR_VALIDATION_FAILURE;
            }
            const auto& sub = e >= 2 ? panelImages[e-2] : projLayer->views[e].subImage;
            auto* sc = castHandle<PulsarSwapchain>(sub.swapchain, kMagicSwapchain);
            if (!sc) {
                return XR_ERROR_HANDLE_INVALID;
            }
            {
                std::lock_guard<std::mutex> lk(sess->mu);
                if (!containsSwapchain(sess, sc)) return XR_ERROR_HANDLE_INVALID;
            }
            if (!sc->hasReleasedImage) {
                PX_LOGW("[FRAME] xrEndFrame rejected eye=%d swapchain with no released image", e);
                return XR_ERROR_LAYER_INVALID;
            }
            if (sub.imageArrayIndex >= sc->arraySize) {
                return XR_ERROR_VALIDATION_FAILURE;
            }
            const int64_t rx = sub.imageRect.offset.x;
            const int64_t ry = sub.imageRect.offset.y;
            const int64_t rw = sub.imageRect.extent.width;
            const int64_t rh = sub.imageRect.extent.height;
            if (rx < 0 || ry < 0 || rw <= 0 || rh <= 0 ||
                rx + rw > static_cast<int64_t>(sc->width) ||
                ry + rh > static_cast<int64_t>(sc->height)) {
                PX_LOGW("[FRAME] xrEndFrame rejected eye=%d rect=(%lld,%lld %lldx%lld) out of swapchain %ux%u",
                        e, static_cast<long long>(rx), static_cast<long long>(ry),
                        static_cast<long long>(rw), static_cast<long long>(rh),
                        sc->width, sc->height);
                return XR_ERROR_SWAPCHAIN_RECT_INVALID;
            }
            validatedSc[e] = sc;
            validatedIdx[e] = sc->lastReleasedIndex;
        }
        hasStereoLayer = projLayer != nullptr;
    }

    // Phase 2: Atomic commit (all checks succeeded).
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        sess->frameCounter++;
        if (hasStereoLayer) sess->stereoFrameCount++;
        else if (!frameEndInfo->layerCount) sess->emptyFrameCount++;
    }

    submit.frameIndex = frameIdx;
    submit.displayTime = frameEndInfo->displayTime;
    submit.predictedDisplayTime = predictedDisplayTime;
    submit.predictedDisplayPeriod = predictedDisplayPeriod;
    submit.submitMonoNs = nowMonotonicNs();
    submit.displayRefreshHz = displayHz;
    submit.displayModeId = displayModeId;
    submit.displayW = displayW;
    submit.displayH = displayH;
    submit.bridgeGeneration = bridgeGen;
    submit.surfaceW = surfaceW;
    submit.surfaceH = surfaceH;
    submit.compositorRefreshHz = compHz;
    submit.compositorModeId = compModeId;
    submit.compositorBridgeGen = compBridgeGen;
    submit.compositorModeSynced = compSynced;
    submit.periodSource = periodSource;
    submit.layerCount = frameEndInfo->layerCount;
    submit.hasStereoLayer = hasStereoLayer;
    submit.viewLocated = viewLocated;
    submit.viewLocateStatus = viewLocateStatus;
    submit.viewLocateError = viewLocateError;
    submit.viewStateFlags = viewValidFlags;

    if (frameEndInfo->layerCount) {
        for (int e = 0; e < 2; ++e) {
            XrPosef offset = PoseIdentity();
            offset.position.x = (e ? 0.5f : -0.5f) * Cv10OpticalParams::kIpdMeters;
            // A projection describes the camera used to render its own image.
            // Other layers use the tracked eye, even with a rotated or offset camera.
            const XrPosef eye = PoseMultiply(tracking.headPose, offset);
            if (projLayer) {
                submit.sourceEye[e] = PoseMultiply(projectionSpace, projLayer->views[e].pose).orientation;
            }
            for (int i = 0; i < panelCount; ++i) {
                auto& panel = submit.panels[i];
                panel.eyeInQuad[e] = PoseMultiply(panel.localToPanel, panel.viewSpace ? offset : eye);
            }
        }
        for (int e = projLayer ? 0 : 2; e < 2 + panelCount; ++e) {
            const auto& sub = e >= 2 ? panelImages[e-2] : projLayer->views[e].subImage;
            auto& dst = submit.image(e);
            if (e < 2) dst.fov = projLayer->views[e].fov;
            PulsarSwapchain* sc = validatedSc[e];
            const uint32_t idx = validatedIdx[e];

            if (sc->syncState && idx < sc->syncState->slots.size()) {
                SlotSync& slot = sc->syncState->slots[idx];
                std::lock_guard<std::mutex> slk(slot.mu);
                dst.writeGeneration = slot.writeGeneration;
                slot.pendingRefs++;
                slot.inUseByCompositor = true;
            }

#ifdef XR_USE_GRAPHICS_API_VULKAN
            dst.vk = sc->images[idx].vk;
#endif
            dst.glTexture = sc->images[idx].glTexture;
            if (sc->arraySize == 2) dst.arrayLayer = static_cast<int32_t>(sub.imageArrayIndex);
            dst.format = sc->format;
            dst.rectX = sub.imageRect.offset.x;
            dst.rectY = sub.imageRect.offset.y;
            dst.rectW = sub.imageRect.extent.width;
            dst.rectH = sub.imageRect.extent.height;
            dst.texW = static_cast<int32_t>(sc->width);
            dst.texH = static_cast<int32_t>(sc->height);
            dst.imageIndex = idx;
            dst.writeDoneFence = sc->images[idx].writeDoneFence;
            sc->images[idx].writeDoneFence = nullptr;
            dst.syncState = sc->syncState;
        }
    }

    if (frameIdx <= 5 || (frameIdx % 60 == 0)) {
        for (int i = 0; i < panelCount; ++i) {
            const auto& p = submit.panels[i];
            PX_LOGI("[LAYERS] f=%llu panel=%d type=%s view=%d size=%.3fx%.3f radius=%.3f arc=%.3f rect=%dx%d eye=%d",
                    static_cast<unsigned long long>(frameIdx),i,p.centralAngle>0?"cylinder":"quad",
                    p.viewSpace,p.size.width,p.size.height,p.radius,p.centralAngle,
                    p.image.rectW,p.image.rectH,p.visibility);
        }
        PX_LOGI("[FRAME] END_FRAME f=%llu t=%lld viewLocated=%d viewStatus=%s viewValid=0x%llx layers=%u stereo=%d "
                "imgL=%u imgR=%u poseSource=%s",
                static_cast<unsigned long long>(frameIdx),
                static_cast<long long>(frameEndInfo->displayTime),
                viewLocated ? 1 : 0,
                viewLocateStatusName(viewLocateStatus),
                static_cast<unsigned long long>(viewValidFlags),
                frameEndInfo->layerCount, submit.hasStereoLayer ? 1 : 0,
                submit.eyes[0].imageIndex, submit.eyes[1].imageIndex,
                g_hostTracking?"PLSR":"TEST_POSE_ONLY");
    }

    if (sess->compositor) {
        sess->compositor->submitFrame(submit);
#ifdef XR_USE_GRAPHICS_API_VULKAN
        if (sess->vulkan && sess->vulkan->getOutputStatus(nullptr) == OutputStatus::FAILED)
            return XR_ERROR_RUNTIME_FAILURE;
#endif
    }
    return XR_SUCCESS;
}

// -----------------------------------------------------------------------------
// Paths & Actions (Honest inactive state: zero fake controllers or bindings)
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrStringToPath(
    XrInstance instance,
    const char* pathString,
    XrPath* path) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!path) return XR_ERROR_VALIDATION_FAILURE;
    if (!isValidOpenXrPathSyntax(pathString)) return XR_ERROR_PATH_FORMAT_INVALID;

    std::lock_guard<std::mutex> lk(inst->mu);
    auto it = inst->pathToId.find(pathString);
    if (it != inst->pathToId.end()) {
        *path = it->second;
        return XR_SUCCESS;
    }
    const XrPath id = inst->nextPath++;
    inst->pathToId.emplace(pathString, id);
    inst->idToPath.emplace(id, pathString);
    *path = id;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrPathToString(
    XrInstance instance,
    XrPath path,
    uint32_t bufferCapacityInput,
    uint32_t* bufferCountOutput,
    char* buffer) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!bufferCountOutput) return XR_ERROR_VALIDATION_FAILURE;
    if (path == XR_NULL_PATH) return XR_ERROR_PATH_INVALID;

    std::lock_guard<std::mutex> lk(inst->mu);
    auto it = inst->idToPath.find(path);
    if (it == inst->idToPath.end()) return XR_ERROR_PATH_INVALID;

    const uint32_t needed = static_cast<uint32_t>(it->second.size() + 1);
    *bufferCountOutput = needed;
    if (bufferCapacityInput == 0) return XR_SUCCESS;
    if (bufferCapacityInput < needed || !buffer) return XR_ERROR_SIZE_INSUFFICIENT;
    std::memcpy(buffer, it->second.c_str(), needed);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateActionSet(
    XrInstance instance,
    const XrActionSetCreateInfo* createInfo,
    XrActionSet* actionSet) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !actionSet || createInfo->type != XR_TYPE_ACTION_SET_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (createInfo->actionSetName[0] == '\0') return XR_ERROR_NAME_INVALID;
    if (createInfo->localizedActionSetName[0] == '\0') return XR_ERROR_LOCALIZED_NAME_INVALID;

    auto* as = new PulsarActionSet();
    as->instance = inst;
    as->name = createInfo->actionSetName;
    as->localizedName = createInfo->localizedActionSetName;
    as->priority = createInfo->priority;

    {
        std::lock_guard<std::mutex> lk(inst->mu);
        for (auto* existing : inst->actionSets) {
            if (existing->name == as->name) {
                delete as;
                return XR_ERROR_NAME_DUPLICATED;
            }
            if (existing->localizedName == as->localizedName) {
                delete as;
                return XR_ERROR_LOCALIZED_NAME_DUPLICATED;
            }
        }
        inst->actionSets.push_back(as);
    }
    *actionSet = reinterpret_cast<XrActionSet>(as);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroyActionSet(XrActionSet actionSet) {
    auto* as = castHandle<PulsarActionSet>(actionSet, kMagicActionSet);
    if (!as) return XR_ERROR_HANDLE_INVALID;
    for (auto* act : as->actions) {
        act->magic = 0;
        delete act;
    }
    as->actions.clear();
    if (as->instance) {
        std::lock_guard<std::mutex> lk(as->instance->mu);
        auto& v = as->instance->actionSets;
        v.erase(std::remove(v.begin(), v.end(), as), v.end());
    }
    as->magic = 0;
    delete as;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateAction(
    XrActionSet actionSet,
    const XrActionCreateInfo* createInfo,
    XrAction* action) {
    auto* as = castHandle<PulsarActionSet>(actionSet, kMagicActionSet);
    if (!as) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !action || createInfo->type != XR_TYPE_ACTION_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (as->attached) return XR_ERROR_ACTIONSETS_ALREADY_ATTACHED;
    if (createInfo->actionName[0] == '\0') return XR_ERROR_NAME_INVALID;
    if (createInfo->localizedActionName[0] == '\0') return XR_ERROR_LOCALIZED_NAME_INVALID;

    for (auto* existing : as->actions) {
        if (existing->name == createInfo->actionName) return XR_ERROR_NAME_DUPLICATED;
        if (existing->localizedName == createInfo->localizedActionName) return XR_ERROR_LOCALIZED_NAME_DUPLICATED;
    }

    auto* act = new PulsarAction();
    act->actionSet = as;
    act->type = createInfo->actionType;
    act->name = createInfo->actionName;
    act->localizedName = createInfo->localizedActionName;
    for (uint32_t i = 0; i < createInfo->countSubactionPaths; ++i) {
        act->subactionPaths.push_back(createInfo->subactionPaths[i]);
    }
    as->actions.push_back(act);
    *action = reinterpret_cast<XrAction>(act);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrDestroyAction(XrAction action) {
    auto* act = castHandle<PulsarAction>(action, kMagicAction);
    if (!act) return XR_ERROR_HANDLE_INVALID;
    if (act->actionSet) {
        auto& v = act->actionSet->actions;
        v.erase(std::remove(v.begin(), v.end(), act), v.end());
    }
    act->magic = 0;
    delete act;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrSuggestInteractionProfileBindings(
    XrInstance instance,
    const XrInteractionProfileSuggestedBinding* suggestedBindings) {
    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) return XR_ERROR_HANDLE_INVALID;
    if (!suggestedBindings || suggestedBindings->type != XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (suggestedBindings->interactionProfile == XR_NULL_PATH) {
        return XR_ERROR_PATH_INVALID;
    }
    // Keep the profile with each binding. Clients may suggest several for the same action.
    std::lock_guard<std::mutex> lk(inst->mu);
    const auto profile = inst->idToPath.find(suggestedBindings->interactionProfile);
    if (profile == inst->idToPath.end()) return XR_ERROR_PATH_INVALID;
    if (profile->second == "/interaction_profiles/khr/generic_controller" && !inst->extGenericController)
        return XR_ERROR_PATH_UNSUPPORTED;
    for (uint32_t i = 0; i < suggestedBindings->countSuggestedBindings; ++i) {
        const auto& sb = suggestedBindings->suggestedBindings[i];
        auto* act = castHandle<PulsarAction>(sb.action, kMagicAction);
        auto it = inst->idToPath.find(sb.binding);
        if (act && it != inst->idToPath.end()) {
            inst->suggestedActionBindings[act].push_back({suggestedBindings->interactionProfile, it->second});
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrCreateActionSpace(
    XrSession session,
    const XrActionSpaceCreateInfo* createInfo,
    XrSpace* space) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!createInfo || !space || createInfo->type != XR_TYPE_ACTION_SPACE_CREATE_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    auto* act = castHandle<PulsarAction>(createInfo->action, kMagicAction);
    if (!act) return XR_ERROR_HANDLE_INVALID;
    if (act->type != XR_ACTION_TYPE_POSE_INPUT) return XR_ERROR_ACTION_TYPE_MISMATCH;
    if (!PoseIsValid(createInfo->poseInActionSpace)) return XR_ERROR_POSE_INVALID;

    auto* sp = new PulsarSpace();
    sp->session = sess;
    sp->isActionSpace = true;
    sp->action = act;
    sp->subactionPath = createInfo->subactionPath;
    sp->poseInSpace = createInfo->poseInActionSpace;
    sp->poseInSpace.orientation = NormalizeQuat(sp->poseInSpace.orientation);

    {
        std::lock_guard<std::mutex> lk(sess->mu);
        sess->spaces.push_back(sp);
    }
    *space = reinterpret_cast<XrSpace>(sp);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrAttachSessionActionSets(
    XrSession session,
    const XrSessionActionSetsAttachInfo* attachInfo) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!attachInfo || attachInfo->type != XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }

    std::lock_guard<std::mutex> lk(sess->mu);
    if (sess->actionSetsAttached) return XR_ERROR_ACTIONSETS_ALREADY_ATTACHED;
    for (uint32_t i = 0; i < attachInfo->countActionSets; ++i) {
        auto* as = castHandle<PulsarActionSet>(attachInfo->actionSets[i], kMagicActionSet);
        if (!as) return XR_ERROR_HANDLE_INVALID;
        as->attached = true;
        sess->attachedActionSets.insert(as);
    }
    sess->actionSetsAttached = true;
    // The PLSR controller session selects the profile at attach time. Per-frame
    // tracking loss invalidates poses, not the device type.
    if (g_hostTracking) {
        auto* inst = sess->instance;
        std::lock_guard<std::mutex> ilk(inst->mu);
        // Pick the most expressive profile actually bound for each hand.
        // Suggestion order is arbitrary, and the two hands can differ.
        for (const char* name : {"/interaction_profiles/khr/generic_controller",
                                 "/interaction_profiles/khr/simple_controller"}) {
            const auto profile = inst->pathToId.find(name);
            if (profile == inst->pathToId.end()) continue;
            for (const auto* set : sess->attachedActionSets) {
                for (auto* action : set->actions) {
                    const auto it = inst->suggestedActionBindings.find(action);
                    if (it == inst->suggestedActionBindings.end()) continue;
                    for (const auto& binding : it->second) {
                        if (binding.profile != profile->second) continue;
                        for (int h = 0; h < 2; ++h) {
                            if (sess->controllerProfile[h]) continue;
                            const char* prefix = h ? "/user/hand/right/input/" : "/user/hand/left/input/";
                            if (binding.path.rfind(prefix, 0) != 0) continue;
                            sess->controllerProfile[h] = binding.profile;
                            PX_LOGI("[XR-02] controller hand=%d profile=%s", h, name);
                        }
                    }
                }
            }
        }
        sess->profileChangePending = sess->controllerProfile[0] || sess->controllerProfile[1];
    }
    PX_LOGI("[XR-02] xrAttachSessionActionSets count=%u", attachInfo->countActionSets);
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrSyncActions(
    XrSession session,
    const XrActionsSyncInfo* syncInfo) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!syncInfo || syncInfo->type != XR_TYPE_ACTIONS_SYNC_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }

    XrSessionState curState;
    bool attached;
    {
        std::lock_guard<std::mutex> lk(sess->mu);
        curState = sess->state;
        attached = sess->actionSetsAttached;
    }
    if (!attached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    if (g_hostTracking) {
        if (curState != XR_SESSION_STATE_FOCUSED) {
            std::lock_guard<std::mutex> lk(sess->mu);
            sess->syncedFocused = false;
            sess->activeSyncFilters.clear();
            return XR_SESSION_NOT_FOCUSED;
        }
        // Validate activeActionSets strictly against attached sets.
        std::vector<std::pair<PulsarActionSet*, XrPath>> filters;
        if (syncInfo->countActiveActionSets > 0 && !syncInfo->activeActionSets) {
            return XR_ERROR_VALIDATION_FAILURE;
        }
        for (uint32_t i = 0; i < syncInfo->countActiveActionSets; ++i) {
            auto* as = castHandle<PulsarActionSet>(syncInfo->activeActionSets[i].actionSet, kMagicActionSet);
            if (!as) return XR_ERROR_HANDLE_INVALID;
            {
                std::lock_guard<std::mutex> lk(sess->mu);
                if (sess->attachedActionSets.find(as) == sess->attachedActionSets.end()) {
                    return XR_ERROR_ACTIONSET_NOT_ATTACHED;
                }
            }
            filters.emplace_back(as, syncInfo->activeActionSets[i].subactionPath);
        }

        const int64_t sampleNow = trackingNowNs();
        const TrackingSample ts = g_hostTracking->sample(sampleNow);
        std::lock_guard<std::mutex> lk(sess->mu);
        // T2-R1: If PLSR tracking session epoch advanced (e.g. SESSION_END + restart between
        // two xrSyncActions calls with NO intermediate sync), clear ALL action & hand history
        // so the new PLSR session starts fresh (no inherited buttons, sticks, edges, or lastChangeTime).
        // Same-session recenter does NOT bump trackingSessionEpoch and preserves action history.
        if (sess->hasSyncedTrackingEpoch && ts.trackingSessionEpoch != sess->syncedTrackingEpoch) {
            sess->syncedBoolStates.clear();
            sess->syncedFloatStates.clear();
            sess->syncedCombinedFloatStates.clear();
            sess->syncedVec2States.clear();
            sess->syncedCombinedBoolStates.clear();
            sess->syncedCombinedVec2States.clear();
            sess->syncedHands[0] = PulsarSession::SyncedHandInput{};
            sess->syncedHands[1] = PulsarSession::SyncedHandInput{};
        }
        sess->hasSyncedTrackingEpoch = true;
        sess->syncedTrackingEpoch = ts.trackingSessionEpoch;
        sess->hasSyncedTracking = true;
        sess->syncedFocused = true;
        sess->activeSyncFilters = std::move(filters);
        for (int s = 0; s < 2; ++s) {
            auto& dst = sess->syncedHands[s];
            const auto& src = ts.hands[s];
            dst.live = src.live;
            dst.state = src.state;
            dst.aimPose = src.aimPose;
            dst.hasInput = src.hasInput;
            if (src.hasInput && src.live) {
                dst.buttonsChanged = (src.buttons != dst.prevButtons);
                dst.buttons = src.buttons;
                dst.prevButtons = src.buttons;
                if (dst.buttonsChanged) dst.buttonsLastChangeTime = sampleNow;
                dst.stickChanged = (std::fabs(src.stickX - dst.prevStickX) > 1e-5f ||
                                    std::fabs(src.stickY - dst.prevStickY) > 1e-5f);
                dst.stickX = src.stickX;
                dst.stickY = src.stickY;
                dst.prevStickX = src.stickX;
                dst.prevStickY = src.stickY;
                if (dst.stickChanged) dst.stickLastChangeTime = sampleNow;
            } else {
                // On invalidation / occlusion / session end: zero state with NO synthetic click!
                dst.buttonsChanged = false;
                dst.buttons = 0;
                dst.prevButtons = 0;
                dst.stickChanged = false;
                dst.stickX = 0.0f;
                dst.stickY = 0.0f;
                dst.prevStickX = 0.0f;
                dst.prevStickY = 0.0f;
            }
        }

        // Only explicitly bound inputs in active action sets contribute to this sync.
        if (sess->instance) {
            std::lock_guard<std::mutex> ilk(sess->instance->mu);
            for (const auto& entry : sess->instance->suggestedActionBindings) {
                PulsarAction* act = entry.first;
                if (!act) continue;
                for (int s = 0; s < 2; ++s) {
                    const char* prefix = (s == 0) ? "/user/hand/left/" : "/user/hand/right/";
                    const bool filterActive = isActionActiveInSyncLocked(sess, sess->instance, act, s);
                    const auto& hs = sess->syncedHands[s];

                    if (act->type == XR_ACTION_TYPE_BOOLEAN_INPUT) {
                        uint32_t boundMask = 0;
                        for (const auto& kv : entry.second) {
                            if (sess->controllerProfile[s] && kv.profile != sess->controllerProfile[s]) continue;
                            if (kv.path.rfind(prefix, 0) == 0) boundMask |= buttonMask(kv.path, s);
                        }
                        auto& st = sess->syncedBoolStates[{act, s}];
                        if (filterActive && boundMask != 0 && hs.live && hs.hasInput) {
                            const bool wasActive = st.valid;
                            const bool cur = ((hs.buttons & boundMask) != 0);
                            const bool changed = wasActive && (cur != st.prev);
                            st.valid = true;
                            st.current = cur;
                            st.changed = changed;
                            st.prev = cur;
                            if (!wasActive || changed) st.lastChangeTime = sampleNow;
                        } else {
                            st.valid = false;
                            st.current = false;
                            st.prev = false;
                            st.changed = false;
                            st.lastChangeTime = 0;
                        }
                    } else if (act->type == XR_ACTION_TYPE_FLOAT_INPUT) {
                        bool bound = false;
                        float value = 0;
                        for (const auto& kv : entry.second) {
                            if (sess->controllerProfile[s] && kv.profile != sess->controllerProfile[s]) continue;
                            if (kv.path.rfind(prefix, 0) != 0) continue;
                            const uint32_t mask = buttonMask(kv.path, s);
                            if (!mask) continue;
                            bound = true;
                            uint32_t raw = hs.buttons & mask;
                            if (mask == 0x00ff0000u) raw >>= 16;
                            const bool analog = mask == 0x0000ffffu || mask == 0x00ff0000u;
                            value = std::max(value, analog ? std::min(1.0f, raw / 4.0f) : float(raw != 0));
                        }
                        sess->syncedFloatStates[{act, s}].update(
                            filterActive && bound && hs.live && hs.hasInput, value, sampleNow);
                    } else if (act->type == XR_ACTION_TYPE_VECTOR2F_INPUT) {
                        const std::string stickPath = std::string(prefix) + "input/thumbstick";
                        bool hasStick = false;
                        for (const auto& kv : entry.second) {
                            if (sess->controllerProfile[s] && kv.profile != sess->controllerProfile[s]) continue;
                            if (kv.path == stickPath) {
                                hasStick = true;
                                break;
                            }
                        }
                        auto& st = sess->syncedVec2States[{act, s}];
                        if (filterActive && hasStick && hs.live && hs.hasInput) {
                            const bool wasActive = st.valid;
                            const XrVector2f cur{hs.stickX, hs.stickY};
                            const bool changed = wasActive && (std::fabs(cur.x - st.prev.x) > 1e-5f ||
                                                               std::fabs(cur.y - st.prev.y) > 1e-5f);
                            st.valid = true;
                            st.current = cur;
                            st.changed = changed;
                            st.prev = cur;
                            if (!wasActive || changed) st.lastChangeTime = sampleNow;
                        } else {
                            st.valid = false;
                            st.current = XrVector2f{0.0f, 0.0f};
                            st.prev = XrVector2f{0.0f, 0.0f};
                            st.changed = false;
                            st.lastChangeTime = 0;
                        }
                    }
                }
                // E2: Combine all active subaction sources (OR for bool, max squared magnitude for vec2)
                // and apply E1's (wasActive && changed) rule to the combined state for XR_NULL_PATH queries.
                if (act->type == XR_ACTION_TYPE_BOOLEAN_INPUT) {
                    bool anyActive = false;
                    bool combinedCur = false;
                    for (int s = 0; s < 2; ++s) {
                        const auto& st = sess->syncedBoolStates[{act, s}];
                        if (st.valid) {
                            anyActive = true;
                            combinedCur = combinedCur || st.current;
                        }
                    }
                    auto& cst = sess->syncedCombinedBoolStates[act];
                    if (anyActive) {
                        const bool wasActive = cst.valid;
                        const bool changed = wasActive && (combinedCur != cst.prev);
                        cst.valid = true;
                        cst.current = combinedCur;
                        cst.changed = changed;
                        cst.prev = combinedCur;
                        if (!wasActive || changed) cst.lastChangeTime = sampleNow;
                    } else {
                        cst.valid = false;
                        cst.current = false;
                        cst.prev = false;
                        cst.changed = false;
                        cst.lastChangeTime = 0;
                    }
                } else if (act->type == XR_ACTION_TYPE_FLOAT_INPUT) {
                    const auto& left = sess->syncedFloatStates.at({act, 0});
                    const auto& right = sess->syncedFloatStates.at({act, 1});
                    sess->syncedCombinedFloatStates[act].update(left.valid || right.valid,
                        std::max(left.current, right.current), sampleNow);
                } else if (act->type == XR_ACTION_TYPE_VECTOR2F_INPUT) {
                    bool anyActive = false;
                    float bestMag2 = -1.0f;
                    XrVector2f combinedCur{0.0f, 0.0f};
                    for (int s = 0; s < 2; ++s) {
                        const auto& st = sess->syncedVec2States[{act, s}];
                        if (st.valid) {
                            const float mag2 = st.current.x * st.current.x + st.current.y * st.current.y;
                            if (!anyActive || mag2 > bestMag2) {
                                anyActive = true;
                                bestMag2 = mag2;
                                combinedCur = st.current;
                            }
                        }
                    }
                    auto& cst = sess->syncedCombinedVec2States[act];
                    if (anyActive) {
                        const bool wasActive = cst.valid;
                        const bool changed = wasActive && (std::fabs(combinedCur.x - cst.prev.x) > 1e-5f ||
                                                           std::fabs(combinedCur.y - cst.prev.y) > 1e-5f);
                        cst.valid = true;
                        cst.current = combinedCur;
                        cst.changed = changed;
                        cst.prev = combinedCur;
                        if (!wasActive || changed) cst.lastChangeTime = sampleNow;
                    } else {
                        cst.valid = false;
                        cst.current = XrVector2f{0.0f, 0.0f};
                        cst.prev = XrVector2f{0.0f, 0.0f};
                        cst.changed = false;
                        cst.lastChangeTime = 0;
                    }
                }
            }
        }
        return XR_SUCCESS;
    }
    return (curState == XR_SESSION_STATE_FOCUSED) ? XR_SUCCESS : XR_SESSION_NOT_FOCUSED;
}

static bool validateActionQuery(XrSession session, const XrActionStateGetInfo* getInfo, XrActionType expected) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess || !getInfo || getInfo->type != XR_TYPE_ACTION_STATE_GET_INFO) return false;
    auto* act = castHandle<PulsarAction>(getInfo->action, kMagicAction);
    if (!act || act->type != expected) return false;
    return true;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetActionStateBoolean(
    XrSession session,
    const XrActionStateGetInfo* getInfo,
    XrActionStateBoolean* state) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!state || state->type != XR_TYPE_ACTION_STATE_BOOLEAN) return XR_ERROR_VALIDATION_FAILURE;
    if (!validateActionQuery(session, getInfo, XR_ACTION_TYPE_BOOLEAN_INPUT)) {
        return XR_ERROR_ACTION_TYPE_MISMATCH;
    }
    if (!sess->actionSetsAttached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    state->currentState = XR_FALSE;
    state->changedSinceLastSync = XR_FALSE;
    state->lastChangeTime = 0;
    state->isActive = XR_FALSE;
    if (g_hostTracking && sess->hasSyncedTracking && sess->syncedFocused && sess->instance) {
        auto* act = castHandle<PulsarAction>(getInfo->action, kMagicAction);
        std::string subStr;
        {
            std::lock_guard<std::mutex> lk(sess->instance->mu);
            if (getInfo->subactionPath != XR_NULL_PATH && sess->instance->idToPath.count(getInfo->subactionPath)) {
                subStr = sess->instance->idToPath.at(getInfo->subactionPath);
            }
        }
        std::lock_guard<std::mutex> slk(sess->mu);
        if (getInfo->subactionPath == XR_NULL_PATH) {
            auto it = sess->syncedCombinedBoolStates.find(act);
            if (it != sess->syncedCombinedBoolStates.end() && it->second.valid) {
                state->isActive = XR_TRUE;
                state->currentState = it->second.current ? XR_TRUE : XR_FALSE;
                state->changedSinceLastSync = it->second.changed ? XR_TRUE : XR_FALSE;
                state->lastChangeTime = it->second.lastChangeTime;
            }
        } else {
            for (int s = 0; s < 2; ++s) {
                const char* handStr = (s == 0) ? "/user/hand/left" : "/user/hand/right";
                if (subStr != handStr) continue;
                auto it = sess->syncedBoolStates.find({act, s});
                if (it != sess->syncedBoolStates.end() && it->second.valid) {
                    state->isActive = XR_TRUE;
                    state->currentState = it->second.current ? XR_TRUE : XR_FALSE;
                    state->changedSinceLastSync = it->second.changed ? XR_TRUE : XR_FALSE;
                    state->lastChangeTime = it->second.lastChangeTime;
                    break;
                }
            }
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetActionStateFloat(
    XrSession session,
    const XrActionStateGetInfo* getInfo,
    XrActionStateFloat* state) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!state || state->type != XR_TYPE_ACTION_STATE_FLOAT) return XR_ERROR_VALIDATION_FAILURE;
    if (!validateActionQuery(session, getInfo, XR_ACTION_TYPE_FLOAT_INPUT)) {
        return XR_ERROR_ACTION_TYPE_MISMATCH;
    }
    if (!sess->actionSetsAttached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    state->currentState = 0.0f;
    state->changedSinceLastSync = XR_FALSE;
    state->lastChangeTime = 0;
    state->isActive = XR_FALSE;
    if (!g_hostTracking || !sess->instance) return XR_SUCCESS;
    auto* act = castHandle<PulsarAction>(getInfo->action, kMagicAction);
    std::lock_guard<std::mutex> lock(sess->mu);
    if (!sess->hasSyncedTracking || !sess->syncedFocused) return XR_SUCCESS;
    const PulsarSession::SyncedFloatState* synced = nullptr;
    if (getInfo->subactionPath == XR_NULL_PATH) {
        auto it = sess->syncedCombinedFloatStates.find(act);
        if (it != sess->syncedCombinedFloatStates.end()) synced = &it->second;
    } else {
        std::lock_guard<std::mutex> ilock(sess->instance->mu);
        auto path = sess->instance->idToPath.find(getInfo->subactionPath);
        if (path == sess->instance->idToPath.end()) return XR_ERROR_PATH_INVALID;
        for (int hand = 0; hand < 2; ++hand) {
            if (path->second != (hand ? "/user/hand/right" : "/user/hand/left")) continue;
            auto it = sess->syncedFloatStates.find({act, hand});
            if (it != sess->syncedFloatStates.end()) synced = &it->second;
        }
    }
    if (synced && synced->valid) {
        state->isActive = XR_TRUE;
        state->currentState = synced->current;
        state->changedSinceLastSync = synced->changed;
        state->lastChangeTime = synced->lastChangeTime;
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetActionStateVector2f(
    XrSession session,
    const XrActionStateGetInfo* getInfo,
    XrActionStateVector2f* state) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!state || state->type != XR_TYPE_ACTION_STATE_VECTOR2F) return XR_ERROR_VALIDATION_FAILURE;
    if (!validateActionQuery(session, getInfo, XR_ACTION_TYPE_VECTOR2F_INPUT)) {
        return XR_ERROR_ACTION_TYPE_MISMATCH;
    }
    if (!sess->actionSetsAttached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    state->currentState = XrVector2f{0.0f, 0.0f};
    state->changedSinceLastSync = XR_FALSE;
    state->lastChangeTime = 0;
    state->isActive = XR_FALSE;
    if (g_hostTracking && sess->hasSyncedTracking && sess->syncedFocused && sess->instance) {
        auto* act = castHandle<PulsarAction>(getInfo->action, kMagicAction);
        std::string subStr;
        {
            std::lock_guard<std::mutex> lk(sess->instance->mu);
            if (getInfo->subactionPath != XR_NULL_PATH && sess->instance->idToPath.count(getInfo->subactionPath)) {
                subStr = sess->instance->idToPath.at(getInfo->subactionPath);
            }
        }
        std::lock_guard<std::mutex> slk(sess->mu);
        if (getInfo->subactionPath == XR_NULL_PATH) {
            auto it = sess->syncedCombinedVec2States.find(act);
            if (it != sess->syncedCombinedVec2States.end() && it->second.valid) {
                state->isActive = XR_TRUE;
                state->currentState = it->second.current;
                state->changedSinceLastSync = it->second.changed ? XR_TRUE : XR_FALSE;
                state->lastChangeTime = it->second.lastChangeTime;
            }
        } else {
            for (int s = 0; s < 2; ++s) {
                const char* handStr = (s == 0) ? "/user/hand/left" : "/user/hand/right";
                if (subStr != handStr) continue;
                auto it = sess->syncedVec2States.find({act, s});
                if (it != sess->syncedVec2States.end() && it->second.valid) {
                    state->isActive = XR_TRUE;
                    state->currentState = it->second.current;
                    state->changedSinceLastSync = it->second.changed ? XR_TRUE : XR_FALSE;
                    state->lastChangeTime = it->second.lastChangeTime;
                    break;
                }
            }
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetActionStatePose(
    XrSession session,
    const XrActionStateGetInfo* getInfo,
    XrActionStatePose* state) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!state || state->type != XR_TYPE_ACTION_STATE_POSE) return XR_ERROR_VALIDATION_FAILURE;
    if (!validateActionQuery(session, getInfo, XR_ACTION_TYPE_POSE_INPUT)) {
        return XR_ERROR_ACTION_TYPE_MISMATCH;
    }
    std::lock_guard<std::mutex> slk(sess->mu);
    if (!sess->actionSetsAttached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    state->isActive = XR_FALSE;
    if (g_hostTracking && sess->hasSyncedTracking && sess->syncedFocused && sess->instance) {
        auto* act = castHandle<PulsarAction>(getInfo->action, kMagicAction);
        std::lock_guard<std::mutex> ilk(sess->instance->mu);
        bool grip = false;
        const int hand = boundPoseHandLocked(sess, act, getInfo->subactionPath, grip);
        if (hand >= 0 && sess->syncedHands[hand].live && sess->syncedHands[hand].state > 0) {
            state->isActive = XR_TRUE;
        }
    }
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetCurrentInteractionProfile(
    XrSession session,
    XrPath topLevelUserPath,
    XrInteractionProfileState* interactionProfile) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!interactionProfile || interactionProfile->type != XR_TYPE_INTERACTION_PROFILE_STATE) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    if (topLevelUserPath == XR_NULL_PATH) return XR_ERROR_PATH_INVALID;
    std::lock_guard<std::mutex> slk(sess->mu);
    if (!sess->actionSetsAttached) return XR_ERROR_ACTIONSET_NOT_ATTACHED;
    std::lock_guard<std::mutex> ilk(sess->instance->mu);
    const auto path = sess->instance->idToPath.find(topLevelUserPath);
    if (path == sess->instance->idToPath.end()) return XR_ERROR_PATH_INVALID;
    interactionProfile->interactionProfile = XR_NULL_PATH;
    if (path->second == "/user/hand/left") interactionProfile->interactionProfile = sess->controllerProfile[0];
    if (path->second == "/user/hand/right") interactionProfile->interactionProfile = sess->controllerProfile[1];
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrEnumerateBoundSourcesForAction(
    XrSession session,
    const XrBoundSourcesForActionEnumerateInfo* enumerateInfo,
    uint32_t sourceCapacityInput,
    uint32_t* sourceCountOutput,
    XrPath* /*sources*/) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!enumerateInfo || enumerateInfo->type != XR_TYPE_BOUND_SOURCES_FOR_ACTION_ENUMERATE_INFO ||
        !sourceCountOutput) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    (void)sourceCapacityInput;
    *sourceCountOutput = 0;
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetInputSourceLocalizedName(
    XrSession session,
    const XrInputSourceLocalizedNameGetInfo* getInfo,
    uint32_t bufferCapacityInput,
    uint32_t* bufferCountOutput,
    char* buffer) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!getInfo || getInfo->type != XR_TYPE_INPUT_SOURCE_LOCALIZED_NAME_GET_INFO ||
        !bufferCountOutput) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    *bufferCountOutput = 1;
    if (bufferCapacityInput == 0) return XR_SUCCESS;
    if (!buffer) return XR_ERROR_SIZE_INSUFFICIENT;
    buffer[0] = '\0';
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrApplyHapticFeedback(
    XrSession session,
    const XrHapticActionInfo* hapticActionInfo,
    const XrHapticBaseHeader* /*hapticFeedback*/) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!hapticActionInfo || hapticActionInfo->type != XR_TYPE_HAPTIC_ACTION_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    // No active hardware in XR-01/XR-02: ignored per OpenXR spec.
    return XR_SUCCESS;
}

XRAPI_ATTR XrResult XRAPI_CALL px_xrStopHapticFeedback(
    XrSession session,
    const XrHapticActionInfo* hapticActionInfo) {
    auto* sess = castHandle<PulsarSession>(session, kMagicSession);
    if (!sess) return XR_ERROR_HANDLE_INVALID;
    if (!hapticActionInfo || hapticActionInfo->type != XR_TYPE_HAPTIC_ACTION_INFO) {
        return XR_ERROR_VALIDATION_FAILURE;
    }
    return XR_SUCCESS;
}

#endif  // PULSAR_XR01_ONLY

// -----------------------------------------------------------------------------
// Function Dispatch & Loader Negotiation
// -----------------------------------------------------------------------------

XRAPI_ATTR XrResult XRAPI_CALL px_xrGetInstanceProcAddr(
    XrInstance instance,
    const char* name,
    PFN_xrVoidFunction* function) {
    if (!function) return XR_ERROR_VALIDATION_FAILURE;
    *function = nullptr;
    if (!name || name[0] == '\0') return XR_ERROR_VALIDATION_FAILURE;

    // Pre-instance whitelist (OpenXR 1.0/1.1 spec)
    if (std::strcmp(name, "xrGetInstanceProcAddr") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xrGetInstanceProcAddr);
        return XR_SUCCESS;
    }
    if (std::strcmp(name, "xrEnumerateInstanceExtensionProperties") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xrEnumerateInstanceExtensionProperties);
        return XR_SUCCESS;
    }
    if (std::strcmp(name, "xrEnumerateApiLayerProperties") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xrEnumerateApiLayerProperties);
        return XR_SUCCESS;
    }
    if (std::strcmp(name, "xrCreateInstance") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xrCreateInstance);
        return XR_SUCCESS;
    }

    if (instance == XR_NULL_HANDLE) {
        return XR_ERROR_FUNCTION_UNSUPPORTED;
    }

    auto* inst = castHandle<PulsarInstance>(instance, kMagicInstance);
    if (!inst) {
        return XR_ERROR_HANDLE_INVALID;
    }

#define RETURN_FN(fn_name)                                                   \
    if (std::strcmp(name, #fn_name) == 0) {                                  \
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_##fn_name);      \
        return XR_SUCCESS;                                                   \
    }

    // XR-01
    RETURN_FN(xrDestroyInstance)
    RETURN_FN(xrGetInstanceProperties)
    RETURN_FN(xrGetSystem)
    RETURN_FN(xrGetSystemProperties)
    RETURN_FN(xrEnumerateViewConfigurations)
    RETURN_FN(xrGetViewConfigurationProperties)
    RETURN_FN(xrEnumerateViewConfigurationViews)
    RETURN_FN(xrEnumerateEnvironmentBlendModes)
    RETURN_FN(xrResultToString)
    RETURN_FN(xrStructureTypeToString)

#ifdef PULSAR_XR01_ONLY
    if (std::strcmp(name, "xrGetOpenGLESGraphicsRequirementsKHR") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xr01_stub_glesReq);
        return XR_SUCCESS;
    }
    if (std::strcmp(name, "xrCreateSession") == 0) {
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xr01_stub_createSession);
        return XR_SUCCESS;
    }
#else
#ifdef XR_USE_GRAPHICS_API_VULKAN
    if (inst->vk1) {
        RETURN_FN(xrGetVulkanGraphicsRequirementsKHR)
        RETURN_FN(xrGetVulkanInstanceExtensionsKHR)
        RETURN_FN(xrGetVulkanDeviceExtensionsKHR)
        RETURN_FN(xrGetVulkanGraphicsDeviceKHR)
    }
    if (inst->vk2) {
        RETURN_FN(xrGetVulkanGraphicsRequirements2KHR)
        RETURN_FN(xrGetVulkanGraphicsDevice2KHR)
        RETURN_FN(xrCreateVulkanInstanceKHR)
        RETURN_FN(xrCreateVulkanDeviceKHR)
    }
#endif
    // XR-02
    if (std::strcmp(name, "xrGetOpenGLESGraphicsRequirementsKHR") == 0) {
        if (!inst->extOpenGlEsEnable) return XR_ERROR_FUNCTION_UNSUPPORTED;
        *function = reinterpret_cast<PFN_xrVoidFunction>(px_xrGetOpenGLESGraphicsRequirementsKHR);
        return XR_SUCCESS;
    }
    RETURN_FN(xrCreateSession)
    RETURN_FN(xrDestroySession)
    RETURN_FN(xrBeginSession)
    RETURN_FN(xrEndSession)
    RETURN_FN(xrRequestExitSession)
    RETURN_FN(xrPollEvent)
    RETURN_FN(xrEnumerateReferenceSpaces)
    RETURN_FN(xrCreateReferenceSpace)
    RETURN_FN(xrGetReferenceSpaceBoundsRect)
    RETURN_FN(xrDestroySpace)
    RETURN_FN(xrLocateSpace)
    if (XR_VERSION_MINOR(inst->requestedApiVersion) >= 1) { RETURN_FN(xrLocateSpaces) }
    RETURN_FN(xrLocateViews)
    RETURN_FN(xrEnumerateSwapchainFormats)
    RETURN_FN(xrCreateSwapchain)
    RETURN_FN(xrDestroySwapchain)
    RETURN_FN(xrEnumerateSwapchainImages)
    RETURN_FN(xrAcquireSwapchainImage)
    RETURN_FN(xrWaitSwapchainImage)
    RETURN_FN(xrReleaseSwapchainImage)
    RETURN_FN(xrWaitFrame)
    RETURN_FN(xrBeginFrame)
    RETURN_FN(xrEndFrame)
    RETURN_FN(xrStringToPath)
    RETURN_FN(xrPathToString)
    RETURN_FN(xrCreateActionSet)
    RETURN_FN(xrDestroyActionSet)
    RETURN_FN(xrCreateAction)
    RETURN_FN(xrDestroyAction)
    RETURN_FN(xrSuggestInteractionProfileBindings)
    RETURN_FN(xrCreateActionSpace)
    RETURN_FN(xrAttachSessionActionSets)
    RETURN_FN(xrSyncActions)
    RETURN_FN(xrGetActionStateBoolean)
    RETURN_FN(xrGetActionStateFloat)
    RETURN_FN(xrGetActionStateVector2f)
    RETURN_FN(xrGetActionStatePose)
    RETURN_FN(xrGetCurrentInteractionProfile)
    RETURN_FN(xrEnumerateBoundSourcesForAction)
    RETURN_FN(xrGetInputSourceLocalizedName)
    RETURN_FN(xrApplyHapticFeedback)
    RETURN_FN(xrStopHapticFeedback)
#endif

#undef RETURN_FN
    return XR_ERROR_FUNCTION_UNSUPPORTED;
}

}  // namespace

#ifdef PULSAR_HOST_TEST
void SetHostTestFactories(HostBridgeFactory bridgeFactory, HostCompositorFactory compFactory) {
    g_hostBridgeFactory = bridgeFactory;
    g_hostCompFactory = compFactory;
}

void SetHostFenceOps(const HostFenceOps* ops) {
    if (ops) g_hostFenceOps = *ops;
    else g_hostFenceOps = HostFenceOps{};
}

void SetHostTexOps(const HostTexOps* ops) {
    if (ops) g_hostTexOps = *ops;
    else g_hostTexOps = HostTexOps{};
}

void SetHostTrackingProvider(ITrackingProvider* provider) {
    g_hostTracking = provider;
}

void SetHostTrackingNowNs(int64_t nowNs) {
    g_hostTrackingNowNs = nowNs;
}

void SetHostTestButtonBitBinding(const std::string& path, uint32_t mask) {
    if (mask == 0) g_hostButtonBitBindings.erase(path);
    else g_hostButtonBitBindings[path] = mask;
}

void ResetHostTestState() {
    g_mockNextTexId = 100;
    g_hostFenceOps = HostFenceOps{};
    g_hostTexOps = HostTexOps{};
    g_hostTracking = nullptr;
    g_hostTrackingNowNs = 0;
    g_hostButtonBitBindings.clear();
}
#endif

}  // namespace pulsar_xr

// ONLY exported symbol of libopenxr_pulsar.so per Khronos Loader protocol.
extern "C" __attribute__((visibility("default")))
XRAPI_ATTR XrResult XRAPI_CALL xrNegotiateLoaderRuntimeInterface(
    const XrNegotiateLoaderInfo* loaderInfo,
    XrNegotiateRuntimeRequest* runtimeRequest) {
    if (!loaderInfo || !runtimeRequest) {
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    if (loaderInfo->structType != XR_LOADER_INTERFACE_STRUCT_LOADER_INFO ||
        loaderInfo->structVersion != XR_LOADER_INFO_STRUCT_VERSION ||
        loaderInfo->structSize != sizeof(XrNegotiateLoaderInfo)) {
        PX_LOGE("[XR-01] xrNegotiateLoaderRuntimeInterface invalid loaderInfo struct");
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    if (runtimeRequest->structType != XR_LOADER_INTERFACE_STRUCT_RUNTIME_REQUEST ||
        runtimeRequest->structVersion != XR_RUNTIME_INFO_STRUCT_VERSION ||
        runtimeRequest->structSize != sizeof(XrNegotiateRuntimeRequest)) {
        PX_LOGE("[XR-01] xrNegotiateLoaderRuntimeInterface invalid runtimeRequest struct");
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    if (loaderInfo->minInterfaceVersion > XR_CURRENT_LOADER_RUNTIME_VERSION ||
        loaderInfo->maxInterfaceVersion < XR_CURRENT_LOADER_RUNTIME_VERSION) {
        PX_LOGE("[XR-01] Unsupported loader interface range [%u..%u]",
                loaderInfo->minInterfaceVersion, loaderInfo->maxInterfaceVersion);
        return XR_ERROR_INITIALIZATION_FAILED;
    }
    if (loaderInfo->maxApiVersion < pulsar_xr::kSupportedApiMin ||
        loaderInfo->minApiVersion > pulsar_xr::kSupportedApiMax) {
        PX_LOGE("[XR-01] Unsupported loader API range [%llu..%llu]",
                static_cast<unsigned long long>(loaderInfo->minApiVersion),
                static_cast<unsigned long long>(loaderInfo->maxApiVersion));
        return XR_ERROR_INITIALIZATION_FAILED;
    }

    runtimeRequest->runtimeInterfaceVersion = XR_CURRENT_LOADER_RUNTIME_VERSION;
    runtimeRequest->runtimeApiVersion = std::min(loaderInfo->maxApiVersion, pulsar_xr::kSupportedApiMax);
    runtimeRequest->getInstanceProcAddr = pulsar_xr::px_xrGetInstanceProcAddr;

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
    Dl_info dli{};
    const char* libPath = (dladdr(reinterpret_cast<void*>(&xrNegotiateLoaderRuntimeInterface), &dli) != 0 &&
                           dli.dli_fname != nullptr)
        ? dli.dli_fname
        : "unknown";
    char procName[256] = "unknown";
    if (FILE* f = std::fopen("/proc/self/cmdline", "rb")) {
        const size_t n = std::fread(procName, 1, sizeof(procName) - 1, f);
        std::fclose(f);
        if (n > 0) procName[n] = '\0';
    }
    PX_LOGI("[XR-01] xrNegotiateLoaderRuntimeInterface SUCCESS mode=%s pid=%d uid=%d proc=%s lib=%s loaderIf=[%u..%u] runtimeApi=%u.%u.%u",
#ifdef PULSAR_XR01_ONLY
            "XR01_ONLY",
#else
            "XR01_XR02",
#endif
            static_cast<int>(getpid()), static_cast<int>(getuid()), procName, libPath,
            loaderInfo->minInterfaceVersion, loaderInfo->maxInterfaceVersion,
            XR_VERSION_MAJOR(runtimeRequest->runtimeApiVersion), XR_VERSION_MINOR(runtimeRequest->runtimeApiVersion),
            XR_VERSION_PATCH(runtimeRequest->runtimeApiVersion));
#else
    PX_LOGI("[XR-01] xrNegotiateLoaderRuntimeInterface SUCCESS mode=%s loaderIf=[%u..%u] runtimeApi=%u.%u.%u",
#ifdef PULSAR_XR01_ONLY
            "XR01_ONLY",
#else
            "XR01_XR02",
#endif
            loaderInfo->minInterfaceVersion, loaderInfo->maxInterfaceVersion,
            XR_VERSION_MAJOR(runtimeRequest->runtimeApiVersion), XR_VERSION_MINOR(runtimeRequest->runtimeApiVersion),
            XR_VERSION_PATCH(runtimeRequest->runtimeApiVersion));
#endif
    return XR_SUCCESS;
}
