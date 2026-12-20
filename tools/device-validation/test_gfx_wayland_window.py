"""W04 protocol and local control checks. No device or live compositor required."""
import array
import contextlib
import io
import json
import os
from pathlib import Path
import socket
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gfx_wayland_window as launch  # noqa: E402
import gfx_wayland_app as app  # noqa: E402


def words(*values):
    return struct.pack(f"={len(values)}I", *values)


def name_arg(name):
    name = name.encode("ascii") + b"\0"
    return words(24, len(name)) + name + b"\0" * (-len(name) % 4) + words(1)


def configure(window, *states, w=1280, h=720):
    window.event(9, 0, words(w, h, 4 * len(states), *states))
    window.event(8, 0, words(42))


def scene():
    win = launch.Window(1280, 720)
    win.request(1, 1, words(2))
    win.event(2, 0, name_arg("wl_output"))
    win.request(2, 0, name_arg("xdg_wm_base") + words(5))
    win.request(2, 0, name_arg("wl_shm") + words(6))
    win.request(5, 2, words(8, 7))
    fullscreen = win.request(8, 1, words(9))
    win.request(6, 0, words(11, 1280 * 720 * 4))
    win.request(11, 0, words(12, 0, 1280, 720, 5120, 1))
    return win, fullscreen


def mapped():
    win, _ = scene()
    configure(win, 2, 4)
    win.request(8, 4, words(42))
    win.request(7, 1, words(12, 0, 0))
    win.request(7, 6, b"")
    return win


class AppTests(unittest.TestCase):
    output = """HEADLESS-1 "Desktop"
  Enabled: yes
  Modes:
    640x480 px, 60.000000 Hz
    1280x720 px (preferred, current)
  Position: 0,0
  Transform: normal
  Scale: 1.000000
"""

    def test_output_requires_one_verified_mode_and_exact_integer_scale(self):
        self.assertEqual(app.Output((1280, 720), 1), app.output_size(self.output))
        mobile = self.output.replace("1280x720", "1080x2400").replace("1.000000", "2.000000")
        mode = app.output_size(mobile)
        self.assertEqual((540, 1200), mode.logical)
        self.assertEqual((1080, 2400), mode.destination((540, 1200)))
        self.assertIsNone(mode.destination((540, 1199)))
        self.assertIsNone(app.output_size(mobile.replace("1080", "1081")))
        self.assertIsNone(app.output_size(mobile + "  Scale: 1.0\n"))
        for description in (self.output * 2, self.output.replace("1.000000", "1.250000"),
                            self.output.replace("normal", "90"), self.output.replace("1280", "4097"),
                            self.output.replace("current", "available"), self.output.replace("yes", "no")):
            self.assertIsNone(app.output_size(description))

    def test_wayland_only_and_explicit_gpu_disable(self):
        env = {"DISPLAY": "ignored", "WAYLAND_SOCKET": "42", "ORCHESTELLA_VK_TOKEN": "unused",
               "ORCHESTELLA_QA_WINDOW_FD": "44", "QT_QPA_PLATFORM": "auto"}
        app.prepare_environment(env)
        for key in ("DISPLAY", "WAYLAND_SOCKET", "ORCHESTELLA_VK_TOKEN", "ORCHESTELLA_QA_WINDOW_FD"):
            self.assertNotIn(key, env)
        for key in ("QT_QPA_PLATFORM", "SDL_VIDEODRIVER", "GDK_BACKEND", "XDG_SESSION_TYPE"):
            self.assertEqual("wayland", env[key])
        self.assertEqual("0", env["ORCHESTELLA_VK_HOST_COMPOSITE"])
        with patch.object(Path, "read_bytes", return_value=b"console=tty0"), \
                patch.object(os.path, "isfile", return_value=True), patch.object(os, "access", return_value=True):
            self.assertTrue(app.enabled(env))
            self.assertFalse(app.enabled(dict(env, ORCHESTELLA_GPU_DISABLED="1")))
            self.assertFalse(app.enabled(dict(env, ORCHESTELLA_GPU_HARDWARE_ACCELERATED="0")))
            with patch.object(Path, "read_bytes", return_value=b"console=tty0 nomodeset"):
                self.assertFalse(app.enabled(env))

    def test_native_cube_selection(self):
        with patch.object(app.shutil, "which", side_effect=lambda name: name == "vkcube"):
            self.assertEqual(["vkcube", "--wsi", "wayland", "--width", "800", "--height", "600"],
                             app.cube((800, 600)))
        with patch.object(app.shutil, "which", return_value="found"):
            self.assertEqual(["vkcube-wayland"], app.cube(None))


