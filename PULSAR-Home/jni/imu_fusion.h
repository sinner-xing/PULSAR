#pragma once
#include "math3d.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <time.h>

namespace ph {

// CV10 USB HID (12d1:107e): six-axis orientation with gravity correction,
// gyro bias learning and render-time angular velocity prediction.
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
    Vec3 slowGyro{0, 0, 0};
    float gyroVariationSq = 0.0f;
    float outsideBandSec = 0.0f;
    Vec3 outsideAngleSum{};
    Vec3 microAngle{0, 0, 0};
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
    float steadyBiasSec = 0.0f;
    float biasLearnedSec = 0.0f;
    bool initialized = false;

    // 9-axis CV10 Magnetometer horizontal yaw anchor (bytes 44..59: tag2=2, acc=raw[45], M[3] in uT)
    bool hasMagRef = false;
    Vec3 magRefHoriz{0, 0, -1}; // Unit horizontal world-frame magnetic direction
    float magRefNorm = 0.0f;    // Reference Earth field magnitude (uT) for interference rejection
    float lastRawM[3] = {0, 0, 0};
    int lastMagAcc = 0;
    float magYawErrDeg = 0.0f;

    // Gentle VR-tuned Mahony gains (prevents linear acceleration from wobbling the horizon)
    float kp = 0.06f;
    float ki = 0.002f;
    static constexpr float kCinemaBaseSec = 0.020f;
    float predictLeadSec = kCinemaBaseSec; // ~20ms default motion-to-photon compensation (user-tunable 0..32ms)

