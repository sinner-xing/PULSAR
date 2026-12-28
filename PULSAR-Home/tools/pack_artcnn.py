#!/usr/bin/env python3
"""Convert official MIT-licensed ArtCNN_C4F16_DS.glsl into fused 4-MRT FP16 GLES 3.0 shaders
with strict per-eye stereo seam clamping (Half-SBS / Half-OU / 720p 3D / 2D).

Usage:
    python3 tools/pack_artcnn.py build/sr3d/ArtCNN_C4F16_DS.glsl build/sr3d/artcnn_passes.h
"""

from __future__ import annotations

import re
import sys
from pathlib import Path
from typing import Dict, List, Tuple

FLOAT_RE = r"[-+]?(?:\d+\.\d*|\.\d+|\d+)(?:[eE][-+]?\d+)?"


def parse_floats(s: str, expected: int) -> List[float]:
    vals = [float(x) for x in re.findall(FLOAT_RE, s)]
    if len(vals) != expected:
        raise ValueError(f"Expected {expected} floats, got {len(vals)}: {s[:80]}")
    return vals


def fmt_f(v: float) -> str:
    s = f"{v:.6g}"
    if "." not in s and "e" not in s and "E" not in s:
        s += ".0"
    return s


def fmt_vec4(vals: List[float]) -> str:
    return "vec4(" + ",".join(fmt_f(v) for v in vals) + ")"


def fmt_mat4(vals: List[float]) -> str:
    return "mat4(" + ",".join(fmt_f(v) for v in vals) + ")"


def parse_blocks(text: str) -> Dict[str, dict]:
    blocks = re.split(r"(?=^//!DESC )", text, flags=re.MULTILINE)
    out: Dict[str, dict] = {}
    for blk in blocks:
        blk = blk.strip()
        if not blk.startswith("//!DESC "):
            continue
        desc = re.search(r"^//!DESC\s+(.+)$", blk, re.MULTILINE).group(1).strip()
        save_m = re.search(r"^//!SAVE\s+(\S+)$", blk, re.MULTILINE)
        save = save_m.group(1).strip() if save_m else "OUTPUT"
        body_m = re.search(r"void\s+hook\s*\(\s*\)\s*\{(.*)\}\s*$", blk, re.DOTALL)
        if not body_m:
            continue
        out[save] = {"desc": desc, "save": save, "body": body_m.group(1)}
    return out


def extract_biases(body: str, num_out: int) -> List[List[float]]:
    biases = []
    for k in range(num_out):
        m = re.search(rf"V4\s+result{k}\s*=\s*V4\(([^)]+)\);", body)
        if not m:
            raise ValueError(f"Missing bias result{k}")
        biases.append(parse_floats(m.group(1), 4))
    return biases


def extract_luma_conv(body: str) -> Dict[Tuple[int, int, int], List[float]]:
    # result{r} += V4(...) * inp_0_{ix}_{iy};  where ix,iy in {0,1,2} -> dx=ix-1, dy=iy-1
    taps: Dict[Tuple[int, int, int], List[float]] = {}
    for m in re.finditer(r"result(\d)\s*\+=\s*V4\(([^)]+)\)\s*\*\s*inp_0_(\d)_(\d);", body):
        r = int(m.group(1))
        ix, iy = int(m.group(3)), int(m.group(4))
        taps[(r, ix - 1, iy - 1)] = parse_floats(m.group(2), 4)
    if len(taps) != 36:
        raise ValueError(f"Expected 36 luma taps (4 out x 9), got {len(taps)}")
    return taps


