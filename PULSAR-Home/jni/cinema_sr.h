#pragma once

#ifdef __ANDROID__
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/log.h>
#endif
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

#include "cv10_optics.h"
#include "fsr1.h"
#ifdef __ANDROID__
#include "screen_depth.h"
#endif
#include "spatial_window.h"

#if defined(__has_include)
#if __has_include("fsrcnnx_passes.h")
#include "fsrcnnx_passes.h"
#endif
#endif

#ifndef PULSAR_HAS_FSRCNNX
#define PULSAR_HAS_FSRCNNX 0
#endif

namespace ph {

enum CinemaSrKind : int {
    CINEMA_SR_NONE       = 0,
    CINEMA_SR_FSRCNNX_2X = 1, // Two-stage FP16 FSRCNNX 8-0-4-1
    CINEMA_SR_CLARITY_1X = 2, // Eye-isolated 1x multi-scale deblur/clarity (Full-SBS/OU or 60fps)
};

struct CinemaSrPlan {
    bool active = false;
    CinemaSrKind kind = CINEMA_SR_NONE;
    int srcW = 0, srcH = 0;
    int outW = 0, outH = 0;
    int scaleX = 1, scaleY = 1;
    int cols = 1, rows = 1;
};

// Pure C++ planner for planar Cinema big-screen AI enhancement (strictly slot == 1, non-sphere).
// - Half-SBS 1080p (960x1080/eye, <=35fps) -> FP16 FSRCNNX 2x1 (2-VSync pipelined) -> 3840x1080 Full-SBS
// - Half-OU  1080p (1920x540/eye, <=35fps) -> FP16 FSRCNNX 1x2 (2-VSync pipelined) -> 1920x2160 Full-OU
// - 720p 3D / 2.39:1 Half-SBS / <=1080p 2D  -> FP16 FSRCNNX 2x2 (up to 3840x2160)
// - Full-SBS 3840x1080 / Full-OU 1920x2160 / >35fps 3D -> Eye-isolated 1x perceptual deblur + clarity
inline CinemaSrPlan planCinemaSr(int slot, int stereoMode, int texW, int texH,
                                 float cropScaleX, float cropScaleY, float videoFps = 24.0f) {
    CinemaSrPlan p{};
    if (slot != 1 || isSphereStereoMode(stereoMode)) return p;
    if (texW <= 0 || texH <= 0 || cropScaleX <= 0.0f || cropScaleY <= 0.0f) return p;

    const int cols = isSbsStereoMode(stereoMode) ? 2 : 1;
    const int rows = isOuStereoMode(stereoMode) ? 2 : 1;
    int sw = static_cast<int>(std::lround(texW * cropScaleX));
    int sh = static_cast<int>(std::lround(texH * cropScaleY));
    sw = (sw / cols) * cols;
    sh = (sh / rows) * rows;
    if (sw < 320 || sh < 240) return p;

    const int eyeW = sw / cols;
    const int eyeH = sh / rows;

    // 1. 2-VSync pipelined FP16 FSRCNNX 8-0-4-1 CNN for <= 2560x1440 & <= 35fps movies
    if (videoFps <= 35.0f && int64_t(sw) * sh <= 2560LL * 1440LL) {
        int sx = 1, sy = 1;
        if (cols == 2 && rows == 1) {
            if (sw * 2 <= 4096) {
                sx = 2;
                sy = (eyeH < 900 && sh * 2 <= 4096) ? 2 : 1;
            }
        } else if (rows == 2 && cols == 1) {
            if (sh * 2 <= 4096) {
                sy = 2;
                sx = (eyeW < 1600 && sw * 2 <= 4096) ? 2 : 1;
            }
        } else {
            if (sw * 2 <= 4096 && sh * 2 <= 4096 && int64_t(sw * 2) * (sh * 2) <= 3840LL * 2160LL) {
                sx = 2;
                sy = 2;
            }
        }
        if (sx > 1 || sy > 1) {
            p.active = true;
            p.kind = CINEMA_SR_FSRCNNX_2X;
            p.srcW = sw;
            p.srcH = sh;
            p.scaleX = sx;
            p.scaleY = sy;
            p.outW = sw * sx;
            p.outH = sh * sy;
            p.cols = cols;
            p.rows = rows;
            return p;
        }
    }

    // 2. Full-SBS (3840x1080) / Full-OU (1920x2160) / 60fps planar 3D Cinema:
    //    Eye-isolated 1x multi-scale deblur & local clarity
    if ((cols > 1 || rows > 1 || videoFps > 35.0f) && sw <= 4096 && sh <= 4096 && int64_t(sw) * sh <= 4096LL * 2160LL) {
        p.active = true;
        p.kind = CINEMA_SR_CLARITY_1X;
        p.srcW = sw;
        p.srcH = sh;
        p.scaleX = 1;
        p.scaleY = 1;
        p.outW = sw;
        p.outH = sh;
        p.cols = cols;
        p.rows = rows;
    }
    return p;
}

#ifdef __ANDROID__
#define SR_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "PulsarHome", __VA_ARGS__)
#define SR_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PulsarHome", __VA_ARGS__)

// Eye-isolated 1x multi-scale deblur & local clarity shader for Full-SBS / Full-OU / 60fps 3D.
static constexpr const char* kCinemaClarity1x = R"GLSL(#version 300 es
precision mediump float;
precision mediump sampler2D;
uniform highp sampler2D uSrc;
uniform highp ivec2 uGrid;
out vec4 fragColor;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec3 loadEye(highp ivec2 q, highp ivec2 lo, highp ivec2 hi) {
    return texelFetch(uSrc, clamp(q, lo, hi), 0).rgb;
}

void main() {
    highp ivec2 sz = textureSize(uSrc, 0);
    highp ivec2 p = ivec2(gl_FragCoord.xy);
    highp ivec2 cellSz = sz / uGrid;
    highp ivec2 cell = min(p / max(cellSz, ivec2(1)), uGrid - ivec2(1));
    highp ivec2 lo = cell * cellSz;
    highp ivec2 hi = (cell + ivec2(1)) * cellSz - ivec2(1);

    vec3 c   = loadEye(p, lo, hi);
    float yC = luma(c);
    float yN = luma(loadEye(p + ivec2( 0,-1), lo, hi));
    float yS = luma(loadEye(p + ivec2( 0, 1), lo, hi));
    float yW = luma(loadEye(p + ivec2(-1, 0), lo, hi));
    float yE = luma(loadEye(p + ivec2( 1, 0), lo, hi));
    float yNW = luma(loadEye(p + ivec2(-1,-1), lo, hi));
    float yNE = luma(loadEye(p + ivec2( 1,-1), lo, hi));
    float ySW = luma(loadEye(p + ivec2(-1, 1), lo, hi));
    float ySE = luma(loadEye(p + ivec2( 1, 1), lo, hi));
    float yN2 = luma(loadEye(p + ivec2( 0,-2), lo, hi));
    float yS2 = luma(loadEye(p + ivec2( 0, 2), lo, hi));
    float yW2 = luma(loadEye(p + ivec2(-2, 0), lo, hi));
    float yE2 = luma(loadEye(p + ivec2( 2, 0), lo, hi));

    float yMin = min(yC, min(min(yN, yS), min(yW, yE)));
    float yMax = max(yC, max(max(yN, yS), max(yW, yE)));
    float span = yMax - yMin;

    // Gate out flat-area compression noise and periodic moire while restoring compressed detail
    float noiseGate = smoothstep(4.0 / 255.0, 14.0 / 255.0, span);
    float blurFine = (4.0*yC + 2.0*(yN+yS+yW+yE) + (yNW+yNE+ySW+ySE)) * (1.0 / 16.0);
    float blurWide = (blurFine * 0.5) + 0.125 * (yN2 + yS2 + yW2 + yE2);

    float fineDetail = (yC - blurFine) * 0.72;
    float midDetail  = (yC - blurWide) * 0.34;
    float headroom = min(yMin, 1.0 - yMax);
    float cap = min(0.095, max(0.025, headroom * 0.65));
    float delta = clamp((fineDetail + midDetail) * noiseGate, -cap, cap);
    delta = clamp(delta, yMin - yC, yMax - yC);
    fragColor = vec4(clamp(c + vec3(delta), 0.0, 1.0), 1.0);
}
)GLSL";

