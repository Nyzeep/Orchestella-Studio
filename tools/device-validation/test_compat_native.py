"""Exercise the debug ELF targets as a regular user on Linux arm64.

After building all three targets, point ORCHESTELLA_COMPAT_BIN_DIR at their
trusted CMake output directory. An x86 Linux host with arm64 binfmt support
can also check behavior. Timings on an emulator are not device evidence.
"""

import hashlib
import os
from pathlib import Path, PurePosixPath
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")


def request(data):
    return struct.pack(">I", len(data)) + data


def editor_request(name, source=None):
    path = name.encode()
    size = 0xffffffff if source is None else len(source)
    return struct.pack(">3I", 0x4f434631, len(path), size) + path + (source or b"")


class CompatSourceTest(unittest.TestCase):
    def test_pinned_source_archives(self):
        cpp = Path(__file__).resolve().parents[2] / "app/src/debug/cpp"
        cmake = (cpp / "userland.cmake").read_text(encoding="utf-8")
        archives = {
            "lua-5.4.9": "2335b6c582a52654f94612bf10d2f4672805d05329aa6568b1d8cd9e5c6fb8e6",
            "musl-1.2.6": "d585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a",
        }
        for name, digest in archives.items():
            path = cpp / "third_party" / (name + ".tar.gz")
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), digest)
            self.assertIn(f"compat_unpack({name} {digest})", cmake)
            with tarfile.open(path, "r|gz") as archive:
                for member in archive:
                    parts = PurePosixPath(member.name).parts
                    self.assertEqual(parts[0], name)
                    self.assertNotIn("..", parts)
                    self.assertTrue(member.isfile() or member.isdir())
                    if member.isfile():
                        header = archive.extractfile(member).read(4)
                        self.assertFalse(header.startswith((b"\x7fELF", b"MZ")))


