"""Exercise both debug ELF targets as a regular user on Linux arm64.

After building the two targets, point ORCHESTELLA_COMPAT_BIN_DIR at their
trusted CMake output directory. An x86 Linux host with arm64 binfmt support
can also check behavior. Timings on an emulator are not device evidence.
"""

import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")


def request(data):
    return struct.pack(">I", len(data)) + data


@unittest.skipUnless(BIN_DIR and sys.platform == "linux", "needs local arm64 debug ELF targets on Linux")
class CompatNativeTest(unittest.TestCase):
    def setUp(self):
        self.bin = Path(BIN_DIR).resolve()
        self.shell = self.bin / "liborchestella_compat.so"
        self.wc = self.bin / "liborchestella_wc.so"
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / "compat-lab-v1"

    def run_binary(self, path, *args, data=b"", rc=0):
        proc = subprocess.run([str(path), *args], input=data, cwd=self.base, env={},
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=20)
        self.assertEqual(proc.returncode, rc, proc.stderr)
        return proc.stdout

    def session(self, *commands):
        data = b"".join(request(command.encode()) for command in commands)
        raw = self.run_binary(self.shell, data=data)
        replies = []
        for _ in range(1 + len(commands)):
            magic, status, path_size, size = struct.unpack_from(">4I", raw)
            self.assertEqual(magic, 0x4F435331)
            end = 16 + path_size
            self.assertGreaterEqual(len(raw), end + size)
            replies.append((status, raw[16:end].decode(), raw[end:end + size]))
            raw = raw[end + size:]
        self.assertEqual(raw, b"")
        status, cwd, ready = replies.pop(0)
        self.assertEqual((status, cwd), (0, "/home"))
        self.assertIn(f"uid={os.getuid()} ".encode(), ready)
        return replies

    def test_arm64_elfs_have_no_interpreter_and_support_16k_pages(self):
        for program in (self.shell, self.wc):
            elf = program.read_bytes()
            self.assertEqual(elf[:6], b"\x7fELF\x02\x01")
            self.assertEqual(struct.unpack_from("<HH", elf, 16), (3, 183))  # ET_DYN, EM_AARCH64
            entry, offset = struct.unpack_from("<QQ", elf, 24)
            self.assertNotEqual(entry, 0)
            stride, count = struct.unpack_from("<HH", elf, 54)
            for index in range(count):
                segment = struct.unpack_from("<IIQQQQQQ", elf, offset + index * stride)
                self.assertNotEqual(segment[0], 3)  # no PT_INTERP
                if segment[0] == 1:  # PT_LOAD
                    self.assertGreaterEqual(segment[7], 16384)
                    self.assertNotEqual(segment[1] & 3, 3)  # never writable + executable
                if segment[0] == 2:  # PT_DYNAMIC
                    tags = {tag for tag, _ in struct.iter_unpack(
                        "<QQ", elf[segment[2]:segment[2] + segment[5]])}
                    self.assertFalse(tags & {1, 7, 17, 23, 36})  # NEEDED, RELA, REL, JMPREL, RELR

    def test_wc_without_shell_or_android(self):
        # A word spans two reads. Count bytes (not Unicode code points).
        data = b"a" * 9000 + "\t中文\nc\r\n".encode()
        expected = f"2 3 {len(data)}\n".encode()
        self.assertEqual(self.run_binary(self.wc, data=data), expected)
        self.assertEqual(self.run_binary(self.wc, "-w", data=data), b"3\n")
        self.assertEqual(self.run_binary(self.wc, data=b""), b"0 0 0\n")
        self.run_binary(self.wc, "-x", rc=2)

    def test_stateful_paths_and_packaged_wc(self):
        results = self.session(
            "mkdir demo", "cd ./demo", "echo hello world > file", "wc -w file",
            "wc -l /etc/os-release", "cd ../..", "ls /", "bench",
        )
        self.assertEqual([r[0] for r in results], [0] * len(results))
        self.assertEqual(results[3], (0, results[0][1] + "/demo", b"2\n"))
        self.assertEqual(results[4][2], b"3\n")
        self.assertEqual(results[5][1], "/")
        self.assertEqual(set(results[6][2].splitlines()), {b"home", b"etc", b"tmp"})
        self.assertRegex(results[7][2], rb"1000 mapped open/read/close iterations, \d+ bytes, \d+ us")
        self.assertEqual(self.session("cat demo/file"), [(0, "/home", b"hello world\n")])

    def test_symlinks_hardlinks_and_escape_paths_refused(self):
        self.session()
        outside = self.base / "outside"
        outside.write_bytes(b"preserve")
        home = self.root / "home"
        (home / "link").symlink_to(outside)
        (home / "dir").symlink_to(self.base)
        os.link(outside, home / "hardlink")
        results = self.session(
            "cat link", "cat dir/outside", "wc hardlink", "echo change > link",
            "echo change > dir/outside", "echo change > hardlink", "cd ../../",
            "cat /../outside", "echo change > /etc/os-release", "mkdir /other",
        )
        for status, cwd, _ in results:
            self.assertNotEqual(status, 0)
            self.assertEqual(cwd, "/home")
        self.assertEqual(outside.read_bytes(), b"preserve")

    def test_root_must_not_be_a_symlink(self):
        outside = self.base / "elsewhere"
        outside.mkdir()
        self.root.symlink_to(outside)
        self.run_binary(self.shell, rc=1)
        self.assertEqual(list(outside.iterdir()), [])

    def test_missing_wc_never_falls_back_to_host(self):
        # Start the trusted test shell under an alias with no sibling wc.
        alias = self.base / self.shell.name
        alias.symlink_to(self.shell)
        self.shell = alias
        results = self.session("wc /etc/os-release", "pwd")
        self.assertEqual([r[0] for r in results], [126, 0])

    def test_owner_and_path_limits(self):
        results = self.session(
            "id -u", "id -g", "pwd foo", "mkdir 'bad\tpath'", "mkdir " + "a" * 256, "pwd",
        )
        self.assertEqual(results[0][2], str(os.getuid()).encode())
        self.assertEqual(results[1][2], str(os.getgid()).encode())
        self.assertEqual([r[0] for r in results[2:]], [2, 2, 1, 0])

    def test_closed_command_set_and_protocol_limits(self):
        results = self.session(
            "echo 'hello world' > 'two words'", "cat 'two words'", "date", "/system/bin/sh",
            "echo hi ; id", "wc -x /etc/os-release", "pwd\nid", "id\0", "pwd",
        )
        self.assertEqual([r[0] for r in results], [0, 0, 127, 127, 2, 2, 2, 2, 0])
        self.assertEqual(results[1][2], b"hello world\n")
        self.assertEqual(results[-1][2], b"/home")
        self.run_binary(self.shell, data=struct.pack(">I", 4097), rc=2)
        self.run_binary(self.shell, data=struct.pack(">I", 10) + b"pwd", rc=2)

    def test_binary_data_cannot_spoof_or_overflow_next_response(self):
        self.session()
        payload = b"OCS1\x00\n" * 10000
        (self.root / "home" / "in").write_bytes(payload)
        (self.root / "home" / "large").write_bytes(payload * 2)
        results = self.session("cat in", "cat large", "pwd")
        self.assertEqual(results[0][2], payload)
        self.assertEqual(results[1][0], 1)
        self.assertEqual(results[2], (0, "/home", b"/home"))


if __name__ == "__main__":
    unittest.main()
