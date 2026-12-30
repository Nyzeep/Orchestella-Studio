#!/usr/bin/env python3
"""Unit tests for tools/release/verify_three_apk_isolation.py (W05-14)."""

from __future__ import annotations

import hashlib
import io
import json
import os
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ci"))

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(__file__).resolve().with_name("verify_three_apk_isolation.py")
ASSETS_DIR = REPO_ROOT / "app/src/main/assets"


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _build_axml(
    *,
    package: str,
    version_name: str,
    version_code: int | None = None,
    extract_native_libs: bool | None = True,
    instrumentations: list[tuple[str, str]] = (),
) -> bytes:
    """Build a valid UTF-16LE Android binary XML for <manifest>, <application>, <instrumentation>."""
    strings: list[str] = [
        "http://schemas.android.com/apk/res/android",
        "manifest",
        "package",
        "versionName",
        "versionCode",
        "application",
        "extractNativeLibs",
        "instrumentation",
        "name",
        "targetPackage",
        package,
        version_name,
    ]
    for probe_name, target_pkg in instrumentations:
        for val in (probe_name, target_pkg):
            if val not in strings:
                strings.append(val)
    idx = {s: i for i, s in enumerate(strings)}

    # Resource IDs parallel to string pool (0 for non-attr names).
    res_map = {
        "versionName": 0x0101021C,
        "versionCode": 0x0101021B,
        "extractNativeLibs": 0x010104EA,
        "name": 0x01010003,
        "targetPackage": 0x01010021,
    }
    res_ids = [res_map.get(s, 0) for s in strings]

    pool_data = bytearray()
    offsets: list[int] = []
    for s in strings:
        offsets.append(len(pool_data))
        encoded = s.encode("utf-16-le")
        pool_data += struct.pack("<H", len(s)) + encoded + b"\x00\x00"
    while len(pool_data) % 4 != 0:
        pool_data += b"\x00"

    sp_hdr_size = 28
    strings_start = sp_hdr_size + 4 * len(strings)
    sp_size = strings_start + len(pool_data)
    sp_chunk = (
        struct.pack("<HHIIIIII", 0x0001, sp_hdr_size, sp_size, len(strings), 0, 0, strings_start, 0)
        + b"".join(struct.pack("<I", o) for o in offsets)
        + bytes(pool_data)
    )
    res_chunk = struct.pack("<HHI", 0x0180, 8, 8 + 4 * len(res_ids)) + b"".join(
        struct.pack("<I", rid) for rid in res_ids
    )

    def attr_str(ns: int, name_s: str, val_s: str) -> bytes:
        v_idx = idx[val_s]
        return struct.pack("<iiiHBBi", ns, idx[name_s], v_idx, 8, 0, 0x03, v_idx)

    def attr_bool(ns: int, name_s: str, val: bool) -> bytes:
        return struct.pack("<iiiHBBi", ns, idx[name_s], -1, 8, 0, 0x12, -1 if val else 0)

    def start_elem(name_s: str, attrs: list[bytes]) -> bytes:
        body = struct.pack("<iiHHHHHH", -1, idx[name_s], 20, 20, len(attrs), 0, 0, 0) + b"".join(attrs)
        hdr = struct.pack("<HHIIii", 0x0102, 16, 16 + len(body), 1, -1, 0)[:16]
        return hdr + body

    def end_elem(name_s: str) -> bytes:
        return struct.pack("<HHIIiii", 0x0103, 16, 24, 1, -1, -1, idx[name_s])

    ns_android = idx["http://schemas.android.com/apk/res/android"]
    attrs = [
        attr_str(-1, "package", package),
        attr_str(ns_android, "versionName", version_name),
    ]
    if version_code is not None:
        # Compiled versionCode is a typed integer without a raw string.
        attrs.append(struct.pack("<iiiHBBi", ns_android, idx["versionCode"], -1, 8, 0, 0x10, version_code))
    chunks: list[bytes] = [start_elem("manifest", attrs)]
    app_attrs = [attr_bool(ns_android, "extractNativeLibs", extract_native_libs)] if extract_native_libs is not None else []
    chunks.append(start_elem("application", app_attrs))
    chunks.append(end_elem("application"))
    for probe_name, target_pkg in instrumentations:
        chunks.append(
            start_elem(
                "instrumentation",
                [
                    attr_str(ns_android, "name", probe_name),
                    attr_str(ns_android, "targetPackage", target_pkg),
                ],
            )
        )
        chunks.append(end_elem("instrumentation"))
    chunks.append(end_elem("manifest"))

    body = sp_chunk + res_chunk + b"".join(chunks)
    return struct.pack("<HHI", 0x0003, 8, 8 + len(body)) + body


