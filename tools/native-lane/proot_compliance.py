#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline compliance verifier, SBOM template emitter, and archive plan for proot-static 5.4.0-r2.

Standard library only. Never modifies the input APK, never disables checksums,
and never pretends pending upstream source archives are complete.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import struct
import sys
import tarfile
import zlib
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
DEFAULT_MANIFEST = HERE / "proot_compliance_manifest.json"
DEFAULT_LOCK = HERE / "tools.lock.json"

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
ET_DYN = 3
EM_AARCH64 = 183
PT_LOAD = 1
PT_DYNAMIC = 2
PT_INTERP = 3
PT_NOTE = 4
PT_GNU_STACK = 0x6474E551
PT_GNU_RELRO = 0x6474E552
PF_X = 0x1
DT_NULL = 0
DT_NEEDED = 1
DT_FLAGS = 30
DT_FLAGS_1 = 0x6FFFFFFB
DF_BIND_NOW = 0x8
DF_1_NOW = 0x1
DF_1_PIE = 0x08000000
NT_GNU_BUILD_ID = 3
PAGE_16K = 16384


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def signature_member_name(sig: dict[str, Any]) -> str:
    domain = ".".join(sig["member_domain_parts"])
    return f"{sig['member_prefix']}@{domain}{sig['key_suffix']}"


def signature_key_url(sig: dict[str, Any]) -> str:
    key_file = signature_member_name(sig).removeprefix(".SIGN.RSA.")
    return sig["keys_base_url"] + key_file


def load_manifest(path: Path = DEFAULT_MANIFEST) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def split_gzip_streams(raw: bytes) -> list[dict[str, Any]]:
    streams: list[dict[str, Any]] = []
    pos = 0
    while pos < len(raw):
        if raw[pos : pos + 2] != b"\x1f\x8b":
            raise ValueError(f"unexpected non-gzip bytes at offset {pos}")
        dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
        out = dec.decompress(raw[pos:])
        if not dec.eof:
            raise ValueError("truncated gzip stream")
        consumed = len(raw) - pos - len(dec.unused_data)
        streams.append(
            {
                "offset": pos,
                "compressed_bytes": consumed,
                "uncompressed_bytes": len(out),
                "sha256": sha256_hex(raw[pos : pos + consumed]),
            }
        )
        pos += consumed
    return streams


def parse_pkginfo(text: str) -> dict[str, str]:
    info: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        info[k.strip()] = v.strip()
    return info


