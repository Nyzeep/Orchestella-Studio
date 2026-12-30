#!/usr/bin/env python3
"""One-command reproducible three-APK static isolation verifier (W05-14).

Verifies `(standard-debug.apk, qa-w04.apk, qa-w04-test.apk)` for:
  1. Distinctness, ZIP CRC integrity, and SHA-256 measurement from frozen bytes;
  2. Package identity, <instrumentation> isolation, and target SHA-256 binding;
  3. DEX probe-class isolation (0 QA probes in standard/qa-app, 3 in qa-test);
  4. Standard APK zero-QA-leakage (STD_DEBUG_ZERO_QA_LEAKAGE_OK) + UML payload checks;
  5. BusyBox bzip2 notice verification (check_busybox_uml_notice);
  6. 16 KB ELF64 AArch64 PT_LOAD alignment + optional zipalign -P 16;
  7. APK signature verification and signing cert SHA-256 checks (via apksigner when present).
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Any
from xml.etree import ElementTree as ET

_RELEASE_DIR = Path(__file__).resolve().parent
_CI_DIR = _RELEASE_DIR.parent / "ci"
for _d in (str(_RELEASE_DIR), str(_CI_DIR)):
    if _d not in sys.path:
        sys.path.insert(0, _d)

import check_busybox_uml_notice as busybox_gate  # noqa: E402
import check_uml_payload as uml_gate  # noqa: E402
import check_w04_instrumentation as instr_gate  # noqa: E402
import verify_apk as apk_gate  # noqa: E402

ANDROID_NS = "http://schemas.android.com/apk/res/android"
VERSION_CODE_ATTRS = {0x0101021B: "versionCode", 0x01010576: "versionCodeMajor"}
# An instrumentation APK also defines helpers, nested classes and D8
# synthetics. Some independent test helpers have no round or probe prefix.
QA_DEX_PROBE_RE = re.compile(
    r"^Lio/github/nyzeep/orchestella/(?:"
    r"(?:[^/;]+/)*(?:W[0-9]{2}|R0[45])[^/;]+|(?:preview/)?test/[^;]+|"
    r"(?:preview/)?(?:AvfQaProbeInstrumentation|FastLaneDv01Probe|PvmProbeInstrumentation|"
    r"WarmupBaselineGate|Cand7Binding|FormalBinding|PageWatch|"
    r"ColdInspect|InspectEvidence|InspectTree|ProjectButton|TwinDisks|TwinHome|TwinPlan|TwinSession|"
    r"runtime/instance/TwinModel)(?:[$-][^/;]*)?);$"
)
REQUIRED_QA_TEST_DEX_PROBES = frozenset({
    f"Lio/github/nyzeep/orchestella/{name};" for name in instr_gate.PROBE_NAMES
})
PVM_STORED_ALLOWLIST = frozenset({f"lib/arm64-v8a/{name}" for name in uml_gate.PVM_REQUIRED_SOS})


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _read_utf8_len(buf: bytes, off: int) -> tuple[int, int]:
    b = buf[off]
    if b & 0x80:
        return ((b & 0x7F) << 8) | buf[off + 1], off + 2
    return b, off + 1


def _read_utf16_len(buf: bytes, off: int) -> tuple[int, int]:
    v = struct.unpack_from("<H", buf, off)[0]
    if v & 0x8000:
        v2 = struct.unpack_from("<H", buf, off + 2)[0]
        return ((v & 0x7FFF) << 16) | v2, off + 4
    return v, off + 2


def parse_axml_manifest(axml_bytes: bytes) -> tuple[ET.Element, bool | None]:
    """Parse binary AndroidManifest.xml into an ElementTree <manifest> + extractNativeLibs."""
    if len(axml_bytes) < 8:
        raise ValueError("AndroidManifest.xml is truncated")
    chunk_type, hdr_size, _ = struct.unpack_from("<HHI", axml_bytes, 0)
    if chunk_type != 0x0003:
        raise ValueError("AndroidManifest.xml is not binary AXML")

    pos = hdr_size
    strings: list[str] = []
    res_ids: list[int] = []
    extract_native_libs: bool | None = None
    stack: list[ET.Element] = []
    root_elem: ET.Element | None = None

    while pos + 8 <= len(axml_bytes):
        ctype, chdr, csize = struct.unpack_from("<HHI", axml_bytes, pos)
        if csize < 8 or pos + csize > len(axml_bytes):
            break
        if ctype == 0x0001:  # RES_STRING_POOL_TYPE
            str_count, _, flags, strings_start, _ = struct.unpack_from("<IIIII", axml_bytes, pos + 8)
            is_utf8 = bool(flags & (1 << 8))
            offsets = struct.unpack_from(f"<{str_count}I", axml_bytes, pos + chdr)
            data_base = pos + strings_start
            for off in offsets:
                cur = data_base + off
                if is_utf8:
                    _, cur = _read_utf8_len(axml_bytes, cur)
                    byte_len, cur = _read_utf8_len(axml_bytes, cur)
                    strings.append(axml_bytes[cur : cur + byte_len].decode("utf-8", "replace"))
                else:
                    char_len, cur = _read_utf16_len(axml_bytes, cur)
                    strings.append(axml_bytes[cur : cur + char_len * 2].decode("utf-16-le", "replace"))
        elif ctype == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            count = (csize - chdr) // 4
            res_ids = list(struct.unpack_from(f"<{count}I", axml_bytes, pos + chdr))
        elif ctype == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            ns_idx, name_idx = struct.unpack_from("<ii", axml_bytes, pos + chdr)
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", axml_bytes, pos + chdr + 8)
            elem_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            elem = ET.Element(elem_name)
            base = pos + chdr + attr_start
            for idx in range(attr_count):
                aoff = base + idx * attr_size
                ans_idx, aname_idx, raw_idx, _vsz, _res0, data_type, data_val = struct.unpack_from(
                    "<iiiHBBi", axml_bytes, aoff
                )
                attr_name = strings[aname_idx] if 0 <= aname_idx < len(strings) else ""
                attr_res = res_ids[aname_idx] if 0 <= aname_idx < len(res_ids) else 0
                ans = strings[ans_idx] if 0 <= ans_idx < len(strings) else ""
                key = f"{{{ans}}}{attr_name}" if ans else attr_name

                if elem_name == "manifest" and (attr_res in VERSION_CODE_ATTRS or (
                    ans == ANDROID_NS and attr_name in VERSION_CODE_ATTRS.values()
                )):
                    # aapt2 generally omits rawValue. Always read the integer
                    # consumed by Android, even when a raw spelling is present.
                    key = f"{{{ANDROID_NS}}}{VERSION_CODE_ATTRS.get(attr_res, attr_name)}"
                    if key in elem.attrib or data_type not in (0x10, 0x11):  # TYPE_INT_DEC / TYPE_INT_HEX
                        raise ValueError("Invalid or duplicate manifest version code")
                    elem.set(key, str(data_val))
                elif data_type == 0x03:  # TYPE_STRING
                    s_idx = data_val if 0 <= data_val < len(strings) else raw_idx
                    val = strings[s_idx] if 0 <= s_idx < len(strings) else ""
                    elem.set(key, val)
                elif data_type == 0x12:  # TYPE_INT_BOOLEAN
                    bval = data_val != 0
                    elem.set(key, "true" if bval else "false")
                    if elem_name == "application" and (
                        attr_name == "extractNativeLibs" or attr_res == 0x010104EA
                    ):
                        extract_native_libs = bval
                elif raw_idx >= 0 and raw_idx < len(strings):
                    elem.set(key, strings[raw_idx])

                # Ensure android namespace mapping when res ID matches standard attrs.
                if attr_res == 0x0101021C and f"{{{ANDROID_NS}}}versionName" not in elem.attrib:
                    elem.set(f"{{{ANDROID_NS}}}versionName", elem.get(key, ""))
                elif attr_res == 0x01010003 and f"{{{ANDROID_NS}}}name" not in elem.attrib:
                    elem.set(f"{{{ANDROID_NS}}}name", elem.get(key, ""))
                elif attr_res == 0x01010021 and f"{{{ANDROID_NS}}}targetPackage" not in elem.attrib:
                    elem.set(f"{{{ANDROID_NS}}}targetPackage", elem.get(key, ""))

            if stack:
                stack[-1].append(elem)
            else:
                root_elem = elem
            stack.append(elem)
        elif ctype == 0x0103:  # RES_XML_END_ELEMENT_TYPE
            if stack:
                stack.pop()
        pos += csize

    if root_elem is None:
        raise ValueError("AndroidManifest.xml contained no root element")
    return root_elem, extract_native_libs


def _read_uleb128(buf: bytes, off: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while off < len(buf):
        b = buf[off]
        off += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, off
        shift += 7
    raise ValueError("truncated uleb128")


def parse_dex_defined_classes(dex_bytes: bytes) -> set[str]:
    if len(dex_bytes) < 112 or not dex_bytes.startswith(b"dex\n"):
        raise ValueError("invalid DEX header")
    string_ids_size, string_ids_off = struct.unpack_from("<II", dex_bytes, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", dex_bytes, 64)
    class_defs_size, class_defs_off = struct.unpack_from("<II", dex_bytes, 96)

    strings: list[str] = []
    for i in range(string_ids_size):
        s_off = struct.unpack_from("<I", dex_bytes, string_ids_off + 4 * i)[0]
        _, pos = _read_uleb128(dex_bytes, s_off)
        end = dex_bytes.find(b"\x00", pos)
        if end < 0:
            raise ValueError("unterminated DEX string")
        strings.append(dex_bytes[pos:end].decode("utf-8", "replace"))

    type_descriptors: list[str] = []
    for i in range(type_ids_size):
        str_idx = struct.unpack_from("<I", dex_bytes, type_ids_off + 4 * i)[0]
        type_descriptors.append(strings[str_idx] if str_idx < len(strings) else "")

    defined: set[str] = set()
    for i in range(class_defs_size):
        type_idx = struct.unpack_from("<I", dex_bytes, class_defs_off + 32 * i)[0]
        if type_idx < len(type_descriptors):
            defined.add(type_descriptors[type_idx])
    return defined


def check_elf64_16kb_pt_load(data: bytes, entry: str) -> list[dict[str, str]]:
    """Verify ELF64 little-endian EM_AARCH64 with 16 KB PT_LOAD alignment and congruence."""
    problems: list[dict[str, str]] = []
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return [{"entry": entry, "code": "ELF_16KB_UNALIGNED", "reason": "not a valid ELF"}]
    if data[4] != 2 or data[5] != 1:
        return [{"entry": entry, "code": "ELF_16KB_UNALIGNED", "reason": "not 64-bit little-endian ELF"}]
    (
        _ident, _etype, e_machine, _ev, _entry,
        e_phoff, _e_shoff, _flags, _ehsize, e_phentsize, e_phnum,
        _shent, _shnum, _shstr,
    ) = struct.unpack_from("<16sHHIQQQIHHHHHH", data, 0)
    if e_machine != 183:
        return [{"entry": entry, "code": "ELF_16KB_UNALIGNED", "reason": f"expected EM_AARCH64, got {e_machine}"}]
    if e_phnum == 0 or e_phentsize < 56 or e_phoff + e_phnum * e_phentsize > len(data):
        return [{"entry": entry, "code": "ELF_16KB_UNALIGNED", "reason": "truncated program header table"}]

    pt_load_count = 0
    for idx in range(e_phnum):
        off = e_phoff + idx * e_phentsize
        p_type, _pf, p_offset, p_vaddr, _pp, _fsz, _msz, p_align = struct.unpack_from("<IIQQQQQQ", data, off)
        if p_type == 1:
            pt_load_count += 1
            is_pow2 = p_align > 0 and (p_align & (p_align - 1)) == 0
            if p_align < 16384 or (p_align % 16384) != 0 or not is_pow2 or (p_vaddr % 16384) != (p_offset % 16384):
                problems.append({
                    "entry": entry,
                    "code": "ELF_16KB_UNALIGNED",
                    "reason": f"PT_LOAD[{idx}] violates 16 KB alignment: p_align={p_align}",
                })
    if pt_load_count == 0:
        problems.append({"entry": entry, "code": "ELF_16KB_UNALIGNED", "reason": "no PT_LOAD segments"})
    return problems


def _run_zipalign_check(zipalign: str, apk_path: Path) -> tuple[bool, str]:
    try:
        proc = subprocess.run(
            [zipalign, "-c", "-P", "16", "-v", "4", str(apk_path)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
    except OSError as exc:
        return False, str(exc)
    return proc.returncode == 0, (proc.stdout or "") + "\n" + (proc.stderr or "")


def _discover_tool(name: str, explicit: str | None) -> str | None:
    if explicit:
        return explicit
    try:
        return apk_gate.find_android_tool(name, None)
    except FileNotFoundError:
        return shutil.which(name)


def _inspect_single_apk(
    apk_path: Path,
    role: str,
    problems: list[dict[str, str]],
) -> tuple[bytes, ET.Element | None, set[str]]:
    if apk_path.is_symlink() or not apk_path.is_file():
        problems.append({"entry": str(apk_path), "code": "APK_MISSING", "reason": f"{role} APK missing or symlink"})
        return b"", None, set()

    raw = apk_path.read_bytes()
    dex_classes: set[str] = set()
    manifest_root: ET.Element | None = None

    with zipfile.ZipFile(io.BytesIO(raw)) as zf:
        bad_member = zf.testzip()
        if bad_member is not None:
            problems.append({"entry": bad_member, "code": "ZIP_CRC_ERROR", "reason": f"{role} ZIP CRC mismatch"})
        names = set(zf.namelist())
        if "AndroidManifest.xml" not in names:
            problems.append({"entry": "AndroidManifest.xml", "code": "MANIFEST_MISSING", "reason": f"{role} missing AndroidManifest.xml"})
        else:
            try:
                manifest_root, extract_nl = parse_axml_manifest(zf.read("AndroidManifest.xml"))
                if role in ("standard-app", "qa-app") and extract_nl is not True:
                    problems.append({
                        "entry": "AndroidManifest.xml",
                        "code": "EXTRACT_NATIVE_LIBS_INVALID",
                        "reason": f"{role} android:extractNativeLibs={extract_nl!r}, expected True",
                    })
            except Exception as exc:  # noqa: BLE001
                problems.append({"entry": "AndroidManifest.xml", "code": "MANIFEST_UNREADABLE", "reason": str(exc)})

        for name in sorted(names):
            if re.fullmatch(r"classes\d*\.dex", name):
                try:
                    dex_classes |= parse_dex_defined_classes(zf.read(name))
                except Exception as exc:  # noqa: BLE001
                    problems.append({"entry": name, "code": "DEX_UNREADABLE", "reason": str(exc)})

        if role in ("standard-app", "qa-app"):
            for name in sorted(names):
                if name.startswith("lib/arm64-v8a/") and name.endswith(".so"):
                    info = zf.getinfo(name)
                    if name not in PVM_STORED_ALLOWLIST and info.compress_type != zipfile.ZIP_DEFLATED:
                        problems.append({
                            "entry": name,
                            "code": "NATIVE_STORAGE_MODE",
                            "reason": f"{role} {name} must be ZIP_DEFLATED under extractNativeLibs:true",
                        })
                    problems.extend(check_elf64_16kb_pt_load(zf.read(name), name))

    return raw, manifest_root, dex_classes


def verify_trio(
    standard_apk: Path,
    qa_app_apk: Path,
    qa_test_apk: Path,
    *,
    require_standard_payload: bool = False,
    require_qa_payload: bool = False,
    require_busybox_notice: bool = True,
    require_apksigner: bool = False,
    require_zipalign: bool = False,
    forbid_debug_cert: bool = False,
    expected_signing_cert_sha256: str | None = None,
    apksigner: str | None = None,
    zipalign: str | None = None,
    pin_source: Path | None = None,
    gpu_lock: Path | None = None,
) -> dict[str, Any]:
    problems: list[dict[str, str]] = []

    resolved_paths = [standard_apk.resolve(), qa_app_apk.resolve(), qa_test_apk.resolve()]
    if len(set(resolved_paths)) != 3:
        problems.append({
            "entry": "trio",
            "code": "DUPLICATE_APK_PATH",
            "reason": "standard, qa-app, and qa-test must be three distinct APK files",
        })

    std_raw, std_xml, std_dex = _inspect_single_apk(standard_apk, "standard-app", problems)
    qa_raw, qa_xml, qa_dex = _inspect_single_apk(qa_app_apk, "qa-app", problems)
    test_raw, test_xml, test_dex = _inspect_single_apk(qa_test_apk, "qa-test", problems)

    std_sha = _sha256_bytes(std_raw) if std_raw else ""
    qa_sha = _sha256_bytes(qa_raw) if qa_raw else ""
    test_sha = _sha256_bytes(test_raw) if test_raw else ""

    # Manifest & probe checks
    if std_xml is not None:
        try:
            instr_gate.check_manifest(io.BytesIO(ET.tostring(std_xml)), "standard-app")
        except instr_gate.ManifestError as err:
            problems.append({"entry": "standard:AndroidManifest.xml", "code": err.code, "reason": str(err)})

    if qa_xml is not None and test_xml is not None and qa_sha:
        try:
            instr_gate.check_pair(
                io.BytesIO(ET.tostring(qa_xml)),
                io.BytesIO(ET.tostring(test_xml)),
                qa_sha,
            )
        except instr_gate.ManifestError as err:
            problems.append({"entry": "qa-pair:AndroidManifest.xml", "code": err.code, "reason": str(err)})

    # DEX isolation checks
    std_leaks = sorted(c for c in std_dex if QA_DEX_PROBE_RE.match(c))
    if std_leaks:
        problems.append({
            "entry": "standard:classes.dex",
            "code": "QA_DEX_PROBE_LEAK",
            "reason": f"QA probe class(es) leaked into standard APK DEX: {std_leaks}",
        })
    qa_app_leaks = sorted(c for c in qa_dex if QA_DEX_PROBE_RE.match(c))
    if qa_app_leaks:
        problems.append({
            "entry": "qa-app:classes.dex",
            "code": "QA_DEX_PROBE_LEAK",
            "reason": f"QA test probe class(es) leaked into QA target APK DEX: {qa_app_leaks}",
        })
    missing_test_probes = sorted(REQUIRED_QA_TEST_DEX_PROBES - test_dex)
    if test_raw and missing_test_probes:
        problems.append({
            "entry": "qa-test:classes.dex",
            "code": "QA_TEST_DEX_PROBE_MISSING",
            "reason": f"QA test APK DEX missing probe class(es): {missing_test_probes}",
        })

    # UML payload isolation & QA payload verification
    if std_raw:
        std_res = uml_gate.check_apk(standard_apk, require_standard_payload, False)
        for p in std_res.problems:
            problems.append({"entry": f"standard:{p.entry}", "code": p.code or "STD_PAYLOAD_FAIL", "reason": p.reason})
    if qa_raw and require_qa_payload:
        qa_res = uml_gate.check_apk(
            qa_app_apk,
            False,
            False,
            require_full_profile=True,
            qa_full_profile=True,
            require_gpu_backend=True,
            pin_source=pin_source,
            gpu_lock=gpu_lock,
        )
        for p in qa_res.problems:
            problems.append({"entry": f"qa-app:{p.entry}", "code": p.code or "QA_PAYLOAD_FAIL", "reason": p.reason})

    # BusyBox bzip2 notice checks
    if require_busybox_notice:
        for role, raw in (("standard", std_raw), ("qa-app", qa_raw)):
            if not raw:
                continue
            with zipfile.ZipFile(io.BytesIO(raw)) as zf:
                bz_errors = busybox_gate.verify(zf)
            for err in bz_errors:
                problems.append({
                    "entry": f"{role}:{busybox_gate.MEMBER}",
                    "code": "BUSYBOX_BZIP2_NOTICE_FAIL",
                    "reason": err,
                })

    # Optional / required apksigner & zipalign verification
    resolved_apksigner = _discover_tool("apksigner", apksigner)
    resolved_zipalign = _discover_tool("zipalign", zipalign)
    if (require_apksigner or forbid_debug_cert or expected_signing_cert_sha256) and not resolved_apksigner:
        problems.append({
            "entry": "apksigner",
            "code": "APKSIGNER_MISSING",
            "reason": "apksigner tool not found while signature verification is required",
        })
    if require_zipalign and not resolved_zipalign:
        problems.append({
            "entry": "zipalign",
            "code": "ZIPALIGN_MISSING",
            "reason": "zipalign tool not found while zipalign verification is required",
        })

    signing_info: dict[str, dict[str, Any]] = {}
    if resolved_apksigner:
        for role, apk_path in (("standard", standard_apk), ("qa-app", qa_app_apk), ("qa-test", qa_test_apk)):
            if not apk_path.is_file():
                continue
            ok, out = apk_gate.verify_apksigner_certs(resolved_apksigner, apk_path)
            if not ok:
                problems.append({
                    "entry": f"{role}:signature",
                    "code": "APKSIGNER_VERIFY_FAILED",
                    "reason": f"{role} APK failed apksigner verify",
                })
                continue
            signers = apk_gate.parse_certificates(out)
            if not signers:
                problems.append({
                    "entry": f"{role}:signature",
                    "code": "APKSIGNER_NO_SIGNER",
                    "reason": f"{role} APK apksigner output contained no certificate DN",
                })
                continue
            signing_info[role] = {
                "dn": signers[0]["dn"],
                "cert_sha256": signers[0]["cert_sha256"],
                "signers": signers,
            }
            if role == "standard":
                for idx, signer in enumerate(signers, start=1):
                    dn = signer["dn"]
                    cert_sha = signer["cert_sha256"]
                    if forbid_debug_cert:
                        cert_errors = apk_gate.validate_certificate(dn)
                        for err in cert_errors:
                            code = "SIGNING_CERT_MISSING" if not dn.strip() else "DEBUG_SIGNING_CERT_FORBIDDEN"
                            problems.append({
                                "entry": f"{role}:signature",
                                "code": code,
                                "reason": f"signer #{idx}: {err}",
                            })
                    if expected_signing_cert_sha256:
                        exp = expected_signing_cert_sha256.lower()
                        if cert_sha != exp:
                            problems.append({
                                "entry": f"{role}:signature",
                                "code": "SIGNING_CERT_MISMATCH",
                                "reason": f"signer #{idx} cert {cert_sha or '<missing>'} != expected {exp}",
                            })

    if resolved_zipalign:
        for role, apk_path in (("standard", standard_apk), ("qa-app", qa_app_apk), ("qa-test", qa_test_apk)):
            if not apk_path.is_file():
                continue
            ok, _out = _run_zipalign_check(resolved_zipalign, apk_path)
            if not ok:
                problems.append({
                    "entry": f"{role}:zipalign",
                    "code": "ZIPALIGN_16KB_FAILED",
                    "reason": f"{role} APK failed zipalign -c -P 16 -v 4",
                })

    std_zero_leak = not any(p["entry"].startswith("standard:") for p in problems)
    return {
        "status": "fail" if problems else "ok",
        "std_debug_zero_qa_leakage": std_zero_leak,
        "standard_apk": {"path": str(standard_apk), "sha256": std_sha, "bytes": len(std_raw)},
        "qa_app_apk": {"path": str(qa_app_apk), "sha256": qa_sha, "bytes": len(qa_raw)},
        "qa_test_apk": {"path": str(qa_test_apk), "sha256": test_sha, "bytes": len(test_raw)},
        "apksigner_checked": bool(resolved_apksigner),
        "zipalign_checked": bool(resolved_zipalign),
        "signing": signing_info,
        "problems": problems,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--standard-apk", required=True, type=Path)
    parser.add_argument("--qa-app-apk", required=True, type=Path)
    parser.add_argument("--qa-test-apk", required=True, type=Path)
    parser.add_argument("--require-standard-payload", action="store_true")
    parser.add_argument("--require-qa-payload", action="store_true")
    parser.add_argument("--skip-busybox-notice", action="store_true")
    parser.add_argument("--require-apksigner", action="store_true")
    parser.add_argument("--require-zipalign", action="store_true")
    parser.add_argument("--forbid-debug-cert", action="store_true")
    parser.add_argument("--expected-signing-cert-sha256", default=None)
    parser.add_argument("--apksigner", default=None)
    parser.add_argument("--zipalign", default=None)
    parser.add_argument("--pin-source", type=Path, default=None)
    parser.add_argument("--gpu-lock", type=Path, default=None)
    parser.add_argument("--json", type=Path, default=None)
    args = parser.parse_args(argv)

    result = verify_trio(
        args.standard_apk,
        args.qa_app_apk,
        args.qa_test_apk,
        require_standard_payload=args.require_standard_payload,
        require_qa_payload=args.require_qa_payload,
        require_busybox_notice=not args.skip_busybox_notice,
        require_apksigner=args.require_apksigner,
        require_zipalign=args.require_zipalign,
        forbid_debug_cert=args.forbid_debug_cert,
        expected_signing_cert_sha256=args.expected_signing_cert_sha256,
        apksigner=args.apksigner,
        zipalign=args.zipalign,
        pin_source=args.pin_source,
        gpu_lock=args.gpu_lock,
    )

    if args.json is not None:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    if result["std_debug_zero_qa_leakage"]:
        print("STD_DEBUG_ZERO_QA_LEAKAGE_OK")
    if result["status"] == "ok":
        print(
            "THREE_APK_ISOLATION_OK "
            f"standard_sha256={result['standard_apk']['sha256']} "
            f"qa_app_sha256={result['qa_app_apk']['sha256']} "
            f"qa_test_sha256={result['qa_test_apk']['sha256']}"
        )
        return 0

    for p in result["problems"]:
        print(f"THREE_APK_ISOLATION_FAIL [{p['code']}] {p['entry']}: {p['reason']}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
