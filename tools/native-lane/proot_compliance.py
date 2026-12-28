#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline checks for the isolated proot-static QA payload and its source archive."""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import re
import shlex
import struct
import subprocess
import sys
import tarfile
import tempfile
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
SOURCE_RECIPES = {
    "proot": "community/proot", "talloc": "main/talloc", "uthash": "community/uthash",
    "musl": "main/musl", "gcc": "main/gcc",
}
PROOT_PATCHES = {
    "clone3.patch", "fix-basename.patch", "gcc15.patch", "loongarch64.patch",
    "riscv64.patch", "tests-musl-compat.patch",
}
# The two artifacts come from the same member, but only the loader is a slice.
QA_BINARIES = {"libproot.so": (None, 402600), "libloader.so": (0x41960, 131896)}
# Source keys also define the SPDX IDs. The two unknown runtime versions must
# stay unasserted until there is evidence for the actual build environment.
QA_COMPONENTS = {
    "proot": ("proot", "5.4.0-r2", "GPL-2.0-or-later"),
    "talloc": ("talloc-static", "2.4.3-r0", "LGPL-3.0-or-later"),
    "uthash": ("uthash-dev", "2.3.0-r0", "BSD-2-Clause"),
    "musl": ("musl", None, "MIT"),
    "gcc": ("libgcc", None, "GPL-3.0-or-later WITH GCC-exception-3.1"),
}


class InvalidInventory(ValueError):
    def __init__(self):
        super().__init__("invalid QA inventory")


def validate_inventory(manifest: dict[str, Any]) -> None:
    """Reject omissions, duplicates and role swaps before any dictionary conversion."""
    if not isinstance(manifest, dict) or manifest.get("release_gate") != "RELEASE_BLOCKED":
        raise InvalidInventory()
    for field, key, expected in (
        ("extracted_binaries", "apk_lib_name", QA_BINARIES),
        ("components", "source", QA_COMPONENTS),
    ):
        rows = manifest.get(field)
        if not isinstance(rows, list) or len(rows) != len(expected):
            raise InvalidInventory()
        if any(not isinstance(row, dict) or not isinstance(row.get(key), str) for row in rows):
            raise InvalidInventory()
        if {row[key] for row in rows} != set(expected):
            raise InvalidInventory()
    for row in manifest["extracted_binaries"]:
        offset, size = QA_BINARIES[row["apk_lib_name"]]
        if (row.get("source_member") != "usr/bin/proot.static" or row.get("bytes") != size or
                row.get("slice_offset") != offset or ("slice_offset" in row) != (offset is not None)):
            raise InvalidInventory()
    for row in manifest["components"]:
        if ("version" not in row or not row.get("evidence") or
                (row.get("name"), row["version"], row.get("license")) != QA_COMPONENTS[row["source"]]):
            raise InvalidInventory()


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
        validate_inventory(manifest)
        return _verify_apk(apk_path, manifest, lock_path)
    except InvalidInventory as exc:
        return {"ok": False, "errors": [str(exc)], "release_gate": "RELEASE_BLOCKED"}
    except (OSError, EOFError, ValueError, KeyError, TypeError, tarfile.TarError, zlib.error, struct.error):
        return {"ok": False, "errors": ["invalid or unreadable APK"], "release_gate": "RELEASE_BLOCKED"}


def _verify_apk(apk_path: Path, manifest: dict[str, Any], lock_path: Path | None) -> dict[str, Any]:
    raw = apk_path.read_bytes()
    pkg = manifest["pinned_package"]
    errors: list[str] = []

    if lock_path:
        lock_pin = json.loads(lock_path.read_text(encoding="utf-8"))["artifacts"]["proot-static"]
        if any(lock_pin[key] != pkg[key] for key in ("sha256", "bytes", "url", "member")):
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


def archive_items(manifest):
    return {a["id"]: {**a, "url": a["url"] or signature_key_url(manifest["pinned_package"]["signature"])}
            for a in manifest["archives"]}


