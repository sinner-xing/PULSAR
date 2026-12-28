#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include "spatial_window.h"

namespace ph {

struct DepthSize {
    int w, h;
    int pixels() const { return w * h; }
};
constexpr DepthSize cpuDepth{320, 192}, gpuDepth{384, 224};
inline DepthSize depthSize(int mode) {
    return mode == 1 ? cpuDepth : mode == 2 ? gpuDepth : DepthSize{0, 0};
}

inline bool depthEligible(int slot, int stereoMode) {
    return slot >= 0 && slot <= 2 && stereoMode == STEREO_2D;
}

static constexpr float kDepthShiftAt200 = 0.0175f;
static constexpr float kNearEdgeStretch = 0.10f;

enum DepthInterpMode : int {
    DEPTH_INTERP_OFF    = 0,
    DEPTH_INTERP_MOTION = 1,
    DEPTH_INTERP_EDGE   = 2,
    DEPTH_INTERP_BLEND  = 3,
};

enum DepthFillMode : int {
    DEPTH_FILL_STRETCH = 0,
    DEPTH_FILL_LAYERED = 1,
};

struct DepthConfig {
    int mode = 0;            // 0=off, 1=CPU, 2=GPU
    int strength = 50;       // 0..250
    int position = 0;        // -100..+100 (convergence plane)
    int foreground = 0;      // -100..+100 (foreground depth curve)
    bool flatEdges = true;   // Cone-clamped left/right flat frame edges
    bool steadyEdges = true; // Guided-filter edge contour lock (Stretch mode)
    int interpMode = DEPTH_INTERP_BLEND; // 0=off, 1=motion, 2=edge, 3=blend
    int fillMode = DEPTH_FILL_STRETCH;   // 0=stretch, 1=layered fill

    bool postEquals(const DepthConfig& o) const {
        return strength == o.strength && position == o.position &&
               foreground == o.foreground && flatEdges == o.flatEdges &&
               steadyEdges == o.steadyEdges && fillMode == o.fillMode;
    }
};

struct DepthProjection {
    float shift, convergence;
    DepthProjection(int strength, int position)
        : shift(kDepthShiftAt200 * std::clamp(strength, 0, 250) / 200.f)
        , convergence(0.35f - 0.003f * std::clamp(position, -100, 100)) {}

    // When Flat Frame Edges is enabled, border disparity is smoothly clamped to 0 at
    // the frame edges, so no uniform picture inset/cropping is required.
    // Otherwise reserve the largest possible displacement of either eye across z in [0, 1].
    float inset(bool flatEdges = false) const {
        if (flatEdges) return 0.f;
        return shift * std::max(std::fabs(convergence), std::fabs(1.f - convergence));
    }
};

struct DepthRegion {
    DepthSize size;
    int x, y;
    float eyeW, eyeH;
    std::array<int, 2> trim{}; // Detected side bars inside the cropped capture, in model columns.
    DepthRegion(float aspect, DepthSize dims) : size(dims) {
        const int depthW = size.w, depthH = size.h;
        // Symmetric padding. GL reads the first row at the bottom of the FBO;
        // the capture shader writes the top of the video there.
        float safe = std::clamp(aspect, 0.25f, 4.0f);
        x = std::max(0, (depthW - int(std::round(depthH * safe))) / 2);
        y = std::max(0, (depthH - int(std::round(depthW / safe))) / 2);
        eyeW = float(cw());
        eyeH = float(ch());
    }
    DepthRegion(const SpatialWindow& w, DepthSize dims) : DepthRegion(w.aspect, dims) {
        eyeW = w.texW * w.cropScaleX;
        eyeH = w.texH * w.cropScaleY;
    }
    int cw() const { return std::max(1, size.w - 2 * x); }
    int ch() const { return std::max(1, size.h - 2 * y); }
    float scaleX() const { return float(size.w - 2 * x) / size.w; }
    float scaleY() const { return float(size.h - 2 * y) / size.h; }
};

// -----------------------------------------------------------------------------
// Foreground Scale LUT: power curve n^p anchored at screen plane (convergence),
// keeping [0, 1] range and zero-parallax plane unchanged.
// -----------------------------------------------------------------------------
inline float nearForegroundExponent(int foregroundScale) {
    return std::exp2(std::clamp(foregroundScale, -100, 100) * 0.01f);
}

inline float nearForegroundValue(float n, float exponent, float plane) {
    if (!(exponent > 0.f) || std::fabs(exponent - 1.f) < 1e-4f || !(plane > 0.f && plane < 1.f)) {
        return std::clamp(n, 0.f, 1.f);
    }
    const float pp = std::pow(plane, exponent);
    const float s = std::min((1.f - plane) / std::max(1e-5f, 1.f - pp), plane / std::max(1e-5f, pp));
    return std::clamp(plane + (std::pow(std::clamp(n, 0.f, 1.f), exponent) - pp) * s, 0.f, 1.f);
}

inline std::array<float, 256> nearForegroundTable(int foregroundScale, float plane) {
    const float expVal = nearForegroundExponent(foregroundScale);
    std::array<float, 256> tbl{};
    for (int i = 0; i < 256; ++i) tbl[i] = nearForegroundValue(i / 255.f, expVal, plane);
    return tbl;
}

// -----------------------------------------------------------------------------
// Flat Frame Edges: smooth p=4 cone clamp around screen plane at left/right edges
// to eliminate stereoscopic window violation & edge smear without cropping FOV.
// -----------------------------------------------------------------------------
inline void nearEdgeFade(float* near, int w, int cx, int cy, int cw, int ch,
                         float shift, float plane, std::array<int, 2> trim) {
    if (!(shift > 0.f) || cw < 2) return;
    // shift here is per-eye half-disparity (total disparity = 2 * shift).
    const float totalShift = 2.f * shift;
    const float slope = 2.f * kNearEdgeStretch / (totalShift * float(cw));
    const int mid = (cw + trim[0] - trim[1] + 1) / 2;
    for (int side = 0; side < 2; ++side) {
        const int count = side ? (cw - mid) : mid;
        for (int i = 0; i < count; ++i) {
            const float limit = slope * (float(i - trim[side]) + 0.5f);
            if (limit >= 2.5f) break;
            const int x = cx + (side ? (cw - 1 - i) : i);
            for (int y = cy; y < cy + ch; ++y) {
                float& val = near[size_t(y) * w + x];
                if (limit <= 0.f) { val = plane; continue; }
                const float off = val - plane;
                const float r = off / limit;
                const float r2 = r * r;
                val = plane + off / std::sqrt(std::sqrt(1.f + r2 * r2));
            }
        }
    }
}

// -----------------------------------------------------------------------------
// O(W) upward disparity-gradient limiter: preserves foreground peaks intact and
// ramps the background gently upward beside foreground edges so inverse lookup
// stays strictly monotone for the ACTIVE strength (not hardcoded 250%).
// -----------------------------------------------------------------------------
inline void limitGradientUpward(float* near, int w, int h, int cx, int cy, int cw, int ch,
                                float halfCols) {
    const float limit = halfCols > 0.f ? 0.90f / halfCols : 1.f;
    for (int y = cy; limit < 1.f && y < cy + ch; ++y) {
        float* row = near + size_t(y) * w;
        for (int x = cx + 1; x < cx + cw; ++x)
            row[x] = std::max(row[x], row[x - 1] - limit);
        for (int x = cx + cw - 2; x >= cx; --x)
            row[x] = std::max(row[x], row[x + 1] - limit);
    }
    // Replicate active borders cleanly into any letterbox padding
    for (int y = cy; y < cy + ch; ++y) {
        float* row = near + size_t(y) * w;
        for (int x = 0; x < cx; ++x) row[x] = row[cx];
        for (int x = cx + cw; x < w; ++x) row[x] = row[cx + cw - 1];
    }
    for (int y = 0; y < cy; ++y)
        std::copy_n(near + size_t(cy) * w, w, near + size_t(y) * w);
    for (int y = cy + ch; y < h; ++y)
        std::copy_n(near + size_t(cy + ch - 1) * w, w, near + size_t(y) * w);
}

// -----------------------------------------------------------------------------
// Burned-in black bar detector & edge-fill (for 2.39:1 films inside 16:9 frames,
// pillarboxed portrait clips, etc.). Prevents ZipDepth from reading black bars
// as near foreground objects.
// -----------------------------------------------------------------------------
class PictureBars {
public:
    static constexpr float kBlack = 0.02f;
    static constexpr float kMinPicture = 0.35f;
    static constexpr int kMinBar = 2;
    static constexpr int kHold = 8;

    void reset() { rows_ = {}; cols_ = {}; }

