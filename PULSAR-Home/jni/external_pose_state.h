#pragma once

#include "math3d.h"
#include <algorithm>
#include <cstdint>
#include <time.h>

namespace ph {

// Render samples only. Keep the raw orientation history independent of the
// projected cursor. Only the component sustained over two intervals can lead.
struct ControllerAim {
    Quat last{};
    Vec3 step{};
    int64_t stamp = 0;
    uint32_t origin = 0;
    Quat project(Quat q, int64_t now, uint32_t recenter, int64_t period, int64_t lead) {
        int64_t dt = now - stamp;
        bool continuous = stamp && origin == recenter && dt > 0 && dt <= period * 3 / 2;
        Quat delta = last.conj() * q;
        stamp = now;
        last = q;
        origin = recenter;
        if (delta.w < 0) delta = {-delta.x,-delta.y,-delta.z,-delta.w};
        Vec3 axis{delta.x,delta.y,delta.z};
        float angle = 2.f * std::atan2(axis.len(), delta.w);
        if (!continuous || axis.len2() <= 1e-14f || !(angle > 0 && angle <= 15.f * DEG2RAD)) {
            step = {};
            return q;
        }
        Vec3 dir = axis.normalized();
        float rate = angle / dt;
        float common = std::min(rate, step.dot(dir));
        step = dir * rate;
        if (common <= 0 || lead <= 0) return q;
        return (q * Quat::fromAxisAngle(dir, common * std::min(dt, lead))).normalized();
    }
};

// Monotonic-clock state machine for external PULSAR 6DoF head & dual-hand poses (P0-B + P0-C).
// Uses host CLOCK_MONOTONIC exclusively for expiry (immune to frame rate drops, dt clamping,
// surface pauses, and device clock restarts), while keeping device timestamps separate for diagnostics.
struct ExternalPoseState {
    static constexpr int64_t kTimeoutNs = 1200LL * 1000000LL; // 1.20 s exact expiry threshold

    struct Hand {
        bool valid = false;
        int trackState = 0; // 0=invalid, 1=inertial hold, 2=optical
        int64_t lastHostNs = 0;
        Quat q = Quat::identity();
        Vec3 p{0, 0, 0};
    };

    bool headEver = false;
    int64_t headLastHostNs = 0;
    int64_t headDeviceNs = 0;
    uint32_t headPoseSeq = 0;
    uint32_t recenterSeq = 0;
    Quat headRawQ = Quat::identity();
    Vec3 headRawP{0, 0, 0};
    Quat recenterQ = Quat::identity();
    Vec3 recenterP{0, 0, 0};
    Hand hands[2];

    struct Sampled {
        bool headLive = false;
        bool handLive[2] = {false, false};
        int handState[2] = {0, 0}; // 0=invalid, 1=inertial hold, 2=optical
        Quat headQ = Quat::identity();
        Vec3 headP{0, 0, 0};
        Quat handQ[2] = {Quat::identity(), Quat::identity()};
        Vec3 handP[2] = {{0, 0, 0}, {0, 0, 0}};
        uint32_t headPoseSeq = 0;
        uint32_t recenterSeq = 0;
        int64_t headDeviceNs = 0;
        int64_t headLastHostNs = 0;
        int64_t handLastHostNs[2] = {0, 0};
        int64_t headAgeMs = -1;
    };

    enum AtwStatus : int {
        ATW_NONE = 0,
        ATW_APPLIED = 1,
        ATW_SAME_SEQ = 2,
        ATW_NOT_LIVE = 3,
        ATW_RECENTER = 4,
        ATW_ANGLE_CLAMP = 5,
        ATW_NON_FINITE = 6,
        ATW_FIXED_0DOF = 7,
    };

    struct AtwResult {
        Quat delta = Quat::identity();
        AtwStatus status = ATW_NONE;
        float angleDeg = 0.0f;
    };