def emit_plan(manifest, out_dir):
    lines = ["# Isolated QA only. RELEASE_BLOCKED", f"OUT_DIR={shlex.quote(out_dir)}",
             'mkdir -p "$OUT_DIR"', 'cd "$OUT_DIR" || exit 1']
    for item in archive_items(manifest).values():
        name = shlex.quote(item["filename"])
        lines.append(f"curl -fL --proto '=https' --retry 3 -o {name} {shlex.quote(item['url'])} || exit 1")
        lines.append(f"echo '{item['sha256']}  {name}' | sha256sum -c - || exit 1")
    return "\n".join(lines) + "\n"


def digest_file(path, algorithm="sha256"):
    digest = hashlib.new(algorithm)
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_patches(sums, patches):
    if {name for name in sums if name.endswith(".patch")} != PROOT_PATCHES or set(patches) != PROOT_PATCHES:
        raise ValueError("wrong patch set")
    if any(hashlib.sha512(patches[name]).hexdigest() != sums[name] for name in PROOT_PATCHES):
        raise ValueError("wrong patch digest")
    return sorted(PROOT_PATCHES)


def runtime_mapping(recipes, log):
    """Separate recipe candidates, dynamic package metadata and actual link lines."""
    candidates = {}
    for key, component, pinned in (("musl", "musl", "1.2.5-r21"), ("gcc", "libgcc", "15.2.0-r2")):
        text = recipes[SOURCE_RECIPES[key] + "/APKBUILD"].decode("utf-8")
        versions = re.findall(r"^pkgver=([0-9.]+)$", text, re.M)
        revisions = re.findall(r"^pkgrel=([0-9]+)$", text, re.M)
        if len(versions) != 1 or len(revisions) != 1 or versions[0] + "-r" + revisions[0] != pinned:
            raise ValueError("unexpected runtime recipe")
        candidates[component] = {"recipe": pinned, "installed_revision": None, "linked_members": None}

    links = [line.split() for line in log.splitlines() if line.startswith("cc ")]
    static = [line for line in links if line[1:3] == ["-o", "proot"] and "-static" in line]
    loaders = [line for line in links if line[1:3] == ["-o", "loader/loader"]]
    if (len(static) != 1 or "-ltalloc" not in static[0] or "loader/loader-wrapped.o" not in static[0]
            or "-nostdlib" in static[0] or not loaders or
            any(not {"-static", "-nostdlib"}.issubset(line) for line in loaders)):
        raise ValueError("ambiguous static link command")
    packages = log.split(">>> proot*: Tracing dependencies...")
    if (len(packages) != 2 or "Create proot-static-5.4.0-r2.apk" not in packages[0]
            or "so:libc.musl-aarch64.so.1" not in packages[1]
            or "Create proot-5.4.0-r2.apk" not in packages[1]):
        raise ValueError("missing dynamic/static package boundary")
    return {"candidates": candidates, "static_link": "proot.static -static -ltalloc",
            "loader_link": "-static -nostdlib", "musl_soname_applies_to": "proot (dynamic)",
            "build_root_verified": False, "release_gate": "RELEASE_BLOCKED"}


