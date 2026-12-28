"""Offline OCX1/OCP1 checks. Use the same Linux ARM64 binaries as test_compat_native.py."""

from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unicodedata
import unittest


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")
GUEST_HOME = b"/home/"
EACH = 4 * 1024 * 1024
COUNT = 192
MAX_BODY = 1 + COUNT * (6 + 255) + 2 * EACH


def transfer(name=b"", data=None):
    size = 0xffffffff if data is None else len(data)
    return struct.pack(">3I", 0x4f435831, len(name), size) + name + (data or b"")


def command(line):
    return struct.pack(">I", len(line)) + line


def project(name, records=None):
    if records is None:
        return struct.pack(">3I", 0x4f435031, len(name), 0xffffffff) + name
    body = bytearray([len(records)])
    for parent, leaf, data in records:
        size = 0xffffffff if data is None else len(data)
        body.extend(struct.pack(">BBI", parent, len(leaf), size))
        body.extend(leaf)
        body.extend(data or b"")
    return struct.pack(">3I", 0x4f435031, len(name), len(body)) + name + body


def unpack(body):
    parents = [b""]
    files = {}
    pos = 1
    for _ in range(body[0]):
        parent, n, size = struct.unpack_from(">BBI", body, pos)
        pos += 6
        path = parents[parent] + body[pos:pos+n]
        pos += n
        if path in files:
            raise ValueError("duplicate entry")
        parents.append(path + b"/" if size == 0xffffffff else None)
        files[path] = None
        if size != 0xffffffff:
            files[path] = body[pos:pos+size]
            pos += size
    if pos != len(body):
        raise ValueError("incomplete snapshot")
    return files


@unittest.skipUnless(BIN_DIR and sys.platform == "linux", "needs local arm64 debug ELF targets on Linux")
class CompatSessionCase(unittest.TestCase):
    def setUp(self):
        self.shell = Path(BIN_DIR).resolve() / "liborchestella_compat.so"
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.base = Path(work.name)
        self.home = self.base / "compat-lab-v1" / "home"
        self.assertEqual(self.session(transfer()), [(0, b"")])

    def session(self, *frames, rc=0, preexec_fn=None):
        process = subprocess.run([self.shell], cwd=self.base, env={}, input=b"".join(frames),
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15, preexec_fn=preexec_fn)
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


class CompatFilesTest(CompatSessionCase):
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


