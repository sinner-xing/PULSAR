#pragma once

#include <cmath>
#include <limits>

#include "xr_math.h"

namespace pulsar_xr {

// Rotational reprojection shared by the compositor and reference vector tests.
// Reference math matches official Monado render_util.c (3bb5acd1) rotational timewarp direction
// and Khronos OpenXR right-handed -Z view ray convention.

enum class AtwWarpClassification {
    INSIDE = 0,
    OUTSIDE = 1,
    BEHIND = 2,
};

struct AtwWarpResult {
    AtwWarpClassification classification = AtwWarpClassification::BEHIND;
    float u = std::numeric_limits<float>::quiet_NaN();
    float v = std::numeric_limits<float>::quiet_NaN();
    XrVector3f rotatedRay{0.0f, 0.0f, 0.0f};
};

inline XrQuaternionf QuatFromAxisAngleDeg(const XrVector3f& axis, float deg) {
    constexpr float kDegToRad = 3.14159265358979323846f / 180.0f;
    const float half = 0.5f * deg * kDegToRad;
    const float s = std::sin(half);
    return NormalizeQuat(XrQuaternionf{axis.x * s, axis.y * s, axis.z * s, std::cos(half)});
}

inline XrQuaternionf QuatFromYawDeg(float yawDeg) {
    return QuatFromAxisAngleDeg(XrVector3f{0.0f, 1.0f, 0.0f}, yawDeg);
}

inline XrQuaternionf QuatFromPitchDeg(float pitchDeg) {
    return QuatFromAxisAngleDeg(XrVector3f{1.0f, 0.0f, 0.0f}, pitchDeg);
}

inline XrQuaternionf QuatFromRollDeg(float rollDeg) {
    return QuatFromAxisAngleDeg(XrVector3f{0.0f, 0.0f, 1.0f}, rollDeg);
}

// Intrinsic Y (yaw) -> X (pitch) -> Z (roll) right-handed OpenXR convention.
inline XrQuaternionf QuatFromEulerYprDeg(float yawDeg, float pitchDeg, float rollDeg) {
    return NormalizeQuat(QuatMultiply(
        QuatMultiply(QuatFromYawDeg(yawDeg), QuatFromPitchDeg(pitchDeg)),
        QuatFromRollDeg(rollDeg)));
}

inline XrQuaternionf QuatNegate(const XrQuaternionf& q) {
    return XrQuaternionf{-q.x, -q.y, -q.z, -q.w};
}

inline XrQuaternionf WarpRotation(bool isViewSpace, XrQuaternionf source, XrQuaternionf target) {
    return isViewSpace ? QuatIdentity() :
        NormalizeQuat(QuatMultiply(QuatConjugate(NormalizeQuat(source)), NormalizeQuat(target)));
}

inline AtwWarpResult EvaluateRotationalReprojection(
    bool isViewSpace,
    const XrQuaternionf& sourceOrientation,
    const XrQuaternionf& targetOrientation,
    float tanX,
    float tanY,
    float tanLeft,
    float tanRight,
    float tanDown = -1.0f,
    float tanUp = 1.0f) {
    AtwWarpResult res{};
    const XrQuaternionf rel = WarpRotation(isViewSpace, sourceOrientation, targetOrientation);

    const XrVector3f dir = QuatRotateVec(rel, XrVector3f{tanX, tanY, -1.0f});
    res.rotatedRay = dir;
    if (dir.z >= 0.0f || !std::isfinite(dir.z)) {
        res.classification = AtwWarpClassification::BEHIND;
        return res;
    }

    const float projX = dir.x / (-dir.z);
    const float projY = dir.y / (-dir.z);
    const float u = (projX - tanLeft) / (tanRight - tanLeft);
    const float v = (projY - tanDown) / (tanUp - tanDown);
    res.u = u;
    res.v = v;
    if (!std::isfinite(u) || !std::isfinite(v) || u < 0.0f || u > 1.0f || v < 0.0f || v > 1.0f) {
        res.classification = AtwWarpClassification::OUTSIDE;
    } else {
        res.classification = AtwWarpClassification::INSIDE;
    }
    return res;
}

}  // namespace pulsar_xr
