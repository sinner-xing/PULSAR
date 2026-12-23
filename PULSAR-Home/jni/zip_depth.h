#pragma once
#include <android/asset_manager.h>
#include <android/log.h>
#include <memory>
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
    std::vector<float> rgb, raw;
    ScreenDepthMap filter;
public:
    void resetHistory() { filter.reset(); }

    ~ZipDepth() {
        if (hostInput) MNN::Tensor::destroy(hostInput);
        if (hostOutput) MNN::Tensor::destroy(hostOutput);
        if (net) MNN::Interpreter::destroy(net);
    }

    int open(AAssetManager* assets, int mode) {
        std::unique_ptr<AAsset, decltype(&AAsset_close)> model(
            AAssetManager_open(assets, "depth_compat.mnn", AASSET_MODE_BUFFER), AAsset_close);
        if (!model || !AAsset_getBuffer(model.get())) return -1;
        net = MNN::Interpreter::createFromBuffer(AAsset_getBuffer(model.get()), AAsset_getLength(model.get()));
        if (!net) return -1;

        MNN::ScheduleConfig config;
        MNN::BackendConfig options;
        options.precision = MNN::BackendConfig::Precision_Low;
        config.backendConfig = &options;
        config.type = mode == 1 ? MNN_FORWARD_CPU : MNN_FORWARD_OPENCL;
        config.backupType = config.type;
        if (mode == 1) config.numThread = 2;
        else config.mode = MNN_GPU_TUNING_FAST;
        session = net->createSession(config);
        int backends[2] = {-1,-1};
        if (!session || !net->getSessionInfo(session, MNN::Interpreter::BACKENDS, backends)
            || (backends[0] != config.type &&
                !(config.type == MNN_FORWARD_CPU && backends[0] == MNN_FORWARD_CPU_EXTENSION))) {
            __android_log_print(ANDROID_LOG_ERROR, "PulsarHome", "Depth backend requested=%d actual=%d",
                                int(config.type), backends[0]);
            return -2;
        }
        input = net->getSessionInput(session, "src");
        output = net->getSessionOutput(session, "depth");
        const std::vector<int> inShape{1, 3, depthH, depthW}, outShape{1, 1, depthH, depthW};
        if (!input || !output || input->shape() != inShape || output->shape() != outShape) return -1;
        rgb.resize(3*depthN);
        raw.resize(depthN);
        hostInput = MNN::Tensor::create<float>(inShape, rgb.data(), MNN::Tensor::CAFFE);
        hostOutput = MNN::Tensor::create<float>(outShape, raw.data(), MNN::Tensor::CAFFE);
        if (!hostInput || !hostOutput) return -1;
        __android_log_print(ANDROID_LOG_INFO, "PulsarHome", "ZipDepth backend=%d (0/13 CPU, 3 OpenCL)", backends[0]);
        return 0;
    }

    bool infer(const uint8_t* pixels, DepthRegion region, std::vector<uint8_t>& map) {
        for (int i = 0; i < depthN; ++i) {
            rgb[i] = pixels[i*4] / 255.f;
            rgb[i+depthN] = pixels[i*4+1] / 255.f;
            rgb[i+2*depthN] = pixels[i*4+2] / 255.f;
        }
        return input->copyFromHostTensor(hostInput) && net->runSession(session) == MNN::NO_ERROR
            && output->copyToHostTensor(hostOutput) && filter.convert(raw, region, map);
    }
};
} // namespace ph