    // Snapshot under mu. Device time is only comparable with other CV10 timestamps.
    struct RenderTiming {
        int64_t sampleNs, hostNs, deviceNs;
        uint64_t sequence;
        int hostDtCount;
        float leadMs, appliedMs;
        Vec3 rateDps;
        Quat fused;
    };
    int64_t acceptedDeviceNs = 0, acceptedHostNs = 0;
    uint64_t acceptedSequence = 0;
    bool acceptedCv10 = false;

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
        slowGyro = gyroLpf = {0, 0, 0};
        gyroVariationSq = 0.0f;
        microAngle = {};
        outsideBandSec = 0.0f;
        outsideAngleSum = {};
        smoothGyroRad = {0, 0, 0};
        lastNs = 0;
        lastHostNs = 0;
        acceptedCv10 = false;
        acceptedSequence = 0;
        staticSamples = 0;
        staticSec = 0.0f;
        steadyBiasSec = 0.0f;
        initialized = false;
        hasMagRef = false;
        magRefNorm = 0.0f;
        magYawErrDeg = 0.0f;
    }

    // Recenter current heading so user faces -Z cleanly while keeping horizon level
    void recenter() {
        std::lock_guard<std::mutex> lk(mu);
        microAngle = {};
        outsideBandSec = 0.0f;
        outsideAngleSum = {};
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
    // mag: optional calibrated magnetometer in uT in HMD frame (pass hasMag=true when valid)
    void update(int64_t timestampNs, const Vec3& acc, const Vec3& gyro, bool cv10 = false,
                const Vec3& mag = {0, 0, 0}, bool hasMag = false, int magAcc = 0) {
        std::lock_guard<std::mutex> lk(mu);
        int64_t hostNow = monotonicNs();
        auto recordInput = [&] {
            acceptedCv10 = cv10;
            acceptedDeviceNs = timestampNs;
            acceptedHostNs = hostNow;
            ++acceptedSequence;
        };
        if (!initialized) {
            recordInput();
            lastNs = timestampNs;
            lastHostNs = hostNow;
            prevAcc = acc;
            accLpf = acc;
            slowGyro = gyroLpf = gyro;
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
        recordInput();
        lastDtMs = dt * 1000.0f;

        // 1. Separate low-speed rotation from a sustained gyro offset.
        float al = acc.len();
        prevAcc = acc;
        float lpfA = 1.0f - std::exp(-dt / 0.05f);
        accLpf = accLpf + (acc - accLpf) * lpfA;
        gyroLpf = gyroLpf + (gyro - gyroLpf) * lpfA;

        // Compare the 50 ms rate to its slower trend. Measure changes over time,
        // so passing through zero during a nod does not look like a full stop.
        const float slowAlpha = 1.0f - std::exp(-dt / 0.22f);
        slowGyro = slowGyro + (gyroLpf - slowGyro) * slowAlpha;
        gyroVariationSq += ((gyroLpf - slowGyro).len2() - gyroVariationSq) * slowAlpha;
        const float variation = std::sqrt(gyroVariationSq);
        const float trend = (slowGyro - gyroBias).len();
        const bool initialPhase = biasLearnedSec < 0.8f;
        // During initial cold-start, use filtered rate stability (gyroLpf vs slowGyro)
        // so single-sample white noise or a <=2 deg/s factory MEMS bias does not block convergence,
        // while still rejecting >=2.5 deg/s deliberate slow head turns.
        const bool lowRate = initialPhase
            ? (gyroLpf - gyroBias).len() < 0.038f && (gyroLpf - slowGyro).len() < 0.015f
            : (gyroLpf - gyroBias).len() < 0.070f && (gyro - gyroLpf).len() < 0.070f;
        const bool isQuiet = lowRate && (acc - accLpf).len() < 0.25f && std::fabs(al - 9.8f) < 0.7f;
        if (isQuiet) {
            staticSamples++;
            staticSec += dt;
            if (initialPhase && staticSec >= 0.25f) {
                float alpha = 1.0f - std::exp(-dt / 0.25f);
                gyroBias = gyroBias + (gyroLpf - gyroBias) * alpha;
                biasLearnedSamples++;
                biasLearnedSec += dt;
            }
        } else {
            staticSamples = 0;
            staticSec = 0.0f;
            steadyBiasSec = 0.0f;
            microAngle = {};
            outsideBandSec = 0.0f;
            outsideAngleSum = {};
        }

        Vec3 gClean = gyro - gyroBias;
        if (initialPhase && staticSec >= 0.12f && (gyroLpf - gyroBias).len() < 0.007f) {
            // Preserve the cold-start deadband until the first bias estimate.
            gClean = {};
        } else if (!initialPhase && staticSec >= 0.35f) {
            // Fade out bias feedback as sustained rotation dominates the variation.
            const float turnThreshold = std::max(0.007f, 1.8f * variation);
            const float turnWeight = std::clamp((trend / turnThreshold - 0.85f) / 0.30f, 0.0f, 1.0f);

            // Use local angular displacement for both rate correction and bias
            // learning. Relax both gains during reversals instead of clipping
            // each small sample. The global orientation is never pulled to zero.
            const float activity = std::clamp((variation / DEG2RAD - 0.013f) / 0.008f, 0.0f, 1.0f);
            const float motionTau = 7.0f + 8.0f * std::clamp((variation - 0.007f) / 0.011f, 0.0f, 1.0f);
            const float tau = 0.20f + activity * (motionTau - 0.20f);
            // Keep deliberate changes of viewing direction when motion settles.
            if (activity < 1.0f && microAngle.len() > 0.32f * DEG2RAD) {
                microAngle = {};
            }
            // Simultaneous small yaw and pitch should not disable each other.
            // Reduce feedback from 0.7 to 1 degree on the largest axis.
            const float displacement = std::max({std::fabs(microAngle.x), std::fabs(microAngle.y),
                                                 std::fabs(microAngle.z)});
            // After a small deliberate turn, breathing can keep activity high
            // indefinitely. Once the turn ends, average 2 s outside the band
            // to move only the local reference without changing q or yawZero.
            if (displacement >= DEG2RAD && (outsideBandSec > 0.0f || turnWeight == 0.0f)) {
                outsideBandSec += dt;
                outsideAngleSum = outsideAngleSum + microAngle * dt;
                if (outsideBandSec >= 4.0f) {
                    microAngle = microAngle - outsideAngleSum * (1.0f / outsideBandSec);
                    outsideBandSec = 0.0f;
                    outsideAngleSum = {};
                }
            } else {
                outsideBandSec = 0.0f;
                outsideAngleSum = {};
            }
            const float weight = std::clamp((1.0f - displacement / DEG2RAD) / 0.30f, 0.0f, 1.0f);
            if (turnWeight >= 0.99f && (gyroLpf - slowGyro).len() < 0.002f
                    && (gyroLpf - gyroBias).len() < 0.035f) {
                steadyBiasSec += dt;
            } else {
                steadyBiasSec = 0.0f;
            }
            if (turnWeight < 1.0f && weight > 0.0f) {
                const Vec3 correction = microAngle * (weight * (1.0f - turnWeight) / tau);
                const float biasTau = 1.0f + activity * 4.0f;
                gyroBias = gyroBias + correction * (dt / biasTau);
                biasLearnedSamples++;
                biasLearnedSec += dt;
                gClean = gClean - correction;
            } else if (steadyBiasSec >= 4.0f) {
                // Sustained flat rate (< 2 deg/s, variation < 0.11 deg/s) locked out by turnWeight for >= 4s
                // is residual/thermal gyro bias, not a deliberate head turn; pull gyroBias back onto slowGyro.
                float alpha = 1.0f - std::exp(-dt / 2.5f);
                gyroBias = gyroBias + (slowGyro - gyroBias) * alpha;
                biasLearnedSamples++;
                biasLearnedSec += dt;
                gClean = gyro - gyroBias;
                microAngle = {};
                outsideBandSec = 0.0f;
                outsideAngleSum = {};
            }
            microAngle = microAngle + gClean * dt;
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

        // 4. 9-axis Magnetometer horizontal yaw anchor (strictly world +Y only; never disturbs Pitch/Roll!)
        //    Guards against indoor magnetic interference via Earth-field range & magnitude consistency check.
        if (hasMag && magAcc >= 2) {
            float mNorm = mag.len();
            if (mNorm >= 20.0f && mNorm <= 80.0f) {
                Vec3 mWorld = q.rotate(mag);
                Vec3 mHoriz{mWorld.x, 0.0f, mWorld.z};
                float hLen = mHoriz.len();
                if (hLen >= 8.0f) {
                    Vec3 mDir = mHoriz * (1.0f / hLen);
                    if (!hasMagRef) {
                        magRefHoriz = mDir;
                        magRefNorm = mNorm;
                        hasMagRef = true;
                        magYawErrDeg = 0.0f;
                    } else if (std::fabs(mNorm - magRefNorm) <= 0.20f * magRefNorm) {
                        // Signed yaw error: positive when q has drifted CCW (+Y) relative to magnetic North
                        float crossY = magRefHoriz.z * mDir.x - magRefHoriz.x * mDir.z;
                        float dotXZ  = magRefHoriz.x * mDir.x + magRefHoriz.z * mDir.z;
                        float errRad = std::atan2(crossY, dotXZ);
                        magYawErrDeg = errRad / DEG2RAD;
                        // Gentle smooth pull (kp=0.22/s, capped at 3.5 deg/s) -> zero compass jitter during fast turns,
                        // yet eliminates all gyro scale-factor & thermal yaw drift within seconds!
                        float corrRate = std::clamp(errRad * 0.22f, -3.5f * DEG2RAD, 3.5f * DEG2RAD);
                        float yawStep = -corrRate * dt;
                        if (std::fabs(yawStep) > 1e-7f) {
                            q = (Quat::fromAxisAngle({0, 1, 0}, yawStep) * q).normalized();
                        }
                        // Slowly track gentle ambient field strength drift
                        magRefNorm += (mNorm - magRefNorm) * (1.0f - std::exp(-dt / 30.0f));
                    }
                }
            }
        }
    }

    // Decode exact 60-byte CV10 HID packet(s) verified from Hmd.dll 0x2bd0 & live CV10 hardware:
    //   [0..11]  reportId=1 + 64-bit timestamp (ns)
    //   [12..27] tag0=0 + float rawA[3] (g)
    //   [28..43] tag1=1 + float rawG[3] (deg/s)
    //   [44..59] tag2 (byte44=2, byte45=accuracy 0..3) + float rawM[3] (uT, 9-axis magnetometer)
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
            float rawA[3], rawG[3], rawM[3];
            std::memcpy(rawA, p + 16, 12);
            std::memcpy(rawG, p + 32, 12);
            std::memcpy(rawM, p + 48, 12);
            bool hasMag = (p[44] == 2);
            int magAcc = hasMag ? static_cast<int>(p[45]) : 0;
            lastHi = hi; lastLo = lo;
            for (int i = 0; i < 3; ++i) {
                lastRawA[i] = rawA[i];
                lastRawG[i] = rawG[i];
                if (hasMag) lastRawM[i] = rawM[i];
            }
            if (hasMag) lastMagAcc = magAcc;
            pktValid++;

            constexpr float G_TO_MS2 = 9.8f;
            int64_t ns = (int64_t)(((uint64_t)hi << 32) | (uint64_t)lo);
            Vec3 acc{ rawA[0] * G_TO_MS2, rawA[1] * G_TO_MS2, rawA[2] * G_TO_MS2 };
            Vec3 gyro{ rawG[0] * DEG2RAD, rawG[1] * DEG2RAD,  rawG[2] * DEG2RAD };
            Vec3 mag{ rawM[0], rawM[1], rawM[2] };
            update(ns, acc, gyro, true, mag, hasMag, magAcc);
            any = true;
        }
        return any;
    }

    // Raw fused orientation (used by unit tests & non-stabilized queries)
    Quat orientation() const {
        std::lock_guard<std::mutex> lk(mu);
        return (yawZero * q).normalized();
    }

    // Only the measured 90 Hz cinema path supplies a target. Keep manual settings
    // and the original low-speed ramp intact. Never feed prediction back into q.
    static float cinemaLeadSec(float base, float target, const Vec3& rate) {
        if (std::abs(base - kCinemaBaseSec) > 1e-6f || target <= base) return base;
        const float speed = std::hypot(rate.x, rate.y) / DEG2RAD;
        if (speed <= 3.f) return base;
        return base + (std::min(target, 0.032f) - base) * (1.f - 3.f / speed);
    }

    // Render-ready orientation: ZERO phase-lag HMD tracking + tight-ramp motion-to-photon prediction.
    // Crucial VR optics law: never low-pass filter HMD head orientation (filter lag fights eye VOR and causes shaking!).
    Quat sampleForRender(float /*frameDtSec*/, RenderTiming* timing = nullptr, float cinemaTargetSec = 0.f) {
        std::lock_guard<std::mutex> lk(mu);
        if (timing) {
            if (acceptedCv10) {
                *timing = {monotonicNs(), acceptedHostNs, acceptedDeviceNs, acceptedSequence,
                           pktHostFallbackDt, predictLeadSec * 1000.f, 0.f,
                           smoothGyroRad * (1.f / DEG2RAD), q};
            } else {
                *timing = {};
            }
        }
        Quat target = q;

        if (stabilizationEnabled && predictLeadSec > 0.0001f) {
            // Tight, continuous prediction ramp: 0 at 0.15 deg/s (above CV10 gyro floor) -> 100% at >= 0.85 deg/s!
            // Fixes quiet-sitting 1..3.5 deg/s micro-movement lag so 3DoF screen feels nailed to the wall.
            float omega = smoothGyroRad.len();
            float omegaDeg = omega / DEG2RAD;
            float ramp = (omegaDeg - 0.15f) / 0.70f;
            if (ramp < 0.0f) ramp = 0.0f;
            if (ramp > 1.0f) ramp = 1.0f;
            const float lead = acceptedCv10 ? cinemaLeadSec(predictLeadSec, cinemaTargetSec, smoothGyroRad)
                                            : predictLeadSec;
            float predAngle = omega * lead * ramp;
            if (predAngle > 1e-5f) {
                if (predAngle > 0.14f) predAngle = 0.14f;
                Quat delta = Quat::fromAxisAngle(smoothGyroRad * (1.0f / omega), predAngle);
                if (timing && acceptedCv10) timing->appliedMs = predAngle * 1000.f / omega;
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