    // rgb: float CHW in [0, 1], depthW x depthH; fills burned-in bars inside region r in place.
    // Returns active content rectangle {cx, cy, cw, ch}.
    std::array<int, 4> apply(float* rgb, DepthRegion r) {
        const int depthW = r.size.w, depthH = r.size.h, depthN = r.size.pixels();
        const int rx0 = r.x, ry0 = r.y, rx1 = depthW - r.x, ry1 = depthH - r.y;
        const int rw = rx1 - rx0, rh = ry1 - ry0;
        if (rw < 8 || rh < 8) return {rx0, ry0, std::max(1, rw), std::max(1, rh)};
        if (rw != rw_ || rh != rh_) { rw_ = rw; rh_ = rh; rows_ = {}; cols_ = {}; }

        rowPeak_.assign(rh, 0.f);
        colPeak_.assign(rw, 0.f);
        for (int y = 0; y < rh; ++y) {
            const int yy = ry0 + y;
            for (int x = 0; x < rw; ++x) {
                const size_t p = size_t(yy) * depthW + (rx0 + x);
                const float luma = 0.299f * rgb[p] + 0.587f * rgb[depthN + p] + 0.114f * rgb[2 * depthN + p];
                if (luma > rowPeak_[y]) rowPeak_[y] = luma;
                if (luma > colPeak_[x]) colPeak_[x] = luma;
            }
        }
        int y0 = 0, y1 = rh, x0 = 0, x1 = rw;
        detectSide(rowPeak_, rows_, y0, y1);
        detectSide(colPeak_, cols_, x0, x1);
        const int cx = rx0 + x0, cy = ry0 + y0;
        const int cw = std::max(1, x1 - x0), ch = std::max(1, y1 - y0);
        if (cx > rx0 || cx + cw < rx1 || cy > ry0 || cy + ch < ry1) {
            for (int c = 0; c < 3; ++c) {
                float* plane = rgb + size_t(c) * depthN;
                for (int y = ry0; y < ry1; ++y) {
                    const int sy = std::clamp(y, cy, cy + ch - 1);
                    float* line = plane + size_t(y) * depthW;
                    if (sy != y) std::copy_n(plane + size_t(sy) * depthW + rx0, rw, line + rx0);
                    for (int x = rx0; x < cx; ++x) line[x] = line[cx];
                    for (int x = cx + cw; x < rx1; ++x) line[x] = line[cx + cw - 1];
                }
            }
        }
        return {cx, cy, cw, ch};
    }

private:
    struct Side { int before = 0, after = 0, age = 0; };
    int rw_ = 0, rh_ = 0;
    Side rows_{}, cols_{};
    std::vector<float> rowPeak_, colPeak_;

    static void detectSide(const std::vector<float>& peak, Side& held, int& first, int& last) {
        const int n = int(peak.size());
        int a = 0, b = n;
        while (a < n && peak[a] < kBlack) ++a;
        while (b > a && peak[b - 1] < kBlack) --b;
        if (a < n) {
            if (a > 0) ++a;
            if (b < n) --b;
            const int before = a, after = n - std::max(a, b);
            if (before < kMinBar || after < kMinBar) { held = {}; return; }
            held.before = held.before > 0 ? std::min(held.before, before) : before;
            held.after = held.after > 0 ? std::min(held.after, after) : after;
        }
        if (held.before == 0) return;
        int lo = held.before, hi = held.after;
        if (std::abs(lo - hi) > 2 + std::max(lo, hi) / 5) lo = hi = std::min(lo, hi);
        if (n - lo - hi < int(kMinPicture * n)) { held = {}; return; }
        if (held.age < kHold && ++held.age < kHold) return;
        first = lo;
        last = n - hi;
    }
};

// -----------------------------------------------------------------------------
// Fast separable 9x9 Guided Image Filter (He, Sun, Tang 2010/2013):
// Used for both Steady Edges (made == shown) and Fit Outlines / Blend interpolation.
// -----------------------------------------------------------------------------
class DepthRefit {
public:
    enum class Pass { Motion, Steady };
    DepthRefit(int width, int height, Pass pass)
        : steady_(pass == Pass::Steady), w_(width), h_(height) {
        const size_t n = size_t(w_) * h_;
        a_.assign(n, 0.f); b_.assign(n, 0.f); c_.assign(n, 0.f); d_.assign(n, 0.f); t_.assign(n, 0.f);
        acc_.assign(w_, 0.f);
    }

    void apply(const float* depth, const uint8_t* made, const uint8_t* shown, float* out) {
        const size_t n = size_t(w_) * h_;
        for (size_t i = 0; i < n; ++i) {
            const float g = float(made[i]) * (1.f / 255.f);
            a_[i] = g;
            b_[i] = g * depth[i];
            c_[i] = g * g;
        }
        box(a_.data(), a_.data());
        box(depth, d_.data());
        box(b_.data(), b_.data());
        box(c_.data(), c_.data());
        for (size_t i = 0; i < n; ++i) {
            const float variance = c_[i] - a_[i] * a_[i];
            const float denom = steady_ ? std::max(0.f,variance) + .00025f : variance + .001f;
            const float slope = (b_[i] - a_[i] * d_[i]) / denom;
            c_[i] = d_[i] - slope * a_[i];
            b_[i] = slope;
        }
        box(b_.data(), b_.data());
        box(c_.data(), c_.data());
        for (size_t i = 0; i < n; ++i) {
            out[i] = std::clamp(b_[i] * float(shown[i]) * (1.f / 255.f) + c_[i], 0.f, 1.f);
        }
    }

private:
    const bool steady_;
    int w_, h_;
    std::vector<float> a_, b_, c_, d_, t_, acc_;

    void box(const float* src, float* dst) {
        // Motion refitting repeats border texels. Steady edges uses the
        // actual number of in-bounds samples in each direction.
        const int r = steady_ ? 3 : 4, w = w_, h = h_;
        for (int y = 0; y < h; ++y) {
            const float* row = src + size_t(y) * w;
            float sum = 0.f;
            for (int i = 0; i < std::min(r,w); ++i) sum += row[i];
            for (int x = 0; x < w; ++x) {
                if (x + r < w) sum += row[x+r];
                if (x > r) sum -= row[x-r-1];
                if (steady_) {
                    t_[size_t(y)*w+x] = sum / float(std::min(w,x+r+1)-std::max(0,x-r));
                } else {
                    t_[size_t(y)*w+x] = sum + std::max(0,r-x)*row[0] + std::max(0,x+r+1-w)*row[w-1];
                }
            }
        }
        std::fill(acc_.begin(), acc_.end(), 0.f);
        for (int y = -r; y < h; ++y) {
            if (y+r < h)
                for (int x = 0; x < w; ++x) acc_[x] += t_[size_t(y+r)*w+x];
            if (y > r)
                for (int x = 0; x < w; ++x) acc_[x] -= t_[size_t(y-r-1)*w+x];
            if (y < 0) continue;
            if (steady_) {
                const float norm = 1.f / float(std::min(h,y+r+1)-std::max(0,y-r));
                for (int x = 0; x < w; ++x) dst[size_t(y)*w+x] = acc_[x] * norm;
            } else {
                const float norm = 1.f / float((2*r+1)*(2*r+1));
                const int top = std::max(0,r-y), bottom = std::max(0,y+r+1-h);
                for (int x = 0; x < w; ++x)
                    dst[size_t(y)*w+x] = (acc_[x]+top*t_[x]+bottom*t_[(h-1)*w+x])*norm;
            }
        }
    }
};

// -----------------------------------------------------------------------------
// 3-Level Pyramid Block Matching (DepthMotion): carries a reference depth map
// onto a newer video frame between ZipDepth updates (~2ms on ARM64 at 384x224).
// -----------------------------------------------------------------------------
class DepthMotion {
public:
    int range = 6;
    int still = 1;
    int own = 2;

    DepthMotion(int width, int height)
        : bw_((width + kBlock - 1) / kBlock), bh_((height + kBlock - 1) / kBlock) {
        level_[0].size(width, height);
        level_[1].size(width / 2, height / 2);
        level_[2].size(width / 4, height / 4);
        const size_t blocks = size_t(bw_) * bh_;
        cx_.assign(blocks, 0); cy_.assign(blocks, 0);
        mx_.assign(blocks, 0); my_.assign(blocks, 0);
        fx_.assign(blocks, 0); fy_.assign(blocks, 0);
        tx_.assign(blocks, 0); ty_.assign(blocks, 0);
        const size_t n = size_t(width) * height;
        px_.assign(n, 0.f); py_.assign(n, 0.f); box_.assign(n, 0.f);
    }

    static void lumaFromRgba(const uint8_t* rgba, uint8_t* out, int n) {
        for (int i = 0; i < n; ++i) {
            const int r = rgba[i * 4], g = rgba[i * 4 + 1], b = rgba[i * 4 + 2];
            out[i] = uint8_t((77 * r + 150 * g + 29 * b + 128) >> 8);
        }
    }

    void setReference(const uint8_t* gray) {
        pyramid(gray, 1);
        std::fill(fx_.begin(), fx_.end(), 0);
        std::fill(fy_.begin(), fy_.end(), 0);
    }

    float move(const uint8_t* gray, const float* nearRef, float* nearOut) {
        pyramid(gray, 0);
        estimate();
        return assign(nearRef, nearOut);
    }

private:
    static constexpr int kBlock = 16, kPad = 2;
    struct Level {
        int w = 0, h = 0;
        std::vector<uint8_t> cur, ref;
        void size(int width, int height) {
            w = width; h = height;
            cur.assign(size_t(w) * h, 0);
            ref.assign(size_t(w) * h, 0);
        }
    };
    Level level_[3];
    int bw_, bh_;
    std::vector<int16_t> cx_, cy_, mx_, my_, fx_, fy_, tx_, ty_;
    std::vector<float> px_, py_, box_;

    void pyramid(const uint8_t* gray, int which) {
        auto& top = which ? level_[0].ref : level_[0].cur;
        std::copy(gray, gray + top.size(), top.begin());
        for (int l = 1; l < 3; ++l) {
            const auto& a = which ? level_[l - 1].ref : level_[l - 1].cur;
            auto& b = which ? level_[l].ref : level_[l].cur;
            const int aw = level_[l - 1].w, w = level_[l].w, h = level_[l].h;
            for (int y = 0; y < h; ++y) {
                const uint8_t* r0 = a.data() + size_t(2 * y) * aw;
                const uint8_t* r1 = r0 + aw;
                uint8_t* o = b.data() + size_t(y) * w;
                for (int x = 0; x < w; ++x)
                    o[x] = uint8_t((r0[2 * x] + r0[2 * x + 1] + r1[2 * x] + r1[2 * x + 1] + 2) >> 2);
            }
        }
    }

    static uint32_t sad(const uint8_t* a, const uint8_t* b, int stride, int size, uint32_t limit) {
        uint32_t sum = 0;
        for (int y = 0; y < size && sum < limit; ++y, a += stride, b += stride)
            for (int x = 0; x < size; ++x) sum += uint32_t(std::abs(int(a[x]) - int(b[x])));
        return sum;
    }

