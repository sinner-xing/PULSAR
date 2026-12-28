#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdio>
#include <functional>
#include <string>
#include <vector>

namespace pulsar_xr {

enum class PeriodSource {
    WAITING_POLL = 0,
    MEASURED_MODE = 1,
};

inline const char* periodSourceName(PeriodSource s) {
    return (s == PeriodSource::MEASURED_MODE) ? "measured_mode" : "waiting_poll";
}

struct FrameTimestampSupportEval {
    bool supported = false;
    std::string reason;
    int32_t eglError = 0;
};

// Pure C++ support check for EGL_ANDROID_get_frame_timestamps (EGL_DISPLAY_PRESENT_TIME_ANDROID == 0x343A).
// Missing eglGetFrameTimestampSupportedANDROID entry point is NEVER treated as supported.
inline FrameTimestampSupportEval evaluateFrameTimestampSupport(
    bool hasExtension,
    bool hasGetNextFrameId,
    bool hasGetFrameTimestamps,
    bool hasGetFrameTimestampSupported,
    bool surfaceAttribOk,
    int32_t surfaceAttribErr,
    bool querySupportedOk,
    int32_t querySupportedErr) {
    FrameTimestampSupportEval ev{};
    if (!hasExtension) {
        ev.reason = "extension EGL_ANDROID_get_frame_timestamps absent";
        return ev;
    }
    if (!hasGetNextFrameId) {
        ev.reason = "missing eglGetNextFrameIdANDROID entry point";
        return ev;
    }
    if (!hasGetFrameTimestamps) {
        ev.reason = "missing eglGetFrameTimestampsANDROID entry point";
        return ev;
    }
    if (!hasGetFrameTimestampSupported) {
        ev.reason = "missing eglGetFrameTimestampSupportedANDROID entry point";
        return ev;
    }
    if (!surfaceAttribOk) {
        ev.reason = "eglSurfaceAttrib(EGL_TIMESTAMPS_ANDROID) failed";
        ev.eglError = surfaceAttribErr;
        return ev;
    }
    if (!querySupportedOk) {
        ev.reason = "eglGetFrameTimestampSupportedANDROID(0x343A) returned false";
        ev.eglError = querySupportedErr;
        return ev;
    }
    ev.supported = true;
    ev.reason = "ok";
    return ev;
}

enum class PresentQueryStatus {
    UNSUPPORTED = 0,
    NO_QUERY = 1,
    FIRST_VALID = 2,
    VALID_ADJACENT = 3,
    VALID_SPAN = 4,
    PENDING = 5,
    INVALID = 6,
    CALL_FAILED = 7,
    OUT_OF_ORDER_OR_DUP = 8,
};

struct PresentQueryRawResult {
    bool callOk = false;
    int32_t eglError = 0;
    int64_t timestampNs = -1;  // >0 valid, -2 pending, -1 invalid
};

struct PresentFeedbackResult {
    PresentQueryStatus status = PresentQueryStatus::NO_QUERY;
    int surfaceGen = 0;
    uint64_t xrFrameIndex = 0;
    uint64_t prevXrFrameIndex = 0;
    uint64_t frameSpan = 0;
    uint64_t eglFrameId = 0;
    int64_t predictedDisplayTime = 0;
    int64_t predictedDisplayPeriod = 0;
    int64_t appDisplayTime = 0;
    int64_t submitMonoNs = 0;
    float displayRefreshHz = 0.0f;
    int displayModeId = -1;
    int displayW = 0;
    int displayH = 0;
    PeriodSource periodSource = PeriodSource::WAITING_POLL;
    int64_t poseBaseNs = 0;
    int64_t presentTimeNs = -1;
    int64_t deltaUs = -1;
    int32_t eglError = 0;
};

// Measure the residual against the uncorrected GL sampling target. Feeding
// corrected targets back here would count the same correction twice.
struct ScanoutTiming {
    int64_t periodNs = 0;
    int64_t lastNs = 0;
    int64_t offsetNs = 0;
    int mode = -1;
    std::array<int64_t, 5> errors{};
    size_t used = 0, next = 0;

