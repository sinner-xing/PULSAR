#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include "math3d.h"
#include "spatial_window.h"

// Pure geometry & ROI planning helpers for center-viewport 2x MNN AI Super-Resolution
// (FSRCNN-small 2x / QuickSRNet-Small 2x). Kept header-only & GL-free so native_test.cpp
// and quality_bench.cpp can verify ROI sizing, border padding, and frame-identity binding.
namespace ph {

struct ViewportSrRoi {
    bool valid = false;
    int inputW = 0;       // Effective ROI width in source pixels (without conv halo)
    int inputH = 0;       // Effective ROI height in source pixels (without conv halo)
    int halo = 4;         // Extra source pixels per side for 4x 3x3 conv layers
    int scale = 2;        // Upscale factor (2x)
    float uvMinX = 0.0f;  // Effective ROI bounds in logical top-down source UV [0..1]
    float uvMinY = 0.0f;
    float uvMaxX = 0.0f;
    float uvMaxY = 0.0f;
    bool wrapX = false;   // True for 360-deg equirect longitude wrap
};

// Compute head-centered source ROI for spherical or planar magnification.
// Follows docs/局部自适应超分研究.md:
// - VR360 SBS (half horizontal density): 256x512 per eye covers ~48 deg center circle (~49% fewer MACs vs 512x512)
// - VR180 SBS / VR360 Mono / planar magnification: 384x384 (default balanced budget ~6.99 GMAC/eye)
inline ViewportSrRoi computeViewportSrRoi(const SpatialWindow& win, const Quat& headQ, int eyeIdx,
                                          int targetBudgetPx = 384) {
    ViewportSrRoi roi{};
    if (!win.visible || !win.hasFrame || win.texW <= 0 || win.texH <= 0) return roi;

    const int stereo = win.stereoMode;
    const bool isSphere = isSphereStereoMode(stereo);
    // EAC 360 & Fisheye 180 require face/circle-aware ROI; first stage supports Equirect VR180/360 & Planar.
    if (isEac360StereoMode(stereo) || isFisheye180StereoMode(stereo)) return roi;

    const int effEye = win.swapEyes ? (1 - eyeIdx) : eyeIdx;
    const float regX = isSbsStereoMode(stereo) ? 0.5f : 1.0f;
    const float regY = isOuStereoMode(stereo) ? 0.5f : 1.0f;
    const float origX = win.cropOffX + effEye * (1.0f - regX) * win.cropScaleX;
    const float origY = win.cropOffY + effEye * (1.0f - regY) * win.cropScaleY;
    const float extX = regX * win.cropScaleX;
    const float extY = regY * win.cropScaleY;

    const float eyeSrcW = win.texW * extX;
    const float eyeSrcH = win.texH * extY;
    if (eyeSrcW < 64.0f || eyeSrcH < 64.0f) return roi;

    float centerU = 0.5f;
    float centerV = 0.5f;
    int wantW = targetBudgetPx;
    int wantH = targetBudgetPx;

    if (isSphere) {
        Quat rel = (win.sphereOrientation().conj() * headQ).normalized();
        Vec3 dir = rel.rotate({0.0f, 0.0f, -1.0f}).normalized();
        float lon = std::atan2(dir.x, -dir.z);
        float lat = std::asin(std::clamp(dir.y, -1.0f, 1.0f));
        if (isHalf180StereoMode(stereo)) {
            float vFov = win.sphereVerticalFov();
            if (std::fabs(lon) > 0.5f * PI || std::fabs(lat) > 0.5f * vFov) return roi;
            centerU = std::clamp(lon / PI + 0.5f, 0.0f, 1.0f);
            centerV = std::clamp(0.5f - lat / std::max(vFov, 0.1f), 0.0f, 1.0f);
        } else {
            roi.wrapX = true;
            centerU = lon / (2.0f * PI) + 0.5f;
            centerU -= std::floor(centerU);
            centerV = std::clamp(0.5f - lat / PI, 0.0f, 1.0f);
            // VR360 SBS has 2:1 vertical-to-horizontal angular density: use rectangular ROI
            // matching equal angular diameter (~50 deg at equator) at identical MAC budget!
            if (isSbsStereoMode(stereo)) {
                wantW = (static_cast<int>(std::lround(targetBudgetPx * 0.7071f)) / 2) * 2;
                wantH = (static_cast<int>(std::lround(targetBudgetPx * 1.4142f)) / 2) * 2;
            }
        }
    }

    wantW = std::clamp(wantW, 64, static_cast<int>(eyeSrcW));
    wantH = std::clamp(wantH, 64, static_cast<int>(eyeSrcH));
    wantW = (wantW / 2) * 2;
    wantH = (wantH / 2) * 2;

    float halfU = (0.5f * wantW) / eyeSrcW;
    float halfV = (0.5f * wantH) / eyeSrcH;
    float u0 = centerU - halfU;
    float u1 = centerU + halfU;
    float v0 = centerV - halfV;
    float v1 = centerV + halfV;

    if (!roi.wrapX) {
        if (u0 < 0.0f) { u1 -= u0; u0 = 0.0f; }
        if (u1 > 1.0f) { u0 -= (u1 - 1.0f); u1 = 1.0f; }
        u0 = std::clamp(u0, 0.0f, 1.0f);
        u1 = std::clamp(u1, u0, 1.0f);
    }
    if (v0 < 0.0f) { v1 -= v0; v0 = 0.0f; }
    if (v1 > 1.0f) { v0 -= (v1 - 1.0f); v1 = 1.0f; }
    v0 = std::clamp(v0, 0.0f, 1.0f);
    v1 = std::clamp(v1, v0, 1.0f);

    roi.valid = true;
    roi.inputW = wantW;
    roi.inputH = wantH;
    roi.uvMinX = origX + u0 * extX;
    roi.uvMaxX = origX + u1 * extX;
    roi.uvMinY = origY + v0 * extY;
    roi.uvMaxY = origY + v1 * extY;
    return roi;
}

} // namespace ph

