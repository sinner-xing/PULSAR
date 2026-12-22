#!/usr/bin/env python3
"""Zero-dependency FBX 7500 binary exporter for Huawei Par-CG012 6DoF controller models.

Reads docs/SDK等/Model6DOF/{leftModel.fbx, rightModel.fbx} and separates:
  - Controller mesh (L_handle / R_handle) -> left_handle.pvm / right_handle.pvm
    Preserves all 7 rigged sub-parts as contiguous index ranges with raw FBX bone pivots:
      0 = body (Bn_handle_root)
      1 = trigger_back (Bn_trigger_back, 扳机)
      2 = trigger_side (Bn_trigger_side, 侧键)
      3 = btn_A (Bn_button_A)
      4 = btn_B (Bn_button_B)
      5 = btn_home (bn_button_home)
      6 = stick (Bn_axis)
  - Virtual hand mesh (OOB_Hand) -> left_hand.pvm / right_hand.pvm (strictly separated!)

IMPORTANT:
  - Raw FBX vertex coordinates and GlobalSettings.UnitScaleFactor are preserved verbatim.
  - Does NOT assume FBX units = mm and does NOT apply any guessed tracking/aim rotation.
"""
import os
import struct
import sys
import zlib

PART_NAME_MAP = {
    "bn_handle_root": 0,
    "bn_trigger_back": 1,
    "bn_trigger_side": 2,
    "bn_button_a": 3,
    "bn_button_b": 4,
    "bn_button_home": 5,
    "bn_axis": 6,
}

PART_LABELS = [
    "body",
    "trigger_back",
    "trigger_side",
    "btn_A",
    "btn_B",
    "btn_home",
    "stick",
]


def read_fbx_binary(path):
    with open(path, "rb") as f:
        data = f.read()
    if data[:21] != b"Kaydara FBX Binary  \x00":
        raise ValueError(f"Not a binary FBX file: {path}")
    ver = struct.unpack_from("<I", data, 23)[0]
    is64 = ver >= 7500
    pos = 27

    def read_prop():
        nonlocal pos
        t = chr(data[pos])
        pos += 1
        if t == "Y":
            v = struct.unpack_from("<h", data, pos)[0]; pos += 2; return v
        if t == "C":
            v = data[pos] != 0; pos += 1; return v
        if t == "I":
            v = struct.unpack_from("<i", data, pos)[0]; pos += 4; return v
        if t == "F":
            v = struct.unpack_from("<f", data, pos)[0]; pos += 4; return v
        if t == "D":
            v = struct.unpack_from("<d", data, pos)[0]; pos += 8; return v
        if t == "L":
            v = struct.unpack_from("<q", data, pos)[0]; pos += 8; return v
        if t in ("S", "R"):
            l = struct.unpack_from("<I", data, pos)[0]; pos += 4
            raw = data[pos:pos + l]; pos += l
            return raw.decode("utf-8", "replace") if t == "S" else raw
        if t in ("f", "d", "l", "i", "b"):
            arr_len, enc, comp_len = struct.unpack_from("<III", data, pos); pos += 12
            raw = data[pos:pos + comp_len]; pos += comp_len
            if enc == 1:
                raw = zlib.decompress(raw)
            fmt = {"f": "f", "d": "d", "l": "q", "i": "i", "b": "?"}[t]
            return struct.unpack("<" + str(arr_len) + fmt, raw)
        raise ValueError(f"Unsupported FBX property type {t!r} at {pos}")

    def read_node():
        nonlocal pos
        if is64:
            end_off, num_props, prop_len = struct.unpack_from("<QQQ", data, pos); pos += 24
        else:
            end_off, num_props, prop_len = struct.unpack_from("<III", data, pos); pos += 12
        name_len = data[pos]; pos += 1
        name = data[pos:pos + name_len].decode("utf-8", "replace"); pos += name_len
        if end_off == 0 and num_props == 0 and prop_len == 0 and name_len == 0:
            return None
        props = [read_prop() for _ in range(num_props)]
        children = []
        null_size = 25 if is64 else 13
        while pos < end_off:
            if end_off - pos == null_size and data[pos:end_off] == b"\x00" * null_size:
                pos = end_off
                break
            ch = read_node()
            if ch is None:
                break
            children.append(ch)
        pos = end_off
        return (name, props, children)

    nodes = []
    while pos < len(data) - 25:
        n = read_node()
        if n is None:
            break
        nodes.append(n)
    return ver, nodes


def find_child(node, name):
    for c in node[2]:
        if c[0] == name:
            return c
    return None


def parse_part_id(bone_name):
    short = bone_name.split(":")[-1].strip().lower()
    return PART_NAME_MAP.get(short, 0)


