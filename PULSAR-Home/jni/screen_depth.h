#pragma once
#include <condition_variable>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include "zip_depth.h"
#include "video_policy.h"
#include "external_pose_state.h"

namespace ph {
static GLuint linkProgram(const char*, const char*);

static constexpr const char* kDepthCapture = R"GLSL(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uSource;
uniform mat4 uMatrix;
uniform vec4 uCrop;
uniform vec2 uScale;
uniform vec2 uHalfPixel;
uniform int uBoxGuide;
in vec2 vUv;
out vec4 color;
vec3 sourceRgb(vec2 p) {
    vec2 uv = uCrop.xy + p * uCrop.zw;
    return texture(uSource, (uMatrix * vec4(uv.x, 1.0-uv.y, 0.0, 1.0)).xy).rgb;
}
void main() {
    vec2 uv = clamp((vUv - 0.5) / uScale + 0.5, 0.0, 1.0);
    // Preserve the model's centre RGB. Only run a 2x2 bilinear box guide (5 taps vs 17)
    // when Steady Edges is active; otherwise single-tap OES matches legacy capture cost.
    vec3 center = sourceRgb(uv);
    float guide = dot(center, vec3(.2126,.7152,.0722));
    if (uBoxGuide != 0) {
        vec2 stepUv = vec2(dFdx(vUv.x),dFdy(vUv.y)) / uScale;
        vec2 q = 0.25 * stepUv;
        vec3 sum = sourceRgb(clamp(uv + vec2(-q.x, -q.y), uHalfPixel, 1.0 - uHalfPixel))
                 + sourceRgb(clamp(uv + vec2( q.x, -q.y), uHalfPixel, 1.0 - uHalfPixel))
                 + sourceRgb(clamp(uv + vec2(-q.x,  q.y), uHalfPixel, 1.0 - uHalfPixel))
                 + sourceRgb(clamp(uv + vec2( q.x,  q.y), uHalfPixel, 1.0 - uHalfPixel));
        guide = dot(sum * 0.25, vec3(.2126,.7152,.0722));
    }
    color = vec4(center, guide);
}
)GLSL";

class ScreenDepth {
public:
    struct Timing {
        uint64_t seq = 0, reference = 0;
        bool cut = false;
        int64_t sourceNs = 0, captureNs = 0, readyNs = 0, startNs = 0, doneNs = 0, uploadNs = 0;
    } last;
private:
    GLuint program = 0, fbo = 0, color = 0, pbo = 0;
    GLsync fence = nullptr;
    GLint matrixLoc = -1, cropLoc = -1, scaleLoc = -1, halfPixelLoc = -1, boxGuideLoc = -1;
    int slot = -1, backend = 0;
    DepthSize size{};
    int64_t lastInputNs = 0;
    Timing deferred;
    Timing interpTime;
    SpatialWindow source;
    DepthConfig activeCfg;
    Timing captured, pending, completed;
    bool cutPending = false;
    DepthHold hold;
    std::thread worker, interpWorker;
    std::mutex mu;
    std::condition_variable wake, interpWake;
    bool stop = false, queued = false, interpQueued = false;
    uint64_t generation = 0;
    uint64_t lastInferredSeq = 0;
    std::vector<uint8_t> pixels, readback, resultRgba8;
    // Reference frame for interpolation + instant post-process rebuild on parameter change
    std::vector<float> refNear, latestNear;
    std::vector<uint8_t> refLuma, latestLuma, interpLuma;

    std::vector<uint8_t> latestGuide, interpGuide;
    std::array<int,2> refTrim{}, latestTrim{};

    static void readGuide(const std::vector<uint8_t>& rgba, std::vector<uint8_t>& guide) {
        guide.resize(rgba.size()/4);
        for (size_t i = 0; i < guide.size(); ++i) guide[i] = rgba[4*i+3];
    }

    bool hasRef = false, hasLatestNear = false;
    int failure = 0;
    std::unique_ptr<ScreenDepthMap> postProcessor;

