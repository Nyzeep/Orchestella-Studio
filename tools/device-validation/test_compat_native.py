"""Exercise the debug ELF targets as a regular user on Linux arm64.

After building the compat, wc, lua and dynamic Linux targets, point
ORCHESTELLA_COMPAT_BIN_DIR at their
trusted CMake output directory. Use a native kernel or a full arm64 VM with
seccomp filters enabled. qemu-user cannot install the guest's BPF filters.
Timings on an emulator are not device evidence.

To compare two offline CMake outputs, also set ORCHESTELLA_COMPAT_REBUILD_DIR
to a separate build directory using the same NDK, ABI, build type and strip
settings. The ELF and reproducibility checks run without executing binaries.
"""

import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")
REBUILD_DIR = os.environ.get("ORCHESTELLA_COMPAT_REBUILD_DIR")


def request(data):
    return struct.pack(">I", len(data)) + data


def editor_request(name, source=None):
    path = name.encode()
    size = 0xffffffff if source is None else len(source)
    return struct.pack(">3I", 0x4f434631, len(path), size) + path + (source or b"")


class CompatSourceTest(unittest.TestCase):
    def test_preview_copies_only_reviewed_console_sources(self):
        app = Path(__file__).resolve().parents[2] / "app"
        gradle = (app / "build.gradle.kts").read_text(encoding="utf-8")
        sync = gradle.split('tasks.register<Sync>("preparePreviewCompat") {', 1)[1].split("into(trialSources)", 1)[0]
        package = "io/github/nyzeep/orchestella"
        # Pin the two include patterns as well as the list. A debug directory
        # wildcard would silently admit future probes and instrumentation.
        self.assertEqual(re.findall(r'from\((.*?)\)', sync), ['"src/debug/java"'])
        self.assertEqual(re.findall(r'include\((.*?)\)', sync), [
            f'"{package}/CompatTerminalPane.kt"', f'"{package}/compat/$entry.kt"',
        ])
        entries = sync.split("val entries = listOf(", 1)[1].split(")", 1)[0]
        self.assertRegex(entries, r'^\s*"\w+"(?:\s*,\s*"\w+")*\s*,?\s*$')
        selected = re.findall(r'"([^"]*)"', entries)
        reviewed = {
            "CompatAppCheck", "CompatChunkedStream", "CompatCliIo", "CompatConsoleActivity",
            "CompatExport", "CompatFileDialog", "CompatFiles", "CompatLineEditor", "CompatLinuxApps",
            "CompatLinuxImages", "CompatPhone", "CompatProjectTarget", "CompatScript",
            "CompatSession", "CompatTerminalBuffer", "CompatVulkanActivity", "CompatWayland",
            "VulkanPlot", "VulkanSeries",
        }
        self.assertCountEqual(selected, reviewed)
        src = app / "src/debug/java" / package
        self.assertTrue((src / "CompatTerminalPane.kt").is_file())
        for entry in selected:
            self.assertTrue((src / "compat" / (entry + ".kt")).is_file(), entry)

    def test_new_native_sources_carry_the_project_license(self):
        cpp = Path(__file__).resolve().parents[2] / "app/src/debug/cpp"
        for name in ("compat_loader.c", "compat_interp.c", "compat_sql.c", "compat_app.c", "compat_app.h", "compat_crc32.c",
                     "compat_codec.c", "compat_sqlfuncs.c", "compat_sqlfuncs.h", "compat_csv.h",
                     "compat_gzip.c", "compat_gzstream.c", "compat_gzstream.h", "compat_json.c",
                     "wayland/wlshm.cpp", "wayland/wlclient.c"):
            with self.subTest(name=name):
                self.assertIn("SPDX-License-Identifier: GPL-3.0-or-later",
                              (cpp / name).read_text(encoding="utf-8").splitlines()[0])

    def test_manifest_v1_stays_consistent_across_cmake_kotlin_and_release_gates(self):
        import ast

        root = Path(__file__).resolve().parents[2]
        manifest = json.loads((root / "app/src/debug/cpp/compat_manifest_v1.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["schema"], "orchestella.compat.manifest/v1")
        self.assertEqual(manifest["abi"], "arm64-v8a")
        self.assertEqual(manifest["minPageAlign"], 16384)
        self.assertFalse(manifest["allowDynamicDownload"])
        self.assertEqual(manifest["lifecycle"], "bundled-immutable")

        cmake = (root / "app/src/debug/cpp/sql.cmake").read_text(encoding="utf-8")
        userland = (root / "app/src/debug/cpp/userland.cmake").read_text(encoding="utf-8")
        kt_apps = (root / "app/src/debug/java/io/github/nyzeep/orchestella/compat/CompatLinuxApps.kt").read_text(encoding="utf-8")
        release_gate = (root / "tools/release/check_compat_release.py").read_text(encoding="utf-8")
        preview_gate = (root / "tools/release/check_preview_apk.py").read_text(encoding="utf-8")

        # Verify top-level constants in Kotlin match JSON manifest.
        self.assertIn(f'const val SCHEMA = "{manifest["schema"]}"', kt_apps)
        self.assertIn(f'const val ABI = "{manifest["abi"]}"', kt_apps)
        self.assertIn(f'const val MIN_PAGE_ALIGN = {manifest["minPageAlign"]}L', kt_apps)
        self.assertIn('const val MUSL_INTERP = "/lib/ld-musl-aarch64.so.1"', kt_apps)
        self.assertIn(f'const val LIFECYCLE = "{manifest["lifecycle"]}"', kt_apps)

        # Strictly parse every CompatManifestEntry(...) row in Kotlin and compare all fields.
        kind_map = {
            "LinuxAppKind.LIBRARY": "library",
            "LinuxAppKind.FRAMED_V1": "framed-v1",
            "LinuxAppKind.ELF_CLI_V1": "elf-cli-v1",
            "LinuxAppKind.WAYLAND_CLIENT_V1": "wl-client-v1",
        }
        entry_re = re.compile(
            r'CompatManifestEntry\(\s*'
            r'"([^"]+)",\s*'                                  # id
            r'(null|"[^"]*"),\s*'                             # command
            r'(LinuxAppKind\.[A-Z0-9_]+),\s*'                 # kind
            r'"([^"]+)",\s*'                                  # version
            r'"([^"]+)",\s*'                                  # soname
            r'"([^"]+)",\s*'                                  # file
            r'(true|false),\s*'                               # executable
            r'(null|MUSL_INTERP|"[^"]*"),\s*'                 # ptInterp
            r'"([^"]+)",\s*'                                  # rpathPolicy
            r'(emptyList\(\)|listOf\([^)]*\)),\s*'            # dtNeeded
            r'"([^"]+)",\s*'                                  # sandboxProfile
            r'"([^"]+)",\s*'                                  # entrySource
            r'"([^"]+)"\s*,?\s*\)',                           # license
            re.DOTALL,
        )
        kt_entries = []
        for m in entry_re.finditer(kt_apps):
            (eid, cmd, kind, ver, soname, file_name, exe, interp, rpath, deps_expr, sandbox, src, lic) = m.groups()
            deps = [] if deps_expr == "emptyList()" else re.findall(r'"([^"]+)"', deps_expr)
            kt_entries.append({
                "id": eid,
                "command": None if cmd == "null" else cmd[1:-1],
                "kind": kind_map[kind],
                "version": ver,
                "soname": soname,
                "file": file_name,
                "executable": exe == "true",
                "ptInterp": None if interp == "null" else ("/lib/ld-musl-aarch64.so.1" if interp == "MUSL_INTERP" else interp[1:-1]),
                "rpathPolicy": rpath,
                "dtNeeded": deps,
                "sandboxProfile": sandbox,
                "entrySource": src,
                "license": lic,
            })

        json_entries = []
        for item in manifest["entries"]:
            # Note: framed-v1 entries omit "command" in JSON while Kotlin uses command == id.
            cmd = item.get("command")
            if cmd is None and item["kind"] == "framed-v1":
                cmd = item["id"]
            json_entries.append({
                "id": item["id"],
                "command": cmd,
                "kind": item["kind"],
                "version": item["version"],
                "soname": item["soname"],
                "file": item["file"],
                "executable": item["executable"],
                "ptInterp": item["ptInterp"],
                "rpathPolicy": item["rpathPolicy"],
                "dtNeeded": item["dtNeeded"],
                "sandboxProfile": item["sandboxProfile"],
                "entrySource": item["entrySource"],
                "license": item["license"],
            })

        self.assertEqual(len(kt_entries), len(manifest["entries"]),
                         f"Kotlin entry count {len(kt_entries)} != JSON {len(manifest['entries'])}")
        self.assertEqual(kt_entries, json_entries)

        # Verify release gate INTERNAL_LIBS covers every manifest entry (exact compat subset).
        release_tree = ast.parse(release_gate)
        release_tools = None
        for node in ast.walk(release_tree):
            if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "INTERNAL_LIBS" for t in node.targets):
                for sub in ast.walk(node.value):
                    if isinstance(sub, ast.Tuple) and all(isinstance(e, ast.Constant) and isinstance(e.value, str) for e in sub.elts):
                        release_tools = {e.value for e in sub.elts}
                        break
        self.assertIsNotNone(release_tools)
        manifest_ids = {e["id"] for e in manifest["entries"]}
        non_manifest_libs = {"compat", "wc", "lua", "vkplot", "wlshm"}
        self.assertEqual(release_tools - non_manifest_libs, manifest_ids)

        # Verify bidirectional parity with sql.cmake registrations and pinned archives.
        cmake_framed = set(re.findall(r"compat_linux_app\(([a-z0-9]+)\s", cmake))
        for loop_items in re.findall(r"foreach\(\w+\s+IN\s+ITEMS\s+([^)]+)\)\s*compat_linux_app\(", cmake):
            cmake_framed.update(loop_items.split())
        cmake_cli = set(re.findall(r"compat_upstream_cli_app\(([a-z0-9]+)\s", cmake))
        cmake_wl = set(re.findall(r"compat_wl_client_app\(([a-z0-9]+)\s", cmake))
        cmake_libs_match = re.search(r"set\(linux_targets\s+([^)]+)\)", cmake)
        self.assertIsNotNone(cmake_libs_match)
        cmake_libs = {tok.removeprefix("orchestella_") for tok in cmake_libs_match.group(1).split()}

        self.assertEqual(cmake_framed, {e["id"] for e in manifest["entries"] if e["kind"] == "framed-v1"})
        self.assertEqual(cmake_cli, {e["id"] for e in manifest["entries"] if e["kind"] == "elf-cli-v1"})
        self.assertEqual(cmake_wl, {e["id"] for e in manifest["entries"] if e["kind"] == "wl-client-v1"})
        self.assertEqual(cmake_libs, {e["id"] for e in manifest["entries"] if e["kind"] == "library"})

        for item in manifest["entries"]:
            item_id = item["id"]
            with self.subTest(entry=item_id):
                if item["kind"] == "elf-cli-v1":
                    self.assertEqual(item["ptInterp"], "/lib/ld-musl-aarch64.so.1")
                    self.assertEqual(item["rpathPolicy"], "origin-only")
                    self.assertIn(f'"{item_id}"', preview_gate)
                elif item["kind"] == "wl-client-v1":
                    self.assertEqual(item["ptInterp"], "/lib/ld-musl-aarch64.so.1")
                    self.assertIn(f'"{item_id}"', preview_gate)
                elif item["kind"] == "framed-v1":
                    self.assertIsNone(item["ptInterp"])
                    self.assertEqual(item["rpathPolicy"], "none")
                sha = item.get("upstreamSha")
                if sha:
                    algo, digest = sha.split(":", 1)
                    if algo == "sha256":
                        self.assertIn(digest, userland + "\n" + cmake)
                    elif algo == "sha3-256":
                        self.assertIn(digest, cmake)

    def test_apps_sample_commands_avoid_unsupported_compound_operators(self):
        root = Path(__file__).resolve().parents[2]
        kt_apps = (root / "app/src/debug/java/io/github/nyzeep/orchestella/compat/CompatLinuxApps.kt").read_text(encoding="utf-8")
        block = kt_apps.split("fun sampleProjectGuide(): String =", 1)[1].split('""".trim()', 1)[0]
        commands = [line.strip() for line in block.splitlines() if line.startswith("   ")]
        self.assertTrue(commands)
        for cmd in commands:
            quote = None
            for idx, ch in enumerate(cmd):
                if quote is not None:
                    if ch == quote:
                        quote = None
                    continue
                if ch in ("'", '"'):
                    quote = ch
                    continue
                self.assertNotIn(ch, ("&", ";", "`"), f"unsupported unquoted operator in sample: {cmd}")
                self.assertFalse(ch == "$" and idx + 1 < len(cmd) and cmd[idx + 1] == "(", cmd)
            self.assertIsNone(quote, f"unclosed quote in sample: {cmd}")

    def test_sqlite_amalgamation_matches_upstream_release_and_license(self):
        cpp = Path(__file__).resolve().parents[2] / "app/src/debug/cpp"
        name = "sqlite-amalgamation-3550000"
        path = cpp / "third_party" / (name + ".zip")
        # SQLite's download page publishes SHA3-256 for this source distribution.
        digest = "d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214"
        self.assertEqual(hashlib.sha3_256(path.read_bytes()).hexdigest(), digest)
        with zipfile.ZipFile(path) as archive:
            self.assertEqual(sorted(archive.namelist()), [
                name + suffix for suffix in ("/", "/shell.c", "/sqlite3.c", "/sqlite3.h", "/sqlite3ext.h")
            ])
            self.assertIn(b"disclaims copyright", archive.read(name + "/sqlite3.c")[:2048])
            shell = archive.read(name + "/shell.c")
            for ext in (b"shathree", b"base64", b"decimal", b"regexp", b"series"):
                start = shell.index(b"Begin ext/misc/" + ext + b".c ")
                self.assertIn(b"disclaims copyright", shell[start:start + 512])
        self.assertIn(digest, (cpp / "sql.cmake").read_text(encoding="utf-8"))

    def test_pinned_source_archives(self):
        cpp = Path(__file__).resolve().parents[2] / "app/src/debug/cpp"
        cmake = (cpp / "userland.cmake").read_text(encoding="utf-8")
        archives = {
            "zlib-1.3.1": ("9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23", "zlib-1.3.1"),
            "lua-5.4.9": ("2335b6c582a52654f94612bf10d2f4672805d05329aa6568b1d8cd9e5c6fb8e6", "lua-5.4.9"),
            "musl-1.2.6": ("d585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a", "musl-1.2.6"),
            "md4c-0.5.2": ("55d0111d48fb11883aaee91465e642b8b640775a4d6993c2d0e7a8092758ef21", "md4c-release-0.5.2"),
        }
        for name, (digest, top_dir) in archives.items():
            path = cpp / "third_party" / (name + ".tar.gz")
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), digest)
            self.assertIn(f"compat_unpack({name} {digest})", cmake)
            with tarfile.open(path, "r|gz") as archive:
                for member in archive:
                    parts = PurePosixPath(member.name).parts
                    self.assertEqual(parts[0], top_dir)
                    self.assertNotIn("..", parts)
                    self.assertTrue(member.isfile() or member.isdir())
                    if member.isfile():
                        header = archive.extractfile(member).read(4)
                        self.assertFalse(header.startswith((b"\x7fELF", b"MZ")))


