#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Generate the deterministic R21 blue-block bisection SPIR-V bundle.

All generated modules target Vulkan 1.1 and are validated with spirv-val.
No private paths, device serials, or opaque archived shaders are embedded here.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import shutil
import struct
import subprocess
import sys


def fnv1a64(data: bytes) -> str:
    h = (0xCBF29CE4 << 32) | 0x84222325
    mask = (1 << 64) - 1
    for b in data:
        h = ((h ^ b) * 0x100000001B3) & mask
    return f"{h:016x}"


def find_shader_tool(name: str) -> str:
    found = shutil.which(name)
    if found:
        return found
    candidates = [
        Path.home() / "android-ndk-r29/shader-tools/linux-x86_64" / name,
    ]
    for c in candidates:
        if c.is_file():
            return str(c)
    raise FileNotFoundError(f"missing shader tool: {name}")


# Exact public Niri 26.04 empty-overview shadow draw 0 constants (55 floats:
# 18 VS + 37 FS), matched against phase3/phase4 reference fixtures.
# Public synthetic geometry only; no user pixels or account data.
NIRI_DRAW0_FS_UBO = [
    1.0,                                                   # 0: niri_alpha
    1.0,                                                   # 1: niri_scale
    0.0, 0.0, 0.0, 80.0 / 255.0,                           # 2..5: shadow_color
    346.0 / 27.0,                                          # 6: sigma
    1370.0, 0.0, 0.0, 0.0, 53.0, 0.0, -39.0, 692.0, 1.0,  # 7..15: input_to_geo
    1292.0, 706.0,                                         # 16..17: geo_size
    0.0, 0.0, 0.0, 0.0,                                    # 18..21: corner_radius
    1370.0, 0.0, 0.0, 0.0, 53.0, 0.0, -46.0, 692.0, 1.0,  # 22..30: window_input_to_geo
    1278.0, 692.0,                                         # 31..32: window_geo_size
    0.0, 0.0, 0.0, 0.0,                                    # 33..36: window_corner_radius
    0.0, 0.0, 0.0,                                         # 37..39: padding to 40 u32s
]