    // Pure rotational Orientation Timewarp delta between eye-render headQ and late-sampled warpQ.
    // Rejects cross-recenter jumps, non-finite inputs, and abnormal discontinuities (> maxAngleRad).
    static AtwResult computeSafeAtwDeltaDetailed(const Quat& renderQ, const Quat& warpQ,
                                                 uint32_t renderRecenterSeq, uint32_t warpRecenterSeq,
                                                 float maxAngleRad = 0.2617994f /* 15 deg */) {
        AtwResult res{};
        if (renderRecenterSeq != warpRecenterSeq) {
            res.status = ATW_RECENTER;
            return res;
        }
        if (!std::isfinite(renderQ.x) || !std::isfinite(renderQ.y) ||
            !std::isfinite(renderQ.z) || !std::isfinite(renderQ.w) ||
            !std::isfinite(warpQ.x) || !std::isfinite(warpQ.y) ||
            !std::isfinite(warpQ.z) || !std::isfinite(warpQ.w)) {
            res.status = ATW_NON_FINITE;
            return res;
        }
        Quat d = (renderQ.conj() * warpQ).normalized();
        if (d.w < 0.0f) d = {-d.x, -d.y, -d.z, -d.w};
        float cw = std::max(-1.0f, std::min(1.0f, d.w));
        float angle = 2.0f * std::acos(cw);
        if (!std::isfinite(angle)) {
            res.status = ATW_NON_FINITE;
            return res;
        }
        res.angleDeg = angle / DEG2RAD;
        if (angle > maxAngleRad) {
            res.status = ATW_ANGLE_CLAMP;
            return res;
        }
        res.delta = d;
        res.status = ATW_APPLIED;
        return res;
    }

    static Quat computeSafeAtwDelta(const Quat& renderQ, const Quat& warpQ,
                                    uint32_t renderRecenterSeq, uint32_t warpRecenterSeq,
                                    float maxAngleRad = 0.2617994f /* 15 deg */) {
        return computeSafeAtwDeltaDetailed(renderQ, warpQ, renderRecenterSeq, warpRecenterSeq, maxAngleRad).delta;
    }

    static int64_t monotonicNowNs() {
        struct timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
    }

    static bool isFresh(int64_t lastHostNs, int64_t nowNs) {
        if (lastHostNs <= 0 || nowNs < lastHostNs) return false;
        return (nowNs - lastHostNs) < kTimeoutNs;
    }

    Quat inverseHeading() const {
        const Vec3 f = headRawQ.rotate({0,0,-1});
        return Quat::fromAxisAngle({0,1,0}, std::atan2(f.x,-f.z));
    }

    void feedHead(int64_t nowNs, int64_t deviceNs, const Quat& rawQ, const Vec3& rawP) {
        headRawQ = rawQ.normalized();
        if (!headEver) {
            // The bridge publishes a gravity-aligned Y-up room for head and hands.
            recenterQ = inverseHeading();
            recenterP = rawP;
            headEver = true;
            recenterSeq++;
        }
        headRawP = rawP;
        headDeviceNs = deviceNs;
        headLastHostNs = nowNs;
        if (recenterPending) {
            recenterPending = false;
            recenter();
        }
        headPoseSeq++;
    }

    void feedHand(int64_t nowNs, int idx, bool valid, const Quat& rawQ, const Vec3& rawP, int trackState = -1) {
        if (idx < 0 || idx > 1) return;
        auto& h = hands[idx];
        h.valid = valid;
        if (valid) {
            h.q = rawQ.normalized();
            h.p = rawP;
            h.lastHostNs = nowNs;
            h.trackState = (trackState >= 1 && trackState <= 2) ? trackState : (h.trackState >= 1 ? h.trackState : 1);
        } else {
            h.lastHostNs = 0;
            h.trackState = 0;
        }
    }

    void setHandTrackStates(int s0, int s1) {
        int states[2] = {s0, s1};
        for (int i = 0; i < 2; ++i) {
            if (!hands[i].valid) {
                hands[i].trackState = 0;
            } else {
                hands[i].trackState = std::max(0, std::min(2, states[i]));
            }
        }
    }

    bool recenterPending = false;
    void requestRecenter() {
        recenterPending = headEver;
    }

    void recenter() {
        if (headEver) {
            recenterQ = inverseHeading();
            recenterP.x = headRawP.x;
            recenterP.z = headRawP.z;
            recenterSeq++;
        }
    }

