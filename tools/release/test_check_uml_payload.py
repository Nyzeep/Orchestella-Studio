#!/usr/bin/env python3
"""Unit tests for check_uml_payload.py: the single-package UML gate's contract.

The gate was rewritten for the 2026-11-14 single-package round: two accounting
manifests (fast profile + net helper), the --fullpkg single-package smoke
(UML four libraries + embedded rootfs tar + pVM compiler manifest pins + QEMU
manifest + NOTICE.UML), and the both-manifests hard requirement in
--require-payload/--fullpkg modes. W1-04 (R-08, 2026-11-22) extends the
--fullpkg smoke with the NOTICE.UML <-> APK reconciliation: the packaged
notice's declared UML-lane entries (the libuml_* native libraries and the
Alpine rootfs tar) must all be really shipped, and every shipped
lib/<abi>/libuml_* entry must be declared — fail-closed in both directions.
This file pins that contract case by case
for CI (tools/release unittest discover); it mirrors
tools/release/test_check_runtime_payload.py's paradigm — synthetic zip-as-APK
fixtures built in a temporary directory, no binary fixtures, no network. The
gate itself also carries an end-to-end `--selftest` for standalone use on the
packaging machine; the two must stay aligned (this file cites the selftest
case names it mirrors).
"""

from __future__ import annotations

import contextlib
import hashlib
import io
import json
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_uml_payload as gate  # noqa: E402

FAST_MANIFEST = gate.FAST_MANIFEST_ENTRY
NET_MANIFEST = gate.NET_HELPER_MANIFEST_ENTRY
PVM_MANIFEST = gate.PVM_MANIFEST_ENTRY
QEMU_MANIFEST = gate.QEMU_MANIFEST_ENTRY
LIB = gate.LIB_DIR
KERNEL_ENTRY = LIB + "libuml_kernel.so"
STUB_ENTRY = LIB + "libuml_stub.so"
NET_ENTRY = LIB + "libuml_net.so"
PASST_ENTRY = LIB + "libuml_passt.so"
ROOTFS_ENTRY = gate.FULLPKG_ROOTFS_TAR
QEMU_LIB_ENTRY = LIB + "libdroidlayer_qemu.so"
NOTICE_UML_ENTRY = "assets/NOTICE.UML"
UML_BUILD_INPUTS_ENTRY = "assets/UML-BUILD-INPUTS"
UML_GPL_SOURCES_ENTRY = "assets/UML-GPL-SOURCES.md"
# The verified packaging path of the notice is `assets/NOTICE.UML` (AGP ships
# app/src/main/assets/** at assets/**; the gate itself requires that entry),
# so the fullpkg fixture carries the repo asset's real bytes: the fixture APK
# and the real packaging then agree by construction, and a NOTICE.UML edit
# that drifts from the payload fails here instead of at release time.
REPO_ROOT = Path(__file__).resolve().parents[2]
NOTICE_UML_ASSET = REPO_ROOT / "app" / "src" / "main" / "assets" / "NOTICE.UML"
UML_BUILD_INPUTS_ASSET = REPO_ROOT / "app" / "src" / "main" / "assets" / "UML-BUILD-INPUTS"
UML_GPL_SOURCES_ASSET = REPO_ROOT / "app" / "src" / "main" / "assets" / "UML-GPL-SOURCES.md"
CLOSED_NOTICE_UML = (
    "NOTICE — UML engine components shipped in this application\n"
    f"the pinned fast-profile kernel pair ({KERNEL_ENTRY} and {STUB_ENTRY}), "
    f"the umnet/passt network helper pair ({NET_ENTRY} and {PASST_ENTRY}) "
    f"and the Alpine minirootfs baseline tar ({ROOTFS_ENTRY}).\n"
    "liborchestella_uml_pty.so is GPL-3.0-or-later.\n"
).encode("utf-8")


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class ParseManifestTest(unittest.TestCase):
    def test_reads_packaged_names_and_ignores_blank_and_comment_lines(self) -> None:
        text = (
            "# uml-fast-profile-v1\n"
            f"{_sha(b'kernel')}  libuml_kernel.so\n"
            f"{_sha(b'stub')}  libuml_stub.so\n"
            "\n"
        )
        digests, problems = gate.parse_manifest(text, FAST_MANIFEST)
        self.assertEqual([], problems)
        self.assertEqual(_sha(b"kernel"), digests["libuml_kernel.so"])
        self.assertEqual(_sha(b"stub"), digests["libuml_stub.so"])

    def test_unparsable_lines_are_findings_not_noise(self) -> None:
        digests, problems = gate.parse_manifest(
            "deadbeef  libuml_kernel.so\n", FAST_MANIFEST)
        self.assertEqual({}, digests)
        self.assertEqual(1, len(problems))
        self.assertIn("unparsable manifest line", problems[0].reason)
        self.assertEqual(FAST_MANIFEST, problems[0].entry)

    def test_duplicate_name_with_conflicting_digest_is_a_finding(self) -> None:
        text = (
            f"{_sha(b'a')}  libuml_net.so\n"
            f"{_sha(b'b')}  libuml_net.so\n"
        )
        digests, problems = gate.parse_manifest(text, NET_MANIFEST)
        self.assertEqual(_sha(b"b"), digests["libuml_net.so"])
        self.assertEqual(1, len(problems))
        self.assertIn("twice with different digests", problems[0].reason)


class ApkEntryMappingTest(unittest.TestCase):
    def test_native_libraries_map_under_lib_arm64(self) -> None:
        self.assertEqual(KERNEL_ENTRY, gate.apk_entry_for("libuml_kernel.so"))
        self.assertEqual(STUB_ENTRY, gate.apk_entry_for("libuml_stub.so"))
        self.assertEqual(NET_ENTRY, gate.apk_entry_for("libuml_net.so"))

    def test_other_accounted_artifacts_map_to_the_apk_root(self) -> None:
        # The java-resource-at-the-root precedent (initramfs.cpio.gz in the QEMU gate).
        self.assertEqual(ROOTFS_ENTRY, gate.apk_entry_for(ROOTFS_ENTRY))