    void probe(const Level& l, int x0, int y0, int size, int vx, int vy,
               uint32_t& best, int& bx, int& by) const {
        vx = std::clamp(vx, -x0, l.w - size - x0);
        vy = std::clamp(vy, -y0, l.h - size - y0);
        if (vx == bx && vy == by && best != UINT32_MAX) return;
        const uint32_t bonus = (vx == 0 && vy == 0) ? uint32_t(size * size * still) : 0u;
        uint32_t cost = sad(l.cur.data() + size_t(y0) * l.w + x0,
                            l.ref.data() + size_t(y0 + vy) * l.w + x0 + vx, l.w, size,
                            best > UINT32_MAX - bonus ? UINT32_MAX : best + bonus);
        cost = cost > bonus ? cost - bonus : 0;
        if (cost < best) { best = cost; bx = vx; by = vy; }
    }

    void estimate() {
        const Level& l2 = level_[2]; const Level& l1 = level_[1]; const Level& l0 = level_[0];
        for (int j = 0; j < bh_; ++j) for (int i = 0; i < bw_; ++i) {
            const int size = std::min({8, l2.w, l2.h});
            const int x0 = std::clamp(i * 4 - 2, 0, l2.w - size), y0 = std::clamp(j * 4 - 2, 0, l2.h - size);
            uint32_t best = UINT32_MAX; int bx = 0, by = 0;
            probe(l2, x0, y0, size, 0, 0, best, bx, by);
            for (int vy = -range; vy <= range; ++vy)
                for (int vx = -range; vx <= range; ++vx)
                    probe(l2, x0, y0, size, vx, vy, best, bx, by);
            cx_[size_t(j) * bw_ + i] = int16_t(bx);
            cy_[size_t(j) * bw_ + i] = int16_t(by);
        }
        for (int j = 0; j < bh_; ++j) for (int i = 0; i < bw_; ++i) {
            const int size = std::min({16, l1.w, l1.h});
            const int x0 = std::clamp(i * 8 - 4, 0, l1.w - size), y0 = std::clamp(j * 8 - 4, 0, l1.h - size);
            uint32_t best = UINT32_MAX; int bx = 0, by = 0;
            const size_t at = size_t(j) * bw_ + i;
            probe(l1, x0, y0, size, 0, 0, best, bx, by);
            probe(l1, x0, y0, size, fx_[at] / 2, fy_[at] / 2, best, bx, by);
            for (int dj = -1; dj <= 1; ++dj) for (int di = -1; di <= 1; ++di) {
                const int ni = std::clamp(i + di, 0, bw_ - 1), nj = std::clamp(j + dj, 0, bh_ - 1);
                probe(l1, x0, y0, size, cx_[size_t(nj) * bw_ + ni] * 2, cy_[size_t(nj) * bw_ + ni] * 2, best, bx, by);
            }
            const int sx = bx, sy = by;
            for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx)
                probe(l1, x0, y0, size, sx + dx, sy + dy, best, bx, by);
            mx_[at] = int16_t(bx); my_[at] = int16_t(by);
        }
        for (int j = 0; j < bh_; ++j) for (int i = 0; i < bw_; ++i) {
            const int size = std::min({kBlock, l0.w, l0.h});
            const int x0 = std::clamp(i * kBlock, 0, l0.w - size), y0 = std::clamp(j * kBlock, 0, l0.h - size);
            const size_t at = size_t(j) * bw_ + i;
            uint32_t best = UINT32_MAX; int bx = 0, by = 0;
            probe(l0, x0, y0, size, 0, 0, best, bx, by);
            const int sx = mx_[at] * 2, sy = my_[at] * 2;
            for (int dy = -1; dy <= 1; ++dy) for (int dx = -1; dx <= 1; ++dx)
                probe(l0, x0, y0, size, sx + dx, sy + dy, best, bx, by);
            tx_[at] = int16_t(bx); ty_[at] = int16_t(by);
        }
        for (int j = 0; j < bh_; ++j) for (int i = 0; i < bw_; ++i) {
            const size_t at = size_t(j) * bw_ + i;
            int16_t xs[9], ys[9]; int n = 0;
            for (int dj = -1; dj <= 1; ++dj) for (int di = -1; di <= 1; ++di) {
                const size_t from = size_t(std::clamp(j + dj, 0, bh_ - 1)) * bw_ + std::clamp(i + di, 0, bw_ - 1);
                xs[n] = tx_[from]; ys[n++] = ty_[from];
            }
            std::nth_element(xs, xs + 4, xs + 9);
            std::nth_element(ys, ys + 4, ys + 9);
            fx_[at] = xs[4]; fy_[at] = ys[4];
        }
    }

    void smooth5x5(std::vector<float>& plane) {
        const int w = level_[0].w, h = level_[0].h;
        for (int y = 0; y < h; ++y) {
            const float* r = plane.data() + size_t(y) * w;
            float* o = box_.data() + size_t(y) * w;
            for (int x = 0; x < w; ++x) {
                float sum = 0.f;
                for (int d = -2; d <= 2; ++d) sum += r[std::clamp(x + d, 0, w - 1)];
                o[x] = sum;
            }
        }
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            float sum = 0.f;
            for (int d = -2; d <= 2; ++d) sum += box_[size_t(std::clamp(y + d, 0, h - 1)) * w + x];
            plane[size_t(y) * w + x] = sum * (1.f / 25.f);
        }
    }

    float assign(const float* nearRef, float* nearOut) {
        const Level& l = level_[0];
        const int w = l.w, h = l.h;
        uint64_t left = 0;
        int errors[4][(kBlock + 2 * kPad) * (kBlock + 2 * kPad)];
        int rows[(kBlock + 2 * kPad) * kBlock];
        int sums[4][kBlock * kBlock];

        for (int cj = -1; cj < bh_; ++cj) for (int ci = -1; ci < bw_; ++ci) {
            const int rx0 = std::max(ci * kBlock + kBlock / 2, 0);
            const int rx1 = std::min(ci * kBlock + kBlock / 2 + kBlock, w);
            const int ry0 = std::max(cj * kBlock + kBlock / 2, 0);
            const int ry1 = std::min(cj * kBlock + kBlock / 2 + kBlock, h);
            if (rx0 >= rx1 || ry0 >= ry1) continue;
            const int rw = rx1 - rx0, rh = ry1 - ry0;
            int vx[4], vy[4], count = 0, slot[4];
            for (int k = 0; k < 4; ++k) {
                const size_t at = size_t(std::clamp(cj + (k >> 1), 0, bh_ - 1)) * bw_
                                + std::clamp(ci + (k & 1), 0, bw_ - 1);
                int found = -1;
                for (int c = 0; c < count; ++c)
                    if (vx[c] == fx_[at] && vy[c] == fy_[at]) found = c;
                if (found < 0) { found = count; vx[count] = fx_[at]; vy[count++] = fy_[at]; }
                slot[k] = found;
            }
            if (count == 1) {
                for (int y = ry0; y < ry1; ++y) {
                    const int sy = std::clamp(y + vy[0], 0, h - 1);
                    for (int x = rx0; x < rx1; ++x) {
                        const int sx = std::clamp(x + vx[0], 0, w - 1);
                        px_[size_t(y) * w + x] = float(vx[0]);
                        py_[size_t(y) * w + x] = float(vy[0]);
                        left += uint64_t(std::abs(int(l.cur[size_t(y) * w + x]) - int(l.ref[size_t(sy) * w + sx])));
                    }
                }
                continue;
            }
            const int pw = rw + 2 * kPad, ph = rh + 2 * kPad, span = 2 * kPad + 1;
            for (int c = 0; c < count; ++c) {
                for (int y = 0; y < ph; ++y) {
                    const int py = std::clamp(ry0 + y - kPad, 0, h - 1);
                    const int sy = std::clamp(py + vy[c], 0, h - 1);
                    for (int x = 0; x < pw; ++x) {
                        const int px = std::clamp(rx0 + x - kPad, 0, w - 1);
                        const int sx = std::clamp(px + vx[c], 0, w - 1);
                        errors[c][y * pw + x] = std::abs(int(l.cur[size_t(py) * w + px]) - int(l.ref[size_t(sy) * w + sx]));
                    }
                }
                for (int y = 0; y < ph; ++y) for (int x = 0; x < rw; ++x) {
                    int sum = 0;
                    for (int dx = 0; dx < span; ++dx) sum += errors[c][y * pw + x + dx];
                    rows[y * rw + x] = sum;
                }
                for (int y = 0; y < rh; ++y) for (int x = 0; x < rw; ++x) {
                    int sum = 0;
                    for (int dy = 0; dy < span; ++dy) sum += rows[(y + dy) * rw + x];
                    sums[c][y * rw + x] = sum;
                }
            }
            for (int y = ry0; y < ry1; ++y) for (int x = rx0; x < rx1; ++x) {
                const int mine = slot[(cj + 1 < bh_ && y >= (cj + 1) * kBlock ? 2 : 0)
                                    + (ci + 1 < bw_ && x >= (ci + 1) * kBlock ? 1 : 0)];
                int pick = mine;
                const int at = (y - ry0) * rw + (x - rx0);
                int best = sums[mine][at] - span * span * own;
                for (int c = 0; c < count; ++c) {
                    if (c != mine && sums[c][at] < best) { best = sums[c][at]; pick = c; }
                }
                const int sx = std::clamp(x + vx[pick], 0, w - 1);
                const int sy = std::clamp(y + vy[pick], 0, h - 1);
                px_[size_t(y) * w + x] = float(vx[pick]);
                py_[size_t(y) * w + x] = float(vy[pick]);
                left += uint64_t(std::abs(int(l.cur[size_t(y) * w + x]) - int(l.ref[size_t(sy) * w + sx])));
            }
        }
        smooth5x5(px_);
        smooth5x5(py_);
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            const float fx = std::clamp(float(x) + px_[size_t(y) * w + x], 0.f, float(w - 1));
            const float fy = std::clamp(float(y) + py_[size_t(y) * w + x], 0.f, float(h - 1));
            const int x0 = std::min(int(fx), w - 2), y0 = std::min(int(fy), h - 2);
            const float ax = fx - float(x0), ay = fy - float(y0);
            const float* r = nearRef + size_t(y0) * w + x0;
            nearOut[size_t(y) * w + x] = (r[0] * (1.f - ax) + r[1] * ax) * (1.f - ay)
                                       + (r[w] * (1.f - ax) + r[w + 1] * ax) * ay;
        }
        return float(left) / float(size_t(w) * h);
    }
};