    void endSession() {
        recenterPending = false;
        headEver = false;
        headLastHostNs = 0;
        headDeviceNs = 0;
        headPoseSeq = 0;
        recenterSeq++;
        for (auto& h : hands) {
            h.valid = false;
            h.trackState = 0;
            h.lastHostNs = 0;
        }
    }

    Sampled sample(int64_t nowNs) const {
        Sampled out{};
        out.headPoseSeq = headPoseSeq;
        out.recenterSeq = recenterSeq;
        out.headDeviceNs = headDeviceNs;
        out.headLastHostNs = headLastHostNs;
        if (headEver && headLastHostNs > 0 && nowNs >= headLastHostNs) {
            out.headAgeMs = (nowNs - headLastHostNs) / 1000000LL;
        }
        out.headLive = headEver && isFresh(headLastHostNs, nowNs);
        if (out.headLive) {
            out.headQ = (recenterQ * headRawQ).normalized();
            out.headP = recenterQ.rotate(headRawP - recenterP);
        }
        for (int i = 0; i < 2; ++i) {
            out.handLastHostNs[i] = hands[i].lastHostNs;
            out.handLive[i] = hands[i].valid && isFresh(hands[i].lastHostNs, nowNs);
            out.handState[i] = out.handLive[i] ? std::max(1, hands[i].trackState) : 0;
            if (out.handLive[i]) {
                out.handQ[i] = (recenterQ * hands[i].q).normalized();
                out.handP[i] = recenterQ.rotate(hands[i].p - recenterP);
            }
        }
        return out;
    }
};

// Four-way mutually exclusive input/control mode (independent from 3DoF/6DoF head tracking).
enum ControlMode : int {
    CTRL_GAZE      = 0, // Head-gaze reticle + dwell/click (no peripherals, Home-only cinema)
    CTRL_CF20      = 1, // Official Huawei CF20 BLE 3DoF controller (single-remote cinema)
    CTRL_GESTURE   = 2, // Future bare-hand gesture mode placeholder
    CTRL_6DOF_DUAL = 3, // Dual 6DoF controllers (VR gaming + cinema via PULSAR)
};

// Monotonic-clock state for the official Huawei CF20 BLE 3DoF controller.
// Follows the official Huawei SDK & Launcher architecture (libvrsdk.so Controller::getPose + HVRArmModel):
// - Pure Y-axis yaw offset (never skews yaw or alters pitch/roll);
// - Deterministic alignment ONLY on cold/reconnected stream start, display/screen wake, or explicit recenter
//   (no surprise mid-session idle-wake auto-recenter);
// - Velocity-gated torso yaw Slerp + elbow/wrist rotation split + elevation arm extension.
struct Cf20PoseState {
    static constexpr int64_t kTimeoutNs = 1500LL * 1000000LL; // 1.50 s disconnect/expiry
    static constexpr float kIdleSec = 4.0f;                   // Visual ray fade-out after 4s stillness

    // Official Huawei HVRArmModel kinematics constants (verified from 华为VR桌面.apk.1 & HVRArmModel.cs)
    static constexpr float kMinAngVelRad = 0.2f;              // rad/s deadzone before torso follows head gaze
    static constexpr float kGazeFollowDiv = 45.0f;            // (angVel - 0.2) / 45.0
    static constexpr float kMaxGazeFilter = 0.1f;             // Max per-70Hz-frame slerp weight
    static constexpr float kMinExtAngleDeg = 0.0f;            // Elevation start for arm extension
    static constexpr float kMaxExtAngleDeg = 60.0f;           // Elevation saturation for arm extension
    static constexpr float kExtensionWeight = 0.4f;           // Extra wrist-share weight at full elevation
    static constexpr float kBaseWristWeight = 0.4f;           // 40%..64% wrist, 60%..36% elbow

    // 1:1 human-meter elbow/wrist anchor (OpenGL -Z forward; proportional to HVRArmModel for 1.65m..3.2m screens)
    static constexpr float kElbowRestX =  0.195f;
    static constexpr float kElbowRestY = -0.34f;
    static constexpr float kElbowRestZ =  0.04f;
    static constexpr float kForearmLen =  0.28f;
    static constexpr float kExtOffsetX = -0.08f;
    static constexpr float kExtOffsetY =  0.12f;
    static constexpr float kExtOffsetZ = -0.06f;
    static constexpr float kBeamTipFwdZ = -0.062f;            // Official HVRLinePointer 3DoF nose offset along forward