#ifdef __ANDROID__
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <android/asset_manager.h>
#include <android/log.h>
#include <MNN/Interpreter.hpp>
#include <condition_variable>
#include <fstream>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>
#include "external_pose_state.h"

namespace ph {
static GLuint linkProgram(const char*, const char*);

static constexpr const char* kAiSrCaptureFrag = R"GLSL(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uSource;
uniform mat4 uMatrix;
uniform vec4 uRoiUv;     // (minX, minY, maxX, maxY) in logical source UV (including halo)
uniform vec2 uEyeBounds; // (eyeMinX, eyeMaxX) for 360 longitude wrap
uniform int uWrapX;
in vec2 vUv;
out vec4 color;
void main() {
    vec2 uv = mix(uRoiUv.xy, uRoiUv.zw, vUv);
    if (uWrapX != 0) {
        float span = max(1e-4, uEyeBounds.y - uEyeBounds.x);
        uv.x = uEyeBounds.x + mod(uv.x - uEyeBounds.x, span);
    }
    uv = clamp(uv, vec2(0.0), vec2(1.0));
    color = texture(uSource, (uMatrix * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy);
}
)GLSL";

// Async center-viewport MNN 2x AI Super-Resolution engine (supports both 3-ch RGB QuickSRNet-Small 2x
// and 1-ch Luma FSRCNN-small 2x). Hot-loads models from /sdcard/PULSAR/models/ or APK assets/models/.
// Strictly binds each inference result to (sourceSlot, sourceRevision, sourceFrame, eye, stereoMode, roi)
// so stale frames or mismatched eyes are NEVER composited!
class ViewportAiSr {
public:
    struct Presented {
        bool ready = false;
        int slot = -1;
        unsigned int revision = 0;
        uint64_t frame = 0;
        int stereoMode = 0;
        bool lumaOnly = false;
        ViewportSrRoi roi[2]{};
    };

    GLuint texture[2] = {0, 0};
    Presented presented{};

