#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Linux-only headless labwc + GTK + CPU Vulkan differential and fallback check.

Run as an ordinary test account in an isolated login runtime with labwc,
libgtk-3, Mesa lavapipe, a JDK, Vulkan headers and glslc. No Android device,
existing display, GPU, downloaded packages or captured pixels are used.
"""
import argparse
import concurrent.futures
import contextlib
import ctypes as ct
import os
from pathlib import Path
import random
import runpy
import select
import shutil
import socket
import struct
import subprocess
import tempfile
import time
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[2]


def build(args, temp):
    jni = Path(shutil.which("javac")).resolve().parents[1] / "include"
    subprocess.run([args.glslc, "-O", "--target-env=vulkan1.0", "-mfmt=num",
                    ROOT / "app/src/main/cpp/graphics/desktop_blend.comp",
                    "-o", temp / "desktop_blend_spv.inc"], check=True)
    subprocess.run(["gcc", "-Wall", "-Wextra", "-Werror", "-O2", "-shared", "-fPIC",
                    "-fvisibility=hidden", ROOT / "tools/uml-vk-guest-icd/src/uml_desktop_blend.c",
                    "-ldl", "-o", temp / "guest.so"], check=True)
    subprocess.run(["g++", "-std=c++17", "-O2", "-shared", "-fPIC", "-I", jni,
                    "-I", jni / "linux", "-I", temp, "-idirafter", args.vk_include,
                    Path(__file__).with_name("desktop_blend_fixture.cpp"), "-ldl",
                    "-o", temp / "fixture.so"], check=True)
    os.environ["VK_DRIVER_FILES"] = str(args.lavapipe.resolve(strict=True))
    kernel = ct.CDLL(str(temp / "fixture.so"))
    kernel.prepare_cpu_fixture.restype = kernel.verify_blend.restype = ct.c_bool
    kernel.verify_blend.argtypes = [ct.c_void_p, ct.c_uint32]
    assert kernel.prepare_cpu_fixture()
    for count in (1, 127, 128, 129, 1025, 262144):
        pair = ct.create_string_buffer(random.Random(count).randbytes(8 * count))
        assert kernel.verify_blend(pair, count)
    return kernel


def window():
    gtk = ct.CDLL("libgtk-3.so.0")
    gtk.gtk_init(None, None)
    ptr = ct.c_void_p
    gtk.gtk_window_new.restype = ptr
    gtk.gtk_widget_get_screen.restype = ptr
    gtk.gdk_screen_get_rgba_visual.restype = ptr
    surface = ptr(gtk.gtk_window_new(0))
    screen = ptr(gtk.gtk_widget_get_screen(surface))
    gtk.gtk_widget_set_visual(surface, ptr(gtk.gdk_screen_get_rgba_visual(screen)))
    gtk.gtk_widget_set_app_paintable(surface, 1)
    gtk.gtk_window_set_default_size(surface, 140, 90)

    @ct.CFUNCTYPE(ct.c_int, ptr, ptr, ptr)
    def draw(widget, context, data):
        gtk.cairo_set_operator(ptr(context), 1)
        gtk.cairo_set_source_rgba(ptr(context), *(ct.c_double(c) for c in (.4, .2, .8, .6)))
        gtk.cairo_paint(ptr(context))
        return 1

    gtk.g_signal_connect_data(surface, b"draw", draw, None, None, 0)
    gtk.gtk_widget_show_all(surface)

    def redraw(_draw=draw):  # Keep the callback alive for the window lifetime.
        gtk.gtk_widget_queue_draw(surface)
        for _ in range(10):
            gtk.gtk_main_iteration_do(0)
    return redraw


def exercise(kernel):
    relay = runpy.run_path(str(ROOT / "guest-assets/display/display-relay.py"))
    user = SimpleNamespace(pw_uid=os.geteuid(), pw_gid=os.getegid())
    redraw = window()
    for fault in ("corrupt", "timeout", None):
        client, worker = socket.socketpair()
        with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool, client, worker:
            backend = relay["connect_desktop_blend"](user)
            relay_task = pool.submit(relay["serve_session"], worker.fileno(), worker.fileno(),
                                     lambda: backend, ready=relay["BLEND_READY"])
            client.settimeout(3)
            with client.makefile("rb") as stream:
                assert stream.readline() == relay["BLEND_READY"]
                large = 0
                deadline = time.monotonic() + 6
                while time.monotonic() < deadline:
                    redraw()
                    if not select.select([client], [], [], .015)[0]:
                        continue
                    header = stream.read(16)
                    magic, _, width, height = struct.unpack("!4I", header)
                    count = width * height
                    assert magic == 0x4f424c31 and 256 <= count <= 262144
                    payload = stream.read(8 * count)
                    assert len(payload) == 8 * count
                    pair = ct.create_string_buffer(payload, 8 * count)
                    assert kernel.verify_blend(pair, count)
                    if fault == "timeout":
                        time.sleep(.3)
                        break
                    if fault == "corrupt":
                        client.sendall(header[4:8] + bytes(b ^ 255 for b in pair.raw[:4 * count]))
                        break
                    client.sendall(header[4:8] + pair.raw[:4 * count])
                    assert stream.read(4) == header[4:8]
                    if width == 140 and height == 90:
                        large += 1
                        if large >= 3:
                            break
                else:
                    raise TimeoutError("missing labwc layer")
                if fault:
                    assert relay_task.result(timeout=2)
                    worker.close()
                    assert stream.read(1) == b""  # rejected, no application ACK
                else:
                    assert large >= 3
                    client.shutdown(socket.SHUT_RDWR)
                    assert relay_task.result(timeout=2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--glslc", default="glslc")
    parser.add_argument("--lavapipe", required=True, type=Path)
    parser.add_argument("--vk-include", type=Path, default=Path("/usr/include"))
    args = parser.parse_args()
    if not __debug__ or not 1000 <= os.geteuid() < 65534 or os.getgroups():
        parser.error("use an isolated test account with no supplementary groups, without Python -O")
    directory = Path("/run/user") / str(os.geteuid()) / "orchestella"
    with contextlib.ExitStack() as stack:
        # Refuse any pre-existing session. Never unlink another compositor socket.
        directory.mkdir(mode=0o700)
        stack.callback(directory.rmdir)
        temp = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        kernel = build(args, temp)
        env = dict(HOME=str(temp), XDG_RUNTIME_DIR=str(temp), GDK_BACKEND="wayland",
                   WLR_BACKENDS="headless", WLR_HEADLESS_OUTPUTS="1", WLR_RENDERER="pixman",
                   WLR_XWAYLAND="/bin/false", PATH=os.environ["PATH"])
        proc = subprocess.Popen(["/usr/bin/labwc", "-C", temp], cwd=temp, env=dict(
            env, ORCHESTELLA_DESKTOP_BLEND="1", LD_PRELOAD=str(temp / "guest.so")))
        try:
            for _ in range(250):
                if (temp / "wayland-0").is_socket():
                    break
                assert proc.poll() is None
                time.sleep(.02)
            assert (temp / "wayland-0").is_socket()
            os.environ.clear()
            os.environ.update(env, WAYLAND_DISPLAY="wayland-0")
            exercise(kernel)
            assert proc.poll() is None
        finally:
            proc.terminate()
            proc.wait(timeout=5)
    print("LABWC_BLEND_CPU_FIXTURE_OK differential=6 corrupt=rejected timeout=recovered")


if __name__ == "__main__":
    main()
