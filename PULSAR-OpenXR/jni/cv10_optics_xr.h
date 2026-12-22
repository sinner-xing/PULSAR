#pragma once

#include <cmath>
#include <cstdint>

namespace pulsar_xr {

// Huawei VR Glass (CV10) Pancake optical parameters.
// Reference source: code/PULSAR-Home/jni/cv10_optics.h (verified against CV10 dual-panel hardware).
// Physical active area per eye: 38.4mm x 38.4mm (1600x1600 @ 24um pitch), symmetric 95.0 deg FOV.
struct Cv10OpticalParams {
    static constexpr uint32_t kEyeWidth = 1600;
    static constexpr uint32_t kEyeHeight = 1600;
    static constexpr uint32_t kMaxEyeWidth = 2048;
    static constexpr uint32_t kMaxEyeHeight = 2048;
    static constexpr float kIpdMeters = 0.064f;          // 64 mm nominal CV10 optical center IPD
    static constexpr float kFovDeg = 95.0f;              // Symmetric horizontal & vertical FOV
    static constexpr float kHalfFovRad = 0.82903139f;    // 47.5 deg in radians
    static constexpr float kTanHalfFov = 1.0913084f;     // tan(47.5 deg)
    static constexpr float kPanelWidthM = 0.0384f;       // 38.4 mm
    static constexpr float kPixelPitchM = 0.000024f;     // 24 um
    static constexpr float kApertureR2Max = 0.000440f;   // ~21.0 mm circular lens aperture radius^2

    // 6-term radial distortion polynomial coefficients k0..k5
    static constexpr float kPoly0 =  0.9989f;
    static constexpr float kPoly1 =  0.3699f;
    static constexpr float kPoly2 = -0.4853f;
    static constexpr float kPoly3 =  2.3060f;
    static constexpr float kPoly4 = -3.2770f;
    static constexpr float kPoly5 =  1.6040f;

