#pragma once

#include "math3d.h"
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <vector>

namespace ph {

// Binary PVM1 controller / virtual-hand mesh format exported from docs/SDK等/Model6DOF/*.fbx.
// Preserves raw FBX vertex coordinates and GlobalSettings.UnitScaleFactor verbatim (never assumes mm),
// keeps controller meshes strictly separated from virtual hand meshes, and retains all 7 rigged sub-parts.
enum ControllerPartId : uint32_t {
    PART_BODY         = 0, // Bn_handle_root
    PART_TRIGGER_BACK = 1, // Bn_trigger_back (扳机)
    PART_TRIGGER_SIDE = 2, // Bn_trigger_side (侧键)
    PART_BTN_A        = 3, // Bn_button_A
    PART_BTN_B        = 4, // Bn_button_B
    PART_BTN_HOME     = 5, // bn_button_home
    PART_STICK        = 6, // Bn_axis
    PART_COUNT        = 7,
};

enum ControllerMeshKind : uint32_t {
    MESH_KIND_CONTROLLER   = 0, // L_handle / R_handle
    MESH_KIND_VIRTUAL_HAND = 1, // OOB_Hand (strictly separated)
};

struct ControllerPartRange {
    uint32_t partId = 0;
    uint32_t indexOffset = 0;
    uint32_t indexCount = 0;
    Vec3 pivot{0, 0, 0};   // Raw FBX TransformLink pivot
    Vec3 bboxMin{0, 0, 0};
    Vec3 bboxMax{0, 0, 0};
};

struct ControllerVertex {
    float px, py, pz;
    float nx, ny, nz;
    float u, v;
};
static_assert(sizeof(ControllerVertex) == 32, "ControllerVertex packed 8 floats");

struct ControllerMeshData {
    bool valid = false;
    uint32_t handSide = 0;   // 0=left, 1=right
    uint32_t meshKind = 0;   // 0=controller, 1=virtual_hand
    float unitScaleFactor = 1.0f;
    Vec3 bboxMin{0, 0, 0};
    Vec3 bboxMax{0, 0, 0};
    std::vector<ControllerPartRange> parts;
    std::vector<ControllerVertex> vertices;
    std::vector<uint16_t> indices;

    bool parse(const uint8_t* data, size_t len) {
        valid = false;
        parts.clear();
        vertices.clear();
        indices.clear();
        if (!data || len < 56) return false;
        if (std::memcmp(data, "PVM1", 4) != 0) return false;

        uint32_t version = 0, vertCount = 0, idxCount = 0, partCount = 0;
        std::memcpy(&version, data + 4, 4);
        std::memcpy(&handSide, data + 8, 4);
        std::memcpy(&meshKind, data + 12, 4);
        std::memcpy(&vertCount, data + 16, 4);
        std::memcpy(&idxCount, data + 20, 4);
        std::memcpy(&partCount, data + 24, 4);
        std::memcpy(&unitScaleFactor, data + 28, 4);
        std::memcpy(&bboxMin.x, data + 32, 12);
        std::memcpy(&bboxMax.x, data + 44, 12);

        if (version != 1 || handSide > 1 || meshKind > 1 || vertCount == 0 || idxCount == 0 || partCount > 16) {
            return false;
        }
        size_t need = 56u + static_cast<size_t>(partCount) * 48u
            + static_cast<size_t>(vertCount) * sizeof(ControllerVertex)
            + static_cast<size_t>(idxCount) * sizeof(uint16_t);
        if (len < need) return false;

        size_t off = 56;
        parts.resize(partCount);
        for (uint32_t i = 0; i < partCount; ++i) {
            auto& p = parts[i];
            std::memcpy(&p.partId, data + off, 4);
            std::memcpy(&p.indexOffset, data + off + 4, 4);
            std::memcpy(&p.indexCount, data + off + 8, 4);
            std::memcpy(&p.pivot.x, data + off + 12, 12);
            std::memcpy(&p.bboxMin.x, data + off + 24, 12);
            std::memcpy(&p.bboxMax.x, data + off + 36, 12);
            off += 48;
            if (p.indexOffset + p.indexCount > idxCount) return false;
        }

        vertices.resize(vertCount);
        std::memcpy(vertices.data(), data + off, static_cast<size_t>(vertCount) * sizeof(ControllerVertex));
        off += static_cast<size_t>(vertCount) * sizeof(ControllerVertex);

        indices.resize(idxCount);
        std::memcpy(indices.data(), data + off, static_cast<size_t>(idxCount) * sizeof(uint16_t));
        for (uint16_t idx : indices) {
            if (idx >= vertCount) return false;
        }

        valid = true;
        return true;
    }

    const ControllerPartRange* findPart(uint32_t partId) const {
        for (const auto& p : parts) {
            if (p.partId == partId && p.indexCount > 0) return &p;
        }
        return nullptr;
    }