def inspect_elf64_le(data: bytes) -> dict[str, Any]:
    if len(data) < 64 or data[:4] != ELF_MAGIC:
        raise ValueError("not an ELF binary")
    if data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
        raise ValueError("expected ELF64 little-endian")
    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHHHH", data, 54)
    if e_phoff + e_phentsize * e_phnum > len(data):
        raise ValueError("truncated program headers")

    loads: list[tuple[int, int]] = []
    has_interp = False
    has_relro = False
    gnu_stack_exec: bool | None = None
    dynamic_span: tuple[int, int] | None = None
    build_id: str | None = None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, _p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        if p_type == PT_LOAD:
            loads.append((p_flags, p_align))
        elif p_type == PT_INTERP:
            has_interp = True
        elif p_type == PT_GNU_RELRO:
            has_relro = True
        elif p_type == PT_GNU_STACK:
            gnu_stack_exec = bool(p_flags & PF_X)
        elif p_type == PT_DYNAMIC:
            dynamic_span = (p_offset, p_filesz)
        elif p_type == PT_NOTE and p_offset + p_filesz <= len(data):
            pos = p_offset
            end = p_offset + p_filesz
            while pos + 12 <= end:
                n_namesz, n_descsz, n_type = struct.unpack_from("<III", data, pos)
                pos += 12
                name_end = pos + ((n_namesz + 3) & ~3)
                desc_end = name_end + ((n_descsz + 3) & ~3)
                if desc_end > end:
                    break
                note_name = data[pos : pos + n_namesz].rstrip(b"\x00")
                if note_name == b"GNU" and n_type == NT_GNU_BUILD_ID:
                    build_id = data[name_end : name_end + n_descsz].hex()
                pos = desc_end

    dt_needed_offsets: list[int] = []
    dyn_flags: list[str] = []
    if dynamic_span is not None:
        d_off, d_sz = dynamic_span
        if d_off + d_sz > len(data):
            raise ValueError("truncated PT_DYNAMIC")
        for pos in range(d_off, d_off + d_sz, 16):
            tag, val = struct.unpack_from("<qQ", data, pos)
            if tag == DT_NULL:
                break
            if tag == DT_NEEDED:
                dt_needed_offsets.append(val)
            elif tag == DT_FLAGS and (val & DF_BIND_NOW):
                dyn_flags.append("BIND_NOW")
            elif tag == DT_FLAGS_1:
                if val & DF_1_NOW:
                    dyn_flags.append("NOW")
                if val & DF_1_PIE:
                    dyn_flags.append("PIE")

    comment: str | None = None
    if e_shoff and e_shnum and e_shstrndx < e_shnum and e_shoff + e_shentsize * e_shnum <= len(data):
        shstr_off = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 24)[0]
        shstr_sz = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 32)[0]
        if shstr_off + shstr_sz <= len(data):
            shstr = data[shstr_off : shstr_off + shstr_sz]
            for i in range(e_shnum):
                s_off = e_shoff + i * e_shentsize
                sh_name = struct.unpack_from("<I", data, s_off)[0]
                sec_off, sec_sz = struct.unpack_from("<QQ", data, s_off + 24)
                end_nul = shstr.find(b"\x00", sh_name)
                name = shstr[sh_name : end_nul if end_nul >= 0 else len(shstr)]
                if name == b".comment" and sec_off + sec_sz <= len(data):
                    parts = [p.decode("ascii", "replace") for p in data[sec_off : sec_off + sec_sz].split(b"\x00") if p]
                    comment = " | ".join(parts)
                    break

    return {
        "elf_class": 64,
        "elf_type": "ET_DYN" if e_type == ET_DYN else f"0x{e_type:x}",
        "machine": "EM_AARCH64" if e_machine == EM_AARCH64 else f"0x{e_machine:x}",
        "pt_load_count": len(loads),
        "min_pt_load_align": min((a for _, a in loads), default=0),
        "has_pt_interp": has_interp,
        "dt_needed_count": len(dt_needed_offsets),
        "has_gnu_relro": has_relro,
        "gnu_stack_executable": gnu_stack_exec,
        "dynamic_flags": dyn_flags,
        "gnu_build_id_sha1": build_id,
        "comment": comment,
    }


