#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Isolated, deterministic GLES software control. No Android or real desktop input.

Build build_niri_shm_present.sh --test first. Point NIRI_SHM_TEST_LIBRARY at the
native adapter and run this file with python3 -B. The peer owns both socket
ends and reads only the synthetic frames. This cannot qualify a GPU desktop.
"""
import ctypes as c
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile

import gfx_layered_harness as gfx
import niri_dms_session as niri
from test_niri_shm_present import draw, receive_frames

W, H = 128, 96
POSITIONS = (32, 40, 32)
VARIANTS = ("damage", "scissor", "load", "straight", "opaque_shadow", "padded", "finish", "fresh")


def render(proc, swap):
    u, i, p = c.c_uint, c.c_int, c.c_void_p
    variant = sys.argv[2]
    renderer = proc("glGetString", c.c_char_p, u)(0x1F01).decode()
    print(renderer, flush=True)
    program = proc("glCreateProgram", u)()
    for kind, src in (
        (0x8B31, b"""#version 300 es
        void main() {
            vec2 v = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(2.0 * v - 1.0, 0.0, 1.0);
        }"""),
        (0x8B30, b"""#version 300 es
        precision highp float;
        uniform int leftX;
        uniform bool straight;
        uniform bool opaqueShadow;
        uniform bool paintBackground;
        out vec4 color;
        void main() {
            if (paintBackground) {
                color = vec4(vec3(38.0 / 255.0), 1.0);
                return;
            }
            ivec2 xy = ivec2(gl_FragCoord.xy);
            int x = xy.x - leftX;
            int y = 95 - xy.y - 24;
            if (x < 0 || y < 0 || x >= 80 || y >= 64) discard;
            int d = max(x - 64, y - 48);
            if (d < 0) color = vec4(vec3((straight ? 90.0 : 45.0) / 255.0), 0.5);
            else {
                float alpha = float(16 - d) / 64.0;
                color = opaqueShadow ? vec4(vec3(38.0 / 255.0 * (1.0 - alpha)), 1.0)
                                     : vec4(0.0, 0.0, 0.0, alpha);
            }
        }""")):
        shader = proc("glCreateShader", u, u)(kind)
        proc("glShaderSource", None, u, i, p, p)(shader, 1, c.byref(c.c_char_p(src)), None)
        proc("glCompileShader", None, u)(shader)
        proc("glAttachShader", None, u, u)(program, shader)
        proc("glDeleteShader", None, u)(shader)
    proc("glLinkProgram", None, u)(program)
    linked = i()
    proc("glGetProgramiv", None, u, u, p)(program, 0x8B82, c.byref(linked))
    if not linked.value:
        raise RuntimeError("GLES program did not link")
    proc("glUseProgram", None, u)(program)
    uniform = proc("glUniform1i", None, i, i)
    location = proc("glGetUniformLocation", i, u, c.c_char_p)
    straight = variant == "straight"
    uniform(location(program, b"straight"), int(straight))
    uniform(location(program, b"opaqueShadow"), int(variant == "opaque_shadow"))
    proc("glEnable", None, u)(0x0BE2)  # GL_BLEND
    proc("glBlendFuncSeparate", None, u, u, u, u)(0x0302 if straight else 1, 0x0303, 1, 0x0303)
    proc("glDisable", None, u)(0x0BD0)  # GL_DITHER
    proc("glViewport", None, i, i, i, i)(0, 0, W, H)
    bind = proc("glBindFramebuffer", None, u, u)
    fbo, rb = u(), u()
    for seq, left in enumerate(POSITIONS, 1):
        # Persistent RGBA8 backing store. Never assume preserved EGL back buffers.
        if seq == 1 or variant == "fresh":
            proc("glGenFramebuffers", None, i, p)(1, c.byref(fbo))
            proc("glGenRenderbuffers", None, i, p)(1, c.byref(rb))
            proc("glBindRenderbuffer", None, u, u)(0x8D41, rb)
            proc("glRenderbufferStorage", None, u, u, i, i)(0x8D41, 0x8058, W, H)
            bind(0x8D40, fbo)
            proc("glFramebufferRenderbuffer", None, u, u, u, u)(0x8D40, 0x8CE0, 0x8D41, rb)
            if proc("glCheckFramebufferStatus", u, u)(0x8D40) != 0x8CD5:
                raise RuntimeError("incomplete backing store")
        bind(0x8D40, fbo)
        full = (0, 0, W, H)
        dirty = (32, 8, 88, 64) if seq > 1 else full
        proc("glEnable", None, u)(0x0C11)
        proc("glScissor", None, i, i, i, i)(*(dirty if variant == "scissor" else full))
        if variant == "load" and seq > 1:
            # Reuse the defined backing store without glClear. The actual
            # Vulkan loadOp must be observed separately in a bridge trace.
            uniform(location(program, b"paintBackground"), 1)
            proc("glDrawArrays", None, u, i, i)(4, 0, 3)
            uniform(location(program, b"paintBackground"), 0)
        else:
            proc("glClearColor", None, *([c.c_float] * 4))(*([38 / 255] * 3), 1)
            proc("glClear", None, u)(0x4000)
        uniform(location(program, b"leftX"), left)
        proc("glDrawArrays", None, u, i, i)(4, 0, 3)
        proc("glDisable", None, u)(0x0C11)
        stride = W + (7 if variant == "padded" else 0)
        proc("glPixelStorei", None, u, i)(0x0D02, stride)
        pixels = (c.c_ubyte * (stride * H * 4))()
        proc("glReadPixels", None, i, i, i, i, u, u, p)(0, 0, W, H, 0x1908, 0x1401, pixels)
        rows = b"".join(bytes(pixels[y * stride * 4:(y * stride + W) * 4]) for y in reversed(range(H)))
        rgb = bytearray(W * H * 3)
        rgb[0::3], rgb[1::3], rgb[2::3] = rows[0::4], rows[1::4], rows[2::4]
        print(hashlib.sha256(rgb).hexdigest(), flush=True)
        bind(0x8CA9, 0)
        proc("glBlitFramebuffer", None, *([i] * 8), u, u)(0, 0, W, H, 0, 0, W, H, 0x4000, 0x2600)
        bind(0x8D40, 0)
        if proc("glGetError", u)() or not swap(dirty if variant == "damage" else full):
            raise RuntimeError(f"draw or swap failed at {seq}")
        if variant == "fresh" or seq == len(POSITIONS):
            proc("glDeleteFramebuffers", None, i, p)(1, c.byref(fbo))
            proc("glDeleteRenderbuffers", None, i, p)(1, c.byref(rb))
    proc("glDeleteProgram", None, u)(program)


def reference(left):
    pixels = bytearray()
    for y in range(H):
        for x in range(W):
            value = 38
            if left <= x < left + 80 and 24 <= y < 88:
                d = max(x - left - 64, y - 72)
                value = 64 if d < 0 else round(38 * (1 - (16 - d) / 64))
            pixels.extend([value] * 3)
    return pixels


def run_case(variant, *, icd=None, port=None, token_file=None):
    with tempfile.TemporaryDirectory() as root, tempfile.TemporaryFile() as trace:
        folder = Path(root)
        (folder / "niri").symlink_to(sys.executable)
        command = niri.compositor_command(folder, {"PATH": root}, Path(os.environ["NIRI_SHM_TEST_LIBRARY"]))
        peer, child = socket.socketpair()
        with peer, child:
            peer.settimeout(10)
            env = dict(PATH="/usr/bin:/bin", XDG_RUNTIME_DIR=root, WAYLAND_SOCKET=str(child.fileno()),
                       MESA_SHADER_CACHE_DISABLE="true", LP_NUM_THREADS="2", OE_PRESENT_TRACE_REGIONS="1",
                       OE_PRESENT_GL_FINISH=str(int(variant == "finish")))
            if icd is None:
                env.update(LIBGL_ALWAYS_SOFTWARE="1", MESA_LOADER_DRIVER_OVERRIDE="swrast",
                           GALLIUM_DRIVER="llvmpipe")
            else:
                env.update(MESA_LOADER_DRIVER_OVERRIDE="zink", GALLIUM_DRIVER="zink", LIBGL_ALWAYS_SOFTWARE="1",
                           VK_DRIVER_FILES=str(icd), VK_ICD_FILENAMES=str(icd))
                if port is not None:
                    env.update(ORCHESTELLA_VK_HOST="127.0.0.1", ORCHESTELLA_VK_PORT=str(port),
                               ORCHESTELLA_VK_TOKEN_FILE=str(token_file), ORCHESTELLA_VK_WAYLAND_TRACE="1",
                               ORCHESTELLA_VK_HOST_COMPOSITE="0")
            with subprocess.Popen([*command, "-B", __file__, "--draw", variant], env=env,
                                  pass_fds=[child.fileno()], stdout=subprocess.PIPE, stderr=trace) as proc:
                child.close()
                try:
                    frames = receive_frames(peer, full=True)
                    out, _ = proc.communicate(timeout=5)
                finally:
                    if proc.poll() is None:
                        proc.kill()
            trace.seek(0)
            lines = trace.read().decode().splitlines()
            if proc.returncode:
                raise RuntimeError((variant, proc.returncode, lines[-20:]))
    renderer, *hashes = out.decode().splitlines()
    expected = niri.BRIDGE if port is not None else "llvmpipe"
    if expected not in renderer or ("zink" in renderer.lower()) != (icd is not None):
        raise RuntimeError(f"Unexpected renderer: {renderer}")
    commits = [m for line in lines if (m := niri.PRESENTER_COMMIT.fullmatch(line))]
    diags = [gfx._parse_kv_fields(line) for line in lines if niri.PRESENTER_DIAG.fullmatch(line)]
    if not all(len(items) == len(POSITIONS) for items in (hashes, frames, commits, diags)):
        raise RuntimeError("incomplete draw, diagnostic, commit or outer output")
    samples = []
    for k, (left, pixels) in enumerate(zip(POSITIONS, frames)):
        ref = reference(left)
        maximum = max(abs(a - b) for a, b in zip(ref, pixels, strict=True))
        grid = gfx._grid_digest(pixels, W, H)
        digest = hashlib.sha256(pixels).hexdigest()
        ok = (maximum <= 1 and digest == hashes[k] and grid == commits[k][3] == diags[k]["hash"]
              and commits[k][1] == commits[0][1] and int(commits[k][2]) == k + 1
              and (int(diags[k]["w"]), int(diags[k]["h"])) == (W, H)
              and diags[k]["chroma"] == "0" and int(diags[k]["seq"]) == k + 1)
        first = next((i // 3 for i, (a, b) in enumerate(zip(ref, pixels)) if abs(a - b) > 1), None)
        samples.append(dict(seq=k+1, left=left, renderer=renderer, max_error=maximum, draw=hashes[k],
                            first_xy=None if first is None else [first % W, first // W],
                            precommit=commits[k][3], outer_grid=grid, outer=digest, ok=ok))
    return samples


def run_pairs(count, **backend):
    runs = []
    for variable in VARIANTS:
        for pair in range(count):
            cases = ("control", variable)
            for variant in (cases if pair % 2 == 0 else reversed(cases)):
                samples = run_case(variant, **backend)
                bad = next((s["seq"] for s in samples if not s["ok"]), None)
                runs.append(dict(variable=variable, pair=pair+1, variant=variant, first_bad=bad,
                                 last_good=bad-1 if bad and bad > 1 else None, samples=samples))
                if bad:
                    return dict(ok=False, runs=runs)
    return dict(ok=True, runs=runs)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--draw"]:
        draw(render)
    else:
        result = run_pairs(3)
        print(json.dumps(dict(backend="software", width=W, height=H, format="RGBA8", **result)))
        sys.exit(0 if result["ok"] else 1)
