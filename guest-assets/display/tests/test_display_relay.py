#!/usr/bin/env python3
"""Synthetic protocol peers on real local pipes/AF_UNIX sockets; not a guest/wayvnc test."""
import importlib.util
import os
from pathlib import Path
import select
import socket
import struct
import subprocess
import sys
import time
import unittest
import contextlib
import json
import stat
import threading
from types import SimpleNamespace
from unittest.mock import patch, Mock

MODULE_PATH = Path(__file__).resolve().parents[1] / "display-relay.py"
spec = importlib.util.spec_from_file_location("orchestella_display_relay", MODULE_PATH)
relay = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = relay
spec.loader.exec_module(relay)
TOKEN = b"0123456789abcdef" * 4


def read_exact(fd, size, timeout=3):
    data = bytearray()
    end = time.monotonic() + timeout
    while len(data) < size:
        ready, _, _ = select.select([fd], [], [], max(0, end - time.monotonic()))
        if not ready:
            raise AssertionError("timed out waiting for local wire data")
        part = os.read(fd, size - len(data))
        if not part:
            raise AssertionError("local wire ended before expected bytes")
        data.extend(part)
    return bytes(data)


def read_line(fd):
    result = bytearray()
    while len(result) < 256:
        result.extend(read_exact(fd, 1))
        if result[-1] == 10:
            return bytes(result)
    raise AssertionError("test response exceeded limit")


class Peer:
    def __init__(self, fail_connect=False):
        self.backend, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        self.control, self.control_guest = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        command = [sys.executable, "-I", "-B", str(Path(__file__).resolve()), "--wire-peer", str(child.fileno())]
        if fail_connect:
            command.append("fail")
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.PIPE, pass_fds=(child.fileno(),), close_fds=True)
        child.close()

    def send(self, data):
        self.process.stdin.write(data)
        self.process.stdin.flush()

    def line(self):
        return read_line(self.process.stdout.fileno())

    def close(self):
        if self.process.poll() is None:
            self.process.stdin.close()
            self.backend.close()
            try:
                self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=3)
        self.backend.close()
        self.control.close()
        self.control_guest.close()
        for stream in (self.process.stdin, self.process.stdout, self.process.stderr):
            if not stream.closed:
                stream.close()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()


