#pragma once

namespace ph {

enum UpscaleMode : int {
    UPSCALE_FSR1     = 0, // AMD FSR 1.0 (EASU + RCAS)
    UPSCALE_SGSR1    = 1, // Qualcomm Snapdragon GSR 1.0 (1-pass directional upscale + edge-normal sharpen)
    UPSCALE_LOCAL_SR = 2, // Built-in 24-ReLU subpixel MLP (local_sr.h) + EASU/RCAS base
    UPSCALE_OFF      = 3, // Pure Direct Layer + Mipmap/AF/RGSS baseline (clean A/B reference)
};

// Exact Huawei VR Glass (CV10) Pancake optical distortion & chromatic aberration model.
// Physical active area per eye: 38.4mm x 38.4mm (1600x1600 @ 24um pitch), symmetric 95.0 deg FOV.
// 6-term radial polynomial k0..k5 and per-channel (R/G/B) r2 normalization & focal lengths
// verified against Monado CV10 (cv10_device compute_distortion) on Y700 + CV10.
struct Cv10Optics {
    // Legacy Hmd.dll 4-term fields kept for host test compatibility
    float dist[4] = {0.9857f, 0.3807f, -0.5079f, 0.5304f};
    float disp[4] = {-0.0030f, -0.0079f, 0.0056f, 0.0078f};
    float ipdMeters = 0.064f;     // 55..80 mm software IPD
    float fovYDeg = 95.0f;        // Exact CV10 symmetric FOV (1.658063 rad = 95.0 deg, tan(47.5)=1.091308)
    float centerShiftX = 0.0f;    // Optical center shift derived from IPD delta
    float manualShiftX = 0.0f;    // User fine-tune horizontal fusion shift (-0.20..+0.20)
    float sharpness = 0.65f;      // FSR/SGSR sharpness (0.0=off, 0.35=soft, 0.65=standard, 1.0=crisp)
    int upscaleMode = UPSCALE_FSR1;
    bool localSr = false;
    bool hardwareMipmap = true;   // OES->2D GL_LINEAR_MIPMAP_LINEAR + 4x AF for minification anti-shimmer
    bool distortionEnabled = true;
    bool cv10PanelRotate = true;  // Official CV10 dual-panel hardware rotation: L +90 deg, R -90 deg

    void setIpdMm(float mm) {
        if (mm < 55.0f) mm = 55.0f;
        if (mm > 80.0f) mm = 80.0f;
        ipdMeters = mm * 0.001f;
        // CV10 physical lens center ~64 mm; shift UV center slightly to match software IPD
        centerShiftX = (mm - 64.0f) * 0.0045f;
    }

    void setSharpness(float s) {
        if (s < 0.0f) s = 0.0f;
        if (s > 1.0f) s = 1.0f;
        sharpness = s;
    }

    void setUpscaleMode(int mode) {
        if (mode < UPSCALE_FSR1 || mode > UPSCALE_OFF) mode = UPSCALE_FSR1;
        upscaleMode = mode;
        localSr = (mode == UPSCALE_LOCAL_SR);
    }

    float totalCenterShift() const {
        return centerShiftX + manualShiftX;
    }
};

// Pure helper deciding when Pass 3 can safely render only the backdrop (sky dome + floor)
// into the lightweight 1024x1024 non-MSAA bgEyeFbo instead of two 2048x2048 4x MSAA eye FBOs.
inline bool shouldUseFastBgEyePass(bool directActive, bool hasSecondaryWin,
                                   bool drawAnyModel, bool drawPrimaryBeam) {
    return directActive && !hasSecondaryWin && !drawAnyModel && !drawPrimaryBeam;
}

// Pure helper deciding when Pass 3 can skip the Home sky dome + floor backdrop entirely.
inline bool shouldSkipHomeBackdrop(bool hasOpaqueFull360Sphere) {
    return hasOpaqueFull360Sphere;
}

// Pure helper deciding when cinemaDim is effectively pure-dark void (Theater Mode).
inline bool isPureDarkBackdrop(float cinemaDim) {
    return cinemaDim <= 0.01f;
}

// Fullscreen dual-eye CV10 zero-swim Pancake distortion + RGB chromatic dispersion
// + Dual Direct Single-Pass Compositor Layers (Main Screen + Floating HUD) for native 1058 PPI sharpness!
static constexpr const char* kWarpVertShader = R"GLSL(#version 300 es
precision highp float;
out vec2 vUv;
void main() {
    // Fullscreen triangle (3 vertices, no VBO needed)
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    vUv = pos * 0.5 + 0.5;
    gl_Position = vec4(pos, 0.0, 1.0);
}
)GLSL";

static constexpr const char* kWarpFragShader = R"GLSL(
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uEyeTex;
uniform int uEye;
uniform vec4 uDist;            // reserved
uniform vec4 uDisp;            // reserved
uniform float uCenterShift;    // IPD + manual optical center shift
uniform float uSharpness;      // 0.0..1.0 FSR/SGSR sharpness
uniform int uUpscaleMode;      // 0=FSR1, 1=SGSR1, 2=LocalSR, 3=Off
uniform float uDim;            // 1.0 = starry home (lights on), 0.14 = dark cinema (lights off)
uniform int uEnableDistort;
uniform int uCv10Rotate;       // 1 = CV10 dual-panel hardware rotation (driver_huaweiVR.dll 0x6164/0x617e)
uniform int uHasSecondaryWin;  // 1 when a non-direct secondary window is rendered in Eye FBO
uniform int uHasEyeFg;         // 1 when secondary window, 3D controller model, or laser ray is drawn in Eye FBO
uniform mat3 uTimewarpMat;     // Late-latch ATW rotation matrix: headQ_render^-1 * headQ_warp

// Direct Single-Pass Compositor Layer 1: Primary Content Screen (Phone Cast / 3D Cinema / PC)
uniform int uDirectSlot; // -1 = inactive, 0 = phone, 1 = cinema, 2 = PC
uniform highp sampler2D uEasuTex;
uniform int uEasuActive;
uniform highp sampler2D uScreenDepth;
uniform vec4 uDepthParams; // half disparity, convergence, model content scale.xy
uniform float uDepthInset;
uniform mat4 uDirectTexMat;
uniform vec2 uDirectTexSize;   // Actual source texture dimensions (e.g. 3040x1904, 1920x1080)
uniform vec3 uDirectEyeOrigL;  // Left eye origin in window local space
uniform vec3 uDirectEyeOrigR;  // Right eye origin in window local space
uniform mat3 uDirectRayRot;    // View-space ray (at headQ_warp) -> window local space
uniform vec4 uDirectGeom;      // (width, height, curvature, radiusR)
uniform int uDirectStereoMode; // 0=2D, 1=HalfSBS, 2=FullSBS, 3=HalfOU, 4=FullOU
uniform int uDirectSwapEyes;
uniform vec4 uDirectUvCrop;    // (offX, offY, scaleX, scaleY)
uniform vec3 uDirectHover;     // (reticleAlpha 0..1, hitU, hitV)
uniform float uDirectGrabbed;  // 1.0 when grabbed/dragged by 6DoF controller ray
uniform int uCinemaOverlayState; // Cinema-only (uDirectSlot==1): 0=none, 1=paused play icon, 2=buffering spinner
uniform float uTime;           // Seconds for buffering spinner animation

// Direct Single-Pass Compositor Layer 1.5: Dedicated Cinema-Following Subtitle Layer (2048x384 2x Retina)
uniform int uSubActive;
uniform samplerExternalOES uSubTex;
uniform mat4 uSubTexMat;
uniform vec2 uSubTexSize;
uniform vec3 uSubEyeOrigL;
uniform vec3 uSubEyeOrigR;
uniform mat3 uSubRayRot;
uniform vec4 uSubGeom;         // (width, height, curvature, radiusR)

// Direct Single-Pass Compositor Layer 2: Native Floating VR HUD (bypasses Eye FBO double-resampling!)
uniform int uHudActive;
uniform samplerExternalOES uHudTex;
uniform mat4 uHudTexMat;
uniform vec2 uHudTexSize;      // Actual HUD Canvas dimensions (3200x1440 2x Retina)
uniform vec3 uHudEyeOrigL;
uniform vec3 uHudEyeOrigR;
uniform mat3 uHudRayRot;
uniform vec4 uHudGeom;         // (width, height, curvature, radiusR)
uniform vec3 uHudHover;        // (reticleAlpha 0..1, hitU, hitV)
uniform float uHudGrabbed;     // 1.0 when dragging HUD in 3D space
uniform vec4 uHudActiveBounds; // (uMin, vMin, uMax, vMax) bounding visible HUD widgets/subtitles/toast

// Exact SDF for a right-pointing equilateral triangle centered at origin (matches idle kWinFrag play icon)
float sdRightTriangle(vec2 p, float r) {
    const float k = sqrt(3.0);
    vec2 q = vec2(-p.y, p.x);
    q.x = abs(q.x) - r;
    q.y = q.y + r / k;
    if (q.x + k * q.y > 0.0) q = vec2(q.x - k * q.y, -k * q.x - q.y) * 0.5;
    q.x -= clamp(q.x, -2.0 * r, 0.0);
    return -length(q) * sign(q.y);
}

// Exact 6-term CV10 Pancake radial polynomial:
// k0=0.9989, k1=0.3699, k2=-0.4853, k3=2.3060, k4=-3.2770, k5=1.6040
float cv10Poly(float x) {
    return ((((1.6040 * x - 3.2770) * x + 2.3060) * x - 0.4853) * x + 0.3699) * x + 0.9989;
}

