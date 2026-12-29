#pragma once
#include "math3d.h"
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace ph {

// Unified SpatialWindow model for PULSAR-Home:
// Slot 0 = Phone App / Giant Screen Projection (Douyin 9:16, Bilibili 16:9, WeChat, etc.)
// Slot 1 = 3D Cinema Player (Local / NAS SBS, OU, VR180, VR360)
// Slot 2 = PC Desktop Stream (LAN H.264 stream)
// Slot 3 = Reserved
// Slot 4 = In-VR Native Floating HUD Dock & Interactive Drawers
static constexpr int kSlotSubtitle = 3;
static constexpr int kSlotHud    = 4;
static constexpr int kSlotPerf   = 5;
static constexpr int kMaxWindows = 6;

enum StereoMode : int {
    STEREO_2D              = 0,
    STEREO_HALF_SBS        = 1,
    STEREO_FULL_SBS        = 2,
    STEREO_HALF_OU         = 3,
    STEREO_FULL_OU         = 4,
    STEREO_VR180           = 5,  // 180 deg Equirect SBS 3D
    STEREO_VR360           = 6,  // 360 deg Equirect 2D Mono
    STEREO_VR360_OU        = 7,  // 360 deg Equirect Over-Under 3D
    STEREO_VR180_2D        = 8,  // 180 deg Equirect 2D Mono
    STEREO_VR180_OU        = 9,  // 180 deg Equirect Over-Under 3D
    STEREO_VR360_SBS       = 10, // 360 deg Equirect SBS 3D
    STEREO_FISHEYE_180_2D  = 11, // 180 deg Equidistant Fisheye 2D Mono
    STEREO_FISHEYE_180_SBS = 12, // 180 deg Dual-Fisheye SBS 3D (Bilibili / Canon / Insta360)
    STEREO_FISHEYE_180_OU  = 13, // 180 deg Dual-Fisheye Over-Under 3D
    STEREO_EAC_360_2D      = 14, // 360 deg YouTube 3x2 Equi-Angular Cubemap 2D
    STEREO_EAC_360_SBS     = 15, // 360 deg YouTube 3x2 EAC SBS 3D
    STEREO_EAC_360_OU      = 16, // 360 deg YouTube 3x2 EAC Over-Under 3D
};

inline bool isFisheye180StereoMode(int stereoMode) {
    return stereoMode >= STEREO_FISHEYE_180_2D && stereoMode <= STEREO_FISHEYE_180_OU;
}

inline bool isEac360StereoMode(int stereoMode) {
    return stereoMode >= STEREO_EAC_360_2D && stereoMode <= STEREO_EAC_360_OU;
}

inline bool isHalf180StereoMode(int stereoMode) {
    return stereoMode == STEREO_VR180 || stereoMode == STEREO_VR180_2D || stereoMode == STEREO_VR180_OU
        || isFisheye180StereoMode(stereoMode);
}

inline bool isFull360StereoMode(int stereoMode) {
    return stereoMode == STEREO_VR360 || stereoMode == STEREO_VR360_OU || stereoMode == STEREO_VR360_SBS
        || isEac360StereoMode(stereoMode);
}

inline bool isSphereStereoMode(int stereoMode) {
    return isHalf180StereoMode(stereoMode) || isFull360StereoMode(stereoMode);
}

inline bool isSbsStereoMode(int stereoMode) {
    return stereoMode == STEREO_HALF_SBS || stereoMode == STEREO_FULL_SBS
        || stereoMode == STEREO_VR180 || stereoMode == STEREO_VR360_SBS
        || stereoMode == STEREO_FISHEYE_180_SBS || stereoMode == STEREO_EAC_360_SBS;
}

inline bool isOuStereoMode(int stereoMode) {
    return stereoMode == STEREO_HALF_OU || stereoMode == STEREO_FULL_OU
        || stereoMode == STEREO_VR180_OU || stereoMode == STEREO_VR360_OU
        || stereoMode == STEREO_FISHEYE_180_OU || stereoMode == STEREO_EAC_360_OU;
}

struct SpatialWindow {
    bool visible = false;
    bool hasFrame = false;
    int64_t sourceTimeNs = 0;
    int playbackRevision = 0;
    bool hdr = false;
    unsigned int sourceRevision = 0; // Distinguish different sources reusing the same OES slot.
    unsigned int oesTexId = 0;
    int texW = 1920;
    int texH = 1080;

    // Spatial placement in Home room (relative to anchor or head)
    float yawDeg = 0.0f;       // Horizontal angle around user (deg)
    float pitchDeg = 0.0f;     // Vertical elevation (deg, e.g. +60 for lie-down ceiling mode!)
    float distance = 2.4f;     // Meters from user
    float width = 2.6f;        // Physical width in meters (scales screen size)
    float aspect = 16.0f / 9.0f; // width / height (auto-switches 9/16 for Douyin vs 16/9 for Bilibili)
    float curvature = 0.35f;   // 0 = flat. Arc in degrees for video, distance/radius for HUD.
    bool useArcDegrees = false; // Video windows use a fixed arc. HUD keeps its distance-based radius.
    float frameWidth = 0.0f; // Original 1.43:1 giant frame, independent of subsequent resizing.
    static constexpr float kFrameAspect = 1.43f;
    bool followHead = false;   // true = smooth horizon-locked cinema gimbal follow, false = world-locked
    float gimbalYawDeg = 0.0f;   // Dynamic gimbal follow yaw offset (deg)
    float gimbalPitchDeg = 0.0f; // Dynamic gimbal follow pitch offset (deg)
    float dragYawDeg = 0.0f;     // User 6DoF ray-drag yaw offset (deg)
    float dragPitchDeg = 0.0f;   // User 6DoF ray-drag pitch offset (deg)
    float dragDistOffset = 0.0f; // User 6DoF ray-drag distance delta (meters)
    float dragWidthScale = 1.0f; // User 6DoF 4-corner resize multiplier (content windows only)
    Vec3 planeOffset{}; // Translation in local screen axes, independent of headset rotation.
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
    // When both eyes are trimmed independently, the second eye starts after this gap.
    float eyeGapX = 0, eyeGapY = 0;
    float trimWidth = 1, trimHeight = 1, trimCenterX = 0, trimCenterY = 0;

    // Pack only after trimming each eye. Outer padding belongs to the capture, not the film.
    void setCrop(float x, float y, float w, float h, int mode, const int* edges,
                 int turns, bool flipH, bool flipV) {
        bool sbs = isSbsStereoMode(mode), ou = isOuStereoMode(mode);
        trimWidth = (1000 - edges[0] - edges[2]) * .001f;
        trimHeight = (1000 - edges[1] - edges[3]) * .001f;
        cropOffX = x + w * edges[0] * .001f / (sbs ? 2 : 1);
        cropOffY = y + h * edges[1] * .001f / (ou ? 2 : 1);
        cropScaleX = w * trimWidth;
        cropScaleY = h * trimHeight;
        eyeGapX = sbs ? w * (1.f - trimWidth) * .5f : 0.f;
        eyeGapY = ou ? h * (1.f - trimHeight) * .5f : 0.f;
        // Inverse of applyPlanarTransform, converted to local X right and Y up.
        float dx = (edges[0] - edges[2]) * .0005f;
        float dy = (edges[1] - edges[3]) * .0005f;
        for (int i=0; i<(turns & 3); ++i) {
            std::swap(trimWidth, trimHeight);
            std::swap(dx,dy);
            dx = -dx;
        }
        trimCenterX = (flipH ? -dx : dx) / trimWidth;
        trimCenterY = (flipV ? dy : -dy) / trimHeight;
    }

    // Interaction state
    bool hovered = false;
    bool grabbed = false;
    bool resizing = false;     // true when actively scaling from one of the 4 corners
    int resizeCorner = -1;     // -1=none, 0=TL, 1=TR, 2=BL, 3=BR
    float hitU = 0.5f;
    float hitV = 0.5f;

    static constexpr float kMinEffectiveWidth = 0.85f;
    static constexpr float kMaxEffectiveWidth = 160.0f;
    static constexpr float kMaxContentDistance = 132.0f;

    // External floating bottom drag-handle strip located strictly OUTSIDE/BELOW the screen (v in [1.005, 1.105]).
    static bool isInExternalBottomBar(float u, float v, float aspect) {
        float safeAspect = std::max(0.45f, std::min(2.5f, aspect));
        float halfU = std::max(0.12f, std::min(0.24f, 0.24f / safeAspect));
        return (v >= 1.005f && v <= 1.105f && std::fabs(u - 0.5f) <= halfU);
    }

    // External floating top drag-handle strip located strictly OUTSIDE/ABOVE the screen (v in [-0.105, -0.005]).
    static bool isInExternalTopBar(float u, float v, float aspect) {
        float safeAspect = std::max(0.45f, std::min(2.5f, aspect));
        float halfU = std::max(0.12f, std::min(0.24f, 0.24f / safeAspect));
        return (v >= -0.105f && v <= -0.005f && std::fabs(u - 0.5f) <= halfU);
    }

    static bool isInExternalDragBar(float u, float v, float aspect) {
        return isInExternalBottomBar(u, v, aspect) || isInExternalTopBar(u, v, aspect);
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

    float fitFactor() const {
        // Fit the untrimmed film first so removing a bar never enlarges the picture.
        return frameWidth > 0 ? std::min(trimWidth, std::max(.25f, aspect) * trimHeight / kFrameAspect) : trimWidth;
    }

    float effectiveWidth() const {
        if (isHud) return width;
        return std::max(kMinEffectiveWidth, std::min(kMaxEffectiveWidth, width * dragWidthScale)) * fitFactor();
    }

    float height() const {
        return effectiveWidth() / std::max(0.25f, aspect);
    }

    // Equal angular spacing for rectangular VR180. Fisheye already maps a full circle.
    float sphereVerticalFov() const {
        if (!isHalf180StereoMode(stereoMode) || isFisheye180StereoMode(stereoMode)) return PI;
        float eyeAspect = (texW * cropScaleX) / (texH * cropScaleY);
        if (isSbsStereoMode(stereoMode)) eyeAspect *= 0.5f;
        if (isOuStereoMode(stereoMode)) eyeAspect *= 2.f;
        return PI / std::max(1.f, eyeAspect);
    }

    float effectiveDistance() const {
        float minD = isHud ? 1.05f : 1.20f;
        float maxD = isHud ? 3.20f : kMaxContentDistance;
        return std::max(minD, std::min(maxD, distance + dragDistOffset));
    }

    float effectiveRadius() const {
        float w = effectiveWidth();
        if (useArcDegrees && curvature >= 0.02f) return w / (curvature * DEG2RAD);
        return std::max(w / 2.5f, effectiveDistance() / std::max(0.05f, curvature));
    }

    void resetDrag() {
        dragYawDeg = 0.0f;
        dragPitchDeg = 0.0f;
        planeOffset = {};
        worldOffset = {0.0f, 0.0f, 0.0f};
        if (isHud) {
            dragDistOffset = 0.0f;
        }
        grabbed = false;
        resizing = false;
        resizeCorner = -1;
    }

    void resetDistanceOffset() {
        dragDistOffset = 0.0f;
    }

    void resetScale() {
        dragWidthScale = 1.0f;
    }

    // Effective 3D center and orientation of this window
    Quat orientation() const {
        float y = yawDeg + dragYawDeg + (followHead ? gimbalYawDeg : 0.0f);
        float p = pitchDeg + dragPitchDeg + (followHead ? gimbalPitchDeg : 0.0f);
        p = std::max(-90.0f, std::min(90.0f, p));
        return Quat::fromEulerYXZ(y * DEG2RAD, p * DEG2RAD, 0.0f);
    }

    // Orientation for VR180/VR360 spheres: honors lying-down pitch & yaw offset without head-follow lock
    Quat sphereOrientation() const {
        float y = yawDeg + dragYawDeg;
        float p = std::max(-65.0f, std::min(80.0f, pitchDeg + dragPitchDeg));
        return Quat::fromEulerYXZ(y * DEG2RAD, p * DEG2RAD, 0.0f);
    }

    Vec3 centerFromAnchor(float visibleWidth) const {
        float y = trimCenterY + (frameWidth > 0 ? .5f / trimHeight : 0.f);
        return {visibleWidth * trimCenterX, visibleWidth * y / std::max(.25f, aspect), 0.f};
    }

    Vec3 localCenter() const {
        Vec3 c = centerFromAnchor(effectiveWidth());
        if (frameWidth > 0) {
            // The original frame faces the viewer through its center. Only resizing
            // moves the center, to keep the uncropped bottom edge stationary.
            float initialHeight = frameWidth * fitFactor() / (std::max(.25f, aspect) * trimHeight);
            c.y -= initialHeight * .5f;
        }
        c.z = -effectiveDistance();
        return c + planeOffset;
    }

    Vec3 center(const Vec3& headPos) const {
        return (followHead ? headPos : Vec3{}) + worldOffset + orientation().rotate(localCenter());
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
            bool inExtHandle = allowExtBar && (isInExternalDragBar(u, v, aspect) || detectExternalCorner(u, v, aspect) >= 0);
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
            bool inExtHandle = allowExtBar && (isInExternalDragBar(u, v, aspect) || detectExternalCorner(u, v, aspect) >= 0);
            // Near root first. A handle on the cylinder extension cannot occlude the picture.
            if (inScreen || (inExtHandle && bestT < 0.f)) {
                bestT = t;
                outU = u; outV = v;
                outWorldHit = ctr + q.rotate(p);
                if (inScreen) break;
            }
        }
        return bestT;
    }
};

// One world-space anchor per recenter. Keep the relative dock and side-screen
// angles, without importing headset roll or changing the tracking coordinate system.
inline void centerScreensOnView(SpatialWindow* windows, int primary, const Quat& head, const Vec3& eye) {
    const auto& ref = windows[primary];
    if (isSphereStereoMode(ref.stereoMode)) return;
    Vec3 forward = head.rotate({0, 0, -1});
    float yaw = std::atan2(-forward.x, -forward.z) / DEG2RAD - ref.yawDeg;
    float pitch = std::atan2(forward.y, std::hypot(forward.x, forward.z)) / DEG2RAD - ref.pitchDeg;
    for (int i = 0; i < kMaxWindows; ++i) {
        auto& w = windows[i];
        if (isSphereStereoMode(w.stereoMode)) continue;
        w.dragYawDeg = yaw;
        w.dragPitchDeg = pitch;
        w.worldOffset = eye;
        w.planeOffset = {};
        // Recenter the visible picture even after resizing or asymmetric trimming.
        if (i == primary && (i == 0 || i == 1) && w.curvature < .02f) {
            Vec3 c = w.localCenter();
            w.planeOffset = {-c.x, -c.y, 0.f};
        }
    }
}

} // namespace ph
