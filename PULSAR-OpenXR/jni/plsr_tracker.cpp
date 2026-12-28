#include "plsr_tracker.h"

#include <algorithm>
#include <cmath>

namespace pulsar_xr {

// Room +Y is gravity-up. Project the optical axis, independent of head roll.
static XrQuaternionf inverseHeading(XrQuaternionf q) {
    const auto f = QuatRotateVec(q, {0,0,-1});
    const float half = .5f * std::atan2(f.x, -f.z);
    return {0, std::sin(half), 0, std::cos(half)};
}

bool PlsrTracker::isFresh(int64_t lastHostNs, int64_t nowNs) const {
    if (lastHostNs <= 0 || nowNs < lastHostNs) return false;
    if (expiryNs_ > 0 && (nowNs - lastHostNs) >= expiryNs_) return false;
    return true;
}

void PlsrTracker::recordSnapshot(int64_t hostNs) {
    HistorySnapshot snap{};
    snap.hostNs = hostNs;
    snap.headEver = headEver_;
    snap.headPredicted = headPredicted_;
    snap.headLastHostNs = headLastHostNs_;
    snap.headLastDeviceNs = headLastDeviceNs_;
    snap.headRaw = headRaw_;
    snap.originQ = originQ_;
    snap.originP = originP_;
    snap.headPoseSeq = headPoseSeq_;
    snap.recenterSeq = recenterSeq_;
    snap.trackingSessionEpoch = trackingSessionEpoch_;
    snap.hands[0] = hands_[0];
    snap.hands[1] = hands_[1];

    if (!history_.empty() && history_.back().hostNs == hostNs) {
        history_.back() = snap;
    } else if (history_.empty() || hostNs > history_.back().hostNs) {
        history_.push_back(snap);
#ifdef __ANDROID__
        while(history_.size()>1 && hostNs-history_.front().hostNs>expiryNs_ && expiryNs_>0)
            history_.pop_front();
#endif
    } else {
        auto it = history_.begin();
        while (it != history_.end() && it->hostNs <= hostNs) {
            ++it;
        }
        history_.insert(it, snap);
    }
    if (hostNs > lastEventHostNs_) {
        lastEventHostNs_ = hostNs;
    }
}

TrackingSample PlsrTracker::buildSample(const HistorySnapshot& snap, int64_t nowNs) const {
    TrackingSample out{};
    out.headPoseSeq = snap.headPoseSeq;
    out.recenterSeq = snap.recenterSeq;
    out.trackingSessionEpoch = snap.trackingSessionEpoch;
    out.headLastHostNs = snap.headLastHostNs;
    out.headLastDeviceNs = snap.headLastDeviceNs;
    out.headPredicted = snap.headPredicted;
    out.headLive = snap.headEver && isFresh(snap.headLastHostNs, nowNs);
    if (out.headLive) {
        out.headPose.orientation = NormalizeQuat(QuatMultiply(snap.originQ, snap.headRaw.orientation));
        const XrVector3f delta{
            snap.headRaw.position.x - snap.originP.x,
            snap.headRaw.position.y - snap.originP.y,
            snap.headRaw.position.z - snap.originP.z,
        };
        out.headPose.position = QuatRotateVec(snap.originQ, delta);
    }

    for (int s = 0; s < 2; ++s) {
        const HandState& h = snap.hands[s];
        out.hands[s].lastHostNs = h.lastHostNs;
        out.hands[s].lastDeviceNs = h.lastDeviceNs;
        out.hands[s].hasInput = h.hasInput;
        out.hands[s].buttons = h.buttons;
        out.hands[s].stickX = h.stickX;
        out.hands[s].stickY = h.stickY;
        out.hands[s].live = h.valid && isFresh(h.lastHostNs, nowNs);
        out.hands[s].state = out.hands[s].live ? h.state : 0;
        if (out.hands[s].live) {
            if (snap.headEver) {
                out.hands[s].aimPose.orientation =
                    NormalizeQuat(QuatMultiply(snap.originQ, h.aimRaw.orientation));
                const XrVector3f delta{
                    h.aimRaw.position.x - snap.originP.x,
                    h.aimRaw.position.y - snap.originP.y,
                    h.aimRaw.position.z - snap.originP.z,
                };
                out.hands[s].aimPose.position = QuatRotateVec(snap.originQ, delta);
            } else {
                out.hands[s].aimPose = h.aimRaw;
            }
        }
    }
    return out;
}

PlsrDecodeError PlsrTracker::feedBytes(const uint8_t* data, size_t len, int64_t hostNs) {
    PlsrPacket pkt{};
    const PlsrDecodeError err = DecodePlsrV1(data, len, pkt);
    if (err != PlsrDecodeError::OK) {
        stats_.decodeErrors++;
        return err;
    }
    return feedPacket(pkt, hostNs);
}

PlsrDecodeError PlsrTracker::feedPacket(const PlsrPacket& pkt, int64_t hostNs) {
    // Phase 1: Complete atomic validation BEFORE mutating any state or counter.
    if ((pkt.flags & kPlsrFlagSessionEnd) == 0) {
        if ((pkt.flags & kPlsrFlagHead6Dof) != 0 && !PoseIsValid(pkt.headPose)) {
            stats_.decodeErrors++;
            return PlsrDecodeError::INVALID_HEAD_POSE;
        }
        if ((pkt.flags & kPlsrFlagHandUpdate) != 0) {
            for (int s = 0; s < 2; ++s) {
                if (pkt.hands[s].state < 0 || pkt.hands[s].state > 2) {
                    stats_.decodeErrors++;
                    return PlsrDecodeError::INVALID_HAND_STATE;
                }
                if (pkt.hands[s].state >= 1 && !PoseIsValid(pkt.hands[s].pose)) {
                    stats_.decodeErrors++;
                    return PlsrDecodeError::INVALID_HAND_POSE;
                }
            }
        }
        if ((pkt.flags & kPlsrFlagImuFresh) != 0) {
            for (int i = 0; i < 6; ++i) {
                if (!std::isfinite(pkt.imu[i])) {
                    stats_.decodeErrors++;
                    return PlsrDecodeError::INVALID_IMU_DATA;
                }
            }
        }
    }

    // Duplicate `seq` within the active session must NOT refresh pose age or mutate state.
    if (hasLastSessionSeq_ && pkt.seq == lastSessionSeq_) {
        stats_.duplicatePackets++;
        return PlsrDecodeError::DUPLICATE_SEQ;
    }

    // Phase 2: All checks passed — commit state and append causal snapshot.
    stats_.validPackets++;
    if (stats_.hasLastSeq && pkt.seq > stats_.lastSeq + 1) {
        stats_.seqGaps += static_cast<uint64_t>(pkt.seq - stats_.lastSeq - 1);
    }
    stats_.hasLastSeq = true;
    stats_.lastSeq = pkt.seq;
    hasLastSessionSeq_ = true;
    lastSessionSeq_ = pkt.seq;

    if (hasLastDeviceNs_ && pkt.deviceNs < lastDeviceNs_) {
        stats_.deviceRewinds++;
    }
    hasLastDeviceNs_ = true;
    lastDeviceNs_ = pkt.deviceNs;

    if ((pkt.flags & kPlsrFlagImuFresh) != 0) {
        stats_.imuPackets++;
        // PoseBridge rotates gyro samples into the calibrated eye frame.
        eyeAngularVelocity_ = {pkt.imu[3], pkt.imu[4], pkt.imu[5]};
        lastImuDeviceNs_ = pkt.deviceNs;
        // Only HID/IMU updates advance a press. Head and optical packets
        // repeat the cached buttons and cannot prove Home is still held.
        constexpr uint32_t home = 0x02000000u;
        for (int s = 0; s < 2; ++s) {
            if (!(pkt.ctrl[s].buttons & home)) homeDownNs_[s] = 0;
            else if (!homeDownNs_[s] || !isFresh(lastImuHostNs_, hostNs)) homeDownNs_[s] = hostNs;
        }
        if (!homeDownNs_[0] && !homeDownNs_[1]) homeFired_ = false;
        lastImuHostNs_ = hostNs;
    }

    if ((pkt.flags & kPlsrFlagSessionEnd) != 0) {
        stats_.sessionEnds++;
        endSessionAt(hostNs);
        return PlsrDecodeError::OK;
    }

    // Per-flag head update (never drop whole packet on deviceNs rewind for a new seq).
    if ((pkt.flags & kPlsrFlagHead6Dof) != 0) {
        if (hasLastHeadDeviceNs_ && pkt.deviceNs < lastHeadDeviceNs_) {
            stats_.headRewinds++;
        }
        hasLastHeadDeviceNs_ = true;
        lastHeadDeviceNs_ = pkt.deviceNs;
        stats_.headUpdates++;

        headRaw_.orientation = NormalizeQuat(pkt.headPose.orientation);
        headRaw_.position = pkt.headPose.position;
        if (!headEver_) {
            // Establish room origin once per active session.
            originQ_ = inverseHeading(headRaw_.orientation);
            originP_ = headRaw_.position;
            headEver_ = true;
            recenterSeq_++;
        }
        headPredicted_ = (pkt.flags & kPlsrFlagPredicted) != 0;
        headLastHostNs_ = hostNs;
        headLastDeviceNs_ = pkt.deviceNs;
        headPoseSeq_++;
    }

    // Per-flag hand update: invalidating hands NEVER clears head!
    if ((pkt.flags & kPlsrFlagHandUpdate) != 0) {
        if (hasLastHandDeviceNs_) {
            if (pkt.deviceNs < lastHandDeviceNs_) stats_.handRewinds++;
            else if (pkt.deviceNs == lastHandDeviceNs_) stats_.handEqual++;
        }
        hasLastHandDeviceNs_ = true;
        lastHandDeviceNs_ = pkt.deviceNs;
        stats_.handUpdates++;

        for (int s = 0; s < 2; ++s) {
            const int32_t st = pkt.hands[s].state;
            if (st == 0) {
                hands_[s].valid = false;
                hands_[s].state = 0;
                hands_[s].lastHostNs = 0;
                hands_[s].lastDeviceNs = pkt.deviceNs;
            } else {
                hands_[s].valid = true;
                hands_[s].state = st;
                // Do NOT apply copyAim() again; sender already applied it.
                hands_[s].aimRaw.orientation = NormalizeQuat(pkt.hands[s].pose.orientation);
                hands_[s].aimRaw.position = pkt.hands[s].pose.position;
                hands_[s].lastHostNs = hostNs;
                hands_[s].lastDeviceNs = pkt.deviceNs;
            }
        }
    }

    // Raw 8-byte controller input blocks (present in every 152-byte PLSR v1 packet).
    for (int s = 0; s < 2; ++s) {
        hands_[s].hasInput = true;
        hands_[s].buttons = pkt.ctrl[s].buttons;
        hands_[s].stickX = NormalizePlsrStickAxis(pkt.ctrl[s].stickX);
        hands_[s].stickY = -NormalizePlsrStickAxis(pkt.ctrl[s].stickY);
    }

    recordSnapshot(hostNs);
    return PlsrDecodeError::OK;
}

void PlsrTracker::endSession() {
    endSessionAt(lastEventHostNs_);
}

void PlsrTracker::endSessionAt(int64_t hostNs) {
    homeDownNs_[0] = homeDownNs_[1] = lastImuHostNs_ = 0;
    homeFired_ = false;
    lastImuDeviceNs_ = 0;
    eyeAngularVelocity_ = {};
    headEver_ = false;
    headPredicted_ = false;
    headLastHostNs_ = 0;
    headLastDeviceNs_ = 0;
    headRaw_ = PoseIdentity();
    originQ_ = QuatIdentity();
    originP_ = XrVector3f{0.0f, 0.0f, 0.0f};
    headPoseSeq_ = 0;
    recenterSeq_++;
    trackingSessionEpoch_++;  // New PLSR tracking session boundary (T2-R1)
    hasLastSessionSeq_ = false;
    lastSessionSeq_ = 0;
    hasLastDeviceNs_ = false;
    lastDeviceNs_ = 0;
    hasLastHeadDeviceNs_ = false;
    lastHeadDeviceNs_ = 0;
    hasLastHandDeviceNs_ = false;
    lastHandDeviceNs_ = 0;
    for (auto& h : hands_) {
        h = HandState{};
    }
    recordSnapshot(hostNs);
}

bool PlsrTracker::tryHomeRecenter(int64_t nowNs, int64_t focusedSinceNs, XrPosef& previous) {
    constexpr int64_t longPressNs = 650000000LL;
    if (homeFired_ || lastEventHostNs_ > nowNs || !isFresh(headLastHostNs_, nowNs) ||
        !isFresh(lastImuHostNs_, nowNs)) return false;
    for (int64_t down : homeDownNs_) {
        if (!down || down < focusedSinceNs || lastImuHostNs_ - down < longPressNs ||
            headLastHostNs_ < down + longPressNs) continue;
        const XrPosef before = sample(nowNs).headPose;
        recenterAt(nowNs);
        // The event describes the new origin in the old space, not the tilted head.
        previous = PoseMultiply(before, PoseInverse(sample(nowNs).headPose));
        homeFired_ = true;
        return true;
    }
    return false;
}

void PlsrTracker::recenterAt(int64_t hostNs) {
    if (!headEver_) return;
    originQ_ = inverseHeading(headRaw_.orientation);
    originP_.x = headRaw_.position.x;
    originP_.z = headRaw_.position.z;
    recenterSeq_++;
    recordSnapshot(hostNs);
}

TrackingSample PlsrTracker::sampleDisplay(int64_t displayNs, int64_t nowNs) const {
    // Age is measured at lookup, not at future scanout. A longer display
    // queue must not make fresh tracking disappear or toggle prediction off.
    TrackingSample ts = sample(std::min(displayNs, nowNs));
    constexpr int64_t maxLead = 1000000000LL / 30;
    constexpr int64_t imuWindow = 2 * 8000000LL;
    if (!ts.headLive || displayNs < lastEventHostNs_ || !lastImuHostNs_ ||
        nowNs - ts.headLastHostNs > maxLead || nowNs - lastImuHostNs_ > maxLead ||
        std::abs(lastImuDeviceNs_ - ts.headLastDeviceNs) > imuWindow) return ts;
    // The bridge has already integrated through headLastDeviceNs. Bound
    // only the remaining rotation to one camera interval.
    const int64_t integrated = ts.headLastDeviceNs - lastImuDeviceNs_;
    const int64_t lead = std::min(maxLead, displayNs - lastImuHostNs_ - integrated);
    if (lead <= 0) return ts;
    const auto& v = eyeAngularVelocity_;
    const double speed = std::hypot(v.x, v.y, v.z);
    if (speed == 0.0) return ts;
    const double half = speed * (0.5e-9 * lead);
    const float k = static_cast<float>(std::sin(half) / speed);
    const XrQuaternionf dq{v.x*k, v.y*k, v.z*k, static_cast<float>(std::cos(half))};
    ts.headPose.orientation = NormalizeQuat(QuatMultiply(ts.headPose.orientation, dq));
    ts.headPredicted = true;
    return ts;
}

TrackingSample PlsrTracker::sample(int64_t nowNs) const {
    if (history_.empty()) {
        return TrackingSample{};
    }
    // Strictly causal lookup: choose the latest snapshot with snap.hostNs <= nowNs.
    // Querying before the first packet returns invalid (never returns future poses!).
    const HistorySnapshot* chosen = nullptr;
    for (auto it = history_.rbegin(); it != history_.rend(); ++it) {
        if (it->hostNs <= nowNs) {
            chosen = &(*it);
            break;
        }
    }
    if (!chosen) {
        return TrackingSample{};
    }
    return buildSample(*chosen, nowNs);
}

}  // namespace pulsar_xr
