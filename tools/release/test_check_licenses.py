#!/usr/bin/env python3
"""Tests for tools/release/check_licenses.py (standard library only)."""

from __future__ import annotations

import json
import hashlib
import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("check_licenses.py")

NOTICE_QEMU = (
    "See guest-assets/SOURCE-OFFER.txt, docs/adr/0014-licensing.md section 3 "
    "and tools/qemu-android/gpl/QEMU-GPL-SOURCES.md.\n"
)
NOTICE_UML = (
    "UML engine components ship in the main APK. The written-offer text for "
    "the guest-runtime assets is guest-assets/SOURCE-OFFER.txt; the UML "
    "components ride the same written-offer channel.\n"
    "BusyBox bzip2 notice: licenses/BusyBox-bzip2-LICENSE.txt (verbatim upstream file).\n"
    "Optional QA GPU backend: lib/arm64-v8a/libuml_vk_host.so using "
    "KhronosGroup/Vulkan-Headers v1.4.309 (Apache-2.0 OR MIT).\n"
)
UML_GPL_SOURCES_MD = (
    NOTICE_UML
    + "Archive member: busybox-1.37.0/archival/libarchive/bz/LICENSE, SHA-256 "
    + "b5a136ed67798e51fe2e0ca0b2a21cb01b904ff0c9f7d563a6292e276607e58f.\n"
)
REAL_BZIP2_LICENSE = (
    Path(__file__).resolve().parents[2]
    / "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt"
).read_bytes()
UML_BUILD_INPUTS = (
    "schema=uml-build-inputs-1\n"
    "gpu_backend_host_apk_entry=lib/arm64-v8a/libuml_vk_host.so\n"
    "gpu_backend_vulkan_headers_repo=KhronosGroup/Vulkan-Headers\n"
    "gpu_backend_vulkan_headers_tag=v1.4.309\n"
)
GPU_BACKEND_LOCK = {
    "profile": "uml-vk-host-arm64",
    "schema_version": 1,
    "upstream_vulkan_headers": {
        "repo": "https://github.com/KhronosGroup/Vulkan-Headers",
        "tag": "v1.4.309",
        "commit": "952f776f6573aafbb62ea717d871cd1d6816c387",
        "license": "Apache-2.0 OR MIT",
        "vk_xml_path": "registry/vk.xml",
        "vk_xml_sha256": "26a2b1c954526c92fb4e2178e1b3ed3eddfacd6f1b64897c0e7ef6feebf30c82",
    },
    "host_binary": {
        "artifact_name": "uml-vk-host",
        "apk_lib_name": "libuml_vk_host.so",
        "license": "GPL-3.0-or-later",
        "pt_load_align_min": 16384,
        "require_relro": True,
        "forbidden_dt_needed": ["libvulkan.so"],
        "sha256": "",
        "size_bytes": 0,
    },
}
NOTICE_GUEST = (
    "The agent is statically linked with musl 1.2.6-r2.\n"
    "Musl pin: tools/phase5/guest-agent-inputs.lock.json.\n"
    "The initramfs uses guest-assets/inputs/inputs.lock with "
    "MUSL_VERSION=1.2.5.\n"
)
GPL_SOURCES = (
    "## musl and compiler runtime\n"
    "\n"
    "- Version: `1.2.5`\n"
    "- Corresponding source: https://musl.libc.org/releases/musl-1.2.5.tar.gz\n"
    "\n"
    "Project code is GPL-3.0-or-later. Inputs: "
    "guest-assets/inputs/inputs.lock.\n"
)
AGENT_LOCK = {
    "schema": 1,
    "provenance": {
        "packages": [
            {"name": "musl", "version": "1.2.6-r2"},
            {"name": "musl-dev", "version": "1.2.6-r2"},
        ]
    },
}
MANIFEST_FILES = [
    "LICENSE",
    "app/src/main/assets/NOTICE.QEMU",
    "app/src/main/assets/NOTICE.UML",
    "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt",
    "app/src/main/assets/UML-BUILD-INPUTS",
    "app/src/main/assets/UML-GPL-SOURCES.md",
    "app/src/main/assets/NOTICE.GUEST-RUNTIME",
    "app/src/main/assets/QEMU-GPL-SOURCES.md",
    "app/src/main/assets/QEMU-BUILD-INPUTS",
    "app/src/main/assets/LICENSE.GPL-2.0",
    "guest-assets/GPL-SOURCES.md",
    "guest-assets/SOURCE-OFFER.txt",
    "guest-assets/inputs/inputs.lock",
    "tools/qemu-android/gpl/QEMU-GPL-SOURCES.md",
    "tools/qemu-android/gpl/QEMU-BUILD-INPUTS",
    "tools/qemu-android/gpl/LICENSE.GPL-2.0",
    "tools/qemu-android/gpl/NOTICE.QEMU",
]