def extract_mesh(geom_node, objs, children_of, hand_side, mesh_kind, unit_scale):
    verts_raw = find_child(geom_node, "Vertices")[1][0]
    pvi_raw = find_child(geom_node, "PolygonVertexIndex")[1][0]
    num_ctrl = len(verts_raw) // 3

    # Normals (ByPolygonVertex Direct)
    norm_node = find_child(geom_node, "LayerElementNormal")
    normals_raw = find_child(norm_node, "Normals")[1][0] if norm_node else None

    # UVs (ByPolygonVertex IndexToDirect)
    uv_node = find_child(geom_node, "LayerElementUV")
    uvs_raw = find_child(uv_node, "UV")[1][0] if uv_node else None
    uv_idx_raw = find_child(uv_node, "UVIndex")[1][0] if uv_node else None

    # Map each control point -> dominant partId and collect bone pivots from Skin clusters
    ctrl_part = [0] * num_ctrl
    ctrl_weight = [-1.0] * num_ctrl
    part_pivots = {i: (0.0, 0.0, 0.0) for i in range(7 if mesh_kind == 0 else 1)}

    if mesh_kind == 0:
        geom_id = geom_node[1][0]
        for ch_id in children_of.get(geom_id, []):
            deformer = objs.get(ch_id)
            if not deformer or deformer[0] != "Deformer":
                continue
            for sub_id in children_of.get(ch_id, []):
                sub = objs.get(sub_id)
                if not sub or sub[0] != "Deformer":
                    continue
                idx_node = find_child(sub, "Indexes")
                wt_node = find_child(sub, "Weights")
                if not idx_node or not idx_node[1] or len(idx_node[1][0]) == 0:
                    continue
                bones = [objs[b][1][1].split("\x00")[0] for b in children_of.get(sub_id, []) if b in objs]
                if not bones:
                    continue
                pid = parse_part_id(bones[0])
                tl_node = find_child(sub, "TransformLink")
                if tl_node and tl_node[1]:
                    tl = tl_node[1][0]
                    part_pivots[pid] = (float(tl[12]), float(tl[13]), float(tl[14]))
                idxs = idx_node[1][0]
                wts = wt_node[1][0] if (wt_node and wt_node[1]) else [1.0] * len(idxs)
                for ci, w in zip(idxs, wts):
                    if 0 <= ci < num_ctrl and w >= ctrl_weight[ci]:
                        ctrl_weight[ci] = w
                        ctrl_part[ci] = pid

    # Build deduplicated vertex buffer & per-part triangle lists (fan triangulation)
    vert_map = {}
    vertices = []  # list of (px, py, pz, nx, ny, nz, u, v)
    part_tris = {}  # partId -> list of (i0, i1, i2)

    poly = []
    for pv_idx, raw_i in enumerate(pvi_raw):
        end_poly = raw_i < 0
        ci = (~raw_i) if end_poly else raw_i
        px, py, pz = verts_raw[3 * ci], verts_raw[3 * ci + 1], verts_raw[3 * ci + 2]
        if normals_raw is not None and 3 * pv_idx + 2 < len(normals_raw):
            nx, ny, nz = normals_raw[3 * pv_idx], normals_raw[3 * pv_idx + 1], normals_raw[3 * pv_idx + 2]
        else:
            nx, ny, nz = 0.0, 1.0, 0.0
        if uvs_raw is not None and uv_idx_raw is not None and pv_idx < len(uv_idx_raw):
            ui = uv_idx_raw[pv_idx]
            u = uvs_raw[2 * ui]
            # Flip V from FBX bottom-up to Android BitmapFactory top-down GL upload
            v = 1.0 - uvs_raw[2 * ui + 1]
        else:
            u, v = 0.0, 0.0

        key = (ci, round(nx, 4), round(ny, 4), round(nz, 4), round(u, 5), round(v, 5))
        vi = vert_map.get(key)
        if vi is None:
            vi = len(vertices)
            vert_map[key] = vi
            vertices.append((float(px), float(py), float(pz), float(nx), float(ny), float(nz), float(u), float(v)))
        poly.append((vi, ctrl_part[ci] if mesh_kind == 0 else 0))

        if end_poly:
            if len(poly) >= 3:
                # Assign polygon to its non-body part if majority/any belongs to trigger/button cluster
                parts = [p for _, p in poly]
                pid = max(set(parts), key=lambda x: (parts.count(x), x))
                v0 = poly[0][0]
                for k in range(1, len(poly) - 1):
                    part_tris.setdefault(pid, []).append((v0, poly[k][0], poly[k + 1][0]))
            poly = []

    if len(vertices) > 65535:
        raise ValueError(f"Vertex count {len(vertices)} exceeds uint16 index limit")

    xs = [v[0] for v in vertices]
    ys = [v[1] for v in vertices]
    zs = [v[2] for v in vertices]
    bbox_min = (min(xs), min(ys), min(zs))
    bbox_max = (max(xs), max(ys), max(zs))

    indices = []
    parts_meta = []
    part_ids = list(range(7)) if mesh_kind == 0 else [0]
    for pid in part_ids:
        tris = part_tris.get(pid, [])
        offset = len(indices)
        for a, b, c in tris:
            indices.extend((a, b, c))
        count = len(indices) - offset
        if count > 0:
            pverts = [vertices[i] for i in indices[offset:offset + count]]
            pmin = (min(v[0] for v in pverts), min(v[1] for v in pverts), min(v[2] for v in pverts))
            pmax = (max(v[0] for v in pverts), max(v[1] for v in pverts), max(v[2] for v in pverts))
        else:
            pmin = (0.0, 0.0, 0.0)
            pmax = (0.0, 0.0, 0.0)
        parts_meta.append((pid, offset, count, part_pivots.get(pid, (0.0, 0.0, 0.0)), pmin, pmax))

    # Serialize PVM1 binary format (little-endian)
    out = bytearray()
    out += struct.pack(
        "<4sIIIIIIf3f3f",
        b"PVM1",
        1,
        hand_side,
        mesh_kind,
        len(vertices),
        len(indices),
        len(parts_meta),
        float(unit_scale),
        *bbox_min,
        *bbox_max,
    )
    assert len(out) == 56
    for pid, off, cnt, piv, pmin, pmax in parts_meta:
        out += struct.pack("<III3f3f3f", pid, off, cnt, *piv, *pmin, *pmax)
    for vx in vertices:
        out += struct.pack("<8f", *vx)
    for idx in indices:
        out += struct.pack("<H", idx)
    return bytes(out), len(vertices), len(indices) // 3, parts_meta, bbox_min, bbox_max


