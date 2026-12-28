#pragma once

#include <cstdint>
#include <vector>
#include <deque>

#include <openxr/openxr.h>

#include "plsr_protocol.h"
#include "xr_math.h"

namespace pulsar_xr {

struct TrackingHandSample {
    bool live = false;
    int32_t state = 0;  // 0=invalid, 1=inertial hold (no pos tracked), 2=optical (full 6DoF tracked)
    XrPosef aimPose = PoseIdentity();
    bool hasInput = false;
    uint32_t buttons = 0;
    float stickX = 0.0f;
    float stickY = 0.0f;
    int64_t lastHostNs = 0;
    int64_t lastDeviceNs = 0;
};

struct TrackingSample {
    bool headLive = false;
    bool headPredicted = false;
    XrPosef headPose = PoseIdentity();  // Relative to session origin (LOCAL)
    int64_t headLastHostNs = 0;
    int64_t headLastDeviceNs = 0;
    uint32_t headPoseSeq = 0;
    uint32_t recenterSeq = 0;
    uint64_t trackingSessionEpoch = 1;  // Incremented ONLY on SESSION_END (never on recenter)
    TrackingHandSample hands[2]{};  // 0=left, 1=right
};

class ITrackingProvider {
public:
    virtual ~ITrackingProvider() = default;
    virtual TrackingSample sample(int64_t nowNs) const = 0;
    virtual bool tryHomeRecenter(int64_t nowNs, int64_t focusedSinceNs, XrPosef& previous) = 0;
};

struct PlsrTrackerStats {
    uint64_t validPackets = 0;
    uint64_t decodeErrors = 0;
    uint64_t duplicatePackets = 0;
    uint64_t seqGaps = 0;
    uint64_t deviceRewinds = 0;
    uint64_t headUpdates = 0;
    uint64_t headRewinds = 0;
    uint64_t handUpdates = 0;
    uint64_t handRewinds = 0;
    uint64_t handEqual = 0;
    uint64_t imuPackets = 0;
    uint64_t sessionEnds = 0;
    uint32_t lastSeq = 0;
    bool hasLastSeq = false;
};

// Offline PLSR v1 state machine implementing ITrackingProvider.
// IMPORTANT:
// - Does NOT rotate headPose (orientBodyHead already applied by PoseBridge).
// - Does NOT rotate handPose (copyAim already applied by PoseBridge).
// - Does NOT filter whole packets by deviceNs monotonicity.
// - Rejects malformed payloads (head/hand/IMU NaN/Inf) atomically before mutating state.
// - Rejects duplicate `seq` within an active session without refreshing timestamps.
// - Maintains causal snapshot history keyed by `hostNs` so querying an earlier time
//   NEVER returns future samples.
// - Expiry is disabled by default (expiryNs == 0) unless explicitly configured.
class PlsrTracker final : public ITrackingProvider {
public:
    void setExpiryNs(int64_t expiryNs) { expiryNs_ = expiryNs; }
    int64_t expiryNs() const { return expiryNs_; }

    PlsrDecodeError feedBytes(const uint8_t* data, size_t len, int64_t hostNs);
    PlsrDecodeError feedPacket(const PlsrPacket& pkt, int64_t hostNs);
    void endSession();
    void endSessionAt(int64_t hostNs);
    bool tryHomeRecenter(int64_t nowNs, int64_t focusedSinceNs, XrPosef& previous) override;
    void recenterAt(int64_t hostNs);
    TrackingSample sample(int64_t nowNs) const override;
    TrackingSample sampleDisplay(int64_t displayNs, int64_t nowNs) const;
    const PlsrTrackerStats& stats() const { return stats_; }

private:
    struct HandState {
        bool valid = false;
        int32_t state = 0;
        int64_t lastHostNs = 0;
        int64_t lastDeviceNs = 0;
        XrPosef aimRaw = PoseIdentity();
        bool hasInput = false;
        uint32_t buttons = 0;
        float stickX = 0.0f;
        float stickY = 0.0f;
    };

    struct HistorySnapshot {
        int64_t hostNs = 0;
        bool headEver = false;
        bool headPredicted = false;
        int64_t headLastHostNs = 0;
        int64_t headLastDeviceNs = 0;
        XrPosef headRaw = PoseIdentity();
        XrQuaternionf originQ = QuatIdentity();
        XrVector3f originP{0.0f, 0.0f, 0.0f};
        uint32_t headPoseSeq = 0;
        uint32_t recenterSeq = 0;
        uint64_t trackingSessionEpoch = 1;
        HandState hands[2]{};
    };

    bool isFresh(int64_t lastHostNs, int64_t nowNs) const;
    void recordSnapshot(int64_t hostNs);
    TrackingSample buildSample(const HistorySnapshot& snap, int64_t nowNs) const;

    int64_t expiryNs_ = 0;  // 0 = disabled unless explicitly set
    int64_t lastEventHostNs_ = 0;

    bool headEver_ = false;
    bool headPredicted_ = false;
    int64_t headLastHostNs_ = 0;
    int64_t headLastDeviceNs_ = 0;
    XrPosef headRaw_ = PoseIdentity();
    XrQuaternionf originQ_ = QuatIdentity();
    XrVector3f originP_{0.0f, 0.0f, 0.0f};
    uint32_t headPoseSeq_ = 0;
    uint32_t recenterSeq_ = 0;
    uint64_t trackingSessionEpoch_ = 1;
    HandState hands_[2]{};
    int64_t homeDownNs_[2]{};
    int64_t lastImuHostNs_ = 0;
    int64_t lastImuDeviceNs_ = 0;
    XrVector3f eyeAngularVelocity_{};
    bool homeFired_ = false;

    bool hasLastSessionSeq_ = false;
    uint32_t lastSessionSeq_ = 0;
    bool hasLastDeviceNs_ = false;
    int64_t lastDeviceNs_ = 0;
    bool hasLastHeadDeviceNs_ = false;
    int64_t lastHeadDeviceNs_ = 0;
    bool hasLastHandDeviceNs_ = false;
    int64_t lastHandDeviceNs_ = 0;

    std::deque<HistorySnapshot> history_;
    PlsrTrackerStats stats_{};
};

}  // namespace pulsar_xr
