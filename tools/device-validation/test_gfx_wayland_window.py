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

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gfx_wayland_window as launch  # noqa: E402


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
