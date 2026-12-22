#pragma once
#include <cmath>
#include <cstring>

namespace ph {

static constexpr float PI = 3.14159265358979323846f;
static constexpr float DEG2RAD = PI / 180.0f;

struct Vec3 {
    float x = 0, y = 0, z = 0;
    Vec3 operator+(const Vec3& b) const { return {x + b.x, y + b.y, z + b.z}; }
    Vec3 operator-(const Vec3& b) const { return {x - b.x, y - b.y, z - b.z}; }
    Vec3 operator*(float s) const { return {x * s, y * s, z * s}; }
    Vec3 operator-() const { return {-x, -y, -z}; }
    float dot(const Vec3& b) const { return x * b.x + y * b.y + z * b.z; }
    Vec3 cross(const Vec3& b) const {
        return {y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x};
    }
    float len2() const { return dot(*this); }
    float len() const { return std::sqrt(len2()); }
    Vec3 normalized() const {
        float l = len();
        return l > 1e-7f ? (*this) * (1.0f / l) : Vec3{0, 0, -1};
    }
};

struct Quat {
    float x = 0, y = 0, z = 0, w = 1;

    static Quat identity() { return {0, 0, 0, 1}; }

    static Quat fromAxisAngle(const Vec3& axis, float rad) {
        Vec3 a = axis.normalized();
        float h = rad * 0.5f;
        float s = std::sin(h);
        return {a.x * s, a.y * s, a.z * s, std::cos(h)};
    }

    static Quat fromEulerYXZ(float yawRad, float pitchRad, float rollRad) {
        return fromAxisAngle({0, 1, 0}, yawRad) *
               fromAxisAngle({1, 0, 0}, pitchRad) *
               fromAxisAngle({0, 0, 1}, rollRad);
    }

    Quat normalized() const {
        float l = std::sqrt(x * x + y * y + z * z + w * w);
        if (l < 1e-7f) return identity();
        float inv = 1.0f / l;
        return {x * inv, y * inv, z * inv, w * inv};
    }

    Quat conj() const { return {-x, -y, -z, w}; }

    Quat operator*(const Quat& b) const {
        return {
            w * b.x + x * b.w + y * b.z - z * b.y,
            w * b.y - x * b.z + y * b.w + z * b.x,
            w * b.z + x * b.y - y * b.x + z * b.w,
            w * b.w - x * b.x - y * b.y - z * b.z
        };
    }

    Vec3 rotate(const Vec3& v) const {
        Vec3 qv{x, y, z};
        Vec3 t = qv.cross(v) * 2.0f;
        return v + t * w + qv.cross(t);
    }

    static Quat slerp(const Quat& a, const Quat& b, float t) {
        float dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w;
        Quat b2 = b;
        if (dot < 0.0f) {
            dot = -dot;
            b2 = {-b.x, -b.y, -b.z, -b.w};
        }
        if (dot > 0.9995f) {
            Quat r{a.x + t * (b2.x - a.x), a.y + t * (b2.y - a.y),
                   a.z + t * (b2.z - a.z), a.w + t * (b2.w - a.w)};
            return r.normalized();
        }
        float theta0 = std::acos(dot);
        float theta = theta0 * t;
        float s0 = std::cos(theta) - dot * std::sin(theta) / std::sin(theta0);
        float s1 = std::sin(theta) / std::sin(theta0);
        return {s0 * a.x + s1 * b2.x, s0 * a.y + s1 * b2.y,
                s0 * a.z + s1 * b2.z, s0 * a.w + s1 * b2.w};
    }

    float yaw() const {
        Vec3 fwd = rotate({0, 0, -1});
        return std::atan2(-fwd.x, -fwd.z);
    }
};

// Column-major 4x4 matrix for OpenGL ES
struct Mat4 {
    float m[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};

    static Mat4 identity() { return Mat4{}; }

    static Mat4 perspective(float fovYRad, float aspect, float zNear, float zFar) {
        Mat4 r{};
        std::memset(r.m, 0, sizeof(r.m));
        float f = 1.0f / std::tan(fovYRad * 0.5f);
        r.m[0] = f / aspect;
        r.m[5] = f;
        r.m[10] = (zFar + zNear) / (zNear - zFar);
        r.m[11] = -1.0f;
        r.m[14] = (2.0f * zFar * zNear) / (zNear - zFar);
        return r;
    }

    static Mat4 fromQuatTrans(const Quat& q, const Vec3& t) {
        Mat4 r = identity();
        float xx = q.x * q.x, yy = q.y * q.y, zz = q.z * q.z;
        float xy = q.x * q.y, xz = q.x * q.z, yz = q.y * q.z;
        float wx = q.w * q.x, wy = q.w * q.y, wz = q.w * q.z;
        r.m[0] = 1 - 2 * (yy + zz); r.m[4] = 2 * (xy - wz);     r.m[8]  = 2 * (xz + wy);     r.m[12] = t.x;
        r.m[1] = 2 * (xy + wz);     r.m[5] = 1 - 2 * (xx + zz); r.m[9]  = 2 * (yz - wx);     r.m[13] = t.y;
        r.m[2] = 2 * (xz - wy);     r.m[6] = 2 * (yz + wx);     r.m[10] = 1 - 2 * (xx + yy); r.m[14] = t.z;
        return r;
    }

    static Mat4 viewFromPose(const Quat& headQ, const Vec3& headP) {
        Quat invQ = headQ.conj();
        Vec3 invP = invQ.rotate(-headP);
        return fromQuatTrans(invQ, invP);
    }

    Mat4 operator*(const Mat4& b) const {
        Mat4 r{};
        for (int c = 0; c < 4; ++c) {
            for (int row = 0; row < 4; ++row) {
                r.m[c * 4 + row] =
                    m[0 * 4 + row] * b.m[c * 4 + 0] +
                    m[1 * 4 + row] * b.m[c * 4 + 1] +
                    m[2 * 4 + row] * b.m[c * 4 + 2] +
                    m[3 * 4 + row] * b.m[c * 4 + 3];
            }
        }
        return r;
    }
};

} // namespace ph