// -----------------------------------------------------------------------------
// Shot-Aware Temporal Depth Stabilizer (VVPS + Scene Anchor + Still Hold +
// Dual-Signal Scene Cut + Global Phase-Correlation Motion Comp + 1px Dilation)
// -----------------------------------------------------------------------------
class DepthStabilizer {
public:
    static constexpr float kSceneHold = 0.01f;
    static constexpr float kAnchorCorrelation = 0.5f, kAnchorScaleRange = 2.5f, kAnchorRecentre = 0.01f;
    static constexpr float kCarryFull = 3.0f;
    static constexpr float kFlatBand = 0.02f;
    static constexpr float kNormAlpha = 0.10f, kNormReset = 1.0f;
    static constexpr float kDepthAlpha = 0.20f, kEvidenceLock = 0.5f;
    static constexpr float kAffineMaxScale = 0.20f, kAffineMaxBias = 0.12f;
    static constexpr float kMcMinResponse = 0.05f, kMcMaxShift = 96.0f;
    static constexpr float kEvidLo = 6.0f, kEvidHi = 36.0f;
    static constexpr float kCutThreshold = 0.4f, kCutRefEma = 0.95f;
    static constexpr float kCutResidual = 8.5f, kCutResidualDistance = 0.08f;
    static constexpr int kCutResidualHold = 12;
    static constexpr float kCutResidualRise = 1.8f, kCutResidualLevelRate = 0.2f;
    static constexpr float kCutResidualRiseWithJump = 1.25f, kCutResidualJump = 0.10f;
    static constexpr float kCutJump = 0.12f;
    static constexpr float kCutMinResidual = 3.0f;

    explicit DepthStabilizer(int width, int height) : w_(width), h_(height) {
        // Quarter-resolution phase correlation (128x64 FFT instead of 256x128) is ~5x faster
        // on mobile ARM64 while sub-pixel centroiding still yields <0.4px full-res accuracy.
        sw_ = std::max(8, w_ / 4);
        sh_ = std::max(8, h_ / 4);
        const size_t n = size_t(w_) * h_;
        near_.resize(n); baseCur_.resize(n); basePrev_.resize(n); baseWarp_.resize(n);
        tmp_.resize(n); alpha_.resize(n); gray_.resize(n); next_.resize(n); blurCols_.resize(w_);
    }

    void reset() {
        haveBand_ = initialized_ = haveSmall_ = haveRef_ = flat_ = haveScale_ = false;
        residualLevel_ = previousDistance_ = 0.f;
        lastNear_.clear(); held_.clear();
        sinceCut_ = 1 << 20;
    }

    void setContent(int x, int y, int width, int height) {
        const bool valid = width > 0 && height > 0 && x >= 0 && y >= 0 && x + width <= w_ && y + height <= h_;
        cx_ = valid ? x : 0; cy_ = valid ? y : 0; cw_ = valid ? width : w_; ch_ = valid ? height : h_;
    }

    bool lastCut() const { return lastCut_; }
    uint64_t flatFrames() const { return flatFrames_; }

    // inv: raw model output (larger = nearer), w*h. rgb: float CHW in [0, 1] (or nullptr for depth-only fallback).
    bool process(const float* inv, const float* rgb, int frameStep, std::vector<float>& outNear) {
        const size_t n = size_t(w_) * h_;
        const int x0 = cw_ > 0 ? cx_ : 0, y0 = cw_ > 0 ? cy_ : 0;
        const int x1 = cw_ > 0 ? cx_ + cw_ : w_, y1 = cw_ > 0 ? cy_ + ch_ : h_;
        for (int y = y0; y < y1; ++y) {
            for (int x = x0; x < x1; ++x) {
                if (!std::isfinite(inv[size_t(y) * w_ + x])) return false;
            }
        }
        outNear.resize(n);
        frameStep = std::max(1, frameStep);
        lastCut_ = false;

        if (rgb != nullptr) {
            const bool candidate = sceneCut(rgb, frameStep);
            const bool compared = haveRef_ && histDistance_ > 0.f;
            motion(rgb);
            sinceCut_ = std::min(sinceCut_ + frameStep, 1 << 20);
            const float jump = histDistance_ - previousDistance_;
            lastCut_ = candidate && (jump >= kCutJump || mcResidual_ > kCutResidual);
            const bool rise = residualLevel_ <= 0.f || mcResidual_ > kCutResidualRise * residualLevel_ ||
                              (mcResidual_ > kCutResidualRiseWithJump * residualLevel_ && jump >= kCutResidualJump);
            if (!lastCut_ && sinceCut_ > kCutResidualHold && mcResidual_ > kCutResidual && rise &&
                histDistance_ > kCutResidualDistance) {
                lastCut_ = true;
            }
            if (lastCut_ && haveSmall_ && mcResidual_ < kCutMinResidual) lastCut_ = false;
            if (lastCut_) { refHist_ = hist_; }
            else if (compared) { followRef(frameStep); }
            previousDistance_ = lastCut_ ? 0.f : histDistance_;
            if (lastCut_) residualLevel_ = 0.f;
            else if (mcResidual_ > 0.f) {
                const float r = rate(kCutResidualLevelRate, frameStep);
                residualLevel_ = residualLevel_ > 0.f ? residualLevel_ * (1.f - r) + mcResidual_ * r : mcResidual_;
            }
            if (lastCut_) {
                sinceCut_ = 0;
                haveBand_ = initialized_ = haveSmall_ = haveScale_ = false;
                lastNear_.clear();
            }
        }

        band(inv, frameStep);
        if (flat_ && lastNear_.size() == n) {
            ++flatFrames_;
            std::copy(lastNear_.begin(), lastNear_.end(), outNear.begin());
            return true;
        }
        if (!haveBand_ || flat_) {
            std::fill(outNear.begin(), outNear.end(), 0.f);
            haveBand_ = initialized_ = false;
            lastNear_.clear();
            return true;
        }
        if (!initialized_) haveScale_ = false;
        if (!anchor(inv, frameStep)) {
            const float s = (hi_ - lo_ > 1e-12f) ? 1.f / (hi_ - lo_) : 0.f;
            for (size_t p = 0; p < n; ++p)
                near_[p] = std::isfinite(inv[p]) ? std::clamp((inv[p] - lo_) * s, 0.f, 1.f) : 0.f;
        }
        stabilize(frameStep, rgb != nullptr);

        // 1px foreground dilation (3x3 separable max filter) so silhouettes stay solid
        for (int y = 0; y < h_; ++y) {
            const float* row = near_.data() + size_t(y) * w_;
            float* dst = tmp_.data() + size_t(y) * w_;
            dst[0] = std::max(row[0], row[1]);
            for (int x = 1; x < w_ - 1; ++x) dst[x] = std::max(row[x - 1], std::max(row[x], row[x + 1]));
            dst[w_ - 1] = std::max(row[w_ - 2], row[w_ - 1]);
        }
        for (int y = 0; y < h_; ++y) {
            const float* top = tmp_.data() + size_t(std::max(y - 1, 0)) * w_;
            const float* row = tmp_.data() + size_t(y) * w_;
            const float* bot = tmp_.data() + size_t(std::min(y + 1, h_ - 1)) * w_;
            for (int x = 0; x < w_; ++x) outNear[size_t(y) * w_ + x] = std::max(top[x], std::max(row[x], bot[x]));
        }
        lastNear_ = outNear;
        return true;
    }

private:
    struct cf {
        float r = 0.f, i = 0.f;
        cf() = default;
        cf(float rr, float ii = 0.f) : r(rr), i(ii) {}
        cf operator+(cf b) const { return {r + b.r, i + b.i}; }
        cf operator-(cf b) const { return {r - b.r, i - b.i}; }
        cf operator*(cf b) const { return {r * b.r - i * b.i, r * b.i + i * b.r}; }
        cf operator/(float b) const { return {r / b, i / b}; }
    };

    struct FftPlan {
        int n = 0;
        std::vector<int> rev;
        std::vector<cf> roots;
        void prepare(int size) {
            if (n == size) return;
            n = size; rev.resize(n); roots.resize(n);
            rev[0] = 0;
            for (int i = 1, j = 0; i < n; ++i) {
                int bit = n >> 1;
                for (; j & bit; bit >>= 1) j ^= bit;
                j ^= bit; rev[i] = j;
            }
            for (int len = 2; len <= n; len <<= 1) {
                const float ang = -2.f * PI / float(len);
                const cf step(std::cos(ang), std::sin(ang));
                cf root(1.f);
                for (int k = 0; k < len / 2; ++k) { roots[len / 2 + k] = root; root = root * step; }
            }
        }
        void run(cf* data, bool inv) const {
            for (int i = 1; i < n; ++i) if (i < rev[i]) std::swap(data[i], data[rev[i]]);
            for (int len = 2; len <= n; len <<= 1) {
                for (int i = 0; i < n; i += len) for (int k = 0; k < len / 2; ++k) {
                    cf root = roots[len / 2 + k];
                    if (inv) root.i = -root.i;
                    cf& a = data[i + k]; cf& b = data[i + k + len / 2];
                    const cf t = b * root;
                    b = a - t; a = a + t;
                }
            }
        }
    };

