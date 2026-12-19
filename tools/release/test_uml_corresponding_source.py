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
from unittest.mock import patch

import uml_corresponding_source as bundle_tool

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(__file__).resolve().with_name("uml_corresponding_source.py")
MANIFEST = Path(__file__).resolve().with_name("uml_corresponding_source_manifest.json")


class UmlCorrespondingSourceTest(unittest.TestCase):
    def test_public_full_profile_has_a_distinct_source_scope_without_qa(self) -> None:
        manifest = json.loads(MANIFEST.read_bytes())
        with tempfile.TemporaryDirectory() as tmp:
            tar = Path(tmp) / "full.tar.gz"
            index = Path(tmp) / "index.json"
            bundle_tool.package_source_bundle(
                REPO_ROOT, manifest, tar, include_qa=False, include_full_profile=True, out_index=index,
            )
            doc = json.loads(index.read_bytes())
            self.assertEqual("standard+full", doc["scope"])
            ids = {a["artifact_id"] for a in doc["artifacts"]}
            self.assertTrue({"linux-full", "stub_exe_full", "linux-fast", "stub_exe"} <= ids)
            self.assertFalse({"uml-vk-host", "uml-vk-guest-icd", "orchestella-shm-capture"} & ids)
            for source in ("research/uml-full/build-full.sh", "research/uml-full/initramfs/init",
                           "research/uml-full/defconfig-full", bundle_tool.JAVA_REGISTRY_REL):
                self.assertIn(source, doc["files"])
            self.assertFalse(any(path.startswith("tools/uml-vk-host/") for path in doc["files"]))
            self.assertEqual([], bundle_tool.verify_source_bundle(
                tar, include_qa=False, include_full_profile=True, manifest=manifest, root=REPO_ROOT,
            ))
            old = Path(tmp) / "fast.tar.gz"
            bundle_tool.package_source_bundle(REPO_ROOT, manifest, old, include_qa=False)
            errors = bundle_tool.verify_source_bundle(
                old, include_qa=False, include_full_profile=True, manifest=manifest, root=REPO_ROOT,
            )
            self.assertTrue(any("linux-full" in e for e in errors), errors)
            self.assertTrue(any("research/uml-full/build-full.sh" in e for e in errors), errors)

    def test_release_scope_rejects_misclassified_artifacts_or_dropped_recipe(self) -> None:
        for artifact_id, field, value in (
            ("linux-full", "lane", "qa_optional"),
            ("stub_exe_full", "apk_entry", "lib/arm64-v8a/libuml_stub.so"),
            ("linux-full", "repo_sources", ["research/uml-full/manifest.md"]),
            ("uml-vk-host", "lane", "full_optional"),
            ("orchestella-shm-capture", "lane", "standard"),
        ):
            with self.subTest(artifact_id=artifact_id, field=field):
                manifest = json.loads(MANIFEST.read_bytes())
                target = next(a for a in manifest["artifacts"] if a["artifact_id"] == artifact_id)
                target[field] = value
                errors = bundle_tool.check_manifest(REPO_ROOT, manifest)
                self.assertTrue(any(artifact_id in e for e in errors), errors)

    def test_public_full_profile_cannot_skip_pinned_kernel_or_busybox_source(self) -> None:
        manifest = json.loads(MANIFEST.read_bytes())
        for record in manifest["upstream_archives"]:
            if record["filename"].startswith(("linux-um-arm64-source-", "busybox-")):
                with self.subTest(filename=record["filename"]):
                    record["lane"] = "qa_optional"
                    errors = bundle_tool.check_manifest(REPO_ROOT, manifest)
                    self.assertTrue(any(record["filename"] in e for e in errors), errors)
                    record["lane"] = "standard"

    def test_standard_bundle_covers_guest_pty_source_and_toolchain(self) -> None:
        manifest = json.loads(MANIFEST.read_bytes())
        guest = next(a for a in manifest["artifacts"] if a["artifact_id"] == "terminal-pty-guest")
        self.assertEqual("standard", guest["lane"])
        self.assertEqual("terminal_pty_guest", guest["apk_entry"])
        files = bundle_tool._collect_repo_files(REPO_ROOT, manifest, include_qa=False)
        for rel in ("guest-assets/agent/terminal-pty.c", "guest-assets/agent/test_terminal_pty.py",
                    "app/build.gradle.kts", "gradle/libs.versions.toml"):
            self.assertIn(rel, guest["repo_sources"])
            self.assertIn(rel, files)
        current = manifest["historical_9_of_12_boundary"]["candidate_current_source_sha256"]
        current["guest-assets/agent/terminal-pty.c"] = "0" * 64
        errors = bundle_tool.check_manifest(REPO_ROOT, manifest)
        self.assertTrue(any("source sha256 drift for guest-assets/agent/terminal-pty.c" in e
                            for e in errors), errors)
        guest["repo_sources"].remove("gradle/libs.versions.toml")
        errors = bundle_tool.check_manifest(REPO_ROOT, manifest)
        self.assertTrue(any("standard guest PTY" in e for e in errors), errors)

    def test_release_bundle_rejects_reindexed_changes_to_committed_sources(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            root = work / "repo"
            root.mkdir()
            manifest = json.loads(MANIFEST.read_bytes())
            for artifact in manifest["artifacts"]:
                artifact.pop("repo_sources", None)
                artifact.pop("repo_source_dirs", None)
            source_dir = "tools/fixture"
            source_path = f"{source_dir}/nested/source.c"
            manifest["artifacts"][0]["repo_source_dirs"] = [source_dir]
            for rel in manifest["notices_and_offers"] + [source_path]:
                target = root / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b"committed source\n")

            def git(*args: str) -> str:
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

            git("init", "-q")
            # Working-tree conversion must not alter bytes in a source bundle.
            (root / ".gitattributes").write_bytes(b"*.c text eol=crlf\n")
            git("add", ".")
            git("-c", "user.name=Fixture", "-c", "user.email=fixture@localhost",
                "-c", "commit.gpgsign=false", "-c", f"core.hooksPath={work / 'hooks'}",
                "commit", "-qm", "Fixture source")
            revision = git("rev-parse", "HEAD")
            upstream = work / "upstream"
            upstream.mkdir()
            source_archive = upstream / "fixture-source.tar.gz"
            source_archive.write_bytes(b"pinned fixture upstream")
            manifest["upstream_archives"] = [{
                "filename": source_archive.name, "lane": "standard",
                "sha256": hashlib.sha256(source_archive.read_bytes()).hexdigest(),
            }]
            tar = work / "release.tar.gz"
            with patch.object(bundle_tool, "check_manifest", return_value=[]):
                bundle_tool.package_source_bundle(
                    root, manifest, tar, include_qa=True, revision=revision, upstream_dir=upstream,
                )

            with tarfile.open(tar, "r:gz") as archive:
                contents = {
                    member.name.removeprefix(bundle_tool.BUNDLE_PREFIX):
                        (member, archive.extractfile(member).read())
                    for member in archive
                }
            index_name = "CORRESPONDING-SOURCE-INDEX.json"
            self.assertEqual(b"committed source\n", contents[source_path][1])
            for replacement in (b"altered source\n", None):
                with self.subTest(replacement=replacement):
                    adjusted = dict(contents)
                    index = json.loads(contents[index_name][1])
                    if replacement is None:
                        del adjusted[source_path]
                        del index["files"][source_path]
                        index["file_count"] -= 1
                    else:
                        adjusted[source_path] = (contents[source_path][0], replacement)
                        index["files"][source_path] = {
                            "bytes": len(replacement), "sha256": hashlib.sha256(replacement).hexdigest(),
                        }
                    adjusted[index_name] = (contents[index_name][0], json.dumps(index).encode())
                    sums = "".join(
                        f"{hashlib.sha256(data).hexdigest()}  {name}\n"
                        for name, (_, data) in sorted(adjusted.items()) if name != "SHA256SUMS"
                    ).encode()
                    adjusted["SHA256SUMS"] = (contents["SHA256SUMS"][0], sums)
                    tampered = work / "tampered.tar.gz"
                    with tarfile.open(tampered, "w:gz") as archive:
                        for info, data in adjusted.values():
                            member = tarfile.TarInfo(info.name)
                            member.mode = info.mode
                            member.size = len(data)
                            archive.addfile(member, io.BytesIO(data))
                    errors = bundle_tool.verify_source_bundle(
                        tampered, include_qa=True, manifest=manifest, root=root, revision=revision,
                    )
                    self.assertIn(f"bundle repository source differs from the Git revision: {source_path}", errors)
                    self.assertFalse(any("SHA256SUMS inventory" in error for error in errors), errors)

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
            "terminal_pty_guest",
            "udp_relay_guest",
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

            strict_verify = subprocess.run(
                [
                    sys.executable, "-B", str(SCRIPT), "verify-bundle", "--tar", str(tar_a),
                    "--include-qa", "--require-complete", "--revision", "a" * 40,
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, strict_verify.returncode)
            self.assertIn("does not contain release corresponding source", strict_verify.stderr)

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
            stale_manifest = Path(tmp) / "stale-manifest.json"
            manifest_data["open_items"]["open_1_linux_fast_cross_path"].update(
                status="OPEN", notice_marker="OPEN: test marker that should have been preserved",
            )
            stale_manifest.write_text(json.dumps(manifest_data), encoding="utf-8")
            res_open = subprocess.run(
                [sys.executable, "-B", str(SCRIPT), "check", "--root", str(clone), "--manifest", str(stale_manifest)],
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
            old_pin = next(a["sha256"] for a in manifest_data["artifacts"] if a["artifact_id"] == "linux-fast")
            new_pin = ("0" if old_pin[0] != "0" else "1") + old_pin[1:]
            java_file.write_text(orig_java.replace(old_pin, new_pin, 1), encoding="utf-8")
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