def export_fbx(fbx_path, hand_side, out_dir):
    _, nodes = read_fbx_binary(fbx_path)
    unit_scale = 1.0
    for n in nodes:
        if n[0] == "GlobalSettings":
            p70 = find_child(n, "Properties70")
            if p70:
                for p in p70[2]:
                    if p[1] and p[1][0] == "UnitScaleFactor":
                        unit_scale = float(p[1][4])

    objs = {c[1][0]: c for n in nodes if n[0] == "Objects" for c in n[2]}
    conns = [(c[1][1], c[1][2]) for n in nodes if n[0] == "Connections" for c in n[2] if c[1][0] == "OO"]
    parent_of = {}
    children_of = {}
    for a, b in conns:
        parent_of.setdefault(a, []).append(b)
        children_of.setdefault(b, []).append(a)

    prefix = "left" if hand_side == 0 else "right"
    exported = {}
    for oid, o in objs.items():
        if o[0] != "Geometry" or len(o[1]) <= 2 or o[1][2] != "Mesh":
            continue
        parents = [objs[p][1][1].split("\x00")[0] for p in parent_of.get(oid, []) if p in objs]
        pname = ",".join(parents).lower()
        if "handle" in pname:
            mesh_kind = 0
            out_name = f"{prefix}_handle.pvm"
        elif "oob_hand" in pname or "hand" in pname:
            mesh_kind = 1
            out_name = f"{prefix}_hand.pvm"
        else:
            continue

        blob, nv, nt, parts, bmin, bmax = extract_mesh(o, objs, children_of, hand_side, mesh_kind, unit_scale)
        out_path = os.path.join(out_dir, out_name)
        with open(out_path, "wb") as f:
            f.write(blob)
        exported[out_name] = (nv, nt, len(blob), parts, bmin, bmax)
        part_summary = ", ".join(
            f"{PART_LABELS[p[0]] if mesh_kind == 0 else 'hand'}:{p[2]//3}t" for p in parts if p[2] > 0
        )
        print(
            f"Exported {out_name}: {nv} verts, {nt} tris, {len(blob)}B, unit={unit_scale}, "
            f"bbox=[({bmin[0]:.2f},{bmin[1]:.2f},{bmin[2]:.2f})..({bmax[0]:.2f},{bmax[1]:.2f},{bmax[2]:.2f})] "
            f"parts=[{part_summary}]"
        )
    return exported


def main():
    if len(sys.argv) != 3:
        print("Usage: export_controller_fbx.py <Model6DOF_dir> <output_dir>")
        sys.exit(2)
    src_dir = sys.argv[1]
    out_dir = sys.argv[2]
    os.makedirs(out_dir, exist_ok=True)
    export_fbx(os.path.join(src_dir, "leftModel.fbx"), 0, out_dir)
    export_fbx(os.path.join(src_dir, "rightModel.fbx"), 1, out_dir)


if __name__ == "__main__":
    main()
