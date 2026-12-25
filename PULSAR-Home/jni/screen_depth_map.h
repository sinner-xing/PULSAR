#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>
#include "spatial_window.h"

namespace ph {
constexpr int depthW = 384, depthH = 224, depthN = depthW * depthH;

inline bool depthEligible(int slot, int stereoMode) {
    return slot >= 0 && slot <= 2 && stereoMode == STEREO_2D;
}

static constexpr float kDepthShiftAt200 = 0.024f;

struct DepthProjection {
    float shift, convergence;
    DepthProjection(int strength, int position)
        : shift(kDepthShiftAt200 * strength / 200.f)
        , convergence(0.50f - 0.010f * position) {}

    // Reserve the largest possible displacement of either eye across z in [0, 1].
    // A single scale keeps straight lines straight and never changes with the scene.
    float inset() const {
        return shift * std::max(std::fabs(convergence), std::fabs(1.f - convergence));
    }
};

struct DepthRegion {
    int x, y;
    explicit DepthRegion(float aspect) {
        // Symmetric padding. GL reads the first row at the bottom of the FBO;
        // the capture shader writes the top of the video there.
        x = std::max(0, (depthW - int(std::round(depthH * aspect))) / 2);
        y = std::max(0, (depthH - int(std::round(depthW / aspect))) / 2);
    }
    float scaleX() const { return float(depthW - 2*x) / depthW; }
    float scaleY() const { return float(depthH - 2*y) / depthH; }
};

// ZipDepth predicts relative inverse depth. Use the visible region for range
// estimation so replicated padding never dominates portrait frames.
class ScreenDepthMap {
    std::vector<float> samples, history;
public:
    void reset() { history.clear(); }

    bool convert(const std::vector<float>& raw, DepthRegion r, std::vector<uint8_t>& map) {
        samples.clear();
        for (int y = r.y; y < depthH-r.y; ++y) {
            for (int x = r.x; x < depthW-r.x; ++x) {
                float z = raw[y*depthW+x];
                if (!std::isfinite(z)) return false;
                samples.push_back(z);
            }
        }
        const auto trim = samples.size() / 100;
        auto start = samples.begin() + trim, end = samples.end() - trim - 1;
        std::nth_element(samples.begin(), start, samples.end());
        const float low = *start;
        std::nth_element(start, end, samples.end());
        const float span = *end - low;
        const bool first = history.empty();
        history.resize(depthN);
        map.resize(depthN);
        // Bound the slope so even the maximum 250% shift has an inverse.
        const float limit = 0.95f / (0.5f * kDepthShiftAt200 * 2.5f * depthW * r.scaleX());
        for (int y = r.y; y < depthH-r.y; ++y) {
            float* row = &history[y*depthW];
            for (int x = r.x; x < depthW-r.x; ++x) {
                float z = span > 0 ? std::clamp((raw[y*depthW+x]-low)/span, 0.f, 1.f) : 0.35f;
                // Only blend small changes. Large changes (cuts/motion) replace history.
                float keep = first ? 0.f : std::max(0.f, 0.7f - 4.f*std::abs(z-row[x]));
                row[x] = z + keep*(row[x]-z);
            }
            for (int x = r.x+1; x < depthW-r.x; ++x)
                row[x] = std::min(row[x], row[x-1]+limit);
            for (int x = depthW-r.x-2; x >= r.x; --x)
                row[x] = std::min(row[x], row[x+1]+limit);
            for (int x = 0; x < depthW; ++x)
                map[y*depthW+x] = uint8_t(row[std::clamp(x, r.x, depthW-r.x-1)]*255.f+0.5f);
        }
        for (int y = 0; y < r.y; ++y) {
            std::copy_n(map.data()+r.y*depthW, depthW, map.data()+y*depthW);
            std::copy_n(map.data()+(depthH-r.y-1)*depthW, depthW, map.data()+(depthH-y-1)*depthW);
        }
        return true;
    }
};
} // namespace ph
