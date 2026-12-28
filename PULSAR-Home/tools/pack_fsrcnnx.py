#!/usr/bin/env python3
"""Convert official mpv FSRCNNX_x2_8-0-4-1.glsl into fused MRT GLES 3.0 shaders
with per-eye stereo seam clamping (Half-SBS / Half-OU / Full-SBS / Full-OU / 2D).

Usage:
    python3 tools/pack_fsrcnnx.py build/sr3d/FSRCNNX_x2_8-0-4-1.glsl build/sr3d/fsrcnnx_passes.h
"""

from __future__ import annotations

import math
import re
import sys
from pathlib import Path
from typing import Dict, List, Tuple

FLOAT_RE = r"[-+]?(?:\d+\.\d*|\.\d+|\d+)(?:[eE][-+]?\d+)?"


def parse_vec4(s: str) -> List[float]:
    vals = [float(x) for x in re.findall(FLOAT_RE, s)]
    if len(vals) != 4:
        raise ValueError(f"Expected 4 floats in vec4, got {len(vals)}: {s[:80]}")
    return vals


def parse_mat4(s: str) -> List[float]:
    vals = [float(x) for x in re.findall(FLOAT_RE, s)]
    if len(vals) != 16:
        raise ValueError(f"Expected 16 floats in mat4, got {len(vals)}: {s[:80]}")
    return vals


def fmt_f(v: float) -> str:
    # Compact exact single-precision float literal for GLES 3.0
    s = f"{v:.7g}"
    if "." not in s and "e" not in s and "E" not in s:
        s += ".0"
    return s


def fmt_vec4(vals: List[float]) -> str:
    return "vec4(" + ",".join(fmt_f(v) for v in vals) + ")"


def fmt_mat4(vals: List[float]) -> str:
    return "mat4(" + ",".join(fmt_f(v) for v in vals) + ")"


def parse_mpv_passes(text: str) -> Dict[str, dict]:
    blocks = re.split(r"(?=^//!HOOK )", text, flags=re.MULTILINE)
    passes: Dict[str, dict] = {}
    for blk in blocks:
        blk = blk.strip()
        if not blk.startswith("//!HOOK"):
            continue
        desc_m = re.search(r"^//!DESC\s+(.+)$", blk, re.MULTILINE)
        save_m = re.search(r"^//!SAVE\s+(\S+)$", blk, re.MULTILINE)
        binds = re.findall(r"^//!BIND\s+(\S+)$", blk, re.MULTILINE)
        desc = desc_m.group(1).strip() if desc_m else "unknown"
        save = save_m.group(1).strip() if save_m else "OUTPUT"
        body_m = re.search(r"vec4\s+hook\s*\(\s*\)\s*\{(.*)\}", blk, re.DOTALL)
        if not body_m:
            continue
        body = body_m.group(1)
        passes[desc] = {
            "desc": desc,
            "save": save,
            "binds": binds,
            "body": body,
        }
    return passes


def extract_bias(body: str) -> List[float]:
    m = re.search(r"vec4\s+res\s*=\s*vec4\(([^)]+)\);", body)
    if not m:
        raise ValueError("Missing bias vec4 res = vec4(...)")
    return parse_vec4(m.group(1))


def extract_prelu(body: str) -> List[float] | None:
    m = re.search(r"max\(res,\s*vec4\(0\.0\)\)\s*\+\s*vec4\(([^)]+)\)\s*\*\s*min\(res,\s*vec4\(0\.0\)\)", body)
    return parse_vec4(m.group(1)) if m else None


def extract_luma_taps(body: str) -> Dict[Tuple[int, int], List[float]]:
    taps: Dict[Tuple[int, int], List[float]] = {}
    for m in re.finditer(
        r"res\s*\+=\s*vec4\(([^)]+)\)\s*\*\s*float\(LUMA_texOff\(vec2\((-?\d+)\s*,\s*(-?\d+)\)\)\);",
        body,
    ):
        dx, dy = int(m.group(2)), int(m.group(3))
        taps[(dx, dy)] = parse_vec4(m.group(1))
    if len(taps) != 25:
        raise ValueError(f"Expected 25 LUMA taps, got {len(taps)}")
    return taps


def extract_mat_taps(body: str) -> Dict[Tuple[str, int, int], List[float]]:
    taps: Dict[Tuple[str, int, int], List[float]] = {}
    for m in re.finditer(
        r"res\s*\+=\s*mat4(?:x4)?\(([^)]+)\)\s*\*\s*(\w+)_texOff\((?:vec2\((-?\d+)\s*,\s*(-?\d+)\)|0)\);",
        body,
    ):
        src = m.group(2)
        dx = int(m.group(3)) if m.group(3) is not None else 0
        dy = int(m.group(4)) if m.group(4) is not None else 0
        taps[(src, dx, dy)] = parse_mat4(m.group(1))
    return taps