    // Per-channel (R/G/B) r^2 normalization scale and effective focal length (meters)
    static constexpr float kR2ScaleR = 0.00032652487f;
    static constexpr float kFocalR   = 0.027403153f;
    static constexpr float kR2ScaleG = 0.00032400000f;
    static constexpr float kFocalG   = 0.027297000f;
    static constexpr float kR2ScaleB = 0.00031933689f;
    static constexpr float kFocalB   = 0.027099855f;
};

struct Cv10DistortionResult {
    bool inAperture;
    float logicalU;
    float logicalV;
    float rayX;  // tanX for green channel (ray = (tanX, tanY, -1))
    float rayY;  // tanY for green channel
    float uvG_x; // normalized UV in symmetric 95 deg view
    float uvG_y;
    float uvR_x;
    float uvR_y;
    float uvB_x;
    float uvB_y;
};

inline float cv10PolyEval(float x) {
    return ((((Cv10OpticalParams::kPoly5 * x + Cv10OpticalParams::kPoly4) * x
              + Cv10OpticalParams::kPoly3) * x + Cv10OpticalParams::kPoly2) * x
              + Cv10OpticalParams::kPoly1) * x + Cv10OpticalParams::kPoly0;
}

inline void cv10PanelRotateUv(int eyeIdx, float eyeU, float eyeV, bool rotateEnabled,
                              float& outLogicalU, float& outLogicalV) {
    if (!rotateEnabled) {
        outLogicalU = eyeU;
        outLogicalV = eyeV;
        return;
    }
    // Left eye panel (eyeIdx=0):  +90 deg -> (eyeV, 1 - eyeU)
    // Right eye panel (eyeIdx=1): -90 deg -> (1 - eyeV, eyeU)
    if (eyeIdx == 0) {
        outLogicalU = eyeV;
        outLogicalV = 1.0f - eyeU;
    } else {
        outLogicalU = 1.0f - eyeV;
        outLogicalV = eyeU;
    }
}

// CPU reference implementation mirroring kCv10WarpFragShader for host unit verification.
inline Cv10DistortionResult cv10EvaluateDistortionRay(
    int eyeIdx, float eyeU, float eyeV, bool rotateEnabled, bool distortEnabled) {
    Cv10DistortionResult out{};
    cv10PanelRotateUv(eyeIdx, eyeU, eyeV, rotateEnabled, out.logicalU, out.logicalV);

    if (!distortEnabled) {
        const float ndcX = (out.logicalU - 0.5f) * 2.0f;
        const float ndcY = (out.logicalV - 0.5f) * 2.0f;
        out.inAperture = true;
        out.rayX = ndcX * Cv10OpticalParams::kTanHalfFov;
        out.rayY = ndcY * Cv10OpticalParams::kTanHalfFov;
        out.uvG_x = out.uvR_x = out.uvB_x = out.logicalU;
        out.uvG_y = out.uvR_y = out.uvB_y = out.logicalV;
        return out;
    }

    const float sideSign = (eyeIdx == 0) ? -1.0f : 1.0f;
    const float px = (out.logicalU - 0.5f) * Cv10OpticalParams::kPanelWidthM
                   + (sideSign < 0.0f ? Cv10OpticalParams::kPixelPitchM : 0.0f);
    const float py = (out.logicalV - 0.5f) * Cv10OpticalParams::kPanelWidthM
                   + (sideSign > 0.0f ? -Cv10OpticalParams::kPixelPitchM : 0.0f);
    const float r2 = px * px + py * py;
    if (r2 > Cv10OpticalParams::kApertureR2Max) {
        out.inAperture = false;
        return out;
    }
    out.inAperture = true;

    const float sR = cv10PolyEval(r2 / Cv10OpticalParams::kR2ScaleR) / Cv10OpticalParams::kFocalR;
    const float sG = cv10PolyEval(r2 / Cv10OpticalParams::kR2ScaleG) / Cv10OpticalParams::kFocalG;
    const float sB = cv10PolyEval(r2 / Cv10OpticalParams::kR2ScaleB) / Cv10OpticalParams::kFocalB;

    const float halfInvTan = 0.5f / Cv10OpticalParams::kTanHalfFov;
    out.rayX = px * sG;
    out.rayY = py * sG;
    out.uvR_x = (px * sR) * halfInvTan + 0.5f;
    out.uvR_y = (py * sR) * halfInvTan + 0.5f;
    out.uvG_x = (px * sG) * halfInvTan + 0.5f;
    out.uvG_y = (py * sG) * halfInvTan + 0.5f;
    out.uvB_x = (px * sB) * halfInvTan + 0.5f;
    out.uvB_y = (py * sB) * halfInvTan + 0.5f;
    return out;
}

static constexpr const char* kCv10WarpVertShader = R"GLSL(#version 300 es
precision highp float;
out vec2 vUv;
void main() {
    // Fullscreen triangle (no VBO required)
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    vUv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
)GLSL";

// Pure CV10 Pancake distortion + RGB chromatic aberration warp shader.
// Supports arbitrary per-view FOV tangents, subImage UV rects, sRGB encoding,
// and an optional runtime-toggled diagnostic pattern (debug.pulsar.openxr.pattern=1).
static constexpr const char* kCv10WarpFragShader = R"GLSL(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uLeftEye;
uniform sampler2D uRightEye;
uniform vec4 uTanBoundsL;   // (tanLeft, tanRight, tanDown, tanUp)
uniform vec4 uTanBoundsR;   // (tanLeft, tanRight, tanDown, tanUp)
uniform vec4 uUvRectL;      // (uOff, vOff, uScale, vScale)
uniform vec4 uUvRectR;      // (uOff, vOff, uScale, vScale)
uniform int uHasFrame;      // 0 = empty frame (clear black), 1 = valid stereo projection layer
uniform int uEnableDistort; // 1 = CV10 Pancake distortion + CA
uniform int uCv10Rotate;    // 1 = CV10 dual-panel hardware rotation (L +90 deg, R -90 deg)
uniform int uEncodeSrgb;    // 1 = convert linear swapchain sample to sRGB for UNORM window
uniform int uDiagPattern;   // 1 = diagnostic L/R + UP arrow + grid pattern (debug only)

float cv10Poly(float x) {
    return ((((1.6040 * x - 3.2770) * x + 2.3060) * x - 0.4853) * x + 0.3699) * x + 0.9989;
}

vec2 cv10RayChannel(float px, float py, float r2, float r2Scale, float focal) {
    float s = cv10Poly(r2 / r2Scale) / focal;
    return vec2(px * s, py * s);
}

vec2 tanToViewUv(vec2 tanXY, vec4 tanBounds) {
    float denomX = max(1e-5, tanBounds.y - tanBounds.x);
    float denomY = max(1e-5, tanBounds.w - tanBounds.z);
    return vec2((tanXY.x - tanBounds.x) / denomX, (tanXY.y - tanBounds.z) / denomY);
}

vec3 linearToSrgb(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

// Crisp SDF diagnostic pattern in logical eye UV [0..1] (0,0 = bottom-left, 1,1 = top-right).
// Left eye: red/cyan tint + 'L' + UP arrow. Right eye: green/yellow tint + 'R' + UP arrow.
vec3 evalDiagnosticPattern(vec2 uv, int eyeIdx) {
    vec3 bg = (eyeIdx == 0) ? vec3(0.16, 0.04, 0.05) : vec3(0.04, 0.16, 0.05);
    vec3 accent = (eyeIdx == 0) ? vec3(1.0, 0.32, 0.32) : vec3(0.32, 1.0, 0.36);
    vec3 gridCol = (eyeIdx == 0) ? vec3(0.18, 0.72, 0.85) : vec3(0.88, 0.82, 0.22);

    vec2 g = abs(fract(uv * 10.0 - 0.5) - 0.5);
    float grid = 1.0 - smoothstep(0.015, 0.035, min(g.x, g.y));
    vec3 col = mix(bg, gridCol, grid * 0.55);

    // Outer border
    float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
    float border = 1.0 - smoothstep(0.01, 0.025, edge);
    col = mix(col, accent, border * 0.9);

    // Concentric circles for distortion linearity check
    float r = length(uv - 0.5);
    float ring1 = 1.0 - smoothstep(0.004, 0.010, abs(r - 0.20));
    float ring2 = 1.0 - smoothstep(0.004, 0.010, abs(r - 0.36));
    col = mix(col, vec3(0.95, 0.95, 0.95), max(ring1, ring2) * 0.75);

    // UP arrow in upper half (centered at x=0.5, y=0.72)
    vec2 ap = uv - vec2(0.5, 0.72);
    float shaft = (abs(ap.x) < 0.018 && ap.y > -0.10 && ap.y < 0.06) ? 1.0 : 0.0;
    float head = (ap.y >= 0.04 && ap.y <= 0.14 && abs(ap.x) < (0.14 - ap.y) * 0.85) ? 1.0 : 0.0;
    col = mix(col, vec3(1.0, 1.0, 1.0), max(shaft, head));

    // Asymmetric marker box on RIGHT side (x=0.78, y=0.5) to detect horizontal mirroring
    vec2 mp = uv - vec2(0.78, 0.50);
    if (abs(mp.x) < 0.055 && abs(mp.y) < 0.055) {
        col = vec3(1.0, 0.55, 0.08);
    }

    // Center bold glyph: 'L' (eye 0) or 'R' (eye 1)
    vec2 lp = uv - vec2(0.5, 0.44);
    float glyph = 0.0;
    if (eyeIdx == 0) {
        // 'L'
        float vbar = (lp.x > -0.09 && lp.x < -0.04 && lp.y > -0.12 && lp.y < 0.12) ? 1.0 : 0.0;
        float hbar = (lp.x > -0.09 && lp.x < 0.09 && lp.y > -0.12 && lp.y < -0.07) ? 1.0 : 0.0;
        glyph = max(vbar, hbar);
    } else {
        // 'R'
        float vbar = (lp.x > -0.09 && lp.x < -0.04 && lp.y > -0.12 && lp.y < 0.12) ? 1.0 : 0.0;
        float topb = (lp.x > -0.09 && lp.x < 0.06 && lp.y > 0.07 && lp.y < 0.12) ? 1.0 : 0.0;
        float midb = (lp.x > -0.09 && lp.x < 0.06 && lp.y > -0.01 && lp.y < 0.04) ? 1.0 : 0.0;
        float rbar = (lp.x > 0.03 && lp.x < 0.08 && lp.y > -0.01 && lp.y < 0.12) ? 1.0 : 0.0;
        float diag = (lp.y <= 0.01 && lp.y >= -0.12 && abs((lp.x - 0.0) - (-lp.y * 0.72)) < 0.03) ? 1.0 : 0.0;
        glyph = max(max(max(vbar, topb), max(midb, rbar)), diag);
    }
    col = mix(col, vec3(1.0, 1.0, 1.0), glyph);

    return col;
}

vec3 sampleEye(sampler2D tex, vec2 eyeUv, int eyeIdx, vec4 tanBounds, vec4 uvRect) {
    float sideSign = (eyeIdx == 0) ? -1.0 : 1.0;

    // Huawei CV10 physical LCD mounting:
    // Left eye panel:  +90 deg -> (eyeUv.y, 1.0 - eyeUv.x)
    // Right eye panel: -90 deg -> (1.0 - eyeUv.y, eyeUv.x)
    vec2 logicalUv = eyeUv;
    if (uCv10Rotate != 0) {
        logicalUv = (eyeIdx == 0)
            ? vec2(eyeUv.y, 1.0 - eyeUv.x)
            : vec2(1.0 - eyeUv.y, eyeUv.x);
    }

    vec2 tanR, tanG, tanB;
    float edgeFade = 1.0;

    if (uEnableDistort == 0) {
        const float kTanHalfFov = 1.0913084;
        vec2 ndc = (logicalUv - 0.5) * 2.0;
        tanG = ndc * kTanHalfFov;
        tanR = tanG;
        tanB = tanG;
    } else {
        const float kPanelW = 0.0384;
        float px = (logicalUv.x - 0.5) * kPanelW + (sideSign < 0.0 ? 0.000024 : 0.0);
        float py = (logicalUv.y - 0.5) * kPanelW + (sideSign > 0.0 ? -0.000024 : 0.0);
        float r2 = px * px + py * py;
        if (r2 > 0.000440) {
            return vec3(0.0);
        }
        tanR = cv10RayChannel(px, py, r2, 0.00032652487, 0.027403153);
        tanG = cv10RayChannel(px, py, r2, 0.00032400000, 0.027297000);
        tanB = cv10RayChannel(px, py, r2, 0.00031933689, 0.027099855);
    }

    vec2 uvR = tanToViewUv(tanR, tanBounds);
    vec2 uvG = tanToViewUv(tanG, tanBounds);
    vec2 uvB = tanToViewUv(tanB, tanBounds);

    if (uvG.x < 0.0 || uvG.x > 1.0 || uvG.y < 0.0 || uvG.y > 1.0) {
        return vec3(0.0);
    }

    if (uEnableDistort != 0) {
        edgeFade = smoothstep(0.0, 0.015, min(min(uvG.x, 1.0 - uvG.x), min(uvG.y, 1.0 - uvG.y)));
    }

    vec3 col;
    if (uDiagPattern != 0) {
        col = vec3(
            evalDiagnosticPattern(clamp(uvR, 0.0, 1.0), eyeIdx).r,
            evalDiagnosticPattern(uvG, eyeIdx).g,
            evalDiagnosticPattern(clamp(uvB, 0.0, 1.0), eyeIdx).b
        );
    } else if (uHasFrame == 0) {
        return vec3(0.0);
    } else {
        vec2 sR = uvRect.xy + clamp(uvR, 0.0, 1.0) * uvRect.zw;
        vec2 sG = uvRect.xy + uvG * uvRect.zw;
        vec2 sB = uvRect.xy + clamp(uvB, 0.0, 1.0) * uvRect.zw;
        col = vec3(
            texture(tex, sR).r,
            texture(tex, sG).g,
            texture(tex, sB).b
        );
        if (uEncodeSrgb != 0) {
            col = linearToSrgb(col);
        }
    }

    return col * edgeFade;
}

void main() {
    if (vUv.x < 0.5) {
        vec2 eyeUv = vec2(vUv.x * 2.0, vUv.y);
        fragColor = vec4(sampleEye(uLeftEye, eyeUv, 0, uTanBoundsL, uUvRectL), 1.0);
    } else {
        vec2 eyeUv = vec2((vUv.x - 0.5) * 2.0, vUv.y);
        fragColor = vec4(sampleEye(uRightEye, eyeUv, 1, uTanBoundsR, uUvRectR), 1.0);
    }
}
)GLSL";

}  // namespace pulsar_xr