class StateTests(unittest.TestCase):
    def test_client_and_fallback_do_not_inherit_x11_or_stale_control_descriptors(self):
        original = dict(DISPLAY=":0", XAUTHORITY="unused", GDK_BACKEND="x11",
                        WAYLAND_DISPLAY="wayland-2", WAYLAND_SOCKET="8", ORCHESTELLA_QA_WINDOW_FD="9")
        cleaned = launch.wayland_env(original)
        for name in ("DISPLAY", "XAUTHORITY", "WAYLAND_SOCKET", "ORCHESTELLA_QA_WINDOW_FD"):
            self.assertNotIn(name, cleaned)
        self.assertEqual("wayland-2", cleaned["WAYLAND_DISPLAY"])
        self.assertEqual("wayland", cleaned["GDK_BACKEND"])
        self.assertEqual(":0", original["DISPLAY"])

    def test_requires_matching_configure_ack_buffer_and_commit(self):
        win, request = scene()
        self.assertEqual(words(9, (12 << 16) | 11, 0), request)
        configure(win, 2, 4)
        win.request(8, 4, words(41))
        win.request(7, 1, words(12, 0, 0))
        win.request(7, 6, b"")
        self.assertFalse(win.visible())
        win.request(8, 4, words(42))
        self.assertFalse(win.visible())
        win.request(7, 6, b"")
        self.assertTrue(win.visible())
        self.assertEqual(1, win.frames)
        configure(win, 2, 4, w=640)
        self.assertFalse(win.visible())

    def test_deactivation_resize_and_suspension_revoke_before_ack(self):
        for states in ((2,), (4,), (2, 3, 4), (2, 4, 9)):
            win = mapped()
            self.assertTrue(win.visible())
            configure(win, *states)
            self.assertFalse(win.visible())
            win.request(8, 4, words(42))
            win.request(7, 6, b"")
            self.assertFalse(win.visible())

    def test_identical_configure_preserves_committed_placement(self):
        win = mapped()
        configure(win, 2, 4)
        self.assertTrue(win.visible())
        configure(win, 2)
        self.assertFalse(win.visible())
        configure(win, 2, 4)
        self.assertFalse(win.visible())

    def test_unmap_popup_new_role_scale_and_output_loss(self):
        for obj, op, data in ((7, 1, words(0, 0, 0)), (7, 0, b""), (7, 8, words(2)),
                              (5, 2, words(30, 31)), (8, 2, words(99)), (9, 12, b"")):
            win = mapped()
            win.request(obj, op, data)
            win.request(7, 6, b"")
            self.assertFalse(win.visible())
        for obj, op, data in ((2, 1, words(24)), (9, 1, b"")):
            win = mapped()
            win.event(obj, op, data)
            self.assertFalse(win.visible())

    def test_buffer_dimensions_are_independent_of_configure(self):
        win = mapped()
        win.request(11, 0, words(17, 0, 1279, 720, 5120, 1))
        win.request(7, 1, words(17, 0, 0))
        win.request(7, 6, b"")
        self.assertFalse(win.visible())

    def test_geometry_changes_apply_on_commit_and_scale_is_not_assumed(self):
        win = mapped()
        win.request(8, 3, words(0, 0, 640, 480))
        self.assertTrue(win.visible())
        win.request(7, 6, b"")
        self.assertFalse(win.visible())
        for op, value in ((2, 2), (3, 1)):
            win = mapped()
            win.event(7, op, words(value))
            self.assertTrue(win.revoked)


