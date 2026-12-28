#pragma once
#include "spatial_window.h"

// GLES 3.0 port of AMD FidelityFX FSR 1.0, FsrEasuF / FsrRcasF (v1.20210629).
// https://github.com/GPUOpen-Effects/FidelityFX-FSR/blob/master/ffx-fsr/ffx_fsr1.h
// Copyright (c) 2021 Advanced Micro Devices, Inc. MIT, see jni/FSR-LICENSE.txt.
namespace ph {

// A direct layer is sampled late, after ATW. Reconstruct its source once, before
// both eyes, only when it is smaller than its projected size at lens center.
struct EasuSize {
    int w, h;
};

inline EasuSize directEasuSize(const SpatialWindow& win, int panelSize, bool distorted) {
    const int cols = isSbsStereoMode(win.stereoMode) ? 2 : 1;
    const int rows = isOuStereoMode(win.stereoMode) ? 2 : 1;
    const float srcW = win.texW * win.cropScaleX / cols;
    const float srcH = win.texH * win.cropScaleY / rows;
    const float focalPx = panelSize * (distorted ? 0.027297f / 0.0384f : 0.4581656f);
    const float pixelsPerMeter = focalPx / win.effectiveDistance();
    const float w = std::min(float(panelSize), win.effectiveWidth() * pixelsPerMeter);
    const float h = std::min(float(panelSize), win.height() * pixelsPerMeter);
    if (srcW >= w && srcH >= h) return {0, 0};
    // Upscale only the deficient axis of half-width/height video. Leave
    // minification to the warp filter and keep the eye boundary integral.
    return {cols * int(std::ceil(std::clamp(w, srcW, srcW * 2.f))),
            rows * int(std::ceil(std::clamp(h, srcH, srcH * 2.f)))};
}

inline EasuSize directMipSize(const SpatialWindow& win, int maxTexDim = 4096) {
    const int cols = isSbsStereoMode(win.stereoMode) ? 2 : 1;
    const int rows = isOuStereoMode(win.stereoMode) ? 2 : 1;
    int w = static_cast<int>(std::lround(win.texW * win.cropScaleX));
    int h = static_cast<int>(std::lround(win.texH * win.cropScaleY));
    if (w <= 0 || h <= 0) return {0, 0};
    w = std::clamp(w, cols * 2, maxTexDim);
    h = std::clamp(h, rows * 2, maxTexDim);
    // Keep eye split boundaries exact multiples of cols / rows
    w = (w / cols) * cols;
    h = (h / rows) * rows;
    return {w, h};
}

// EASU receives continuous UV in the logical source raster. OES lacks gather:
// read the 12 RGB texel centers, clipping each tap to its eye / cubemap face
// before the SurfaceTexture transform (including rotation and decoder padding).
static constexpr const char* kEasu = R"GLSL(
uniform highp samplerExternalOES uTex;
uniform mat4 uTexMat;
uniform vec2 uTexSize;

vec3 easuLoad(vec2 p, vec2 lo, vec2 hi) {
    vec2 uv = clamp(p, lo, hi) / uTexSize;
    return texture(uTex, (uTexMat * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb;
}
float easuL(vec3 c) { return dot(c, vec3(0.5, 1.0, 0.5)); }

void easuSet(inout vec2 dir, inout float len, float weight,
             float n, float w, float c, float e, float s) {
    vec2 grad = vec2(e-w, s-n);
    vec2 span = max(abs(vec2(e,s)-c), abs(c-vec2(w,n)));
    vec2 a = min(abs(grad) / max(span, vec2(1e-8)), vec2(1.0));
    dir += grad * weight;
    len += dot(a,a) * weight;
}

vec4 easuTap(vec2 delta, mat2 kernel, float lob, float limit, vec3 color) {
    vec2 v = kernel * delta;
    float d2 = min(dot(v,v), limit);
    float a = lob*d2 - 1.0;
    float b = 0.4*d2 - 1.0;
    return vec4(color, 1.0) * (a*a * (1.5625*b*b - 0.5625));
}

vec3 easu(vec2 uv, vec2 lower, vec2 upper) {
    vec2 p = uv * uTexSize - 0.5;
    vec2 q = floor(p) + 0.5;
    vec2 t = fract(p);
    vec2 lo = lower * uTexSize + 0.5, hi = upper * uTexSize - 0.5;
    vec3 f = easuLoad(q,lo,hi), g = easuLoad(q+vec2(1,0),lo,hi);
    vec3 j = easuLoad(q+vec2(0,1),lo,hi), k = easuLoad(q+vec2(1,1),lo,hi);
    vec3 min4 = min(min(f,g),min(j,k)), max4 = max(max(f,g),max(j,k));
    // The final deringing clamp forces this exact color regardless of weights.
    if (all(equal(min4,max4))) return min4;
    vec3 b = easuLoad(q+vec2( 0,-1),lo,hi), c = easuLoad(q+vec2(1,-1),lo,hi);
    vec3 e = easuLoad(q+vec2(-1, 0),lo,hi), h = easuLoad(q+vec2(2, 0),lo,hi);
    vec3 i = easuLoad(q+vec2(-1, 1),lo,hi), l = easuLoad(q+vec2(2, 1),lo,hi);
    vec3 n = easuLoad(q+vec2( 0, 2),lo,hi), o = easuLoad(q+vec2(1, 2),lo,hi);

    vec2 dir = vec2(0.0);
    float len = 0.0;
    easuSet(dir,len,(1.0-t.x)*(1.0-t.y),easuL(b),easuL(e),easuL(f),easuL(g),easuL(j));
    easuSet(dir,len,     t.x *(1.0-t.y),easuL(c),easuL(f),easuL(g),easuL(h),easuL(k));
    easuSet(dir,len,(1.0-t.x)*t.y,      easuL(f),easuL(i),easuL(j),easuL(k),easuL(n));
    easuSet(dir,len,     t.x *t.y,      easuL(g),easuL(j),easuL(k),easuL(l),easuL(o));
    float d = dot(dir,dir);
    dir = d < 1.0/32768.0 ? vec2(1,0) : dir * inversesqrt(d);
    len = len*len*0.25;
    float stretch = 1.0 / max(abs(dir.x),abs(dir.y));
    vec2 scale = mix(vec2(1), vec2(stretch,0.5), len);
    mat2 kernel = mat2(vec2(dir.x,-dir.y)*scale, dir.yx*scale);
    float lob = mix(0.5,0.21,len), limit = 1.0/lob;
    vec4 sum = easuTap(vec2(0,-1)-t,kernel,lob,limit,b);
    sum += easuTap(vec2(1,-1)-t,kernel,lob,limit,c);
    sum += easuTap(vec2(-1,0)-t,kernel,lob,limit,e);
    sum += easuTap(vec2( 0,0)-t,kernel,lob,limit,f);
    sum += easuTap(vec2( 1,0)-t,kernel,lob,limit,g);
    sum += easuTap(vec2( 2,0)-t,kernel,lob,limit,h);
    sum += easuTap(vec2(-1,1)-t,kernel,lob,limit,i);
    sum += easuTap(vec2( 0,1)-t,kernel,lob,limit,j);
    sum += easuTap(vec2( 1,1)-t,kernel,lob,limit,k);
    sum += easuTap(vec2( 2,1)-t,kernel,lob,limit,l);
    sum += easuTap(vec2( 0,2)-t,kernel,lob,limit,n);
    sum += easuTap(vec2( 1,2)-t,kernel,lob,limit,o);
    return clamp(sum.rgb/sum.a, min4, max4);
}
)GLSL";

static constexpr const char* kDirectMipBlit = R"GLSL(
in vec2 vUv;
out vec4 fragColor;
uniform highp samplerExternalOES uTex;
uniform mat4 uTexMat;
uniform vec4 uCrop;
uniform vec2 uEyeGap;
void main() {
    vec2 s = uCrop.xy + vUv * uCrop.zw + step(vec2(0.5), vUv) * uEyeGap;
    vec2 t = (uTexMat * vec4(s.x, 1.0 - s.y, 0.0, 1.0)).xy;
    fragColor = vec4(texture(uTex, t).rgb, 1.0);
}
)GLSL";

// True linear-light 2x2 mipmap downsample (eliminates GL_RGBA8 gamma darkening & sRGB edge color fringes,
// and clamps strictly per SBS/OU eye cell so 3D eyes never bleed into each other across mip levels!)
static constexpr const char* kDirectMipDown = R"GLSL(
in vec2 vUv;
out vec4 fragColor;
uniform highp sampler2D uSrc;
uniform vec2 uSrcSize;
uniform int uSrcLevel;
uniform vec2 uGrid;
void main() {
    vec2 cell = floor(vUv * uGrid);
    vec2 cellSize = uSrcSize / uGrid;
    ivec2 lo = ivec2(floor(cell * cellSize));
    ivec2 hi = max(lo, ivec2(floor((cell + vec2(1.0)) * cellSize)) - ivec2(1));
    ivec2 base = ivec2(gl_FragCoord.xy) * 2;
    vec3 c0 = texelFetch(uSrc, clamp(base + ivec2(0, 0), lo, hi), uSrcLevel).rgb;
    vec3 c1 = texelFetch(uSrc, clamp(base + ivec2(1, 0), lo, hi), uSrcLevel).rgb;
    vec3 c2 = texelFetch(uSrc, clamp(base + ivec2(0, 1), lo, hi), uSrcLevel).rgb;
    vec3 c3 = texelFetch(uSrc, clamp(base + ivec2(1, 1), lo, hi), uSrcLevel).rgb;
    vec3 lin = (c0 * c0 + c1 * c1 + c2 * c2 + c3 * c3) * 0.25;
    fragColor = vec4(sqrt(max(lin, vec3(0.0))), 1.0);
}
)GLSL";

