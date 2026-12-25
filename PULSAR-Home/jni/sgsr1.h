#pragma once
#include <algorithm>
#include <cmath>

// GLES 3.0 single-pass implementation of Qualcomm Snapdragon Game Super Resolution 1.0 (SGSR v1)
// edge-adaptive spatial upscaling + integrated sharpening (BSD-3-Clause algorithm family, same
// spatial single-pass foundation as Meta Quest Super Resolution / SKYBOX Sharpness).
// Uses SR_SOURCE (existing samplerExternalOES uniform) with zero nested sampler arguments
// for Adreno 830 compatibility.
namespace ph {

// Pure C++ host helpers mirroring GLSL minification-aware RCAS and SGSR math for unit tests & benchmarks.
inline float rcasMinificationGain(float texelsPerPx) {
    // 100% sharpness at magnification / 1:1 (<= 1.05).
    // Smoothly roll off through Nyquist minification (1.05 .. 2.80) down to 0.12 floor
    // so shrunk desktop cast & 8K VR180 never amplify aliased moire patterns.
    float t = std::clamp((texelsPerPx - 1.05f) / (2.80f - 1.05f), 0.0f, 1.0f);
    float s = t * t * (3.0f - 2.0f * t);
    return 1.0f + (0.12f - 1.0f) * s;
}

inline float rcasOscillationDamp(float lC, float lN, float lW, float lE, float lS, float texelsPerPx) {
    // Under minification (> 1.15 texels/px), distinguish monotone edges/text (large grad, modest laplacian)
    // from aliased periodic stripes/moire (small grad, large opposite-sign laplacian) and damp the latter.
    float mf = std::clamp((texelsPerPx - 1.15f) / (2.20f - 1.15f), 0.0f, 1.0f);
    mf = mf * mf * (3.0f - 2.0f * mf);
    if (mf <= 0.0f) return 1.0f;
    float lap = std::fabs(lC - 0.25f * (lN + lW + lE + lS));
    float grad = 0.5f * (std::fabs(lE - lW) + std::fabs(lS - lN));
    float ratio = lap / std::max(grad, 1e-4f);
    float osc = std::clamp((ratio - 0.55f) / (1.15f - 0.55f), 0.0f, 1.0f);
    osc = osc * osc * (3.0f - 2.0f * osc);
    return 1.0f - 0.70f * mf * osc;
}

static constexpr const char* kSgsr1 = R"GLSL(
// Single-pass Snapdragon GSR 1.0 (SGSR v1) on SR_SOURCE (samplerExternalOES)
// Operates in logical top-down source UV before uDirectTexMat, with eye/face clamping
// and optional 360-deg longitude wrap.
vec3 sgsrLoad(vec2 p, vec2 lo, vec2 hi, vec2 texSize, mat4 texMat, bool wrapX) {
    if (wrapX) p.x = lo.x + mod(p.x - lo.x, max(1.0, hi.x - lo.x));
    vec2 uv = clamp(p, lo + 0.5, hi - 0.5) / texSize;
    return texture(SR_SOURCE, (texMat * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb;
}

float sgsrLuma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

float sgsrFastLanczos2(float x) {
    float wA = x - 4.0;
    float wB = x * wA - wA;
    wA *= wA;
    return wB * wA;
}

// Compute SGSR directional weight & accumulate luma/color contribution
vec2 sgsrEdgeWeight(vec2 delta, vec2 dir, float stretch, float edgeSharp) {
    // Rotate into edge-aligned frame (tangent vs normal)
    vec2 rot = vec2(dot(delta, dir), dot(delta, vec2(-dir.y, dir.x)));
    // Anisotropic stretching along edge tangent reduces stair-stepping; tightening across normal sharpens edges
    rot.x /= stretch;
    rot.y *= edgeSharp;
    float d2 = clamp(dot(rot, rot), 0.0, 4.0);
    float w = sgsrFastLanczos2(d2);
    return vec2(w, d2);
}

// Single-pass edge-adaptive upscale + integrated sharpening.
// strength in [0..1] controls edge sharpness (0.0 = smooth directional Lanczos, 1.0 = crisp MQSR-like edge boost).
vec3 sgsr1Direct(vec2 uv, vec2 lower, vec2 upper, vec2 texSize, mat4 texMat, bool wrapX, float strength) {
    vec2 lo = lower * texSize;
    vec2 hi = upper * texSize;
    vec2 p = uv * texSize - 0.5;
    vec2 q = floor(p) + 0.5;
    vec2 f = fract(p);

    // Core 2x2 bilinear quad (f00, f10, f01, f11)
    vec3 c00 = sgsrLoad(q,               lo, hi, texSize, texMat, wrapX);
    vec3 c10 = sgsrLoad(q + vec2(1, 0),  lo, hi, texSize, texMat, wrapX);
    vec3 c01 = sgsrLoad(q + vec2(0, 1),  lo, hi, texSize, texMat, wrapX);
    vec3 c11 = sgsrLoad(q + vec2(1, 1),  lo, hi, texSize, texMat, wrapX);

    vec3 min4 = min(min(c00, c10), min(c01, c11));
    vec3 max4 = max(max(c00, c10), max(c01, c11));
    if (all(equal(min4, max4))) return min4;

    // Outer 8 taps forming the 12-tap SGSR cross footprint
    vec3 cn0 = sgsrLoad(q + vec2( 0, -1), lo, hi, texSize, texMat, wrapX);
    vec3 cn1 = sgsrLoad(q + vec2( 1, -1), lo, hi, texSize, texMat, wrapX);
    vec3 cw0 = sgsrLoad(q + vec2(-1,  0), lo, hi, texSize, texMat, wrapX);
    vec3 ce0 = sgsrLoad(q + vec2( 2,  0), lo, hi, texSize, texMat, wrapX);
    vec3 cw1 = sgsrLoad(q + vec2(-1,  1), lo, hi, texSize, texMat, wrapX);
    vec3 ce1 = sgsrLoad(q + vec2( 2,  1), lo, hi, texSize, texMat, wrapX);
    vec3 cs0 = sgsrLoad(q + vec2( 0,  2), lo, hi, texSize, texMat, wrapX);
    vec3 cs1 = sgsrLoad(q + vec2( 1,  2), lo, hi, texSize, texMat, wrapX);

    float l00 = sgsrLuma(c00), l10 = sgsrLuma(c10), l01 = sgsrLuma(c01), l11 = sgsrLuma(c11);
    float ln0 = sgsrLuma(cn0), ln1 = sgsrLuma(cn1), lw0 = sgsrLuma(cw0), le0 = sgsrLuma(ce0);
    float lw1 = sgsrLuma(cw1), le1 = sgsrLuma(ce1), ls0 = sgsrLuma(cs0), ls1 = sgsrLuma(cs1);

    // Estimate local edge direction & confidence from the 4 quad corners (SGSR edge detector)
    vec2 grad = vec2(0.0);
    float conf = 0.0;
    float w00 = (1.0 - f.x) * (1.0 - f.y);
    float w10 = f.x * (1.0 - f.y);
    float w01 = (1.0 - f.x) * f.y;
    float w11 = f.x * f.y;

    vec2 g00 = vec2(l10 - lw0, l01 - ln0);
    vec2 g10 = vec2(le0 - l00, l11 - ln1);
    vec2 g01 = vec2(l11 - lw1, ls0 - l00);
    vec2 g11 = vec2(le1 - l01, ls1 - l10);
    grad = g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11;

    // Edge coherence: 1.0 on monotonic edges, ~0.0 on oscillating textures/checkerboards
    vec2 sp00 = max(abs(vec2(l10, l01) - l00), abs(l00 - vec2(lw0, ln0)));
    vec2 sp10 = max(abs(vec2(le0, l11) - l10), abs(l10 - vec2(l00, ln1)));
    vec2 sp01 = max(abs(vec2(l11, ls0) - l01), abs(l01 - vec2(lw1, l00)));
    vec2 sp11 = max(abs(vec2(le1, ls1) - l11), abs(l11 - vec2(l01, l10)));
    vec2 c00v = min(abs(g00) / max(sp00, vec2(1e-5)), vec2(1.0));
    vec2 c10v = min(abs(g10) / max(sp10, vec2(1e-5)), vec2(1.0));
    vec2 c01v = min(abs(g01) / max(sp01, vec2(1e-5)), vec2(1.0));
    vec2 c11v = min(abs(g11) / max(sp11, vec2(1e-5)), vec2(1.0));
    float coh = 0.5 * (dot(c00v, c00v) * w00 + dot(c10v, c10v) * w10
                     + dot(c01v, c01v) * w01 + dot(c11v, c11v) * w11);

    float gLen2 = dot(grad, grad);
    float lMin4 = min(min(l00, l10), min(l01, l11));
    float lMax4 = max(max(l00, l10), max(l01, l11));
    float edgeContrast = lMax4 - lMin4;
    // Require both edge contrast and directional coherence (zero ringing on fine patterns!)
    conf = smoothstep(4.0 / 255.0, 28.0 / 255.0, edgeContrast) * clamp(coh * coh, 0.0, 1.0);

    // Edge tangent is perpendicular to luminance gradient
    vec2 normalDir = (gLen2 > 1e-6) ? (grad * inversesqrt(gLen2)) : vec2(1.0, 0.0);
    vec2 tangentDir = vec2(-normalDir.y, normalDir.x);

    // Stretch kernel along edge tangent to eliminate jaggies; tighten across edge normal for crispness
    float stretch = mix(1.0, 1.45, conf);
    float edgeSharp = mix(1.0, mix(1.05, 1.32, clamp(strength, 0.0, 1.0)), conf);

    // Accumulate weighted RGB from all 12 taps
    vec3 colSum = vec3(0.0);
    float wSum = 0.0;
    float w;
    w = sgsrEdgeWeight(vec2( 0.0, -1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cn0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0, -1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cn1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2(-1.0,  0.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cw0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  0.0) - f, tangentDir, stretch, edgeSharp).x; colSum += c00 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  0.0) - f, tangentDir, stretch, edgeSharp).x; colSum += c10 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 2.0,  0.0) - f, tangentDir, stretch, edgeSharp).x; colSum += ce0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2(-1.0,  1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cw1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += c01 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += c11 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 2.0,  1.0) - f, tangentDir, stretch, edgeSharp).x; colSum += ce1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  2.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cs0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  2.0) - f, tangentDir, stretch, edgeSharp).x; colSum += cs1 * w; wSum += w;

    vec3 upscaled = (abs(wSum) > 1e-5) ? (colSum / wSum) : mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);

    // Anti-ringing clamp strictly to the 2x2 neighborhood (zero overshoot halos!)
    vec3 clamped = clamp(upscaled, min4, max4);

    // Integrated contrast-adaptive luma edge boost (single-pass MQSR-style clarity without separate RCAS pass)
    if (strength > 0.01 && conf > 0.01) {
        vec3 bilin = mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
        float dL = sgsrLuma(clamped) - sgsrLuma(bilin);
        // Bounded micro-contrast lift along detected edge normal
        float boost = clamp(dL * (0.45 * strength * conf), -14.0 / 255.0, 14.0 / 255.0);
        clamped = clamp(clamped + vec3(boost), min4 * 0.96, min(vec3(1.0), max4 * 1.04));
    }
    return clamp(clamped, 0.0, 1.0);
}
)GLSL";

} // namespace ph
