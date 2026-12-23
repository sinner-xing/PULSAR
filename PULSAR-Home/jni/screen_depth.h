#pragma once
#include <condition_variable>
#include <thread>
#include <mutex>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include "zip_depth.h"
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
in vec2 vUv;
out vec4 color;
void main() {
    vec2 uv = clamp((vUv - 0.5) / uScale + 0.5, 0.0, 1.0);
    uv = uCrop.xy + uv * uCrop.zw;
    color = texture(uSource, (uMatrix * vec4(uv.x, 1.0-uv.y, 0.0, 1.0)).xy);
}
)GLSL";

class ScreenDepth {
public:
    struct Timing {
        uint64_t seq = 0;
        int64_t captureNs = 0, readyNs = 0, startNs = 0, doneNs = 0, uploadNs = 0;
    } last;
private:
    GLuint program = 0, fbo = 0, color = 0, pbo = 0;
    GLsync fence = nullptr;
    GLint matrixLoc, cropLoc, scaleLoc;
    int slot = -1, backend = 0;
    SpatialWindow source;
    Timing captured, pending, completed;
    std::thread worker;
    std::mutex mu;
    std::condition_variable wake;
    bool stop = false, queued = false;
    uint64_t generation = 0;
    std::vector<uint8_t> pixels, result;
    int failure = 0;

    void run(AAssetManager* assets) {
        uint64_t current = 0;
        int loadedMode = 0;
        std::unique_ptr<ZipDepth> model;
        std::vector<uint8_t> frame, map;
        std::unique_lock<std::mutex> lock(mu);
        for (;;) {
            wake.wait(lock, [&]{ return stop || current != generation || queued; });
            if (stop) return;
            if (current != generation) {
                current = generation;
                const int mode = backend;
                lock.unlock();
                int error = 0;
                // ZipDepth always receives 384x224. A different crop or source
                // invalidates temporal history, not the compiled MNN session.
                if (mode == loadedMode && model) {
                    model->resetHistory();
                } else if (mode) {
                    model = std::make_unique<ZipDepth>();
                    error = model->open(assets, mode);
                    if (error) model.reset();
                    loadedMode = error ? 0 : mode;
                } else {
                    model.reset();
                    loadedMode = 0;
                }
                lock.lock();
                if (generation == current && error) {
                    failure = error;
                    queued = false;
                }
                continue;
            }
            DepthRegion region(source.aspect);
            frame.swap(pixels);
            Timing timing = pending;
            queued = false;
            lock.unlock();
            timing.startNs = ExternalPoseState::monotonicNowNs();
            bool ok = model->infer(frame.data(), region, map);
            timing.doneNs = ExternalPoseState::monotonicNowNs();
            lock.lock();
            if (current != generation) continue;
            if (ok) {
                result.swap(map);
                completed = timing;
            } else {
                failure = -3;
                queued = false;
            }
        }
    }

    bool initGl() {
        program = linkProgram(kWarpVertShader, kDepthCapture);
        GLint ok = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (!ok) return false;
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "uSource"), 2);
        matrixLoc = glGetUniformLocation(program, "uMatrix");
        cropLoc = glGetUniformLocation(program, "uCrop");
        scaleLoc = glGetUniformLocation(program, "uScale");
        glActiveTexture(GL_TEXTURE4);
        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, depthW, depthH);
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
        glBufferData(GL_PIXEL_PACK_BUFFER, 4*depthN, nullptr, GL_STREAM_READ);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        return glGetError() == GL_NO_ERROR;
    }

    bool readFrame() {
        GLenum wait = glClientWaitSync(fence, 0, 0);
        if (wait == GL_TIMEOUT_EXPIRED) return true;
        glDeleteSync(fence);
        fence = nullptr;
        if (wait == GL_WAIT_FAILED) return false;
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        auto* data = static_cast<uint8_t*>(glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, 4*depthN, GL_MAP_READ_BIT));
        if (data) pixels.assign(data, data+4*depthN);
        bool ok = data && glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        if (!ok) return false;
        // The worker owns its swapped-out input. Replace only the waiting
        // frame, never append frames behind a slow OpenCL dispatch.
        pending = captured;
        pending.readyNs = ExternalPoseState::monotonicNowNs();
        queued = true;
        wake.notify_one();
        return true;
    }

    bool capture(const float* matrix, GLuint vao) {
        DepthRegion r(source.aspect);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, depthW, depthH);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_BLEND);
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, source.oesTexId);
        glUniformMatrix4fv(matrixLoc, 1, GL_FALSE, matrix);
        glUniform4f(cropLoc, source.cropOffX, source.cropOffY, source.cropScaleX, source.cropScaleY);
        glUniform2f(scaleLoc, r.scaleX(), r.scaleY());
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
    AAssetManager* assets = nullptr;

    // EGL owner only. One fenced readback and one replaceable worker input.
    void update(int mode, int primary, const SpatialWindow& w, const float* matrix, uint64_t seq, GLuint vao) {
        if (!depthEligible(primary, w.stereoMode)) mode = 0;
        if (!mode && !backend) return;
        std::unique_lock<std::mutex> lock(mu);
        if (mode != backend || primary != slot || w.aspect != source.aspect ||
            w.sourceRevision != source.sourceRevision ||
            w.texW != source.texW || w.texH != source.texH ||
            w.cropScaleX != source.cropScaleX || w.cropScaleY != source.cropScaleY ||
            w.cropOffX != source.cropOffX || w.cropOffY != source.cropOffY) {
            backend = mode;
            slot = primary;
            source = w;
            ++generation;
            if (fence) glDeleteSync(fence);
            fence = nullptr;
            captured = last = {};
            queued = false;
            result.clear();
            failure = 0;
            status = mode ? 1 : 0;
            if (!worker.joinable() && mode) worker = std::thread(&ScreenDepth::run, this, assets);
            wake.notify_one();
        }
        if (!mode || status < 0) return;
        if (failure) { status = failure; return; }
        if (!program && !initGl()) {
            glDeleteProgram(program);
            glDeleteBuffers(1, &pbo);
            glDeleteFramebuffers(1, &fbo);
            glDeleteTextures(1, &color);
            glDeleteTextures(1, &texture);
            texture = program = fbo = color = pbo = 0;
            status = -4;
            return;
        }
        if (!result.empty()) {
            glActiveTexture(GL_TEXTURE4);
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, depthW, depthH, GL_RED, GL_UNSIGNED_BYTE, result.data());
            result.clear();
            if (glGetError() != GL_NO_ERROR) { status = -4; return; }
            last = completed;
            last.uploadNs = ExternalPoseState::monotonicNowNs();
            status = 2;
        }
        if (fence && !readFrame()) { status = -4; return; }
        // Let inference start while GL submits the next readback.
        lock.unlock();
        if (!fence && seq != captured.seq) {
            captured = {seq, ExternalPoseState::monotonicNowNs()};
            if (!capture(matrix, vao)) { status = -4; return; }
        }
    }

    void release() {
        if (worker.joinable()) {
            {
                std::lock_guard<std::mutex> lock(mu);
                stop = true;
                wake.notify_one();
            }
            worker.join();
        }
        // releaseEgl destroys the owning GL context immediately after this call.
        stop = queued = false;
        result.clear();
        fence = nullptr;
        texture = program = fbo = color = pbo = 0;
        status = backend = 0;
    }
};
} // namespace ph