    bool connected = false;
    bool hasOrientation = false;
    bool pendingAlign = false;       // Armed ONLY on stream start, timeout reconnect, or display/screen wake
    bool hasPrevRawQ = false;
    bool leftHanded = false;
    float idleSec = 0.0f;            // Visual fade timer ONLY (never modifies yawOffsetRad)
    int64_t lastHostNs = 0;
    Quat rawQ = Quat::identity();
    Quat prevRawQ = Quat::identity();
    float yawOffsetRad = 0.0f;
    float torsoYawRad = 0.0f;
    Vec3 elbowOffsetFromHead{kElbowRestX, kElbowRestY, kElbowRestZ};
    Vec3 wristOffsetFromHead{kElbowRestX, kElbowRestY, kElbowRestZ - kForearmLen};

    static float wrapAnglePi(float a) {
        while (a > PI) a -= 2.0f * PI;
        while (a < -PI) a += 2.0f * PI;
        return a;
    }

    static bool isFresh(int64_t lastNs, int64_t nowNs) {
        if (lastNs <= 0 || nowNs < lastNs) return false;
        return (nowNs - lastNs) < kTimeoutNs;
    }

    // Pole-safe horizontal yaw around world +Y: remains well-defined even when looking straight up (reclined) or down.
    static float safeYaw(const Quat& q, float fallbackYaw = 0.0f) {
        const Vec3 fwd = q.rotate({0.0f, 0.0f, -1.0f});
        if (fwd.x * fwd.x + fwd.z * fwd.z > 0.04f) {
            return std::atan2(-fwd.x, -fwd.z);
        }
        const Vec3 up = q.rotate({0.0f, 1.0f, 0.0f});
        const Vec3 ref = (fwd.y >= 0.0f) ? (-up) : up;
        if (ref.x * ref.x + ref.z * ref.z > 1e-4f) {
            return std::atan2(-ref.x, -ref.z);
        }
        return fallbackYaw;
    }

    static float quatAngleRad(const Quat& a, const Quat& b) {
        float d = std::fabs(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w);
        d = std::max(0.0f, std::min(1.0f, d));
        return 2.0f * std::acos(d);
    }

    static Quat fromToRotation(const Vec3& a, const Vec3& b) {
        const float d = std::max(-1.0f, std::min(1.0f, a.dot(b)));
        if (d > 0.999999f) return Quat::identity();
        if (d < -0.999999f) {
            Vec3 ortho = Vec3{0.0f, 1.0f, 0.0f}.cross(a);
            if (ortho.len2() < 1e-4f) ortho = Vec3{1.0f, 0.0f, 0.0f}.cross(a);
            return Quat::fromAxisAngle(ortho, PI);
        }
        const Vec3 c = a.cross(b);
        return Quat{c.x, c.y, c.z, 1.0f + d}.normalized();
    }

    void updateArmPose() {
        const float handSign = leftHanded ? -1.0f : 1.0f;
        const Quat shoulderQ = Quat::fromAxisAngle({0.0f, 1.0f, 0.0f}, torsoYawRad);
        const Quat ctrlWorldQ = worldOrientation();
        const Quat ctrlRelQ = (shoulderQ.conj() * ctrlWorldQ).normalized();
        const Vec3 ctrlFwd = ctrlRelQ.rotate({0.0f, 0.0f, -1.0f}).normalized();

        const float pitchDeg = std::asin(std::max(-1.0f, std::min(1.0f, ctrlFwd.y))) / DEG2RAD;
        const float extRatio = std::max(0.0f, std::min(1.0f,
            (pitchDeg - kMinExtAngleDeg) / (kMaxExtAngleDeg - kMinExtAngleDeg)));

        const Quat xyRot = fromToRotation({0.0f, 0.0f, -1.0f}, ctrlFwd);
        const float totalAngleDeg = quatAngleRad(Quat::identity(), xyRot) / DEG2RAD;
        const float r = totalAngleDeg / 180.0f;
        const float r2 = r * r;
        const float lerpSuppression = 1.0f - (r2 * r2 * r2);
        const float wristWeight = lerpSuppression * (kBaseWristWeight + (1.0f - kBaseWristWeight) * extRatio * kExtensionWeight);
        const Quat lerpRot = Quat::slerp(Quat::identity(), xyRot, wristWeight);

        const Quat elbowRot = (shoulderQ * lerpRot.conj() * ctrlRelQ).normalized();
        const Vec3 elbowLocal{
            (kElbowRestX + kExtOffsetX * extRatio) * handSign,
            kElbowRestY + kExtOffsetY * extRatio,
            kElbowRestZ + kExtOffsetZ * extRatio
        };
        elbowOffsetFromHead = shoulderQ.rotate(elbowLocal);
        wristOffsetFromHead = elbowOffsetFromHead + elbowRot.rotate({0.0f, 0.0f, -kForearmLen});
    }