EYE_BOUNDS_GLSL = """
    highp ivec2 sz = textureSize(t0, 0);
    highp ivec2 p = ivec2(gl_FragCoord.xy);
    highp ivec2 cellSz = sz / uGrid;
    highp ivec2 cell = min(p / max(cellSz, ivec2(1)), uGrid - ivec2(1));
    highp ivec2 lo = cell * cellSz;
    highp ivec2 hi = (cell + ivec2(1)) * cellSz - ivec2(1);
"""


def gen_feature_shader(p1: dict, p2: dict) -> str:
    b1, b2 = extract_bias(p1["body"]), extract_bias(p2["body"])
    t1, t2 = extract_luma_taps(p1["body"]), extract_luma_taps(p2["body"])
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform highp sampler2D t0;",
        "uniform highp ivec2 uGrid;",
        "layout(location=0) out vec4 o0;",
        "layout(location=1) out vec4 o1;",
        "float lumaAt(highp ivec2 q, highp ivec2 lo, highp ivec2 hi) {",
        "    vec3 c = texelFetch(t0, clamp(q, lo, hi), 0).rgb;",
        "    return dot(c, vec3(0.2126, 0.7152, 0.0722));",
        "}",
        "void main() {",
        EYE_BOUNDS_GLSL.strip(),
        f"    vec4 r0 = {fmt_vec4(b1)};",
        f"    vec4 r1 = {fmt_vec4(b2)};",
    ]
    for dx in range(-2, 3):
        for dy in range(-2, 3):
            lines.append(f"    {{ float y = lumaAt(p + ivec2({dx},{dy}), lo, hi);")
            lines.append(f"      r0 += {fmt_vec4(t1[(dx, dy)])} * y;")
            lines.append(f"      r1 += {fmt_vec4(t2[(dx, dy)])} * y; }}")
    lines.append("    o0 = r0;")
    lines.append("    o1 = r1;")
    lines.append("}")
    return "\n".join(lines) + "\n"


def gen_mapping_shader(p1: dict, p2: dict, src0: str, src1: str) -> str:
    b1, b2 = extract_bias(p1["body"]), extract_bias(p2["body"])
    a1, a2 = extract_prelu(p1["body"]), extract_prelu(p2["body"])
    if a1 is None or a2 is None:
        raise ValueError("Missing PReLU in mapping pass")
    t1, t2 = extract_mat_taps(p1["body"]), extract_mat_taps(p2["body"])
    if len(t1) != 18 or len(t2) != 18:
        raise ValueError(f"Expected 18 taps per mapping pass, got {len(t1)}, {len(t2)}")
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform sampler2D t0;",
        "uniform sampler2D t1;",
        "uniform highp ivec2 uGrid;",
        "layout(location=0) out vec4 o0;",
        "layout(location=1) out vec4 o1;",
        "void main() {",
        EYE_BOUNDS_GLSL.strip(),
        f"    vec4 r0 = {fmt_vec4(b1)};",
        f"    vec4 r1 = {fmt_vec4(b2)};",
    ]
    for dx in range(-1, 2):
        for dy in range(-1, 2):
            lines.append(f"    {{ highp ivec2 q = clamp(p + ivec2({dx},{dy}), lo, hi);")
            lines.append("      vec4 v0 = texelFetch(t0, q, 0);")
            lines.append("      vec4 v1 = texelFetch(t1, q, 0);")
            lines.append(f"      r0 += {fmt_mat4(t1[(src0, dx, dy)])} * v0 + {fmt_mat4(t1[(src1, dx, dy)])} * v1;")
            lines.append(f"      r1 += {fmt_mat4(t2[(src0, dx, dy)])} * v0 + {fmt_mat4(t2[(src1, dx, dy)])} * v1; }}")
    lines.append(f"    o0 = max(r0, vec4(0.0)) + {fmt_vec4(a1)} * min(r0, vec4(0.0));")
    lines.append(f"    o1 = max(r1, vec4(0.0)) + {fmt_vec4(a2)} * min(r1, vec4(0.0));")
    lines.append("}")
    return "\n".join(lines) + "\n"


