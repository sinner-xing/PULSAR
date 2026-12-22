#pragma once
#include "math3d.h"
#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>

namespace ph {

// Runtime bridge to user-extracted .82 ARM64 libraries (libarvr_slam.so Mode 2 & libVR6Dof.so).
// Strictly validates the 22-slot interface header (0xabcd2012, 1) before any invocation.
struct SixDofPacket {
    char tag[256];
    uint64_t size;
    uint64_t ns;
    void* body;
    void* ctx;
};
static_assert(sizeof(SixDofPacket) == 0x120, "HxrAlgorithmData layout");

struct SixDofCallback {
    void* ctx;
    int (*setValue)(void*, const char*, size_t, const void*);
    int (*getValue)(void*, const char*, size_t, void*);
    int (*addRef)(void*, void*);
    int (*removeRef)(void*, void*);
    int (*inCb)(void*, void*);
    int (*outCb)(void*, void*);
};

class Pulsar6DofRuntime {
public:
    using GetTableFn = const uintptr_t* (*)();
    using CreateFn   = void* (*)(const char*, const char*);
    using ActionFn   = int (*)(void*);
    using DestroyFn  = void (*)(void*);
    using ExchangeFn = int (*)(void*, SixDofPacket*);
    using RegisterFn = int (*)(SixDofCallback*);
    using UnregFn    = int (*)();

    bool slamLoaded = false;
    bool slamRunning = false;
    bool handLibLoaded = false;
    std::string statusText = "未加载 .82 6DoF 运行时（当前 3DoF 模式）";

    void* slamHandle = nullptr;
    void* handHandle = nullptr;
    const uintptr_t* slamTable = nullptr;
    const uintptr_t* handTable = nullptr;
    void* slamObj = nullptr;

    uint8_t configBuf[0x27e0] = {};
    bool hasConfig = false;

    std::mutex poseMu;
    Quat latestQ = Quat::identity();
    Vec3 latestP{0, 0, 0};
    Quat originInvQ = Quat::identity();
    Vec3 originP{0, 0, 0};
    bool hasValid6Dof = false;
    uint64_t lastImuNs = 0;

    // 3-slot recycled stereo frame buffers (matches PULSAR verified Push copy semantics)
    static constexpr int kStereoSlots = 3;
    struct StereoSlot {
        SixDofPacket agg;
        SixDofPacket eye[2];
        alignas(8) uint8_t group[120];
        alignas(8) uint8_t imgBody[2][96];
        uint8_t planes[2][640 * 480];
    };
    StereoSlot* stereoSlots = nullptr;
    uint32_t frameSeq = 0;

    static int cbSetValue(void*, const char* key, size_t, const void*) {
        if (!key) return -1;
        // Accept HXR_ALG_EVENT_CALLBACK cleanly so Mode 2 SLAM never aborts
        if (std::strcmp(key, "HXR_ALG_EVENT_CALLBACK") == 0) return 0;
        return 0;
    }

    static int cbGetValue(void* ctx, const char* key, size_t len, void* dst) {
        auto* self = static_cast<Pulsar6DofRuntime*>(ctx);
        if (!self || !key || !dst || !self->hasConfig) return -1;
        if (std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_CHECK_VALID") == 0 && len == 1) {
            std::memcpy(dst, self->configBuf + 0x848, 1);
            return 1;
        }
        if (std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_PARAMS") == 0 && len == 0x840) {
            std::memcpy(dst, self->configBuf + 8, 0x840);
            return 0x840;
        }
        if (std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_SLAM_BIAS_INFO") == 0 && len == 1024) {
            return 0; // Matches .82 ba6a0..ba6f8: return 0 without writing dst
        }
        if (std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_VR_6_DOF_HANDLER_CONFIG") == 0 && len == 0x1c38) {
            std::memcpy(dst, self->configBuf + 0x850, 0x1c38);
            return 0x1c38;
        }
        if (std::strcmp(key, "HSDK_CONFIG_MANAGER_IMPL_GET_VR_3_DOF_HANDLER_CONFIG") == 0 && len == 0x358) {
            std::memcpy(dst, self->configBuf + 0x2488, 0x358);
            return 0x358;
        }
        return -1;
    }

    static int cbNoop(void*, void*) { return 0; }

    static bool verifyTableHeader(const uintptr_t* tbl) {
        if (!tbl) return false;
        uint32_t magic = static_cast<uint32_t>(tbl[0] & 0xffffffffu);
        uint32_t ver   = static_cast<uint32_t>((tbl[0] >> 32) & 0xffffffffu);
        return magic == 0xabcd2012u && ver == 1u && tbl[4] != 0 && tbl[6] != 0 && tbl[14] != 0 && tbl[15] != 0;
    }