    // Status telemetry for real-device Y700 benchmark
    int status = 0; // 0=idle/off, 1=loading, 2=active, -1=no_model, -2=init_err
    float lastInferMs = 0.0f;
    uint64_t framesSubmitted = 0;
    uint64_t framesCompleted = 0;
    uint64_t framesMatched = 0;
    std::string modelName;
    std::string backendName = "none";

    void start(AAssetManager* am) {
        assets = am;
        if (!worker.joinable()) {
            stopFlag = false;
            worker = std::thread(&ViewportAiSr::workerLoop, this);
        }
    }

    void stop() {
        {
            std::lock_guard<std::mutex> lk(mu);
            stopFlag = true;
            wake.notify_all();
        }
        if (worker.joinable()) worker.join();
        releaseGl();
    }

    void reset() {
        std::lock_guard<std::mutex> lk(mu);
        pending.valid = false;
        completed.valid = false;
        presented = {};
        if (status == 2) status = 2; // keep loaded session
    }

    // Called on GL thread before Pass 4 when upscaleMode == UPSCALE_AI_MNN.
    void update(bool enabled, int slot, const SpatialWindow& win, const float texMat[16],
                uint64_t frame, const Quat& headQ, GLuint vaoEmpty) {
        if (!enabled || slot < 0 || !win.visible || !win.hasFrame) {
            presented.ready = false;
            if (!enabled) {
                std::lock_guard<std::mutex> lk(mu);
                status = 0;
                if (!modelLoaded) requestedLoad = false; // Allow hot-swap retry after toggling back on
            }
            return;
        }
        if (!glReady && !initGl()) {
            status = -2;
            presented.ready = false;
            return;
        }
        {
            std::lock_guard<std::mutex> lk(mu);
            if (modelLoaded && status == 0) {
                status = 2;
            } else if (!requestedLoad) {
                requestedLoad = true;
                status = 1;
                wake.notify_one();
            }
        }

        // 1. Upload completed async result if available
        {
            std::lock_guard<std::mutex> lk(mu);
            if (completed.valid) {
                const int eyes = completed.eyeCount;
                for (int e = 0; e < eyes; ++e) {
                    const int outW = completed.roi[e].inputW * completed.roi[e].scale;
                    const int outH = completed.roi[e].inputH * completed.roi[e].scale;
                    if (outW > 0 && outH > 0 && !completed.outRgb[e].empty()) {
                        glActiveTexture(GL_TEXTURE6 + e);
                        glBindTexture(GL_TEXTURE_2D, texture[e]);
                        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
                        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB8, outW, outH, 0,
                                     GL_RGB, GL_UNSIGNED_BYTE, completed.outRgb[e].data());
                    }
                }
                presented.ready = true;
                presented.slot = completed.slot;
                presented.revision = completed.revision;
                presented.frame = completed.frame;
                presented.stereoMode = completed.stereoMode;
                presented.lumaOnly = completed.lumaOnly;
                presented.roi[0] = completed.roi[0];
                presented.roi[1] = (eyes > 1) ? completed.roi[1] : completed.roi[0];
                lastInferMs = completed.inferMs;
                framesCompleted++;
                completed.valid = false;
            }
        }

        // Strict frame-identity check: invalidate if source/frame/layout changed
        if (presented.ready && (presented.slot != slot || presented.revision != win.sourceRevision
                                || presented.stereoMode != win.stereoMode)) {
            presented.ready = false;
        }
        if (presented.ready && presented.frame == frame) {
            framesMatched++;
        }

        // 2. Capture new frame ROI if worker is loaded and idle
        bool canSubmit = false;
        {
            std::lock_guard<std::mutex> lk(mu);
            canSubmit = modelLoaded && !workerBusy && !pending.valid
                     && (lastSubmittedFrame != frame || lastSubmittedSlot != slot || lastSubmittedRev != win.sourceRevision);
        }
        if (!canSubmit) return;

        const bool splitStereo = isSbsStereoMode(win.stereoMode) || isOuStereoMode(win.stereoMode);
        const int eyes = splitStereo ? 2 : 1;
        ViewportSrRoi rois[2];
        for (int e = 0; e < eyes; ++e) {
            rois[e] = computeViewportSrRoi(win, headQ, e, 384);
            if (!rois[e].valid) return;
        }