def verify_binary_security(label: str, info: dict[str, Any], expected: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    if info["elf_type"] != expected["elf_type"]:
        errors.append(f"{label}: elf_type={info['elf_type']} expected={expected['elf_type']}")
    if info["machine"] != expected["machine"]:
        errors.append(f"{label}: machine={info['machine']} expected={expected['machine']}")
    if info["pt_load_count"] != expected["pt_load_count"]:
        errors.append(f"{label}: pt_load_count={info['pt_load_count']} expected={expected['pt_load_count']}")
    if info["min_pt_load_align"] < PAGE_16K or info["min_pt_load_align"] < expected["min_pt_load_align"]:
        errors.append(f"{label}: min_pt_load_align={info['min_pt_load_align']} < {expected['min_pt_load_align']}")
    if info["has_pt_interp"] != expected["has_pt_interp"]:
        errors.append(f"{label}: has_pt_interp={info['has_pt_interp']} expected={expected['has_pt_interp']}")
    if info["dt_needed_count"] != len(expected["dt_needed"]):
        errors.append(f"{label}: dt_needed_count={info['dt_needed_count']} expected={len(expected['dt_needed'])}")
    if not info["has_gnu_relro"] and expected["has_gnu_relro"]:
        errors.append(f"{label}: missing PT_GNU_RELRO")
    if info["gnu_stack_executable"] is not False and expected["gnu_stack_executable"] is False:
        errors.append(f"{label}: GNU_STACK is executable or missing")
    if set(expected["dynamic_flags"]) != set(info["dynamic_flags"]):
        errors.append(f"{label}: dynamic_flags={info['dynamic_flags']} expected={expected['dynamic_flags']}")
    if expected.get("gnu_build_id_sha1") and info["gnu_build_id_sha1"] != expected["gnu_build_id_sha1"]:
        errors.append(f"{label}: build_id={info['gnu_build_id_sha1']} expected={expected['gnu_build_id_sha1']}")
    if expected.get("comment") and info["comment"] != expected["comment"]:
        errors.append(f"{label}: comment={info['comment']!r} expected={expected['comment']!r}")
    return errors


def verify_apk(apk_path: Path, manifest: dict[str, Any], lock_path: Path | None = DEFAULT_LOCK) -> dict[str, Any]:
    try:
        return _verify_apk(apk_path, manifest, lock_path)
    except (OSError, EOFError, ValueError, tarfile.TarError, zlib.error, struct.error):
        return {"ok": False, "errors": ["invalid or unreadable APK"], "release_gate": "RELEASE_BLOCKED"}


def _verify_apk(apk_path: Path, manifest: dict[str, Any], lock_path: Path | None) -> dict[str, Any]:
    raw = apk_path.read_bytes()
    pkg = manifest["pinned_package"]
    errors: list[str] = []

    if lock_path and lock_path.is_file():
        lock_pin = json.loads(lock_path.read_text(encoding="utf-8"))["artifacts"]["proot-static"]
        if lock_pin["sha256"] != pkg["sha256"] or lock_pin["bytes"] != pkg["bytes"] or lock_pin["url"] != pkg["url"]:
            errors.append("manifest disagrees with tools.lock.json")

    actual_apk_sha = sha256_hex(raw)
    if len(raw) != pkg["bytes"]:
        errors.append(f"apk bytes={len(raw)} expected={pkg['bytes']}")
    if actual_apk_sha != pkg["sha256"]:
        errors.append(f"apk sha256={actual_apk_sha} expected={pkg['sha256']}")

    streams = split_gzip_streams(raw)
    if len(streams) != len(pkg["gzip_streams"]):
        errors.append(f"gzip stream count={len(streams)} expected={len(pkg['gzip_streams'])}")
    else:
        for actual_s, exp_s in zip(streams, pkg["gzip_streams"]):
            for field in ("offset", "compressed_bytes", "uncompressed_bytes", "sha256"):
                if actual_s[field] != exp_s[field]:
                    errors.append(f"stream[{exp_s['role']}].{field}={actual_s[field]} expected={exp_s[field]}")

    sig_name = signature_member_name(pkg["signature"])
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz", ignore_zeros=True) as tf:
        entries = tf.getmembers()
        members = {m.name: m for m in entries}
        if len(entries) != len(members):
            errors.append("duplicate APK member")
        for required in (sig_name, ".PKGINFO", pkg["member"]):
            if required not in members or not members[required].isfile():
                errors.append(f"missing APK member: {required}")
        if errors:
            return {"ok": False, "errors": errors, "release_gate": "RELEASE_BLOCKED"}

        sig_bytes = tf.extractfile(members[sig_name]).read()
        if len(sig_bytes) != pkg["signature"]["bytes"] or sha256_hex(sig_bytes) != pkg["signature"]["sha256"]:
            errors.append("signature member length/sha256 mismatch")

        pkginfo_bytes = tf.extractfile(members[".PKGINFO"]).read()
        if sha256_hex(pkginfo_bytes) != pkg["pkginfo_sha256"]:
            errors.append("PKGINFO sha256 mismatch")
        pkginfo = parse_pkginfo(pkginfo_bytes.decode("utf-8"))
        for k, expected_val in (
            ("pkgname", pkg["pkgname"]),
            ("pkgver", pkg["pkgver"]),
            ("arch", pkg["arch"]),
            ("origin", pkg["origin"]),
            ("license", pkg["license"]),
            ("commit", pkg["aports_commit"]),
            ("datahash", pkg["datahash"]),
            ("builddate", str(pkg["builddate"])),
        ):
            if pkginfo.get(k) != expected_val:
                errors.append(f"PKGINFO {k}={pkginfo.get(k)!r} expected={expected_val!r}")

        proot_bytes = tf.extractfile(members[pkg["member"]]).read()

    inspected: dict[str, dict[str, Any]] = {}
    for entry in manifest["extracted_binaries"]:
        label = entry["apk_lib_name"]
        if "slice_offset" in entry:
            off = entry["slice_offset"]
            blob = proot_bytes[off : off + entry["bytes"]]
        else:
            blob = proot_bytes
        if len(blob) != entry["bytes"] or sha256_hex(blob) != entry["sha256"]:
            errors.append(f"{label}: bytes/sha256 mismatch")
        elf_info = inspect_elf64_le(blob)
        inspected[label] = elf_info
        errors.extend(verify_binary_security(label, elf_info, entry))

    return {
        "ok": not errors,
        "errors": errors,
        "apk_sha256": actual_apk_sha,
        "apk_bytes": len(raw),
        "datahash_verified": len(streams) >= 3 and streams[2]["sha256"] == pkg["datahash"],
        "binaries": inspected,
        "release_gate": manifest["release_gate"],
        "release_blockers": manifest["release_blockers"],
    }


def resolve_pending_archives(manifest: dict[str, Any]) -> list[dict[str, Any]]:
    sig = manifest["pinned_package"]["signature"]
    resolved: list[dict[str, Any]] = []
    for item in manifest["pending_offline_archives"]:
        copy = dict(item)
        if copy.get("url") is None and copy.get("url_resolved_from") == "pinned_package.signature":
            copy["url"] = signature_key_url(sig)
            copy["expected_filename"] = signature_member_name(sig).removeprefix(".SIGN.RSA.")
        resolved.append(copy)
    return resolved


def emit_plan(manifest: dict[str, Any], out_dir: str) -> str:
    lines = [
        "# proot-static 5.4.0-r2 offline compliance archival plan (RELEASE_BLOCKED until completed)",
        "# Run in an approved networked environment, then record exact SHA-256 digests into",
        "# tools/native-lane/proot_compliance_manifest.json and verify the APK RSA signature offline.",
        f"OUT_DIR={out_dir!r}",
        "mkdir -p \"$OUT_DIR\"",
    ]
    for item in resolve_pending_archives(manifest):
        target = f"\"$OUT_DIR/{item['expected_filename']}\""
        lines.append(f"# [{item['id']}] {item['role']} ({item['status']})")
        lines.append(f"curl -fL --retry 3 -o {target} '{item['url']}'")
        lines.append(f"sha256sum {target}")
    lines.append("# After archiving, inspect community/proot/APKBUILD and lock exact talloc/musl/libgcc versions in SBOM.")
    lines.append("# Verify APK signature against official Alpine public key (key id 616ae350) using openssl/abuild.")
    return "\n".join(lines) + "\n"


def emit_sbom_template(manifest: dict[str, Any]) -> dict[str, Any]:
    pkg = manifest["pinned_package"]
    return {
        "spdxVersion": "SPDX-2.3",
        "dataLicense": "CC0-1.0",
        "SPDXID": "SPDXRef-DOCUMENT",
        "name": f"proot-static-{pkg['pkgver']}-isolated-qa-sbom-template",
        "comment": "TEMPLATE ONLY — RELEASE_BLOCKED until upstream source archives and APKBUILD static dependencies are locked.",
        "packages": [
            {
                "name": item["name"],
                "versionInfo": item["version"],
                "licenseDeclared": item["license_declared"],
                "comment": f"{item['status']} | {item['evidence_in_binary']}",
                "downloadLocation": "NOASSERTION" if item["status"] != "VERSION_FROM_PKGINFO_SOURCE_PENDING" else resolve_pending_archives(manifest)[0]["url"],
            }
            for item in manifest["static_library_sbom_template"]
        ],
        "releaseGate": manifest["release_gate"],
        "releaseBlockers": manifest["release_blockers"],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--lock", type=Path, default=DEFAULT_LOCK)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_verify = sub.add_parser("verify-apk", help="verify cached proot-static.apk read-only")
    p_verify.add_argument("--apk", type=Path, required=True)

    p_plan = sub.add_parser("plan", help="print exact offline archival shell commands")
    p_plan.add_argument("--out-dir", default="./proot-compliance-archive")

    sub.add_parser("sbom-template", help="print SPDX-2.3 template JSON with honest PENDING fields")
    sub.add_parser("status", help="print release gate status and blockers")

    args = parser.parse_args(argv)
    manifest = load_manifest(args.manifest)

    if args.cmd == "verify-apk":
        result = verify_apk(args.apk, manifest, args.lock)
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0 if result["ok"] else 1
    if args.cmd == "plan":
        print(emit_plan(manifest, args.out_dir), end="")
        return 0
    if args.cmd == "sbom-template":
        print(json.dumps(emit_sbom_template(manifest), ensure_ascii=False, indent=2))
        return 0
    if args.cmd == "status":
        print(
            json.dumps(
                {
                    "component": manifest["component"],
                    "scope": manifest["scope"],
                    "release_gate": manifest["release_gate"],
                    "pending_archives": len(manifest["pending_offline_archives"]),
                    "release_blockers": manifest["release_blockers"],
                    "in_app_license_targets": [t["path"] for t in manifest["in_app_license_integration_targets"]],
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return 2
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