static constexpr const char* kDirectEasu = R"GLSL(
in vec2 vUv;
out vec4 fragColor;
uniform vec4 uCrop;
uniform vec2 uEyeGap;
uniform vec2 uGrid;
void main() {
    vec2 cell = floor(vUv * uGrid);
    vec2 extent = uCrop.zw / uGrid;
    vec2 lo = uCrop.xy + cell * (extent + uEyeGap);
    fragColor = vec4(easu(uCrop.xy + vUv * uCrop.zw + cell * uEyeGap, lo, lo + extent), 1.0);
}
)GLSL";

// FsrRcasCon's linear multiplier (exp2(-stops)) is supplied directly by the
// 0..1 slider. One common RGB lobe, bounded by black/white clipping, not by
// local extrema. An invariant zero or one channel has no clipping constraint.
static constexpr const char* kRcas = R"GLSL(
float rcasMinificationGain(float texelsPerPx) {
    // Keep 100% sharpness when magnifying or near 1:1 (<= 1.25).
    // Gently taper under strong minification (1.25..3.20) down to 0.58 floor
    // so 1080p/4K cinema & Y700 tablet cast stay visibly crisp without harsh aliasing.
    float s = smoothstep(1.25, 3.20, texelsPerPx);
    return mix(1.0, 0.58, s);
}