def _build_dex(descriptors: list[str]) -> bytes:
    """Build a minimal valid DEX file defining the given class descriptors."""
    sorted_desc = sorted(set(descriptors))
    # string_ids -> strings encoded with uleb128 length + utf-8 + NUL
    str_data = bytearray()
    str_offsets: list[int] = []
    # Leave header (112) + string_ids + type_ids + class_defs before string data
    header_size = 112
    n = len(sorted_desc)
    string_ids_off = header_size
    type_ids_off = string_ids_off + 4 * n
    class_defs_off = type_ids_off + 4 * n
    data_off = class_defs_off + 32 * n

    for desc in sorted_desc:
        str_offsets.append(data_off + len(str_data))
        b = desc.encode("utf-8")
        str_data.append(len(b))  # valid uleb128 for len < 128
        str_data.extend(b + b"\x00")
    while (data_off + len(str_data)) % 4 != 0:
        str_data.append(0)

    total_size = data_off + len(str_data)
    string_ids = b"".join(struct.pack("<I", off) for off in str_offsets)
    type_ids = b"".join(struct.pack("<I", i) for i in range(n))
    class_defs = b"".join(
        struct.pack("<IIIIIIII", i, 1, 0xFFFFFFFF, 0, 0xFFFFFFFF, 0, 0, 0)
        for i in range(n)
    )

    header = bytearray(header_size)
    header[0:8] = b"dex\n035\x00"
    struct.pack_into("<I", header, 32, total_size)
    struct.pack_into("<I", header, 36, header_size)
    struct.pack_into("<I", header, 40, 0x12345678)
    struct.pack_into("<II", header, 56, n, string_ids_off)
    struct.pack_into("<II", header, 64, n, type_ids_off)
    struct.pack_into("<II", header, 96, n, class_defs_off)
    struct.pack_into("<II", header, 104, len(str_data), data_off)
    return bytes(header) + string_ids + type_ids + class_defs + bytes(str_data)


def _build_elf64(*, align: int = 16384, dt_needed: tuple[str, ...] = ("libc.so", "libdl.so")) -> bytes:
    st = bytearray(b"\x00")
    offs = []
    for lib in dt_needed:
        offs.append(len(st))
        st.extend(lib.encode("utf-8") + b"\x00")
    st_off, dyn_off = 512, 1024
    dyn = [(5, st_off), (10, len(st)), (0x6FFFFFFB, 0x1)] + [(1, o) for o in offs] + [(0, 0)]
    dyn_b = b"".join(struct.pack("<qQ", t, v) for t, v in dyn)
    sz = dyn_off + len(dyn_b)
    ph = b"".join([
        struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, sz, sz, align),
        struct.pack("<IIQQQQQQ", 2, 6, dyn_off, dyn_off, dyn_off, len(dyn_b), len(dyn_b), 8),
        struct.pack("<IIQQQQQQ", 0x6474E552, 4, dyn_off, dyn_off, dyn_off, len(dyn_b), len(dyn_b), 1),
    ])
    eh = struct.pack(
        "<16sHHIQQQIHHHHHH",
        b"\x7fELF" + bytes([2, 1, 1, 0]) + b"\x00" * 8,
        3, 183, 1, 0, 64, 0, 0, 64, 56, 3, 0, 0, 0,
    )
    buf = bytearray(sz)
    buf[0:len(eh)] = eh
    buf[64:64 + len(ph)] = ph
    buf[st_off:st_off + len(st)] = st
    buf[dyn_off:dyn_off + len(dyn_b)] = dyn_b
    return bytes(buf)