    void run(AAssetManager* assets, std::string cacheDirCopy) {
        uint64_t current = 0;
        int loadedMode = 0;
        bool warmed = false;
        std::unique_ptr<ZipDepth> model;
        std::vector<uint8_t> frame, luma, guide, rgba8;
        std::vector<float> nearMap;
        std::unique_lock<std::mutex> lock(mu);
        for (;;) {
            wake.wait(lock, [&]{ return stop || current != generation || queued; });
            if (stop) return;
            if (current != generation) {
                current = generation;
                const int mode = backend;
                lock.unlock();
                int error = 0;
                if (mode == loadedMode && model) {
                    model->resetHistory();
                } else if (mode) {
                    model = std::make_unique<ZipDepth>(depthSize(mode));
                    error = model->open(assets, mode, cacheDirCopy);
                    if (error) model.reset();
                    loadedMode = error ? 0 : mode;
                    warmed = false;
                } else {
                    model.reset();
                    loadedMode = 0;
                    warmed = false;
                }
                lock.lock();
                if (generation == current && error) {
                    failure = error;
                    queued = false;
                }
                continue;
            }
            DepthRegion region(source, size);
            DepthConfig cfgSnap = activeCfg;
            frame.swap(pixels);
            Timing timing = pending;
            const int step = (lastInferredSeq > 0 && timing.seq > lastInferredSeq)
                ? int(std::min<uint64_t>(1000, timing.seq - lastInferredSeq)) : 1;
            queued = false;
            lock.unlock();

            timing.startNs = ExternalPoseState::monotonicNowNs();
            bool ok = model && model->inferStabilized(frame.data(), region, step, nearMap, luma);
            if (ok) {
                readGuide(frame,guide);
                timing.reference = timing.seq;
                timing.cut = model->filter.cut();
                model->filter.buildOutputRgba8(nearMap, luma.data(), guide.data(), region, cfgSnap, rgba8);
            }
            timing.doneNs = ExternalPoseState::monotonicNowNs();

            lock.lock();
            if (current != generation) continue;
            if (ok) {
                lastInferredSeq = timing.seq;
                refNear = nearMap;
                refLuma = luma;
                refTrim = region.trim;
                hasRef = true;
                // Measure active single-frame pipeline latency (PBO readback + infer/stabilize/post),
                // excluding first-frame model warmup and queue wait behind an earlier frame.
                if (warmed) {
                    const int64_t readbackNs = std::max<int64_t>(0, timing.readyNs - timing.captureNs);
                    const int64_t workNs = std::max<int64_t>(0, timing.doneNs - timing.startNs);
                    hold.sample(readbackNs + workNs);
                } else {
                    warmed = true;
                }
                cutPending |= timing.cut;
                if (timing.seq < completed.seq) {
                    if (timing.cut) {
                        // A newer provisional map used a pre-cut reference. Refit
                        // the newest available picture without rewinding its colour.
                        if (!interpQueued) {
                            interpTime = completed;
                            interpLuma = latestLuma;
                            interpGuide = latestGuide;
                            interpQueued = true;
                            interpWake.notify_one();
                        }
                        hasLatestNear = false;
                        resultRgba8.clear();
                    }
                    continue;
                }
                if (!cfgSnap.postEquals(activeCfg)) {
                    model->filter.buildOutputRgba8(nearMap, luma.data(), guide.data(), region, activeCfg, rgba8);
                }
                latestNear = std::move(nearMap);
                latestLuma = std::move(luma);
                latestGuide.swap(guide);
                latestTrim = region.trim;
                hasLatestNear = true;
                resultRgba8.swap(rgba8);
                completed = timing;
            } else {
                failure = -3;
                queued = false;
            }
        }
    }

    // Lightweight background worker for Depth Interpolation (Follow motion / Fit outlines / Blend)
    // Runs between ZipDepth outputs whenever a newer video frame arrives while ZipDepth is busy.
    bool staleInterpolation(uint64_t seq) const {
        // A cut can invalidate an already presented provisional map.
        return seq <= lastInferredSeq || seq < completed.seq || (seq == completed.seq && hasLatestNear);
    }