    Vec3 bboxCenter() const {
        return (bboxMin + bboxMax) * 0.5f;
    }

    float maxExtent() const {
        Vec3 span = bboxMax - bboxMin;
        return std::max(1e-4f, std::max(span.x, std::max(span.y, span.z)));
    }
};

// Calibrated model-to-tracking coordinate binding from code/PULSAR/docs/原厂手柄模型对齐与漂移回放.md:
//   - Raw FBX vertex (x, y, z) -> tracking model local meters d (det = +1):
//       Left  (slot 0, model 1): d = ( z, -x, -y) * 0.001  <=> fbxToModelQ = (-0.5,  0.5, -0.5, 0.5)
//       Right (slot 1, model 2): d = (-z,  x, -y) * 0.001  <=> fbxToModelQ = (-0.5, -0.5,  0.5, 0.5)
//   - PoseBridge.copyAim sends model origin p and aim-calibrated qAim = qModel * qCal:
//       Left  qCal = normalize(-0.00117071, 0.87633816, 0, 0.48169498)
//       Right qCal = normalize(-0.04813974, 0.79326691, 0, 0.60696802)
//     Recovering qModel = qAim * inverse(qCal) avoids double-applying calibration rotation.
//   - Ray origin uses the verified Bn_trigger_back surface candidate (meters in model frame):
//       Left  triggerLocalModel = (-0.053796,  0.000083, 0.027697)
//       Right triggerLocalModel = (-0.051384, -0.000740, 0.024108)
//     Ray direction remains qAim.rotate({0, 0, -1}) with no extra rotation or translation.
struct ControllerModelBinding {
    bool calibrated = false;
    float unitToMeters = 0.0f;
    Quat fbxToModelQ = Quat::identity(); // Raw FBX local frame -> tracking model frame
    Vec3 fbxToModelT{0, 0, 0};           // Raw FBX origin -> tracking model origin (meters)
    Quat aimToModelQ = Quat::identity(); // inverse(qCal): qModel = qAim * aimToModelQ
    Vec3 triggerLocalModel{0, 0, 0};     // Trigger surface ray origin in model frame (meters)

    static ControllerModelBinding calibratedDefaults(int handIdx) {
        ControllerModelBinding b{};
        b.calibrated = true;
        b.unitToMeters = 0.001f;
        b.fbxToModelT = {0.0f, 0.0f, 0.0f};
        if (handIdx == 0) {
            // Left slot 0 (model 1): d = (z, -x, -y) * 0.001
            b.fbxToModelQ = Quat{-0.5f, 0.5f, -0.5f, 0.5f}.normalized();
            Quat qCal = Quat{-0.00117071f, 0.87633816f, 0.0f, 0.48169498f}.normalized();
            b.aimToModelQ = qCal.conj();
            b.triggerLocalModel = {-0.053796f, 0.000083f, 0.027697f};
        } else {
            // Right slot 1 (model 2): d = (-z, x, -y) * 0.001
            b.fbxToModelQ = Quat{-0.5f, -0.5f, 0.5f, 0.5f}.normalized();
            Quat qCal = Quat{-0.04813974f, 0.79326691f, 0.0f, 0.60696802f}.normalized();
            b.aimToModelQ = qCal.conj();
            b.triggerLocalModel = {-0.051384f, -0.000740f, 0.024108f};
        }
        return b;
    }

    // Recover true controller model rotation qModel = qAim * inverse(qCal)
    Quat modelRotation(const Quat& receivedAimQ) const {
        return calibrated ? (receivedAimQ * aimToModelQ).normalized() : receivedAimQ.normalized();
    }

    // Ray origin on Bn_trigger_back surface: p + rotate(qModel, triggerLocalModel)
    Vec3 rayOrigin(const Quat& receivedAimQ, const Vec3& trackingOriginP) const {
        if (!calibrated) return trackingOriginP;
        return trackingOriginP + modelRotation(receivedAimQ).rotate(triggerLocalModel);
    }

    // Build Model matrix from live tracking pose: v_world = p + rotate(qModel, rotate(fbxToModelQ, v_fbx) * unitToMeters + fbxToModelT)
    Mat4 buildWorldMatrix(const Quat& receivedAimQ, const Vec3& trackingOriginP) const {
        Quat modelQ = modelRotation(receivedAimQ);
        Quat totalQ = (modelQ * fbxToModelQ).normalized();
        Vec3 totalT = trackingOriginP + modelQ.rotate(fbxToModelT);
        Mat4 m = Mat4::fromQuatTrans(totalQ, totalT);
        // Post-multiply uniform scale (scales raw FBX local coordinates before rotation & translation)
        float s = unitToMeters;
        for (int c = 0; c < 3; ++c) {
            for (int r = 0; r < 3; ++r) {
                m.m[c * 4 + r] *= s;
            }
        }
        return m;
    }
};

} // namespace ph