    struct PhaseWs {
        int w = 0, h = 0, pw = 0, ph = 0;
        FftPlan rows, cols;
        std::vector<float> win, prevIn;
        std::vector<cf> a, b, trans;
        static int pow2(int v) { int p = 1; while (p < v) p <<= 1; return p; }
        void prepare(int width, int height) {
            if (w == width && h == height) return;
            w = width; h = height; pw = pow2(w); ph = pow2(h);
            prevIn.clear();
            rows.prepare(pw); cols.prepare(ph);
            a.resize(size_t(pw) * ph); b.resize(a.size()); trans.resize(a.size());
            win.resize(size_t(w) * h);
            for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x)
                win[size_t(y) * w + x] = (0.5f * (1.f - std::cos(2.f * PI * x / float(w - 1)))) *
                                         (0.5f * (1.f - std::cos(2.f * PI * y / float(h - 1))));
        }
        void fft2(std::vector<cf>& d, bool inv) {
            for (int y = 0; y < ph; ++y) rows.run(d.data() + size_t(y) * pw, inv);
            for (int by = 0; by < ph; by += 16) for (int bx = 0; bx < pw; bx += 16)
                for (int y = by; y < std::min(by + 16, ph); ++y) for (int x = bx; x < std::min(bx + 16, pw); ++x)
                    trans[size_t(x) * ph + y] = d[size_t(y) * pw + x];
            for (int x = 0; x < pw; ++x) cols.run(trans.data() + size_t(x) * ph, inv);
            for (int by = 0; by < ph; by += 16) for (int bx = 0; bx < pw; bx += 16)
                for (int y = by; y < std::min(by + 16, ph); ++y) for (int x = bx; x < std::min(bx + 16, pw); ++x)
                    d[size_t(y) * pw + x] = trans[size_t(x) * ph + y];
        }
    };

    static float rate(float a, int k) {
        const float b = 1.f - a, b2 = b * b, b4 = b2 * b2;
        switch (k) {
            case 1: return a;
            case 2: return 1.f - b2;
            case 3: return 1.f - b2 * b;
            case 4: return 1.f - b4;
            default: return 1.f - std::pow(b, float(std::max(1, k)));
        }
    }

    void boxBlur(const std::vector<float>& src, std::vector<float>& tmp, std::vector<float>& dst,
                 int w, int h, int k) {
        const int r = k / 2;
        const float invK = 1.f / float(k);
        for (int y = 0; y < h; ++y) {
            float acc = 0.f;
            const float* srow = src.data() + size_t(y) * w;
            float* trow = tmp.data() + size_t(y) * w;
            for (int d = -r; d <= r; ++d) acc += srow[std::clamp(d, 0, w - 1)];
            for (int x = 0; x < w; ++x) {
                trow[x] = acc * invK;
                acc += srow[std::min(x + r + 1, w - 1)] - srow[std::max(x - r, 0)];
            }
        }
        blurCols_.assign(w, 0.f);
        for (int d = -r; d <= r; ++d) {
            const float* trow = tmp.data() + size_t(std::clamp(d, 0, h - 1)) * w;
            for (int x = 0; x < w; ++x) blurCols_[x] += trow[x];
        }
        for (int y = 0; y < h; ++y) {
            const float* add = tmp.data() + size_t(std::min(y + r + 1, h - 1)) * w;
            const float* sub = tmp.data() + size_t(std::max(y - r, 0)) * w;
            float* drow = dst.data() + size_t(y) * w;
            for (int x = 0; x < w; ++x) {
                drow[x] = blurCols_[x] * invK;
                blurCols_[x] += add[x] - sub[x];
            }
        }
    }

    static void translate(const std::vector<float>& src, std::vector<float>& dst, int w, int h, float dx, float dy) {
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            const float sx = std::clamp(x - dx, 0.f, float(w - 1));
            const float sy = std::clamp(y - dy, 0.f, float(h - 1));
            const int x0 = int(sx), y0 = int(sy);
            const int x1 = std::min(x0 + 1, w - 1), y1 = std::min(y0 + 1, h - 1);
            const float fx = sx - x0, fy = sy - y0;
            const float top = src[size_t(y0) * w + x0] * (1.f - fx) + src[size_t(y0) * w + x1] * fx;
            const float bot = src[size_t(y1) * w + x0] * (1.f - fx) + src[size_t(y1) * w + x1] * fx;
            dst[size_t(y) * w + x] = top * (1.f - fy) + bot * fy;
        }
    }

    static void upsample(const std::vector<float>& src, int sw, int sh, std::vector<float>& dst, int w, int h) {
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            const float fx = w > 1 ? x * float(sw - 1) / float(w - 1) : 0.f;
            const float fy = h > 1 ? y * float(sh - 1) / float(h - 1) : 0.f;
            const int x0 = int(fx), y0 = int(fy);
            const int x1 = std::min(x0 + 1, sw - 1), y1 = std::min(y0 + 1, sh - 1);
            const float ax = fx - x0, ay = fy - y0;
            const float top = src[size_t(y0) * sw + x0] * (1.f - ax) + src[size_t(y0) * sw + x1] * ax;
            const float bot = src[size_t(y1) * sw + x0] * (1.f - ax) + src[size_t(y1) * sw + x1] * ax;
            dst[size_t(y) * w + x] = top * (1.f - ay) + bot * ay;
        }
    }

    static void areaDown(const std::vector<float>& src, int w, int h, std::vector<float>& dst, int dw, int dh) {
        dst.assign(size_t(dw) * dh, 0.f);
        for (int y = 0; y < dh; ++y) for (int x = 0; x < dw; ++x) {
            const int x0 = x * w / dw, x1 = std::max(x0 + 1, (x + 1) * w / dw);
            const int y0 = y * h / dh, y1 = std::max(y0 + 1, (y + 1) * h / dh);
            float acc = 0.f;
            for (int yy = y0; yy < y1; ++yy) for (int xx = x0; xx < x1; ++xx) acc += src[size_t(yy) * w + xx];
            dst[size_t(y) * dw + x] = acc / float((x1 - x0) * (y1 - y0));
        }
    }

    void phaseCorrelate(const std::vector<float>& a, const std::vector<float>& b,
                        float& dx, float& dy, float& response) {
        ws_.prepare(sw_, sh_);
        const int pw = ws_.pw, ph = ws_.ph;
        auto& fa = ws_.a; auto& fb = ws_.b;
        const bool cached = ws_.prevIn == a;
        if (cached) fa = fb; else std::fill(fa.begin(), fa.end(), cf());
        std::fill(fb.begin(), fb.end(), cf());
        for (int y = 0; y < sh_; ++y) for (int x = 0; x < sw_; ++x) {
            const float win = ws_.win[size_t(y) * sw_ + x];
            if (!cached) fa[size_t(y) * pw + x] = a[size_t(y) * sw_ + x] * win;
            fb[size_t(y) * pw + x] = b[size_t(y) * sw_ + x] * win;
        }
        if (!cached) ws_.fft2(fa, false);
        ws_.fft2(fb, false);
        ws_.prevIn = b;
        for (size_t i = 0; i < fa.size(); ++i) {
            const cf c = fb[i] * cf(fa[i].r, -fa[i].i);
            const float mag = std::sqrt(c.r * c.r + c.i * c.i);
            fa[i] = mag > 1e-12f ? c / mag : cf(0.f, 0.f);
        }
        ws_.fft2(fa, true);
        const float scale = 1.f / (float(pw) * ph);
        int px = 0, py = 0; float best = -1e30f;
        for (int y = 0; y < ph; ++y) for (int x = 0; x < pw; ++x) {
            const float v = fa[size_t(y) * pw + x].r * scale;
            if (v > best) { best = v; px = x; py = y; }
        }
        float sum = 0.f, sx = 0.f, sy = 0.f;
        for (int oy = -2; oy <= 2; ++oy) for (int ox = -2; ox <= 2; ++ox) {
            const int x = (px + ox + pw) % pw, y = (py + oy + ph) % ph;
            const float v = fa[size_t(y) * pw + x].r * scale;
            sum += v; sx += v * float(px + ox); sy += v * float(py + oy);
        }
        float cx = sum != 0.f ? sx / sum : float(px);
        float cy = sum != 0.f ? sy / sum : float(py);
        if (cx > pw * 0.5f) cx -= pw;
        if (cy > ph * 0.5f) cy -= ph;
        dx = cx; dy = cy; response = sum;
    }

    bool sceneCut(const float* rgb, int /*frameStep*/) {
        const size_t n = size_t(w_) * h_;
        const int x0 = cw_ > 0 ? cx_ : 0, y0 = cw_ > 0 ? cy_ : 0;
        const int x1 = cw_ > 0 ? cx_ + cw_ : w_, y1 = cw_ > 0 ? cy_ + ch_ : h_;
        const int step = (x1 - x0) * (y1 - y0) > 8192 ? 2 : 1;
        float pixels = 0.f;
        hist_.assign(30 * 32, 0.f);
        for (int y = y0; y < y1; y += step) for (int x = x0; x < x1; x += step) {
            const size_t p = size_t(y) * w_ + x;
            const float r = rgb[p] * 255.f, g = rgb[n + p] * 255.f, b = rgb[2 * n + p] * 255.f;
            const float v = std::max({r, g, b}), mn = std::min({r, g, b}), c = v - mn;
            const float s = v > 0.f ? c / v * 255.f : 0.f;
            float hue = 0.f;
            if (c > 0.f) {
                if (v == r) hue = 60.f * (g - b) / c;
                else if (v == g) hue = 120.f + 60.f * (b - r) / c;
                else hue = 240.f + 60.f * (r - g) / c;
                if (hue < 0.f) hue += 360.f;
            }
            const int hb = std::min(29, int(hue * (1.f / 12.f)));
            const int sb = std::min(31, int(s * 0.125f));
            hist_[hb * 32 + sb] += 1.f;
            pixels += 1.f;
        }
        const float invPixels = pixels > 0.f ? 1.f / pixels : 0.f;
        for (auto& v : hist_) v *= invPixels;
        histDistance_ = 0.f;
        if (!haveRef_) { refHist_ = hist_; haveRef_ = true; return false; }
        float bc = 0.f;
        for (size_t i = 0; i < hist_.size(); ++i) bc += std::sqrt(refHist_[i] * hist_[i]);
        histDistance_ = std::sqrt(std::max(0.f, 1.f - bc));
        return histDistance_ > kCutThreshold;
    }

    void followRef(int frameStep) {
        const float keep = std::pow(kCutRefEma, float(std::max(1, frameStep)));
        for (size_t i = 0; i < hist_.size(); ++i) refHist_[i] = refHist_[i] * keep + hist_[i] * (1.f - keep);
    }

    void motion(const float* rgb) {
        const size_t n = size_t(w_) * h_;
        for (size_t p = 0; p < n; ++p) {
            const float v = (0.299f * rgb[p] + 0.587f * rgb[n + p] + 0.114f * rgb[2 * n + p]) * 255.f;
            gray_[p] = std::floor(std::clamp(v, 0.f, 255.f) + 0.5f);
        }
        areaDown(gray_, w_, h_, smallCur_, sw_, sh_);
        mcValid_ = false; mcResidual_ = 0.f;
        if (!haveSmall_) return;
        float dxs = 0.f, dys = 0.f, resp = 0.f;
        phaseCorrelate(smallPrev_, smallCur_, dxs, dys, resp);
        mcValid_ = std::isfinite(resp) && std::isfinite(dxs) && std::isfinite(dys) && resp >= kMcMinResponse;
        aligned_ = smallPrev_;
        if (mcValid_ && (std::fabs(dxs) >= 0.5f || std::fabs(dys) >= 0.5f))
            translate(smallPrev_, aligned_, sw_, sh_, dxs, dys);
        residSmall_.resize(smallCur_.size());
        for (size_t i = 0; i < smallCur_.size(); ++i) residSmall_[i] = std::fabs(smallCur_[i] - aligned_[i]);
        const int x0 = cw_ > 0 ? cx_ * sw_ / w_ : 0, y0 = cw_ > 0 ? cy_ * sh_ / h_ : 0;
        const int x1 = cw_ > 0 ? std::max(x0 + 1, (cx_ + cw_) * sw_ / w_) : sw_;
        const int y1 = cw_ > 0 ? std::max(y0 + 1, (cy_ + ch_) * sh_ / h_) : sh_;
        double total = 0.0;
        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) total += residSmall_[size_t(y) * sw_ + x];
        mcResidual_ = float(total / double((x1 - x0) * (y1 - y0)));
        mcDx_ = dxs; mcDy_ = dys;
    }

    void band(const float* inv, int frameStep) {
        const int x0 = cw_ > 0 ? cx_ : 0, y0 = cw_ > 0 ? cy_ : 0;
        const int x1 = cw_ > 0 ? cx_ + cw_ : w_, y1 = cw_ > 0 ? cy_ + ch_ : h_;
        const int step = (x1 - x0) * (y1 - y0) > 8192 ? 2 : 1;
        samples_.clear();
        for (int y = y0; y < y1; y += step) for (int x = x0; x < x1; x += step) {
            const float v = inv[size_t(y) * w_ + x];
            if (std::isfinite(v)) samples_.push_back(v);
        }
        flat_ = false;
        if (samples_.size() < 16) { flat_ = haveBand_; if (!flat_) haveBand_ = false; return; }
        auto at = [&](float q) {
            auto nth = samples_.begin() + long(q * float(samples_.size() - 1));
            std::nth_element(samples_.begin(), nth, samples_.end());
            return *nth;
        };
        const float plo = at(0.05f), phi = at(0.95f);
        if (!haveBand_) { if (phi > plo) { lo_ = plo; hi_ = phi; haveBand_ = true; } return; }
        const float span = std::max(hi_ - lo_, 1e-6f);
        if (!(phi - plo > kFlatBand * span)) { flat_ = true; return; }
        const float jump = std::max(std::fabs(plo - lo_), std::fabs(phi - hi_)) / span;
        if (jump >= kNormReset) { lo_ = plo; hi_ = phi; return; }
        const float a = rate(std::min(1.f, kNormAlpha * speed_), frameStep);
        lo_ = (1.f - a) * lo_ + a * plo;
        hi_ = (1.f - a) * hi_ + a * phi;
    }

    bool anchor(const float* inv, int frameStep) {
        const size_t n = size_t(w_) * h_;
        anchored_ = false;
        if (!initialized_ || held_.size() != n || !haveSmall_ || residSmall_.size() != smallCur_.size()) return false;
        const float span = hi_ - lo_;
        if (!(span > 1e-12f)) return false;
        const float s0 = 1.f / span, b0 = -lo_ * s0;
        const float dx = mcValid_ ? std::clamp(mcDx_ * float(w_) / float(sw_), -kMcMaxShift, kMcMaxShift) : 0.f;
        const float dy = mcValid_ ? std::clamp(mcDy_ * float(h_) / float(sh_), -kMcMaxShift, kMcMaxShift) : 0.f;
        const bool shifted = std::fabs(dx) >= 0.5f || std::fabs(dy) >= 0.5f;
        const bool ref = !shifted && refSmall_.size() == smallCur_.size();
        const int x0 = cw_ > 0 ? cx_ : 0, y0 = cw_ > 0 ? cy_ : 0;
        const int x1 = cw_ > 0 ? cx_ + cw_ : w_, y1 = cw_ > 0 ? cy_ + ch_ : h_;
        double sw = 0, si = 0, sr = 0, sii = 0, srr = 0, sir = 0, seen = 0;
        for (int ys = 0; ys < sh_; ++ys) {
            const int y = std::min(h_ - 1, (2 * ys + 1) * h_ / (2 * sh_));
            if (y < y0 || y >= y1) continue;
            for (int xs = 0; xs < sw_; ++xs) {
                const int x = std::min(w_ - 1, (2 * xs + 1) * w_ / (2 * sw_));
                if (x < x0 || x >= x1) continue;
                seen += 1.0;
                const size_t i = size_t(ys) * sw_ + xs;
                float resid = residSmall_[i];
                if (ref) resid = std::max(resid, std::fabs(smallCur_[i] - refSmall_[i]));
                const float still = 1.f - std::clamp(resid / kEvidLo, 0.f, 1.f);
                if (still <= 0.f) continue;
                const int px = int(std::lround(x - dx)), py = int(std::lround(y - dy));
                if (px < 0 || px >= w_ || py < 0 || py >= h_) continue;
                const float r = held_[size_t(py) * w_ + px], v = inv[size_t(y) * w_ + x];
                if (!(r > 0.02f && r < 0.98f) || !std::isfinite(v)) continue;
                sw += still; si += still * v; sr += still * r;
                sii += still * double(v) * v; srr += still * double(r) * r; sir += still * double(v) * r;
            }
        }
        bool fitted = false;
        float s = scaleS_, b = scaleB_;
        if (seen > 0.0 && sw >= 0.05 * seen) {
            const double mi = si / sw, mr = sr / sw;
            const double vi = sii / sw - mi * mi, vr = srr / sw - mr * mr, cov = sir / sw - mi * mr;
            if (vi > 1e-12 && vr > 1e-5 && cov > 0.0 && cov >= kAnchorCorrelation * std::sqrt(vi * vr)) {
                const float fit = float(std::sqrt(vr / vi));
                if (fit > s0 / kAnchorScaleRange && fit < s0 * kAnchorScaleRange) {
                    s = fit; b = float(mr - fit * mi); fitted = true;
                }
            }
        }
        if (!fitted && !haveScale_) return false;
        const float rc = rate(kAnchorRecentre, frameStep);
        s += (s0 - s) * rc; b += (b0 - b) * rc;
        scaleS_ = s; scaleB_ = b; haveScale_ = true; anchored_ = true;
        for (size_t p = 0; p < n; ++p)
            near_[p] = std::isfinite(inv[p]) ? std::clamp(inv[p] * s + b, 0.f, 1.f) : 0.f;
        return true;
    }

    void carryWhereMoved() {
        const size_t cells = smallCur_.size();
        if (smallPrev_.size() != cells || residSmall_.size() != cells) return;
        movedSmall_.resize(cells); movedBox_.resize(cells); moved_.resize(size_t(w_) * h_);
        for (size_t i = 0; i < cells; ++i)
            movedSmall_[i] = std::clamp((std::fabs(smallCur_[i] - smallPrev_[i]) - residSmall_[i]) / kCarryFull, 0.f, 1.f);
        for (int y = 0; y < sh_; ++y) for (int x = 0; x < sw_; ++x) {
            float sum = 0.f; int cnt = 0;
            for (int v = std::max(0, y - 1); v <= std::min(sh_ - 1, y + 1); ++v)
                for (int u = std::max(0, x - 1); u <= std::min(sw_ - 1, x + 1); ++u) {
                    sum += movedSmall_[size_t(v) * sw_ + u]; ++cnt;
                }
            movedBox_[size_t(y) * sw_ + x] = sum / float(cnt);
        }
        upsample(movedBox_, sw_, sh_, moved_, w_, h_);
        for (size_t p = 0; p < moved_.size(); ++p)
            baseWarp_[p] = basePrev_[p] + (baseWarp_[p] - basePrev_[p]) * moved_[p];
    }

    void stabilize(int frameStep, bool hasRgb) {
        const size_t n = size_t(w_) * h_;
        int k = int(std::lround(std::min(w_, h_) / 16.0));
        if (k < 3) k = 3;
        if (k % 2 == 0) ++k;
        boxBlur(near_, tmp_, baseCur_, w_, h_, k);
        if (!initialized_) {
            basePrev_ = baseCur_;
            if (hasRgb) { refSmall_ = smallCur_; smallPrev_.swap(smallCur_); haveSmall_ = true; }
            initialized_ = true;
            held_ = near_;
            return;
        }
        const std::vector<float>* prev = &basePrev_;
        bool alphaMap = false;
        if (hasRgb && haveSmall_ && mcValid_) {
            resid_ = residSmall_;
            refMoved_ = refSmall_;
            if (refSmall_.size() == resid_.size()) {
                if (std::fabs(mcDx_) >= 0.5f || std::fabs(mcDy_) >= 0.5f)
                    translate(refSmall_, refMoved_, sw_, sh_, mcDx_, mcDy_);
                for (size_t i = 0; i < resid_.size(); ++i)
                    resid_[i] = std::max(resid_[i], std::fabs(smallCur_[i] - refMoved_[i]));
            }
            const int tw = std::max(1, sw_ / 8), th = std::max(1, sh_ / 8);
            back_.resize(smallCur_.size());
            areaDown(resid_, sw_, sh_, coarse_, tw, th);
            for (int y = 0; y < sh_; ++y) for (int x = 0; x < sw_; ++x) {
                const float fx = std::clamp((x + 0.5f) * tw / float(sw_) - 0.5f, 0.f, float(tw - 1));
                const float fy = std::clamp((y + 0.5f) * th / float(sh_) - 0.5f, 0.f, float(th - 1));
                const int x0 = int(fx), y0 = int(fy);
                const int x1 = std::min(x0 + 1, tw - 1), y1 = std::min(y0 + 1, th - 1);
                const float ax = fx - x0, ay = fy - y0;
                back_[size_t(y) * sw_ + x] =
                    (coarse_[size_t(y0) * tw + x0] * (1.f - ax) + coarse_[size_t(y0) * tw + x1] * ax) * (1.f - ay) +
                    (coarse_[size_t(y1) * tw + x0] * (1.f - ax) + coarse_[size_t(y1) * tw + x1] * ax) * ay;
            }
            alphaSmall_.resize(smallCur_.size());
            for (size_t i = 0; i < smallCur_.size(); ++i) {
                const float t = std::clamp((back_[i] - kEvidLo) / (kEvidHi - kEvidLo), 0.f, 1.f);
                alphaSmall_[i] = kSceneHold + (1.f - kSceneHold) * t;
            }
            if (refSmall_.size() == smallCur_.size()) {
                for (size_t i = 0; i < smallCur_.size(); ++i)
                    refSmall_[i] = refMoved_[i] + (smallCur_[i] - refMoved_[i]) * rate(alphaSmall_[i], frameStep);
            }
            upsample(alphaSmall_, sw_, sh_, alpha_, w_, h_);
            alphaMap = true;
            const float dx = std::clamp(mcDx_ * float(w_) / float(sw_), -kMcMaxShift, kMcMaxShift);
            const float dy = std::clamp(mcDy_ * float(h_) / float(sh_), -kMcMaxShift, kMcMaxShift);
            if (std::fabs(dx) >= 0.5f || std::fabs(dy) >= 0.5f) {
                translate(basePrev_, baseWarp_, w_, h_, dx, dy);
                carryWhereMoved();
                prev = &baseWarp_;
            }
        }
        double count = 0, sc = 0, sp = 0, sc2 = 0, sp2 = 0;
        for (size_t p = 0; p < n; ++p) {
            const float c = baseCur_[p], q = (*prev)[p];
            if (c > 0.02f && c < 0.98f && q > 0.02f && q < 0.98f) {
                count += 1; sc += c; sp += q; sc2 += c * c; sp2 += q * q;
            }
        }
        float scale = 1.f, bias = 0.f;
        if (!anchored_ && count >= std::max(128.0, n * 0.05)) {
            const double mc = sc / count, mp = sp / count;
            const double vc = std::max(sc2 / count - mc * mc, 0.0), vp = std::max(sp2 / count - mp * mp, 0.0);
            if (vc > 1e-6 && vp > 1e-6) {
                scale = std::clamp(float(std::sqrt(vp / vc)), 1.f - kAffineMaxScale, 1.f + kAffineMaxScale);
                bias = std::clamp(float(mp - scale * mc), -kAffineMaxBias, kAffineMaxBias);
            }
        }
        if (hasRgb && !alphaMap) refSmall_ = smallCur_;
        const float fixed = rate(std::min(1.f, kDepthAlpha * speed_), frameStep);
        for (size_t p = 0; p < n; ++p) {
            const float a = alphaMap ? rate(alpha_[p], frameStep) : fixed;
            const float aligned = std::clamp(baseCur_[p] * scale + bias, 0.f, 1.f);
            const float stable = std::clamp((*prev)[p] * (1.f - a) + aligned * a, 0.f, 1.f);
            next_[p] = stable;
            near_[p] = std::clamp(stable + (near_[p] - baseCur_[p]), 0.f, 1.f);
        }
        basePrev_.swap(next_);
        if (hasRgb) { smallPrev_.swap(smallCur_); haveSmall_ = true; }
        held_ = near_;
    }

    int w_, h_, sw_, sh_;
    int cx_ = 0, cy_ = 0, cw_ = 0, ch_ = 0;
    float speed_ = 1.5f;
    bool haveBand_ = false, initialized_ = false, haveSmall_ = false, haveRef_ = false;
    bool flat_ = false, anchored_ = false, haveScale_ = false, lastCut_ = false, mcValid_ = false;
    float lo_ = 0.f, hi_ = 1.f, scaleS_ = 1.f, scaleB_ = 0.f;
    float histDistance_ = 0.f, previousDistance_ = 0.f, mcDx_ = 0.f, mcDy_ = 0.f;
    float mcResidual_ = 0.f, residualLevel_ = 0.f;
    int sinceCut_ = 1 << 20;
    uint64_t flatFrames_ = 0;
    std::vector<float> samples_, near_, baseCur_, basePrev_, baseWarp_, tmp_, alpha_;
    std::vector<float> gray_, aligned_, resid_, refMoved_, coarse_, back_, alphaSmall_, next_, blurCols_;
    std::vector<float> smallCur_, smallPrev_, residSmall_, refSmall_, lastNear_, held_;
    std::vector<float> movedSmall_, movedBox_, moved_, refHist_, hist_;
    PhaseWs ws_;
};