class CheckApkTest(unittest.TestCase):
    """The two-manifest contract: auto/require/fullpkg modes."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.kernel = b"uml-kernel-bytes"
        self.stub = b"uml-stub-bytes"
        self.rootfs = b"rootfs-tar-bytes"
        self.umnet = b"umnet-bytes"
        self.passt = b"passt-bytes"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _apk(self, entries: dict[str, bytes]) -> Path:
        apk = self.root / "app-release.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            for name, payload in entries.items():
                archive.writestr(name, payload)
        return apk

    def _fast_manifest(self, with_rootfs: bool = True) -> bytes:
        lines = [
            f"{_sha(self.kernel)}  libuml_kernel.so",
            f"{_sha(self.stub)}  libuml_stub.so",
        ]
        if with_rootfs:
            lines.append(f"{_sha(self.rootfs)}  {ROOTFS_ENTRY}")
        return ("".join(line + "\n" for line in lines)).encode("utf-8")

    def _net_manifest(self) -> bytes:
        return (
            f"{_sha(self.umnet)}  libuml_net.so\n"
            f"{_sha(self.passt)}  libuml_passt.so\n"
        ).encode("utf-8")

    def _full_entries(self) -> dict[str, bytes]:
        """Both manifests, everything accounted and byte-consistent."""
        return {
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            ROOTFS_ENTRY: self.rootfs,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(),
            NET_MANIFEST: self._net_manifest(),
        }

    # --- auto mode ------------------------------------------------------------

    def test_full_payload_passes_and_lists_every_verified_entry(self) -> None:
        result = gate.check_apk(self._apk(self._full_entries()), False, False)
        self.assertEqual("ok", result.status)
        self.assertEqual([], result.problems)
        self.assertEqual(
            {KERNEL_ENTRY, STUB_ENTRY, ROOTFS_ENTRY, NET_ENTRY, PASST_ENTRY},
            {item.entry for item in result.verified},
        )

    def test_fast_only_in_auto_mode_verifies_what_exists(self) -> None:
        # A half-staged package in AUTO mode verifies the manifest that IS
        # present (the review's both-manifests rule is a require/fullpkg-mode
        # discipline; auto mode stays the honest partial verifier).
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            FAST_MANIFEST: self._fast_manifest(with_rootfs=False),
        }), False, False)
        self.assertEqual("ok", result.status)
        self.assertEqual({KERNEL_ENTRY, STUB_ENTRY},
                         {item.entry for item in result.verified})

    def test_digest_mismatch_fails_with_both_sides_of_the_diff(self) -> None:
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: b"not-the-staged-kernel",
            STUB_ENTRY: self.stub,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(with_rootfs=False),
            NET_MANIFEST: self._net_manifest(),
        }), False, False)
        self.assertEqual("fail", result.status)
        self.assertEqual(1, len(result.problems))
        self.assertEqual(KERNEL_ENTRY, result.problems[0].entry)
        self.assertIn("!=", result.problems[0].reason)

    def test_net_helper_digest_mismatch_fails(self) -> None:
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            NET_ENTRY: b"swapped-passt-bytes",
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(with_rootfs=False),
            NET_MANIFEST: self._net_manifest(),
        }), False, False)
        self.assertEqual("fail", result.status)
        self.assertEqual(NET_ENTRY, result.problems[0].entry)

    def test_accounted_but_missing_entry_fails(self) -> None:
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(with_rootfs=False),
            NET_MANIFEST: self._net_manifest(),
        }), False, False)
        self.assertEqual("fail", result.status)
        self.assertEqual(STUB_ENTRY, result.problems[0].entry)
        self.assertIn("missing from the APK", result.problems[0].reason)

    def test_incomplete_manifest_is_a_finding(self) -> None:
        # stageUmlFastProfile always stages both libraries; a manifest without
        # the kernel line means the accounting itself drifted.
        incomplete = f"{_sha(self.stub)}  libuml_stub.so\n".encode("utf-8")
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: incomplete,
            NET_MANIFEST: self._net_manifest(),
        }), False, False)
        self.assertEqual("fail", result.status)
        self.assertTrue(any("libuml_kernel.so" in p.entry for p in result.problems))

    # --- skip (the honest-degradation shape) -----------------------------------

    def test_both_manifests_missing_skips_in_auto_mode(self) -> None:
        result = gate.check_apk(self._apk({KERNEL_ENTRY: b"unrelated"}), False, False)
        self.assertEqual("skip", result.status)
        self.assertIn("MISSING_ASSET", result.reason)

    # --- the both-manifests hard rule (require / fullpkg) -----------------------

    def test_missing_manifest_fails_in_require_mode(self) -> None:
        result = gate.check_apk(self._apk({KERNEL_ENTRY: b"unrelated"}), True, False)
        self.assertEqual("fail", result.status)
        self.assertIn("--require-payload", result.problems[0].reason)
        self.assertIn(FAST_MANIFEST, result.problems[0].reason)
        self.assertIn(NET_MANIFEST, result.problems[0].reason)

    def test_fast_only_manifest_fails_in_require_mode(self) -> None:
        # Review fix: a half-staged package must not slip out the door — the
        # net helper missing means SPAWN_FAILED (named detail) at runtime.
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            FAST_MANIFEST: self._fast_manifest(with_rootfs=False),
        }), True, False)
        self.assertEqual("fail", result.status)
        self.assertIn(NET_MANIFEST, result.problems[0].reason)

    def test_net_only_manifest_fails_in_require_mode(self) -> None:
        # ...and the kernel-less net-helper-only package cannot launch at all.
        result = gate.check_apk(self._apk({
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            NET_MANIFEST: self._net_manifest(),
        }), True, False)
        self.assertEqual("fail", result.status)
        self.assertIn(FAST_MANIFEST, result.problems[0].reason)

    def test_fast_only_manifest_fails_in_fullpkg_mode_too(self) -> None:
        result = gate.check_apk(self._apk({
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            FAST_MANIFEST: self._fast_manifest(),
        }), False, True)
        self.assertEqual("fail", result.status)
        self.assertIn(NET_MANIFEST, result.problems[0].reason)


class FullpkgSmokeTest(unittest.TestCase):
    """--fullpkg: the single-package completeness smoke.

    15 digest-verified entries plus, since W1-04 (R-08, 2026-11-22), the
    NOTICE.UML <-> shipped-entries declaration reconciliation (presence-level:
    the notice pins no digests, so it contributes problems, not Verified).
    """

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.kernel = b"uml-kernel-bytes"
        self.stub = b"uml-stub-bytes"
        self.rootfs = b"rootfs-tar-bytes"
        self.umnet = b"umnet-bytes"
        self.passt = b"passt-bytes"
        self.llvm = b"llvm-bytes" * 100
        self.cppshared = b"cpp-shared-bytes"
        self.clang = b"clang-bytes" * 100
        self.payload = b"fastlane-payload-bytes"
        self.compiler = b"pvm-compiler-payload-bytes"
        self.qemu_lib = b"qemu-lib-bytes" * 100

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _apk(self, entries: dict[str, bytes]) -> Path:
        apk = self.root / "fullpkg.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            for name, payload in entries.items():
                archive.writestr(name, payload)
        return apk

    def _pvm_manifest(self, llvm_sha: str | None = None) -> bytes:
        return json.dumps({
            "schema": 1,
            "engine": "clang",
            "payload_binary": "libpvm_compiler_payload.so",
            "libs": [
                {"name": "libLLVM.so", "size": len(self.llvm),
                 "sha256": llvm_sha or _sha(self.llvm)},
                {"name": "libc++_shared.so", "size": len(self.cppshared),
                 "sha256": _sha(self.cppshared)},
                {"name": "libclang-cpp.so", "size": len(self.clang),
                 "sha256": _sha(self.clang)},
            ],
        }).encode("utf-8")

    def _qemu_manifest(self) -> bytes:
        image, initramfs = b"qemu-image-bytes", b"qemu-initramfs-bytes"
        build_inputs, gpl_sources = b"qemu-build-inputs", b"qemu-gpl-sources"
        license_gpl, notice = b"qemu-license", b"qemu-notice"
        return "".join([
            f"{_sha(image)}  Image\n",
            f"{_sha(initramfs)}  initramfs.cpio.gz\n",
            f"{_sha(build_inputs)}  QEMU-BUILD-INPUTS\n",
            f"{_sha(gpl_sources)}  QEMU-GPL-SOURCES.md\n",
            f"{_sha(license_gpl)}  LICENSE.GPL-2.0\n",
            f"{_sha(notice)}  NOTICE.QEMU\n",
            f"{_sha(self.qemu_lib)}  lib/arm64-v8a/libdroidlayer_qemu.so\n",
        ]).encode("utf-8")

    def _fullpkg_entries(self) -> dict[str, bytes]:
        fast = "".join([
            f"{_sha(self.kernel)}  libuml_kernel.so\n",
            f"{_sha(self.stub)}  libuml_stub.so\n",
            f"{_sha(self.rootfs)}  {ROOTFS_ENTRY}\n",
        ]).encode("utf-8")
        net = "".join([
            f"{_sha(self.umnet)}  libuml_net.so\n",
            f"{_sha(self.passt)}  libuml_passt.so\n",
        ]).encode("utf-8")
        entries = {
            KERNEL_ENTRY: self.kernel,
            STUB_ENTRY: self.stub,
            ROOTFS_ENTRY: self.rootfs,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            LIB + "libLLVM.so": self.llvm,
            LIB + "libc++_shared.so": self.cppshared,
            LIB + "libclang-cpp.so": self.clang,
            LIB + "libfastlane_payload.so": self.payload,
            LIB + "libpvm_compiler_payload.so": self.compiler,
            QEMU_LIB_ENTRY: self.qemu_lib,
            "assets/Image": b"qemu-image-bytes",
            "initramfs.cpio.gz": b"qemu-initramfs-bytes",
            "assets/QEMU-BUILD-INPUTS": b"qemu-build-inputs",
            "assets/QEMU-GPL-SOURCES.md": b"qemu-gpl-sources",
            "assets/LICENSE.GPL-2.0": b"qemu-license",
            "assets/NOTICE.QEMU": b"qemu-notice",
            # The real shipped notice bytes, not a placeholder: the fullpkg
            # gate parses the packaged text and reconciles its declarations
            # against this fixture's payload, so the fixture must carry a
            # notice that actually declares the entries the fixture ships.
            NOTICE_UML_ENTRY: NOTICE_UML_ASSET.read_bytes(),
            FAST_MANIFEST: fast,
            NET_MANIFEST: net,
            PVM_MANIFEST: self._pvm_manifest(),
            QEMU_MANIFEST: self._qemu_manifest(),
        }
        return entries

    def test_complete_single_package_passes(self) -> None:
        result = gate.check_apk(self._apk(self._fullpkg_entries()), False, True)
        self.assertEqual("ok", result.status)
        self.assertEqual([], result.problems)
        self.assertEqual(15, len(result.verified))

    def test_pvm_pin_mismatch_fails(self) -> None:
        # The manifest pins wrong LLVM bytes: strip or packaging corruption.
        entries = self._fullpkg_entries()
        entries[LIB + "libLLVM.so"] = b"stripped-llvm-bytes"
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any("libLLVM.so" in p.entry for p in result.problems))

    def test_missing_rootfs_tar_line_fails(self) -> None:
        # The single-package build must embed the baseline tar: the fast-profile
        # manifest must name it AND the APK must carry it.
        entries = self._fullpkg_entries()
        entries[FAST_MANIFEST] = (
            f"{_sha(self.kernel)}  libuml_kernel.so\n"
            f"{_sha(self.stub)}  libuml_stub.so\n"
        ).encode("utf-8")
        del entries[ROOTFS_ENTRY]
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(ROOTFS_ENTRY in p.entry for p in result.problems))

    def test_missing_qemu_entry_fails(self) -> None:
        entries = self._fullpkg_entries()
        del entries[QEMU_LIB_ENTRY]
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(QEMU_LIB_ENTRY in p.entry for p in result.problems))

    def test_missing_notice_uml_fails(self) -> None:
        entries = self._fullpkg_entries()
        del entries[NOTICE_UML_ENTRY]
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(NOTICE_UML_ENTRY in p.entry for p in result.problems))

    # --- the W1-04 (R-08) NOTICE.UML <-> APK reconciliation ---------------------

    def test_missing_notice_declared_uml_entry_fails(self) -> None:
        # Direction (a): NOTICE.UML declares libuml_passt.so but the APK no
        # longer ships it — the notice and the payload disagree, fail-closed.
        # The accounting manifests flag the same drift; this pins that the
        # notice reconciliation flags it too, with its own named reason.
        entries = self._fullpkg_entries()
        del entries[PASST_ENTRY]
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(
            PASST_ENTRY in p.entry and NOTICE_UML_ENTRY in p.reason
            for p in result.problems))

    def test_undeclared_uml_library_fails(self) -> None:
        # Direction (b): a new libuml_*.so ships without a NOTICE.UML
        # declaration — an incomplete GPL notice must block the release.
        entries = self._fullpkg_entries()
        undeclared = LIB + "libuml_extra.so"
        entries[undeclared] = b"undeclared-uml-bytes"
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(
            undeclared in p.entry and NOTICE_UML_ENTRY in p.reason
            for p in result.problems))

    def test_unreadable_notice_uml_fails(self) -> None:
        # A notice that cannot be read as text cannot prove anything: the
        # gate must not wave it through as "no evidence of a problem".
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] = b"\xff\xfe\x00not-utf8"
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(NOTICE_UML_ENTRY in p.entry for p in result.problems))

    def test_undeclared_rootfs_fails_even_when_the_manifest_matches_the_apk(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] = entries[NOTICE_UML_ENTRY].replace(ROOTFS_ENTRY.encode(), b"")
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertEqual([ROOTFS_ENTRY], [problem.entry for problem in result.problems])
        self.assertIn(NOTICE_UML_ENTRY, result.problems[0].reason)

    def test_missing_net_helper_entry_fails(self) -> None:
        entries = self._fullpkg_entries()
        del entries[PASST_ENTRY]
        result = gate.check_apk(self._apk(entries), False, True)
        self.assertEqual("fail", result.status)
        self.assertTrue(any(PASST_ENTRY in p.entry for p in result.problems))

    # --- W3-05 (R-05) release attribution closure gate -------------------------

    def test_fullpkg_passes_and_surfaces_open_items(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] += b"\nOPEN: cross-path fixture.\nOPEN: attribution fixture.\nOPEN: source fixture.\n"
        apk = self._apk(entries)
        result = gate.check_apk(apk, False, True)
        self.assertEqual("ok", result.status)
        self.assertEqual([], result.problems)
        self.assertEqual(3, len(result.notice_open_items))

        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main(["--apk", str(apk), "--fullpkg"])
        output = buf.getvalue()
        self.assertEqual(0, code)
        self.assertIn("FULLPKG_GATE_OK", output)
        self.assertEqual(3, output.count("UML_NOTICE_OPEN_ITEM "))

    def test_require_attribution_closed_passes_with_closed_notice_and_companion_records(self) -> None:
        entries = self._fullpkg_entries()
        entries[UML_BUILD_INPUTS_ENTRY] = UML_BUILD_INPUTS_ASSET.read_bytes()
        entries[UML_GPL_SOURCES_ENTRY] = UML_GPL_SOURCES_ASSET.read_bytes()
        apk = self._apk(entries)

        result = gate.check_apk(apk, False, True, require_attribution_closed=True)
        self.assertEqual("ok", result.status)
        self.assertEqual([], result.problems)
        self.assertEqual([], result.notice_open_items)

        out_json = self.root / "closed.json"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main([
                "--apk", str(apk), "--fullpkg",
                "--require-release-attribution-closed",
                "--json", str(out_json),
            ])
        output = buf.getvalue()
        self.assertEqual(0, code)
        self.assertIn("FULLPKG_GATE_OK", output)
        self.assertNotIn("UML_NOTICE_OPEN_ITEM", output)
        payload = json.loads(out_json.read_text(encoding="utf-8"))
        self.assertTrue(payload["require_release_attribution_closed"])
        self.assertEqual([], payload["notice_open_items"])

    def test_require_attribution_closed_fails_on_open_items(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] += b"\nOPEN: cross-path fixture.\nOPEN: attribution fixture.\nOPEN: source fixture.\n"
        entries[UML_BUILD_INPUTS_ENTRY] = UML_BUILD_INPUTS_ASSET.read_bytes()
        entries[UML_GPL_SOURCES_ENTRY] = UML_GPL_SOURCES_ASSET.read_bytes()
        apk = self._apk(entries)

        result = gate.check_apk(apk, False, True, require_attribution_closed=True)
        self.assertEqual("fail", result.status)
        self.assertEqual(3, len(result.notice_open_items))
        notice_problems = [p for p in result.problems if p.entry == NOTICE_UML_ENTRY]
        self.assertEqual(3, len(notice_problems))

        buf = io.StringIO()
        err = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            code = gate.main([
                "--apk", str(apk), "--fullpkg",
                "--require-release-attribution-closed",
            ])
        output = buf.getvalue()
        self.assertEqual(1, code)
        self.assertIn("FULLPKG_GATE_FAIL", output)
        self.assertEqual(3, output.count("UML_NOTICE_OPEN_ITEM "))

    def test_require_attribution_closed_fails_when_uml_build_inputs_missing(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] = CLOSED_NOTICE_UML
        entries[UML_GPL_SOURCES_ENTRY] = UML_GPL_SOURCES_ASSET.read_bytes()
        apk = self._apk(entries)

        result = gate.check_apk(apk, False, True, require_attribution_closed=True)
        self.assertEqual("fail", result.status)
        self.assertEqual([UML_BUILD_INPUTS_ENTRY], [p.entry for p in result.problems])

    def test_require_attribution_closed_fails_when_uml_gpl_sources_missing(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] = CLOSED_NOTICE_UML
        entries[UML_BUILD_INPUTS_ENTRY] = UML_BUILD_INPUTS_ASSET.read_bytes()
        apk = self._apk(entries)

        result = gate.check_apk(apk, False, True, require_attribution_closed=True)
        self.assertEqual("fail", result.status)
        self.assertEqual([UML_GPL_SOURCES_ENTRY], [p.entry for p in result.problems])

    def test_require_attribution_closed_fails_when_companion_asset_is_empty(self) -> None:
        entries = self._fullpkg_entries()
        entries[NOTICE_UML_ENTRY] = CLOSED_NOTICE_UML
        entries[UML_BUILD_INPUTS_ENTRY] = b"   \n"
        entries[UML_GPL_SOURCES_ENTRY] = UML_GPL_SOURCES_ASSET.read_bytes()
        apk = self._apk(entries)

        result = gate.check_apk(apk, False, True, require_attribution_closed=True)
        self.assertEqual("fail", result.status)
        self.assertEqual([UML_BUILD_INPUTS_ENTRY], [p.entry for p in result.problems])

    def test_require_attribution_closed_cli_requires_fullpkg(self) -> None:
        apk = self._apk(self._fullpkg_entries())
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            with self.assertRaises(SystemExit) as ctx:
                gate.main(["--apk", str(apk), "--require-release-attribution-closed"])
        self.assertEqual(2, ctx.exception.code)


class NoticeUmlDeclarationTest(unittest.TestCase):
    """The NOTICE.UML text parser (W1-04, R-08) and OPEN: extractor (W3-05, R-05).

    The gate carries no copy of the notice's contents — the packaged notice
    text is the one declaration source, and this parser only recognizes the
    grammar the real notice uses. These tests pin that grammar against the
    real repo asset, so a NOTICE.UML edit that changes the declaration form
    fails here before it can silently weaken the gate.
    """

    def test_real_repo_notice_declares_exactly_the_uml_lane(self) -> None:
        text = NOTICE_UML_ASSET.read_text(encoding="utf-8")
        declared_libs, declared_tars = gate.parse_notice_uml_entries(text)
        self.assertEqual(
            {KERNEL_ENTRY, STUB_ENTRY, NET_ENTRY, PASST_ENTRY}, declared_libs)
        self.assertEqual({ROOTFS_ENTRY}, declared_tars)

    def test_real_repo_notice_declares_optional_full_profile_entries(self) -> None:
        text = NOTICE_UML_ASSET.read_text(encoding="utf-8")
        declared_full = gate.parse_notice_uml_full_entries(text)
        self.assertEqual(
            {LIB + "libuml_kernel_full.so", LIB + "libuml_stub_full.so"},
            declared_full,
        )

    def test_real_repo_notice_declares_optional_gpu_backend_entries(self) -> None:
        text = NOTICE_UML_ASSET.read_text(encoding="utf-8")
        declared_gpu = gate.parse_notice_uml_gpu_entries(text)
        self.assertEqual({LIB + "libuml_vk_host.so"}, declared_gpu)

    def test_real_repo_notice_has_no_open_items(self) -> None:
        text = NOTICE_UML_ASSET.read_text(encoding="utf-8")
        items = gate.find_notice_uml_open_items(text)
        self.assertEqual([], items)

    def test_find_notice_uml_open_items_handles_closed_consecutive_and_bare_markers(self) -> None:
        self.assertEqual([], gate.find_notice_uml_open_items(CLOSED_NOTICE_UML.decode("utf-8")))
        self.assertEqual([], gate.find_notice_uml_open_items("REOPEN: ignored\nopen: lowercase\n"))
        items = gate.find_notice_uml_open_items(
            "Intro.\nOPEN: first item\ncontinues here.\nOPEN: second item\n\nOPEN:\n"
        )
        self.assertEqual(
            ["OPEN: first item continues here.", "OPEN: second item", "OPEN:"],
            items,
        )

    def test_bare_names_map_to_the_arm64_lib_entries(self) -> None:
        # The real notice also names components in bare form ("libuml_net.so
        # (the umnet supervisor ...)"); bare names reconcile through the
        # jniLibs unpacking rule, same as the accounting manifests do.
        text = (
            "the kernel libuml_kernel.so and its stub libuml_stub.so ship, "
            "plus libuml_net.so and libuml_passt.so\n"
        )
        declared_libs, declared_tars = gate.parse_notice_uml_entries(text)
        self.assertEqual(
            {KERNEL_ENTRY, STUB_ENTRY, NET_ENTRY, PASST_ENTRY}, declared_libs)
        self.assertEqual(set(), declared_tars)

    def test_path_tokens_are_taken_literally_including_the_abi(self) -> None:
        # A declared lib/<abi>/libuml_* path is the declared APK entry, ABI
        # included: a notice declaring lib/x86/... while the APK ships
        # lib/arm64-v8a/... must surface as a disagreement, not a match.
        text = "ships lib/x86/libuml_kernel.so and lib/arm64-v8a/libuml_net.so"
        declared_libs, declared_tars = gate.parse_notice_uml_entries(text)
        self.assertEqual({"lib/x86/libuml_kernel.so", NET_ENTRY}, declared_libs)
        self.assertEqual(set(), declared_tars)


class CommandLineTest(unittest.TestCase):
    def test_exit_codes_skip_json_and_require_mode(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            kernel, stub, umnet, passt = b"k", b"s", b"u", b"p"
            fast_manifest = root / "fast.sha256"
            fast_manifest.write_text(
                f"{_sha(kernel)}  libuml_kernel.so\n{_sha(stub)}  libuml_stub.so\n",
                encoding="utf-8",
            )
            net_manifest = root / "net.sha256"
            net_manifest.write_text(
                f"{_sha(umnet)}  libuml_net.so\n{_sha(passt)}  libuml_passt.so\n",
                encoding="utf-8",
            )

            payload_apk = root / "payload.apk"
            with zipfile.ZipFile(payload_apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, kernel)
                archive.writestr(STUB_ENTRY, stub)
                archive.writestr(NET_ENTRY, umnet)
                archive.writestr(PASST_ENTRY, passt)
                archive.writestr(FAST_MANIFEST, fast_manifest.read_text(encoding="utf-8"))
                archive.writestr(NET_MANIFEST, net_manifest.read_text(encoding="utf-8"))

            out = root / "r.json"
            self.assertEqual(0, gate.main(["--apk", str(payload_apk), "--json", str(out)]))
            self.assertTrue(out.is_file())
            self.assertIn('"status": "ok"', out.read_text(encoding="utf-8"))

            # The both-manifests discipline: require mode passes with both.
            self.assertEqual(0, gate.main(["--apk", str(payload_apk), "--require-payload"]))

            exempt_apk = root / "exempt.apk"
            with zipfile.ZipFile(exempt_apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, b"unrelated")
            self.assertEqual(0, gate.main(["--apk", str(exempt_apk)]))
            self.assertEqual(1, gate.main(["--apk", str(exempt_apk), "--require-payload"]))

    def test_half_manifest_require_mode_exits_nonzero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            kernel, stub = b"k", b"s"
            half_apk = root / "half.apk"
            with zipfile.ZipFile(half_apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, kernel)
                archive.writestr(STUB_ENTRY, stub)
                archive.writestr(
                    FAST_MANIFEST,
                    f"{_sha(kernel)}  libuml_kernel.so\n{_sha(stub)}  libuml_stub.so\n")
            self.assertEqual(1, gate.main(["--apk", str(half_apk), "--require-payload"]))

    def test_fullpkg_mode_exit_codes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            complete_apk = root / "complete.apk"
            manifest = (
                f"{_sha(b'k')}  libuml_kernel.so\n"
                f"{_sha(b's')}  libuml_stub.so\n"
                f"{_sha(b'r')}  {ROOTFS_ENTRY}\n"
            )
            net = f"{_sha(b'u')}  libuml_net.so\n{_sha(b'p')}  libuml_passt.so\n"
            with zipfile.ZipFile(complete_apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, b"k")
                archive.writestr(STUB_ENTRY, b"s")
                archive.writestr(ROOTFS_ENTRY, b"r")
                archive.writestr(NET_ENTRY, b"u")
                archive.writestr(PASST_ENTRY, b"p")
                archive.writestr(FAST_MANIFEST, manifest)
                archive.writestr(NET_MANIFEST, net)
                archive.writestr(NOTICE_UML_ENTRY, b"uml-notice")
            # Neither manifest: the fullpkg smoke fails (implies require).
            exempt_apk = root / "exempt.apk"
            with zipfile.ZipFile(exempt_apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, b"unrelated")
            self.assertEqual(1, gate.main(["--apk", str(exempt_apk), "--fullpkg"]))
            # A UML-only APK still lacks the pVM/QEMU/NOTICE side: fail.
            self.assertEqual(1, gate.main(["--apk", str(complete_apk), "--fullpkg"]))
            # json output carries the fullpkg flag.
            out = root / "r.json"
            self.assertEqual(1, gate.main(
                ["--apk", str(complete_apk), "--fullpkg", "--json", str(out)]))
            self.assertIn('"fullpkg": true', out.read_text(encoding="utf-8"))

    def test_mismatch_exits_nonzero_and_a_broken_zip_is_a_usage_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / "mismatch.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr(KERNEL_ENTRY, b"other-bytes")
                archive.writestr(STUB_ENTRY, b"s")
                archive.writestr(NET_ENTRY, b"u")
                archive.writestr(PASST_ENTRY, b"p")
                archive.writestr(FAST_MANIFEST,
                                 f"{_sha(b'k')}  libuml_kernel.so\n{_sha(b's')}  libuml_stub.so\n")
                archive.writestr(NET_MANIFEST,
                                 f"{_sha(b'u')}  libuml_net.so\n{_sha(b'p')}  libuml_passt.so\n")
            self.assertEqual(1, gate.main(["--apk", str(apk)]))

            broken = root / "broken.apk"
            broken.write_bytes(b"not a zip")
            self.assertEqual(2, gate.main(["--apk", str(broken)]))
            self.assertEqual(2, gate.main(["--apk", str(root / "absent.apk")]))

    def test_selftest_passes(self) -> None:
        self.assertEqual(0, gate.main(["--selftest"]))


class FullProfilePayloadGateTest(unittest.TestCase):
    """W01-02 dual-profile and --qa-full-profile gate contracts."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.fast_kernel = b"fast-kernel-bytes"
        self.fast_stub = b"fast-stub-bytes"
        self.full_kernel = b"full-kernel-bytes"
        self.full_stub = b"full-stub-bytes"
        self.rootfs = b"rootfs-tar-bytes"
        self.umnet = b"umnet-bytes"
        self.passt = b"passt-bytes"
        self.llvm = b"llvm-bytes" * 100
        self.cppshared = b"cpp-shared-bytes"
        self.clang = b"clang-bytes" * 100
        self.payload = b"fastlane-payload-bytes"
        self.compiler = b"pvm-compiler-payload-bytes"
        self.qemu_lib = b"qemu-lib-bytes" * 100

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _apk(self, name: str, entries: dict[str, bytes]) -> Path:
        apk = self.root / name
        with zipfile.ZipFile(apk, "w") as archive:
            for entry_name, payload in entries.items():
                archive.writestr(entry_name, payload)
        return apk

    def _full_manifest(self) -> bytes:
        return (
            "# profile=full-smp-arm64\n"
            f"{_sha(self.full_kernel)}  libuml_kernel_full.so\n"
            f"{_sha(self.full_stub)}  libuml_stub_full.so\n"
        ).encode("utf-8")

    def _fast_manifest(self) -> bytes:
        return (
            f"{_sha(self.fast_kernel)}  libuml_kernel.so\n"
            f"{_sha(self.fast_stub)}  libuml_stub.so\n"
            f"{_sha(self.rootfs)}  {ROOTFS_ENTRY}\n"
        ).encode("utf-8")

    def _net_manifest(self) -> bytes:
        return (
            f"{_sha(self.umnet)}  libuml_net.so\n"
            f"{_sha(self.passt)}  libuml_passt.so\n"
        ).encode("utf-8")

    def _dual_notice(self) -> bytes:
        return (
            "NOTICE — UML engine components shipped in this application\n"
            f"{KERNEL_ENTRY} and {STUB_ENTRY}, "
            f"{LIB}libuml_kernel_full.so and {LIB}libuml_stub_full.so, "
            f"{NET_ENTRY} and {PASST_ENTRY}, and {ROOTFS_ENTRY}.\n"
        ).encode("utf-8")

    def _qa_full_entries(self) -> dict[str, bytes]:
        return {
            LIB + "libuml_kernel_full.so": self.full_kernel,
            LIB + "libuml_stub_full.so": self.full_stub,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            "assets/uml-full-profile-v1.sha256": self._full_manifest(),
            NET_MANIFEST: self._net_manifest(),
            NOTICE_UML_ENTRY: (
                "NOTICE — UML engine components\n"
                f"{LIB}libuml_kernel_full.so {LIB}libuml_stub_full.so "
                f"{NET_ENTRY} {PASST_ENTRY}\n"
            ).encode("utf-8"),
        }

    def test_release_full_profile_rejects_qa_header_and_gpu_even_with_matching_payload(self) -> None:
        base = FullpkgSmokeTest()
        base.setUp()
        try:
            entries = base._fullpkg_entries()
        finally:
            base.tearDown()
        entries[LIB + "libuml_kernel_full.so"] = self.full_kernel
        entries[LIB + "libuml_stub_full.so"] = self.full_stub
        entries[NOTICE_UML_ENTRY] = NOTICE_UML_ASSET.read_bytes()
        entries[UML_BUILD_INPUTS_ENTRY] = b"inputs"
        entries[UML_GPL_SOURCES_ENTRY] = b"sources"
        pin_source = self.root / "UmlKernelAssets.java"
        pin_source.write_text(
            f'"{_sha(self.full_kernel)}  linux-full"\n"{_sha(self.full_stub)}  stub_exe_full"\n',
            encoding="utf-8",
        )

        def verify(**kwargs):
            return gate.check_apk(
                self._apk("dual.apk", entries), True, True, require_attribution_closed=True,
                require_full_profile=True, pin_source=pin_source, **kwargs,
            )

        for marker in (b"# qa_purpose=uxfix\n", b"# build_channel=dev\n", b""):
            with self.subTest(marker=marker):
                entries[gate.FULL_MANIFEST_ENTRY] = marker + self._full_manifest()
                self.assertIn("FULL_PROFILE_FORBIDDEN", verify().failure_codes)
        entries[gate.FULL_MANIFEST_ENTRY] = b"# build_channel=release\n" + self._full_manifest()
        result = verify()
        self.assertEqual("ok", result.status, result.problems)
        entries[LIB + "libuml_vk_host.so"] = b"QA only"
        self.assertIn("GPU_BACKEND_FORBIDDEN", verify().failure_codes)
        self.assertIn("GPU_BACKEND_FORBIDDEN", verify(require_gpu_backend=True).failure_codes)

    def test_require_full_profile_rejects_fast_only_apk_with_profile_mismatch(self) -> None:
        apk = self._apk("fast_only.apk", {
            KERNEL_ENTRY: self.fast_kernel,
            STUB_ENTRY: self.fast_stub,
            ROOTFS_ENTRY: self.rootfs,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(),
            NET_MANIFEST: self._net_manifest(),
        })
        out = self.root / "mismatch.json"
        buf = io.StringIO()
        err = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            code = gate.main(["--apk", str(apk), "--require-full-profile", "--json", str(out)])
        self.assertEqual(1, code)
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertIn("PROFILE_MISMATCH", payload["failure_codes"])

    def test_require_full_profile_detects_missing_stub_and_digest_mismatch(self) -> None:
        no_stub = self._qa_full_entries()
        del no_stub[LIB + "libuml_stub_full.so"]
        out_stub = self.root / "nostub.json"
        buf = io.StringIO()
        err = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err):
            code = gate.main([
                "--apk", str(self._apk("nostub.apk", no_stub)),
                "--qa-full-profile", "--json", str(out_stub),
            ])
        self.assertEqual(1, code)
        self.assertIn("MISSING_STUB", json.loads(out_stub.read_text(encoding="utf-8"))["failure_codes"])

        bad_kernel = self._qa_full_entries()
        bad_kernel[LIB + "libuml_kernel_full.so"] = b"corrupt-full-kernel"
        out_sha = self.root / "badsha.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("badsha.apk", bad_kernel)),
                "--qa-full-profile", "--json", str(out_sha),
            ])
        self.assertEqual(1, code)
        self.assertIn("SHA256_MISMATCH", json.loads(out_sha.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_full_profile_passes_without_qemu_or_pvm_and_reports_scope(self) -> None:
        apk = self._apk("qa_full.apk", self._qa_full_entries())
        out = self.root / "qa.json"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main(["--apk", str(apk), "--qa-full-profile", "--json", str(out)])
        self.assertEqual(0, code)
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("ok", payload["status"])
        self.assertEqual("qa-uml-full-profile", payload["verified_scope"])
        self.assertEqual(4, len(payload["verified"]))

    def test_fullpkg_with_require_full_profile_verifies_all_17_entries(self) -> None:
        base = FullpkgSmokeTest()
        base.setUp()
        try:
            entries = base._fullpkg_entries()
        finally:
            base.tearDown()
        # Replace fast kernel/stub/rootfs in entries with matching local test bytes
        entries[KERNEL_ENTRY] = self.fast_kernel
        entries[STUB_ENTRY] = self.fast_stub
        entries[ROOTFS_ENTRY] = self.rootfs
        entries[NET_ENTRY] = self.umnet
        entries[PASST_ENTRY] = self.passt
        entries[FAST_MANIFEST] = self._fast_manifest()
        entries[NET_MANIFEST] = self._net_manifest()
        entries[LIB + "libuml_kernel_full.so"] = self.full_kernel
        entries[LIB + "libuml_stub_full.so"] = self.full_stub
        entries["assets/uml-full-profile-v1.sha256"] = self._full_manifest()
        entries[NOTICE_UML_ENTRY] = self._dual_notice()

        apk = self._apk("dual_fullpkg.apk", entries)
        out = self.root / "dual.json"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main([
                "--apk", str(apk), "--fullpkg", "--require-full-profile", "--json", str(out),
            ])
        self.assertEqual(0, code)
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("ok", payload["status"])
        self.assertEqual(17, len(payload["verified"]))

    def test_standard_fullpkg_rejects_leaked_full_profile_entries(self) -> None:
        base = FullpkgSmokeTest()
        base.setUp()
        try:
            entries = base._fullpkg_entries()
        finally:
            base.tearDown()
        entries[KERNEL_ENTRY] = self.fast_kernel
        entries[STUB_ENTRY] = self.fast_stub
        entries[ROOTFS_ENTRY] = self.rootfs
        entries[NET_ENTRY] = self.umnet
        entries[PASST_ENTRY] = self.passt
        entries[FAST_MANIFEST] = self._fast_manifest()
        entries[NET_MANIFEST] = self._net_manifest()
        entries[LIB + "libuml_kernel_full.so"] = self.full_kernel
        entries[LIB + "libuml_stub_full.so"] = self.full_stub
        entries["assets/uml-full-profile-v1.sha256"] = self._full_manifest()
        entries[NOTICE_UML_ENTRY] = self._dual_notice()

        apk = self._apk("leaked_full_in_release.apk", entries)
        out = self.root / "leaked_fullpkg.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--fullpkg", "--json", str(out)])
        self.assertEqual(1, code)
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("fail", payload["status"])
        self.assertIn("FULL_PROFILE_FORBIDDEN", payload["failure_codes"])

    def test_standard_auto_and_require_payload_reject_stray_full_profile(self) -> None:
        # Even without fast/net manifests, stray full-profile assets must fail rather than skip.
        for label, entries in (
            ("stray_kernel", {LIB + "libuml_kernel_full.so": self.full_kernel}),
            ("stray_stub", {LIB + "libuml_stub_full.so": self.full_stub}),
            ("stray_manifest", {"assets/uml-full-profile-v1.sha256": self._full_manifest()}),
        ):
            apk = self._apk(f"auto_{label}.apk", entries)
            out = self.root / f"auto_{label}.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--json", str(out)])
            self.assertEqual(1, code, label)
            payload = json.loads(out.read_text(encoding="utf-8"))
            self.assertIn("FULL_PROFILE_FORBIDDEN", payload["failure_codes"], label)

        req_apk = self._apk("req_with_full.apk", {
            KERNEL_ENTRY: self.fast_kernel,
            STUB_ENTRY: self.fast_stub,
            NET_ENTRY: self.umnet,
            PASST_ENTRY: self.passt,
            FAST_MANIFEST: self._fast_manifest(),
            NET_MANIFEST: self._net_manifest(),
            LIB + "libuml_kernel_full.so": self.full_kernel,
            LIB + "libuml_stub_full.so": self.full_stub,
            "assets/uml-full-profile-v1.sha256": self._full_manifest(),
        })
        out_req = self.root / "req_with_full.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(req_apk), "--require-payload", "--json", str(out_req)])
        self.assertEqual(1, code)
        self.assertIn("FULL_PROFILE_FORBIDDEN", json.loads(out_req.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_full_profile_rejects_fake_manifest_and_pin_drift(self) -> None:
        # 1. Wrong # profile= header or unexpected extra entry in full manifest must fail.
        wrong_header = self._qa_full_entries()
        wrong_header["assets/uml-full-profile-v1.sha256"] = (
            "# profile=fast-up-arm64\n"
            f"{_sha(self.full_kernel)}  libuml_kernel_full.so\n"
            f"{_sha(self.full_stub)}  libuml_stub_full.so\n"
        ).encode("utf-8")
        out_hdr = self.root / "wrong_hdr.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("wrong_hdr.apk", wrong_header)),
                "--qa-full-profile", "--json", str(out_hdr),
            ])
        self.assertEqual(1, code)
        self.assertIn("MANIFEST_APK_MISMATCH", json.loads(out_hdr.read_text(encoding="utf-8"))["failure_codes"])

        # 1b. Missing # profile= header must also fail.
        missing_header = self._qa_full_entries()
        missing_header["assets/uml-full-profile-v1.sha256"] = (
            f"{_sha(self.full_kernel)}  libuml_kernel_full.so\n"
            f"{_sha(self.full_stub)}  libuml_stub_full.so\n"
        ).encode("utf-8")
        out_missing_hdr = self.root / "missing_hdr.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("missing_hdr.apk", missing_header)),
                "--qa-full-profile", "--json", str(out_missing_hdr),
            ])
        self.assertEqual(1, code)
        self.assertIn("MANIFEST_APK_MISMATCH", json.loads(out_missing_hdr.read_text(encoding="utf-8"))["failure_codes"])

        extra_entry = self._qa_full_entries()
        extra_entry["assets/uml-full-profile-v1.sha256"] = (
            "# profile=full-smp-arm64\n"
            f"{_sha(self.full_kernel)}  libuml_kernel_full.so\n"
            f"{_sha(self.full_stub)}  libuml_stub_full.so\n"
            f"{_sha(self.fast_kernel)}  libuml_kernel.so\n"
        ).encode("utf-8")
        out_extra = self.root / "extra_entry.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("extra_entry.apk", extra_entry)),
                "--qa-full-profile", "--json", str(out_extra),
            ])
        self.assertEqual(1, code)
        self.assertIn("MANIFEST_APK_MISMATCH", json.loads(out_extra.read_text(encoding="utf-8"))["failure_codes"])

        # 2. Self-consistent fake binaries + fake manifest must fail when --pin-source checks real pins.
        pin_source = REPO_ROOT / "app" / "src" / "main" / "java" / "io" / "github" / "nyzeep" / "orchestella" / "UmlKernelAssets.java"
        out_pin = self.root / "fake_pins.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("fake_pins.apk", self._qa_full_entries())),
                "--qa-full-profile",
                "--pin-source", str(pin_source),
                "--json", str(out_pin),
            ])
        self.assertEqual(1, code)
        self.assertIn("MANIFEST_APK_MISMATCH", json.loads(out_pin.read_text(encoding="utf-8"))["failure_codes"])