    bool current(int64_t now, int64_t period, int modeId) const {
        return used == errors.size() && periodNs == period && mode == modeId &&
               now >= lastNs && now - lastNs <= 8 * period;
    }

    void observe(const PresentFeedbackResult& fb, int64_t now) {
        const int64_t period = fb.predictedDisplayPeriod;
        if (fb.periodSource != PeriodSource::MEASURED_MODE || period <= 0 ||
            fb.poseBaseNs <= 0 || fb.presentTimeNs <= fb.poseBaseNs - period ||
            fb.presentTimeNs > now || now - fb.presentTimeNs > 8 * period) return;
        if (periodNs != period || mode != fb.displayModeId || fb.presentTimeNs - lastNs > 8 * period) {
            *this = {};
            periodNs = period;
            mode = fb.displayModeId;
        }
        if (fb.presentTimeNs <= lastNs) return;
        lastNs = fb.presentTimeNs;
        errors[next] = lastNs - fb.poseBaseNs;
        next = (next + 1) % errors.size();
        if (used < errors.size()) ++used;
        if (used == errors.size()) {
            auto samples = errors;
            std::sort(samples.begin(), samples.end());
            offsetNs = samples[samples.size()/2];
        }
    }
};

struct PresentTrackerCounters {
    uint64_t noQueryCount = 0;
    uint64_t firstValidCount = 0;
    uint64_t validAdjacentCount = 0;
    uint64_t validSpanCount = 0;
    uint64_t pendingCount = 0;
    uint64_t invalidCount = 0;
    uint64_t callFailedCount = 0;
    uint64_t outOfOrderCount = 0;
    uint64_t expiredMissingCount = 0;
};

// Pure C++ frame-presentation feedback ring & classifier.
// Single unified query path (`pollFeedback`; `pollSubmitLag` delegates directly to it)
// shared between Android GlesCompositor and all host tests.
// Strictly scoped to a single Surface generation so intervals NEVER cross displays/surfaces.
class PresentTracker {
public:
    // AOSP FrameEventHistory retains eight swaps by default, including reprojected frames.
    static constexpr size_t kRingSize = 8;
    static constexpr uint64_t kQueryLagSubmits = 3;

    void setSupported(bool supported) { supported_ = supported; }
    bool isSupported() const { return supported_; }
    int surfaceGen() const { return surfaceGen_; }

    void resetForSurfaceGen(int newGen) {
        for (auto& slot : ring_) {
            if (slot.occupied && !slot.resolved) {
                counters_.expiredMissingCount++;
            }
            slot = Record{};
        }
        surfaceGen_ = newGen;
        head_ = 0;
        submitSeq_ = 0;
        hasLastValid_ = false;
        lastValidPresentNs_ = -1;
        lastValidXrFrame_ = 0;
        lastValidEglId_ = 0;
    }

    void recordSubmit(uint64_t eglFrameId, uint64_t xrFrameIndex,
                      int64_t predictedDisplayTime, int64_t appDisplayTime,
                      int64_t submitMonoNs,
                      int64_t predictedDisplayPeriod = 0,
                      float displayRefreshHz = 0.0f,
                      int displayModeId = -1,
                      int displayW = 0,
                      int displayH = 0,
                      PeriodSource periodSource = PeriodSource::WAITING_POLL,
                      int64_t poseBaseNs = 0) {
        if (!supported_) return;
        submitSeq_++;
        Record& dst = ring_[head_];
        if (dst.occupied && !dst.resolved) {
            counters_.expiredMissingCount++;
        }
        dst = Record{};
        dst.occupied = true;
        dst.resolved = false;
        dst.surfaceGen = surfaceGen_;
        dst.submitSeq = submitSeq_;
        dst.eglFrameId = eglFrameId;
        dst.xrFrameIndex = xrFrameIndex;
        dst.predictedDisplayTime = predictedDisplayTime;
        dst.predictedDisplayPeriod = predictedDisplayPeriod;
        dst.appDisplayTime = appDisplayTime;
        dst.submitMonoNs = submitMonoNs;
        dst.poseBaseNs = poseBaseNs;
        dst.displayRefreshHz = displayRefreshHz;
        dst.displayModeId = displayModeId;
        dst.displayW = displayW;
        dst.displayH = displayH;
        dst.periodSource = periodSource;
        head_ = (head_ + 1) % kRingSize;
    }