float rcasOscillationDamp(float lC, float lN, float lW, float lE, float lS, float texelsPerPx) {
    float mf = smoothstep(1.45, 2.60, texelsPerPx);
    if (mf <= 0.0) return 1.0;
    float lap = abs(lC - 0.25 * (lN + lW + lE + lS));
    float grad = 0.5 * (abs(lE - lW) + abs(lS - lN));
    float osc = smoothstep(0.75, 1.35, lap / max(grad, 1e-4));
    return 1.0 - 0.45 * mf * osc;
}

vec3 rcas(vec3 c, vec3 n, vec3 w, vec3 e, vec3 s, float strength) {
    vec3 lo = min(min(n,w),min(e,s)), hi = max(max(n,w),max(e,s));
    vec3 black = min(lo,c) / max(hi,vec3(1e-8));
    vec3 white = (1.0-max(hi,c)) / max(1.0-lo,vec3(1e-8));
    black = mix(black,vec3(1.0),equal(hi,vec3(0.0)));
    white = mix(white,vec3(1.0),equal(lo,vec3(1.0)));
    vec3 bound = min(black,white);
    float lobe = -min(0.1875, 0.25 * min(bound.r,min(bound.g,bound.b))) * strength;
    return clamp((c + lobe * (n+w+e+s)) / (1.0 + 4.0*lobe), 0.0, 1.0);
}
)GLSL";