        Job job{};
        job.valid = true;
        job.slot = slot;
        job.revision = win.sourceRevision;
        job.frame = frame;
        job.stereoMode = win.stereoMode;
        job.eyeCount = eyes;

        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glUseProgram(capProg);
        glUniformMatrix4fv(capMatLoc, 1, GL_FALSE, texMat);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, win.oesTexId);
        glBindVertexArray(vaoEmpty);

        const float regX = isSbsStereoMode(win.stereoMode) ? 0.5f : 1.0f;
        for (int e = 0; e < eyes; ++e) {
            const auto& r = rois[e];
            const int capW = r.inputW + 2 * r.halo;
            const int capH = r.inputH + 2 * r.halo;
            if (capW != fboW || capH != fboH) {
                glBindFramebuffer(GL_FRAMEBUFFER, capFbo);
                glBindTexture(GL_TEXTURE_2D, capTex);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, capW, capH, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, capTex, 0);
                fboW = capW;
                fboH = capH;
            } else {
                glBindFramebuffer(GL_FRAMEBUFFER, capFbo);
            }
            const float haloU = float(r.halo) / float(std::max(1, win.texW));
            const float haloV = float(r.halo) / float(std::max(1, win.texH));
            const int effEye = win.swapEyes ? (1 - e) : e;
            const float eyeMinX = win.cropOffX + effEye * (1.0f - regX) * win.cropScaleX;
            const float eyeMaxX = eyeMinX + regX * win.cropScaleX;

            glViewport(0, 0, capW, capH);
            glUniform4f(capRoiLoc, r.uvMinX - haloU, r.uvMinY - haloV, r.uvMaxX + haloU, r.uvMaxY + haloV);
            glUniform2f(capBoundsLoc, eyeMinX, eyeMaxX);
            glUniform1i(capWrapLoc, r.wrapX ? 1 : 0);
            glDrawArrays(GL_TRIANGLES, 0, 3);

            job.roi[e] = r;
            job.capW[e] = capW;
            job.capH[e] = capH;
            job.rgba[e].resize(static_cast<size_t>(capW) * static_cast<size_t>(capH) * 4u);
            glPixelStorei(GL_PACK_ALIGNMENT, 1);
            glReadPixels(0, 0, capW, capH, GL_RGBA, GL_UNSIGNED_BYTE, job.rgba[e].data());
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glBindVertexArray(0);

        {
            std::lock_guard<std::mutex> lk(mu);
            pending = std::move(job);
            lastSubmittedFrame = frame;
            lastSubmittedSlot = slot;
            lastSubmittedRev = win.sourceRevision;
            framesSubmitted++;
            wake.notify_one();
        }
    }

    std::string statusSummary() const {
        std::lock_guard<std::mutex> lk(mu);
        char buf[256];
        const char* st = (status == 2) ? "运行中" : (status == 1 ? "加载中" : (status == -1 ? "未找到模型(已回退FSR)" : (status == -2 ? "初始化失败" : "关闭")));
        std::snprintf(buf, sizeof(buf), "状态:%s | 模型:%s | 后端:%s | 推理:%.1fms | 完成:%llu/%llu",
                      st, modelName.empty() ? "无" : modelName.c_str(), backendName.c_str(),
                      lastInferMs, (unsigned long long)framesCompleted, (unsigned long long)framesSubmitted);
        return std::string(buf);
    }