// Compute exact view-space optical ray (tanX, tanY, -1) for a physical CV10 panel point
vec3 cv10RayChannel(float px, float py, float r2, float r2Scale, float focal) {
    float s = cv10Poly(r2 / r2Scale) / focal;
    return vec3(px * s, py * s, -1.0);
}

// Project view-space ray (at headQ_warp) into rendered eye FBO UV via ATW matrix
vec2 rayToEyeUv(vec3 viewRay) {
    const float kHalfInvTan = 0.4581656; // 0.5 / tan(47.5 deg)
    vec3 wRay = uTimewarpMat * viewRay;
    if (wRay.z >= -0.01) return vec2(-1.0);
    return (wRay.xy / (-wRay.z)) * kHalfInvTan + 0.5;
}

// Exact analytical ray-window intersection in window local space (shared by Main Screen & Direct HUD).
// Checks both cylinder roots so 6DoF walk-in past cylinder center never clips.
// pad > 0 extends the accepted UV range beyond [0,1] (used so the Direct screen can draw external handles OUTSIDE its edge).
vec2 intersectLayerRay(vec3 viewRay, vec3 eyeOrig, mat3 rayRot, vec4 geom, vec2 pad, out bool hit) {
    hit = false;
    vec3 d = normalize(rayRot * viewRay);
    vec3 o = eyeOrig;
    float w = geom.x;
    float h = geom.y;
    float curv = geom.z;
    float R = geom.w;

    vec2 uv = vec2(-1.0);
    if (curv < 0.02) {
        if (abs(d.z) < 1e-6) return uv;
        float t = -o.z / d.z;
        if (t <= 0.05) return uv;
        vec3 p = o + d * t;
        uv = vec2(p.x / w + 0.5, 0.5 - p.y / h);
        if (uv.x >= -pad.x && uv.x <= 1.0 + pad.x && uv.y >= -pad.y && uv.y <= 1.0 + pad.y) {
            hit = true;
        }
        return uv;
    } else {
        float oz = o.z - R;
        float a = d.x * d.x + d.z * d.z;
        float b = 2.0 * (o.x * d.x + oz * d.z);
        float c = o.x * o.x + oz * oz - R * R;
        float disc = b * b - 4.0 * a * c;
        if (a < 1e-8 || disc < 0.0) return uv;
        float sq = sqrt(disc);
        float t0 = (-b - sq) / (2.0 * a);
        float t1 = (-b + sq) / (2.0 * a);
        float bestT = -1.0;
        for (int k = 0; k < 2; ++k) {
            float tk = (k == 0) ? t0 : t1;
            if (tk <= 0.05) continue;
            vec3 p = o + d * tk;
            float theta = atan(p.x, R - p.z);
            vec2 cand = vec2((theta * R) / w + 0.5, 0.5 - p.y / h);
            if (cand.x >= -pad.x && cand.x <= 1.0 + pad.x && cand.y >= -pad.y && cand.y <= 1.0 + pad.y) {
                if (bestT < 0.0 || tk < bestT) {
                    bestT = tk;
                    uv = cand;
                    hit = true;
                }
            }
        }
        return uv;
    }
}

vec2 depthFrameUv(vec2 uv) {
    return uv * (1.0 - 2.0 * uDepthInset) + uDepthInset;
}

float screenNearness(float x, float y) {
    vec2 coord = (vec2(x, y) - 0.5) * uDepthParams.zw + 0.5;
    return textureLod(uScreenDepth, coord, 0.0).r;
}

// Invert the horizontal projection on the main screen. Keep the reticle,
// HUD, geometry and chromatic ray separation in display space.
float screenShift(vec2 uv, int eye) {
    float shift = (eye == 0 ? 1.0 : -1.0) * uDepthParams.x;
    float base = uv.x + shift * uDepthParams.y;
    float lo = min(base, base - shift), hi = max(base, base - shift);
    for (int i = 0; i < 6; ++i) {
        float x = 0.5 * (lo + hi);
        if (x + shift * screenNearness(x, uv.y) < base) lo = x;
        else hi = x;
    }
    return base - shift * screenNearness(0.5 * (lo + hi), uv.y) - uv.x;
}

vec2 directStereoUv(vec2 uv, int eyeIdx) {
    int effEye = (uDirectSwapEyes != 0) ? (1 - eyeIdx) : eyeIdx;
    vec2 s = uv;
    if (uDirectStereoMode == 1 || uDirectStereoMode == 2) {
        float trim = 2.0 / (uDirectTexSize.x * uDirectUvCrop.z);
        s.x = mix(trim, 0.5-trim, uv.x) + 0.5 * float(effEye);
    } else if (uDirectStereoMode == 3 || uDirectStereoMode == 4) {
        float trim = 2.0 / (uDirectTexSize.y * uDirectUvCrop.w);
        s.y = mix(trim, 0.5-trim, uv.y) + 0.5 * float(effEye);
    }
    return s;
}

vec2 directStereoTransform(vec2 uv, int eyeIdx) {
    vec2 s = directStereoUv(uv, eyeIdx);
    if (uEasuActive != 0) return s; // EASU already applied crop and SurfaceTexture matrix.
    // Crop into active video rect (e.g., 16:9 inside 16:10 Y700 or 20:9 phone) BEFORE sampling OES!
    s = uDirectUvCrop.xy + s * uDirectUvCrop.zw;
    vec4 t = uDirectTexMat * vec4(s.x, 1.0 - s.y, 0.0, 1.0);
    return t.xy;
}

vec2 directSize() {
    return uEasuActive != 0 ? vec2(textureSize(uEasuTex, 0)) : uDirectTexSize;
}

vec3 directLoad(vec2 uv) {
    if (uEasuActive != 0) return texture(uEasuTex, uv).rgb;
    return texture(uDirectTex, uv).rgb;
}

// Compute exact safe texture UV bounds for the active eye (prevents 3D SBS/OU seam bleed on RGSS/RCAS taps!)
void directSubEyeBounds(int eyeIdx, out vec2 uvMin, out vec2 uvMax) {
    vec2 c0 = directStereoTransform(vec2(0.0, 0.0), eyeIdx);
    vec2 c1 = directStereoTransform(vec2(1.0, 1.0), eyeIdx);
    vec2 lo = min(c0, c1);
    vec2 hi = max(c0, c1);
    vec2 halfTexel = 0.5 / directSize();
    uvMin = clamp(lo + halfTexel, vec2(0.0), vec2(1.0));
    uvMax = clamp(hi - halfTexel, uvMin, vec2(1.0));
}

// Approximate sRGB <-> Linear helpers for cleaner anti-aliased white-on-dark text edges
vec3 toLin(vec3 c) { return c * c; }
vec3 toSrgb(vec3 c) { return sqrt(max(c, vec3(0.0))); }

// Direct-layer logical source UV -> OES sampler fetch (with optional 360-deg longitude wrap)
#if WARP_ENABLE_SPHERE
vec3 directOesLogical(vec2 uv, vec2 lower, vec2 upper, bool wrapX) {
    if (wrapX) {
        float span = max(1e-4, upper.x - lower.x);
        uv.x = lower.x + mod(uv.x - lower.x, span);
    }
    vec2 halfPx = 0.5 / max(uDirectTexSize, vec2(1.0));
    vec2 c = clamp(uv, lower + halfPx, upper - halfPx);
    vec2 st = (uDirectTexMat * vec4(c.x, 1.0 - c.y, 0.0, 1.0)).xy;
    return texture(uDirectTex, st).rgb;
}

// Analytical ray -> spherical UV for Single-Pass Spherical Direct Layer ("Spherical Pro-HD"):
// Covers all 12 spherical modes (VR180, VR360, Fisheye180, EAC360 + Mono/SBS/OU) with zero Eye FBO resampling!
vec2 sphereRayToUv(vec3 viewRay, int stereoMode, float vFov,
                   out vec2 cellMin, out vec2 cellMax, out float rimAA, out bool hit) {
    const float kPi = 3.14159265359;
    vec3 dir = normalize(uDirectRayRot * viewRay);
    cellMin = vec2(0.0);
    cellMax = vec2(1.0);
    rimAA = 1.0;
    hit = true;

    if (stereoMode >= 11 && stereoMode <= 13) {
        // 180-deg Equidistant Fisheye
        float rho = length(dir.xy);
        float theta = atan(rho, -dir.z);
        float r = theta / (0.5 * kPi);
        if (r > 1.004) {
            hit = false;
            rimAA = 0.0;
            return vec2(0.5);
        }
        rimAA = smoothstep(1.004, 0.996, r);
        vec2 d2 = (rho > 1e-5) ? (vec2(dir.x, -dir.y) / rho) : vec2(0.0);
        return clamp(vec2(0.5) + d2 * (min(r, 1.0) * 0.5), 0.0, 1.0);
    } else if (stereoMode >= 14 && stereoMode <= 16) {
        // YouTube 3x2 Equi-Angular Cubemap (EAC 360)
        vec3 ad = abs(dir);
        float col = 1.0, row = 0.0, fu = 0.0, fv = 0.0;
        if (ad.z >= ad.x && ad.z >= ad.y) {
            if (dir.z <= 0.0) {
                col = 1.0; row = 0.0; fu = dir.x / (-dir.z); fv = -dir.y / (-dir.z);
            } else {
                col = 1.0; row = 1.0; fu = dir.y / dir.z; fv = -dir.x / dir.z;
            }
        } else if (ad.x >= ad.y) {
            if (dir.x <= 0.0) {
                col = 0.0; row = 0.0; fu = -dir.z / (-dir.x); fv = -dir.y / (-dir.x);
            } else {
                col = 2.0; row = 0.0; fu = dir.z / dir.x; fv = -dir.y / dir.x;
            }
        } else {
            if (dir.y >= 0.0) {
                col = 2.0; row = 1.0; fu = -dir.z / dir.y; fv = -dir.x / dir.y;
            } else {
                col = 0.0; row = 1.0; fu = dir.z / (-dir.y); fv = -dir.x / (-dir.y);
            }
        }
        vec2 face = vec2(atan(fu), atan(fv)) * (2.0 / kPi) + 0.5;
        cellMin = vec2(col, row) / vec2(3.0, 2.0);
        cellMax = cellMin + vec2(1.0 / 3.0, 0.5);
        vec2 uv = mix(cellMin, cellMax, face);
        if (stereoMode == 15) {
            uv = vec2(uv.y, 1.0 - uv.x);
            vec2 oldMin = cellMin;
            cellMin = vec2(cellMin.y, 1.0 - cellMax.x);
            cellMax = vec2(cellMax.y, 1.0 - oldMin.x);
        }
        return uv;
    }

    float lon = atan(dir.x, -dir.z);
    float lat = asin(clamp(dir.y, -1.0, 1.0));
    if (stereoMode == 5 || stereoMode == 8 || stereoMode == 9) {
        // 180-deg Equirectangular (supports custom rectangular verticalFov via uDirectGeom.w)
        float safeVFov = max(vFov, 0.1);
        float margin = min(0.5 * kPi - abs(lon), 0.5 * safeVFov - abs(lat));
        if (margin < -0.004) {
            hit = false;
            rimAA = 0.0;
            return vec2(0.5);
        }
        rimAA = smoothstep(-0.004, 0.004, margin);
        return clamp(vec2(lon / kPi + 0.5, 0.5 - lat / safeVFov), 0.0, 1.0);
    }

    // 360-deg Equirectangular (stereoMode == 6, 7, 10)
    return vec2(fract(lon / (2.0 * kPi) + 0.5), clamp(0.5 - lat / kPi, 0.0, 1.0));
}

