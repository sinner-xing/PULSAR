#pragma once

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>

#include <openxr/openxr.h>

#include "xr_math.h"

namespace pulsar_xr {

constexpr size_t kPlsrPacketSize = 152;
constexpr uint16_t kPlsrVersion1 = 1;

enum PlsrFlags : uint16_t {
    kPlsrFlagHead6Dof    = 1u << 0,  // 1
    kPlsrFlagHand1Ok     = 1u << 1,  // 2
    kPlsrFlagHand2Ok     = 1u << 2,  // 4
    kPlsrFlagPredicted   = 1u << 3,  // 8
    kPlsrFlagImuFresh    = 1u << 4,  // 16
    kPlsrFlagHand1Active = 1u << 5,  // 32
    kPlsrFlagHand2Active = 1u << 6,  // 64
    kPlsrFlagHandUpdate  = 1u << 7,  // 128
    kPlsrFlagSessionEnd  = 1u << 8,  // 256
};

enum class PlsrDecodeError {
    OK = 0,
    NULL_INPUT,
    BAD_LENGTH,
    BAD_MAGIC,
    BAD_VERSION,
    INVALID_HEAD_POSE,
    INVALID_HAND_POSE,
    INVALID_HAND_STATE,
    INVALID_IMU_DATA,
    DUPLICATE_SEQ,
};

struct PlsrHandPacket {
    XrPosef pose{};
    int32_t state = 0;  // 0=invalid, 1=inertial hold, 2=optical
};

struct PlsrCtrlRaw {
    uint32_t buttons = 0;
    int16_t stickX = 0;
    int16_t stickY = 0;
};

struct PlsrPacket {
    uint16_t version = 0;
    uint16_t flags = 0;
    uint32_t seq = 0;
    int64_t deviceNs = 0;
    XrPosef headPose{};
    PlsrHandPacket hands[2]{};  // 0=left, 1=right
    float imu[6]{};             // ax, ay, az, gx, gy, gz
    PlsrCtrlRaw ctrl[2]{};      // 0=left (bytes 136..143), 1=right (bytes 144..151)
};

namespace plsr_le {

inline uint16_t readU16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

inline int16_t readI16(const uint8_t* p) {
    return static_cast<int16_t>(readU16(p));
}

inline uint32_t readU32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

inline int32_t readI32(const uint8_t* p) {
    return static_cast<int32_t>(readU32(p));
}

inline uint64_t readU64(const uint8_t* p) {
    uint64_t v = 0;
    for (int i = 0; i < 8; ++i) {
        v |= static_cast<uint64_t>(p[i]) << (i * 8);
    }
    return v;
}

inline int64_t readI64(const uint8_t* p) {
    return static_cast<int64_t>(readU64(p));
}

inline float readF32(const uint8_t* p) {
    const uint32_t bits = readU32(p);
    float f = 0.0f;
    std::memcpy(&f, &bits, sizeof(f));
    return f;
}

inline XrPosef readPose(const uint8_t* p) {
    XrPosef out{};
    out.orientation.x = readF32(p + 0);
    out.orientation.y = readF32(p + 4);
    out.orientation.z = readF32(p + 8);
    out.orientation.w = readF32(p + 12);
    out.position.x = readF32(p + 16);
    out.position.y = readF32(p + 20);
    out.position.z = readF32(p + 24);
    return out;
}

}  // namespace plsr_le

// Strict atomic PLSR v1 152-byte little-endian decoder.
// Validates length, magic, version, and pose/state integrity for active flags
// into a local temporary BEFORE writing `out`.
inline PlsrDecodeError DecodePlsrV1(const uint8_t* data, size_t len, PlsrPacket& out) {
    if (!data) return PlsrDecodeError::NULL_INPUT;
    if (len != kPlsrPacketSize) return PlsrDecodeError::BAD_LENGTH;
    if (data[0] != 'P' || data[1] != 'L' || data[2] != 'S' || data[3] != 'R') {
        return PlsrDecodeError::BAD_MAGIC;
    }

    const uint16_t version = plsr_le::readU16(data + 4);
    if (version != kPlsrVersion1) {
        return PlsrDecodeError::BAD_VERSION;
    }

    PlsrPacket tmp{};
    tmp.version = version;
    tmp.flags = plsr_le::readU16(data + 6);
    tmp.seq = plsr_le::readU32(data + 8);
    tmp.deviceNs = plsr_le::readI64(data + 12);
    tmp.headPose = plsr_le::readPose(data + 20);
    tmp.hands[0].pose = plsr_le::readPose(data + 48);
    tmp.hands[0].state = plsr_le::readI32(data + 76);
    tmp.hands[1].pose = plsr_le::readPose(data + 80);
    tmp.hands[1].state = plsr_le::readI32(data + 108);
    for (int i = 0; i < 6; ++i) {
        tmp.imu[i] = plsr_le::readF32(data + 112 + i * 4);
    }
    for (int s = 0; s < 2; ++s) {
        const uint8_t* c = data + 136 + s * 8;
        tmp.ctrl[s].buttons = plsr_le::readU32(c + 0);
        tmp.ctrl[s].stickX = plsr_le::readI16(c + 4);
        tmp.ctrl[s].stickY = plsr_le::readI16(c + 6);
    }

    // Skip pose validation on pure SESSION_END packets.
    if ((tmp.flags & kPlsrFlagSessionEnd) == 0) {
        if ((tmp.flags & kPlsrFlagHead6Dof) != 0) {
            if (!PoseIsValid(tmp.headPose)) {
                return PlsrDecodeError::INVALID_HEAD_POSE;
            }
        }
        if ((tmp.flags & kPlsrFlagHandUpdate) != 0) {
            for (int s = 0; s < 2; ++s) {
                if (tmp.hands[s].state < 0 || tmp.hands[s].state > 2) {
                    return PlsrDecodeError::INVALID_HAND_STATE;
                }
                if (tmp.hands[s].state >= 1) {
                    if (!PoseIsValid(tmp.hands[s].pose)) {
                        return PlsrDecodeError::INVALID_HAND_POSE;
                    }
                }
            }
        }
        if ((tmp.flags & kPlsrFlagImuFresh) != 0) {
            for (int i = 0; i < 6; ++i) {
                if (!std::isfinite(tmp.imu[i])) {
                    return PlsrDecodeError::INVALID_IMU_DATA;
                }
            }
        }
    }

    out = tmp;
    return PlsrDecodeError::OK;
}

inline float NormalizePlsrStickAxis(int16_t raw) {
    // Match Home's measured Par-CG012 dead zone and full travel.
    const int magnitude = raw < 0 ? -int(raw) : int(raw);
    if (magnitude <= 240) return 0;
    const float normalized = magnitude >= 1400 ? 1.0f : (magnitude - 240) / 1160.0f;
    return raw < 0 ? -normalized : normalized;
}

}  // namespace pulsar_xr