def extract_mat_conv(body: str, num_out: int) -> Dict[Tuple[int, int, int, int], List[float]]:
    # result{r} += M4(...) * inp_{c}_{ix}_{iy};
    taps: Dict[Tuple[int, int, int, int], List[float]] = {}
    for m in re.finditer(r"result(\d)\s*\+=\s*M4\(([^)]+)\)\s*\*\s*inp_(\d)_(\d)_(\d);", body):
        r = int(m.group(1))
        c = int(m.group(3))
        ix, iy = int(m.group(4)), int(m.group(5))
        taps[(r, c, ix - 1, iy - 1)] = parse_floats(m.group(2), 16)
    expected = num_out * 4 * 9
    if len(taps) != expected:
        raise ValueError(f"Expected {expected} mat4 taps, got {len(taps)}")
    return taps


EYE_BOUNDS_GLSL = """    highp ivec2 sz = textureSize(t0, 0);
    highp ivec2 p = ivec2(gl_FragCoord.xy);
    highp ivec2 cellSz = sz / uGrid;
    highp ivec2 cell = min(p / max(cellSz, ivec2(1)), uGrid - ivec2(1));
    highp ivec2 lo = cell * cellSz;
    highp ivec2 hi = (cell + ivec2(1)) * cellSz - ivec2(1);"""


def gen_conv0(blk: dict) -> str:
    biases = extract_biases(blk["body"], 4)
    taps = extract_luma_conv(blk["body"])
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform highp sampler2D t0;",
        "uniform highp ivec2 uGrid;",
        "layout(location=0) out vec4 o0;",
        "layout(location=1) out vec4 o1;",
        "layout(location=2) out vec4 o2;",
        "layout(location=3) out vec4 o3;",
        "float lumaAt(highp ivec2 q, highp ivec2 lo, highp ivec2 hi) {",
        "    vec3 c = texelFetch(t0, clamp(q, lo, hi), 0).rgb;",
        "    return dot(c, vec3(0.2126, 0.7152, 0.0722));",
        "}",
        "void main() {",
        EYE_BOUNDS_GLSL,
    ]
    for r in range(4):
        lines.append(f"    vec4 r{r} = {fmt_vec4(biases[r])};")
    for dy in range(-1, 2):
        for dx in range(-1, 2):
            lines.append(f"    {{ float y = lumaAt(p + ivec2({dx},{dy}), lo, hi);")
            for r in range(4):
                lines.append(f"      r{r} += {fmt_vec4(taps[(r, dx, dy)])} * y;")
            lines.append("    }")
    for r in range(4):
        lines.append(f"    o{r} = r{r};")
    lines.append("}")
    return "\n".join(lines) + "\n"


def gen_hidden(blk: dict, relu: bool, fuse_skip: bool = False) -> str:
    biases = extract_biases(blk["body"], 4)
    taps = extract_mat_conv(blk["body"], 4)
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform sampler2D t0, t1, t2, t3;",
    ]
    if fuse_skip:
        lines.append("uniform sampler2D s0, s1, s2, s3;")
    lines += [
        "uniform highp ivec2 uGrid;",
        "layout(location=0) out vec4 o0;",
        "layout(location=1) out vec4 o1;",
        "layout(location=2) out vec4 o2;",
        "layout(location=3) out vec4 o3;",
        "void main() {",
        EYE_BOUNDS_GLSL,
    ]
    for r in range(4):
        lines.append(f"    vec4 r{r} = {fmt_vec4(biases[r])};")
    for dy in range(-1, 2):
        for dx in range(-1, 2):
            lines.append(f"    {{ highp ivec2 q = clamp(p + ivec2({dx},{dy}), lo, hi);")
            lines.append("      vec4 v0 = texelFetch(t0, q, 0);")
            lines.append("      vec4 v1 = texelFetch(t1, q, 0);")
            lines.append("      vec4 v2 = texelFetch(t2, q, 0);")
            lines.append("      vec4 v3 = texelFetch(t3, q, 0);")
            for r in range(4):
                lines.append(
                    f"      r{r} += {fmt_mat4(taps[(r, 0, dx, dy)])} * v0"
                    f" + {fmt_mat4(taps[(r, 1, dx, dy)])} * v1"
                    f" + {fmt_mat4(taps[(r, 2, dx, dy)])} * v2"
                    f" + {fmt_mat4(taps[(r, 3, dx, dy)])} * v3;"
                )
            lines.append("    }")
    for r in range(4):
        if fuse_skip:
            lines.append(f"    o{r} = r{r} + texelFetch(s{r}, p, 0);")
        elif relu:
            lines.append(f"    o{r} = max(r{r}, vec4(0.0));")
        else:
            lines.append(f"    o{r} = r{r};")
    lines.append("}")
    return "\n".join(lines) + "\n"


