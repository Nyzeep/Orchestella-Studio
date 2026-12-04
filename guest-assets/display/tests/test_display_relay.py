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
            input_packet = bytes.fromhex("0401000001004e2d0400000001004e2d050400000000")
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
            packet = bytes.fromhex("0401000001004e2d")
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

        # Missing /run/orchestella/bridge.token falls back to /etc/droidlayer/bridge.token.
        token, paths = run_case(uml_exists=False)
        self.assertEqual(TOKEN, token)
        self.assertEqual(["/run", "orchestella", "/etc", "droidlayer", "bridge.token"], paths)

        # Bad mode/owner/links/format on /run/orchestella/bridge.token MUST fail closed, never fall back.
        for changes, content in (
            ({"mode": stat.S_IFREG | 0o644}, TOKEN),
            ({"owner": 1000}, TOKEN),
            ({"links": 2}, TOKEN),
            ({}, TOKEN.upper()),
        ):
            with self.assertRaises(relay.Rejected):
                run_case(uml_exists=True, uml_changes=changes, uml_content=content)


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
