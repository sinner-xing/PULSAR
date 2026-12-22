#pragma once
#include "math3d.h"
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <time.h>

namespace ph {

// Huawei-grade 6-axis 3DoF IMU Fusion for CV10 USB HID (12d1:107e):
// 1. Automatic static gyro bias calibration (inspired by Hmd.dll 0x7970)
// 2. Ultra-gentle gravity horizon lock (kp=0.06 with strict 1g gating -> zero breathing/heartbeat wobble)
// 3. Motion-to-photon forward gyro prediction (~12ms with 0.004 rad deadband, Hmd.dll 0x6590/0x6673)
// 4. Velocity-adaptive One-Euro SLERP micro-jitter damping (rock-solid when still, 0-lag when turning)
class ImuFusion {
public:
    mutable std::mutex mu;

    Quat q = Quat::identity();
    Quat yawZero = Quat::identity();
    Vec3 integralErr{0, 0, 0};
    Vec3 gyroBias{0, 0, 0};
    Vec3 prevAcc{0, 9.8f, 0};
    Vec3 accLpf{0, 9.8f, 0};
    Vec3 gyroLpf{0, 0, 0};
    Vec3 smoothGyroRad{0, 0, 0};

    // Velocity-adaptive display stabilizer state (render thread)
    Quat displayQ = Quat::identity();
    bool hasDisplayQ = false;
    bool stabilizationEnabled = true;
    bool rollLockEnabled = true;

    int64_t lastNs = 0;
    int64_t lastHostNs = 0;
    int32_t staticSamples = 0;
    int32_t biasLearnedSamples = 0;
    float staticSec = 0.0f;
    float biasLearnedSec = 0.0f;
    bool initialized = false;

    // Gentle VR-tuned Mahony gains (prevents linear acceleration from wobbling the horizon)
    float kp = 0.06f;
    float ki = 0.002f;
    float predictLeadSec = 0.020f; // ~20ms default motion-to-photon compensation (user-tunable 0..32ms)

    // Live diagnostic telemetry (read via VrEngineNative.getImuDebug)
    int32_t pktTotal = 0;
    int32_t pktValid = 0;
    int32_t pktHostFallbackDt = 0;
    float lastDtMs = 0.0f;
    float lastRawA[3] = {0, 0, 0};
    float lastRawG[3] = {0, 0, 0};
    uint32_t lastHi = 0, lastLo = 0;

    static int64_t monotonicNs() {
        struct timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
    }

    void reset() {
        std::lock_guard<std::mutex> lk(mu);
        q = Quat::identity();
        yawZero = Quat::identity();
        displayQ = Quat::identity();
        hasDisplayQ = false;
        integralErr = {0, 0, 0};
        accLpf = {0, 9.8f, 0};
        gyroLpf = {0, 0, 0};
        smoothGyroRad = {0, 0, 0};
        lastNs = 0;
        lastHostNs = 0;
        staticSamples = 0;
        staticSec = 0.0f;
        initialized = false;
    }

    // Recenter current heading so user faces -Z cleanly while keeping horizon level
    void recenter() {
        std::lock_guard<std::mutex> lk(mu);
        float y = q.yaw();
        yawZero = Quat::fromAxisAngle({0, 1, 0}, -y);
        hasDisplayQ = false;
    }

    void setStabilization(bool enabled) {
        std::lock_guard<std::mutex> lk(mu);
        stabilizationEnabled = enabled;
        hasDisplayQ = false;
    }

    void setPredictLeadMs(float ms) {
        std::lock_guard<std::mutex> lk(mu);
        if (ms < 0.0f) ms = 0.0f;
        if (ms > 35.0f) ms = 35.0f;
        predictLeadSec = ms * 0.001f;
    }

    void setRollLock(bool enabled) {
        std::lock_guard<std::mutex> lk(mu);
        rollLockEnabled = enabled;
    }

    // Strip neck-tilt roll while preserving exact (yaw, pitch) viewing direction for level cinema viewing
    static Quat stripRoll(const Quat& inQ) {
        Vec3 fwd = inQ.rotate({0, 0, -1});
        float yaw = std::atan2(-fwd.x, -fwd.z);
        float cy = fwd.y;
        if (cy > 0.985f) cy = 0.985f;
        if (cy < -0.985f) cy = -0.985f;
        float pitch = std::asin(cy);
        return Quat::fromEulerYXZ(yaw, pitch, 0.0f).normalized();
    }