def verify_archive(apk_path, folder, manifest, lock=DEFAULT_LOCK):
    """Validate locally held materials only. A positive QA result cannot open release."""
    result = verify_apk(apk_path, manifest, lock)
    result["signature_verified"] = False
    if not result["ok"]:
        return result
    try:
        items = archive_items(manifest)
        files = {key: folder / item["filename"] for key, item in items.items()}
        if len(files) != len(manifest["archives"]) or set(files) != set(SOURCE_RECIPES) | {"aports", "key", "buildlog"}:
            raise ValueError("missing archive pin")
        if {key: item["recipe"] for key, item in items.items() if "recipe" in item} != SOURCE_RECIPES:
            raise ValueError("invalid source recipe mapping")
        for key, path in files.items():
            if not path.is_file() or digest_file(path) != items[key]["sha256"]:
                raise ValueError(f"missing or changed archive: {key}")

        pkg = manifest["pinned_package"]
        # apk-tools apk-v2(5): .SIGN.RSA covers the compressed control stream.
        # Its signed .PKGINFO binds the compressed data stream by SHA-256.
        raw = apk_path.read_bytes()
        if sha256_hex(raw) != pkg["sha256"] or not result["datahash_verified"]:
            raise ValueError("changed APK")
        control = pkg["gzip_streams"][1]
        start = control["offset"]
        with tempfile.TemporaryDirectory() as temp, tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz",
                                                                 ignore_zeros=True) as tf:
            sig = Path(temp) / "signature"
            sig.write_bytes(tf.extractfile(signature_member_name(pkg["signature"])).read())
            subprocess.run(["openssl", "dgst", "-sha1", "-verify", files["key"], "-signature", sig],
                           input=raw[start:start + control["compressed_bytes"]], capture_output=True,
                           timeout=15, check=True)
        result["signature_verified"] = True

        prefix = "aports-" + pkg["aports_commit"] + "/"
        wanted = {path + "/APKBUILD" for path in SOURCE_RECIPES.values()}
        recipes = {}
        with tarfile.open(files["aports"], mode="r|gz") as archive:
            for member in archive:
                if not member.name.startswith(prefix):
                    continue
                path = member.name[len(prefix):]
                if member.isfile() and (path in wanted or path.startswith("community/proot/")):
                    if path in recipes:
                        raise ValueError("duplicate packaging file")
                    recipes[path] = archive.extractfile(member).read()
        for key, path in SOURCE_RECIPES.items():
            text = recipes[path + "/APKBUILD"].decode()
            sums = dict((name, sha) for sha, name in re.findall(r'([0-9a-f]{128})  ([^"\s]+)', text))
            if sums.get(files[key].name) != digest_file(files[key], "sha512"):
                raise ValueError(f"wrong upstream source: {key}")
            if key == "proot":
                patches = {name.removeprefix(path + "/"): data for name, data in recipes.items()
                           if name.startswith(path + "/") and name.endswith(".patch")}
                result["patches_verified"] = verify_patches(sums, patches)
        result["recipes_verified"] = sorted(SOURCE_RECIPES.values())
        log = files["buildlog"].read_text(encoding="utf-8")
        if not all(token in log for token in ("Installing talloc-static (2.4.3-r0)",
                                               "Installing uthash-dev (2.3.0-r0)", "-static -ltalloc")):
            raise ValueError("incomplete build log")
        result["runtime_mapping"] = runtime_mapping(recipes, log)
        result["archives_sha256"] = {key: item["sha256"] for key, item in items.items()}
    except (OSError, EOFError, KeyError, tarfile.TarError, ValueError, subprocess.SubprocessError) as exc:
        result["ok"] = False
        result["errors"].append(str(exc) if type(exc) is ValueError else "archive or RSA verification failed")
    return result


def emit_sbom(manifest):
    validate_inventory(manifest)
    pkg = manifest["pinned_package"]
    items = archive_items(manifest)
    packages = []
    relations = [{"spdxElementId": "SPDXRef-DOCUMENT", "relationshipType": "DESCRIBES",
                  "relatedSpdxElement": "SPDXRef-proot"}]
    for component in manifest["components"]:
        source = component["source"]
        ref = "SPDXRef-" + source
        confirmed = bool(component["version"])
        entry = {
            "SPDXID": ref, "name": component["name"], "filesAnalyzed": False,
            "licenseDeclared": component["license"] if confirmed else "NOASSERTION",
            "licenseConcluded": "NOASSERTION", "copyrightText": "NOASSERTION",
            "downloadLocation": pkg["url"] if source == "proot" else "NOASSERTION",
            "comment": component["evidence"] + " Source reference: " + items[source]["url"] +
                       " SHA-256 " + items[source]["sha256"] + " (" + component["license"] + ")",
        }
        if confirmed:
            entry["versionInfo"] = component["version"]
        if source == "proot":
            entry["name"] = pkg["pkgname"]
            entry["checksums"] = [{"algorithm": "SHA256", "checksumValue": pkg["sha256"]}]
        else:
            relations.append({"spdxElementId": "SPDXRef-proot", "relatedSpdxElement": ref,
                              "relationshipType": "STATIC_LINK" if source == "talloc" else
                              "DEPENDS_ON" if confirmed else "OTHER", "comment": component["evidence"]})
        packages.append(entry)
    identity = sha256_hex(json.dumps(manifest, sort_keys=True).encode())
    return {
        "spdxVersion": "SPDX-2.3", "dataLicense": "CC0-1.0", "SPDXID": "SPDXRef-DOCUMENT",
        "name": "proot-static-" + pkg["pkgver"] + "-isolated-qa",
        "documentNamespace": "https://github.com/Nyzeep/Orchestella-Studio/spdx/" + identity,
        "creationInfo": {"creators": ["Tool: orchestella-proot-compliance-2"],
                         "created": "2026-12-27T16:13:00Z"},
        "comment": "Isolated QA inventory. RELEASE_BLOCKED. The OTHER relationships are unconfirmed candidates.",
        "packages": packages, "relationships": relations,
    }