// -----------------------------------------------------------------------------
// The display shader needs the two lifted depths, the vertical contour mask
// and the original surface depth. Work in model columns, converting eye pixels
// using the cropped picture because CV10 samples the source directly.
class LayeredFill {
    struct Cell {
        float low, high, reach, flat, edge, surface;
        float lift[2], vertical[2];
    };
    std::vector<Cell> cells_;

    static float snap(float n, float low, float high) {
        const float span = high - low;
        const float t = std::clamp((span - .035f) / .035f, 0.f, 1.f);
        const float target = n - low >= .5f * span ? high : low;
        return n + (target - n) * t*t * (3.f - 2.f*t);
    }

public:
    void build(const float* depth, const uint8_t* luma, DepthRegion r,
               float halfCols, std::vector<uint8_t>& out) {
        const int w = r.size.w, x0 = r.x, x1 = x0+r.cw(), y0 = r.y, y1 = y0+r.ch();
        const float column = r.eyeW / r.cw(), row = r.eyeH / r.ch();
        const float halfPx = halfCols * column, rim = 1.f / column;
        const int window = std::min(r.cw(), std::max(1, int(std::ceil(8.f / column))));
        const int reach = std::min(r.cw(), 1 + int(std::ceil(2.f * halfCols + 3.f * rim)));
        cells_.resize(r.size.pixels());
        out.resize(size_t(r.size.pixels()) * 4);
        auto index = [&](int x, int y) {
            return std::clamp(y,y0,y1-1)*w + std::clamp(x,x0,x1-1);
        };
        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) {
            const int p = y*w+x;
            Cell& c = cells_[p];
            c.low = c.high = depth[p];
            for (int i = std::max(x0,x-window); i <= std::min(x1-1,x+window); ++i) {
                c.low = std::min(c.low, depth[y*w+i]);
                c.high = std::max(c.high, depth[y*w+i]);
            }
            c.edge = snap(depth[p],c.low,c.high);
            c.reach = c.high;
            for (int i = window+1; i <= window+reach; i += 2)
                c.reach = std::max(c.reach, std::max(depth[index(x-i,y)],depth[index(x+i,y)]));
            int contrast = 0;
            if (luma) for (int j = y-1; j <= y+1; ++j)
                contrast += std::abs(int(luma[index(x+1,j)]) - int(luma[index(x-1,j)]));
            c.flat = .022f / (.022f + contrast / (3.f*510.f));
        }