    void runInterp() {
        std::unique_ptr<DepthMotion> motion;
        std::unique_ptr<DepthRefit> refit;
        std::unique_ptr<ScreenDepthMap> localPost;
        std::vector<uint8_t> curLuma, baseLuma, curGuide, rgba8;
        std::vector<float> baseNear, movedNear, finalNear;
        uint64_t lastRefGen = 0;
        uint64_t lastRefSeq = 0;
        std::unique_lock<std::mutex> lock(mu);
        for (;;) {
            interpWake.wait(lock, [&]{ return stop || interpQueued; });
            if (stop) return;
            interpQueued = false;
            const uint64_t gen = generation;
            const DepthConfig cfgSnap = activeCfg;
            if (!hasRef || cfgSnap.interpMode == DEPTH_INTERP_OFF || cfgSnap.mode == 0) continue;
            curLuma.swap(interpLuma);
            curGuide.swap(interpGuide);
            Timing timing = interpTime;
            if (staleInterpolation(timing.seq)) continue;
            const DepthSize dims = size;
            const int depthN = dims.pixels();
            const bool refChanged = (gen != lastRefGen || lastInferredSeq != lastRefSeq);
            baseNear = refNear;
            baseLuma = refLuma;
            const uint64_t refSeqSnap = lastInferredSeq;
            DepthRegion region(source, dims);
            region.trim = refTrim;
            lock.unlock();

            timing.startNs = ExternalPoseState::monotonicNowNs();
            timing.reference = refSeqSnap;
            if (gen != lastRefGen) {
                motion = std::make_unique<DepthMotion>(dims.w, dims.h);
                refit = std::make_unique<DepthRefit>(dims.w, dims.h, DepthRefit::Pass::Motion);
                localPost = std::make_unique<ScreenDepthMap>(dims);
            }
            if (refChanged) {
                motion->setReference(baseLuma.data());
                lastRefGen = gen;
                lastRefSeq = refSeqSnap;
            }
            finalNear.resize(depthN);
            bool ok = true;
            if (cfgSnap.interpMode == DEPTH_INTERP_MOTION) {
                float resid = motion->move(curLuma.data(), baseNear.data(), finalNear.data());
                if (resid > 24.f) ok = false; // Likely scene cut: wait for ZipDepth
            } else if (cfgSnap.interpMode == DEPTH_INTERP_EDGE) {
                refit->apply(baseNear.data(), baseLuma.data(), curLuma.data(), finalNear.data());
            } else { // DEPTH_INTERP_BLEND: motion warp followed by guided outline refit
                movedNear.resize(depthN);
                float resid = motion->move(curLuma.data(), baseNear.data(), movedNear.data());
                if (resid > 24.f) {
                    ok = false;
                } else {
                    refit->apply(movedNear.data(), curLuma.data(), curLuma.data(), finalNear.data());
                }
            }
            if (ok) {
                localPost->buildOutputRgba8(finalNear, curLuma.data(), curGuide.data(), region, cfgSnap, rgba8);
            }

            lock.lock();
            if (!ok || gen != generation || refSeqSnap != lastInferredSeq ||
                staleInterpolation(timing.seq) || cfgSnap.interpMode != activeCfg.interpMode ||
                !cfgSnap.postEquals(activeCfg)) continue;
            timing.doneNs = ExternalPoseState::monotonicNowNs();
            completed = timing;
            latestNear.swap(finalNear);
            latestLuma.swap(curLuma);
            latestGuide.swap(curGuide);
            latestTrim = region.trim;
            hasLatestNear = true;
            resultRgba8.swap(rgba8);
        }
    }

    void freeGl() {
        if (fence) glDeleteSync(fence);
        fence = nullptr;
        if (program) glDeleteProgram(program);
        glDeleteBuffers(1, &pbo);
        glDeleteFramebuffers(1, &fbo);
        glDeleteTextures(1, &color);
        glDeleteTextures(1, &texture);
        texture = program = fbo = color = pbo = 0;
    }

