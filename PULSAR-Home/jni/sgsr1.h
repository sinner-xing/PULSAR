#pragma once
#include <algorithm>
#include <cmath>

// GLES 3.0 single-pass implementation of Qualcomm Snapdragon Game Super Resolution 1.0 (SGSR v1)
// edge-adaptive directional Lanczos2 upscaling + negative-lobe luma sharpening (magnification)
// and edge-normal directional adaptive sharpening (minification).
// Uses SR_SOURCE (existing samplerExternalOES uniform) with zero nested sampler arguments
// for Adreno 830 compatibility.
namespace ph {

// Pure C++ host helpers mirroring GLSL minification-aware RCAS and SGSR math for unit tests & benchmarks.
inline float rcasMinificationGain(float texelsPerPx) {
    // 100% sharpness at magnification / near 1:1 (<= 1.25).
    // Gently roll off under strong minification (1.25 .. 3.20) down to 0.58 floor
    // so 1080p/4K cinema & Y700 tablet cast stay visibly crisp without harsh aliasing.
    float t = std::clamp((texelsPerPx - 1.25f) / (3.20f - 1.25f), 0.0f, 1.0f);
    float s = t * t * (3.0f - 2.0f * t);
    return 1.0f + (0.58f - 1.0f) * s;
}

inline float rcasOscillationDamp(float lC, float lN, float lW, float lE, float lS, float texelsPerPx) {
    // Under minification (> 1.45 texels/px), distinguish monotone edges/text (large grad, modest laplacian)
    // from aliased periodic stripes/moire (small grad, large opposite-sign laplacian) and damp only the latter.
    float mf = std::clamp((texelsPerPx - 1.45f) / (2.60f - 1.45f), 0.0f, 1.0f);
    mf = mf * mf * (3.0f - 2.0f * mf);
    if (mf <= 0.0f) return 1.0f;
    float lap = std::fabs(lC - 0.25f * (lN + lW + lE + lS));
    float grad = 0.5f * (std::fabs(lE - lW) + std::fabs(lS - lN));
    float ratio = lap / std::max(grad, 1e-4f);
    float osc = std::clamp((ratio - 0.75f) / (1.35f - 0.75f), 0.0f, 1.0f);
    osc = osc * osc * (3.0f - 2.0f * osc);
    return 1.0f - 0.45f * mf * osc;
}

static constexpr const char* kSgsr1 = R"GLSL(
// Single-pass Snapdragon GSR 1.0 (SGSR v1) on SR_SOURCE (samplerExternalOES)
// Operates in logical top-down source UV before uDirectTexMat, with eye/face clamping
// and optional 360-deg longitude wrap.
vec3 sgsrLoad(vec2 p, vec2 lo, vec2 hi, vec2 texSize, mat4 texMat, bool wrapX) {
    if (wrapX) p.x = lo.x + mod(p.x - lo.x, max(1.0, hi.x - lo.x));
    vec2 uv = clamp(p, lo + 0.5, hi - 0.5) / texSize;
    if (uEasuActive == 3) return texture(uEasuTex, (uv-uDirectUvCrop.xy)/uDirectUvCrop.zw).rgb;
    return texture(SR_SOURCE, (texMat * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb;
}

float sgsrLuma(vec3 c) {
    return dot(c, vec3(0.299, 0.587, 0.114));
}

float sgsrFastLanczos2(float x) {
    float wA = x - 4.0;
    float wB = x * wA - wA;
    wA *= wA;
    float w = wB * wA;
    // Match true 2D radial Lanczos2 negative-lobe energy (~-0.064 peak instead of -0.125)
    return (w < 0.0) ? (w * 0.48) : w;
}

// Compute SGSR directional weight in edge-aligned frame (tangent vs normal)
float sgsrEdgeWeight(vec2 delta, vec2 tangentDir, float stretch, float edgeSharp) {
    vec2 rot = vec2(dot(delta, tangentDir), dot(delta, vec2(-tangentDir.y, tangentDir.x)));
    // Anisotropic stretching along edge tangent removes stair-stepping; tightening across normal sharpens edges
    rot.x /= stretch;
    rot.y *= edgeSharp;
    float d2 = clamp(dot(rot, rot), 0.0, 4.0);
    return sgsrFastLanczos2(d2);
}

// Single-pass edge-adaptive upscale + negative-lobe luma sharpening (magnification / anisotropic upscaling).
// strength in [0..1]: 0.0 = smooth directional Lanczos2, 0.65 = balanced crisp edges, 1.0 = maximum edge acutance.
vec3 sgsr1Direct(vec2 uv, vec2 lower, vec2 upper, vec2 texSize, mat4 texMat, bool wrapX, float strength) {
    vec2 lo = lower * texSize;
    vec2 hi = upper * texSize;
    vec2 p = uv * texSize - 0.5;
    vec2 q = floor(p) + 0.5;
    vec2 f = fract(p);

    // Core 2x2 bilinear quad (c00, c10, c01, c11)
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

    // Estimate local edge direction & directional coherence from the 4 quad corners
    float w00 = (1.0 - f.x) * (1.0 - f.y);
    float w10 = f.x * (1.0 - f.y);
    float w01 = (1.0 - f.x) * f.y;
    float w11 = f.x * f.y;

    vec2 g00 = vec2(l10 - lw0, l01 - ln0);
    vec2 g10 = vec2(le0 - l00, l11 - ln1);
    vec2 g01 = vec2(l11 - lw1, ls0 - l00);
    vec2 g11 = vec2(le1 - l01, ls1 - l10);
    vec2 grad = g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11;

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
    float conf = smoothstep(3.0 / 255.0, 22.0 / 255.0, edgeContrast) * clamp(coh * coh, 0.0, 1.0);

    vec2 normalDir = (gLen2 > 1e-6) ? (grad * inversesqrt(gLen2)) : vec2(1.0, 0.0);
    vec2 tangentDir = vec2(-normalDir.y, normalDir.x);

    float sClamped = clamp(strength, 0.0, 1.0);
    // Stretch along diagonal tangents (up to 1.6x at 45 deg, gentle 1.12x on H/V strokes)
    // so diagonal edges become silk-smooth without smearing fine H/V text strokes!
    float diagStretch = (1.0 / max(abs(tangentDir.x), abs(tangentDir.y))) * 1.12;
    float stretch = mix(1.0, diagStretch, conf);
    float edgeSharp = mix(1.0, mix(1.12, 1.38, sClamped), conf);

    vec3 colSum = vec3(0.0);
    float wSum = 0.0;
    float w;
    w = sgsrEdgeWeight(vec2( 0.0, -1.0) - f, tangentDir, stretch, edgeSharp); colSum += cn0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0, -1.0) - f, tangentDir, stretch, edgeSharp); colSum += cn1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2(-1.0,  0.0) - f, tangentDir, stretch, edgeSharp); colSum += cw0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  0.0) - f, tangentDir, stretch, edgeSharp); colSum += c00 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  0.0) - f, tangentDir, stretch, edgeSharp); colSum += c10 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 2.0,  0.0) - f, tangentDir, stretch, edgeSharp); colSum += ce0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2(-1.0,  1.0) - f, tangentDir, stretch, edgeSharp); colSum += cw1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  1.0) - f, tangentDir, stretch, edgeSharp); colSum += c01 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  1.0) - f, tangentDir, stretch, edgeSharp); colSum += c11 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 2.0,  1.0) - f, tangentDir, stretch, edgeSharp); colSum += ce1 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 0.0,  2.0) - f, tangentDir, stretch, edgeSharp); colSum += cs0 * w; wSum += w;
    w = sgsrEdgeWeight(vec2( 1.0,  2.0) - f, tangentDir, stretch, edgeSharp); colSum += cs1 * w; wSum += w;

    vec3 bilin = mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
    vec3 upscaled = (wSum > 1.0) ? (colSum / wSum) : bilin;

    // Keep chroma strictly inside the 2x2 quad (zero color ringing),
    // while preserving controlled negative-lobe Lanczos2 luma sharpness + directional edge steepening!
    vec3 baseRgb = clamp(upscaled, min4, max4);
    if (sClamped <= 0.005) return clamp(baseRgb, 0.0, 1.0);

    float lRaw = sgsrLuma(upscaled);
    float lBase = sgsrLuma(baseRgb);
    float lBilin = sgsrLuma(bilin);

    // 1) Genuine negative-lobe Lanczos2 luma sharpening (preserved with clipping-safe headroom)
    float lanczosBoost = (lRaw - lBase) * mix(0.35, 0.85, sClamped);
    // 2) Directional edge steepening relative to bilinear (snaps diagonal & curved contours cleanly)
    float edgeBoost = (lBase - lBilin) * (0.75 * sClamped * conf);

    float headroom = min(lMin4, 1.0 - lMax4);
    float maxSwing = max(0.020, min(0.13, headroom * 0.85)) * sClamped;
    float totalBoost = clamp(lanczosBoost + edgeBoost, -maxSwing, maxSwing);
    return clamp(baseRgb + vec3(totalBoost), 0.0, 1.0);
}