#if PULSAR_HAS_FSRCNNX
// Phase-aligned FSRCNNX 8-0-4-1 luma with eye-clamped Catmull-Rom chroma.
// FSRCNNX subpixel layout: [TL=x, BL=y, TR=z, BR=w] (index = subIdx.x * 2 + subIdx.y).
static constexpr const char* kFsrcnnxCombine = R"GLSL(#version 300 es
precision mediump float;
precision mediump sampler2D;
uniform highp sampler2D uSrc;
uniform highp sampler2D uSub;
uniform highp ivec2 uGrid;
uniform highp ivec2 uScale;
out vec4 fragColor;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec3 fetchEye(highp ivec2 q, highp ivec2 lo, highp ivec2 hi) {
    return texelFetch(uSrc, clamp(q, lo, hi), 0).rgb;
}

// Deringed 1D Catmull-Rom (4 taps) along an upscaled axis for crisp 4:2:0 Half-SBS/OU chroma
vec3 sampleCatmullX(highp vec2 pos, highp ivec2 lo, highp ivec2 hi) {
    highp float x = pos.x - 0.5;
    highp int ix = int(floor(x));
    float t = float(x - floor(x));
    highp int iy = clamp(int(floor(pos.y)), lo.y, hi.y);
    vec3 p0 = fetchEye(ivec2(ix - 1, iy), lo, hi);
    vec3 p1 = fetchEye(ivec2(ix,     iy), lo, hi);
    vec3 p2 = fetchEye(ivec2(ix + 1, iy), lo, hi);
    vec3 p3 = fetchEye(ivec2(ix + 2, iy), lo, hi);
    float t2 = t * t;
    float t3 = t2 * t;
    vec3 c = 0.5 * ((2.0 * p1) + (-p0 + p2) * t + (2.0*p0 - 5.0*p1 + 4.0*p2 - p3) * t2
                  + (-p0 + 3.0*p1 - 3.0*p2 + p3) * t3);
    return clamp(c, min(p1, p2), max(p1, p2));
}