// Direct-layer EASU on SR_SOURCE (samplerExternalOES) for single-pass Spherical Warp
// (no intermediate 4096-capped FBO; preserves native 4K/8K OES resolution with 360-deg wrap).
static constexpr const char* kDirectSphereEasu = R"GLSL(
vec3 easuDirectLoad(vec2 p, vec2 lo, vec2 hi, vec2 texSize, mat4 texMat, bool wrapX) {
    if (wrapX) p.x = lo.x + mod(p.x - lo.x, max(1.0, hi.x - lo.x));
    vec2 uv = clamp(p, lo + 0.5, hi - 0.5) / texSize;
    return texture(SR_SOURCE, (texMat * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb;
}
float easuDirectL(vec3 c) { return dot(c, vec3(0.5, 1.0, 0.5)); }

void easuDirectSet(inout vec2 dir, inout float len, float weight,
                   float n, float w, float c, float e, float s) {
    vec2 grad = vec2(e - w, s - n);
    vec2 span = max(abs(vec2(e, s) - c), abs(c - vec2(w, n)));
    vec2 a = min(abs(grad) / max(span, vec2(1e-8)), vec2(1.0));
    dir += grad * weight;
    len += dot(a, a) * weight;
}

vec4 easuDirectTap(vec2 delta, mat2 kernel, float lob, float limit, vec3 color) {
    vec2 v = kernel * delta;
    float d2 = min(dot(v, v), limit);
    float a = lob * d2 - 1.0;
    float b = 0.4 * d2 - 1.0;
    return vec4(color, 1.0) * (a * a * (1.5625 * b * b - 0.5625));
}

vec3 easuDirect(vec2 uv, vec2 lower, vec2 upper, vec2 texSize, mat4 texMat, bool wrapX) {
    vec2 lo = lower * texSize;
    vec2 hi = upper * texSize;
    vec2 p = uv * texSize - 0.5;
    vec2 q = floor(p) + 0.5;
    vec2 t = fract(p);
    vec3 f = easuDirectLoad(q,              lo, hi, texSize, texMat, wrapX);
    vec3 g = easuDirectLoad(q + vec2(1, 0), lo, hi, texSize, texMat, wrapX);
    vec3 j = easuDirectLoad(q + vec2(0, 1), lo, hi, texSize, texMat, wrapX);
    vec3 k = easuDirectLoad(q + vec2(1, 1), lo, hi, texSize, texMat, wrapX);
    vec3 min4 = min(min(f, g), min(j, k)), max4 = max(max(f, g), max(j, k));
    if (all(equal(min4, max4))) return min4;
    vec3 b = easuDirectLoad(q + vec2( 0, -1), lo, hi, texSize, texMat, wrapX);
    vec3 c = easuDirectLoad(q + vec2( 1, -1), lo, hi, texSize, texMat, wrapX);
    vec3 e = easuDirectLoad(q + vec2(-1,  0), lo, hi, texSize, texMat, wrapX);
    vec3 h = easuDirectLoad(q + vec2( 2,  0), lo, hi, texSize, texMat, wrapX);
    vec3 i = easuDirectLoad(q + vec2(-1,  1), lo, hi, texSize, texMat, wrapX);
    vec3 l = easuDirectLoad(q + vec2( 2,  1), lo, hi, texSize, texMat, wrapX);
    vec3 n = easuDirectLoad(q + vec2( 0,  2), lo, hi, texSize, texMat, wrapX);
    vec3 o = easuDirectLoad(q + vec2( 1,  2), lo, hi, texSize, texMat, wrapX);

    vec2 dir = vec2(0.0);
    float len = 0.0;
    easuDirectSet(dir, len, (1.0 - t.x) * (1.0 - t.y), easuDirectL(b), easuDirectL(e), easuDirectL(f), easuDirectL(g), easuDirectL(j));
    easuDirectSet(dir, len,        t.x  * (1.0 - t.y), easuDirectL(c), easuDirectL(f), easuDirectL(g), easuDirectL(h), easuDirectL(k));
    easuDirectSet(dir, len, (1.0 - t.x) *        t.y,  easuDirectL(f), easuDirectL(i), easuDirectL(j), easuDirectL(k), easuDirectL(n));
    easuDirectSet(dir, len,        t.x  *        t.y,  easuDirectL(g), easuDirectL(j), easuDirectL(k), easuDirectL(l), easuDirectL(o));
    float d = dot(dir, dir);
    dir = d < 1.0 / 32768.0 ? vec2(1.0, 0.0) : dir * inversesqrt(d);
    len = len * len * 0.25;
    float stretch = 1.0 / max(abs(dir.x), abs(dir.y));
    vec2 scale = mix(vec2(1.0), vec2(stretch, 0.5), len);
    mat2 kernel = mat2(vec2(dir.x, -dir.y) * scale, dir.yx * scale);
    float lob = mix(0.5, 0.21, len), limit = 1.0 / lob;
    vec4 sum = easuDirectTap(vec2( 0, -1) - t, kernel, lob, limit, b);
    sum += easuDirectTap(vec2( 1, -1) - t, kernel, lob, limit, c);
    sum += easuDirectTap(vec2(-1,  0) - t, kernel, lob, limit, e);
    sum += easuDirectTap(vec2( 0,  0) - t, kernel, lob, limit, f);
    sum += easuDirectTap(vec2( 1,  0) - t, kernel, lob, limit, g);
    sum += easuDirectTap(vec2( 2,  0) - t, kernel, lob, limit, h);
    sum += easuDirectTap(vec2(-1,  1) - t, kernel, lob, limit, i);
    sum += easuDirectTap(vec2( 0,  1) - t, kernel, lob, limit, j);
    sum += easuDirectTap(vec2( 1,  1) - t, kernel, lob, limit, k);
    sum += easuDirectTap(vec2( 2,  1) - t, kernel, lob, limit, l);
    sum += easuDirectTap(vec2( 0,  2) - t, kernel, lob, limit, n);
    sum += easuDirectTap(vec2( 1,  2) - t, kernel, lob, limit, o);
    return clamp(sum.rgb / sum.a, min4, max4);
}
)GLSL";

} // namespace ph