@unittest.skipUnless(sys.platform == "linux", "Linux Wayland socket ABI")
class LocalSocketTests(unittest.TestCase):
    def setUp(self):
        stack = contextlib.ExitStack()
        self.addCleanup(stack.close)
        self.layers, self.relay = map(stack.enter_context, socket.socketpair())
        self.control, self.icd = map(stack.enter_context, socket.socketpair(type=socket.SOCK_SEQPACKET))
        for s in (self.layers, self.relay, self.control, self.icd):
            s.settimeout(1)
        self.control.setsockopt(socket.SOL_SOCKET, socket.SO_PASSCRED, 1)
        stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
        self.pid = os.getpid()
        self.sid = (self.pid << 32) | 10
        self.overlay = launch.Overlay(self.layers, self.control, 123)
        self.win = mapped()

    def offer(self, *, sid=None, inode=123, wl_id=7, width=1280):
        return struct.pack("=QQIIII", self.sid if sid is None else sid, inode, wl_id, width, 720, 12)

    def start(self):
        self.icd.send(self.offer())
        self.overlay.update(self.win, self.pid, [self.control], 10)
        content = json.loads(self.relay.recv(512))
        self.assertEqual([dict(surface_id=self.sid, z_order=1, x=0, y=0, w=1280, h=720)], content["layers"])
        self.assertEqual(self.sid, struct.unpack("=QQ", self.icd.recv(16))[0])

    def test_focus_loss_requires_fresh_id_and_live_reactivated_commit(self):
        self.start()
        configure(self.win, 2)
        self.overlay.update(self.win, self.pid, [], 11)
        self.assertEqual(dict(generation=3, layers=[]), json.loads(self.relay.recv(512)))
        self.assertEqual((self.sid, 0), struct.unpack("=QQ", self.icd.recv(16)))
        self.win.request(7, 1, words(12, 0, 0))
        self.win.request(7, 6, b"")
        self.icd.send(self.offer(sid=self.sid + 1))
        self.overlay.update(self.win, self.pid, [self.control], 12)
        configure(self.win, 2, 4)
        self.win.request(8, 4, words(42))
        self.win.request(7, 6, b"")  # no new buffer after activation
        self.overlay.update(self.win, self.pid, [], 13)
        self.assertFalse(self.overlay.direct)
        self.win.request(7, 1, words(12, 0, 0))
        self.win.request(7, 6, b"")
        self.overlay.update(self.win, self.pid, [], 14)
        active = json.loads(self.relay.recv(512))
        self.assertEqual(4, active["generation"])
        self.assertEqual(self.sid + 1, active["layers"][0]["surface_id"])
        self.assertEqual(self.sid + 1, struct.unpack("=QQ", self.icd.recv(16))[0])

    def test_no_reactivation_from_replayed_offer(self):
        self.start()
        configure(self.win, 2)
        self.overlay.update(self.win, self.pid, [], 11)
        self.icd.recv(16)
        self.relay.recv(512)
        self.icd.send(self.offer())
        self.overlay.update(mapped(), self.pid, [self.control], 12)
        self.assertFalse(self.overlay.direct)
        self.assertEqual(b"", self.icd.recv(16))

    def test_same_size_swapchain_replacement_hides_previous_until_new_commit(self):
        self.start()
        self.win.request(11, 0, words(17, 0, 1280, 720, 5120, 1))
        new = self.offer(sid=self.sid + 1)[:-4] + words(17)
        self.icd.send(new)
        self.overlay.update(self.win, self.pid, [self.control], 11)
        self.assertEqual([], json.loads(self.relay.recv(512))["layers"])
        self.assertFalse(self.overlay.direct)
        self.win.request(7, 1, words(17, 0, 0))
        self.win.request(7, 6, b"")
        self.overlay.update(self.win, self.pid, [], 12)
        self.assertEqual(self.sid + 1, json.loads(self.relay.recv(512))["layers"][0]["surface_id"])
        self.assertEqual(self.sid + 1, struct.unpack("=QQ", self.icd.recv(16))[0])
        self.win.request(5, 2, words(30, 31))
        self.overlay.update(self.win, self.pid, [], 13)
        self.assertEqual([], json.loads(self.relay.recv(512))["layers"])
        self.assertEqual(b"", self.icd.recv(16))

    def test_wrong_sender_display_or_record_fails_closed(self):
        for packet, pid in ((self.offer(sid=7), self.pid), (self.offer(inode=124), self.pid),
                            (self.offer(), self.pid + 1), (self.offer() + b"!", self.pid)):
            self.icd.send(packet)
            with self.assertRaises(ValueError):
                launch.receive_offer(self.control, pid, 123)

    def test_no_grant_for_different_role_or_dimensions(self):
        for packet in (self.offer(width=1281), self.offer(sid=self.sid + 1, wl_id=8)):
            self.icd.send(packet)
            self.overlay.update(self.win, self.pid, [self.control], 10)
            self.assertFalse(self.overlay.direct)

    def test_resize_cannot_promote_destroyed_swapchain_with_same_dimensions(self):
        self.win.request(12, 0, b"")
        self.icd.send(self.offer())
        self.overlay.update(self.win, self.pid, [self.control], 10)
        self.assertFalse(self.overlay.direct)

    def test_resize_requires_independent_output_proof_for_this_offer(self):
        self.start()
        configure(self.win, 2, 4, w=960)
        self.overlay.update(self.win, self.pid, [], 11)
        self.assertEqual([], json.loads(self.relay.recv(512))["layers"])
        self.assertEqual((self.sid, 0), struct.unpack("=QQ", self.icd.recv(16)))
        self.win.request(8, 4, words(42))
        self.win.request(8, 3, words(0, 0, 960, 720))
        self.win.request(11, 0, words(17, 0, 960, 720, 3840, 1))
        self.win.request(7, 1, words(17, 0, 0))
        self.win.request(7, 6, b"")
        self.icd.send(self.offer(sid=self.sid + 1, width=960)[:-4] + words(17))
        self.overlay.update(self.win, self.pid, [self.control], 12)
        self.assertFalse(self.overlay.direct)  # fixed QA viewport
        self.overlay.verify_output = lambda sid, size, now: False
        self.overlay.update(self.win, self.pid, [], 13)
        self.assertFalse(self.overlay.direct)
        self.assertEqual((1280, 720), self.win.extent)
        self.overlay.verify_output = lambda sid, size, now: (960, 720) if sid == self.sid + 1 and size == (960, 720) else None
        self.overlay.update(self.win, self.pid, [], 14)
        self.assertEqual((960, 720), self.win.extent)
        self.assertEqual(960, json.loads(self.relay.recv(512))["layers"][0]["w"])

    def test_scaled_output_expands_only_destination_never_the_committed_surface(self):
        mode = app.Output((2560, 1440), 2)
        self.overlay.verify_output = lambda sid, size, now: mode.destination(size)
        self.icd.send(self.offer())
        self.overlay.update(self.win, self.pid, [self.control], 10)
        self.assertEqual((1280, 720), self.win.extent)
        layer = json.loads(self.relay.recv(512))["layers"][0]
        self.assertEqual((2560, 1440), (layer["w"], layer["h"]))

    def test_output_probe_does_not_authorize_a_new_swapchain_with_an_old_reply(self):
        with tempfile.TemporaryDirectory() as directory, contextlib.ExitStack() as stack:
            control = app.UserControl(stack, os.path.join(directory, "stop"))
            with patch.object(app, "current_output", side_effect=[app.Output((1280, 720), 1), None]):
                self.assertFalse(control.verify_output(1, (1280, 720), 10))
                control.probe[1].result(timeout=1)
                self.assertFalse(control.verify_output(2, (1280, 720), 11))
                control.probe[1].result(timeout=1)
                self.assertFalse(control.verify_output(2, (1280, 720), 12))
                self.assertIsNone(control.probe)
                self.assertFalse(control.verify_output(2, (1280, 720), 12.5))
                self.assertIsNone(control.probe)

    def test_waits_for_live_ack_and_an_additional_commit(self):
        with tempfile.TemporaryDirectory() as root:
            checkpoint = launch.ExerciseCheckpoint(root, "w04-window-" + "a" * 32 + ".ack")
            self.assertFalse(checkpoint.observe(2, 0))
            self.assertFalse(checkpoint.observe(3, 1))
            self.assertFalse(checkpoint.observe(4, 2))
            Path(checkpoint.path).touch(mode=0o600)
            self.assertFalse(checkpoint.observe(5, 3))
            self.assertFalse(checkpoint.observe(5, 4))
            self.assertTrue(checkpoint.observe(6, 5))

    def test_early_or_missing_ack_never_confirms_fallback(self):
        with tempfile.TemporaryDirectory() as root:
            name = "w04-window-" + "b" * 32 + ".ack"
            checkpoint = launch.ExerciseCheckpoint(root, name)
            self.assertFalse(checkpoint.observe(3, 1))
            with self.assertRaisesRegex(ValueError, "ack_timeout"):
                checkpoint.observe(4, 16)
            Path(checkpoint.path).touch(mode=0o600)
            with self.assertRaisesRegex(ValueError, "early_ack"):
                launch.ExerciseCheckpoint(root, name).observe(4, 17)
            with self.assertRaisesRegex(ValueError, "ack_name"):
                launch.ExerciseCheckpoint(root, "../unsafe")

    def test_relay_eof_does_not_stop_wayland(self):
        self.start()
        self.relay.close()
        self.overlay.update(self.win, self.pid, [self.layers], 11)
        self.assertEqual(b"", self.icd.recv(16))
        self.win.request(7, 1, words(12, 0, 0))
        self.win.request(7, 6, b"")
        self.assertEqual(2, self.win.frames)

    def test_interactive_relay_disconnect_hides_without_destroying_control(self):
        self.start()
        self.relay.close()
        self.overlay.update(self.win, self.pid, [self.layers], 11, listener=object())
        self.assertFalse(self.overlay.direct)
        self.assertIsNone(self.overlay.layers)
        self.assertFalse(self.overlay.closed)
        self.assertEqual((self.sid, 0), struct.unpack("=QQ", self.icd.recv(16)))
        self.icd.send(self.offer(sid=self.sid + 1))
        self.overlay.update(self.win, self.pid, [self.control], 12, listener=object())
        self.assertFalse(self.overlay.direct)

    def test_stop_socket_rejects_unknown_message_and_preserves_replacement(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "stop")
            with contextlib.ExitStack() as stack:
                control = app.UserControl(stack, path)
                with socket.socket(socket.AF_UNIX) as client:
                    client.connect(path)
                    client.sendall(b"INVALID\n")
                    self.assertFalse(control.requested())
                os.unlink(path)
                Path(path).touch(mode=0o600)
            self.assertTrue(Path(path).is_file())

    def test_idle_window_does_not_fill_the_driver_queue(self):
        self.start()
        for n in range(1, 33):
            self.overlay.update(self.win, self.pid, [], 10 + n)
        self.assertFalse(launch.select.select([self.icd], [], [], 0)[0])
        self.win.request(7, 6, b"")
        self.overlay.update(self.win, self.pid, [], 44)
        self.assertEqual(self.sid, struct.unpack("=QQ", self.icd.recv(16))[0])

    def test_fragmented_rights_and_invalid_metadata(self):
        pipe = launch.Pipe(self.win.event, self.win.revoke)
        self.addCleanup(pipe.close)
        reader, writer = socket.socketpair()
        self.addCleanup(reader.close)
        self.addCleanup(writer.close)
        frame = words(9, 12 << 16, 1)  # short configure, but valid outer frame
        fds = array.array("i", [self.icd.fileno()])
        self.relay.sendmsg([frame[:7]], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, fds)])
        self.assertTrue(pipe.relay(self.layers, writer))
        self.relay.sendall(frame[7:])
        self.assertTrue(pipe.relay(self.layers, writer))
        data, anc, _, _ = reader.recvmsg(64, socket.CMSG_SPACE(fds.itemsize))
        self.assertEqual(frame, data)
        fd, = struct.unpack("=i", anc[0][2])
        self.addCleanup(os.close, fd)
        self.assertEqual(os.fstat(self.icd.fileno()), os.fstat(fd))
        self.assertTrue(self.win.revoked)


if __name__ == "__main__":
    unittest.main()
