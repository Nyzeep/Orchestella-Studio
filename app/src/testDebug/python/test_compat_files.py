"""Offline OCX1 checks. Use the same Linux ARM64 binaries as test_compat_native.py."""

from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")


def transfer(name=b"", data=None):
    size = 0xffffffff if data is None else len(data)
    return struct.pack(">3I", 0x4f435831, len(name), size) + name + (data or b"")


def command(line):
    return struct.pack(">I", len(line)) + line


@unittest.skipUnless(BIN_DIR and sys.platform == "linux", "needs local arm64 debug ELF targets on Linux")
class CompatFilesTest(unittest.TestCase):
    def setUp(self):
        self.shell = Path(BIN_DIR).resolve() / "liborchestella_compat.so"
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.base = Path(work.name)
        self.home = self.base / "compat-lab-v1" / "home"
        self.assertEqual(self.session(transfer()), [(0, b"")])

    def session(self, *frames, rc=0):
        process = subprocess.run([self.shell], cwd=self.base, env={}, input=b"".join(frames),
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15)
        self.assertEqual(process.returncode, rc, process.stderr)
        if rc:
            return
        raw = process.stdout
        results = []
        for _ in range(len(frames) + 1):
            magic, status, cwd_size, size = struct.unpack_from(">4I", raw)
            self.assertEqual(magic, 0x4f435331)
            pos = 16 + cwd_size
            self.assertGreaterEqual(len(raw), pos + size)
            results.append((status, raw[pos:pos + size]))
            raw = raw[pos + size:]
        self.assertEqual(raw, b"")
        self.assertEqual(results.pop(0)[0], 0)
        return results

    def test_binary_round_trip_and_linux_tools_are_independent_of_cwd(self):
        data = bytes(range(256)) * 255 + b"OCS1\0\xff\r\n" + bytes(248)
        self.assertEqual(len(data), 65536)
        name = b"A" * 56 + b".bin"
        path = b"/home/" + name
        self.assertEqual(self.session(
            command(b"cd /tmp"), transfer(name, data), transfer(name),
            transfer(b"empty", b""), transfer(b"empty"),
            command(b"wc -c " + path + b" > " + b"/home/" + b"count"), transfer(b"count"),
            command(b"pwd"),
        ), [(0, b""), (0, b""), (0, data), (0, b""), (0, b""), (0, b""), (0, b"65536\n"), (0, b"/tmp")])

    def test_no_overwrite_no_automatic_execution_and_no_incomplete_exports(self):
        script = b"echo unexpected > executed\n"
        self.assertEqual(self.session(
            transfer(b"report.sh", script), transfer(b"report.sh", b"replacement"),
            transfer(b"report.sh"), transfer(),
        ), [(0, b""), (4, b""), (0, script), (0, b"report.sh\n")])
        self.assertEqual(list(self.home.iterdir()), [self.home / "report.sh"])
        (self.home / "large").write_bytes(bytes(65537))
        self.assertEqual(self.session(transfer(b"large"), transfer(b"report.sh")), [(5, b""), (0, script)])
        for bad in (transfer(b"new", bytes(65537)), transfer(b"new", b"abc")[:-1]):
            self.session(bad, rc=2)
            self.assertFalse((self.home / "new").exists())

    def test_only_safe_regular_leaves_are_listed_and_rechecked(self):
        other = self.base / "other"
        other.write_bytes(b"keep")
        (self.home / "dir").mkdir()
        (self.home / "link").symlink_to(other)
        (self.home / "hardlink").hardlink_to(other)
        os.mkfifo(self.home / "fifo")
        (self.home / ".hidden").touch()
        self.assertEqual(self.session(transfer()), [(0, b"")])
        for name in (b"dir", b"link", b"hardlink", b"fifo", b".hidden", b"../other", b"/tmp/a",
                     b"a/b", b"a\x00b", b"a\nid", b"-v", b"a > b", b"a..b", b"a.", b"a" * 61):
            put, get, after = self.session(transfer(name, b"data"), transfer(name), transfer())
            self.assertNotEqual(put[0], 0, name)
            self.assertNotEqual(get[0], 0, name)
            self.assertEqual(after, (0, b""))
        self.assertEqual(other.read_bytes(), b"keep")

    def test_two_sessions_cannot_both_publish_the_same_leaf(self):
        def send(byte):
            return self.session(transfer(b"race", byte * 65536))[0][0]

        with ThreadPoolExecutor(2) as pool:
            statuses = list(pool.map(send, (b"a", b"b")))
        self.assertEqual(sorted(statuses), [0, 4])
        winner = (b"a", b"b")[statuses.index(0)]
        self.assertEqual(self.session(transfer(b"race")), [(0, winner * 65536)])
        self.assertEqual(list(self.home.iterdir()), [self.home / "race"])


if __name__ == "__main__":
    unittest.main()
