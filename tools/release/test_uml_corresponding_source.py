#!/usr/bin/env python3
"""Unit tests for tools/release/uml_corresponding_source.py (W05-13)."""

from __future__ import annotations

import hashlib
import io
import json
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(__file__).resolve().with_name("uml_corresponding_source.py")
MANIFEST = Path(__file__).resolve().with_name("uml_corresponding_source_manifest.json")


class UmlCorrespondingSourceTest(unittest.TestCase):
    def test_real_repo_check_and_render_table_pass(self) -> None:
        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPT), "check", "--root", str(REPO_ROOT), "--manifest", str(MANIFEST)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)
        self.assertIn("UML_CORRESPONDING_SOURCE_CHECK_OK", proc.stdout)

        table = subprocess.run(
            [sys.executable, "-B", str(SCRIPT), "render-table", "--manifest", str(MANIFEST)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, table.returncode, table.stdout + table.stderr)
        for required in (
            "lib/arm64-v8a/libuml_kernel.so",
            "lib/arm64-v8a/libuml_stub.so",
            "lib/arm64-v8a/libuml_net.so",
            "lib/arm64-v8a/libuml_passt.so",
            "lib/arm64-v8a/liborchestella_uml_pty.so",
            "lib/arm64-v8a/liborchestella_uml_shm.so",
            "alpine-minirootfs-3.22.2-aarch64.tar.gz",
            "lib/arm64-v8a/libuml_kernel_full.so",
            "lib/arm64-v8a/libuml_stub_full.so",
            "lib/arm64-v8a/libuml_vk_host.so",
            "assets/uml-gpu-guest/libvulkan_orchestella.so",
            "assets/uml-display-guest/orchestella-shm-capture",
            "BusyBox-bzip2-LICENSE.txt",
        ):
            self.assertIn(required, table.stdout)

    def test_package_is_deterministic_and_verify_bundle_catches_tamper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tar_a = root / "bundle-a.tar.gz"
            tar_b = root / "bundle-b.tar.gz"
            idx_a = root / "index-a.json"
            idx_b = root / "index-b.json"

            for tar_path, idx_path in ((tar_a, idx_a), (tar_b, idx_b)):
                proc = subprocess.run(
                    [
                        sys.executable,
                        "-B",
                        str(SCRIPT),
                        "package",
                        "--root",
                        str(REPO_ROOT),
                        "--manifest",
                        str(MANIFEST),
                        "--include-qa",
                        "--out-tar",
                        str(tar_path),
                        "--out-index",
                        str(idx_path),
                    ],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)
                self.assertIn("UML_SOURCE_BUNDLE_PACKAGED", proc.stdout)

            self.assertEqual(
                hashlib.sha256(tar_a.read_bytes()).hexdigest(),
                hashlib.sha256(tar_b.read_bytes()).hexdigest(),
                "packaged tarball must be byte-identical across clean invocations",
            )
            self.assertEqual(idx_a.read_bytes(), idx_b.read_bytes())

            verify_ok = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPT),
                    "verify-bundle",
                    "--tar",
                    str(tar_a),
                    "--include-qa",
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, verify_ok.returncode, verify_ok.stdout + verify_ok.stderr)
            self.assertIn("UML_SOURCE_BUNDLE_VERIFIED", verify_ok.stdout)

            # Negative 1: tamper 1 byte in a packaged source member -> fail closed.
            tampered_tar = root / "tampered.tar.gz"
            with tarfile.open(tar_a, "r:gz") as zin, tarfile.open(tampered_tar, "w:gz") as zout:
                for member in zin.getmembers():
                    data = zin.extractfile(member).read() if member.isfile() else b""
                    if member.name.endswith("app/src/main/cpp/uml_pty_jni.cpp"):
                        data = b"// tampered\n" + data[12:]
                        member.size = len(data)
                    zout.addfile(member, io.BytesIO(data) if member.isfile() else None)

            verify_bad = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPT),
                    "verify-bundle",
                    "--tar",
                    str(tampered_tar),
                    "--include-qa",
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, verify_bad.returncode)
            self.assertIn("sha256 mismatch", verify_bad.stdout + verify_bad.stderr)

            # Negative 2: omit a required file (BusyBox-bzip2-LICENSE.txt) -> fail closed.
            missing_tar = root / "missing.tar.gz"
            with tarfile.open(tar_a, "r:gz") as zin, tarfile.open(missing_tar, "w:gz") as zout:
                for member in zin.getmembers():
                    if member.name.endswith("BusyBox-bzip2-LICENSE.txt"):
                        continue
                    data = zin.extractfile(member).read() if member.isfile() else b""
                    zout.addfile(member, io.BytesIO(data) if member.isfile() else None)

            verify_missing = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPT),
                    "verify-bundle",
                    "--tar",
                    str(missing_tar),
                    "--include-qa",
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, verify_missing.returncode)

    def test_check_rejects_pin_drift_and_stripping_open_items_without_signoff(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            clone = Path(tmp) / "repo"
            # Copy only the referenced files into a minimal synthetic checkout.
            manifest_data = json.loads(MANIFEST.read_text(encoding="utf-8"))
            needed = set(manifest_data["notices_and_offers"])
            needed.add("app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java")
            for art in manifest_data["artifacts"]:
                for p in art.get("repo_sources", []):
                    needed.add(p)
                for d in art.get("repo_source_dirs", []):
                    for fp in (REPO_ROOT / d).iterdir():
                        if fp.is_file():
                            needed.add(fp.relative_to(REPO_ROOT).as_posix())
            for rel in sorted(needed):
                dst = clone / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(REPO_ROOT / rel, dst)

            # Negative A: stripping OPEN: markers from NOTICE.UML while manifest still marks OPEN.
            notice = clone / "app/src/main/assets/NOTICE.UML"
            orig_notice = notice.read_text(encoding="utf-8")
            notice.write_text(orig_notice.replace("OPEN:", "CLOSED:"), encoding="utf-8")
            res_open = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "check", "--root", str(clone), "--manifest", str(MANIFEST)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, res_open.returncode)
            self.assertIn("OPEN", res_open.stdout + res_open.stderr)
            notice.write_text(orig_notice, encoding="utf-8")

            # Negative B: mutating 1 hex char in UmlKernelAssets.java PIN_MANIFEST -> fail closed.
            java_file = clone / "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"
            orig_java = java_file.read_text(encoding="utf-8")
            java_file.write_text(orig_java.replace("21e1c3f9", "31e1c3f9", 1), encoding="utf-8")
            res_pin = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "check", "--root", str(clone), "--manifest", str(MANIFEST)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, res_pin.returncode)
            self.assertIn("pin mismatch", (res_pin.stdout + res_pin.stderr).lower())

            # Negative C: tampering BusyBox-bzip2-LICENSE.txt fails via reused check_licenses gate.
            java_file.write_text(orig_java, encoding="utf-8")
            bz_file = clone / "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt"
            bz_orig = bz_file.read_bytes()
            bz_file.write_bytes(b"X" + bz_orig[1:])
            res_bz = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "check", "--root", str(clone), "--manifest", str(MANIFEST)],
                capture_output=True, text=True, check=False,
            )
            self.assertNotEqual(0, res_bz.returncode)
            self.assertIn("BusyBox", res_bz.stdout + res_bz.stderr)


if __name__ == "__main__":
    unittest.main()