// Map spherical UV in [0..1] into sub-eye cropped source UV + safe lower/upper bounds
vec2 sphereApplyStereo(vec2 uv, vec2 cellMin, vec2 cellMax, int stereoMode, int eyeIdx,
                       out vec2 lower, out vec2 upper) {
    int effEye = (uDirectSwapEyes != 0) ? (1 - eyeIdx) : eyeIdx;
    vec2 region = vec2(1.0);
    if (stereoMode == 5 || stereoMode == 10 || stereoMode == 12 || stereoMode == 15) {
        region.x = 0.5;
    } else if (stereoMode == 7 || stereoMode == 9 || stereoMode == 13 || stereoMode == 16) {
        region.y = 0.5;
    }
    vec2 origin = uDirectUvCrop.xy + float(effEye) * (1.0 - region) * uDirectUvCrop.zw;
    vec2 extent = region * uDirectUvCrop.zw;
    vec2 inset = (stereoMode >= 14 ? vec2(2.0) : 4.0 * (1.0 - region)) / max(uDirectTexSize, vec2(1.0));
    lower = origin + cellMin * extent + inset;
    upper = origin + cellMax * extent - inset;
    if (stereoMode >= 14) return clamp(origin + uv * extent, lower, upper);
    return mix(lower, upper, uv);
}
#endif

// Shared luma-only RCAS detail helper (preserves Pancake RGB ray separation without chroma fringing;
// cinema/PC/sphere keep full AMD FSR 1.0 RCAS punch, while phone cast uses a gentler text halo ceiling)
vec3 applyLumaRcas(vec3 rgb, vec3 base, vec3 n, vec3 w, vec3 e, vec3 s,
                   float strength, float texelsPerPx, bool isPhone) {
    float effStrength = strength * rcasMinificationGain(texelsPerPx);
    if (effStrength <= 0.005) return rgb;
    const vec3 kLuma = vec3(0.299, 0.587, 0.114);
    float lC = dot(base, kLuma);
    float lN = dot(n, kLuma), lW = dot(w, kLuma), lE = dot(e, kLuma), lS = dot(s, kLuma);
    effStrength *= rcasOscillationDamp(lC, lN, lW, lE, lS, texelsPerPx);
    if (effStrength <= 0.005) return rgb;
    vec3 sharp = rcas(base, n, w, e, s, effStrength);
    float detail = dot(sharp - base, kLuma);
    vec3 lo = min(base, min(min(n, s), min(w, e)));
    vec3 hi = max(base, max(max(n, s), max(w, e)));
    float span = dot(hi - lo, kLuma);
    detail *= smoothstep(1.0 / 255.0, 2.5 / 255.0, span);
    if (isPhone) {
        float limit = mix(24.0, 14.0, smoothstep(0.10, 0.45, span)) / 255.0;
        float ratio = detail / limit;
        detail = detail * inversesqrt(1.0 + ratio * ratio);
    } else {
        float limit = 44.0 / 255.0;
        float ratio = detail / limit;
        detail = detail * inversesqrt(1.0 + ratio * ratio);
    }
    return clamp(rgb + vec3(detail), 0.0, 1.0);
}