    // Load user-extracted .82 ARM64 libraries from runtimeDir
    bool loadLibraries(const std::string& runtimeDir) {
        stopSlam();
        std::string cppPath  = runtimeDir + "/libc++_shared.so";
        std::string slamPath = runtimeDir + "/libarvr_slam.so";
        std::string handPath = runtimeDir + "/libVR6Dof.so";

        dlopen(cppPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
        slamHandle = dlopen(slamPath.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!slamHandle) {
            statusText = std::string("SLAM 装载失败: ") + (dlerror() ? dlerror() : "unknown");
            return false;
        }
        auto getSlam = reinterpret_cast<GetTableFn>(dlsym(slamHandle, "GetSlamInterface"));
        slamTable = getSlam ? getSlam() : nullptr;
        if (!verifyTableHeader(slamTable)) {
            statusText = "SLAM 接口表校验失败";
            return false;
        }
        slamLoaded = true;

        // Preload HiAI stub libs so libVR6Dof.so resolves DT_NEEDED cleanly (runs in zero-AI path on Qualcomm)
        for (const char* dep : {"libhiai_ir.so", "libhcl.so", "libhiai_hcl_model_runtime.so", "libhiai.so"}) {
            dlopen((runtimeDir + "/" + dep).c_str(), RTLD_NOW | RTLD_GLOBAL);
        }
        handHandle = dlopen(handPath.c_str(), RTLD_NOW | RTLD_LOCAL);
        if (handHandle) {
            auto getHand = reinterpret_cast<GetTableFn>(dlsym(handHandle, "GetVR6DofInterface"));
            handTable = getHand ? getHand() : nullptr;
            handLibLoaded = verifyTableHeader(handTable);
        }
        statusText = handLibLoaded
            ? ".82 ARM64 头显 SLAM + 手柄 6DoF 库已就绪"
            : ".82 ARM64 头显 SLAM 已就绪（手柄库未装载）";
        return true;
    }

    bool startSlam(const uint8_t* cfg, size_t cfgLen) {
        if (!slamLoaded || !cfg || cfgLen != sizeof(configBuf)) return false;
        stopSlam();
        std::memcpy(configBuf, cfg, sizeof(configBuf));
        // Enforce featureProcType = 2 (Mode 2 built-in FeatureExtractARM, zero hisi.vrar dependency)
        uint32_t mode2 = 2;
        std::memcpy(configBuf + 0x728, &mode2, 4);
        hasConfig = true;

        SixDofCallback cb{this, cbSetValue, cbGetValue, cbNoop, cbNoop, cbNoop, cbNoop};
        reinterpret_cast<RegisterFn>(slamTable[20])(&cb);

        const char* inFmt = "fmt:yuv@res:480p@rot:0;fmt:preyuv@res:480p@rot:0;fmt:feature;fmt:depth@rot:0;fmt:imu";
        const char* outFmt = "fmt:pose@org:slam;fmt:predictpose@org:slam;fmt:cameraintrin@org:slam;fmt:pointcloud@org:slam;fmt:anchor@org:slam@type:update";
        slamObj = reinterpret_cast<CreateFn>(slamTable[4])(inFmt, outFmt);
        if (!slamObj) {
            statusText = "SLAM Create 失败";
            return false;
        }
        if (reinterpret_cast<ActionFn>(slamTable[6])(slamObj) != 0 ||
            reinterpret_cast<ActionFn>(slamTable[7])(slamObj) != 0) {
            stopSlam();
            statusText = "SLAM Init/Start 失败";
            return false;
        }
        if (!stereoSlots) stereoSlots = new StereoSlot[kStereoSlots]{};
        frameSeq = 0;
        hasValid6Dof = false;
        slamRunning = true;
        statusText = "6DoF 头显 SLAM Mode 2 运行中";
        return true;
    }

    void pushImu(uint64_t ns, double headSec, const float acc[3], const float gyro[3]) {
        if (!slamRunning || !slamObj) return;
        lastImuNs = ns;
        for (int k = 0; k < 2; ++k) {
            alignas(8) uint8_t body[32] = {};
            uint32_t type = static_cast<uint32_t>(k);
            std::memcpy(body, &type, 4);
            std::memcpy(body + 8, &headSec, 8);
            std::memcpy(body + 16, k == 0 ? acc : gyro, 12);
            SixDofPacket pkt{};
            std::strncpy(pkt.tag, "fmt:imu", sizeof(pkt.tag) - 1);
            pkt.size = 32;
            pkt.ns = ns;
            pkt.body = body;
            reinterpret_cast<ExchangeFn>(slamTable[14])(slamObj, &pkt);
        }
    }

    bool pushStereoAFrame(uint64_t ns, uint32_t exposureUs, const uint8_t* left, const uint8_t* right) {
        if (!slamRunning || !slamObj || !stereoSlots) return false;
        uint32_t id = ++frameSeq;
        StereoSlot& s = stereoSlots[id % kStereoSlots];
        std::memcpy(s.planes[0], left, 640 * 480);
        std::memcpy(s.planes[1], right, 640 * 480);

        std::memset(&s.agg, 0, sizeof(s.agg));
        std::strncpy(s.agg.tag, "fmt:yuv@res:480p@rot:0@fmt:preyuv@res:480p@rot:0@fmt:feature@fmt:depth@rot:0", sizeof(s.agg.tag) - 1);
        s.agg.size = 120;
        s.agg.ns = ns;
        s.agg.body = s.group;

        std::memset(s.group, 0, sizeof(s.group));
        uint32_t hdr[3] = {2, 2, 0x101};
        std::memcpy(s.group, hdr, sizeof(hdr));
        for (int j = 0; j < 2; ++j) {
            SixDofPacket* ep = &s.eye[j];
            std::memset(ep, 0, sizeof(*ep));
            std::strncpy(ep->tag, "fmt:yuv@res:480p@rot:0", sizeof(ep->tag) - 1);
            ep->size = 96;
            ep->ns = ns;
            ep->body = s.imgBody[j];
            std::memcpy(s.group + 16 + j * 8, &ep, 8);

            std::memset(s.imgBody[j], 0, 96);
            uint32_t shape[5] = {307296, 640, 480, 640, id};
            double tSec = ns * 1e-9;
            double expSec = exposureUs * 1e-6;
            uint8_t* planePtr = s.planes[j];
            std::memcpy(s.imgBody[j], shape, sizeof(shape));
            std::memcpy(s.imgBody[j] + 40, &tSec, 8);
            std::memcpy(s.imgBody[j] + 56, &expSec, 8);
            std::memcpy(s.imgBody[j] + 72, &planePtr, 8);
        }
        int rc = reinterpret_cast<ExchangeFn>(slamTable[14])(slamObj, &s.agg);
        if (rc != 0) return false;

        // Query latest display-predicted head pose (or ordinary pose at frame time)
        queryPose(lastImuNs ? lastImuNs : ns, true);
        return true;
    }

    bool queryPose(uint64_t targetNs, bool predict) {
        if (!slamRunning || !slamObj) return false;
        alignas(8) uint8_t out[56] = {};
        float one = 1.0f;
        std::memcpy(out + 28, &one, 4);
        out[48] = 1;
        SixDofPacket q{};
        std::strncpy(q.tag, predict ? "fmt:predictpose@org:slam" : "fmt:pose@org:slam", sizeof(q.tag) - 1);
        q.size = 56;
        q.ns = targetNs;
        q.body = out;
        int rc = reinterpret_cast<ExchangeFn>(slamTable[15])(slamObj, &q);
        if (rc != 0) return false;

        double ts = 0;
        uint32_t st[2] = {};
        float v[7] = {};
        std::memcpy(&ts, out, 8);
        std::memcpy(st, out + 8, 8);
        std::memcpy(v, out + 16, 28);
        float n2 = v[3]*v[3] + v[4]*v[4] + v[5]*v[5] + v[6]*v[6];
        if (!std::isfinite(ts) || ts <= 0 || !st[0] || !st[1] || !out[48] || std::fabs(n2 - 1.0f) > 0.01f) {
            return false;
        }
        std::lock_guard<std::mutex> lk(poseMu);
        // .82 SLAM pose layout: p=(v0,v1,v2), q=(w=v3, x=v4, y=v5, z=v6)
        Vec3 rawP{v[0], v[1], v[2]};
        Quat rawQ = Quat{v[4], v[5], v[6], v[3]}.normalized();
        if (!hasValid6Dof) {
            originP = rawP;
            originInvQ = Quat::fromAxisAngle({0, 1, 0}, -rawQ.yaw());
            hasValid6Dof = true;
        }
        latestP = originInvQ.rotate(rawP - originP);
        latestQ = (originInvQ * rawQ).normalized();
        return true;
    }

    void recenter() {
        std::lock_guard<std::mutex> lk(poseMu);
        hasValid6Dof = false;
    }

    bool getHeadPose(Quat& qOut, Vec3& pOut) {
        std::lock_guard<std::mutex> lk(poseMu);
        if (!hasValid6Dof) return false;
        qOut = latestQ;
        pOut = latestP;
        return true;
    }

    void stopSlam() {
        if (slamObj && slamTable) {
            if (slamRunning) {
                reinterpret_cast<ActionFn>(slamTable[10])(slamObj);
                reinterpret_cast<ActionFn>(slamTable[11])(slamObj);
            }
            reinterpret_cast<DestroyFn>(slamTable[5])(slamObj);
            reinterpret_cast<UnregFn>(slamTable[21])();
            slamObj = nullptr;
        }
        slamRunning = false;
        hasValid6Dof = false;
    }

    ~Pulsar6DofRuntime() {
        stopSlam();
        delete[] stereoSlots;
    }
};

} // namespace ph
