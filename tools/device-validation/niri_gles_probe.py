# SPDX-License-Identifier: GPL-3.0-or-later
"""Offscreen GLES 3 control for niri_dms_session.py --probe.

No Wayland buffers, overlays or user content. The parent selects the ICD,
checks the physical device receipt and limits runtime. This process checks
pixels, including on a software reference driver.
"""
import ctypes as c
import sys
import time


def run():
    ptr, uint, integer, string = c.c_void_p, c.c_uint, c.c_int, c.c_char_p
    get = c.CDLL("libEGL.so.1").eglGetProcAddress
    get.restype, get.argtypes = ptr, [string]

    def proc(name, result, *args):
        address = get(name.encode("ascii"))
        if not address:
            raise RuntimeError(name)
        return c.CFUNCTYPE(result, *args)(address)

    def check(result, stage):
        if not result:
            raise RuntimeError(stage)

    display = proc("eglGetPlatformDisplayEXT", ptr, uint, ptr, ptr)(0x31DD, None, None)
    check(display and proc("eglInitialize", uint, ptr, ptr, ptr)(display, None, None), "display")
    context = proc("eglCreateContext", ptr, ptr, ptr, ptr, ptr)(
        display, None, None, (integer * 3)(0x3098, 3, 0x3038))
    current = proc("eglMakeCurrent", uint, ptr, ptr, ptr, ptr)
    check(context and current(display, None, None, context), "context")
    renderer = proc("glGetString", string, uint)(0x1F01) or b""
    bridge = renderer.lower().startswith(b"zink ") and b"Orchestella Virtual Vulkan GPU (Host NDK)" in renderer
    print("probe renderer=" + ("bridge" if bridge else "other"), flush=True)
    if "--driver" in sys.argv:
        check(bridge, "renderer")

    width, height = 256, 128
    rgba, byte, tex, fb = 0x1908, 0x1401, 0x0DE1, 0x8D40
    bind = proc("glBindTexture", None, uint, uint)
    image = proc("glTexImage2D", None, *([integer] * 8), ptr)
    param = proc("glTexParameteri", None, uint, uint, integer)
    target, textures = uint(), (uint * 2)()
    proc("glGenTextures", None, integer, ptr)(2, textures)
    bind(tex, textures[0])
    image(tex, 0, 0x8058, width, height, 0, rgba, byte, None)
    proc("glGenFramebuffers", None, integer, ptr)(1, c.byref(target))
    proc("glBindFramebuffer", None, uint, uint)(fb, target)
    proc("glFramebufferTexture2D", None, uint, uint, uint, uint, integer)(fb, 0x8CE0, tex, textures[0], 0)
    check(proc("glCheckFramebufferStatus", uint, uint)(fb) == 0x8CD5, "framebuffer")
    proc("glViewport", None, *([integer] * 4))(0, 0, width, height)
    pixels = c.create_string_buffer(width * height * 4)
    read = proc("glReadPixels", None, *([integer] * 6), ptr)
    error = proc("glGetError", uint)

    def verify(stage, expected):
        read(0, 0, width, height, rgba, byte, pixels)
        check(error() == 0, stage + " GL")
        actual = pixels.raw
        if actual != expected:
            bad = sum(a != b for a, b in zip(actual, expected))
            raise RuntimeError(f"{stage} mismatched_bytes={bad}")

    proc("glClearColor", None, *([c.c_float] * 4))(1, 0, 1, 1)
    proc("glClear", None, uint)(0x4000)
    verify("clear", b"\xff\0\xff\xff" * (width * height))
    print("probe clear=ok", flush=True)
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
        layout(location=0) in vec2 vertex;
        layout(location=1) in vec2 offset;
        out vec2 uv;
        uniform mat3 transform;
        void main() {
            uv = vertex;
            gl_Position = vec4((transform * vec3(vertex + offset, 1.0)).xy, 0.0, 1.0);
        }""")
    shader(0x8B30, b"""#version 300 es
        precision highp float;
        in vec2 uv;
        uniform sampler2D panel;
        out vec4 color;
        void main() { color = texture(panel, uv); }""")
    proc("glLinkProgram", None, uint)(program)
    ok = integer()
    proc("glGetProgramiv", None, uint, uint, ptr)(program, 0x8B82, c.byref(ok))
    check(ok.value, "link")
    proc("glUseProgram", None, uint)(program)
    location = proc("glGetUniformLocation", integer, uint, string)(program, b"transform")
    matrix = (c.c_float * 9)(1, 0, 0, 0, 2, 0, -1, -1, 1)
    proc("glUniformMatrix3fv", None, integer, integer, uint, ptr)(location, 1, 0, matrix)
    buffer = uint()
    proc("glGenBuffers", None, integer, ptr)(1, c.byref(buffer))
    proc("glBindBuffer", None, uint, uint)(0x8892, buffer)
    vertices = (c.c_float * 12)(0, 0, 1, 0, 0, 1, 1, 1, 0, 0, 1, 0)
    proc("glBufferData", None, uint, c.c_ssize_t, ptr, uint)(0x8892, c.sizeof(vertices), vertices, 0x88E4)
    for index, offset in enumerate((0, 32)):
        proc("glEnableVertexAttribArray", None, uint)(index)
        proc("glVertexAttribPointer", None, uint, integer, uint, uint, integer, ptr)(index, 2, 0x1406, 0, 8, offset)
    proc("glVertexAttribDivisor", None, uint, uint)(1, 1)
    bind(tex, textures[1])
    param(tex, 0x2801, 0x2600)
    param(tex, 0x2800, 0x2600)
    image(tex, 0, 0x8058, 128, height, 0, rgba, byte, None)
    upload = proc("glTexSubImage2D", None, *([integer] * 8), ptr)
    draw = proc("glDrawArraysInstanced", None, uint, integer, integer, integer)
    frames = 32
    for i, arg in enumerate(sys.argv[1:]):
        if arg == "--frames" and i + 2 < len(sys.argv):
            frames = max(1, min(int(sys.argv[i + 2]), 2000))
        elif arg.startswith("--frames="):
            frames = max(1, min(int(arg.split("=", 1)[1]), 2000))
    started = time.monotonic()
    for frame in range(frames):
        row = b"".join(bytes((x, (frame * 7) & 0xFF, 255 - x, 255)) for x in range(128))
        panel = row * 64 + row[::-1] * 64
        upload(tex, 0, 0, 0, 128, height, rgba, byte, panel)
        draw(5, 0, 4, 2)
        verify(f"texture frame={frame + 1}", row * 128 + row[::-1] * 128)
        if frame in (0, 7, 31, frames - 1) or (frame + 1) % 20 == 0:
            print(f"probe texture={frame + 1}", flush=True)
    elapsed_ms = int((time.monotonic() - started) * 1000)
    check(current(display, None, None, None), "unbind")
    check(proc("eglDestroyContext", uint, ptr, ptr)(display, context), "destroy")
    check(proc("eglTerminate", uint, ptr)(display), "terminate")
    print(f"probe elapsed_ms={elapsed_ms}", flush=True)
    print("probe exit=ok", flush=True)


if __name__ == "__main__":
    try:
        run()
    except RuntimeError as exc:
        print(f"probe failed={exc}", flush=True)
        sys.exit(2)
