#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>

#include <sys/system_properties.h>
static_assert(EGL_DISPLAY_PRESENT_TIME_ANDROID == 0x343A);
#include <android/log.h>
#include <android/asset_manager_jni.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>
#include <cmath>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "click_state.h"
#include "controller_model.h"
#include "cv10_optics.h"
#include "black_bars.h"
#include "fsr1.h"
#include "local_sr.h"
#include "sgsr1.h"
#include "external_pose_state.h"
#include "gesture_state.h"
#include "imu_fusion.h"
#include "math3d.h"
#include "pulsar_6dof.h"
#include "spatial_window.h"
#include "cinema_sr.h"
#include "video_effects.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "PulsarHome", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PulsarHome", __VA_ARGS__)

namespace ph {

// -----------------------------------------------------------------------------
// Shaders:
// 1. Procedural SteamVR-style Home environment dome (starfield + aurora + dimmable cinema sky)
// 2. Spatial floor grid & holographic platform ring
// 3. Unified SpatialWindow OES texture shader (2D / SBS / OU / VR180 / VR360 + hover border + reticle)
// 4. Solid-color 3D controller laser ray & cursor dot
// -----------------------------------------------------------------------------

static constexpr const char* kDomeVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
uniform mat4 uVP;
out vec3 vDir;
void main() {
    vDir = aPos;
    vec4 p = uVP * vec4(aPos * 200.0, 1.0);
    gl_Position = p.xyww;
}
)GLSL";

static constexpr const char* kDomeFrag = R"GLSL(#version 300 es
precision highp float;
in vec3 vDir;
out vec4 fragColor;
uniform float uTime; // kept for uniform compatibility; sky is intentionally 100% STATIC (zero motion/dizziness)
uniform float uDim;  // 1.0 = full open starlight lake vista, 0.14 = dark cinema, 0.0 = pure dark void

float sq(float x) { return x * x; }

float hash31(vec3 p) {
    p = fract(p * 0.1031);
    p += dot(p, p.yzx + 33.33);
    return fract((p.x + p.y) * p.z);
}

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float vnoise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + vec2(1.0, 0.0));
    float c = hash21(i + vec2(0.0, 1.0));
    float d = hash21(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Lightweight 3-octave static FBM for galactic clouds and dark dust lanes
float fbm3(vec2 p) {
    float v = 0.0;
    float a = 0.52;
    mat2 rot = mat2(0.80, -0.60, 0.60, 0.80);
    for (int i = 0; i < 3; ++i) {
        v += a * vnoise2(p);
        p = rot * p * 2.07 + vec2(17.1, 31.7);
        a *= 0.48;
    }
    return v;
}

// Ultra-distant, low-profile 360-deg mountain range with a wide open bay ahead (-Z, ang = -PI/2)
// so the horizon feels kilometers away across the lake rather than a close enclosing wall.
float mountainRidge(float ang, float seed) {
    float h = 0.0;
    h += 0.017 * sin(ang * 2.0 + seed * 1.3);
    h += 0.012 * cos(ang * 5.0 - seed * 2.1);
    h += 0.007 * sin(ang * 9.0 + seed * 0.7);
    h += 0.004 * cos(ang * 15.0 + seed * 3.4);
    h += 0.002 * sin(ang * 27.0 - seed * 1.9);
    // Open up a wide panoramic valley straight ahead (-Z) so the giant screen floats over open water
    float frontOpen = 1.0 - 0.68 * exp(-sq(sin((ang + 1.5707963) * 0.5) * 3.0));
    return max(0.0025, (0.020 + h) * frontOpen);
}

void main() {
    vec3 d = normalize(vDir);
    float y = d.y;
    float ang = atan(d.z, d.x);

    // 1. Expansive open-sky twilight-to-zenith gradient (matched seamlessly to distant lake fog)
    vec3 zenith  = vec3(0.004, 0.007, 0.019);
    vec3 midSky  = vec3(0.013, 0.022, 0.048);
    vec3 horizon = vec3(0.032, 0.050, 0.092);
    vec3 abyss   = vec3(0.005, 0.008, 0.020);

    vec3 col;
    if (y >= 0.0) {
        float t1 = smoothstep(0.0, 0.22, y);
        float t2 = pow(clamp(y, 0.0, 1.0), 0.52);
        col = mix(horizon, midSky, t1);
        col = mix(col, zenith, t2);
        // Wide, calm atmospheric horizon band for long-range distance perception
        float hGlow = exp(-sq((y - 0.008) * 18.0));
        col += vec3(0.048, 0.068, 0.115) * hGlow * 0.42;
    } else {
        col = mix(horizon * 0.72, abyss, pow(clamp(-y, 0.0, 1.0), 0.38));
    }

    // 2. Refined 100% STATIC Milky Way Galaxy arching high across the vast open sky
    float galBandMask = 0.0;
    if (y > -0.02) {
        vec3 galNormal = normalize(vec3(-0.44, 0.79, 0.42));
        vec3 galX = normalize(cross(vec3(0.0, 1.0, 0.0), galNormal));
        vec3 galY = normalize(cross(galNormal, galX));
        vec3 coreWish = normalize(vec3(-0.58, 0.28, -0.76));
        vec3 galCoreDir = normalize(coreWish - galNormal * dot(coreWish, galNormal));

        float galLat = dot(d, galNormal);
        float galLon = atan(dot(d, galX), dot(d, galY));
        vec2 gUv = vec2(galLon * 2.6, galLat * 6.2);

        float cloudA = fbm3(gUv + vec2(1.3, 0.7));
        float cloudB = fbm3(gUv * 1.9 + vec2(cloudA * 1.4, -2.1));
        float coreAlign = pow(clamp(dot(d, galCoreDir) * 0.5 + 0.5, 0.0, 1.0), 4.0);
        float aboveFade = smoothstep(0.0, 0.18, y);

        float bandBroad = exp(-sq(galLat * 3.2));
        float bandTight = exp(-sq(galLat * 8.2));
        float bandCore  = exp(-sq(galLat * 11.0)) * (0.35 + 1.35 * coreAlign);

        float riftNoise = fbm3(vec2(galLon * 4.4 + 3.7, galLat * 9.8 + cloudA * 0.9));
        float rift = exp(-sq((galLat - (riftNoise - 0.5) * 0.08) * 19.0)) * smoothstep(0.35, 0.70, riftNoise);

        vec3 outerNeb  = vec3(0.058, 0.076, 0.155);
        vec3 starCloud = vec3(0.165, 0.215, 0.340);
        vec3 coreWarm  = vec3(0.36,  0.265, 0.185);

        vec3 mw = outerNeb * bandBroad * (0.45 + 0.85 * cloudA) * 0.58
                + starCloud * bandTight * (0.30 + 1.12 * cloudB) * 0.78
                + coreWarm * bandCore * (0.42 + 0.82 * cloudA * cloudB) * 0.82;
        mw *= (1.0 - clamp(rift * 0.78, 0.0, 0.78));
        col += mw * aboveFade;
        galBandMask = bandBroad * aboveFade;
    }

    // 3. Pinpoint infinite-distance astrophotography starfield (finer, crisper stars -> deeper space)
    if (y > 0.008) {
        float skyFade = smoothstep(0.008, 0.14, y);

        // Layer A: Crisp pinpoint hero stars (high-frequency grid so stars never look painted on a near dome)
        vec3 p1 = d * 185.0;
        vec3 c1 = floor(p1);
        float h1 = hash31(c1);
        if (h1 > 0.990) {
            vec3 j1 = vec3(hash31(c1 + 11.7), hash31(c1 + 29.3), hash31(c1 + 53.1)) * 0.5 + 0.25;
            float dist1 = length(fract(p1) - j1);
            float star1 = smoothstep(0.115, 0.008, dist1);
            float halo1 = smoothstep(0.24, 0.02, dist1) * 0.14;
            float temp = hash31(c1 + 71.9);
            vec3 sCol = mix(vec3(0.76, 0.88, 1.0), vec3(1.0, 0.90, 0.76), temp);
            float mag = (h1 - 0.990) / 0.010;
            col += sCol * (star1 + halo1) * (0.38 + 0.72 * mag) * skyFade;
        }

        // Layer B: Fine pinpoint stars concentrated along the Milky Way band
        if (uDim >= 0.12) {
            vec3 p2 = d * 285.0;
            vec3 c2 = floor(p2);
            float h2 = hash31(c2 + 97.3);
            float thresh2 = mix(0.986, 0.964, galBandMask);
            if (h2 > thresh2) {
                vec3 j2 = vec3(hash31(c2 + 19.1), hash31(c2 + 41.7), hash31(c2 + 63.5)) * 0.5 + 0.25;
                float dist2 = length(fract(p2) - j2);
                float star2 = smoothstep(0.15, 0.018, dist2);
                float temp2 = hash31(c2 + 131.7);
                vec3 sCol2 = mix(vec3(0.74, 0.85, 1.0), vec3(0.98, 0.89, 0.78), temp2 * 0.65);
                col += sCol2 * star2 * ((h2 - thresh2) / (1.0 - thresh2)) * (0.42 + 0.45 * galBandMask) * skyFade;
            }
        }

        // Layer C: Ultra-fine galactic stardust inside the Milky Way band
        if (uDim >= 0.20 && galBandMask > 0.08) {
            vec3 p3 = d * 390.0;
            vec3 c3 = floor(p3);
            float h3 = hash31(c3 + 211.1);
            if (h3 > 0.955) {
                vec3 j3 = vec3(hash31(c3 + 7.3), hash31(c3 + 23.9), hash31(c3 + 59.1)) * 0.5 + 0.25;
                float dist3 = length(fract(p3) - j3);
                float star3 = smoothstep(0.18, 0.02, dist3);
                col += vec3(0.84, 0.88, 0.96) * star3 * galBandMask * 0.24 * skyFade;
            }
        }
    }

    // 4. Two lightweight distant alpine silhouettes (open bay straight ahead, zero heavy overdraw)
    if (y > -0.015 && y < 0.085) {
        float farH  = mountainRidge(ang + 1.1, 1.0) * 1.15 + 0.006;
        float nearH = mountainRidge(ang - 0.5, 4.1) * 0.58;
        float farMask  = smoothstep(farH + 0.003, farH - 0.002, y);
        float nearMask = smoothstep(nearH + 0.002, nearH - 0.0015, y);

        vec3 farCol  = mix(vec3(0.022, 0.035, 0.066), vec3(0.032, 0.048, 0.088), smoothstep(0.0, farH, y));
        vec3 nearCol = mix(vec3(0.008, 0.013, 0.028), vec3(0.014, 0.022, 0.042), smoothstep(0.0, nearH, y));
        col = mix(col, farCol, farMask * 0.78);
        col = mix(col, nearCol, nearMask * 0.92);

        float mist = exp(-sq(max(0.0, y) * 34.0)) * smoothstep(-0.015, 0.004, y);
        col += vec3(0.034, 0.052, 0.092) * mist * 0.42;
    }

    // Alpha = 0.0 marks background sky so foreground HUD/laser alpha composites cleanly over direct screen layer
    fragColor = vec4(col * uDim, 0.0);
}
)GLSL";

static constexpr const char* kFloorVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
uniform mat4 uVP;
out vec3 vWorld;
void main() {
    vWorld = aPos;
    gl_Position = uVP * vec4(aPos, 1.0);
}
)GLSL";

static constexpr const char* kFloorFrag = R"GLSL(#version 300 es
precision highp float;
in vec3 vWorld;
out vec4 fragColor;
uniform float uDim;
uniform float uTime; // kept for uniform compatibility; floor/lake is intentionally 100% STATIC

float sq(float x) { return x * x; }

void main() {
    float dist = length(vWorld.xz);
    if (dist > 78.0) discard;

    // Ultra-lightweight spacious architectural deck (radius 5.2m) + open mirror lake (zero per-pixel noise)
    vec2 deckP = abs(vWorld.xz - vec2(0.0, -1.6)) - vec2(4.2, 3.8);
    float dDeck = length(max(deckP, 0.0)) + min(max(deckP.x, deckP.y), 0.0) - 1.2;
    float onDeck = smoothstep(0.06, -0.05, dDeck);

    vec3 col;
    if (onDeck > 0.01) {
        vec2 tileCoord = vWorld.xz * 0.625;
        vec2 gTile = abs(fract(tileCoord - 0.5) - 0.5) / max(fwidth(tileCoord), vec2(1e-4));
        float tileLine = (1.0 - min(min(gTile.x, gTile.y), 1.0)) * 0.06;
        float edgeLip = smoothstep(0.045, 0.0, abs(dDeck + 0.08)) * 0.26;
        vec3 deckCol = mix(vec3(0.018, 0.023, 0.036), vec3(0.011, 0.015, 0.025), smoothstep(0.0, 6.5, dist))
            + vec3(0.24, 0.32, 0.44) * tileLine
            + vec3(0.66, 0.64, 0.60) * edgeLip;
        vec3 waterCol = vec3(0.009, 0.015, 0.032);
        col = mix(waterCol, deckCol, onDeck);
    } else {
        float ang = atan(vWorld.z, vWorld.x);
        vec3 waterCol = vec3(0.008, 0.013, 0.028);
        if (uDim >= 0.16) {
            float mwRefl = exp(-sq(sin(ang + 2.05) * 2.8)) * smoothstep(5.5, 22.0, dist);
            waterCol += vec3(0.048, 0.070, 0.130) * mwRefl * 0.42;
        }
        float fogT = smoothstep(10.0, 75.0, dist);
        col = mix(waterCol, vec3(0.028, 0.044, 0.082), fogT * 0.85);
    }

    float farAlpha = smoothstep(78.0, 32.0, dist);
    float alpha = mix(farAlpha * 0.90, 0.95, onDeck);
    fragColor = vec4(col * uDim, alpha);
}
)GLSL";

static constexpr const char* kBakeSkyFrag = R"GLSL(#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

float sq(float x) { return x * x; }

float hash31(vec3 p) {
    p = fract(p * 0.1031);
    p += dot(p, p.yzx + 33.33);
    return fract((p.x + p.y) * p.z);
}

// All fields live on the unit sphere, including across the longitude seam.
float cloudNoise(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    vec4 cells = dot(i, vec3(1.0, 157.0, 113.0)) + vec4(0.0, 1.0, 157.0, 158.0);
    vec4 a = fract(cells * 0.1031);
    vec4 b = fract((cells + 113.0) * 0.1031);
    a *= a + 33.33;
    b *= b + 33.33;
    vec4 n = mix(fract(a * (a + a)), fract(b * (b + b)), f.z);
    vec2 rows = mix(n.xz, n.yw, f.x);
    return mix(rows.x, rows.y, f.y);
}

float clouds(vec3 p) {
    float v = 0.0;
    float weight = 0.43;
    for (int i = 0; i < 6; ++i) {
        v += (cloudNoise(p) - 0.5) * weight;
        p = p.yzx * 2.09 + vec3(11.3, 3.7, 7.9);
        weight *= 0.62;
    }
    return v;
}

// The core spans about one bake texel. Only the brightest stars have a halo.
vec3 stars(vec3 p, float density, float radius) {
    vec3 cell = floor(p);
    float h = hash31(cell);
    if (h >= density) return vec3(0.0);
    vec3 center = vec3(hash31(cell + 11.7), hash31(cell + 29.3), hash31(cell + 53.1));
    vec3 q = (fract(p) - (0.32 + center * 0.36)) / radius;
    float r2 = dot(q, q);
    float power = 1.0 - h / density;
    vec3 tint = mix(vec3(0.76, 0.84, 1.0), vec3(1.0, 0.86, 0.76), sq(center.x));
    return tint * (0.34 + power * power) * (exp2(-r2) + 0.034 * power * exp2(-0.105 * r2));
}

void main() {
    float lon = vUv.x * 6.283185307;
    float lat = vUv.y * 3.141592654;
    vec3 d = vec3(sin(lat) * sin(lon), cos(lat), -sin(lat) * cos(lon));
    vec3 normal = normalize(vec3(0.82, -0.43, 0.56));
    float height = dot(d, normal);
    vec3 coreDir = normalize(vec3(0.65, -0.08, -0.78));
    float core = exp(7.0 * (dot(d, coreDir) - 1.0));

    float mist = clouds(d * 3.7);
    float broad = exp(-sq((height + 0.32 * mist) * 2.8));
    vec3 col = vec3(0.009, 0.012, 0.019) + vec3(0.009, 0.011, 0.014) * (0.5 + mist);
    col += vec3(0.045, 0.041, 0.058) * broad;
    float cluster = 0.0;
    if (abs(height) < 0.65) {
        vec3 p = d + normal * (0.22 * mist);
        float knots = clouds(p * 12.0);
        float veins = clouds(p * 27.0 + 2.6 * knots);
        float band = height + 0.20 * mist + 0.14 * knots;
        float lane = band + 0.13 * veins;
        float dust = exp(-sq(lane * 19.0)) * smoothstep(-0.28, 0.12, knots + veins);
        dust += 0.52 * exp(-sq((lane + 0.074 + 0.32 * knots) * 32.0));
        float transmission = exp(-2.6 * dust);
        float light = exp(-sq(band * 6.6)) * max(0.0, 0.55 + 1.65 * knots + 1.8 * veins);
        cluster = light * transmission;
        vec3 dustColor = mix(vec3(0.141, 0.135, 0.177), vec3(0.285, 0.242, 0.211), core);
        col += dustColor * cluster;
        col += vec3(0.115, 0.086, 0.064) * core * exp(-sq(height * 4.9)) * transmission;
    }

    col += stars(d * 32.0, 0.12, 0.067) * 1.45;
    col += stars(d * 99.0 + 17.0, 0.085 + 0.052 * broad, 0.135) * 0.86;
    col += stars(d * 204.0 + 81.0, 0.11 + 0.36 * broad, 0.18) * (0.28 + 0.65 * cluster);
    float grain = hash31(floor(d * 540.0)) - 0.5;
    col += grain * (0.01 + cluster * 0.11);
    fragColor = vec4(col, 1.0);
}
)GLSL";

static constexpr const char* kEnvPanoFrag = R"GLSL(#version 300 es
precision highp float;
in vec3 vDir;
out vec4 fragColor;
uniform sampler2D uEnvTex;
uniform float uDim;
uniform float uYawOffset;
void main() {
    vec3 d = normalize(vDir);
    // Right-handed equirectangular mapping: -Z maps to u = uYawOffset, +X increases u, +Y maps to v = 0
    // GL_REPEAT wraps longitude without a mip derivative jump at the forward meridian.
    float u = atan(d.x, -d.z) * 0.15915494 + uYawOffset;
    float v = acos(clamp(d.y, -1.0, 1.0)) * 0.31830989;
    vec3 col = texture(uEnvTex, vec2(u, v)).rgb;
    // Alpha = 0.0 marks background sky so Direct Single-Pass Screen & HUD composite cleanly on top
    fragColor = vec4(col * uDim, 0.0);
}
)GLSL";

static constexpr const char* kEnvMeshVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNormal;
layout(location = 2) in vec2 aUv;
uniform mat4 uVP;
uniform float uYOffset;
out vec3 vNormal;
out vec2 vUv;
void main() {
    vNormal = aNormal;
    vUv = aUv;
    gl_Position = uVP * vec4(aPos.x, aPos.y + uYOffset, aPos.z, 1.0);
}
)GLSL";

static constexpr const char* kEnvMeshFrag = R"GLSL(#version 300 es
precision highp float;
in vec3 vNormal;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex;
uniform int uUseTex;
uniform vec4 uBaseColor;
uniform int uUnlit;
uniform float uDim;
void main() {
    vec4 tex = (uUseTex != 0) ? texture(uTex, vUv) : vec4(1.0);
    if (tex.a * uBaseColor.a < 0.25) discard;
    vec3 base = tex.rgb * uBaseColor.rgb;
    vec3 col;
    if (uUnlit != 0) {
        col = base;
    } else {
        vec3 n = normalize(vNormal);
        float hemi = n.y * 0.5 + 0.5;
        vec3 ambient = mix(vec3(0.28, 0.30, 0.36), vec3(0.56, 0.60, 0.68), hemi);
        float key = max(dot(n, normalize(vec3(0.35, 0.80, 0.48))), 0.0);
        float fill = max(dot(n, normalize(vec3(-0.55, 0.25, -0.78))), 0.0);
        col = base * (ambient + vec3(0.52, 0.50, 0.48) * key + vec3(0.18, 0.22, 0.30) * fill);
    }
    // Alpha = 0.0 marks background environment so Direct Single-Pass Screen & HUD composite cleanly on top
    fragColor = vec4(col * uDim, 0.0);
}
)GLSL";

static constexpr const char* kWinVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMVP;
out vec2 vUv;
out vec3 vViewRay;
void main() {
    vUv = aUv;
    gl_Position = uMVP * vec4(aPos, 1.0);
    vViewRay = vec3(gl_Position.xy * 1.0913084, gl_Position.w);
}
)GLSL";

static constexpr const char* kFsrHeader = R"GLSL(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
)GLSL";

static constexpr const char* kWinFrag = R"GLSL(
in vec2 vUv;
out vec4 fragColor;

in vec3 vViewRay;
uniform bool uSrCast;
uniform float uSharpness;
uniform int uHasFrame;
uniform int uStereoMode; // 0..4=Flat, 5/8/9=VR180 Equirect, 6/7/10=VR360 Equirect, 11..13=Fisheye180, 14..16=EAC360
uniform int uEye;        // 0=Left, 1=Right
uniform vec2 uEyeGap;
uniform vec4 uUvCrop;    // (offX, offY, scaleX, scaleY)
uniform float uHoverAlpha; // 0.0 = hidden (pure cinema), 0..1 = smoothly faded reticle
uniform float uAspect;     // width / height for geometrically round reticle ring & rounded corners
uniform vec2 uHitUv;
uniform int uIsHud;
uniform float uTime;
uniform float uGrabbed;    // 1.0 when move-grabbed, 2..5 when resizing corner 0..3
uniform float uDim;        // 1.0 = starry home (lights on), 0.14 = dark cinema (lights off)
uniform int uCinemaOverlayState; // Cinema-only (slot==1): 0=none/idle, 1=paused, 2=loading/buffering spinner

float sq(float x) { return x * x; }

void overLayer(inout vec3 dstCol, inout float dstA, vec3 srcCol, float srcA) {
    float a = clamp(srcA, 0.0, 1.0);
    if (a <= 1e-4) return;
    float newA = a + dstA * (1.0 - a);
    dstCol = mix(dstCol, srcCol, a / max(newA, 1e-4));
    dstA = newA;
}

// Exact SDF for a right-pointing equilateral triangle centered at origin (half-height = r * sqrt(3)/2)
float sdRightTriangle(vec2 p, float r) {
    const float k = sqrt(3.0);
    // Rotate counter-clockwise 90 deg so upright equilateral triangle apex points right (+X)
    vec2 q = vec2(-p.y, p.x);
    q.x = abs(q.x) - r;
    q.y = q.y + r / k;
    if (q.x + k * q.y > 0.0) q = vec2(q.x - k * q.y, -k * q.x - q.y) * 0.5;
    q.x -= clamp(q.x, -2.0 * r, 0.0);
    return -length(q) * sign(q.y);
}

void main() {
    vec2 uv = vUv; // Android top-down UV: (0,0) top-left, (1,1) bottom-right (content mesh extends past [0,1] for external handles)
    vec2 sampleUv = clamp(uv, 0.0, 1.0);
    vec2 cellMin = vec2(0.0), cellMax = vec2(1.0);
    bool fisheyeOut = false;
    if (uStereoMode >= 11 && uStereoMode <= 13) {
        // 180-deg Equidistant Fisheye (dual-circle SBS/OU or mono fisheye)
        const float kPi = 3.14159265;
        float lon = (sampleUv.x - 0.5) * kPi;
        float lat = (0.5 - sampleUv.y) * kPi;
        float cl = cos(lat);
        vec3 dir = vec3(cl * sin(lon), sin(lat), -cl * cos(lon));
        float rho = length(dir.xy);
        float theta = atan(rho, max(0.0, -dir.z));
        float r = theta / (0.5 * kPi);
        if (r > 1.0) {
            fisheyeOut = true;
        } else {
            vec2 d2 = (rho > 1e-5) ? (vec2(dir.x, -dir.y) / rho) : vec2(0.0);
            sampleUv = vec2(0.5) + d2 * (r * 0.5);
        }
    } else if (uStereoMode >= 14 && uStereoMode <= 16) {
        // YouTube 3x2 Equi-Angular Cubemap (EAC 360)
        const float kPi = 3.14159265;
        float lon = (sampleUv.x - 0.5) * (2.0 * kPi);
        float lat = (0.5 - sampleUv.y) * kPi;
        float cl = cos(lat);
        vec3 dir = vec3(cl * sin(lon), sin(lat), -cl * cos(lon));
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
        cellMax = cellMin + vec2(1.0/3.0, 0.5);
        sampleUv = mix(cellMin, cellMax, face);
        if (uStereoMode == 15) {
            // EAC_LR: plugin maps bottom-up (u,v) -> (1-v,u) before splitting.
            // SurfaceTexture receives top-down UVs here.
            sampleUv = vec2(sampleUv.y, 1.0 - sampleUv.x);
            vec2 oldMin = cellMin;
            cellMin = vec2(cellMin.y, 1.0 - cellMax.x);
            cellMax = vec2(cellMax.y, 1.0 - oldMin.x);
        }
    }
    vec2 region = vec2(1.0);
    if (uStereoMode == 1 || uStereoMode == 2 || uStereoMode == 5 || uStereoMode == 10
            || uStereoMode == 12 || uStereoMode == 15) {
        // Side-by-side stereo split (Flat SBS, VR180 SBS, VR360 SBS, Fisheye180 SBS, EAC360 SBS)
        region.x = 0.5;
    } else if (uStereoMode == 3 || uStereoMode == 4 || uStereoMode == 7 || uStereoMode == 9
            || uStereoMode == 13 || uStereoMode == 16) {
        // Over-under stereo split (Flat OU, VR180 OU, VR360 OU, Fisheye180 OU, EAC360 OU)
        region.y = 0.5;
    }
    vec2 origin = uUvCrop.xy + float(uEye) * ((1.0 - region) * uUvCrop.zw + uEyeGap);
    vec2 extent = region * uUvCrop.zw;
    vec2 inset = (uStereoMode >= 14 ? vec2(2.0) : 4.0 * (1.0 - region)) / uTexSize;
    vec2 lower = origin + cellMin * extent + inset;
    vec2 upper = origin + cellMax * extent - inset;
    if (uStereoMode >= 14) sampleUv = clamp(origin + sampleUv * extent, lower, upper);
    else sampleUv = mix(lower, upper, sampleUv);

    float aspect = max(0.25, uAspect);
    vec2 sp = (uv - 0.5) * vec2(aspect, 1.0);
    float roomLight = smoothstep(0.18, 0.75, uDim);

    // Derivatives are evaluated before the per-fragment fisheye mask.
    vec2 dx = dFdx(sampleUv), dy = dFdy(sampleUv);
    vec2 footprint = max(abs(dx), abs(dy)) * uTexSize;
    vec4 tex = vec4(0.0, 0.0, 0.0, 1.0);
    if (uHasFrame != 0) {
        if (uIsHud != 0) {
            // The monitor is premultiplied Android UI. Keep its rounded corners
            // and skip video reconstruction even when magnified.
            vec2 st = (uTexMat * vec4(sampleUv.x, 1.0 - sampleUv.y, 0.0, 1.0)).xy;
            vec2 tap = 0.25 * (dFdx(st) + dFdy(st));
            tex = 0.5 * (texture(uTex, st - tap) + texture(uTex, st + tap));
            tex.rgb /= max(tex.a, 0.001);
        } else if (!fisheyeOut) {
            if (uSharpness > 0.0 && max(footprint.x, footprint.y) < 1.0) {
                // Pass 1 at the projected eye resolution. RCAS follows the eye resolve.
                tex.rgb = easu(sampleUv, lower, upper);
            } else {
                vec2 q = sampleUv * uTexSize;
                vec2 lo = lower * uTexSize + 0.5, hi = upper * uTexSize - 0.5;
                vec2 a = (0.375*dx + 0.125*dy) * uTexSize;
                vec2 b = (0.375*dy - 0.125*dx) * uTexSize;
                tex.rgb = 0.25 * (easuLoad(q+a,lo,hi) + easuLoad(q-a,lo,hi)
                                + easuLoad(q+b,lo,hi) + easuLoad(q-b,lo,hi));
            }
            if (uLocalSr) {
                bool wrapX = uStereoMode == 6 || uStereoMode == 7 || uStereoMode == 10;
                float detail = srDetail(uTexMat, uTexSize, sampleUv, lower, upper,
                    wrapX, uSrCast, false, footprint, vViewRay.xy / vViewRay.z, tex.rgb);
                tex.rgb = clamp(tex.rgb + detail, 0.0, 1.0);
            }
        }
    } else if (uIsHud != 0) {
        discard;
    } else {
        // Smoked-obsidian spatial glass canvas (100% static — zero moving/drifting light effects)
        vec2 cp = sp / max(vec2(aspect * 0.5, 0.5), vec2(0.25));
        float r2 = dot(cp, cp);
        vec3 baseEdge = vec3(0.010, 0.013, 0.021);
        vec3 baseMid  = vec3(0.032, 0.040, 0.058);
        vec2 liftCtr = cp - vec2(-0.08, -0.22);
        vec3 bg = mix(baseMid, baseEdge, smoothstep(0.0, 1.45, dot(liftCtr, liftCtr) * 0.85));

        // Subtle static ambient depth clouds (deep sapphire + muted warm pearl-amethyst)
        vec2 c1 = vec2(-0.38, -0.18);
        vec2 c2 = vec2( 0.36,  0.22);
        float cloud1 = exp(-dot(cp - c1, cp - c1) * 1.65);
        float cloud2 = exp(-dot(cp - c2, cp - c2) * 1.95);
        bg += vec3(0.038, 0.072, 0.135) * cloud1 * 0.62;
        bg += vec3(0.072, 0.062, 0.092) * cloud2 * 0.55;

        // Delicate diagonal optical-glass sheen + whisper-fine top inner edge highlight
        float diag = cp.x * 0.62 + cp.y * 0.78;
        float sheen = smoothstep(-0.95, 0.10, diag) * smoothstep(0.75, -0.15, diag) * (1.0 - smoothstep(0.5, 1.5, r2) * 0.45);
        bg += vec3(0.11, 0.13, 0.17) * sheen * 0.32;
        float topInner = exp(-sq(clamp(uv.y, 0.0, 1.0) * 26.0)) * (0.65 + 0.35 * (1.0 - abs(clamp(uv.x, 0.0, 1.0) - 0.5) * 1.6));
        bg += vec3(0.45, 0.52, 0.62) * max(0.0, topInner) * 0.09;

        // Sculpted frosted-platinum right-pointing rounded triangle play icon (NO circle / NO ring)
        // Or animated loading spinner when Cinema is resolving/buffering a video before the first frame arrives
        if (uStereoMode < 5) {
            float triScale = min(1.0, aspect * 1.05);
            if (uCinemaOverlayState == 2) {
                float spR = 0.076 * triScale;
                float spThick = 0.0115 * triScale;
                float r = length(sp);
                float ringDist = abs(r - spR);
                float ringMask = smoothstep(spThick + 0.0025, spThick - 0.0025, ringDist);
                bg = mix(bg, vec3(0.55, 0.68, 0.82), ringMask * 0.24);
                float ang = fract((atan(sp.y, sp.x) / 6.2831853) - uTime * 0.72);
                float arc = smoothstep(0.28, 0.97, ang) * (1.0 - smoothstep(0.97, 1.0, ang));
                float arcGlow = exp(-ringDist * (72.0 / max(0.25, triScale))) * arc * 0.35;
                vec3 arcCol = mix(vec3(0.40, 0.92, 0.85), vec3(0.95, 0.98, 1.00), smoothstep(0.65, 0.98, ang));
                bg += arcCol * arcGlow;
                bg = mix(bg, arcCol, ringMask * arc * 0.96);
            } else {
                vec2 tp = sp - vec2(0.010 * triScale, 0.0); // optical centroid nudged slightly right
                float triR = 0.086 * triScale;
                float cornerR = 0.013 * triScale;
                float triSd = sdRightTriangle(tp, triR) - cornerR;
                float triShSd = sdRightTriangle(tp - vec2(0.0, 0.011 * triScale), triR) - cornerR;

                float hovDist = length((uHitUv - vec2(0.5)) * vec2(aspect, 1.0));
                float hovBoost = (uHoverAlpha > 0.01) ? smoothstep(0.18, 0.06, hovDist) * clamp(uHoverAlpha, 0.0, 1.0) : 0.0;

                // Pure diffuse soft backlight halo behind triangle (no ring/circle border!)
                float backGlow = exp(-dot(tp, tp) * (42.0 / max(0.25, triScale * triScale))) * (0.085 + 0.075 * hovBoost);
                bg += vec3(0.58, 0.72, 0.88) * backGlow;

                // Soft offset drop shadow for physical glass elevation
                float shMask = smoothstep(0.022 * triScale, -0.002, triShSd) * 0.55;
                bg = mix(bg, vec3(0.0), shMask);

                // Machined frosted-platinum vertical gradient + subtle upper-left bevel highlight
                float triMask = smoothstep(0.0022, -0.0022, triSd);
                if (triMask > 0.001) {
                    float vGrad = clamp(0.5 - tp.y / (triR * 1.75), 0.0, 1.0);
                    vec3 triCol = mix(vec3(0.70, 0.78, 0.88), vec3(0.96, 0.98, 1.00), vGrad);
                    float bevelTop = smoothstep(-0.009 * triScale, 0.0, triSd) * clamp(0.65 - tp.y * 5.0, 0.0, 1.0);
                    triCol += vec3(0.14, 0.16, 0.18) * bevelTop;
                    triCol = mix(triCol, vec3(1.0, 1.0, 1.0), hovBoost * 0.25);
                    bg = mix(bg, triCol, triMask * mix(0.88, 0.98, hovBoost));
                }
            }
        }

        // Smooth dim adaptation when lights are off + subtle 1/255 dither to prevent 8-bit dark banding
        bg *= mix(0.48, 1.0, roomLight);
        float dither = (fract(sin(dot(gl_FragCoord.xy, vec2(12.9898, 78.233))) * 43758.5453) - 0.5) / 255.0;
        bg = max(vec3(0.0), bg + vec3(dither));

        tex = vec4(bg, 1.0);
    }

    vec3 col = tex.rgb;
    float alpha = tex.a;
    vec3 outCol = col;
    float outA = alpha;
    if (uIsHud == 0 && uStereoMode >= 5 && uHasFrame != 0) {
        outA = 1.0;
    }

    // Rounded spatial glass chassis + ultra-thin hairline bezel + external 4-corner & bottom handles (skip on VR180/360)
    if (uIsHud == 0 && uStereoMode < 5) {
        vec2 hb = vec2(aspect * 0.5, 0.5);
        float cr = min(0.022, min(hb.x, hb.y) * 0.16);
        vec2 q = abs(sp) - (hb - vec2(cr));
        float sd = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cr;

        float aa = clamp(0.75 * fwidth(sd), 0.0001, 0.015);
        float edgeAA = 1.0 - smoothstep(-aa, aa, sd);
        float anyGrab = (uGrabbed > 0.5) ? 1.0 : 0.0;
        float isResizeGrab = (uGrabbed > 1.5) ? 1.0 : 0.0;
        bool isMoveGrab = (uGrabbed > 0.5 && uGrabbed < 1.5);

        // Ultra-thin machined glass hairline bezel (nearly invisible when lights are off for full immersion)
        float rimWidth = max(aa, mix(0.0012, 0.0028, anyGrab));
        float rimMask = smoothstep(-rimWidth - aa, -rimWidth + aa, sd);
        float topSpec = (1.0 - smoothstep(0.0, 0.35, uv.y)) * 0.22;
        vec3 idleRim = vec3(0.54 + 0.28 * topSpec);
        vec3 grabRim = mix(vec3(0.55, 0.96, 0.92), vec3(0.98, 0.88, 0.52), isResizeGrab);
        float idleRimBase = mix(0.0, 0.025, smoothstep(0.01, 0.08, uDim));
        float rimStrength = mix(mix(idleRimBase, 0.14, roomLight), 0.78, anyGrab);
        col = mix(col, mix(idleRim, grabRim, anyGrab), rimMask * rimStrength);

        outCol = col;
        outA = alpha * edgeAA;

        // Proximity-revealed external 4-corner & bottom drag-handle states (identical to Direct Compositor)
        float safeAsp = clamp(aspect, 0.45, 2.5);
        float hbx = safeAsp * 0.5;
        float hby = 0.5;
        float armLen = min(0.15, min(hbx, hby) * 0.48);
        int hovCorner = -1;
        bool hovCornerDirect = false;
        if (uHoverAlpha > 0.04) {
            vec2 hsp = (uHitUv - 0.5) * vec2(safeAsp, 1.0);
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
        bool hovBottomBarDirect = (uHoverAlpha > 0.04) && (hovCorner < 0)
            && (abs(uHitUv.x - 0.5) <= barHalfU)
            && (uHitUv.y >= 1.005 && uHitUv.y <= 1.105);
        bool hovBottomBar = hovBottomBarDirect || ((uHoverAlpha > 0.04) && (hovCorner < 0)
            && (abs(uHitUv.x - 0.5) <= barHalfU)
            && (uHitUv.y >= 0.94 && uHitUv.y <= 1.11));
        bool hovTopBarDirect = (uHoverAlpha > 0.04) && (hovCorner < 0)
            && (abs(uHitUv.x - 0.5) <= barHalfU)
            && (uHitUv.y >= -0.105 && uHitUv.y <= -0.005);
        bool hovTopBar = hovTopBarDirect || ((uHoverAlpha > 0.04) && (hovCorner < 0)
            && (abs(uHitUv.x - 0.5) <= barHalfU)
            && (uHitUv.y >= -0.11 && uHitUv.y <= 0.06));

        // External 4-corner curved resize/depth arc strictly OUTSIDE the screen border (sd = 0.022)
        int arcCorner = (isResizeGrab > 0.5) ? int(uGrabbed - 1.5) : hovCorner;
        if (arcCorner >= 0) {
            int pxCorner = (uv.x > 0.5 ? 1 : 0) + (uv.y > 0.5 ? 2 : 0);
            if (pxCorner == arcCorner) {
                vec2 cd = hb - abs(sp);
                float arm = min(0.125, min(hb.x, hb.y) * 0.44);
                float armMask = smoothstep(arm + 0.012, arm - 0.012, max(cd.x, cd.y));
                float th = mix(0.0042, 0.0058, isResizeGrab);
                float arcDist = abs(sd - 0.022);
                float arcShadow = smoothstep(th + 0.009, th, arcDist) * 0.35;
                float ring = smoothstep(th + 0.0018, th - 0.0010, arcDist);
                float hA = clamp(uHoverAlpha, 0.0, 1.0);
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
                overLayer(outCol, outA, vec3(0.01, 0.02, 0.04), arcShadow * armMask * aAlpha);
                overLayer(outCol, outA, aCol, ring * armMask * aAlpha);
            }
        }

        // External floating top & bottom drag bars strictly OUTSIDE the screen (sp.y = +/-0.552)
        bool grabTopBar = isMoveGrab && (uHitUv.y < 0.5);
        bool grabBottomBar = isMoveGrab && (uHitUv.y >= 0.5);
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
                pAlpha = clamp(uHoverAlpha, 0.0, 1.0) * 0.96;
            } else {
                pillCol = vec3(0.84, 0.90, 0.96);
                pAlpha = clamp(uHoverAlpha, 0.0, 1.0) * 0.56;
            }
            overLayer(outCol, outA, vec3(0.01, 0.02, 0.04), pillShadow * pAlpha);
            overLayer(outCol, outA, pillCol, pill * pAlpha);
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
                pAlpha = clamp(uHoverAlpha, 0.0, 1.0) * 0.96;
            } else {
                pillCol = vec3(0.84, 0.90, 0.96);
                pAlpha = clamp(uHoverAlpha, 0.0, 1.0) * 0.56;
            }
            overLayer(outCol, outA, vec3(0.01, 0.02, 0.04), pillShadow * pAlpha);
            overLayer(outCol, outA, pillCol, pill * pAlpha);
        }

        // Unified hollow ring reticle gliding seamlessly across screen & external handles
        if (uHoverAlpha > 0.01) {
            vec2 dv = vec2((uv.x - uHitUv.x) * aspect, uv.y - uHitUv.y);
            float d = length(dv);
            float a = clamp(uHoverAlpha, 0.0, 1.0);
            float shadow = smoothstep(0.017, 0.012, d) * smoothstep(0.006, 0.010, d) * 0.36;
            float ring = smoothstep(0.0032, 0.0010, abs(d - 0.0115));
            vec3 retCol = (hovCornerDirect || isResizeGrab > 0.5 || isMoveGrab)
                ? vec3(0.55, 0.98, 0.94)
                : vec3(0.92, 0.98, 1.0);
            overLayer(outCol, outA, vec3(0.0), shadow * a);
            overLayer(outCol, outA, retCol, ring * 0.84 * a);
        }
    } else if (uIsHud != 0 && uGrabbed > 0.5) {
        // Subtle luminous cyan drag indicator along bottom edge of HUD while dragging HUD in 3D space
        vec2 gp = sp - vec2(0.0, 0.482);
        vec2 gq = abs(gp) - vec2(min(0.22, aspect * 0.18), 0.0065);
        float gsd = length(max(gq, 0.0)) + min(max(gq.x, gq.y), 0.0) - 0.0065;
        float pill = smoothstep(0.0030, -0.0015, gsd);
        outCol = mix(outCol, vec3(0.42, 1.0, 0.90), pill * 0.95);
        outA = max(outA, pill * 0.92);
    }

    // HUD / sphere reticle fallback (content windows already rendered their unified reticle above)
    if (uHoverAlpha > 0.01 && (uIsHud != 0 || uStereoMode >= 5)) {
        vec2 dv = vec2((uv.x - uHitUv.x) * aspect, uv.y - uHitUv.y);
        float d = length(dv);
        float a = clamp(uHoverAlpha, 0.0, 1.0);
        if (uIsHud != 0) {
            float ring = smoothstep(0.0055, 0.0018, abs(d - 0.017));
            float core = smoothstep(0.0055, 0.0018, d) * 0.85;
            float ret = clamp(ring + core, 0.0, 1.0) * a;
            outCol = mix(outCol, vec3(0.45, 1.0, 0.92), ret);
            outA = max(outA, ret * 0.95);
        } else {
            float shadow = smoothstep(0.017, 0.012, d) * smoothstep(0.006, 0.010, d) * 0.36;
            float ring = smoothstep(0.0032, 0.0010, abs(d - 0.0115));
            outCol = mix(outCol, vec3(0.0), shadow * a);
            outCol = mix(outCol, vec3(0.92, 0.98, 1.0), ring * 0.78 * a);
        }
    }

    if (outA < 0.01) discard;
    fragColor = vec4(outCol, outA);
}
)GLSL";

static constexpr const char* kRayVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uVP;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uVP * vec4(aPos, 1.0);
}
)GLSL";

static constexpr const char* kRayFrag = R"GLSL(#version 300 es
precision highp float;
in vec2 vUv;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    float r = abs(vUv.x);
    float core = smoothstep(0.48, 0.12, r);
    float glow = smoothstep(1.0, 0.18, r);
    float endFade = smoothstep(0.0, 0.06, vUv.y);
    float tipGlow = smoothstep(0.92, 1.0, vUv.y) * 0.35;
    vec3 col = mix(uColor.rgb, vec3(0.94, 1.0, 0.99), core * 0.68 + tipGlow);
    float a = clamp((glow * 0.72 + core * 0.60) * endFade * uColor.a, 0.0, 1.0);
    if (a < 0.05) discard;
    fragColor = vec4(col, a);
}
)GLSL";

static constexpr const char* kModelVert = R"GLSL(#version 300 es
precision highp float;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNorm;
layout(location = 2) in vec2 aUv;
uniform mat4 uMVP;
uniform mat4 uModel;
out vec3 vNormW;
out vec2 vUv;
void main() {
    vNormW = normalize(mat3(uModel) * aNorm);
    vUv = aUv;
    gl_Position = uMVP * vec4(aPos, 1.0);
}
)GLSL";

static constexpr const char* kModelFrag = R"GLSL(#version 300 es
precision highp float;
in vec3 vNormW;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTex;
uniform int uUseTex;
uniform vec4 uTint;
void main() {
    vec3 n = normalize(vNormW);
    vec3 lKey = normalize(vec3(0.45, 0.78, 0.42));
    vec3 lFill = normalize(vec3(-0.60, 0.30, -0.74));
    float diff = max(dot(n, lKey), 0.0) * 0.72 + max(dot(n, lFill), 0.0) * 0.30;
    float hemi = 0.36 + 0.16 * (n.y * 0.5 + 0.5);
    vec3 baseCol = (uUseTex != 0) ? texture(uTex, vUv).rgb : vec3(0.32, 0.78, 0.96);
    vec3 lit = baseCol * (hemi + diff) * uTint.rgb;
    fragColor = vec4(clamp(lit, 0.0, 1.0), uTint.a);
}
)GLSL";

// -----------------------------------------------------------------------------
// GL helpers
// -----------------------------------------------------------------------------
static GLuint compileShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetShaderInfoLog(s, sizeof(log), nullptr, log);
        LOGE("Shader compile error: %s", log);
    }
    return s;
}

static GLuint linkProgram(const char* vs, const char* fs) {
    GLuint v = compileShader(GL_VERTEX_SHADER, vs);
    GLuint f = compileShader(GL_FRAGMENT_SHADER, fs);
    GLuint p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glLinkProgram(p);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[512];
        glGetProgramInfoLog(p, sizeof(log), nullptr, log);
        LOGE("Program link error: %s", log);
    }
    glDeleteShader(v);
    glDeleteShader(f);
    return p;
}

// -----------------------------------------------------------------------------
// Engine State
// -----------------------------------------------------------------------------
class VrEngine {
public:
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglSurface = EGL_NO_SURFACE;
    ANativeWindow* nativeWin = nullptr;
    int surfaceW = 3200;
    int surfaceH = 1600;

    // Offscreen per-eye FBOs (1536x1536 + 2x MSAA -> 3.55x less MSAA bandwidth than 2048x2048 4x while
    // matching CV10's 1600x1600 panel for controllers/rays; Main Screen & HUD bypass eyeFbo at native PPI!)
    int eyeW = 1536;
    int eyeH = 1536;
    GLuint eyeFbo[2] = {};
    GLuint eyeColor[2] = {};
    GLuint eyeDepth[2] = {};
    GLuint eyeMsaaFbo[2] = {};
    GLuint eyeMsaaColor[2] = {};
    GLuint eyeMsaaDepth[2] = {};
    int eyeMsaaSamples = 0;

    // Lightweight backdrop-only eye FBOs (1024x1024, non-MSAA, no depth, no mipmaps) for 90Hz headroom
    int bgEyeW = 1024;
    int bgEyeH = 1024;
    GLuint bgEyeFbo[2] = {};
    GLuint bgEyeColor[2] = {};
    bool bgCacheValid = false;
    int bgCacheFramesAgo = 0;
    float bgCacheDim = -1.0f;
    Quat bgCacheHeadQ = Quat::identity();
    float bgCacheFovY = -1.0f;
    float bgCacheIpd = -1.0f;
    uint32_t bgCacheEnvVersion = 0;

    static constexpr int kWarpVariantCount = 6; // [0..2]=Planar(Fast,SGSR,LocalSR), [3..5]=Sphere(Fast,SGSR,LocalSR)
    GLuint progDome = 0, progFloor = 0, progEnvPano = 0, progEnvMesh = 0, progWin = 0, progRay = 0, progModel = 0;
    GLuint progWarp[kWarpVariantCount] = {};
    GLuint vaoDome = 0, vboDome = 0, iboDome = 0;
    int domeIndexCount = 0;
    GLuint vaoFloor = 0, vboFloor = 0;
    GLuint vaoRay = 0, vboRay = 0;
    GLuint vaoEmpty = 0;
    ScreenDepth depth;
    CinemaAiSr cinemaSr;
    VideoEffects video;
    int videoFi = 0;
    float cinemaFps = 0;
    int presentedDepthSlot = -1;
    float presentedDepthInset = 0.f;
    GLuint probeProgram = 0, sizeProgram = 0, probeFbo = 0;
    GLuint panelProgram = 0;
    // Diagnostic only. Pixel coordinates must not pass through the lens warp or the video filter.
    bool drawPanelChart() {
        EGLint width, height;
        if (!eglQuerySurface(eglDisplay, eglSurface, EGL_WIDTH, &width) ||
            !eglQuerySurface(eglDisplay, eglSurface, EGL_HEIGHT, &height) ||
            width != 3200 || height != 1600) return false;
        if (!panelProgram) {
            panelProgram = linkProgram(kWarpVertShader, R"GLSL(#version 300 es
precision highp float;
out vec4 color;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy) % 1600 - 800;
    vec3 rgb = vec3(0.0);
    if (abs(p.x) < 320 && abs(p.y) < 320) {
        if (p.y >= 80) {
            int line = p.x < 0 ? p.x : p.y;
            rgb = vec3(float((line + (abs(p.x) / 80)) & 1));
        } else if (p.y >= -80) {
            rgb = p.x < -160 ? vec3(1,0,0) : p.x < 0 ? vec3(0,1,0)
                : p.x < 160 ? vec3(0,0,1) : vec3(1);
        } else {
            int line = (p.x < 0 ? p.x : p.y) & 15;
            rgb = vec3(line == 0, line == 4, line == 8);
        }
    }
    color = vec4(rgb, 1.0);
}
)GLSL");
            GLint linked = 0;
            glGetProgramiv(panelProgram, GL_LINK_STATUS, &linked);
            if (!linked) {
                glDeleteProgram(panelProgram);
                panelProgram = 0;
                return false;
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, width, height);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glUseProgram(panelProgram);
        glBindVertexArray(vaoEmpty);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        return glGetError() == GL_NO_ERROR && eglSwapBuffers(eglDisplay, eglSurface) == EGL_TRUE;
    }
    GLuint trimBuffer = 0;
    GLsync trimFence = nullptr;
    int trimEpoch = -1;
    uint64_t trimFrame = 0;
    BlackBars trimDetector;
    // The layout probe, OES size check and black-bar detector share the same raw source.

    bool readOesProbe(int slot, uint8_t* rgba, bool sizeOnly, int width=64, int height=64, const float* crop=nullptr) {
        GLuint texture;
        float matrix[16];
        {
            std::lock_guard<std::mutex> lock(stateMu);
            if (!windows[slot].hasFrame) return false;
            texture = windows[slot].oesTexId;
            std::memcpy(matrix, texMats[slot], sizeof(matrix));
        }
        // Read the latched texture, independent of player metadata and producer defaults.
        static constexpr const char* sizeFrag = R"GLSL(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform highp samplerExternalOES uSource;
out vec4 color;
void main() {
    highp ivec2 s = textureSize(uSource, 0);
    color = vec4(s & 255, s >> 8) / 255.0;
}
)GLSL";
        GLuint& program = sizeOnly ? sizeProgram : probeProgram;
        if (!program) {
            program = linkProgram(kWarpVertShader, sizeOnly ? sizeFrag : kDepthCapture);
            GLint linked = 0;
            glGetProgramiv(program, GL_LINK_STATUS, &linked);
            if (!linked) {
                glDeleteProgram(program);
                program = 0;
                return false;
            }
        }
        if (!probeFbo) {
            glGenFramebuffers(1, &probeFbo);
            glBindFramebuffer(GL_FRAMEBUFFER, probeFbo);
            GLuint color;
            glGenRenderbuffers(1, &color);
            glBindRenderbuffer(GL_RENDERBUFFER, color);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, BlackBars::W*2, BlackBars::H*2);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, color);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteRenderbuffers(1, &color); // attachment owns the remaining reference
        }
        glBindFramebuffer(GL_FRAMEBUFFER, probeFbo);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            return false;
        }
        if (sizeOnly) width = height = 1;
        glViewport(0, 0, width, height);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture);
        glUniform1i(glGetUniformLocation(program, "uSource"), 2);
        if (!sizeOnly) {
            glUniformMatrix4fv(glGetUniformLocation(program, "uMatrix"), 1, GL_FALSE, matrix);
            if (crop) glUniform4fv(glGetUniformLocation(program, "uCrop"), 1, crop);
            else glUniform4f(glGetUniformLocation(program, "uCrop"), 0, 0, 1, 1);
            glUniform2f(glGetUniformLocation(program, "uScale"), 1, 1);
        }
        glBindVertexArray(vaoEmpty);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        return glGetError() == GL_NO_ERROR;
    }
    uint64_t sourceFrames[kMaxWindows] = {};

    // GL thread only. Never wait on the GPU for a trim sample.
    int pollTrim(int slot, int epoch, bool once, const float* crop, jint* result) {
        if (epoch != trimEpoch) {
            if (trimFence) glDeleteSync(trimFence);
            trimFence = nullptr;
            trimDetector = {};
            trimEpoch = epoch;
            trimFrame = 0;
        }
        int mode;
        uint64_t frame;
        {
            std::lock_guard<std::mutex> lock(stateMu);
            if (!windows[slot].hasFrame) return 0;
            mode = windows[slot].stereoMode;
            frame = sourceFrames[slot];
        }
        const int cols=isSbsStereoMode(mode)?2:1;
        const int rows=isOuStereoMode(mode)?2:1;
        const int bytes=4*BlackBars::W*BlackBars::H*cols*rows;
        if (!trimFence) {
            if (!once && trimFrame == frame) return 0;
            if (!trimBuffer) {
                glGenBuffers(1,&trimBuffer);
                glBindBuffer(GL_PIXEL_PACK_BUFFER,trimBuffer);
                glBufferData(GL_PIXEL_PACK_BUFFER,8*BlackBars::W*BlackBars::H,nullptr,GL_STREAM_READ);
            } else glBindBuffer(GL_PIXEL_PACK_BUFFER,trimBuffer);
            bool ok=readOesProbe(slot,nullptr,false,BlackBars::W*cols,BlackBars::H*rows,crop);
            glBindBuffer(GL_PIXEL_PACK_BUFFER,0);
            if (!ok) return -1;
            trimFrame = frame;
            trimFence=glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE,0);
            return trimFence ? 0 : -1;
        }
        GLenum status=glClientWaitSync(trimFence,0,0);
        if (status==GL_TIMEOUT_EXPIRED) return 0;
        glDeleteSync(trimFence);
        trimFence=nullptr;
        if (status==GL_WAIT_FAILED) return -1;
        glBindBuffer(GL_PIXEL_PACK_BUFFER,trimBuffer);
        auto pixels=static_cast<const uint8_t*>(glMapBufferRange(GL_PIXEL_PACK_BUFFER,0,bytes,GL_MAP_READ_BIT));
        if (!pixels) { glBindBuffer(GL_PIXEL_PACK_BUFFER,0); return -1; }
        auto sample=BlackBars::measure(pixels,cols,rows);
        bool valid=glUnmapBuffer(GL_PIXEL_PACK_BUFFER)==GL_TRUE;
        glBindBuffer(GL_PIXEL_PACK_BUFFER,0);
        if (!valid) return -1;
        if (!once) trimDetector.update(sample);
        const auto& edges=once?sample.bars:trimDetector.trim;
        for (int i=0;i<4;i++) result[i]=std::lround(1000.f*edges[i]/(i%2?BlackBars::H:BlackBars::W));
        return 1;
    }
    struct {
        GLuint program = 0, mipProgram = 0, mipDownProgram = 0;
        GLuint texture = 0, fbo = 0, mipScratchTex = 0, mipScratchFbo = 0;
        GLint matrix, size, crop, grid;
        GLint mipMatrix, mipCrop, gap, mipGap;
        GLint mipDownSrcSize = -1, mipDownSrcLevel = -1, mipDownGrid = -1;
        float maxAniso = 1.0f;
        int mode = 0; // 0=none, 1=EASU upscale, 2=Linear-light Hardware Mipmap+AF
        int maxLevel = 0;
        bool mipped = false;
        EasuSize output{};
        int slot = -1;
        uint64_t frame = 0;
        SpatialWindow source;
    } easu;

    GLsync prevFrameSync = nullptr;

    // Optional EGL_ANDROID_get_frame_timestamps hooks for real external display present intervals
    bool hasEglFrameTimestamps = false;
    bool hasQueueTimes = false;
    int64_t pacingNs = 0, controllerLeadNs = 0;
    uint64_t pacedFrame = 0;
    int64_t previousSlackNs = 0;
    ControllerAim handAim[2];
    int handSequence = 0;
    PFNEGLGETNEXTFRAMEIDANDROIDPROC pfnGetNextFrameId = nullptr;
    PFNEGLGETFRAMETIMESTAMPSANDROIDPROC pfnGetFrameTimestamps = nullptr;
    struct Submitted {
        uint64_t frame, eglId;
        int periodUs;
        bool trace;
        int64_t cinemaHostNs, swapNs;
        bool controller;
        int seq;
        int64_t handNs, startNs, presentNs;
    };
    int64_t cinemaPresentNs = 0;
    float cinemaLatencySec = 0.f;
    Submitted submitted[8] = {};
    int pending = 0, oldest = 0;
    uint64_t surfaceEpoch = 0;
    Submitted previousPresent{};
    const char* presentSupport = "unsupported";
    int targetPeriodUs = 11111;
    // Previous late pose in primary-window coordinates. No saved scene colors or HUD.
    struct {
        int slot = -1;
        int stereoMode;
        uint32_t recenter;
        float eye[6];
        float rotation[9];
    } prevLayer{};
    bool hasPrevRenderedHeadQ = false;
    Quat prevRenderedHeadQ = Quat::identity();
    int prevRenderedTrackState = -1;
    int consecutiveHeadReuse = 0;
    uint32_t prevCadenceHeadSeq = 0;
    bool prevHandLiveDiag[2] = {false, false};
    int prevHandStateDiag[2] = {0, 0};
    bool hasLastValidHand[2] = {false, false};
    Quat lastValidHandQ[2] = {Quat::identity(), Quat::identity()};
    Vec3 lastValidHandP[2] = {{0, 0, 0}, {0, 0, 0}};
    uint64_t lastValidHandFrame[2] = {0, 0};
    int lastCadenceBurstFrame = -100;

    struct CachedWinMesh {
        GLuint vao = 0, vbo = 0, ibo = 0;
        int indexCount = 0;
        float width = -1.0f;
        float aspect = -1.0f;
        float curvature = -1.0f;
        float effDist = -1.0f;
        int stereoMode = -1;
        float verticalFov = 0.f;
        bool valid = false;
    };
    CachedWinMesh winMeshes[kMaxWindows];

    // Cached GL uniform locations (populated once in initGlResources -> zero per-frame string lookups)
    struct { GLint uVP = -1, uTime = -1, uDim = -1; } locDome;
    struct { GLint uVP = -1, uDim = -1, uTime = -1; } locFloor;
    struct { GLint uVP = -1, uEnvTex = -1, uDim = -1, uYawOffset = -1; } locEnvPano;
    struct { GLint uVP = -1, uYOffset = -1, uTex = -1, uUseTex = -1, uBaseColor = -1, uUnlit = -1, uDim = -1; } locEnvMesh;

    // Custom 360-deg panorama skybox & 3D glTF (.glb) Home environment state
    std::vector<uint8_t> envPanoRgba;
    int envPanoW = 0, envPanoH = 0;
    float envPanoYaw = 0.0f;
    bool envPanoEnabled = false;
    bool envPanoDirty = false;
    GLuint envPanoGlTex = 0;
    bool envPanoUploaded = false;
    GLuint bakedSkyTex = 0; // Pre-baked 2048x1024 static procedural starfield (1 texture fetch vs 36 FBM hashes/px!)

    struct EnvMeshPartCpu {
        std::vector<float> verts8;
        std::vector<uint32_t> indices;
        int texIdx = -1;
        float color[4] = {1.0f, 1.0f, 1.0f, 1.0f};
        bool unlit = false;
    };
    struct EnvMeshTexCpu {
        int w = 0, h = 0;
        std::vector<uint8_t> rgba;
    };
    struct EnvMeshPartGl {
        GLuint vao = 0, vbo = 0, ibo = 0;
        int indexCount = 0;
        int texIdx = -1;
        float color[4] = {1.0f, 1.0f, 1.0f, 1.0f};
        bool unlit = false;
    };
    std::vector<EnvMeshPartCpu> envMeshPartsStaging;
    std::vector<EnvMeshTexCpu> envMeshTexStaging;
    std::vector<EnvMeshPartCpu> envMeshPartsCpu;
    std::vector<EnvMeshTexCpu> envMeshTexCpu;
    float envMeshYOffset = -1.60f;
    bool envMeshEnabled = false;
    bool envMeshDirty = false;
    std::vector<EnvMeshPartGl> envMeshPartsGl;
    std::vector<GLuint> envMeshTexGl;
    bool envMeshUploaded = false;
    uint32_t envVersion = 0;
    std::atomic<bool> envAssetsDirty{false};
    struct {
        GLint uLocalSr = -1, uSrCast = -1;
        GLint uSharpness = -1, uMVP = -1, uTexMat = -1, uHasFrame = -1, uStereoMode = -1, uEye = -1;
        GLint uTexSize = -1, uUvCrop = -1, uEyeGap = -1, uHoverAlpha = -1, uAspect = -1, uHitUv = -1;
        GLint uIsHud = -1, uTime = -1, uGrabbed = -1, uDim = -1, uTex = -1, uCinemaOverlayState = -1;
    } locWin;
    struct { GLint uVP = -1, uColor = -1; } locRay;
    struct { GLint uMVP = -1, uModel = -1, uTex = -1, uUseTex = -1, uTint = -1; } locModel;

    // Original 6DoF FBX controller & separated virtual-hand meshes + textures
    struct GlCtrlMesh {
        GLuint vao = 0, vbo = 0, ibo = 0;
        int indexCount = 0;
        bool uploaded = false;
    };
    ControllerMeshData ctrlMeshCpu[2][2]; // [hand 0=L/1=R][kind 0=handle/1=virtual_hand]
    bool ctrlMeshDirty[2][2] = {{false, false}, {false, false}};
    GlCtrlMesh ctrlGlMesh[2][2];
    std::vector<uint8_t> ctrlTexRgba[2];
    int ctrlTexW[2] = {0, 0}, ctrlTexH[2] = {0, 0};
    bool ctrlTexDirty[2] = {false, false};
    GLuint ctrlGlTex[2] = {0, 0};
    bool ctrlTexUploaded[2] = {false, false};
    ControllerModelBinding ctrlBinding[2]; // calibrated=false until PULSAR supplies exact transform!
    bool ctrlPreviewEnabled = false;
    bool ctrlPreviewShowHand = false;
    struct WarpUniformLocs {
        GLint uEyeTex = -1, uEye = -1, uDist = -1, uDisp = -1;
        GLint uLocalSr = -1, uUpscaleMode = -1;
        GLint uVideoSharpness = -1, uCenterShift = -1, uSharpness = -1, uDim = -1, uEnableDistort = -1, uCv10Rotate = -1;
        GLint uHasSecondaryWin = -1, uHasEyeFg = -1, uTimewarpMat = -1;
        GLint uScreenDepth = -1, uDepthParams = -1, uDepthInset = -1, uDepthFillMode = -1;
        GLint uColorGradeEnabled = -1, uColorGain = -1, uColorParams = -1;
        GLint uStereoViewEye = -1, uStereoAlign = -1, uVideoTransform = -1, uSphereZoom = -1;
        GLint uScreenStyle = -1, uSubEyeMode = -1, uHudOpacity = -1;
        GLint uSubpixelShift = -1;
        GLint uEasuTex = -1, uEasuActive = -1;
        GLint uDirectTex = -1, uDirectSlot = -1, uDirectTexMat = -1, uDirectTexSize = -1;
        GLint uDirectEyeOrigL = -1, uDirectEyeOrigR = -1, uDirectRayRot = -1;
        GLint uPrevRayRot = -1, uPrevEyeOrig = -1, uTemporalAA = -1;
        GLint uDirectGeom = -1, uDirectStereoMode = -1, uDirectSwapEyes = -1;
        GLint uDirectUvCrop = -1, uEyeGap = -1, uDirectHover = -1, uDirectGrabbed = -1;
        GLint uCinemaOverlayState = -1, uTime = -1;
        GLint uSubTex = -1, uSubActive = -1, uSubTexMat = -1, uSubTexSize = -1;
        GLint uSubEyeOrigL = -1, uSubEyeOrigR = -1, uSubRayRot = -1, uSubGeom = -1;
        GLint uHudTex = -1, uHudActive = -1, uHudTexMat = -1, uHudTexSize = -1;
        GLint uHudEyeOrigL = -1, uHudEyeOrigR = -1, uHudRayRot = -1;
        GLint uHudGeom = -1, uHudHover = -1, uHudGrabbed = -1, uHudActiveBounds = -1;
    };
    WarpUniformLocs locWarp[kWarpVariantCount];

    Cv10Optics optics;
    ViewingTuning viewing;
    DepthConfig depthCfg;
    ImuFusion imu3dof;
    Pulsar6DofRuntime runtime6dof;

    std::mutex stateMu;
    SpatialWindow windows[kMaxWindows];
    float texMats[kMaxWindows][16];
    float cinemaDim = 1.0f; // 1.0 = starry home, 0.12 = dark theater
    int cinemaOverlayState = 0; // Cinema-only (slot 1): 0=none, 1=paused play icon, 2=buffering spinner
    float subtitleOffsetMeters = 0.0f; // Vertical shift (m) for independent Cinema-following subtitle layer
    float timeSec = 0.0f;

    // Virtual / physical pointer ray (yaw/pitch offset from head, gaze, or direct PULSAR 6DoF hand pose)
    float ptrYawDeg = 0.0f;
    float ptrPitchDeg = 0.0f;
    bool gazeMode = false;
    bool requirePulsar = false;
    int controlMode = CTRL_6DOF_DUAL;
    Cf20PoseState cf20Pose;
    HandPressState cf20PressState;
    float cf20PressLastPhoneU = 0.5f;
    float cf20PressLastPhoneV = 0.5f;
    bool cf20PressHasPhoneEnd = false;
    HandHit cf20LiveHit;
    float cf20StickY = 0.0f;
    bool cf20PrimaryHeld = false;
    float lastHeadYawRad = 0.0f;
    float prevGimbalYawDeg = 0.0f;
    bool hasPrevGimbalYaw = false;
    Quat lastHeadQ = Quat::identity();
    Vec3 lastHeadP{0.0f, 0.0f, 0.0f};

    // Smart Pure-Cinema Reticle & Auto-Fade State Machine:
    // - Zone visibility: looking at HUD always wakes reticle; looking at movie hides reticle in pure cinema
    // - 2.5s idle auto-fade: when screen interaction is on, reticle & ray smoothly fade out when still
    bool pureCinemaMode = false;
    bool screenInteractEnabled = false;
    bool hudCollapsed = false;
    float hudActiveMinV = 0.70f; // 0.84 collapsed pill, 0.70 dock only, 0.08 drawer open
    float hudActiveBounds[4] = {0.0f, 0.0f, 1.0f, 1.0f};
    Vec3 prevRayDir{0, 0, -1};
    bool hasPrevRayDir = false;
    float pointerIdleSec = 3.0f;
    float touchpadIdleSec = 99.0f; // Virtual touchpad ray stays OFF by default & OFF whenever 6DoF/controller is active
    float hudReticleAlpha = 0.0f;
    float contentReticleAlpha = 0.0f;
    float rayBeamAlpha = 0.0f;

    // External PULSAR PoseBridge 6DoF state (monotonic-clock expiry + P0-C timing telemetry)
    ExternalPoseState extPose;
    BareHandState bareHands;
    float gesturePressLastPhoneU[2] = {0.5f, 0.5f};
    float gesturePressLastPhoneV[2] = {0.5f, 0.5f};
    bool gesturePressHasPhoneEnd[2] = {false, false};
    RenderTimingStats renderStats;
    RenderTimingStats perfMonitorStats;
    int activeTrackingState = 0; // 0=3DoF/idle, 1=PULSAR Head 6DoF, 2=PULSAR Head+Hand 6DoF, 3=Waiting PULSAR

    // Hit query output for Java touch/HUD/gesture injection
    int hoveredWin = -1;
    float hoveredU = 0.5f;
    float hoveredV = 0.5f;

    // 6DoF Controller Ray Grab & Drag / 4-Corner Resize + Per-Hand Click State Machine
    static constexpr int kGrabHandCf20 = 2;
    int grabHand = -1;
    int grabSlot = -1;
    bool grabActive = false;
    bool grabEverMoved = false;
    bool grabIsResize = false;
    bool grabDidDepth = false;
    int grabCorner = -1;
    float grabResizeStartWidth = 2.4f;
    Vec3 grabResizeStartLocal{0, 0, 0};
    std::vector<UiUvRect> hudButtonRects; // Synced from VrHudOverlay; HUD buttons NEVER arm window drag!
    HandPressState pressState[2];
    HandHit handLiveHit[2];
    int lastActiveHand = 1;
    int64_t grabPressNs = 0;
    Cf20ScreenDrag cf20ScreenDrag;
    float grabU = 0.5f;
    float grabV = 0.5f;
    float grabHitDist = 2.0f;
    Vec3 grabStartDirFromAnchor{0, 0, -1};
    float grabStickX[2] = {0.0f, 0.0f};
    float grabStickY[2] = {0.0f, 0.0f};

    // Per-hand ray motion timestamps for smooth two-hand same-window cursor ownership
    Vec3 prevHandRayOrig[2] = {{0, 0, 0}, {0, 0, 0}};
    Vec3 prevHandRayDir[2] = {{0, 0, -1}, {0, 0, -1}};
    bool hasPrevHandRay[2] = {false, false};
    int64_t handMotionNs[2] = {0, 0};

    // Snapshot of the last committed render frame (reflects what the user ACTUALLY saw before press/release)
    struct CommittedFrameSnap {
        bool valid = false;
        uint64_t frameId = 0;
        int64_t frameNs = 0;
        int trackingState = 0;
        bool extHeadLive = false;
        uint32_t headPoseSeq = 0;
        bool handLive[2] = {false, false};
        int64_t handHostNs[2] = {0, 0};
        Vec3 handRayOrig[2] = {{0, 0, 0}, {0, 0, 0}};
        Vec3 handRayDir[2] = {{0, 0, -1}, {0, 0, -1}};
        HandHit handHit[2];
        int priCursorHand = -1;
        bool winHovered[kMaxWindows] = {};
        int winCursorOwner[kMaxWindows] = {-1, -1, -1, -1, -1, -1}; // -1=none, 0=L, 1=R, 2=3DoF
        float winHitU[kMaxWindows] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
        float winHitV[kMaxWindows] = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};
        float winYaw[kMaxWindows] = {};
        float winPitch[kMaxWindows] = {};
        float winDragYaw[kMaxWindows] = {};
        float winDragPitch[kMaxWindows] = {};
        float winDist[kMaxWindows] = {};
        bool winGrabbed[kMaxWindows] = {};
    };
    CommittedFrameSnap lastCommitted;
    uint64_t renderFrameCounter = 0;

    // Off-by-default diagnostic trace buffer (only populated when DebugLogger is enabled!)
    bool diagTraceEnabled = false;
    std::deque<std::string> diagTraces;
    int pressTraceHand = -1;
    int pressTraceLeft = 0;
    int dragTraceLeft = 0;

    static const char* slotTag(int slot) {
        switch (slot) {
            case 0: return "PHONE";
            case 1: return "CINEMA";
            case 2: return "PC";
            case 3: return "RES";
            case 4: return "HUD";
            default: return "NONE";
        }
    }

    static const char* fenceStatusTag(RenderTimingStats::FenceWaitStatus st) {
        switch (st) {
            case RenderTimingStats::FENCE_ALREADY:   return "ALREADY";
            case RenderTimingStats::FENCE_SATISFIED: return "SAT";
            case RenderTimingStats::FENCE_TIMEOUT:   return "TIMEOUT";
            case RenderTimingStats::FENCE_FAILED:    return "FAIL";
            default:                                 return "NONE";
        }
    }

    static const char* atwStatusTag(ExternalPoseState::AtwStatus st) {
        switch (st) {
            case ExternalPoseState::ATW_APPLIED:     return "OK";
            case ExternalPoseState::ATW_SAME_SEQ:    return "SAME";
            case ExternalPoseState::ATW_NOT_LIVE:    return "NOLIVE";
            case ExternalPoseState::ATW_RECENTER:    return "RECENTER";
            case ExternalPoseState::ATW_ANGLE_CLAMP: return "CLAMP";
            case ExternalPoseState::ATW_NON_FINITE:  return "NAN";
            case ExternalPoseState::ATW_FIXED_0DOF:  return "FIXED";
            default:                                 return "NONE";
        }
    }

    static const char* outcomeTag(int o) {
        switch (o) {
            case CLICK_NONE:  return "PRESS";
            case CLICK_OK:    return "CLICK";
            case CLICK_DRAG:  return "DRAG";
            case CLICK_EMPTY: return "EMPTY";
            case CLICK_LOST:  return "LOST";
            default:          return "UNK";
        }
    }

    void pushDiagLocked(const char* fmt, ...) {
        if (!diagTraceEnabled) return;
        char buf[640];
        va_list ap;
        va_start(ap, fmt);
        std::vsnprintf(buf, sizeof(buf), fmt, ap);
        va_end(ap);
        if (diagTraces.size() >= 128) diagTraces.pop_front();
        diagTraces.emplace_back(buf);
    }

    // Reads the true visible cursor from the last committed frame BEFORE any press/release mutation.
    void queryPreEventVisibleCursorLocked(int handIdx, int hitSlot, HandHit& outVis, int& outOwner) const {
        outVis = HandHit{};
        outOwner = -1;
        if (!lastCommitted.valid) return;
        int targetSlot = -1;
        if (hitSlot >= 0 && hitSlot < kMaxWindows && lastCommitted.winHovered[hitSlot]) {
            targetSlot = hitSlot;
        } else if (handIdx >= 0 && handIdx <= 1) {
            int prevHandSlot = lastCommitted.handHit[handIdx].slot;
            if (prevHandSlot >= 0 && prevHandSlot < kMaxWindows && lastCommitted.winHovered[prevHandSlot]) {
                targetSlot = prevHandSlot;
            }
        }
        if (targetSlot < 0) {
            for (int i = kMaxWindows - 1; i >= 0; --i) {
                if (lastCommitted.winHovered[i] && lastCommitted.winCursorOwner[i] == handIdx) {
                    targetSlot = i;
                    break;
                }
            }
        }
        if (targetSlot < 0) {
            for (int i = kMaxWindows - 1; i >= 0; --i) {
                if (lastCommitted.winHovered[i]) {
                    targetSlot = i;
                    break;
                }
            }
        }
        if (targetSlot >= 0 && targetSlot < kMaxWindows) {
            outVis.slot = targetSlot;
            outVis.u = lastCommitted.winHitU[targetSlot];
            outVis.v = lastCommitted.winHitV[targetSlot];
            outOwner = lastCommitted.winCursorOwner[targetSlot];
        }
    }

    bool isHudButtonAtLocked(float u, float v) const {
        if (hudCollapsed) return false; // Collapsed HUD expand pill supports tap-to-expand and press-drag-to-move
        if (hudButtonRects.empty()) return true; // Safe default until first HUD layout sync
        for (const auto& r : hudButtonRects) {
            if (r.contains(u, v)) return true;
        }
        return false;
    }

    float castRayLocked(const Vec3& orig, const Vec3& dir, const Vec3& headP,
                        int& outIdx, float& outU, float& outV, Vec3& outHit) const {
        float bt = 1e9f;
        outIdx = -1; outU = 0.5f; outV = 0.5f; outHit = orig + dir * 2.5f;
        if (windows[kSlotHud].visible && windows[kSlotHud].hasFrame) {
            float u = 0, v = 0; Vec3 hit{};
            float t = windows[kSlotHud].intersectRay(orig, dir, headP, u, v, hit);
            bool inActiveHud = (t > 0.0f) && (v >= hudActiveMinV)
                && (!hudCollapsed || (u >= 0.35f && u <= 0.65f));
            if (inActiveHud) { bt = t; outIdx = kSlotHud; outU = u; outV = v; outHit = hit; }
        }
        if (outIdx < 0) {
            for (int i = 0; i < kSlotHud; ++i) {
                if (i == kSlotSubtitle) continue;
                if (!windows[i].visible || windows[i].stereoMode >= STEREO_VR180) continue;
                float u = 0, v = 0; Vec3 hit{};
                float t = windows[i].intersectRay(orig, dir, headP, u, v, hit);
                if (t > 0.0f && t < bt) { bt = t; outIdx = i; outU = u; outV = v; outHit = hit; }
            }
        }
        return outIdx >= 0 ? bt : -1.0f;
    }

    Vec3 handRayOriginLocked(const ExternalPoseState::Sampled& ext, int handIdx) const {
        if (handIdx < 0 || handIdx > 1) return {0, 0, 0};
        return ctrlBinding[handIdx].rayOrigin(ext.handQ[handIdx], ext.handP[handIdx]);
    }

    HandHit castHandRayLocked(const ExternalPoseState::Sampled& ext, int handIdx, const Vec3& headP) const {
        HandHit h{};
        if (handIdx < 0 || handIdx > 1 || !ext.handLive[handIdx]) return h;
        Vec3 orig = handRayOriginLocked(ext, handIdx);
        Vec3 dir = ext.handQ[handIdx].rotate({0, 0, -1}).normalized();
        castRayLocked(orig, dir, headP, h.slot, h.u, h.v, h.worldHit);
        return h;
    }

    void clearAllInteractionStateLocked() {
        for (int i = 0; i < kMaxWindows; ++i) {
            windows[i].hovered = false;
            windows[i].grabbed = false;
            windows[i].resizing = false;
            windows[i].resizeCorner = -1;
        }
        hoveredWin = -1;
        hoveredU = 0.5f;
        hoveredV = 0.5f;
        hudReticleAlpha = 0.0f;
        contentReticleAlpha = 0.0f;
        rayBeamAlpha = 0.0f;
        grabHand = -1;
        grabSlot = -1;
        grabActive = false;
        grabEverMoved = false;
        grabIsResize = false;
        grabDidDepth = false;
        grabCorner = -1;
        pressState[0].reset();
        pressState[1].reset();
        cf20PressState.reset();
        cf20PressHasPhoneEnd = false;
        gesturePressHasPhoneEnd[0] = gesturePressHasPhoneEnd[1] = false;
        cf20LiveHit = HandHit{};
        cf20StickY = 0.0f;
        cf20Pose.resetActivity();
        cf20PrimaryHeld = false;
        handLiveHit[0] = HandHit{};
        handLiveHit[1] = HandHit{};
        hasPrevHandRay[0] = hasPrevHandRay[1] = false;
        hasPrevRayDir = false;
        grabStickX[0] = grabStickX[1] = 0.0f;
        grabStickY[0] = grabStickY[1] = 0.0f;
        pressTraceLeft = 0;
        dragTraceLeft = 0;
        lastCommitted.valid = false;
    }

    int findCf20CornerSlotLocked(int64_t nowNs) const {
        (void)nowNs;
        if (grabHand == kGrabHandCf20 && grabSlot >= 0 && grabSlot < kSlotHud && windows[grabSlot].visible) {
            return grabSlot;
        }
        return -1;
    }

    ControllerActionResult handleCf20Button(bool pressed) {
        ControllerActionResult res{};
        res.handIdx = kGrabHandCf20;
        int64_t nowNs = ExternalPoseState::monotonicNowNs();
        std::lock_guard<std::mutex> lk(stateMu);
        if (controlMode != CTRL_CF20 || !cf20Pose.isLive(nowNs)) {
            if (!pressed && cf20PressState.active) {
                cf20PressState.reset();
                cf20PressHasPhoneEnd = false;
                if (grabHand == kGrabHandCf20) {
                    if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                        windows[grabSlot].grabbed = false;
                        windows[grabSlot].resizing = false;
                        windows[grabSlot].resizeCorner = -1;
                    }
                    grabHand = -1;
                    grabSlot = -1;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = false;
                    grabDidDepth = false;
                    grabCorner = -1;
                }
                res.outcome = CLICK_LOST;
                return res;
            }
            res.outcome = CLICK_EMPTY;
            return res;
        }
        Vec3 hp = (cinemaLockMode == kLockFixed0Dof) ? Vec3{0, 0, 0} : lastHeadP;
        Quat cf20Q = cf20Pose.worldOrientation();
        Vec3 orig = cf20Pose.wristOrigin(hp);
        Vec3 dir = cf20Q.rotate({0, 0, -1}).normalized();
        cf20Pose.resetActivity();
        cf20PrimaryHeld = pressed;
        HandHit hit{};
        castRayLocked(orig, dir, hp, hit.slot, hit.u, hit.v, hit.worldHit);
        cf20LiveHit = hit;

        if (pressed) {
            cf20PressState.reset();
            cf20PressState.pressNs = nowNs;
            cf20PressState.active = true;
            cf20PressState.startedOnHit = (hit.slot >= 0);
            cf20PressState.startedWith6DofHand = false;
            cf20PressState.pressSlot = hit.slot;
            cf20PressState.pressU = hit.u;
            cf20PressState.pressV = hit.v;
            if (hit.slot == 0 && hit.u >= 0.0f && hit.u <= 1.0f && hit.v >= 0.0f && hit.v <= 1.0f) {
                cf20PressLastPhoneU = hit.u;
                cf20PressLastPhoneV = hit.v;
                cf20PressHasPhoneEnd = true;
            } else {
                cf20PressHasPhoneEnd = false;
            }
            if (hit.slot >= 0 && hit.slot < kMaxWindows) {
                windows[hit.slot].hovered = true;
                windows[hit.slot].hitU = hit.u;
                windows[hit.slot].hitV = hit.v;
                hoveredWin = hit.slot;
                hoveredU = hit.u;
                hoveredV = hit.v;
                bool isHudBtn = (hit.slot == kSlotHud) && isHudButtonAtLocked(hit.u, hit.v);
                const auto& gw = windows[hit.slot];
                bool isContent = (!gw.isHud && gw.stereoMode < STEREO_VR180);
                int hitCorner = isContent ? detectWindowResizeCorner(hit.u, hit.v, gw.aspect) : -1;
                bool hitDragBar = isContent && (hitCorner < 0) && isInWindowDragBar(hit.u, hit.v, gw.aspect);
                bool canGrab = (!isHudBtn) && (gw.isHud || hitCorner >= 0 || hitDragBar);
                if (canGrab) {
                    if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                        windows[grabSlot].grabbed = false;
                        windows[grabSlot].resizing = false;
                        windows[grabSlot].resizeCorner = -1;
                    }
                    grabHand = kGrabHandCf20;
                    if (hitDragBar) cf20ScreenDrag.begin(gw, hp, lastHeadQ, cf20Q);
                    grabSlot = hit.slot;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = (hitCorner >= 0);
                    grabDidDepth = false;
                    grabCorner = hitCorner;
                    grabResizeStartWidth = gw.effectiveWidth();
                    grabResizeStartLocal = gw.localPoint(hit.u, hit.v);
                    grabPressNs = nowNs;
                    grabU = hit.u;
                    grabV = hit.v;
                    grabHitDist = std::max(0.25f, (hit.worldHit - orig).len());
                    Vec3 anchor = (gw.followHead ? hp : Vec3{0, 0, 0}) + gw.worldOffset;
                    grabStartDirFromAnchor = (hit.worldHit - anchor).normalized();
                } else if (grabHand == kGrabHandCf20) {
                    if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                        windows[grabSlot].grabbed = false;
                        windows[grabSlot].resizing = false;
                        windows[grabSlot].resizeCorner = -1;
                    }
                    grabHand = -1;
                    grabSlot = -1;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = false;
                    grabDidDepth = false;
                    grabCorner = -1;
                }
            }
            res.outcome = CLICK_NONE;
            res.slot = hit.slot;
            res.u = hit.u;
            res.v = hit.v;
            res.pressSlot = hit.slot;
            res.pressU = hit.u;
            res.pressV = hit.v;
            res.visSlot = hit.slot;
            res.visU = hit.u;
            res.visV = hit.v;
            return res;
        } else {
            bool wasDragged = (grabHand == kGrabHandCf20 && grabEverMoved);
            if (!wasDragged && cf20PressState.active && cf20PressState.pressSlot == 0
                && cf20PressState.pressU >= 0.0f && cf20PressState.pressU <= 1.0f
                && cf20PressState.pressV >= 0.0f && cf20PressState.pressV <= 1.0f
                && cf20PressHasPhoneEnd
                && (hit.slot != 0 || hit.u < 0.0f || hit.u > 1.0f || hit.v < 0.0f || hit.v > 1.0f)) {
                hit.slot = 0;
                hit.u = std::max(0.015f, std::min(0.985f, cf20PressLastPhoneU));
                hit.v = std::max(0.015f, std::min(0.985f, cf20PressLastPhoneV));
            }
            HandHit preVis = hit;
            res = resolveControllerRelease(
                kGrabHandCf20, nowNs, cf20PressState,
                true, true, wasDragged, hit, preVis);
            if (res.outcome == CLICK_OK && res.slot >= 0 && res.slot < kMaxWindows) {
                windows[res.slot].hovered = true;
                windows[res.slot].hitU = res.u;
                windows[res.slot].hitV = res.v;
                hoveredWin = res.slot;
                hoveredU = res.u;
                hoveredV = res.v;
            }
            cf20PressState.reset();
            cf20PressHasPhoneEnd = false;
            if (grabHand == kGrabHandCf20) {
                if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                    windows[grabSlot].grabbed = false;
                    windows[grabSlot].resizing = false;
                    windows[grabSlot].resizeCorner = -1;
                }
                grabHand = -1;
                grabSlot = -1;
                grabActive = false;
                grabEverMoved = false;
                grabIsResize = false;
                grabDidDepth = false;
                grabCorner = -1;
                dragTraceLeft = 0;
            }
            return res;
        }
    }

    // Atomically evaluates per-hand press/release against THAT hand's own ray & visible cursor.
    // Returns structured ControllerActionResult so Java dispatches the exact hand's (slot, u, v)
    // without any async race against the other hand or next render frame.
    ControllerActionResult handleControllerButton(int handIdx, bool pressed) {
        ControllerActionResult res{};
        res.handIdx = handIdx;
        if (handIdx < 0 || handIdx > 1) {
            res.outcome = CLICK_EMPTY;
            return res;
        }
        int64_t nowNs = ExternalPoseState::monotonicNowNs();
        std::lock_guard<std::mutex> lk(stateMu);
        if (controlMode != CTRL_6DOF_DUAL) {
            res.outcome = CLICK_EMPTY;
            return res;
        }
        ExternalPoseState::Sampled ext = extPose.sample(nowNs);
        bool extSessionActive = ext.headLive || ext.handLive[0] || ext.handLive[1];
        Vec3 hp = (cinemaLockMode == kLockFixed0Dof) ? Vec3{0, 0, 0}
                : (ext.headLive ? ext.headP : Vec3{0, 0, 0});

        if (pressed) {
            pressState[handIdx].reset();
            pressState[handIdx].pressNs = nowNs;

            Vec3 curOrig = ext.handLive[handIdx] ? handRayOriginLocked(ext, handIdx) : Vec3{0, 0, 0};
            Vec3 curDir = ext.handLive[handIdx] ? ext.handQ[handIdx].rotate({0, 0, -1}).normalized() : Vec3{0, 0, -1};

            if (extSessionActive && !ext.handLive[handIdx]) {
                // Pressing hand is lost in active 6DoF session: never fall back to other hand or gaze!
                HandHit preVis{};
                int preVisOwner = -1;
                queryPreEventVisibleCursorLocked(handIdx, -1, preVis, preVisOwner);
                pressState[handIdx].lostDuringPress = true;
                pushDiagLocked(
                    "PRESS_LOST monoMs=%lld hand=%d track=%d live=(%d,%d) preVis=%s(owner=%d,%.4f,%.4f) lastFId=%llu",
                    (long long)(nowNs / 1000000LL), handIdx, activeTrackingState,
                    ext.handLive[0] ? 1 : 0, ext.handLive[1] ? 1 : 0,
                    slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v,
                    (unsigned long long)lastCommitted.frameId);
                res.outcome = CLICK_LOST;
                res.visSlot = preVis.slot;
                res.visU = preVis.u;
                res.visV = preVis.v;
                return res;
            }

            HandHit hit{};
            if (ext.handLive[handIdx]) {
                hit = castHandRayLocked(ext, handIdx, hp);
                handLiveHit[handIdx] = hit;
            } else {
                // Standalone 3DoF button-only fallback
                hit.slot = hoveredWin;
                hit.u = hoveredU;
                hit.v = hoveredV;
            }

            // Capture what the user ACTUALLY saw on the last committed frame BEFORE any press mutation!
            HandHit preVis{};
            int preVisOwner = -1;
            queryPreEventVisibleCursorLocked(handIdx, hit.slot, preVis, preVisOwner);

            if (diagTraceEnabled && lastCommitted.valid) {
                int wRef = (hit.slot >= 0) ? hit.slot
                         : ((preVis.slot >= 0) ? preVis.slot : lastCommitted.handHit[handIdx].slot);
                int64_t ageMs = (nowNs >= lastCommitted.frameNs) ? ((nowNs - lastCommitted.frameNs) / 1000000LL) : 0;
                int64_t handAgeMs = (ext.handLastHostNs[handIdx] > 0 && nowNs >= ext.handLastHostNs[handIdx])
                    ? ((nowNs - ext.handLastHostNs[handIdx]) / 1000000LL) : -1;
                const Vec3& pO = lastCommitted.handRayOrig[handIdx];
                const Vec3& pD = lastCommitted.handRayDir[handIdx];
                const HandHit& pH = lastCommitted.handHit[handIdx];
                if (wRef >= 0 && wRef < kMaxWindows) {
                    pushDiagLocked(
                        "PRE_FRAME fId=%llu ageMs=%lld hand=%d poseSeq=%u handAgeMs=%lld track=%d live=(%d,%d) priHand=%d "
                        "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) handHit=%s(%.4f,%.4f) "
                        "vis=%s(owner=%d,%.4f,%.4f) win=%s(y=%.2f,p=%.2f,dy=%.2f,dp=%.2f,d=%.2f,g=%d)",
                        (unsigned long long)lastCommitted.frameId, (long long)ageMs, handIdx,
                        lastCommitted.headPoseSeq, (long long)handAgeMs,
                        lastCommitted.trackingState,
                        lastCommitted.handLive[0] ? 1 : 0, lastCommitted.handLive[1] ? 1 : 0,
                        lastCommitted.priCursorHand,
                        pO.x, pO.y, pO.z, pD.x, pD.y, pD.z,
                        slotTag(pH.slot), pH.u, pH.v,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v,
                        slotTag(wRef), lastCommitted.winYaw[wRef], lastCommitted.winPitch[wRef],
                        lastCommitted.winDragYaw[wRef], lastCommitted.winDragPitch[wRef],
                        lastCommitted.winDist[wRef], lastCommitted.winGrabbed[wRef] ? 1 : 0);
                } else {
                    pushDiagLocked(
                        "PRE_FRAME fId=%llu ageMs=%lld hand=%d poseSeq=%u handAgeMs=%lld track=%d live=(%d,%d) priHand=%d "
                        "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) handHit=NONE vis=%s(owner=%d,%.4f,%.4f)",
                        (unsigned long long)lastCommitted.frameId, (long long)ageMs, handIdx,
                        lastCommitted.headPoseSeq, (long long)handAgeMs,
                        lastCommitted.trackingState,
                        lastCommitted.handLive[0] ? 1 : 0, lastCommitted.handLive[1] ? 1 : 0,
                        lastCommitted.priCursorHand,
                        pO.x, pO.y, pO.z, pD.x, pD.y, pD.z,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v);
                }
            }

            pressState[handIdx].active = true;
            pressState[handIdx].startedOnHit = (hit.slot >= 0);
            pressState[handIdx].startedWith6DofHand = ext.handLive[handIdx];
            pressState[handIdx].pressSlot = hit.slot;
            pressState[handIdx].pressU = hit.u;
            pressState[handIdx].pressV = hit.v;

            // Only transfer lastActiveHand & grab ownership if the other hand isn't actively holding/dragging!
            int otherHand = 1 - handIdx;
            bool otherHandBusy = pressState[otherHand].active || (grabHand == otherHand && grabActive);
            bool otherOwnsTargetSlot = (hit.slot >= 0)
                && ((pressState[otherHand].active && pressState[otherHand].pressSlot == hit.slot)
                    || (grabHand == otherHand && grabActive && grabSlot == hit.slot));
            if (!otherHandBusy) {
                lastActiveHand = handIdx;
            }
            if (hit.slot >= 0 && hit.slot < kMaxWindows) {
                if (!otherOwnsTargetSlot) {
                    windows[hit.slot].hovered = true;
                    windows[hit.slot].hitU = hit.u;
                    windows[hit.slot].hitV = hit.v;
                    hoveredWin = hit.slot;
                    hoveredU = hit.u;
                    hoveredV = hit.v;
                }

                bool isHudBtn = (hit.slot == kSlotHud) && isHudButtonAtLocked(hit.u, hit.v);
                const auto& gw = windows[hit.slot];
                bool isContent = (!gw.isHud && gw.stereoMode < STEREO_VR180);
                int hitCorner = isContent ? detectWindowResizeCorner(hit.u, hit.v, gw.aspect) : -1;
                bool hitBottomBar = isContent && (hitCorner < 0) && isInWindowDragBar(hit.u, hit.v, gw.aspect);
                bool allowGrab = (!isHudBtn) && (gw.isHud || hitCorner >= 0 || hitBottomBar);
                if (!allowGrab) {
                    // Interior screen clicks & HUD buttons MUST NEVER initiate window dragging (zero click vs drag conflict!)
                    if (grabHand == handIdx) {
                        if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                            windows[grabSlot].grabbed = false;
                            windows[grabSlot].resizing = false;
                            windows[grabSlot].resizeCorner = -1;
                        }
                        grabHand = -1;
                        grabSlot = -1;
                        grabActive = false;
                        grabEverMoved = false;
                        grabIsResize = false;
                        grabDidDepth = false;
                        grabCorner = -1;
                    }
                } else if (ext.handLive[handIdx] && !otherHandBusy) {
                    if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                        windows[grabSlot].grabbed = false;
                        windows[grabSlot].resizing = false;
                        windows[grabSlot].resizeCorner = -1;
                    }
                    grabHand = handIdx;
                    grabSlot = hit.slot;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = (hitCorner >= 0);
                    grabDidDepth = false;
                    grabCorner = hitCorner;
                    grabResizeStartWidth = gw.effectiveWidth();
                    grabResizeStartLocal = gw.localPoint(hit.u, hit.v);
                    grabPressNs = nowNs;
                    grabU = hit.u;
                    grabV = hit.v;
                    grabHitDist = std::max(0.25f, (hit.worldHit - curOrig).len());
                    Vec3 anchor = (gw.followHead ? hp : Vec3{0, 0, 0}) + gw.worldOffset;
                    grabStartDirFromAnchor = (hit.worldHit - anchor).normalized();
                }
            }

            if (diagTraceEnabled) {
                int wRef = (hit.slot >= 0) ? hit.slot : preVis.slot;
                float dPreDu = (hit.slot >= 0 && preVis.slot == hit.slot) ? (hit.u - preVis.u) : 0.0f;
                float dPreDv = (hit.slot >= 0 && preVis.slot == hit.slot) ? (hit.v - preVis.v) : 0.0f;
                if (wRef >= 0 && wRef < kMaxWindows) {
                    const auto& gw = windows[wRef];
                    pushDiagLocked(
                        "PRESS monoMs=%lld hand=%d poseSeq=%u track=%d live=(%d,%d) rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) "
                        "hit=%s(%.4f,%.4f) preVis=%s(owner=%d,%.4f,%.4f) dPreVis=(%+.4f,%+.4f) grabH=%d grabS=%s anchor=(u=%.4f,v=%.4f,t=%.3f) "
                        "win=%s(y=%.2f,p=%.2f,dy=%.2f,dp=%.2f,d=%.2f)",
                        (long long)(nowNs / 1000000LL), handIdx, ext.headPoseSeq, activeTrackingState,
                        ext.handLive[0] ? 1 : 0, ext.handLive[1] ? 1 : 0,
                        curOrig.x, curOrig.y, curOrig.z, curDir.x, curDir.y, curDir.z,
                        slotTag(hit.slot), hit.u, hit.v,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v, dPreDu, dPreDv,
                        grabHand, slotTag(grabSlot), grabU, grabV, grabHitDist,
                        slotTag(wRef), gw.yawDeg, gw.pitchDeg, gw.dragYawDeg, gw.dragPitchDeg, gw.effectiveDistance());
                } else {
                    pushDiagLocked(
                        "PRESS monoMs=%lld hand=%d poseSeq=%u track=%d live=(%d,%d) rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) "
                        "hit=NONE preVis=%s(owner=%d,%.4f,%.4f)",
                        (long long)(nowNs / 1000000LL), handIdx, ext.headPoseSeq, activeTrackingState,
                        ext.handLive[0] ? 1 : 0, ext.handLive[1] ? 1 : 0,
                        curOrig.x, curOrig.y, curOrig.z, curDir.x, curDir.y, curDir.z,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v);
                }
                pressTraceHand = handIdx;
                pressTraceLeft = 4;
            }

            res.outcome = CLICK_NONE;
            res.slot = hit.slot;
            res.u = hit.u;
            res.v = hit.v;
            res.pressSlot = hit.slot;
            res.pressU = hit.u;
            res.pressV = hit.v;
            // Report TRUE pre-press visible cursor (from lastCommitted), NOT hit!
            res.visSlot = preVis.slot;
            res.visU = preVis.u;
            res.visV = preVis.v;
            return res;
        } else {
            bool wasDragged = (grabHand == handIdx && grabEverMoved);
            Vec3 curOrig = ext.handLive[handIdx] ? handRayOriginLocked(ext, handIdx) : Vec3{0, 0, 0};
            Vec3 curDir = ext.handLive[handIdx] ? ext.handQ[handIdx].rotate({0, 0, -1}).normalized() : Vec3{0, 0, -1};

            HandHit releaseHit{};
            if (ext.handLive[handIdx]) {
                releaseHit = castHandRayLocked(ext, handIdx, hp);
                handLiveHit[handIdx] = releaseHit;
            } else if (!extSessionActive) {
                releaseHit.slot = hoveredWin;
                releaseHit.u = hoveredU;
                releaseHit.v = hoveredV;
            }

            // Capture true visible cursor from lastCommitted BEFORE any release mutation!
            HandHit preVis{};
            int preVisOwner = -1;
            int visHintSlot = (pressState[handIdx].pressSlot >= 0) ? pressState[handIdx].pressSlot : releaseHit.slot;
            queryPreEventVisibleCursorLocked(handIdx, visHintSlot, preVis, preVisOwner);

            res = resolveControllerRelease(
                handIdx, nowNs, pressState[handIdx],
                ext.handLive[handIdx], extSessionActive, wasDragged, releaseHit, preVis);

            if (diagTraceEnabled) {
                int wRef = (res.slot >= 0) ? res.slot
                         : ((pressState[handIdx].pressSlot >= 0) ? pressState[handIdx].pressSlot : preVis.slot);
                float dRelDu = (releaseHit.slot >= 0 && releaseHit.slot == pressState[handIdx].pressSlot)
                    ? (releaseHit.u - pressState[handIdx].pressU) : 0.0f;
                float dRelDv = (releaseHit.slot >= 0 && releaseHit.slot == pressState[handIdx].pressSlot)
                    ? (releaseHit.v - pressState[handIdx].pressV) : 0.0f;
                if (wRef >= 0 && wRef < kMaxWindows) {
                    const auto& gw = windows[wRef];
                    pushDiagLocked(
                        "RELEASE monoMs=%lld hand=%d poseSeq=%u out=%s holdMs=%lld dragged=%d lostMid=%d live=(%d,%d) "
                        "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) relHit=%s(%.4f,%.4f) press=%s(%.4f,%.4f) "
                        "dPressRel=(%+.4f,%+.4f) preVis=%s(owner=%d,%.4f,%.4f) win=%s(dy=%.2f,dp=%.2f,d=%.2f)",
                        (long long)(nowNs / 1000000LL), handIdx, ext.headPoseSeq, outcomeTag(res.outcome), (long long)res.holdMs,
                        wasDragged ? 1 : 0, pressState[handIdx].lostDuringPress ? 1 : 0,
                        ext.handLive[0] ? 1 : 0, ext.handLive[1] ? 1 : 0,
                        curOrig.x, curOrig.y, curOrig.z, curDir.x, curDir.y, curDir.z,
                        slotTag(releaseHit.slot), releaseHit.u, releaseHit.v,
                        slotTag(pressState[handIdx].pressSlot), pressState[handIdx].pressU, pressState[handIdx].pressV,
                        dRelDu, dRelDv,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v,
                        slotTag(wRef), gw.dragYawDeg, gw.dragPitchDeg, gw.effectiveDistance());
                } else {
                    pushDiagLocked(
                        "RELEASE monoMs=%lld hand=%d poseSeq=%u out=%s holdMs=%lld dragged=%d lostMid=%d live=(%d,%d) "
                        "relHit=%s(%.4f,%.4f) preVis=%s(owner=%d,%.4f,%.4f)",
                        (long long)(nowNs / 1000000LL), handIdx, ext.headPoseSeq, outcomeTag(res.outcome), (long long)res.holdMs,
                        wasDragged ? 1 : 0, pressState[handIdx].lostDuringPress ? 1 : 0,
                        ext.handLive[0] ? 1 : 0, ext.handLive[1] ? 1 : 0,
                        slotTag(releaseHit.slot), releaseHit.u, releaseHit.v,
                        slotTag(preVis.slot), preVisOwner, preVis.u, preVis.v);
                }
            }

            if (res.outcome == CLICK_OK && res.slot >= 0 && res.slot < kMaxWindows) {
                // Keep window hover synced to dispatched click hit (without altering returned preVis!)
                windows[res.slot].hovered = true;
                windows[res.slot].hitU = res.u;
                windows[res.slot].hitV = res.v;
                hoveredWin = res.slot;
                hoveredU = res.u;
                hoveredV = res.v;
            }

            pressState[handIdx].reset();
            if (grabHand == handIdx) {
                if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                    windows[grabSlot].grabbed = false;
                    windows[grabSlot].resizing = false;
                    windows[grabSlot].resizeCorner = -1;
                }
                grabHand = -1;
                grabSlot = -1;
                grabActive = false;
                grabEverMoved = false;
                grabIsResize = false;
                grabDidDepth = false;
                grabCorner = -1;
                dragTraceLeft = 0;
            }
            if (pressTraceHand == handIdx) {
                pressTraceLeft = 0;
            }
            return res;
        }
    }

    // Atomically evaluates bare-hand pinch press/release in CTRL_GESTURE mode.
    // Strictly mutually exclusive with 6DoF physical controllers and CF20.
    ControllerActionResult handleGesturePinch(int handIdx, bool pressed) {
        ControllerActionResult res{};
        res.handIdx = handIdx;
        if (handIdx < 0 || handIdx > 1) {
            res.outcome = CLICK_EMPTY;
            return res;
        }
        int64_t nowNs = ExternalPoseState::monotonicNowNs();
        std::lock_guard<std::mutex> lk(stateMu);
        if (controlMode != CTRL_GESTURE) {
            res.outcome = CLICK_EMPTY;
            return res;
        }
        ExternalPoseState::Sampled ext = extPose.sample(nowNs);
        Vec3 hp = (cinemaLockMode == kLockFixed0Dof) ? Vec3{0, 0, 0}
                : (ext.headLive ? ext.headP : lastHeadP);
        Quat hq = ext.headLive ? ext.headQ : lastHeadQ;
        Quat rQ = extPose.headEver ? extPose.recenterQ : Quat::identity();
        Vec3 rP = extPose.headEver ? extPose.recenterP : Vec3{0, 0, 0};
        BareHandState::Sampled gest = bareHands.sample(nowNs, hp, hq, rQ, rP, extPose.recenterSeq);

        if (pressed) {
            pressState[handIdx].reset();
            pressState[handIdx].pressNs = nowNs;
            gesturePressHasPhoneEnd[handIdx] = false;

            if (!gest.handLive[handIdx]) {
                HandHit preVis{};
                int preVisOwner = -1;
                queryPreEventVisibleCursorLocked(handIdx, -1, preVis, preVisOwner);
                pressState[handIdx].lostDuringPress = true;
                res.outcome = CLICK_LOST;
                res.visSlot = preVis.slot;
                res.visU = preVis.u;
                res.visV = preVis.v;
                return res;
            }

            Vec3 curOrig = gest.aimOrigin[handIdx];
            Vec3 curDir = gest.aimDir[handIdx];
            HandHit hit{};
            castRayLocked(curOrig, curDir, hp, hit.slot, hit.u, hit.v, hit.worldHit);
            handLiveHit[handIdx] = hit;
            lastActiveHand = handIdx;

            HandHit preVis{};
            int preVisOwner = -1;
            queryPreEventVisibleCursorLocked(handIdx, hit.slot, preVis, preVisOwner);

            pressState[handIdx].active = true;
            pressState[handIdx].startedOnHit = (hit.slot >= 0);
            pressState[handIdx].startedWith6DofHand = true;
            pressState[handIdx].pressSlot = hit.slot;
            pressState[handIdx].pressU = hit.u;
            pressState[handIdx].pressV = hit.v;
            if (hit.slot == 0 && hit.u >= 0.0f && hit.u <= 1.0f && hit.v >= 0.0f && hit.v <= 1.0f) {
                gesturePressLastPhoneU[handIdx] = hit.u;
                gesturePressLastPhoneV[handIdx] = hit.v;
                gesturePressHasPhoneEnd[handIdx] = true;
            }

            if (hit.slot >= 0 && hit.slot < kMaxWindows) {
                windows[hit.slot].hovered = true;
                windows[hit.slot].hitU = hit.u;
                windows[hit.slot].hitV = hit.v;
                hoveredWin = hit.slot;
                hoveredU = hit.u;
                hoveredV = hit.v;

                bool isHudBtn = (hit.slot == kSlotHud) && isHudButtonAtLocked(hit.u, hit.v);
                const auto& gw = windows[hit.slot];
                bool isContent = (!gw.isHud && gw.stereoMode < STEREO_VR180);
                int hitCorner = isContent ? detectWindowResizeCorner(hit.u, hit.v, gw.aspect) : -1;
                bool hitBottomBar = isContent && (hitCorner < 0) && isInWindowDragBar(hit.u, hit.v, gw.aspect);
                bool canGrab = (!isHudBtn) && (gw.isHud || hitCorner >= 0 || hitBottomBar);
                if (canGrab) {
                    if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                        windows[grabSlot].grabbed = false;
                        windows[grabSlot].resizing = false;
                        windows[grabSlot].resizeCorner = -1;
                    }
                    grabHand = handIdx;
                    grabSlot = hit.slot;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = (hitCorner >= 0);
                    grabDidDepth = false;
                    grabCorner = hitCorner;
                    grabResizeStartWidth = gw.effectiveWidth();
                    grabResizeStartLocal = gw.localPoint(hit.u, hit.v);
                    grabPressNs = nowNs;
                    grabU = hit.u;
                    grabV = hit.v;
                    grabHitDist = std::max(0.25f, (hit.worldHit - curOrig).len());
                    Vec3 anchor = (gw.followHead ? hp : Vec3{0, 0, 0}) + gw.worldOffset;
                    grabStartDirFromAnchor = (hit.worldHit - anchor).normalized();
                }
            }

            res.outcome = CLICK_NONE;
            res.slot = hit.slot;
            res.u = hit.u;
            res.v = hit.v;
            res.pressSlot = hit.slot;
            res.pressU = hit.u;
            res.pressV = hit.v;
            res.visSlot = preVis.slot;
            res.visU = preVis.u;
            res.visV = preVis.v;
            return res;
        } else {
            bool wasDragged = (grabHand == handIdx && grabEverMoved);
            HandHit releaseHit{};
            if (gest.handLive[handIdx]) {
                castRayLocked(gest.aimOrigin[handIdx], gest.aimDir[handIdx], hp,
                              releaseHit.slot, releaseHit.u, releaseHit.v, releaseHit.worldHit);
                handLiveHit[handIdx] = releaseHit;
            }
            if (!wasDragged && pressState[handIdx].active && pressState[handIdx].pressSlot == 0
                && pressState[handIdx].pressU >= 0.0f && pressState[handIdx].pressU <= 1.0f
                && pressState[handIdx].pressV >= 0.0f && pressState[handIdx].pressV <= 1.0f
                && gesturePressHasPhoneEnd[handIdx]
                && (releaseHit.slot != 0 || releaseHit.u < 0.0f || releaseHit.u > 1.0f
                    || releaseHit.v < 0.0f || releaseHit.v > 1.0f)) {
                releaseHit.slot = 0;
                releaseHit.u = std::max(0.015f, std::min(0.985f, gesturePressLastPhoneU[handIdx]));
                releaseHit.v = std::max(0.015f, std::min(0.985f, gesturePressLastPhoneV[handIdx]));
            }

            HandHit preVis{};
            int preVisOwner = -1;
            int visHintSlot = (pressState[handIdx].pressSlot >= 0) ? pressState[handIdx].pressSlot : releaseHit.slot;
            queryPreEventVisibleCursorLocked(handIdx, visHintSlot, preVis, preVisOwner);

            res = resolveControllerRelease(
                handIdx, nowNs, pressState[handIdx],
                gest.handLive[handIdx], true, wasDragged, releaseHit, preVis);

            if (res.outcome == CLICK_OK && res.slot >= 0 && res.slot < kMaxWindows) {
                windows[res.slot].hovered = true;
                windows[res.slot].hitU = res.u;
                windows[res.slot].hitV = res.v;
                hoveredWin = res.slot;
                hoveredU = res.u;
                hoveredV = res.v;
            }

            pressState[handIdx].reset();
            gesturePressHasPhoneEnd[handIdx] = false;
            if (grabHand == handIdx) {
                if (grabSlot >= 0 && grabSlot < kMaxWindows) {
                    windows[grabSlot].grabbed = false;
                    windows[grabSlot].resizing = false;
                    windows[grabSlot].resizeCorner = -1;
                }
                grabHand = -1;
                grabSlot = -1;
                grabActive = false;
                grabEverMoved = false;
                grabIsResize = false;
                grabDidDepth = false;
                grabCorner = -1;
                dragTraceLeft = 0;
            }
            return res;
        }
    }

    // Legacy boolean wrapper (returns true on release when click should be suppressed)
    bool handleControllerGrab(int handIdx, bool pressed) {
        ControllerActionResult r = handleControllerButton(handIdx, pressed);
        return pressed ? false : (r.outcome != CLICK_OK);
    }

    // 3-State Cinema Lock Mode: 0 = Space Hover (3DoF), 1 = Smooth Gimbal Follow (RayNeo/XREAL style), 2 = Absolute 0DoF Lock
    static constexpr int kLockSpace     = 0;
    static constexpr int kLockGimbal    = 1;
    static constexpr int kLockFixed0Dof = 2;
    int cinemaLockMode = kLockSpace;
    bool centerScreensPending = false;
    bool rollLockUser = true;

    // 2nd-order critically damped smooth horizon-locked cinema gimbal state (zero jerk, slow anti-nausea glide)
    float gimbalYawDeg = 0.0f;
    float gimbalPitchDeg = 0.0f;
    float gimbalYawVel = 0.0f;
    float gimbalPitchVel = 0.0f;
    bool gimbalYawFollowing = false;
    bool gimbalPitchFollowing = false;
    Quat lock0DofHeadQ = Quat::identity();
    bool gazeLookDownReveal = false;

    int primaryScreenSlotLocked() const {
        const int order[3] = {1, 0, 2}; // Cinema 3D -> Phone Screen -> PC Desktop
        for (int s : order) {
            if (windows[s].visible) return s;
        }
        return 0;
    }

    // Preserves EVERY window's exact 3D position when switching between 3DoF / Gimbal / 0DoF.
    // Never snaps the screen back to yaw=0 (behind the user) when changing lock modes!
    void switchCinemaLockModeLocked(int newMode, const Quat& realHeadQ) {
        int prevMode = cinemaLockMode;
        if (prevMode == newMode) return;
        cinemaLockMode = newMode;
        centerScreensPending = false;
        for (auto& w : windows) {
            w.worldOffset = newMode == kLockSpace ? lastHeadP : Vec3{};
        }

        // 1. If leaving Gimbal, bake current (gimbalYawDeg, gimbalPitchDeg) into every window's drag offset
        if (prevMode == kLockGimbal) {
            for (int i = 0; i < kMaxWindows; ++i) {
                windows[i].dragYawDeg = wrapAngleDeg180(windows[i].dragYawDeg + gimbalYawDeg);
                windows[i].dragPitchDeg = std::max(-58.0f - windows[i].pitchDeg,
                                                   std::min(75.0f - windows[i].pitchDeg,
                                                            windows[i].dragPitchDeg + gimbalPitchDeg));
                windows[i].gimbalYawDeg = 0.0f;
                windows[i].gimbalPitchDeg = 0.0f;
                windows[i].followHead = false;
            }
            gimbalYawDeg = 0.0f;
            gimbalPitchDeg = 0.0f;
            gimbalYawVel = 0.0f;
            gimbalPitchVel = 0.0f;
            gimbalYawFollowing = false;
            gimbalPitchFollowing = false;
        }

        int refSlot = primaryScreenSlotLocked();

        // 2. If leaving 0DoF Lock, align screen from its frozen 0DoF view to the user's current real heading
        if (prevMode == kLockFixed0Dof) {
            Vec3 realFwd = realHeadQ.rotate({0, 0, -1});
            float realYaw = std::atan2(-realFwd.x, -realFwd.z) / DEG2RAD;
            float realPitch = std::asin(std::max(-0.96f, std::min(0.96f, realFwd.y))) / DEG2RAD;

            Vec3 lockFwd = lock0DofHeadQ.rotate({0, 0, -1});
            float lockYaw = std::atan2(-lockFwd.x, -lockFwd.z) / DEG2RAD;
            float lockPitch = std::asin(std::max(-0.96f, std::min(0.96f, lockFwd.y))) / DEG2RAD;

            float dYaw = wrapAngleDeg180(realYaw - lockYaw);
            float dPitch = realPitch - lockPitch;
            for (int i = 0; i < kMaxWindows; ++i) {
                windows[i].dragYawDeg = wrapAngleDeg180(windows[i].dragYawDeg + dYaw);
                windows[i].dragPitchDeg = std::max(-58.0f - windows[i].pitchDeg,
                                                   std::min(75.0f - windows[i].pitchDeg,
                                                            windows[i].dragPitchDeg + dPitch));
            }
        }

        // 3. Apply target mode without moving any window away from its current visual position
        if (newMode == kLockGimbal) {
            float refDy = windows[refSlot].dragYawDeg;
            float refDp = windows[refSlot].dragPitchDeg;
            gimbalYawDeg = refDy;
            gimbalPitchDeg = refDp;
            gimbalYawVel = 0.0f;
            gimbalPitchVel = 0.0f;
            gimbalYawFollowing = false;
            gimbalPitchFollowing = false;
            for (int i = 0; i < kMaxWindows; ++i) {
                windows[i].dragYawDeg = wrapAngleDeg180(windows[i].dragYawDeg - refDy);
                windows[i].dragPitchDeg = windows[i].dragPitchDeg - refDp;
                windows[i].gimbalYawDeg = gimbalYawDeg;
                windows[i].gimbalPitchDeg = gimbalPitchDeg;
                windows[i].followHead = true;
            }
        } else if (newMode == kLockFixed0Dof) {
            // Weld primary screen dead-center in front of the eyes without discarding its drag offset
            float refYaw = wrapAngleDeg180(windows[refSlot].yawDeg + windows[refSlot].dragYawDeg);
            float refPitch = std::max(-58.0f, std::min(75.0f, windows[refSlot].pitchDeg + windows[refSlot].dragPitchDeg));
            lock0DofHeadQ = Quat::fromEulerYXZ(refYaw * DEG2RAD, refPitch * DEG2RAD, 0.0f);
            gimbalYawDeg = 0.0f;
            gimbalPitchDeg = 0.0f;
            gimbalYawVel = 0.0f;
            gimbalPitchVel = 0.0f;
            gimbalYawFollowing = false;
            gimbalPitchFollowing = false;
            for (int i = 0; i < kMaxWindows; ++i) {
                windows[i].gimbalYawDeg = 0.0f;
                windows[i].gimbalPitchDeg = 0.0f;
                windows[i].followHead = false;
            }
        } else {
            // kLockSpace (3DoF): ensure gimbal is zero & followHead is off while keeping baked dragYaw/Pitch
            gimbalYawDeg = 0.0f;
            gimbalPitchDeg = 0.0f;
            gimbalYawVel = 0.0f;
            gimbalPitchVel = 0.0f;
            gimbalYawFollowing = false;
            gimbalPitchFollowing = false;
            for (int i = 0; i < kMaxWindows; ++i) {
                windows[i].gimbalYawDeg = 0.0f;
                windows[i].gimbalPitchDeg = 0.0f;
                windows[i].followHead = false;
            }
        }
    }

    VrEngine() {
        ctrlBinding[0] = ControllerModelBinding::calibratedDefaults(0);
        ctrlBinding[1] = ControllerModelBinding::calibratedDefaults(1);
        for (int i = 0; i < kMaxWindows; ++i) {
            Mat4 id = Mat4::identity();
            std::memcpy(texMats[i], id.m, sizeof(id.m));
        }
        // Default layout:
        // Slot 0: Phone Screen / App (center giant screen)
        windows[0].visible = true;
        windows[0].yawDeg = 0.0f;
        windows[0].distance = 2.4f;
        windows[0].width = 2.5f;
        windows[0].aspect = 16.0f / 9.0f;
        windows[0].curvature = 0.35f;

        // Slot 1: 3D Cinema (center large theater screen, hidden until video selected)
        windows[1].visible = false;
        windows[1].yawDeg = 0.0f;
        windows[1].distance = 3.2f;
        windows[1].width = 4.2f;
        windows[1].aspect = 16.0f / 9.0f;
        windows[1].curvature = 0.45f;

        // Slot 2: PC Desktop (right side or center when active)
        windows[2].visible = false;
        windows[2].yawDeg = -34.0f;
        windows[2].distance = 2.5f;
        windows[2].width = 2.6f;
        windows[2].aspect = 16.0f / 9.0f;
        windows[2].curvature = 0.35f;

        // Slot 3: Reserved
        windows[3].visible = false;
        windows[3].yawDeg = 34.0f;
        windows[3].distance = 2.4f;
        windows[3].width = 1.35f;
        windows[3].aspect = 9.0f / 16.0f;
        windows[3].curvature = 0.15f;

        // Slot 4: In-VR Native Floating HUD Dock & Interactive Drawer (always on top when visible)
        windows[kSlotHud].visible = true;
        windows[kSlotHud].isHud = true;
        windows[kSlotHud].yawDeg = 0.0f;
        windows[kSlotHud].pitchDeg = -22.0f;
        windows[kSlotHud].distance = 1.65f;
        windows[kSlotHud].width = 1.56f;
        windows[kSlotHud].aspect = 1600.0f / 720.0f;
        windows[kSlotHud].curvature = 0.16f;
        windows[kSlotHud].followHead = false;
        windows[kSlotHud].texW = 3200;
        windows[kSlotHud].texH = 1440;
    }

    bool initEgl(ANativeWindow* win, int w, int h) {
        releaseEgl();
        nativeWin = win;
        surfaceW = w > 0 ? w : ANativeWindow_getWidth(win);
        surfaceH = h > 0 ? h : ANativeWindow_getHeight(win);

        eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL_NO_DISPLAY || !eglInitialize(eglDisplay, nullptr, nullptr)) {
            LOGE("eglInitialize failed");
            return false;
        }
        const EGLint cfgAttr[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 16,
            EGL_NONE
        };
        EGLConfig cfg = nullptr;
        EGLint num = 0;
        if (!eglChooseConfig(eglDisplay, cfgAttr, &cfg, 1, &num) || num < 1) {
            LOGE("eglChooseConfig failed");
            return false;
        }
        const EGLint ctxAttr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        eglContext = eglCreateContext(eglDisplay, cfg, EGL_NO_CONTEXT, ctxAttr);
        eglSurface = eglCreateWindowSurface(eglDisplay, cfg, nativeWin, nullptr);
        if (eglContext == EGL_NO_CONTEXT || eglSurface == EGL_NO_SURFACE) {
            LOGE("eglCreateContext/Surface failed");
            return false;
        }
        if (!eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            LOGE("eglMakeCurrent failed");
            return false;
        }
        eglSwapInterval(eglDisplay, 1);

        hasEglFrameTimestamps = false;
        hasQueueTimes = false;
        previousSlackNs = 0;
        controllerLeadNs = pacingNs = pacedFrame = 0;
        handAim[0] = handAim[1] = {};
        pfnGetNextFrameId = nullptr;
        pfnGetFrameTimestamps = nullptr;
        pending = oldest = 0;
        previousPresent = {};
        cinemaPresentNs = 0;
        cinemaLatencySec = 0.f;
        prevLayer.slot = -1;
        ++surfaceEpoch;
        presentSupport = "unsupported";
        const char* eglExts = eglQueryString(eglDisplay, EGL_EXTENSIONS);
        if (eglExts && std::strstr(eglExts, "EGL_ANDROID_get_frame_timestamps") != nullptr) {
            auto fnNext = reinterpret_cast<PFNEGLGETNEXTFRAMEIDANDROIDPROC>(
                eglGetProcAddress("eglGetNextFrameIdANDROID"));
            auto fnTs = reinterpret_cast<PFNEGLGETFRAMETIMESTAMPSANDROIDPROC>(
                eglGetProcAddress("eglGetFrameTimestampsANDROID"));
            auto supports = reinterpret_cast<PFNEGLGETFRAMETIMESTAMPSUPPORTEDANDROIDPROC>(
                eglGetProcAddress("eglGetFrameTimestampSupportedANDROID"));
            if (!fnNext || !fnTs || !supports) {
                presentSupport = "missing_function";
            } else if (!eglSurfaceAttrib(eglDisplay, eglSurface, EGL_TIMESTAMPS_ANDROID, EGL_TRUE)) {
                presentSupport = "enable_failed";
                LOGE("EGL_TIMESTAMPS_ANDROID failed 0x%x", eglGetError());
            } else if (supports(eglDisplay, eglSurface, EGL_DISPLAY_PRESENT_TIME_ANDROID)) {
                pfnGetNextFrameId = fnNext;
                pfnGetFrameTimestamps = fnTs;
                hasEglFrameTimestamps = true;
                hasQueueTimes = supports(eglDisplay, eglSurface, EGL_COMPOSITION_LATCH_TIME_ANDROID) &&
                                supports(eglDisplay, eglSurface, EGL_RENDERING_COMPLETE_TIME_ANDROID);
                presentSupport = "queued";
            }
        }

        if (!initGlResources()) {
            releaseEgl();
            return false;
        }
        LOGI("EGL initialized: %dx%d (eye FBO %dx%d, presTs=%d)",
             surfaceW, surfaceH, eyeW, eyeH, hasEglFrameTimestamps ? 1 : 0);
        return true;
    }

    bool initGlResources() {
        progDome    = linkProgram(kDomeVert,    kDomeFrag);
        progFloor   = linkProgram(kFloorVert,   kFloorFrag);
        progEnvPano = linkProgram(kDomeVert,    kEnvPanoFrag);
        progEnvMesh = linkProgram(kEnvMeshVert, kEnvMeshFrag);
        const std::string easuShader = std::string(kFsrHeader) + kEasu;
        progWin   = linkProgram(kWinVert, (easuShader + "#define SR_SOURCE uTex\n" + kLocalSr + kWinFrag).c_str());
        progRay   = linkProgram(kRayVert,   kRayFrag);
        progModel = linkProgram(kModelVert, kModelFrag);
        // Compile 6 specialized Warp shader variants so Adreno 830 never allocates dead-code GPRs
        // from unused SGSR/LocalSR/Sphere paths on the 3200x1600 90Hz hot path!
        for (int v = 0; v < kWarpVariantCount; ++v) {
            const bool isSphere = (v >= 3);
            const bool useSgsr = (v % 3 == 1);
            const bool useLocalSr = (v % 3 == 2);
            std::string ws = std::string(kFsrHeader)
                + (isSphere ? "#define WARP_ENABLE_SPHERE 1\n" : "#define WARP_ENABLE_SPHERE 0\n")
                + (useSgsr ? "#define WARP_ENABLE_SGSR 1\n" : "#define WARP_ENABLE_SGSR 0\n")
                + (useLocalSr ? "#define WARP_ENABLE_LOCAL_SR 1\n" : "#define WARP_ENABLE_LOCAL_SR 0\n")
                + kRcas
                + "#define WARP_VIDEO 1\nuniform highp sampler2D uEasuTex; uniform int uEasuActive; uniform vec4 uDirectUvCrop; uniform vec2 uEyeGap;\n"
                + "uniform highp samplerExternalOES uDirectTex;\n#define SR_SOURCE uDirectTex\n";
            if (isSphere && !useSgsr) ws += kDirectSphereEasu;
            if (useSgsr) ws += kSgsr1;
            if (useLocalSr) ws += kLocalSr;
            ws += kWarpFragShader;
            progWarp[v] = linkProgram(kWarpVertShader, ws.c_str());
            GLint linked = 0;
            glGetProgramiv(progWarp[v], GL_LINK_STATUS, &linked);
            if (!linked) {
                LOGE("progWarp variant %d failed to link", v);
                return false;
            }
        }
        easu.program = linkProgram(kWarpVertShader, (easuShader + kDirectEasu).c_str());
        easu.mipProgram = linkProgram(kWarpVertShader, (std::string(kFsrHeader) + kDirectMipBlit).c_str());
        easu.mipDownProgram = linkProgram(kWarpVertShader, (std::string(kFsrHeader) + kDirectMipDown).c_str());
        for (GLuint p : {progWin, easu.program, easu.mipProgram, easu.mipDownProgram}) {
            GLint linked = 0;
            glGetProgramiv(p, GL_LINK_STATUS, &linked);
            if (!linked) return false;
        }
        glUseProgram(easu.program);
        glUniform1i(glGetUniformLocation(easu.program, "uTex"), 2);
        easu.matrix = glGetUniformLocation(easu.program, "uTexMat");
        easu.size = glGetUniformLocation(easu.program, "uTexSize");
        easu.crop = glGetUniformLocation(easu.program, "uCrop");
        easu.grid = glGetUniformLocation(easu.program, "uGrid");
        glUseProgram(easu.mipProgram);
        glUniform1i(glGetUniformLocation(easu.mipProgram, "uTex"), 2);
        easu.mipMatrix = glGetUniformLocation(easu.mipProgram, "uTexMat");
        easu.gap = glGetUniformLocation(easu.program, "uEyeGap");
        easu.mipGap = glGetUniformLocation(easu.mipProgram, "uEyeGap");
        easu.mipCrop = glGetUniformLocation(easu.mipProgram, "uCrop");
        glUseProgram(easu.mipDownProgram);
        glUniform1i(glGetUniformLocation(easu.mipDownProgram, "uSrc"), 5);
        easu.mipDownSrcSize = glGetUniformLocation(easu.mipDownProgram, "uSrcSize");
        easu.mipDownSrcLevel = glGetUniformLocation(easu.mipDownProgram, "uSrcLevel");
        easu.mipDownGrid = glGetUniformLocation(easu.mipDownProgram, "uGrid");
        easu.maxAniso = 1.0f;
        const char* glExts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
        if (glExts && std::strstr(glExts, "GL_EXT_texture_filter_anisotropic")) {
            float gpuMax = 1.0f;
            glGetFloatv(0x84FF /* GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT */, &gpuMax);
            // Cap at 2.0x to keep Pancake RGB dispersion rays symmetric and fringe-free
            easu.maxAniso = std::clamp(gpuMax, 1.0f, 2.0f);
        }
        LOGI("Direct layer linear-light mipmap ready (anisotropy=%.1fx)", easu.maxAniso);
        glGenFramebuffers(1, &easu.fbo);
        glGenFramebuffers(1, &easu.mipScratchFbo);
        glGenTextures(1, &easu.mipScratchTex);
        glBindTexture(GL_TEXTURE_2D, easu.mipScratchTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        easu.mode = 0;
        easu.maxLevel = 0;
        easu.output = {};
        locWin.uLocalSr = glGetUniformLocation(progWin, "uLocalSr");
        locWin.uSrCast = glGetUniformLocation(progWin, "uSrCast");
        locWin.uSharpness = glGetUniformLocation(progWin, "uSharpness");

        // Cache all shader uniform locations once (zero per-frame glGetUniformLocation calls)
        locDome.uVP   = glGetUniformLocation(progDome, "uVP");
        locDome.uTime = glGetUniformLocation(progDome, "uTime");
        locDome.uDim  = glGetUniformLocation(progDome, "uDim");

        locFloor.uVP   = glGetUniformLocation(progFloor, "uVP");
        locFloor.uDim  = glGetUniformLocation(progFloor, "uDim");
        locFloor.uTime = glGetUniformLocation(progFloor, "uTime");

        locEnvPano.uVP        = glGetUniformLocation(progEnvPano, "uVP");
        locEnvPano.uEnvTex    = glGetUniformLocation(progEnvPano, "uEnvTex");
        locEnvPano.uDim       = glGetUniformLocation(progEnvPano, "uDim");
        locEnvPano.uYawOffset = glGetUniformLocation(progEnvPano, "uYawOffset");

        locEnvMesh.uVP        = glGetUniformLocation(progEnvMesh, "uVP");
        locEnvMesh.uYOffset   = glGetUniformLocation(progEnvMesh, "uYOffset");
        locEnvMesh.uTex       = glGetUniformLocation(progEnvMesh, "uTex");
        locEnvMesh.uUseTex    = glGetUniformLocation(progEnvMesh, "uUseTex");
        locEnvMesh.uBaseColor = glGetUniformLocation(progEnvMesh, "uBaseColor");
        locEnvMesh.uUnlit     = glGetUniformLocation(progEnvMesh, "uUnlit");
        locEnvMesh.uDim       = glGetUniformLocation(progEnvMesh, "uDim");

        locWin.uMVP        = glGetUniformLocation(progWin, "uMVP");
        locWin.uTexMat     = glGetUniformLocation(progWin, "uTexMat");
        locWin.uHasFrame   = glGetUniformLocation(progWin, "uHasFrame");
        locWin.uStereoMode = glGetUniformLocation(progWin, "uStereoMode");
        locWin.uEye        = glGetUniformLocation(progWin, "uEye");
        locWin.uTexSize    = glGetUniformLocation(progWin, "uTexSize");
        locWin.uEyeGap = glGetUniformLocation(progWin, "uEyeGap");
        locWin.uUvCrop     = glGetUniformLocation(progWin, "uUvCrop");
        locWin.uHoverAlpha = glGetUniformLocation(progWin, "uHoverAlpha");
        locWin.uAspect     = glGetUniformLocation(progWin, "uAspect");
        locWin.uHitUv      = glGetUniformLocation(progWin, "uHitUv");
        locWin.uIsHud      = glGetUniformLocation(progWin, "uIsHud");
        locWin.uTime       = glGetUniformLocation(progWin, "uTime");
        locWin.uGrabbed    = glGetUniformLocation(progWin, "uGrabbed");
        locWin.uDim        = glGetUniformLocation(progWin, "uDim");
        locWin.uTex        = glGetUniformLocation(progWin, "uTex");
        locWin.uCinemaOverlayState = glGetUniformLocation(progWin, "uCinemaOverlayState");

        locRay.uVP    = glGetUniformLocation(progRay, "uVP");
        locRay.uColor = glGetUniformLocation(progRay, "uColor");

        locModel.uMVP    = glGetUniformLocation(progModel, "uMVP");
        locModel.uModel  = glGetUniformLocation(progModel, "uModel");
        locModel.uTex    = glGetUniformLocation(progModel, "uTex");
        locModel.uUseTex = glGetUniformLocation(progModel, "uUseTex");
        locModel.uTint   = glGetUniformLocation(progModel, "uTint");

        for (int v = 0; v < kWarpVariantCount; ++v) {
            GLuint pw = progWarp[v];
            auto& lw = locWarp[v];
            lw.uLocalSr          = glGetUniformLocation(pw, "uLocalSr");
            lw.uUpscaleMode      = glGetUniformLocation(pw, "uUpscaleMode");
            lw.uEasuTex          = glGetUniformLocation(pw, "uEasuTex");
            lw.uEasuActive       = glGetUniformLocation(pw, "uEasuActive");
            lw.uEyeTex           = glGetUniformLocation(pw, "uEyeTex");
            lw.uEye              = glGetUniformLocation(pw, "uEye");
            lw.uDist             = glGetUniformLocation(pw, "uDist");
            lw.uDisp             = glGetUniformLocation(pw, "uDisp");
            lw.uCenterShift      = glGetUniformLocation(pw, "uCenterShift");
            lw.uVideoSharpness   = glGetUniformLocation(pw, "uVideoSharpness");
            lw.uSharpness        = glGetUniformLocation(pw, "uSharpness");
            lw.uDim              = glGetUniformLocation(pw, "uDim");
            lw.uEnableDistort    = glGetUniformLocation(pw, "uEnableDistort");
            lw.uCv10Rotate       = glGetUniformLocation(pw, "uCv10Rotate");
            lw.uSubpixelShift    = glGetUniformLocation(pw, "uSubpixelShift");
            lw.uHasSecondaryWin  = glGetUniformLocation(pw, "uHasSecondaryWin");
            lw.uHasEyeFg         = glGetUniformLocation(pw, "uHasEyeFg");
            lw.uTimewarpMat      = glGetUniformLocation(pw, "uTimewarpMat");
            lw.uScreenDepth      = glGetUniformLocation(pw, "uScreenDepth");
            lw.uDepthParams      = glGetUniformLocation(pw, "uDepthParams");
            lw.uDepthInset       = glGetUniformLocation(pw, "uDepthInset");
            lw.uDepthFillMode    = glGetUniformLocation(pw, "uDepthFillMode");
            lw.uColorGradeEnabled = glGetUniformLocation(pw, "uColorGradeEnabled");
            lw.uColorGain        = glGetUniformLocation(pw, "uColorGain");
            lw.uColorParams      = glGetUniformLocation(pw, "uColorParams");
            lw.uStereoViewEye    = glGetUniformLocation(pw, "uStereoViewEye");
            lw.uStereoAlign      = glGetUniformLocation(pw, "uStereoAlign");
            lw.uVideoTransform   = glGetUniformLocation(pw, "uVideoTransform");
            lw.uSphereZoom       = glGetUniformLocation(pw, "uSphereZoom");
            lw.uScreenStyle      = glGetUniformLocation(pw, "uScreenStyle");
            lw.uSubEyeMode       = glGetUniformLocation(pw, "uSubEyeMode");
            lw.uHudOpacity       = glGetUniformLocation(pw, "uHudOpacity");
            lw.uDirectTex        = glGetUniformLocation(pw, "uDirectTex");
            lw.uDirectSlot       = glGetUniformLocation(pw, "uDirectSlot");
            lw.uDirectTexMat     = glGetUniformLocation(pw, "uDirectTexMat");
            lw.uDirectTexSize    = glGetUniformLocation(pw, "uDirectTexSize");
            lw.uDirectEyeOrigL   = glGetUniformLocation(pw, "uDirectEyeOrigL");
            lw.uDirectEyeOrigR   = glGetUniformLocation(pw, "uDirectEyeOrigR");
            lw.uDirectRayRot     = glGetUniformLocation(pw, "uDirectRayRot");
            lw.uPrevRayRot       = glGetUniformLocation(pw, "uPrevRayRot");
            lw.uPrevEyeOrig      = glGetUniformLocation(pw, "uPrevEyeOrig[0]");
            lw.uTemporalAA       = glGetUniformLocation(pw, "uTemporalAA");
            lw.uDirectGeom       = glGetUniformLocation(pw, "uDirectGeom");
            lw.uDirectStereoMode = glGetUniformLocation(pw, "uDirectStereoMode");
            lw.uDirectSwapEyes   = glGetUniformLocation(pw, "uDirectSwapEyes");
            lw.uEyeGap = glGetUniformLocation(pw, "uEyeGap");
            lw.uDirectUvCrop     = glGetUniformLocation(pw, "uDirectUvCrop");
            lw.uDirectHover      = glGetUniformLocation(pw, "uDirectHover");
            lw.uDirectGrabbed    = glGetUniformLocation(pw, "uDirectGrabbed");
            lw.uCinemaOverlayState = glGetUniformLocation(pw, "uCinemaOverlayState");
            lw.uTime             = glGetUniformLocation(pw, "uTime");
            lw.uSubTex           = glGetUniformLocation(pw, "uSubTex");
            lw.uSubActive        = glGetUniformLocation(pw, "uSubActive");
            lw.uSubTexMat        = glGetUniformLocation(pw, "uSubTexMat");
            lw.uSubTexSize       = glGetUniformLocation(pw, "uSubTexSize");
            lw.uSubEyeOrigL      = glGetUniformLocation(pw, "uSubEyeOrigL");
            lw.uSubEyeOrigR      = glGetUniformLocation(pw, "uSubEyeOrigR");
            lw.uSubRayRot        = glGetUniformLocation(pw, "uSubRayRot");
            lw.uSubGeom          = glGetUniformLocation(pw, "uSubGeom");
            lw.uHudTex           = glGetUniformLocation(pw, "uHudTex");
            lw.uHudActive        = glGetUniformLocation(pw, "uHudActive");
            lw.uHudTexMat        = glGetUniformLocation(pw, "uHudTexMat");
            lw.uHudTexSize       = glGetUniformLocation(pw, "uHudTexSize");
            lw.uHudEyeOrigL      = glGetUniformLocation(pw, "uHudEyeOrigL");
            lw.uHudEyeOrigR      = glGetUniformLocation(pw, "uHudEyeOrigR");
            lw.uHudRayRot        = glGetUniformLocation(pw, "uHudRayRot");
            lw.uHudGeom          = glGetUniformLocation(pw, "uHudGeom");
            lw.uHudHover         = glGetUniformLocation(pw, "uHudHover");
            lw.uHudGrabbed       = glGetUniformLocation(pw, "uHudGrabbed");
            lw.uHudActiveBounds  = glGetUniformLocation(pw, "uHudActiveBounds");
        }

        glGenVertexArrays(1, &vaoEmpty);

        // Allocate OES textures for each SpatialWindow
        for (int i = 0; i < kMaxWindows; ++i) {
            GLuint tex = 0;
            glGenTextures(1, &tex);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, tex);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            windows[i].oesTexId = tex;
        }

        // Offscreen per-eye FBOs (2048x2048 trilinear mipmapped + anisotropic filtering for razor-sharp Home/HUD)
        const char* exts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
        bool hasAniso = exts && std::strstr(exts, "GL_EXT_texture_filter_anisotropic") != nullptr;
        float maxAniso = 1.0f;
        if (hasAniso) {
            glGetFloatv(0x84FF /* GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT */, &maxAniso);
            if (maxAniso > 4.0f) maxAniso = 4.0f;
        }
        for (int e = 0; e < 2; ++e) {
            glGenFramebuffers(1, &eyeFbo[e]);
            glBindFramebuffer(GL_FRAMEBUFFER, eyeFbo[e]);

            glGenTextures(1, &eyeColor[e]);
            glBindTexture(GL_TEXTURE_2D, eyeColor[e]);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, eyeW, eyeH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL, 0);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 3);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            if (hasAniso && maxAniso > 1.0f) {
                glTexParameterf(GL_TEXTURE_2D, 0x84FE /* GL_TEXTURE_MAX_ANISOTROPY_EXT */, maxAniso);
            }
            glGenerateMipmap(GL_TEXTURE_2D);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, eyeColor[e], 0);

            glGenRenderbuffers(1, &eyeDepth[e]);
            glBindRenderbuffer(GL_RENDERBUFFER, eyeDepth[e]);
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, eyeW, eyeH);
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, eyeDepth[e]);
        }

        // Optional 2x MSAA eye renderbuffer FBOs (zero DRAM writeback via glInvalidateFramebuffer on Adreno;
        // 2x MSAA at 1536x1536 cuts 6DoF eye-pass GPU fillrate by 3.5x vs 4x@2048 while keeping crisp edges!)
        GLint maxSamples = 0;
        glGetIntegerv(GL_MAX_SAMPLES, &maxSamples);
        int wantMsaa = std::min<int>(2, maxSamples);
        eyeMsaaSamples = 0;
        if (wantMsaa >= 2) {
            bool allComplete = true;
            for (int e = 0; e < 2; ++e) {
                glGenFramebuffers(1, &eyeMsaaFbo[e]);
                glBindFramebuffer(GL_FRAMEBUFFER, eyeMsaaFbo[e]);
                glGenRenderbuffers(1, &eyeMsaaColor[e]);
                glBindRenderbuffer(GL_RENDERBUFFER, eyeMsaaColor[e]);
                glRenderbufferStorageMultisample(GL_RENDERBUFFER, wantMsaa, GL_RGBA8, eyeW, eyeH);
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, eyeMsaaColor[e]);
                glGenRenderbuffers(1, &eyeMsaaDepth[e]);
                glBindRenderbuffer(GL_RENDERBUFFER, eyeMsaaDepth[e]);
                glRenderbufferStorageMultisample(GL_RENDERBUFFER, wantMsaa, GL_DEPTH_COMPONENT24, eyeW, eyeH);
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, eyeMsaaDepth[e]);
                if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                    allComplete = false;
                }
            }
            if (allComplete) {
                eyeMsaaSamples = wantMsaa;
                LOGI("Eye FBO %dx MSAA enabled (%dx%d)", eyeMsaaSamples, eyeW, eyeH);
            } else {
                for (int e = 0; e < 2; ++e) {
                    if (eyeMsaaFbo[e]) glDeleteFramebuffers(1, &eyeMsaaFbo[e]);
                    if (eyeMsaaColor[e]) glDeleteRenderbuffers(1, &eyeMsaaColor[e]);
                    if (eyeMsaaDepth[e]) glDeleteRenderbuffers(1, &eyeMsaaDepth[e]);
                    eyeMsaaFbo[e] = eyeMsaaColor[e] = eyeMsaaDepth[e] = 0;
                }
            }
        }

        // Lightweight backdrop-only eye FBOs (1024x1024, non-MSAA, no depth, no mipmaps) for cool 3DoF cinema
        {
            bool bgComplete = true;
            for (int e = 0; e < 2; ++e) {
                glGenFramebuffers(1, &bgEyeFbo[e]);
                glBindFramebuffer(GL_FRAMEBUFFER, bgEyeFbo[e]);
                glGenTextures(1, &bgEyeColor[e]);
                glBindTexture(GL_TEXTURE_2D, bgEyeColor[e]);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, bgEyeW, bgEyeH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, bgEyeColor[e], 0);
                if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                    bgComplete = false;
                }
            }
            if (bgComplete) {
                LOGI("Fast backdrop eye FBOs enabled (%dx%d, non-MSAA)", bgEyeW, bgEyeH);
            } else {
                for (int e = 0; e < 2; ++e) {
                    if (bgEyeFbo[e]) glDeleteFramebuffers(1, &bgEyeFbo[e]);
                    if (bgEyeColor[e]) glDeleteTextures(1, &bgEyeColor[e]);
                    bgEyeFbo[e] = bgEyeColor[e] = 0;
                }
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        // Sky dome unit cube
        const float cubeVerts[] = {
            -1,-1,-1,  1,-1,-1,  1, 1,-1, -1, 1,-1,
            -1,-1, 1,  1,-1, 1,  1, 1, 1, -1, 1, 1
        };
        const uint16_t cubeIdx[] = {
            0,1,2, 2,3,0,  5,4,7, 7,6,5,
            4,0,3, 3,7,4,  1,5,6, 6,2,1,
            3,2,6, 6,7,3,  4,5,1, 1,0,4
        };
        domeIndexCount = 36;
        glGenVertexArrays(1, &vaoDome);
        glBindVertexArray(vaoDome);
        glGenBuffers(1, &vboDome);
        glBindBuffer(GL_ARRAY_BUFFER, vboDome);
        glBufferData(GL_ARRAY_BUFFER, sizeof(cubeVerts), cubeVerts, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 12, nullptr);
        glGenBuffers(1, &iboDome);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, iboDome);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(cubeIdx), cubeIdx, GL_STATIC_DRAW);

        // Spatial floor quad at y = -1.65m (80m horizon expanse, low overdraw for 90Hz)
        const float floorVerts[] = {
            -80.0f, -1.65f, -80.0f,
             80.0f, -1.65f, -80.0f,
             80.0f, -1.65f,  80.0f,
            -80.0f, -1.65f, -80.0f,
             80.0f, -1.65f,  80.0f,
            -80.0f, -1.65f,  80.0f
        };
        glGenVertexArrays(1, &vaoFloor);
        glBindVertexArray(vaoFloor);
        glGenBuffers(1, &vboFloor);
        glBindBuffer(GL_ARRAY_BUFFER, vboFloor);
        glBufferData(GL_ARRAY_BUFFER, sizeof(floorVerts), floorVerts, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 12, nullptr);

        // Per-slot cached curved/sphere window VAOs (rebuild only when geometry parameters change)
        for (int i = 0; i < kMaxWindows; ++i) {
            auto& m = winMeshes[i];
            m = CachedWinMesh{};
            glGenVertexArrays(1, &m.vao);
            glBindVertexArray(m.vao);
            glGenBuffers(1, &m.vbo);
            glGenBuffers(1, &m.ibo);
            glBindBuffer(GL_ARRAY_BUFFER, m.vbo);
            glEnableVertexAttribArray(0);
            glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 20, nullptr);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 20, reinterpret_cast<void*>(12));
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m.ibo);
        }

        // Dynamic ray & 3D bare-hand skeleton ribbon VAO (pre-allocate up to 64 quads x 6 verts x 5 floats)
        glGenVertexArrays(1, &vaoRay);
        glBindVertexArray(vaoRay);
        glGenBuffers(1, &vboRay);
        glBindBuffer(GL_ARRAY_BUFFER, vboRay);
        glBufferData(GL_ARRAY_BUFFER, sizeof(float) * 30 * 64, nullptr, GL_DYNAMIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 20, nullptr);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 20, reinterpret_cast<void*>(12));

        // Mark any CPU-staged controller meshes/textures dirty so they upload on next frame
        {
            std::lock_guard<std::mutex> lk(stateMu);
            for (int h = 0; h < 2; ++h) {
                for (int k = 0; k < 2; ++k) {
                    ctrlGlMesh[h][k] = GlCtrlMesh{};
                    if (ctrlMeshCpu[h][k].valid) ctrlMeshDirty[h][k] = true;
                }
                ctrlGlTex[h] = 0;
                ctrlTexUploaded[h] = false;
                if (!ctrlTexRgba[h].empty() && ctrlTexW[h] > 0 && ctrlTexH[h] > 0) {
                    ctrlTexDirty[h] = true;
                }
            }
        }

        glBindVertexArray(0);

        // Bake the galaxy once per GL context. Playback only samples the mipmapped panorama.
        {
            GLuint progBake = linkProgram(kWarpVertShader, kBakeSkyFrag);
            GLint linked = 0;
            glGetProgramiv(progBake, GL_LINK_STATUS, &linked);
            if (linked) {
                glGenTextures(1, &bakedSkyTex);
                glBindTexture(GL_TEXTURE_2D, bakedSkyTex);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 2048, 1024, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

                GLuint bakeFbo = 0;
                glGenFramebuffers(1, &bakeFbo);
                glBindFramebuffer(GL_FRAMEBUFFER, bakeFbo);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, bakedSkyTex, 0);
                if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
                    glViewport(0, 0, 2048, 1024);
                    glDisable(GL_DEPTH_TEST);
                    glDisable(GL_BLEND);
                    glUseProgram(progBake);
                    glBindVertexArray(vaoEmpty);
                    glDrawArrays(GL_TRIANGLES, 0, 3);
                    glBindTexture(GL_TEXTURE_2D, bakedSkyTex);
                    glGenerateMipmap(GL_TEXTURE_2D);
                    LOGI("Pre-baked static starfield skybox (2048x1024)");
                } else {
                    glDeleteTextures(1, &bakedSkyTex);
                    bakedSkyTex = 0;
                }
                glBindFramebuffer(GL_FRAMEBUFFER, 0);
                glDeleteFramebuffers(1, &bakeFbo);
                glBindTexture(GL_TEXTURE_2D, 0);
                glBindVertexArray(0);
            }
            if (progBake) glDeleteProgram(progBake);
        }
        return true;
    }

    bool prepareDirect2D(int slot, const SpatialWindow& w, const float* matrix,
                         uint64_t frame, EasuSize out, int targetMode, bool skipMip = false) {
        const auto& src = easu.source;
        const int cols = isSbsStereoMode(w.stereoMode) ? 2 : 1;
        const int rows = isOuStereoMode(w.stereoMode) ? 2 : 1;
        int wantMaxLevel = 0;
        if (targetMode == 2) {
            int mw = out.w, mh = out.h;
            while (wantMaxLevel < 4 && (mw > cols * 2 || mh > rows * 2)) {
                mw = std::max(1, mw >> 1);
                mh = std::max(1, mh >> 1);
                wantMaxLevel++;
            }
        }
        const bool resize = out.w != easu.output.w || out.h != easu.output.h ||
                            wantMaxLevel != easu.maxLevel || !easu.texture;
        const bool modeChanged = (easu.mode != targetMode) || (easu.maxLevel != wantMaxLevel);
        const bool needMipNow = (targetMode == 2 && wantMaxLevel > 0 && !skipMip && !easu.mipped);
        // Every SurfaceTexture matrix update increments sourceFrames; skip redundant blit/mipmap on 90Hz head-turn frames!
        if (!resize && !modeChanged && !needMipNow && easu.slot == slot && easu.frame == frame &&
            src.texW == w.texW && src.texH == w.texH && src.stereoMode == w.stereoMode &&
            src.cropOffX == w.cropOffX && src.cropOffY == w.cropOffY &&
            src.cropScaleX == w.cropScaleX && src.cropScaleY == w.cropScaleY &&
            src.eyeGapX == w.eyeGapX && src.eyeGapY == w.eyeGapY) return true;

        glBindFramebuffer(GL_FRAMEBUFFER, easu.fbo);
        glActiveTexture(GL_TEXTURE5);
        if (resize) {
            // Replace the entire chain when switching between video, EASU and mip
            // targets. Old levels with a different size can leave the first draw black.
            glDeleteTextures(1,&easu.texture);
            glGenTextures(1,&easu.texture);
            glBindTexture(GL_TEXTURE_2D,easu.texture);
            glTexStorage2D(GL_TEXTURE_2D,wantMaxLevel+1,GL_RGBA8,out.w,out.h);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAX_LEVEL,wantMaxLevel);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,
                            wantMaxLevel ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
            if (easu.maxAniso > 1.f && wantMaxLevel)
                glTexParameterf(GL_TEXTURE_2D,0x84FE /* GL_TEXTURE_MAX_ANISOTROPY_EXT */,easu.maxAniso);
            glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,easu.texture,0);
            GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                LOGE("Direct 2D framebuffer %dx%d incomplete: %#x",out.w,out.h,status);
                glDeleteTextures(1,&easu.texture);
                easu.texture = 0;
                glBindFramebuffer(GL_FRAMEBUFFER,0);
                return false;
            }
            easu.output = out;
            easu.maxLevel = wantMaxLevel;
        }
        if (wantMaxLevel && (cols > 1 || rows > 1) && (resize || src.stereoMode != w.stereoMode)) {
            glBindTexture(GL_TEXTURE_2D,easu.mipScratchTex);
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,out.w/2,out.h/2,0,GL_RGBA,GL_UNSIGNED_BYTE,nullptr);
            glBindFramebuffer(GL_FRAMEBUFFER,easu.mipScratchFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,easu.mipScratchTex,0);
            glBindFramebuffer(GL_FRAMEBUFFER,easu.fbo);
        }

        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glViewport(0, 0, out.w, out.h);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, w.oesTexId);
        if (targetMode == 1) {
            glUseProgram(easu.program);
            glUniformMatrix4fv(easu.matrix, 1, GL_FALSE, matrix);
            glUniform2f(easu.size, w.texW, w.texH);
            glUniform2f(easu.gap, w.eyeGapX, w.eyeGapY);
            glUniform4f(easu.crop, w.cropOffX, w.cropOffY, w.cropScaleX, w.cropScaleY);
            glUniform2f(easu.grid, static_cast<float>(cols), static_cast<float>(rows));
        } else {
            glUseProgram(easu.mipProgram);
            glUniformMatrix4fv(easu.mipMatrix, 1, GL_FALSE, matrix);
            glUniform2f(easu.mipGap, w.eyeGapX, w.eyeGapY);
            glUniform4f(easu.mipCrop, w.cropOffX, w.cropOffY, w.cropScaleX, w.cropScaleY);
        }
        glBindVertexArray(vaoEmpty);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Build mip levels 1..wantMaxLevel:
        // - 2D single-pane sources (cols==1 && rows==1, e.g. 60Hz Phone Cast / 2D Cinema): use fast
        //   hardware glGenerateMipmap() to avoid 4x scratch-FBO + 4x glBlitFramebuffer GMEM flushes per frame!
        // - 3D SBS/OU sources (cols>1 || rows>1): keep custom linear-light seam-isolated downsampler.
        easu.mipped = false;
        if (targetMode == 2 && wantMaxLevel > 0 && !skipMip) {
            glActiveTexture(GL_TEXTURE5);
            glBindTexture(GL_TEXTURE_2D, easu.texture);
            if (cols == 1 && rows == 1) {
                glGenerateMipmap(GL_TEXTURE_2D);
            } else {
                glUseProgram(easu.mipDownProgram);
                glUniform2f(easu.mipDownGrid, static_cast<float>(cols), static_cast<float>(rows));
                for (int lvl = 1; lvl <= wantMaxLevel; ++lvl) {
                    int srcW = std::max(1, out.w >> (lvl - 1));
                    int srcH = std::max(1, out.h >> (lvl - 1));
                    int dstW = std::max(1, out.w >> lvl);
                    int dstH = std::max(1, out.h >> lvl);
                    glBindFramebuffer(GL_FRAMEBUFFER, easu.mipScratchFbo);
                    glViewport(0, 0, dstW, dstH);
                    glUniform2f(easu.mipDownSrcSize, static_cast<float>(srcW), static_cast<float>(srcH));
                    glUniform1i(easu.mipDownSrcLevel, lvl - 1);
                    glDrawArrays(GL_TRIANGLES, 0, 3);

                    glBindFramebuffer(GL_READ_FRAMEBUFFER, easu.mipScratchFbo);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, easu.fbo);
                    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, easu.texture, lvl);
                    glBlitFramebuffer(0, 0, dstW, dstH, 0, 0, dstW, dstH, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                }
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, easu.texture, 0);
            }
            easu.mipped = true;
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        easu.mode = targetMode;
        easu.slot = slot;
        easu.frame = frame;
        easu.source = w;
        return true;
    }

    void uploadPendingControllerAssets() {
        for (int h = 0; h < 2; ++h) {
            for (int k = 0; k < 2; ++k) {
                bool needMesh = false;
                ControllerMeshData copyMesh;
                {
                    std::lock_guard<std::mutex> lk(stateMu);
                    if (ctrlMeshDirty[h][k] && ctrlMeshCpu[h][k].valid) {
                        copyMesh = ctrlMeshCpu[h][k];
                        ctrlMeshDirty[h][k] = false;
                        needMesh = true;
                    }
                }
                if (needMesh) {
                    auto& g = ctrlGlMesh[h][k];
                    if (g.vao == 0) {
                        glGenVertexArrays(1, &g.vao);
                        glGenBuffers(1, &g.vbo);
                        glGenBuffers(1, &g.ibo);
                    }
                    glBindVertexArray(g.vao);
                    glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
                    glBufferData(GL_ARRAY_BUFFER,
                                 copyMesh.vertices.size() * sizeof(ControllerVertex),
                                 copyMesh.vertices.data(), GL_STATIC_DRAW);
                    glEnableVertexAttribArray(0);
                    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(ControllerVertex),
                                          reinterpret_cast<void*>(0));
                    glEnableVertexAttribArray(1);
                    glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, sizeof(ControllerVertex),
                                          reinterpret_cast<void*>(12));
                    glEnableVertexAttribArray(2);
                    glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, sizeof(ControllerVertex),
                                          reinterpret_cast<void*>(24));
                    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, g.ibo);
                    glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                                 copyMesh.indices.size() * sizeof(uint16_t),
                                 copyMesh.indices.data(), GL_STATIC_DRAW);
                    glBindVertexArray(0);
                    g.indexCount = static_cast<int>(copyMesh.indices.size());
                    g.uploaded = true;
                    LOGI("Uploaded controller mesh hand=%d kind=%d verts=%zu tris=%zu parts=%zu",
                         h, k, copyMesh.vertices.size(), copyMesh.indices.size() / 3, copyMesh.parts.size());
                }
            }

            bool needTex = false;
            std::vector<uint8_t> rgbaCopy;
            int tw = 0, th = 0;
            {
                std::lock_guard<std::mutex> lk(stateMu);
                if (ctrlTexDirty[h] && !ctrlTexRgba[h].empty() && ctrlTexW[h] > 0 && ctrlTexH[h] > 0) {
                    rgbaCopy = ctrlTexRgba[h];
                    tw = ctrlTexW[h];
                    th = ctrlTexH[h];
                    ctrlTexDirty[h] = false;
                    needTex = true;
                }
            }
            if (needTex) {
                if (ctrlGlTex[h] == 0) glGenTextures(1, &ctrlGlTex[h]);
                glBindTexture(GL_TEXTURE_2D, ctrlGlTex[h]);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, tw, th, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgbaCopy.data());
                glGenerateMipmap(GL_TEXTURE_2D);
                glBindTexture(GL_TEXTURE_2D, 0);
                ctrlTexUploaded[h] = true;
                LOGI("Uploaded controller texture hand=%d (%dx%d)", h, tw, th);
            }
        }
    }

    void destroyEnvMeshGl() {
        for (auto& g : envMeshPartsGl) {
            if (g.vao) glDeleteVertexArrays(1, &g.vao);
            if (g.vbo) glDeleteBuffers(1, &g.vbo);
            if (g.ibo) glDeleteBuffers(1, &g.ibo);
        }
        envMeshPartsGl.clear();
        if (!envMeshTexGl.empty()) {
            glDeleteTextures(static_cast<GLsizei>(envMeshTexGl.size()), envMeshTexGl.data());
            envMeshTexGl.clear();
        }
        envMeshUploaded = false;
    }

    void uploadPendingEnvAssets() {
        if (!envAssetsDirty.exchange(false, std::memory_order_acq_rel)) return;
        // 1. 360-deg panorama skybox texture upload
        bool needPano = false;
        bool clearPano = false;
        std::vector<uint8_t> panoCopy;
        int pw = 0, ph = 0;
        {
            std::lock_guard<std::mutex> lk(stateMu);
            if (envPanoDirty) {
                envPanoDirty = false;
                if (envPanoEnabled && !envPanoRgba.empty() && envPanoW > 0 && envPanoH > 0) {
                    panoCopy = envPanoRgba;
                    pw = envPanoW;
                    ph = envPanoH;
                    needPano = true;
                } else {
                    clearPano = true;
                }
            }
        }
        if (clearPano) {
            if (envPanoGlTex != 0) {
                glDeleteTextures(1, &envPanoGlTex);
                envPanoGlTex = 0;
            }
            envPanoUploaded = false;
        } else if (needPano) {
            if (envPanoGlTex == 0) glGenTextures(1, &envPanoGlTex);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, envPanoGlTex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, pw, ph, 0, GL_RGBA, GL_UNSIGNED_BYTE, panoCopy.data());
            glGenerateMipmap(GL_TEXTURE_2D);
            glBindTexture(GL_TEXTURE_2D, 0);
            envPanoUploaded = true;
            LOGI("Uploaded 360 panorama skybox (%dx%d)", pw, ph);
        }

        // 2. 3D glTF (.glb) environment meshes & textures upload
        bool needMesh = false;
        bool clearMesh = false;
        std::vector<EnvMeshPartCpu> partsCopy;
        std::vector<EnvMeshTexCpu> texCopy;
        {
            std::lock_guard<std::mutex> lk(stateMu);
            if (envMeshDirty) {
                envMeshDirty = false;
                if (envMeshEnabled && !envMeshPartsCpu.empty()) {
                    partsCopy = envMeshPartsCpu;
                    texCopy = envMeshTexCpu;
                    needMesh = true;
                } else {
                    clearMesh = true;
                }
            }
        }
        if (clearMesh) {
            destroyEnvMeshGl();
        } else if (needMesh) {
            destroyEnvMeshGl();
            envMeshTexGl.resize(texCopy.size(), 0);
            glActiveTexture(GL_TEXTURE0);
            for (size_t i = 0; i < texCopy.size(); ++i) {
                const auto& t = texCopy[i];
                if (t.w <= 0 || t.h <= 0 || t.rgba.empty()) continue;
                GLuint id = 0;
                glGenTextures(1, &id);
                glBindTexture(GL_TEXTURE_2D, id);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, t.w, t.h, 0, GL_RGBA, GL_UNSIGNED_BYTE, t.rgba.data());
                glGenerateMipmap(GL_TEXTURE_2D);
                envMeshTexGl[i] = id;
            }
            glBindTexture(GL_TEXTURE_2D, 0);

            envMeshPartsGl.reserve(partsCopy.size());
            size_t totalTris = 0;
            for (const auto& p : partsCopy) {
                if (p.verts8.empty() || p.indices.empty()) continue;
                EnvMeshPartGl g{};
                glGenVertexArrays(1, &g.vao);
                glGenBuffers(1, &g.vbo);
                glGenBuffers(1, &g.ibo);
                glBindVertexArray(g.vao);
                glBindBuffer(GL_ARRAY_BUFFER, g.vbo);
                glBufferData(GL_ARRAY_BUFFER,
                             p.verts8.size() * sizeof(float), p.verts8.data(), GL_STATIC_DRAW);
                glEnableVertexAttribArray(0);
                glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 8 * sizeof(float), reinterpret_cast<void*>(0));
                glEnableVertexAttribArray(1);
                glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, 8 * sizeof(float), reinterpret_cast<void*>(12));
                glEnableVertexAttribArray(2);
                glVertexAttribPointer(2, 2, GL_FLOAT, GL_FALSE, 8 * sizeof(float), reinterpret_cast<void*>(24));
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, g.ibo);
                glBufferData(GL_ELEMENT_ARRAY_BUFFER,
                             p.indices.size() * sizeof(uint32_t), p.indices.data(), GL_STATIC_DRAW);
                glBindVertexArray(0);
                g.indexCount = static_cast<int>(p.indices.size());
                g.texIdx = p.texIdx;
                for (int c = 0; c < 4; ++c) g.color[c] = p.color[c];
                g.unlit = p.unlit;
                totalTris += p.indices.size() / 3;
                envMeshPartsGl.push_back(g);
            }
            envMeshUploaded = !envMeshPartsGl.empty();
            LOGI("Uploaded 3D GLB environment: parts=%zu tris=%zu textures=%zu",
                 envMeshPartsGl.size(), totalTris, envMeshTexGl.size());
        }
    }

    void drawEnvMeshParts(const Mat4& vp, float yOffset, float dim) {
        if (!envMeshUploaded || envMeshPartsGl.empty() || progEnvMesh == 0) return;
        glUseProgram(progEnvMesh);
        glUniformMatrix4fv(locEnvMesh.uVP, 1, GL_FALSE, vp.m);
        glUniform1f(locEnvMesh.uYOffset, yOffset);
        glUniform1f(locEnvMesh.uDim, dim);
        glUniform1i(locEnvMesh.uTex, 0);
        glActiveTexture(GL_TEXTURE0);
        glDisable(GL_CULL_FACE);
        for (const auto& g : envMeshPartsGl) {
            GLuint texId = (g.texIdx >= 0 && static_cast<size_t>(g.texIdx) < envMeshTexGl.size())
                ? envMeshTexGl[g.texIdx] : 0;
            glUniform1i(locEnvMesh.uUseTex, texId != 0 ? 1 : 0);
            if (texId != 0) glBindTexture(GL_TEXTURE_2D, texId);
            glUniform4f(locEnvMesh.uBaseColor, g.color[0], g.color[1], g.color[2], g.color[3]);
            glUniform1i(locEnvMesh.uUnlit, g.unlit ? 1 : 0);
            glBindVertexArray(g.vao);
            glDrawElements(GL_TRIANGLES, g.indexCount, GL_UNSIGNED_INT, nullptr);
        }
        glBindVertexArray(0);
        glBindTexture(GL_TEXTURE_2D, 0);
    }

    void drawControllerMesh(int handIdx, int kindIdx, const Mat4& vp, const Mat4& model,
                            const std::vector<ControllerPartRange>& parts,
                            bool useTex, bool highlightSubparts, float alpha) {
        if (handIdx < 0 || handIdx > 1 || kindIdx < 0 || kindIdx > 1) return;
        const auto& g = ctrlGlMesh[handIdx][kindIdx];
        if (!g.uploaded || g.indexCount <= 0 || progModel == 0) return;

        Mat4 mvp = vp * model;
        glUseProgram(progModel);
        glUniformMatrix4fv(locModel.uMVP, 1, GL_FALSE, mvp.m);
        glUniformMatrix4fv(locModel.uModel, 1, GL_FALSE, model.m);
        bool texOk = useTex && ctrlTexUploaded[handIdx] && ctrlGlTex[handIdx] != 0;
        glUniform1i(locModel.uUseTex, texOk ? 1 : 0);
        if (texOk) {
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, ctrlGlTex[handIdx]);
            glUniform1i(locModel.uTex, 0);
        }

        glBindVertexArray(g.vao);
        if (parts.empty()) {
            glUniform4f(locModel.uTint, 1.0f, 1.0f, 1.0f, alpha);
            glDrawElements(GL_TRIANGLES, g.indexCount, GL_UNSIGNED_SHORT, nullptr);
        } else {
            for (const auto& p : parts) {
                if (p.indexCount == 0) continue;
                float tr = 1.0f, tg = 1.0f, tb = 1.0f;
                if (highlightSubparts && kindIdx == MESH_KIND_CONTROLLER) {
                    if (p.partId == PART_TRIGGER_BACK) {
                        tr = 1.35f; tg = 0.88f; tb = 0.45f; // Highlight trigger (Bn_trigger_back)
                    } else if (p.partId == PART_TRIGGER_SIDE) {
                        tr = 0.55f; tg = 1.30f; tb = 0.92f; // Highlight side grip (Bn_trigger_side)
                    }
                }
                glUniform4f(locModel.uTint, tr, tg, tb, alpha);
                const void* offsetPtr = reinterpret_cast<const void*>(
                    static_cast<uintptr_t>(p.indexOffset) * sizeof(uint16_t));
                glDrawElements(GL_TRIANGLES, static_cast<GLsizei>(p.indexCount), GL_UNSIGNED_SHORT, offsetPtr);
            }
        }
        glBindVertexArray(0);
    }

    void ensureWindowMesh(int slot, const SpatialWindow& win) {
        auto& m = winMeshes[slot];
        const float effWidth = win.effectiveWidth();
        const float effDist = win.effectiveDistance();
        const bool isSphere = isSphereStereoMode(win.stereoMode);
        const int meshMode = isSphere ? (isHalf180StereoMode(win.stereoMode) ? 180 : 360) : 0;
        const float verticalFov = win.sphereVerticalFov();
        if (m.valid && m.stereoMode == meshMode
            && (isSphere ? m.verticalFov == verticalFov : (std::fabs(m.width - effWidth) < 1e-4f
                             && std::fabs(m.aspect - win.aspect) < 1e-4f
                             && std::fabs(m.curvature - win.curvature) < 1e-4f
                             && std::fabs(m.effDist - effDist) < 1e-4f))) {
            return;
        }

        // Build curved/flat/sphere mesh vertices (5 floats: x,y,z,u,v) only when geometry actually changed
        std::vector<float> verts;
        std::vector<uint16_t> idxs;
        const int segX = isSphere ? 60 : (win.isHud ? 28 : 32);
        const int segY = isSphere ? 40 : (win.isHud ? 2 : 12);
        verts.reserve((segX + 1) * (segY + 1) * 5);
        idxs.reserve(segX * segY * 6);

        if (isSphere) {
            float radius = 12.0f;
            float spanLon = isHalf180StereoMode(win.stereoMode) ? PI : (2.0f * PI);
            for (int iy = 0; iy <= segY; ++iy) {
                float v = (float)iy / segY;
                float lat = (0.5f - v) * verticalFov;
                float cl = std::cos(lat), sl = std::sin(lat);
                for (int ix = 0; ix <= segX; ++ix) {
                    float u = (float)ix / segX;
                    float lon = (u - 0.5f) * spanLon;
                    float x = radius * cl * std::sin(lon);
                    float y = radius * sl;
                    float z = -radius * cl * std::cos(lon);
                    verts.insert(verts.end(), {x, y, z, u, v});
                }
            }
        } else {
            float padV = win.isHud ? 0.0f : 0.125f;
            float padU = win.isHud ? 0.0f : (0.125f / std::max(0.45f, win.aspect));
            for (int iy = 0; iy <= segY; ++iy) {
                float v = -padV + (1.0f + 2.0f * padV) * ((float)iy / segY);
                for (int ix = 0; ix <= segX; ++ix) {
                    float u = -padU + (1.0f + 2.0f * padU) * ((float)ix / segX);
                    Vec3 p = win.localPoint(u, v);
                    verts.insert(verts.end(), {p.x, p.y, p.z, u, v});
                }
            }
        }
        for (int iy = 0; iy < segY; ++iy) {
            for (int ix = 0; ix < segX; ++ix) {
                uint16_t a = iy * (segX + 1) + ix;
                uint16_t b = a + 1;
                uint16_t c = a + (segX + 1);
                uint16_t d = c + 1;
                idxs.insert(idxs.end(), {a, c, b, b, c, d});
            }
        }

        glBindVertexArray(m.vao);
        glBindBuffer(GL_ARRAY_BUFFER, m.vbo);
        glBufferData(GL_ARRAY_BUFFER, verts.size() * sizeof(float), verts.data(), GL_STATIC_DRAW);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, m.ibo);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, idxs.size() * sizeof(uint16_t), idxs.data(), GL_STATIC_DRAW);

        m.indexCount = static_cast<int>(idxs.size());
        m.width = effWidth;
        m.aspect = win.aspect;
        m.curvature = win.curvature;
        m.effDist = effDist;
        m.stereoMode = meshMode;
        m.verticalFov = verticalFov;
        m.valid = true;
    }

    void drawWindowMesh(int slot, const SpatialWindow& win, const float texMat[16],
                        const Mat4& vp, const Vec3& headPos, int eye,
                        float hudAlpha, float contentAlpha, float tSec, float dimVal, const Cv10Optics& viewOptics,
                        int cinOverlayState = 0) {
        if (!win.visible) return;
        ensureWindowMesh(slot, win);
        const bool isSphere = isSphereStereoMode(win.stereoMode);

        Mat4 model = isSphere
            ? Mat4::fromQuatTrans(win.sphereOrientation(), headPos)
            : Mat4::fromQuatTrans(win.orientation(), win.center(headPos));
        Mat4 mvp = vp * model;

        glUseProgram(progWin);
        glUniformMatrix4fv(locWin.uMVP, 1, GL_FALSE, mvp.m);
        glUniformMatrix4fv(locWin.uTexMat, 1, GL_FALSE, texMat);
        glUniform1i(locWin.uHasFrame, win.hasFrame ? 1 : 0);
        glUniform1i(locWin.uStereoMode, win.stereoMode);
        glUniform1i(locWin.uEye, win.swapEyes ? (1 - eye) : eye);
        glUniform2f(locWin.uTexSize, win.texW, win.texH);
        glUniform2f(locWin.uEyeGap, win.eyeGapX, win.eyeGapY);
        glUniform4f(locWin.uUvCrop, win.cropOffX, win.cropOffY, win.cropScaleX, win.cropScaleY);
        float hoverA = win.hovered ? (win.isHud ? hudAlpha : contentAlpha) : 0.0f;
        glUniform1f(locWin.uHoverAlpha, hoverA);
        glUniform1f(locWin.uAspect, win.aspect);
        glUniform2f(locWin.uHitUv, win.hitU, win.hitV);
        glUniform1i(locWin.uIsHud, win.isHud ? 1 : 0);
        glUniform1f(locWin.uTime, tSec);
        glUniform1f(locWin.uGrabbed, win.resizing ? (2.0f + static_cast<float>(std::max(0, win.resizeCorner))) : (win.grabbed ? 1.0f : 0.0f));
        glUniform1f(locWin.uDim, dimVal);
        // Enhancements (EASU/LocalSR/sharpen) apply strictly to the primary big screen or VR180/360 sphere,
        // never to secondary side windows, performance monitor, or HUD overlays in the Eye FBO.
        glUniform1f(locWin.uSharpness, isSphere ? viewOptics.sharpness : 0.0f);
        glUniform1i(locWin.uLocalSr, (isSphere && viewOptics.localSr && !win.isHud) ? 1 : 0);
        glUniform1i(locWin.uSrCast, slot == 0 || slot == 2);
        if (locWin.uCinemaOverlayState >= 0) {
            glUniform1i(locWin.uCinemaOverlayState, (slot == 1) ? cinOverlayState : 0);
        }

        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, win.oesTexId);
        glUniform1i(locWin.uTex, 0);

        glBindVertexArray(winMeshes[slot].vao);
        if (isSphere) {
            glDepthMask(GL_FALSE);
        }
        glDrawElements(GL_TRIANGLES, static_cast<GLsizei>(winMeshes[slot].indexCount), GL_UNSIGNED_SHORT, nullptr);
        if (isSphere) {
            glDepthMask(GL_TRUE);
        }
    }

    void renderFrame(float dtSec, int depthMode, int strength, int position) {
        pacingNs = 0;
        if (eglDisplay == EGL_NO_DISPLAY || eglSurface == EGL_NO_SURFACE) return;
        // This fence limits GPU work. It does not account for completed buffers waiting for composition.
        const int64_t waitStartNs = ExternalPoseState::monotonicNowNs();
        RenderTimingStats::FenceWaitStatus fenceStatus = RenderTimingStats::FENCE_NONE;
        if (prevFrameSync != nullptr) {
            GLenum waitRes = glClientWaitSync(prevFrameSync, GL_SYNC_FLUSH_COMMANDS_BIT, 50000000ULL /* 50ms cap */);
            switch (waitRes) {
                case GL_ALREADY_SIGNALED:    fenceStatus = RenderTimingStats::FENCE_ALREADY;   break;
                case GL_CONDITION_SATISFIED: fenceStatus = RenderTimingStats::FENCE_SATISFIED; break;
                case GL_TIMEOUT_EXPIRED:     fenceStatus = RenderTimingStats::FENCE_TIMEOUT;   break;
                case GL_WAIT_FAILED:         fenceStatus = RenderTimingStats::FENCE_FAILED;    break;
                default:                     fenceStatus = RenderTimingStats::FENCE_FAILED;    break;
            }
            glDeleteSync(prevFrameSync);
            prevFrameSync = nullptr;
        }
        const int64_t fenceDurNs = ExternalPoseState::monotonicNowNs() - waitStartNs;
        int64_t frameStartNs;
        timeSec += dtSec;
        const float snapTimeSec = timeSec;

        // 1. Obtain current head pose, update interaction & snapshot render state under brief lock
        Quat headQ = Quat::identity();
        Vec3 headP{0, 0, 0};
        Vec3 rayOrig{0, 0, 0}, rayDir{0, 0, -1};
        Vec3 beamOrig{0, 0, 0};
        bool hasSecondaryRay = false;
        Vec3 secRayOrig{0, 0, 0}, secRayDir{0, 0, -1};
        int directSlot = -1;
        SpatialWindow directWin{};
        uint64_t directFrame = 0;
        float directTexMat[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        bool usedExtHeadThisFrame = false;
        uint32_t usedExtHeadSeq = 0;
        uint32_t usedRecenterSeq = 0;
        int64_t usedExtHeadDevNs = 0;
        int64_t usedExtHeadHostNs = 0;
        int64_t usedExtHeadAgeMs = -1;
        int snapTargetPeriodUs = 11111;
        bool snapDiagTraceEnabled = false;

        SpatialWindow snapWindows[kMaxWindows];
        float snapTexMats[kMaxWindows][16];
        Cv10Optics snapOptics{};
        ViewingTuning snapViewing{};
        DepthConfig snapDepthCfg{};
        float snapCinemaDim = 1.0f;
        int snapCinemaOverlayState = 0;
        float snapSubOffsetM = 0.0f;
        int snapCinemaLockMode = kLockSpace;
        int snapTrackingState = 0;
        int snapHandSeq = 0;
        int64_t snapHandNs = 0;
        bool controllerDisplay = false;
        ImuFusion::RenderTiming early{}, late{};
        bool traceTiming = false;
        bool cinemaTiming = false;
        float snapHudReticleAlpha = 0.0f;
        float snapContentReticleAlpha = 0.0f;
        float snapRayBeamAlpha = 0.0f;
        float snapHudBounds[4] = {0.0f, 0.0f, 1.0f, 1.0f};
        bool snapDrawPrimaryBeam = false;
        bool snapPriGrabbing = false;
        bool snapSecGrabbing = false;
        int snapPriHitSlot = -1;
        Vec3 snapRayEnd{0, 0, -2.5f};
        Vec3 snapSecRayEnd{0, 0, -2.4f};
        bool snapHandLive[2] = {false, false};
        Quat snapHandQ[2] = {Quat::identity(), Quat::identity()};
        Vec3 snapHandP[2] = {{0, 0, 0}, {0, 0, 0}};
        float snapGestAlpha[2] = {};
        bool snapGestPinchActive[2] = {false, false};
        float snapGestPinchStrength[2] = {0.0f, 0.0f};
        Vec3 snapGestJoints[2][kBareHandJointCount] = {};
        ControllerModelBinding snapCtrlBinding[2];
        bool snapCtrlPreviewEnabled = false;
        bool snapEnvPanoEnabled = false;
        float snapEnvPanoYaw = 0.0f;
        bool snapEnvMeshEnabled = false;
        float snapEnvMeshYOffset = -1.60f;
        uint32_t snapEnvVersion = 0;
        Vec3 snapMeshCenter[2][2] = {{{0,0,0},{0,0,0}}, {{0,0,0},{0,0,0}}};
        float snapMeshExtent[2][2] = {{1.0f, 1.0f}, {1.0f, 1.0f}};
        std::vector<ControllerPartRange> snapMeshParts[2][2];
        {
            std::lock_guard<std::mutex> lk(stateMu);
            // Timestamp the snapshot after locking. An arriving packet between
            // the GPU fence and this lock must not look like a future sample.
            frameStartNs = ExternalPoseState::monotonicNowNs();
            ExternalPoseState::Sampled ext = extPose.sample(frameStartNs);
            bool extHeadLive = ext.headLive;
            bool physH0Live = (controlMode == CTRL_6DOF_DUAL) && ext.handLive[0];
            bool physH1Live = (controlMode == CTRL_6DOF_DUAL) && ext.handLive[1];
            controllerDisplay = optics.cv10PanelRotate && controlMode == CTRL_6DOF_DUAL && extHeadLive;
            snapHandSeq = handSequence;
            snapHandNs = std::max(ext.handLastHostNs[0],ext.handLastHostNs[1]);
            for (int h=0; h<2; ++h) {
                const Quat raw = ext.handQ[h];
                if (controllerDisplay && ext.handState[h]==2 && !pressState[h].active) {
                    ext.handQ[h] = handAim[h].project(ext.handQ[h],frameStartNs,ext.recenterSeq,
                                                     targetPeriodUs * 1000LL,controllerLeadNs);
                } else handAim[h] = {};
                if (controllerDisplay && diagTraceEnabled && ext.handLive[h]) {
                    const Quat& aim = ext.handQ[h];
                    pushDiagLocked("CTRL_AIM f=%llu h=%d state=%d press=%d raw=%.6f,%.6f,%.6f,%.6f aim=%.6f,%.6f,%.6f,%.6f",
                        (unsigned long long)(renderFrameCounter+1),h,ext.handState[h],pressState[h].active ? 1 : 0,
                        raw.x,raw.y,raw.z,raw.w,aim.x,aim.y,aim.z,aim.w);
                }
            }

            if (cinemaLockMode == kLockFixed0Dof) {
                // Absolute 0DoF Cinema Lock: weld screen dead-center with ZERO pixel jitter or sway!
                headQ = lock0DofHeadQ;
                headP = {0.0f, 0.0f, 0.0f};
                activeTrackingState = 0;
            } else if (extHeadLive) {
                headQ = ext.headQ;
                headP = ext.headP;
                activeTrackingState = (physH0Live || physH1Live) ? 2 : 1;
                usedExtHeadThisFrame = true;
                usedExtHeadSeq = ext.headPoseSeq;
                usedRecenterSeq = ext.recenterSeq;
                usedExtHeadDevNs = ext.headDeviceNs;
                usedExtHeadHostNs = ext.headLastHostNs;
                usedExtHeadAgeMs = ext.headAgeMs;
            } else if (!requirePulsar) {
                // In Smooth Gimbal mode always lock roll so slight neck tilts never wobble the horizon
                imu3dof.setRollLock(rollLockUser || cinemaLockMode == kLockGimbal);
                if (cinemaLockMode == kLockSpace) {
                    char level[PROP_VALUE_MAX];
                    traceTiming = __system_property_get("log.tag.PulsarP1", level) == 1 && level[0] == 'D';
                }
                headQ = imu3dof.sampleForRender(dtSec, traceTiming ? &early : nullptr);
                bool hasInternal6Dof = runtime6dof.getHeadPose(headQ, headP);
                traceTiming = traceTiming && !hasInternal6Dof && early.sequence != 0;
                cinemaTiming = !hasInternal6Dof && cinemaLockMode == kLockSpace && hasEglFrameTimestamps;
                if (!hasInternal6Dof) {
                    // Pure rotational pivot in 3DoF cinema avoids near-screen breathing/neck arc parallax
                    headP = {0.0f, 0.0f, 0.0f};
                }
                activeTrackingState = 0;
            } else {
                activeTrackingState = 3; // Waiting for PULSAR 6DoF linkage
            }

            // Wait for the new reference space, never use the pre-reset pose.
            if (centerScreensPending && activeTrackingState != 3 && !extPose.recenterPending) {
                centerScreensOnView(windows, primaryScreenSlotLocked(), headQ, headP);
                centerScreensPending = false;
            }

            // Cache latest head pose so CF20 auto-yaw calibration & button handlers have current frame reference
            lastHeadQ = headQ;
            lastHeadP = headP;
            lastHeadYawRad = headQ.yaw();

            // RayNeo / XREAL-grade 2nd-order critically-damped Smooth Follow Gimbal (runs ONLY in kLockGimbal!)
            // - 6.5 deg gentle feathered deadzone eats unconscious watching micro-movements
            // - Critically damped spring (wn=1.85 rad/s, zeta=1.0) with 24 deg/s slow speed cap -> zero jerk, zero overshoot
            if (cinemaLockMode == kLockGimbal) {
                Vec3 fwd = headQ.rotate({0, 0, -1});
                float hYawDeg = std::atan2(-fwd.x, -fwd.z) / DEG2RAD;
                float cy = std::max(-0.96f, std::min(0.96f, fwd.y));
                float hPitchDeg = std::asin(cy) / DEG2RAD;

                float dy = hYawDeg - gimbalYawDeg;
                while (dy > 180.0f) dy -= 360.0f;
                while (dy < -180.0f) dy += 360.0f;
                float dp = gimbalTargetPitchDeg(hPitchDeg) - gimbalPitchDeg;
                stepGimbalAxis(dy, kGimbalYawDeadDeg, gimbalYawFollowWeight(hPitchDeg),
                               dtSec, gimbalYawDeg, gimbalYawVel, gimbalYawFollowing, -180.0f, 180.0f, true);
                stepGimbalAxis(dp, kGimbalPitchDeadDeg, 1.0f,
                               dtSec, gimbalPitchDeg, gimbalPitchVel, gimbalPitchFollowing, -58.0f, 75.0f, false);

                for (int i = 0; i < kMaxWindows; ++i) {
                    windows[i].gimbalYawDeg = gimbalYawDeg;
                    windows[i].gimbalPitchDeg = gimbalPitchDeg;
                }
            } else {
                gimbalYawVel = 0.0f;
                gimbalPitchVel = 0.0f;
                gimbalYawFollowing = false;
                gimbalPitchFollowing = false;
                for (int i = 0; i < kMaxWindows; ++i) {
                    windows[i].gimbalYawDeg = 0.0f;
                    windows[i].gimbalPitchDeg = 0.0f;
                }
            }

            // A BLE notification can arrive between frameStartNs and acquiring stateMu.
            const bool cf20Live = controlMode == CTRL_CF20 && cf20Pose.isLive(ExternalPoseState::monotonicNowNs());
            if (cf20Live) {
                const bool cf20Interacting = cf20PrimaryHeld || grabHand == kGrabHandCf20 || std::fabs(cf20StickY) > 0.05f;
                const bool aligned = cf20Pose.alignIfPending(headQ);
                if (cinemaLockMode == kLockGimbal) {
                    if (hasPrevGimbalYaw && !aligned) {
                        float dGimbalYawDeg = gimbalYawDeg - prevGimbalYawDeg;
                        while (dGimbalYawDeg > 180.0f) dGimbalYawDeg -= 360.0f;
                        while (dGimbalYawDeg < -180.0f) dGimbalYawDeg += 360.0f;
                        cf20Pose.applyYawDelta(dGimbalYawDeg * DEG2RAD);
                    }
                    prevGimbalYawDeg = gimbalYawDeg;
                    hasPrevGimbalYaw = true;
                } else {
                    hasPrevGimbalYaw = false;
                }
                cf20Pose.updateArmAndActivity(dtSec, headQ, cf20Interacting);
            } else {
                hasPrevGimbalYaw = false;
            }

            // Pointer ray policy (strictly mutually exclusive across Gaze / CF20 / Gesture / 6DoF Dual):
            // - CTRL_GESTURE: ONLY bare-hand rays & skeletons (physical controllers ignored).
            // - CTRL_6DOF_DUAL: ONLY 6DoF physical controllers when PULSAR session is active.
            // - CTRL_CF20 / CTRL_GAZE: standalone single-remote or head-gaze.
            touchpadIdleSec = std::min(99.0f, touchpadIdleSec + dtSec);
            BareHandState::Sampled gest{};
            if (controlMode == CTRL_GESTURE) {
                Quat rQ = extPose.headEver ? extPose.recenterQ : Quat::identity();
                Vec3 rP = extPose.headEver ? extPose.recenterP : Vec3{0.0f, 0.0f, 0.0f};
                gest = bareHands.sample(frameStartNs, headP, headQ, rQ, rP, extPose.recenterSeq);
            }
            bool has6DofHand = (physH0Live || physH1Live);
            bool hasGestHand = (controlMode == CTRL_GESTURE) && (gest.handLive[0] || gest.handLive[1]);
            bool extSessionActive = extHeadLive || has6DofHand || hasGestHand;
            bool use6DofHands = (controlMode == CTRL_6DOF_DUAL) && has6DofHand;
            bool use6DofRayMode = (controlMode == CTRL_6DOF_DUAL) && (extHeadLive || has6DofHand);
            bool useGestureHands = hasGestHand;
            bool useDualHands = use6DofHands || useGestureHands;
            bool activeHandLive[2] = {
                useGestureHands ? gest.handLive[0] : (use6DofHands ? physH0Live : false),
                useGestureHands ? gest.handLive[1] : (use6DofHands ? physH1Live : false)
            };
            bool h0Live = activeHandLive[0];
            bool h1Live = activeHandLive[1];
            Quat cf20WorldQ = cf20Live ? cf20Pose.worldOrientation() : Quat::identity();
            Vec3 cf20Dir = cf20Live ? cf20WorldQ.rotate({0, 0, -1}).normalized() : Vec3{0, 0, -1};
            bool cf20Awake = cf20Live && (!hudCollapsed || cf20Pose.idleSec < Cf20PoseState::kIdleSec);
            // Head-gaze works whenever CTRL_GAZE is explicitly selected and in Space Hover mode
            // (independent of 3DoF vs 6DoF head tracking!).
            bool gazeAllowed = (controlMode == CTRL_GAZE) && (cinemaLockMode == kLockSpace);
            if (gazeAllowed && hudCollapsed) {
                // Menu collapsed: gaze ray + dot hide; they return only when the head tips sharply DOWN
                Vec3 gf = headQ.rotate({0, 0, -1});
                float headPitch = std::asin(std::max(-1.0f, std::min(1.0f, gf.y))) / DEG2RAD;
                const auto& refWin = windows[primaryScreenSlotLocked()];
                float rel = headPitch - (refWin.pitchDeg + refWin.dragPitchDeg);
                if (rel < -28.0f) gazeLookDownReveal = true;
                else if (rel > -15.0f) gazeLookDownReveal = false;
            } else {
                gazeLookDownReveal = false;
            }
            bool gazeVisible = gazeAllowed && (!hudCollapsed || gazeLookDownReveal);
            bool touchpadLive = (!use6DofRayMode && !cf20Live && !gazeAllowed && controlMode != CTRL_GESTURE && touchpadIdleSec < 3.0f);
            bool hasActivePointer = useDualHands || cf20Live || gazeVisible || touchpadLive;

            // Update per-hand ray motion activity timestamps (so an actively moving hand seamlessly
            // claims cursor ownership over a resting hand on the same window BEFORE press!)
            Vec3 curHandOrig[2] = {{0, 0, 0}, {0, 0, 0}};
            Vec3 curHandDir[2] = {{0, 0, -1}, {0, 0, -1}};
            for (int h = 0; h < 2; ++h) {
                if (activeHandLive[h]) {
                    if (useGestureHands) {
                        curHandOrig[h] = gest.aimOrigin[h];
                        curHandDir[h] = gest.aimDir[h];
                    } else {
                        curHandOrig[h] = handRayOriginLocked(ext, h);
                        curHandDir[h] = ext.handQ[h].rotate({0, 0, -1}).normalized();
                    }
                    if (hasPrevHandRay[h]) {
                        float dotD = std::max(-1.0f, std::min(1.0f, curHandDir[h].dot(prevHandRayDir[h])));
                        float angDeg = std::acos(dotD) / DEG2RAD;
                        float posDist = (curHandOrig[h] - prevHandRayOrig[h]).len();
                        if (angDeg > 0.35f || posDist > 0.003f) {
                            handMotionNs[h] = frameStartNs;
                        }
                    } else {
                        handMotionNs[h] = frameStartNs;
                    }
                    prevHandRayOrig[h] = curHandOrig[h];
                    prevHandRayDir[h] = curHandDir[h];
                    hasPrevHandRay[h] = true;
                } else {
                    hasPrevHandRay[h] = false;
                }
            }

            // Track mid-press tracking loss independently per hand (never affects the other hand)
            for (int h = 0; h < 2; ++h) {
                if (pressState[h].active && (extSessionActive || pressState[h].startedWith6DofHand) && !activeHandLive[h]) {
                    if (!pressState[h].lostDuringPress) {
                        pressState[h].lostDuringPress = true;
                        pushDiagLocked(
                            "PRESS_TRACK_LOST fId=%llu hand=%d press=%s(%.4f,%.4f) wasGrab=%d track=%d live=(%d,%d)",
                            (unsigned long long)(renderFrameCounter + 1), h,
                            slotTag(pressState[h].pressSlot), pressState[h].pressU, pressState[h].pressV,
                            (grabHand == h && grabActive) ? 1 : 0, activeTrackingState,
                            h0Live ? 1 : 0, h1Live ? 1 : 0);
                    }
                }
            }

            // Update 6DoF / Gesture Ray Grab & Drag state using exact closed-form spherical solver
            // (zero press jump when still, zero smoothing lag, grabbed UV stays locked under the ray!)
            bool grabJustStarted = false;
            const char* grabStartReason = "";
            float grabStartMoveDeg = 0.0f;
            float grabWinBeforeDy = 0.0f, grabWinBeforeDp = 0.0f, grabWinBeforeDist = 0.0f;
            if (grabHand >= 0 && grabSlot >= 0 && grabSlot < kMaxWindows) {
                bool isCf20Grab = (grabHand == kGrabHandCf20);
                bool grabSourceLive = isCf20Grab ? cf20Live : (useDualHands && grabHand <= 1 && activeHandLive[grabHand]);
                if (!grabSourceLive || !windows[grabSlot].visible) {
                    pushDiagLocked(
                        "GRAB_LOST fId=%llu hand=%d slot=%s wasActive=%d handLive=%d winVis=%d track=%d live=(%d,%d)",
                        (unsigned long long)(renderFrameCounter + 1), grabHand, slotTag(grabSlot),
                        grabActive ? 1 : 0, grabSourceLive ? 1 : 0,
                        windows[grabSlot].visible ? 1 : 0, activeTrackingState,
                        h0Live ? 1 : 0, h1Live ? 1 : 0);
                    windows[grabSlot].grabbed = false;
                    windows[grabSlot].resizing = false;
                    windows[grabSlot].resizeCorner = -1;
                    grabHand = -1;
                    grabSlot = -1;
                    grabActive = false;
                    grabEverMoved = false;
                    grabIsResize = false;
                    grabDidDepth = false;
                    grabCorner = -1;
                    dragTraceLeft = 0;
                } else {
                    auto& gw = windows[grabSlot];
                    Vec3 gOrig = isCf20Grab
                        ? cf20Pose.wristOrigin(headP)
                        : curHandOrig[grabHand];
                    Vec3 gDir = isCf20Grab ? cf20Dir : curHandDir[grabHand];
                    float gStickY = isCf20Grab ? cf20StickY : (use6DofHands ? grabStickY[grabHand] : 0.0f);
                    Vec3 anchor = (gw.followHead ? headP : Vec3{0, 0, 0}) + gw.worldOffset;
                    Vec3 vLocalPre = gw.localCenter() + gw.localPoint(grabU, grabV);
                    float rPre = std::max(0.25f, vLocalPre.len());
                    Vec3 curDirFromAnchor = rayAnchorSphereDirection(anchor, rPre, gOrig, gDir, grabHitDist);
                    float moveAngleDeg = std::acos(
                        std::max(-1.0f, std::min(1.0f, curDirFromAnchor.dot(grabStartDirFromAnchor)))) / DEG2RAD;
                    int64_t heldNs = frameStartNs - grabPressNs;

                    if (!grabActive) {
                        bool isCollapsedHudGrab = (grabSlot == kSlotHud && hudCollapsed);
                        bool isContentGrab = (grabSlot >= 0 && grabSlot < kSlotHud);
                        if (isContentGrab && viewing.editLocked) {
                            grabHand = -1;
                            grabSlot = -1;
                            grabActive = false;
                            grabEverMoved = false;
                            grabIsResize = false;
                            grabDidDepth = false;
                            grabCorner = -1;
                        } else {
                        bool byMove = grabIsResize
                            ? (moveAngleDeg > 2.2f)
                            : (isCollapsedHudGrab ? (moveAngleDeg > 2.5f) : (moveAngleDeg > 3.0f));
                        bool byDepthStick = isContentGrab && (std::fabs(gStickY) > 0.18f);
                        // Collapsed expand pill activates drag strictly on movement so a slightly slower stationary click still expands the menu.
                        bool byHold = !grabIsResize && !isCollapsedHudGrab && (heldNs >= 220000000LL);
                        if (byHold || byMove || byDepthStick) {
                            grabActive = true;
                            grabEverMoved = true;
                            grabDidDepth = byDepthStick;
                            gw.grabbed = true;
                            gw.resizing = grabIsResize;
                            gw.resizeCorner = grabIsResize ? grabCorner : -1;
                            grabJustStarted = true;
                            grabStartReason = grabIsResize
                                ? (byDepthStick ? "cornerDepthStick" : "cornerResizeMove")
                                : (byDepthStick ? "barDepthStick"
                                    : (byMove ? (isCollapsedHudGrab ? "collapsedHudMove>2.5deg" : "move>3deg") : "hold>=220ms"));
                            grabStartMoveDeg = moveAngleDeg;
                            grabWinBeforeDy = gw.dragYawDeg;
                            grabWinBeforeDp = gw.dragPitchDeg;
                            grabWinBeforeDist = gw.effectiveDistance();
                            if (diagTraceEnabled) dragTraceLeft = 6;
                        }
                        }
                    }
                    if (grabActive) {
                        if (grabIsResize) {
                            if (std::fabs(gStickY) > 0.18f) {
                                grabDidDepth = true;
                                float cdt = std::min(dtSec, 0.05f);
                                float speed = std::max(1.6f, gw.effectiveDistance() * 0.60f);
                                gw.dragDistOffset = std::max(1.20f - gw.distance,
                                                             std::min(SpatialWindow::kMaxContentDistance - gw.distance,
                                                                      gw.dragDistOffset + gStickY * speed * cdt));
                                // Re-anchor resize start so depth adjustment never distorts width
                                grabResizeStartWidth = gw.effectiveWidth();
                                grabResizeStartLocal = gw.localPoint(grabU, grabV);
                                grabStartDirFromAnchor = curDirFromAnchor;
                            } else if (!grabDidDepth) {
                                gw.dragWidthScale = solveWindowCornerResizeScale(
                                    gw, headP, grabCorner, grabResizeStartWidth, grabResizeStartLocal, gOrig, gDir);
                            } else if (moveAngleDeg > 2.5f) {
                                grabDidDepth = false;
                            }
                        } else {
                            // Top/bottom bar long-press drag: orientation move + depth push/pull via stick or CF20 touchpad
                            if (grabSlot < kSlotHud && std::fabs(gStickY) > 0.18f) {
                                grabDidDepth = true;
                                float cdt = std::min(dtSec, 0.05f);
                                float speed = std::max(1.6f, gw.effectiveDistance() * 0.60f);
                                gw.dragDistOffset = std::max(1.20f - gw.distance,
                                                             std::min(SpatialWindow::kMaxContentDistance - gw.distance,
                                                                      gw.dragDistOffset + gStickY * speed * cdt));
                            }
                            const bool content = !gw.isHud && !isSphereStereoMode(gw.stereoMode);
                            const bool slide = content && (grabSlot == 0 || grabSlot == 1) && gw.curvature < .02f;
                            if (slide) {
                                slideFlatScreen(gw, headP, grabU, grabV, gOrig, gDir);
                            } else {
                                solveWindowDragOrientation(gw, headP, grabU, grabV, grabHitDist, gOrig, gDir,
                                                           gw.dragYawDeg, gw.dragPitchDeg);
                            }
                            if (isCf20Grab && content && !grabDidDepth) {
                                cf20ScreenDrag.constrain(gw, slide, cf20WorldQ);
                            }
                        }
                    }
                }
            }

            int primaryHandIdx = -1;
            int secHandIdx = -1;
            if (useDualHands) {
                primaryHandIdx = h1Live ? 1 : 0;
                rayOrig = curHandOrig[primaryHandIdx];
                rayDir = curHandDir[primaryHandIdx];
                if (h0Live && h1Live) {
                    hasSecondaryRay = true;
                    secHandIdx = 0;
                    secRayOrig = curHandOrig[0];
                    secRayDir = curHandDir[0];
                }
            } else if (cf20Live) {
                // Official Huawei HVRArmModel: velocity-gated torso follow + elbow/wrist split + arm extension
                rayOrig = cf20Pose.wristOrigin(headP);
                rayDir = cf20Dir;
            } else if (touchpadLive) {
                // Temporary virtual ray while actively sliding Phone Touchpad (auto-hides 3s after release)
                rayOrig = headP + headQ.rotate({0.20f, -0.26f, -0.58f});
                Quat aimQ = headQ * Quat::fromEulerYXZ(ptrYawDeg * DEG2RAD, ptrPitchDeg * DEG2RAD, 0.0f);
                rayDir = aimQ.rotate({0, 0, -1}).normalized();
            } else if (gazeVisible) {
                // Head-gaze: cast from head center along the view direction
                rayOrig = headP;
                rayDir = headQ.rotate({0, 0, -1}).normalized();
            } else {
                // No pointer source (gaze off/hidden, gesture idle, or 6DoF connected without live controller)
                rayOrig = {0.0f, 0.0f, 0.0f};
                rayDir = {0.0f, 0.0f, -1.0f};
            }
            beamOrig = rayOrig;
            if (cf20Live) {
                // Official HVRLinePointer 3DoF visual beam starts at controller nose along ray direction
                beamOrig = cf20Pose.beamTipOrigin(headP);
            } else if (!useDualHands && !touchpadLive && gazeVisible) {
                // Visible laser starts from a lower-right 'hand' point so it is a readable line (not end-on)
                beamOrig = headP + headQ.rotate({0.13f, -0.17f, -0.40f});
            }

            int bestIdx = -1;
            float bestU = 0.5f, bestV = 0.5f;
            Vec3 bestHit = rayOrig + rayDir * 2.5f;
            Vec3 secBestHit = secRayOrig + secRayDir * 2.4f;
            int priHitSlot = -1;
            int secBestIdx = -1;
            int curPriCursorHand = -1;
            int winCursorOwner[kMaxWindows] = {-1, -1, -1, -1, -1, -1};
            bool anyHudHit = false;
            bool anyContentHit = false;
            for (int i = 0; i < kMaxWindows; ++i) windows[i].hovered = false;

            if (useDualHands) {
                // Cast rays independently per hand so left & right hands NEVER overwrite each other's hit
                for (int h = 0; h < 2; ++h) {
                    if (activeHandLive[h]) {
                        HandHit hh{};
                        castRayLocked(curHandOrig[h], curHandDir[h], headP, hh.slot, hh.u, hh.v, hh.worldHit);
                        handLiveHit[h] = hh;
                        if (useGestureHands && pressState[h].active && pressState[h].pressSlot == 0
                            && hh.slot == 0 && hh.u >= 0.0f && hh.u <= 1.0f && hh.v >= 0.0f && hh.v <= 1.0f) {
                            gesturePressLastPhoneU[h] = hh.u;
                            gesturePressLastPhoneV[h] = hh.v;
                            gesturePressHasPhoneEnd[h] = true;
                        }
                    } else {
                        handLiveHit[h] = HandHit{};
                    }
                }
                if (primaryHandIdx >= 0) {
                    priHitSlot = handLiveHit[primaryHandIdx].slot;
                    bestHit = (priHitSlot >= 0) ? handLiveHit[primaryHandIdx].worldHit : (rayOrig + rayDir * 2.8f);
                }
                if (hasSecondaryRay && secHandIdx >= 0) {
                    secBestIdx = handLiveHit[secHandIdx].slot;
                    secBestHit = (secBestIdx >= 0) ? handLiveHit[secHandIdx].worldHit : (secRayOrig + secRayDir * 2.4f);
                }

                // Deterministic cursor priority when both hands hover the SAME window:
                // active grab hand > single pressing hand > actively moving hand > lastActiveHand.
                // When hands point at DIFFERENT windows, BOTH windows display their own hand's visible cursor!
                int priCursorHand = selectPrimaryCursorHand(
                    activeHandLive, handLiveHit, pressState, grabHand, grabActive, lastActiveHand, handMotionNs);
                curPriCursorHand = priCursorHand;
                int lowCursorHand = 1 - priCursorHand;

                WindowCursorAssign assign = resolveWindowCursorAssignments(
                    activeHandLive, handLiveHit, pressState, grabHand, grabSlot, grabActive, grabU, grabV, priCursorHand);
                for (int i = 0; i < kMaxWindows; ++i) {
                    if (assign.hovered[i]) {
                        windows[i].hovered = true;
                        windows[i].hitU = assign.hitU[i];
                        windows[i].hitV = assign.hitV[i];
                        winCursorOwner[i] = assign.owner[i];
                        if (i == kSlotHud) anyHudHit = true;
                        else anyContentHit = true;
                    }
                }
                if (activeHandLive[priCursorHand] && handLiveHit[priCursorHand].slot >= 0) {
                    bestIdx = handLiveHit[priCursorHand].slot;
                    bestU = handLiveHit[priCursorHand].u;
                    bestV = handLiveHit[priCursorHand].v;
                } else if (activeHandLive[lowCursorHand] && handLiveHit[lowCursorHand].slot >= 0) {
                    bestIdx = handLiveHit[lowCursorHand].slot;
                    bestU = handLiveHit[lowCursorHand].u;
                    bestV = handLiveHit[lowCursorHand].v;
                }
            } else if (hasActivePointer) {
                handLiveHit[0] = HandHit{};
                handLiveHit[1] = HandHit{};
                castRayLocked(rayOrig, rayDir, headP, bestIdx, bestU, bestV, bestHit);
                if (cf20Live && cf20PressState.active && cf20PressState.pressSlot == 0
                    && bestIdx == 0 && bestU >= 0.0f && bestU <= 1.0f && bestV >= 0.0f && bestV <= 1.0f) {
                    cf20PressLastPhoneU = bestU;
                    cf20PressLastPhoneV = bestV;
                    cf20PressHasPhoneEnd = true;
                }
                priHitSlot = bestIdx;
                if (bestIdx >= 0 && bestIdx < kMaxWindows) {
                    windows[bestIdx].hovered = true;
                    windows[bestIdx].hitU = bestU;
                    windows[bestIdx].hitV = bestV;
                    winCursorOwner[bestIdx] = 2; // 3DoF gaze/touchpad
                    if (bestIdx == kSlotHud) anyHudHit = true;
                    else anyContentHit = true;
                }
            } else {
                handLiveHit[0] = HandHit{};
                handLiveHit[1] = HandHit{};
            }

            // Update Smart Reticle & Auto-Fade State Machine (zone visibility + 2.5s idle fade)
            float rayDegPerSec = 0.0f;
            if (hasActivePointer) {
                if (hasPrevRayDir && dtSec > 0.0005f) {
                    float c = std::max(-1.0f, std::min(1.0f, rayDir.dot(prevRayDir)));
                    rayDegPerSec = (std::acos(c) / DEG2RAD) / dtSec;
                }
                prevRayDir = rayDir;
                hasPrevRayDir = true;
            } else {
                hasPrevRayDir = false;
            }

            bool standaloneGaze = gazeVisible;
            if (anyHudHit || rayDegPerSec > 10.0f || useDualHands || cf20Awake || standaloneGaze) {
                pointerIdleSec = 0.0f;
            } else {
                pointerIdleSec = std::min(60.0f, pointerIdleSec + dtSec);
            }

            float hudTarget = (hasActivePointer && anyHudHit) ? 1.0f : 0.0f;
            bool allowScreenCursor = hasActivePointer && (
                standaloneGaze
                || screenInteractEnabled
                || windows[2].hovered /* PC Desktop */
                || useDualHands
                || cf20Awake
                || touchpadLive
                || (!use6DofRayMode && controlMode != CTRL_GESTURE && !pureCinemaMode && windows[0].hovered /* Phone Screen */));
            float contentTarget = (anyContentHit && allowScreenCursor && (standaloneGaze || cf20Awake || pointerIdleSec < 2.5f))
                ? 1.0f : 0.0f;

            float hudRate = (hudTarget > hudReticleAlpha) ? 14.0f : 7.0f;
            hudReticleAlpha += (hudTarget - hudReticleAlpha) * (1.0f - std::exp(-dtSec * hudRate));
            if (hudReticleAlpha < 0.005f) hudReticleAlpha = 0.0f;

            float contentRate = (contentTarget > contentReticleAlpha) ? 10.0f : 3.2f;
            contentReticleAlpha += (contentTarget - contentReticleAlpha) * (1.0f - std::exp(-dtSec * contentRate));
            if (contentReticleAlpha < 0.005f) contentReticleAlpha = 0.0f;

            if (use6DofRayMode) {
                rayBeamAlpha = use6DofHands ? 0.88f : 0.0f;
            } else if (controlMode == CTRL_GESTURE) {
                rayBeamAlpha = useGestureHands ? 0.86f : 0.0f;
            } else if (cf20Live) {
                float beamTarget = cf20Awake ? 0.85f : 0.0f;
                float beamRate = (beamTarget > rayBeamAlpha) ? 12.0f : 3.5f;
                rayBeamAlpha += (beamTarget - rayBeamAlpha) * (1.0f - std::exp(-dtSec * beamRate));
                if (rayBeamAlpha < 0.005f) rayBeamAlpha = 0.0f;
            } else {
                float beamTarget = touchpadLive
                    ? (std::max(hudReticleAlpha, contentReticleAlpha) * 0.82f)
                    : (gazeVisible ? 0.82f : 0.0f);
                float beamRate = (beamTarget > rayBeamAlpha) ? 10.0f : 3.5f;
                rayBeamAlpha += (beamTarget - rayBeamAlpha) * (1.0f - std::exp(-dtSec * beamRate));
                if (rayBeamAlpha < 0.005f) rayBeamAlpha = 0.0f;
            }

            hoveredWin = bestIdx;
            hoveredU = bestU;
            hoveredV = bestV;

            // Select primary active screen for Direct Single-Pass Compositor (zero FBO double-resampling!)
            // Covers both Planar (2D/SBS/OU) and Spherical ("Spherical Pro-HD": VR180/VR360/Fisheye/EAC)!
            const int directOrder[3] = {1, 0, 2}; // Cinema 3D -> Phone Screen -> PC Desktop
            for (int cand : directOrder) {
                if (windows[cand].visible && windows[cand].hasFrame) {
                    directSlot = cand;
                    directWin = windows[cand];
                    directFrame = sourceFrames[cand];
                    std::memcpy(directTexMat, texMats[cand], sizeof(directTexMat));
                    break;
                }
            }

            // Snapshot render state and RELEASE stateMu before submitting any OpenGL commands
            // so 135Hz PULSAR pose RX, HUD hover queries, and UI actions are NEVER blocked by GL!
            for (int i = 0; i < kMaxWindows; ++i) {
                snapWindows[i] = windows[i];
                std::memcpy(snapTexMats[i], texMats[i], sizeof(snapTexMats[i]));
            }
            snapOptics = optics;
            snapViewing = viewing;
            snapDepthCfg = depthCfg;
            snapDepthCfg.mode = depthMode;
            snapDepthCfg.strength = strength;
            snapDepthCfg.position = position;
            snapCinemaDim = cinemaDim;
            snapCinemaOverlayState = cinemaOverlayState;
            snapSubOffsetM = subtitleOffsetMeters;
            snapCinemaLockMode = cinemaLockMode;
            snapTrackingState = activeTrackingState;
            snapTargetPeriodUs = targetPeriodUs;
            snapDiagTraceEnabled = diagTraceEnabled;
            snapHudReticleAlpha = hudReticleAlpha;
            snapContentReticleAlpha = contentReticleAlpha;
            snapRayBeamAlpha = rayBeamAlpha;
            std::memcpy(snapHudBounds, hudActiveBounds, sizeof(snapHudBounds));
            snapDrawPrimaryBeam = (useDualHands || cf20Live || touchpadLive || gazeVisible) && (rayBeamAlpha > 0.01f);
            snapPriHitSlot = priHitSlot;
            snapPriGrabbing = grabActive && (
                (cf20Live && grabHand == kGrabHandCf20) ||
                (primaryHandIdx >= 0 && grabHand == primaryHandIdx));
            snapSecGrabbing = grabActive && (secHandIdx >= 0) && (grabHand == secHandIdx);
            // NEVER snap laser ray endpoint to windows[grabSlot].center(headP)!
            // Keep endpoint strictly at the actual ray hit point (or grabbed surface point if pitch-clamped at limit).
            auto grabbedWorldPoint = [&]() -> Vec3 {
                const auto& gw = windows[grabSlot];
                return gw.center(headP) + gw.orientation().rotate(gw.localPoint(grabU, grabV));
            };
            snapRayEnd = (priHitSlot >= 0)
                ? bestHit
                : ((snapPriGrabbing && grabSlot >= 0) ? grabbedWorldPoint() : (rayOrig + rayDir * 2.8f));
            snapSecRayEnd = (secBestIdx >= 0)
                ? secBestHit
                : ((snapSecGrabbing && grabSlot >= 0) ? grabbedWorldPoint() : (secRayOrig + secRayDir * 2.4f));

            // Emit diagnostic traces for cursor switches, drag start, and post-press/drag frames (only when enabled)
            renderFrameCounter++;
            if (diagTraceEnabled) {
                if (lastCommitted.valid) {
                    for (int i = 0; i < kMaxWindows; ++i) {
                        int prevOw = lastCommitted.winCursorOwner[i];
                        int curOw = winCursorOwner[i];
                        if ((prevOw == 0 && curOw == 1) || (prevOw == 1 && curOw == 0)) {
                            pushDiagLocked(
                                "CURSOR_SWITCH fId=%llu win=%s owner=%d->%d uv=(%.4f,%.4f)->(%.4f,%.4f) press=(%d,%d) grabH=%d active=%d",
                                (unsigned long long)renderFrameCounter, slotTag(i), prevOw, curOw,
                                lastCommitted.winHitU[i], lastCommitted.winHitV[i],
                                windows[i].hitU, windows[i].hitV,
                                pressState[0].active ? 1 : 0, pressState[1].active ? 1 : 0,
                                grabHand, grabActive ? 1 : 0);
                        }
                    }
                }
                if (grabJustStarted && grabHand >= 0 && grabHand <= 1 && grabSlot >= 0 && grabSlot < kMaxWindows) {
                    const auto& gw = windows[grabSlot];
                    const Vec3& rO = curHandOrig[grabHand];
                    const Vec3& rD = curHandDir[grabHand];
                    const HandHit& hh = handLiveHit[grabHand];
                    const Vec3& rEnd = (grabHand == primaryHandIdx) ? snapRayEnd : snapSecRayEnd;
                    float dGrabU = (hh.slot == grabSlot) ? (hh.u - grabU) : 0.0f;
                    float dGrabV = (hh.slot == grabSlot) ? (hh.v - grabV) : 0.0f;
                    pushDiagLocked(
                        "GRAB_START fId=%llu hand=%d slot=%s reason=%s moveDeg=%.2f live=(%d,%d) "
                        "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) hit=%s(%.4f,%.4f) "
                        "grabUV=(%.4f,%.4f) dGrabUV=(%+.4f,%+.4f) "
                        "visOwner=%d visUV=(%.4f,%.4f) rayEnd=(%.3f,%.3f,%.3f) "
                        "winBefore=(dy=%.2f,dp=%.2f,d=%.2f) winAfter=(dy=%.2f,dp=%.2f,d=%.2f)",
                        (unsigned long long)renderFrameCounter, grabHand, slotTag(grabSlot),
                        grabStartReason, grabStartMoveDeg, h0Live ? 1 : 0, h1Live ? 1 : 0,
                        rO.x, rO.y, rO.z, rD.x, rD.y, rD.z,
                        slotTag(hh.slot), hh.u, hh.v,
                        grabU, grabV, dGrabU, dGrabV,
                        winCursorOwner[grabSlot], gw.hitU, gw.hitV,
                        rEnd.x, rEnd.y, rEnd.z,
                        grabWinBeforeDy, grabWinBeforeDp, grabWinBeforeDist,
                        gw.dragYawDeg, gw.dragPitchDeg, gw.effectiveDistance());
                    if (dragTraceLeft > 0) dragTraceLeft--;
                } else if (dragTraceLeft > 0 && grabActive && grabHand >= 0 && grabHand <= 1 && grabSlot >= 0 && grabSlot < kMaxWindows) {
                    const auto& gw = windows[grabSlot];
                    const Vec3& rO = curHandOrig[grabHand];
                    const Vec3& rD = curHandDir[grabHand];
                    const HandHit& hh = handLiveHit[grabHand];
                    const Vec3& rEnd = (grabHand == primaryHandIdx) ? snapRayEnd : snapSecRayEnd;
                    float dGrabU = (hh.slot == grabSlot) ? (hh.u - grabU) : 0.0f;
                    float dGrabV = (hh.slot == grabSlot) ? (hh.v - grabV) : 0.0f;
                    pushDiagLocked(
                        "DRAG_FRAME fId=%llu hand=%d slot=%s live=(%d,%d) "
                        "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) hit=%s(%.4f,%.4f) "
                        "grabUV=(%.4f,%.4f) dGrabUV=(%+.4f,%+.4f) "
                        "visOwner=%d visUV=(%.4f,%.4f) rayEnd=(%.3f,%.3f,%.3f) win=(dy=%.2f,dp=%.2f,d=%.2f)",
                        (unsigned long long)renderFrameCounter, grabHand, slotTag(grabSlot),
                        h0Live ? 1 : 0, h1Live ? 1 : 0,
                        rO.x, rO.y, rO.z, rD.x, rD.y, rD.z,
                        slotTag(hh.slot), hh.u, hh.v,
                        grabU, grabV, dGrabU, dGrabV,
                        winCursorOwner[grabSlot], gw.hitU, gw.hitV,
                        rEnd.x, rEnd.y, rEnd.z,
                        gw.dragYawDeg, gw.dragPitchDeg, gw.effectiveDistance());
                    dragTraceLeft--;
                } else if (pressTraceLeft > 0 && (pressTraceHand == 0 || pressTraceHand == 1)) {
                    int phIdx = pressTraceHand;
                    int wRef = (pressState[phIdx].pressSlot >= 0) ? pressState[phIdx].pressSlot : handLiveHit[phIdx].slot;
                    const Vec3& rO = curHandOrig[phIdx];
                    const Vec3& rD = curHandDir[phIdx];
                    const HandHit& hh = handLiveHit[phIdx];
                    if (wRef >= 0 && wRef < kMaxWindows) {
                        const auto& gw = windows[wRef];
                        pushDiagLocked(
                            "PRESS_FRAME fId=%llu hand=%d grabAct=%d live=(%d,%d) "
                            "rayO=(%.3f,%.3f,%.3f) rayD=(%.3f,%.3f,%.3f) hit=%s(%.4f,%.4f) "
                            "visOwner=%d visUV=(%.4f,%.4f) win=%s(dy=%.2f,dp=%.2f,d=%.2f)",
                            (unsigned long long)renderFrameCounter, phIdx, grabActive ? 1 : 0,
                            h0Live ? 1 : 0, h1Live ? 1 : 0,
                            rO.x, rO.y, rO.z, rD.x, rD.y, rD.z,
                            slotTag(hh.slot), hh.u, hh.v,
                            winCursorOwner[wRef], gw.hitU, gw.hitV,
                            slotTag(wRef), gw.dragYawDeg, gw.dragPitchDeg, gw.effectiveDistance());
                    }
                    pressTraceLeft--;
                }
            }

            // Record committed frame snapshot so next press/release knows exact pre-event visible cursor & owner
            lastCommitted.valid = true;
            lastCommitted.frameId = renderFrameCounter;
            lastCommitted.frameNs = frameStartNs;
            lastCommitted.trackingState = activeTrackingState;
            lastCommitted.extHeadLive = extHeadLive;
            lastCommitted.headPoseSeq = usedExtHeadSeq;
            lastCommitted.priCursorHand = curPriCursorHand;
            for (int h = 0; h < 2; ++h) {
                lastCommitted.handLive[h] = activeHandLive[h];
                lastCommitted.handHostNs[h] = useGestureHands ? gest.lastHostNs[h] : ext.handLastHostNs[h];
                lastCommitted.handRayOrig[h] = curHandOrig[h];
                lastCommitted.handRayDir[h] = curHandDir[h];
                lastCommitted.handHit[h] = handLiveHit[h];

                if (diagTraceEnabled && (ext.handLive[h] != prevHandLiveDiag[h] || ext.handState[h] != prevHandStateDiag[h])) {
                    float dPosMm = 0.0f;
                    float dAngDeg = 0.0f;
                    if (ext.handLive[h] && hasLastValidHand[h]) {
                        dPosMm = (ext.handP[h] - lastValidHandP[h]).len() * 1000.0f;
                        Quat dq = (lastValidHandQ[h].conj() * ext.handQ[h]).normalized();
                        if (dq.w < 0.0f) dq = {-dq.x, -dq.y, -dq.z, -dq.w};
                        float cw = std::max(-1.0f, std::min(1.0f, dq.w));
                        dAngDeg = (2.0f * std::acos(cw)) / DEG2RAD;
                    }
                    bool modelVis = ext.handLive[h] && ctrlBinding[h].calibrated
                        && ctrlBinding[h].unitToMeters > 0.0f
                        && ctrlGlMesh[h][MESH_KIND_CONTROLLER].uploaded;
                    pushDiagLocked(
                        "HAND_TRANS fId=%llu monoMs=%lld hand=%d live=%d->%d st=%d->%d dPosMm=%.1f dAngDeg=%.2f "
                        "gapFrames=%llu modelVis=%d press=%d lostMid=%d hov=%s",
                        (unsigned long long)renderFrameCounter, (long long)(frameStartNs / 1000000LL), h,
                        prevHandLiveDiag[h] ? 1 : 0, ext.handLive[h] ? 1 : 0,
                        prevHandStateDiag[h], ext.handState[h],
                        dPosMm, dAngDeg,
                        (unsigned long long)(hasLastValidHand[h] ? (renderFrameCounter - lastValidHandFrame[h]) : 0),
                        modelVis ? 1 : 0,
                        pressState[h].active ? 1 : 0,
                        pressState[h].lostDuringPress ? 1 : 0,
                        slotTag(handLiveHit[h].slot));
                }
                prevHandLiveDiag[h] = ext.handLive[h];
                prevHandStateDiag[h] = ext.handState[h];
                if (ext.handLive[h]) {
                    hasLastValidHand[h] = true;
                    lastValidHandQ[h] = ext.handQ[h];
                    lastValidHandP[h] = ext.handP[h];
                    lastValidHandFrame[h] = renderFrameCounter;
                }
            }
            for (int i = 0; i < kMaxWindows; ++i) {
                lastCommitted.winHovered[i] = windows[i].hovered;
                lastCommitted.winCursorOwner[i] = winCursorOwner[i];
                lastCommitted.winHitU[i] = windows[i].hitU;
                lastCommitted.winHitV[i] = windows[i].hitV;
                lastCommitted.winYaw[i] = windows[i].yawDeg;
                lastCommitted.winPitch[i] = windows[i].pitchDeg;
                lastCommitted.winDragYaw[i] = windows[i].dragYawDeg;
                lastCommitted.winDragPitch[i] = windows[i].dragPitchDeg;
                lastCommitted.winDist[i] = windows[i].effectiveDistance();
                lastCommitted.winGrabbed[i] = windows[i].grabbed;
            }
            for (int h = 0; h < 2; ++h) {
                snapHandLive[h] = (controlMode == CTRL_6DOF_DUAL) && ext.handLive[h];
                snapHandQ[h] = ext.handQ[h];
                snapHandP[h] = ext.handP[h];
                if (controlMode == CTRL_GESTURE) {
                    snapGestAlpha[h] = bareHands.display[h].draw(
                        frameStartNs, extPose.recenterSeq, gest, h, snapGestJoints[h]);
                    // Join the visible beam to the rendered fingertip. The
                    // target and interaction hit were computed from live joints.
                    if (gest.jointsValid[h] && !bareHands.hands[h].aimValid && gest.handLive[h]) {
                        if (h == primaryHandIdx) beamOrig = snapGestJoints[h][8];
                        if (h == secHandIdx) secRayOrig = snapGestJoints[h][8];
                    }
                    // Live interaction indicators must never survive a lost observation.
                    snapGestPinchActive[h] = gest.jointsValid[h] && gest.pinchActive[h];
                    snapGestPinchStrength[h] = gest.jointsValid[h] ? gest.pinchStrength[h] : 0.0f;
                }
                snapCtrlBinding[h] = ctrlBinding[h];
                for (int k = 0; k < 2; ++k) {
                    if (ctrlMeshCpu[h][k].valid) {
                        snapMeshCenter[h][k] = ctrlMeshCpu[h][k].bboxCenter();
                        snapMeshExtent[h][k] = ctrlMeshCpu[h][k].maxExtent();
                        snapMeshParts[h][k] = ctrlMeshCpu[h][k].parts;
                    }
                }
            }
            snapCtrlPreviewEnabled = ctrlPreviewEnabled;
            snapEnvPanoEnabled = envPanoEnabled;
            snapEnvPanoYaw = envPanoYaw;
            snapEnvMeshEnabled = envMeshEnabled;
            snapEnvMeshYOffset = envMeshYOffset;
            snapEnvVersion = envVersion;
        } // stateMu unlocked!

        depth.update(snapDepthCfg, directSlot, directWin, directTexMat, directFrame, vaoEmpty);

        const bool directIsSphere = (directSlot >= 0) && isSphereStereoMode(directWin.stereoMode);

        int direct2dMode = 0; // 0=raw OES (or single-pass spherical/SGSR), 1=FSR EASU upscale, 2=Hardware Mipmap+AF, 3=single-level video
        // Never route Spherical Direct Layer through 4096-capped prepareDirect2D (preserves native 8K VR180 OES!).
        const bool videoSource = (directSlot == 0 || directSlot == 1) && !directIsSphere;
        const VideoStatus requested = VideoEffects::check(directSlot,directWin,depthMode,videoFi,cinemaFps);
        const bool videoOwned = videoSource && (depth.status > 0 || requested == VIDEO_BUFFERING);
        bool cinemaSrActive = false;
        GLuint videoColor = easu.texture;
        EasuSize directOutSize = easu.output;
        if (snapOptics.upscaleMode != UPSCALE_AI_SR) {
            cinemaSr.clear();
        } else if (directSlot == 1 && !directIsSphere) {
            const bool wantSrMip = snapOptics.hardwareMipmap && !(videoOwned && directWin.stereoMode == STEREO_2D);
            cinemaSrActive = cinemaSr.run(directSlot, directWin, directTexMat, directFrame, vaoEmpty,
                                          wantSrMip, easu.maxAniso, cinemaFps,
                                          direct2dMode, videoColor, directOutSize);
        }
        if (!cinemaSrActive && directSlot >= 0 && !directIsSphere) {
            const EasuSize easuOut = directEasuSize(directWin, std::min(surfaceW / 2, surfaceH), snapOptics.distortionEnabled);
            const bool wantPlanarEasu = (snapOptics.upscaleMode == UPSCALE_FSR1 ||
                                         snapOptics.upscaleMode == UPSCALE_LOCAL_SR ||
                                         snapOptics.upscaleMode == UPSCALE_AI_SR)
                                     && (snapOptics.sharpness > 0.f);
            if (easuOut.w > 0) {
                if (wantPlanarEasu && prepareDirect2D(directSlot, directWin, directTexMat, directFrame, easuOut, 1)) {
                    direct2dMode = 1;
                }
            } else if (snapOptics.hardwareMipmap) {
                // Cap 2D phone cast mipmap buffer at 2560px (still >100% CV10 1600px native panel density,
                // cutting 1904x3040 MediaProjection blit + mipmap memory bandwidth by ~30% at 60Hz!)
                int mipCap = (directSlot == 0 && directWin.stereoMode == STEREO_2D) ? 2560 : 4096;
                EasuSize mipOut = directMipSize(directWin, mipCap);
                // When VideoEffects owns 2D pairing/FI, skip building a throwaway mip chain here;
                // VideoEffects generates mipmaps lazily once on the exact presented texture.
                const bool skipMip = videoOwned && directWin.stereoMode == STEREO_2D;
                if (mipOut.w > 0 && prepareDirect2D(directSlot, directWin, directTexMat, directFrame, mipOut, 2, skipMip)) {
                    direct2dMode = 2;
                }
            }
            videoColor = easu.texture;
            directOutSize = easu.output;
        }

        if (videoOwned && !direct2dMode) {
            EasuSize raw = directMipSize(directWin);
            if (raw.w && prepareDirect2D(directSlot,directWin,directTexMat,directFrame,raw,3)) {
                direct2dMode = 3;
                videoColor = easu.texture;
                directOutSize = easu.output;
            }
        }
        GLuint videoNear = depth.status == 2 ? depth.texture : 0;
        video.update(directSlot,directWin,directFrame,depth,depthMode,videoFi,
                     requested,vaoEmpty,directOutSize,direct2dMode,videoColor,videoNear);
        // Upload any newly loaded FBX controller meshes / textures & Home environments on GL thread
        uploadPendingControllerAssets();
        uploadPendingEnvAssets();

        const bool drawEnvPano = snapEnvPanoEnabled && envPanoUploaded && (envPanoGlTex != 0) && (progEnvPano != 0);
        const bool drawEnvMesh = snapEnvMeshEnabled && envMeshUploaded && !envMeshPartsGl.empty() && (progEnvMesh != 0);

        // 3. Render Left (0) & Right (1) eye FBOs (100% lock-free)
        const bool hudDirectActive = snapWindows[kSlotHud].visible && snapWindows[kSlotHud].hasFrame;
        const bool subDirectActive = (directSlot == 1)
            && snapWindows[kSlotSubtitle].visible && snapWindows[kSlotSubtitle].hasFrame;
        const bool perfWinActive = snapWindows[kSlotPerf].visible && snapWindows[kSlotPerf].hasFrame;
        bool hasOtherSecondaryWin = false;
        for (int i = 0; i < kSlotHud; ++i) {
            if (i == kSlotSubtitle) continue;
            if (i != directSlot && snapWindows[i].visible) {
                hasOtherSecondaryWin = true;
                break;
            }
        }
        const bool hasSecondaryWin = perfWinActive || hasOtherSecondaryWin;
        bool drawAnyModel = snapCtrlPreviewEnabled;
        if (!drawAnyModel) {
            for (int h = 0; h < 2; ++h) {
                if (snapHandLive[h] && snapCtrlBinding[h].calibrated && snapCtrlBinding[h].unitToMeters > 0.0f
                    && ctrlGlMesh[h][MESH_KIND_CONTROLLER].uploaded) {
                    drawAnyModel = true;
                    break;
                }
            }
        }
        const bool drawAnyGestureSkeleton = snapGestAlpha[0] > 0 || snapGestAlpha[1] > 0;
        const bool hasEyeFg = hasSecondaryWin || drawAnyModel || drawAnyGestureSkeleton || snapDrawPrimaryBeam;
        // The monitor only needs alpha blending on the lightweight eye buffer.
        const bool useLightEye = !drawEnvMesh
                            && ((perfWinActive && directSlot >= 0)
                                || (snapDrawPrimaryBeam && (directSlot == 0 || directSlot == 1)))
                            && !hasOtherSecondaryWin && !drawAnyModel && !drawAnyGestureSkeleton
                            && bgEyeFbo[0] != 0 && bgEyeFbo[1] != 0;
        const bool useFastBg = !drawEnvMesh
                            && shouldUseFastBgEyePass(directSlot >= 0, hasSecondaryWin,
                                                      drawAnyModel || drawAnyGestureSkeleton, snapDrawPrimaryBeam)
                            && (bgEyeFbo[0] != 0 && bgEyeFbo[1] != 0);
        Mat4 proj = Mat4::perspective(snapOptics.fovYDeg * DEG2RAD, 1.0f, 0.05f, 400.0f);
        const GLuint activeSkyTex = drawEnvPano ? envPanoGlTex : bakedSkyTex;
        const float activeSkyYaw = drawEnvPano ? snapEnvPanoYaw : 0.0f;
        const bool useTexSky = (activeSkyTex != 0) && (progEnvPano != 0);

        if (useFastBg) {
            float qDot = std::fabs(bgCacheHeadQ.x * headQ.x + bgCacheHeadQ.y * headQ.y
                                 + bgCacheHeadQ.z * headQ.z + bgCacheHeadQ.w * headQ.w);
            const bool directOpaque360 = directIsSphere && isFull360StereoMode(directWin.stereoMode);
            bool cacheHit = !directOpaque360
                && (snapCinemaLockMode == kLockFixed0Dof)
                && bgCacheValid && (bgCacheFramesAgo < 6)
                && (bgCacheEnvVersion == snapEnvVersion)
                && std::fabs(bgCacheDim - snapCinemaDim) < 1e-4f
                && std::fabs(bgCacheFovY - snapOptics.fovYDeg) < 1e-4f
                && std::fabs(bgCacheIpd - snapOptics.ipdMeters) < 1e-5f
                && (qDot > 0.99999f);
            if (cacheHit) {
                bgCacheFramesAgo++;
            } else {
                const bool pureDark = isPureDarkBackdrop(snapCinemaDim) || directOpaque360;
                glDisable(GL_DEPTH_TEST);
                glDepthMask(GL_FALSE);
                for (int eye = 0; eye < 2; ++eye) {
                    glBindFramebuffer(GL_FRAMEBUFFER, bgEyeFbo[eye]);
                    glViewport(0, 0, bgEyeW, bgEyeH);
                    if (pureDark) {
                        glClearColor(0.0f, 0.0f, 0.0f, 0.0f);
                        glClear(GL_COLOR_BUFFER_BIT);
                        continue;
                    }
                    glClearColor(0.005f, 0.008f, 0.018f, 0.0f);
                    glClear(GL_COLOR_BUFFER_BIT);

                    // Single-lookup pre-baked static starfield (or custom 360 panorama); zero floor overdraw
                    Mat4 vpSky = proj * Mat4::viewFromPose(headQ, {0, 0, 0});
                    glDisable(GL_BLEND);
                    if (useTexSky) {
                        glUseProgram(progEnvPano);
                        glUniformMatrix4fv(locEnvPano.uVP, 1, GL_FALSE, vpSky.m);
                        glUniform1f(locEnvPano.uDim, snapCinemaDim);
                        glUniform1f(locEnvPano.uYawOffset, activeSkyYaw);
                        glUniform1i(locEnvPano.uEnvTex, 0);
                        glActiveTexture(GL_TEXTURE0);
                        glBindTexture(GL_TEXTURE_2D, activeSkyTex);
                        glBindVertexArray(vaoDome);
                        glDrawElements(GL_TRIANGLES, domeIndexCount, GL_UNSIGNED_SHORT, nullptr);
                        glBindTexture(GL_TEXTURE_2D, 0);
                    } else {
                        glUseProgram(progDome);
                        glUniformMatrix4fv(locDome.uVP, 1, GL_FALSE, vpSky.m);
                        glUniform1f(locDome.uTime, snapTimeSec);
                        glUniform1f(locDome.uDim, snapCinemaDim);
                        glBindVertexArray(vaoDome);
                        glDrawElements(GL_TRIANGLES, domeIndexCount, GL_UNSIGNED_SHORT, nullptr);
                    }
                }
                glDepthMask(GL_TRUE);
                if (snapCinemaLockMode == kLockFixed0Dof && !directOpaque360) {
                    bgCacheValid = true;
                    bgCacheFramesAgo = 0;
                    bgCacheDim = snapCinemaDim;
                    bgCacheHeadQ = headQ;
                    bgCacheFovY = snapOptics.fovYDeg;
                    bgCacheIpd = snapOptics.ipdMeters;
                    bgCacheEnvVersion = snapEnvVersion;
                } else {
                    bgCacheValid = false;
                }
            }
        } else {
            bgCacheValid = false;
            bool hasOpaqueFull360 = false;
            for (int i = 0; i < kSlotHud; ++i) {
                if (i == kSlotSubtitle) continue;
                if (i != directSlot && snapWindows[i].visible && snapWindows[i].hasFrame
                    && isFull360StereoMode(snapWindows[i].stereoMode)) {
                    hasOpaqueFull360 = true;
                    break;
                }
            }
            const bool pureDark = isPureDarkBackdrop(snapCinemaDim)
                || (directIsSphere && isFull360StereoMode(directWin.stereoMode));
            const bool skipBackdrop = shouldSkipHomeBackdrop(hasOpaqueFull360) || pureDark;
            if (useLightEye) glDisable(GL_DEPTH_TEST);
            else glEnable(GL_DEPTH_TEST);
            for (int eye = 0; eye < 2; ++eye) {
            glBindFramebuffer(GL_FRAMEBUFFER, useLightEye ? bgEyeFbo[eye] :
                              (eyeMsaaSamples > 0 ? eyeMsaaFbo[eye] : eyeFbo[eye]));
            glViewport(0, 0, useLightEye ? bgEyeW : eyeW, useLightEye ? bgEyeH : eyeH);
            glClearColor(pureDark ? 0.0f : 0.005f, pureDark ? 0.0f : 0.008f, pureDark ? 0.0f : 0.018f, 0.0f);
            glClear(useLightEye ? GL_COLOR_BUFFER_BIT : (GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT));

            float eyeSign = (eye == 0) ? -0.5f : 0.5f;
            Vec3 eyePos = headP + headQ.rotate({eyeSign * snapOptics.ipdMeters, 0.0f, 0.0f});
            Mat4 view = Mat4::viewFromPose(headQ, eyePos);
            Mat4 vp = proj * view;

            if (!skipBackdrop) {
                // 3a. Single-lookup pre-baked starfield sky (or custom 360 panorama); zero floor overdraw
                Mat4 vpSky = proj * Mat4::viewFromPose(headQ, {0, 0, 0});
                glDisable(GL_BLEND);
                glDepthMask(GL_FALSE);
                glDepthFunc(GL_LEQUAL);
                if (useTexSky) {
                    glUseProgram(progEnvPano);
                    glUniformMatrix4fv(locEnvPano.uVP, 1, GL_FALSE, vpSky.m);
                    glUniform1f(locEnvPano.uDim, snapCinemaDim);
                    glUniform1f(locEnvPano.uYawOffset, activeSkyYaw);
                    glUniform1i(locEnvPano.uEnvTex, 0);
                    glActiveTexture(GL_TEXTURE0);
                    glBindTexture(GL_TEXTURE_2D, activeSkyTex);
                    glBindVertexArray(vaoDome);
                    glDrawElements(GL_TRIANGLES, domeIndexCount, GL_UNSIGNED_SHORT, nullptr);
                    glBindTexture(GL_TEXTURE_2D, 0);
                } else {
                    glUseProgram(progDome);
                    glUniformMatrix4fv(locDome.uVP, 1, GL_FALSE, vpSky.m);
                    glUniform1f(locDome.uTime, snapTimeSec);
                    glUniform1f(locDome.uDim, snapCinemaDim);
                    glBindVertexArray(vaoDome);
                    glDrawElements(GL_TRIANGLES, domeIndexCount, GL_UNSIGNED_SHORT, nullptr);
                }

                // 3b. Optional custom 3D glTF (.glb) environment (only when user imported one)
                if (drawEnvMesh) {
                    glEnable(GL_DEPTH_TEST);
                    glDepthMask(GL_TRUE);
                    glDepthFunc(GL_LESS);
                    glDisable(GL_BLEND);
                    drawEnvMeshParts(vp, snapEnvMeshYOffset, snapCinemaDim);
                    glClear(GL_DEPTH_BUFFER_BIT);
                }
                glDepthMask(GL_TRUE);
                glDepthFunc(GL_LESS);
            }

            // 3c. Non-direct secondary Content SpatialWindows (slots 0..3; skip directSlot sampled in Pass 4!)
            // Draw sphere windows (VR180/VR360) before flat/curved secondary windows so closer windows always win.
            // Tag secondary window alpha into (0..0.50] so Pass 4 keeps it behind Direct HUD while laser ray stays on top
            if (hasSecondaryWin) {
                glEnable(GL_BLEND);
                glBlendColor(0.0f, 0.0f, 0.0f, 0.50f);
                glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_CONSTANT_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                for (int pass = 0; pass < 2; ++pass) {
                    const bool drawSpheres = (pass == 0);
                    for (int i = 0; i < kSlotHud; ++i) {
                        if (i == directSlot || i == kSlotSubtitle) continue;
                        if (isSphereStereoMode(snapWindows[i].stereoMode) != drawSpheres) continue;
                        drawWindowMesh(i, snapWindows[i], snapTexMats[i], vp, drawSpheres ? eyePos : headP, eye,
                                       snapHudReticleAlpha, snapContentReticleAlpha, snapTimeSec, snapCinemaDim, snapOptics,
                                       snapCinemaOverlayState);
                    }
                    if (!drawSpheres && perfWinActive) {
                        // The right-hand dock requires a head turn. In locked/follow view
                        // keep the whole panel inside the lens instead.
                        SpatialWindow perfDock = snapWindows[kSlotPerf];
                        perfDock.isHud = true;
                        perfDock.resetDrag();
                        perfDock.followHead = false;
                        Mat4 anchor;
                        if (snapCinemaLockMode == kLockSpace) {
                            const auto& hud = snapWindows[kSlotHud];
                            anchor = Mat4::fromQuatTrans(hud.orientation(), hud.worldOffset);
                            perfDock.distance = hud.effectiveDistance();
                            perfDock.yawDeg = -44.0f;
                            perfDock.pitchDeg = 0.0f;
                        } else {
                            anchor = Mat4::fromQuatTrans(headQ, headP);
                        }
                        drawWindowMesh(kSlotPerf, perfDock, snapTexMats[kSlotPerf], vp * anchor, headP, eye,
                                       0.0f, 0.0f, snapTimeSec, snapCinemaDim, snapOptics, 0);
                    }
                }
            }

            // 3d. Native Floating VR HUD is now composited directly in Pass 4 (zero FBO double-resampling!)
            // Fallback to Eye FBO only if somehow hudDirectActive is false (never happens when visible+hasFrame).

            // 3e. Original 6DoF FBX Controller Models (Stage 1: controller handle ONLY, no virtual hand OOB_Hand,
            //     and NO simplified wand line fallback!). Rendered opaque first so laser beams depth-test cleanly.
            if (drawAnyModel) {
                glDisable(GL_BLEND);
                glEnable(GL_DEPTH_TEST);
                glDepthMask(GL_TRUE);

                // Live calibrated 6DoF controller handles (qModel = qAim * inverse(qCal), d = R * v_fbx * 0.001)
                for (int h = 0; h < 2; ++h) {
                    if (snapHandLive[h] && snapCtrlBinding[h].calibrated && snapCtrlBinding[h].unitToMeters > 0.0f
                        && ctrlGlMesh[h][MESH_KIND_CONTROLLER].uploaded) {
                        Mat4 m = snapCtrlBinding[h].buildWorldMatrix(snapHandQ[h], snapHandP[h]);
                        drawControllerMesh(h, MESH_KIND_CONTROLLER, vp, m,
                                           snapMeshParts[h][MESH_KIND_CONTROLLER], true, false, 1.0f);
                    }
                }

                // Stationary Render-Verification Preview Stand (opt-in from Debug tab; handle only in Stage 1)
                if (snapCtrlPreviewEnabled) {
                    float spinRad = snapTimeSec * 0.55f;
                    Quat spinQ = Quat::fromEulerYXZ(spinRad, -0.18f, 0.0f);
                    for (int h = 0; h < 2; ++h) {
                        if (!ctrlGlMesh[h][MESH_KIND_CONTROLLER].uploaded) continue;
                        float sideX = (h == 0) ? -0.20f : 0.20f;
                        Vec3 pos = headP + Vec3{sideX, -0.06f, -0.64f};
                        float s = 0.16f / std::max(1e-4f, snapMeshExtent[h][MESH_KIND_CONTROLLER]);
                        Vec3 ctr = snapMeshCenter[h][MESH_KIND_CONTROLLER];
                        Vec3 t = pos - spinQ.rotate(ctr * s);
                        Mat4 m = Mat4::fromQuatTrans(spinQ, t);
                        for (int c = 0; c < 3; ++c) {
                            for (int r = 0; r < 3; ++r) {
                                m.m[c * 4 + r] *= s;
                            }
                        }
                        drawControllerMesh(h, MESH_KIND_CONTROLLER, vp, m,
                                           snapMeshParts[h][MESH_KIND_CONTROLLER], true, true, 1.0f);
                    }
                }
            }

            // 3f. 3D Bare-Hand Skeleton (CTRL_GESTURE) & Laser ray beam(s)
            if (snapDrawPrimaryBeam || drawAnyGestureSkeleton) {
                glEnable(GL_BLEND);
                glDepthMask(GL_FALSE);
                if (hasSecondaryWin) {
                    // Tag ray/skeleton alpha = 1.0 (> 0.62) so Pass 4 composites ON TOP of both Main Screen & Direct HUD
                    glBlendColor(0.0f, 0.0f, 0.0f, 1.0f);
                    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_CONSTANT_ALPHA, GL_ZERO);
                } else {
                    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                }
                glUseProgram(progRay);
                glUniformMatrix4fv(locRay.uVP, 1, GL_FALSE, vp.m);
                glBindVertexArray(vaoRay);
                glBindBuffer(GL_ARRAY_BUFFER, vboRay);

                if (drawAnyGestureSkeleton) {
                    Vec3 camUp = headQ.rotate({0.0f, 1.0f, 0.0f}).normalized();
                    float batchVerts[30 * 64];
                    for (int h = 0; h < 2; ++h) {
                        float alpha = snapGestAlpha[h];
                        if (alpha <= 0) continue;
                        // 1) Batched 23 bone segments per hand
                        int boneQuads = 0;
                        for (int e = 0; e < kBareHandBoneCount; ++e) {
                            Vec3 pA = snapGestJoints[h][kBareHandBoneEdges[e][0]];
                            Vec3 pB = snapGestJoints[h][kBareHandBoneEdges[e][1]];
                            Vec3 cp0{}, cp1{};
                            bool clipped = false;
                            if (clipRaySegmentToEyeNearPlane(eyePos, headQ, pA, pB, 0.08f, cp0, cp1, clipped)) {
                                float wBone = (e >= 20) ? 0.0026f : 0.0034f;
                                if (buildLaserBeamRibbonQuad(eyePos, cp0, cp1, wBone, wBone, batchVerts + boneQuads * 30)) {
                                    boneQuads++;
                                }
                            }
                        }
                        if (boneQuads > 0) {
                            // Left hand cyan-mint, Right hand warm-azure; brighten toward emerald when pinching
                            float ps = snapGestPinchStrength[h];
                            float rCol = (h == 0) ? (0.30f + 0.12f * ps) : (0.98f - 0.56f * ps);
                            float gCol = (h == 0) ? (0.92f + 0.08f * ps) : (0.72f + 0.28f * ps);
                            float bCol = (h == 0) ? (0.84f + 0.08f * ps) : (0.44f + 0.46f * ps);
                            glUniform4f(locRay.uColor, rCol, gCol, bCol, 0.90f * alpha);
                            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(float) * 30 * boneQuads, batchVerts);
                            glDrawArrays(GL_TRIANGLES, 0, 6 * boneQuads);
                        }

                        // 2) Batched 21 joint nodes (non-pinch tips vs highlighted thumb/index tips)
                        int nodeQuads = 0;
                        for (int j = 0; j < kBareHandJointCount; ++j) {
                            if (j == 4 || j == 8) continue;
                            Vec3 p = snapGestJoints[h][j];
                            float rad = (j == 0) ? 0.0085f : 0.0055f;
                            Vec3 cp0{}, cp1{};
                            bool clipped = false;
                            if (clipRaySegmentToEyeNearPlane(eyePos, headQ, p - camUp * rad, p + camUp * rad, 0.08f, cp0, cp1, clipped)) {
                                if (buildLaserBeamRibbonQuad(eyePos, cp0, cp1, rad, rad, batchVerts + nodeQuads * 30)) {
                                    nodeQuads++;
                                }
                            }
                        }
                        if (nodeQuads > 0) {
                            glUniform4f(locRay.uColor, 0.85f, 0.96f, 1.00f, 0.94f * alpha);
                            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(float) * 30 * nodeQuads, batchVerts);
                            glDrawArrays(GL_TRIANGLES, 0, 6 * nodeQuads);
                        }

                        // 3) Thumb tip (4) & Index tip (8) pinch highlight orbs + live pinch bridge line
                        int tipQuads = 0;
                        float ps = snapGestPinchStrength[h];
                        bool pa = snapGestPinchActive[h];
                        float tipRad = pa ? 0.0095f : (0.0065f + 0.0025f * ps);
                        for (int j : {4, 8}) {
                            Vec3 p = snapGestJoints[h][j];
                            Vec3 cp0{}, cp1{};
                            bool clipped = false;
                            if (clipRaySegmentToEyeNearPlane(eyePos, headQ, p - camUp * tipRad, p + camUp * tipRad, 0.08f, cp0, cp1, clipped)) {
                                if (buildLaserBeamRibbonQuad(eyePos, cp0, cp1, tipRad, tipRad, batchVerts + tipQuads * 30)) {
                                    tipQuads++;
                                }
                            }
                        }
                        if (ps > 0.35f) {
                            Vec3 cp0{}, cp1{};
                            bool clipped = false;
                            if (clipRaySegmentToEyeNearPlane(eyePos, headQ, snapGestJoints[h][4], snapGestJoints[h][8], 0.08f, cp0, cp1, clipped)) {
                                if (buildLaserBeamRibbonQuad(eyePos, cp0, cp1, 0.0032f, 0.0032f, batchVerts + tipQuads * 30)) {
                                    tipQuads++;
                                }
                            }
                        }
                        if (tipQuads > 0) {
                            glUniform4f(locRay.uColor,
                                        pa ? 0.32f : 1.00f,
                                        pa ? 1.00f : (0.86f + 0.14f * ps),
                                        pa ? 0.78f : (0.35f + 0.45f * ps),
                                        0.98f * alpha);
                            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(float) * 30 * tipQuads, batchVerts);
                            glDrawArrays(GL_TRIANGLES, 0, 6 * tipQuads);
                        }
                    }
                }

                if (snapDrawPrimaryBeam) {
                Vec3 cp0{}, cp1{};
                bool clipped = false;
                if (clipRaySegmentToEyeNearPlane(eyePos, headQ, beamOrig, snapRayEnd, 0.08f, cp0, cp1, clipped)) {
                    float rayVerts[30];
                    if (buildLaserBeamRibbonQuad(eyePos, cp0, cp1,
                                                 snapPriGrabbing ? 0.0055f : 0.0042f,
                                                 snapPriGrabbing ? 0.0042f : 0.0030f,
                                                 rayVerts)) {
                        glUniform4f(locRay.uColor,
                                    snapPriGrabbing ? 0.42f : (snapPriHitSlot == kSlotHud ? 0.42f : (snapPriHitSlot >= 0 ? 0.35f : 0.45f)),
                                    snapPriGrabbing ? 1.00f : (snapPriHitSlot == kSlotHud ? 1.00f : (snapPriHitSlot >= 0 ? 0.98f : 0.65f)),
                                    snapPriGrabbing ? 0.90f : (snapPriHitSlot == kSlotHud ? 0.90f : (snapPriHitSlot >= 0 ? 0.88f : 0.95f)),
                                    snapPriGrabbing ? 0.98f : snapRayBeamAlpha);
                        glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(rayVerts), rayVerts);
                        glDrawArrays(GL_TRIANGLES, 0, 6);
                    }
                }

                if (hasSecondaryRay) {
                    Vec3 scp0{}, scp1{};
                    bool sClipped = false;
                    if (clipRaySegmentToEyeNearPlane(eyePos, headQ, secRayOrig, snapSecRayEnd, 0.08f, scp0, scp1, sClipped)) {
                        float sVerts[30];
                        if (buildLaserBeamRibbonQuad(eyePos, scp0, scp1,
                                                     snapSecGrabbing ? 0.0055f : 0.0042f,
                                                     snapSecGrabbing ? 0.0042f : 0.0030f,
                                                     sVerts)) {
                            glUniform4f(locRay.uColor,
                                        snapSecGrabbing ? 0.42f : 0.42f, snapSecGrabbing ? 1.00f : 0.78f,
                                        snapSecGrabbing ? 0.90f : 1.00f, snapSecGrabbing ? 0.98f : snapRayBeamAlpha * 0.95f);
                            glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(sVerts), sVerts);
                            glDrawArrays(GL_TRIANGLES, 0, 6);
                        }
                    }
                }
                }
                glDepthMask(GL_TRUE);
            }

            // Resolve 4x MSAA on-chip into eyeFbo[eye] and discard MSAA tiles (zero DRAM writeback!)
            if (!useLightEye && eyeMsaaSamples > 0) {
                glBindFramebuffer(GL_READ_FRAMEBUFFER, eyeMsaaFbo[eye]);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, eyeFbo[eye]);
                glBlitFramebuffer(0, 0, eyeW, eyeH, 0, 0, eyeW, eyeH, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                const GLenum discards[2] = {GL_COLOR_ATTACHMENT0, GL_DEPTH_ATTACHMENT};
                glInvalidateFramebuffer(GL_READ_FRAMEBUFFER, 2, discards);
            }
          }
        } // end if (useFastBg) ... else ...

        // Kick off eye FBO GPU work immediately, then late-sample freshest pose for Orientation Timewarp (ATW):
        // - 3DoF mode: re-sample 900Hz CV10 gyro
        // - PULSAR 6DoF mode: re-sample latest same-source 135-140Hz extPose arrived during lock-free eye rendering
        glFlush();
        Quat headQ_warp = headQ;
        Vec3 headP_warp = headP;
        Quat twDelta = Quat::identity();
        ExternalPoseState::AtwResult atwRes{};
        uint32_t warpHeadSeq = usedExtHeadSeq;
        int64_t warpHeadDevNs = usedExtHeadDevNs;
        cinemaTiming = cinemaTiming && directSlot == 1 && snapTargetPeriodUs == 11111;
        if (snapCinemaLockMode == kLockFixed0Dof) {
            atwRes.status = ExternalPoseState::ATW_FIXED_0DOF;
        } else if (snapTrackingState == 0) {
            // Keep one display period in reserve against reversals. The direct layer uses this late pose.
            const float target = cinemaTiming ? cinemaLatencySec - snapTargetPeriodUs * 1e-6f : 0.f;
            headQ_warp = imu3dof.sampleForRender(dtSec, (traceTiming || cinemaTiming) ? &late : nullptr, target);
            cinemaTiming = cinemaTiming && late.sequence != 0;
            traceTiming = traceTiming && late.sequence != 0;
            twDelta = (headQ.conj() * headQ_warp).normalized();
            if (twDelta.w < 0.0f) twDelta = {-twDelta.x, -twDelta.y, -twDelta.z, -twDelta.w};
            float cw = std::max(-1.0f, std::min(1.0f, twDelta.w));
            atwRes.angleDeg = (2.0f * std::acos(cw)) / DEG2RAD;
            atwRes.status = ExternalPoseState::ATW_APPLIED;
        } else if (usedExtHeadThisFrame) {
            ExternalPoseState::Sampled extLate{};
            {
                std::lock_guard<std::mutex> lk(stateMu);
                extLate = extPose.sample(ExternalPoseState::monotonicNowNs());
            }
            if (!extLate.headLive) {
                atwRes.status = ExternalPoseState::ATW_NOT_LIVE;
            } else if (extLate.headPoseSeq == usedExtHeadSeq) {
                atwRes.status = ExternalPoseState::ATW_SAME_SEQ;
            } else {
                atwRes = ExternalPoseState::computeSafeAtwDeltaDetailed(
                    headQ, extLate.headQ, usedRecenterSeq, extLate.recenterSeq);
                twDelta = atwRes.delta;
                headQ_warp = (headQ * twDelta).normalized();
                if (atwRes.status == ExternalPoseState::ATW_APPLIED) {
                    warpHeadSeq = extLate.headPoseSeq;
                    warpHeadDevNs = extLate.headDeviceNs;
                }
            }
        }
        const bool trackContinuous = hasPrevRenderedHeadQ && prevRenderedTrackState == snapTrackingState;
        float headStepDeg = 0.0f;
        if (trackContinuous) {
            Quat dq = (prevRenderedHeadQ.conj() * headQ_warp).normalized();
            if (dq.w < 0.0f) dq = {-dq.x, -dq.y, -dq.z, -dq.w};
            float cw = std::max(-1.0f, std::min(1.0f, dq.w));
            float ang = 2.0f * std::acos(cw);
            if (std::isfinite(ang)) headStepDeg = ang / DEG2RAD;
        }
        prevRenderedHeadQ = headQ_warp;
        prevRenderedTrackState = snapTrackingState;
        hasPrevRenderedHeadQ = true;
        if (usedExtHeadThisFrame && usedExtHeadSeq > 0) {
            if (usedExtHeadSeq == prevCadenceHeadSeq) consecutiveHeadReuse++;
            else { prevCadenceHeadSeq = usedExtHeadSeq; consecutiveHeadReuse = 1; }
        } else {
            prevCadenceHeadSeq = 0;
            consecutiveHeadReuse = 0;
        }
        Mat4 twMat4 = Mat4::fromQuatTrans(twDelta, {0, 0, 0});
        float twMat3[9] = {
            twMat4.m[0], twMat4.m[1], twMat4.m[2],
            twMat4.m[4], twMat4.m[5], twMat4.m[6],
            twMat4.m[8], twMat4.m[9], twMat4.m[10]
        };

        // 4. Final pass: CV10 optical lens distortion + RGB chromatic aberration + ATW + Direct Compositor Layer
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, surfaceW, surfaceH);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);

        const bool sampleBgEye = useFastBg || useLightEye;
        const int warpVar = (directIsSphere ? 3 : 0)
            + (snapOptics.upscaleMode == UPSCALE_SGSR1 ? 1
               : ((snapOptics.upscaleMode == UPSCALE_LOCAL_SR || snapOptics.localSr) ? 2 : 0));
        const auto& lw = locWarp[warpVar];
        glUseProgram(progWarp[warpVar]);
        glUniform1i(lw.uEyeTex, 0);
        glUniform4fv(lw.uDist, 1, snapOptics.dist);
        glUniform4fv(lw.uDisp, 1, snapOptics.disp);
        glUniform1f(lw.uCenterShift, snapOptics.totalCenterShift());
        glUniform1f(lw.uSharpness, snapOptics.sharpness);
        const float sharp = snapOptics.sharpness;
        const float rcasBase = videoSource && sharp > 0.f && sharp <= 1.f
            ? std::pow(sharp,1.f/2.4f) : sharp;
        const float rcasGain = cinemaSrActive ? (rcasBase * 0.85f) : rcasBase;
        glUniform1f(lw.uVideoSharpness, rcasGain);
        glUniform1i(lw.uUpscaleMode, snapOptics.upscaleMode);
        if (lw.uLocalSr >= 0) {
            glUniform1i(lw.uLocalSr, (snapOptics.upscaleMode == UPSCALE_LOCAL_SR || snapOptics.localSr) && directSlot >= 0);
        }
        glUniform1f(lw.uDim, snapCinemaDim);
        glUniform1i(lw.uEnableDistort, snapOptics.distortionEnabled ? 1 : 0);
        glUniform1i(lw.uCv10Rotate, snapOptics.cv10PanelRotate ? 1 : 0);
        const bool subpixelTarget = snapOptics.cv10PanelRotate && videoSource;
        const int direction = subpixelTarget ? snapOptics.subpixelDirection : 0;
        const float shift = direction < 0 ? -1.f / 3.f : 1.f / 3.f;
        glUniform2f(lw.uSubpixelShift, std::abs(direction) == 1 ? shift : 0.f,
                    std::abs(direction) == 2 ? shift : 0.f);
        glUniform1i(lw.uHasSecondaryWin, hasSecondaryWin ? 1 : 0);
        glUniform1i(lw.uHasEyeFg, hasEyeFg ? 1 : 0);
        glUniformMatrix3fv(lw.uTimewarpMat, 1, GL_FALSE, twMat3);

        // ALWAYS assign uDirectTex -> Unit 2 and uHudTex -> Unit 3 (GL ES 3.0 forbids sampler2D/OES sharing units!)
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,
                      directSlot >= 0 ? directWin.oesTexId : snapWindows[0].oesTexId);
        glUniform1i(lw.uDirectTex, 2);
        glActiveTexture(GL_TEXTURE5);
        glBindTexture(GL_TEXTURE_2D, videoColor);
        glUniform1i(lw.uEasuTex, 5);
        glUniform1i(lw.uEasuActive, direct2dMode);

        glActiveTexture(GL_TEXTURE3);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, snapWindows[kSlotHud].oesTexId);
        glUniform1i(lw.uHudTex, 3);

        glActiveTexture(GL_TEXTURE6);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, snapWindows[kSlotSubtitle].oesTexId);
        if (lw.uSubTex >= 0) glUniform1i(lw.uSubTex, 6);

        glActiveTexture(GL_TEXTURE4);
        glBindTexture(GL_TEXTURE_2D, videoNear);
        glUniform1i(lw.uScreenDepth, 4);
        DepthProjection projection(snapDepthCfg.strength, snapDepthCfg.position);
        const float inset = videoNear ? projection.inset(snapDepthCfg.flatEdges) : 0.f;
        glUniform1f(lw.uDepthInset, inset);
        if (lw.uDepthFillMode >= 0) glUniform1i(lw.uDepthFillMode, snapDepthCfg.fillMode);
        if (videoNear) {
            DepthRegion r(directWin.aspect, depthSize(snapDepthCfg.mode));
            glUniform4f(lw.uDepthParams, projection.shift, projection.convergence, r.scaleX(), r.scaleY());
        } else {
            glUniform4f(lw.uDepthParams, 0, 0, 0, 0);
        }

        // Upload Pass 4 color grading, denoise, stereo alignment, transform, screen style & HUD opacity
        float gradeGain[3], gradeParams[4];
        snapViewing.computeGradeUniforms(gradeGain, gradeParams);
        if (lw.uColorGradeEnabled >= 0) glUniform1i(lw.uColorGradeEnabled, snapViewing.isColorGraded() ? 1 : 0);
        if (lw.uColorGain >= 0) glUniform3fv(lw.uColorGain, 1, gradeGain);
        if (lw.uColorParams >= 0) glUniform4fv(lw.uColorParams, 1, gradeParams);
        if (lw.uStereoViewEye >= 0) glUniform1i(lw.uStereoViewEye, snapViewing.stereoViewEye);
        if (lw.uStereoAlign >= 0) glUniform2f(lw.uStereoAlign, snapViewing.stereoOffsetX, snapViewing.stereoOffsetY);
        if (lw.uVideoTransform >= 0) {
            glUniform4f(lw.uVideoTransform,
                        snapViewing.flipH ? 1.0f : 0.0f,
                        snapViewing.flipV ? 1.0f : 0.0f,
                        static_cast<float>(snapViewing.rotateQuarter & 3),
                        0.0f);
        }
        if (lw.uSphereZoom >= 0) glUniform1f(lw.uSphereZoom, snapViewing.sphereZoom);
        if (lw.uScreenStyle >= 0) {
            glUniform4f(lw.uScreenStyle, snapViewing.cornerRadius, 0.0f, 0.0f, 0.0f);
        }
        if (lw.uSubEyeMode >= 0) glUniform1i(lw.uSubEyeMode, snapViewing.subtitleEyeMode);
        if (lw.uHudOpacity >= 0) glUniform1f(lw.uHudOpacity, snapViewing.hudOpacity);

        Vec3 eyePosL = headP_warp + headQ_warp.rotate({-0.5f * snapOptics.ipdMeters, 0.0f, 0.0f});
        Vec3 eyePosR = headP_warp + headQ_warp.rotate({ 0.5f * snapOptics.ipdMeters, 0.0f, 0.0f});

        const bool temporalLayer = direct2dMode == 2 && snapOptics.cv10PanelRotate &&
            snapCinemaLockMode != kLockFixed0Dof && !videoNear &&
            !directWin.grabbed && !directWin.resizing;
        // Bind Direct Single-Pass Compositor Layer 1 (Primary Content Screen: Planar or Spherical Pro-HD)
        glUniform1i(lw.uDirectSlot, directSlot);
        if (lw.uCinemaOverlayState >= 0) {
            glUniform1i(lw.uCinemaOverlayState, (directSlot == 1) ? snapCinemaOverlayState : 0);
        }
        if (lw.uTime >= 0) {
            glUniform1f(lw.uTime, snapTimeSec);
        }
        if (directSlot >= 0) {
            Quat winQ = directIsSphere ? directWin.sphereOrientation() : directWin.orientation();
            Quat invWinQ = winQ.conj();
            Vec3 origL{0.0f, 0.0f, 0.0f};
            Vec3 origR{0.0f, 0.0f, 0.0f};
            if (!directIsSphere) {
                Vec3 winCtr = directWin.center(headP_warp);
                origL = invWinQ.rotate(eyePosL - winCtr);
                origR = invWinQ.rotate(eyePosR - winCtr);
            }

            Quat rayRotQ = (invWinQ * headQ_warp).normalized();
            Mat4 dm = Mat4::fromQuatTrans(rayRotQ, {0, 0, 0});
            float directRot3[9] = {
                dm.m[0], dm.m[1], dm.m[2],
                dm.m[4], dm.m[5], dm.m[6],
                dm.m[8], dm.m[9], dm.m[10]
            };

            glUniformMatrix4fv(lw.uDirectTexMat, 1, GL_FALSE, directTexMat);
            glUniform2f(lw.uDirectTexSize,
                        static_cast<float>(directWin.texW),
                        static_cast<float>(directWin.texH));
            glUniform3f(lw.uDirectEyeOrigL, origL.x, origL.y, origL.z);
            glUniform3f(lw.uDirectEyeOrigR, origR.x, origR.y, origR.z);
            glUniformMatrix3fv(lw.uDirectRayRot, 1, GL_FALSE, directRot3);
            const float origins[] = {origL.x, origL.y, origL.z, origR.x, origR.y, origR.z};
            const bool temporalAA = temporalLayer && trackContinuous && prevLayer.slot == directSlot &&
                prevLayer.stereoMode == directWin.stereoMode && prevLayer.recenter == usedRecenterSeq &&
                (std::memcmp(prevLayer.eye, origins, sizeof(origins)) != 0 ||
                 std::memcmp(prevLayer.rotation, directRot3, sizeof(directRot3)) != 0);
            glUniform1i(lw.uTemporalAA, temporalAA);
            if (temporalAA) {
                glUniformMatrix3fv(lw.uPrevRayRot, 1, GL_FALSE, prevLayer.rotation);
                glUniform3fv(lw.uPrevEyeOrig, 2, prevLayer.eye);
            }
            if (temporalLayer) {
                std::memcpy(prevLayer.eye, origins, sizeof(origins));
                std::memcpy(prevLayer.rotation, directRot3, sizeof(directRot3));
                prevLayer.stereoMode = directWin.stereoMode;
                prevLayer.recenter = usedRecenterSeq;
            }
            if (directIsSphere) {
                glUniform4f(lw.uDirectGeom, 0.0f, 0.0f, 0.0f, directWin.sphereVerticalFov());
                glUniform3f(lw.uDirectHover, 0.0f, 0.5f, 0.5f);
                glUniform1f(lw.uDirectGrabbed, 0.0f);
            } else {
                float R = directWin.effectiveRadius();
                glUniform4f(lw.uDirectGeom, directWin.effectiveWidth(), directWin.height(), directWin.curvature, R);
                float directHoverA = directWin.hovered ? snapContentReticleAlpha : 0.0f;
                glUniform3f(lw.uDirectHover, directHoverA, directWin.hitU, directWin.hitV);
                glUniform1f(lw.uDirectGrabbed, directWin.resizing ? (2.0f + static_cast<float>(std::max(0, directWin.resizeCorner))) : (directWin.grabbed ? 1.0f : 0.0f));
            }
            glUniform1i(lw.uDirectStereoMode, directWin.stereoMode);
            glUniform1i(lw.uDirectSwapEyes, directWin.swapEyes ? 1 : 0);
            glUniform2f(lw.uEyeGap, directWin.eyeGapX, directWin.eyeGapY);
            glUniform4f(lw.uDirectUvCrop,
                        directWin.cropOffX, directWin.cropOffY, directWin.cropScaleX, directWin.cropScaleY);
        }

        // Bind Direct Single-Pass Compositor Layer 1.5 (Independent Cinema-Following Subtitle Layer!)
        if (subDirectActive && lw.uSubActive >= 0) {
            const auto& subWin = snapWindows[kSlotSubtitle];
            float subW, subH, subCurv, subR;
            Quat sQ;
            Vec3 sCtr;
            if (!directIsSphere) {
                // Anchor directly below the Cinema big screen's bottom edge; follows move/resize/distance/gimbal/0DoF!
                subW = directWin.effectiveWidth() * 0.92f;
                float subAsp = (subWin.texW > 0 && subWin.texH > 0)
                    ? (static_cast<float>(subWin.texW) / static_cast<float>(subWin.texH))
                    : (1024.0f / 192.0f);
                subH = subW / std::max(1.0f, subAsp);
                subCurv = directWin.curvature;
                subR = directWin.effectiveRadius();
                sQ = directWin.orientation();
                float anchorY = -directWin.height() * 0.5f - subH * 0.42f + snapSubOffsetM;
                sCtr = directWin.center(headP_warp) + sQ.rotate({0.0f, anchorY, 0.04f});
                // 3D subtitle pop-out (0..60%): move subtitle smoothly toward eyes while scaling size
                // proportionally so apparent angular size stays identical and never clashes with 3D foreground!
                const bool is3dContent = videoNear || (directWin.stereoMode != STEREO_2D);
                if (is3dContent && snapViewing.subtitlePopOut > 0.5f) {
                    const float factor = 1.0f - std::clamp(snapViewing.subtitlePopOut, 0.0f, 60.0f) * 0.01f;
                    sCtr = headP_warp + (sCtr - headP_warp) * factor;
                    subW *= factor;
                    subH *= factor;
                    subR *= factor;
                }
            } else {
                // For VR180/360 spherical cinema, float cleanly below forward horizon
                subW = 1.65f;
                subH = subW / (1024.0f / 192.0f);
                subCurv = 0.14f;
                subR = std::max(subW / 2.5f, 1.90f / std::max(0.05f, subCurv));
                float pitchRad = (-16.0f + snapSubOffsetM * 18.0f) * (3.14159265f / 180.0f);
                sQ = Quat::fromAxisAngle({1, 0, 0}, pitchRad);
                sCtr = headP_warp + sQ.rotate({0.0f, 0.0f, -1.90f});
            }
            Quat invSQ = sQ.conj();
            Vec3 sOrigL = invSQ.rotate(eyePosL - sCtr);
            Vec3 sOrigR = invSQ.rotate(eyePosR - sCtr);
            Quat sRayRotQ = (invSQ * headQ_warp).normalized();
            Mat4 sm = Mat4::fromQuatTrans(sRayRotQ, {0, 0, 0});
            float subRot3[9] = {
                sm.m[0], sm.m[1], sm.m[2],
                sm.m[4], sm.m[5], sm.m[6],
                sm.m[8], sm.m[9], sm.m[10]
            };
            glUniform1i(lw.uSubActive, 1);
            glUniformMatrix4fv(lw.uSubTexMat, 1, GL_FALSE, snapTexMats[kSlotSubtitle]);
            glUniform2f(lw.uSubTexSize,
                        static_cast<float>(std::max(1024, subWin.texW)),
                        static_cast<float>(std::max(192, subWin.texH)));
            glUniform3f(lw.uSubEyeOrigL, sOrigL.x, sOrigL.y, sOrigL.z);
            glUniform3f(lw.uSubEyeOrigR, sOrigR.x, sOrigR.y, sOrigR.z);
            glUniformMatrix3fv(lw.uSubRayRot, 1, GL_FALSE, subRot3);
            glUniform4f(lw.uSubGeom, subW, subH, subCurv, subR);
        } else if (lw.uSubActive >= 0) {
            glUniform1i(lw.uSubActive, 0);
        }

        // Bind Direct Single-Pass Compositor Layer 2 (Native Floating VR HUD at 2x Retina 3200x1440 -> CV10 LCD!)
        if (hudDirectActive) {
            const auto& hudWin = snapWindows[kSlotHud];
            Quat hQ = hudWin.orientation();
            Quat invHQ = hQ.conj();
            Vec3 hCtr = hudWin.center(headP_warp);
            Vec3 hOrigL = invHQ.rotate(eyePosL - hCtr);
            Vec3 hOrigR = invHQ.rotate(eyePosR - hCtr);

            Quat hRayRotQ = (invHQ * headQ_warp).normalized();
            Mat4 hm = Mat4::fromQuatTrans(hRayRotQ, {0, 0, 0});
            float hudRot3[9] = {
                hm.m[0], hm.m[1], hm.m[2],
                hm.m[4], hm.m[5], hm.m[6],
                hm.m[8], hm.m[9], hm.m[10]
            };
            float hR = hudWin.effectiveRadius();

            glUniform1i(lw.uHudActive, 1);
            glUniformMatrix4fv(lw.uHudTexMat, 1, GL_FALSE, snapTexMats[kSlotHud]);
            glUniform2f(lw.uHudTexSize,
                        static_cast<float>(std::max(1600, hudWin.texW)),
                        static_cast<float>(std::max(720, hudWin.texH)));
            glUniform3f(lw.uHudEyeOrigL, hOrigL.x, hOrigL.y, hOrigL.z);
            glUniform3f(lw.uHudEyeOrigR, hOrigR.x, hOrigR.y, hOrigR.z);
            glUniformMatrix3fv(lw.uHudRayRot, 1, GL_FALSE, hudRot3);
            glUniform4f(lw.uHudGeom, hudWin.width, hudWin.height(), hudWin.curvature, hR);
            float hudHoverA = hudWin.hovered ? snapHudReticleAlpha : 0.0f;
            glUniform3f(lw.uHudHover, hudHoverA, hudWin.hitU, hudWin.hitV);
            glUniform1f(lw.uHudGrabbed, hudWin.grabbed ? 1.0f : 0.0f);
            if (hudWin.grabbed || (hudWin.hovered && snapHudReticleAlpha > 0.01f)) {
                glUniform4f(lw.uHudActiveBounds, 0.0f, 0.0f, 1.0f, 1.0f);
            } else {
                glUniform4f(lw.uHudActiveBounds,
                            snapHudBounds[0], snapHudBounds[1], snapHudBounds[2], snapHudBounds[3]);
            }
        } else {
            glUniform1i(lw.uHudActive, 0);
        }

        glBindVertexArray(vaoEmpty);
        glActiveTexture(GL_TEXTURE0);
        // Keep a single copy of the optical shader per fragment on Adreno.
        // Both viewports use the same late pose and are presented together.
        const int split = surfaceW / 2;
        for (int eye = 0; eye < 2; ++eye) {
            glBindTexture(GL_TEXTURE_2D, sampleBgEye ? bgEyeColor[eye] : eyeColor[eye]);
            if (!sampleBgEye) glGenerateMipmap(GL_TEXTURE_2D);
            glUniform1i(lw.uEye, eye);
            glViewport(eye * split, 0, eye == 0 ? split : surfaceW - split, surfaceH);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        }
        glViewport(0, 0, surfaceW, surfaceH);
        glBindVertexArray(0);

        // Submit frame asynchronously (no glFinish stall!), then place 1-frame fence for next frame pacing
        EGLuint64KHR nextEglFrameId = 0;
        bool gotNextEglFrameId = false;
        if (hasEglFrameTimestamps && pfnGetNextFrameId != nullptr) {
            gotNextEglFrameId = (pfnGetNextFrameId(eglDisplay, eglSurface, &nextEglFrameId) == EGL_TRUE);
        }
        int64_t swapStartNs = ExternalPoseState::monotonicNowNs();
        EGLBoolean swapOk = eglSwapBuffers(eglDisplay, eglSurface);
        int64_t submitMonoNs = ExternalPoseState::monotonicNowNs();
        prevLayer.slot = temporalLayer && swapOk ? directSlot : -1;
        int64_t swapDurNs = submitMonoNs - swapStartNs;
        prevFrameSync = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();

        // A present fence can resolve several swaps later. Never pair it with the polling frame.
        if (traceTiming) {
            const char* state = !swapOk ? "swap_failed" : !hasEglFrameTimestamps ? presentSupport :
                                !gotNextEglFrameId ? "id_failed" : "queued";
            __android_log_print(ANDROID_LOG_DEBUG, "PulsarP1",
                "F %llu %llu %llu %s %d %d %llu %d %s %lld %lld %lld %lld %lld %lld %llu %llu "
                "%lld %lld %d %.3f %.3f %.5f %.5f %.5f %.8f %.8f %.8f %.8f",
                (unsigned long long)surfaceEpoch, (unsigned long long)renderFrameCounter,
                (unsigned long long)nextEglFrameId, state, snapTargetPeriodUs, directSlot,
                (unsigned long long)directFrame, depthMode, fenceStatusTag(fenceStatus),
                (long long)waitStartNs, (long long)frameStartNs, (long long)early.sampleNs,
                (long long)late.sampleNs, (long long)swapStartNs, (long long)submitMonoNs,
                (unsigned long long)early.sequence, (unsigned long long)late.sequence,
                (long long)late.hostNs, (long long)late.deviceNs, late.hostDtCount,
                late.leadMs, late.appliedMs, late.rateDps.x, late.rateDps.y, late.rateDps.z,
                late.fused.x, late.fused.y, late.fused.z, late.fused.w);
        }
        if (gotNextEglFrameId && swapOk) {
            submitted[(oldest + pending) % 8] = {renderFrameCounter, nextEglFrameId, snapTargetPeriodUs,
                traceTiming, cinemaTiming ? late.hostNs : 0, swapStartNs,
                controllerDisplay, snapHandSeq, snapHandNs, frameStartNs, 0};
            ++pending;
        }
        while (pending >= 4) {
            const auto& f = submitted[oldest];
            EGLint types[] = {EGL_DISPLAY_PRESENT_TIME_ANDROID,EGL_RENDERING_COMPLETE_TIME_ANDROID,
                              EGL_COMPOSITION_LATCH_TIME_ANDROID};
            EGLnsecsANDROID times[] = {EGL_TIMESTAMP_INVALID_ANDROID,0,0};
            bool ok = pfnGetFrameTimestamps(eglDisplay, eglSurface, f.eglId,
                                           f.controller && hasQueueTimes ? 3 : 1, types, times);
            const auto value = times[0];
            if (ok && value == EGL_TIMESTAMP_PENDING_ANDROID && pending < 8) break;
            if (f.trace) {
                const char* state = !ok ? "query_failed" : value == EGL_TIMESTAMP_PENDING_ANDROID ?
                                    "expired" : value <= 0 ? "invalid" : "present";
                __android_log_print(ANDROID_LOG_DEBUG, "PulsarP1", "P %llu %llu %llu %s %lld %llu",
                    (unsigned long long)surfaceEpoch, (unsigned long long)f.frame,
                    (unsigned long long)f.eglId, state, (long long)value, (unsigned long long)renderFrameCounter);
            }
            // Mixed-refresh sessions can report the tablet's cadence. Use only adjacent
            // cinema frames within 1% of the CV10 period, never the time of the polling frame.
            const int64_t periodNs = f.periodUs * 1000LL;
            const bool sameDisplay = ok && f.controller && controllerDisplay && previousPresent.controller &&
                f.frame == previousPresent.frame + 1 && f.eglId == previousPresent.eglId + 1 &&
                f.periodUs == previousPresent.periodUs && f.periodUs == snapTargetPeriodUs &&
                value > f.swapNs && std::abs(value - previousPresent.presentNs - periodNs) <= periodNs / 100;
            controllerLeadNs = sameDisplay ? value - f.startNs : 0;
            // Move sampling later within the measured GPU-ready to latch window.
            // Use the smaller of two stable intervals, leaving half a period for
            // jitter. Wait for post-adjustment frames before measuring again.
            const int64_t slackNs = sameDisplay && f.frame > pacedFrame && times[1] > 0 &&
                times[2] <= value ? times[2] - std::max<int64_t>(times[1],f.swapNs) : 0;
            const int64_t advanceNs = std::min(previousSlackNs, slackNs) - periodNs / 2;
            if (advanceNs >= periodNs / 4) {
                pacingNs = std::min(periodNs, advanceNs);
                pacedFrame = renderFrameCounter;
            }
            previousSlackNs = pacingNs ? 0 : slackNs;
            if (snapDiagTraceEnabled && f.controller) {
                std::lock_guard<std::mutex> lk(stateMu);
                pushDiagLocked("CTRL_FRAME f=%llu seq=%d rx=%lld start=%lld swap=%lld ready=%lld latch=%lld present=%lld pace=%lld",
                    (unsigned long long)f.frame,f.seq,(long long)f.handNs,(long long)f.startNs,(long long)f.swapNs,
                    (long long)times[1],(long long)times[2],(long long)value,(long long)pacingNs);
            }
            if (ok && f.cinemaHostNs && value >= f.swapNs && cinemaPresentNs &&
                previousPresent.frame + 1 == f.frame && previousPresent.eglId + 1 == f.eglId &&
                std::abs(value - cinemaPresentNs - periodNs) <= periodNs / 100) {
                const float measured = (value - f.cinemaHostNs) * 1e-9f;
                cinemaLatencySec = cinemaLatencySec > 0.f
                    ? cinemaLatencySec + (measured - cinemaLatencySec) / 8.f : measured;
            } else {
                cinemaLatencySec = 0.f;
            }
            cinemaPresentNs = ok && f.cinemaHostNs && value >= f.swapNs ? value : 0;
            if (ok && value > 0) {
                std::lock_guard<std::mutex> lk(stateMu);
                if (!previousPresent.frame || previousPresent.frame + 1 != f.frame ||
                    previousPresent.eglId + 1 != f.eglId || previousPresent.periodUs != f.periodUs) {
                    renderStats.lastPresentNs = perfMonitorStats.lastPresentNs = 0;
                }
                renderStats.recordPresentTime(value, f.periodUs);
                if (perfWinActive) perfMonitorStats.recordPresentTime(value, f.periodUs);
                previousPresent = f;
                previousPresent.presentNs = value;
            }
            oldest = (oldest + 1) % 8;
            --pending;
        }

        if (!cinemaTiming || !gotNextEglFrameId || !swapOk) {
            cinemaPresentNs = 0;
            cinemaLatencySec = 0.f;
            for (int i = 0; i < pending; ++i) submitted[(oldest + i) % 8].cinemaHostNs = 0;
        }

        {
            std::lock_guard<std::mutex> lk(stateMu);
            if (swapOk == EGL_TRUE) {
                presentedDepthSlot = directSlot;
                presentedDepthInset = inset;
            }
            int64_t prevStart = renderStats.lastFrameStartNs;
            int64_t dtUs = (prevStart > 0 && frameStartNs > prevStart)
                ? ((frameStartNs - prevStart) / 1000LL) : 0;
            renderStats.recordFrame(frameStartNs, swapDurNs, swapOk == EGL_TRUE,
                                    usedExtHeadThisFrame, usedExtHeadSeq, fenceDurNs,
                                    snapTargetPeriodUs, fenceStatus, atwRes.status, headStepDeg);
            if (perfWinActive) {
                perfMonitorStats.recordFrame(frameStartNs, swapDurNs, swapOk == EGL_TRUE,
                                             usedExtHeadThisFrame, usedExtHeadSeq, fenceDurNs,
                                             snapTargetPeriodUs, fenceStatus, atwRes.status, headStepDeg);
            }
            if (snapDiagTraceEnabled) {
                bool isLong = (snapTargetPeriodUs > 0 && dtUs > (snapTargetPeriodUs * 3) / 2);
                bool isFenceWarn = (fenceStatus == RenderTimingStats::FENCE_TIMEOUT ||
                                    fenceStatus == RenderTimingStats::FENCE_FAILED);
                bool isAtwReject = (atwRes.status == ExternalPoseState::ATW_RECENTER ||
                                    atwRes.status == ExternalPoseState::ATW_ANGLE_CLAMP ||
                                    atwRes.status == ExternalPoseState::ATW_NON_FINITE);
                int fNum = static_cast<int>(renderFrameCounter);
                if (isFenceWarn || swapOk != EGL_TRUE || isAtwReject ||
                    (isLong && fNum - lastCadenceBurstFrame >= 5) ||
                    (fNum % 90 == 0)) {
                    lastCadenceBurstFrame = fNum;
                    pushDiagLocked(
                        "FRAME_CADENCE fId=%llu clk=MONO dtUs=%lld fence=%s(%lldus) swap=%d(%lldus) "
                        "submitMs=%.2f track=%d seq=%u->%u devNs=%lld->%lld hostAgeMs=%lld "
                        "atw=%s(%.2fdeg) stepDeg=%.2f reuse=%d",
                        (unsigned long long)renderFrameCounter, (long long)dtUs,
                        fenceStatusTag(fenceStatus), (long long)(fenceDurNs / 1000LL),
                        swapOk == EGL_TRUE ? 1 : 0, (long long)(swapDurNs / 1000LL),
                        submitMonoNs / 1e6, snapTrackingState,
                        usedExtHeadSeq, warpHeadSeq,
                        (long long)usedExtHeadDevNs, (long long)warpHeadDevNs,
                        (long long)usedExtHeadAgeMs,
                        atwStatusTag(atwRes.status), atwRes.angleDeg,
                        headStepDeg, consecutiveHeadReuse);
                    if (depth.status == 2) {
                        const auto& t = depth.last;
                        pushDiagLocked("DEPTH mode=%d slot=%d src=%llu ref=%llu target=%llu shown=%llu paired=%d exact=%d holdMs=%lld sourceNs=%lld epoch=%llu readMs=%.2f waitMs=%.2f "
                                       "inferMs=%.2f uploadWaitMs=%.2f totalMs=%.2f ageMs=%.2f",
                            depthMode, directSlot, (unsigned long long)directFrame, (unsigned long long)t.reference,
                            (unsigned long long)t.seq, (unsigned long long)video.displayed,
                            videoNear != 0, video.exactPaired ? 1 : 0, (long long)(depth.holdNs/1000000), (long long)t.sourceNs, (unsigned long long)depth.epoch(),
                            (t.readyNs-t.captureNs)/1e6, (t.startNs-t.readyNs)/1e6,
                            (t.doneNs-t.startNs)/1e6, (t.uploadNs-t.doneNs)/1e6,
                            (t.uploadNs-t.captureNs)/1e6, (submitMonoNs-t.captureNs)/1e6);
                    }
                }
            }
        }
        (void)usedExtHeadHostNs;
    }

    void releaseEgl() {
        cinemaSr.clear();
        video.clear();
        depth.release();
        trimBuffer = 0;
        trimFence = nullptr;
        trimEpoch = -1;
        panelProgram = probeProgram = sizeProgram = probeFbo = 0;
        easu = {};
        if (eglDisplay != EGL_NO_DISPLAY) {
            if (prevFrameSync != nullptr && eglContext != EGL_NO_CONTEXT) {
                glDeleteSync(prevFrameSync);
                prevFrameSync = nullptr;
            }
            eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (eglSurface != EGL_NO_SURFACE) eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
            eglTerminate(eglDisplay);
        }
        prevFrameSync = nullptr;
        hasEglFrameTimestamps = false;
        pfnGetNextFrameId = nullptr;
        pfnGetFrameTimestamps = nullptr;
        pending = oldest = 0;
        previousPresent = {};
        cinemaPresentNs = 0;
        cinemaLatencySec = 0.f;
        eyeMsaaSamples = 0;
        for (int e = 0; e < 2; ++e) {
            eyeMsaaFbo[e] = eyeMsaaColor[e] = eyeMsaaDepth[e] = 0;
            bgEyeFbo[e] = bgEyeColor[e] = 0;
        }
        bgCacheValid = false;
        bgCacheFramesAgo = 0;
        for (int i = 0; i < kMaxWindows; ++i) {
            winMeshes[i] = CachedWinMesh{};
        }
        for (int h = 0; h < 2; ++h) {
            for (int k = 0; k < 2; ++k) {
                ctrlGlMesh[h][k] = GlCtrlMesh{};
            }
            ctrlGlTex[h] = 0;
            ctrlTexUploaded[h] = false;
        }
        progEnvPano = 0;
        progEnvMesh = 0;
        envPanoGlTex = 0;
        envPanoUploaded = false;
        bakedSkyTex = 0;
        envMeshPartsGl.clear();
        envMeshTexGl.clear();
        envMeshUploaded = false;
        {
            std::lock_guard<std::mutex> lk(stateMu);
            if (envPanoEnabled) envPanoDirty = true;
            if (envMeshEnabled) envMeshDirty = true;
            if (envPanoDirty || envMeshDirty) envAssetsDirty.store(true, std::memory_order_release);
        }
        eglDisplay = EGL_NO_DISPLAY;
        eglContext = EGL_NO_CONTEXT;
        eglSurface = EGL_NO_SURFACE;
        if (nativeWin) {
            ANativeWindow_release(nativeWin);
            nativeWin = nullptr;
        }
    }
};

static VrEngine* gEngine = nullptr;

} // namespace ph

extern "C" {

JNIEXPORT jlong JNICALL Java_dev_pulsar_home_VrEngineNative_create(JNIEnv*, jclass) {
    if (!ph::gEngine) ph::gEngine = new ph::VrEngine();
    return reinterpret_cast<jlong>(ph::gEngine);
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_initSurface(
    JNIEnv* env, jclass, jobject surface, jint w, jint h, jobject assets) {
    if (!ph::gEngine || !surface) return JNI_FALSE;
    ph::gEngine->depth.assets = AAssetManager_fromJava(env, assets);
    if (!ph::gEngine->depth.assets) return JNI_FALSE;
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) return JNI_FALSE;
    return ph::gEngine->initEgl(win, w, h) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_releaseSurface(JNIEnv*, jclass) {
    if (ph::gEngine) ph::gEngine->releaseEgl();
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_pollTrim(
    JNIEnv* env, jclass, jint slot, jint epoch, jboolean once, jfloat x, jfloat y, jfloat w, jfloat h, jintArray edges) {
    if (!ph::gEngine || slot<0 || slot>1 || !edges || env->GetArrayLength(edges)!=4) return -1;
    float crop[]={x,y,w,h};
    jint out[4];
    int status=ph::gEngine->pollTrim(slot,epoch,once==JNI_TRUE,crop,out);
    if (status==1) env->SetIntArrayRegion(edges,0,4,out);
    return status;
}

JNIEXPORT jbyteArray JNICALL Java_dev_pulsar_home_VrEngineNative_readStereoProbe(
    JNIEnv* env, jclass, jint slot) {
    uint8_t pixels[64 * 64 * 4];
    if (!ph::gEngine || slot < 0 || slot > 1 || !ph::gEngine->readOesProbe(slot, pixels, false)) return nullptr;
    auto bytes = env->NewByteArray(sizeof(pixels));
    if (bytes) env->SetByteArrayRegion(bytes, 0, sizeof(pixels), reinterpret_cast<jbyte*>(pixels));
    return bytes;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_drawPanelChart(JNIEnv*, jclass) {
    return ph::gEngine && ph::gEngine->drawPanelChart();
}

JNIEXPORT jstring JNICALL Java_dev_pulsar_home_VrEngineNative_inspectSampling(JNIEnv* env, jclass) {
    auto* e = ph::gEngine;
    EGLint width, height;
    if (!e || !eglQuerySurface(e->eglDisplay, e->eglSurface, EGL_WIDTH, &width) ||
              !eglQuerySurface(e->eglDisplay, e->eglSurface, EGL_HEIGHT, &height))
        return env->NewStringUTF("EGL query failed");
    std::string result = "EGL " + std::to_string(width) + "x" + std::to_string(height);
    for (int slot : {0, 1}) {
        ph::SpatialWindow w;
        float m[16];
        {
            std::lock_guard<std::mutex> lock(e->stateMu);
            w = e->windows[slot];
            std::memcpy(m, e->texMats[slot], sizeof(m));
        }
        result += slot == 0 ? "\nCast " : "\nCinema ";
        if (!w.visible) { result += "hidden"; continue; }
        if (!w.hasFrame) { result += "no frame"; continue; }
        uint8_t p[4];
        if (!e->readOesProbe(slot, p, true)) { result += "OES probe failed"; continue; }
        int tw = p[0] + 256 * p[2], th = p[1] + 256 * p[3];
        if (!tw || !th) { result += "invalid OES size"; continue; }
        char line[256];
        std::snprintf(line, sizeof(line),
            "OES %dx%d / configured %dx%d / mode %d\ncrop %.4f %.4f %.4f %.4f\nST [%.5f %.5f %.5f / %.5f %.5f %.5f]",
            tw, th, w.texW, w.texH, w.stereoMode, w.cropOffX, w.cropOffY, w.cropScaleX, w.cropScaleY,
            m[0], m[4], m[12], m[1], m[5], m[13]);
        result += line;
    }
    const std::string srStatus = e->cinemaSr.statusLine();
    if (!srStatus.empty()) {
        result += "\n" + srStatus;
    }
    return env->NewStringUTF(result.c_str());
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_getWindowTexture(JNIEnv*, jclass, jint slot) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return 0;
    return static_cast<jint>(ph::gEngine->windows[slot].oesTexId);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setWindowTexMatrix(
    JNIEnv* env, jclass, jint slot, jfloatArray mat, jboolean hasFrame, jlong timestamp, jint revision, jboolean hdr) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    if (mat && env->GetArrayLength(mat) >= 16) {
        env->GetFloatArrayRegion(mat, 0, 16, ph::gEngine->texMats[slot]);
    }
    ph::gEngine->windows[slot].hasFrame = (hasFrame == JNI_TRUE);
    auto& w = ph::gEngine->windows[slot];
    if (!hasFrame || w.playbackRevision != revision || timestamp < w.sourceTimeNs)
        ++w.sourceRevision;
    w.playbackRevision = revision;
    w.sourceTimeNs = timestamp;
    w.hdr = hdr;
    ++ph::gEngine->sourceFrames[slot];
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_configureWindow(
    JNIEnv*, jclass, jint slot, jboolean visible, jfloat yawDeg, jfloat pitchDeg,
    jfloat distance, jfloat width, jfloat aspect, jfloat curvature, jfloat frameWidth,
    jint stereoMode, jboolean swapEyes, jboolean followHead) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& w = ph::gEngine->windows[slot];
    w.visible = (visible == JNI_TRUE);
    w.yawDeg = yawDeg;
    w.pitchDeg = pitchDeg;
    w.distance = distance;
    w.width = width;
    w.aspect = aspect;
    if (w.curvature < .02f && curvature < .02f && w.frameWidth >= 56.f && frameWidth >= 56.f
            && w.frameWidth != frameWidth && !ph::isSphereStereoMode(stereoMode)) {
        // Scale the recenter correction with the frame's vertical lift when switching giant presets.
        w.planeOffset = w.planeOffset * (frameWidth / w.frameWidth);
    } else if ((w.curvature < .02f) != (curvature < .02f) || w.frameWidth != frameWidth) {
        w.planeOffset = {};
    }
    w.curvature = curvature;
    w.useArcDegrees = slot == 0 || slot == 1 || slot == ph::kSlotSubtitle;
    w.frameWidth = ph::isSphereStereoMode(stereoMode) ? 0.f : frameWidth;
    if (ph::isSphereStereoMode(stereoMode) != ph::isSphereStereoMode(w.stereoMode)) {
        w.resetDrag();
    }
    w.stereoMode = stereoMode;
    w.swapEyes = (swapEyes == JNI_TRUE);
    w.followHead = (followHead == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setWindowUvCrop(
    JNIEnv* env, jclass, jint slot, jfloat offX, jfloat offY, jfloat scaleX, jfloat scaleY,
    jint mode, jintArray margins) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return;
    jint edges[4];
    env->GetIntArrayRegion(margins, 0, 4, edges);
    if (env->ExceptionCheck()) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    const auto& v = ph::gEngine->viewing;
    ph::gEngine->windows[slot].setCrop(offX, offY, scaleX, scaleY, mode, edges,
                                      v.rotateQuarter, v.flipH, v.flipV);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setWindowTexSize(
    JNIEnv*, jclass, jint slot, jint texW, jint texH) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& w = ph::gEngine->windows[slot];
    if (texW > 0) w.texW = texW;
    if (texH > 0) w.texH = texH;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setLocalSr(
    JNIEnv*, jclass, jboolean enabled) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    if (enabled == JNI_TRUE) {
        ph::gEngine->optics.setUpscaleMode(ph::UPSCALE_LOCAL_SR);
    } else if (ph::gEngine->optics.upscaleMode == ph::UPSCALE_LOCAL_SR) {
        ph::gEngine->optics.setUpscaleMode(ph::UPSCALE_FSR1);
    } else {
        ph::gEngine->optics.localSr = false;
    }
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setUpscaleMode(
    JNIEnv*, jclass, jint mode) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->optics.setUpscaleMode(static_cast<int>(mode));
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setSubpixelDirection(
    JNIEnv*, jclass, jint direction) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->optics.subpixelDirection = direction;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setHardwareMipmap(
    JNIEnv*, jclass, jboolean enabled) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->optics.hardwareMipmap = enabled == JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setSharpness(
    JNIEnv*, jclass, jfloat sharpness) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->optics.setSharpness(sharpness);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setOptics(
    JNIEnv*, jclass, jfloat ipdMm, jboolean enableDistort, jfloat cinemaDim, jfloat centerShift, jboolean cv10Rotate) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->optics.setIpdMm(ipdMm);
    ph::gEngine->optics.manualShiftX = centerShift;
    ph::gEngine->optics.distortionEnabled = (enableDistort == JNI_TRUE);
    ph::gEngine->optics.cv10PanelRotate = (cv10Rotate == JNI_TRUE);
    ph::gEngine->cinemaDim = cinemaDim;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setStabilization(
    JNIEnv*, jclass, jboolean enabled) {
    if (!ph::gEngine) return;
    ph::gEngine->imu3dof.setStabilization(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setCinemaLockConfig(
    JNIEnv*, jclass, jint lockMode, jboolean rollLock, jfloat predictLeadMs) {
    if (!ph::gEngine) return;
    int clamped = (lockMode < 0) ? 0 : (lockMode > 2 ? 2 : lockMode);
    ph::gEngine->imu3dof.setPredictLeadMs(predictLeadMs);
    ph::gEngine->imu3dof.setRollLock(rollLock == JNI_TRUE || clamped == ph::VrEngine::kLockGimbal);

    // Sample current real tracked head orientation BEFORE switching modes so exiting 0DoF keeps screen in front of user
    ph::Quat realImuQ = ph::gEngine->imu3dof.sampleForRender(0.0f);
    int64_t nowNs = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->rollLockUser = (rollLock == JNI_TRUE);
    if (ph::gEngine->cinemaLockMode != clamped) {
        ph::ExternalPoseState::Sampled ext = ph::gEngine->extPose.sample(nowNs);
        ph::Quat realQ = ext.headLive ? ext.headQ : realImuQ;
        ph::gEngine->switchCinemaLockModeLocked(clamped, realQ);
    }
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_resetImuToForward(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    ph::gEngine->imu3dof.reset();
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setPointerAngles(
    JNIEnv*, jclass, jfloat yawDeg, jfloat pitchDeg) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->ptrYawDeg = yawDeg;
    ph::gEngine->ptrPitchDeg = pitchDeg;
    ph::gEngine->pointerIdleSec = 0.0f;   // Touchpad aim wakes reticle immediately
    ph::gEngine->touchpadIdleSec = 0.0f;  // Temporarily enable touchpad virtual beam while sliding
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setPointerOptions(
    JNIEnv*, jclass, jboolean pureCinemaMode, jboolean screenInteractEnabled,
    jboolean hudCollapsed, jfloat hudActiveMinV) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->pureCinemaMode = (pureCinemaMode == JNI_TRUE);
    ph::gEngine->screenInteractEnabled = (screenInteractEnabled == JNI_TRUE);
    ph::gEngine->hudCollapsed = (hudCollapsed == JNI_TRUE);
    ph::gEngine->hudActiveMinV = hudActiveMinV;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setHudActiveBounds(
    JNIEnv*, jclass, jfloat u0, jfloat v0, jfloat u1, jfloat v1) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->hudActiveBounds[0] = std::max(0.0f, std::min(1.0f, u0));
    ph::gEngine->hudActiveBounds[1] = std::max(0.0f, std::min(1.0f, v0));
    ph::gEngine->hudActiveBounds[2] = std::max(ph::gEngine->hudActiveBounds[0], std::min(1.0f, u1));
    ph::gEngine->hudActiveBounds[3] = std::max(ph::gEngine->hudActiveBounds[1], std::min(1.0f, v1));
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setCinemaOverlayState(
    JNIEnv*, jclass, jint state) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cinemaOverlayState = (state == 1 || state == 2) ? static_cast<int>(state) : 0;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setSubtitleOffsetMeters(
    JNIEnv*, jclass, jfloat offsetMeters) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->subtitleOffsetMeters = std::max(-0.8f, std::min(1.2f, static_cast<float>(offsetMeters)));
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setHudButtonRects(
    JNIEnv* env, jclass, jfloatArray rects) {
    if (!ph::gEngine) return;
    std::vector<ph::UiUvRect> parsed;
    if (rects != nullptr) {
        jsize len = env->GetArrayLength(rects);
        int count = static_cast<int>(len) / 4;
        if (count > 0 && count <= 64) {
            std::vector<jfloat> buf(static_cast<size_t>(count * 4));
            env->GetFloatArrayRegion(rects, 0, count * 4, buf.data());
            parsed.reserve(static_cast<size_t>(count));
            for (int i = 0; i < count; ++i) {
                parsed.push_back({buf[i * 4 + 0], buf[i * 4 + 1], buf[i * 4 + 2], buf[i * 4 + 3]});
            }
        }
    }
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->hudButtonRects = std::move(parsed);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_resetWindowScales(JNIEnv*, jclass, jint slot) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    for (int i = 0; i < ph::kMaxWindows; ++i) {
        if (slot < 0 || slot == i) ph::gEngine->windows[i].resetScale();
    }
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_resetWindowDistanceOffsets(JNIEnv*, jclass, jint slot) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    for (int i = 0; i < ph::kMaxWindows; ++i) {
        if (slot < 0 || slot == i) ph::gEngine->windows[i].resetDistanceOffset();
    }
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_getWindowTransform(
    JNIEnv* env, jclass, jint slot) {
    float out[4] = {1.0f, 0.0f, 0.0f, 0.0f};
    if (ph::gEngine && slot >= 0 && slot < ph::kMaxWindows) {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        const auto& w = ph::gEngine->windows[slot];
        out[0] = w.dragWidthScale;
        out[1] = w.dragDistOffset;
        out[2] = w.dragYawDeg;
        out[3] = w.dragPitchDeg;
    }
    jfloatArray arr = env->NewFloatArray(4);
    env->SetFloatArrayRegion(arr, 0, 4, out);
    return arr;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setWindowTransform(
    JNIEnv*, jclass, jint slot, jfloat widthScale, jfloat distOffset, jfloat yawDeg, jfloat pitchDeg) {
    if (!ph::gEngine || slot < 0 || slot >= ph::kMaxWindows) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& w = ph::gEngine->windows[slot];
    // Resizing produces ratios relative to the configured width. The effective
    // dimensions are clamped in SpatialWindow after the base size is configured.
    w.dragWidthScale = widthScale;
    w.dragDistOffset = distOffset;
    w.dragYawDeg     = std::max(-180.0f, std::min(180.0f, static_cast<float>(yawDeg)));
    w.dragPitchDeg   = std::max(-65.0f, std::min(75.0f, static_cast<float>(pitchDeg)));
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_notifyPointerActivity(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->pointerIdleSec = 0.0f;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_endExternalSession(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->extPose.endSession();
    ph::gEngine->bareHands.clear();
    ph::gEngine->clearAllInteractionStateLocked();
    ph::gEngine->prevHandLiveDiag[0] = ph::gEngine->prevHandLiveDiag[1] = false;
    ph::gEngine->prevHandStateDiag[0] = ph::gEngine->prevHandStateDiag[1] = 0;
    ph::gEngine->hasLastValidHand[0] = ph::gEngine->hasLastValidHand[1] = false;
    ph::gEngine->hasPrevRenderedHeadQ = false;
    ph::gEngine->prevRenderedTrackState = -1;
    ph::gEngine->prevCadenceHeadSeq = 0;
    ph::gEngine->consecutiveHeadReuse = 0;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_resetHandInteraction(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    auto& engine = *ph::gEngine;
    std::lock_guard<std::mutex> lk(engine.stateMu);
    engine.clearAllInteractionStateLocked();
    engine.bareHands.clear();
    for (int h = 0; h < 2; ++h) {
        engine.extPose.hands[h] = {};
        engine.handAim[h] = {};
        engine.hasLastValidHand[h] = false;
    }
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_endExternalGestureSession(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->bareHands.clear();
    if (ph::gEngine->controlMode == ph::CTRL_GESTURE) {
        ph::gEngine->clearAllInteractionStateLocked();
    }
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_feedExternalBareHand(
    JNIEnv* env, jclass, jint handIdx, jboolean valid, jlong deviceNs, jint gestureFlags,
    jfloat pinchStrength, jfloat confidence,
    jfloat aimOx, jfloat aimOy, jfloat aimOz,
    jfloat aimDx, jfloat aimDy, jfloat aimDz,
    jfloatArray joints63) {
    if (!ph::gEngine || handIdx < 0 || handIdx > 1) return 0;
    ph::Vec3 joints[ph::kBareHandJointCount] = {};
    const ph::Vec3* jointsPtr = nullptr;
    if (valid == JNI_TRUE && joints63 != nullptr && env->GetArrayLength(joints63) >= ph::kBareHandJointCount * 3) {
        jfloat raw[ph::kBareHandJointCount * 3] = {};
        env->GetFloatArrayRegion(joints63, 0, ph::kBareHandJointCount * 3, raw);
        for (int j = 0; j < ph::kBareHandJointCount; ++j) {
            joints[j] = {raw[j * 3], raw[j * 3 + 1], raw[j * 3 + 2]};
        }
        jointsPtr = joints;
    }
    int64_t nowNs = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    // Strict mutual exclusion: reject bare-hand feeds outside CTRL_GESTURE mode
    if (ph::gEngine->controlMode != ph::CTRL_GESTURE) return 0;
    bool lostWhilePinching = false;
    int edge = ph::gEngine->bareHands.feed(
        nowNs, handIdx, valid == JNI_TRUE, static_cast<int64_t>(deviceNs),
        static_cast<uint32_t>(gestureFlags), pinchStrength, confidence,
        {aimOx, aimOy, aimOz}, {aimDx, aimDy, aimDz}, jointsPtr, lostWhilePinching);
    if (lostWhilePinching || (valid != JNI_TRUE && ph::gEngine->pressState[handIdx].active)) {
        ph::gEngine->pressState[handIdx].lostDuringPress = true;
        if (ph::gEngine->grabHand == handIdx) {
            if (ph::gEngine->grabSlot >= 0 && ph::gEngine->grabSlot < ph::kMaxWindows) {
                ph::gEngine->windows[ph::gEngine->grabSlot].grabbed = false;
                ph::gEngine->windows[ph::gEngine->grabSlot].resizing = false;
                ph::gEngine->windows[ph::gEngine->grabSlot].resizeCorner = -1;
            }
            ph::gEngine->grabHand = -1;
            ph::gEngine->grabSlot = -1;
            ph::gEngine->grabActive = false;
            ph::gEngine->grabEverMoved = false;
            ph::gEngine->grabIsResize = false;
            ph::gEngine->grabDidDepth = false;
            ph::gEngine->grabCorner = -1;
        }
    }
    return edge;
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_handleGesturePinch(
    JNIEnv* env, jclass, jint handIdx, jboolean pressed) {
    jfloat outArr[11] = {-1.0f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, 0.0f};
    if (ph::gEngine) {
        ph::ControllerActionResult r = ph::gEngine->handleGesturePinch(handIdx, pressed == JNI_TRUE);
        r.toFloatArray(outArr);
    }
    jfloatArray out = env->NewFloatArray(11);
    env->SetFloatArrayRegion(out, 0, 11, outArr);
    return out;
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_handleControllerButton(
    JNIEnv* env, jclass, jint handIdx, jboolean pressed) {
    jfloat outArr[11] = {-1.0f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, 0.0f};
    if (ph::gEngine) {
        ph::ControllerActionResult r = ph::gEngine->handleControllerButton(handIdx, pressed == JNI_TRUE);
        r.toFloatArray(outArr);
    }
    jfloatArray out = env->NewFloatArray(11);
    env->SetFloatArrayRegion(out, 0, 11, outArr);
    return out;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setInteractionTraceEnabled(
    JNIEnv*, jclass, jboolean enabled) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->diagTraceEnabled = (enabled == JNI_TRUE);
    if (!ph::gEngine->diagTraceEnabled) {
        ph::gEngine->diagTraces.clear();
        ph::gEngine->pressTraceLeft = 0;
        ph::gEngine->dragTraceLeft = 0;
    }
}

JNIEXPORT jobjectArray JNICALL Java_dev_pulsar_home_VrEngineNative_drainInteractionTraces(
    JNIEnv* env, jclass) {
    jclass strCls = env->FindClass("java/lang/String");
    if (!ph::gEngine) return env->NewObjectArray(0, strCls, nullptr);
    std::vector<std::string> items;
    {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        if (!ph::gEngine->diagTraces.empty()) {
            items.reserve(ph::gEngine->diagTraces.size());
            while (!ph::gEngine->diagTraces.empty()) {
                items.push_back(std::move(ph::gEngine->diagTraces.front()));
                ph::gEngine->diagTraces.pop_front();
            }
        }
    }
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(items.size()), strCls, nullptr);
    for (size_t i = 0; i < items.size(); ++i) {
        jstring s = env->NewStringUTF(items[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_setControllerGrab(
    JNIEnv*, jclass, jint handIdx, jboolean pressed) {
    if (!ph::gEngine) return JNI_FALSE;
    return ph::gEngine->handleControllerGrab(handIdx, pressed == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setControllerStick(
    JNIEnv*, jclass, jint handIdx, jfloat sx, jfloat sy) {
    if (!ph::gEngine || handIdx < 0 || handIdx > 1) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->grabStickX[handIdx] = sx;
    ph::gEngine->grabStickY[handIdx] = sy;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_feedExternalHead6Dof(
    JNIEnv*, jclass, jlong deviceNs, jfloat qx, jfloat qy, jfloat qz, jfloat qw,
    jfloat px, jfloat py, jfloat pz) {
    if (!ph::gEngine) return;
    int64_t nowNs = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->extPose.feedHead(nowNs, static_cast<int64_t>(deviceNs), {qx, qy, qz, qw}, {px, py, pz});
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_feedExternalHands(
    JNIEnv*, jclass, jint seq,
    jint s0, jfloat qx0, jfloat qy0, jfloat qz0, jfloat qw0, jfloat x0, jfloat y0, jfloat z0,
    jint s1, jfloat qx1, jfloat qy1, jfloat qz1, jfloat qw1, jfloat x1, jfloat y1, jfloat z1) {
    if (!ph::gEngine) return;
    int64_t now = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    if (ph::gEngine->controlMode == ph::CTRL_GESTURE) return;
    ph::gEngine->handSequence = seq;
    ph::gEngine->extPose.feedHand(now,0,s0>0,{qx0,qy0,qz0,qw0},{x0,y0,z0},s0);
    ph::gEngine->extPose.feedHand(now,1,s1>0,{qx1,qy1,qz1,qw1},{x1,y1,z1},s1);
}

JNIEXPORT jlong JNICALL Java_dev_pulsar_home_VrEngineNative_controllerPacingNs(JNIEnv*, jclass) {
    return ph::gEngine ? ph::gEngine->pacingNs : 0;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setTargetRefreshHz(
    JNIEnv*, jclass, jfloat hz) {
    if (!ph::gEngine) return;
    float clamped = (hz < 50.0f) ? 50.0f : (hz > 180.0f ? 180.0f : hz);
    int periodUs = static_cast<int>(std::lround(1000000.0f / clamped));
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->targetPeriodUs = periodUs;
}

JNIEXPORT jintArray JNICALL Java_dev_pulsar_home_VrEngineNative_consumeRenderStats(JNIEnv* env, jclass) {
    int stats[24] = {};
    if (ph::gEngine) {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        ph::gEngine->renderStats.consume24(stats);
    }
    jintArray out = env->NewIntArray(24);
    env->SetIntArrayRegion(out, 0, 24, stats);
    return out;
}

JNIEXPORT jintArray JNICALL Java_dev_pulsar_home_VrEngineNative_consumePerfMonitorStats(JNIEnv* env, jclass) {
    int stats[24] = {};
    if (ph::gEngine) {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        ph::gEngine->perfMonitorStats.consume24(stats);
    }
    jintArray out = env->NewIntArray(24);
    env->SetIntArrayRegion(out, 0, 24, stats);
    return out;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setTrackingOptions(
    JNIEnv*, jclass, jboolean requirePulsar, jboolean gazeMode) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->requirePulsar = (requirePulsar == JNI_TRUE);
    ph::gEngine->gazeMode = (gazeMode == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setControlMode(JNIEnv*, jclass, jint mode) {
    if (!ph::gEngine) return;
    int clamped = std::max(0, std::min(3, static_cast<int>(mode)));
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    if (ph::gEngine->controlMode != clamped) {
        ph::gEngine->controlMode = clamped;
        ph::gEngine->gazeMode = (clamped == ph::CTRL_GAZE);
        ph::gEngine->clearAllInteractionStateLocked();
        ph::gEngine->bareHands.clear();
        if (clamped == ph::CTRL_GESTURE) {
            // Mutual exclusion: invalidate physical 6DoF controller poses and CF20 state immediately
            for (int h = 0; h < 2; ++h) {
                ph::gEngine->extPose.hands[h].valid = false;
                ph::gEngine->extPose.hands[h].trackState = 0;
                ph::gEngine->extPose.hands[h].lastHostNs = 0;
            }
            ph::gEngine->cf20Pose.disconnect();
        }
    }
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_feedCf20Pose(
    JNIEnv*, jclass, jfloat qx, jfloat qy, jfloat qz, jfloat qw) {
    if (!ph::gEngine) return;
    int64_t nowNs = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cf20Pose.feed(nowNs, ph::Quat{qx, qy, qz, qw}, ph::gEngine->lastHeadQ);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setCf20Disconnected(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cf20Pose.disconnect();
    if (ph::gEngine->grabHand == ph::VrEngine::kGrabHandCf20) {
        if (ph::gEngine->grabSlot >= 0 && ph::gEngine->grabSlot < ph::kMaxWindows) {
            ph::gEngine->windows[ph::gEngine->grabSlot].grabbed = false;
            ph::gEngine->windows[ph::gEngine->grabSlot].resizing = false;
            ph::gEngine->windows[ph::gEngine->grabSlot].resizeCorner = -1;
        }
        ph::gEngine->grabHand = -1;
        ph::gEngine->grabSlot = -1;
        ph::gEngine->grabActive = false;
        ph::gEngine->grabEverMoved = false;
        ph::gEngine->grabIsResize = false;
        ph::gEngine->grabDidDepth = false;
        ph::gEngine->grabCorner = -1;
    }
    ph::gEngine->cf20PressState.reset();
    ph::gEngine->cf20PressHasPhoneEnd = false;
    ph::gEngine->cf20LiveHit = ph::HandHit{};
    ph::gEngine->cf20StickY = 0.0f;
    ph::gEngine->cf20PrimaryHeld = false;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_recenterCf20(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cf20Pose.recenterToHead(ph::gEngine->lastHeadQ);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_requestCf20WakeAlign(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cf20Pose.requestWakeAlign();
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_handleCf20Button(
    JNIEnv* env, jclass, jboolean pressed) {
    jfloat outArr[11] = {-1.0f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, -1.0f, 0.5f, 0.5f, 0.0f};
    if (ph::gEngine) {
        ph::ControllerActionResult r = ph::gEngine->handleCf20Button(pressed == JNI_TRUE);
        r.toFloatArray(outArr);
    }
    jfloatArray out = env->NewFloatArray(11);
    env->SetFloatArrayRegion(out, 0, 11, outArr);
    return out;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setCf20StickY(JNIEnv*, jclass, jfloat sy) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->cf20StickY = sy;
    if (std::fabs(sy) > 0.05f) ph::gEngine->cf20Pose.resetActivity();
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_isCf20OnScreenCorner(JNIEnv*, jclass) {
    if (!ph::gEngine) return JNI_FALSE;
    int64_t nowNs = ph::ExternalPoseState::monotonicNowNs();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    return ph::gEngine->findCf20CornerSlotLocked(nowNs) >= 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_getTrackingState(JNIEnv*, jclass) {
    if (!ph::gEngine) return 0;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    return ph::gEngine->activeTrackingState;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_feedImu(
    JNIEnv*, jclass, jlong ns, jfloat ax, jfloat ay, jfloat az, jfloat gx, jfloat gy, jfloat gz) {
    if (!ph::gEngine) return;
    ph::gEngine->imu3dof.update(ns, {ax, ay, az}, {gx, gy, gz});
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_feedCv10Hid(
    JNIEnv* env, jclass, jbyteArray data, jint len) {
    if (!ph::gEngine || !data || len < 60) return JNI_FALSE;
    uint8_t buf[512] = {};
    int n = len > 512 ? 512 : len;
    env->GetByteArrayRegion(data, 0, n, reinterpret_cast<jbyte*>(buf));
    return ph::gEngine->imu3dof.feedCv10Hid60(buf, n) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_getImuDebug(JNIEnv* env, jclass) {
    jfloat res[13] = {};
    if (ph::gEngine) {
        std::lock_guard<std::mutex> lk(ph::gEngine->imu3dof.mu);
        const auto& im = ph::gEngine->imu3dof;
        res[0] = (float)im.pktTotal;
        res[1] = (float)im.pktValid;
        res[2] = (float)im.pktHostFallbackDt;
        res[3] = im.lastDtMs;
        res[4] = im.lastRawA[0];
        res[5] = im.lastRawA[1];
        res[6] = im.lastRawA[2];
        res[7] = im.lastRawG[0];
        res[8] = im.lastRawG[1];
        res[9] = im.lastRawG[2];
        res[10] = im.gyroBias.x / ph::DEG2RAD;
        res[11] = im.gyroBias.y / ph::DEG2RAD;
        res[12] = im.gyroBias.z / ph::DEG2RAD;
    }
    jfloatArray out = env->NewFloatArray(13);
    env->SetFloatArrayRegion(out, 0, 13, res);
    return out;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_recenter(JNIEnv*, jclass, jboolean centerScreens) {
    if (!ph::gEngine) return;
    ph::gEngine->imu3dof.recenter();
    ph::gEngine->runtime6dof.recenter();
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->gimbalYawDeg = 0.0f;
    ph::gEngine->gimbalPitchDeg = (ph::gEngine->cinemaLockMode == ph::VrEngine::kLockGimbal)
        ? ph::kGimbalComfortPitchOffsetDeg : 0.0f;
    ph::gEngine->gimbalYawVel = 0.0f;
    ph::gEngine->gimbalPitchVel = 0.0f;
    ph::gEngine->gimbalYawFollowing = false;
    ph::gEngine->gimbalPitchFollowing = false;
    ph::gEngine->prevGimbalYawDeg = 0.0f;
    ph::gEngine->hasPrevGimbalYaw = false;
    ph::gEngine->lock0DofHeadQ = ph::Quat::identity();
    ph::gEngine->grabHand = -1;
    ph::gEngine->grabSlot = -1;
    ph::gEngine->grabActive = false;
    ph::gEngine->grabEverMoved = false;
    ph::gEngine->grabIsResize = false;
    ph::gEngine->grabDidDepth = false;
    ph::gEngine->grabCorner = -1;
    ph::gEngine->pressState[0].reset();
    ph::gEngine->pressState[1].reset();
    ph::gEngine->handLiveHit[0] = ph::HandHit{};
    ph::gEngine->handLiveHit[1] = ph::HandHit{};
    ph::gEngine->hasPrevHandRay[0] = ph::gEngine->hasPrevHandRay[1] = false;
    ph::gEngine->pressTraceLeft = 0;
    ph::gEngine->dragTraceLeft = 0;
    ph::gEngine->lastCommitted.valid = false;
    for (int i = 0; i < ph::kMaxWindows; ++i) {
        ph::gEngine->windows[i].resetDrag();
    }
    ph::gEngine->centerScreensPending = centerScreens == JNI_TRUE &&
        ph::gEngine->cinemaLockMode == ph::VrEngine::kLockSpace;
    ph::gEngine->extPose.requestRecenter();
    ph::gEngine->bareHands.resetRayFilters();
    ph::gEngine->lastHeadYawRad = 0.0f;
    ph::gEngine->lastHeadQ = ph::Quat::identity();
    ph::gEngine->lastHeadP = {0.0f, 0.0f, 0.0f};
    ph::gEngine->cf20Pose.recenterToHeadYaw(0.0f);
}

// Both calls run on the EGL owner, immediately around renderFrame.
JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setVideoEffects(
    JNIEnv*, jclass, jint fi, jfloat fps) {
    if (!ph::gEngine) return;
    ph::gEngine->videoFi = fi;
    ph::gEngine->cinemaFps = fps;
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_videoStatus(JNIEnv*, jclass) {
    return ph::gEngine ? ph::gEngine->video.status : 0;
}

JNIEXPORT jint JNICALL Java_dev_pulsar_home_VrEngineNative_renderFrame(
    JNIEnv*, jclass, jfloat dtSec, jint mode, jint strength, jint position) {
    if (!ph::gEngine) return 0;
    ph::gEngine->renderFrame(dtSec, mode, strength, position);
    return ph::gEngine->depth.status;
}

JNIEXPORT jfloat JNICALL Java_dev_pulsar_home_VrEngineNative_getDepthInset(
    JNIEnv*, jclass, jint slot) {
    if (!ph::gEngine) return 0.f;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    return slot == ph::gEngine->presentedDepthSlot ? ph::gEngine->presentedDepthInset : 0.f;
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_getHoveredHit(JNIEnv* env, jclass) {
    jfloat res[3] = {-1.0f, 0.5f, 0.5f};
    if (ph::gEngine) {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        res[0] = static_cast<float>(ph::gEngine->hoveredWin);
        res[1] = ph::gEngine->hoveredU;
        res[2] = ph::gEngine->hoveredV;
    }
    jfloatArray out = env->NewFloatArray(3);
    env->SetFloatArrayRegion(out, 0, 3, res);
    return out;
}

JNIEXPORT jfloatArray JNICALL Java_dev_pulsar_home_VrEngineNative_getWindowHoveredHit(
    JNIEnv* env, jclass, jint slot) {
    jfloat res[3] = {0.0f, 0.5f, 0.5f};
    if (ph::gEngine && slot >= 0 && slot < ph::kMaxWindows) {
        std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
        const auto& w = ph::gEngine->windows[slot];
        res[0] = w.hovered ? 1.0f : 0.0f;
        res[1] = w.hitU;
        res[2] = w.hitV;
    }
    jfloatArray out = env->NewFloatArray(3);
    env->SetFloatArrayRegion(out, 0, 3, res);
    return out;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_loadControllerMesh(
    JNIEnv* env, jclass, jint handIdx, jint kindIdx, jbyteArray pvmBytes) {
    if (!ph::gEngine || handIdx < 0 || handIdx > 1 || kindIdx < 0 || kindIdx > 1 || !pvmBytes) {
        return JNI_FALSE;
    }
    jsize len = env->GetArrayLength(pvmBytes);
    if (len < 56) return JNI_FALSE;
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(pvmBytes, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    ph::ControllerMeshData parsed;
    if (!parsed.parse(buf.data(), buf.size())) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->ctrlMeshCpu[handIdx][kindIdx] = std::move(parsed);
    ph::gEngine->ctrlMeshDirty[handIdx][kindIdx] = true;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_loadControllerTexture(
    JNIEnv* env, jclass, jint handIdx, jint width, jint height, jbyteArray rgbaBytes) {
    if (!ph::gEngine || handIdx < 0 || handIdx > 1 || width <= 0 || height <= 0 || !rgbaBytes) {
        return JNI_FALSE;
    }
    size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
    jsize len = env->GetArrayLength(rgbaBytes);
    if (static_cast<size_t>(len) < expected) return JNI_FALSE;
    std::vector<uint8_t> buf(expected);
    env->GetByteArrayRegion(rgbaBytes, 0, static_cast<jsize>(expected), reinterpret_cast<jbyte*>(buf.data()));
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->ctrlTexRgba[handIdx] = std::move(buf);
    ph::gEngine->ctrlTexW[handIdx] = width;
    ph::gEngine->ctrlTexH[handIdx] = height;
    ph::gEngine->ctrlTexDirty[handIdx] = true;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_clearEnvPanorama(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envPanoRgba.clear();
    ph::gEngine->envPanoW = 0;
    ph::gEngine->envPanoH = 0;
    ph::gEngine->envPanoEnabled = false;
    ph::gEngine->envPanoDirty = true;
    ph::gEngine->envAssetsDirty.store(true, std::memory_order_release);
    ++ph::gEngine->envVersion;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_setEnvPanorama(
    JNIEnv* env, jclass, jint width, jint height, jbyteArray rgbaBytes, jfloat yawOffsetTurns) {
    if (!ph::gEngine || width <= 0 || height <= 0 || !rgbaBytes) return JNI_FALSE;
    size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
    jsize len = env->GetArrayLength(rgbaBytes);
    if (static_cast<size_t>(len) < expected) return JNI_FALSE;
    std::vector<uint8_t> buf(expected);
    env->GetByteArrayRegion(rgbaBytes, 0, static_cast<jsize>(expected), reinterpret_cast<jbyte*>(buf.data()));
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envPanoRgba = std::move(buf);
    ph::gEngine->envPanoW = width;
    ph::gEngine->envPanoH = height;
    ph::gEngine->envPanoYaw = yawOffsetTurns;
    ph::gEngine->envPanoEnabled = true;
    ph::gEngine->envPanoDirty = true;
    ph::gEngine->envAssetsDirty.store(true, std::memory_order_release);
    ++ph::gEngine->envVersion;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setEnvPanoYaw(
    JNIEnv*, jclass, jfloat yawOffsetTurns) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envPanoYaw = yawOffsetTurns;
    ++ph::gEngine->envVersion;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setDepthCacheDir(
    JNIEnv* env, jclass, jstring dirStr) {
    if (!ph::gEngine || !dirStr) return;
    const char* utf = env->GetStringUTFChars(dirStr, nullptr);
    if (!utf) return;
    std::string dir(utf);
    env->ReleaseStringUTFChars(dirStr, utf);
    ph::gEngine->depth.cacheDir = std::move(dir);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setDepthConfig(
    JNIEnv*, jclass, jint mode, jint strength, jint position, jint foreground,
    jboolean flatEdges, jboolean steadyEdges, jint interpMode, jint fillMode) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& dc = ph::gEngine->depthCfg;
    dc.mode = std::clamp<int>(mode, 0, 2);
    dc.strength = std::clamp<int>(strength, 0, 250);
    dc.position = std::clamp<int>(position, -100, 100);
    dc.foreground = std::clamp<int>(foreground, -100, 100);
    dc.flatEdges = (flatEdges == JNI_TRUE);
    dc.steadyEdges = (steadyEdges == JNI_TRUE);
    dc.interpMode = std::clamp<int>(interpMode, ph::DEPTH_INTERP_OFF, ph::DEPTH_INTERP_BLEND);
    dc.fillMode = std::clamp<int>(fillMode, ph::DEPTH_FILL_STRETCH, ph::DEPTH_FILL_LAYERED);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setColorGrade(
    JNIEnv*, jclass, jint preset, jfloat exposure, jfloat contrast, jfloat saturation,
    jfloat gamma, jfloat temperature, jfloat tint) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& v = ph::gEngine->viewing;
    v.colorPreset = std::clamp<int>(preset, 0, 3);
    v.exposure = std::clamp<float>(exposure, -2.0f, 2.0f);
    v.contrast = std::clamp<float>(contrast, 0.5f, 1.5f);
    v.saturation = std::clamp<float>(saturation, 0.0f, 2.0f);
    v.gamma = std::clamp<float>(gamma, 0.7f, 1.4f);
    v.temperature = std::clamp<float>(temperature, 2700.0f, 9000.0f);
    v.tint = std::clamp<float>(tint, -50.0f, 50.0f);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setStereoViewing(
    JNIEnv*, jclass, jint viewEye, jfloat offsetX, jfloat offsetY, jfloat sphereZoom,
    jboolean flipH, jboolean flipV, jint rotateQuarter) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& v = ph::gEngine->viewing;
    v.stereoViewEye = std::clamp<int>(viewEye, 0, 2);
    v.stereoOffsetX = std::clamp<float>(offsetX, -0.10f, 0.10f);
    v.stereoOffsetY = std::clamp<float>(offsetY, -0.05f, 0.05f);
    v.sphereZoom = std::clamp<float>(sphereZoom, 0.50f, 1.50f);
    v.flipH = (flipH == JNI_TRUE);
    v.flipV = (flipV == JNI_TRUE);
    v.rotateQuarter = ((int)rotateQuarter) & 3;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setScreenStyle(
    JNIEnv*, jclass, jfloat cornerRadius, jboolean editLocked, jfloat hudOpacity) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& v = ph::gEngine->viewing;
    v.cornerRadius = std::clamp<float>(cornerRadius, 0.0f, 0.12f);
    v.editLocked = (editLocked == JNI_TRUE);
    v.hudOpacity = std::clamp<float>(hudOpacity, 0.15f, 1.0f);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setSubtitle3d(
    JNIEnv*, jclass, jfloat popOutPercent, jint eyeMode) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& v = ph::gEngine->viewing;
    v.subtitlePopOut = std::clamp<float>(popOutPercent, 0.0f, 60.0f);
    v.subtitleEyeMode = std::clamp<int>(eyeMode, 0, 2);
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_clearEnvMesh(JNIEnv*, jclass) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envMeshPartsStaging.clear();
    ph::gEngine->envMeshTexStaging.clear();
    ph::gEngine->envMeshPartsCpu.clear();
    ph::gEngine->envMeshTexCpu.clear();
    ph::gEngine->envMeshEnabled = false;
    ph::gEngine->envMeshDirty = true;
    ph::gEngine->envAssetsDirty.store(true, std::memory_order_release);
    ++ph::gEngine->envVersion;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_setEnvMeshTexture(
    JNIEnv* env, jclass, jint texIdx, jint width, jint height, jbyteArray rgbaBytes) {
    if (!ph::gEngine || texIdx < 0 || texIdx >= 128 || width <= 0 || height <= 0 || !rgbaBytes) {
        return JNI_FALSE;
    }
    size_t expected = static_cast<size_t>(width) * static_cast<size_t>(height) * 4u;
    jsize len = env->GetArrayLength(rgbaBytes);
    if (static_cast<size_t>(len) < expected) return JNI_FALSE;
    std::vector<uint8_t> buf(expected);
    env->GetByteArrayRegion(rgbaBytes, 0, static_cast<jsize>(expected), reinterpret_cast<jbyte*>(buf.data()));
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    if (ph::gEngine->envMeshTexStaging.size() <= static_cast<size_t>(texIdx)) {
        ph::gEngine->envMeshTexStaging.resize(static_cast<size_t>(texIdx) + 1);
    }
    auto& t = ph::gEngine->envMeshTexStaging[static_cast<size_t>(texIdx)];
    t.w = width;
    t.h = height;
    t.rgba = std::move(buf);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_addEnvMeshPart(
    JNIEnv* env, jclass, jfloatArray verts8, jintArray indices, jint texIdx,
    jfloat r, jfloat g, jfloat b, jfloat a, jboolean unlit) {
    if (!ph::gEngine || !verts8 || !indices) return JNI_FALSE;
    jsize vLen = env->GetArrayLength(verts8);
    jsize iLen = env->GetArrayLength(indices);
    if (vLen < 24 || (vLen % 8) != 0 || iLen < 3) return JNI_FALSE;
    ph::VrEngine::EnvMeshPartCpu part;
    part.verts8.resize(static_cast<size_t>(vLen));
    env->GetFloatArrayRegion(verts8, 0, vLen, part.verts8.data());
    std::vector<jint> tmpIdx(static_cast<size_t>(iLen));
    env->GetIntArrayRegion(indices, 0, iLen, tmpIdx.data());
    part.indices.resize(static_cast<size_t>(iLen));
    for (jsize i = 0; i < iLen; ++i) {
        part.indices[static_cast<size_t>(i)] = static_cast<uint32_t>(tmpIdx[static_cast<size_t>(i)]);
    }
    part.texIdx = texIdx;
    part.color[0] = r; part.color[1] = g; part.color[2] = b; part.color[3] = a;
    part.unlit = (unlit == JNI_TRUE);
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envMeshPartsStaging.push_back(std::move(part));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_commitEnvMesh(JNIEnv*, jclass, jfloat yOffset) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->envMeshPartsCpu = std::move(ph::gEngine->envMeshPartsStaging);
    ph::gEngine->envMeshTexCpu = std::move(ph::gEngine->envMeshTexStaging);
    ph::gEngine->envMeshPartsStaging.clear();
    ph::gEngine->envMeshTexStaging.clear();
    ph::gEngine->envMeshYOffset = yOffset;
    ph::gEngine->envMeshEnabled = !ph::gEngine->envMeshPartsCpu.empty();
    ph::gEngine->envMeshDirty = true;
    ph::gEngine->envAssetsDirty.store(true, std::memory_order_release);
    ++ph::gEngine->envVersion;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setControllerModelPreview(
    JNIEnv*, jclass, jboolean enabled, jboolean /*showVirtualHand*/) {
    if (!ph::gEngine) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    ph::gEngine->ctrlPreviewEnabled = (enabled == JNI_TRUE);
    ph::gEngine->ctrlPreviewShowHand = false; // Stage 1: controller handle only, never render virtual hand
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_setControllerModelTransform(
    JNIEnv*, jclass, jint handIdx, jboolean calibrated, jfloat unitToMeters,
    jfloat fbxQx, jfloat fbxQy, jfloat fbxQz, jfloat fbxQw,
    jfloat fbxTx, jfloat fbxTy, jfloat fbxTz,
    jfloat aimQx, jfloat aimQy, jfloat aimQz, jfloat aimQw) {
    if (!ph::gEngine || handIdx < 0 || handIdx > 1) return;
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    auto& b = ph::gEngine->ctrlBinding[handIdx];
    b.calibrated = (calibrated == JNI_TRUE) && (unitToMeters > 0.0f);
    b.unitToMeters = unitToMeters;
    b.fbxToModelQ = ph::Quat{fbxQx, fbxQy, fbxQz, fbxQw}.normalized();
    b.fbxToModelT = ph::Vec3{fbxTx, fbxTy, fbxTz};
    b.aimToModelQ = ph::Quat{aimQx, aimQy, aimQz, aimQw}.normalized();
}

JNIEXPORT jstring JNICALL Java_dev_pulsar_home_VrEngineNative_getControllerModelStatus(JNIEnv* env, jclass) {
    if (!ph::gEngine) return env->NewStringUTF("未初始化");
    char buf[512];
    std::lock_guard<std::mutex> lk(ph::gEngine->stateMu);
    const auto& lh = ph::gEngine->ctrlMeshCpu[0][ph::MESH_KIND_CONTROLLER];
    const auto& rh = ph::gEngine->ctrlMeshCpu[1][ph::MESH_KIND_CONTROLLER];
    const auto* lTrig = lh.findPart(ph::PART_TRIGGER_BACK);
    const auto* lSide = lh.findPart(ph::PART_TRIGGER_SIDE);
    const auto* rTrig = rh.findPart(ph::PART_TRIGGER_BACK);
    const auto* rSide = rh.findPart(ph::PART_TRIGGER_SIDE);
    std::snprintf(
        buf, sizeof(buf),
        "L手柄:%s(%zu顶/%zu面 扳机%u面 侧键%u面 贴图%s) | R手柄:%s(%zu顶/%zu面 扳机%u面 侧键%u面 贴图%s) | "
        "校准:L=%s R=%s (扳机表面射线起点 · 阶段1仅显示手柄) | 预览台:%s",
        lh.valid ? "OK" : "未载", lh.vertices.size(), lh.indices.size() / 3,
        lTrig ? lTrig->indexCount / 3 : 0u, lSide ? lSide->indexCount / 3 : 0u,
        ph::gEngine->ctrlTexUploaded[0] ? "OK" : (!ph::gEngine->ctrlTexRgba[0].empty() ? "待传" : "无"),
        rh.valid ? "OK" : "未载", rh.vertices.size(), rh.indices.size() / 3,
        rTrig ? rTrig->indexCount / 3 : 0u, rSide ? rSide->indexCount / 3 : 0u,
        ph::gEngine->ctrlTexUploaded[1] ? "OK" : (!ph::gEngine->ctrlTexRgba[1].empty() ? "待传" : "无"),
        ph::gEngine->ctrlBinding[0].calibrated ? "已对齐" : "未标定",
        ph::gEngine->ctrlBinding[1].calibrated ? "已对齐" : "未标定",
        ph::gEngine->ctrlPreviewEnabled ? "开" : "关");
    return env->NewStringUTF(buf);
}

// 6DoF .82 Runtime JNI
JNIEXPORT jstring JNICALL Java_dev_pulsar_home_VrEngineNative_load6DofRuntime(
    JNIEnv* env, jclass, jstring dirStr) {
    if (!ph::gEngine || !dirStr) return env->NewStringUTF("引擎未初始化");
    const char* p = env->GetStringUTFChars(dirStr, nullptr);
    ph::gEngine->runtime6dof.loadLibraries(p ? p : "");
    if (p) env->ReleaseStringUTFChars(dirStr, p);
    return env->NewStringUTF(ph::gEngine->runtime6dof.statusText.c_str());
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_start6DofSlam(
    JNIEnv* env, jclass, jbyteArray cfg) {
    if (!ph::gEngine || !cfg) return JNI_FALSE;
    int len = env->GetArrayLength(cfg);
    if (len != 0x27e0) return JNI_FALSE;
    std::vector<uint8_t> buf(len);
    env->GetByteArrayRegion(cfg, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    return ph::gEngine->runtime6dof.startSlam(buf.data(), buf.size()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_push6DofImu(
    JNIEnv*, jclass, jlong ns, jdouble sec, jfloat ax, jfloat ay, jfloat az, jfloat gx, jfloat gy, jfloat gz) {
    if (!ph::gEngine) return;
    float a[3] = {ax, ay, az}, g[3] = {gx, gy, gz};
    ph::gEngine->runtime6dof.pushImu(static_cast<uint64_t>(ns), sec, a, g);
}

JNIEXPORT jboolean JNICALL Java_dev_pulsar_home_VrEngineNative_push6DofStereo(
    JNIEnv* env, jclass, jlong ns, jint exposureUs, jbyteArray left, jbyteArray right) {
    if (!ph::gEngine || !left || !right) return JNI_FALSE;
    jbyte* l = env->GetByteArrayElements(left, nullptr);
    jbyte* r = env->GetByteArrayElements(right, nullptr);
    bool ok = false;
    if (l && r) {
        ok = ph::gEngine->runtime6dof.pushStereoAFrame(
            static_cast<uint64_t>(ns), static_cast<uint32_t>(exposureUs),
            reinterpret_cast<const uint8_t*>(l), reinterpret_cast<const uint8_t*>(r));
    }
    if (l) env->ReleaseByteArrayElements(left, l, JNI_ABORT);
    if (r) env->ReleaseByteArrayElements(right, r, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_dev_pulsar_home_VrEngineNative_stop6Dof(JNIEnv*, jclass) {
    if (ph::gEngine) ph::gEngine->runtime6dof.stopSlam();
}

} // extern "C"
