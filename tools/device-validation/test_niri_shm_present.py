# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline EGL integration test with a private Wayland socket pair.

Linux, Mesa, libwayland and a host-architecture build of libniri_shm.so required.
Run build_niri_shm_present.sh --test. Only known test colors
are read from this test's own memfds. No display, VM or Android device needed.
"""
import array
import ctypes as c
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import unittest

import niri_dms_session as session


def check_shadow_source(proc, root):
    """Round-trip the two actual glShaderSource inputs, plus near misses."""
    shader = proc("glCreateShader", c.c_uint, c.c_uint)(0x8B30)
    upload = proc("glShaderSource", None, c.c_uint, c.c_int, c.c_void_p, c.c_void_p)
    fetch = proc("glGetShaderSource", None, c.c_uint, c.c_int, c.c_void_p, c.c_void_p)
    for i in range(2):
        src = (Path(root) / f"source{i}.bin").read_bytes()
        start = src.index(b"for (int i = 0; i < 4; i++) ")
        body = src.index(b"{", start)
        end = src.index(b"}", body) + 1
        expected = src[:start] + src[body:end] * 4 + src[end:]
        # Neither a same-length change nor an unrelated multi-string upload
        # is an identified complete source, even when the loop is present.
        changed = src[:-1] + b" "
        for parts, output in (([src], expected), ([changed], changed), ([src[:body], src[body:]], src)):
            count = len(parts)
            upload(shader, count, (c.c_char_p * count)(*parts), (c.c_int * count)(*map(len, parts)))
            actual = c.create_string_buffer(len(output) + 8)
            fetch(shader, len(actual), None, actual)
            assert actual.value == output
    proc("glDeleteShader", None, c.c_uint)(shader)


def draw(scene=None):
    """Load the same platform and damage entrypoints used by Smithay."""
    ptr, uint, integer = c.c_void_p, c.c_uint, c.c_int
    wl = c.CDLL("libwayland-client.so.0")
    wl.wl_display_connect_to_fd.restype = ptr
    display = wl.wl_display_connect_to_fd(int(os.environ.pop("WAYLAND_SOCKET")))
    marshal = wl.wl_proxy_marshal_flags
    marshal.argtypes = [ptr, uint, ptr, uint, uint]
    marshal.restype = ptr

    def interface(name):
        return c.addressof(c.c_byte.in_dll(wl, name + "_interface"))

    registry = marshal(display, 1, interface("wl_registry"), 1, 0, None)
    compositor = marshal(registry, 0, interface("wl_compositor"), 1, 0, 1, b"wl_compositor", 1, None)
    surface = marshal(compositor, 0, interface("wl_surface"), 1, 0, None)
    get = c.CDLL("libEGL.so.1").eglGetProcAddress
    get.restype = ptr
    get.argtypes = [c.c_char_p]

    def proc(name, result, *args):
        address = get(name.encode("ascii"))
        if not address:
            raise RuntimeError(name)
        return c.CFUNCTYPE(result, *args)(address)

    egl = proc("eglGetPlatformDisplayEXT", ptr, uint, ptr, ptr)(0x31D8, display, None)
    assert egl and proc("eglInitialize", uint, ptr, ptr, ptr)(egl, None, None)
    config, count = ptr(), integer()
    # Smithay probes RGB10_A2 first. The ARGB8888 adapter must let it
    # retry RGBA8, never substitute a different config for this request.
    deep = (integer * 13)(0x3033, 4, 0x3024, 10, 0x3023, 10, 0x3022, 10, 0x3021, 2, 0x3040, 64, 0x3038)
    choose = proc("eglChooseConfig", uint, ptr, ptr, ptr, integer, ptr)
    assert choose(egl, deep, None, 0, c.byref(count))
    attrs = (integer * 13)(0x3033, 4, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3040, 64, 0x3038)
    assert choose(egl, deep if count.value else attrs, c.byref(config), 1, c.byref(count))
    assert count.value == 1
    ctx = proc("eglCreateContext", ptr, ptr, ptr, ptr, ptr)(egl, config, None, (integer * 3)(0x3098, 3, 0x3038))
    wegl = c.CDLL("libwayland-egl.so.1")
    wegl.wl_egl_window_create.restype = ptr
    window = wegl.wl_egl_window_create(ptr(surface), 128, 96)
    target = proc("eglCreatePlatformWindowSurfaceEXT", ptr, ptr, ptr, ptr, ptr)(egl, config, window, None)
    current = proc("eglMakeCurrent", uint, ptr, ptr, ptr, ptr)
    swap = proc("eglSwapBuffersWithDamageKHR", uint, ptr, ptr, ptr, integer)
    clear_color = proc("glClearColor", None, *([c.c_float] * 4))
    clear = proc("glClear", None, uint)
    store = proc("glPixelStorei", None, uint, integer)
    query = proc("glGetIntegerv", None, uint, ptr)
    assert ctx, "no GLES 3 context"
    assert window, "no Wayland EGL window"
    assert target, "no EGL surface"
    assert current(egl, target, target, ctx)
    if os.environ.get("OE_PRESENT_SHADOW_UNROLL") == "1":
        check_shadow_source(proc, os.environ["NIRI_SHM_SHADOW_FIXTURES"])
    if os.environ.get("TEST_UNIT_STRIP"):
        buf = uint()
        proc("glGenBuffers", None, integer, ptr)(1, c.byref(buf))
        proc("glBindBuffer", None, uint, uint)(0x8892, buf)
        upload = proc("glBufferData", None, uint, c.c_ssize_t, ptr, uint)
        read = proc("glMapBufferRange", ptr, uint, c.c_ssize_t, c.c_ssize_t, uint)
        unmap = proc("glUnmapBuffer", c.c_ubyte, uint)
        original = (1., 0., 0., 0., 1., 1., 0., 1.)
        flipped = (0., 0., 0., 1., 1., 0., 1., 1.)
        for usage, points in ((0x88e8, original), (0x88e4, original[:-1] + (2.,)), (0x88e4, original)):
            src = (c.c_float * 8)(*points)
            upload(0x8892, 32, src, usage)
            address = read(0x8892, 0, 32, 1)
            assert address
            actual = struct.unpack("=8f", c.string_at(address, 32))
            assert unmap(0x8892)
            changed = usage == 0x88e4 and points == original and os.environ["TEST_UNIT_STRIP"] == "flip"
            assert actual == (flipped if changed else points), actual
            assert tuple(src) == points
        proc("glDeleteBuffers", None, integer, ptr)(1, c.byref(buf))
    # Half alpha must survive the actual attachment and readback.
    clear_color(0.125, 0.25, 0.375, 0.5)
    clear(0x4000)
    rgba = (c.c_ubyte * 4)()
    proc("glReadPixels", None, integer, integer, integer, integer, uint, uint, ptr)(
        0, 0, 1, 1, 0x1908, 0x1401, rgba)
    assert all(abs(a - b) <= 1 for a, b in zip(rgba, (32, 64, 96, 128))), list(rgba)
    if scene is not None:
        assert current(egl, target, target, ctx)
        scene(proc, lambda rect: swap(egl, target, (integer * 4)(*rect), 1))
    for i in range(5 if scene is None else 0):
        if i == 2:
            wegl.wl_egl_window_resize(ptr(window), 192, 96, 0, 0)
        assert current(egl, target, target, ctx)
        clear_color(i % 2, 1 - i % 2, 0, 1)
        clear(0x4000)
        if i == 4:
            # A blue rectangle in the top left checks vertical orientation.
            proc("glEnable", None, uint)(0x0C11)
            proc("glScissor", None, *([integer] * 4))(0, 80, 16, 16)
            clear_color(38 / 255, 38 / 255, 1, 1)  # R18 #2626ff
            clear(0x4000)
        store(0x0D02, 256)  # GL_PACK_ROW_LENGTH must survive the readback.
        assert swap(egl, target, (integer * 4)(0, 0, 128 if i < 2 else 192, 96), 1)
        row_length = integer()
        query(0x0D02, c.byref(row_length))
        assert row_length.value == 256
    current(egl, None, None, None)
    proc("eglDestroySurface", uint, ptr, ptr)(egl, target)
    wegl.wl_egl_window_destroy(ptr(window))
    proc("eglDestroyContext", uint, ptr, ptr)(egl, ctx)
    proc("eglTerminate", uint, ptr)(egl)


def receive_frames(peer, *, full=False):
    """Minimal compositor for the test child. Only two globals are available."""
    objects = {1: "wl_display"}
    pending, pools, buffers = {}, {}, {}
    fds, frames = [], []
    target = None
    data = b""

    def event(obj, op, body):
        peer.sendall(struct.pack("=II", obj, (len(body) + 8) << 16 | op) + body)

    try:
        while True:
            chunk, ancillary, _, _ = peer.recvmsg(65536, 256)
            if not chunk:
                break
            for level, kind, payload in ancillary:
                assert level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS
                fds.extend(array.array("i", payload))
            data += chunk
            while len(data) >= 8:
                obj, header = struct.unpack_from("=II", data)
                size, op = header >> 16, header & 65535
                assert 8 <= size <= 65536
                if len(data) < size:
                    break
                body, data = data[8:size], data[size:]
                name = objects.get(obj)
                arg = struct.unpack_from("=I", body)[0] if body else 0
                if name == "wl_display" and op == 1:
                    objects[arg] = "wl_registry"
                    for index, tag in enumerate((b"wl_compositor\0", b"wl_shm\0"), 1):
                        event(arg, 0, struct.pack("=II", index, len(tag)) + tag.ljust((len(tag) + 3) & ~3, b"\0")
                              + struct.pack("=I", 1))
                elif (name == "wl_display" and op == 0) or (name == "wl_surface" and op == 3):
                    event(arg, 0, struct.pack("=I", 1))
                    event(1, 1, body)
                elif name == "wl_registry":
                    new_id = struct.unpack_from("=I", body, len(body) - 4)[0]
                    objects[new_id] = {1: "wl_compositor", 2: "wl_shm"}[arg]
                    if arg == 2:
                        # Include ARGB/XRGB2101010 as real wlroots compositors do.
                        for fmt in (0, 1, 0x30335241, 0x30335258):
                            event(new_id, 0, struct.pack("=I", fmt))
                elif name == "wl_compositor" and op == 0:
                    objects[arg] = "wl_surface"
                    target = target or arg
                elif name == "wl_shm" and op == 0:
                    objects[arg] = "wl_shm_pool"
                    pools[arg] = fds.pop(0)
                elif name == "wl_shm_pool" and op == 0:
                    buf, off, w, h, stride, fmt = struct.unpack("=IIIIII", body)
                    assert w in (128, 192) and h == 96 and fmt in (0, 1)
                    objects[buf] = "wl_buffer"
                    buffers[buf] = (os.dup(pools[obj]), off, w, stride)
                elif name == "wl_surface" and op == 1:
                    pending[obj] = arg
                elif name == "wl_surface" and op == 6 and obj in pending:
                    buf = pending.pop(obj)
                    if obj == target:
                        fd, offset, width, stride = buffers[buf]
                        if full:
                            assert width == 128 and stride == width * 4
                            pixels = os.pread(fd, 96 * stride, offset)
                            assert len(pixels) == 96 * stride
                            rgb = bytearray(width * 96 * 3)
                            rgb[0::3], rgb[1::3], rgb[2::3] = pixels[2::4], pixels[1::4], pixels[0::4]
                            frames.append(bytes(rgb))
                        else:
                            frames.append((width, os.pread(fd, 3, offset + 8 * stride + 32)))
                    event(buf, 0, b"")
                elif (name == "wl_shm_pool" and op == 1) or (name == "wl_buffer" and op == 0):
                    os.close(pools.pop(obj) if name == "wl_shm_pool" else buffers.pop(obj)[0])
                    del objects[obj]
                    event(1, 1, struct.pack("=I", obj))
    except (BrokenPipeError, ConnectionResetError):
        pass
    finally:
        for fd in fds + list(pools.values()) + [b[0] for b in buffers.values()]:
            os.close(fd)
    return frames


@unittest.skipUnless(sys.platform.startswith("linux") and os.getenv("NIRI_SHM_TEST_LIBRARY"),
                     "set NIRI_SHM_TEST_LIBRARY to a native test build")
class WindowTest(unittest.TestCase):
    def test_gray_shadow_matrix(self):
        import gfx_shadow_probe
        result = gfx_shadow_probe.run_pairs(1)
        self.assertTrue(result["ok"], result)

    def test_readback_order(self):
        self.check_swaps(True)

    def test_diagonal_only_changes_the_static_unit_strip(self):
        self.check_swaps(True, "original")
        self.check_swaps(True, "flip")

    @unittest.skipUnless(os.getenv("NIRI_SHM_SHADOW_FIXTURES"), "requires Niri 26.04 GLES source captures")
    def test_only_the_original_four_shadow_samples_are_expanded(self):
        self.check_swaps(True, unroll=True)

    def test_real_gles_swaps_reach_the_original_wayland_surface(self):
        self.check_swaps(False)

    def check_swaps(self, compare, strip="", unroll=False):
        with tempfile.TemporaryDirectory() as root:
            folder = Path(root)
            (folder / "niri").symlink_to(sys.executable)
            cmd = session.compositor_command(folder, {"PATH": root}, Path(os.environ["NIRI_SHM_TEST_LIBRARY"]))
            env = dict(os.environ, XDG_RUNTIME_DIR=root, LIBGL_ALWAYS_SOFTWARE="1", GALLIUM_DRIVER="zink",
                       MESA_LOADER_DRIVER_OVERRIDE="swrast", MESA_SHADER_CACHE_DISABLE="true")
            env.pop("DISPLAY", None)
            env.pop("WAYLAND_DISPLAY", None)
            env["OE_PRESENT_COMPARE_READS"] = str(int(compare))
            env["TEST_UNIT_STRIP"] = strip
            env["OE_PRESENT_FLIP_DIAGONAL"] = str(int(strip == "flip"))
            env["OE_PRESENT_SHADOW_UNROLL"] = str(int(unroll))
            peer, client = socket.socketpair()
            with peer, client:
                peer.settimeout(10)
                env["WAYLAND_SOCKET"] = str(client.fileno())
                with subprocess.Popen([*cmd, "-B", __file__, "--draw"], env=env, pass_fds=[client.fileno()],
                                      stderr=subprocess.PIPE) as proc:
                    client.close()
                    try:
                        frames = receive_frames(peer)
                        self.assertEqual(proc.wait(timeout=5), 0)
                        trace = proc.stderr.read().decode()
                        self.assertEqual(trace.count("presenter_quad diagonal=flipped"), int(strip == "flip"))
                        for variant in ("base", "debug"):
                            self.assertEqual(trace.count(f"presenter_shadow samples=4 variant={variant}"), int(unroll))
                        swaps = [line for line in trace.splitlines() if "presenter_commit " in line]
                        self.assertEqual(len(swaps), 5, trace)
                        self.assertIn("seq=1 ", swaps[0])
                        self.assertIn("seq=5 ", swaps[-1])
                        self.assertNotEqual(swaps[0].split("hash=")[1], swaps[1].split("hash=")[1])
                        self.assertEqual(swaps[0].split("hash=")[1], swaps[2].split("hash=")[1])
                        self.assertIn("presenter_done ", trace)
                        pairs = [line for line in trace.splitlines() if "presenter_reads " in line]
                        self.assertEqual(len(pairs), 5 if compare else 0, trace)
                        if compare:
                            for seq, line in enumerate(pairs, 1):
                                blue = 256 if seq == 5 else 0
                                self.assertIn(f"seq={seq} blue={blue},{blue},{blue} diff=0 repeat_diff=0", line)
                            self.assertIn("first_blue=0,0", pairs[-1])
                    finally:
                        if proc.poll() is None:
                            proc.kill()
            self.assertEqual([color for _, color in frames], [b"\0\xff\0", b"\0\0\xff"] * 2 + [b"\xff&&"])
            self.assertEqual((frames[0][0], frames[-1][0]), (128, 192))


if __name__ == "__main__":
    if sys.argv[1:] == ["--draw"]:
        draw()
    else:
        unittest.main()
