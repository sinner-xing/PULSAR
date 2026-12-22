#pragma once
#include "math3d.h"
#include <algorithm>
#include <cmath>

namespace ph {

// Unified SpatialWindow model for PULSAR-Home:
// Slot 0 = Phone App / Giant Screen Projection (Douyin 9:16, Bilibili 16:9, WeChat, etc.)
// Slot 1 = 3D Cinema Player (Local / NAS SBS, OU, VR180, VR360)
// Slot 2 = PC Desktop Stream (LAN H.264 stream)
// Slot 3 = Reserved
// Slot 4 = In-VR Native Floating HUD Dock & Interactive Drawers
static constexpr int kSlotHud    = 4;
static constexpr int kMaxWindows = 5;

enum StereoMode : int {
    STEREO_2D       = 0,
    STEREO_HALF_SBS = 1,
    STEREO_FULL_SBS = 2,
    STEREO_HALF_OU  = 3,
    STEREO_FULL_OU  = 4,
    STEREO_VR180    = 5,
    STEREO_VR360    = 6,
    STEREO_VR360_OU = 7,
};

inline bool isSphereStereoMode(int stereoMode) {
    return stereoMode >= STEREO_VR180;
}

inline bool isFull360StereoMode(int stereoMode) {
    return stereoMode == STEREO_VR360 || stereoMode == STEREO_VR360_OU;
}

struct SpatialWindow {
    bool visible = false;
    bool hasFrame = false;
    unsigned int oesTexId = 0;
    int texW = 1920;
    int texH = 1080;

    // Spatial placement in Home room (relative to anchor or head)
    float yawDeg = 0.0f;       // Horizontal angle around user (deg)
    float pitchDeg = 0.0f;     // Vertical elevation (deg, e.g. +60 for lie-down ceiling mode!)
    float distance = 2.4f;     // Meters from user (1.2..5.5 m)
    float width = 2.6f;        // Physical width in meters (scales screen size)
    float aspect = 16.0f / 9.0f; // width / height (auto-switches 9/16 for Douyin vs 16/9 for Bilibili)
    float curvature = 0.35f;   // 0.0 = flat quad, 0.1..1.0 = curved cylinder wrapping user
    bool followHead = false;   // true = smooth horizon-locked cinema gimbal follow, false = world-locked
    float gimbalYawDeg = 0.0f;   // Dynamic gimbal follow yaw offset (deg)
    float gimbalPitchDeg = 0.0f; // Dynamic gimbal follow pitch offset (deg)
    float dragYawDeg = 0.0f;     // User 6DoF ray-drag yaw offset (deg)
    float dragPitchDeg = 0.0f;   // User 6DoF ray-drag pitch offset (deg)
    float dragDistOffset = 0.0f; // User 6DoF ray-drag distance delta (meters)
    float dragWidthScale = 1.0f; // User 6DoF 4-corner resize multiplier (content windows only)
    Vec3 worldOffset{0, 0, 0};   // Extra 6DoF world drag offset

    // Stereo / 3D cinema config
    int stereoMode = STEREO_2D;
    bool swapEyes = false;
    bool isHud = false;        // Translucent floating VR HUD layer (always drawn on top)

    // Source UV crop rect (applied AFTER stereo split to strip 16:10/20:9 fullscreen black bars cleanly!)
    float cropOffX = 0.0f;
    float cropOffY = 0.0f;
    float cropScaleX = 1.0f;
    float cropScaleY = 1.0f;

    // Interaction state
    bool hovered = false;
    bool grabbed = false;
    bool resizing = false;     // true when actively scaling from one of the 4 corners
    int resizeCorner = -1;     // -1=none, 0=TL, 1=TR, 2=BL, 3=BR
    float hitU = 0.5f;
    float hitV = 0.5f;

    static constexpr float kMinEffectiveWidth = 0.85f;
    static constexpr float kMaxEffectiveWidth = 12.0f;
    static constexpr float kMaxContentDistance = 10.0f;

    // External floating bottom drag-handle strip located strictly OUTSIDE/BELOW the screen (v in [1.005, 1.105]).
    static bool isInExternalBottomBar(float u, float v, float aspect) {
        float safeAspect = std::max(0.45f, std::min(2.5f, aspect));
        float halfU = std::max(0.12f, std::min(0.24f, 0.24f / safeAspect));
        return (v >= 1.005f && v <= 1.105f && std::fabs(u - 0.5f) <= halfU);
    }

    // External 4-corner resize/depth handle zones located strictly OUTSIDE [0, 1] x [0, 1].
    // Returns -1 = none, 0 = TL, 1 = TR, 2 = BL, 3 = BR.
    static int detectExternalCorner(float u, float v, float aspect) {
        float safeAspect = std::max(0.45f, std::min(2.5f, aspect));
        float hbx = safeAspect * 0.5f;
        float hby = 0.5f;
        float spx = (u - 0.5f) * safeAspect;
        float spy = v - 0.5f;
        float outX = std::max(0.0f, std::fabs(spx) - hbx);
        float outY = std::max(0.0f, std::fabs(spy) - hby);
        float outDist = std::hypot(outX, outY);
        if (outDist < 0.002f || outDist > 0.11f) return -1;
        float armLen = std::min(0.15f, std::min(hbx, hby) * 0.48f);
        float inX = hbx - std::fabs(spx);
        float inY = hby - std::fabs(spy);
        if (inX > armLen || inY > armLen) return -1;
        return (spx >= 0.0f ? 1 : 0) + (spy >= 0.0f ? 2 : 0);
    }

