#pragma once

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "plsr_protocol.h"

namespace pulsar_xr {

// Five independent time domains tracked during offline bridge.csv replay.
// Never conflate host send time with device capture/prediction/IMU timestamps.
struct BridgeTimeLedger {
    bool hasSent = false;
    int64_t firstSentNs = 0;
    int64_t lastSentNs = 0;

    bool hasDevice = false;
    int64_t lastDeviceNs = 0;

    bool hasHeadDevice = false;
    int64_t lastHeadDeviceNs = 0;

    bool hasHandDevice = false;
    int64_t lastHandDeviceNs = 0;

    bool hasImuDevice = false;
    int64_t lastImuDeviceNs = 0;

    uint64_t rows = 0;
    uint32_t firstSeq = 0;
    uint32_t lastSeq = 0;
    bool hasSeq = false;
    uint64_t seqGaps = 0;
    uint64_t deviceRewinds = 0;
    uint64_t headUpdates = 0;
    uint64_t headRewinds = 0;
    uint64_t handUpdates = 0;
    uint64_t handRewinds = 0;
    uint64_t handEqual = 0;
    uint64_t imu = 0;
    uint64_t end = 0;

    int64_t spanSentNs() const {
        return hasSent ? (lastSentNs - firstSentNs) : 0;
    }

    void recordRow(int64_t sentNs, int64_t deviceNs, uint32_t seq, uint16_t flags) {
        rows++;

        if (!hasSent) {
            hasSent = true;
            firstSentNs = sentNs;
        }
        lastSentNs = sentNs;

        if (!hasSeq) {
            hasSeq = true;
            firstSeq = seq;
        } else if (seq > lastSeq + 1) {
            seqGaps += static_cast<uint64_t>(seq - lastSeq - 1);
        }
        lastSeq = seq;

        if (hasDevice && deviceNs < lastDeviceNs) {
            deviceRewinds++;
        }
        hasDevice = true;
        lastDeviceNs = deviceNs;

        if ((flags & kPlsrFlagHead6Dof) != 0) {
            if (hasHeadDevice && deviceNs < lastHeadDeviceNs) {
                headRewinds++;
            }
            hasHeadDevice = true;
            lastHeadDeviceNs = deviceNs;
            headUpdates++;
        }

        if ((flags & kPlsrFlagHandUpdate) != 0) {
            if (hasHandDevice) {
                if (deviceNs < lastHandDeviceNs) handRewinds++;
                else if (deviceNs == lastHandDeviceNs) handEqual++;
            }
            hasHandDevice = true;
            lastHandDeviceNs = deviceNs;
            handUpdates++;
        }

        if ((flags & kPlsrFlagImuFresh) != 0) {
            hasImuDevice = true;
            lastImuDeviceNs = deviceNs;
            imu++;
        }

        if ((flags & kPlsrFlagSessionEnd) != 0) {
            end++;
        }
    }
};

namespace plsr_csv_detail {

inline bool parseStrictI64(const char*& p, char expectedDelim, int64_t& out) {
    if (!p || (*p != '-' && (*p < '0' || *p > '9'))) return false;
    errno = 0;
    char* end = nullptr;
    const long long val = std::strtoll(p, &end, 10);
    if (errno != 0 || end == p) return false;
    if (*end != expectedDelim) return false;
    out = static_cast<int64_t>(val);
    p = (expectedDelim == '\0') ? end : (end + 1);
    return true;
}

inline std::string trimLineEnding(const char* line) {
    std::string s(line ? line : "");
    while (!s.empty() && (s.back() == '\n' || s.back() == '\r')) {
        s.pop_back();
    }
    return s;
}

}  // namespace plsr_csv_detail

// Strict bridge.csv replay: ANY malformed non-header row aborts explicitly,
// resets `ledger`, reports `path:lineNo` in `outError`, and returns false.
inline bool ReplayBridgeCsv(const std::string& path, BridgeTimeLedger& ledger, std::string* outError = nullptr) {
    ledger = BridgeTimeLedger{};
    if (outError) outError->clear();

    FILE* f = std::fopen(path.c_str(), "r");
    if (!f) {
        if (outError) *outError = path + ": failed to open file";
        return false;
    }

    char line[512];
    size_t lineNo = 0;
    bool firstLine = true;
    while (std::fgets(line, sizeof(line), f)) {
        lineNo++;
        const std::string trimmed = plsr_csv_detail::trimLineEnding(line);
        if (firstLine) {
            firstLine = false;
            if (trimmed == "sent_ns,device_ns,sequence,flags,state1,state2") {
                continue;
            }
        }
        if (trimmed.empty()) {
            // Allow trailing blank line only if empty? Better: reject unexpected blank lines strictly.
            std::fclose(f);
            ledger = BridgeTimeLedger{};
            if (outError) *outError = path + ":" + std::to_string(lineNo) + ": unexpected empty row";
            return false;
        }

        const char* p = trimmed.c_str();
        int64_t sentNs = 0, deviceNs = 0, seq = 0, flags = 0, s1 = 0, s2 = 0;
        const bool ok =
            plsr_csv_detail::parseStrictI64(p, ',', sentNs) &&
            plsr_csv_detail::parseStrictI64(p, ',', deviceNs) &&
            plsr_csv_detail::parseStrictI64(p, ',', seq) &&
            plsr_csv_detail::parseStrictI64(p, ',', flags) &&
            plsr_csv_detail::parseStrictI64(p, ',', s1) &&
            plsr_csv_detail::parseStrictI64(p, '\0', s2) &&
            seq >= 0 && seq <= 0xFFFFFFFFLL &&
            flags >= 0 && flags <= 0xFFFFLL &&
            s1 >= 0 && s1 <= 2 &&
            s2 >= 0 && s2 <= 2;
        if (!ok) {
            std::fclose(f);
            ledger = BridgeTimeLedger{};
            if (outError) {
                *outError = path + ":" + std::to_string(lineNo) + ": malformed row: \"" + trimmed + "\"";
            }
            return false;
        }
        ledger.recordRow(sentNs, deviceNs, static_cast<uint32_t>(seq), static_cast<uint16_t>(flags));
    }
    std::fclose(f);
    if (ledger.rows == 0) {
        if (outError) *outError = path + ": no data rows found";
        return false;
    }
    return true;
}

}  // namespace pulsar_xr