    // Unified feedback query:
    // - Scans all occupied, unresolved slots in current surfaceGen with age >= kQueryLagSubmits
    //   in ascending submitSeq order.
    // - Pending slots remain unresolved so they are retried on subsequent submits and settle ONCE.
    // - A stuck-pending slot NEVER blocks newer eligible slots from settling!
    // - Returns the first slot that settles to a terminal state; otherwise returns the newest
    //   pending result (or NO_QUERY if none are eligible).
    template <typename QueryFn>
    PresentFeedbackResult pollFeedback(QueryFn&& queryFn) {
        PresentFeedbackResult out{};
        out.surfaceGen = surfaceGen_;
        if (!supported_) {
            out.status = PresentQueryStatus::UNSUPPORTED;
            return out;
        }

        std::array<Record*, kRingSize> eligible{};
        size_t eligibleCount = 0;
        for (size_t i = 0; i < kRingSize; ++i) {
            Record& r = ring_[i];
            if (!r.occupied || r.resolved || r.surfaceGen != surfaceGen_) continue;
            if (submitSeq_ < r.submitSeq + kQueryLagSubmits) continue;
            eligible[eligibleCount++] = &r;
        }

        if (eligibleCount == 0) {
            counters_.noQueryCount++;
            out.status = PresentQueryStatus::NO_QUERY;
            return out;
        }

        std::sort(eligible.begin(), eligible.begin() + eligibleCount,
                  [](const Record* a, const Record* b) { return a->submitSeq < b->submitSeq; });

        bool havePending = false;
        PresentFeedbackResult pendingOut{};
        for (size_t i = 0; i < eligibleCount; ++i) {
            PresentFeedbackResult cur = querySingle(*eligible[i], std::forward<QueryFn>(queryFn));
            if (cur.status == PresentQueryStatus::PENDING) {
                havePending = true;
                pendingOut = cur;
                continue;  // Keep scanning so stuck-pending frames NEVER starve newer frames.
            }
            return cur;
        }

        if (havePending) {
            return pendingOut;
        }
        counters_.noQueryCount++;
        out.status = PresentQueryStatus::NO_QUERY;
        return out;
    }

    // Compatibility alias delegating directly to the single unified pollFeedback() path.
    template <typename QueryFn>
    PresentFeedbackResult pollSubmitLag(QueryFn&& queryFn) {
        return pollFeedback(std::forward<QueryFn>(queryFn));
    }

    const PresentTrackerCounters& counters() const { return counters_; }
    bool hasLastValid() const { return hasLastValid_; }
    int64_t lastValidPresentNs() const { return lastValidPresentNs_; }
    uint64_t lastValidXrFrame() const { return lastValidXrFrame_; }

private:
    struct Record {
        bool occupied = false;
        bool resolved = false;
        bool countedPending = false;
        int surfaceGen = 0;
        uint64_t submitSeq = 0;
        uint64_t eglFrameId = 0;
        uint64_t xrFrameIndex = 0;
        int64_t predictedDisplayTime = 0;
        int64_t predictedDisplayPeriod = 0;
        int64_t appDisplayTime = 0;
        int64_t submitMonoNs = 0;
        int64_t poseBaseNs = 0;
        float displayRefreshHz = 0.0f;
        int displayModeId = -1;
        int displayW = 0;
        int displayH = 0;
        PeriodSource periodSource = PeriodSource::WAITING_POLL;
    };