@unittest.skipUnless(BIN_DIR, "needs local arm64 ELF targets")
class CompatDynamicElfTest(unittest.TestCase):
    @unittest.skipUnless(REBUILD_DIR, "needs a second independent build")
    def test_same_toolchain_produces_identical_linux_images(self):
        first, second = Path(BIN_DIR), Path(REBUILD_DIR)
        self.assertFalse(first.samefile(second))
        for tool in ("compat", "wc", "lua", "wlshm", "musl", "sql", "sqlite", "json",
                     "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
                     "gzip", "gunzip", "gzstream", "zlib", "zlibio", "crc32",
                     "lua54", "lua54cli", "minigzip", "md4c", "md2html", "wlclient"):
            name = f"liborchestella_{tool}.so"
            with self.subTest(tool=tool):
                self.assertFalse((first / name).samefile(second / name))
                data = (first / name).read_bytes()
                self.assertTrue(data.startswith(b"\x7fELF"))
                self.assertEqual(hashlib.sha256(data).digest(),
                                 hashlib.sha256((second / name).read_bytes()).digest())

    def test_exact_dynamic_dependencies_and_installed_notices(self):
        for name, soname, needed in (
                ("musl", "libc.so", []),
                ("zlib", "liborchestella_zlib.so", ["libc.so"]),
                ("crc32", "liborchestella_crc32.so", ["liborchestella_zlib.so", "libc.so"]),
                ("gzstream", "liborchestella_gzstream.so", ["liborchestella_zlib.so", "libc.so"]),
                ("gzip", "liborchestella_gzip.so", ["liborchestella_gzstream.so", "libc.so"]),
                ("gunzip", "liborchestella_gunzip.so", ["liborchestella_gzstream.so", "libc.so"]),
                ("json", "liborchestella_json.so", [
                    "liborchestella_sqlite.so", "liborchestella_gzstream.so", "libc.so"]),
                ("sqlite", "liborchestella_sqlite.so", ["libc.so"]),
                ("sqlfuncs", "liborchestella_sqlfuncs.so", ["liborchestella_sqlite.so", "libc.so"]),
                *((name, f"liborchestella_{name}.so", ["liborchestella_sqlfuncs.so", "libc.so"])
                  for name in ("base64", "unbase64", "sha3sum")),
                *((name, f"liborchestella_{name}.so", [
                    "liborchestella_sqlfuncs.so", "liborchestella_sqlite.so", "libc.so"])
                  for name in ("sql", "query", "csvsql"))):
            elf = (Path(BIN_DIR) / f"liborchestella_{name}.so").read_bytes()
            self.assertEqual(elf[:6], b"\x7fELF\x02\x01")
            self.assertEqual(struct.unpack_from("<HH", elf, 16), (3, 183))
            entry, offset = struct.unpack_from("<QQ", elf, 24)
            self.assertEqual(entry != 0, name not in {"sqlite", "sqlfuncs", "zlib", "gzstream"})
            stride, count = struct.unpack_from("<HH", elf, 54)
            segments = [struct.unpack_from("<IIQQQQQQ", elf, offset + i * stride) for i in range(count)]
            for segment in segments:
                self.assertNotEqual(segment[0], 3)  # explicit musl launch, never Android PT_INTERP
                if segment[0] == 1:
                    self.assertGreaterEqual(segment[7], 16384)
                    self.assertNotEqual(segment[1] & 3, 3)
            dynamic = next(p for p in segments if p[0] == 2)
            records = list(struct.iter_unpack("<QQ", elf[dynamic[2]:dynamic[2] + dynamic[5]]))
            tags = dict(records)
            self.assertFalse(tags.keys() & {15, 22, 29})  # no RPATH, TEXTREL or RUNPATH
            load = next(p for p in segments if p[0] == 1 and p[3] <= tags[5] < p[3] + p[5])
            table = load[2] + tags[5] - load[3]

            def string(index):
                return elf[table + index:elf.index(b"\0", table + index)].decode()

            self.assertEqual(string(tags[14]), soname)
            self.assertCountEqual([string(value) for tag, value in records if tag == 1], needed)
            if entry and name != "musl":
                self.assertIn(b"restricted-v1\n", elf)
            if name == "sql":
                for notice in (b"www.sqlite.org/copyright.html", b"Public domain", b"Rich Felker",
                               b"SQLite ext/misc", b"base64, shathree, decimal, regexp, series",
                               b"Arm Limited", b"Sun Microsystems", b"Permission is hereby granted",
                               b"zlib 1.3.1", b"Jean-loup Gailly and Mark Adler", b"Altered source versions",
                               b"md4c 0.5.2", b"Martin Mit"):
                    self.assertIn(notice, elf)

        # Verify unmodified upstream CLI ELFs & Wayland client carry real PT_INTERP and 16KB align.
        for name, soname, needed in (
                ("zlibio", "liborchestella_zlibio.so", ["liborchestella_zlib.so", "libc.so"]),
                ("lua54", "liborchestella_lua54.so", ["libc.so"]),
                ("lua54cli", "liborchestella_lua54cli.so", ["liborchestella_lua54.so", "libc.so"]),
                ("minigzip", "liborchestella_minigzip.so", ["liborchestella_zlibio.so", "libc.so"]),
                ("md4c", "liborchestella_md4c.so", ["libc.so"]),
                ("md2html", "liborchestella_md2html.so", ["liborchestella_md4c.so", "libc.so"]),
                ("wlclient", "liborchestella_wlclient.so", ["libc.so"])):
            with self.subTest(upstream=name):
                elf = (Path(BIN_DIR) / f"liborchestella_{name}.so").read_bytes()
                self.assertEqual(elf[:6], b"\x7fELF\x02\x01")
                self.assertEqual(struct.unpack_from("<HH", elf, 16), (3, 183))
                entry, offset = struct.unpack_from("<QQ", elf, 24)
                is_exec = name in {"lua54cli", "minigzip", "md2html", "wlclient"}
                self.assertEqual(entry != 0, is_exec)
                stride, count = struct.unpack_from("<HH", elf, 54)
                segments = [struct.unpack_from("<IIQQQQQQ", elf, offset + i * stride) for i in range(count)]
                interps = [p for p in segments if p[0] == 3]
                if is_exec:
                    self.assertEqual(len(interps), 1)
                    raw_interp = elf[interps[0][2]:interps[0][2] + interps[0][5]]
                    self.assertEqual(raw_interp, b"/lib/ld-musl-aarch64.so.1\0")
                else:
                    self.assertEqual(len(interps), 0)
                for seg in segments:
                    if seg[0] == 1:
                        self.assertGreaterEqual(seg[7], 16384)
                        self.assertNotEqual(seg[1] & 3, 3)
                dynamic = next(p for p in segments if p[0] == 2)
                records = list(struct.iter_unpack("<QQ", elf[dynamic[2]:dynamic[2] + dynamic[5]]))
                tags = dict(records)
                self.assertNotIn(22, tags)  # no TEXTREL
                load = next(p for p in segments if p[0] == 1 and p[3] <= tags[5] < p[3] + p[5])
                table = load[2] + tags[5] - load[3]

                def str_at(index):
                    return elf[table + index:elf.index(b"\0", table + index)].decode()

                self.assertEqual(str_at(tags[14]), soname)
                self.assertCountEqual([str_at(value) for tag, value in records if tag == 1], needed)
                if is_exec:
                    self.assertNotIn(b"restricted-v1\n", elf)

    def test_loaderless_elfs_and_musl_early_loader_relocations(self):
        # Run on any host architecture (not only ARM64 runtime) so unrelocated
        # GOT/PLT entries can never ship inside loaderless ELFs or musl __dls2.
        for name in ("compat", "wc", "lua"):
            with self.subTest(loaderless=name):
                elf = (Path(BIN_DIR) / f"liborchestella_{name}.so").read_bytes()
                self.assertEqual(elf[:6], b"\x7fELF\x02\x01")
                self.assertEqual(struct.unpack_from("<HH", elf, 16), (3, 183))
                entry, offset = struct.unpack_from("<QQ", elf, 24)
                self.assertNotEqual(entry, 0)
                stride, count = struct.unpack_from("<HH", elf, 54)
                segments = [struct.unpack_from("<IIQQQQQQ", elf, offset + i * stride) for i in range(count)]
                for seg in segments:
                    self.assertNotEqual(seg[0], 3)  # no PT_INTERP
                    if seg[0] == 1:
                        self.assertGreaterEqual(seg[7], 16384)
                        self.assertNotEqual(seg[1] & 3, 3)
                    if seg[0] == 2:
                        tags = {tag: val for tag, val in struct.iter_unpack(
                            "<QQ", elf[seg[2]:seg[2] + seg[5]])}
                        self.assertFalse(tags.keys() & {1, 17, 22, 23, 36})
                        if name != "lua":
                            self.assertNotIn(7, tags)  # zero DT_RELA in compat/wc
                            continue
                        self.assertEqual(tags[9], 24)
                        self.assertEqual(tags[8], tags[0x6ffffff9] * 24)
                        load = next(p for p in segments if p[0] == 1 and
                                    p[3] <= tags[7] and tags[7] + tags[8] <= p[3] + p[5])
                        start = load[2] + tags[7] - load[3]
                        for dest, info, _ in struct.iter_unpack("<QQq", elf[start:start + tags[8]]):
                            self.assertEqual(info, 1027)  # R_AARCH64_RELATIVE only
                            self.assertTrue(any(p[0] == 1 and p[1] & 2 and
                                                p[3] <= dest and dest + 8 <= p[3] + p[6] for p in segments))

        # Verify musl self-bootstrap functions avoid PLT calls before reloc_all()
        # and throughout __dls2/__dls3 (-Wl,-Bsymbolic-functions + inline check).
        musl_path = Path(BIN_DIR) / "liborchestella_musl.so"
        musl_elf = musl_path.read_bytes()
        entry, offset = struct.unpack_from("<QQ", musl_elf, 24)
        stride, count = struct.unpack_from("<HH", musl_elf, 54)
        segments = [struct.unpack_from("<IIQQQQQQ", musl_elf, offset + i * stride) for i in range(count)]
        dynamic = next(p for p in segments if p[0] == 2)
        tags = dict(struct.iter_unpack("<QQ", musl_elf[dynamic[2]:dynamic[2] + dynamic[5]]))
        self.assertNotIn(23, tags)  # zero DT_JMPREL under -Bsymbolic-functions
        objdump = shutil.which("aarch64-linux-gnu-objdump") or shutil.which("llvm-objdump")
        if objdump:
            dis = subprocess.check_output([objdump, "-d", str(musl_path)], text=True)
            funcs = {}
            cur = None
            for line in dis.splitlines():
                m = re.match(r"^[0-9a-f]+ <([^>]+)>:$", line)
                if m:
                    cur = m.group(1)
                    funcs[cur] = []
                elif cur:
                    funcs[cur].append(line)
            for fn in ("_dlstart", "_dlstart_c", "__dls2", "kernel_mapped_dso",
                       "decode_dyn", "decode_vec", "reloc_all", "do_relocs",
                       "find_sym", "sysv_lookup", "__dls2b", "__dls3"):
                with self.subTest(musl_fn=fn):
                    plt_calls = [ln for ln in funcs.get(fn, []) if "@plt" in ln]
                    self.assertEqual(plt_calls, [], f"{fn} must not call @plt")

    def test_seccomp_broker_denies_prlimit_and_wayland_allows_memfd_fsize(self):
        src = (Path(__file__).resolve().parents[2] / "app/src/debug/cpp/compat_seccomp.c").read_text(encoding="utf-8")
        broker = src.split("int restrict_broker(void)", 1)[1].split("int check_worker(void)", 1)[0]
        self.assertNotIn("ACCEPT(prlimit64)", broker)
        self.assertNotIn("ACCEPT(readv)", broker)
        self.assertIn("sys(prlimit64, 1, COMPAT_RLIMIT_CORE, 0, 0) != -EPERM", src)
        self.assertIn("sys(prlimit64, 0, COMPAT_RLIMIT_AS, 0, 0) != -EPERM", src)
        elf_cli = src.split("int restrict_elf_cli(void)", 1)[1].split("int restrict_wayland_client(void)", 1)[0]
        self.assertIn("ONLY(readv, 0)", elf_cli)
        self.assertNotIn("ACCEPT(readv)", elf_cli)
        self.assertIn("sys(readv, 3, 0, 0, 0) != -EPERM", elf_cli)
        wl = src.split("int restrict_wayland_client(void)", 1)[1]
        self.assertIn("set_rlimit_cap(COMPAT_RLIMIT_FSIZE, 2ULL * 1024 * 1024)", wl)
        self.assertNotIn("set_rlimit_cap(COMPAT_RLIMIT_FSIZE, 0)", wl)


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
        self.assertTrue(ready.endswith(b"\nseccomp-v1 broker interpreter lua wc"))
        return replies

    def test_worker_has_a_second_kernel_filter_and_no_new_privileges(self):
        def status(pid):
            lines = Path(f"/proc/{pid}/status").read_text().splitlines()
            return {key: int(value) for key, value in (line.split(":", 1) for line in lines)
                    if key in ("NoNewPrivs", "Seccomp", "Seccomp_filters")}

        with subprocess.Popen([self.shell], cwd=self.base, env={}, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE) as child:
            def reply():
                magic, code, cwd_size, size = struct.unpack(">4I", child.stdout.read(16))
                self.assertEqual((magic, code), (0x4f435331, 0))
                self.assertEqual(child.stdout.read(cwd_size), b"/home")
                return child.stdout.read(size)

            try:
                reply()
                child.stdin.write(request(b"id"))
                child.stdin.flush()
                worker = int(reply().split(b"pid=")[1])
                self.assertNotEqual(child.pid, worker)
                broker, interpreter = status(child.pid), status(worker)
                for process in (broker, interpreter):
                    self.assertEqual((process["NoNewPrivs"], process["Seccomp"]), (1, 2))
                if "Seccomp_filters" in broker:
                    self.assertGreater(broker["Seccomp_filters"], status("self")["Seccomp_filters"])
                    self.assertGreater(interpreter["Seccomp_filters"], broker["Seccomp_filters"])
            finally:
                child.kill()
        self.assertEqual(self.session("pwd"), [(0, "/home", b"/home")])

    def test_live_isolation_probes_and_pipeline_can_be_repeated(self):
        commands = ["isolation", "lua -e 'print(42)' | wc -c", "isolation bad", "pwd"]
        checks = self.session(*(commands * 2))
        self.assertEqual(checks[:4], checks[4:])
        self.assertEqual([status for status, _, _ in checks[:4]], [0, 0, 2, 0])
        self.assertIn(b"socket/ioctl denied", checks[0][2])
        self.assertIn(b"openat/execve/PROT_EXEC denied", checks[0][2])
        self.assertEqual(checks[1][2], b"3\n")

    def test_sql_runs_only_the_fixed_dynamic_program_and_restricts_before_input(self):
        loader = self.bin / "liborchestella_musl.so"
        ready = b"restricted-v1\n"
        self.assertEqual(self.run_binary(loader, "sql", data=b"select sqlite_version(),6*7"),
                         ready + b"3.55.0|42\n")
        for invalid in ((), ("--list", "sql"), (str(self.lua),), ("sql", "other")):
            self.assertEqual(self.run_binary(loader, *invalid, rc=122), b"")
        injected = subprocess.run([loader, "sql"], input=b"select 1", cwd=self.base, timeout=10,
                                  env={"LD_PRELOAD": "missing.so"}, capture_output=True)
        self.assertEqual((injected.returncode, injected.stdout), (122, b""))
        self.assertIn(b"SQLite 3.55.0", self.run_binary(loader, "sql", data=b"--license"))
        self.assertIn(b"64 KiB", self.run_binary(loader, "sql", data=b"select hex(zeroblob(65536))", rc=1))
        for sql in (b"attach 'leaked' as x", b"select load_extension('x')", b".shell pwd"):
            self.assertTrue(self.run_binary(loader, "sql", data=sql, rc=1).startswith(ready))
        self.assertFalse((self.base / "leaked").exists())

    def test_tools_self_check_before_reading_and_no_fallback_if_filter_install_is_denied(self):
        import ctypes

        for tool in (self.wc, self.lua):
            self.assertEqual(self.run_binary(tool, "--check-restrictions"), b"restricted-v1\n")

        # Simulate a device that has seccomp already, but rejects adding
        # another layer. Install only in each disposable subprocess.
        class Instruction(ctypes.Structure):
            _fields_ = [("code", ctypes.c_ushort), ("jt", ctypes.c_ubyte),
                        ("jf", ctypes.c_ubyte), ("k", ctypes.c_uint)]

        class Program(ctypes.Structure):
            _fields_ = [("len", ctypes.c_ushort), ("filter", ctypes.POINTER(Instruction))]

        # AArch64 prctl (167), PR_SET_SECCOMP (22), EPERM. All other calls pass.
        instructions = (Instruction * 6)(
            (0x20, 0, 0, 0), (0x15, 0, 3, 167), (0x20, 0, 0, 16),
            (0x15, 0, 1, 22), (0x06, 0, 0, 0x50001), (0x06, 0, 0, 0x7fff0000))
        program = Program(len(instructions), instructions)
        prctl = ctypes.CDLL(None).prctl

        def deny_filter():
            if prctl(38, 1, 0, 0, 0) or prctl(22, 2, ctypes.byref(program), 0, 0):
                os._exit(90)

        for command in ([self.wc], [self.lua, "-e", "print(42)"], [self.shell],
                        [self.bin / "liborchestella_musl.so", "sql"]):
            proc = subprocess.run(command, cwd=self.base, input=request(b"touch leaked"), env={},
                                  stdout=subprocess.PIPE, preexec_fn=deny_filter, timeout=10)
            if command[0] == self.shell:
                self.assertEqual(proc.returncode, 1)
                self.assertEqual(struct.unpack_from(">II", proc.stdout), (0x4f435331, 122))
            else:
                self.assertEqual((proc.returncode, proc.stdout), (122, b""))
        self.assertFalse(self.root.exists())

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

    def test_printf_and_decimal_frequency_reports(self):
        exact = 2 ** 53
        replies = self.session(
            r"printf '%s\n' z a z a z b a a a a a a a a a | sort | uniq -c | sort -nr",
            r"printf '%s\n' 10 -0.03 .012 2.01 -2 2.009 02.010 0.00 other | sort -nu",
            rf"printf '%s\n' {exact + 1} {exact} 0.00001 | sort -n",
            r"printf 'name=%s\t%%\r\n' 'a|b' '%s' '\n'",
            r"printf '%s' keep > file", r"printf '%n' > file", r"printf '\x' > file",
            "printf '" + "x" * 3000 + "%s' " + "x " * 30 + "> file", "cat file",
            editor_request("/tmp/print.sh", b"""printf '%s\\n' "$@" | sort -n"""),
            "sh /tmp/print.sh 100 3 21",
        )
        self.assertEqual([r[0] for r in replies], [0] * 5 + [2, 2, 1, 0, 0, 0])
        self.assertEqual(replies[0][2], b"11 a\n3 z\n1 b\n")
        self.assertEqual(replies[1][2], b"-2\n-0.03\n0.00\n.012\n2.009\n2.01\n10\n")
        self.assertEqual(replies[2][2], f"0.00001\n{exact}\n{exact + 1}\n".encode())
        self.assertEqual(replies[3][2], b"name=a|b\t%\r\nname=%s\t%\r\nname=\\n\t%\r\n")
        self.assertEqual(replies[8][2], b"keep")
        self.assertEqual(replies[-1][2], b"3\n21\n100\n")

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

    def test_script_builds_a_report_with_loops_variables_and_file_tests(self):
        report = b"""#!/bin/sh
# One result per input file. A missing file is a handled condition.
out=reports
mkdir -p "$out"
echo "$# inputs" > "$out/log"
for file in "$@"; do
    if [ -f "$file" ]; then
        grep -i ok "$file" | cut -d, -f2 | sort -u >> "${out}/items"
    else
        echo "missing: $file" >> "$out/log"
    fi
done
cd "$out"
if test -n "$1"; then echo "$PWD"; fi
cat log
sort items | uniq -c
wc -l items
"""
        results = self.session(
            editor_request("/tmp/report.sh", report.replace(b"\n", b"\r\n")),
            "echo ok,abc > 'day 1'", "echo OK,abc >> 'day 1'", "echo OK,xyz > d2",
            "echo ok,abc >> d2", "sh /tmp/report.sh 'day 1' absent d2 > summary", "pwd",
            "cat summary", "cat reports/items",
        )
        self.assertEqual([r[0] for r in results], [0] * len(results), results)
        self.assertEqual(results[-3][2], b"/home")
        self.assertEqual(results[-2][2], results[-3][2] + b"/reports\n3 inputs\nmissing: absent\n2 abc\n1 xyz\n3\n")
        self.assertEqual(results[-1][2], b"abc\nabc\nxyz\n")
        self.assertEqual(self.session("cat summary")[0][2], results[-2][2])

    def test_script_arguments_are_data_and_state_does_not_leak(self):
        script = (b"tag=$1; echo \"$tag\"; echo '$1; | > # $HOME'; echo \"$0 $2 $#\"; "
                  b"for a in x y; do for b in 1 2; do echo \"${a}$b\"; done; done; "
                  b"cd /tmp; echo \"$HOME $PWD\"; exit 7; echo unreachable")
        replies = self.session(
            editor_request("/tmp/args.sh", script),
            "sh /tmp/args.sh 'ok; cd / | wc > file' test",
            editor_request("/tmp/args.sh", b'echo "$tag"; echo "$PWD"'),
            "sh /tmp/args.sh", "ls", "pwd",
        )
        self.assertEqual([r[0] for r in replies], [0, 7, 0, 0, 0, 0], replies)
        self.assertEqual(replies[1][2], b"ok; cd / | wc > file\n$1; | > # $HOME\n/tmp/args.sh test 2\n"
                                         b"x1\nx2\ny1\ny2\n/home /tmp\n")
        self.assertEqual(replies[3][2], b"\n/home\n")
        self.assertEqual(replies[4][2], b"")
        self.assertTrue(all(r[1] == "/home" for r in replies))

    def test_script_rejects_host_shell_recursion_bad_structure_and_excess_work(self):
        bad = [
            (b"/system/bin/sh -c id", 127), (b"sh /tmp/t.sh", 2), (b"vkview", 127),
            (b"echo $(id)", 2), (b"echo \x60id\x60", 2), (b"echo bad\0echo hidden", 2),
            (b"$1 /tmp/t.sh", 2), (b"echo change > protected; for x in a; do echo $x", 2),
            (b"if [ -f protected ]; then echo missing", 2), (b"cat /../host", 1),
            (b"echo 'x' > /etc/os-release", 1), (b"echo ok | sh /tmp/t.sh", 2),
            (b"cd /tmp\nmissing\necho bad > /tmp/changed", 127),
            (b"v=" + b"a" * 2048 + b"; echo $v$v", 1),
            (b"for a in 1 2 3 4 5 6 7 8 9; do for b in 1 2 3 4 5 6 7 8 9; do "
             b"for c in 1 2 3 4; do echo $a$b$c; done; done; done", 124),
        ]
        commands = ["echo keep > protected", "sh -c id", "sh /etc/os-release"]
        for source, _ in bad:
            commands.extend([editor_request("/tmp/t.sh", source), "sh /tmp/t.sh rm > protected"])
        replies = self.session(*commands, "cat protected", "pwd")
        self.assertEqual([r[0] for r in replies[:3]], [0, 2, 1])
        self.assertEqual([r[0] for r in replies[4:-2:2]], [code for _, code in bad], replies)
        self.assertIn(b"sh: line 2", replies[4 + 12 * 2][2])
        self.assertEqual(replies[-2], (0, "/home", b"keep\n"))
        self.assertEqual(replies[-1], (0, "/home", b"/home"))
        self.assertFalse((self.root / "tmp" / "changed").exists())

    def test_script_expansion_limits_preserve_files_and_command_boundaries(self):
        replies = self.session(
            "echo keep > file",
            editor_request("/tmp/a.sh", b'echo ' + b'"$@" ' * 20 + b'> file'),
            "sh /tmp/a.sh " + "x" * 3500, "cat file", "pwd | wc -l",
            editor_request("/tmp/a.sh", b"pwd > where; cat where; echo step; missing"),
            "sh /tmp/a.sh", "mkdir project", "cd project",
            editor_request("/tmp/a.sh", b"mkdir nested; rmdir nested; cd ..; rmdir project"),
            "sh /tmp/a.sh", "ls",
        )
        self.assertEqual([r[0] for r in replies], [0, 0, 1, 0, 0, 0, 127, 0, 0, 0, 1, 0])
        self.assertEqual(replies[3][2], b"keep\n")
        self.assertEqual(replies[4][2], b"1\n")
        self.assertTrue(replies[6][2].startswith(b"/home\nstep\nCommand not found"))
        self.assertEqual(replies[-1], (0, replies[7][1] + "/project", b""))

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
            "touch original/bad/..", "echo bad >> original/.", "touch absent/",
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
        self.assertFalse((home / "absent").exists())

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
        for available in (None, self.wc):
            if available:
                (self.base / available.name).symlink_to(available)
            raw = self.run_binary(alias, data=request(b"touch leaked"), rc=1)
            self.assertEqual(struct.unpack_from(">II", raw), (0x4f435331, 122))
            self.assertFalse(self.root.exists())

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
