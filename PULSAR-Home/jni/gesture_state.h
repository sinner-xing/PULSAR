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

        Vec3 rawAimOrigin{0.0f, 0.0f, 0.0f};
        Vec3 rawAimDir{0.0f, 0.0f, -1.0f};
        Vec3 rawJoints[kBareHandJointCount] = {};

        // Adaptive low-pass filter state in Home room coordinates
        bool hasFilteredRay = false;
        Vec3 filteredOrig{0.0f, 0.0f, 0.0f};
        Vec3 filteredDir{0.0f, 0.0f, -1.0f};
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
            if (h.requireRelease) {
                if (distM >= kPinchReleaseDistM) {
                    h.requireRelease = false;
                }
                h.pinchActive = false;
                return 0;
            }
            if (!h.pinchActive && distM <= kPinchPressDistM) {
                h.pinchActive = true;
                return 1;
            }
            if (h.pinchActive && distM >= kPinchReleaseDistM) {
                h.pinchActive = false;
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
            hands[i].requireRelease = true;
        }
    }

    void resetRayFilters() {
        for (int i = 0; i < 2; ++i) {
            hands[i].hasFilteredRay = false;
        }
    }

    // Computes stabilized fallback aim ray in Home room coordinates from the 21 transformed joints.
    // Anchors direction mainly on virtual shoulder -> rigid palm center (wrist + MCPs 5,9,13)
    // with a gentle palm-forward blend so thumb-index pinching never jerks the pointer off target.
    static void computeFallbackAimRay(int idx, const Vec3 jointsHome[kBareHandJointCount],
                                      const Vec3& headP, const Quat& headQ,
                                      Vec3& outOrig, Vec3& outDir) {
        Vec3 pinchMid = (jointsHome[4] + jointsHome[8]) * 0.5f;
        outOrig = (jointsHome[5] + pinchMid * 2.0f) * (1.0f / 3.0f);

        Vec3 palmCenter = (jointsHome[0] + jointsHome[5] + jointsHome[9] + jointsHome[13]) * 0.25f;
        Quat headYawQ = Quat::fromAxisAngle({0.0f, 1.0f, 0.0f}, headQ.yaw());
        float sideSign = (idx == 0) ? -1.0f : 1.0f;
        Vec3 shoulder = headP + headYawQ.rotate({sideSign * 0.17f, -0.22f, 0.03f});

        Vec3 shoulderToPalm = palmCenter - shoulder;
        Vec3 baseDir = (shoulderToPalm.len() > 0.05f)
            ? shoulderToPalm.normalized()
            : headQ.rotate({0.0f, 0.0f, -1.0f}).normalized();

        Vec3 wristToMid = jointsHome[9] - jointsHome[0];
        if (wristToMid.len() > 0.02f) {
            Vec3 palmFwd = wristToMid.normalized();
            // Only blend palm forward when broadly aligned with shoulder ray (avoid backwards/flip)
            if (palmFwd.dot(baseDir) > 0.25f) {
                outDir = (baseDir * 0.85f + palmFwd * 0.15f).normalized();
                return;
            }
        }
        outDir = baseDir;
    }

    // Samples both bare hands into Home room coordinates (using the exact same recenterQ/recenterP
    // as ExternalPoseState) and updates adaptive ray smoothing.
    Sampled sample(int64_t nowNs, const Vec3& headP, const Quat& headQ,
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
                computeFallbackAimRay(i, out.joints[i], headP, headQ, targetOrig, targetDir);
            }

            if (!h.hasFilteredRay || h.lastRecenterSeq != recenterSeq
                || h.lastFilterNs <= 0 || nowNs < h.lastFilterNs
                || (nowNs - h.lastFilterNs) > 250000000LL) {
                h.filteredOrig = targetOrig;
                h.filteredDir = targetDir;
                h.hasFilteredRay = true;
            } else {
                float dt = std::max(0.001f, std::min(0.10f, (nowNs - h.lastFilterNs) * 1e-9f));
                float dotD = std::max(-1.0f, std::min(1.0f, h.filteredDir.dot(targetDir)));
                float angDeg = std::acos(dotD) / DEG2RAD;
                float tSpeed = std::max(0.0f, std::min(1.0f, (angDeg - 0.6f) / 3.8f));
                float rate = 11.0f + 29.0f * tSpeed; // 11 Hz when steady, up to 40 Hz on fast motion
                // Gentle pinch-approach damping so closing thumb & index doesn't pull cursor off button
                if (h.pinchStrength > 0.45f && !h.pinchActive && angDeg < 3.0f) {
                    rate *= 0.45f;
                }
                float alpha = 1.0f - std::exp(-dt * rate);
                h.filteredOrig = h.filteredOrig + (targetOrig - h.filteredOrig) * alpha;
                Vec3 blendedDir = h.filteredDir + (targetDir - h.filteredDir) * alpha;
                h.filteredDir = (blendedDir.len() > 1e-5f) ? blendedDir.normalized() : targetDir;
            }
            h.lastFilterNs = nowNs;
            h.lastRecenterSeq = recenterSeq;

            out.aimOrigin[i] = h.filteredOrig;
            out.aimDir[i] = h.filteredDir;
        }
        return out;
    }
};

} // namespace ph
