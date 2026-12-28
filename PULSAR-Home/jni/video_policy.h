#pragma once
#include <algorithm>
#include <cstdint>

namespace ph {
enum VideoStatus {
    VIDEO_OFF, VIDEO_WAIT, VIDEO_INTERPOLATING, VIDEO_BUFFERING,
    VIDEO_LAYOUT, VIDEO_FPS, VIDEO_SIZE, VIDEO_DEPTH_SIZE,
    VIDEO_GL_ERROR, VIDEO_NO_TIME
};

struct DepthHold {
    double latencyMs = 0;
    void sample(int64_t ns) {
        const double ms = ns / 1e6;
        latencyMs = latencyMs ? latencyMs * .9 + ms * .1 : ms;
    }
    int64_t limitNs() const {
        return latencyMs >= 144 ? 0 : std::clamp(int(2 * latencyMs), 80, 160) * 1000000LL;
    }
};

struct DepthPairDecision {
    enum Action { HOLD_CURRENT, HOLD_PENDING, SHOW_LATEST };
    Action action = SHOW_LATEST;
    int pendingIndex = -1;
    int promoteIndex = -1;
    bool resetInterp = false;
    bool exactPaired = false;
    bool allowDepth = false;
    uint64_t displayedSeq = 0;
};

// Monotonic color+depth frame pairer with graceful fallback:
// - Holds the current exact-paired frame within the dynamic latency budget.
// - Never rewinds presented color frames.
// - On timeout or zero-hold (latency >= 144ms), shows the latest color frame
//   with the latest valid depth texture instead of dropping depth to 2D, and
//   re-locks onto exact pairing once depth catches up.
struct DepthPairer {
    static constexpr int kMaxPending = 8;
    struct Slot {
        uint64_t seq = 0;
        int64_t arrivedNs = 0;
    };
    Slot pending[kMaxPending]{};
    int cap = 4;
    uint64_t currentSeq = 0;
    uint64_t presentedSeq = 0;
    uint64_t fallbackHoldSeq = 0;

    static int capacityForPixels(int width, int height) {
        return int64_t(width) * height > 2560LL * 1440LL ? 5 : kMaxPending;
    }

    void reset(int capacity = kMaxPending) {
        for (auto& s : pending) s = {};
        cap = std::clamp(capacity, 1, kMaxPending);
        currentSeq = presentedSeq = fallbackHoldSeq = 0;
    }

    int recordFresh(uint64_t seq, int64_t arrivedNs) {
        int dst = 0;
        for (int i = 1; i < cap; ++i) {
            if (pending[i].seq < pending[dst].seq) dst = i;
        }
        pending[dst] = {seq, arrivedNs};
        return dst;
    }

    int findPending(uint64_t seq) const {
        if (!seq) return -1;
        for (int i = 0; i < cap; ++i) {
            if (pending[i].seq == seq) return i;
        }
        return -1;
    }

    DepthPairDecision step(uint64_t seq, int depthStatus, uint64_t depthSeq,
                           int64_t holdNs, int64_t now) {
        DepthPairDecision out{};
        if (depthStatus != 2) {
            currentSeq = 0;
            fallbackHoldSeq = 0;
            presentedSeq = std::max(presentedSeq, seq);
            out.action = DepthPairDecision::SHOW_LATEST;
            out.resetInterp = true;
            out.allowDepth = false;
            out.displayedSeq = seq;
            return out;
        }

        if (holdNs <= 0) {
            fallbackHoldSeq = 0;
            if (depthSeq == seq) {
                if (currentSeq == seq) {
                    presentedSeq = std::max(presentedSeq, seq);
                    out.action = DepthPairDecision::HOLD_CURRENT;
                    out.exactPaired = true;
                    out.allowDepth = true;
                    out.displayedSeq = seq;
                    return out;
                }
                const int match = findPending(seq);
                if (match >= 0 && seq >= presentedSeq) {
                    pending[match] = {};
                    currentSeq = seq;
                    presentedSeq = std::max(presentedSeq, seq);
                    out.action = DepthPairDecision::HOLD_CURRENT;
                    out.promoteIndex = match;
                    out.exactPaired = true;
                    out.allowDepth = true;
                    out.displayedSeq = seq;
                    return out;
                }
            }
            currentSeq = 0;
            presentedSeq = std::max(presentedSeq, seq);
            out.action = DepthPairDecision::SHOW_LATEST;
            out.resetInterp = true;
            out.allowDepth = true;
            out.displayedSeq = seq;
            return out;
        }

        if (depthSeq > currentSeq && depthSeq >= presentedSeq) {
            const int match = findPending(depthSeq);
            if (match >= 0) {
                pending[match] = {};
                currentSeq = depthSeq;
                presentedSeq = std::max(presentedSeq, currentSeq);
                fallbackHoldSeq = 0;
                out.promoteIndex = match;
            }
        }

        if (currentSeq > 0 && currentSeq >= presentedSeq) {
            if (seq <= currentSeq) {
                out.action = DepthPairDecision::HOLD_CURRENT;
                out.exactPaired = true;
                out.allowDepth = true;
                out.displayedSeq = currentSeq;
                return out;
            }
            int64_t firstNew = now;
            for (int i = 0; i < cap; ++i) {
                if (pending[i].seq > currentSeq)
                    firstNew = std::min(firstNew, pending[i].arrivedNs);
            }
            if (now - firstNew < holdNs && seq - currentSeq <= uint64_t(cap)) {
                out.action = DepthPairDecision::HOLD_CURRENT;
                out.exactPaired = true;
                out.allowDepth = true;
                out.displayedSeq = currentSeq;
                return out;
            }
        }

        // Hold budget exceeded or initial lock after startup: keep 3D active with
        // the latest valid depth map while holding a pending anchor up to holdNs
        // so incoming depth results can re-lock exact pairing cleanly.
        if (fallbackHoldSeq > 0 && fallbackHoldSeq >= presentedSeq) {
            const int held = findPending(fallbackHoldSeq);
            if (held >= 0 && now - pending[held].arrivedNs < holdNs &&
                seq - fallbackHoldSeq < uint64_t(cap)) {
                currentSeq = 0;
                presentedSeq = std::max(presentedSeq, fallbackHoldSeq);
                out.action = DepthPairDecision::HOLD_PENDING;
                out.pendingIndex = held;
                out.resetInterp = true;
                out.allowDepth = true;
                out.displayedSeq = fallbackHoldSeq;
                return out;
            }
        }

        currentSeq = 0;
        fallbackHoldSeq = seq;
        presentedSeq = std::max(presentedSeq, seq);
        out.action = DepthPairDecision::SHOW_LATEST;
        out.resetInterp = true;
        out.allowDepth = true;
        out.displayedSeq = seq;
        return out;
    }
};
} // namespace ph
