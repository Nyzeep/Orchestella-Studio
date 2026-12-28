# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit tests for proot_compliance.py and proot_compliance_manifest.json. Zero device, zero network."""
from __future__ import annotations

import hashlib
import io
import json
import os
import struct
import tarfile
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

import proot_compliance as pc

HERE = Path(__file__).resolve().parent


def _synthetic_elf(*, p_align: int = 65536, relro: bool = True, stack_exec: bool = False, needed: int = 0) -> bytes:
    ph_count = 3 + (1 if relro else 0) + (1 if needed else 0)
    ehdr_size = 64
    phent_size = 56
    phoff = ehdr_size
    dyn_off = phoff + ph_count * phent_size
    dyn_entries = [
        (pc.DT_FLAGS, pc.DF_BIND_NOW),
        (pc.DT_FLAGS_1, pc.DF_1_NOW | pc.DF_1_PIE),
    ]
    for _ in range(needed):
        dyn_entries.append((pc.DT_NEEDED, 0))
    dyn_entries.append((pc.DT_NULL, 0))
    dyn_bytes = b"".join(struct.pack("<qQ", t, v) for t, v in dyn_entries)

    ehdr = bytearray(ehdr_size)
    ehdr[0:4] = pc.ELF_MAGIC
    ehdr[4] = pc.ELFCLASS64
    ehdr[5] = pc.ELFDATA2LSB
    struct.pack_into("<HH", ehdr, 16, pc.ET_DYN, pc.EM_AARCH64)
    struct.pack_into("<Q", ehdr, 32, phoff)
    struct.pack_into("<HHHHH", ehdr, 54, phent_size, ph_count, 64, 0, 0)

    phdrs = [
        struct.pack("<IIQQQQQQ", pc.PT_LOAD, 0x5, 0, 0, 0, 0x200, 0x200, p_align),
        struct.pack("<IIQQQQQQ", pc.PT_DYNAMIC, 0x6, dyn_off, dyn_off, dyn_off, len(dyn_bytes), len(dyn_bytes), 8),
        struct.pack("<IIQQQQQQ", pc.PT_GNU_STACK, 0x7 if stack_exec else 0x6, 0, 0, 0, 0, 0, 16),
    ]
    if relro:
        phdrs.append(struct.pack("<IIQQQQQQ", pc.PT_GNU_RELRO, 0x4, dyn_off, dyn_off, dyn_off, len(dyn_bytes), len(dyn_bytes), 1))
    if needed:
        phdrs.append(struct.pack("<IIQQQQQQ", pc.PT_INTERP, 0x4, 0, 0, 0, 0, 0, 1))
    return bytes(ehdr) + b"".join(phdrs) + dyn_bytes