vec3 sampleCatmullY(highp vec2 pos, highp ivec2 lo, highp ivec2 hi) {
    highp float y = pos.y - 0.5;
    highp int iy = int(floor(y));
    float t = float(y - floor(y));
    highp int ix = clamp(int(floor(pos.x)), lo.x, hi.x);
    vec3 p0 = fetchEye(ivec2(ix, iy - 1), lo, hi);
    vec3 p1 = fetchEye(ivec2(ix, iy    ), lo, hi);
    vec3 p2 = fetchEye(ivec2(ix, iy + 1), lo, hi);
    vec3 p3 = fetchEye(ivec2(ix, iy + 2), lo, hi);
    float t2 = t * t;
    float t3 = t2 * t;
    vec3 c = 0.5 * ((2.0 * p1) + (-p0 + p2) * t + (2.0*p0 - 5.0*p1 + 4.0*p2 - p3) * t2
                  + (-p0 + 3.0*p1 - 3.0*p2 + p3) * t3);
    return clamp(c, min(p1, p2), max(p1, p2));
}

void main() {
    highp ivec2 srcSzI = textureSize(uSrc, 0);
    highp vec2 srcSz = vec2(srcSzI);
    highp ivec2 op = ivec2(gl_FragCoord.xy);
    highp ivec2 sp = min(op / uScale, srcSzI - ivec2(1));
    highp ivec2 subIdx = op - sp * uScale;

    highp ivec2 cellSzI = srcSzI / uGrid;
    highp ivec2 cell = min(sp / max(cellSzI, ivec2(1)), uGrid - ivec2(1));
    highp ivec2 loI = cell * cellSzI;
    highp ivec2 hiI = (cell + ivec2(1)) * cellSzI - ivec2(1);

    vec4 sub = texelFetch(uSub, sp, 0);
    float ySr;
    if (uScale.x == 2 && uScale.y == 2) {
        ySr = sub[subIdx.x * 2 + subIdx.y];
    } else if (uScale.x == 2) {
        // Half-SBS 2x1: exact horizontal subpixel (TL+BL for left, TR+BR for right)
        ySr = (subIdx.x == 0) ? 0.5 * (sub.x + sub.y) : 0.5 * (sub.z + sub.w);
    } else {
        // Half-OU 1x2: exact vertical subpixel (TL+TR for top, BL+BR for bottom)
        ySr = (subIdx.y == 0) ? 0.5 * (sub.x + sub.z) : 0.5 * (sub.y + sub.w);
    }

    highp vec2 pos = gl_FragCoord.xy / vec2(uScale);
    vec3 rgbBase;
    if (uScale.x == 2 && uScale.y == 1) {
        rgbBase = sampleCatmullX(pos, loI, hiI);
    } else if (uScale.x == 1 && uScale.y == 2) {
        rgbBase = sampleCatmullY(pos, loI, hiI);
    } else {
        highp vec2 uv = clamp(pos, vec2(loI) + 0.5, vec2(hiI) + 0.5) / srcSz;
        rgbBase = texture(uSrc, uv).rgb;
    }

    float yBase = luma(rgbBase);
    float yC = luma(fetchEye(sp, loI, hiI));
    float yL = luma(fetchEye(sp + ivec2(-1, 0), loI, hiI));
    float yR = luma(fetchEye(sp + ivec2( 1, 0), loI, hiI));
    float yU = luma(fetchEye(sp + ivec2( 0,-1), loI, hiI));
    float yD = luma(fetchEye(sp + ivec2( 0, 1), loI, hiI));
    float yMin = min(yC, min(min(yL, yR), min(yU, yD)));
    float yMax = max(yC, max(max(yL, yR), max(yU, yD)));
    if (uScale.x != uScale.y) {
        // Keep the predicted difference along the missing axis. Centre the
        // two phases on the source luma so the intact axis keeps its detail.
        ySr += yC - dot(sub, vec4(0.25));
        float a = uScale.x == 2 ? yL : yU;
        float b = uScale.x == 2 ? yR : yD;
        yMin = min(yC, min(a, b));
        yMax = max(yC, max(a, b));
    }
    // Limit ringing on high-contrast edges. Leave sharpening to the final pass.
    float y = mix(ySr, clamp(ySr, yMin, yMax), smoothstep(0.25, 0.5, yMax - yMin));
    fragColor = vec4(clamp(rgbBase + vec3(y - yBase), 0.0, 1.0), 1.0);
}
)GLSL";
#endif