def gen_last(blk: dict) -> str:
    biases = extract_biases(blk["body"], 1)
    taps = extract_mat_conv(blk["body"], 1)
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform sampler2D t0, t1, t2, t3;",
        "uniform highp ivec2 uGrid;",
        "out vec4 o0;",
        "void main() {",
        EYE_BOUNDS_GLSL,
        f"    vec4 r0 = {fmt_vec4(biases[0])};",
    ]
    for dy in range(-1, 2):
        for dx in range(-1, 2):
            lines.append(f"    {{ highp ivec2 q = clamp(p + ivec2({dx},{dy}), lo, hi);")
            lines.append("      vec4 v0 = texelFetch(t0, q, 0);")
            lines.append("      vec4 v1 = texelFetch(t1, q, 0);")
            lines.append("      vec4 v2 = texelFetch(t2, q, 0);")
            lines.append("      vec4 v3 = texelFetch(t3, q, 0);")
            lines.append(
                f"      r0 += {fmt_mat4(taps[(0, 0, dx, dy)])} * v0"
                f" + {fmt_mat4(taps[(0, 1, dx, dy)])} * v1"
                f" + {fmt_mat4(taps[(0, 2, dx, dy)])} * v2"
                f" + {fmt_mat4(taps[(0, 3, dx, dy)])} * v3;"
            )
            lines.append("    }")
    lines.append("    o0 = clamp(r0, vec4(0.0), vec4(1.0));")
    lines.append("}")
    return "\n".join(lines) + "\n"


def main() -> int:
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <ArtCNN_C4F16_DS.glsl> <output.h>", file=sys.stderr)
        return 2
    in_path = Path(sys.argv[1])
    out_path = Path(sys.argv[2])
    blocks = parse_blocks(in_path.read_text(encoding="utf-8"))

    shaders = {
        "kArtCnnConv0": gen_conv0(blocks["conv2d"]),
        "kArtCnnConv1": gen_hidden(blocks["conv2d_1"], relu=True),
        "kArtCnnConv2": gen_hidden(blocks["conv2d_2"], relu=True),
        "kArtCnnConv3": gen_hidden(blocks["conv2d_3"], relu=True),
        "kArtCnnConv4": gen_hidden(blocks["conv2d_4"], relu=True),
        "kArtCnnConv5": gen_hidden(blocks["conv2d_5"], relu=False, fuse_skip=True),
        "kArtCnnConv6": gen_last(blocks["conv2d_6"]),
    }

    out_path.parent.mkdir(parents=True, exist_ok=True)
    parts = [
        "// Auto-generated from official ArtCNN_C4F16_DS.glsl (MIT License, Copyright 2024 Artoriuz).",
        "// Fused 4-MRT FP16 GLES 3.0 passes with strict per-eye SBS/OU seam clamping.",
        "#pragma once",
        "#define PULSAR_HAS_ARTCNN 1",
        "namespace ph {",
    ]
    for name, src in shaders.items():
        parts.append(f'static constexpr const char* {name} = R"ARTCNN(\n{src})ARTCNN";')
    parts.append("} // namespace ph\n")
    out_path.write_text("\n".join(parts), encoding="utf-8")
    print(f"Generated {out_path} ({out_path.stat().st_size} bytes, {len(shaders)} fused 4-MRT FP16 GLES 3.0 passes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
