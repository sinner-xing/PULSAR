#pragma once
#include <android/asset_manager.h>
#include <android/log.h>
#include <memory>
#include <string>
#include <vector>
#include <MNN/Interpreter.hpp>
#include <MNN/Tensor.hpp>
#include "screen_depth_map.h"

namespace ph {
// All MNN calls (including destruction) stay on the inference thread.
class ZipDepth {
    MNN::Interpreter* net = nullptr;
    MNN::Session* session = nullptr;
    MNN::Tensor *input = nullptr, *output = nullptr;
    MNN::Tensor *hostInput = nullptr, *hostOutput = nullptr;
    std::vector<float> rgbModel, rgbClean, raw;
    PictureBars bars;
    DepthSize size;
    std::string cachePath;
public:
    ScreenDepthMap filter;
    explicit ZipDepth(DepthSize dims) : size(dims), filter(dims) {}
    void resetHistory() {
        bars.reset();
        filter.reset();
    }

    ~ZipDepth() {
        if (hostInput) MNN::Tensor::destroy(hostInput);
        if (hostOutput) MNN::Tensor::destroy(hostOutput);
        if (net) MNN::Interpreter::destroy(net);
    }

    int open(AAssetManager* assets, int mode, const std::string& cacheDir = {}) {
        if (mode != 1 && mode != 2) return -2;
        const int depthW = size.w, depthH = size.h, depthN = size.pixels();
        std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
            AAssetManager_open(assets, mode == 1 ? "depth_cpu.mnn" : "depth_compat.mnn", AASSET_MODE_BUFFER), AAsset_close);
        if (!model || !AAsset_getBuffer(model.get())) return -1;
        const void* buf = AAsset_getBuffer(model.get());
        const size_t len = static_cast<size_t>(AAsset_getLength(model.get()));
        net = MNN::Interpreter::createFromBuffer(buf, len);
        if (!net) return -1;

        // Cache compiled OpenCL kernels across restarts for fast GPU startup
        if (mode == 2 && !cacheDir.empty()) {
            cachePath = cacheDir + "/mnn_zipdepth_fp16_cl_v1.cache";
            net->setCacheFile(cachePath.c_str());
        } else {
            cachePath.clear();
        }

        MNN::ScheduleConfig config;
        MNN::BackendConfig options;
        options.precision = MNN::BackendConfig::Precision_Low;
        options.power = MNN::BackendConfig::Power_High;
        config.backendConfig = &options;
        config.type = mode == 1 ? MNN_FORWARD_CPU : MNN_FORWARD_OPENCL;
        config.backupType = config.type;
        if (mode == 1) config.numThread = 2;
        else config.mode = MNN_GPU_TUNING_FAST;
        session = net->createSession(config);
        int backends[2] = {-1, -1};
        if (!session || !net->getSessionInfo(session, MNN::Interpreter::BACKENDS, backends)
            || (backends[0] != config.type &&
                !(config.type == MNN_FORWARD_CPU && backends[0] == MNN_FORWARD_CPU_EXTENSION))) {
            __android_log_print(ANDROID_LOG_ERROR, "PulsarHome", "Depth backend requested=%d actual=%d",
                                int(config.type), backends[0]);
            return -2;
        }
        if (!cachePath.empty()) {
            net->updateCacheFile(session);
        }
        input = net->getSessionInput(session, "src");
        output = net->getSessionOutput(session, "depth");
        const std::vector<int> inShape{1, 3, depthH, depthW}, outShape{1, 1, depthH, depthW};
        if (!input || !output || input->getType().code != halide_type_float || output->getType().code != halide_type_float
            || input->getType().bits != 32 || output->getType().bits != 32 || input->shape() != inShape || output->shape() != outShape) return -1;
        rgbModel.resize(3 * depthN);
        rgbClean.resize(3 * depthN);
        raw.resize(depthN);
        hostInput = MNN::Tensor::create<float>(inShape, rgbModel.data(), MNN::Tensor::CAFFE);
        hostOutput = MNN::Tensor::create<float>(outShape, raw.data(), MNN::Tensor::CAFFE);
        if (!hostInput || !hostOutput) return -1;
        __android_log_print(ANDROID_LOG_INFO, "PulsarHome",
                            "ZipDepth backend=%d (0/13 CPU, 3 OpenCL) %dx%d cache=%s",
                            backends[0], depthW, depthH, cachePath.empty() ? "none" : cachePath.c_str());
        return 0;
    }

    // Runs burned-in black-bar fill, ZipDepth inference, and shot-aware temporal stabilization.
    // Produces unmodified float near[depthN] and uint8 luma[depthN] (for Layered Fill / DepthMotion).
    bool inferStabilized(const uint8_t* pixels, DepthRegion& region, int frameStep,
                         std::vector<float>& outNear, std::vector<uint8_t>& outLuma) {
        const int depthN = size.pixels();
        outLuma.resize(depthN);
        for (int i = 0; i < depthN; ++i) {
            const uint8_t r8 = pixels[i * 4], g8 = pixels[i * 4 + 1], b8 = pixels[i * 4 + 2];
            rgbClean[i] = r8 * (1.f / 255.f);
            rgbClean[i + depthN] = g8 * (1.f / 255.f);
            rgbClean[i + 2 * depthN] = b8 * (1.f / 255.f);
            outLuma[i] = uint8_t((77 * r8 + 150 * g8 + 29 * b8 + 128) >> 8);
        }
        std::memcpy(rgbModel.data(), rgbClean.data(), rgbClean.size() * sizeof(float));
        // Fill burned-in letterbox/pillarbox bars only in rgbModel (stabilizer uses rgbClean + contentRect)
        const auto contentRect = bars.apply(rgbModel.data(), region);
        region.trim = {contentRect[0] - region.x, region.x + region.cw() - contentRect[0] - contentRect[2]};
        if (!input->copyFromHostTensor(hostInput)) return false;
        if (net->runSession(session) != MNN::NO_ERROR) return false;
        if (!output->copyToHostTensor(hostOutput)) return false;
        return filter.stabilize(raw, rgbClean.data(), contentRect, frameStep, outNear);
    }
};
} // namespace ph