    // acc: m/s^2 in HMD frame (+X right, +Y up, +Z backward)
    // gyro: rad/s in HMD frame
    void update(int64_t timestampNs, const Vec3& acc, const Vec3& gyro) {
        std::lock_guard<std::mutex> lk(mu);
        int64_t hostNow = monotonicNs();
        if (!initialized) {
            lastNs = timestampNs;
            lastHostNs = hostNow;
            prevAcc = acc;
            accLpf = acc;
            gyroLpf = gyro;
            staticSec = 0.0f;
            initialized = true;
            // Align initial pitch/roll to gravity
            float al = acc.len();
            if (al > 1.0f) {
                Vec3 up = acc * (1.0f / al);
                Vec3 target{0, 1, 0};
                Vec3 axis = up.cross(target);
                float s = axis.len();
                float c = up.dot(target);
                if (s > 1e-5f) {
                    q = Quat::fromAxisAngle(axis * (1.0f / s), std::atan2(s, c)).normalized();
                }
            }
            float y = q.yaw();
            yawZero = Quat::fromAxisAngle({0, 1, 0}, -y);
            hasDisplayQ = false;
            return;
        }

        float dt = (timestampNs - lastNs) * 1e-9f;
        lastNs = timestampNs;
        if (dt <= 0.0f || dt > 0.1f) {
            float hostDt = (hostNow - lastHostNs) * 1e-9f;
            if (hostDt > 0.0001f && hostDt <= 0.1f) {
                dt = hostDt;
                pktHostFallbackDt++;
            } else {
                lastHostNs = hostNow;
                return;
            }
        }
        lastHostNs = hostNow;
        lastDtMs = dt * 1000.0f;

        // 1. Rate-independent static gyro bias calibration (immune to 900Hz slow-turn poisoning)
        float al = acc.len();
        prevAcc = acc;
        float lpfA = 1.0f - std::exp(-dt / 0.05f);
        accLpf = accLpf + (acc - accLpf) * lpfA;
        gyroLpf = gyroLpf + (gyro - gyroLpf) * lpfA;

        Vec3 gRawUnbiased = gyro - gyroBias;
        bool initialPhase = (biasLearnedSec < 1.0f);
        float maxBiasRate = initialPhase ? 0.026f : 0.018f; // ~1.5 deg/s warm-up, ~1.0 deg/s steady state
        float jitterTol = initialPhase ? 0.008f : 0.012f;
        bool isQuiet = (gRawUnbiased.len() < maxBiasRate)
                    && ((gyro - gyroLpf).len() < jitterTol)
                    && ((acc - accLpf).len() < 0.25f)
                    && (std::fabs(al - 9.8f) < 0.7f);
        if (isQuiet) {
            staticSamples++;
            staticSec += dt;
            float minWaitSec = 0.35f;
            if (staticSec >= minWaitSec) {
                float tau = initialPhase ? 0.45f : 8.0f;
                float alpha = 1.0f - std::exp(-dt / tau);
                gyroBias = gyroBias + (gyro - gyroBias) * alpha;
                biasLearnedSamples++;
                biasLearnedSec += dt;
            }
        } else {
            staticSamples = 0;
            staticSec = 0.0f;
        }

        // Subtract learned DC bias; suppress sub-floor residual thermal drift when head is genuinely still
        Vec3 gClean = gyro - gyroBias;
        if (isQuiet && staticSec >= 0.12f && gClean.len() < 0.007f /* ~0.40 deg/s */) {
            gClean = {0.0f, 0.0f, 0.0f};
        }
        float sA = 1.0f - std::exp(-dt / 0.015f);
        smoothGyroRad = smoothGyroRad + (gClean - smoothGyroRad) * sA;

        // 2. Pure proportional gravity horizon lock (zero body-frame integral windup / yaw leak!)
        integralErr = {0.0f, 0.0f, 0.0f};
        Vec3 g = gClean;
        float gErr = std::fabs(al - 9.8f);
        if (al > 8.8f && al < 10.8f) {
            float weight = 1.0f - (gErr / 1.0f);
            if (weight < 0.0f) weight = 0.0f;
            Vec3 a = acc * (1.0f / al);
            Vec3 estUp = q.conj().rotate({0, 1, 0});
            Vec3 err = a.cross(estUp);
            g = g + err * (kp * weight);
        }

        // 3. Integrate quaternion dq/dt = 0.5 * q * (0, gx, gy, gz)
        Quat dq{
            0.5f * ( q.w * g.x + q.y * g.z - q.z * g.y),
            0.5f * ( q.w * g.y - q.x * g.z + q.z * g.x),
            0.5f * ( q.w * g.z + q.x * g.y - q.y * g.x),
            0.5f * (-q.x * g.x - q.y * g.y - q.z * g.z)
        };
        q = Quat{q.x + dq.x * dt, q.y + dq.y * dt, q.z + dq.z * dt, q.w + dq.w * dt}.normalized();
    }