QUAD_VS_GLSL = """#version 450
layout(location = 0) out vec2 uv;
void main() {
    vec2 p = vec2((gl_VertexIndex == 1) ? 3.0 : -1.0,
                  (gl_VertexIndex == 2) ? 3.0 : -1.0);
    uv = vec2((gl_VertexIndex == 1) ? 2.0 : 0.0,
              (gl_VertexIndex == 2) ? 2.0 : 0.0);
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

S0_CONST_FS = """#version 450
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
void main() {
    outColor = vec4(0.125, 0.25, 0.5, 0.75);
}
"""

S1_INTERP_FS = """#version 450
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
void main() {
    outColor = vec4(uv.x, uv.y, 1.0 - uv.x, 1.0);
}
"""

S2A_STD140_VEC4_FS = """#version 450
layout(set = 0, binding = 4, std140) uniform Block {
    vec4 data[10];
} u;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
void main() {
    outColor = u.data[0];
}
"""

# Portable std140 uvec4[10] packing: eliminates ArrayStride 4 entirely.
S2G_STD140_UVEC4_FS = """#version 450
layout(set = 0, binding = 4, std140) uniform Block {
    uvec4 data[10];
} u;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
float loadScalar(uint idx) {
    return uintBitsToFloat(u.data[idx >> 2u][idx & 3u]);
}
void main() {
    outColor = vec4(loadScalar(2u), loadScalar(3u), loadScalar(4u), loadScalar(5u));
}
"""

# Full Niri shadow ALU math (erf polynomial + Exp2 + Sqrt + smoothstep + corner select)
# with ZERO UBO reads (all inputs baked as constants) to isolate Adreno ALU/compiler bugs.
SHADOW_MATH_BODY = """
float erf_approx(float x) {
    float a = abs(x);
    float b = 1.0 + (0.278393 + (0.230389 + 0.078108 * a * a) * a) * a;
    float b2 = b * b;
    float s = sign(x);
    return s - s / (b2 * b2);
}
float eval_shadow(vec2 p_in, vec2 geo_size, float sigma, float shadow_a, vec2 win_size) {
    vec2 half_g = geo_size * 0.5;
    vec2 p = p_in - half_g;
    float low = p.y - half_g.y;
    float start = min(max(-3.0 * sigma, low), p_in.y);
    float end = min(max(3.0 * sigma, low), p_in.y);
    float step = (end - start) * 0.25;
    float dx = inversesqrt(2.0) / sigma;
    float sum = 0.0;
    float norm = sqrt(6.2831853) * sigma;
    for (int i = 0; i < 4; i++) {
        float y = start + (float(i) + 0.5) * step;
        float r = max(0.0, half_g.x);
        float fx = 0.5 * (0.5 * (1.0 + erf_approx((p.x + r) * dx))
                        - 0.5 * (1.0 + erf_approx((p.x - r) * dx)));
        float fy = exp2(-(y * y) / (2.0 * sigma * sigma) * 1.44269504) / norm;
        sum += fx * fy;
    }
    float alpha = shadow_a * step * sum;
    float mask = (win_size.x != 0.0 && p_in.x >= 0.0 && p_in.y >= 0.0
                  && p_in.x <= win_size.x && p_in.y <= win_size.y) ? 0.0 : 1.0;
    return alpha * mask;
}
"""

S3A_MATH_CONST_FS = """#version 450
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
""" + SHADOW_MATH_BODY + """
void main() {
    vec2 geo_pos = vec2(1370.0 * uv.x - 39.0, 53.0 * uv.y + 692.0);
    float a = eval_shadow(geo_pos, vec2(1292.0, 706.0), 12.8148146, 80.0 / 255.0, vec2(1278.0, 692.0));
    outColor = vec4(0.0, 0.0, 0.0, a);
}
"""

S3B_MATH_STD140_FS = """#version 450
layout(set = 0, binding = 4, std140) uniform Block {
    uvec4 data[10];
} u;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;
float loadScalar(uint idx) {
    return uintBitsToFloat(u.data[idx >> 2u][idx & 3u]);
}
""" + SHADOW_MATH_BODY + """
void main() {
    vec2 geo_pos = vec2(loadScalar(7u) * uv.x + loadScalar(10u) * uv.y + loadScalar(13u),
                        loadScalar(8u) * uv.x + loadScalar(11u) * uv.y + loadScalar(14u));
    vec2 geo_size = vec2(loadScalar(16u), loadScalar(17u));
    vec2 win_size = vec2(loadScalar(31u), loadScalar(32u));
    float sigma = loadScalar(6u);
    vec4 sc = vec4(loadScalar(2u), loadScalar(3u), loadScalar(4u), loadScalar(5u));
    float a = eval_shadow(geo_pos, geo_size, sigma, sc.a, win_size);
    float niri_alpha = loadScalar(0u);
    outColor = vec4(sc.rgb * a, a) * niri_alpha;
}
"""


# Hand-crafted SPIR-V 1.3 assembly matching the exact Niri / Zink scalar UBO pattern:
# OpDecorate %_arr_uint_40 ArrayStride 4 inside Uniform storage class.
def spvasm_scalar_u32(use_struct_array: bool, bitcast_outer_idx: bool, dynamic_idx: bool) -> str:
    outer_type = """%_arr_ubo_1 = OpTypeArray %ubo_struct %uint_1
