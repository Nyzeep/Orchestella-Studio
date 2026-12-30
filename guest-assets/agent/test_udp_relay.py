"""Host C unit tests for guest-assets/agent/udp-relay.c."""
from __future__ import annotations

import errno
import os
import select
import shutil
import socket
import struct
import subprocess
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

SOURCE = Path(__file__).with_name("udp-relay.c")


def pack_frame(payload: bytes) -> bytes:
    return struct.pack(">H", len(payload)) + payload


def read_frame(stream, timeout_sec: float = 3.0) -> bytes:
    ready, _, _ = select.select([stream], [], [], timeout_sec)
    if not ready:
        raise TimeoutError("timed out waiting for udp-relay frame header")
    hdr = stream.read(2)
    if len(hdr) != 2:
        raise EOFError(f"truncated frame header: {hdr!r}")
    (length,) = struct.unpack(">H", hdr)
    body = bytearray()
    while len(body) < length:
        ready, _, _ = select.select([stream], [], [], timeout_sec)
        if not ready:
            raise TimeoutError("timed out waiting for udp-relay frame body")
        chunk = stream.read(length - len(body))
        if not chunk:
            raise EOFError("unexpected EOF reading frame body")
        body.extend(chunk)
    return bytes(body)


@unittest.skipUnless(os.name == "posix" and shutil.which("cc"), "needs POSIX and a C compiler")
class UdpRelayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls._tmp = tempfile.TemporaryDirectory()
        cls.exe = Path(cls._tmp.name) / "udp-relay"
        subprocess.run(
            ["cc", "-Wall", "-Wextra", "-Werror", "-O2", str(SOURCE), "-o", str(cls.exe)],
            check=True,
        )

    @classmethod
    def tearDownClass(cls) -> None:
        cls._tmp.cleanup()

    def editor(self, idle=4):
        # Each F1 worker inherits one full-duplex socket as stdin and stdout.
        server = socket.socket()
        self.addCleanup(server.close)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            server.bind(("127.0.0.1", 8080))
        except OSError as error:
            if error.errno == errno.EADDRINUSE:
                self.skipTest("editor fixture needs an unused loopback port 8080")
            raise
        server.listen(1)
        server.settimeout(2)
        browser, wire = socket.socketpair()
        wire.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4096)
        self.addCleanup(browser.close)
        browser.settimeout(3)
        with wire:
            child = subprocess.Popen(
                [str(self.exe), "--tcp-editor", "127.0.0.1", "8080", str(idle)],
                stdin=wire, stdout=wire,
            )
        self.addCleanup(child.wait)
        self.addCleanup(child.kill)
        backend, _ = server.accept()
        self.addCleanup(backend.close)
        backend.settimeout(3)
        return browser, backend, child

    def test_editor_backend_fin_reaches_browser_before_any_more_requests(self):
        browser, backend, child = self.editor()
        backend.sendall(b"response")
        backend.shutdown(socket.SHUT_WR)
        self.assertEqual(b"response", browser.recv(8, socket.MSG_WAITALL))
        self.assertEqual(b"", browser.recv(1))
        # The other half must stay available until *its* EOF.
        browser.sendall(b"last")
        browser.shutdown(socket.SHUT_WR)
        self.assertEqual(b"last", backend.recv(4, socket.MSG_WAITALL))
        self.assertEqual(b"", backend.recv(1))
        self.assertEqual(0, child.wait(timeout=2))

    def test_editor_drains_both_directions_and_preserves_half_close(self):
        browser, backend, child = self.editor()
        upload = b"request" * 85000
        download = b"response" * 85000

        def send(sock, data):
            sock.sendall(data)
            sock.shutdown(socket.SHUT_WR)

        def receive(sock):
            return b"".join(iter(lambda: sock.recv(8192), b""))

        with ThreadPoolExecutor(4) as pool:
            senders = [pool.submit(send, browser, upload), pool.submit(send, backend, download)]
            reply = pool.submit(receive, browser)
            self.assertEqual(upload, receive(backend))
            self.assertEqual(download, reply.result())
            for sender in senders:
                sender.result()
        self.assertEqual(0, child.wait(timeout=2))

    def test_editor_stalled_write_does_not_report_clean_idle(self):
        browser, backend, child = self.editor(idle=1)
        backend.sendall(b"X" * 131072)
        self.assertTrue(select.select([browser], [], [], 1)[0])
        self.assertEqual(1, child.wait(timeout=3))

    def test_editor_idle_budget_and_fixed_endpoint(self):
        browser, backend, child = self.editor(idle=1)
        for _ in range(2):
            time.sleep(.55)
            browser.sendall(b"X")
            self.assertEqual(b"X", backend.recv(1))
        self.assertEqual(0, child.wait(timeout=3))
        self.assertEqual(b"", browser.recv(1))
        for args in (("127.0.0.2", "8080", "10"), ("127.0.0.1", "8000", "10"),
                     ("127.0.0.1", "08080", "10"), ("127.0.0.1", "8080", "0"),
                     ("127.0.0.1", "8080", "3601"), ("127.0.0.1", "8080")):
            result = subprocess.run([str(self.exe), "--tcp-editor", *args], input=b"", timeout=1)
            self.assertNotEqual(0, result.returncode)

    def test_round_trip_datagrams_and_clean_eof(self) -> None:
        udp_srv = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(udp_srv.close)
        udp_srv.bind(("127.0.0.1", 0))
        udp_srv.settimeout(3.0)
        port = udp_srv.getsockname()[1]

        proc = subprocess.Popen(
            [str(self.exe), "127.0.0.1", str(port), "5"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            bufsize=0,
        )
        self.addCleanup(proc.kill)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.stdin.close)

        for msg in (b"ping-1", bytes(range(256)), b"large-" + b"x" * 16000):
            proc.stdin.write(pack_frame(msg))
            proc.stdin.flush()
            data, peer = udp_srv.recvfrom(65535)
            self.assertEqual(msg, data)
            reply = b"ack:" + data[:16]
            udp_srv.sendto(reply, peer)
            self.assertEqual(reply, read_frame(proc.stdout))

        proc.stdin.close()
        self.assertEqual(0, proc.wait(timeout=3))

    def test_rejects_oversized_frame_and_invalid_arguments(self) -> None:
        for bad_args in (
            ["0.0.0.0", "1234"],
            ["192.168.1.1", "1234"],
            ["127.0.0.1", "0"],
            ["127.0.0.1", "65536"],
            ["127.0.0.1", "1234", "0"],
        ):
            res = subprocess.run([str(self.exe), *bad_args], capture_output=True, check=False)
            self.assertNotEqual(0, res.returncode, bad_args)

        proc = subprocess.Popen(
            [str(self.exe), "127.0.0.1", "9999", "5"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            bufsize=0,
        )
        self.addCleanup(proc.kill)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.stdin.close)
        proc.stdin.write(struct.pack(">H", 65508))
        proc.stdin.flush()
        self.assertNotEqual(0, proc.wait(timeout=3))

    def test_idle_timeout_exits_cleanly(self) -> None:
        proc = subprocess.Popen(
            [str(self.exe), "127.0.0.1", "9999", "1"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            bufsize=0,
        )
        self.addCleanup(proc.kill)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.stdin.close)
        self.assertEqual(0, proc.wait(timeout=4))

    def test_closed_port_pollerr_does_not_reset_idle_or_spin(self) -> None:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.bind(("127.0.0.1", 0))
        closed_port = probe.getsockname()[1]
        probe.close()

        start = time.monotonic()
        proc = subprocess.Popen(
            [str(self.exe), "127.0.0.1", str(closed_port), "1"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            bufsize=0,
        )
        self.addCleanup(proc.kill)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.stdin.close)

        # Send a datagram to trigger ICMP Port Unreachable -> POLLERR / ECONNREFUSED.
        proc.stdin.write(pack_frame(b"to-closed-port"))
        proc.stdin.flush()

        rc = proc.wait(timeout=3.0)
        elapsed = time.monotonic() - start
        self.assertEqual(0, rc)
        self.assertGreaterEqual(elapsed, 0.85, f"exited too early: {elapsed:.3f}s")
        self.assertLess(elapsed, 2.2, f"idle timeout stretched or spun: {elapsed:.3f}s")

    def test_valid_round_trip_refreshes_idle_timer(self) -> None:
        udp_srv = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.addCleanup(udp_srv.close)
        udp_srv.bind(("127.0.0.1", 0))
        udp_srv.settimeout(3.0)
        port = udp_srv.getsockname()[1]

        proc = subprocess.Popen(
            [str(self.exe), "127.0.0.1", str(port), "1"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            bufsize=0,
        )
        self.addCleanup(proc.kill)
        self.addCleanup(proc.stdout.close)
        self.addCleanup(proc.stdin.close)

        # Keep alive past the initial 1s deadline with two valid round-trips 0.6s apart.
        for idx in (1, 2):
            time.sleep(0.6)
            self.assertIsNone(proc.poll(), f"process exited early before round-trip {idx}")
            payload = f"keepalive-{idx}".encode()
            proc.stdin.write(pack_frame(payload))
            proc.stdin.flush()
            data, peer = udp_srv.recvfrom(65535)
            self.assertEqual(payload, data)
            udp_srv.sendto(b"ok-" + data, peer)
            self.assertEqual(b"ok-" + data, read_frame(proc.stdout))

        # After activity stops, process exits cleanly once ~1s idle window elapses.
        idle_start = time.monotonic()
        self.assertEqual(0, proc.wait(timeout=3.0))
        idle_elapsed = time.monotonic() - idle_start
        self.assertGreaterEqual(idle_elapsed, 0.85)
        self.assertLess(idle_elapsed, 2.2)

    def test_shell_slot_trap_cleans_up_without_exec(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            slot_dir = Path(tmp) / "slot-1"
            script = (
                f'slot="{slot_dir}"\n'
                'mkdir "$slot"\n'
                'trap \'rmdir "$slot" 2>/dev/null\' EXIT\n'
                f'"{self.exe}" 127.0.0.1 9999 5\n'
                'exit $?\n'
            )
            res = subprocess.run(
                ["/bin/sh", "-c", script],
                input=b"",
                capture_output=True,
                timeout=5,
                check=False,
            )
            self.assertEqual(0, res.returncode, res.stderr)
            self.assertFalse(slot_dir.exists(), "EXIT trap must clean up slot dir after udp-relay exits")


if __name__ == "__main__":
    unittest.main()