private:
    struct Job {
        bool valid = false;
        int slot = -1;
        unsigned int revision = 0;
        uint64_t frame = 0;
        int stereoMode = 0;
        int eyeCount = 1;
        bool lumaOnly = false;
        float inferMs = 0.0f;
        ViewportSrRoi roi[2]{};
        int capW[2] = {0, 0};
        int capH[2] = {0, 0};
        std::vector<uint8_t> rgba[2];
        std::vector<uint8_t> outRgb[2];
    };

    AAssetManager* assets = nullptr;
    GLuint capProg = 0, capFbo = 0, capTex = 0;
    GLint capMatLoc = -1, capRoiLoc = -1, capBoundsLoc = -1, capWrapLoc = -1;
    int fboW = 0, fboH = 0;
    bool glReady = false;

    std::thread worker;
    mutable std::mutex mu;
    std::condition_variable wake;
    bool stopFlag = false;
    bool requestedLoad = false;
    bool modelLoaded = false;
    bool workerBusy = false;
    uint64_t lastSubmittedFrame = 0;
    int lastSubmittedSlot = -1;
    unsigned int lastSubmittedRev = 0;
    Job pending{};
    Job completed{};

    bool initGl() {
        capProg = linkProgram(kWarpVertShader, kAiSrCaptureFrag);
        GLint ok = 0;
        glGetProgramiv(capProg, GL_LINK_STATUS, &ok);
        if (!ok) return false;
        glUseProgram(capProg);
        glUniform1i(glGetUniformLocation(capProg, "uSource"), 2);
        capMatLoc = glGetUniformLocation(capProg, "uMatrix");
        capRoiLoc = glGetUniformLocation(capProg, "uRoiUv");
        capBoundsLoc = glGetUniformLocation(capProg, "uEyeBounds");
        capWrapLoc = glGetUniformLocation(capProg, "uWrapX");
        glGenFramebuffers(1, &capFbo);
        glGenTextures(1, &capTex);
        glBindTexture(GL_TEXTURE_2D, capTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        for (int e = 0; e < 2; ++e) {
            glGenTextures(1, &texture[e]);
            glBindTexture(GL_TEXTURE_2D, texture[e]);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        glReady = true;
        return true;
    }

    void releaseGl() {
        if (!glReady) return;
        if (capProg) { glDeleteProgram(capProg); capProg = 0; }
        if (capFbo) { glDeleteFramebuffers(1, &capFbo); capFbo = 0; }
        if (capTex) { glDeleteTextures(1, &capTex); capTex = 0; }
        for (int e = 0; e < 2; ++e) {
            if (texture[e]) { glDeleteTextures(1, &texture[e]); texture[e] = 0; }
        }
        fboW = fboH = 0;
        glReady = false;
    }

    bool loadModelBytes(std::vector<uint8_t>& outBytes, std::string& outName) {
        // 1. Hot-swap path on Y700 sdcard so QuickSRNet-Small & FSRCNN-small can be A/B swapped without rebuild!
        const char* sdPaths[] = {
            "/sdcard/PULSAR/models/sr_quicksr_x2.mnn",
            "/sdcard/PULSAR/models/sr_fsrcnn_x2.mnn",
            "/sdcard/PULSAR/models/sr_model.mnn",
        };
        for (const char* p : sdPaths) {
            std::ifstream f(p, std::ios::binary | std::ios::ate);
            if (!f.good()) continue;
            auto sz = f.tellg();
            if (sz <= 0) continue;
            outBytes.resize(static_cast<size_t>(sz));
            f.seekg(0);
            if (f.read(reinterpret_cast<char*>(outBytes.data()), sz)) {
                const char* slash = std::strrchr(p, '/');
                outName = slash ? (slash + 1) : p;
                return true;
            }
        }
        // 2. Fallback to bundled APK assets/models/
        if (assets) {
            const char* assetPaths[] = {
                "models/sr_quicksr_x2.mnn",
                "models/sr_fsrcnn_x2.mnn",
                "models/sr_model.mnn",
            };
            for (const char* ap : assetPaths) {
                AAsset* a = AAssetManager_open(assets, ap, AASSET_MODE_BUFFER);
                if (!a) continue;
                size_t sz = static_cast<size_t>(AAsset_getLength(a));
                outBytes.resize(sz);
                int got = AAsset_read(a, outBytes.data(), sz);
                AAsset_close(a);
                if (got == static_cast<int>(sz) && sz > 0) {
                    const char* slash = std::strrchr(ap, '/');
                    outName = slash ? (slash + 1) : ap;
                    return true;
                }
            }
        }
        return false;
    }

    void workerLoop() {
        std::unique_ptr<MNN::Interpreter> interp;
        MNN::Session* session = nullptr;
        MNN::Tensor* inTensor = nullptr;
        MNN::Tensor* outTensor = nullptr;
        int curInW = 0, curInH = 0;
        bool isLumaModel = false;
        bool isNhwc = false;

        std::unique_lock<std::mutex> lk(mu);
        while (!stopFlag) {
            wake.wait(lk, [&] { return stopFlag || (requestedLoad && !modelLoaded && status == 1) || pending.valid; });
            if (stopFlag) break;

            if (requestedLoad && !modelLoaded && status == 1) {
                lk.unlock();
                std::vector<uint8_t> bytes;
                std::string name;
                bool found = loadModelBytes(bytes, name);
                if (!found) {
                    lk.lock();
                    status = -1;
                    modelName.clear();
                    backendName = "none";
                    continue;
                }
                interp.reset(MNN::Interpreter::createFromBuffer(bytes.data(), bytes.size()));
                if (!interp) {
                    lk.lock();
                    status = -2;
                    continue;
                }
                MNN::ScheduleConfig cfg;
                MNN::BackendConfig bcfg;
                bcfg.precision = MNN::BackendConfig::Precision_Low;
                bcfg.power = MNN::BackendConfig::Power_High;
                cfg.type = MNN_FORWARD_OPENCL;
                cfg.backupType = MNN_FORWARD_CPU;
                cfg.numThread = 4;
                cfg.backendConfig = &bcfg;
                session = interp->createSession(cfg);
                std::string bname = "OpenCL-FP16";
                if (!session) {
                    cfg.type = MNN_FORWARD_CPU;
                    session = interp->createSession(cfg);
                    bname = "CPU-FP16";
                }
                if (!session) {
                    interp.reset();
                    lk.lock();
                    status = -2;
                    continue;
                }
                inTensor = interp->getSessionInput(session, nullptr);
                outTensor = interp->getSessionOutput(session, nullptr);
                isNhwc = (inTensor->getDimensionType() == MNN::Tensor::TENSORFLOW);
                int ch = inTensor->channel();
                isLumaModel = (ch == 1);
                lk.lock();
                modelLoaded = true;
                status = 2;
                modelName = name;
                backendName = bname;
                continue;
            }

            if (!pending.valid || !modelLoaded) continue;
            Job job = std::move(pending);
            pending.valid = false;
            workerBusy = true;
            lk.unlock();

            int64_t t0 = ExternalPoseState::monotonicNowNs();
            bool allOk = true;
            for (int e = 0; e < job.eyeCount && allOk; ++e) {
                const int w = job.capW[e];
                const int h = job.capH[e];
                const int ch = isLumaModel ? 1 : 3;
                if (w != curInW || h != curInH) {
                    if (isNhwc) interp->resizeTensor(inTensor, {1, h, w, ch});
                    else interp->resizeTensor(inTensor, {1, ch, h, w});
                    interp->resizeSession(session);
                    outTensor = interp->getSessionOutput(session, nullptr);
                    curInW = w;
                    curInH = h;
                }
                std::unique_ptr<MNN::Tensor> hostIn(MNN::Tensor::create<float>(
                    inTensor->shape(), nullptr, inTensor->getDimensionType()));
                float* dst = hostIn->host<float>();
                const uint8_t* src = job.rgba[e].data();
                const int hw = w * h;
                if (isLumaModel) {
                    for (int i = 0; i < hw; ++i) {
                        dst[i] = (0.299f * src[i * 4] + 0.587f * src[i * 4 + 1] + 0.114f * src[i * 4 + 2]) * (1.0f / 255.0f);
                    }
                } else if (isNhwc) {
                    for (int i = 0; i < hw; ++i) {
                        dst[i * 3 + 0] = src[i * 4 + 0] * (1.0f / 255.0f);
                        dst[i * 3 + 1] = src[i * 4 + 1] * (1.0f / 255.0f);
                        dst[i * 3 + 2] = src[i * 4 + 2] * (1.0f / 255.0f);
                    }
                } else {
                    for (int i = 0; i < hw; ++i) {
                        dst[i]          = src[i * 4 + 0] * (1.0f / 255.0f);
                        dst[hw + i]     = src[i * 4 + 1] * (1.0f / 255.0f);
                        dst[2 * hw + i] = src[i * 4 + 2] * (1.0f / 255.0f);
                    }
                }
                inTensor->copyFromHostTensor(hostIn.get());
                interp->runSession(session);

                std::unique_ptr<MNN::Tensor> hostOut(MNN::Tensor::create<float>(
                    outTensor->shape(), nullptr, outTensor->getDimensionType()));
                outTensor->copyToHostTensor(hostOut.get());

                const int outFullW = outTensor->width();
                const int outFullH = outTensor->height();
                const int s = job.roi[e].scale;
                const int cropOff = job.roi[e].halo * s;
                const int effW = job.roi[e].inputW * s;
                const int effH = job.roi[e].inputH * s;
                if (outFullW < cropOff + effW || outFullH < cropOff + effH) {
                    allOk = false;
                    break;
                }

                job.outRgb[e].resize(static_cast<size_t>(effW) * static_cast<size_t>(effH) * 3u);
                const float* oPtr = hostOut->host<float>();
                const bool outNhwc = (outTensor->getDimensionType() == MNN::Tensor::TENSORFLOW);
                const int oHw = outFullW * outFullH;
                auto toByte = [](float v) -> uint8_t {
                    return static_cast<uint8_t>(std::lround(std::clamp(v, 0.0f, 1.0f) * 255.0f));
                };
                for (int y = 0; y < effH; ++y) {
                    const int oy = y + cropOff;
                    const int sy = std::clamp((oy / s), 0, h - 1);
                    for (int x = 0; x < effW; ++x) {
                        const int ox = x + cropOff;
                        const int dstIdx = (y * effW + x) * 3;
                        if (isLumaModel) {
                            const float yNew = std::clamp(oPtr[oy * outFullW + ox], 0.0f, 1.0f);
                            const int sx = std::clamp((ox / s), 0, w - 1);
                            const uint8_t* sp = src + (sy * w + sx) * 4;
                            const float r0 = sp[0] * (1.0f / 255.0f);
                            const float g0 = sp[1] * (1.0f / 255.0f);
                            const float b0 = sp[2] * (1.0f / 255.0f);
                            const float yOld = 0.299f * r0 + 0.587f * g0 + 0.114f * b0;
                            const float dy = yNew - yOld;
                            job.outRgb[e][dstIdx + 0] = toByte(r0 + dy);
                            job.outRgb[e][dstIdx + 1] = toByte(g0 + dy);
                            job.outRgb[e][dstIdx + 2] = toByte(b0 + dy);
                        } else if (outNhwc) {
                            const int si = (oy * outFullW + ox) * 3;
                            job.outRgb[e][dstIdx + 0] = toByte(oPtr[si + 0]);
                            job.outRgb[e][dstIdx + 1] = toByte(oPtr[si + 1]);
                            job.outRgb[e][dstIdx + 2] = toByte(oPtr[si + 2]);
                        } else {
                            const int si = oy * outFullW + ox;
                            job.outRgb[e][dstIdx + 0] = toByte(oPtr[si]);
                            job.outRgb[e][dstIdx + 1] = toByte(oPtr[oHw + si]);
                            job.outRgb[e][dstIdx + 2] = toByte(oPtr[2 * oHw + si]);
                        }
                    }
                }
            }
            int64_t t1 = ExternalPoseState::monotonicNowNs();

            lk.lock();
            workerBusy = false;
            if (allOk) {
                job.lumaOnly = isLumaModel;
                job.inferMs = float(t1 - t0) * 1e-6f;
                completed = std::move(job);
            }
        }
        if (interp && session) interp->releaseSession(session);
    }
};

} // namespace ph
#endif