%_ptr_Uniform_arr_ubo_1 = OpTypePointer Uniform %_arr_ubo_1
%uniform_0_32 = OpVariable %_ptr_Uniform_arr_ubo_1 Uniform""" if use_struct_array else """%_ptr_Uniform_ubo_struct = OpTypePointer Uniform %ubo_struct
%uniform_0_32 = OpVariable %_ptr_Uniform_ubo_struct Uniform"""

    if use_struct_array:
        outer_idx_setup = (
            "%idx_outer = OpBitcast %uint %float_0\n" if bitcast_outer_idx else "%idx_outer = OpCopyObject %uint %uint_0\n"
        )
        base_ac = (
            "%struct_ptr = OpAccessChain %_ptr_Uniform_ubo_struct %uniform_0_32 %idx_outer\n"
            "%arr_ptr = OpAccessChain %_ptr_Uniform_arr_u32_40 %struct_ptr %uint_0\n"
        )
    else:
        outer_idx_setup = ""
        base_ac = "%arr_ptr = OpAccessChain %_ptr_Uniform_arr_u32_40 %uniform_0_32 %uint_0\n"

    extra_types = ""
    if dynamic_idx:
        # uv.x < 0.5 -> base=2 (expects 3,4,5,6); uv.x >= 0.5 -> base=6 (expects 7,8,9,10)
        idx_block = """%uv = OpLoad %v2float %in_uv
%uvx = OpCompositeExtract %float %uv 0
%hi = OpFOrdGreaterThanEqual %bool %uvx %float_0_5
%base = OpSelect %uint %hi %uint_6 %uint_2
%i0 = OpCopyObject %uint %base
%i1 = OpIAdd %uint %base %uint_1
%i2 = OpIAdd %uint %base %uint_2
%i3 = OpIAdd %uint %base %uint_3"""
        extra_types = """%bool = OpTypeBool
%float_0_5 = OpConstant %float 0.5
%uint_6 = OpConstant %uint 6
"""
    else:
        idx_block = """%i0 = OpCopyObject %uint %uint_2
%i1 = OpCopyObject %uint %uint_3
%i2 = OpCopyObject %uint %uint_4
%i3 = OpCopyObject %uint %uint_5"""

    struct_ptr_type = "%_ptr_Uniform_ubo_struct = OpTypePointer Uniform %ubo_struct\n" if use_struct_array else ""
    return f"""; SPIR-V
; Version: 1.3
; Generator: Khronos; 0
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %in_uv %out_color
               OpExecutionMode %main OriginUpperLeft
               OpDecorate %in_uv Location 0
               OpDecorate %out_color Location 0
               OpDecorate %_arr_u32_40 ArrayStride 4
               OpDecorate %ubo_struct Block
               OpMemberDecorate %ubo_struct 0 Offset 0
               OpDecorate %uniform_0_32 DescriptorSet 0
               OpDecorate %uniform_0_32 Binding 4
       %void = OpTypeVoid
       %fn_t = OpTypeFunction %void
       %uint = OpTypeInt 32 0
      %float = OpTypeFloat 32
    %v2float = OpTypeVector %float 2
    %v4float = OpTypeVector %float 4
     %v4uint = OpTypeVector %uint 4
     %uint_0 = OpConstant %uint 0
     %uint_1 = OpConstant %uint 1
     %uint_2 = OpConstant %uint 2
     %uint_3 = OpConstant %uint 3
     %uint_4 = OpConstant %uint 4
     %uint_5 = OpConstant %uint 5
    %uint_40 = OpConstant %uint 40
    %float_0 = OpConstant %float 0
{extra_types}%_arr_u32_40 = OpTypeArray %uint %uint_40
 %ubo_struct = OpTypeStruct %_arr_u32_40
{struct_ptr_type}%_ptr_Uniform_arr_u32_40 = OpTypePointer Uniform %_arr_u32_40
%_ptr_Uniform_uint = OpTypePointer Uniform %uint
%_ptr_Input_v2float = OpTypePointer Input %v2float
%_ptr_Output_v4float = OpTypePointer Output %v4float
      %in_uv = OpVariable %_ptr_Input_v2float Input
  %out_color = OpVariable %_ptr_Output_v4float Output
{outer_type}
       %main = OpFunction %void None %fn_t
      %entry = OpLabel
{outer_idx_setup}{base_ac}{idx_block}
        %p0 = OpAccessChain %_ptr_Uniform_uint %arr_ptr %i0
        %w0 = OpLoad %uint %p0
        %p1 = OpAccessChain %_ptr_Uniform_uint %arr_ptr %i1
        %w1 = OpLoad %uint %p1
        %p2 = OpAccessChain %_ptr_Uniform_uint %arr_ptr %i2
        %w2 = OpLoad %uint %p2
        %p3 = OpAccessChain %_ptr_Uniform_uint %arr_ptr %i3
        %w3 = OpLoad %uint %p3
       %vec = OpCompositeConstruct %v4uint %w0 %w1 %w2 %w3
       %col = OpBitcast %v4float %vec
               OpStore %out_color %col
               OpReturn
               OpFunctionEnd