// Directional edge-normal sharpening for SGSR 1.0 under minification (1080p/4K cinema, tablet cast, 8K VR180):
// Sharpens strictly perpendicular to local edges while keeping edge tangents smooth and grain-free,
// giving a clean contour-focused look distinct from FSR's isotropic RCAS.
vec3 applySgsrMinifySharpen(vec3 rgb, vec3 base, vec3 n, vec3 w, vec3 e, vec3 s,
                            float strength, float texelsPerPx, bool isPhone) {
    float effStrength = clamp(strength, 0.0, 1.0) * rcasMinificationGain(texelsPerPx);
    if (effStrength <= 0.005) return rgb;
    float lC = sgsrLuma(base);
    float lN = sgsrLuma(n), lW = sgsrLuma(w), lE = sgsrLuma(e), lS = sgsrLuma(s);
    effStrength *= rcasOscillationDamp(lC, lN, lW, lE, lS, texelsPerPx);
    if (effStrength <= 0.005) return rgb;

    float lMin = min(lC, min(min(lN, lS), min(lW, lE)));
    float lMax = max(lC, max(max(lN, lS), max(lW, lE)));
    float span = lMax - lMin;
    float gate = smoothstep(2.0 / 255.0, 10.0 / 255.0, span);
    if (gate <= 0.001) return rgb;

    float gx = lE - lW;
    float gy = lS - lN;
    float g2 = gx * gx + gy * gy;
    // Project second derivative onto edge normal (smooth along tangent, crisp across normal)
    float wx = (g2 > 1e-6) ? ((gx * gx) / g2) : 0.5;
    float wy = 1.0 - wx;
    float lapNormal = (lC - 0.5 * (lW + lE)) * wx + (lC - 0.5 * (lN + lS)) * wy;
    float lapIso = lC - 0.25 * (lN + lW + lE + lS);
    // Blend 75% directional edge-normal sharpen + 25% isotropic detail
    float detail = mix(lapIso, lapNormal, 0.75) * (1.25 * effStrength * gate);

    float headroom = min(lMin, 1.0 - lMax);
    float maxCap = isPhone
        ? (mix(22.0, 12.0, smoothstep(0.10, 0.45, span)) / 255.0)
        : max(0.03, min(0.15, headroom * 0.90));
    float damped = clamp(detail, -maxCap, maxCap);
    return clamp(rgb + vec3(damped), 0.0, 1.0);
}
)GLSL";

} // namespace ph
