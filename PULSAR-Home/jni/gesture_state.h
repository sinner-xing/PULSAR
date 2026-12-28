#pragma once

#include "math3d.h"
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace ph {

// Dedicated bare-hand gesture protocol ("PLSH" v1, 608-byte little-endian UDP on 127.0.0.1:28082).
// Strictly separated from PLSR v1 controller slots so physical 6DoF controllers and bare-hand
// gestures never share slots or run concurrently.
static constexpr int kPlshPacketSize = 608;
static constexpr uint16_t kPlshVersion = 1;
static constexpr uint16_t kPlshFlagSessionEnd = 1;

static constexpr uint32_t kGestureFlagPinchActive = 1u << 0; // Authoritative pinch held state
static constexpr uint32_t kGestureFlagPinchValid  = 1u << 1; // PULSAR supplies pinch state
static constexpr uint32_t kGestureFlagAimValid    = 1u << 2; // PULSAR supplies aimOrigin + aimDir
static constexpr uint32_t kGestureFlagJointsValid = 1u << 3; // 21 world-space keypoints valid

static constexpr int kBareHandJointCount = 21;
static constexpr int kBareHandBoneCount = 23;

// Standard 21-keypoint topology (0=wrist, 1..4=thumb, 5..8=index, 9..12=middle, 13..16=ring, 17..20=pinky)
// plus 3 metacarpal palm arch segments (5-9, 9-13, 13-17) for clear 3D hand readability.
static constexpr int kBareHandBoneEdges[kBareHandBoneCount][2] = {
    {0, 1}, {1, 2}, {2, 3}, {3, 4},       // Thumb
    {0, 5}, {5, 6}, {6, 7}, {7, 8},       // Index
    {0, 9}, {9, 10}, {10, 11}, {11, 12},  // Middle
    {0, 13}, {13, 14}, {14, 15}, {15, 16},// Ring
    {0, 17}, {17, 18}, {18, 19}, {19, 20},// Pinky
    {5, 9}, {9, 13}, {13, 17},            // Palm arch
};

// Monotonic-clock bare-hand tracking, stabilized aim ray, and hysteresis pinch state machine.
struct BareHandState {
    static constexpr int64_t kTimeoutNs = 1200LL * 1000000LL; // 1.20 s exact expiry threshold
    static constexpr float kPinchPressDistM   = 0.026f;       // <= 2.6 cm triggers pinch press
    static constexpr float kPinchReleaseDistM = 0.038f;       // >= 3.8 cm triggers pinch release
    static constexpr float kPinchNearDistM    = 0.058f;       // Visual glow ramp start

    enum { Back = 2, Recenter = 3 };
    struct Hand {
        bool valid = false;
        bool jointsValid = false;
        bool aimValid = false;
        bool pinchValid = false;
        int64_t lastHostNs = 0;
        int64_t lastDeviceNs = 0;
        float confidence = 0.0f;
        float pinchStrength = 0.0f;
        bool pinchActive = false;
        // Safety guard: when a hand enters tracking or a session starts while already pinched,
        // wait for an explicit release before accepting a new pinch press.
        bool requireRelease = false;
        int64_t middleStartNs = 0;
        bool middleConfirmed = false;
        bool heldRay = false;

        Vec3 rawAimOrigin{0.0f, 0.0f, 0.0f};
        Vec3 rawAimDir{0.0f, 0.0f, -1.0f};
        Vec3 rawJoints[kBareHandJointCount] = {};

        // Adaptive low-pass filter state in Home room coordinates
        bool hasFilteredRay = false;
        Vec3 filteredOrig{0.0f, 0.0f, 0.0f};
        Vec3 filteredDir{0.0f, 0.0f, -1.0f};
        Vec3 indexBase{};
        int64_t lastFilterNs = 0;
        uint32_t lastRecenterSeq = 0;
    };

    Hand hands[2];

    struct Sampled {
        bool handLive[2] = {false, false};
        bool jointsValid[2] = {false, false};
        bool pinchActive[2] = {false, false};
        float pinchStrength[2] = {0.0f, 0.0f};
        float confidence[2] = {0.0f, 0.0f};
        Vec3 aimOrigin[2] = {{0, 0, 0}, {0, 0, 0}};
        Vec3 aimDir[2] = {{0, 0, -1}, {0, 0, -1}};
        Vec3 joints[2][kBareHandJointCount] = {};
        int64_t lastHostNs[2] = {0, 0};
    };

    // Render-only. Never return these points from sample(), which also serves
    // pinch, hit-testing and drag. All times below use the host monotonic clock.
    struct SkeletonDisplay {
        static constexpr int64_t period = 33333333; // mean AAB interval (22 + 44 ms per pair)
        int64_t stamp = 0;
        uint32_t origin = 0;
        Vec3 from[kBareHandJointCount]{}, to[kBareHandJointCount]{};
        float duration = 0;
        float entryAlpha = 0;

        float opacity(int64_t now) const {
            if (!stamp || now < stamp) return 0;
            float age = float(now-stamp)/float(period);
            float rise = std::min(1.f, entryAlpha+age/2.f);
            float fade = std::clamp((7.f-age)/5.f, 0.f, 1.f);
            return rise*fade;
        }

        float phase(int64_t ns) const {
            return duration > 0 ? std::clamp(float(ns-stamp)/duration, 0.f, 1.f) : 1.f;
        }

        float draw(int64_t now, uint32_t recenter, const Sampled& obs, int hand, Vec3* out) {
            if (origin != recenter) stamp = 0;
            const int64_t t = obs.lastHostNs[hand];
            if (obs.jointsValid[hand] && t > stamp && t <= now) {
                const Vec3* points = obs.joints[hand];
                bool continuous = stamp && t-stamp < 3*period;
                float step = 0;
                if (continuous) {
                    // A common weight avoids filtering each bone at a different speed.
                    for (int j=0; j<kBareHandJointCount; ++j)
                        step = std::max(step, (points[j]-to[j]).len2());
                    // A new hand far from the previous palm must not sweep across the view.
                    if ((points[0]-to[0]).len2() > (points[9]-points[0]).len2())
                        continuous = false;
                }
                float motion = std::min(1.f, std::sqrt(step)/0.015f);
                float gain = 0.35f + 0.65f*motion;
                float mix = phase(t);
                for (int j=0; j<kBareHandJointCount; ++j) {
                    if (continuous) {
                        from[j] = from[j] + (to[j]-from[j])*mix;
                        to[j] = to[j] + (points[j]-to[j])*gain;
                    } else {
                        from[j] = to[j] = points[j];
                    }
                }
                // Blend over 1–2 refreshes at 90 Hz. No lookahead or extrapolation.
                duration = continuous ? float(period)*(2.f-motion)/3.f : 0.f;
                // Reverse an interrupted fade from the current opacity.
                entryAlpha = opacity(t);
                stamp = t;
                origin = recenter;
            }
            if (!stamp || now < stamp || now-stamp >= 7*period) return 0;
            const float f = phase(now);
            for (int j=0; j<kBareHandJointCount; ++j)
                out[j] = from[j] + (to[j]-from[j])*f;
            // Invalid observations never refresh the visual lifetime.
            return opacity(now);
        }
    } display[2];

    static bool isFiniteVec3(const Vec3& v) {
        return std::isfinite(v.x) && std::isfinite(v.y) && std::isfinite(v.z);
    }

    static bool isFresh(int64_t lastHostNs, int64_t nowNs) {
        if (lastHostNs <= 0 || nowNs < lastHostNs) return false;
        return (nowNs - lastHostNs) < kTimeoutNs;
    }

    static float computeFallbackPinchStrength(float distM) {
        if (!std::isfinite(distM)) return 0.0f;
        float t = (kPinchNearDistM - distM) / (kPinchNearDistM - kPinchPressDistM);
        return std::max(0.0f, std::min(1.0f, t));
    }

    // Feeds one hand update from PLSH v1.
    // Returns:
    //   Back / Recenter: middle finger shortcut, never a click edge
    //   +1 : pinch pressed edge (false -> true)
    //   -1 : pinch released edge (true -> false)
    //    0 : no pinch edge change (including tracking loss, which NEVER synthesizes a release click)
    // Sets outLostWhilePinching = true if a pinching hand just lost tracking so the engine cancels
    // any active press/grab cleanly as CLICK_LOST.
    int feed(int64_t nowNs, int idx, bool valid, int64_t deviceNs, uint32_t gestureFlags,
             float inPinchStrength, float confidence,
             const Vec3& aimOrig, const Vec3& aimDir,
             const Vec3* joints21, bool& outLostWhilePinching) {
        outLostWhilePinching = false;
        if (idx < 0 || idx > 1) return 0;
        Hand& h = hands[idx];

        bool jValid = valid && ((gestureFlags & kGestureFlagJointsValid) != 0) && (joints21 != nullptr);
        if (jValid) {
            for (int j = 0; j < kBareHandJointCount; ++j) {
                if (!isFiniteVec3(joints21[j])) {
                    jValid = false;
                    break;
                }
            }
        }
        bool aValid = valid && ((gestureFlags & kGestureFlagAimValid) != 0)
            && isFiniteVec3(aimOrig) && isFiniteVec3(aimDir) && (aimDir.len() > 1e-4f);

        // A missing or interrupted middle pinch cannot become a short tap.
        if (h.middleStartNs && (!jValid || (gestureFlags & kGestureFlagPinchValid)
            || deviceNs <= h.lastDeviceNs || deviceNs-h.lastDeviceNs >= 100000000
            || nowNs-h.lastHostNs >= 100000000)) {
            h.middleStartNs = 0;
            h.requireRelease = true;
        }
        if (!valid || (!jValid && !aValid)) {
            if (h.pinchActive) {
                outLostWhilePinching = true;
            }
            h.valid = false;
            h.jointsValid = false;
            h.aimValid = false;
            h.pinchValid = false;
            h.lastHostNs = 0;
            h.pinchStrength = 0.0f;
            h.pinchActive = false;
            h.hasFilteredRay = false;
            h.requireRelease = true;
            return 0;
        }

        bool wasLive = h.valid && isFresh(h.lastHostNs, nowNs);
        if (!wasLive) {
            if (h.pinchActive) {
                outLostWhilePinching = true;
                h.pinchActive = false;
            }
            h.hasFilteredRay = false;
            h.requireRelease = true;
        }

        h.valid = true;
        h.jointsValid = jValid;
        h.aimValid = aValid;
        h.pinchValid = (gestureFlags & kGestureFlagPinchValid) != 0;
        h.lastHostNs = nowNs;
        h.lastDeviceNs = deviceNs;
        h.confidence = std::isfinite(confidence) ? std::max(0.0f, std::min(1.0f, confidence)) : 1.0f;
        if (aValid) {
            h.rawAimOrigin = aimOrig;
            h.rawAimDir = aimDir.normalized();
        }
        if (jValid) {
            for (int j = 0; j < kBareHandJointCount; ++j) {
                h.rawJoints[j] = joints21[j];
            }
        }

        if (h.pinchValid) {
            bool rawPinch = (gestureFlags & kGestureFlagPinchActive) != 0;
            h.pinchStrength = std::isfinite(inPinchStrength)
                ? std::max(0.0f, std::min(1.0f, inPinchStrength))
                : (rawPinch ? 1.0f : 0.0f);
            if (h.requireRelease) {
                if (!rawPinch) h.requireRelease = false;
                h.pinchActive = false;
                return 0;
            }
            if (rawPinch && !h.pinchActive) {
                h.pinchActive = true;
                return 1;
            }
            if (!rawPinch && h.pinchActive) {
                h.pinchActive = false;
                return -1;
            }
            return 0;
        }

        if (h.jointsValid) {
            // Distance between thumb tip (4) and index tip (8) is rigid-transform invariant.
            float distM = (h.rawJoints[4] - h.rawJoints[8]).len();
            h.pinchStrength = computeFallbackPinchStrength(distM);
            float middle = (h.rawJoints[4]-h.rawJoints[12]).len();
            if (h.requireRelease) {
                if (distM >= kPinchReleaseDistM && middle >= kPinchReleaseDistM)
                    h.requireRelease = false;
                return 0;
            }
            if (h.middleStartNs) {
                int64_t held = deviceNs-h.middleStartNs;
                if (distM <= kPinchPressDistM) {
                    h.middleStartNs = 0;
                    h.requireRelease = true;
                } else if (middle >= kPinchReleaseDistM) {
                    h.middleStartNs = 0;
                    // Use Home's short-press window. An aborted long hold
                    // should not navigate away while trying to recenter.
                    if (h.middleConfirmed && held < 650000000) return Back;
                } else if (held >= 2000000000LL) {
                    h.middleStartNs = 0;
                    h.requireRelease = true;
                    return Recenter;
                } else {
                    h.middleConfirmed = true;
                }
                return 0;
            }
            if (!h.pinchActive && middle <= kPinchPressDistM) {
                if (distM >= kPinchReleaseDistM && deviceNs > 0) {
                    h.middleStartNs = deviceNs;
                    h.middleConfirmed = false;
                } else {
                    h.requireRelease = true;
                }
                return 0;
            }
            if (!h.pinchActive && distM <= kPinchPressDistM) {
                h.pinchActive = true;
                return 1;
            }
            if (h.pinchActive && distM >= kPinchReleaseDistM) {
                h.pinchActive = false;
                h.requireRelease = middle < kPinchReleaseDistM;
                return -1;
            }
            return 0;
        }

        h.pinchStrength = 0.0f;
        h.pinchActive = false;
        return 0;
    }

    void clear() {
        for (int i = 0; i < 2; ++i) {
            hands[i] = Hand{};
            display[i] = SkeletonDisplay{};
            hands[i].requireRelease = true;
        }
    }

    void resetRayFilters() {
        for (int i = 0; i < 2; ++i) {
            hands[i].hasFilteredRay = false;
        }
    }

    // Samples both bare hands into Home room coordinates (using the exact same recenterQ/recenterP
    // as ExternalPoseState) and updates adaptive ray smoothing.
    Sampled sample(int64_t nowNs, const Vec3&, const Quat&,
                   const Quat& recenterQ, const Vec3& recenterP, uint32_t recenterSeq) {
        Sampled out{};
        for (int i = 0; i < 2; ++i) {
            Hand& h = hands[i];
            out.lastHostNs[i] = h.lastHostNs;
            bool live = h.valid && isFresh(h.lastHostNs, nowNs);
            if (!live) {
                if (h.valid && !isFresh(h.lastHostNs, nowNs)) {
                    // Expire cleanly so re-appearance requires pinch release & filter reset
                    h.pinchActive = false;
                    h.pinchStrength = 0.0f;
                    h.hasFilteredRay = false;
                    h.requireRelease = true;
                }
                continue;
            }
            out.handLive[i] = true;
            out.jointsValid[i] = h.jointsValid;
            out.pinchActive[i] = h.pinchActive;
            out.pinchStrength[i] = h.pinchStrength;
            out.confidence[i] = h.confidence;

            if (h.jointsValid) {
                for (int j = 0; j < kBareHandJointCount; ++j) {
                    out.joints[i][j] = recenterQ.rotate(h.rawJoints[j] - recenterP);
                }
            }

            Vec3 targetOrig{};
            Vec3 targetDir{0.0f, 0.0f, -1.0f};
            if (h.aimValid) {
                targetOrig = recenterQ.rotate(h.rawAimOrigin - recenterP);
                targetDir = recenterQ.rotate(h.rawAimDir).normalized();
            } else {
                // PLSH joints only: use the full index finger baseline to
                // reduce angular noise relative to the short distal bone.
                targetOrig = out.joints[i][8];
                const Vec3 axis = targetOrig - out.joints[i][5];
                if (!(axis.len() > 1e-4f)) {
                    out.handLive[i] = false;
                    out.pinchActive[i] = false;
                    h.hasFilteredRay = false;
                    continue;
                }
                targetDir = axis.normalized();
            }

            // Process each observation once. Rendering and click queries may
            // both sample the same packet at different rates.
            const int64_t sampleNs = h.lastHostNs;
            if (!h.hasFilteredRay || h.lastRecenterSeq != recenterSeq
                || h.lastFilterNs <= 0 || sampleNs < h.lastFilterNs
                || (sampleNs - h.lastFilterNs) > 250000000LL) {
                h.filteredOrig = targetOrig;
                h.filteredDir = targetDir;
                h.hasFilteredRay = true;
            } else if (sampleNs != h.lastFilterNs) {
                float dt = std::min(.10f, (sampleNs - h.lastFilterNs) * 1e-9f);
                float dotD = std::clamp(h.filteredDir.dot(targetDir), -1.f, 1.f);
                float angDeg = std::acos(dotD) / DEG2RAD;
                // Noise of a few mm on a finger spans several degrees.
                float motion = std::clamp((angDeg - 3.f)/13.f, 0.f, 1.f);
                float rate = 6.f + 18.f * motion;
                if (!h.aimValid && (h.pinchActive || h.heldRay)) {
                    // Hold the pointing direction while the index curls.
                    // Translating the hand still drags the target.
                    h.filteredOrig = h.filteredOrig + (out.joints[i][5]-h.indexBase);
                } else {
                    if (!h.aimValid && h.pinchStrength > .45f) rate *= .35f;
                    float alpha = 1.f - std::exp(-dt * rate);
                    h.filteredOrig = h.filteredOrig + (targetOrig-h.filteredOrig)*(1.f-std::exp(-dt*24.f));
                    if (!h.aimValid && angDeg > 0.f)
                        alpha = std::min(alpha, 180.f*dt/angDeg);
                    Vec3 blended = h.filteredDir + (targetDir-h.filteredDir)*alpha;
                    h.filteredDir = blended.len() > 1e-5f ? blended.normalized() : targetDir;
                }
            }
            h.heldRay = !h.aimValid && h.pinchActive;
            if (!h.aimValid) h.indexBase = out.joints[i][5];
            h.lastFilterNs = sampleNs;
            h.lastRecenterSeq = recenterSeq;

            out.aimOrigin[i] = h.filteredOrig;
            out.aimDir[i] = h.filteredDir;
        }
        return out;
    }
};

} // namespace ph