def _write_apk(path: Path, entries: dict[str, bytes]) -> Path:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as z:
        for name, data in entries.items():
            z.writestr(name, data)
    return path


class VerifyThreeApkIsolationTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.elf_ok = _build_elf64()
        self.notice_uml = (ASSETS_DIR / "NOTICE.UML").read_bytes()
        self.uml_sources = (ASSETS_DIR / "UML-GPL-SOURCES.md").read_bytes()
        self.bzip2_lic = (ASSETS_DIR / "licenses/BusyBox-bzip2-LICENSE.txt").read_bytes()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _standard_entries(self) -> dict[str, bytes]:
        fast = (
            f"{_sha(self.elf_ok)}  libuml_kernel.so\n"
            f"{_sha(self.elf_ok)}  libuml_stub.so\n"
            f"{_sha(b'rootfs')}  alpine-minirootfs-3.22.2-aarch64.tar.gz\n"
        ).encode("utf-8")
        net = (
            f"{_sha(self.elf_ok)}  libuml_net.so\n"
            f"{_sha(self.elf_ok)}  libuml_passt.so\n"
        ).encode("utf-8")
        return {
            "AndroidManifest.xml": _build_axml(
                package="io.github.nyzeep.orchestella",
                version_name="0.7.0",
                extract_native_libs=True,
            ),
            "classes.dex": _build_dex(["Lio/github/nyzeep/orchestella/MainActivity;"]),
            "lib/arm64-v8a/libuml_kernel.so": self.elf_ok,
            "lib/arm64-v8a/libuml_stub.so": self.elf_ok,
            "lib/arm64-v8a/libuml_net.so": self.elf_ok,
            "lib/arm64-v8a/libuml_passt.so": self.elf_ok,
            "alpine-minirootfs-3.22.2-aarch64.tar.gz": b"rootfs",
            "assets/uml-fast-profile-v1.sha256": fast,
            "assets/uml-net-helper-v1.sha256": net,
            "assets/NOTICE.UML": self.notice_uml,
            "assets/UML-GPL-SOURCES.md": self.uml_sources,
            "assets/licenses/BusyBox-bzip2-LICENSE.txt": self.bzip2_lic,
        }

    def _qa_app_entries(self) -> dict[str, bytes]:
        entries = self._standard_entries()
        entries["AndroidManifest.xml"] = _build_axml(
            package="io.github.nyzeep.orchestella.qa.w04",
            version_name="0.7.0-qa.w04.a4c34d6",
            extract_native_libs=True,
        )
        entries["lib/arm64-v8a/libuml_kernel_full.so"] = self.elf_ok
        entries["lib/arm64-v8a/libuml_stub_full.so"] = self.elf_ok
        entries["assets/uml-full-profile-v1.sha256"] = (
            "# profile=full-smp-arm64\n"
            "# qa_purpose=w04\n"
            f"{_sha(self.elf_ok)}  libuml_kernel_full.so\n"
            f"{_sha(self.elf_ok)}  libuml_stub_full.so\n"
        ).encode("utf-8")
        entries["lib/arm64-v8a/libuml_vk_host.so"] = self.elf_ok
        entries["assets/uml-gpu-backend-v1.sha256"] = (
            "# profile=uml-vk-host-arm64\n"
            "# qa_purpose=w04\n"
            "# vk_xml_tag=v1.4.309\n"
            f"{_sha(self.elf_ok)}  libuml_vk_host.so\n"
        ).encode("utf-8")
        entries["assets/uml-display-guest/orchestella-shm-capture"] = self.elf_ok
        entries["assets/uml-display-guest/orchestella-shm-capture.sha256"] = (
            f"{_sha(self.elf_ok)}  orchestella-shm-capture\n".encode("ascii")
        )
        return entries

    def _qa_test_entries(self, qa_apk_sha256: str, *, probes=None) -> dict[str, bytes]:
        if probes is None:
            probes = [
                ("io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe", "io.github.nyzeep.orchestella.qa.w04"),
                ("io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe", "io.github.nyzeep.orchestella.qa.w04"),
                ("io.github.nyzeep.orchestella.W04ShmAbBenchmarkProbe", "io.github.nyzeep.orchestella.qa.w04"),
            ]
        return {
            "AndroidManifest.xml": _build_axml(
                package="io.github.nyzeep.orchestella.qa.w04.test",
                version_name=f"0.7.0-qa.w04.a4c34d6-apk.{qa_apk_sha256}",
                extract_native_libs=None,
                instrumentations=probes,
            ),
            "classes.dex": _build_dex([
                "Lio/github/nyzeep/orchestella/W04DesktopAcceptanceProbe;",
                "Lio/github/nyzeep/orchestella/W04GpuBlenderAcceptanceProbe;",
                "Lio/github/nyzeep/orchestella/W04ShmAbBenchmarkProbe;",
            ]),
        }

    def _build_trio(self):
        std = _write_apk(self.root / "standard-debug.apk", self._standard_entries())
        qa = _write_apk(self.root / "qa-w04.apk", self._qa_app_entries())
        qa_sha = _sha(qa.read_bytes())
        qa_test = _write_apk(self.root / "qa-w04-test.apk", self._qa_test_entries(qa_sha))
        return std, qa, qa_test

    def _run_structure_check(self, *args: str) -> subprocess.CompletedProcess[str]:
        # These fixtures are synthetic, unsigned APKs for the structure checks.
        # Keep auto-discovered host SDK tools out of this CLI test. The production
        # CI job requires both tools on the real APKs.
        env = os.environ.copy()
        env.pop("ANDROID_HOME", None)
        env.pop("ANDROID_SDK_ROOT", None)
        env["PATH"] = str(self.root)
        env["PYTHONIOENCODING"] = "utf-8"
        return subprocess.run(
            [sys.executable, "-B", str(SCRIPT), *args],
            capture_output=True,
            encoding="utf-8",
            check=False,
            env=env,
        )

    def test_positive_valid_trio_passes(self) -> None:
        std, qa, qa_test = self._build_trio()
        out_json = self.root / "receipt.json"
        res = self._run_structure_check(
            "--standard-apk", str(std),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
            "--require-standard-payload",
            "--require-qa-payload",
            "--json", str(out_json),
        )
        self.assertEqual(0, res.returncode, res.stdout + res.stderr)
        self.assertIn("STD_DEBUG_ZERO_QA_LEAKAGE_OK", res.stdout)
        self.assertIn("THREE_APK_ISOLATION_OK", res.stdout)
        payload = json.loads(out_json.read_text(encoding="utf-8"))
        self.assertEqual("ok", payload["status"])
        self.assertEqual(_sha(qa.read_bytes()), payload["qa_app_apk"]["sha256"])

    def test_standalone_helpers_belong_only_in_the_test_apk(self) -> None:
        import verify_three_apk_isolation as gate

        helper = _build_dex(["Lio/github/nyzeep/orchestella/R04SelectionGuard$Proof;"])
        standard = _write_apk(self.root / "std.apk", {**self._standard_entries(), "classes2.dex": helper})
        qa = _write_apk(self.root / "qa.apk", {**self._qa_app_entries(), "classes2.dex": helper})
        test_entries = self._qa_test_entries(_sha(qa.read_bytes()))
        test = _write_apk(self.root / "test.apk", {**test_entries, "classes2.dex": helper})
        with mock.patch.object(gate, "_discover_tool", return_value=None):
            result = gate.verify_trio(standard, qa, test)
        leaks = [p["entry"].split(":")[0] for p in result["problems"] if p["code"] == "QA_DEX_PROBE_LEAK"]
        self.assertEqual(["standard", "qa-app"], leaks)

    def test_neg_qa_probe_or_binary_leaked_into_standard_apk_rejected(self) -> None:
        std_entries = self._standard_entries()
        std_entries["classes.dex"] = _build_dex([
            "Lio/github/nyzeep/orchestella/MainActivity;",
            "Lio/github/nyzeep/orchestella/W04DesktopAcceptanceProbe;",
        ])
        std = _write_apk(self.root / "std-dex-leak.apk", std_entries)
        qa = _write_apk(self.root / "qa-w04.apk", self._qa_app_entries())
        qa_test = _write_apk(self.root / "qa-w04-test.apk", self._qa_test_entries(_sha(qa.read_bytes())))
        res = self._run_structure_check(
            "--standard-apk", str(std),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
        )
        self.assertNotEqual(0, res.returncode)
        self.assertIn("QA_DEX_PROBE_LEAK", res.stdout + res.stderr)

        std_bin_entries = self._standard_entries()
        std_bin_entries["lib/arm64-v8a/libuml_vk_host.so"] = self.elf_ok
        std_bin = _write_apk(self.root / "std-bin-leak.apk", std_bin_entries)
        res2 = self._run_structure_check(
            "--standard-apk", str(std_bin),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
        )
        self.assertNotEqual(0, res2.returncode)
        self.assertIn("GPU_BACKEND_FORBIDDEN", res2.stdout + res2.stderr)

    def test_neg_qa_target_sha_mismatch_and_duplicate_probe_rejected(self) -> None:
        std, qa, _ = self._build_trio()
        wrong_test = _write_apk(self.root / "wrong-sha.apk", self._qa_test_entries("0" * 64))
        res = self._run_structure_check(
            "--standard-apk", str(std),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(wrong_test),
        )
        self.assertNotEqual(0, res.returncode)
        self.assertIn("QA_VERSION_BINDING_MISMATCH", res.stdout + res.stderr)

        dup_test = _write_apk(
            self.root / "dup-probe.apk",
            self._qa_test_entries(
                _sha(qa.read_bytes()),
                probes=[
                    ("io.github.nyzeep.orchestella.W04ShmAbBenchmarkProbe", "io.github.nyzeep.orchestella.qa.w04"),
                    ("io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe", "io.github.nyzeep.orchestella.qa.w04"),
                    ("io.github.nyzeep.orchestella.W04ShmAbBenchmarkProbe", "io.github.nyzeep.orchestella.qa.w04"),
                ],
            ),
        )
        res_dup = self._run_structure_check(
            "--standard-apk", str(std),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(dup_test),
        )
        self.assertNotEqual(0, res_dup.returncode)
        self.assertIn("PROBE_SET_MISMATCH", res_dup.stdout + res_dup.stderr)

    def test_neg_missing_busybox_notice_one_byte_tamper_and_4kb_elf_rejected(self) -> None:
        std_nobz = self._standard_entries()
        del std_nobz["assets/licenses/BusyBox-bzip2-LICENSE.txt"]
        std = _write_apk(self.root / "std-nobz.apk", std_nobz)
        qa = _write_apk(self.root / "qa.apk", self._qa_app_entries())
        qa_test = _write_apk(self.root / "qa-test.apk", self._qa_test_entries(_sha(qa.read_bytes())))
        res_bz = self._run_structure_check(
            "--standard-apk", str(std),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
        )
        self.assertNotEqual(0, res_bz.returncode)
        self.assertIn("BusyBox-bzip2-LICENSE.txt", res_bz.stdout + res_bz.stderr)

        # 1-byte tampered .so inside standard APK
        std_tamper = self._standard_entries()
        orig = std_tamper["lib/arm64-v8a/libuml_kernel.so"]
        std_tamper["lib/arm64-v8a/libuml_kernel.so"] = orig[:-1] + bytes([orig[-1] ^ 0xFF])
        std_t = _write_apk(self.root / "std-tamper.apk", std_tamper)
        res_t = self._run_structure_check(
            "--standard-apk", str(std_t),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
            "--require-standard-payload",
        )
        self.assertNotEqual(0, res_t.returncode)
        self.assertIn("SHA256_MISMATCH", res_t.stdout + res_t.stderr)

        # 4 KB unaligned ELF in standard APK
        elf_4k = _build_elf64(align=4096)
        std_4k_entries = self._standard_entries()
        std_4k_entries["lib/arm64-v8a/libuml_kernel.so"] = elf_4k
        std_4k_entries["assets/uml-fast-profile-v1.sha256"] = (
            f"{_sha(elf_4k)}  libuml_kernel.so\n"
            f"{_sha(self.elf_ok)}  libuml_stub.so\n"
            f"{_sha(b'rootfs')}  alpine-minirootfs-3.22.2-aarch64.tar.gz\n"
        ).encode("utf-8")
        std_4k = _write_apk(self.root / "std-4k.apk", std_4k_entries)
        res_4k = self._run_structure_check(
            "--standard-apk", str(std_4k),
            "--qa-app-apk", str(qa),
            "--qa-test-apk", str(qa_test),
        )
        self.assertNotEqual(0, res_4k.returncode)
        self.assertIn("ELF_16KB_UNALIGNED", res_4k.stdout + res_4k.stderr)

    def test_neg_wrong_or_debug_signing_cert_rejected_via_module(self) -> None:
        import verify_apk as apk_gate
        import verify_three_apk_isolation as mod

        std, qa, qa_test = self._build_trio()
        debug_out = (
            "Verifies\n"
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Verified using v3 scheme (APK Signature Scheme v3): true\n"
            "Signer #1 certificate DN: CN=Android Debug, O=Android, C=US\n"
            "Signer #1 certificate SHA-256 digest: " + ("3" * 64) + "\n"
        )
        with mock.patch.object(apk_gate, "verify_apksigner_certs", return_value=(True, debug_out)):
            res = mod.verify_trio(
                std, qa, qa_test,
                apksigner="mock-apksigner",
                forbid_debug_cert=True,
                expected_signing_cert_sha256="a" * 64,
            )
        self.assertEqual("fail", res["status"])
        codes = {p["code"] for p in res["problems"]}
        self.assertIn("DEBUG_SIGNING_CERT_FORBIDDEN", codes)
        self.assertIn("SIGNING_CERT_MISMATCH", codes)

    def test_neg_multi_signer_second_debug_and_empty_dn_fail_closed(self) -> None:
        import verify_apk as apk_gate
        import verify_three_apk_isolation as mod

        std, qa, qa_test = self._build_trio()
        multi_signer_out = (
            "Verifies\n"
            "Signer #1 certificate DN: CN=Orchestella Release, O=Nyzeep, C=CN\n"
            "Signer #1 certificate SHA-256 digest: " + ("a" * 64) + "\n"
            "Signer #2 certificate DN: CN=Android Debug, O=Android, C=US\n"
            "Signer #2 certificate SHA-256 digest: " + ("3" * 64) + "\n"
        )
        with mock.patch.object(apk_gate, "verify_apksigner_certs", return_value=(True, multi_signer_out)):
            res = mod.verify_trio(
                std, qa, qa_test,
                apksigner="mock-apksigner",
                forbid_debug_cert=True,
                expected_signing_cert_sha256="a" * 64,
            )
        self.assertEqual("fail", res["status"])
        codes = {p["code"] for p in res["problems"]}
        self.assertIn("DEBUG_SIGNING_CERT_FORBIDDEN", codes)
        self.assertIn("SIGNING_CERT_MISMATCH", codes)

        missing_dn_out = "Verifies\nVerified using v2 scheme: true\n"
        with mock.patch.object(apk_gate, "verify_apksigner_certs", return_value=(True, missing_dn_out)):
            res_empty = mod.verify_trio(
                std, qa, qa_test,
                apksigner="mock-apksigner",
                forbid_debug_cert=True,
            )
        self.assertEqual("fail", res_empty["status"])
        self.assertTrue(
            any(p["code"] in {"APKSIGNER_NO_SIGNER", "SIGNING_CERT_MISSING", "DEBUG_SIGNING_CERT_FORBIDDEN"} for p in res_empty["problems"]),
            res_empty["problems"],
        )

    def test_neg_require_zipalign_missing_fails_closed(self) -> None:
        import verify_three_apk_isolation as mod

        std, qa, qa_test = self._build_trio()
        with mock.patch.object(mod, "_discover_tool", side_effect=lambda name, _exp=None: None):
            res = mod.verify_trio(std, qa, qa_test, require_zipalign=True)
        self.assertEqual("fail", res["status"])
        self.assertIn("ZIPALIGN_MISSING", {p["code"] for p in res["problems"]})


if __name__ == "__main__":
    unittest.main()
