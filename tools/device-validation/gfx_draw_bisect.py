#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offscreen GLES 3 12-draw bisection reproducer for Niri/Zink Adreno hangs.

Mirrors the single-render-pass, 12-draw alpha-blended textured quad pattern
observed in R13 D3 (seq=17: rp=1 draw=12 pd=12 bar=1) without Wayland WSI.
Defaults to the full 12-draw scene; pass --max-draws 1..12 to bisect.
"""
import argparse
import ctypes as c
import sys
import time


def run(max_draws: int, frames: int, require_driver: bool, width: int, height: int) -> int:
    ptr, uint, integer, string = c.c_void_p, c.c_uint, c.c_int, c.c_char_p
    get = c.CDLL("libEGL.so.1").eglGetProcAddress
    get.restype, get.argtypes = ptr, [string]

    def proc(name, result, *args):
        address = get(name.encode("ascii"))
        if not address:
            raise RuntimeError(f"missing:{name}")
        return c.CFUNCTYPE(result, *args)(address)

    def check(ok, stage):
        if not ok:
            raise RuntimeError(stage)

    display = proc("eglGetPlatformDisplayEXT", ptr, uint, ptr, ptr)(0x31DD, None, None)
    check(display and proc("eglInitialize", uint, ptr, ptr, ptr)(display, None, None), "display")
    context = proc("eglCreateContext", ptr, ptr, ptr, ptr, ptr)(
        display, None, None, (integer * 3)(0x3098, 3, 0x3038)
    )
    current = proc("eglMakeCurrent", uint, ptr, ptr, ptr, ptr)
    check(context and current(display, None, None, context), "context")
    renderer = proc("glGetString", string, uint)(0x1F01) or b""
    bridge = renderer.lower().startswith(b"zink ") and b"Orchestella Virtual Vulkan GPU (Host NDK)" in renderer
    print(f"bisect renderer={'bridge' if bridge else 'other'}", flush=True)
    if require_driver:
        check(bridge, "renderer")

    rgba, byte, tex, fb = 0x1908, 0x1401, 0x0DE1, 0x8D40
    bind = proc("glBindTexture", None, uint, uint)
    image = proc("glTexImage2D", None, *([integer] * 8), ptr)
    param = proc("glTexParameteri", None, uint, uint, integer)
    target, textures = uint(), (uint * 12)()
    proc("glGenTextures", None, integer, ptr)(12, textures)
    for i in range(12):
        bind(tex, textures[i])
        param(tex, 0x2801, 0x2600)
        param(tex, 0x2800, 0x2600)
        if i == 0:
            image(tex, 0, 0x8058, width, height, 0, rgba, byte, None)
        else:
            r = (i * 21) & 0xFF
            g = (255 - i * 17) & 0xFF
            b = (i * 43 + 31) & 0xFF
            buf = bytes((r, g, b, 220)) * (64 * 64)
            image(tex, 0, 0x8058, 64, 64, 0, rgba, byte, buf)

    proc("glGenFramebuffers", None, integer, ptr)(1, c.byref(target))
    proc("glBindFramebuffer", None, uint, uint)(fb, target)
    proc("glFramebufferTexture2D", None, uint, uint, uint, uint, integer)(fb, 0x8CE0, tex, textures[0], 0)
    check(proc("glCheckFramebufferStatus", uint, uint)(fb) == 0x8CD5, "framebuffer")
    proc("glViewport", None, *([integer] * 4))(0, 0, width, height)
    proc("glEnable", None, uint)(0x0BE2)  # GL_BLEND
    proc("glBlendFunc", None, uint, uint)(0x0302, 0x0303)  # SRC_ALPHA, ONE_MINUS_SRC_ALPHA

    program = proc("glCreateProgram", uint)()

    def shader(kind, text):
        obj = proc("glCreateShader", uint, uint)(kind)
        source = string(text)
        proc("glShaderSource", None, uint, integer, ptr, ptr)(obj, 1, c.byref(source), None)
        proc("glCompileShader", None, uint)(obj)
        ok = integer()
        proc("glGetShaderiv", None, uint, uint, ptr)(obj, 0x8B81, c.byref(ok))
        check(ok.value, "compile")
        proc("glAttachShader", None, uint, uint)(program, obj)

    shader(0x8B31, b"""#version 300 es
        layout(location=0) in vec2 pos;
        uniform vec4 rect;
        out vec2 uv;
        void main() {
            uv = pos;
            vec2 p = rect.xy + pos * rect.zw;
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }""")
    shader(0x8B30, b"""#version 300 es
        precision highp float;
        in vec2 uv;
        uniform sampler2D src;
        uniform vec4 tint;
        out vec4 frag;
        void main() { frag = texture(src, uv) * tint; }""")
    proc("glLinkProgram", None, uint)(program)
    ok = integer()
    proc("glGetProgramiv", None, uint, uint, ptr)(program, 0x8B82, c.byref(ok))
    check(ok.value, "link")
    proc("glUseProgram", None, uint)(program)

    loc_rect = proc("glGetUniformLocation", integer, uint, string)(program, b"rect")
    loc_tint = proc("glGetUniformLocation", integer, uint, string)(program, b"tint")
    loc_src = proc("glGetUniformLocation", integer, uint, string)(program, b"src")
    proc("glUniform1i", None, integer, integer)(loc_src, 0)
    u4f = proc("glUniform4f", None, integer, c.c_float, c.c_float, c.c_float, c.c_float)
    draw_fn = proc("glDrawArrays", None, uint, integer, integer)
    active_tex = proc("glActiveTexture", None, uint)
    read = proc("glReadPixels", None, *([integer] * 6), ptr)
    error = proc("glGetError", uint)

    vbo = uint()
    proc("glGenBuffers", None, integer, ptr)(1, c.byref(vbo))
    proc("glBindBuffer", None, uint, uint)(0x8892, vbo)
    quad = (c.c_float * 8)(0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0)
    proc("glBufferData", None, uint, c.c_ssize_t, ptr, uint)(0x8892, c.sizeof(quad), quad, 0x88E4)
    proc("glEnableVertexAttribArray", None, uint)(0)
    proc("glVertexAttribPointer", None, uint, integer, uint, uint, integer, ptr)(0, 2, 0x1406, 0, 8, 0)

    pixel = c.create_string_buffer(4)
    t0 = time.monotonic()
    for frame in range(1, frames + 1):
        proc("glClearColor", None, *([c.c_float] * 4))(0.05, 0.05, 0.1, 1.0)
        proc("glClear", None, uint)(0x4000)
        for d in range(max_draws):
            active_tex(0x84C0)
            bind(tex, textures[(d % 11) + 1])
            x = (d % 4) * 0.22 + 0.04
            y = (d // 4) * 0.28 + 0.06
            u4f(loc_rect, x, y, 0.2, 0.22)
            u4f(loc_tint, 1.0, ((frame + d) & 255) / 255.0, 0.9, 0.9)
            draw_fn(5, 0, 4)
        # Sample inside the first drawn quad to confirm rendering completed.
        sx = int(width * 0.14)
        sy = int(height * 0.16)
        read(sx, sy, 1, 1, rgba, byte, pixel)
        check(error() == 0, f"frame={frame} GL")
        if frame == 1 or frame == frames or (frame % 10) == 0:
            r, g, b, a = pixel.raw
            print(f"bisect frame={frame} draws={max_draws} sample_rgba={r},{g},{b},{a}", flush=True)
    elapsed_ms = int((time.monotonic() - t0) * 1000)
    check(current(display, None, None, None), "unbind")
    check(proc("eglDestroyContext", uint, ptr, ptr)(display, context), "destroy")
    check(proc("eglTerminate", uint, ptr)(display), "terminate")
    print(f"bisect elapsed_ms={elapsed_ms} max_draws={max_draws} frames={frames} exit=ok", flush=True)
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--max-draws", type=int, default=12, help="Number of draws per pass (1..12; default 12 full scene)")
    parser.add_argument("--frames", type=int, default=8, help="Number of frames to execute (1..300)")
    parser.add_argument("--width", type=int, default=512, help="Offscreen width")
    parser.add_argument("--height", type=int, default=384, help="Offscreen height")
    parser.add_argument("--driver", action="store_true", help="Require Orchestella Vulkan bridge renderer")
    args = parser.parse_args(argv)
    max_draws = max(1, min(args.max_draws, 12))
    frames = max(1, min(args.frames, 300))
    width = max(128, min(args.width, 2048))
    height = max(128, min(args.height, 2048))
    try:
        return run(max_draws, frames, args.driver, width, height)
    except RuntimeError as exc:
        print(f"bisect failed={exc}", flush=True)
        return 2


if __name__ == "__main__":
    sys.exit(main())