def qa_notice(folder, manifest):
    """For a previously verified source directory. Preserve original license texts."""
    validate_inventory(manifest)
    items = archive_items(manifest)
    sections = [(HERE / "PROOT-COMPLIANCE.md").read_bytes()]
    for key, name in (("proot", "proot-5.4.0/COPYING"), ("talloc", "talloc-2.4.3/LICENSE"),
                      ("uthash", "uthash-2.3.0/LICENSE"), ("musl", "musl-1.2.5/COPYRIGHT")):
        data = (folder / items[key]["filename"]).read_bytes()
        if sha256_hex(data) != items[key]["sha256"]:
            raise ValueError("changed license archive")
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tf:
            sections.append(name.encode() + b"\n" + tf.extractfile(name).read())
    for name in ("GPL-3.0.txt", "GCC-Runtime-Exception-3.1.txt"):
        sections.append((HERE.parents[1] / "app/src/main/assets/licenses" / name).read_bytes())
    return b"\n\n".join(sections)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--lock", type=Path, default=DEFAULT_LOCK)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_verify = sub.add_parser("verify-apk", help="verify cached proot-static.apk read-only")
    p_verify.add_argument("--apk", type=Path, required=True)

    p_archive = sub.add_parser("verify-archive", help="check pinned sources and official APK signature with OpenSSL")
    p_archive.add_argument("--apk", type=Path, required=True)
    p_archive.add_argument("--archive-dir", type=Path, required=True)
    p_plan = sub.add_parser("plan", help="print exact offline archival shell commands")
    p_plan.add_argument("--out-dir", default="./proot-compliance-archive")

    sub.add_parser("sbom", aliases=["sbom-template"], help="print isolated QA SPDX-2.3 JSON")
    sub.add_parser("status", help="print release gate status and blockers")

    args = parser.parse_args(argv)
    manifest = load_manifest(args.manifest)

    if args.cmd in {"verify-apk", "verify-archive"}:
        result = (verify_archive(args.apk, args.archive_dir, manifest, args.lock) if args.cmd == "verify-archive"
                  else verify_apk(args.apk, manifest, args.lock))
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0 if result["ok"] else 1
    if args.cmd == "plan":
        print(emit_plan(manifest, args.out_dir), end="")
        return 0
    if args.cmd in {"sbom", "sbom-template"}:
        try:
            sbom = emit_sbom(manifest)
        except (ValueError, KeyError, TypeError):
            print("RELEASE_BLOCKED: invalid QA inventory", file=sys.stderr)
            return 1
        print(json.dumps(sbom, ensure_ascii=False, indent=2))
        return 0
    if args.cmd == "status":
        print(
            json.dumps(
                {
                    "component": manifest["component"],
                    "scope": manifest["scope"],
                    "release_gate": manifest["release_gate"],
                    "pinned_archives": len(manifest["archives"]),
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