def _build_synthetic_aarch64_elf(
    *,
    pt_load_align: int = 16384,
    pt_load_vaddr: int = 0,
    pt_load_offset: int = 0,
    include_relro: bool = True,
    include_dynamic: bool = True,
    include_strtab: bool = True,
    bind_now_mode: str = "flags_1",  # "flags_1" | "flags" | "dt_bind_now" | "none"
    dt_needed: tuple[str, ...] = ("libc.so", "libdl.so"),
    e_machine: int = 183,
) -> bytes:
    """Construct a minimal valid ELF64 AArch64 shared/PIE image for unit tests."""
    strtab = bytearray(b"\x00")
    needed_offsets: list[int] = []
    for name in dt_needed:
        needed_offsets.append(len(strtab))
        strtab.extend(name.encode("utf-8") + b"\x00")

    strtab_offset = 512
    dyn_offset = 1024
    dyn_entries: list[tuple[int, int]] = []
    if include_strtab:
        dyn_entries.append((5, pt_load_vaddr + strtab_offset))   # DT_STRTAB
        dyn_entries.append((10, len(strtab)))                    # DT_STRSZ
    if bind_now_mode == "flags_1":
        dyn_entries.append((0x6FFFFFFB, 0x1))                    # DT_FLAGS_1 = DF_1_NOW
    elif bind_now_mode == "flags":
        dyn_entries.append((30, 0x8))                            # DT_FLAGS = DF_BIND_NOW
    elif bind_now_mode == "dt_bind_now":
        dyn_entries.append((24, 0))                              # DT_BIND_NOW
    for off in needed_offsets:
        dyn_entries.append((1, off))                             # DT_NEEDED
    dyn_entries.append((0, 0))                                   # DT_NULL
    dyn_bytes = b"".join(struct.pack("<qQ", tag, val) for tag, val in dyn_entries)

    total_size = dyn_offset + len(dyn_bytes)
    phdrs: list[bytes] = [
        # PT_LOAD
        struct.pack(
            "<IIQQQQQQ",
            1, 5, pt_load_offset, pt_load_vaddr, pt_load_vaddr,
            total_size, total_size, pt_load_align,
        ),
    ]
    if include_dynamic:
        phdrs.append(
            # PT_DYNAMIC
            struct.pack(
                "<IIQQQQQQ",
                2, 6, dyn_offset, pt_load_vaddr + dyn_offset, pt_load_vaddr + dyn_offset,
                len(dyn_bytes), len(dyn_bytes), 8,
            )
        )
    if include_relro:
        phdrs.append(
            # PT_GNU_RELRO
            struct.pack(
                "<IIQQQQQQ",
                0x6474E552, 4, dyn_offset, pt_load_vaddr + dyn_offset, pt_load_vaddr + dyn_offset,
                len(dyn_bytes), len(dyn_bytes), 1,
            )
        )

    e_ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + (b"\x00" * 8)
    ehdr = struct.pack(
        "<16sHHIQQQIHHHHHH",
        e_ident,
        3,           # ET_DYN
        e_machine,   # EM_AARCH64 = 183
        1,           # EV_CURRENT
        0,           # e_entry
        64,          # e_phoff
        0,           # e_shoff
        0,           # e_flags
        64,          # e_ehsize
        56,          # e_phentsize
        len(phdrs),  # e_phnum
        0,           # e_shentsize
        0,           # e_shnum
        0,           # e_shstrndx
    )
    buf = bytearray(total_size)
    buf[0:len(ehdr)] = ehdr
    phdr_blob = b"".join(phdrs)
    buf[64:64 + len(phdr_blob)] = phdr_blob
    buf[strtab_offset:strtab_offset + len(strtab)] = strtab
    buf[dyn_offset:dyn_offset + len(dyn_bytes)] = dyn_bytes
    return bytes(buf)