    Vec3 wristOrigin(const Vec3& headP) const {
        return headP + wristOffsetFromHead;
    }

    Vec3 beamTipOrigin(const Vec3& headP) const {
        return wristOrigin(headP) + worldOrientation().rotate({0.0f, 0.0f, kBeamTipFwdZ});
    }

    void feed(int64_t nowNs, const Quat& q, const Quat& headQ) {
        const bool wasLive = isLive(nowNs);
        rawQ = q.normalized();
        if (!wasLive) {
            hasOrientation = true;
            hasPrevRawQ = false;
            // Provisional alignment using cached head pose so early button clicks work before first rendered frame.
            recenterToHead(headQ);
            pendingAlign = true;
        } else {
            updateArmPose();
        }
        lastHostNs = nowNs;
        connected = true;
    }

    void feed(int64_t nowNs, const Quat& q, float headYawRad) {
        feed(nowNs, q, Quat::fromAxisAngle({0.0f, 1.0f, 0.0f}, headYawRad));
    }

    void resetActivity() {
        idleSec = 0.0f;
        prevRawQ = rawQ;
        hasPrevRawQ = hasOrientation;
    }

    void requestWakeAlign() {
        pendingAlign = true;
    }

    void recenterToHeadYaw(float headYawRad) {
        if (hasOrientation) {
            const float ctrlYaw = safeYaw(rawQ, 0.0f);
            yawOffsetRad = wrapAnglePi(headYawRad - ctrlYaw);
        }
        torsoYawRad = wrapAnglePi(headYawRad);
        pendingAlign = false;
        resetActivity();
        updateArmPose();
    }

    void recenterToHead(const Quat& headQ) {
        recenterToHeadYaw(safeYaw(headQ, torsoYawRad));
    }

    bool alignIfPending(const Quat& headQ) {
        if (!pendingAlign || !hasOrientation) return false;
        recenterToHead(headQ);
        return true;
    }

    void updateArmAndActivity(float dtSec, const Quat& headQ, bool interacting) {
        float angVelRad = 0.0f;
        if (hasPrevRawQ && dtSec > 0.0005f) {
            // Measure physical remote rotation only; gimbal yaw deltas never trigger torso follow or idle wake.
            angVelRad = quatAngleRad(prevRawQ, rawQ) / dtSec;
        }
        prevRawQ = rawQ;
        hasPrevRawQ = hasOrientation;

        if (interacting || angVelRad > 1.5f * DEG2RAD) {
            idleSec = 0.0f;
        } else if (dtSec > 0.0f) {
            idleSec = std::min(kIdleSec, idleSec + dtSec);
        }

        // Official Huawei HVRArmModel::UpdateShoulderDirection (velocity-gated torso yaw follow)
        if (dtSec > 0.0005f && angVelRad > kMinAngVelRad) {
            const float gazeFilter = std::max(0.0f, std::min(kMaxGazeFilter, (angVelRad - kMinAngVelRad) / kGazeFollowDiv));
            const float frameScale = std::max(0.25f, std::min(2.5f, dtSec * 70.0f));
            const float t = std::min(kMaxGazeFilter, gazeFilter * frameScale);
            if (t > 0.0f) {
                const float gazeYaw = safeYaw(headQ, torsoYawRad);
                const float diff = wrapAnglePi(gazeYaw - torsoYawRad);
                torsoYawRad = wrapAnglePi(torsoYawRad + diff * t);
            }
        }
        updateArmPose();
    }