    template <typename QueryFn>
    PresentFeedbackResult querySingle(Record& r, QueryFn&& queryFn) {
        PresentFeedbackResult out{};
        out.surfaceGen = r.surfaceGen;
        out.xrFrameIndex = r.xrFrameIndex;
        out.eglFrameId = r.eglFrameId;
        out.predictedDisplayTime = r.predictedDisplayTime;
        out.predictedDisplayPeriod = r.predictedDisplayPeriod;
        out.appDisplayTime = r.appDisplayTime;
        out.submitMonoNs = r.submitMonoNs;
        out.poseBaseNs = r.poseBaseNs;
        out.displayRefreshHz = r.displayRefreshHz;
        out.displayModeId = r.displayModeId;
        out.displayW = r.displayW;
        out.displayH = r.displayH;
        out.periodSource = r.periodSource;

        const PresentQueryRawResult q = queryFn(r.eglFrameId);
        if (!q.callOk) {
            r.resolved = true;
            counters_.callFailedCount++;
            out.status = PresentQueryStatus::CALL_FAILED;
            out.eglError = q.eglError;
            return out;
        }
        if (q.timestampNs == -2) {
            if (!r.countedPending) {
                r.countedPending = true;
                counters_.pendingCount++;
            }
            out.status = PresentQueryStatus::PENDING;
            return out;
        }
        if (q.timestampNs == -1 || q.timestampNs <= 0) {
            r.resolved = true;
            counters_.invalidCount++;
            out.status = PresentQueryStatus::INVALID;
            return out;
        }

        // Valid positive timestamp received — resolve ONCE.
        r.resolved = true;
        out.presentTimeNs = q.timestampNs;

        if (hasLastValid_ &&
            (r.eglFrameId <= lastValidEglId_ || r.xrFrameIndex < lastValidXrFrame_ ||
             q.timestampNs <= lastValidPresentNs_)) {
            counters_.outOfOrderCount++;
            out.status = PresentQueryStatus::OUT_OF_ORDER_OR_DUP;
            out.prevXrFrameIndex = lastValidXrFrame_;
            return out;
        }

        if (!hasLastValid_) {
            hasLastValid_ = true;
            lastValidPresentNs_ = q.timestampNs;
            lastValidXrFrame_ = r.xrFrameIndex;
            lastValidEglId_ = r.eglFrameId;
            counters_.firstValidCount++;
            out.status = PresentQueryStatus::FIRST_VALID;
            return out;
        }

        out.prevXrFrameIndex = lastValidXrFrame_;
        out.frameSpan = r.xrFrameIndex - lastValidXrFrame_;
        out.deltaUs = (q.timestampNs - lastValidPresentNs_) / 1000LL;
        lastValidPresentNs_ = q.timestampNs;
        lastValidXrFrame_ = r.xrFrameIndex;
        lastValidEglId_ = r.eglFrameId;

        if (out.frameSpan == 1) {
            counters_.validAdjacentCount++;
            out.status = PresentQueryStatus::VALID_ADJACENT;
        } else {
            counters_.validSpanCount++;
            out.status = PresentQueryStatus::VALID_SPAN;
        }
        return out;
    }

    bool supported_ = false;
    int surfaceGen_ = 0;
    size_t head_ = 0;
    uint64_t submitSeq_ = 0;
    std::array<Record, kRingSize> ring_{};
    bool hasLastValid_ = false;
    int64_t lastValidPresentNs_ = -1;
    uint64_t lastValidXrFrame_ = 0;
    uint64_t lastValidEglId_ = 0;
    PresentTrackerCounters counters_{};
};

// Shared sampling decision helper for [FRAME] COMPOSITED logging so key transition
// events (FIRST_VALID, VALID_SPAN, first VALID_ADJACENT after non-adjacent event,
// CALL_FAILED, INVALID, OUT_OF_ORDER_OR_DUP) are never silently dropped by %60 sampling.
struct CompositedLogTracker {
    int surfaceGen = -1;
    bool needNextAdjacentLog = true;

    void reset(int newGen = -1) {
        surfaceGen = newGen;
        needNextAdjacentLog = true;
    }

