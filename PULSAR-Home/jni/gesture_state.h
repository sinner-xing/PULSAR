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
    static constexpr int64_t kTimeoutNs = 100000000LL; // Same continuity limit for clicks and shortcuts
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
        bool requireRelease = true;
        int64_t shortcutStartNs = 0;
        int shortcutSamples = 0;
        int64_t shortcutReleaseNs = 0;
        float recenterProgress = 0;
        bool pointing = false;
        bool middleBlocked = false;
        bool pressPending = false;
        bool releasePending = false;
        bool edgeFrame = false;

        Vec3 rawAimOrigin{0.0f, 0.0f, 0.0f};
        Vec3 rawAimDir{0.0f, 0.0f, -1.0f};
        Vec3 rawJoints[kBareHandJointCount] = {};

        // Adaptive low-pass filter state in Home room coordinates
        bool hasFilteredRay = false;
        Vec3 filteredOrig{0.0f, 0.0f, 0.0f};
        Vec3 filteredDir{0.0f, 0.0f, -1.0f};
        Vec3 previousDir{}, trend{};
        Vec3 filteredReach{}, reachTrend{};
        int raySamples = 0;
        int64_t lastFilterNs = 0;
        uint32_t lastRecenterSeq = 0;
    };

    Hand hands[2];

    struct Sampled {
        bool handLive[2] = {false, false};
        bool jointsValid[2] = {false, false};
        bool pinchActive[2] = {false, false};
        float pinchStrength[2] = {0.0f, 0.0f};
        float recenterProgress[2] = {};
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
    //   Back / Recenter: index finger shortcut, never a click edge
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

        if ((!jValid && !aValid) || deviceNs <= 0 || deviceNs <= h.lastDeviceNs) {
            outLostWhilePinching = h.pinchActive;
            const int64_t last = std::max(deviceNs, h.lastDeviceNs);
            h = Hand{};
            h.lastDeviceNs = last;
            return 0;
        }
        if (!h.valid || !isFresh(h.lastHostNs, nowNs) || deviceNs-h.lastDeviceNs >= kTimeoutNs
            || h.pinchValid != bool(gestureFlags & kGestureFlagPinchValid)) {
            outLostWhilePinching = h.pinchActive;
            h = Hand{};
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

        if (!jValid) return 0;
        const Vec3* j = h.rawJoints;
        const float index = (j[4]-j[8]).len();
        const float middle = (j[4]-j[12]).len();
        const bool indexDown = index <= kPinchPressDistM;
        const bool middleDown = middle <= kPinchPressDistM;
        // A middle tip folded back onto its own knuckle is also common
        // while pointing. Check reach only on entry, never during a grab.
        if (middle >= kPinchReleaseDistM) h.middleBlocked = false;
        if (middleDown && !h.pinchActive && (j[12]-j[9]).len() <= .36f*(j[9]-j[0]).len())
            h.middleBlocked = true;
        const bool middleContact = middleDown && !h.middleBlocked && middle < (j[4]-j[9]).len();
        const bool open = index >= kPinchReleaseDistM && middle >= kPinchReleaseDistM;

        // 3D chord / bone length and reach beyond the knuckles are invariant
        // to handedness and palm roll. A curled fist can put both tips near 4.
        // Once pointing, measure the bend at the main knuckle. Noise at
        // the short distal joint otherwise inflates both adjacent lengths.
        const float length = (j[6]-j[5]).len() + (h.pointing ? (j[8]-j[6]).len()
            : (j[7]-j[6]).len()+(j[8]-j[7]).len());
        const float reach = (j[8]-j[0]).len();
        const float palm = (j[5]-j[0]).len();
        h.pointing = length > 0 && palm > 0
            && (j[8]-j[5]).len() >= length*(h.pointing ? .85f : .93f)
            && reach > palm*(h.pointing ? 1.20f : 1.35f);
        const bool tucked = reach <= palm*1.1f && (j[12]-j[0]).len() <= (j[9]-j[0]).len()*1.1f;
        h.edgeFrame = false;
        h.recenterProgress = 0;
        h.pinchStrength = h.pointing && !h.middleBlocked ? computeFallbackPinchStrength(middle) : 0.f;
        if (h.requireRelease) {
            if (open && !tucked) h.requireRelease = false;
            return 0;
        }
        const bool clicking = h.pinchActive || h.pressPending;
        if (tucked || (clicking && (!h.pointing || indexDown))
            || (h.shortcutStartNs && middleDown) || (indexDown && middleDown)) {
            outLostWhilePinching = h.pinchActive;
            h.pinchActive = h.pressPending = h.releasePending = false;
            h.shortcutStartNs = h.shortcutReleaseNs = 0;
            h.requireRelease = true;
            return 0;
        }
        if (h.shortcutStartNs) {
            // Reject two-frame brushes before allowing navigation. Time
            // the hold from first contact through the first open sample.
            if (h.shortcutSamples < 3) {
                if (h.shortcutSamples == 1 ? !indexDown : index >= kPinchReleaseDistM) {
                    h.shortcutStartNs = 0;
                    return 0;
                }
                ++h.shortcutSamples;
            }
            if (index >= kPinchReleaseDistM) {
                if (!open) {
                    h.shortcutStartNs = h.shortcutReleaseNs = 0;
                    h.requireRelease = true;
                    return 0;
                }
                if (!h.shortcutReleaseNs) {
                    h.shortcutReleaseNs = deviceNs;
                    h.recenterProgress = std::min(1.f,float(deviceNs-h.shortcutStartNs)/2000000000.f);
                    return 0;
                }
                const int64_t held = h.shortcutReleaseNs-h.shortcutStartNs;
                h.shortcutStartNs = h.shortcutReleaseNs = 0;
                return held < 650000000 ? Back : 0;
            }
            h.shortcutReleaseNs = 0;
            const int64_t held = deviceNs-h.shortcutStartNs;
            if (held >= 2000000000LL) {
                h.shortcutStartNs = 0;
                h.requireRelease = true;
                h.recenterProgress = 1;
                return Recenter;
            }
            h.recenterProgress = float(held)/2000000000.f;
            return 0;
        }
        if (indexDown) {
            if (middle >= kPinchReleaseDistM && index < (j[4]-j[5]).len()) {
                h.shortcutStartNs = deviceNs;
                h.shortcutSamples = 1;
            } else h.requireRelease = true;
            return 0;
        }
        // Require two measured samples on either edge. A single excursion
        // past the release threshold during a drag must not end the grab.
        if (h.pinchActive) {
            if (middle < kPinchReleaseDistM) {
                h.releasePending = false;
            } else if (h.releasePending) {
                h.pinchActive = h.releasePending = false;
                h.edgeFrame = true;
                return -1;
            } else h.releasePending = true;
        } else if (middleContact && h.pointing && index >= kPinchReleaseDistM) {
            if (h.pressPending) {
                h.pressPending = false;
                h.pinchActive = h.edgeFrame = true;
                return 1;
            }
            h.pressPending = true;
        } else {
            h.pressPending = false;
            if (middleContact) h.requireRelease = true;
        }
        return 0;
    }

    void clear() {
        for (int i = 0; i < 2; ++i) {
            hands[i] = Hand{};
            display[i] = SkeletonDisplay{};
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
                if (h.valid) {
                    // Expire cleanly so re-appearance requires pinch release & filter reset
                    const int64_t last = h.lastDeviceNs;
                    h = Hand{};
                    h.lastDeviceNs = last;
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

            out.recenterProgress[i] = h.recenterProgress;
            if (!h.aimValid && (!h.pointing || h.shortcutStartNs || h.requireRelease)) {
                out.handLive[i] = false;
                out.pinchStrength[i] = 0;
                h.hasFilteredRay = false;
                continue;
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
                // The middle phalanx shares neither endpoint with the
                // full finger axis. Give it a small vote against tip drift.
                const Vec3 middleBone = out.joints[i][7]-out.joints[i][6];
                targetDir = (axis + middleBone*.14f).normalized();
            }

            // Check the turn against a palm-relative bearing that does
            // not use the fingertip or the index knuckle.
            const Vec3* j = out.joints[i];
            const Vec3 reach = ((j[6]+j[7])*.5f - (j[0]+j[9])*.5f).normalized();

            // Render and click queries may sample the same packet.
            // Update the filters once per observation.
            const int64_t sampleNs = h.lastHostNs;
            if (!h.hasFilteredRay || h.lastRecenterSeq != recenterSeq
                || h.lastFilterNs <= 0 || sampleNs < h.lastFilterNs
                || (sampleNs - h.lastFilterNs) > 250000000LL) {
                h.filteredOrig = targetOrig;
                h.filteredDir = targetDir;
                h.trend = {};
                h.filteredReach = reach;
                h.reachTrend = {};
                h.raySamples = 1;
                h.hasFilteredRay = true;
            } else if (sampleNs != h.lastFilterNs) {
                float dt = std::min(.10f, (sampleNs - h.lastFilterNs) * 1e-9f);
                float dotD = std::clamp(h.filteredDir.dot(targetDir), -1.f, 1.f);
                float angDeg = std::acos(dotD) / DEG2RAD;
                // Average adjacent observations for fine aiming. Opposite
                // jitter cancels, while a sustained turn increases gain.
                const float fast = std::clamp((angDeg-12.f)/4.f, 0.f, 1.f);
                const Vec3 aim = targetDir + (h.previousDir-targetDir)*(.5f*(1.f-fast));
                h.trend = h.trend*.75f + (targetDir-h.filteredDir)*.25f;
                const float drift = h.trend.len()/DEG2RAD;
                h.reachTrend = h.reachTrend*.75f + (reach-h.filteredReach)*.25f;
                // The dot product is positive for joint motion in the same
                // direction. Use squared degrees for these small deviations.
                const float agreement = h.reachTrend.dot(h.trend)/(DEG2RAD*DEG2RAD);
                const float turn = fast*fast*std::clamp(agreement-6.f, 0.f, 3.f);
                const float speed = std::max({(drift-5.f)/6.f, (agreement-4.f)/24.f, turn});
                const float motion = std::clamp(speed,0.f,1.f);
                const bool edge = h.edgeFrame || h.pressPending || h.releasePending;
                const float rate = edge ? .6f : 1.f + std::max(49.f*motion, 2.f-angDeg/1.5f);
                float alpha = 1.f-std::exp(-dt*rate);
                // Avoid overweighting the first noisy direction after entry.
                // Pinch edges retain their low gain even during warm-up.
                if (!edge && h.raySamples < 16) {
                    ++h.raySamples;
                    if (h.raySamples > 2 || (targetDir-h.previousDir).len() > .055f)
                        alpha = std::max(alpha, 1.f/h.raySamples);
                }
                h.filteredReach = h.filteredReach+(reach-h.filteredReach)*alpha;
                const Vec3 delta = targetOrig-h.filteredOrig;
                const float move = std::clamp((delta.len()-.003f)/.017f, 0.f, 1.f);
                const float posRate = edge ? 3.f : 7.5f+66.5f*move;
                h.filteredOrig = h.filteredOrig + delta*(1.f-std::exp(-dt*posRate));
                Vec3 blended = h.filteredDir + (aim-h.filteredDir)*alpha;
                // Catch up along a measured turn only. Limit that component
                // to the remaining distance to the observed aim.
                if (!edge && agreement > 0 && fast < 1.f) {
                    const Vec3 axis = h.reachTrend.normalized();
                    // Attenuate sideways noise during a coherent turn,
                    // leaving the along-turn component and rapid reversals intact.
                    const Vec3 change = blended-h.filteredDir;
                    blended = blended - (change-axis*change.dot(axis))*(motion*(1.f-fast));
                    const float along = std::max(0.f, (aim-blended).dot(axis));
                    const float correction = h.reachTrend.len()*std::min(.14f, agreement*.055f);
                    blended = blended + axis*std::min(along, correction);
                }
                h.filteredDir = blended.normalized();
            }
            h.previousDir = targetDir;
            h.lastFilterNs = sampleNs;
            h.lastRecenterSeq = recenterSeq;

            out.aimOrigin[i] = h.filteredOrig;
            out.aimDir[i] = h.filteredDir;
        }
        return out;
    }
};

} // namespace ph