    // Decode exact 60-byte CV10 HID packet(s) verified from Hmd.dll 0x2bd0 & Monado Cv10UsbReader
    bool feedCv10Hid60(const uint8_t* pkt, int len) {
        if (!pkt || len < 60) return false;
        bool any = false;
        for (int off = 0; off + 60 <= len; off += 60) {
            const uint8_t* p = pkt + off;
            pktTotal++;
            if (p[0] != 1) break;
            uint32_t hi, lo, tag0, tag1;
            std::memcpy(&hi, p + 4, 4);
            std::memcpy(&lo, p + 8, 4);
            std::memcpy(&tag0, p + 12, 4);
            std::memcpy(&tag1, p + 28, 4);
            if (tag0 != 0 || tag1 != 1) continue;
            float rawA[3], rawG[3];
            std::memcpy(rawA, p + 16, 12);
            std::memcpy(rawG, p + 32, 12);
            lastHi = hi; lastLo = lo;
            for (int i = 0; i < 3; ++i) { lastRawA[i] = rawA[i]; lastRawG[i] = rawG[i]; }
            pktValid++;

            constexpr float G_TO_MS2 = 9.8f;
            int64_t ns = (int64_t)(((uint64_t)hi << 32) | (uint64_t)lo);
            Vec3 acc{ rawA[0] * G_TO_MS2, rawA[1] * G_TO_MS2, rawA[2] * G_TO_MS2 };
            Vec3 gyro{ rawG[0] * DEG2RAD, rawG[1] * DEG2RAD,  rawG[2] * DEG2RAD };
            update(ns, acc, gyro);
            any = true;
        }
        return any;
    }

    // Raw fused orientation (used by unit tests & non-stabilized queries)
    Quat orientation() const {
        std::lock_guard<std::mutex> lk(mu);
        return (yawZero * q).normalized();
    }

    // Render-ready orientation: ZERO phase-lag HMD tracking + tight-ramp motion-to-photon prediction.
    // Crucial VR optics law: never low-pass filter HMD head orientation (filter lag fights eye VOR and causes shaking!).
    Quat sampleForRender(float /*frameDtSec*/) {
        std::lock_guard<std::mutex> lk(mu);
        Quat target = q;

        if (stabilizationEnabled && predictLeadSec > 0.0001f) {
            // Tight, continuous prediction ramp: 0 at 0.15 deg/s (above CV10 gyro floor) -> 100% at >= 0.85 deg/s!
            // Fixes quiet-sitting 1..3.5 deg/s micro-movement lag so 3DoF screen feels nailed to the wall.
            float omega = smoothGyroRad.len();
            float omegaDeg = omega / DEG2RAD;
            float ramp = (omegaDeg - 0.15f) / 0.70f;
            if (ramp < 0.0f) ramp = 0.0f;
            if (ramp > 1.0f) ramp = 1.0f;
            float predAngle = omega * predictLeadSec * ramp;
            if (predAngle > 1e-5f) {
                if (predAngle > 0.14f) predAngle = 0.14f;
                Quat delta = Quat::fromAxisAngle(smoothGyroRad * (1.0f / omega), predAngle);
                target = (q * delta).normalized();
            }
        }
        Quat outQ = (yawZero * target).normalized();
        if (rollLockEnabled) {
            outQ = stripRoll(outQ);
        }
        displayQ = outQ;
        hasDisplayQ = true;
        return displayQ;
    }
};

} // namespace ph