"""


SPVASM_SCALAR_F32 = """; SPIR-V
; Version: 1.3
; Generator: Khronos; 0
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %in_uv %out_color
               OpExecutionMode %main OriginUpperLeft
               OpDecorate %in_uv Location 0
               OpDecorate %out_color Location 0
               OpDecorate %_arr_f32_40 ArrayStride 4
               OpDecorate %ubo_struct Block
               OpMemberDecorate %ubo_struct 0 Offset 0
               OpDecorate %uniform_0_32 DescriptorSet 0
               OpDecorate %uniform_0_32 Binding 4
       %void = OpTypeVoid
       %fn_t = OpTypeFunction %void
       %uint = OpTypeInt 32 0
      %float = OpTypeFloat 32
    %v2float = OpTypeVector %float 2
    %v4float = OpTypeVector %float 4
     %uint_0 = OpConstant %uint 0
     %uint_2 = OpConstant %uint 2
     %uint_3 = OpConstant %uint 3
     %uint_4 = OpConstant %uint 4
     %uint_5 = OpConstant %uint 5
    %uint_40 = OpConstant %uint 40
%_arr_f32_40 = OpTypeArray %float %uint_40
 %ubo_struct = OpTypeStruct %_arr_f32_40
%_ptr_Uniform_ubo_struct = OpTypePointer Uniform %ubo_struct
%_ptr_Uniform_arr_f32_40 = OpTypePointer Uniform %_arr_f32_40
%_ptr_Uniform_float = OpTypePointer Uniform %float
%_ptr_Input_v2float = OpTypePointer Input %v2float
%_ptr_Output_v4float = OpTypePointer Output %v4float
      %in_uv = OpVariable %_ptr_Input_v2float Input
  %out_color = OpVariable %_ptr_Output_v4float Output
%uniform_0_32 = OpVariable %_ptr_Uniform_ubo_struct Uniform
       %main = OpFunction %void None %fn_t
      %entry = OpLabel
    %arr_ptr = OpAccessChain %_ptr_Uniform_arr_f32_40 %uniform_0_32 %uint_0
        %p0 = OpAccessChain %_ptr_Uniform_float %arr_ptr %uint_2
        %f0 = OpLoad %float %p0
        %p1 = OpAccessChain %_ptr_Uniform_float %arr_ptr %uint_3
        %f1 = OpLoad %float %p1
        %p2 = OpAccessChain %_ptr_Uniform_float %arr_ptr %uint_4
        %f2 = OpLoad %float %p2
        %p3 = OpAccessChain %_ptr_Uniform_float %arr_ptr %uint_5
        %f3 = OpLoad %float %p3
       %col = OpCompositeConstruct %v4float %f0 %f1 %f2 %f3
               OpStore %out_color %col
               OpReturn
               OpFunctionEnd