vec3 sampleEye(sampler2D tex, vec2 eyeUv, float sideSign, int eyeIdx) {
    // Huawei CV10 physical LCD mounting (verified from driver_huaweiVR.dll ComputeDistortion @0x6130):
    // Left eye panel:  texUv = (eyeUv.y, 1.0 - eyeUv.x)
    // Right eye panel: texUv = (1.0 - eyeUv.y, eyeUv.x)
    vec2 logicalUv = eyeUv;
    if (uCv10Rotate != 0) {
        logicalUv = (sideSign < 0.0)
            ? vec2(eyeUv.y, 1.0 - eyeUv.x)
            : vec2(1.0 - eyeUv.y, eyeUv.x);
    }

    vec3 rayR, rayG, rayB;
    float edgeFade = 1.0;

    if (uEnableDistort == 0) {
        const float kTanHalfFov = 1.0913084;
        vec2 ndc = (vec2(logicalUv.x + sideSign * uCenterShift * 0.5, logicalUv.y) - 0.5) * 2.0;
        rayG = vec3(ndc.x * kTanHalfFov, ndc.y * kTanHalfFov, -1.0);
        rayR = rayG;
        rayB = rayG;
    } else {
        // Physical position on 38.4mm x 38.4mm CV10 Fast-LCD panel (meters from optical center)
        const float kPanelW = 0.0384;
        float px = (logicalUv.x - 0.5 + sideSign * uCenterShift * 0.5) * kPanelW
                 + (sideSign < 0.0 ? 0.000024 : 0.0);
        float py = (logicalUv.y - 0.5) * kPanelW
                 + (sideSign > 0.0 ? -0.000024 : 0.0);
        float r2 = px * px + py * py;

        // Outside physical circular lens aperture (r > ~21.0mm): clip cleanly before high-order poly diverges
        if (r2 > 0.000440) {
            return vec3(0.0);
        }

        // Per-channel exact r2_scale and focal length (R / G / B) for zero chromatic aberration & zero pupil swim
        rayR = cv10RayChannel(px, py, r2, 0.00032652487, 0.027403153);
        rayG = cv10RayChannel(px, py, r2, 0.00032400000, 0.027297000);
        rayB = cv10RayChannel(px, py, r2, 0.00031933689, 0.027099855);
    }

    vec2 uvR = rayToEyeUv(rayR);
    vec2 uvG = rayToEyeUv(rayG);
    vec2 uvB = rayToEyeUv(rayB);

    if (uvG.x < 0.0 || uvG.x > 1.0 || uvG.y < 0.0 || uvG.y > 1.0) {
        return vec3(0.0);
    }

    if (uEnableDistort != 0) {
        edgeFade = smoothstep(0.0, 0.02, min(min(uvG.x, 1.0 - uvG.x), min(uvG.y, 1.0 - uvG.y)));
    }

    // 1. Direct Single-Pass Compositor Layer 1 (Primary Content Screen) evaluated FIRST so
    //    opaque cinema/app interior pixels skip all Eye FBO texture fetches when uHasEyeFg == 0!
    //    (dFdx/dFdy remain strictly in uniform control flow inside if (uDirectSlot >= 0).)
    bool hitG = false;
    vec2 dUvG = vec2(-1.0);
    float directEdgeAA = 0.0;
    vec3 directRgb = vec3(0.0);
    float aspect = 1.0;
    vec2 sp = vec2(0.0);
    vec2 hb = vec2(0.5);
    float sd = 1.0;
    float isResizeGrab = 0.0;
    int hovCorner = -1;
    bool hovCornerDirect = false;
    bool hovBottomBar = false;
    bool hovBottomBarDirect = false;
    bool hovTopBar = false;
    bool hovTopBarDirect = false;
    bool isMoveGrab = false;
    float roomLight = smoothstep(0.18, 0.75, uDim);

#if WARP_ENABLE_SPHERE
    if (uDirectSlot >= 0) {
        // Single-Pass Spherical Direct Layer ("Spherical Pro-HD"):
        // Directly intersects CV10 optical R/G/B rays with the VR180/VR360/Fisheye/EAC sphere
        // at late-latched headQ_warp — eliminating Eye FBO 2x resampling and mesh tessellation!
        vec2 cMinG, cMaxG;
        float rimG = 1.0;
        vec2 rawUvG = sphereRayToUv(rayG, uDirectStereoMode, uDirectGeom.w, cMinG, cMaxG, rimG, hitG);
        vec2 sLower, sUpper;
        vec2 sUvG = sphereApplyStereo(rawUvG, cMinG, cMaxG, uDirectStereoMode, eyeIdx, sLower, sUpper);
        bool wrapX = (uDirectStereoMode == 6 || uDirectStereoMode == 7 || uDirectStereoMode == 10);

        // Compute seam-free screen-space derivatives in uniform control flow
        vec2 rawDx = dFdx(rawUvG);
        vec2 rawDy = dFdy(rawUvG);
        if (wrapX) {
            rawDx.x = fract(rawDx.x + 0.5) - 0.5;
            rawDy.x = fract(rawDy.x + 0.5) - 0.5;
        }
        rawDx = clamp(rawDx, vec2(-0.04), vec2(0.04));
        rawDy = clamp(rawDy, vec2(-0.04), vec2(0.04));
        vec2 uvScale = (uDirectStereoMode == 15)
            ? (sUpper - sLower) * vec2(2.0, 3.0)
            : ((uDirectStereoMode >= 14) ? (sUpper - sLower) * vec2(3.0, 2.0) : (sUpper - sLower));
        vec2 sdx = rawDx * uvScale;
        vec2 sdy = rawDy * uvScale;
        vec2 srcFootprint = max(abs(sdx), abs(sdy)) * uDirectTexSize;
        float texelsPerPx = max(srcFootprint.x, srcFootprint.y);

        if (hitG) {
            directEdgeAA = rimG;
            vec2 cMinR, cMaxR, cMinB, cMaxB;
            float rimR = 1.0, rimB = 1.0;
            bool hitR = false, hitB = false;
            vec2 rawUvR = sphereRayToUv(rayR, uDirectStereoMode, uDirectGeom.w, cMinR, cMaxR, rimR, hitR);
            vec2 rawUvB = sphereRayToUv(rayB, uDirectStereoMode, uDirectGeom.w, cMinB, cMaxB, rimB, hitB);
            vec2 loR, hiR, loB, hiB;
            vec2 sUvR = hitR ? sphereApplyStereo(rawUvR, cMinR, cMaxR, uDirectStereoMode, eyeIdx, loR, hiR) : sUvG;
            vec2 sUvB = hitB ? sphereApplyStereo(rawUvB, cMinB, cMaxB, uDirectStereoMode, eyeIdx, loB, hiB) : sUvG;

            bool magnifying = (texelsPerPx < 1.0);
            bool anyMagnifying = (min(srcFootprint.x, srcFootprint.y) < 1.0);
            vec3 base;
            float rCh, bCh;
            bool usedSgsr = false;

#if WARP_ENABLE_SGSR
            if (anyMagnifying && uUpscaleMode == 1) {
                // Single-pass SGSR 1.0 (directional Lanczos2 + negative-lobe luma sharpening)
                base = sgsr1Direct(sUvG, sLower, sUpper, uDirectTexSize, uDirectTexMat, wrapX, uSharpness);
                usedSgsr = true;
            }
#else
            if (anyMagnifying && (uUpscaleMode == 0 || uUpscaleMode == 2) && uSharpness > 0.0) {
                // Single-pass FSR 1.0 EASU directly on native full-res OES texture
                base = easuDirect(sUvG, sLower, sUpper, uDirectTexSize, uDirectTexMat, wrapX);
            }
#endif
            else if (!magnifying) {
                // Minification (e.g. 8K VR180 or polar compression): 4-tap linear-space RGSS on native OES
                vec2 o1 =  0.375 * sdx + 0.125 * sdy;
                vec2 o2 = -0.125 * sdx + 0.375 * sdy;
                float rgssBlend = smoothstep(0.95, 1.75, texelsPerPx);
                vec3 c0 = directOesLogical(sUvG, sLower, sUpper, wrapX);
                if (rgssBlend > 0.02) {
                    vec3 c1 = directOesLogical(sUvG + o1, sLower, sUpper, wrapX);
                    vec3 c2 = directOesLogical(sUvG - o1, sLower, sUpper, wrapX);
                    vec3 c3 = directOesLogical(sUvG + o2, sLower, sUpper, wrapX);
                    vec3 c4 = directOesLogical(sUvG - o2, sLower, sUpper, wrapX);
                    base = mix(c0, toSrgb((toLin(c1) + toLin(c2) + toLin(c3) + toLin(c4)) * 0.25), rgssBlend);
                } else {
                    base = c0;
                }
            } else {
                base = directOesLogical(sUvG, sLower, sUpper, wrapX);
            }

            // Per-channel Pancake RGB chromatic dispersion correction (2 extra taps instead of 3x upscaling!)
            vec3 rawG = directOesLogical(sUvG, sLower, sUpper, wrapX);
            float rRaw = directOesLogical(sUvR, hitR ? loR : sLower, hitR ? hiR : sUpper, wrapX).r;
            float bRaw = directOesLogical(sUvB, hitB ? loB : sLower, hitB ? hiB : sUpper, wrapX).b;
            rCh = clamp(base.r + (rRaw - rawG.r), 0.0, 1.0);
            bCh = clamp(base.b + (bRaw - rawG.b), 0.0, 1.0);
            directRgb = vec3(rCh, base.g, bCh);
            vec3 preSrBase = base;
            float srApplied = 0.0;

#if WARP_ENABLE_LOCAL_SR
            // LocalSR (24-ReLU subpixel MLP): runs BEFORE RCAS so neural reconstruction never fights RCAS!
            if (uUpscaleMode == 2 || uLocalSr) {
                float detail = srDetail(uDirectTexMat, uDirectTexSize, sUvG, sLower, sUpper,
                    wrapX, false, false, srcFootprint, rayG.xy, preSrBase);
                directRgb = clamp(directRgb + detail, 0.0, 1.0);
                srApplied = abs(detail);
            }
#endif

            // Post-upscale sharpening (SGSR directional edge-normal sharpen in minification; FSR/LocalSR luma RCAS)
            if (uSharpness > 0.0 && !usedSgsr && uUpscaleMode != 3) {
                vec3 n = directOesLogical(sUvG - sdy, sLower, sUpper, wrapX);
                vec3 w = directOesLogical(sUvG - sdx, sLower, sUpper, wrapX);
                vec3 e = directOesLogical(sUvG + sdx, sLower, sUpper, wrapX);
                vec3 s = directOesLogical(sUvG + sdy, sLower, sUpper, wrapX);
#if WARP_ENABLE_SGSR
                if (uUpscaleMode == 1) {
                    directRgb = applySgsrMinifySharpen(directRgb, preSrBase, n, w, e, s, uSharpness, texelsPerPx, false);
                }
#else
                float rcasCap = (uUpscaleMode == 2 && srApplied > 0.004) ? 0.72 : 1.0;
                directRgb = applyLumaRcas(directRgb, preSrBase, n, w, e, s, uSharpness * rcasCap, texelsPerPx, false);
#endif
            }
        }
    }
#else
    if (uDirectSlot >= 0) {
        vec3 eyeOrig = (eyeIdx == 0) ? uDirectEyeOrigL : uDirectEyeOrigR;
        float directAspect = uDirectGeom.x / max(0.001, uDirectGeom.y);
        vec2 kDirectPad = vec2(0.125 / max(0.45, directAspect), 0.125);
        dUvG = intersectLayerRay(rayG, eyeOrig, uDirectRayRot, uDirectGeom, kDirectPad, hitG);

        // Compute screen-space derivative in uniform control flow before branching
        // Inset only the source image. Geometry, handles and HUD keep their UVs.
        vec2 framedG = depthFrameUv(dUvG);
        vec2 tG = directStereoTransform(clamp(framedG, 0.0, 1.0), eyeIdx);
        vec2 dx = clamp(dFdx(tG), vec2(-0.02), vec2(0.02));
        vec2 dy = clamp(dFdy(tG), vec2(-0.02), vec2(0.02));

        vec2 logicalG = directStereoUv(clamp(framedG, 0.0, 1.0), eyeIdx);
        vec2 srFootprint = max(abs(dFdx(logicalG * uDirectUvCrop.zw * uDirectTexSize)),
                               abs(dFdy(logicalG * uDirectUvCrop.zw * uDirectTexSize)));

        if (hitG) {
            bool hitR = false, hitB = false;
            vec2 dUvR = intersectLayerRay(rayR, eyeOrig, uDirectRayRot, uDirectGeom, kDirectPad, hitR);
            vec2 dUvB = intersectLayerRay(rayB, eyeOrig, uDirectRayRot, uDirectGeom, kDirectPad, hitB);

            vec2 uvMin, uvMax;
            directSubEyeBounds(eyeIdx, uvMin, uvMax);
            vec2 offset = vec2(0.0);
            if (uDepthParams.x > 0.0) {
                offset.x = screenShift(framedG, eyeIdx);
                tG = directStereoTransform(clamp(framedG + offset, 0.0, 1.0), eyeIdx);
            }

            // Exact source texel footprint per physical CV10 LCD pixel
            vec2 srcFootprint = max(abs(dx), abs(dy)) * directSize();
            float texelsPerPx = max(srcFootprint.x, srcFootprint.y);
            float origTexelsPerPx = max(srFootprint.x, srFootprint.y);

            // Prevent 3D SBS/OU mipmap seam bleed across Left/Right or Top/Bottom boundary
            if (uEasuActive == 2 && uDirectStereoMode >= 1 && uDirectStereoMode <= 4) {
                vec2 mipPad = vec2(clamp(texelsPerPx, 0.5, 16.0)) / directSize();
                if (uDirectStereoMode == 1 || uDirectStereoMode == 2) {
                    uvMin.x = min(uvMax.x, uvMin.x + mipPad.x);
                    uvMax.x = max(uvMin.x, uvMax.x - mipPad.x);
                } else {
                    uvMin.y = min(uvMax.y, uvMin.y + mipPad.y);
                    uvMax.y = max(uvMin.y, uvMax.y - mipPad.y);
                }
            }

            vec2 tGc = clamp(tG, uvMin, uvMax);
            vec2 tR = clamp(directStereoTransform(clamp(depthFrameUv(hitR ? dUvR : dUvG) + offset, 0.0, 1.0), eyeIdx), uvMin, uvMax);
            vec2 tB = clamp(directStereoTransform(clamp(depthFrameUv(hitB ? dUvB : dUvG) + offset, 0.0, 1.0), eyeIdx), uvMin, uvMax);

            bool useHardwareMip = (uEasuActive == 2);
            // -0.62 LOD bias (0.65x gradient) with linear-light mip levels keeps edges bright & fringe-free
            vec2 mipDx = dx * 0.65;
            vec2 mipDy = dy * 0.65;

            // Fade in the fallback RGSS filter near 1:1 when not using hardware mipmaps
            float rgssBlend = smoothstep(0.95, 1.75, texelsPerPx);
            bool needRgss = (!useHardwareMip) && (rgssBlend > 0.02);

            bool phone = uDirectSlot == 0 && uEasuActive != 1;
            bool usedSgsr = false;
            bool anyMagnifying = (min(srFootprint.x, srFootprint.y) < 1.0);
            vec3 base;
            float r, b;

            vec2 logicalSample = uDirectUvCrop.xy + directStereoUv(clamp(framedG + offset, 0.0, 1.0), eyeIdx) * uDirectUvCrop.zw;
            vec2 eyeLo = uDirectUvCrop.xy + directStereoUv(vec2(0.0), eyeIdx) * uDirectUvCrop.zw;
            vec2 eyeHi = uDirectUvCrop.xy + directStereoUv(vec2(1.0), eyeIdx) * uDirectUvCrop.zw;

#if WARP_ENABLE_SGSR
            // Single-pass SGSR 1.0 whenever ANY axis magnifies (720p, Half-SBS/OU 1080p, zoomed 1080p)
            if (uUpscaleMode == 1 && anyMagnifying && uEasuActive == 0) {
                base = sgsr1Direct(logicalSample, eyeLo, eyeHi, uDirectTexSize, uDirectTexMat, false, uSharpness);
                vec3 rawG = directLoad(tGc);
                r = clamp(base.r + (directLoad(tR).r - rawG.r), 0.0, 1.0);
                b = clamp(base.b + (directLoad(tB).b - rawG.b), 0.0, 1.0);
                usedSgsr = true;
            }
            else
#endif
            if (useHardwareMip) {
                base = textureGrad(uEasuTex, tGc, mipDx, mipDy).rgb;
                r = textureGrad(uEasuTex, tR, mipDx, mipDy).r;
                b = textureGrad(uEasuTex, tB, mipDx, mipDy).b;
            } else if (phone && needRgss) {
                // Fallback 4-tap RGSS if hardware mipmap FBO is unavailable
                vec2 span = smoothstep(vec2(0.95), vec2(1.75), srcFootprint)
                          * mix(vec2(0.96), vec2(1.04), smoothstep(vec2(1.75), vec2(2.75), srcFootprint));
                vec2 a = (0.375 * dx + 0.125 * dy) * span;
                vec2 d = (-0.125 * dx + 0.375 * dy) * span;
                vec3 p0 = directLoad(clamp(tGc+a, uvMin, uvMax));
                vec3 p1 = directLoad(clamp(tGc-a, uvMin, uvMax));
                vec3 p2 = directLoad(clamp(tGc+d, uvMin, uvMax));
                vec3 p3 = directLoad(clamp(tGc-d, uvMin, uvMax));
                base = toSrgb((toLin(p0)+toLin(p1)+toLin(p2)+toLin(p3))*0.25);
                vec4 red = vec4(directLoad(clamp(tR+a, uvMin, uvMax)).r,
                                directLoad(clamp(tR-a, uvMin, uvMax)).r,
                                directLoad(clamp(tR+d, uvMin, uvMax)).r,
                                directLoad(clamp(tR-d, uvMin, uvMax)).r);
                vec4 blue = vec4(directLoad(clamp(tB+a, uvMin, uvMax)).b,
                                 directLoad(clamp(tB-a, uvMin, uvMax)).b,
                                 directLoad(clamp(tB+d, uvMin, uvMax)).b,
                                 directLoad(clamp(tB-d, uvMin, uvMax)).b);
                r = sqrt(dot(red,red)*0.25);
                b = sqrt(dot(blue,blue)*0.25);
            } else {
                base = directLoad(tGc);
                r = directLoad(tR).r;
                b = directLoad(tB).b;
                if (needRgss) {
                    vec2 o1 =  0.375 * dx + 0.125 * dy;
                    vec2 o2 = -0.125 * dx + 0.375 * dy;
                    vec3 c1 = directLoad(clamp(tGc + o1, uvMin, uvMax));
                    vec3 c3 = directLoad(clamp(tGc - o1, uvMin, uvMax));
                    float r1 = directLoad(clamp(tR + o1*0.65, uvMin, uvMax)).r;
                    float r2 = directLoad(clamp(tR - o1*0.65, uvMin, uvMax)).r;
                    float b1 = directLoad(clamp(tB + o2*0.65, uvMin, uvMax)).b;
                    float b2 = directLoad(clamp(tB - o2*0.65, uvMin, uvMax)).b;
                    vec3 c2 = directLoad(clamp(tGc + o2, uvMin, uvMax));
                    vec3 c4 = directLoad(clamp(tGc - o2, uvMin, uvMax));
                    base = mix(base, toSrgb((toLin(c1)+toLin(c2)+toLin(c3)+toLin(c4))*0.25), rgssBlend);
                    r = mix(r, sqrt(0.5 * (r1*r1 + r2*r2)), rgssBlend);
                    b = mix(b, sqrt(0.5 * (b1*b1 + b2*b2)), rgssBlend);
                }
            }
            bool filterPhone = phone && needRgss;
            directRgb = vec3(r, base.g, b);
            vec3 preSrBase = base;
            float srApplied = 0.0;

#if WARP_ENABLE_LOCAL_SR
            // LocalSR (24-ReLU subpixel MLP): handles magnification (including 1-axis Half-SBS/OU),
            // phone/PC cast soft edges, and soft 1080p cinema edges cleanly BEFORE RCAS!
            if (uUpscaleMode == 2 || uLocalSr) {
                float detail = srDetail(uDirectTexMat, uDirectTexSize,
                    logicalSample, eyeLo, eyeHi,
                    false, uDirectSlot != 1, phone, srFootprint, rayG.xy, preSrBase);
                directRgb = clamp(directRgb + detail, 0.0, 1.0);
                srApplied = abs(detail);
            }
#endif

            if (uSharpness > 0.0 && !usedSgsr && uUpscaleMode != 3) {
                vec2 x = dx, y = dy;
                if (filterPhone) {
                    x = mix(dx, 0.65 * (dx - dy), rgssBlend);
                    y = mix(dy, 0.65 * (dy + dx), rgssBlend);
                }
                vec3 n, w, e, s;
                if (useHardwareMip) {
                    n = textureGrad(uEasuTex, clamp(tGc-y, uvMin, uvMax), mipDx, mipDy).rgb;
                    w = textureGrad(uEasuTex, clamp(tGc-x, uvMin, uvMax), mipDx, mipDy).rgb;
                    e = textureGrad(uEasuTex, clamp(tGc+x, uvMin, uvMax), mipDx, mipDy).rgb;
                    s = textureGrad(uEasuTex, clamp(tGc+y, uvMin, uvMax), mipDx, mipDy).rgb;
                } else {
                    n = directLoad(clamp(tGc-y, uvMin, uvMax));
                    w = directLoad(clamp(tGc-x, uvMin, uvMax));
                    e = directLoad(clamp(tGc+x, uvMin, uvMax));
                    s = directLoad(clamp(tGc+y, uvMin, uvMax));
                }
                if (filterPhone) {
                    float k = 0.5 * rgssBlend;
                    vec3 nw = toLin(n), sw = toLin(w), ne = toLin(e), se = toLin(s);
                    n = toSrgb(mix(nw, ne, k));
                    w = toSrgb(mix(sw, nw, k));
                    e = toSrgb(mix(ne, se, k));
                    s = toSrgb(mix(se, sw, k));
                }
#if WARP_ENABLE_SGSR
                if (uUpscaleMode == 1) {
                    directRgb = applySgsrMinifySharpen(directRgb, preSrBase, n, w, e, s, uSharpness, origTexelsPerPx, uDirectSlot == 0);
                }
#else
                float rcasCap = (uUpscaleMode == 2 && srApplied > 0.004) ? 0.72 : 1.0;
                directRgb = applyLumaRcas(directRgb, preSrBase, n, w, e, s, uSharpness * rcasCap, origTexelsPerPx, uDirectSlot == 0);
#endif
            }

            // Ultra-thin machined glass hairline bezel (stealth-fades when lights are off for pure OLED immersion)
            aspect = uDirectGeom.x / max(0.001, uDirectGeom.y);
            sp = (dUvG - 0.5) * vec2(aspect, 1.0);
            hb = vec2(aspect * 0.5, 0.5);

            // Cinema-only (uDirectSlot == 1) center overlay: 1 = paused play icon (matches idle style), 2 = buffering spinner
            if (uDirectSlot == 1 && uCinemaOverlayState != 0) {
                float ovScale = min(1.0, aspect * 1.05);
                if (uCinemaOverlayState == 1) {
                    vec2 tp = sp - vec2(0.010 * ovScale, 0.0);
                    float triR = 0.086 * ovScale;
                    float cornerR = 0.013 * ovScale;
                    float triSd = sdRightTriangle(tp, triR) - cornerR;
                    float triShSd = sdRightTriangle(tp - vec2(0.0, 0.011 * ovScale), triR) - cornerR;

                    float hovDist = length((uDirectHover.yz - vec2(0.5)) * vec2(aspect, 1.0));
                    float hovBoost = (uDirectHover.x > 0.01)
                        ? smoothstep(0.18, 0.06, hovDist) * clamp(uDirectHover.x, 0.0, 1.0) : 0.0;

                    // Soft dark contrast cushion behind icon so frosted triangle stays crisp on bright scenes
                    float cushion = exp(-dot(tp, tp) * (20.0 / max(0.25, ovScale * ovScale))) * 0.42;
                    directRgb *= (1.0 - cushion);

                    // Soft offset drop shadow + diffuse backlight halo (no circle/ring)
                    float backGlow = exp(-dot(tp, tp) * (42.0 / max(0.25, ovScale * ovScale))) * (0.085 + 0.075 * hovBoost);
                    directRgb += vec3(0.58, 0.72, 0.88) * backGlow;
                    float shMask = smoothstep(0.022 * ovScale, -0.002, triShSd) * 0.62;
                    directRgb = mix(directRgb, vec3(0.0), shMask);

                    // Machined frosted-platinum vertical gradient + subtle upper-left bevel highlight
                    float triMask = smoothstep(0.0022, -0.0022, triSd);
                    if (triMask > 0.001) {
                        float vGrad = clamp(0.5 - tp.y / (triR * 1.75), 0.0, 1.0);
                        vec3 triCol = mix(vec3(0.70, 0.78, 0.88), vec3(0.96, 0.98, 1.00), vGrad);
                        float bevelTop = smoothstep(-0.009 * ovScale, 0.0, triSd) * clamp(0.65 - tp.y * 5.0, 0.0, 1.0);
                        triCol += vec3(0.14, 0.16, 0.18) * bevelTop;
                        triCol = mix(triCol, vec3(1.0, 1.0, 1.0), hovBoost * 0.25);
                        directRgb = mix(directRgb, triCol, triMask * mix(0.90, 0.98, hovBoost));
                    }
                } else if (uCinemaOverlayState == 2) {
                    // Animated frosted-cyan/platinum buffering spinner
                    float spR = 0.076 * ovScale;
                    float spThick = 0.0115 * ovScale;
                    float r = length(sp);
                    float cushion = exp(-dot(sp, sp) * (24.0 / max(0.25, ovScale * ovScale))) * 0.48;
                    directRgb *= (1.0 - cushion);

                    float ringDist = abs(r - spR);
                    float ringMask = smoothstep(spThick + 0.0025, spThick - 0.0025, ringDist);
                    // Subtle full track ring
                    directRgb = mix(directRgb, vec3(0.55, 0.68, 0.82), ringMask * 0.22);

                    // Rotating 240-deg comet arc with soft head glow
                    float ang = fract((atan(sp.y, sp.x) / 6.2831853) - uTime * 0.72);
                    float arc = smoothstep(0.28, 0.97, ang) * (1.0 - smoothstep(0.97, 1.0, ang));
                    float arcGlow = exp(-ringDist * (72.0 / max(0.25, ovScale))) * arc * 0.35;
                    vec3 arcCol = mix(vec3(0.40, 0.92, 0.85), vec3(0.95, 0.98, 1.00), smoothstep(0.65, 0.98, ang));
                    directRgb += arcCol * arcGlow;
                    directRgb = mix(directRgb, arcCol, ringMask * arc * 0.96);
                }
            }
            float cr = min(0.022, min(hb.x, hb.y) * 0.16);
            vec2 q = abs(sp) - (hb - vec2(cr));
            sd = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cr;

            float anyGrab = (uDirectGrabbed > 0.5) ? 1.0 : 0.0;
            isResizeGrab = (uDirectGrabbed > 1.5) ? 1.0 : 0.0;
            float rimWidth = mix(0.0018, 0.0028, anyGrab);
            float rimMask = smoothstep(-rimWidth, -0.0005, sd) * smoothstep(0.0010, -0.0002, sd);
            float topSpec = smoothstep(0.35, 0.0, dUvG.y) * 0.22;
            vec3 idleRim = vec3(0.46, 0.54, 0.64) + vec3(0.24, 0.28, 0.34) * topSpec;
            vec3 grabRim = mix(vec3(0.55, 0.96, 0.92), vec3(0.98, 0.88, 0.52), isResizeGrab);
            float idleRimBase = mix(0.0, 0.025, smoothstep(0.01, 0.08, uDim));
            float rimStrength = mix(mix(idleRimBase, 0.24, roomLight), 0.78, anyGrab);
            directRgb = mix(directRgb, mix(idleRim, grabRim, anyGrab), rimMask * rimStrength);

            // Proximity-revealed external 4-corner & bottom drag-handle states
            float safeAsp = clamp(aspect, 0.45, 2.5);
            float hbx = safeAsp * 0.5;
            float hby = 0.5;
            float armLen = min(0.15, min(hbx, hby) * 0.48);
            if (uDirectHover.x > 0.04) {
                vec2 hsp = (uDirectHover.yz - 0.5) * vec2(safeAsp, 1.0);
                vec2 hin = vec2(hbx, hby) - abs(hsp);
                vec2 hout = max(abs(hsp) - vec2(hbx, hby), vec2(0.0));
                float houtDist = length(hout);
                if (hin.x <= armLen && hin.y <= armLen && houtDist <= 0.11) {
                    if (houtDist >= 0.002) {
                        hovCorner = (hsp.x >= 0.0 ? 1 : 0) + (hsp.y >= 0.0 ? 2 : 0);
                        hovCornerDirect = true;
                    } else if (min(hin.x, hin.y) <= 0.075) {
                        hovCorner = (hsp.x >= 0.0 ? 1 : 0) + (hsp.y >= 0.0 ? 2 : 0);
                    }
                }
            }
            float barHalfU = clamp(0.24 / safeAsp, 0.12, 0.24);
            hovBottomBarDirect = (uDirectHover.x > 0.04) && (hovCorner < 0)
                && (abs(uDirectHover.y - 0.5) <= barHalfU)
                && (uDirectHover.z >= 1.005 && uDirectHover.z <= 1.105);
            hovBottomBar = hovBottomBarDirect || ((uDirectHover.x > 0.04) && (hovCorner < 0)
                && (abs(uDirectHover.y - 0.5) <= barHalfU)
                && (uDirectHover.z >= 0.94 && uDirectHover.z <= 1.11));
            hovTopBarDirect = (uDirectHover.x > 0.04) && (hovCorner < 0)
                && (abs(uDirectHover.y - 0.5) <= barHalfU)
                && (uDirectHover.z >= -0.105 && uDirectHover.z <= -0.005);
            hovTopBar = hovTopBarDirect || ((uDirectHover.x > 0.04) && (hovCorner < 0)
                && (abs(uDirectHover.y - 0.5) <= barHalfU)
                && (uDirectHover.z >= -0.11 && uDirectHover.z <= 0.06));
            isMoveGrab = (uDirectGrabbed > 0.5 && uDirectGrabbed < 1.5);

            directEdgeAA = smoothstep(0.0018, -0.0018, sd);
        }
    }
#endif

    // 2. Sample Eye FBO ONLY when needed (skipped entirely under opaque cinema screen with no Eye foreground!)
    vec3 homeRgb = vec3(0.0);
    float fgTag = 0.0;
    bool needEyeFbo = (uHasEyeFg != 0) || (uDirectSlot < 0) || !hitG || (directEdgeAA < 0.999);
    if (needEyeFbo) {
        vec4 eyeSampleG = texture(tex, uvG);
        float eyeR = texture(tex, clamp(uvR, 0.0, 1.0)).r;
        float eyeB = texture(tex, clamp(uvB, 0.0, 1.0)).b;
        homeRgb = vec3(eyeR, eyeSampleG.g, eyeB);
        fgTag = eyeSampleG.a; // 0 = sky/floor; (0..0.55] = secondary window; >0.65 (or >0 if no secondary) = laser ray

        // RCAS on the resolved eye image, including projected VR180/360.
        // Keep the backdrop and foreground controllers outside this pass.
        if (uHasSecondaryWin != 0 && uSharpness > 0.0 && fgTag > 0.0 && fgTag <= 0.55) {
            vec2 px = 1.0 / vec2(textureSize(tex,0));
            vec2 dx = vec2(px.x,0.0), dy = vec2(0.0,px.y);
            vec3 sharp = rcas(eyeSampleG.rgb,
                texture(tex,uvG-dy).rgb, texture(tex,uvG-dx).rgb,
                texture(tex,uvG+dx).rgb, texture(tex,uvG+dy).rgb, uSharpness);
            homeRgb = clamp(homeRgb + (sharp-eyeSampleG.rgb), 0.0, 1.0);
        }
    }

    vec3 outRgb = (uDirectSlot >= 0 && hitG && directEdgeAA >= 0.999) ? directRgb : homeRgb;
    if (uDirectSlot >= 0 && hitG) {
        if (directEdgeAA < 0.999) {
            outRgb = mix(homeRgb, directRgb, directEdgeAA);
        }
        // If a non-direct secondary window exists in Eye FBO (tagged in alpha 0..0.55), keep it visible
        if (uHasSecondaryWin != 0 && fgTag > 0.01 && fgTag <= 0.62) {
            outRgb = mix(outRgb, homeRgb, clamp(fgTag * 2.0, 0.0, 1.0));
        }

        // Planar screen frame shadow, external resize/drag handles, and reticle (skipped for spherical VR180/360)
#if !WARP_ENABLE_SPHERE
        // Subtle outer ambient frame shadow (lights-on home only; disappears completely in dark cinema)
        if (roomLight > 0.02 && sd > 0.0) {
            float sh = exp(-sd * 32.0) * 0.22 * roomLight;
            outRgb *= (1.0 - sh);
        }

        // External 4-corner curved resize/depth arc strictly OUTSIDE the screen border (sd = 0.022).
        // Revealed only on corner proximity (frosted silver) -> direct hover (cyan) -> active resize (champagne gold).
        int arcCorner = (isResizeGrab > 0.5) ? int(uDirectGrabbed - 1.5) : hovCorner;
        if (arcCorner >= 0) {
            int pxCorner = (dUvG.x > 0.5 ? 1 : 0) + (dUvG.y > 0.5 ? 2 : 0);
            if (pxCorner == arcCorner) {
                vec2 cd = hb - abs(sp);
                float arm = min(0.125, min(hb.x, hb.y) * 0.44);
                float armMask = smoothstep(arm + 0.012, arm - 0.012, max(cd.x, cd.y));
                float th = mix(0.0042, 0.0058, isResizeGrab);
                float arcDist = abs(sd - 0.022);
                float arcShadow = smoothstep(th + 0.009, th, arcDist) * 0.35;
                float ring = smoothstep(th + 0.0018, th - 0.0010, arcDist);
                float hA = clamp(uDirectHover.x, 0.0, 1.0);
                vec3 aCol;
                float aAlpha;
                if (isResizeGrab > 0.5) {
                    aCol = vec3(1.0, 0.89, 0.46);
                    aAlpha = 0.98;
                } else if (hovCornerDirect) {
                    aCol = vec3(0.55, 0.98, 0.94);
                    aAlpha = 0.95 * hA;
                } else {
                    aCol = vec3(0.84, 0.90, 0.96);
                    aAlpha = 0.56 * hA;
                }
                outRgb = mix(outRgb, vec3(0.01, 0.02, 0.04), arcShadow * armMask * aAlpha);
                outRgb = mix(outRgb, aCol, ring * armMask * aAlpha);
            }
        }
        // External floating top & bottom drag bars strictly OUTSIDE the screen (sp.y = +/-0.552).
        // Peek subtly when approaching top/bottom edge, light up bright white when hovered directly,
        // and glow cyan while actively dragging the screen. Never overlap video or app UI.
        bool grabTopBar = isMoveGrab && (uDirectHover.z < 0.5);
        bool grabBottomBar = isMoveGrab && (uDirectHover.z >= 0.5);
        if (hovBottomBar || grabBottomBar) {
            vec2 gp = sp - vec2(0.0, 0.552);
            vec2 gq = abs(gp) - vec2(min(0.14, aspect * 0.16), 0.0068);
            float gsd = length(max(gq, 0.0)) + min(max(gq.x, gq.y), 0.0) - 0.0068;
            float pill = smoothstep(0.0022, -0.0012, gsd);
            float pillShadow = smoothstep(0.014, 0.0, gsd) * 0.42;
            vec3 pillCol;
            float pAlpha;
            if (grabBottomBar) {
                pillCol = vec3(0.42, 1.0, 0.90);
                pAlpha = 0.98;
            } else if (hovBottomBarDirect) {
                pillCol = vec3(0.95, 0.98, 1.0);
                pAlpha = clamp(uDirectHover.x, 0.0, 1.0) * 0.96;
            } else {
                pillCol = vec3(0.84, 0.90, 0.96);
                pAlpha = clamp(uDirectHover.x, 0.0, 1.0) * 0.56;
            }
            outRgb = mix(outRgb, vec3(0.01, 0.02, 0.04), pillShadow * pAlpha);
            outRgb = mix(outRgb, pillCol, pill * pAlpha);
        }
        if (hovTopBar || grabTopBar) {
            vec2 gp = sp - vec2(0.0, -0.552);
            vec2 gq = abs(gp) - vec2(min(0.14, aspect * 0.16), 0.0068);
            float gsd = length(max(gq, 0.0)) + min(max(gq.x, gq.y), 0.0) - 0.0068;
            float pill = smoothstep(0.0022, -0.0012, gsd);
            float pillShadow = smoothstep(0.014, 0.0, gsd) * 0.42;
            vec3 pillCol;
            float pAlpha;
            if (grabTopBar) {
                pillCol = vec3(0.42, 1.0, 0.90);
                pAlpha = 0.98;
            } else if (hovTopBarDirect) {
                pillCol = vec3(0.95, 0.98, 1.0);
                pAlpha = clamp(uDirectHover.x, 0.0, 1.0) * 0.96;
            } else {
                pillCol = vec3(0.84, 0.90, 0.96);
                pAlpha = clamp(uDirectHover.x, 0.0, 1.0) * 0.56;
            }
            outRgb = mix(outRgb, vec3(0.01, 0.02, 0.04), pillShadow * pAlpha);
            outRgb = mix(outRgb, pillCol, pill * pAlpha);
        }

        // Unified hollow ring reticle gliding seamlessly across screen & external handles
        if (uDirectHover.x > 0.01) {
            vec2 dv = vec2((dUvG.x - uDirectHover.y) * aspect, dUvG.y - uDirectHover.z);
            float d = length(dv);
            float shadow = smoothstep(0.017, 0.012, d) * smoothstep(0.006, 0.010, d) * 0.36;
            float ring = smoothstep(0.0032, 0.0010, abs(d - 0.0115));
            float a = clamp(uDirectHover.x, 0.0, 1.0);
            vec3 retCol = (hovCornerDirect || isResizeGrab > 0.5 || isMoveGrab)
                ? vec3(0.55, 0.98, 0.94)
                : vec3(0.92, 0.98, 1.0);
            outRgb = mix(outRgb, vec3(0.0), shadow * a);
            outRgb = mix(outRgb, retCol, ring * 0.84 * a);
        }
#endif
    }

    // 2.5. Direct Single-Pass Compositor Layer 1.5: Cinema-Following Independent Subtitle Layer
    // Anchored directly below the Cinema big screen; follows move/resize/distance/gimbal/0DoF with 2x Retina sharpness!
    if (uSubActive != 0) {
        vec3 sEyeOrig = (eyeIdx == 0) ? uSubEyeOrigL : uSubEyeOrigR;
        bool sHitG = false;
        vec2 sUvG = intersectLayerRay(rayG, sEyeOrig, uSubRayRot, uSubGeom, vec2(0.0), sHitG);

        // Compute screen-space derivative in uniform control flow before branching
        vec2 stG = (uSubTexMat * vec4(clamp(sUvG.x, 0.0, 1.0), 1.0 - clamp(sUvG.y, 0.0, 1.0), 0.0, 1.0)).xy;
        vec2 sdx = clamp(dFdx(stG), vec2(-0.004), vec2(0.004));
        vec2 sdy = clamp(dFdy(stG), vec2(-0.004), vec2(0.004));

        if (sHitG) {
            bool sHitR = false, sHitB = false;
            vec2 sUvR = intersectLayerRay(rayR, sEyeOrig, uSubRayRot, uSubGeom, vec2(0.0), sHitR);
            vec2 sUvB = intersectLayerRay(rayB, sEyeOrig, uSubRayRot, uSubGeom, vec2(0.0), sHitB);

            vec2 sMin = 0.5 / max(uSubTexSize, vec2(1024.0, 192.0));
            vec2 sMax = 1.0 - sMin;
            vec2 stGc = clamp(stG, sMin, sMax);
            vec2 stR = clamp((uSubTexMat * vec4(clamp(sHitR ? sUvR.x : sUvG.x, 0.0, 1.0),
                                                1.0 - clamp(sHitR ? sUvR.y : sUvG.y, 0.0, 1.0), 0.0, 1.0)).xy, sMin, sMax);
            vec2 stB = clamp((uSubTexMat * vec4(clamp(sHitB ? sUvB.x : sUvG.x, 0.0, 1.0),
                                                1.0 - clamp(sHitB ? sUvB.y : sUvG.y, 0.0, 1.0), 0.0, 1.0)).xy, sMin, sMax);

            vec2 so1 =  0.375 * sdx + 0.125 * sdy;
            vec2 so2 = -0.125 * sdx + 0.375 * sdy;
            vec2 so3 = -0.375 * sdx - 0.125 * sdy;
            vec2 so4 =  0.125 * sdx - 0.375 * sdy;

            vec4 ss1 = texture(uSubTex, clamp(stGc + so1, sMin, sMax));
            vec4 ss2 = texture(uSubTex, clamp(stGc + so2, sMin, sMax));
            vec4 ss3 = texture(uSubTex, clamp(stGc + so3, sMin, sMax));
            vec4 ss4 = texture(uSubTex, clamp(stGc + so4, sMin, sMax));
            float saSum = ss1.a + ss2.a + ss3.a + ss4.a;
            float subAlpha = saSum * 0.25;
            if (subAlpha > 0.002) {
                vec3 sgLin = (toLin(ss1.rgb) * ss1.a + toLin(ss2.rgb) * ss2.a +
                              toLin(ss3.rgb) * ss3.a + toLin(ss4.rgb) * ss4.a) / max(saSum, 1e-4);
                vec3 subG = toSrgb(sgLin);

                vec4 sr1 = texture(uSubTex, clamp(stR + so1 * 0.65, sMin, sMax));
                vec4 sr2 = texture(uSubTex, clamp(stR + so3 * 0.65, sMin, sMax));
                float srSum = sr1.a + sr2.a;
                float srCh = (srSum > 1e-4)
                    ? sqrt((sr1.r * sr1.r * sr1.a + sr2.r * sr2.r * sr2.a) / srSum)
                    : subG.r;

                vec4 sb1 = texture(uSubTex, clamp(stB + so2 * 0.65, sMin, sMax));
                vec4 sb2 = texture(uSubTex, clamp(stB + so4 * 0.65, sMin, sMax));
                float sbSum = sb1.a + sb2.a;
                float sbCh = (sbSum > 1e-4)
                    ? sqrt((sb1.b * sb1.b * sb1.a + sb2.b * sb2.b * sb2.a) / sbSum)
                    : subG.b;

                vec3 subCol = vec3(srCh, subG.g, sbCh);
                outRgb = mix(outRgb, subCol, clamp(subAlpha, 0.0, 1.0));
            }
        }
    }

    // 3. Direct Single-Pass Compositor Layer 2: Native Floating VR HUD (3200x1440 2x Retina -> CV10 LCD directly!)
    // Eliminates Eye FBO downscaling + double resampling + sky halo for vector-crisp Chinese HUD text!
    // Scissor against uHudActiveBounds so collapsed cinema pixels skip R/B rays and 8x 3200x1440 fetches!
    if (uHudActive != 0) {
        vec3 hEyeOrig = (eyeIdx == 0) ? uHudEyeOrigL : uHudEyeOrigR;
        bool hHitG = false;
        vec2 hUvG = intersectLayerRay(rayG, hEyeOrig, uHudRayRot, uHudGeom, vec2(0.0), hHitG);

        // Compute screen-space derivative in uniform control flow before branching
        vec2 htG = (uHudTexMat * vec4(clamp(hUvG.x, 0.0, 1.0), 1.0 - clamp(hUvG.y, 0.0, 1.0), 0.0, 1.0)).xy;
        vec2 hdx = clamp(dFdx(htG), vec2(-0.004), vec2(0.004));
        vec2 hdy = clamp(dFdy(htG), vec2(-0.004), vec2(0.004));

        bool inHudBounds = hHitG
            && hUvG.x >= uHudActiveBounds.x && hUvG.x <= uHudActiveBounds.z
            && hUvG.y >= uHudActiveBounds.y && hUvG.y <= uHudActiveBounds.w;
        if (inHudBounds) {
            bool hHitR = false, hHitB = false;
            vec2 hUvR = intersectLayerRay(rayR, hEyeOrig, uHudRayRot, uHudGeom, vec2(0.0), hHitR);
            vec2 hUvB = intersectLayerRay(rayB, hEyeOrig, uHudRayRot, uHudGeom, vec2(0.0), hHitB);

            vec2 hMin = 0.5 / max(uHudTexSize, vec2(1600.0));
            vec2 hMax = 1.0 - hMin;
            vec2 htGc = clamp(htG, hMin, hMax);
            vec2 htR = clamp((uHudTexMat * vec4(clamp(hHitR ? hUvR.x : hUvG.x, 0.0, 1.0),
                                                1.0 - clamp(hHitR ? hUvR.y : hUvG.y, 0.0, 1.0), 0.0, 1.0)).xy, hMin, hMax);
            vec2 htB = clamp((uHudTexMat * vec4(clamp(hHitB ? hUvB.x : hUvG.x, 0.0, 1.0),
                                                1.0 - clamp(hHitB ? hUvB.y : hUvG.y, 0.0, 1.0), 0.0, 1.0)).xy, hMin, hMax);

            // Alpha-weighted linear-space 4-tap RGSS eliminates thin CJK stroke shimmer & dark edge halos
            vec2 ho1 =  0.375 * hdx + 0.125 * hdy;
            vec2 ho2 = -0.125 * hdx + 0.375 * hdy;
            vec2 ho3 = -0.375 * hdx - 0.125 * hdy;
            vec2 ho4 =  0.125 * hdx - 0.375 * hdy;

            vec4 s1 = texture(uHudTex, clamp(htGc + ho1, hMin, hMax));
            vec4 s2 = texture(uHudTex, clamp(htGc + ho2, hMin, hMax));
            vec4 s3 = texture(uHudTex, clamp(htGc + ho3, hMin, hMax));
            vec4 s4 = texture(uHudTex, clamp(htGc + ho4, hMin, hMax));
            float aSum = s1.a + s2.a + s3.a + s4.a;
            float hudAlpha = aSum * 0.25;

            vec3 hudCol = vec3(0.0);
            if (aSum > 1e-4) {
                vec3 gLin = (toLin(s1.rgb) * s1.a + toLin(s2.rgb) * s2.a +
                             toLin(s3.rgb) * s3.a + toLin(s4.rgb) * s4.a) / aSum;
                vec3 hudG = toSrgb(gLin);

                // Per-channel RGB chromatic dispersion correction on HUD text
                vec4 r1 = texture(uHudTex, clamp(htR + ho1 * 0.65, hMin, hMax));
                vec4 r2 = texture(uHudTex, clamp(htR + ho3 * 0.65, hMin, hMax));
                float rSum = r1.a + r2.a;
                float rCh = (rSum > 1e-4)
                    ? sqrt((r1.r * r1.r * r1.a + r2.r * r2.r * r2.a) / rSum)
                    : hudG.r;

                vec4 b1 = texture(uHudTex, clamp(htB + ho2 * 0.65, hMin, hMax));
                vec4 b2 = texture(uHudTex, clamp(htB + ho4 * 0.65, hMin, hMax));
                float bSum = b1.a + b2.a;
                float bCh = (bSum > 1e-4)
                    ? sqrt((b1.b * b1.b * b1.a + b2.b * b2.b * b2.a) / bSum)
                    : hudG.b;

                hudCol = vec3(rCh, hudG.g, bCh);

                // Subtle anti-ringing RCAS boost on opaque HUD interior for crisp printed-ink Chinese text
                if (uSharpness > 0.01 && hudAlpha > 0.45) {
                    const vec3 kL = vec3(0.299, 0.587, 0.114);
                    float lc = dot(hudCol, kL);
                    float l1 = dot(s1.rgb, kL), l2 = dot(s2.rgb, kL), l3 = dot(s3.rgb, kL), l4 = dot(s4.rgb, kL);
                    float lMin = min(lc, min(min(l1, l2), min(l3, l4)));
                    float lMax = max(lc, max(max(l1, l2), max(l3, l4)));
                    float amp = sqrt(clamp(min(lMin, 1.0 - lMax) / max(lMax, 1e-4), 0.0, 1.0));
                    float w = -amp * (0.16 * uSharpness);
                    float lOut = (lc + w * (l1 + l2 + l3 + l4)) / (1.0 + 4.0 * w);
                    hudCol = clamp(hudCol + vec3(clamp(lOut - lc, (lMin - lc) * 0.5, (lMax - lc) * 0.5)), 0.0, 1.0);
                }
            }

            float hAspect = uHudGeom.x / max(0.001, uHudGeom.y);
            vec2 hsp = (hUvG - 0.5) * vec2(hAspect, 1.0);

            // Luminous cyan bottom drag bar while dragging HUD in 3D space
            if (uHudGrabbed > 0.5) {
                vec2 gp = hsp - vec2(0.0, 0.482);
                vec2 gq = abs(gp) - vec2(min(0.22, hAspect * 0.18), 0.0065);
                float gsd = length(max(gq, 0.0)) + min(max(gq.x, gq.y), 0.0) - 0.0065;
                float pill = smoothstep(0.0030, -0.0015, gsd);
                hudCol = mix(hudCol, vec3(0.42, 1.0, 0.90), pill * 0.95);
                hudAlpha = max(hudAlpha, pill * 0.92);
            }

            // Crisp glowing mint-cyan ring + pinpoint dot reticle on interactive HUD
            if (uHudHover.x > 0.01) {
                vec2 dv = vec2((hUvG.x - uHudHover.y) * hAspect, hUvG.y - uHudHover.z);
                float d = length(dv);
                float a = clamp(uHudHover.x, 0.0, 1.0);
                float ring = smoothstep(0.0055, 0.0018, abs(d - 0.017));
                float core = smoothstep(0.0055, 0.0018, d) * 0.85;
                float ret = clamp(ring + core, 0.0, 1.0) * a;
                hudCol = mix(hudCol, vec3(0.45, 1.0, 0.92), ret);
                hudAlpha = max(hudAlpha, ret * 0.95);
            }

            if (hudAlpha > 0.005) {
                outRgb = mix(outRgb, hudCol, clamp(hudAlpha, 0.0, 1.0));
            }
        }
    }

    // 4. Laser Ray & 6DoF Controller Wand always crisp on top of BOTH Main Screen & Floating HUD
    if (uHasEyeFg != 0) {
        float rayMask = (uHasSecondaryWin != 0)
            ? smoothstep(0.62, 0.88, fgTag)
            : clamp(fgTag, 0.0, 1.0);
        if (rayMask > 0.005) {
            outRgb = mix(outRgb, homeRgb, rayMask);
        }
    }

    return outRgb * edgeFade;
}

void main() {
    fragColor = vec4(sampleEye(uEyeTex, vUv, uEye == 0 ? -1.0 : 1.0, uEye), 1.0);
}
)GLSL";

} // namespace ph