        // Interpolate the input and the window before snapping, so a contour
        // can fall between two model columns.
        auto between = [&](int a, int b, float t) {
            const Cell& u = cells_[a];
            const Cell& v = cells_[b];
            return snap(depth[a]+t*(depth[b]-depth[a]), u.low+t*(v.low-u.low),
                        u.high+t*(v.high-u.high));
        };
        auto displacement = [&](int x, int y, int dir, float width) {
            const Cell& start = cells_[y*w+x];
            const int steps = std::min(48, 1 + int(std::ceil(2.f*width + 3.f*rim)));
            float prev = start.edge, peak = prev, bottom = prev, top = prev;
            float weight = .5f*start.flat, moment = 0.f, extra = 0.f;
            int first = 0, end = 0;
            for (int i = 1; i <= steps; ++i) {
                const int sx = x+dir*i;
                if (sx < x0 || sx >= x1) break;
                const Cell& next = cells_[y*w+sx];
                float delta = next.edge - prev;
                if (delta > .03f) {
                    if (first && i == end+1) {
                        end = i;
                        top = next.edge;
                    } else if (peak < prev + .5f*delta) {
                        if (!first) {
                            first = end = i;
                            bottom = prev;
                            top = next.edge;
                        } else {
                            // A second visible step, e.g. a person behind a railing.
                            float need = halfCols*delta + rim;
                            float t = std::max(0.f, 1.f - (i-.5f-rim)/(2.f*need));
                            extra += need*t*t / halfCols;
                        }
                    }
                }
                if (!first) {
                    weight += next.flat;
                    moment += i * next.flat;
                }
                prev = next.edge;
                peak = std::max(peak,prev);
            }
            if (!first) return 0.f;
            const int a = y*w+x+dir*(first-1);
            float lo = 0.f, hi = 1.f;
            for (int i = 0; i < 3; ++i) {
                float t = .5f*(lo+hi);
                if (between(a,a+dir,t) > .5f*(bottom+top)) hi = t;
                else lo = t;
            }
            const float distance = first-1 + .5f*(lo+hi);
            const float hole = halfCols*(top-bottom), need = hole+rim;
            const float band = 2.f*need, extent = band+rim;
            if (distance >= extent) return extra;
            const float room = std::max(0.f,top-start.edge);
            if (distance <= rim) return extra + std::min(room,(distance+hole)/halfCols);
            const float fraction = (distance-first+.5f)*cells_[a].flat;
            weight += fraction;
            moment += (first-1)*fraction;
            float falloff = (extent-distance)/band;
            float used = falloff*weight + moment/band;
            float remaining = .5f*falloff*start.flat;
            for (int i = 1; i <= 48; ++i) {
                float left = extent-distance-i;
                if (left <= 0.f) break;
                remaining += std::min(1.f,left+.5f) * (left/band) * cells_[index(x-dir*i,y)].flat;
            }
            return extra + std::min(room, need*remaining / (std::max(1e-4f,used+remaining)*halfCols));
        };

        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) {
            int p = y*w+x;
            Cell& c = cells_[p];
            const float width = halfCols*(c.reach-c.edge);
            c.surface = c.edge;
            for (int d : {-1,1}) {
                int a = index(x,y+d);
                c.surface = std::max({c.surface, between(p,a,.4f), between(p,a,.8f),
                                      between(a,index(x,y+2*d),.2f)});
            }
            c.reach = std::max(c.reach,c.surface);
            for (int e = 0; e < 2; ++e) {
                float lift = width*column >= std::max(1.f,halfPx*.03f)
                    ? displacement(x,y,e ? -1 : 1,width) : 0.f;
                c.lift[e] = std::max(0.f,std::min(1.f,c.edge+lift)-c.surface);
            }
        }

        // Limit propagation across rows. A strong picture line keeps its own lift.
        for (int y = y0; y < y1; ++y) for (int x = x0; x < x1; ++x) {
            Cell& c = cells_[y*w+x];
            const float width = halfPx*(c.reach-c.surface);
            for (int e = 0; e < 2; ++e) c.vertical[e] = c.lift[e];
            if (width < 1.f || c.flat < .35f) continue;
            const int count = std::min(12,int(std::ceil(width/(3.f*row))));
            for (int i = 1; i <= count; ++i) for (int d : {-1,1}) {
                const Cell& v = cells_[index(x,y+d*i)];
                if (c.surface > v.surface+.03f) continue;
                for (int e = 0; e < 2; ++e)
                    c.vertical[e] = std::max(c.vertical[e],v.lift[e]-i*3.f*row/halfPx);
            }
            for (float& v : c.vertical) v = std::min(v,c.reach-c.surface);
        }

        auto pack = [](float v) { return uint8_t(std::clamp(v,0.f,1.f)*255.f+.5f); };
        for (int y = 0; y < r.size.h; ++y) for (int x = 0; x < w; ++x) {
            const int cx = std::clamp(x,x0,x1-1), cy = std::clamp(y,y0,y1-1);
            const Cell& c = cells_[cy*w+cx];
            const float width = halfCols*(c.reach-c.surface);
            float delta[] = {c.vertical[0], c.vertical[1]};
            if (width*column >= 1.f && c.flat >= .35f) {
                const int count = std::min(32,int(std::ceil(2.f*width)));
                const float slope = .5f/halfCols;
                int line[] = {w,w};
                for (int i = 1; i <= count; ++i) for (int e = 0; e < 2; ++e) {
                    const Cell& v = cells_[index(cx+(e ? i : -i),cy)];
                    if (v.flat < .35f) line[e] = std::min(line[e],i);
                    if (std::fabs(c.surface-v.surface) <= .06f)
                        delta[e] = std::max(delta[e],v.vertical[e]-i*slope);
                }
                for (int e = 0; e < 2; ++e) {
                    float cap = slope*std::min(line[1-e],8*line[e]);
                    delta[e] = std::max(c.lift[e],std::min(delta[e],cap));
                }
            }
            const float up = cells_[index(cx,cy-1)].surface, down = cells_[index(cx,cy+1)].surface;
            uint8_t* dst = out.data()+4*(y*w+x);
            for (int e = 0; e < 2; ++e) dst[e] = pack(std::min(c.reach,c.surface+delta[e]));
            dst[2] = pack(4.f*(std::max({up,down,c.surface})-std::min({up,down,c.surface})));
            dst[3] = pack(c.surface);
        }
    }
};

