#pragma once

#include <cmath>
#include <cstdint>
#include <memory>
#include <string>

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
#include <android/native_window.h>
#include <jni.h>
#else
struct ANativeWindow;
#endif

namespace pulsar_xr {

struct DisplayModeSnapshot {
    int modeId = -1;
    int width = 0;
    int height = 0;
    float refreshHz = 0.0f;
    int generation = 0;

    bool valid() const {
        return width > 0 && height > 0 &&
               std::isfinite(refreshHz) && refreshHz >= 1.0f && refreshHz <= 500.0f;
    }
};

struct DisplayState {
    ANativeWindow* window = nullptr;  // Owned reference if non-null; caller must release via releaseWindow()
    bool hasSurface = false;
    int width = 0;       // Actual Surface width (NOT Display.Mode physical width)
    int height = 0;      // Actual Surface height (NOT Display.Mode physical height)
    int generation = 0;
    int modeId = -1;
    int modeWidth = 0;   // Physical Display.Mode width (0 if unknown)
    int modeHeight = 0;  // Physical Display.Mode height (0 if unknown)
    float refreshHz = 0.0f;  // Actual display mode refresh Hz; 0.0f means unknown / unavailable
    bool modeSnapshotFailed = false;
    std::string modeSnapshotError;
    bool activityResumed = true;
    bool activityStopping = false;
    bool activityDestroyed = false;
    std::string summary;
    std::string fatalError;  // Non-empty indicates explicit display/Presentation failure
};

struct DebugOverrides {
    bool diagPattern = false;   // debug.pulsar.openxr.pattern=1
    bool enableDistort = true;  // debug.pulsar.openxr.distort=0 disables
    bool cv10Rotate = true;     // debug.pulsar.openxr.rotate=0 disables
};

class IDisplayBridge {
public:
    virtual ~IDisplayBridge() = default;
    virtual bool attach() = 0;
#ifdef __ANDROID__
    virtual bool startTracking() = 0;
#endif
    virtual void detach() = 0;
    virtual DisplayState pollState(int knownGeneration) = 0;
    virtual void releaseWindow(ANativeWindow* win) = 0;
    virtual DebugOverrides readDebugOverrides() const = 0;
    virtual std::string probeClientEnvironment() = 0;
};

#if defined(__ANDROID__) && !defined(PULSAR_HOST_TEST)
class ITrackingProvider;
ITrackingProvider* AndroidTrackingProvider();
std::unique_ptr<IDisplayBridge> CreateAndroidDisplayBridge(JavaVM* vm, jobject activity);
#endif

}  // namespace pulsar_xr