"""


def compile_glsl(glslc: str, stage: str, source: str, out_path: Path) -> None:
    tmp = out_path.with_suffix(f".{stage}")
    tmp.write_text(source, encoding="utf-8")
    try:
        subprocess.run(
            [glslc, "--target-env=vulkan1.1", f"-fshader-stage={stage}", str(tmp), "-o", str(out_path)],
            check=True,
        )
    finally:
        tmp.unlink(missing_ok=True)


def assemble_spv(spirv_as: str, source: str, out_path: Path) -> None:
    tmp = out_path.with_suffix(".spvasm")
    tmp.write_text(source, encoding="utf-8")
    try:
        subprocess.run([spirv_as, "--target-env", "vulkan1.1", str(tmp), "-o", str(out_path)], check=True)
    finally:
        tmp.unlink(missing_ok=True)


def validate_spv(spirv_val: str, path: Path, allow_scalar: bool = False) -> None:
    cmd = [spirv_val, "--target-env", "vulkan1.1"]
    if allow_scalar:
        cmd.append("--scalar-block-layout")
    cmd.append(str(path))
    subprocess.run(cmd, check=True)


def build_bundle(out_dir: Path, niri_spv_dir: Path | None = None) -> dict:
    glslc = find_shader_tool("glslc")
    spirv_as = find_shader_tool("spirv-as")
    spirv_val = find_shader_tool("spirv-val")
    out_dir.mkdir(parents=True, exist_ok=True)

    vs_path = out_dir / "quad_vs.spv"
    compile_glsl(glslc, "vertex", QUAD_VS_GLSL, vs_path)
    validate_spv(spirv_val, vs_path)
    vs_bytes = vs_path.read_bytes()

    specs = [
        ("s0_const", "glsl", S0_CONST_FS, "none", "none", "const", False, False),
        ("s1_interp", "glsl", S1_INTERP_FS, "none", "none", "interp", False, False),
        ("s2a_ubo_std140_vec4", "glsl", S2A_STD140_VEC4_FS, "set", "std140", "canary_0_3", False, False),
        ("s2b_ubo_scalar_u32_static", "spvasm", spvasm_scalar_u32(True, False, False), "set", "scalar4", "canary_2_5", True, False),
        ("s2c_ubo_scalar_u32_bitcast_idx", "spvasm", spvasm_scalar_u32(True, True, False), "set", "scalar4", "canary_2_5", True, False),
        ("s2d_ubo_scalar_u32_dynamic", "spvasm", spvasm_scalar_u32(True, True, True), "set", "scalar4", "canary_dyn", True, False),
        ("s2e_ubo_scalar_u32_nostructarr", "spvasm", spvasm_scalar_u32(False, False, False), "set", "scalar4", "canary_2_5", True, False),
        ("s2f_ubo_scalar_f32_static", "spvasm", SPVASM_SCALAR_F32, "set", "scalar4", "canary_2_5", True, False),
        ("s2g_ubo_std140_uvec4_packed", "glsl", S2G_STD140_UVEC4_FS, "set", "std140", "canary_2_5", False, False),
        ("s2h_ubo_scalar_u32_niri_const", "spvasm", spvasm_scalar_u32(True, True, False), "set", "scalar4", "niri_color", True, False),
        ("s2i_ubo_scalar_u32_pushdesc", "spvasm", spvasm_scalar_u32(True, True, False), "push", "scalar4", "canary_2_5", True, True),
        ("s3a_math_const", "glsl", S3A_MATH_CONST_FS, "none", "none", "math_const", False, False),
        ("s3b_math_std140_uvec4", "glsl", S3B_MATH_STD140_FS, "set", "std140", "math_niri", False, False),
    ]

    cases = []
    for name, kind, src, bind_mode, layout_mode, expect, req_scalar, req_push in specs:
        fs_path = out_dir / f"{name}_fs.spv"
        if kind == "glsl":
            compile_glsl(glslc, "fragment", src, fs_path)
        else:
            assemble_spv(spirv_as, src, fs_path)
        validate_spv(spirv_val, fs_path, allow_scalar=req_scalar)
        fs_bytes = fs_path.read_bytes()
        cases.append({
            "name": name,
            "vs": vs_path.name,
            "vsSha256": hashlib.sha256(vs_bytes).hexdigest(),
            "vsFnv1a64": fnv1a64(vs_bytes),
            "fs": fs_path.name,
            "fsSha256": hashlib.sha256(fs_bytes).hexdigest(),
            "fsFnv1a64": fnv1a64(fs_bytes),
            "bindMode": bind_mode,
            "layoutMode": layout_mode,
            "expect": expect,
            "requiresScalar": req_scalar,
            "requiresPushDescriptor": req_push,
        })

    if niri_spv_dir is not None:
        # Optional external replay of exact archived Niri GLSL450 1.3 VS/FS pair.
        niri_vs = niri_spv_dir / "spv_5f8332705319e730_orig.spv"  # hash-named archive dump
        niri_fs = niri_spv_dir / "spv_678cc1c4f9a1cb07_orig.spv"  # hash-named archive dump
        if niri_vs.is_file() and niri_fs.is_file():
            dst_vs = out_dir / "niri_exact_vs.spv"
            dst_fs = out_dir / "niri_exact_fs.spv"
            shutil.copyfile(niri_vs, dst_vs)
            shutil.copyfile(niri_fs, dst_fs)
            for p in (dst_vs, dst_fs):
                validate_spv(spirv_val, p, allow_scalar=True)
            vb, fb = dst_vs.read_bytes(), dst_fs.read_bytes()
            cases.append({
                "name": "s3c_niri_exact_spirv_note",
                "vs": dst_vs.name,
                "vsSha256": hashlib.sha256(vb).hexdigest(),
                "vsFnv1a64": fnv1a64(vb),
                "fs": dst_fs.name,
                "fsSha256": hashlib.sha256(fb).hexdigest(),
                "fsFnv1a64": fnv1a64(fb),
                "bindMode": "archived_only",
                "layoutMode": "scalar4",
                "expect": "external_replay",
                "requiresScalar": True,
                "requiresPushDescriptor": False,
            })

    manifest = {
        "schema": "orchestella.r21_bisect.v1",
        "targetEnv": "vulkan1.1",
        "niriDraw0FsUboHex": [struct.pack("<f", x).hex() for x in NIRI_DRAW0_FS_UBO],
        "cases": cases,
    }
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def cpu_erf_approx(x: float) -> float:
    a = abs(x)
    b = 1.0 + (0.278393 + (0.230389 + 0.078108 * a * a) * a) * a
    b2 = b * b
    s = 1.0 if x > 0.0 else (-1.0 if x < 0.0 else 0.0)
    return s - s / (b2 * b2)


def cpu_eval_shadow(uvx: float, uvy: float) -> tuple[float, float, float, float]:
    px = 1370.0 * uvx - 39.0
    py = 53.0 * uvy + 692.0
    half_gx, half_gy = 646.0, 353.0
    lx, ly = px - half_gx, py - half_gy
    sigma = 12.814814567565918
    low = ly - half_gy
    start = min(max(-3.0 * sigma, low), py)
    end = min(max(3.0 * sigma, low), py)
    step = (end - start) * 0.25
    dx = (1.0 / math.sqrt(2.0)) / sigma
    norm = math.sqrt(2.0 * math.pi) * sigma
    total = 0.0
    for i in range(4):
        y = start + (i + 0.5) * step
        r = max(0.0, half_gx)
        fx = 0.5 * (0.5 * (1.0 + cpu_erf_approx((lx + r) * dx))
                    - 0.5 * (1.0 + cpu_erf_approx((lx - r) * dx)))
        fy = math.exp(-(y * y) / (2.0 * sigma * sigma)) / norm
        total += fx * fy
    alpha = (80.0 / 255.0) * step * total
    mask = 0.0 if (0.0 <= px <= 1278.0 and 0.0 <= py <= 692.0) else 1.0
    return (0.0, 0.0, 0.0, alpha * mask)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--niri-spv-dir", type=Path, default=None)
    args = parser.parse_args()
    manifest = build_bundle(args.out_dir, args.niri_spv_dir)
    print(json.dumps({"cases": len(manifest["cases"]), "outDir": str(args.out_dir)}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