    void applyYawDelta(float deltaRad) {
        if (hasOrientation) {
            yawOffsetRad = wrapAnglePi(yawOffsetRad + deltaRad);
            torsoYawRad = wrapAnglePi(torsoYawRad + deltaRad);
            updateArmPose();
        }
    }

    void disconnect() {
        connected = false;
        hasOrientation = false;
        pendingAlign = false;
        hasPrevRawQ = false;
        lastHostNs = 0;
        rawQ = Quat::identity();
        prevRawQ = Quat::identity();
        yawOffsetRad = 0.0f;
        torsoYawRad = 0.0f;
        idleSec = 0.0f;
        updateArmPose();
    }

    bool isLive(int64_t nowNs) const {
        return connected && hasOrientation && isFresh(lastHostNs, nowNs);
    }

    Quat worldOrientation() const {
        return (Quat::fromAxisAngle({0.0f, 1.0f, 0.0f}, yawOffsetRad) * rawQ).normalized();
    }
};

// Lightweight fixed-buffer timing stats (zero heap alloc, zero per-frame disk I/O) for P0-C/P0-1 diagnostics.
struct RenderTimingStats {
    enum FenceWaitStatus : int {
        FENCE_NONE = 0,
        FENCE_ALREADY = 1,
        FENCE_SATISFIED = 2,
        FENCE_TIMEOUT = 3,
        FENCE_FAILED = 4,
    };

    static constexpr int kCap = 512;
    int frameCount = 0;
    int dtCount = 0;
    int swapSamples = 0;
    int swapErrors = 0;
    int longFrameCount = 0;
    int fenceTimeoutCount = 0;
    int fenceErrorCount = 0;
    int atwAppliedCount = 0;
    int atwRejectedCount = 0;
    int maxHeadStepDeciDeg = 0;
    int frameDtUs[kCap] = {};
    int swapUs[kCap] = {};
    int fenceUs[kCap] = {};
    int64_t lastFrameStartNs = 0;

    // External display presentation interval telemetry (when EGL_ANDROID_get_frame_timestamps is available)
    int presentCount = 0;
    int presentLongCount = 0;
    int presentDtUs[kCap] = {};
    int64_t lastPresentNs = 0;

    // Head pose reuse tracking across consecutive render frames in 6DoF mode
    uint32_t prevRenderedSeq = 0;
    int curReuseRun = 0;
    int maxReuseRun = 0;
    int headUpdatesSeen = 0;

    void recordFrame(int64_t frameStartNs, int64_t swapDurNs, bool swapOk,
                     bool usingExtHead, uint32_t headSeq, int64_t fenceNs,
                     int targetPeriodUs = 11111,
                     FenceWaitStatus fenceStatus = FENCE_NONE,
                     ExternalPoseState::AtwStatus atwStatus = ExternalPoseState::ATW_NONE,
                     float headStepDeg = 0.0f) {
        if (lastFrameStartNs > 0 && frameStartNs > lastFrameStartNs) {
            int dtUs = static_cast<int>(std::min<int64_t>(500000LL, (frameStartNs - lastFrameStartNs) / 1000LL));
            if (dtCount < kCap) frameDtUs[dtCount++] = dtUs;
            if (targetPeriodUs > 0 && dtUs > (targetPeriodUs * 3) / 2) {
                longFrameCount++;
            }
        }
        lastFrameStartNs = frameStartNs;
        frameCount++;
        if (swapSamples < kCap) {
            fenceUs[swapSamples] = static_cast<int>(std::max<int64_t>(0LL, std::min<int64_t>(500000LL, fenceNs / 1000LL)));
            swapUs[swapSamples] = static_cast<int>(std::max<int64_t>(0LL, std::min<int64_t>(500000LL, swapDurNs / 1000LL)));
            swapSamples++;
        }
        if (!swapOk) swapErrors++;
        if (fenceStatus == FENCE_TIMEOUT) fenceTimeoutCount++;
        else if (fenceStatus == FENCE_FAILED) fenceErrorCount++;

        if (atwStatus == ExternalPoseState::ATW_APPLIED) {
            atwAppliedCount++;
        } else if (atwStatus == ExternalPoseState::ATW_RECENTER ||
                   atwStatus == ExternalPoseState::ATW_ANGLE_CLAMP ||
                   atwStatus == ExternalPoseState::ATW_NON_FINITE) {
            atwRejectedCount++;
        }
        if (std::isfinite(headStepDeg) && headStepDeg > 0.0f) {
            int deci = static_cast<int>(std::lround(std::min(180.0f, headStepDeg) * 10.0f));
            if (deci > maxHeadStepDeciDeg) maxHeadStepDeciDeg = deci;
        }

        if (usingExtHead && headSeq > 0) {
            if (headSeq == prevRenderedSeq) {
                curReuseRun++;
            } else {
                prevRenderedSeq = headSeq;
                curReuseRun = 1;
                headUpdatesSeen++;
            }
            if (curReuseRun > maxReuseRun) maxReuseRun = curReuseRun;
        } else {
            prevRenderedSeq = 0;
            curReuseRun = 0;
        }
    }

