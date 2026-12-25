"""Run the native wl_shm client without Android or a desktop session on Linux."""

from array import array
from concurrent.futures import ThreadPoolExecutor
import ctypes as c
import os
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import unittest


SOURCE = Path(__file__).resolve().parents[2] / "app/src/debug/cpp/wayland/wlshm.cpp"
WLCLIENT_SOURCE = Path(__file__).resolve().parents[2] / "app/src/debug/cpp/wayland/wlclient.c"
WIDTH, HEIGHT = 480, 300


@unittest.skipUnless(sys.platform == "linux" and shutil.which("g++"), "needs a Linux C++17 compiler")
class WaylandTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        library = Path(directory.name) / "sample.so"
        subprocess.run(["g++", "-std=c++17", "-pthread", "-O2", "-fPIC", "-shared",
                        "-Wall", "-Wextra", "-Werror", SOURCE, "-o", library], check=True)
        cls.native = c.CDLL(str(library))
        cls.native.render_sample.argtypes = [c.c_int, c.c_int, c.POINTER(c.c_uint32)]
        cls.native.render_sample.restype = c.c_bool
        cls.native.run_sample_client.argtypes = [c.c_int]
        cls.native.run_sample_client.restype = c.c_bool
        cls.native.validate_loader_path.argtypes = [c.c_char_p]
        cls.native.validate_loader_path.restype = c.c_bool

    def test_loader_path_rejects_writable_symlink_and_wrong_name(self):
        with tempfile.TemporaryDirectory() as work:
            d = Path(work)
            loader = d / "liborchestella_musl.so"
            loader.write_bytes(b"\x7fELF")
            os.chmod(loader, 0o755)
            # Self-owned writable file must be rejected.
            self.assertFalse(self.native.validate_loader_path(str(loader).encode()))
            # Group/world writable bits must always be rejected.
            for mode in (0o575, 0o557, 0o777):
                os.chmod(loader, mode)
                self.assertFalse(self.native.validate_loader_path(str(loader).encode()), oct(mode))
            # Read+exec-only regular file succeeds (unless running as root).
            os.chmod(loader, 0o555)
            if os.geteuid() != 0:
                self.assertTrue(self.native.validate_loader_path(str(loader).encode()))
            # Symlink and wrong leaf name fail closed.
            link = d / "link_dir"
            link.mkdir()
            sym = link / "liborchestella_musl.so"
            sym.symlink_to(loader)
            self.assertFalse(self.native.validate_loader_path(str(sym).encode()))
            other = d / "libevil.so"
            other.write_bytes(b"\x7fELF")
            os.chmod(other, 0o555)
            self.assertFalse(self.native.validate_loader_path(str(other).encode()))

    def test_pointer_drives_the_second_commit_across_independent_sessions(self):
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        before = len(os.listdir("/proc/self/fd"))
        for x, y in [(322, 82), (0, 0), (479, 299), (90, 175)] * 2:
            self.assertTrue(self.native.render_sample(x, y, pixels))
            self.assertEqual(pixels[y * WIDTH + x], 0xfffff6d5)
            self.assertNotEqual(pixels[y * WIDTH + (x + 120) % WIDTH], 0xfffff6d5)
            self.assertTrue(all(p >> 24 == 255 for p in pixels))
        self.assertEqual(len(os.listdir("/proc/self/fd")), before)

    def test_out_of_bounds_input_and_missing_destination_fail_closed(self):
        pixels = (c.c_uint32 * (WIDTH * HEIGHT))()
        for x, y in [(-1, 0), (0, -1), (WIDTH, 0), (0, HEIGHT), (2**31 - 1, 0)]:
            self.assertFalse(self.native.render_sample(x, y, pixels))
        self.assertFalse(self.native.render_sample(1, 1, None))
        self.assertFalse(any(pixels))

    def test_client_rejects_broken_framing_and_closes_unexpected_descriptors(self):
        before = len(os.listdir("/proc/self/fd"))
        for size, fds in [(4, 0), (9, 0), (260, 0), (8, 1), (8, 3)]:
            local, remote = socket.socketpair()
            with local, remote:
                rights = [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array("i", [remote.fileno()] * fds))]
                remote.sendmsg([struct.pack("=II", 2, size << 16)], rights if fds else [])
                remote.shutdown(socket.SHUT_WR)
                self.assertFalse(self.native.run_sample_client(local.fileno()))
        self.assertEqual(len(os.listdir("/proc/self/fd")), before)

    def test_same_client_against_independent_wlroots_pixman_compositor(self):
        """Ubuntu 24.04, libwlroots12t64. No desktop, device or display socket."""
        try:
            wl = c.CDLL("libwayland-server.so.0")
            wlr = c.CDLL("libwlroots.so.12")  # wlroots 0.17 ABI
            pixman = c.CDLL("libpixman-1.so.0")
        except OSError:
            self.skipTest("optional reference compositor needs wlroots 0.17 with Pixman")

        ptr, num = c.c_void_p, c.c_int

        def bind(function, result, *args):
            function.restype = result
            function.argtypes = args
            return function

        renderer = bind(wlr.wlr_pixman_renderer_create, ptr)()
        self.assertTrue(renderer)
        self.addCleanup(bind(wlr.wlr_renderer_destroy, None, ptr), renderer)
        display = bind(wl.wl_display_create, ptr)()
        self.assertTrue(display)
        self.addCleanup(bind(wl.wl_display_destroy, None, ptr), display)
        self.addCleanup(bind(wl.wl_display_destroy_clients, None, ptr), display)
        self.assertTrue(bind(wlr.wlr_renderer_init_wl_display, c.c_bool, ptr, ptr)(renderer, display))
        self.assertTrue(bind(wlr.wlr_compositor_create, ptr, ptr, num, ptr)(display, 4, renderer))
        self.assertTrue(bind(wlr.wlr_xdg_shell_create, ptr, ptr, num)(display, 1))
        seat = bind(wlr.wlr_seat_create, ptr, ptr, c.c_char_p)(display, b"test")
        self.assertTrue(seat)
        bind(wlr.wlr_seat_set_capabilities, None, ptr, num)(seat, 1)
        enter = bind(wlr.wlr_seat_pointer_notify_enter, None, ptr, ptr, c.c_double, c.c_double)
        motion = bind(wlr.wlr_seat_pointer_notify_motion, None, ptr, num, c.c_double, c.c_double)
        button = bind(wlr.wlr_seat_pointer_notify_button, num, ptr, num, num, num)
        loop = bind(wl.wl_display_get_event_loop, ptr, ptr)(display)
        clients = bind(wl.wl_display_get_client_list, ptr, ptr)(display)
        get_object = bind(wl.wl_client_get_object, ptr, ptr, num)
        get_class = bind(wl.wl_resource_get_class, c.c_char_p, ptr)
        frame_done = bind(wlr.wlr_surface_send_frame_done, None, ptr, ptr)
        frames = []
        last_texture = None
        local, remote = socket.socketpair()
        with local, remote, ThreadPoolExecutor(max_workers=1) as worker:
            client = bind(wl.wl_client_create, ptr, ptr, num)(display, remote.fileno())
            self.assertTrue(client)
            remote.detach()  # wl_client owns this endpoint now
            future = worker.submit(self.native.run_sample_client, local.fileno())
            try:
                deadline = time.monotonic() + 5
                while not future.done() and time.monotonic() < deadline:
                    self.assertGreaterEqual(bind(wl.wl_event_loop_dispatch, num, ptr, num)(loop, 20), 0)
                    self.assertFalse(bind(wl.wl_list_empty, num, ptr)(clients))
                    resources = {get_class(obj): obj for i in range(1, 64)
                                 if (obj := get_object(client, i))}
                    if b"wl_surface" in resources and b"wl_callback" in resources:
                        self.assertIn(b"xdg_toplevel", resources)
                        surface = bind(wlr.wlr_surface_from_resource, ptr, ptr)(resources[b"wl_surface"])
                        texture = bind(wlr.wlr_surface_get_texture, ptr, ptr)(surface)
                        # frame and commit can arrive in separate dispatches.
                        if texture and texture != last_texture:
                            last_texture = texture
                            image = bind(wlr.wlr_pixman_texture_get_image, ptr, ptr)(texture)
                            self.assertTrue(image)
                            self.assertEqual(bind(pixman.pixman_image_get_width, num, ptr)(image), WIDTH)
                            self.assertEqual(bind(pixman.pixman_image_get_height, num, ptr)(image), HEIGHT)
                            stride = bind(pixman.pixman_image_get_stride, num, ptr)(image)
                            data = bind(pixman.pixman_image_get_data, ptr, ptr)(image)
                            frames.append(c.c_uint32.from_address(data + stride * 61 + 4 * 117).value)
                            if len(frames) == 1:
                                self.assertIn(b"wl_pointer", resources)
                                enter(seat, surface, 322, 82)
                                self.assertTrue(button(seat, 1001, 0x110, 1))
                                motion(seat, 1002, 207.25, 190.5)
                                motion(seat, 1003, 117.75, 61.25)
                                self.assertTrue(button(seat, 1004, 0x110, 0))
                            frame_done(surface, (c.c_long * 2)(1, len(frames) * 10000000))
                    bind(wl.wl_display_flush_clients, None, ptr)(display)
                self.assertTrue(future.result(timeout=0.2))
            finally:
                local.shutdown(socket.SHUT_RDWR)
        self.assertEqual(len(frames), 2)
        self.assertNotEqual(frames[0], frames[1])
        self.assertEqual(frames[1], 0xfffff6d5)

    def test_real_wlclient_process_against_independent_wlroots_pixman_compositor(self):
        """Compile wlclient.c and run it as a separate process against wlroots 0.17 Pixman."""
        if not shutil.which("gcc"):
            self.skipTest("needs a Linux C compiler")
        try:
            wl = c.CDLL("libwayland-server.so.0")
            wlr = c.CDLL("libwlroots.so.12")
            pixman = c.CDLL("libpixman-1.so.0")
        except OSError:
            self.skipTest("optional reference compositor needs wlroots 0.17 with Pixman")

        with tempfile.TemporaryDirectory() as work:
            exe = Path(work) / "wlclient"
            subprocess.run(["gcc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
                            WLCLIENT_SOURCE, "-o", exe], check=True)
            ptr, num = c.c_void_p, c.c_int

            def bind(function, result, *args):
                function.restype = result
                function.argtypes = args
                return function

            renderer = bind(wlr.wlr_pixman_renderer_create, ptr)()
            self.assertTrue(renderer)
            self.addCleanup(bind(wlr.wlr_renderer_destroy, None, ptr), renderer)
            display = bind(wl.wl_display_create, ptr)()
            self.assertTrue(display)
            self.addCleanup(bind(wl.wl_display_destroy, None, ptr), display)
            self.addCleanup(bind(wl.wl_display_destroy_clients, None, ptr), display)
            self.assertTrue(bind(wlr.wlr_renderer_init_wl_display, c.c_bool, ptr, ptr)(renderer, display))
            self.assertTrue(bind(wlr.wlr_compositor_create, ptr, ptr, num, ptr)(display, 4, renderer))
            self.assertTrue(bind(wlr.wlr_xdg_shell_create, ptr, ptr, num)(display, 1))
            seat = bind(wlr.wlr_seat_create, ptr, ptr, c.c_char_p)(display, b"seat0")
            self.assertTrue(seat)
            bind(wlr.wlr_seat_set_capabilities, None, ptr, num)(seat, 3)  # pointer + keyboard
            enter = bind(wlr.wlr_seat_pointer_notify_enter, None, ptr, ptr, c.c_double, c.c_double)
            motion = bind(wlr.wlr_seat_pointer_notify_motion, None, ptr, num, c.c_double, c.c_double)
            button = bind(wlr.wlr_seat_pointer_notify_button, num, ptr, num, num, num)
            kbd_enter = bind(wlr.wlr_seat_keyboard_notify_enter, None, ptr, ptr, ptr, num, ptr)
            kbd_key = bind(wlr.wlr_seat_keyboard_notify_key, None, ptr, num, num, num)
            loop = bind(wl.wl_display_get_event_loop, ptr, ptr)(display)
            get_object = bind(wl.wl_client_get_object, ptr, ptr, num)
            get_class = bind(wl.wl_resource_get_class, c.c_char_p, ptr)
            frame_done = bind(wlr.wlr_surface_send_frame_done, None, ptr, ptr)

            local, remote = socket.socketpair()
            os.set_inheritable(local.fileno(), True)
            with local, remote:
                client = bind(wl.wl_client_create, ptr, ptr, num)(display, remote.fileno())
                self.assertTrue(client)
                remote.detach()

                err_r, err_w = os.pipe()
                pid = os.fork()
                if pid == 0:
                    try:
                        if local.fileno() != 3:
                            os.dup2(local.fileno(), 3)
                        os.set_inheritable(3, True)
                        os.dup2(err_w, 2)
                        devnull = os.open("/dev/null", os.O_RDWR)
                        os.dup2(devnull, 0)
                        os.dup2(devnull, 1)
                        os.closerange(4, 1024)
                        os.execve(str(exe), [
                            str(exe), "--bg", "#101624", "--surface", "#1B2438", "--fg", "#E8EEF7",
                            "--accent", "#3DD6C6", "--muted", "#8FA2BC", "--max-frames", "3",
                        ], {})
                    except BaseException:
                        os._exit(99)
                os.close(err_w)
                frames = []
                last_texture = None
                sent_ptr = False
                sent_key = False
                status = None
                try:
                    deadline = time.monotonic() + 5
                    while time.monotonic() < deadline:
                        done_pid, st = os.waitpid(pid, os.WNOHANG)
                        if done_pid == pid:
                            status = os.waitstatus_to_exitcode(st)
                            break
                        bind(wl.wl_event_loop_dispatch, num, ptr, num)(loop, 20)
                        resources = {get_class(obj): obj for i in range(1, 64)
                                     if (obj := get_object(client, i))}
                        if b"wl_surface" in resources:
                            surface = bind(wlr.wlr_surface_from_resource, ptr, ptr)(resources[b"wl_surface"])
                            texture = bind(wlr.wlr_surface_get_texture, ptr, ptr)(surface)
                            if texture and texture != last_texture:
                                last_texture = texture
                                image = bind(wlr.wlr_pixman_texture_get_image, ptr, ptr)(texture)
                                self.assertTrue(image)
                                self.assertEqual(bind(pixman.pixman_image_get_width, num, ptr)(image), WIDTH)
                                self.assertEqual(bind(pixman.pixman_image_get_height, num, ptr)(image), HEIGHT)
                                stride = bind(pixman.pixman_image_get_stride, num, ptr)(image)
                                data = bind(pixman.pixman_image_get_data, ptr, ptr)(image)
                                buf = bytes((c.c_char * (stride * HEIGHT)).from_address(data))
                                frames.append(buf)
                                if len(frames) == 1 and not sent_ptr:
                                    self.assertIn(b"wl_pointer", resources)
                                    self.assertIn(b"wl_keyboard", resources)
                                    enter(seat, surface, 240, 148)
                                    motion(seat, 1001, 100.0, 110.0)
                                    button(seat, 1002, 0x110, 1)
                                    button(seat, 1003, 0x110, 0)
                                    sent_ptr = True
                                elif len(frames) == 2 and not sent_key:
                                    kbd_enter(seat, surface, None, 0, None)
                                    kbd_key(seat, 1004, 15, 1)  # Tab switches telemetry card
                                    kbd_key(seat, 1005, 15, 0)
                                    sent_key = True
                                frame_done(surface, (c.c_long * 2)(1, len(frames) * 16000000))
                        bind(wl.wl_display_flush_clients, None, ptr)(display)
                    if status is None:
                        os.kill(pid, 9)
                        _, st = os.waitpid(pid, 0)
                        status = os.waitstatus_to_exitcode(st)
                    stderr_bytes = os.read(err_r, 4096)
                    self.assertEqual(status, 0, stderr_bytes)
                finally:
                    os.close(err_r)
                self.assertEqual(len(frames), 3)
                self.assertNotEqual(frames[0], frames[1])
                self.assertNotEqual(frames[1], frames[2])


if __name__ == "__main__":
    unittest.main()
