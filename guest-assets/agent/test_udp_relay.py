"""Host C unit tests for guest-assets/agent/udp-relay.c."""
from __future__ import annotations

import os
import select
import shutil
import socket
import struct
import subprocess
import tempfile
import time
import unittest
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