    bool shouldLogComposited(uint64_t frameIndex, bool swapOk, const PresentFeedbackResult& fb) {
        if (fb.surfaceGen != surfaceGen) {
            surfaceGen = fb.surfaceGen;
            needNextAdjacentLog = true;
        }
        bool log = (frameIndex <= 5) || (frameIndex % 60 == 0) || !swapOk;
        switch (fb.status) {
            case PresentQueryStatus::FIRST_VALID:
            case PresentQueryStatus::VALID_SPAN:
            case PresentQueryStatus::CALL_FAILED:
            case PresentQueryStatus::INVALID:
            case PresentQueryStatus::OUT_OF_ORDER_OR_DUP:
                needNextAdjacentLog = true;
                log = true;
                break;
            case PresentQueryStatus::PENDING:
                needNextAdjacentLog = true;
                break;
            case PresentQueryStatus::VALID_ADJACENT:
                if (needNextAdjacentLog) {
                    needNextAdjacentLog = false;
                    log = true;
                }
                break;
            case PresentQueryStatus::UNSUPPORTED:
            case PresentQueryStatus::NO_QUERY:
                break;
        }
        return log;
    }
};

inline void formatHistPres(const PresentFeedbackResult& res, char* buf, size_t cap) {
    if (!buf || cap == 0) return;
    switch (res.status) {
        case PresentQueryStatus::UNSUPPORTED:
            std::snprintf(buf, cap, "NA(unsupported)");
            break;
        case PresentQueryStatus::NO_QUERY:
            std::snprintf(buf, cap, "NA(no_query)");
            break;
        case PresentQueryStatus::FIRST_VALID:
            std::snprintf(buf, cap, "f%llu(first_valid,egl=%llu,gen=%d,presNs=%lld)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen,
                          static_cast<long long>(res.presentTimeNs));
            break;
        case PresentQueryStatus::VALID_ADJACENT:
            std::snprintf(buf, cap, "f%llu(adjMs=%.2f from f%llu,egl=%llu,gen=%d,presNs=%lld)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          res.deltaUs / 1000.0,
                          static_cast<unsigned long long>(res.prevXrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen,
                          static_cast<long long>(res.presentTimeNs));
            break;
        case PresentQueryStatus::VALID_SPAN:
            std::snprintf(buf, cap, "f%llu(spanMs=%.2f over %llu frames from f%llu,egl=%llu,gen=%d,presNs=%lld)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          res.deltaUs / 1000.0,
                          static_cast<unsigned long long>(res.frameSpan),
                          static_cast<unsigned long long>(res.prevXrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen,
                          static_cast<long long>(res.presentTimeNs));
            break;
        case PresentQueryStatus::PENDING:
            std::snprintf(buf, cap, "NA(pending,f=%llu,egl=%llu,gen=%d)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen);
            break;
        case PresentQueryStatus::INVALID:
            std::snprintf(buf, cap, "NA(invalid,f=%llu,egl=%llu,gen=%d)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen);
            break;
        case PresentQueryStatus::CALL_FAILED:
            std::snprintf(buf, cap, "NA(call_failed,f=%llu,egl=%llu,err=0x%x,gen=%d)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          static_cast<unsigned int>(res.eglError),
                          res.surfaceGen);
            break;
        case PresentQueryStatus::OUT_OF_ORDER_OR_DUP:
            std::snprintf(buf, cap, "NA(out_of_order,f=%llu,egl=%llu,gen=%d)",
                          static_cast<unsigned long long>(res.xrFrameIndex),
                          static_cast<unsigned long long>(res.eglFrameId),
                          res.surfaceGen);
            break;
    }
}

// Formats the historical feedback frame's own original submission metadata so the
// log line is fully self-contained for same-frame timing verification.
inline void formatHistMeta(const PresentFeedbackResult& res, char* buf, size_t cap) {
    if (!buf || cap == 0) return;
    if (res.status == PresentQueryStatus::UNSUPPORTED ||
        res.status == PresentQueryStatus::NO_QUERY) {
        std::snprintf(buf, cap, "NA");
        return;
    }
    std::snprintf(
        buf, cap,
        "gen:%d,f:%llu,egl:%llu,predT:%lld,predP:%lld,appT:%lld,subNs:%lld,presNs:%lld,hz:%.2f,mode:%d:%dx%d,pSrc:%s",
        res.surfaceGen,
        static_cast<unsigned long long>(res.xrFrameIndex),
        static_cast<unsigned long long>(res.eglFrameId),
        static_cast<long long>(res.predictedDisplayTime),
        static_cast<long long>(res.predictedDisplayPeriod),
        static_cast<long long>(res.appDisplayTime),
        static_cast<long long>(res.submitMonoNs),
        static_cast<long long>(res.presentTimeNs),
        res.displayRefreshHz,
        res.displayModeId,
        res.displayW,
        res.displayH,
        periodSourceName(res.periodSource));
}

}  // namespace pulsar_xr