    bool initGl() {
        const int depthW = size.w, depthH = size.h, depthN = size.pixels();
        program = linkProgram(kWarpVertShader, kDepthCapture);
        GLint ok = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (!ok) return false;
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "uSource"), 2);
        matrixLoc = glGetUniformLocation(program, "uMatrix");
        cropLoc = glGetUniformLocation(program, "uCrop");
        halfPixelLoc = glGetUniformLocation(program, "uHalfPixel");
        scaleLoc = glGetUniformLocation(program, "uScale");
        boxGuideLoc = glGetUniformLocation(program, "uBoxGuide");
        glActiveTexture(GL_TEXTURE4);
        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_2D, texture);
        // GL_RGBA8: .r = Left-eye near map, .g = Right-eye near map (identical in Stretch, per-eye in Layered Fill)
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, depthW, depthH);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glGenTextures(1, &color);
        glBindTexture(GL_TEXTURE_2D, color);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, depthW, depthH);
        glGenFramebuffers(1, &fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) return false;
        glGenBuffers(1, &pbo);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, 4 * depthN, nullptr, GL_STREAM_READ);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        return glGetError() == GL_NO_ERROR;
    }

    void queueModel(const Timing& ready) {
        pending = ready;
        lastInputNs = ready.sourceNs;
        readback.swap(pixels);
        queued = true;
        wake.notify_one();
    }

    bool readFrame() {
        const int depthN = size.pixels();
        GLenum wait = glClientWaitSync(fence, 0, 0);
        if (wait == GL_TIMEOUT_EXPIRED) return true;
        glDeleteSync(fence);
        fence = nullptr;
        if (wait == GL_WAIT_FAILED) return false;
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        auto* data = static_cast<uint8_t*>(glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, 4 * depthN, GL_MAP_READ_BIT));
        if (data) readback.assign(data, data + 4 * depthN);
        bool ok = data && glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        if (!ok) return false;
        Timing ready = captured;
        ready.readyNs = ExternalPoseState::monotonicNowNs();
        // Only throttle model runs to 28 ms when interpolation is active to fill intermediate frames.
        // With interpolation OFF, let GPU/CPU infer every frame it can keep up with (matching legacy behavior).
        deferred = {};
        if (hasRef && activeCfg.interpMode != DEPTH_INTERP_OFF &&
            lastInputNs > 0 && ready.sourceNs >= lastInputNs && ready.sourceNs-lastInputNs < 28000000)
            deferred = ready;

        // Also dispatch lightweight interpolation if enabled and we already have a reference depth map
        if (hasRef && activeCfg.interpMode != DEPTH_INTERP_OFF && readback.size() == size_t(4 * depthN)) {
            interpTime = ready;
            readGuide(readback,interpGuide);
            interpLuma.resize(depthN);
            DepthMotion::lumaFromRgba(readback.data(), interpLuma.data(), depthN);
            interpQueued = true;
            interpWake.notify_one();
        }
        if (!deferred.seq) queueModel(ready);
        return true;
    }

    bool capture(const float* matrix, GLuint vao) {
        const int depthW = size.w, depthH = size.h;
        DepthRegion r(source, size);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, depthW, depthH);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, source.oesTexId);
        glUniformMatrix4fv(matrixLoc, 1, GL_FALSE, matrix);
        glUniform4f(cropLoc, source.cropOffX, source.cropOffY, source.cropScaleX, source.cropScaleY);
        glUniform2f(halfPixelLoc, .5f / r.eyeW, .5f / r.eyeH);
        glUniform2f(scaleLoc, r.scaleX(), r.scaleY());
        glUniform1i(boxGuideLoc, (activeCfg.fillMode == DEPTH_FILL_STRETCH && activeCfg.steadyEdges) ? 1 : 0);
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        glReadPixels(0, 0, depthW, depthH, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        return fence && glGetError() == GL_NO_ERROR;
    }