// Unified ScreenDepthMap processor:
// - Stabilizes raw ZipDepth inverse depth -> float near[depthN] (history NEVER eroded!)
// - Builds display-ready RGBA8 texture (L in .r, R in .g) for current DepthConfig
// -----------------------------------------------------------------------------
class ScreenDepthMap {
    int depthW, depthH, depthN;
    DepthStabilizer stabilizer_;
    DepthRefit refit_;
    LayeredFill layered_;
    std::vector<float> work_, steadyWork_;
    std::array<float, 256> curve_;
    float curvePlane_ = -1.f;
    int curveScale_ = 0;
public:
    explicit ScreenDepthMap(DepthSize size)
        : depthW(size.w), depthH(size.h), depthN(size.pixels()),
          stabilizer_(depthW, depthH), refit_(depthW, depthH, DepthRefit::Pass::Steady) {}
    void reset() { stabilizer_.reset(); }
    bool cut() const { return stabilizer_.lastCut(); }

    bool stabilize(const std::vector<float>& raw, const float* rgbChw,
                   std::array<int, 4> contentRect, int frameStep, std::vector<float>& outNear) {
        if (raw.size() != size_t(depthN)) return false;
        stabilizer_.setContent(contentRect[0], contentRect[1], contentRect[2], contentRect[3]);
        return stabilizer_.process(raw.data(), rgbChw, frameStep, outNear);
    }

    // Build RGBA8 depth texture from an unmodified stabilized/interpolated float near map.
    // Can be called immediately on parameter changes (even while paused) without re-running ZipDepth!
    void buildOutputRgba8(const std::vector<float>& nearIn, const uint8_t* luma, const uint8_t* guide,
                        DepthRegion r, const DepthConfig& cfg, std::vector<uint8_t>& outRgba8) {
        work_.resize(depthN);
        const DepthProjection proj(cfg.strength, cfg.position);
        if (curveScale_ != cfg.foreground || curvePlane_ != proj.convergence) {
            curvePlane_ = proj.convergence;
            curveScale_ = cfg.foreground;
            curve_ = nearForegroundTable(curveScale_, curvePlane_);
        }
        for (int i = 0; i < depthN; ++i)
            work_[i] = curve_[int(std::clamp(nearIn[i], 0.f, 1.f) * 255.f + 0.5f)];

        const int cx = r.x, cy = r.y, cw = r.cw(), ch = r.ch();
        if (cfg.flatEdges && proj.shift > 0.f) {
            nearEdgeFade(work_.data(), depthW, cx, cy, cw, ch, proj.shift, proj.convergence, r.trim);
        }

        const float halfCols = proj.shift * float(depthW) * r.scaleX();
        if (cfg.fillMode == DEPTH_FILL_LAYERED) {
            layered_.build(work_.data(), luma, r, halfCols, outRgba8);
            return;
        }

        limitGradientUpward(work_.data(), depthW, depthH, cx, cy, cw, ch, halfCols);
        if (cfg.steadyEdges && guide) {
            for (float& v : work_) v = std::round(v * 255.f) / 255.f;
            steadyWork_.resize(depthN);
            refit_.apply(work_.data(), guide, guide, steadyWork_.data());
            work_.swap(steadyWork_);
        }

        outRgba8.resize(size_t(depthN) * 4);
        for (int i = 0; i < depthN; ++i) {
            const auto v = uint8_t(work_[i] * 255.f + 0.5f);
            outRgba8[4*i] = outRgba8[4*i+1] = outRgba8[4*i+3] = v;
            outRgba8[4*i+2] = 0;
        }
    }

    // Convenience helper for host tests & single-channel legacy checks (returns R channel)
    bool convert(const std::vector<float>& raw, DepthRegion r, std::vector<uint8_t>& map,
                 const DepthConfig& cfg = DepthConfig{}) {
        std::vector<float> nearOut;
        if (!stabilize(raw, nullptr, {r.x, r.y, r.cw(), r.ch()}, 1, nearOut)) return false;
        std::vector<uint8_t> rgba8;
        buildOutputRgba8(nearOut, nullptr, nullptr, r, cfg, rgba8);
        map.resize(depthN);
        for (int i = 0; i < depthN; ++i) map[i] = rgba8[i * 4];
        return true;
    }
};

} // namespace ph