@unittest.skipUnless(BIN_DIR and sys.platform == "linux", "needs local arm64 debug ELF targets on Linux")
class CompatNativeTest(unittest.TestCase):
    def setUp(self):
        self.bin = Path(BIN_DIR).resolve()
        self.shell = self.bin / "liborchestella_compat.so"
        self.wc = self.bin / "liborchestella_wc.so"
        self.lua = self.bin / "liborchestella_lua.so"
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
        data = b"".join(request(command.encode()) if isinstance(command, str) else command
                        for command in commands)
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
        for program in (self.shell, self.wc, self.lua):
            elf = program.read_bytes()
            self.assertEqual(elf[:6], b"\x7fELF\x02\x01")
            self.assertEqual(struct.unpack_from("<HH", elf, 16), (3, 183))  # ET_DYN, EM_AARCH64
            entry, offset = struct.unpack_from("<QQ", elf, 24)
            self.assertNotEqual(entry, 0)
            stride, count = struct.unpack_from("<HH", elf, 54)
            segments = [struct.unpack_from("<IIQQQQQQ", elf, offset + i * stride) for i in range(count)]
            for segment in segments:
                self.assertNotEqual(segment[0], 3)  # no PT_INTERP
                if segment[0] == 1:  # PT_LOAD
                    self.assertGreaterEqual(segment[7], 16384)
                    self.assertNotEqual(segment[1] & 3, 3)  # never writable + executable
                if segment[0] == 2:  # PT_DYNAMIC
                    tags = {tag: val for tag, val in struct.iter_unpack(
                        "<QQ", elf[segment[2]:segment[2] + segment[5]])}
                    self.assertFalse(tags.keys() & {1, 17, 22, 23, 36})  # NEEDED, REL, TEXTREL, JMPREL, RELR
                    if program != self.lua:
                        self.assertNotIn(7, tags)  # No RELA in freestanding programs
                        continue
                    # musl rcrt1 handles only local relative relocations here.
                    self.assertEqual(tags[9], 24)
                    self.assertEqual(tags[8], tags[0x6ffffff9] * 24)
                    # DT_RELA contains a virtual address, not a file offset.
                    load = next(p for p in segments if p[0] == 1 and
                                p[3] <= tags[7] and tags[7] + tags[8] <= p[3] + p[5])
                    start = load[2] + tags[7] - load[3]
                    for dest, info, _ in struct.iter_unpack("<QQq", elf[start:start + tags[8]]):
                        self.assertEqual(info, 1027)  # R_AARCH64_RELATIVE
                        self.assertTrue(any(p[0] == 1 and p[1] & 2 and
                                            p[3] <= dest and dest + 8 <= p[3] + p[6] for p in segments))

    def test_lua_standalone_and_notices(self):
        self.assertIn(b"Lua 5.4.9", self.run_binary(self.lua, "-v"))
        notices = self.run_binary(self.lua, "--license")
        for phrase in (b"Lua.org, PUC-Rio", b"Rich Felker", b"Arm Limited", b"Sun Microsystems"):
            self.assertIn(phrase, notices)
        self.assertEqual(self.run_binary(self.lua, "-e", "print(6*7)"), b"42\n")
        self.assertEqual(self.run_binary(self.lua, "-", data=b"print(_VERSION)"), b"Lua 5.4\n")

    def test_lua_text_files_arguments_redirects_and_pipe(self):
        script = 'local n=0\nfor i=1,tonumber(arg[1]) do n=n+i end\nprint("和="..n)\n'
        guest_home = self.session("pwd")[0][1]
        results = self.session(
            f"writehex {guest_home}/sum.lua " + script.encode().hex(),
            "lua sum.lua 10", f"lua {guest_home}/sum.lua 100 > /tmp/total", "cat /tmp/total",
            "echo 'hello world' > 'my file'",
            "lua -e 'print(input():upper())' < 'my file' | wc -w > count",
            "cat count", "lua -e 'for i=1,5 do print(i) end' | wc -l",
            "echo 'print(#input())' > size.lua", "lua size.lua < 'my file'",
            "cat 'my file' | wc -c", "echo 'a | b > c' | wc -w", "pwd",
        )
        self.assertEqual([r[0] for r in results], [0] * len(results), results)
        self.assertEqual([r[2] for r in results],
                         [b"", "和=55\n".encode(), b"", "和=5050\n".encode(), b"",
                          b"", b"2\n", b"5\n", b"", b"12\n", b"12\n", b"5\n", b"/home"])
        self.assertEqual(self.session("lua sum.lua 2")[0][2], "和=3\n".encode())

    def test_lua_limits_preserve_session_and_output_file(self):
        results = self.session(
            "echo preserve > out",
            "lua -e 'while true do end' > out",
            "lua -e 'print(string.rep(\"x\", 16 * 1024 * 1024))' > out",
            "lua -e 'print(string.rep(\"x\",65536))' > out",
            "lua -e 'print(string.rep(\"x\",65535))' | wc -c",
            "lua -e 'not valid Lua' > out", "cat out", "pwd",
        )
        self.assertEqual([r[0] for r in results], [0, 124, 1, 1, 0, 1, 0, 0])
        self.assertEqual(results[4][2], b"65536\n")
        self.assertIn(b"script", results[5][2])
        self.assertEqual(results[6][2], b"preserve\n")
        self.assertEqual(results[7][2], b"/home")

    def test_wall_timer_interrupts_native_library_and_reaps_child(self):
        # A long pattern search spends time inside one C call, outside Lua's
        # instruction hook. The session must report the limit and stay usable.
        results = self.session(
            "lua -e 'print(string.match(string.rep(\"a\",4096),\"a*a*a*a*a*b\"))'",
            "lua -e 'print(42)'",
        )
        self.assertEqual(results[0][0], 124)
        self.assertEqual(results[1], (0, "/home", b"42\n"))

    def test_invalid_operators_do_not_change_session_or_files(self):
        invalid = ["echo hi >", "echo hi > keep > keep", "cd / | wc", "mkdir bad > keep",
                   "echo hi |", "echo hi | wc | wc", "lua -e 'print(1)' < > keep",
                   "cat keep < keep", "lua -e 'print(1)' | wc < keep", "echo hi >>> keep",
                   "echo hi | | sort", "echo hi | sort keep", "wc -l < keep | grep x < keep",
                   "echo hi" + " | sort" * 8, "cat keep | cd /", "echo hi | uniq -x > keep"]
        replies = self.session("echo original > keep", *invalid, "cat keep", "pwd")
        self.assertEqual([r[0] for r in replies[1:-2]], [2] * len(invalid))
        self.assertEqual(replies[-2], (0, "/home", b"original\n"))
        self.assertFalse((self.root / "home" / "bad").exists())

    def test_text_workflow_and_piped_lua(self):
        replies = self.session(
            "echo OK,梨 > list", "echo skip,discard >> list", "echo ok,苹果>>list",
            "echo ok,梨 >> list", "grep -i OK list|cut -d, -f2|sort|uniq -c > report",
            "head -n 1 report", "tail -n1 < report", "sort -ru list | grep -iv skip | wc -l",
            "grep -nF ,梨 list", "grep -c 'o.' list",
            "echo 'print(input():upper()..arg[1])' > fmt.lua",
            "echo sample | lua fmt.lua done | tail -n 1",
            "cat list | lua -e 'print(#input())' | grep -F 37",
            "wc -l < list", "echo '>> || <<'|grep -- '>>'",
        )
        self.assertEqual([r[0] for r in replies], [0] * 9 + [1] + [0] * 5, replies)
        self.assertEqual([r[2].decode() for r in replies[5:]],
                         ["2 梨\n", "1 苹果\n", "3\n", "1:OK,梨\n4:ok,梨\n", "0\n",
                          "", "done\n", "37\n", "4\n", ">> || <<\n"])

    def test_filter_bytes_limits_and_failures_preserve_output(self):
        self.session()
        home = self.root / "home"
        (home / "data").write_bytes(b"b:2\na\0x:0\na\0x:0\n\nuntouched")
        (home / "many").write_bytes(b"\n" * 65536)
        (home / "long").write_bytes(b"a" * 65536)
        (home / "full").write_bytes(b"x" * (16 * 1024 * 1024))
        replies = self.session(
            "echo keep > safe", "head -n0 data", "tail -n1 data",
            "cut -d : -f 2 data", "sort -u data", "grep -F x: data | uniq",
            "sort many | uniq -c", "cat long | lua -e 'print(#input())'",
            "grep -n a long > safe", "sort long > safe", "grep absent data > safe",
            "echo overflow >> full", "cut -f0 data", "tail -n -1 data", "cat safe",
        )
        self.assertEqual([r[0] for r in replies], [0] * 8 + [1] * 4 + [2, 2, 0], replies)
        self.assertEqual([r[2] for r in replies[1:8]], [
            b"", b"untouched", b"2\n0\n0\n\nuntouched", b"\na\0x:0\nb:2\nuntouched\n",
            b"a\0x:0\n", b"65536 \n", b"65536\n",
        ])
        self.assertEqual(replies[-1][2], b"keep\n")
        self.assertEqual((home / "full").stat().st_size, 16 * 1024 * 1024)

    def test_lua_has_no_shell_modules_file_api_or_binary_loading(self):
        self.session()
        home = self.root / "home"
        (home / "bytecode").write_bytes(b"\x1bLua\x54\x00")
        (home / "oversize").write_bytes(b" " * 65537)
        results = self.session(
            "lua -e 'assert(not io and not os and not package and not load and not require); "
            "assert(not dofile and not loadfile and not string.dump and not debug); print(\"ok\")'",
            "lua bytecode", "lua oversize", "lua -e 'print(1)' < oversize",
            "lua -e 'os.execute(\"id\")'", "lua -e 'print(1)' | sh",
            "lua -e 'print(1)' | wc -x", "lua --input", "lua /etc/os-release", "pwd",
        )
        self.assertEqual([r[0] for r in results], [0, 1, 1, 1, 1, 2, 2, 2, 1, 0])
        self.assertEqual(results[0][2], b"ok\n")
        self.assertIn(b"binary", results[1][2])

    def test_editor_rejects_invalid_hex_before_opening_file(self):
        commands = ["writehex keep '" + payload + "'" for payload in
                    ("", "1", "gg", "ff00", "41" * 1901)]
        results = self.session("echo initial > keep", *commands, "cat keep",
                               "writehex valid " + "4A" * 1900, "wc -c valid")
        self.assertEqual([r[0] for r in results], [0, 2, 2, 2, 2, 2, 0, 0, 0])
        self.assertEqual(results[-3][2], b"initial\n")
        self.assertEqual(results[-1][2], b"1900\n")

    def test_editor_frames_preserve_text_and_reject_invalid_requests(self):
        home = self.session("pwd")[0][1]
        path = home + "/测试 file.lua"
        code = "print('hello > nope | wc')\r\n--".encode()
        code += b"x" * (65536 - len(code))
        replies = self.session(
            editor_request(path), editor_request(path, code), editor_request(path),
            "lua '测试 file.lua'", editor_request(path, b"x\0y"), editor_request(path),
            editor_request(home + "/missing/file"), editor_request("/etc/os-release", b"x"),
            editor_request(path + "/../foo", b"x"), editor_request(path + "\0x", b"x"),
            editor_request("relative", b"x"), editor_request(path, b""), editor_request(path), "pwd",
        )
        self.assertEqual([r[0] for r in replies], [3, 0, 0, 0, 2, 0, 1, 2, 2, 2, 2, 0, 0, 0])
        self.assertEqual(replies[2][2], code)
        self.assertEqual(replies[3][2], b"hello > nope | wc\n")
        self.assertEqual(replies[5][2], code)
        self.assertEqual(replies[-2][2], b"")
        self.assertEqual(replies[-1][2], home.encode())
        self.run_binary(self.shell, data=editor_request(path, b"x" * 65537), rc=2)
        self.run_binary(self.shell, data=editor_request(path, b"truncated")[:-1], rc=2)
        self.assertEqual(self.session(editor_request(path))[0][2], b"")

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
        (home / "original").write_bytes(b"keep")
        results = self.session(
            "cat link", "cat dir/outside", "wc hardlink", "echo change > link",
            "echo change > dir/outside", "echo change > hardlink", "cd ../../",
            "cat /../outside", "echo change > /etc/os-release", "mkdir /other",
            "lua link", "lua hardlink", "lua dir/outside", "lua -e 'print(input())' < link",
            "lua -e 'print(1)' > hardlink", "writehex dir/outside 41",
            "lua -e 'print(1)' | wc -l > link", "lua -e 'print(1)' > /etc/os-release",
            "sort link", "grep x dir/outside", "echo change >> hardlink", "echo change >> link",
            "echo change >> dir/outside", "echo change >> /etc/os-release",
            "mkdir -p dir/escape", "cp link copy", "cp original hardlink", "touch link",
            "mv original dir/outside", "mv original hardlink", "mv link target", "rm link",
            "rm hardlink", "rm dir/outside", "rm /etc/os-release", "rmdir dir",
            "mv /etc/os-release release", "mkdir -p /etc/sub", "rmdir /tmp",
            "rm original/.", "rm original/test/..", "rm original > out",
            editor_request("/tmp/../etc/os-release", b"x"),
            editor_request(self.session("pwd")[0][1] + "/link", b"x"),
            editor_request(self.session("pwd")[0][1] + "/hardlink"),
        )
        for status, cwd, _ in results:
            self.assertNotEqual(status, 0)
            self.assertEqual(cwd, "/home")
        self.assertEqual(outside.read_bytes(), b"preserve")
        self.assertEqual((home / "original").read_bytes(), b"keep")
        self.assertFalse((self.base / "escape").exists())

    def test_regular_file_lifecycle_in_mapped_directories(self):
        results = self.session(
            "mkdir -p work/sub", "mkdir -p work/sub", "cd work/sub", "rmdir ../sub",
            "echo hello > draft", "touch draft", "touch empty", "wc -c empty",
            "cp draft 'second file'", "cat draft 'second file' > both",
            "mv both /tmp/published", "rm draft", "rm 'second file'", "cd ..",
            "rmdir sub", "rm sub/empty", "rmdir sub", "cat /tmp/published", "ls",
        )
        self.assertEqual([r[0] for r in results], [0] * 3 + [1] + [0] * 10 + [1] + [0] * 4, results)
        self.assertEqual(results[7][2], b"0\n")
        self.assertEqual(results[-2][2], b"hello\nhello\n")
        self.assertEqual(results[-1][2], b"")

    def test_root_must_not_be_a_symlink(self):
        outside = self.base / "elsewhere"
        outside.mkdir()
        self.root.symlink_to(outside)
        self.run_binary(self.shell, rc=1)
        self.assertEqual(list(outside.iterdir()), [])

    def test_missing_tool_never_falls_back_to_host(self):
        # Start the trusted test shell under an alias with no sibling tools.
        alias = self.base / self.shell.name
        alias.symlink_to(self.shell)
        self.shell = alias
        results = self.session("wc /etc/os-release", "lua -v", "echo hi | wc -c", "pwd")
        self.assertEqual([r[0] for r in results], [126, 126, 126, 0])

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