class AuthenticatedWireTests(unittest.TestCase):
    def test_desktop_blend_requires_explicit_support_and_auth(self):
        for enabled, token, expected in ((True, TOKEN, "blend"), (True, b"f" * 64, None),
                                         (False, TOKEN, None)):
            a, b = socket.socketpair()
            with a, b:
                a.sendall(relay.BLEND_PREAMBLE + token + b"\n")
                self.assertEqual(expected, relay.authorize_mode(
                    b.fileno(), b.fileno(), TOKEN, max_attempts=1, allow_blend=enabled))

    def test_desktop_blend_rejects_an_ordinary_client_with_the_same_uid(self):
        client, server = socket.socketpair()
        with client, server, patch.object(relay, "_connect_private_unix_socket", return_value=server):
            with self.assertRaises(relay.Rejected):
                relay.connect_desktop_blend(SimpleNamespace(pw_uid=os.geteuid()))
            self.assertEqual(-1, server.fileno())

    def test_auth_error_recovers_then_forwards_pixels_and_input_without_touching_control(self):
        with Peer() as peer:
            peer.send(b"ORCHESTELLA/DISPLAY 1 " + b"f" * 64 + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR auth\n", peer.line())
            self.assertFalse(select.select([peer.backend], [], [], 0)[0])
            peer.control.sendall(b"ORCHESTELLA/PING\n")
            self.assertEqual(b"ORCHESTELLA/PING\n", peer.control_guest.recv(32))
            peer.send(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY READY 1\n", peer.line())
            # A literal 1x1 Raw red pixel response and an X11 U+4E2D key input packet.
            frame = bytes.fromhex("000000010000000000010001000000000000ff00")
            peer.backend.sendall(b"RFB 003.008\n" + frame)
            self.assertEqual(b"RFB 003.008\n" + frame, read_exact(peer.process.stdout.fileno(), 12 + len(frame)))
            input_packet = bytes.fromhex("04 01 00 00 01 00 4e 2d 04 00 00 00 01 00 4e 2d 05 04 00 00 00 00")
            peer.send(input_packet)
            self.assertEqual(input_packet, read_exact(peer.backend.fileno(), len(input_packet)))
            peer.backend.shutdown(socket.SHUT_WR)
            self.assertEqual(0, peer.process.wait(timeout=3))
            self.assertEqual(b"", peer.process.stderr.read())

    def test_malformed_and_oversized_lines_resynchronize_to_next_token(self):
        with Peer() as peer:
            peer.send(b"ORCHESTELLA/DISPLAY 2 " + TOKEN + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", peer.line())
            peer.send(b"x" * 1024 + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", peer.line())
            peer.send(b"ORCHESTELLA/DISPLAY 1 " + TOKEN.upper() + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", peer.line())
            peer.send(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
            self.assertEqual(b"ORCHESTELLA/DISPLAY READY 1\n", peer.line())

    def test_backend_failure_never_sends_ready_and_leaks_no_exception_or_token(self):
        with Peer(fail_connect=True) as peer:
            for _ in range(2):
                peer.send(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR unavailable\n", peer.line())
            peer.process.stdin.close()
            self.assertEqual(0, peer.process.wait(timeout=3))
            self.assertEqual(b"", peer.process.stderr.read())


class StreamBoundaryTests(unittest.TestCase):
    def test_auth_reads_no_rfb_bytes_and_incomplete_preamble_has_deadline(self):
        host, server = socket.socketpair()
        try:
            packet = bytes.fromhex("04 01 00 00 01 00 4e 2d")
            host.sendall(relay.PREAMBLE + TOKEN + b"\n" + packet)
            self.assertTrue(relay.authorize(server.fileno(), server.fileno(), TOKEN))
            self.assertEqual(packet, os.read(server.fileno(), len(packet)))
            host.sendall(b"ORCHESTELLA/DISPLAY 1 partial")
            self.assertFalse(relay.authorize(server.fileno(), server.fileno(), TOKEN, timeout=0.02))
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR timeout\n", read_line(host.fileno()))
        finally:
            host.close()
            server.close()

    def test_auth_attempts_and_missing_newline_are_bounded(self):
        for payload, expected in ((relay.PREAMBLE + b"f" * 64 + b"\n", b"auth"),):
            host, server = socket.socketpair()
            try:
                host.sendall(payload * 64)
                self.assertFalse(relay.authorize(server.fileno(), server.fileno(), TOKEN))
                for _ in range(64):
                    self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR " + expected + b"\n", read_line(host.fileno()))
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR limit\n", read_line(host.fileno()))
            finally:
                host.close()
                server.close()
        host, server = socket.socketpair()
        try:
            host.sendall(b"x" * 4096)
            self.assertFalse(relay.authorize(server.fileno(), server.fileno(), TOKEN))
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR timeout\n", read_line(host.fileno()))
        finally:
            host.close()
            server.close()

    def test_backpressure_preserves_large_payload_with_bounded_buffers_and_observed_counts(self):
        host_read, host_input = os.pipe()
        host_output, host_write = os.pipe()
        backend, peer = socket.socketpair()
        results = []
        failures = []
        def run():
            try:
                results.append(relay.relay_bytes(host_read, host_write, backend, stall_timeout=3))
            except BaseException as failure:
                failures.append(failure)
        worker = threading.Thread(target=run)
        payload = bytes(range(256)) * 4096
        def produce():
            peer.sendall(payload)
            peer.shutdown(socket.SHUT_WR)
        producer = threading.Thread(target=produce)
        try:
            worker.start()
            producer.start()
            self.assertEqual(payload, read_exact(host_output, len(payload), timeout=5))
            producer.join(3)
            worker.join(3)
            self.assertFalse(producer.is_alive())
            self.assertFalse(worker.is_alive())
            self.assertEqual([], failures)
            sample = results[0]
            self.assertEqual(1_048_576, sample.backend_read_bytes)
            self.assertEqual(1_048_576, sample.host_written_bytes)
            self.assertEqual(0, sample.host_read_bytes)
            self.assertGreater(sample.maximum_buffer_bytes, 0)
            self.assertLessEqual(sample.maximum_buffer_bytes, 65536)
        finally:
            peer.close()
            backend.close()
            for fd in (host_read, host_input, host_output, host_write):
                os.close(fd)
            producer.join(3)
            worker.join(3)

    def test_closed_host_sink_fails_transport_without_background_resend(self):
        host_read, host_input = os.pipe()
        host_output, host_write = os.pipe()
        backend, peer = socket.socketpair()
        try:
            os.close(host_output)
            peer.sendall(b"real-local-byte-fixture")
            with self.assertRaises(BrokenPipeError):
                relay.relay_bytes(host_read, host_write, backend, stall_timeout=0.1)
        finally:
            peer.close()
            backend.close()
            for fd in (host_read, host_input, host_write):
                os.close(fd)


class PolicyBoundaryTests(unittest.TestCase):
    """Synthetic OS metadata tests: policy proof only, not real guest directory ownership."""
    def test_fixed_cli_rejects_path_overrides_and_privileged_or_unknown_users(self):
        for args in (("--unix-socket", "/tmp/sentinel"), ("--token-file", "/tmp/sentinel"),
                     ("--device", "/tmp/sentinel"), ("--transport", "tcp"), ("--port", "65354")):
            with self.assertRaises(relay.Rejected):
                relay.main(args)
        with patch.object(relay.os, "geteuid", return_value=1000):
            with self.assertRaisesRegex(relay.Rejected, "supervisor-identity"):
                relay.main(["--transport", "uml-loopback"])
        for name in ("root", "nobody", "unknown-display-sentinel", "../root"):
            with self.assertRaises(relay.Rejected):
                relay.normal_user(name)
        user = SimpleNamespace(pw_uid=1234, pw_gid=1234)
        self.assertEqual("/run/user/1234/orchestella/wayvnc.sock", relay.private_socket_path(user))

    def test_vsock_failure_does_not_create_tcp_fallback(self):
        calls = []
        def refuse(family, kind):
            calls.append((family, kind))
            raise OSError("synthetic transport rejection")
        with patch.object(relay.socket, "socket", side_effect=refuse):
            with self.assertRaises(OSError):
                relay.create_vsock_listener()
        self.assertEqual([(socket.AF_VSOCK, socket.SOCK_STREAM)], calls)

    def test_token_file_is_fixed_bounded_and_rejects_owner_mode_type_link_and_format(self):
        original_fstat = os.fstat
        cases = [({}, TOKEN + b"\n", True), ({"owner": 1000}, TOKEN, False),
                 ({"mode": stat.S_IFREG | 0o644}, TOKEN, False), ({"links": 2}, TOKEN, False),
                 ({"mode": stat.S_IFLNK | 0o600}, TOKEN, False), ({"size": 1_000_000}, TOKEN, False),
                 ({}, TOKEN.upper(), False), ({}, TOKEN + b"\n\n", False)]
        for changes, content, allowed in cases:
            descriptors = []
            token_fd = os.memfd_create("display-token-fixture", os.MFD_CLOEXEC)
            os.write(token_fd, content)
            os.lseek(token_fd, 0, os.SEEK_SET)
            paths = []
            def opened(path, flags, **kwargs):
                paths.append(path)
                self.assertTrue(flags & os.O_NOFOLLOW)
                if path == "bridge.token":
                    descriptors.append(token_fd)
                    return token_fd
                fd = os.memfd_create("display-dir-metadata-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd
            def metadata(fd):
                if fd != token_fd:
                    return SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
                actual = original_fstat(fd)
                return SimpleNamespace(st_mode=changes.get("mode", stat.S_IFREG | 0o600),
                                       st_uid=changes.get("owner", 0), st_nlink=changes.get("links", 1),
                                       st_size=changes.get("size", actual.st_size))
            try:
                with patch.object(relay.os, "open", side_effect=opened), patch.object(relay.os, "fstat", side_effect=metadata):
                    if allowed:
                        self.assertEqual(TOKEN, relay.read_token_file())
                    else:
                        with self.assertRaises(relay.Rejected):
                            relay.read_token_file()
                self.assertEqual(["/etc", "droidlayer", "bridge.token"], paths)
            finally:
                for fd in set(descriptors + [token_fd]):
                    with contextlib.suppress(OSError):
                        os.close(fd)

    def test_private_socket_rejects_symlink_owner_mode_and_foreign_peer(self):
        user = SimpleNamespace(pw_uid=1234, pw_gid=1234)
        cases = [(stat.S_IFLNK | 0o700, 1234, 1234, False),
                 (stat.S_IFSOCK | 0o666, 1234, 1234, False),
                 (stat.S_IFSOCK | 0o600, 4321, 1234, False),
                 (stat.S_IFSOCK | 0o600, 1234, 4321, False),
                 (stat.S_IFSOCK | 0o600, 1234, 1234, True)]
        for mode, owner, peer_uid, allowed in cases:
            descriptors = []
            paths = []
            def opened(path, flags, **kwargs):
                self.assertTrue(flags & os.O_NOFOLLOW)
                fd = os.memfd_create("display-runtime-dir-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                paths.append(path)
                return fd
            def metadata(fd):
                index = descriptors.index(fd)
                return SimpleNamespace(st_uid=0 if index < 2 else 1234,
                                       st_mode=stat.S_IFDIR | (0o755 if index < 2 else 0o700))
            backend = Mock()
            backend.getsockopt.return_value = struct.pack("3i", 111, peer_uid, 1234)
            with patch.object(relay.os, "geteuid", return_value=1234), patch.object(relay.os, "getegid", return_value=1234), \
                 patch.object(relay.os, "getgroups", return_value=[]), patch.object(relay.os, "open", side_effect=opened), \
                 patch.object(relay.os, "fstat", side_effect=metadata), \
                 patch.object(relay.os, "stat", return_value=SimpleNamespace(st_mode=mode, st_uid=owner, st_nlink=1)), \
                 patch.object(relay.socket, "socket", return_value=backend) as created:
                if allowed:
                    self.assertIs(backend, relay.connect_private_backend(user))
                    backend.connect.assert_called_once_with("/proc/self/fd/" + str(descriptors[-1]) + "/wayvnc.sock")
                else:
                    with self.assertRaises(relay.Rejected):
                        relay.connect_private_backend(user)
                    if not stat.S_ISSOCK(mode) or mode & 0o077 or owner != 1234:
                        created.assert_not_called()
                    else:
                        backend.close.assert_called_once()
            self.assertEqual(["/run", "user", "1234", "orchestella"], paths)
            for fd in descriptors:
                with self.assertRaises(OSError):
                    os.fstat(fd)

    def test_runtime_directory_symlink_owner_or_permissions_prevent_socket_creation(self):
        user = SimpleNamespace(pw_uid=1234, pw_gid=1234)
        for reject_index in (0, 1, 2, 3):
            descriptors = []
            def opened(path, flags, **kwargs):
                self.assertTrue(flags & os.O_NOFOLLOW)
                if len(descriptors) == reject_index:
                    raise OSError("synthetic symlink or missing directory")
                fd = os.memfd_create("display-runtime-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd
            def metadata(fd):
                index = descriptors.index(fd)
                return SimpleNamespace(st_uid=0 if index < 2 else 1234,
                                       st_mode=stat.S_IFDIR | (0o755 if index < 2 else 0o700))
            with patch.object(relay.os, "geteuid", return_value=1234), patch.object(relay.os, "getegid", return_value=1234), \
                 patch.object(relay.os, "getgroups", return_value=[]), patch.object(relay.os, "open", side_effect=opened), \
                 patch.object(relay.os, "fstat", side_effect=metadata), patch.object(relay.socket, "socket") as created:
                with self.assertRaises(OSError):
                    relay.connect_private_backend(user)
                created.assert_not_called()
            for fd in descriptors:
                with self.assertRaises(OSError):
                    os.fstat(fd)

    def test_direct_display_device_also_requires_verified_sysfs_name(self):
        from unittest.mock import mock_open
        for name, mode in ((b"orchestella.display\n", 0o600), (b"other.control\n", 0o600), (b"orchestella.display\n", 0o644)):
            descriptors = []
            def opened(path, flags, **kwargs):
                fd = os.memfd_create("display-device-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd
            def metadata(fd):
                return SimpleNamespace(st_uid=0, st_mode=(stat.S_IFCHR | mode if fd == descriptors[-1] and len(descriptors) == 3 else stat.S_IFDIR | 0o755),
                                       st_rdev=os.makedev(240, 1))
            with patch.object(relay.os, "open", side_effect=opened), patch.object(relay.os, "fstat", side_effect=metadata), \
                 patch.object(relay.os, "stat", return_value=SimpleNamespace(st_mode=stat.S_IFCHR | 0o600)), \
                 patch("builtins.open", mock_open(read_data=name)) as identity:
                if mode == 0o600 and name == b"orchestella.display\n":
                    fd = relay.open_display_device()
                    self.assertEqual(descriptors[-1], fd)
                    os.close(fd)
                    identity.assert_called_once_with("/sys/dev/char/240:1/name", "rb")
                else:
                    with self.assertRaises(relay.Rejected):
                        relay.open_display_device()
            for fd in descriptors:
                with self.assertRaises(OSError):
                    os.fstat(fd)

    def test_virtio_alias_cannot_redirect_to_token_or_arbitrary_device(self):
        descriptors = []
        def opened(path, flags, **kwargs):
            fd = os.memfd_create("display-device-dir-fixture", os.MFD_CLOEXEC)
            descriptors.append(fd)
            return fd
        for target in ("../bridge.token", "/etc/droidlayer/bridge.token", "../tty0"):
            with patch.object(relay.os, "open", side_effect=opened), \
                 patch.object(relay.os, "fstat", return_value=SimpleNamespace(st_uid=0, st_mode=stat.S_IFDIR | 0o755)), \
                 patch.object(relay.os, "stat", return_value=SimpleNamespace(st_mode=stat.S_IFLNK | 0o777)), \
                 patch.object(relay.os, "readlink", return_value=target):
                with self.assertRaisesRegex(relay.Rejected, "device-path"):
                    relay.open_display_device()
        for fd in descriptors:
            with self.assertRaises(OSError):
                os.fstat(fd)


class NativePrivilegeTests(unittest.TestCase):
    def test_launcher_really_execs_without_root_groups_environment_or_control_fd(self):
        """Real Linux exec as existing nobody; command-boundary capture substitutes identity probe.

        Does NOT prove the installed ordinary-user wayvnc service (absent in this sandbox).
        """
        if os.geteuid() != 0:
            self.skipTest("native privilege-drop probe requires the existing root sandbox entry")
        unprivileged = relay.pwd.getpwnam("nobody")
        read_fd, write_fd = os.pipe()
        control_read, control_write = os.pipe()
        os.set_inheritable(control_read, True)
        actual_popen = subprocess.Popen
        captured = []
        def native_probe(command, **kwargs):
            captured.append((command, kwargs))
            code = ("import os,json; "
                    "closed=False; "
                    "\ntry: os.fstat(" + str(control_read) + ")\nexcept OSError: closed=True\n"
                    "os.write(" + str(write_fd) + ",json.dumps([os.geteuid(),os.getegid(),os.getgroups(),"
                    "closed,'DISPLAY_FAKE_SECRET' in os.environ]).encode())")
            return actual_popen([sys.executable, "-I", "-B", "-c", code], **kwargs)
        trusted_source = SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=0)
        try:
            with patch.object(relay.os, "stat", return_value=trusted_source), \
                 patch.object(relay.subprocess, "Popen", side_effect=native_probe), \
                 patch.dict(os.environ, {"DISPLAY_FAKE_SECRET": "synthetic-not-a-real-credential"}):
                self.assertEqual(0, relay.launch_worker(unprivileged, read_fd, write_fd))
            os.close(write_fd)
            result = json.loads(os.read(read_fd, 512))
            self.assertEqual([65534, 65534, [], True, False], result)
            command, kwargs = captured[0]
            self.assertEqual([sys.executable, "-I", "-B"], command[:3])
            self.assertEqual(["--session", str(read_fd), str(write_fd), "nobody"], command[4:])
            self.assertNotIn(TOKEN.decode("ascii"), repr(command))
            self.assertEqual({read_fd, write_fd}, set(kwargs["pass_fds"]))
            self.assertEqual({"LANG": "C.UTF-8"}, kwargs["env"])
            self.assertTrue(kwargs["close_fds"])
        finally:
            for fd in (read_fd, write_fd, control_read, control_write):
                with contextlib.suppress(OSError):
                    os.close(fd)

    def test_shm_launcher_really_execs_as_unprivileged_with_only_shm_and_ctrl_fds(self):
        if os.geteuid() != 0:
            self.skipTest("native privilege-drop probe requires the existing root sandbox entry")
        unprivileged = relay.pwd.getpwnam("nobody")
        ctrl_host, ctrl_child = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        control_read, control_write = os.pipe()
        os.set_inheritable(control_read, True)
        shm_fd = os.memfd_create("orchestella-display-shm-native", os.MFD_CLOEXEC)
        os.ftruncate(shm_fd, 4096)
        os.pwrite(shm_fd, b"SHM0", 0)
        actual_popen = subprocess.Popen
        captured = []

        def native_probe(command, **kwargs):
            captured.append((command, kwargs))
            probe_shm_fd = int(command[command.index("--shm-fd") + 1])
            probe_ctrl_fd = int(command[command.index("--ctrl-fd") + 1])
            code = (
                "import os,json; "
                "closed=False\n"
                f"try: os.fstat({control_read})\n"
                "except OSError: closed=True\n"
                f"magic=os.pread({probe_shm_fd},4,0).decode('ascii')\n"
                f"os.pwrite({probe_shm_fd},b'OKAY',4)\n"
                "payload=json.dumps(["
                "os.geteuid(),os.getegid(),os.getgroups(),closed,"
                "'DISPLAY_FAKE_SECRET' in os.environ,"
                "os.environ.get('XDG_RUNTIME_DIR'),os.environ.get('HOME'),magic"
                "]).encode()+b'\\n'\n"
                f"os.write({probe_ctrl_fd},payload)\n"
            )
            return actual_popen([sys.executable, "-I", "-B", "-c", code], **kwargs)

        trusted_dir = SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0, st_gid=0)
        trusted_bin = SimpleNamespace(st_mode=stat.S_IFREG | 0o755, st_uid=0, st_gid=0)
        # Keep a dup of shm_fd in the test so we can verify child write after parent closes shm_fd.
        verify_shm_fd = os.dup(shm_fd)
        try:
            with patch.object(
                relay.os,
                "stat",
                side_effect=lambda p, **kw: trusted_dir if p == "/usr/local/lib/orchestella" else trusted_bin,
            ), \
                 patch.object(relay, "open_display_shm", return_value=shm_fd), \
                 patch.object(relay.subprocess, "Popen", side_effect=native_probe), \
                 patch.dict(os.environ, {"DISPLAY_FAKE_SECRET": "synthetic-not-a-real-credential"}):
                self.assertEqual(0, relay.launch_shm_worker(unprivileged, ctrl_child.fileno(), ctrl_child.fileno()))
            # Parent copy of shm_fd must be closed.
            with self.assertRaises(OSError):
                os.fstat(shm_fd)
            result = json.loads(read_line(ctrl_host.fileno()))
            self.assertEqual(
                [
                    unprivileged.pw_uid,
                    unprivileged.pw_gid,
                    [],
                    True,
                    False,
                    f"/run/user/{unprivileged.pw_uid}",
                    unprivileged.pw_dir,
                    "SHM0",
                ],
                result,
            )
            self.assertEqual(b"OKAY", os.pread(verify_shm_fd, 4, 4))
            cmd, kwargs = captured[0]
            self.assertEqual("/usr/local/lib/orchestella/orchestella-shm-capture", cmd[0])
            self.assertEqual((shm_fd, ctrl_child.fileno()), kwargs["pass_fds"])
            self.assertTrue(kwargs["close_fds"])
        finally:
            ctrl_host.close()
            ctrl_child.close()
            for fd in (control_read, control_write, shm_fd, verify_shm_fd):
                with contextlib.suppress(OSError):
                    os.close(fd)

    def test_wait_virtio_host_ready_waits_through_pollhup_until_pollin(self):
        class FakePoller:
            def __init__(self, responses):
                self.responses = list(responses)
                self.registered = []

            def register(self, fd, mask):
                self.registered.append((fd, mask))

            def poll(self, _timeout):
                return self.responses.pop(0)

        poller = FakePoller([[(7, select.POLLIN | select.POLLHUP)], [], [(7, select.POLLHUP)], [(7, select.POLLIN)]])
        with patch.object(relay.select, "poll", return_value=poller, create=True), \
             patch.object(relay.select, "POLLIN", 1, create=True), \
             patch.object(relay.select, "POLLHUP", 16, create=True), \
             patch.object(relay.select, "POLLERR", 8, create=True), \
             patch.object(relay.select, "POLLNVAL", 32, create=True), \
             patch.object(relay.time, "sleep") as sleep_mock:
            relay.wait_virtio_host_ready(7, poll_interval=0.05)
        self.assertEqual([(7, 1)], poller.registered)
        self.assertEqual([], poller.responses)
        self.assertEqual(2, sleep_mock.call_count)

    def test_bidirectional_host_eof_returns_immediately_without_stalling_pending_backend_buffer(self):
        host_fd, host_peer = socket.socketpair()
        backend, backend_peer = socket.socketpair()
        host_peer.close()
        try:
            # Fill host write direction partially or keep backend buffer buffered; host peer already closed.
            backend_peer.sendall(b"queued-backend-frame")
            raw_host_fd = host_fd.fileno()
            stats = relay.relay_bytes(raw_host_fd, raw_host_fd, backend, stall_timeout=2.0)
            self.assertEqual(0, stats.host_read_bytes)
        finally:
            host_fd.close()
            backend_peer.close()
            backend.close()


class UmlLoopbackTransportTests(unittest.TestCase):
    def test_uml_loopback_listener_binds_strictly_to_loopback_never_wildcard(self):
        self.assertEqual("127.0.0.1", relay.UML_LOOPBACK_HOST)
        self.assertEqual(65354, relay.UML_LOOPBACK_PORT)
        self.assertEqual("/run/orchestella/bridge.token", relay.UML_TOKEN_FILE)
        with relay.create_uml_loopback_listener(port=0) as listener:
            self.assertEqual(socket.AF_INET, listener.family)
            host, port = listener.getsockname()
            self.assertEqual("127.0.0.1", host)
            self.assertGreater(port, 0)

        bound = []
        fake_sock = Mock()
        fake_sock.bind.side_effect = lambda addr: bound.append(addr)
        with patch.object(relay.socket, "socket", return_value=fake_sock):
            result = relay.create_uml_loopback_listener()
        self.assertIs(fake_sock, result)
        self.assertEqual([("127.0.0.1", 65354)], bound)
        self.assertNotIn("0.0.0.0", repr(bound))

    def test_uml_loopback_end_to_end_auth_errors_rfb_relay_and_reconnect(self):
        listener = relay.create_uml_loopback_listener(port=0)
        port = listener.getsockname()[1]
        backends = []
        session_count = [0]

        def supervisor(read_fd, write_fd):
            def start_session():
                backend, peer = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
                backends.append(peer)
                session_count[0] += 1
                return relay.serve_session(read_fd, write_fd, lambda: backend)
            relay.serve_host(read_fd, write_fd, TOKEN, start_session)

        server_thread = threading.Thread(
            target=relay.serve_uml_loopback,
            args=(listener, supervisor),
            kwargs={"max_connections": 2},
            daemon=True,
        )
        server_thread.start()
        try:
            # Connection 1: wrong token -> auth, malformed/oversized -> protocol, then valid token -> READY + RFB relay.
            with socket.create_connection(("127.0.0.1", port), timeout=3) as client:
                client.sendall(b"ORCHESTELLA/DISPLAY 1 " + b"f" * 64 + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR auth\n", read_line(client.fileno()))

                client.sendall(b"x" * 1024 + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(client.fileno()))

                client.sendall(b"ORCHESTELLA/DISPLAY 2 " + TOKEN + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(client.fileno()))

                client.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY READY 1\n", read_line(client.fileno()))

                frame = bytes.fromhex("00 00 00 01 00 00 00 00 00 01 00 01 00 00 00 00 00 00 ff 00")
                backends[0].sendall(b"RFB 003.008\n" + frame)
                self.assertEqual(b"RFB 003.008\n" + frame, read_exact(client.fileno(), 12 + len(frame)))
                input_packet = bytes.fromhex("04 01 00 00 01 00 4e 2d")
                client.sendall(input_packet)
                self.assertEqual(input_packet, read_exact(backends[0].fileno(), len(input_packet)))
                # Disconnect client cleanly; listener stays alive for reconnect.

            # Connection 2: immediate reconnect on the same listener succeeds.
            with socket.create_connection(("127.0.0.1", port), timeout=3) as client2:
                client2.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                self.assertEqual(b"ORCHESTELLA/DISPLAY READY 1\n", read_line(client2.fileno()))
                backends[1].sendall(b"RFB 003.008\n")
                self.assertEqual(b"RFB 003.008\n", read_exact(client2.fileno(), 12))
                backends[1].shutdown(socket.SHUT_WR)

            server_thread.join(timeout=3)
            self.assertFalse(server_thread.is_alive())
            self.assertEqual(2, session_count[0])
        finally:
            listener.close()
            for peer in backends:
                peer.close()
            server_thread.join(timeout=2)

    def test_uml_loopback_rejects_non_loopback_peer_address(self):
        foreign_host = Mock()
        foreign_host.__enter__ = Mock(return_value=foreign_host)
        foreign_host.__exit__ = Mock(return_value=False)
        fake_listener = Mock()
        fake_listener.accept.return_value = (foreign_host, ("10.0.0.5", 43210))
        called = []
        relay.serve_uml_loopback(fake_listener, lambda r, w: called.append((r, w)), max_connections=1)
        self.assertEqual([], called)
        foreign_host.__exit__.assert_called_once()

    def test_read_token_file_uml_loopback_prefers_run_path_and_falls_back_only_on_missing(self):
        original_fstat = os.fstat

        def run_case(uml_exists=True, uml_changes=None, uml_content=TOKEN + b"\n"):
            descriptors = []
            token_fd = os.memfd_create("uml-display-token-fixture", os.MFD_CLOEXEC)
            os.write(token_fd, uml_content)
            os.lseek(token_fd, 0, os.SEEK_SET)
            paths = []

            def opened(path, flags, **kwargs):
                paths.append(path)
                self.assertTrue(flags & os.O_NOFOLLOW)
                if not uml_exists and path in ("orchestella", "bridge.token") and "/run" in paths and "/etc" not in paths:
                    raise FileNotFoundError(path)
                if path == "bridge.token":
                    descriptors.append(token_fd)
                    return token_fd
                fd = os.memfd_create("uml-display-dir-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd

            def metadata(fd):
                if fd != token_fd:
                    return SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
                actual = original_fstat(fd)
                changes = uml_changes or {}
                return SimpleNamespace(
                    st_mode=changes.get("mode", stat.S_IFREG | 0o600),
                    st_uid=changes.get("owner", 0),
                    st_nlink=changes.get("links", 1),
                    st_size=changes.get("size", actual.st_size),
                )

            try:
                with patch.object(relay.os, "open", side_effect=opened), \
                     patch.object(relay.os, "fstat", side_effect=metadata):
                    return relay.read_token_file("uml-loopback"), paths
            finally:
                for fd in set(descriptors + [token_fd]):
                    with contextlib.suppress(OSError):
                        os.close(fd)

        # Primary /run/orchestella/bridge.token succeeds.
        token, paths = run_case(uml_exists=True)
        self.assertEqual(TOKEN, token)
        self.assertEqual(["/run", "orchestella", "bridge.token"], paths)

        # Missing /run/orchestella/bridge.token tries /etc/orchestella before /etc/droidlayer.
        def run_chain_case(missing_pairs, fail_pair=None, fail_changes=None):
            descriptors = []
            token_fd = os.memfd_create("uml-display-token-chain-fixture", os.MFD_CLOEXEC)
            os.write(token_fd, TOKEN + b"\n")
            os.lseek(token_fd, 0, os.SEEK_SET)
            paths = []
            current_root = [None]
            current_sub = [None]

            def opened(path, flags, **kwargs):
                paths.append(path)
                self.assertTrue(flags & os.O_NOFOLLOW)
                if path in ("/run", "/etc"):
                    current_root[0] = path
                    current_sub[0] = None
                elif path in ("orchestella", "droidlayer"):
                    current_sub[0] = path
                    if (current_root[0], current_sub[0]) in missing_pairs:
                        raise FileNotFoundError(path)
                elif path == "bridge.token":
                    descriptors.append(token_fd)
                    return token_fd
                fd = os.memfd_create("uml-display-dir-chain-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd

            def metadata(fd):
                if fd != token_fd:
                    return SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
                actual = original_fstat(fd)
                changes = fail_changes if (current_root[0], current_sub[0]) == fail_pair and fail_changes else {}
                return SimpleNamespace(
                    st_mode=changes.get("mode", stat.S_IFREG | 0o600),
                    st_uid=changes.get("owner", 0),
                    st_nlink=changes.get("links", 1),
                    st_size=changes.get("size", actual.st_size),
                )

            try:
                with patch.object(relay.os, "open", side_effect=opened), \
                     patch.object(relay.os, "fstat", side_effect=metadata):
                    return relay.read_token_file("uml-loopback"), paths
            finally:
                for fd in set(descriptors + [token_fd]):
                    with contextlib.suppress(OSError):
                        os.close(fd)

        token, paths = run_chain_case(missing_pairs={("/run", "orchestella")})
        self.assertEqual(TOKEN, token)
        self.assertEqual(["/run", "orchestella", "/etc", "orchestella", "bridge.token"], paths)

        token, paths = run_chain_case(missing_pairs={("/run", "orchestella"), ("/etc", "orchestella")})
        self.assertEqual(TOKEN, token)
        self.assertEqual(["/run", "orchestella", "/etc", "orchestella", "/etc", "droidlayer", "bridge.token"], paths)

        with self.assertRaises(relay.Rejected):
            run_chain_case(
                missing_pairs={("/run", "orchestella")},
                fail_pair=("/etc", "orchestella"),
                fail_changes={"mode": stat.S_IFREG | 0o644},
            )

        # Bad mode/owner/links/format on /run/orchestella/bridge.token MUST fail closed, never fall back.
        for changes, content in (
            ({"mode": stat.S_IFREG | 0o644}, TOKEN),
            ({"owner": 1000}, TOKEN),
            ({"links": 2}, TOKEN),
            ({}, TOKEN.upper()),
        ):
            with self.assertRaises(relay.Rejected):
                run_case(uml_exists=True, uml_changes=changes, uml_content=content)

    def test_uml_loopback_enables_tcp_keepalive_best_effort(self):
        sockopts = []
        fake_host = Mock()
        fake_host.__enter__ = Mock(return_value=fake_host)
        fake_host.__exit__ = Mock(return_value=False)
        fake_host.fileno.return_value = 99
        fake_host.setsockopt.side_effect = lambda level, opt, val: sockopts.append((level, opt, val))
        fake_listener = Mock()
        fake_listener.accept.return_value = (fake_host, ("127.0.0.1", 43210))
        called = []
        relay.serve_uml_loopback(fake_listener, lambda r, w: called.append((r, w)), max_connections=1)
        self.assertEqual([(99, 99)], called)
        self.assertIn((socket.IPPROTO_TCP, socket.TCP_NODELAY, 1), sockopts)
        self.assertIn((socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1), sockopts)
        if hasattr(socket, "TCP_KEEPIDLE"):
            self.assertIn((socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 10), sockopts)
        if hasattr(socket, "TCP_KEEPINTVL"):
            self.assertIn((socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 3), sockopts)
        if hasattr(socket, "TCP_KEEPCNT"):
            self.assertIn((socket.IPPROTO_TCP, socket.TCP_KEEPCNT, 3), sockopts)

        # OSError from setsockopt must be ignored best-effort without blocking supervisor.
        fake_host2 = Mock()
        fake_host2.__enter__ = Mock(return_value=fake_host2)
        fake_host2.__exit__ = Mock(return_value=False)
        fake_host2.fileno.return_value = 100
        fake_host2.setsockopt.side_effect = OSError("unsupported")
        fake_listener2 = Mock()
        fake_listener2.accept.return_value = (fake_host2, ("127.0.0.1", 43211))
        called2 = []
        relay.serve_uml_loopback(fake_listener2, lambda r, w: called2.append((r, w)), max_connections=1)
        self.assertEqual([(100, 100)], called2)


class XkbKeymapBuilderTests(unittest.TestCase):
    def test_build_xkb_keymap_formats_bmp_non_bmp_deduplicates_and_filters_invalid(self):
        # Includes BMP CJK (U+4F60 '你', U+597D '好'), duplicate U+4F60, non-BMP Emoji (U+1F642 '🙂'),
        # plus invalid control chars (0x00, 0x0A, 0x7F, 0x9F), surrogates (0xD800, 0xDFFF), and out-of-range.
        keymap = relay.build_xkb_keymap([0x4F60, 0x000A, 0x597D, 0x4F60, 0xD800, 0x1F642, 0xDFFF, 0x7F, 0x9F, 0x110000])
        self.assertIsInstance(keymap, bytes)
        self.assertTrue(keymap.endswith(b"\x00"))
        text = keymap[:-1].decode("utf-8")
        self.assertIn("xkb_keymap {", text)
        self.assertIn('xkb_keycodes "(unnamed)" {', text)
        self.assertIn("minimum = 8;", text)
        self.assertIn("maximum = 11;", text)
        self.assertIn("<K1> = 9;", text)
        self.assertIn("<K2> = 10;", text)
        self.assertIn("<K3> = 11;", text)
        self.assertNotIn("<K4>", text)
        self.assertIn('xkb_types "(unnamed)" { include "complete" };', text)
        self.assertIn('xkb_compatibility "(unnamed)" { include "complete" };', text)
        self.assertIn("key <K1> { [ U4F60 ] };", text)
        self.assertIn("key <K2> { [ U597D ] };", text)
        self.assertIn("key <K3> { [ U1F642 ] };", text)

    def test_build_xkb_keymap_caps_at_120_unique_codepoints_and_handles_empty(self):
        self.assertEqual(b"", relay.build_xkb_keymap([]))
        self.assertEqual(b"", relay.build_xkb_keymap([0x00, 0x1F, 0xD800, 0xDFFF]))
        many = list(range(0x4E00, 0x4E00 + 150))
        keymap = relay.build_xkb_keymap(many)
        text = keymap[:-1].decode("utf-8")
        self.assertIn("maximum = 128;", text)
        self.assertIn("<K120> = 128;", text)
        self.assertNotIn("<K121>", text)


def _rfb_key_event(down, keysym):
    return struct.pack("!BBHI", 4, 1 if down else 0, 0, keysym)


def _rfb_text_events(text):
    out = bytearray()
    for ch in text:
        cp = ord(ch)
        sym = cp if 32 <= cp <= 126 else (0x01000000 | cp)
        out.extend(_rfb_key_event(True, sym))
        out.extend(_rfb_key_event(False, sym))
    return bytes(out)


class RfbUnicodeKeyFilterTests(unittest.TestCase):
    def test_without_rfb_handshake_passes_through_raw_unicode_keys_immediately(self):
        injected = []
        filt = relay.RfbUnicodeKeyFilter(lambda cps: (injected.append(cps), True)[1])
        # Even a short 8-byte raw KeyEvent packet must not stall waiting for 12 handshake bytes.
        raw_short = bytes.fromhex("04 01 00 00 01 00 4e 2d")
        self.assertEqual(raw_short, filt.feed(raw_short))
        raw_more = bytes.fromhex("04 00 00 00 01 00 4e 2d 05 04 00 00 00 00")
        self.assertEqual(raw_more, filt.feed(raw_more))
        self.assertEqual([], injected)

    def test_non_none_security_type_falls_back_to_passthrough(self):
        injected = []
        filt = relay.RfbUnicodeKeyFilter(lambda cps: (injected.append(cps), True)[1])
        stream = b"RFB 003.008\n\x02\x01" + _rfb_text_events("你好")
        self.assertEqual(stream, filt.feed(stream))
        self.assertEqual([], injected)

    def test_mixed_cjk_and_ascii_preserves_strict_interleaved_order(self):
        events = []

        def on_inject(cps):
            events.append(("inject", "".join(chr(cp) for cp in cps)))
            return True

        def on_forward(data):
            events.append(("forward", data))

        filt = relay.RfbUnicodeKeyFilter(on_inject, on_forward=on_forward)
        handshake = b"RFB 003.008\n\x01\x01"
        set_pf = b"\x00" + b"\x00" * 19
        set_enc = struct.pack("!BBHii", 2, 0, 2, 0, -239)
        fbu_req = struct.pack("!BBHHHH", 3, 0, 0, 0, 1280, 720)
        ascii_expected = _rfb_text_events("Orchestella")
        payload = handshake + set_pf + set_enc + fbu_req + _rfb_text_events("你好世界Orchestella中文输入")

        out = filt.feed(payload)
        self.assertEqual(handshake + set_pf + set_enc + fbu_req + ascii_expected, out)

        # Collapse adjacent forward events to inspect causal ordering against inject events.
        collapsed = []
        for kind, val in events:
            if kind == "forward" and collapsed and collapsed[-1][0] == "forward":
                collapsed[-1] = ("forward", collapsed[-1][1] + val)
            else:
                collapsed.append((kind, val))
        self.assertEqual(
            [
                ("forward", handshake + set_pf + set_enc + fbu_req),
                ("inject", "你好世界"),
                ("forward", ascii_expected),
                ("inject", "中文输入"),
            ],
            collapsed,
        )

    def test_single_byte_fragmentation_matches_whole_stream(self):
        injected = []
        filt = relay.RfbUnicodeKeyFilter(lambda cps: (injected.append("".join(chr(c) for c in cps)), True)[1])
        handshake = b"RFB 003.007\n\x01\x01"
        pointer = struct.pack("!BBHH", 5, 1, 100, 200)
        stream = handshake + _rfb_text_events("你好世界Orchestella中文输入🙂") + pointer
        out = bytearray()
        for idx in range(len(stream)):
            out.extend(filt.feed(stream[idx:idx + 1]))
        self.assertEqual(handshake + _rfb_text_events("Orchestella") + pointer, bytes(out))
        self.assertEqual("你好世界中文输入🙂", "".join(injected))

    def test_client_cut_text_positive_and_negative_extended_clipboard_never_misintercept(self):
        injected = []
        filt = relay.RfbUnicodeKeyFilter(lambda cps: (injected.append("".join(chr(c) for c in cps)), True)[1])
        handshake = b"RFB 003.008\n\x01\x01"
        # Embed fake KeyEvent bytes inside clipboard bodies to verify framing skips them cleanly.
        decoy = _rfb_text_events("假") * 4
        cut_pos = struct.pack("!B3xi", 6, len(decoy)) + decoy
        cut_ext = struct.pack("!B3xi", 6, -len(decoy)) + decoy
        tail_cjk = _rfb_text_events("真")
        stream = handshake + cut_pos + cut_ext + tail_cjk
        # Feed in awkward 7-byte slices to test streaming skip across chunks.
        out = bytearray()
        for i in range(0, len(stream), 7):
            out.extend(filt.feed(stream[i:i + 7]))
        self.assertEqual(handshake + cut_pos + cut_ext, bytes(out))
        self.assertEqual(["真"], injected)

    def test_injector_failure_falls_back_losslessly_to_raw_key_events(self):
        filt = relay.RfbUnicodeKeyFilter(lambda _cps: False)
        handshake = b"RFB 003.008\n\x01\x01"
        down_ni = _rfb_key_event(True, 0x01004F60)
        up_ni = _rfb_key_event(False, 0x01004F60)
        both_hao = _rfb_text_events("好")
        # Split down and up across two chunks to verify suppressed-release rollback on failure.
        out1 = filt.feed(handshake + down_ni)
        out2 = filt.feed(up_ni + both_hao)
        self.assertEqual(handshake + down_ni, out1)
        self.assertEqual(up_ni + both_hao, out2)


def _wl_test_str(text):
    raw = text.encode("utf-8") + b"\x00"
    pad = (-len(raw)) % 4
    return struct.pack("=I", len(raw)) + raw + (b"\x00" * pad)


def _wl_test_msg(obj_id, opcode, payload=b""):
    size = 8 + len(payload)
    return struct.pack("=II", obj_id, (size << 16) | opcode) + payload


def _run_mock_wayland_server(server_sock, recorded, drop_first_sync=False):
    """Minimal real-wire Wayland server for testing WaylandVirtualKeyboard."""
    buf = bytearray()
    fds = []
    sync_count = 0
    try:
        server_sock.settimeout(3.0)
        while True:
            while len(buf) >= 8:
                obj_id, size_op = struct.unpack_from("=II", buf, 0)
                size = size_op >> 16
                opcode = size_op & 0xFFFF
                if len(buf) < size:
                    break
                payload = bytes(buf[8:size])
                del buf[:size]
                if obj_id == 1 and opcode == 1:  # get_registry
                    reg_id = struct.unpack("=I", payload)[0]
                    recorded.append(("get_registry", reg_id))
                    server_sock.sendall(
                        _wl_test_msg(reg_id, 0, struct.pack("=I", 11) + _wl_test_str("wl_seat") + struct.pack("=I", 7))
                        + _wl_test_msg(reg_id, 0, struct.pack("=I", 22) + _wl_test_str("zwp_virtual_keyboard_manager_v1") + struct.pack("=I", 1))
                    )
                elif obj_id == 1 and opcode == 0:  # sync
                    cb_id = struct.unpack("=I", payload)[0]
                    sync_count += 1
                    recorded.append(("sync", cb_id))
                    if drop_first_sync and sync_count == 1:
                        return
                    server_sock.sendall(
                        _wl_test_msg(cb_id, 0, struct.pack("=I", 0))
                        + _wl_test_msg(1, 1, struct.pack("=I", cb_id))
                    )
                elif obj_id == 2 and opcode == 0:  # bind
                    name, slen = struct.unpack_from("=II", payload, 0)
                    padded = (slen + 3) & ~3
                    iface = payload[8:8 + slen - 1].decode("utf-8")
                    ver, new_id = struct.unpack_from("=II", payload, 8 + padded)
                    recorded.append(("bind", name, iface, ver, new_id))
                elif obj_id == 5 and opcode == 0:  # create_virtual_keyboard
                    seat_id, vk_id = struct.unpack("=II", payload)
                    recorded.append(("create_vk", seat_id, vk_id))
                elif obj_id == 6 and opcode == 0:  # keymap
                    fmt, km_size = struct.unpack("=II", payload)
                    km_fd = fds.pop(0)
                    try:
                        os.lseek(km_fd, 0, os.SEEK_SET)
                        km_bytes = os.read(km_fd, km_size + 64)
                    finally:
                        os.close(km_fd)
                    recorded.append(("keymap", fmt, km_size, km_bytes))
                elif obj_id == 6 and opcode == 1:  # key
                    _ts, kc, state = struct.unpack("=III", payload)
                    recorded.append(("key", kc, state))
                elif obj_id == 6 and opcode == 2:  # modifiers
                    mods = struct.unpack("=IIII", payload)
                    recorded.append(("modifiers", mods))
                elif obj_id == 6 and opcode == 3:  # destroy
                    recorded.append(("destroy",))
                    return
            data, ancdata, _, _ = server_sock.recvmsg(4096, socket.CMSG_SPACE(16 * struct.calcsize("=i")))
            for level, kind, raw_cmsg in ancdata:
                if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
                    count = len(raw_cmsg) // struct.calcsize("=i")
                    fds.extend(struct.unpack(f"={count}i", raw_cmsg[:count * struct.calcsize("=i")]))
            if not data:
                return
            buf.extend(data)
    except OSError:
        return
    finally:
        for fd in fds:
            with contextlib.suppress(OSError):
                os.close(fd)
        server_sock.close()


class WaylandVirtualKeyboardTests(unittest.TestCase):
    def test_full_wire_protocol_keymap_scm_rights_keys_caching_and_destroy(self):
        client_sock, server_sock = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        recorded = []
        server = threading.Thread(target=_run_mock_wayland_server, args=(server_sock, recorded), daemon=True)
        server.start()
        vk = relay.WaylandVirtualKeyboard(socket_factory=lambda: client_sock, sync_timeout=2.0)
        try:
            self.assertTrue(vk.inject_codepoints([ord("你"), ord("好"), ord("🙂")]))
            # Second call is a subset of already-loaded keymap -> must NOT resend keymap.
            self.assertTrue(vk.inject_codepoints([ord("好"), ord("你")]))
        finally:
            vk.close()
            server.join(timeout=3.0)
        self.assertFalse(server.is_alive())
        self.assertIn(("get_registry", 2), recorded)
        self.assertIn(("bind", 11, "wl_seat", 1, 4), recorded)
        self.assertIn(("bind", 22, "zwp_virtual_keyboard_manager_v1", 1, 5), recorded)
        self.assertIn(("create_vk", 4, 6), recorded)
        keymaps = [item for item in recorded if item[0] == "keymap"]
        self.assertEqual(1, len(keymaps))
        _kind, fmt, km_size, km_bytes = keymaps[0]
        self.assertEqual(1, fmt)
        self.assertEqual(len(km_bytes), km_size)
        km_text = km_bytes[:-1].decode("utf-8")
        self.assertIn("<K1> = 9;", km_text)
        self.assertIn("key <K1> { [ U4F60 ] };", km_text)
        self.assertIn("key <K2> { [ U597D ] };", km_text)
        self.assertIn("key <K3> { [ U1F642 ] };", km_text)
        self.assertIn(("modifiers", (0, 0, 0, 0)), recorded)
        keys = [(kc, st) for item in recorded if item[0] == "key" for kc, st in [(item[1], item[2])]]
        self.assertEqual(
            [(1, 1), (1, 0), (2, 1), (2, 0), (3, 1), (3, 0), (2, 1), (2, 0), (1, 1), (1, 0)],
            keys,
        )
        self.assertEqual(("destroy",), recorded[-1])

    def test_reconnects_once_on_dropped_connection_and_fails_safely_if_unavailable(self):
        attempts = [0]
        recorded = []
        threads = []

        def factory():
            attempts[0] += 1
            c, s = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
            drop = attempts[0] == 1
            t = threading.Thread(target=_run_mock_wayland_server, args=(s, recorded, drop), daemon=True)
            t.start()
            threads.append(t)
            return c

        vk = relay.WaylandVirtualKeyboard(socket_factory=factory, sync_timeout=2.0)
        try:
            self.assertTrue(vk.inject_codepoints([ord("中")]))
            self.assertEqual(2, attempts[0])
        finally:
            vk.close()
            for t in threads:
                t.join(timeout=2.0)

        def always_fail():
            raise OSError("wayland compositor absent")

        vk_fail = relay.WaylandVirtualKeyboard(socket_factory=always_fail, sync_timeout=0.5)
        try:
            self.assertFalse(vk_fail.inject_codepoints([ord("中")]))
        finally:
            vk_fail.close()

    def test_private_wayland_connection_enforces_identity_display_validation_and_peercred(self):
        with patch.object(relay.os, "geteuid", return_value=0), patch.object(relay.os, "getegid", return_value=0):
            with self.assertRaisesRegex(relay.Rejected, "worker-identity"):
                relay._connect_private_wayland()

        cases = [
            (json.dumps({"wayland_display": "wayland-3"}).encode(), "wayland-3", stat.S_IFSOCK | 0o755, 1234, 1234, True),
            (json.dumps({"display": "wayland-2"}).encode(), "wayland-2", stat.S_IFSOCK | 0o700, 1234, 1234, True),
            (json.dumps({"wayland_display": "../escape"}).encode(), "wayland-0", stat.S_IFSOCK | 0o755, 1234, 1234, True),
            (b"not-json", "wayland-0", stat.S_IFSOCK | 0o755, 1234, 1234, True),
            (json.dumps({"wayland_display": "wayland-0"}).encode(), "wayland-0", stat.S_IFLNK | 0o777, 1234, 1234, False),
            (json.dumps({"wayland_display": "wayland-0"}).encode(), "wayland-0", stat.S_IFSOCK | 0o777, 1234, 1234, False),
            (json.dumps({"wayland_display": "wayland-0"}).encode(), "wayland-0", stat.S_IFSOCK | 0o755, 4321, 1234, False),
            (json.dumps({"wayland_display": "wayland-0"}).encode(), "wayland-0", stat.S_IFSOCK | 0o755, 1234, 4321, False),
        ]
        for json_bytes, expected_display, sock_mode, sock_owner, peer_uid, allowed in cases:
            descriptors = []
            json_fd = os.memfd_create("desktop-clients-fixture", os.MFD_CLOEXEC)
            os.write(json_fd, json_bytes)
            os.lseek(json_fd, 0, os.SEEK_SET)
            runtime_fd_holder = []

            def opened(path, flags, **kwargs):
                self.assertTrue(flags & os.O_NOFOLLOW)
                if path == "desktop-clients.json":
                    descriptors.append(json_fd)
                    return json_fd
                fd = os.memfd_create("wayland-dir-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                if path == "1234":
                    runtime_fd_holder.append(fd)
                return fd

            def metadata(fd):
                if fd == json_fd:
                    return SimpleNamespace(st_mode=stat.S_IFREG | 0o600, st_uid=1234, st_size=len(json_bytes))
                idx = descriptors.index(fd)
                return SimpleNamespace(
                    st_uid=0 if idx < 2 else 1234,
                    st_mode=stat.S_IFDIR | (0o755 if idx < 2 else 0o700),
                )

            fake_sock = Mock()
            fake_sock.getsockopt.return_value = struct.pack("3i", 222, peer_uid, 1234)
            try:
                with patch.object(relay.os, "geteuid", return_value=1234), \
                     patch.object(relay.os, "getegid", return_value=1234), \
                     patch.object(relay.os, "open", side_effect=opened), \
                     patch.object(relay.os, "fstat", side_effect=metadata), \
                     patch.object(relay.os, "stat", return_value=SimpleNamespace(st_mode=sock_mode, st_uid=sock_owner, st_nlink=1)), \
                     patch.object(relay.socket, "socket", return_value=fake_sock):
                    if allowed:
                        self.assertIs(fake_sock, relay._connect_private_wayland())
                        fake_sock.connect.assert_called_once_with(f"/proc/self/fd/{runtime_fd_holder[0]}/{expected_display}")
                    else:
                        with self.assertRaises(relay.Rejected):
                            relay._connect_private_wayland()
            finally:
                for fd in set(descriptors + [json_fd]):
                    with contextlib.suppress(OSError):
                        os.close(fd)


class RelayUnicodeBridgeIntegrationTests(unittest.TestCase):
    def test_relay_bytes_flushes_pending_backend_bytes_before_unicode_injection(self):
        host_read, host_input = os.pipe()
        host_output, host_write = os.pipe()
        backend, backend_peer = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        handshake = b"RFB 003.008\n\x01\x01"
        ascii_bytes = _rfb_text_events("Orchestella")
        expected_before_second = handshake + ascii_bytes
        observed = []

        class RecordingInjector:
            def inject_codepoints(self, cps):
                text = "".join(chr(c) for c in cps)
                # Verify backend_peer already has all preceding bytes readable when second batch fires.
                if text == "中文输入":
                    already = read_exact(backend_peer.fileno(), len(expected_before_second), timeout=2.0)
                    observed.append(("backend_before_second", already))
                observed.append(("inject", text))
                return True

        payload = handshake + _rfb_text_events("你好世界Orchestella中文输入")

        def send_all():
            os.write(host_input, payload)
            os.close(host_input)

        sender = threading.Thread(target=send_all, daemon=True)
        try:
            sender.start()
            stats = relay.relay_bytes(
                host_read, host_write, backend, stall_timeout=3.0, unicode_injector=RecordingInjector()
            )
            sender.join(timeout=3.0)
            self.assertEqual(len(payload), stats.host_read_bytes)
            self.assertEqual(len(expected_before_second), stats.backend_written_bytes)
            self.assertEqual(
                [
                    ("inject", "你好世界"),
                    ("backend_before_second", expected_before_second),
                    ("inject", "中文输入"),
                ],
                observed,
            )
        finally:
            backend.close()
            backend_peer.close()
            for fd in (host_read, host_output, host_write):
                with contextlib.suppress(OSError):
                    os.close(fd)

    def test_serve_session_with_wayland_virtual_keyboard_end_to_end(self):
        host_read, host_input = os.pipe()
        host_output, host_write = os.pipe()
        backend, backend_peer = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        wl_client, wl_server = socket.socketpair(socket.AF_UNIX, socket.SOCK_STREAM)
        recorded = []
        wl_thread = threading.Thread(target=_run_mock_wayland_server, args=(wl_server, recorded), daemon=True)
        wl_thread.start()
        vk = relay.WaylandVirtualKeyboard(socket_factory=lambda: wl_client, sync_timeout=2.0)

        handshake = b"RFB 003.008\n\x01\x01"
        payload = handshake + _rfb_text_events("你好Orchestella")
        expected_backend = handshake + _rfb_text_events("Orchestella")

        def run_session():
            return relay.serve_session(host_read, host_write, lambda: backend, unicode_injector=vk)

        session_result = []
        session_thread = threading.Thread(target=lambda: session_result.append(run_session()), daemon=True)
        try:
            session_thread.start()
            self.assertEqual(relay.READY, read_line(host_output))
            os.write(host_input, payload)
            os.close(host_input)
            self.assertEqual(expected_backend, read_exact(backend_peer.fileno(), len(expected_backend), timeout=3.0))
            backend_peer.shutdown(socket.SHUT_WR)
            session_thread.join(timeout=3.0)
            self.assertEqual([True], session_result)
        finally:
            vk.close()
            wl_thread.join(timeout=3.0)
            backend_peer.close()
            for fd in (host_read, host_output, host_write):
                with contextlib.suppress(OSError):
                    os.close(fd)
        keymaps = [item for item in recorded if item[0] == "keymap"]
        self.assertEqual(1, len(keymaps))
        km_text = keymaps[0][3][:-1].decode("utf-8")
        self.assertIn("U4F60", km_text)
        self.assertIn("U597D", km_text)
        keys = [(item[1], item[2]) for item in recorded if item[0] == "key"]
        self.assertEqual([(1, 1), (1, 0), (2, 1), (2, 0)], keys)


class ShmDisplayHandoffTests(unittest.TestCase):
    def test_protocol_auth_supports_rfb_and_shm_when_enabled_and_rejects_shm_when_disabled(self):
        # Without SHM enabled (virtio/vsock/default), DISPLAY-SHM is rejected with protocol error,
        # while DISPLAY 1 continues to work unchanged.
        host, server = socket.socketpair()
        dispatched = []
        try:
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
            host.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
            ok = relay.serve_host(
                server.fileno(),
                server.fileno(),
                TOKEN,
                lambda: (dispatched.append("rfb"), True)[1],
                auth_timeout=2.0,
            )
            self.assertTrue(ok)
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))
            self.assertEqual(["rfb"], dispatched)
        finally:
            host.close()
            server.close()

        # With SHM enabled (uml-loopback), bad token -> auth, malformed/uppercase/version -> protocol,
        # valid DISPLAY-SHM -> dispatches to SHM callback without prefetching post-preamble bytes.
        host, server = socket.socketpair()
        dispatched = []
        trailing = b"PING\n"
        try:
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + b"f" * 64 + b"\n")
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 2 " + TOKEN + b"\n")
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN.upper() + b"\n")
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN[:16] + b"\n")
            host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n" + trailing)
            ok = relay.serve_host(
                server.fileno(),
                server.fileno(),
                TOKEN,
                lambda: (dispatched.append("rfb"), True)[1],
                auth_timeout=2.0,
                start_shm_session=lambda: (dispatched.append("shm"), True)[1],
            )
            self.assertTrue(ok)
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR auth\n", read_line(host.fileno()))
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))
            self.assertEqual(["shm"], dispatched)
            self.assertEqual(trailing, os.read(server.fileno(), len(trailing)))
        finally:
            host.close()
            server.close()

        # With SHM enabled, DISPLAY 1 still dispatches to RFB callback unchanged.
        host, server = socket.socketpair()
        dispatched = []
        try:
            host.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
            ok = relay.serve_host(
                server.fileno(),
                server.fileno(),
                TOKEN,
                lambda: (dispatched.append("rfb"), True)[1],
                auth_timeout=2.0,
                start_shm_session=lambda: (dispatched.append("shm"), True)[1],
            )
            self.assertTrue(ok)
            self.assertEqual(["rfb"], dispatched)
        finally:
            host.close()
            server.close()

    def test_open_display_shm_enforces_nofollow_regular_min_size_and_closes_fds_on_error(self):
        cases = [
            # Valid Android hostfs directory (non-root host UID 10345, mode 0700) + 0600 4096B file.
            ({}, 4096, True),
            ({"hostfs_uid": 0, "hostfs_mode": stat.S_IFDIR | 0o755}, 1024 * 1024, True),
            # Too small (< 4096)
            ({}, 0, False),
            ({}, 4095, False),
            # Non-regular shm file (symlink / fifo / dir)
            ({"shm_mode": stat.S_IFLNK | 0o600}, 8192, False),
            ({"shm_mode": stat.S_IFIFO | 0o600}, 8192, False),
            ({"shm_mode": stat.S_IFDIR | 0o700}, 8192, False),
            # World-writable hostfs dir or non-root /run/orchestella
            ({"hostfs_mode": stat.S_IFDIR | 0o777}, 8192, False),
            ({"orch_uid": 1000}, 8192, False),
            ({"orch_mode": stat.S_IFDIR | 0o775}, 8192, False),
        ]
        for changes, shm_size, allowed in cases:
            descriptors = []
            paths = []
            flags_by_path = {}
            shm_fd = os.memfd_create("display-shm-fixture", os.MFD_CLOEXEC)

            def opened(path, flags, **kwargs):
                paths.append(path)
                flags_by_path[path] = flags
                self.assertTrue(flags & os.O_NOFOLLOW)
                self.assertTrue(flags & os.O_CLOEXEC)
                if path == "display.shm":
                    self.assertEqual(os.O_RDWR, flags & os.O_ACCMODE)
                    descriptors.append(shm_fd)
                    return shm_fd
                self.assertTrue(flags & os.O_DIRECTORY)
                fd = os.memfd_create("display-shm-dir-fixture", os.MFD_CLOEXEC)
                descriptors.append(fd)
                return fd

            def metadata(fd):
                if fd == shm_fd:
                    return SimpleNamespace(
                        st_mode=changes.get("shm_mode", stat.S_IFREG | 0o600),
                        st_uid=changes.get("hostfs_uid", 10345),
                        st_size=shm_size,
                    )
                idx = descriptors.index(fd)
                if idx == 0:
                    return SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0)
                if idx == 1:
                    return SimpleNamespace(
                        st_mode=changes.get("orch_mode", stat.S_IFDIR | 0o755),
                        st_uid=changes.get("orch_uid", 0),
                    )
                return SimpleNamespace(
                    st_mode=changes.get("hostfs_mode", stat.S_IFDIR | 0o700),
                    st_uid=changes.get("hostfs_uid", 10345),
                )

            try:
                result_fd = None
                with patch.object(relay.os, "open", side_effect=opened), \
                     patch.object(relay.os, "fstat", side_effect=metadata):
                    if allowed:
                        result_fd = relay.open_display_shm()
                    else:
                        with self.assertRaises(relay.Rejected):
                            relay.open_display_shm()
                if allowed:
                    self.assertEqual(shm_fd, result_fd)
                    self.assertEqual(["/run", "orchestella", "display-hostfs", "display.shm"], paths)
                    # All directory FDs must already be closed; returned shm_fd stays open.
                    for fd in descriptors:
                        if fd != shm_fd:
                            with self.assertRaises(OSError):
                                os.fstat(fd)
                    os.fstat(result_fd)
                    os.close(result_fd)
                else:
                    # Every opened FD (including shm_fd if opened) must be closed on failure.
                    for fd in descriptors:
                        with self.assertRaises(OSError):
                            os.fstat(fd)
            finally:
                for fd in set(descriptors + [shm_fd]):
                    with contextlib.suppress(OSError):
                        os.close(fd)

    def test_launch_shm_worker_validates_binary_drops_privileges_and_closes_shm_fd(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        ctrl_a, ctrl_b = socket.socketpair()
        try:
            ctrl_fd = ctrl_a.fileno()
            # Reject missing, symlink, wrong owner, writable, and non-executable binaries before opening shm.
            bad_binaries = [
                FileNotFoundError("missing"),
                SimpleNamespace(st_mode=stat.S_IFLNK | 0o777, st_uid=0, st_gid=0),
                SimpleNamespace(st_mode=stat.S_IFREG | 0o755, st_uid=1000, st_gid=0),
                SimpleNamespace(st_mode=stat.S_IFREG | 0o775, st_uid=0, st_gid=0),
                SimpleNamespace(st_mode=stat.S_IFREG | 0o757, st_uid=0, st_gid=0),
                SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=0, st_gid=0),
                SimpleNamespace(st_mode=stat.S_IFREG | 0o700, st_uid=0, st_gid=0),
            ]
            trusted_dir = SimpleNamespace(st_mode=stat.S_IFDIR | 0o755, st_uid=0, st_gid=0)
            for stat_outcome in bad_binaries:
                def _stat_side_effect(path, outcome=stat_outcome, **kw):
                    if path == "/usr/local/lib/orchestella":
                        return trusted_dir
                    if isinstance(outcome, BaseException):
                        raise outcome
                    return outcome
                with patch.object(relay.os, "stat", side_effect=_stat_side_effect) as stat_mock, \
                     patch.object(relay, "open_display_shm") as open_shm_mock, \
                     patch.object(relay.subprocess, "Popen") as popen_mock:
                    with self.assertRaises((OSError, relay.Rejected)):
                        relay.launch_shm_worker(user, ctrl_fd, ctrl_fd)
                    stat_mock.assert_any_call(
                        "/usr/local/lib/orchestella/orchestella-shm-capture",
                        follow_symlinks=False,
                    )
                    open_shm_mock.assert_not_called()
                    popen_mock.assert_not_called()

            # Happy path: exact argv, pass_fds=(shm_fd, ctrl_fd), dropped privileges, minimal clean env,
            # and parent's shm_fd is closed BEFORE child.wait() returns.
            shm_fd = os.memfd_create("shm-worker-ok", os.MFD_CLOEXEC)
            captured = []
            shm_closed_before_wait = []

            class FakeChild:
                def __init__(self):
                    self._done = False

                def wait(self, timeout=None):
                    try:
                        os.fstat(shm_fd)
                        shm_closed_before_wait.append(False)
                    except OSError:
                        shm_closed_before_wait.append(True)
                    self._done = True
                    return 0

                def poll(self):
                    return 0 if self._done else None

            def fake_popen(cmd, **kwargs):
                captured.append((cmd, kwargs))
                return FakeChild()

            trusted_bin = SimpleNamespace(st_mode=stat.S_IFREG | 0o755, st_uid=0, st_gid=0)
            with patch.object(
                relay.os,
                "stat",
                side_effect=lambda p, **kw: trusted_dir if p == "/usr/local/lib/orchestella" else trusted_bin,
            ), \
                 patch.object(relay, "open_display_shm", return_value=shm_fd), \
                 patch.object(relay.subprocess, "Popen", side_effect=fake_popen), \
                 patch.dict(os.environ, {"ROOT_SECRET_TOKEN": TOKEN.decode("ascii")}):
                rc = relay.launch_shm_worker(user, ctrl_fd, ctrl_fd)

            self.assertEqual(0, rc)
            self.assertEqual([True], shm_closed_before_wait)
            cmd, kwargs = captured[0]
            self.assertEqual(
                [
                    "/usr/local/lib/orchestella/orchestella-shm-capture",
                    "--shm-fd", str(shm_fd),
                    "--ctrl-fd", str(ctrl_fd),
                    "--runtime-dir", "/run/user/1234",
                ],
                cmd,
            )
            self.assertEqual((shm_fd, ctrl_fd), kwargs["pass_fds"])
            self.assertTrue(kwargs["close_fds"])
            self.assertEqual(1234, kwargs["user"])
            self.assertEqual(1234, kwargs["group"])
            self.assertEqual((), kwargs["extra_groups"])
            self.assertEqual("/", kwargs["cwd"])
            self.assertEqual(subprocess.DEVNULL, kwargs["stdin"])
            self.assertEqual(subprocess.DEVNULL, kwargs["stdout"])
            self.assertEqual(subprocess.DEVNULL, kwargs["stderr"])
            self.assertEqual(
                {
                    "LANG": "C.UTF-8",
                    "XDG_RUNTIME_DIR": "/run/user/1234",
                    "HOME": "/tmp/orchestella-home",
                },
                kwargs["env"],
            )
            self.assertNotIn("ROOT_SECRET_TOKEN", kwargs["env"])
            self.assertNotIn(TOKEN.decode("ascii"), repr(cmd))

            # Popen error still closes shm_fd cleanly.
            shm_fd2 = os.memfd_create("shm-worker-popen-fail", os.MFD_CLOEXEC)
            with patch.object(
                relay.os,
                "stat",
                side_effect=lambda p, **kw: trusted_dir if p == "/usr/local/lib/orchestella" else trusted_bin,
            ), \
                 patch.object(relay, "open_display_shm", return_value=shm_fd2), \
                 patch.object(relay.subprocess, "Popen", side_effect=OSError("exec-failed")):
                with self.assertRaises(OSError):
                    relay.launch_shm_worker(user, ctrl_fd, ctrl_fd)
            with self.assertRaises(OSError):
                os.fstat(shm_fd2)

            # Exception during wait terminates/kills child cleanly with 0 residuals.
            shm_fd3 = os.memfd_create("shm-worker-interrupt", os.MFD_CLOEXEC)
            fake_hanging = Mock()
            fake_hanging.wait.side_effect = [KeyboardInterrupt(), subprocess.TimeoutExpired("shm", 3), -9]
            fake_hanging.poll.return_value = None
            with patch.object(
                relay.os,
                "stat",
                side_effect=lambda p, **kw: trusted_dir if p == "/usr/local/lib/orchestella" else trusted_bin,
            ), \
                 patch.object(relay, "open_display_shm", return_value=shm_fd3), \
                 patch.object(relay.subprocess, "Popen", return_value=fake_hanging):
                with self.assertRaises(KeyboardInterrupt):
                    relay.launch_shm_worker(user, ctrl_fd, ctrl_fd)
            fake_hanging.terminate.assert_called_once()
            fake_hanging.kill.assert_called_once()
            with self.assertRaises(OSError):
                os.fstat(shm_fd3)
        finally:
            ctrl_a.close()
            ctrl_b.close()

    def test_non_uml_transports_reject_display_shm_and_keep_rfb_unchanged(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        for transport in ("virtio", "vsock"):
            host, server = socket.socketpair()
            rfb_calls = []
            try:
                supervisor = relay.create_supervisor(transport, user, TOKEN)
                host.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                host.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")

                def fake_rfb(u, rfd, wfd):
                    rfb_calls.append((u.pw_name, rfd, wfd))
                    relay.write_all(wfd, relay.READY)
                    return 0

                with patch.object(relay, "launch_worker", side_effect=fake_rfb), \
                     patch.object(relay, "launch_shm_worker") as shm_mock:
                    code = supervisor(server.fileno(), server.fileno())
                self.assertEqual(0, code)
                self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))
                self.assertEqual(relay.READY, read_line(host.fileno()))
                shm_mock.assert_not_called()
                self.assertEqual([("orchestella", server.fileno(), server.fileno())], rfb_calls)
            finally:
                host.close()
                server.close()

    def test_uml_loopback_shm_unavailable_falls_back_cleanly_to_rfb(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        listener = relay.create_uml_loopback_listener(port=0)
        port = listener.getsockname()[1]
        rfb_sessions = []

        def fake_rfb(u, rfd, wfd):
            rfb_sessions.append((u.pw_name, rfd, wfd))
            relay.write_all(wfd, relay.READY)
            return 0

        # Connection 1: missing binary -> shm-unavailable, then client reconnects for RFB fallback.
        # Connection 2: symlink/invalid display.shm -> shm-unavailable, then client falls back to RFB on same socket.
        shm_outcomes = [FileNotFoundError("no binary"), relay.Rejected("shm-file-invalid")]

        def fake_shm(_u, _rfd, _wfd):
            raise shm_outcomes.pop(0)

        supervisor = relay.create_supervisor("uml-loopback", user, TOKEN)
        with patch.object(relay, "launch_worker", side_effect=fake_rfb), \
             patch.object(relay, "launch_shm_worker", side_effect=fake_shm):
            server_thread = threading.Thread(
                target=relay.serve_uml_loopback,
                args=(listener, supervisor),
                kwargs={"max_connections": 3},
                daemon=True,
            )
            server_thread.start()
            try:
                # Connection 1: missing binary -> shm-unavailable -> disconnect
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c1:
                    c1.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR shm-unavailable\n", read_line(c1.fileno()))

                # Connection 2: immediate RFB reconnect fallback
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c2:
                    c2.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                    self.assertEqual(relay.READY, read_line(c2.fileno()))

                # Connection 3: invalid display.shm -> shm-unavailable -> same-connection RFB fallback
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c3:
                    c3.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR shm-unavailable\n", read_line(c3.fileno()))
                    c3.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                    self.assertEqual(relay.READY, read_line(c3.fileno()))

                server_thread.join(timeout=3)
                self.assertFalse(server_thread.is_alive())
                self.assertEqual(2, len(rfb_sessions))
                self.assertEqual([], shm_outcomes)
            finally:
                listener.close()
                server_thread.join(timeout=2)

    def test_uml_loopback_seamless_switching_shm_to_rfb_and_rfb_to_shm(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        listener = relay.create_uml_loopback_listener(port=0)
        port = listener.getsockname()[1]
        modes = []

        def fake_shm(_u, rfd, wfd):
            modes.append("shm")
            relay.write_all(wfd, b"ORCHESTELLA/DISPLAY-SHM READY 1\n")
            return 0

        def fake_rfb(_u, rfd, wfd):
            modes.append("rfb")
            relay.write_all(wfd, relay.READY)
            return 0

        supervisor = relay.create_supervisor("uml-loopback", user, TOKEN)
        with patch.object(relay, "launch_shm_worker", side_effect=fake_shm), \
             patch.object(relay, "launch_worker", side_effect=fake_rfb):
            server_thread = threading.Thread(
                target=relay.serve_uml_loopback,
                args=(listener, supervisor),
                kwargs={"max_connections": 3},
                daemon=True,
            )
            server_thread.start()
            try:
                # 1) SHM session
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c1:
                    c1.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY-SHM READY 1\n", read_line(c1.fileno()))

                # 2) Switch SHM -> RFB
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c2:
                    c2.sendall(b"ORCHESTELLA/DISPLAY 1 " + TOKEN + b"\n")
                    self.assertEqual(relay.READY, read_line(c2.fileno()))

                # 3) Switch RFB -> SHM
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c3:
                    c3.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY-SHM READY 1\n", read_line(c3.fileno()))

                server_thread.join(timeout=3)
                self.assertFalse(server_thread.is_alive())
                self.assertEqual(["shm", "rfb", "shm"], modes)
            finally:
                listener.close()
                server_thread.join(timeout=2)


class LayersProtocolTests(unittest.TestCase):
    def test_authorize_mode_layers_and_backward_compat(self):
        host, server = socket.socketpair()
        try:
            host.sendall(relay.LAYERS_PREAMBLE + TOKEN + b"\n")
            mode = relay.authorize_mode(server.fileno(), server.fileno(), TOKEN, allow_layers=True)
            self.assertEqual("layers", mode)

            host.sendall(relay.LAYERS_PREAMBLE + TOKEN + b"\n")
            host.sendall(relay.PREAMBLE + TOKEN + b"\n")
            mode_legacy = relay.authorize_mode(server.fileno(), server.fileno(), TOKEN, allow_layers=False)
            self.assertEqual("rfb", mode_legacy)
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR protocol\n", read_line(host.fileno()))

            bad_token = b"0" * 64
            host.sendall(relay.LAYERS_PREAMBLE + bad_token + b"\n")
            host.sendall(relay.LAYERS_PREAMBLE + TOKEN + b"\n")
            mode_retry = relay.authorize_mode(
                server.fileno(), server.fileno(), TOKEN, max_attempts=2, allow_layers=True
            )
            self.assertEqual("layers", mode_retry)
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR auth\n", read_line(host.fileno()))
        finally:
            host.close()
            server.close()

    def test_sanitize_bounds_clamping_sort_and_rejections(self):
        raw = {
            "generation": 42,
            "layers": [
                {
                    "surface_id": 20,
                    "z_order": 50000,
                    "x": -99999,
                    "y": 99999,
                    "w": 8192,
                    "h": -10,
                    "crop_x": -5,
                    "crop_y": 9999,
                    "crop_w": 5000,
                    "crop_h": 120,
                    "transform": 12,
                    "alpha": 1.8,
                    "visible": True,
                },
                {
                    "surface_id": 10,
                    "z_order": 2,
                    "x": 100,
                    "y": 200,
                    "w": 800,
                    "h": 600,
                    "alpha": -0.5,
                    "visible": False,
                },
            ],
        }
        frame = relay.encode_layers_frame(raw)
        decoded = relay.decode_layers_frame(frame)
        self.assertEqual(42, decoded["generation"])
        self.assertEqual([10, 20], [layer["surface_id"] for layer in decoded["layers"]])
        l0, l1 = decoded["layers"]
        self.assertEqual(0.0, l0["alpha"])
        self.assertFalse(l0["visible"])
        self.assertEqual(32768, l1["z_order"])
        self.assertEqual(-32768, l1["x"])
        self.assertEqual(32768, l1["y"])
        self.assertEqual(4096, l1["w"])
        self.assertEqual(0, l1["h"])
        self.assertEqual(0, l1["crop_x"])
        self.assertEqual(4096, l1["crop_y"])
        self.assertEqual(4096, l1["crop_w"])
        self.assertEqual(7, l1["transform"])
        self.assertEqual(1.0, l1["alpha"])

        with self.assertRaises(relay.Rejected):
            relay.decode_layers_frame(b'ORCHESTELLA/LAYERS FRAME {"generation":1,"layers":[{"surface_id":1,"alpha":NaN}]}\n')
        with self.assertRaises(relay.Rejected):
            relay.sanitize_layers_payload({"generation": 1, "layers": [{"surface_id": 0}]})
        with self.assertRaises(relay.Rejected):
            relay.sanitize_layers_payload({"generation": 1, "layers": [{"surface_id": 1 << 63}]})
        # 64-bit (pid << 32) | seq surface IDs from uml_vk_wsi_wayland.inc must be accepted.
        pid_surface_id = (4321 << 32) | 7
        sanitized_64 = relay.sanitize_layers_payload(
            {"generation": 3, "layers": [{"surface_id": pid_surface_id, "z_order": 1, "w": 640, "h": 480}]}
        )
        self.assertEqual(pid_surface_id, sanitized_64["layers"][0]["surface_id"])
        with self.assertRaises(relay.Rejected):
            relay.sanitize_layers_payload({"generation": 1, "layers": [{"surface_id": 1}, {"surface_id": 1}]})
        with self.assertRaises(relay.Rejected):
            relay.sanitize_layers_payload({"generation": 1, "layers": [{"surface_id": i + 1} for i in range(33)]})

    def test_serve_layers_session_streams_sanitized_frames_and_unavailable(self):
        host, server = socket.socketpair()
        try:
            def fail_connect():
                raise relay.Rejected("socket-permissions")

            ok = relay.serve_layers_session(server.fileno(), server.fileno(), fail_connect)
            self.assertFalse(ok)
            self.assertEqual(b"ORCHESTELLA/DISPLAY ERROR layers-unavailable\n", read_line(host.fileno()))
        finally:
            host.close()
            server.close()

        host, server = socket.socketpair()
        backend_relay, backend_peer = socket.socketpair()
        backend_relay.setblocking(False)
        try:
            done = []

            def run_session():
                done.append(relay.serve_layers_session(server.fileno(), server.fileno(), lambda: backend_relay))

            t = threading.Thread(target=run_session, daemon=True)
            t.start()
            self.assertEqual(relay.LAYERS_READY, read_line(host.fileno()))
            backend_peer.sendall(b'{"generation":7,"layers":[{"surface_id":9,"z_order":3,"x":10,"y":20,"w":9000,"h":300,"alpha":0.75}]}\n')
            line = read_line(host.fileno())
            parsed = relay.decode_layers_frame(line)
            self.assertEqual(7, parsed["generation"])
            self.assertEqual(1, len(parsed["layers"]))
            self.assertEqual(4096, parsed["layers"][0]["w"])
            self.assertEqual(0.75, parsed["layers"][0]["alpha"])
            backend_peer.sendall(b'{"generation":8,"layers":[]}\n')
            backend_peer.close()
            t.join(timeout=3)
            self.assertEqual([True], done)
            host.settimeout(2)
            self.assertEqual({"generation": 8, "layers": []}, relay.decode_layers_frame(read_line(host.fileno())))
            self.assertEqual(b"ORCHESTELLA/LAYERS END 1\n", read_line(host.fileno()))
        finally:
            host.close()
            server.close()
            backend_peer.close()

    def test_uml_loopback_dispatches_layers_alongside_shm_and_rfb(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        listener = relay.create_uml_loopback_listener(port=0)
        port = listener.getsockname()[1]
        modes = []

        def fake_layers(_u, _rfd, wfd):
            modes.append("layers")
            relay.write_all(wfd, relay.LAYERS_READY)
            return 0

        def fake_shm(_u, _rfd, wfd):
            modes.append("shm")
            relay.write_all(wfd, b"ORCHESTELLA/DISPLAY-SHM READY 1\n")
            return 0

        def fake_rfb(_u, _rfd, wfd):
            modes.append("rfb")
            relay.write_all(wfd, relay.READY)
            return 0

        supervisor = relay.create_supervisor("uml-loopback", user, TOKEN)
        with patch.object(relay, "launch_layers_worker", side_effect=fake_layers), \
             patch.object(relay, "launch_shm_worker", side_effect=fake_shm), \
             patch.object(relay, "launch_worker", side_effect=fake_rfb):
            server_thread = threading.Thread(
                target=relay.serve_uml_loopback,
                args=(listener, supervisor),
                kwargs={"max_connections": 3},
                daemon=True,
            )
            server_thread.start()
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c1:
                    c1.sendall(relay.LAYERS_PREAMBLE + TOKEN + b"\n")
                    self.assertEqual(relay.LAYERS_READY, read_line(c1.fileno()))
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c2:
                    c2.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY-SHM READY 1\n", read_line(c2.fileno()))
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c3:
                    c3.sendall(relay.PREAMBLE + TOKEN + b"\n")
                    self.assertEqual(relay.READY, read_line(c3.fileno()))
                server_thread.join(timeout=3)
                self.assertFalse(server_thread.is_alive())
                self.assertEqual(["layers", "shm", "rfb"], modes)
            finally:
                listener.close()
                server_thread.join(timeout=2)

    def test_uml_loopback_accepts_concurrent_layers_while_shm_is_open(self):
        user = SimpleNamespace(pw_name="orchestella", pw_uid=1234, pw_gid=1234, pw_dir="/tmp/orchestella-home")
        listener = relay.create_uml_loopback_listener(port=0)
        port = listener.getsockname()[1]
        shm_release = threading.Event()
        shm_started = threading.Event()

        def fake_shm(_u, _rfd, wfd):
            relay.write_all(wfd, b"ORCHESTELLA/DISPLAY-SHM READY 1\n")
            shm_started.set()
            shm_release.wait(timeout=3.0)
            return 0

        def fake_layers(_u, _rfd, wfd):
            relay.write_all(wfd, relay.LAYERS_READY)
            return 0

        supervisor = relay.create_supervisor("uml-loopback", user, TOKEN)
        with patch.object(relay, "launch_shm_worker", side_effect=fake_shm), \
             patch.object(relay, "launch_layers_worker", side_effect=fake_layers):
            server_thread = threading.Thread(
                target=relay.serve_uml_loopback,
                args=(listener, supervisor),
                kwargs={"max_connections": 2},
                daemon=True,
            )
            server_thread.start()
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=3) as c_shm:
                    c_shm.sendall(b"ORCHESTELLA/DISPLAY-SHM 1 " + TOKEN + b"\n")
                    self.assertEqual(b"ORCHESTELLA/DISPLAY-SHM READY 1\n", read_line(c_shm.fileno()))
                    self.assertTrue(shm_started.wait(timeout=2.0))
                    # While c_shm stays open, a second connection for ORCHESTELLA/LAYERS 1 must NOT deadlock.
                    with socket.create_connection(("127.0.0.1", port), timeout=3) as c_layers:
                        c_layers.sendall(relay.LAYERS_PREAMBLE + TOKEN + b"\n")
                        self.assertEqual(relay.LAYERS_READY, read_line(c_layers.fileno()))
                    shm_release.set()
                server_thread.join(timeout=3)
                self.assertFalse(server_thread.is_alive())
            finally:
                shm_release.set()
                listener.close()
                server_thread.join(timeout=2)


if __name__ == "__main__" and "--wire-peer" in sys.argv:
    backend = socket.socket(fileno=int(sys.argv[2]))
    def start_session():
        def connect():
            if len(sys.argv) > 3:
                raise OSError(TOKEN.decode("ascii"))
            return backend
        return relay.serve_session(0, 1, connect)
    relay.serve_host(0, 1, TOKEN, start_session)
    sys.exit(0)

if __name__ == "__main__":
    unittest.main()