class GpuBackendPayloadGateTest(unittest.TestCase):
    """W04-07 optional QA GPU backend (libuml_vk_host.so) gate contracts."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.vk_host = _build_synthetic_aarch64_elf()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _apk(self, name: str, entries: dict[str, bytes]) -> Path:
        apk = self.root / name
        with zipfile.ZipFile(apk, "w") as archive:
            for entry_name, payload in entries.items():
                archive.writestr(entry_name, payload)
        return apk

    def _gpu_manifest(self, payload: bytes | None = None, profile: str = "uml-vk-host-arm64") -> bytes:
        data = self.vk_host if payload is None else payload
        return (
            f"# profile={profile}\n"
            "# qa_purpose=w0407\n"
            "# vk_xml_tag=v1.4.309\n"
            f"{_sha(data)}  libuml_vk_host.so\n"
        ).encode("utf-8")

    def _qa_gpu_entries(self, payload: bytes | None = None) -> dict[str, bytes]:
        data = self.vk_host if payload is None else payload
        return {
            LIB + "libuml_vk_host.so": data,
            "assets/uml-gpu-backend-v1.sha256": self._gpu_manifest(data),
            NOTICE_UML_ENTRY: NOTICE_UML_ASSET.read_bytes(),
        }

    def test_standard_modes_forbid_leaked_gpu_backend_entries(self) -> None:
        for label, entries in (
            ("stray_so", {LIB + "libuml_vk_host.so": self.vk_host}),
            ("stray_manifest", {"assets/uml-gpu-backend-v1.sha256": self._gpu_manifest()}),
        ):
            apk = self._apk(f"std_{label}.apk", entries)
            out = self.root / f"std_{label}.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--json", str(out)])
            self.assertEqual(1, code, label)
            payload = json.loads(out.read_text(encoding="utf-8"))
            self.assertIn("GPU_BACKEND_FORBIDDEN", payload["failure_codes"], label)

        base = FullpkgSmokeTest()
        base.setUp()
        try:
            fullpkg_entries = base._fullpkg_entries()
        finally:
            base.tearDown()
        fullpkg_entries[LIB + "libuml_vk_host.so"] = self.vk_host
        fullpkg_entries["assets/uml-gpu-backend-v1.sha256"] = self._gpu_manifest()
        out_fp = self.root / "leaked_gpu_fullpkg.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("leaked_gpu_fullpkg.apk", fullpkg_entries)),
                "--fullpkg", "--json", str(out_fp),
            ])
        self.assertEqual(1, code)
        self.assertIn("GPU_BACKEND_FORBIDDEN", json.loads(out_fp.read_text(encoding="utf-8"))["failure_codes"])

    def test_standard_build_rejects_leaked_shm_capture_asset(self) -> None:
        apk = self._apk("std_shm.apk", {
            "assets/uml-display-guest/orchestella-shm-capture": self.vk_host,
        })
        result = gate.check_apk(apk, False, False)
        self.assertEqual("fail", result.status)
        self.assertIn("SHM_CAPTURE_FORBIDDEN", result.failure_codes)

    def test_qa_gpu_backend_passes_with_valid_16kb_elf_manifest_lock_and_notice(self) -> None:
        lock_file = self.root / "uml-vk-host.lock.json"
        lock_file.write_text(json.dumps({
            "schema": 1,
            "host_binary": {
                "name": "libuml_vk_host.so",
                "sha256": _sha(self.vk_host),
                "license": "GPL-3.0-or-later",
                "pt_load_align_min": 16384,
            },
        }), encoding="utf-8")
        apk = self._apk("qa_gpu_ok.apk", self._qa_gpu_entries())
        out = self.root / "qa_gpu_ok.json"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main([
                "--apk", str(apk), "--qa-gpu-backend",
                "--gpu-lock", str(lock_file), "--json", str(out),
            ])
        self.assertEqual(0, code, buf.getvalue())
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("ok", payload["status"])
        self.assertEqual("qa-uml-gpu-backend", payload["verified_scope"])
        self.assertIn("UML_QA_GPU_BACKEND_GATE_OK", buf.getvalue())

    def test_qa_gpu_backend_rejects_4kb_pt_load_alignment(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(pt_load_align=4096)
        apk = self._apk("qa_gpu_4kb.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_4kb.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("ELF_16KB_UNALIGNED", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_rejects_dt_needed_libvulkan(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(dt_needed=("libc.so", "libvulkan.so"))
        apk = self._apk("qa_gpu_dt_needed.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_dt_needed.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("FORBIDDEN_DT_NEEDED", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_rejects_tampered_sha256(self) -> None:
        entries = self._qa_gpu_entries()
        entries[LIB + "libuml_vk_host.so"] = _build_synthetic_aarch64_elf(dt_needed=("libc.so",))
        apk = self._apk("qa_gpu_bad_sha.apk", entries)
        out = self.root / "qa_gpu_bad_sha.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("SHA256_MISMATCH", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_rejects_non_power_of_two_pt_load_alignment(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(pt_load_align=24576)
        apk = self._apk("qa_gpu_non_pow2.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_non_pow2.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("ELF_16KB_UNALIGNED", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_rejects_missing_pt_dynamic_fail_closed(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(include_dynamic=False)
        apk = self._apk("qa_gpu_no_dyn.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_no_dyn.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("fail", payload["status"])
        self.assertTrue(payload["failure_codes"])

    def test_qa_gpu_backend_rejects_unresolvable_dt_strtab_fail_closed(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(include_strtab=False)
        apk = self._apk("qa_gpu_no_strtab.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_no_strtab.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("FORBIDDEN_DT_NEEDED", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_rejects_missing_bind_now(self) -> None:
        bad_elf = _build_synthetic_aarch64_elf(bind_now_mode="none")
        apk = self._apk("qa_gpu_no_bind_now.apk", self._qa_gpu_entries(bad_elf))
        out = self.root / "qa_gpu_no_bind_now.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(1, code)
        self.assertIn("ELF_NO_BIND_NOW", json.loads(out.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_accepts_all_standard_bind_now_encodings(self) -> None:
        for mode in ("dt_bind_now", "flags", "flags_1"):
            elf = _build_synthetic_aarch64_elf(
                bind_now_mode=mode, dt_needed=("libc.so", "libdl.so", "liblog.so")
            )
            apk = self._apk(f"qa_gpu_bind_{mode}.apk", self._qa_gpu_entries(elf))
            with contextlib.redirect_stdout(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--qa-gpu-backend"])
            self.assertEqual(0, code, f"BIND_NOW mode {mode} should pass")

    def test_qa_gpu_backend_rejects_non_allowlisted_dt_needed(self) -> None:
        for bad_lib in ("libfoo.so", "/vendor/lib64/libgpu.so"):
            bad_elf = _build_synthetic_aarch64_elf(dt_needed=("libc.so", bad_lib))
            apk = self._apk(f"qa_gpu_bad_dt_{abs(hash(bad_lib))}.apk", self._qa_gpu_entries(bad_elf))
            out = self.root / f"qa_gpu_bad_dt_{abs(hash(bad_lib))}.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
            self.assertEqual(1, code, bad_lib)
            self.assertIn(
                "FORBIDDEN_DT_NEEDED",
                json.loads(out.read_text(encoding="utf-8"))["failure_codes"],
                bad_lib,
            )

    def _valid_guest_icd_json(self) -> bytes:
        return json.dumps({
            "file_format_version": "1.0.0",
            "ICD": {
                "library_path": "/usr/local/lib/orchestella/libvulkan_orchestella.so",
                "api_version": "1.2.0",
            },
        }).encode("utf-8")

    def test_standard_modes_forbid_leaked_gpu_guest_icd_assets(self) -> None:
        guest_so = _build_synthetic_aarch64_elf(pt_load_align=4096)
        guest_json = self._valid_guest_icd_json()
        for label, entries in (
            ("stray_guest_so", {"assets/uml-gpu-guest/libvulkan_orchestella.so": guest_so}),
            ("stray_guest_json", {"assets/uml-gpu-guest/orchestella_icd.json": guest_json}),
        ):
            apk = self._apk(f"std_{label}.apk", entries)
            out = self.root / f"std_{label}.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--json", str(out)])
            self.assertEqual(1, code, label)
            payload = json.loads(out.read_text(encoding="utf-8"))
            self.assertIn("GPU_BACKEND_FORBIDDEN", payload["failure_codes"], label)

        base = FullpkgSmokeTest()
        base.setUp()
        try:
            fullpkg_entries = base._fullpkg_entries()
        finally:
            base.tearDown()
        fullpkg_entries["assets/uml-gpu-guest/libvulkan_orchestella.so"] = guest_so
        fullpkg_entries["assets/uml-gpu-guest/orchestella_icd.json"] = guest_json
        out_fp = self.root / "leaked_guest_icd_fullpkg.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = gate.main([
                "--apk", str(self._apk("leaked_guest_icd_fullpkg.apk", fullpkg_entries)),
                "--fullpkg", "--json", str(out_fp),
            ])
        self.assertEqual(1, code)
        self.assertIn("GPU_BACKEND_FORBIDDEN", json.loads(out_fp.read_text(encoding="utf-8"))["failure_codes"])

    def test_qa_gpu_backend_accepts_valid_optional_guest_icd_pair(self) -> None:
        guest_so = _build_synthetic_aarch64_elf(pt_load_align=4096)
        entries = self._qa_gpu_entries()
        entries["assets/uml-gpu-guest/libvulkan_orchestella.so"] = guest_so
        entries["assets/uml-gpu-guest/orchestella_icd.json"] = self._valid_guest_icd_json()
        apk = self._apk("qa_gpu_with_guest_icd.apk", entries)
        out = self.root / "qa_gpu_with_guest_icd.json"
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
        self.assertEqual(0, code, buf.getvalue())
        payload = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual("ok", payload["status"])
        verified_entries = {item["entry"] for item in payload["verified"]}
        self.assertIn("assets/uml-gpu-guest/libvulkan_orchestella.so", verified_entries)
        self.assertIn("assets/uml-gpu-guest/orchestella_icd.json", verified_entries)

    def test_qa_gpu_backend_rejects_incomplete_empty_or_non_aarch64_guest_icd(self) -> None:
        guest_so = _build_synthetic_aarch64_elf(pt_load_align=4096)
        bad_arch_so = _build_synthetic_aarch64_elf(e_machine=62)  # EM_X86_64

        cases = (
            ("missing_json", {"assets/uml-gpu-guest/libvulkan_orchestella.so": guest_so}),
            ("missing_so", {"assets/uml-gpu-guest/orchestella_icd.json": self._valid_guest_icd_json()}),
            ("empty_so", {
                "assets/uml-gpu-guest/libvulkan_orchestella.so": b"",
                "assets/uml-gpu-guest/orchestella_icd.json": self._valid_guest_icd_json(),
            }),
            ("empty_json", {
                "assets/uml-gpu-guest/libvulkan_orchestella.so": guest_so,
                "assets/uml-gpu-guest/orchestella_icd.json": b"",
            }),
            ("non_elf_so", {
                "assets/uml-gpu-guest/libvulkan_orchestella.so": b"not-an-elf-binary",
                "assets/uml-gpu-guest/orchestella_icd.json": self._valid_guest_icd_json(),
            }),
            ("wrong_arch_so", {
                "assets/uml-gpu-guest/libvulkan_orchestella.so": bad_arch_so,
                "assets/uml-gpu-guest/orchestella_icd.json": self._valid_guest_icd_json(),
            }),
            ("unexpected_extra", {
                "assets/uml-gpu-guest/libvulkan_orchestella.so": guest_so,
                "assets/uml-gpu-guest/orchestella_icd.json": self._valid_guest_icd_json(),
                "assets/uml-gpu-guest/extra.bin": b"stray",
            }),
        )
        for label, extra in cases:
            entries = self._qa_gpu_entries()
            entries.update(extra)
            apk = self._apk(f"qa_gpu_bad_guest_{label}.apk", entries)
            out = self.root / f"qa_gpu_bad_guest_{label}.json"
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                code = gate.main(["--apk", str(apk), "--qa-gpu-backend", "--json", str(out)])
            self.assertEqual(1, code, label)
            payload = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual("fail", payload["status"], label)
            self.assertTrue(payload["problems"], label)

    def test_w04_gpu_backend_requires_and_verifies_shm_capture(self) -> None:
        w04_manifest = (
            "# profile=uml-vk-host-arm64\n"
            "# qa_purpose=w04\n"
            "# vk_xml_tag=v1.4.309\n"
            f"{_sha(self.vk_host)}  libuml_vk_host.so\n"
        ).encode("utf-8")
        entries_missing = self._qa_gpu_entries()
        entries_missing["assets/uml-gpu-backend-v1.sha256"] = w04_manifest
        apk_missing = self._apk("qa_w04_missing_shm.apk", entries_missing)
        out_missing = self.root / "qa_w04_missing_shm.json"
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code_missing = gate.main(["--apk", str(apk_missing), "--qa-gpu-backend", "--json", str(out_missing)])
        self.assertEqual(1, code_missing)
        self.assertIn("SHM_CAPTURE_MISSING", json.loads(out_missing.read_text(encoding="utf-8"))["failure_codes"])

        shm_bin = _build_synthetic_aarch64_elf(pt_load_align=4096)
        entries_ok = dict(entries_missing)
        entries_ok["assets/uml-display-guest/orchestella-shm-capture"] = shm_bin
        entries_ok["assets/uml-display-guest/orchestella-shm-capture.sha256"] = (
            f"{_sha(shm_bin)}  orchestella-shm-capture\n".encode("ascii")
        )
        apk_ok = self._apk("qa_w04_with_shm.apk", entries_ok)
        out_ok = self.root / "qa_w04_with_shm.json"
        with contextlib.redirect_stdout(io.StringIO()):
            code_ok = gate.main(["--apk", str(apk_ok), "--qa-gpu-backend", "--json", str(out_ok)])
        self.assertEqual(0, code_ok)
        verified_entries = {item["entry"] for item in json.loads(out_ok.read_text(encoding="utf-8"))["verified"]}
        self.assertIn("assets/uml-display-guest/orchestella-shm-capture", verified_entries)

    def test_wayland_launcher_requires_w04_paired_digest_and_exact_source(self) -> None:
        base = "assets/uml-display-guest/"
        name = base + "wl-vk"
        capture = _build_synthetic_aarch64_elf(pt_load_align=4096)
        scripts = Path(__file__).resolve().parents[1] / "device-validation"

        def bundle(driver=capture, changed=False):
            out = io.BytesIO()
            out.write(b"#!/usr/bin/python3 -IB\n")
            with zipfile.ZipFile(out, "a", compression=zipfile.ZIP_DEFLATED) as z:
                z.writestr("__main__.py", b"pass" if changed else (scripts / "gfx_wayland_app.py").read_bytes())
                z.writestr("gfx_wayland_window.py", (scripts / "gfx_wayland_window.py").read_bytes())
                z.writestr("icd.so", driver)
            return out.getvalue()

        def check(data, *, w04=True, stale=False, absent=False, extra=False):
            files = {
                base + "orchestella-shm-capture": capture,
                base + "orchestella-shm-capture.sha256": f"{_sha(capture)}  orchestella-shm-capture\n".encode(),
                name: data,
            }
            if not absent:
                files[name + ".sha256"] = f"{_sha(b'stale' if stale else data)}  wl-vk\n".encode()
            if extra:
                files[base + "other"] = data
            with zipfile.ZipFile(self._apk("wl-vk.apk", files)) as apk:
                return gate._check_shm_capture(apk, set(files), allow=True, require=w04)

        valid = bundle()
        problems, verified = check(valid)
        self.assertFalse(problems)
        self.assertIn(name, {item.entry for item in verified})
        for args in (dict(w04=False), dict(stale=True), dict(absent=True), dict(extra=True)):
            self.assertTrue(check(valid, **args)[0])
        for invalid in (bundle(changed=True), bundle(driver=b"bad"), b"bad", valid[:128], bytes(131073)):
            self.assertTrue(check(invalid)[0])


if __name__ == "__main__":
    unittest.main()
