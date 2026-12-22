#pragma once

#include <cmath>
#include <cstdint>

#include <openxr/openxr.h>

namespace pulsar_xr {

// Right-handed OpenXR pose and quaternion math helpers.

inline XrQuaternionf QuatIdentity() {
    return XrQuaternionf{0.0f, 0.0f, 0.0f, 1.0f};
}

inline XrPosef PoseIdentity() {
    return XrPosef{QuatIdentity(), XrVector3f{0.0f, 0.0f, 0.0f}};
}

inline bool IsFiniteVec3(const XrVector3f& v) {
    return std::isfinite(v.x) && std::isfinite(v.y) && std::isfinite(v.z);
}

inline bool QuatIsValid(const XrQuaternionf& q) {
    if (!std::isfinite(q.x) || !std::isfinite(q.y) || !std::isfinite(q.z) || !std::isfinite(q.w)) {
        return false;
    }
    const float n2 = q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w;
    return n2 > 0.5f && n2 < 1.5f;
}

inline bool PoseIsValid(const XrPosef& p) {
    return QuatIsValid(p.orientation) && IsFiniteVec3(p.position);
}

inline XrQuaternionf NormalizeQuat(const XrQuaternionf& q) {
    const float n = std::sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w);
    if (n < 1e-6f || !std::isfinite(n)) {
        return QuatIdentity();
    }
    return XrQuaternionf{q.x / n, q.y / n, q.z / n, q.w / n};
}

inline XrQuaternionf QuatConjugate(const XrQuaternionf& q) {
    return XrQuaternionf{-q.x, -q.y, -q.z, q.w};
}

inline XrQuaternionf QuatMultiply(const XrQuaternionf& a, const XrQuaternionf& b) {
    return XrQuaternionf{
        a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z
    };
}

inline XrVector3f QuatRotateVec(const XrQuaternionf& q, const XrVector3f& v) {
    const XrVector3f u{q.x, q.y, q.z};
    const float s = q.w;
    const float dotUV = u.x * v.x + u.y * v.y + u.z * v.z;
    const float dotUU = u.x * u.x + u.y * u.y + u.z * u.z;
    const XrVector3f cross{
        u.y * v.z - u.z * v.y,
        u.z * v.x - u.x * v.z,
        u.x * v.y - u.y * v.x
    };
    return XrVector3f{
        2.0f * dotUV * u.x + (s * s - dotUU) * v.x + 2.0f * s * cross.x,
        2.0f * dotUV * u.y + (s * s - dotUU) * v.y + 2.0f * s * cross.y,
        2.0f * dotUV * u.z + (s * s - dotUU) * v.z + 2.0f * s * cross.z
    };
}

inline XrPosef PoseMultiply(const XrPosef& a, const XrPosef& b) {
    const XrVector3f r = QuatRotateVec(a.orientation, b.position);
    return XrPosef{
        NormalizeQuat(QuatMultiply(a.orientation, b.orientation)),
        XrVector3f{a.position.x + r.x, a.position.y + r.y, a.position.z + r.z}
    };
}

inline XrPosef PoseInverse(const XrPosef& p) {
    const XrQuaternionf invQ = QuatConjugate(NormalizeQuat(p.orientation));
    const XrVector3f negP{-p.position.x, -p.position.y, -p.position.z};
    return XrPosef{invQ, QuatRotateVec(invQ, negP)};
}

}  // namespace pulsar_xr