    void recordPresentTime(int64_t presentNs, int targetPeriodUs = 11111) {
        if (presentNs <= 0) return;
        if (lastPresentNs > 0 && presentNs > lastPresentNs) {
            int pDtUs = static_cast<int>(std::min<int64_t>(500000LL, (presentNs - lastPresentNs) / 1000LL));
            if (presentCount < kCap) presentDtUs[presentCount++] = pDtUs;
            if (targetPeriodUs > 0 && pDtUs > (targetPeriodUs * 3) / 2) {
                presentLongCount++;
            }
        }
        lastPresentNs = presentNs;
    }

    static void percentiles(const int* buf, int n, int& p50, int& p95, int& mx) {
        if (n <= 0) { p50 = p95 = mx = 0; return; }
        int tmp[kCap];
        int k = std::min(n, kCap);
        for (int i = 0; i < k; ++i) tmp[i] = buf[i];
        std::sort(tmp, tmp + k);
        p50 = tmp[(k - 1) * 50 / 100];
        p95 = tmp[(k - 1) * 95 / 100];
        mx = tmp[k - 1];
    }

    void consume24(int out[24]) {
        int f50, f95, fmx, s50, s95, smx, p50, p95, pmx;
        percentiles(frameDtUs, dtCount, f50, f95, fmx);
        percentiles(swapUs, swapSamples, s50, s95, smx);
        percentiles(presentDtUs, presentCount, p50, p95, pmx);
        out[0] = frameCount;
        out[1] = f50;
        out[2] = f95;
        out[3] = fmx;
        out[4] = s50;
        out[5] = s95;
        out[6] = smx;
        out[7] = swapErrors;
        out[8] = maxReuseRun;
        out[9] = headUpdatesSeen;
        percentiles(fenceUs, swapSamples, out[10], out[11], out[12]);
        out[13] = longFrameCount;
        out[14] = fenceTimeoutCount;
        out[15] = fenceErrorCount;
        out[16] = atwAppliedCount;
        out[17] = atwRejectedCount;
        out[18] = maxHeadStepDeciDeg;
        out[19] = presentCount;
        out[20] = p50;
        out[21] = p95;
        out[22] = pmx;
        out[23] = presentLongCount;
        frameCount = 0;
        dtCount = 0;
        swapSamples = 0;
        swapErrors = 0;
        longFrameCount = 0;
        fenceTimeoutCount = 0;
        fenceErrorCount = 0;
        atwAppliedCount = 0;
        atwRejectedCount = 0;
        maxHeadStepDeciDeg = 0;
        presentCount = 0;
        presentLongCount = 0;
        maxReuseRun = 0;
        headUpdatesSeen = 0;
    }

    void consume(int out[13]) {
        int full[24] = {};
        consume24(full);
        for (int i = 0; i < 13; ++i) out[i] = full[i];
    }
};

} // namespace ph