class ProotComplianceTest(unittest.TestCase):
    def setUp(self) -> None:
        self.manifest = pc.load_manifest()

    def test_dynamic_soname_and_recipes_never_prove_static_runtime_members(self):
        recipes = {"main/musl/APKBUILD": b"pkgver=1.2.5\npkgrel=21\n",
                   "main/gcc/APKBUILD": b"pkgver=15.2.0\npkgrel=2\n"}
        log = ("cc -o loader/loader loader.o -static -nostdlib\n"
               "cc -o proot loader/loader-wrapped.o -static -ltalloc\n"
               ">>> proot-static*: Create proot-static-5.4.0-r2.apk\n"
               ">>> proot*: Tracing dependencies...\nso:libc.musl-aarch64.so.1\n"
               ">>> proot*: Create proot-5.4.0-r2.apk\n")
        facts = pc.runtime_mapping(recipes, log)
        self.assertFalse(facts["build_root_verified"])
        self.assertEqual(facts["release_gate"], "RELEASE_BLOCKED")
        for row in facts["candidates"].values():
            self.assertIsNone(row["installed_revision"])
            self.assertIsNone(row["linked_members"])
        for changed in ("-nostdlib", "-ltalloc", "loader/loader-wrapped.o", "proot*: Tracing"):
            with self.assertRaises(ValueError):
                pc.runtime_mapping(recipes, log.replace(changed, ""))
        with self.assertRaises(ValueError):
            pc.runtime_mapping(recipes, log + log)
        recipes["main/gcc/APKBUILD"] += b"pkgrel=3\n"
        with self.assertRaises(ValueError):
            pc.runtime_mapping(recipes, log)

    def test_manifest_matches_tools_lock_and_stays_release_blocked(self) -> None:
        lock = json.loads((HERE / "tools.lock.json").read_text(encoding="utf-8"))["artifacts"]["proot-static"]
        pkg = self.manifest["pinned_package"]
        self.assertEqual(pkg["sha256"], lock["sha256"])
        self.assertEqual(pkg["bytes"], lock["bytes"])
        self.assertEqual(pkg["url"], lock["url"])
        self.assertEqual(pkg["member"], lock["member"])
        self.assertEqual(pkg["datahash"], pkg["gzip_streams"][2]["sha256"])
        self.assertEqual(self.manifest["release_gate"], "RELEASE_BLOCKED")
        self.assertTrue(pkg["signature"]["verified_against_keyring"])
        self.assertGreaterEqual(len(self.manifest["release_blockers"]), 5)
        self.assertEqual(len(self.manifest["archives"]), 8)
        for item in self.manifest["archives"]:
            self.assertRegex(item["sha256"], "^[a-f0-9]{64}$")

    def test_plan_resolves_exact_upstream_urls_and_alpine_key_id(self) -> None:
        plan = pc.emit_plan(self.manifest, "./archive")
        self.assertIn("https://codeload.github.com/proot-me/proot/tar.gz/refs/tags/v5.4.0", plan)
        self.assertIn("a9e2a2dc46f377eb25884f7fea9834492de7f518", plan)
        self.assertIn("616ae350.rsa.pub", plan)
        self.assertIn("https://alpinelinux.org/keys/", plan)
        self.assertIn("RELEASE_BLOCKED", plan)

    def test_sbom_keeps_unconfirmed_versions_honest(self) -> None:
        sbom = pc.emit_sbom(self.manifest)
        self.assertEqual(sbom["spdxVersion"], "SPDX-2.3")
        self.assertIn("RELEASE_BLOCKED", sbom["comment"])
        by_name = {p["name"]: p for p in sbom["packages"]}
        self.assertEqual(by_name["proot-static"]["versionInfo"], "5.4.0-r2")
        self.assertEqual(by_name["talloc-static"]["versionInfo"], "2.4.3-r0")
        self.assertEqual(by_name["uthash-dev"]["versionInfo"], "2.3.0-r0")
        for name in ("musl", "libgcc"):
            self.assertNotIn("versionInfo", by_name[name])
            self.assertEqual(by_name[name]["licenseDeclared"], "NOASSERTION")
        ids = {p["SPDXID"] for p in sbom["packages"]}
        self.assertEqual(ids, {r["relatedSpdxElement"] for r in sbom["relationships"]})

    def test_status_exits_nonzero_while_blocked(self) -> None:
        self.assertEqual(pc.main(["status"]), 2)

    def assert_invalid_inventory(self, manifest):
        # Run before reading any file. A missing cache must not hide a schema failure.
        apk = Path(os.environ.get("PROOT_QA_APK", HERE / "cache/proot-static.apk"))
        for result in (pc.verify_apk(apk, manifest), pc.verify_archive(apk, HERE, manifest)):
            self.assertFalse(result["ok"])
            self.assertEqual(result["release_gate"], "RELEASE_BLOCKED")
            self.assertEqual(result["errors"], ["invalid QA inventory"])
        with self.assertRaisesRegex(ValueError, "invalid QA inventory"):
            pc.emit_sbom(manifest)
        with self.assertRaisesRegex(ValueError, "invalid QA inventory"):
            pc.qa_notice(HERE, manifest)

    def test_each_binary_and_component_must_appear_exactly_once(self):
        for field in ("extracted_binaries", "components"):
            entries = self.manifest[field]
            for invalid in ([], None, [{}], entries + [{}]):
                with self.subTest(field=field, invalid=invalid):
                    self.assert_invalid_inventory({**self.manifest, field: invalid})
            incomplete = self.manifest.copy()
            del incomplete[field]
            self.assert_invalid_inventory(incomplete)
            for index, entry in enumerate(entries):
                rest = entries[:index] + entries[index + 1:]
                for invalid in (rest, entries + [entry], rest + [rest[0]]):
                    with self.subTest(field=field, index=index, length=len(invalid)):
                        self.assert_invalid_inventory({**self.manifest, field: invalid})

    def test_component_identity_and_embedded_loader_cannot_be_reassigned(self):
        for field, index, key, value in (
            ("extracted_binaries", 0, "apk_lib_name", "libother.so"),
            ("extracted_binaries", 0, "source_member", "usr/bin/other"),
            ("extracted_binaries", 1, "slice_offset", 0),
            ("components", 1, "source", "proot"),
            ("components", 0, "name", "libgcc"),
            ("components", 3, "version", "unverified"),
            ("components", 4, "license", "MIT"),
        ):
            changed = pc.load_manifest()
            changed[field][index][key] = value
            with self.subTest(field=field, key=key):
                self.assert_invalid_inventory(changed)
        for field in ("extracted_binaries", "components"):
            self.manifest[field].reverse()
        sbom = pc.emit_sbom(self.manifest)
        ids = {p["SPDXID"] for p in sbom["packages"]}
        self.assertEqual(len(ids), 5)
        self.assertTrue(all(r["spdxElementId"] in ids | {"SPDXRef-DOCUMENT"} and
                            r["relatedSpdxElement"] in ids for r in sbom["relationships"]))

    def test_incomplete_manifest_cli_does_not_publish_a_partial_sbom(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "invalid.json"
            path.write_text(json.dumps({**self.manifest, "components": []}), encoding="utf-8")
            with patch("sys.stdout", new_callable=io.StringIO) as out, \
                    patch("sys.stderr", new_callable=io.StringIO) as err:
                self.assertEqual(pc.main(["--manifest", str(path), "sbom"]), 1)
                self.assertEqual(out.getvalue(), "")
                self.assertIn("RELEASE_BLOCKED", err.getvalue())

    def test_missing_or_swapped_recipe_is_rejected_before_checking_any_archive(self):
        for item in self.manifest["archives"]:
            if "recipe" not in item:
                continue
            for recipe in (None, "community/other"):
                changed = pc.load_manifest()
                entry = next(a for a in changed["archives"] if a["id"] == item["id"])
                if recipe is None:
                    del entry["recipe"]
                else:
                    entry["recipe"] = recipe
                with patch.object(pc, "verify_apk", return_value={"ok": True, "errors": []}):
                    result = pc.verify_archive(Path("unused"), Path("absent"), changed)
                self.assertFalse(result["ok"])
                self.assertIn("invalid source recipe mapping", result["errors"])

    def test_exact_patch_names_and_bytes_are_required(self):
        names = ("clone3", "fix-basename", "gcc15", "loongarch64", "riscv64", "tests-musl-compat")
        patches = {n + ".patch": n.encode() for n in names}
        sums = {n: hashlib.sha512(data).hexdigest() for n, data in patches.items()}
        self.assertEqual(pc.verify_patches(sums, patches), sorted(patches))
        for name in patches:
            for replacement in ({}, {"other.patch": patches[name]}, {name: b"changed"}):
                bad = {k: v for k, v in patches.items() if k != name} | replacement
                with self.subTest(name=name), self.assertRaises(ValueError):
                    pc.verify_patches(sums, bad)
        with self.assertRaises(ValueError):
            pc.verify_patches({n: v for n, v in sums.items() if n != "gcc15.patch"}, patches)
        with self.assertRaises(ValueError):
            pc.verify_patches(sums | {"extra.patch": "0" * 128}, patches)

    def test_elf_parser_accepts_16k_static_pie_and_rejects_bad_binaries(self) -> None:
        expected = {
            "elf_type": "ET_DYN",
            "machine": "EM_AARCH64",
            "pt_load_count": 1,
            "min_pt_load_align": 16384,
            "has_pt_interp": False,
            "dt_needed": [],
            "has_gnu_relro": True,
            "gnu_stack_executable": False,
            "dynamic_flags": ["BIND_NOW", "NOW", "PIE"],
        }
        good = pc.inspect_elf64_le(_synthetic_elf())
        self.assertEqual(pc.verify_binary_security("good", good, expected), [])

        low_align = pc.inspect_elf64_le(_synthetic_elf(p_align=4096))
        self.assertTrue(any("min_pt_load_align" in e for e in pc.verify_binary_security("low", low_align, expected)))

        no_relro = pc.inspect_elf64_le(_synthetic_elf(relro=False))
        self.assertTrue(any("RELRO" in e for e in pc.verify_binary_security("norelro", no_relro, expected)))

        exec_stack = pc.inspect_elf64_le(_synthetic_elf(stack_exec=True))
        self.assertTrue(any("GNU_STACK" in e for e in pc.verify_binary_security("execstk", exec_stack, expected)))

        dyn_needed = pc.inspect_elf64_le(_synthetic_elf(needed=1))
        errs = pc.verify_binary_security("dyn", dyn_needed, expected)
        self.assertTrue(any("dt_needed_count" in e for e in errs))
        self.assertTrue(any("has_pt_interp" in e for e in errs))

    def test_missing_signature_member_and_truncated_or_invalid_apks_are_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "broken.apk"
            with tarfile.open(path, "w:gz") as tf:
                for name in (".PKGINFO", self.manifest["pinned_package"]["member"]):
                    tf.addfile(tarfile.TarInfo(name), io.BytesIO())
            result = pc.verify_apk(path, self.manifest)
            self.assertFalse(result["ok"])
            self.assertTrue(any("missing APK member: .SIGN" in e for e in result["errors"]))
            for data in (path.read_bytes()[:-3], b"not gzip", b""):
                path.write_bytes(data)
                self.assertEqual(pc.verify_apk(path, self.manifest)["release_gate"], "RELEASE_BLOCKED")

    def test_verify_apk_rejects_tampered_bytes_and_validates_cached_apk_if_present(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            bad = Path(td) / "tampered.apk"
            buf = io.BytesIO()
            with tarfile.open(fileobj=buf, mode="w:gz") as tf:
                payload = b"pkgname = proot-static\n"
                info = tarfile.TarInfo(".PKGINFO")
                info.size = len(payload)
                tf.addfile(info, io.BytesIO(payload))
            bad.write_bytes(buf.getvalue())
            res = pc.verify_apk(bad, self.manifest)
            self.assertFalse(res["ok"])
            self.assertEqual(res["release_gate"], "RELEASE_BLOCKED")
            self.assertTrue(any("apk bytes" in e or "apk sha256" in e for e in res["errors"]))

        cached = Path(os.environ.get("PROOT_QA_APK", HERE / "cache/proot-static.apk"))
        if cached.is_file():
            res = pc.verify_apk(cached, self.manifest)
            self.assertTrue(res["ok"], res["errors"])
            self.assertTrue(res["datahash_verified"])
            self.assertEqual(res["apk_sha256"], hashlib.sha256(cached.read_bytes()).hexdigest())
            self.assertEqual(res["binaries"]["libproot.so"]["min_pt_load_align"], 65536)
            self.assertEqual(res["binaries"]["libloader.so"]["min_pt_load_align"], 65536)
            with tempfile.TemporaryDirectory() as td:
                result = pc.verify_archive(cached, Path(td), self.manifest)
                self.assertFalse(result["ok"])
                self.assertFalse(result["signature_verified"])
            if os.environ.get("PROOT_QA_ARCHIVE"):
                folder = Path(os.environ["PROOT_QA_ARCHIVE"])
                result = pc.verify_archive(cached, folder, self.manifest)
                self.assertTrue(result["ok"], result["errors"])
                self.assertTrue(result["signature_verified"])
                self.assertEqual(len(result["patches_verified"]), 6)
                self.assertIn(b"GNU LESSER GENERAL PUBLIC LICENSE", pc.qa_notice(folder, self.manifest))
                self.manifest["archives"][2]["sha256"] = "0" * 64
                self.assertFalse(pc.verify_archive(cached, folder, self.manifest)["ok"])
            self.assertEqual(res["binaries"]["libproot.so"]["gnu_build_id_sha1"], "e1e25d5798098f7fd346b0e37a630cd4512a291f")


if __name__ == "__main__":
    unittest.main()