    float effectiveWidth() const {
        if (isHud) return width;
        return std::max(kMinEffectiveWidth, std::min(kMaxEffectiveWidth, width * dragWidthScale));
    }

    float height() const {
        return effectiveWidth() / std::max(0.25f, aspect);
    }

    float effectiveDistance() const {
        float minD = isHud ? 1.05f : 1.20f;
        float maxD = isHud ? 3.20f : kMaxContentDistance;
        return std::max(minD, std::min(maxD, distance + dragDistOffset));
    }

    float effectiveRadius() const {
        float w = effectiveWidth();
        return std::max(w / 2.5f, effectiveDistance() / std::max(0.05f, curvature));
    }

    void resetDrag() {
        dragYawDeg = 0.0f;
        dragPitchDeg = 0.0f;
        dragDistOffset = 0.0f;
        grabbed = false;
        resizing = false;
        resizeCorner = -1;
    }

    void resetScale() {
        dragWidthScale = 1.0f;
    }

    // Effective 3D center and orientation of this window
    Quat orientation() const {
        float y = yawDeg + dragYawDeg + (followHead ? gimbalYawDeg : 0.0f);
        float p = pitchDeg + dragPitchDeg + (followHead ? gimbalPitchDeg : 0.0f);
        p = std::max(-65.0f, std::min(80.0f, p));
        return Quat::fromEulerYXZ(y * DEG2RAD, p * DEG2RAD, 0.0f);
    }

    Vec3 center(const Vec3& headPos) const {
        Quat q = orientation();
        Vec3 forward = q.rotate({0, 0, -1});
        return (followHead ? headPos : Vec3{0, 0, 0}) + worldOffset + forward * effectiveDistance();
    }

    // Compute local 3D point on curved/flat screen for normalized (u, v) in [0,1]x[0,1]
    // u=0 left, u=1 right; v=0 top, v=1 bottom (Android touch convention)
    Vec3 localPoint(float u, float v) const {
        float w = effectiveWidth();
        float h = height();
        float y = (0.5f - v) * h; // +Y up
        if (curvature < 0.02f) {
            return {(u - 0.5f) * w, y, 0.0f};
        }
        // Cylinder curving toward viewer (+Z is toward viewer in local frame)
        float R = effectiveRadius();
        float theta = ((u - 0.5f) * w) / R;
        float x = R * std::sin(theta);
        float z = R * (1.0f - std::cos(theta)); // curves forward (+Z) at edges
        return {x, y, z};
    }

    // Exact analytical ray intersection in world space. Returns hit distance t (>0) or -1 if miss.
    float intersectRay(const Vec3& rayOrig, const Vec3& rayDir, const Vec3& headPos,
                       float& outU, float& outV, Vec3& outWorldHit) const {
        if (!visible) return -1.0f;
        Quat q = orientation();
        Vec3 ctr = center(headPos);
        // Transform ray to window local space
        Quat invQ = q.conj();
        Vec3 o = invQ.rotate(rayOrig - ctr);
        Vec3 d = invQ.rotate(rayDir).normalized();
        float w = effectiveWidth();
        float h = height();

        bool allowExtBar = (!isHud && stereoMode < STEREO_VR180);

        if (curvature < 0.02f) {
            // Flat plane z = 0
            if (std::fabs(d.z) < 1e-6f) return -1.0f;
            float t = -o.z / d.z;
            if (t <= 0.05f) return -1.0f;
            Vec3 p = o + d * t;
            float u = p.x / w + 0.5f;
            float v = 0.5f - p.y / h;
            bool inScreen = (u >= 0.0f && u <= 1.0f && v >= 0.0f && v <= 1.0f);
            bool inExtHandle = allowExtBar && (isInExternalBottomBar(u, v, aspect) || detectExternalCorner(u, v, aspect) >= 0);
            if (!inScreen && !inExtHandle) return -1.0f;
            outU = u; outV = v;
            outWorldHit = ctr + q.rotate(p);
            return t;
        }

        // Curved cylinder: x^2 + (z - R)^2 = R^2  (center at (0, *, R), facing +Z)
        float R = effectiveRadius();
        float oz = o.z - R;
        float a = d.x * d.x + d.z * d.z;
        float b = 2.0f * (o.x * d.x + oz * d.z);
        float c = o.x * o.x + oz * oz - R * R;
        float disc = b * b - 4.0f * a * c;
        if (a < 1e-8f || disc < 0.0f) return -1.0f;
        float sq = std::sqrt(disc);
        float candidates[2] = {(-b - sq) / (2.0f * a), (-b + sq) / (2.0f * a)};
        float bestT = -1.0f;
        for (float t : candidates) {
            if (t <= 0.05f) continue;
            Vec3 p = o + d * t;
            // Front arc has p.z < R (angle from -Z of cylinder center)
            float theta = std::atan2(p.x, R - p.z);
            float u = (theta * R) / w + 0.5f;
            float v = 0.5f - p.y / h;
            bool inScreen = (u >= 0.0f && u <= 1.0f && v >= 0.0f && v <= 1.0f);
            bool inExtHandle = allowExtBar && (isInExternalBottomBar(u, v, aspect) || detectExternalCorner(u, v, aspect) >= 0);
            if (inScreen || inExtHandle) {
                if (bestT < 0.0f || t < bestT) {
                    bestT = t;
                    outU = u; outV = v;
                    outWorldHit = ctr + q.rotate(p);
                }
            }
        }
        return bestT;
    }
};

} // namespace ph