class CompatProjectsTest(CompatSessionCase):
    def test_utf8_root_and_leaves_remain_byte_exact(self):
        root, folder, leaf = (p.encode() for p in ("项目", "资料", "笔记e\u0301.md"))
        tree = [(0, folder, None), (1, leaf, "你好".encode())]
        put, (status, body) = self.session(project(root, tree), project(root))
        self.assertEqual(((0, b""), 0), (put, status))
        self.assertEqual({folder: None, folder + b"/" + leaf: "你好".encode()}, unpack(body))
        self.assertEqual(self.session(project(root)), [(0, body)])

    def test_template_and_editor_share_the_terminal_tree(self):
        script = b"lua src/main.lua < data/input.txt > result.txt\nwc -c result.txt\n"
        lua = b"print(input():upper())\n"
        records = [(0, b"src", None), (0, b"data", None), (2, b"input.txt", b"hello"),
                   (1, b"main.lua", lua), (0, b"run.sh", script), (0, b"empty", None),
                   (0, b".gitignore", b"result.txt\n"), (1, b".editorconfig", b"")]
        guest_root = self.session(command(b"pwd"))[0][1] + b"/Demo"
        path = guest_root + b"/src/edited.lua"
        source = b"print(6*7)"
        edit = struct.pack(">3I", 0x4f434631, len(path), len(source)) + path + source
        replies = self.session(
            command(b"cd /tmp"), project(b"Demo", records), project(b"Demo"), transfer(),
            command(b"pwd"), command(b"cd " + guest_root), command(b"wc -c data/input.txt"),
            command(b"sh run.sh"), command(b"cat result.txt"), command(b"cd src"),
            edit, command(b"lua edited.lua > answer"), project(b"Demo"), command(b"pwd"),
        )
        self.assertEqual([rc for rc, _ in replies], [0] * len(replies), replies)
        before = {b"src": None, b"data": None, b"data/input.txt": b"hello", b"src/main.lua": lua,
                  b"run.sh": script, b"empty": None, b".gitignore": b"result.txt\n", b"src/.editorconfig": b""}
        self.assertEqual(unpack(replies[2][1]), before)  # nothing auto-executed
        self.assertEqual([data for _, data in replies[3:10]], [b"", b"/tmp", b"", b"5\n", b"6\n", b"HELLO\n", b""])
        self.assertEqual(unpack(replies[12][1]),
                         {**before, b"result.txt": b"HELLO\n", b"src/edited.lua": source, b"src/answer": b"42\n"})
        self.assertEqual(replies[-1][1], guest_root + b"/src")
        self.assertEqual(self.session(project(b"Demo")), [replies[12]])  # persistent after reconnect
        # Legacy OCP1 remains sufficient when all other roots are ASCII.
        self.assertEqual(self.session(project(b"empty", []), project(b"empty")), [(0, b""), (0, b"\x00")])

    def test_exact_limits_include_directories_and_binary_bytes(self):
        data = bytes(range(256)) * (EACH // 256)
        records = [(i, b"d" * 255, None) for i in range(5)]
        records += [(5, bytes([i]) * 255, data if i < 67 else b"") for i in range(65, 91)]
        records += [(0, str(i).encode().zfill(255), None) for i in range(COUNT - len(records) - 1)]
        records += [(COUNT - 1, b"z" * 255, b"")]
        root = "项".encode() * 85
        created, snapshot, pwd = self.session(project(root, records), project(root), command(b"pwd"))
        self.assertEqual((created, snapshot[0], pwd), ((0, b""), 0, (0, b"/home")))
        self.assertEqual(len(snapshot[1]), MAX_BODY)
        entries = unpack(snapshot[1])
        self.assertEqual(len(entries), COUNT)
        self.assertEqual(entries[(b"d" * 255 + b"/") * 5 + b"B" * 255], data)
        (self.home / root.decode() / "extra").write_bytes(b"x")
        self.assertEqual(self.session(project(root)), [(5, b"")])
        # An unrelated non-ASCII sibling requires the same negotiation as
        # CompatProjectTarget.Request.exchange. No direct request may bypass it.
        self.assertEqual(self.session(project(b"empty", []), project(b"empty")), [(2, b""), (2, b"")])
        self.assertFalse((self.home / "empty").exists())
        with subprocess.Popen([self.shell], cwd=self.base, env={}, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE) as child:
            def receive():
                magic, code, cwd_size, size = struct.unpack(">4I", child.stdout.read(16))
                self.assertEqual(magic, 0x4f435331)
                self.assertEqual(cwd_size, len(GUEST_HOME) - 1)
                self.assertEqual(child.stdout.read(cwd_size), GUEST_HOME[:-1])
                self.assertLessEqual(size, 65536)
                body = child.stdout.read(size)
                self.assertEqual(len(body), size)
                return code, body

            def checked(records, siblings):
                child.stdin.write(struct.pack(">3I", 0x4f435031, 0, 0))
                child.stdin.flush()
                code, listing = receive()
                self.assertEqual(code, 0)
                self.assertTrue(listing.endswith(b"\0"))
                names = listing[:-1].split(b"\0")
                self.assertCountEqual(names, siblings)
                aliases = [unicodedata.normalize("NFC", name.decode()).lower().upper() for name in names]
                self.assertEqual(aliases.count("EMPTY"), int(records is None))
                # Root length and body length follow the approval, without a second magic.
                child.stdin.write(project(b"empty", records)[4:])
                child.stdin.flush()
                return receive()

            try:
                self.assertEqual(receive()[0], 0)
                self.assertEqual(checked([], [root]), (0, b""))
                self.assertEqual(checked(None, [root, b"empty"]), (0, b"\x00"))
                child.stdin.write(command(b"pwd"))
                child.stdin.close()
                self.assertEqual(receive(), (0, GUEST_HOME[:-1]))
                self.assertEqual(child.wait(timeout=5), 0)
            finally:
                if child.poll() is None:
                    child.kill()
        self.assertTrue((self.home / "empty").is_dir())
        self.assertEqual((self.home / root.decode() / "extra").read_bytes(), b"x")

    def test_large_binary_is_usable_by_linux_after_reconnect_and_ordinary_io_stays_bounded(self):
        data = bytes(range(256)) * 8192 + b"\0OCP1\xff\n"
        size = str(len(data)).encode() + b"\n"
        self.assertEqual(self.session(transfer(b"old", b"ok"), project(b"Demo", [(0, b"src", data)])),
                         [(0, b""), (0, b"")])
        replies = self.session(
            command(b"cd Demo"), command(b"wc -c src"), command(b"cp src out"), command(b"wc -c out"),
            command(b"cat out"), project(b"Demo"), command(b"cp out ../large"),
            transfer(b"large"), transfer(b"old"), transfer(b"new", b"done"), transfer(b"new"),
        )
        self.assertEqual(replies[:4], [(0, b""), (0, size), (0, b""), (0, size)])
        self.assertNotEqual(replies[4][0], 0)
        self.assertEqual(unpack(replies[5][1]), {b"src": data, b"out": data})
        self.assertEqual(replies[6:], [(0, b""), (5, b""), (0, b"ok"), (0, b""), (0, b"done")])
        self.assertEqual((self.home / "large").read_bytes(), data)

    def test_incomplete_project_never_publishes_or_blocks_other_sessions(self):
        frame = project(b"p", [(0, b"large", bytes(EACH))])
        with subprocess.Popen([self.shell], cwd=self.base, env={}, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
            proc.stdin.write(frame[:1048577])
            proc.stdin.flush()
            try:
                self.assertEqual(self.session(transfer(b"unrelated", b"ok")), [(0, b"")])
            finally:
                proc.communicate(timeout=5)
            self.assertEqual(proc.returncode, 2)
        self.assertFalse((self.home / "p").exists())
        self.assertEqual(self.session(frame, transfer(b"unrelated")), [(0, b""), (0, b"ok")])

    def test_copy_budget_and_source_limits_preserve_destination(self):
        (self.home / "src").write_bytes(bytes(EACH))
        (self.home / "big").write_bytes(bytes(EACH + 1))
        script = b"cp src first; cp src second; cp src keep"
        results = self.session(transfer(b"keep", b"prior"), transfer(b"loop.sh", script),
                               command(b"sh loop.sh"), command(b"cp big keep"), transfer(b"keep"),
                               command(b"cp src fresh"), command(b"wc -c fresh"))
        self.assertEqual([code for code, _ in results], [0, 0, 1, 1, 0, 0, 0])
        self.assertEqual(results[4][1], b"prior")
        self.assertEqual(results[-1][1], b"4194304\n")
        self.assertFalse(list(self.home.glob(".compat-*")))

    def test_total_limit_is_separate_from_frame_size_and_file_count(self):
        data = bytes(EACH)
        records = [(0, b"a", data), (0, b"b", data)]
        replies = self.session(project(b"bad", records + [(0, b"c", b"x")]),
                               project(b"good", records), command(b"echo x > good/c"), project(b"good"),
                               command(b"pwd"))
        self.assertEqual(replies, [(5, b""), (0, b""), (0, b""), (5, b""), (0, b"/home")])
        self.assertFalse((self.home / "bad").exists())

    def test_invalid_packets_never_publish_or_desynchronize(self):
        bad = [b"", b".", b"..", b".git", b".ssh", b".env", b".config", b"a..b", b"a.", b"a/b",
               b"a\\b", b"x\nid", b"x\0y", b"a\xc0\xaf", b"\xed\xa0\x80", b"\xf4\x90\x80\x80",
               "a\u202eb".encode(), "a\u0085".encode(), "a\U000e0001".encode(),
               b"-a", b"\xff", b"/tmp", b"../escape", b"x > y"]
        self.assertEqual(self.session(project(b"d" * 256, [])), [(2, b"")])
        rejected = [project(name, []) for name in bad + [b".gitignore", b".editorconfig"]]
        rejected += [project(b"p", [(0, b"dir", None), (1, name, b"")]) for name in bad]
        for records in (
            [(1, b"self", None)], [(2, b"child", b""), (0, b"late", None)],
            [(0, b"regular", b""), (1, b"child", b"")],
            [(0, b"file", None), (0, b"file", b"")], [(0, b"ReadMe", b""), (0, b"README", None)],
            [(i, b"dir", None) for i in range(7)], [(0, str(i).encode(), b"") for i in range(COUNT + 1)],
            [(0, b"file", bytes(EACH + 1))],
        ):
            rejected.append(project(b"p", records))
        valid = project(b"p", [(0, b"one", b"1")])
        rejected.extend([valid[:13] + bytes([count]) + valid[14:] for count in (0, 2)])
        replies = self.session(*rejected, command(b"pwd"))
        self.assertEqual(replies[-1], (0, b"/home"))
        for status, data in replies[:-1]:
            self.assertNotEqual(status, 0)
            self.assertEqual(data, b"")
        for frame in (valid[:-1], valid[:11], struct.pack(">3I", 0x4f435031, 1, MAX_BODY + 1)):
            self.session(frame, rc=2)
        self.assertEqual(list(self.home.iterdir()), [])
        self.assertEqual(sorted(p.name for p in self.home.parent.iterdir()), ["etc", "home", "tmp"])

    def test_no_replacement_and_no_partial_snapshot_of_unsafe_tree(self):
        other = self.base / "other"
        other.mkdir()
        (other / "keep").write_bytes(b"keep")
        (self.home / "link").symlink_to(other)
        (self.home / "file").touch()
        root = self.home / "project"
        root.mkdir()
        (root / "good").touch()
        (root / "sub").mkdir()
        for name in (b"link", b"file", b"project", b"Project"):
            self.assertEqual(self.session(project(name, [(0, b"keep", b"bad")])), [(4, b"")])
        for name in (b"link", b"file", b"../other", b"/tmp", b".env", b"Project"):
            status, data = self.session(project(name))[0]
            self.assertNotEqual(status, 0)
            self.assertEqual(data, b"")
        bad = root / "sub" / "bad"
        for make in (lambda: bad.symlink_to(other), lambda: bad.symlink_to(other / "keep"),
                     lambda: bad.hardlink_to(other / "keep"), lambda: os.mkfifo(bad),
                     lambda: bad.write_bytes(bytes(EACH + 1))):
            make()
            status, data = self.session(project(b"project"))[0]
            self.assertNotEqual(status, 0)
            self.assertEqual(data, b"")
            bad.unlink()
        for name in (".env", ".git", ".ssh", "a..b", "x\ny", "GOOD"):
            (root / name).mkdir()
            self.assertEqual(self.session(project(b"project")), [(2, b"")])
            (root / name).rmdir()
        self.assertEqual((other / "keep").read_bytes(), b"keep")
        self.assertEqual(self.session(project(b"project"))[0][0], 0)
        for i in range(COUNT - 1):
            (root / str(i)).touch()
        self.assertEqual(self.session(project(b"project")), [(5, b"")])

    def test_concurrent_sessions_publish_one_complete_project(self):
        def send(byte):
            return self.session(project(b"race", [(0, b"dir", None), (1, b"x", byte * 65536),
                                                   (0, b"y", byte * 65536)]))[0][0]

        with ThreadPoolExecutor(2) as pool:
            statuses = list(pool.map(send, (b"a", b"b")))
        self.assertEqual(sorted(statuses), [0, 4])
        winner = (b"a", b"b")[statuses.index(0)] * 65536
        self.assertEqual(unpack(self.session(project(b"race"))[0][1]),
                         {b"dir": None, b"dir/x": winner, b"y": winner})
        self.assertEqual(sorted(p.name for p in self.home.parent.iterdir()), ["etc", "home", "tmp"])

    def test_staging_failure_cleans_only_this_transfer_and_allows_retry(self):
        import resource

        def limit_fds():
            resource.setrlimit(resource.RLIMIT_NOFILE, (32, 32))

        records = [(0, b"file", b"sample")] + [(0, str(i).encode(), None) for i in range(63)]
        frame = project(b"p", records)
        replies = self.session(transfer(b"prior", b"keep"), frame, transfer(b"prior"), preexec_fn=limit_fds)
        self.assertEqual(replies, [(0, b""), (1, b""), (0, b"keep")])
        self.assertEqual(list(self.home.iterdir()), [self.home / "prior"])
        self.assertEqual(sorted(p.name for p in self.home.parent.iterdir()), ["etc", "home", "tmp"])
        self.assertEqual(self.session(frame), [(0, b"")])

    def test_chunked_stream_ocr1_ocw1_boundaries_cancel_and_no_leftovers(self):
        def read_reply(proc):
            magic, rc, cwd_len, size = struct.unpack(">4I", proc.stdout.read(16))
            self.assertEqual(magic, 0x4f435331)
            proc.stdout.read(cwd_len)
            return rc, proc.stdout.read(size)

        with subprocess.Popen([self.shell], cwd=self.base, env={}, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
            try:
                self.assertEqual(read_reply(proc)[0], 0)
                for sz in (0, 65535, 65536, 65537, 256 * 1024, 1024 * 1024, EACH):
                    path = GUEST_HOME + f"stream-{sz}".encode()
                    payload = (bytes(range(256)) * ((sz // 256) + 1))[:sz]
                    proc.stdin.write(struct.pack(">3I", 0x4f435731, len(path), sz) + path)
                    proc.stdin.flush()
                    self.assertEqual(read_reply(proc), (0, b""))
                    for off in range(0, sz, 65536):
                        chunk = payload[off:off + 65536]
                        proc.stdin.write(struct.pack(">I", len(chunk)) + chunk)
                    proc.stdin.flush()
                    self.assertEqual(read_reply(proc), (0, b""))

                    proc.stdin.write(struct.pack(">2I", 0x4f435231, len(path)) + path)
                    proc.stdin.flush()
                    rc, total_raw = read_reply(proc)
                    self.assertEqual((rc, struct.unpack(">I", total_raw)[0]), (0, sz))
                    got = bytearray()
                    while True:
                        rc, chunk = read_reply(proc)
                        self.assertEqual(rc, 0)
                        if not chunk:
                            break
                        self.assertLessEqual(len(chunk), 65536)
                        got.extend(chunk)
                    self.assertEqual(bytes(got), payload)

                # Duplicate write refused with code 4.
                dup = GUEST_HOME + b"stream-65536"
                proc.stdin.write(struct.pack(">3I", 0x4f435731, len(dup), 65536) + dup)
                proc.stdin.flush()
                self.assertEqual(read_reply(proc)[0], 4)

                # Mid-stream cancel cleans temporary file and leaves session intact.
                cancel = GUEST_HOME + b"cancel-me"
                proc.stdin.write(struct.pack(">3I", 0x4f435731, len(cancel), 256 * 1024) + cancel)
                proc.stdin.flush()
                self.assertEqual(read_reply(proc), (0, b""))
                proc.stdin.write(struct.pack(">I", 65536) + b"x" * 65536 + struct.pack(">I", 0))
                proc.stdin.flush()
                self.assertEqual(read_reply(proc)[0], 1)
                self.assertFalse((self.home / "cancel-me").exists())
                self.assertFalse(list(self.home.glob(".compat-*")))
                proc.stdin.close()
                self.assertEqual(proc.wait(timeout=5), 0)
            finally:
                if proc.poll() is None:
                    proc.kill()

        # 4 MiB + 1 byte rejected fatally without creating a file.
        over = GUEST_HOME + b"over-4m"
        proc = subprocess.run([self.shell], cwd=self.base, env={},
                              input=struct.pack(">3I", 0x4f435731, len(over), EACH + 1) + over,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
        self.assertEqual(proc.returncode, 2)
        self.assertFalse((self.home / "over-4m").exists())
        self.assertFalse(list(self.home.glob(".compat-*")))


if __name__ == "__main__":
    unittest.main()
