#pragma once

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <map>
#include <set>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

namespace pulsar_xr {

constexpr uint32_t kClockFlagHead6Dof = 1u;
constexpr uint32_t kClockFlagPredicted = 8u;
constexpr uint32_t kClockFlagImuFresh = 16u;
constexpr uint32_t kClockFlagSessionEnd = 256u;

// Exact reproduction of Inputs.Imu.headSeconds Java float division semantics:
//   float sec = ((float)t) / ((float)1e9);
//   long slamNs = (long)((double)sec * 1e9);
inline int64_t SlamNsFromRawHidNs(int64_t rawDeviceNs) {
    const float fNum = static_cast<float>(rawDeviceNs);
    const float fDen = static_cast<float>(1e9f);
    const float fSec = fNum / fDen;
    return static_cast<int64_t>(static_cast<double>(fSec) * 1e9);
}

struct NearestRankStats {
    size_t count = 0;
    int64_t minNs = 0;
    int64_t p50Ns = 0;
    int64_t p95Ns = 0;
    int64_t maxNs = 0;
};

inline bool ComputeNearestRankStats(std::vector<int64_t> values, NearestRankStats& out) {
    if (values.empty()) return false;
    std::sort(values.begin(), values.end());
    const size_t n = values.size();
    const size_t i50 = static_cast<size_t>(std::ceil(static_cast<double>(n) * 0.50)) - 1;
    const size_t i95 = static_cast<size_t>(std::ceil(static_cast<double>(n) * 0.95)) - 1;
    out.count = n;
    out.minNs = values.front();
    out.p50Ns = values[std::min(i50, n - 1)];
    out.p95Ns = values[std::min(i95, n - 1)];
    out.maxNs = values.back();
    return true;
}

struct HidTraceRow {
    int64_t deviceNs = 0;
    int64_t arrivalNs = 0;
};

struct BridgeTraceRow {
    uint32_t flags = 0;
    int64_t deviceNs = 0;
    int64_t sentNs = 0;
};

struct ClockSessionDiag {
    size_t sessionIndex = 0;
    bool hasExplicitEnd = false;
    int64_t windowStartExclusiveNs = 0;
    int64_t windowEndInclusiveNs = 0;
    size_t hidRows = 0;
    size_t imuRows = 0;
    size_t exactRawHits = 0;
    size_t uniqueTransformedHits = 0;
    size_t duplicateKeyImuRows = 0;
    size_t missingKeyImuRows = 0;
    size_t negativeElapsedCount = 0;
    size_t ambiguousTransformedKeys = 0;
    size_t deviceRewindCount = 0;
    size_t headPackets = 0;
    size_t headPredictedPackets = 0;
};

struct ClockDiagReport {
    size_t hidRows = 0;
    size_t bridgeRows = 0;
    size_t hidDeviceNonIncreasing = 0;
    size_t ambiguousTransformedKeys = 0;
    size_t ambiguousSessionHidRows = 0;
    size_t imuRows = 0;
    size_t exactRawHits = 0;
    size_t uniqueTransformedHits = 0;
    size_t duplicateKeyImuRows = 0;
    size_t missingKeyImuRows = 0;
    size_t negativeElapsedCount = 0;
    size_t headPackets = 0;
    size_t headPredictedPackets = 0;
    size_t sessionEndCount = 0;
    size_t sessionDeviceRewindCount = 0;
    size_t sessionResetCount = 0;
    std::vector<ClockSessionDiag> sessions;
    NearestRankStats slamMinusRawNs{};
    NearestRankStats postSendMinusArrivalNs{};
    NearestRankStats arrivalStepMinusDeviceStepNs{};
    std::vector<std::string> missingLatencyEvidence;
};

inline bool SplitCsvLineStrict(const std::string& line, std::vector<std::string>& outFields) {
    outFields.clear();
    std::string cur;
    for (char c : line) {
        if (c == '\r') continue;
        if (c == ',') {
            outFields.push_back(cur);
            cur.clear();
        } else {
            cur.push_back(c);
        }
    }
    outFields.push_back(cur);
    return !outFields.empty();
}

inline bool ParseInt64Strict(const std::string& s, int64_t& out) {
    if (s.empty()) return false;
    char* end = nullptr;
    errno = 0;
    long long v = std::strtoll(s.c_str(), &end, 10);
    if (errno != 0 || end != s.c_str() + s.size()) return false;
    out = static_cast<int64_t>(v);
    return true;
}

inline bool ParseUint32Strict(const std::string& s, uint32_t& out) {
    if (s.empty() || s[0] == '-') return false;
    char* end = nullptr;
    errno = 0;
    unsigned long v = std::strtoul(s.c_str(), &end, 10);
    if (errno != 0 || end != s.c_str() + s.size() || v > 0xFFFFFFFFUL) return false;
    out = static_cast<uint32_t>(v);
    return true;
}

inline bool LoadHidCsvStrict(const std::string& path, std::vector<HidTraceRow>& out, std::string& outErr) {
    out.clear();
    std::ifstream ifs(path);
    if (!ifs.is_open()) {
        outErr = "cannot open " + path;
        return false;
    }
    std::string line;
    size_t lineNo = 0;
    if (!std::getline(ifs, line)) {
        outErr = path + ":1: empty file";
        return false;
    }
    lineNo = 1;
    std::vector<std::string> hdr;
    SplitCsvLineStrict(line, hdr);
    int idxDev = -1, idxArr = -1;
    for (size_t i = 0; i < hdr.size(); ++i) {
        if (hdr[i] == "device_ns") idxDev = static_cast<int>(i);
        if (hdr[i] == "arrival_ns") idxArr = static_cast<int>(i);
    }
    if (idxDev < 0 || idxArr < 0) {
        outErr = path + ":1: missing required columns device_ns/arrival_ns";
        return false;
    }
    while (std::getline(ifs, line)) {
        lineNo++;
        if (line.empty() || line == "\r") continue;
        std::vector<std::string> cols;
        SplitCsvLineStrict(line, cols);
        if (static_cast<int>(cols.size()) <= std::max(idxDev, idxArr)) {
            outErr = path + ":" + std::to_string(lineNo) + ": truncated row";
            return false;
        }
        HidTraceRow row{};
        if (!ParseInt64Strict(cols[idxDev], row.deviceNs) ||
            !ParseInt64Strict(cols[idxArr], row.arrivalNs)) {
            outErr = path + ":" + std::to_string(lineNo) + ": invalid integer field";
            return false;
        }
        out.push_back(row);
    }
    return true;
}

inline bool LoadBridgeCsvStrict(const std::string& path, std::vector<BridgeTraceRow>& out, std::string& outErr) {
    out.clear();
    std::ifstream ifs(path);
    if (!ifs.is_open()) {
        outErr = "cannot open " + path;
        return false;
    }
    std::string line;
    size_t lineNo = 0;
    if (!std::getline(ifs, line)) {
        outErr = path + ":1: empty file";
        return false;
    }
    lineNo = 1;
    std::vector<std::string> hdr;
    SplitCsvLineStrict(line, hdr);
    int idxFlags = -1, idxDev = -1, idxSent = -1;
    for (size_t i = 0; i < hdr.size(); ++i) {
        if (hdr[i] == "flags") idxFlags = static_cast<int>(i);
        if (hdr[i] == "device_ns") idxDev = static_cast<int>(i);
        if (hdr[i] == "sent_ns") idxSent = static_cast<int>(i);
    }
    if (idxFlags < 0 || idxDev < 0 || idxSent < 0) {
        outErr = path + ":1: missing required columns flags/device_ns/sent_ns";
        return false;
    }
    while (std::getline(ifs, line)) {
        lineNo++;
        if (line.empty() || line == "\r") continue;
        std::vector<std::string> cols;
        SplitCsvLineStrict(line, cols);
        if (static_cast<int>(cols.size()) <= std::max({idxFlags, idxDev, idxSent})) {
            outErr = path + ":" + std::to_string(lineNo) + ": truncated row";
            return false;
        }
        BridgeTraceRow row{};
        if (!ParseUint32Strict(cols[idxFlags], row.flags) ||
            !ParseInt64Strict(cols[idxDev], row.deviceNs) ||
            !ParseInt64Strict(cols[idxSent], row.sentNs)) {
            outErr = path + ":" + std::to_string(lineNo) + ": invalid numeric field";
            return false;
        }
        out.push_back(row);
    }
    return true;
}

// Offline clock diagnostics matching clock_pairs.py strictly WITH T1-R1 session isolation:
// - Splits bridge rows strictly on PLSR SESSION_END (flags & 256).
// - Builds separate raw/transformed HID lookup tables per session using strictly bounded
//   arrival_ns intervals (never shares HID across SESSION_END boundaries!).
// - Excludes HID rows whose arrival_ns ties a boundary or whose boundary order is non-monotonic
//   (counted in ambiguousSessionHidRows; NEVER guessed or nearest-neighbor joined!).
// - Distinguishes explicit SESSION_END from within-session device_ns rewinds.
// - Preserves exact duplicate key, missing key, negative delta, and predicted flag accounting.
inline ClockDiagReport AnalyzeClockTrace(
    const std::vector<HidTraceRow>& hid,
    const std::vector<BridgeTraceRow>& bridge) {
    ClockDiagReport rep{};
    rep.hidRows = hid.size();
    rep.bridgeRows = bridge.size();
    rep.missingLatencyEvidence = {
        "Runtime UDP receive timestamp (send->recv leg missing in offline trace)",
        "Optical panel display present timestamp (recv->display leg missing in offline trace)",
    };

    // Global HID monotonicity & quantization diagnostics (within the HID stream itself).
    std::vector<int64_t> slamMinusRaw;
    slamMinusRaw.reserve(hid.size());
    std::vector<int64_t> stepDiffs;
    if (hid.size() > 1) stepDiffs.reserve(hid.size() - 1);
    for (size_t i = 0; i < hid.size(); ++i) {
        if (i > 0) {
            if (hid[i].deviceNs <= hid[i - 1].deviceNs) {
                rep.hidDeviceNonIncreasing++;
            }
            stepDiffs.push_back((hid[i].arrivalNs - hid[i - 1].arrivalNs) -
                                (hid[i].deviceNs - hid[i - 1].deviceNs));
        }
        slamMinusRaw.push_back(SlamNsFromRawHidNs(hid[i].deviceNs) - hid[i].deviceNs);
    }
    ComputeNearestRankStats(std::move(slamMinusRaw), rep.slamMinusRawNs);
    ComputeNearestRankStats(std::move(stepDiffs), rep.arrivalStepMinusDeviceStepNs);

    // 1. Partition bridge rows into explicit sessions separated by SESSION_END (flags & 256).
    struct BridgeSessionSlice {
        std::vector<BridgeTraceRow> rows;
        bool hasExplicitEnd = false;
        int64_t endSentNs = 0;
    };
    std::vector<BridgeSessionSlice> slices;
    slices.emplace_back();
    for (const auto& b : bridge) {
        if ((b.flags & kClockFlagSessionEnd) != 0) {
            rep.sessionEndCount++;
            slices.back().hasExplicitEnd = true;
            slices.back().endSentNs = b.sentNs;
            slices.emplace_back();
            continue;
        }
        slices.back().rows.push_back(b);
    }
    // Remove empty trailing slice after a final SESSION_END (e.g. both real traces).
    if (slices.size() > 1 && slices.back().rows.empty() && !slices.back().hasExplicitEnd) {
        slices.pop_back();
    }

    // 2. Check boundary monotonicity across explicit SESSION_END markers.
    std::vector<int64_t> endBoundaries;
    bool boundariesMonotonic = true;
    for (size_t s = 0; s < slices.size(); ++s) {
        if (slices[s].hasExplicitEnd) {
            if (!endBoundaries.empty() && slices[s].endSentNs <= endBoundaries.back()) {
                boundariesMonotonic = false;
            }
            endBoundaries.push_back(slices[s].endSentNs);
        }
    }

    // 3. Assign each HID row strictly to one session interval (prevEnd < arrivalNs < nextEnd).
    // If boundaries are non-monotonic or arrivalNs lands directly on a boundary, mark ambiguous and exclude!
    std::vector<std::vector<HidTraceRow>> sessionHid(slices.size());
    if (!boundariesMonotonic) {
        rep.ambiguousSessionHidRows = hid.size();
    } else {
        for (const auto& h : hid) {
            bool onBoundary = false;
            for (int64_t bTs : endBoundaries) {
                if (h.arrivalNs == bTs) {
                    onBoundary = true;
                    break;
                }
            }
            if (onBoundary) {
                rep.ambiguousSessionHidRows++;
                continue;
            }
            size_t targetIdx = 0;
            bool assigned = false;
            for (size_t s = 0; s < slices.size(); ++s) {
                if (slices[s].hasExplicitEnd) {
                    if (h.arrivalNs < slices[s].endSentNs) {
                        targetIdx = s;
                        assigned = true;
                        break;
                    }
                } else {
                    targetIdx = s;
                    assigned = true;
                    break;
                }
            }
            if (assigned) {
                sessionHid[targetIdx].push_back(h);
            } else {
                rep.ambiguousSessionHidRows++;
            }
        }
    }

    // 4. Match IMU packets independently within each session (ZERO cross-session reuse!).
    std::vector<int64_t> allElapsed;
    for (size_t s = 0; s < slices.size(); ++s) {
        ClockSessionDiag sd{};
        sd.sessionIndex = s;
        sd.hasExplicitEnd = slices[s].hasExplicitEnd;
        sd.windowStartExclusiveNs = (s > 0 && slices[s - 1].hasExplicitEnd) ? slices[s - 1].endSentNs : 0;
        sd.windowEndInclusiveNs = slices[s].hasExplicitEnd ? slices[s].endSentNs : 0;
        sd.hidRows = sessionHid[s].size();

        std::set<int64_t> rawKeys;
        std::map<int64_t, std::vector<HidTraceRow>> transformedPairs;
        for (const auto& h : sessionHid[s]) {
            rawKeys.insert(h.deviceNs);
            transformedPairs[SlamNsFromRawHidNs(h.deviceNs)].push_back(h);
        }
        for (const auto& kv : transformedPairs) {
            if (kv.second.size() != 1) {
                sd.ambiguousTransformedKeys++;
            }
        }
        rep.ambiguousTransformedKeys += sd.ambiguousTransformedKeys;

        int64_t prevImuDevNs = -1;
        bool havePrevImu = false;
        for (const auto& b : slices[s].rows) {
            if ((b.flags & kClockFlagHead6Dof) != 0) {
                sd.headPackets++;
                if ((b.flags & (kClockFlagHead6Dof | kClockFlagPredicted)) ==
                    (kClockFlagHead6Dof | kClockFlagPredicted)) {
                    sd.headPredictedPackets++;
                }
            }
            if ((b.flags & kClockFlagImuFresh) != 0) {
                if (havePrevImu && b.deviceNs < prevImuDevNs) {
                    sd.deviceRewindCount++;
                }
                prevImuDevNs = b.deviceNs;
                havePrevImu = true;
                sd.imuRows++;
                if (rawKeys.count(b.deviceNs) > 0) {
                    sd.exactRawHits++;
                }
                auto it = transformedPairs.find(b.deviceNs);
                if (it == transformedPairs.end() || it->second.empty()) {
                    sd.missingKeyImuRows++;
                } else if (it->second.size() > 1) {
                    sd.duplicateKeyImuRows++;
                } else {
                    sd.uniqueTransformedHits++;
                    const int64_t delta = b.sentNs - it->second[0].arrivalNs;
                    allElapsed.push_back(delta);
                    if (delta < 0) {
                        sd.negativeElapsedCount++;
                    }
                }
            }
        }

        rep.imuRows += sd.imuRows;
        rep.exactRawHits += sd.exactRawHits;
        rep.uniqueTransformedHits += sd.uniqueTransformedHits;
        rep.duplicateKeyImuRows += sd.duplicateKeyImuRows;
        rep.missingKeyImuRows += sd.missingKeyImuRows;
        rep.negativeElapsedCount += sd.negativeElapsedCount;
        rep.headPackets += sd.headPackets;
        rep.headPredictedPackets += sd.headPredictedPackets;
        rep.sessionDeviceRewindCount += sd.deviceRewindCount;
        rep.sessions.push_back(sd);
    }

    rep.sessionResetCount = rep.sessionEndCount + rep.sessionDeviceRewindCount;
    ComputeNearestRankStats(std::move(allElapsed), rep.postSendMinusArrivalNs);
    return rep;
}

}  // namespace pulsar_xr