def gen_residual_shader(p1: dict, p2: dict) -> str:
    b1, b2 = extract_bias(p1["body"]), extract_bias(p2["body"])
    a1, a2 = extract_prelu(p1["body"]), extract_prelu(p2["body"])
    if a1 is None or a2 is None:
        raise ValueError("Missing PReLU in residual pass")
    t1, t2 = extract_mat_taps(p1["body"]), extract_mat_taps(p2["body"])
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform sampler2D t0;",  # MODEL1
        "uniform sampler2D t1;",  # MODEL2
        "uniform sampler2D t2;",  # FEATURE1
        "uniform sampler2D t3;",  # FEATURE2
        "layout(location=0) out vec4 o0;",
        "layout(location=1) out vec4 o1;",
        "void main() {",
        "    highp ivec2 p = ivec2(gl_FragCoord.xy);",
        "    vec4 m0 = texelFetch(t0, p, 0);",
        "    vec4 m1 = texelFetch(t1, p, 0);",
        f"    vec4 r0 = {fmt_vec4(b1)} + {fmt_mat4(t1[('MODEL1', 0, 0)])} * m0 + {fmt_mat4(t1[('MODEL2', 0, 0)])} * m1 + texelFetch(t2, p, 0);",
        f"    vec4 r1 = {fmt_vec4(b2)} + {fmt_mat4(t2[('MODEL1', 0, 0)])} * m0 + {fmt_mat4(t2[('MODEL2', 0, 0)])} * m1 + texelFetch(t3, p, 0);",
        f"    o0 = max(r0, vec4(0.0)) + {fmt_vec4(a1)} * min(r0, vec4(0.0));",
        f"    o1 = max(r1, vec4(0.0)) + {fmt_vec4(a2)} * min(r1, vec4(0.0));",
        "}",
    ]
    return "\n".join(lines) + "\n"


def gen_subconv_shader(p: dict) -> str:
    b = extract_bias(p["body"])
    t = extract_mat_taps(p["body"])
    if len(t) != 18:
        raise ValueError(f"Expected 18 taps in subconv, got {len(t)}")
    lines = [
        "#version 300 es",
        "precision mediump float;",
        "precision mediump sampler2D;",
        "uniform sampler2D t0;",  # RES1
        "uniform sampler2D t1;",  # RES2
        "uniform highp ivec2 uGrid;",
        "out vec4 o0;",
        "void main() {",
        EYE_BOUNDS_GLSL.strip(),
        f"    vec4 r0 = {fmt_vec4(b)};",
    ]
    for dx in range(-1, 2):
        for dy in range(-1, 2):
            lines.append(f"    {{ highp ivec2 q = clamp(p + ivec2({dx},{dy}), lo, hi);")
            lines.append(f"      r0 += {fmt_mat4(t[('RES1', dx, dy)])} * texelFetch(t0, q, 0)")
            lines.append(f"          + {fmt_mat4(t[('RES2', dx, dy)])} * texelFetch(t1, q, 0); }}")
    lines.append("    o0 = r0;")
    lines.append("}")
    return "\n".join(lines) + "\n"


def emit_header(shaders: Dict[str, str], out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    parts = [
        "// Auto-generated from official FSRCNNX_x2_8-0-4-1.glsl (LGPL-3.0, Copyright igv).",
        "// Fused MRT GLES 3.0 passes with per-eye SBS/OU seam clamping.",
        "#pragma once",
        "#define PULSAR_HAS_FSRCNNX 1",
        "namespace ph {",
    ]
    for name, src in shaders.items():
        # GLSL ES 3.00 requires #version on the first line.
        parts.append(f'static constexpr const char* {name} = R"FSRCNNX({src})FSRCNNX";')
    parts.append("} // namespace ph\n")
    out_path.write_text("\n".join(parts), encoding="utf-8")


def main() -> int:
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <input.glsl> <output.h>", file=sys.stderr)
        return 2
    in_path = Path(sys.argv[1])
    out_path = Path(sys.argv[2])
    text = in_path.read_text(encoding="utf-8")
    passes = parse_mpv_passes(text)

    shaders = {
        "kFsrcnnxFeat": gen_feature_shader(passes["feature map 1"], passes["feature map 2"]),
        "kFsrcnnxMap1": gen_mapping_shader(passes["mapping 1_1"], passes["mapping 1_2"], "FEATURE1", "FEATURE2"),
        "kFsrcnnxMap2": gen_mapping_shader(passes["mapping 2_1"], passes["mapping 2_2"], "MODEL21", "MODEL22"),
        "kFsrcnnxMap3": gen_mapping_shader(passes["mapping 3_1"], passes["mapping 3_2"], "MODEL1", "MODEL2"),
        "kFsrcnnxMap4": gen_mapping_shader(passes["mapping 4_1"], passes["mapping 4_2"], "MODEL21", "MODEL22"),
        "kFsrcnnxRes": gen_residual_shader(passes["sub-band residuals 1"], passes["sub-band residuals 2"]),
        "kFsrcnnxSub": gen_subconv_shader(passes["sub-pixel convolution 1"]),
    }
    emit_header(shaders, out_path)
    total_bytes = out_path.stat().st_size
    print(f"Generated {out_path} ({total_bytes} bytes, {len(shaders)} fused MRT GLES 3.0 passes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