// 2-VSync double-buffered FP16 FSRCNNX 8-0-4-1 + 1x Clarity engine for planar Cinema big screen.
// Reuse the front buffer until the new frame and its mip levels are ready.
class CinemaAiSr {
    struct Tex {
        GLuint id = 0;
        int w = 0, h = 0, levels = 0;
        GLenum fmt = 0;
        void clear() {
            if (id) glDeleteTextures(1, &id);
            *this = {};
        }
        bool ensure(int width, int height, GLenum format, int maxLevel = 0, float maxAniso = 1.0f) {
            const int lvls = maxLevel + 1;
            if (id && w == width && h == height && levels == lvls && fmt == format) return true;
            clear();
            while (glGetError() != GL_NO_ERROR) {}
            glGenTextures(1, &id);
            glBindTexture(GL_TEXTURE_2D, id);
            glTexStorage2D(GL_TEXTURE_2D, lvls, format, width, height);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, maxLevel);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER,
                            maxLevel > 0 ? GL_LINEAR_MIPMAP_LINEAR : GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            if (maxAniso > 1.0f && maxLevel > 0) {
                glTexParameterf(GL_TEXTURE_2D, 0x84FE /* GL_TEXTURE_MAX_ANISOTROPY_EXT */, maxAniso);
            }
            GLenum err = glGetError();
            if (err != GL_NO_ERROR) {
                SR_LOGE("CinemaAiSr Tex::ensure(%dx%d fmt=%#x lvls=%d) GL err=%#x",
                        width, height, format, lvls, err);
                clear();
                return false;
            }
            w = width;
            h = height;
            levels = lvls;
            fmt = format;
            return true;
        }
    };

    GLuint fbo = 0, mipScratchFbo = 0, mipScratchTex = 0;
    int mipScratchW = 0, mipScratchH = 0;
    GLuint pBlit = 0, pClarity1x = 0, pMipDown = 0;
    GLuint pFeat = 0, pMap[4] = {}, pRes = 0, pSub = 0, pCombine = 0;
    GLint uBlitMat = -1, uBlitCrop = -1, uBlitGap = -1;
    GLint uClarityGrid = -1;
    GLint uFeatGrid = -1, uMapGrid[4] = {-1, -1, -1, -1}, uSubGrid = -1;
    GLint uCombGrid = -1, uCombScale = -1;
    GLint uMipSrcSize = -1, uMipSrcLevel = -1, uMipGrid = -1;

    Tex srcColor, feat[2], ping[2], pong[2], outTex[2];
    int frontIdx = 0;
    bool frontValid = false;
    int pendingStage = 0; // 0 = idle, 1 = Stage 0 finished for inFlightFrame; Stage 1 runs next VSync
    uint64_t inFlightFrame = 0;
    uint64_t completedFrame = 0;

    GLuint timer = 0;
    bool measuring = false;
    int slowSlices = 0;
    bool overloaded = false;
    float lastSliceMs = 0.0f;
    int sliceLogCountdown = 12;
    bool compiledBase = false;
    bool compiledCnn = false;
    bool failedBase = false;
    bool failedCnn = false;

    int cachedSlot = -1;
    int cachedTexW = 0, cachedTexH = 0, cachedStereo = -1;
    float cachedCropX = 0, cachedCropY = 0, cachedScaleX = 0, cachedScaleY = 0, cachedGapX = 0, cachedGapY = 0;
    bool cachedMipped = false;
    CinemaSrPlan cachedPlan{};
    CinemaSrKind loggedKind = CINEMA_SR_NONE;
    int loggedOutW = 0, loggedOutH = 0;

    static bool linkChecked(GLuint& prog, const char* frag, const char* tag) {
        prog = linkProgram(kWarpVertShader, frag);
        if (!prog) {
            SR_LOGE("CinemaAiSr program %s returned 0", tag);
            return false;
        }
        GLint ok = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &ok);
        if (!ok) {
            char buf[512]{};
            glGetProgramInfoLog(prog, sizeof(buf) - 1, nullptr, buf);
            SR_LOGE("CinemaAiSr program %s link failed: %s", tag, buf);
            glDeleteProgram(prog);
            prog = 0;
            return false;
        }
        return true;
    }

    static void bindTex(int unit, GLuint id) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, id);
    }

    bool bindSingle(GLuint texId, int w, int h, int level = 0) {
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texId, level);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, 0, 0);
        const GLenum buf = GL_COLOR_ATTACHMENT0;
        glDrawBuffers(1, &buf);
        glViewport(0, 0, w, h);
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            SR_LOGE("CinemaAiSr bindSingle(%dx%d) incomplete: %#x", w, h, st);
            return false;
        }
        return true;
    }

    bool bindMrt2(GLuint t0, GLuint t1, int w, int h) {
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t0, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, t1, 0);
        const GLenum bufs[2] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1};
        glDrawBuffers(2, bufs);
        glViewport(0, 0, w, h);
        GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (st != GL_FRAMEBUFFER_COMPLETE) {
            SR_LOGE("CinemaAiSr bindMrt2(%dx%d) incomplete: %#x", w, h, st);
            return false;
        }
        return true;
    }

    bool beginTimer() {
        if (!timer) return false;
        if (measuring) {
            GLuint available = 0;
            glGetQueryObjectuiv(timer, GL_QUERY_RESULT_AVAILABLE, &available);
            if (!available) return false;
            GLint disjoint = 0;
            GLuint ns = 0;
            glGetIntegerv(GL_GPU_DISJOINT_EXT, &disjoint);
            glGetQueryObjectuiv(timer, GL_QUERY_RESULT, &ns);
            if (!disjoint && ns > 0) {
                lastSliceMs = ns / 1e6f;
                if (sliceLogCountdown > 0 && --sliceLogCountdown == 0) {
                    SR_LOGI("CinemaAiSr GPU slice=%.2fms (%s %dx%d->%dx%d)",
                            lastSliceMs,
                            cachedPlan.kind == CINEMA_SR_FSRCNNX_2X ? "FSRCNNX_FP16_2VSync" : "Clarity1x",
                            cachedPlan.srcW, cachedPlan.srcH, cachedPlan.outW, cachedPlan.outH);
                }
                // Guard 90Hz VSync budget (11.1ms): if a single slice exceeds 9.5ms for 45 slices, fall back
                slowSlices = (ns > 9500000u) ? (slowSlices + 1) : 0;
                if (slowSlices >= 45) {
                    overloaded = true;
                    SR_LOGE("CinemaAiSr slice overloaded (%.2fms) -> fallback", lastSliceMs);
                }
            }
        }
        glBeginQuery(GL_TIME_ELAPSED_EXT, timer);
        measuring = true;
        return true;
    }

    bool ensureBasePrograms() {
        if (compiledBase) return !failedBase;
        compiledBase = true;
        static const char* kBlitHdr =
            "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\n"
            "precision highp float;\n";
        std::string blitSrc = std::string(kBlitHdr) + kDirectMipBlit;
        std::string mipDownSrc = std::string("#version 300 es\nprecision highp float;\n") + kDirectMipDown;
        if (!linkChecked(pBlit, blitSrc.c_str(), "blit") ||
            !linkChecked(pClarity1x, kCinemaClarity1x, "clarity1x") ||
            !linkChecked(pMipDown, mipDownSrc.c_str(), "mipDown")) {
            failedBase = true;
            return false;
        }
        glUseProgram(pBlit);
        glUniform1i(glGetUniformLocation(pBlit, "uTex"), 2);
        uBlitMat = glGetUniformLocation(pBlit, "uTexMat");
        uBlitCrop = glGetUniformLocation(pBlit, "uCrop");
        uBlitGap = glGetUniformLocation(pBlit, "uEyeGap");

        glUseProgram(pClarity1x);
        glUniform1i(glGetUniformLocation(pClarity1x, "uSrc"), 0);
        uClarityGrid = glGetUniformLocation(pClarity1x, "uGrid");

        glUseProgram(pMipDown);
        glUniform1i(glGetUniformLocation(pMipDown, "uSrc"), 0);
        uMipSrcSize = glGetUniformLocation(pMipDown, "uSrcSize");
        uMipSrcLevel = glGetUniformLocation(pMipDown, "uSrcLevel");
        uMipGrid = glGetUniformLocation(pMipDown, "uGrid");

        glGenFramebuffers(1, &fbo);
        glGenFramebuffers(1, &mipScratchFbo);
        glGenTextures(1, &mipScratchTex);
        glBindTexture(GL_TEXTURE_2D, mipScratchTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

        const char* exts = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
        if (exts && std::strstr(exts, "GL_EXT_disjoint_timer_query")) {
            glGenQueries(1, &timer);
        }
        return true;
    }

    bool ensureCnnPrograms() {
#if !PULSAR_HAS_FSRCNNX
        return false;
#else
        if (compiledCnn) return !failedCnn;
        compiledCnn = true;
        if (!linkChecked(pFeat, kFsrcnnxFeat, "fsrcnnx_feat") ||
            !linkChecked(pMap[0], kFsrcnnxMap1, "fsrcnnx_map1") ||
            !linkChecked(pMap[1], kFsrcnnxMap2, "fsrcnnx_map2") ||
            !linkChecked(pMap[2], kFsrcnnxMap3, "fsrcnnx_map3") ||
            !linkChecked(pMap[3], kFsrcnnxMap4, "fsrcnnx_map4") ||
            !linkChecked(pRes, kFsrcnnxRes, "fsrcnnx_res") ||
            !linkChecked(pSub, kFsrcnnxSub, "fsrcnnx_sub") ||
            !linkChecked(pCombine, kFsrcnnxCombine, "fsrcnnx_combine")) {
            failedCnn = true;
            return false;
        }
        glUseProgram(pFeat);
        glUniform1i(glGetUniformLocation(pFeat, "t0"), 0);
        uFeatGrid = glGetUniformLocation(pFeat, "uGrid");

        for (int i = 0; i < 4; ++i) {
            glUseProgram(pMap[i]);
            glUniform1i(glGetUniformLocation(pMap[i], "t0"), 0);
            glUniform1i(glGetUniformLocation(pMap[i], "t1"), 1);
            uMapGrid[i] = glGetUniformLocation(pMap[i], "uGrid");
        }
        glUseProgram(pRes);
        glUniform1i(glGetUniformLocation(pRes, "t0"), 0);
        glUniform1i(glGetUniformLocation(pRes, "t1"), 1);
        glUniform1i(glGetUniformLocation(pRes, "t2"), 2);
        glUniform1i(glGetUniformLocation(pRes, "t3"), 3);

        glUseProgram(pSub);
        glUniform1i(glGetUniformLocation(pSub, "t0"), 0);
        glUniform1i(glGetUniformLocation(pSub, "t1"), 1);
        uSubGrid = glGetUniformLocation(pSub, "uGrid");

        glUseProgram(pCombine);
        glUniform1i(glGetUniformLocation(pCombine, "uSrc"), 0);
        glUniform1i(glGetUniformLocation(pCombine, "uSub"), 1);
        uCombGrid = glGetUniformLocation(pCombine, "uGrid");
        uCombScale = glGetUniformLocation(pCombine, "uScale");
        SR_LOGI("CinemaAiSr FSRCNNX 8-0-4-1 FP16 2-VSync programs compiled cleanly");
        return true;
#endif
    }

    void freeCnnScratch() {
        for (auto& t : feat) t.clear();
        for (auto& t : ping) t.clear();
        for (auto& t : pong) t.clear();
    }

    bool buildMips(GLuint texId, const CinemaSrPlan& plan, int wantMaxLevel) {
        if (wantMaxLevel <= 0) return true;
        bindTex(0, texId);
        if (plan.cols == 1 && plan.rows == 1) {
            glGenerateMipmap(GL_TEXTURE_2D);
            return true;
        }
        glUseProgram(pMipDown);
        glUniform2f(uMipGrid, static_cast<float>(plan.cols), static_cast<float>(plan.rows));
        for (int lvl = 1; lvl <= wantMaxLevel; ++lvl) {
            const int sW = std::max(1, plan.outW >> (lvl - 1));
            const int sH = std::max(1, plan.outH >> (lvl - 1));
            const int dW = std::max(1, plan.outW >> lvl);
            const int dH = std::max(1, plan.outH >> lvl);
            glBindFramebuffer(GL_FRAMEBUFFER, mipScratchFbo);
            glViewport(0, 0, dW, dH);
            glUniform2f(uMipSrcSize, static_cast<float>(sW), static_cast<float>(sH));
            glUniform1i(uMipSrcLevel, lvl - 1);
            glDrawArrays(GL_TRIANGLES, 0, 3);

            glBindFramebuffer(GL_READ_FRAMEBUFFER, mipScratchFbo);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                                   GL_TEXTURE_2D, texId, lvl);
            glBlitFramebuffer(0, 0, dW, dH, 0, 0, dW, dH, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        }
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                               GL_TEXTURE_2D, texId, 0);
        return true;
    }

    bool runFsrcnnxStage0(const SpatialWindow& w, const float* matrix, const CinemaSrPlan& plan) {
#if !PULSAR_HAS_FSRCNNX
        (void)w; (void)matrix; (void)plan; return false;
#else
        // Pass 0: Blit cropped OES video frame into clean RGBA8 srcColor
        if (!bindSingle(srcColor.id, plan.srcW, plan.srcH)) return false;
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, w.oesTexId);
        glUseProgram(pBlit);
        glUniformMatrix4fv(uBlitMat, 1, GL_FALSE, matrix);
        glUniform4f(uBlitCrop, w.cropOffX, w.cropOffY, w.cropScaleX, w.cropScaleY);
        glUniform2f(uBlitGap, w.eyeGapX, w.eyeGapY);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 1: 5x5 Feature extraction (MRT -> feat[0..1])
        if (!bindMrt2(feat[0].id, feat[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pFeat);
        glUniform2i(uFeatGrid, plan.cols, plan.rows);
        bindTex(0, srcColor.id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 2: Map1 (feat -> ping)
        if (!bindMrt2(ping[0].id, ping[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pMap[0]);
        glUniform2i(uMapGrid[0], plan.cols, plan.rows);
        bindTex(0, feat[0].id);
        bindTex(1, feat[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 3: Map2 (ping -> pong)
        if (!bindMrt2(pong[0].id, pong[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pMap[1]);
        glUniform2i(uMapGrid[1], plan.cols, plan.rows);
        bindTex(0, ping[0].id);
        bindTex(1, ping[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        return true;
#endif
    }

    bool runFsrcnnxStage1(GLuint dstOutTex, const CinemaSrPlan& plan, bool wantMip, int wantMaxLevel) {
#if !PULSAR_HAS_FSRCNNX
        (void)dstOutTex; (void)plan; (void)wantMip; (void)wantMaxLevel; return false;
#else
        // Pass 4: Map3 (pong -> ping)
        if (!bindMrt2(ping[0].id, ping[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pMap[2]);
        glUniform2i(uMapGrid[2], plan.cols, plan.rows);
        bindTex(0, pong[0].id);
        bindTex(1, pong[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 5: Map4 (ping -> pong)
        if (!bindMrt2(pong[0].id, pong[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pMap[3]);
        glUniform2i(uMapGrid[3], plan.cols, plan.rows);
        bindTex(0, ping[0].id);
        bindTex(1, ping[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 6: Sub-band residual + skip from feat (pong + feat -> ping)
        if (!bindMrt2(ping[0].id, ping[1].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pRes);
        bindTex(0, pong[0].id);
        bindTex(1, pong[1].id);
        bindTex(2, feat[0].id);
        bindTex(3, feat[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 7: Sub-pixel conv (ping -> pong[0])
        if (!bindSingle(pong[0].id, plan.srcW, plan.srcH)) return false;
        glUseProgram(pSub);
        glUniform2i(uSubGrid, plan.cols, plan.rows);
        bindTex(0, ping[0].id);
        bindTex(1, ping[1].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 8: Phase-aligned combine + eye-clamped Catmull-Rom chroma -> dstOutTex level 0
        if (!bindSingle(dstOutTex, plan.outW, plan.outH, 0)) return false;
        glUseProgram(pCombine);
        glUniform2i(uCombGrid, plan.cols, plan.rows);
        glUniform2i(uCombScale, plan.scaleX, plan.scaleY);
        bindTex(0, srcColor.id);
        bindTex(1, pong[0].id);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        // Pass 9: Seam-isolated linear-light mipmaps
        if (wantMip && wantMaxLevel > 0) {
            buildMips(dstOutTex, plan, wantMaxLevel);
        }
        return true;
#endif
    }

public:
    bool isOverloaded() const { return overloaded; }
    float sliceGpuMs() const { return lastSliceMs; }
    GLuint outputTex() const { return frontValid ? outTex[frontIdx].id : 0; }
    EasuSize outputSize() const { return frontValid ? EasuSize{outTex[frontIdx].w, outTex[frontIdx].h} : EasuSize{0, 0}; }

    std::string statusLine() const {
        if (!frontValid || cachedPlan.kind == CINEMA_SR_NONE) return "";
        char buf[112];
        std::snprintf(buf, sizeof(buf), "CinemaAiSr=%s %dx%d->%dx%d grid=%dx%d slice=%.2fms%s",
                      cachedPlan.kind == CINEMA_SR_FSRCNNX_2X ? "FSRCNNX_FP16_2VSync" : "Clarity1x",
                      cachedPlan.srcW, cachedPlan.srcH, cachedPlan.outW, cachedPlan.outH,
                      cachedPlan.cols, cachedPlan.rows, lastSliceMs,
                      overloaded ? " OVERLOAD" : "");
        return buf;
    }

    void clear() {
        auto delProg = [](GLuint& p) { if (p) { glDeleteProgram(p); p = 0; } };
        delProg(pBlit);
        delProg(pClarity1x);
        delProg(pMipDown);
        delProg(pFeat);
        for (auto& p : pMap) delProg(p);
        delProg(pRes);
        delProg(pSub);
        delProg(pCombine);
        srcColor.clear();
        freeCnnScratch();
        outTex[0].clear();
        outTex[1].clear();
        if (mipScratchTex) glDeleteTextures(1, &mipScratchTex);
        if (mipScratchFbo) glDeleteFramebuffers(1, &mipScratchFbo);
        if (fbo) glDeleteFramebuffers(1, &fbo);
        if (timer) glDeleteQueries(1, &timer);
        *this = {};
    }

    bool run(int slot, const SpatialWindow& w, const float* matrix, uint64_t frame,
             GLuint vaoEmpty, bool wantMip, float maxAniso, float videoFps,
             int& outDirect2dMode, GLuint& outColorTex, EasuSize& outSz) {
        if (failedBase || overloaded) return false;
        CinemaSrPlan plan = planCinemaSr(slot, w.stereoMode, w.texW, w.texH, w.cropScaleX, w.cropScaleY, videoFps);
        if (!plan.active) return false;
        if (!ensureBasePrograms()) return false;

        if (plan.kind == CINEMA_SR_FSRCNNX_2X && (failedCnn || !ensureCnnPrograms())) {
            plan.kind = CINEMA_SR_CLARITY_1X;
            plan.scaleX = 1;
            plan.scaleY = 1;
            plan.outW = plan.srcW;
            plan.outH = plan.srcH;
        }

        int wantMaxLevel = 0;
        if (wantMip) {
            int mw = plan.outW, mh = plan.outH;
            while (wantMaxLevel < 4 && (mw > plan.cols * 2 || mh > plan.rows * 2)) {
                mw = std::max(1, mw >> 1);
                mh = std::max(1, mh >> 1);
                wantMaxLevel++;
            }
        }

        const bool configChanged =
            !frontValid ||
            cachedSlot != slot || cachedTexW != w.texW || cachedTexH != w.texH ||
            cachedStereo != w.stereoMode ||
            cachedCropX != w.cropOffX || cachedCropY != w.cropOffY ||
            cachedScaleX != w.cropScaleX || cachedScaleY != w.cropScaleY ||
            cachedGapX != w.eyeGapX || cachedGapY != w.eyeGapY ||
            cachedPlan.kind != plan.kind ||
            cachedPlan.outW != plan.outW || cachedPlan.outH != plan.outH ||
            cachedPlan.scaleX != plan.scaleX || cachedPlan.scaleY != plan.scaleY ||
            outTex[frontIdx].levels != wantMaxLevel + 1 ||
            (wantMip && !cachedMipped);

        // Idle head-turn VSync: 0.00 ms GPU cost!
        if (!configChanged && pendingStage == 0 && frame == completedFrame) {
            outDirect2dMode = (wantMip && wantMaxLevel > 0) ? 2 : 3;
            outColorTex = outTex[frontIdx].id;
            outSz = {outTex[frontIdx].w, outTex[frontIdx].h};
            return true;
        }

        while (glGetError() != GL_NO_ERROR) {}

        const bool needDoubleBuf = (plan.kind == CINEMA_SR_FSRCNNX_2X);
        if (!srcColor.ensure(plan.srcW, plan.srcH, GL_RGBA8) ||
            !outTex[0].ensure(plan.outW, plan.outH, GL_RGBA8, wantMaxLevel, maxAniso) ||
            (needDoubleBuf && !outTex[1].ensure(plan.outW, plan.outH, GL_RGBA8, wantMaxLevel, maxAniso))) {
            failedBase = true;
            return false;
        }
        if (!needDoubleBuf) outTex[1].clear();

        if (plan.kind == CINEMA_SR_FSRCNNX_2X) {
            if (!feat[0].ensure(plan.srcW, plan.srcH, GL_RGBA16F) ||
                !feat[1].ensure(plan.srcW, plan.srcH, GL_RGBA16F) ||
                !ping[0].ensure(plan.srcW, plan.srcH, GL_RGBA16F) ||
                !ping[1].ensure(plan.srcW, plan.srcH, GL_RGBA16F) ||
                !pong[0].ensure(plan.srcW, plan.srcH, GL_RGBA16F) ||
                !pong[1].ensure(plan.srcW, plan.srcH, GL_RGBA16F)) {
                freeCnnScratch();
                failedCnn = true;
                return false;
            }
        } else {
            freeCnnScratch();
        }

        if (wantMaxLevel > 0 && (plan.cols > 1 || plan.rows > 1) &&
            (mipScratchW != plan.outW / 2 || mipScratchH != plan.outH / 2)) {
            mipScratchW = plan.outW / 2;
            mipScratchH = plan.outH / 2;
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, mipScratchTex);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, mipScratchW, mipScratchH, 0,
                         GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
            glBindFramebuffer(GL_FRAMEBUFFER, mipScratchFbo);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, mipScratchTex, 0);
        }

        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glBindVertexArray(vaoEmpty);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);

        const bool timed = beginTimer();
        bool ok = true;
        bool mipped = wantMip && wantMaxLevel > 0;

        if (plan.kind == CINEMA_SR_FSRCNNX_2X) {
            if (configChanged) {
                // First frame after switch/resize: complete both stages so output is immediately valid
                pendingStage = 0;
                frontIdx = 0;
                ok = runFsrcnnxStage0(w, matrix, plan) &&
                     runFsrcnnxStage1(outTex[0].id, plan, wantMip, wantMaxLevel);
                if (ok) {
                    frontValid = true;
                    completedFrame = frame;
                }
            } else if (pendingStage == 1) {
                // VSync 2 of 2: finish Stage 1 into back buffer and atomically flip frontIdx!
                const int backIdx = 1 - frontIdx;
                ok = runFsrcnnxStage1(outTex[backIdx].id, plan, wantMip, wantMaxLevel);
                if (ok) {
                    frontIdx = backIdx;
                    completedFrame = inFlightFrame;
                    pendingStage = 0;
                }
            } else {
                // VSync 1 of 2: run Stage 0 only (~2ms), keep presenting outTex[frontIdx] at locked 90Hz!
                ok = runFsrcnnxStage0(w, matrix, plan);
                if (ok) {
                    inFlightFrame = frame;
                    pendingStage = 1;
                }
            }
        } else {
            // Fast single-pass 1x Clarity (< 1ms)
            pendingStage = 0;
            frontIdx = 0;
            ok = bindSingle(srcColor.id, plan.srcW, plan.srcH);
            if (ok) {
                glActiveTexture(GL_TEXTURE2);
                glBindTexture(GL_TEXTURE_EXTERNAL_OES, w.oesTexId);
                glUseProgram(pBlit);
                glUniformMatrix4fv(uBlitMat, 1, GL_FALSE, matrix);
                glUniform4f(uBlitCrop, w.cropOffX, w.cropOffY, w.cropScaleX, w.cropScaleY);
                glUniform2f(uBlitGap, w.eyeGapX, w.eyeGapY);
                glDrawArrays(GL_TRIANGLES, 0, 3);
            }
            if (ok) {
                ok = bindSingle(outTex[0].id, plan.outW, plan.outH, 0);
                if (ok) {
                    glUseProgram(pClarity1x);
                    glUniform2i(uClarityGrid, plan.cols, plan.rows);
                    bindTex(0, srcColor.id);
                    glDrawArrays(GL_TRIANGLES, 0, 3);
                }
            }
            if (ok && wantMip && wantMaxLevel > 0) {
                buildMips(outTex[0].id, plan, wantMaxLevel);
            }
            if (ok) {
                frontValid = true;
                completedFrame = frame;
            }
        }

        if (timed) glEndQuery(GL_TIME_ELAPSED_EXT);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glActiveTexture(GL_TEXTURE0);

        GLenum err = glGetError();
        if (!ok || err != GL_NO_ERROR) {
            SR_LOGE("CinemaAiSr draw failed (kind=%d ok=%d glErr=%#x %dx%d->%dx%d)",
                    int(plan.kind), ok ? 1 : 0, err, plan.srcW, plan.srcH, plan.outW, plan.outH);
            if (plan.kind == CINEMA_SR_FSRCNNX_2X) {
                freeCnnScratch();
                failedCnn = true;
            } else {
                failedBase = true;
            }
            pendingStage = 0;
            return false;
        }

        if (loggedKind != plan.kind || loggedOutW != plan.outW || loggedOutH != plan.outH) {
            loggedKind = plan.kind;
            loggedOutW = plan.outW;
            loggedOutH = plan.outH;
            sliceLogCountdown = 12;
            SR_LOGI("CinemaAiSr active: %s %dx%d -> %dx%d (grid=%dx%d, scale=%dx%d, mip=%d)",
                    plan.kind == CINEMA_SR_FSRCNNX_2X ? "FSRCNNX_FP16_2VSync" : "Clarity1x",
                    plan.srcW, plan.srcH, plan.outW, plan.outH,
                    plan.cols, plan.rows, plan.scaleX, plan.scaleY, mipped ? wantMaxLevel : 0);
        }

        cachedSlot = slot;
        cachedTexW = w.texW;
        cachedTexH = w.texH;
        cachedStereo = w.stereoMode;
        cachedCropX = w.cropOffX;
        cachedCropY = w.cropOffY;
        cachedScaleX = w.cropScaleX;
        cachedScaleY = w.cropScaleY;
        cachedGapX = w.eyeGapX; cachedGapY = w.eyeGapY;
        cachedMipped = mipped;
        cachedPlan = plan;

        outDirect2dMode = mipped ? 2 : 3;
        outColorTex = outTex[frontIdx].id;
        outSz = {outTex[frontIdx].w, outTex[frontIdx].h};
        return true;
    }
};
#undef SR_LOGI
#undef SR_LOGE
#endif // __ANDROID__

} // namespace ph
