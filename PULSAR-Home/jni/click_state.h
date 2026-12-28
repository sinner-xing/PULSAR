#pragma once

#include "math3d.h"
#include "spatial_window.h"
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace ph {

inline float wrapAngleDeg180(float deg) {
    while (deg > 180.0f) deg -= 360.0f;
    while (deg < -180.0f) deg += 360.0f;
    return deg;
}

// Gimbal yaw-follow weight vs head pitch. Near the zenith the heading derived from the forward vector is
// ill-conditioned (tiny head sway => huge yaw error) and a yaw spin of a high-pitched screen rolls it in the
// viewer's field of view (the left-right 'wobble' seen when reclining). Full follow up to 48 deg, smoothly
// fading to zero by 68 deg; the screen then keeps its heading and catches up slowly when the head comes back down.
inline float gimbalYawFollowWeight(float headPitchDeg) {
    float t = (68.0f - std::fabs(headPitchDeg)) / 20.0f;
    t = std::max(0.0f, std::min(1.0f, t));
    return t * t * (3.0f - 2.0f * t);
}

// Relaxed ergonomic eye-line pitch offset & deadzones for Smooth Gimbal follow mode.
// -4 deg bias puts the screen center slightly below geometric head forward for relaxed viewing,
// while a tighter vertical deadzone (3.0 deg vs 6.5 deg yaw) prevents screen pitch from lagging high
// when the viewer settles their head slightly downward.
static constexpr float kGimbalComfortPitchOffsetDeg = -4.0f;
static constexpr float kGimbalYawDeadDeg = 6.5f;
static constexpr float kGimbalPitchDeadDeg = 3.0f;

inline float gimbalSoftExcess(float errDeg, float deadDeg) {
    float ae = std::fabs(errDeg);
    if (ae <= deadDeg) return 0.0f;
    float over = ae - deadDeg;
    float blend = std::min(1.0f, over / 4.5f);
    float eff = over * (0.75f + 0.25f * blend);
    return (errDeg > 0.0f) ? eff : -eff;
}

inline float gimbalTargetPitchDeg(float headPitchDeg) {
    return std::max(-58.0f, std::min(75.0f, headPitchDeg + kGimbalComfortPitchOffsetDeg));
}

// Hysteresis (Schmitt-trigger) critically-damped gimbal axis step:
// - Remains dead still (vel = 0) while |errDeg| <= deadDeg
// - Once |errDeg| > deadDeg, smoothly centers all the way onto the gaze target
// - Once settled (|remErr| <= 0.5 deg and |vel| < 0.45 deg/s), locks dead still with full deadzone restored
inline void stepGimbalAxis(
    float errDeg, float deadDeg, float weight, float dtSec,
    float& posDeg, float& velDegPerSec, bool& following,
    float minPos, float maxPos, bool wrap180) {
    constexpr float kWn = 2.6f;
    constexpr float kMaxVel = 24.0f;
    constexpr float kStopErrDeg = 0.5f;
    constexpr float kStopVelDegPerSec = 0.45f;
    float clampedDt = std::max(0.0f, std::min(dtSec, 0.033f));

    if (weight < 0.05f) {
        velDegPerSec *= std::exp(-5.0f * clampedDt);
        if (std::fabs(velDegPerSec) < 0.15f) {
            velDegPerSec = 0.0f;
            following = false;
        }
    } else {
        if (!following && std::fabs(errDeg) > deadDeg) {
            following = true;
        }
        if (following) {
            float eff = errDeg * weight;
            float acc = (kWn * kWn) * eff - (2.0f * kWn) * velDegPerSec;
            velDegPerSec = std::max(-kMaxVel, std::min(kMaxVel, velDegPerSec + acc * clampedDt));
        } else {
            velDegPerSec = 0.0f;
        }
    }

    posDeg += velDegPerSec * clampedDt;
    if (wrap180) {
        posDeg = wrapAngleDeg180(posDeg);
    } else {
        posDeg = std::max(minPos, std::min(maxPos, posDeg));
    }

    // Recompute remaining error after step; once centered & slow, lock dead still (full deadzone margin restored!)
    if (following && weight >= 0.05f) {
        float remErr = errDeg - velDegPerSec * clampedDt;
        if (std::fabs(remErr) <= kStopErrDeg && std::fabs(velDegPerSec) < kStopVelDegPerSec) {
            velDegPerSec = 0.0f;
            following = false;
        }
    }
}

// Intersects ray (rayOrig, rayDir) with the anchor-centered sphere of radius R
// so the grabbed point on the window moves strictly on its natural spherical shell around anchor.
// Returns the normalized target direction from anchor.
inline Vec3 rayAnchorSphereDirection(
    const Vec3& anchor, float radius,
    const Vec3& rayOrig, const Vec3& rayDir, float fallbackHitDist) {
    Vec3 o = rayOrig - anchor;
    float b = o.dot(rayDir);
    float c = o.dot(o) - radius * radius;
    float disc = b * b - c;
    if (disc >= 0.0f) {
        float sq = std::sqrt(disc);
        float t0 = -b - sq;
        float t1 = -b + sq;
        float chosen = -1.0f;
        if (t0 > 0.05f && t1 > 0.05f) {
            chosen = (std::fabs(t0 - fallbackHitDist) <= std::fabs(t1 - fallbackHitDist)) ? t0 : t1;
        } else if (t1 > 0.05f) {
            chosen = t1;
        } else if (t0 > 0.05f) {
            chosen = t0;
        }
        if (chosen > 0.05f) {
            return (rayOrig + rayDir * chosen - anchor).normalized();
        }
    }
    return (rayOrig + rayDir * std::max(0.25f, fallbackHitDist) - anchor).normalized();
}

// Hold the screen normal fixed. Intersect the controller ray with the original
// plane and translate it so the grabbed material point stays under the pointer.
inline void slideFlatScreen(SpatialWindow& win, const Vec3& headP, float u, float v,
                            const Vec3& rayOrig, const Vec3& rayDir) {
    Quat inv = win.orientation().conj();
    Vec3 origin = inv.rotate(rayOrig - win.center(headP));
    Vec3 dir = inv.rotate(rayDir);
    if (dir.z >= -1e-5f || origin.z <= 0.f) return;
    Vec3 delta = origin - dir * (origin.z / dir.z) - win.localPoint(u, v);
    win.planeOffset.x += delta.x;
    win.planeOffset.y += delta.y;
}

// Exact closed-form spherical drag solver (zero smoothing lag, zero press jump, zero off-center slip):
// Solves (outDragYawDeg, outDragPitchDeg) such that the grabbed local point
//   vLocal = win.localCenter() + win.localPoint(grabU, grabV)
// rotated by win.orientation() points directly along the ray's intersection with the anchor sphere.
inline void solveWindowDragOrientation(
    const SpatialWindow& win,
    const Vec3& headP,
    float grabU,
    float grabV,
    float fallbackHitDist,
    const Vec3& rayOrig,
    const Vec3& rayDir,
    float& outDragYawDeg,
    float& outDragPitchDeg) {
    Vec3 anchor = (win.followHead ? headP : Vec3{0, 0, 0}) + win.worldOffset;
    Vec3 vLocal = win.localCenter() + win.localPoint(grabU, grabV);
    float radius = std::max(0.25f, vLocal.len());
    Vec3 a = vLocal * (1.0f / radius);

    Vec3 uTarget = rayAnchorSphereDirection(anchor, radius, rayOrig, rayDir, fallbackHitDist);

    // 1. Pitch around local X: a.y*cos(p) - a.z*sin(p) = uTarget.y
    float r = std::sqrt(a.y * a.y + a.z * a.z);
    float pitchRad = 0.0f;
    if (r > 1e-5f) {
        float phi = std::atan2(a.y, -a.z);
        float s = std::max(-0.999f, std::min(0.999f, uTarget.y / r));
        pitchRad = std::asin(s) - phi;
    }
    float totalPitchDeg = std::max(-58.0f, std::min(75.0f, pitchRad / DEG2RAD));
    pitchRad = totalPitchDeg * DEG2RAD;

    // 2. Yaw around world Y: Ry(y) * (x1, z1) aligns with (uTarget.x, uTarget.z)
    float x1 = a.x;
    float z1 = a.y * std::sin(pitchRad) + a.z * std::cos(pitchRad);
    float yawRad = std::atan2(-uTarget.x, -uTarget.z) - std::atan2(-x1, -z1);
    float totalYawDeg = wrapAngleDeg180(yawRad / DEG2RAD);

    float baseYaw = win.yawDeg + (win.followHead ? win.gimbalYawDeg : 0.0f);
    float basePitch = win.pitchDeg + (win.followHead ? win.gimbalPitchDeg : 0.0f);
    outDragYawDeg = wrapAngleDeg180(totalYawDeg - baseYaw);
    outDragPitchDeg = totalPitchDeg - basePitch;
}

// A level yaw sweep traces an upward arc when the viewer is reclined.
// Measure displacement in the view at button-down, independent of subsequent head turns.
struct Cf20ScreenDrag {
    Vec3 eye, start;
    Quat head, remote;

    void begin(const SpatialWindow& win, const Vec3& pressEye, const Quat& pressHead,
               const Quat& pressRemote) {
        remote = pressRemote;
        eye = pressEye;
        head = pressHead;
        start = head.conj().rotate(win.center(eye) - eye);
    }

    // Preserve the 2:1 horizontal lock and fade it out towards a diagonal.
    static float horizontalWeight(float across, float rise) {
        if (rise >= across) return 0.f;
        return std::min(1.f, 2.f * (1.f - rise / across));
    }

    void constrain(SpatialWindow& win, bool slide, const Quat& currentRemote) const {
        Vec3 center = win.center(eye) - eye;
        Vec3 c = head.conj().rotate(center);
        if (start.z >= 0.f || c.z >= 0.f) return;
        // Project the initial center to the current depth before comparing X and Y.
        Vec3 delta = c - start * (c.z / start.z);
        float weight = horizontalWeight(std::fabs(delta.x), std::fabs(delta.y));
        // Near the zenith, a level wrist sweep barely moves the ray. The relative
        // rotation still has a well-defined world yaw axis, even at the top bar.
        if (weight < 1.f) {
            Quat turn = currentRemote * remote.conj();
            weight = std::max(weight, horizontalWeight(std::fabs(turn.y),
                                  std::sqrt(turn.x * turn.x + turn.z * turn.z)));
        }
        if (weight == 0.f) return;
        c.y -= delta.y * weight;
        Vec3 ray = head.rotate(c.normalized());
        // Reproject the corrected center onto the same plane or distance sphere.
        if (slide) {
            slideFlatScreen(win, eye, .5f, .5f, eye, ray);
        } else {
            solveWindowDragOrientation(win, eye, .5f, .5f, center.len(),
                                       eye, ray, win.dragYawDeg, win.dragPitchDeg);
        }
    }
};

// Normalized UI rect [u0, v0, u1, v1] for HUD interactive buttons (buttons must NEVER start window drag!)
struct UiUvRect {
    float u0 = 0.0f;
    float v0 = 0.0f;
    float u1 = 0.0f;
    float v1 = 0.0f;

    bool contains(float u, float v, float pad = 0.004f) const {
        return (u >= u0 - pad && u <= u1 + pad && v >= v0 - pad && v <= v1 + pad);
    }
};

// Detects whether (u, v) lies inside one of the 4 external resize/depth corner handles OUTSIDE [0, 1] x [0, 1].
// Returns: -1 = none (interior/edge), 0 = Top-Left, 1 = Top-Right, 2 = Bottom-Left, 3 = Bottom-Right.
inline int detectWindowResizeCorner(float u, float v, float aspect) {
    return SpatialWindow::detectExternalCorner(u, v, aspect);
}

// Detects whether (u, v) lies inside the external bottom drag handle zone BELOW a content window.
// Strictly outside [0, 1] x [0, 1] so screen clicks, swipes, corner resize/depth, and move dragging never conflict.
inline bool isInWindowBottomDragBar(float u, float v, float aspect) {
    return SpatialWindow::isInExternalBottomBar(u, v, aspect);
}

// Detects whether (u, v) lies inside the external top drag handle zone ABOVE a content window.
inline bool isInWindowTopDragBar(float u, float v, float aspect) {
    return SpatialWindow::isInExternalTopBar(u, v, aspect);
}

// Detects whether (u, v) lies inside either the top or bottom external drag handle bar.
inline bool isInWindowDragBar(float u, float v, float aspect) {
    return SpatialWindow::isInExternalDragBar(u, v, aspect);
}

// Exact closed-form 4-corner resize solver (zero start jump, 1:1 outward/inward diagonal scaling):
// Intersects the live ray with the window's local plane z = grabStartLocal.z and projects onto the
// corner's outward diagonal in local (X, Y) so pulling outward grows the screen and pushing inward shrinks it.
inline float solveWindowCornerResizeScale(
    const SpatialWindow& win,
    const Vec3& headP,
    int cornerIdx,
    float startWidth,
    const Vec3& grabStartLocal,
    const Vec3& rayOrig,
    const Vec3& rayDir) {
    if (cornerIdx < 0 || cornerIdx > 3 || win.isHud) return win.dragWidthScale;
    Quat q = win.orientation();
    Vec3 ctr = win.center(headP);
    Quat invQ = q.conj();
    Vec3 oL = invQ.rotate(rayOrig - ctr);
    Vec3 dL = invQ.rotate(rayDir).normalized();
    if (win.useArcDegrees) {
        // A fixed-angle cylinder scales uniformly about the center or the giant screen's bottom.
        // Project onto the plane normal to the ray to solve the scale, including the corner's Z.
        Vec3 axis = grabStartLocal + win.centerFromAnchor(startWidth);
        oL = oL + win.centerFromAnchor(win.effectiveWidth());
        Vec3 projected = axis - dL * axis.dot(dL);
        if (projected.len2() < 1e-8f) return win.dragWidthScale;
        float ratio = oL.dot(projected) / projected.len2();
        if ((axis * ratio - oL).dot(dL) <= .1f) return win.dragWidthScale;
        float width = startWidth * ratio / win.fitFactor();
        return std::clamp(width, SpatialWindow::kMinEffectiveWidth, SpatialWindow::kMaxEffectiveWidth) / win.width;
    }
    if (std::fabs(dL.z) < 0.06f) return win.dragWidthScale;

    float t = (grabStartLocal.z - oL.z) / dL.z;
    if (t <= 0.10f || !std::isfinite(t)) return win.dragWidthScale;
    Vec3 pNow = oL + dL * t;

    float sx = (cornerIdx == 1 || cornerIdx == 3) ? 1.0f : -1.0f;
    float sy = (cornerIdx == 0 || cornerIdx == 1) ? 1.0f : -1.0f;
    float safeAspect = std::max(0.25f, win.aspect);
    float dx = sx * safeAspect;
    float dy = sy;
    float dLen = std::sqrt(dx * dx + dy * dy);
    dx /= dLen;
    dy /= dLen;

    float projStart = grabStartLocal.x * dx + grabStartLocal.y * dy;
    float projNow   = pNow.x * dx + pNow.y * dy;
    if (projStart < 0.12f) return win.dragWidthScale;

    float ratio = projNow / projStart;
    float targetW = std::max(SpatialWindow::kMinEffectiveWidth,
                             std::min(SpatialWindow::kMaxEffectiveWidth, startWidth * ratio));
    return targetW / std::max(0.25f, win.width);
}

// Deterministic per-hand click / grab / release state machine.
// Ensures short-press clicks ALWAYS use the pressing hand's own ray hit and visible cursor
// (never overwritten by the other hand or an asynchronous next-frame global hover read),
// while preserving 6DoF drag and cleanly distinguishing CLICK / DRAG / EMPTY / LOST.
enum ClickOutcome : int {
    CLICK_NONE  = -1, // Press event (no click dispatch yet)
    CLICK_OK    = 0,  // Valid short click on pressing hand's target window
    CLICK_DRAG  = 1,  // Button held & moved -> drag completed, suppress click
    CLICK_EMPTY = 2,  // Pressed on empty space OR released outside pressed window
    CLICK_LOST  = 3,  // Pressing hand lost tracking (or 6DoF session ended)
};

struct HandHit {
    int slot = -1;
    float u = 0.5f;
    float v = 0.5f;
    Vec3 worldHit{0, 0, 0};
};

struct HandPressState {
    bool active = false;
    bool startedOnHit = false;
    bool startedWith6DofHand = false;
    bool lostDuringPress = false;
    int pressSlot = -1;
    float pressU = 0.5f;
    float pressV = 0.5f;
    int64_t pressNs = 0;

    void reset() {
        active = false;
        startedOnHit = false;
        startedWith6DofHand = false;
        lostDuringPress = false;
        pressSlot = -1;
        pressU = 0.5f;
        pressV = 0.5f;
        pressNs = 0;
    }
};

struct ControllerActionResult {
    int outcome = CLICK_NONE;
    int handIdx = -1;
    int slot = -1;       // Press hit slot on press; release/dispatch hit slot on release
    float u = 0.5f;
    float v = 0.5f;
    int pressSlot = -1;
    float pressU = 0.5f;
    float pressV = 0.5f;
    int visSlot = -1;    // Visible cursor slot on the target window at event time
    float visU = 0.5f;
    float visV = 0.5f;
    int64_t holdMs = 0;

    void toFloatArray(float out[11]) const {
        out[0]  = static_cast<float>(outcome);
        out[1]  = static_cast<float>(slot);
        out[2]  = u;
        out[3]  = v;
        out[4]  = static_cast<float>(pressSlot);
        out[5]  = pressU;
        out[6]  = pressV;
        out[7]  = static_cast<float>(visSlot);
        out[8]  = visU;
        out[9]  = visV;
        out[10] = static_cast<float>(holdMs);
    }
};

// Pure decision helper for release outcome (unit-tested in host tests/native_test.cpp):
// - If grabbed & dragged -> CLICK_DRAG
// - If hand lost during press or at release (in active 6DoF session) -> CLICK_LOST
// - If press did not start on a window -> CLICK_EMPTY
// - If release ray no longer hits the pressed window -> CLICK_EMPTY
// - Otherwise -> CLICK_OK at releaseHit (exact cursor position of pressing hand at release)
inline ControllerActionResult resolveControllerRelease(
    int handIdx,
    int64_t nowNs,
    const HandPressState& press,
    bool handLiveNow,
    bool extSessionActive,
    bool wasDragged,
    const HandHit& releaseHit,
    const HandHit& visibleCursor) {
    ControllerActionResult r{};
    r.handIdx = handIdx;
    r.pressSlot = press.pressSlot;
    r.pressU = press.pressU;
    r.pressV = press.pressV;
    r.visSlot = visibleCursor.slot;
    r.visU = visibleCursor.u;
    r.visV = visibleCursor.v;
    r.slot = releaseHit.slot;
    r.u = releaseHit.u;
    r.v = releaseHit.v;
    r.holdMs = (press.pressNs > 0 && nowNs >= press.pressNs)
        ? (nowNs - press.pressNs) / 1000000LL
        : 0;

    if (wasDragged) {
        r.outcome = CLICK_DRAG;
        return r;
    }
    if (press.lostDuringPress || ((extSessionActive || press.startedWith6DofHand) && !handLiveNow)) {
        r.outcome = CLICK_LOST;
        r.slot = -1;
        return r;
    }
    if (!press.startedOnHit || press.pressSlot < 0) {
        r.outcome = CLICK_EMPTY;
        return r;
    }
    if (releaseHit.slot != press.pressSlot) {
        // Moved off the pressed window before release -> cancel click cleanly
        r.outcome = CLICK_EMPTY;
        return r;
    }
    r.outcome = CLICK_OK;
    return r;
}

// Deterministic priority hand selection when two 6DoF hands hover the SAME window:
//  1. Active drag hand (never stolen while grabbing)
//  2. Single pressing hand
//  3. Actively moving hand over a hand resting still for >200ms (prevents resting hand from hijacking cursor)
//  4. lastActiveHand if it currently hits a window, else the other live hitting hand
inline int selectPrimaryCursorHand(
    const bool handLive[2],
    const HandHit handHit[2],
    const HandPressState pressState[2],
    int grabHand,
    bool grabActive,
    int& lastActiveHand,
    const int64_t handMotionNs[2]) {
    if (grabActive && (grabHand == 0 || grabHand == 1) && handLive[grabHand]) {
        return grabHand;
    }
    if (pressState[0].active && !pressState[1].active && handLive[0]) {
        return 0;
    }
    if (pressState[1].active && !pressState[0].active && handLive[1]) {
        return 1;
    }
    int cur = (lastActiveHand == 0 || lastActiveHand == 1) ? lastActiveHand : 1;
    int other = 1 - cur;
    bool curHits = handLive[cur] && (handHit[cur].slot >= 0);
    bool otherHits = handLive[other] && (handHit[other].slot >= 0);

    if (curHits && otherHits && !pressState[0].active && !pressState[1].active) {
        // If other hand moved meaningfully more recently (>200ms fresher) than resting cur hand, promote it before press
        constexpr int64_t kHysteresisNs = 200000000LL;
        if (handMotionNs[other] > handMotionNs[cur] + kHysteresisNs) {
            lastActiveHand = other;
            return other;
        }
        return cur;
    }
    if (curHits) return cur;
    if (otherHits) return other;
    return handLive[cur] ? cur : (handLive[other] ? other : cur);
}

// Clips a world-space laser ray segment against the active eye's view-space near plane
// so rays passing close to or behind the eyes never invert or produce cross-eye artifacts.
inline bool clipRaySegmentToEyeNearPlane(
    const Vec3& eyePos,
    const Quat& headQ,
    const Vec3& p0,
    const Vec3& p1,
    float minViewDepth,
    Vec3& outP0,
    Vec3& outP1,
    bool& outClipped) {
    outClipped = false;
    if (!std::isfinite(p0.x) || !std::isfinite(p0.y) || !std::isfinite(p0.z) ||
        !std::isfinite(p1.x) || !std::isfinite(p1.y) || !std::isfinite(p1.z)) {
        return false;
    }
    if ((p1 - p0).len2() < 1e-8f) {
        return false;
    }
    Quat invQ = headQ.conj();
    Vec3 v0 = invQ.rotate(p0 - eyePos);
    Vec3 v1 = invQ.rotate(p1 - eyePos);
    float zCut = -std::max(0.01f, minViewDepth);

    if (v0.z > zCut && v1.z > zCut) {
        outClipped = true;
        return false;
    }
    if (v0.z <= zCut && v1.z <= zCut) {
        outP0 = p0;
        outP1 = p1;
        return true;
    }

    float denom = v1.z - v0.z;
    if (std::fabs(denom) < 1e-7f) {
        outClipped = true;
        return false;
    }
    float t = (zCut - v0.z) / denom;
    t = std::max(0.0f, std::min(1.0f, t));
    Vec3 pCut = p0 + (p1 - p0) * t;
    if (v0.z > zCut) {
        outP0 = pCut;
        outP1 = p1;
    } else {
        outP0 = p0;
        outP1 = pCut;
    }
    outClipped = true;
    return (outP1 - outP0).len2() >= 1e-8f;
}

// Builds a camera-facing 3D ribbon quad (2 triangles = 6 vertices x 5 floats: x,y,z,uCross,vAlong)
// so laser rays remain crisp and MSAA-stable across all distances and resolutions instead of
// vanishing as sub-pixel GL_LINES hairlines.
inline bool buildLaserBeamRibbonQuad(
    const Vec3& eyePos,
    const Vec3& p0,
    const Vec3& p1,
    float halfWidthNear,
    float halfWidthFar,
    float outVerts[30]) {
    if (!outVerts) return false;
    if (!std::isfinite(eyePos.x) || !std::isfinite(eyePos.y) || !std::isfinite(eyePos.z) ||
        !std::isfinite(p0.x) || !std::isfinite(p0.y) || !std::isfinite(p0.z) ||
        !std::isfinite(p1.x) || !std::isfinite(p1.y) || !std::isfinite(p1.z) ||
        !std::isfinite(halfWidthNear) || !std::isfinite(halfWidthFar)) {
        return false;
    }
    Vec3 diff = p1 - p0;
    if (diff.len2() <= 1e-8f) {
        return false;
    }
    Vec3 segDir = diff.normalized();
    Vec3 mid = (p0 + p1) * 0.5f;
    Vec3 side = segDir.cross(eyePos - mid);
    if (side.len2() < 1e-8f) {
        side = segDir.cross({0.0f, 1.0f, 0.0f});
        if (side.len2() < 1e-8f) {
            side = segDir.cross({1.0f, 0.0f, 0.0f});
        }
    }
    side = side.normalized();

    float d0 = std::max(0.15f, (p0 - eyePos).len());
    float d1 = std::max(0.15f, (p1 - eyePos).len());
    float w0 = std::max(halfWidthNear, d0 * 0.0042f);
    float w1 = std::max(halfWidthFar, d1 * 0.0032f);

    Vec3 v00 = p0 - side * w0;
    Vec3 v10 = p0 + side * w0;
    Vec3 v01 = p1 - side * w1;
    Vec3 v11 = p1 + side * w1;

    auto put = [&](int idx, const Vec3& p, float uCross, float vAlong) {
        int o = idx * 5;
        outVerts[o + 0] = p.x;
        outVerts[o + 1] = p.y;
        outVerts[o + 2] = p.z;
        outVerts[o + 3] = uCross;
        outVerts[o + 4] = vAlong;
    };
    // Tri 1: v00, v10, v11
    put(0, v00, -1.0f, 0.0f);
    put(1, v10,  1.0f, 0.0f);
    put(2, v11,  1.0f, 1.0f);
    // Tri 2: v00, v11, v01
    put(3, v00, -1.0f, 0.0f);
    put(4, v11,  1.0f, 1.0f);
    put(5, v01, -1.0f, 1.0f);
    return true;
}

// Per-window cursor ownership assignment with strict drag/press protection so a crossing
// second hand can never overwrite the cursor on a window currently pressed or dragged.
struct WindowCursorAssign {
    bool hovered[kMaxWindows] = {};
    int owner[kMaxWindows] = {-1, -1, -1, -1, -1, -1};
    float hitU[kMaxWindows] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
    float hitV[kMaxWindows] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
};

inline WindowCursorAssign resolveWindowCursorAssignments(
    const bool handLive[2],
    const HandHit handHit[2],
    const HandPressState pressState[2],
    int grabHand,
    int grabSlot,
    bool grabActive,
    float grabU,
    float grabV,
    int priCursorHand) {
    WindowCursorAssign out{};
    int pri = (priCursorHand == 0 || priCursorHand == 1) ? priCursorHand : 1;
    int low = 1 - pri;
    int order[2] = {low, pri};
    for (int h : order) {
        if (!handLive[h]) continue;
        const HandHit& hh = handHit[h];
        if (hh.slot < 0 || hh.slot >= kMaxWindows) continue;
        int other = 1 - h;
        bool otherOwnsDrag = grabActive && grabHand == other && grabSlot == hh.slot && handLive[other];
        bool otherOwnsPress = pressState[other].active && pressState[other].pressSlot == hh.slot
            && handLive[other] && !(pressState[h].active && pressState[h].pressSlot == hh.slot);
        if (otherOwnsDrag || otherOwnsPress) continue;
        out.hovered[hh.slot] = true;
        out.hitU[hh.slot] = hh.u;
        out.hitV[hh.slot] = hh.v;
        out.owner[hh.slot] = h;
    }
    if (grabActive && (grabHand == 0 || grabHand == 1) && grabSlot >= 0 && grabSlot < kMaxWindows
        && handLive[grabHand] && out.owner[grabSlot] != grabHand) {
        out.hovered[grabSlot] = true;
        out.owner[grabSlot] = grabHand;
        out.hitU[grabSlot] = grabU;
        out.hitV[grabSlot] = grabV;
    }
    return out;
}

} // namespace ph