def write(root: Path, rel: str, text: str) -> None:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


_S = importlib.util.spec_from_file_location("candidate_licenses", SCRIPT)
_MODULE = importlib.util.module_from_spec(_S)
_S.loader.exec_module(_MODULE)


class LicenseCheckTests(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        write(
            self.root,
            "LICENSE",
            "GNU GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007\n",
        )
        write(self.root, "app/src/main/assets/NOTICE.QEMU", NOTICE_QEMU)
        write(self.root, "app/src/main/assets/NOTICE.UML", NOTICE_UML)
        bzip2_lic = self.root / "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt"
        bzip2_lic.parent.mkdir(parents=True, exist_ok=True)
        bzip2_lic.write_bytes(REAL_BZIP2_LICENSE)
        write(self.root, "app/src/main/assets/UML-BUILD-INPUTS", UML_BUILD_INPUTS)
        write(self.root, "app/src/main/assets/UML-GPL-SOURCES.md", UML_GPL_SOURCES_MD)
        write(self.root, "app/src/main/assets/NOTICE.GUEST-RUNTIME", NOTICE_GUEST)
        write(self.root, "app/src/main/assets/QEMU-GPL-SOURCES.md", NOTICE_QEMU)
        write(
            self.root,
            "app/src/main/assets/NOTICE.PHASE5",
            "Original project modules are GPL-3.0-or-later.\n",
        )
        write(self.root, "app/src/main/assets/QEMU-BUILD-INPUTS", "schema=1\n")
        write(self.root, "app/src/main/assets/LICENSE.GPL-2.0", "GPLv2\n")
        write(self.root, "guest-assets/GPL-SOURCES.md", GPL_SOURCES)
        write(self.root, "guest-assets/SOURCE-OFFER.txt", "See GPL-SOURCES.md.\n")
        write(
            self.root,
            "guest-assets/inputs/inputs.lock",
            "MUSL_VERSION=1.2.5\n",
        )
        write(
            self.root,
            "tools/phase5/guest-agent-inputs.lock.json",
            json.dumps(AGENT_LOCK),
        )
        write(
            self.root,
            "tools/qemu-android/gpl/QEMU-GPL-SOURCES.md",
            NOTICE_QEMU,
        )
        write(self.root, "tools/qemu-android/gpl/QEMU-BUILD-INPUTS", "schema=1\n")
        write(self.root, "tools/qemu-android/gpl/LICENSE.GPL-2.0", "GPLv2\n")
        write(self.root, "tools/qemu-android/gpl/NOTICE.QEMU", NOTICE_QEMU)
        write(self.root, "docs/adr/0014-licensing.md", "# ADR-0014\n")
        write(
            self.root,
            "guest-assets/display/display-relay.py",
            "# SPDX-License-Identifier: GPL-3.0-or-later\n",
        )
        write(
            self.root,
            "guest-assets/initramfs/init",
            "# SPDX-License-Identifier: GPL-3.0-or-later\n",
        )
        write(
            self.root,
            "tools/uml-vk-host/uml-vk-host.lock.json",
            json.dumps(GPU_BACKEND_LOCK),
        )
        for src_name in (
            "uml_vk_host.c",
            "uml_vk_host_cmd.inc",
            "uml_vk_handles.h",
            "uml_vk_handles.c",
            "uml_vk_quota.h",
            "uml_vk_quota.c",
            "uml_vk_probe.h",
            "uml_vk_probe.c",
            "vk_remoting_proto.h",
        ):
            write(
                self.root,
                f"tools/uml-vk-host/src/{src_name}",
                "/* SPDX-License-Identifier: GPL-3.0-or-later */\n",
            )
        for icd_src_name in (
            "uml_vk_config.c",
            "uml_vk_config.h",
            "uml_vk_guest_icd.c",
            "uml_vk_icd_cmd.inc",
            "uml_vk_wsi_wayland.inc",
        ):
            write(
                self.root,
                f"tools/uml-vk-guest-icd/src/{icd_src_name}",
                "/* SPDX-License-Identifier: GPL-3.0-or-later */\n",
            )
        write(
            self.root,
            "app/src/main/cpp/uml_shm_jni.cpp",
            "/* SPDX-License-Identifier: GPL-3.0-or-later */\n",
        )
        for shm_src_name in (
            "uml_shm_capture_core.c",
            "uml_shm_capture_core.h",
            "uml_shm_capture_main.c",
        ):
            write(
                self.root,
                f"tools/uml-shm-capture/src/{shm_src_name}",
                "/* SPDX-License-Identifier: GPL-3.0-or-later */\n",
            )
        write(
            self.root,
            "tools/release/release_bundle_manifest.json",
            json.dumps({"schema": 1, "files": MANIFEST_FILES}),
        )

        # Synthetic known-good sources only; never rewrite the real receipt.
        fields=[]
        for key, canonical in _MODULE.UML_SOURCE_FIELDS.items():
            p=self.root/canonical
            if not p.exists():
                write(self.root,canonical,"# SPDX-License-Identifier: GPL-3.0-or-later\n")
            fields.extend([key+"="+canonical,key+"_sha256="+hashlib.sha256(p.read_bytes()).hexdigest()])
        artifact={k:hashlib.sha256(("fixture-only:"+k).encode()).hexdigest()
                  for k in set(_MODULE.NOTICE_PIN_SEQUENCE+_MODULE.JAVA_PIN_SEQUENCE)}
        for key in sorted(artifact):
            if key!="full_config_from_manifest":fields.append(key+"_sha256="+artifact[key])
        write(self.root,"app/src/main/assets/NOTICE.UML",NOTICE_UML+"\n".join(artifact[k] for k in _MODULE.NOTICE_PIN_SEQUENCE)+"\n")
        write(self.root,_MODULE.JAVA_REGISTRY,"// SPDX-License-Identifier: GPL-3.0-or-later\n"+"\n".join(artifact[k] for k in _MODULE.JAVA_PIN_SEQUENCE)+"\n")
        fc=artifact["full_config_from_manifest"]
        write(self.root,"research/uml-full/manifest.md","| "+chr(96)+"kernel-full.config"+chr(96)+" | 5 | "+fc+" | "+fc+" |\n")
        write(self.root,"app/src/main/assets/UML-BUILD-INPUTS",UML_BUILD_INPUTS+"\n".join(fields)+"\n")

    def mutate_test_digest(self,relative,original):
        p=self.root/relative;s=p.read_text(encoding="utf8")
        self.assertIn(original,s)
        p.write_text(s.replace(original,("0" if original[0]!="0" else "1")+original[1:],1),encoding="utf8")
    def test_notice_one_digit(self):
        self.mutate_test_digest("app/src/main/assets/NOTICE.UML",hashlib.sha256(b"fixture-only:uml_kernel").hexdigest())
        self.assert_failure(self.run_check(),"FAIL  UML registry digests app/src/main/assets/NOTICE.UML")
    def test_java_one_digit(self):
        self.mutate_test_digest(_MODULE.JAVA_REGISTRY,hashlib.sha256(b"fixture-only:uml_kernel").hexdigest())
        self.assert_failure(self.run_check(),"FAIL  UML registry digests "+_MODULE.JAVA_REGISTRY)
    def test_build_receipt_product_one_digit(self):
        self.mutate_test_digest("app/src/main/assets/UML-BUILD-INPUTS",hashlib.sha256(b"fixture-only:uml_kernel").hexdigest())
        self.assert_failure(self.run_check(),"FAIL  UML registry digests app/src/main/assets/NOTICE.UML")

    def test_source_receipt_single_digest_digit(self) -> None:
        rec=self.root/"app/src/main/assets/UML-BUILD-INPUTS"
        text=rec.read_text(encoding="utf-8"); key="uml_pty_jni_source_sha256="
        i=text.index(key)+len(key); rec.write_text(text[:i]+("1" if text[i]=="0" else "0")+text[i+1:],encoding="utf-8")
        self.assert_failure(self.run_check(),"FAIL  UML source receipt uml_pty_jni_source matches raw source bytes")

    def test_guest_pty_source_drift_is_not_covered_by_an_unchanged_jni_receipt(self) -> None:
        (self.root / "guest-assets/agent/terminal-pty.c").write_bytes(b"/* unexpected source */\n")
        self.assert_failure(
            self.run_check(),
            "FAIL  UML source receipt terminal_pty_guest_source matches raw source bytes",
        )

    def test_source_receipt_duplicate(self) -> None:
        with (self.root/"app/src/main/assets/UML-BUILD-INPUTS").open("a",encoding="utf8") as f: f.write("schema=another\n")
        self.assert_failure(self.run_check(),"FAIL  UML source receipt is readable and unambiguous")

    def test_source_receipt_path_substitution(self) -> None:
        rec=self.root/"app/src/main/assets/UML-BUILD-INPUTS";text=rec.read_text(encoding="utf8")
        rec.write_text(text.replace("uml_pty_jni_source=app/","uml_pty_jni_source=../",1),encoding="utf8")
        self.assert_failure(self.run_check(),"FAIL  UML source receipt uml_pty_jni_source matches the required path")

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def run_check(self) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(self.root)],
            capture_output=True,
            text=True,
            check=False,
        )

    def assert_failure(self, result: subprocess.CompletedProcess[str], text: str) -> None:
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn(text, result.stdout)

    def test_valid_fixture_passes(self) -> None:
        result = self.run_check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("SUMMARY:", result.stdout)
        self.assertIn("0 failed", result.stdout)

    def test_notice_musl_mismatch_fails(self) -> None:
        path = self.root / "app/src/main/assets/NOTICE.GUEST-RUNTIME"
        path.write_text(NOTICE_GUEST.replace("1.2.6-r2", "1.2.5"), encoding="utf-8")
        self.assert_failure(
            self.run_check(),
            "FAIL  NOTICE.GUEST-RUNTIME musl package matches the guest-agent lock",
        )

    def test_gpl_sources_musl_mismatch_fails(self) -> None:
        path = self.root / "guest-assets/GPL-SOURCES.md"
        path.write_text(
            GPL_SOURCES.replace("1.2.5", "1.2.6"), encoding="utf-8"
        )
        self.assert_failure(
            self.run_check(),
            "FAIL  GPL-SOURCES.md initramfs musl matches inputs.lock",
        )

    def test_broken_reference_fails(self) -> None:
        path = self.root / "app/src/main/assets/NOTICE.QEMU"
        path.write_text(
            NOTICE_QEMU + "guest-assets/does-not-exist.txt\n", encoding="utf-8"
        )
        self.assert_failure(
            self.run_check(),
            "guest-assets/does-not-exist.txt",
        )

    def test_missing_required_file_fails(self) -> None:
        (self.root / "guest-assets/SOURCE-OFFER.txt").unlink()
        self.assert_failure(
            self.run_check(),
            "FAIL  required file exists: guest-assets/SOURCE-OFFER.txt",
        )

    def test_manifest_missing_notice_fails(self) -> None:
        manifest_path = self.root / "tools/release/release_bundle_manifest.json"
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        data["files"] = [
            rel
            for rel in data["files"]
            if not rel.endswith("NOTICE.QEMU")
        ]
        manifest_path.write_text(json.dumps(data), encoding="utf-8")
        self.assert_failure(
            self.run_check(),
            "FAIL  release bundle manifest includes NOTICE.QEMU",
        )

    def test_manifest_entry_missing_fails(self) -> None:
        manifest_path = self.root / "tools/release/release_bundle_manifest.json"
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        data["files"].append("guest-assets/missing.bin")
        manifest_path.write_text(json.dumps(data), encoding="utf-8")
        self.assert_failure(
            self.run_check(),
            "FAIL  every release bundle manifest file exists",
        )

    def test_apache_spdx_in_project_source_fails(self) -> None:
        path = self.root / "guest-assets/display/display-relay.py"
        path.write_text("# SPDX-License-Identifier: Apache-2.0\n", encoding="utf-8")
        self.assert_failure(
            self.run_check(),
            "FAIL  project source carries GPL-3.0-or-later SPDX: guest-assets/display/display-relay.py",
        )

    def test_non_gpl3_license_fails(self) -> None:
        (self.root / "LICENSE").write_text(
            "Apache License\nVersion 2.0\n", encoding="utf-8"
        )
        self.assert_failure(
            self.run_check(),
            "FAIL  root LICENSE is the GNU GPL version 3 text",
        )

    def test_gpu_backend_lock_bad_license_fails(self) -> None:
        bad = json.loads(json.dumps(GPU_BACKEND_LOCK))
        bad["upstream_vulkan_headers"]["license"] = "Proprietary"
        write(self.root, "tools/uml-vk-host/uml-vk-host.lock.json", json.dumps(bad))
        self.assert_failure(
            self.run_check(),
            "FAIL  uml-vk-host.lock.json locks Vulkan-Headers license",
        )

    def test_gpu_backend_lock_bad_alignment_fails(self) -> None:
        bad = json.loads(json.dumps(GPU_BACKEND_LOCK))
        bad["host_binary"]["pt_load_align_min"] = 4096
        write(self.root, "tools/uml-vk-host/uml-vk-host.lock.json", json.dumps(bad))
        self.assert_failure(
            self.run_check(),
            "FAIL  uml-vk-host.lock.json enforces 16 KB PT_LOAD alignment",
        )

    def test_gpu_backend_lock_vk_xml_sha_mismatch_fails(self) -> None:
        bad = json.loads(json.dumps(GPU_BACKEND_LOCK))
        bad["upstream_vulkan_headers"]["vk_xml_sha256"] = "0" * 64
        write(self.root, "tools/uml-vk-host/uml-vk-host.lock.json", json.dumps(bad))
        self.assert_failure(
            self.run_check(),
            "FAIL  uml-vk-host.lock.json locks registry/vk.xml sha256",
        )

    def test_gpu_backend_host_source_missing_spdx_fails(self) -> None:
        write(self.root, "tools/uml-vk-host/src/uml_vk_host.c", "/* no spdx */\n")
        self.assert_failure(
            self.run_check(),
            "FAIL  project source carries GPL-3.0-or-later SPDX: tools/uml-vk-host/src/uml_vk_host.c",
        )

    def test_gpu_backend_auxiliary_src_missing_spdx_fails(self) -> None:
        for rel in (
            "tools/uml-vk-host/src/uml_vk_host_cmd.inc",
            "tools/uml-vk-host/src/vk_remoting_proto.h",
            "tools/uml-vk-host/src/uml_vk_quota.c",
        ):
            write(self.root, rel, "/* missing spdx */\n")
            try:
                self.assert_failure(
                    self.run_check(),
                    f"FAIL  project source carries GPL-3.0-or-later SPDX: {rel}",
                )
            finally:
                write(self.root, rel, "/* SPDX-License-Identifier: GPL-3.0-or-later */\n")

    def test_gpu_guest_icd_source_missing_spdx_fails(self) -> None:
        rel = "tools/uml-vk-guest-icd/src/uml_vk_guest_icd.c"
        write(self.root, rel, "/* missing spdx */\n")
        self.assert_failure(
            self.run_check(),
            f"FAIL  project source carries GPL-3.0-or-later SPDX: {rel}",
        )

    def test_gpu_backend_missing_notice_attribution_fails(self) -> None:
        write(
            self.root,
            "app/src/main/assets/NOTICE.UML",
            "UML engine components ship in the main APK.\n",
        )
        self.assert_failure(
            self.run_check(),
            "FAIL  app/src/main/assets/NOTICE.UML declares libuml_vk_host.so and Vulkan-Headers v1.4.309",
        )

    def test_busybox_bzip2_license_tamper_fails(self) -> None:
        bzip2_lic = self.root / "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt"
        bzip2_lic.write_bytes(b"X" + REAL_BZIP2_LICENSE[1:])
        self.assert_failure(
            self.run_check(),
            "FAIL  BusyBox-bzip2-LICENSE.txt matches pinned upstream bytes",
        )

    def test_busybox_bzip2_notice_reference_missing_fails(self) -> None:
        text = (self.root / "app/src/main/assets/NOTICE.UML").read_text(encoding="utf-8")
        (self.root / "app/src/main/assets/NOTICE.UML").write_text(
            text.replace("licenses/BusyBox-bzip2-LICENSE.txt", "licenses/old.txt"),
            encoding="utf-8",
        )
        self.assert_failure(
            self.run_check(),
            "FAIL  app/src/main/assets/NOTICE.UML references licenses/BusyBox-bzip2-LICENSE.txt",
        )

    def test_candidate_build_inputs_override_leaves_historical_untouched(self) -> None:
        hist = self.root / "app/src/main/assets/UML-BUILD-INPUTS"
        hist_text = hist.read_text(encoding="utf-8")
        cand = self.root / "candidate-inputs.txt"
        cand.write_text(hist_text, encoding="utf-8")
        # Break the historical receipt while keeping the candidate receipt intact.
        key = "uml_pty_jni_source_sha256="
        i = hist_text.index(key) + len(key)
        hist.write_text(
            hist_text[:i] + ("1" if hist_text[i] == "0" else "0") + hist_text[i + 1 :],
            encoding="utf-8",
        )
        res_hist = self.run_check()
        self.assertNotEqual(res_hist.returncode, 0)
        res_cand = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--root",
                str(self.root),
                "--uml-build-inputs",
                "candidate-inputs.txt",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(res_cand.returncode, 0, res_cand.stdout + res_cand.stderr)

    def test_real_repo_packaged_and_candidate_receipts_pass(self) -> None:
        repo_root = Path(__file__).resolve().parents[2]
        res_packaged = subprocess.run(
            [sys.executable, "-B", str(SCRIPT), "--root", str(repo_root)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, res_packaged.returncode, res_packaged.stdout + res_packaged.stderr)
        window_check = ("PASS  project source carries GPL-3.0-or-later SPDX: "
                        "tools/uml-vk-guest-icd/src/uml_vk_qa_window.h")
        blend_check = ("PASS  project source carries GPL-3.0-or-later SPDX: "
                       "tools/uml-vk-guest-icd/src/uml_desktop_blend.c")
        pixels_check = ("PASS  project source carries GPL-3.0-or-later SPDX: "
                        "tools/uml-vk-guest-icd/src/uml_vk_shm_pixels.h")
        self.assertIn(window_check, res_packaged.stdout)
        self.assertIn(blend_check, res_packaged.stdout)
        self.assertIn(pixels_check, res_packaged.stdout)
        self.assertIn("SUMMARY: 130 passed, 0 failed", res_packaged.stdout)
        self.assertIn("PASS  UML source receipt terminal_pty_guest_source matches raw source bytes",
                      res_packaged.stdout)
        self.assertIn("PASS  UML source receipt udp_relay_guest_source matches raw source bytes",
                      res_packaged.stdout)

        res_cand = subprocess.run(
            [
                sys.executable,
                "-B",
                str(SCRIPT),
                "--root",
                str(repo_root),
                "--uml-build-inputs",
                "tools/release/candidate-uml-build-inputs.txt",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, res_cand.returncode, res_cand.stdout + res_cand.stderr)
        self.assertIn(window_check, res_cand.stdout)
        self.assertIn(blend_check, res_cand.stdout)
        self.assertIn(pixels_check, res_cand.stdout)
        self.assertIn("SUMMARY: 130 passed, 0 failed", res_cand.stdout)
        self.assertIn("PASS  UML source receipt terminal_pty_guest_source matches raw source bytes",
                      res_cand.stdout)
        self.assertIn("PASS  UML source receipt udp_relay_guest_source matches raw source bytes",
                      res_cand.stdout)


if __name__ == "__main__":
    unittest.main()