public:
    GLuint texture = 0;
    int status = 0;
    int64_t holdNs = 0;
    uint64_t epoch() const { return generation; }
    AAssetManager* assets = nullptr;
    std::string cacheDir;

    // EGL owner only. One fenced readback, one replaceable worker input, instant post-process rebuild.
    void update(const DepthConfig& reqCfg, int primary, const SpatialWindow& w,
                const float* matrix, uint64_t seq, GLuint vao) {
        DepthConfig cfg = reqCfg;
        if (!depthEligible(primary, w.stereoMode)) cfg.mode = 0;
        if (!cfg.mode && !backend) return;
        std::unique_lock<std::mutex> lock(mu);
        const bool postChanged = !cfg.postEquals(activeCfg);
        activeCfg = cfg;
        if (cfg.mode != backend || primary != slot || w.aspect != source.aspect ||
            w.sourceRevision != source.sourceRevision ||
            w.texW != source.texW || w.texH != source.texH ||
            w.cropScaleX != source.cropScaleX || w.cropScaleY != source.cropScaleY ||
            w.cropOffX != source.cropOffX || w.cropOffY != source.cropOffY) {
            if (backend != cfg.mode) {
                freeGl();
                size = depthSize(cfg.mode);
                postProcessor.reset();
                if (cfg.mode) postProcessor = std::make_unique<ScreenDepthMap>(size);
            }
            backend = cfg.mode;
            slot = primary;
            source = w;
            ++generation;
            if (fence) glDeleteSync(fence);
            fence = nullptr;
            captured = last = completed = {};
            cutPending = false;
            hold = {};
            lastInputNs = 0;
            deferred = {};
            lastInferredSeq = 0;
            queued = interpQueued = false;
            hasRef = hasLatestNear = false;
            resultRgba8.clear();
            failure = 0;
            status = cfg.mode ? 1 : 0;
            if (!worker.joinable() && cfg.mode) {
                worker = std::thread(&ScreenDepth::run, this, assets, cacheDir);
            }
            if (!interpWorker.joinable() && cfg.mode) {
                interpWorker = std::thread(&ScreenDepth::runInterp, this);
            }
            wake.notify_one();
        } else if (postChanged && hasLatestNear) {
            // Immediately rebuild RGBA8 from cached stabilized near map so paused frames update live!
            DepthRegion region(source, size);
            region.trim = latestTrim;
            postProcessor->buildOutputRgba8(latestNear, latestLuma.data(), latestGuide.data(),
                                          region, activeCfg, resultRgba8);
        }
        if (!cfg.mode || status < 0) return;
        if (failure) { status = failure; return; }
        holdNs = hold.limitNs();
        if (!program && !initGl()) {
            freeGl();
            status = -4;
            return;
        }
        if (cutPending && !hasLatestNear) {
            last = {};
            status = 1;
        }
        if (!resultRgba8.empty()) {
            glActiveTexture(GL_TEXTURE4);
            glBindTexture(GL_TEXTURE_2D, texture);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, size.w, size.h, GL_RGBA, GL_UNSIGNED_BYTE, resultRgba8.data());
            resultRgba8.clear();
            if (glGetError() != GL_NO_ERROR) { status = -4; return; }
            last = completed;
            last.cut = cutPending;
            cutPending = false;
            last.uploadNs = ExternalPoseState::monotonicNowNs();
            status = 2;
        }
        if (fence && !readFrame()) { status = -4; return; }
        if (deferred.seq && seq == deferred.seq &&
            ExternalPoseState::monotonicNowNs()-deferred.readyNs >= 28000000) {
            queueModel(deferred);
            deferred = {};
        }
        lock.unlock();
        if (!fence && seq != captured.seq) {
            captured = {};
            captured.seq = seq;
            captured.sourceNs = w.sourceTimeNs;
            captured.captureNs = ExternalPoseState::monotonicNowNs();
            if (!capture(matrix, vao)) { status = -4; return; }
        }
    }

    void release() {
        {
            std::lock_guard<std::mutex> lock(mu);
            stop = true;
            wake.notify_one();
            interpWake.notify_one();
        }
        if (worker.joinable()) worker.join();
        if (interpWorker.joinable()) interpWorker.join();
        stop = queued = interpQueued = hasRef = hasLatestNear = false;
        resultRgba8.clear();
        freeGl();
        postProcessor.reset();
        generation = 0;
        status = backend = 0;
    }
};
} // namespace ph
