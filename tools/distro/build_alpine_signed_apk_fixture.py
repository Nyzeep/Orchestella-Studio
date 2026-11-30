#!/usr/bin/env python3
"""Build a cryptographically signed Alpine v2 offline apk repository fixture (W02.06).

Generates an isolated test repository signed with an ephemeral RSA-2048 keypair:
- keys/<keyname>: trusted public key ONLY (ephemeral private keys are never persisted in output)
- repo/aarch64/orchestella-probe-1.0.0-r0.apk: valid signed Alpine v2 apk package
- repo/aarch64/APKINDEX.tar.gz: valid signed Alpine v2 repository index
- bad/orchestella-probe-tampered-1.0.0-r0.apk: tampered control/data stream (bad signature)
- bad/orchestella-probe-untrusted-1.0.0-r0.apk: signed by an untrusted key absent from keys/
- fixture-lock.json: deterministic SHA-256 and size manifest for device-validation staging

Supports --self-test-rootfs <alpine-minirootfs-tar.gz> on Linux/WSL with qemu-aarch64-static
to prove real Alpine apk-tools 2.14.9 installs the valid package with rc=0 (without
--allow-untrusted) and rejects both tampered and untrusted packages with non-zero rc.
"""

from __future__ import annotations

import argparse
import base64
import gzip
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path
from typing import Any

TRUSTED_KEY_NAME = "orchestella-w0206-test@orchestella.local.rsa.pub"
UNTRUSTED_KEY_NAME = "orchestella-w0206-untrusted@orchestella.local.rsa.pub"
PKG_NAME = "orchestella-probe"
PKG_VERSION = "1.0.0-r0"
PKG_ARCH = "aarch64"
PKG_FILENAME = f"{PKG_NAME}-{PKG_VERSION}.apk"
TAMPERED_FILENAME = f"{PKG_NAME}-tampered-{PKG_VERSION}.apk"
UNTRUSTED_FILENAME = f"{PKG_NAME}-untrusted-{PKG_VERSION}.apk"
PROBE_BIN_PATH = "usr/local/bin/orchestella-apk-probe"
PROBE_EXPECTED_OUTPUT = "ORCHESTELLA_ALPINE_SIGNED_APK_PROBE_V1"
FIXED_MTIME = 1730000000


def _gzip_bytes(raw: bytes) -> bytes:
    buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=buf, mtime=0, compresslevel=9) as gz:
        gz.write(raw)
    return buf.getvalue()


def _tar_ustar_bytes(
    entries: list[tuple[str, bytes | None, int]],
    *,
    include_eof_zeros: bool,
    embed_apk_checksum: bool = False,
) -> bytes:
    """Create a deterministic POSIX tar stream.

    ``data=None`` emits a directory entry (``DIRTYPE``); bytes emit a regular file.
    When ``embed_apk_checksum=True``, emits PAX ``APK-TOOLS.checksum.SHA1`` headers matching
    ``abuild-tar`` so ``apk-tools 2.14.9`` and ``apk-tools 3`` verify embedded file checksums
    with zero warnings.
    Alpine v2 apk signature and control tar streams omit ALL trailing 512-byte EOF zero blocks
    when concatenated (matching ``abuild-tar --cut``), whereas the final data/index tar stream
    keeps the standard 1024-byte EOF marker.
    """
    buf = io.BytesIO()
    fmt = tarfile.PAX_FORMAT if embed_apk_checksum else tarfile.USTAR_FORMAT
    with tarfile.open(fileobj=buf, mode="w", format=fmt) as tf:
        for name, data, mode in entries:
            ti = tarfile.TarInfo(name=name)
            ti.mode = mode
            ti.uid = 0
            ti.gid = 0
            ti.uname = "root"
            ti.gname = "root"
            ti.mtime = FIXED_MTIME
            if data is None:
                ti.type = tarfile.DIRTYPE
                ti.size = 0
                tf.addfile(ti)
            else:
                ti.type = tarfile.REGTYPE
                ti.size = len(data)
                if embed_apk_checksum:
                    ti.pax_headers = {"APK-TOOLS.checksum.SHA1": hashlib.sha1(data).hexdigest()}
                tf.addfile(ti, io.BytesIO(data))
    raw = buf.getvalue()
    # Strip Python tarfile's 10 KiB record padding down to exact 512-byte blocks
    end = len(raw)
    zero_block = b"\x00" * 512
    while end >= 512 and raw[end - 512 : end] == zero_block:
        end -= 512
    trimmed = raw[:end]
    if include_eof_zeros:
        return trimmed + (b"\x00" * 1024)
    return trimmed


def _openssl_bin() -> str:
    found = shutil.which("openssl")
    if not found:
        raise RuntimeError("openssl executable not found on PATH")
    return found


def _generate_rsa_keypair(priv_path: Path, pub_path: Path) -> None:
    openssl = _openssl_bin()
    subprocess.run(
        [openssl, "genrsa", "-out", str(priv_path), "2048"],
        check=True,
        capture_output=True,
    )
    subprocess.run(
        [openssl, "rsa", "-in", str(priv_path), "-pubout", "-out", str(pub_path)],
        check=True,
        capture_output=True,
    )


def _sign_sha256(priv_path: Path, payload: bytes) -> bytes:
    openssl = _openssl_bin()
    proc = subprocess.run(
        [openssl, "dgst", "-sha256", "-sign", str(priv_path)],
        input=payload,
        check=True,
        capture_output=True,
    )
    return proc.stdout


def _build_signature_stream(priv_path: Path, key_name: str, target_gz: bytes) -> bytes:
    sig = _sign_sha256(priv_path, target_gz)
    sig_tar = _tar_ustar_bytes([(f".SIGN.RSA256.{key_name}", sig, 0o644)], include_eof_zeros=False)
    return _gzip_bytes(sig_tar)


def _build_signed_apk(
    priv_path: Path,
    key_name: str,
    *,
    pkg_name: str = PKG_NAME,
    probe_output: str = PROBE_EXPECTED_OUTPUT,
) -> tuple[bytes, bytes, bytes, bytes, int]:
    """Return (apk_bytes, sig_gz, control_gz, data_gz, installed_size_bytes)."""
    script_bytes = f"#!/bin/sh\necho '{probe_output}'\n".encode("utf-8")
    data_tar = _tar_ustar_bytes(
        [
            ("usr", None, 0o755),
            ("usr/local", None, 0o755),
            ("usr/local/bin", None, 0o755),
            (PROBE_BIN_PATH, script_bytes, 0o755),
        ],
        include_eof_zeros=True,
        embed_apk_checksum=True,
    )
    data_gz = _gzip_bytes(data_tar)
    data_sha256 = hashlib.sha256(data_gz).hexdigest()
    installed_size = max(4096, len(script_bytes))

    pkginfo = (
        f"# Generated by Orchestella W02.06 fixture builder\n"
        f"pkgname = {pkg_name}\n"
        f"pkgver = {PKG_VERSION}\n"
        f"pkgdesc = Orchestella W02.06 signed offline Alpine apk probe package\n"
        f"url = https://orchestella.local/w0206\n"
        f"builddate = {FIXED_MTIME}\n"
        f"packager = Orchestella QA <qa@orchestella.local>\n"
        f"size = {installed_size}\n"
        f"arch = {PKG_ARCH}\n"
        f"origin = {pkg_name}\n"
        f"license = MIT\n"
        f"datahash = {data_sha256}\n"
    ).encode("utf-8")
    control_tar = _tar_ustar_bytes([(".PKGINFO", pkginfo, 0o644)], include_eof_zeros=False)
    control_gz = _gzip_bytes(control_tar)
    sig_gz = _build_signature_stream(priv_path, key_name, control_gz)
    return sig_gz + control_gz + data_gz, sig_gz, control_gz, data_gz, installed_size


def _build_signed_apkindex(
    priv_path: Path,
    key_name: str,
    *,
    apk_size: int,
    installed_size: int,
    control_gz: bytes,
) -> bytes:
    c_hash = "Q1" + base64.b64encode(hashlib.sha1(control_gz).digest()).decode("ascii")
    index_body = (
        f"C:{c_hash}\n"
        f"P:{PKG_NAME}\n"
        f"V:{PKG_VERSION}\n"
        f"A:{PKG_ARCH}\n"
        f"S:{apk_size}\n"
        f"I:{installed_size}\n"
        f"T:Orchestella W02.06 signed offline Alpine apk probe package\n"
        f"U:https://orchestella.local/w0206\n"
        f"L:MIT\n"
        f"o:{PKG_NAME}\n"
        f"m:Orchestella QA <qa@orchestella.local>\n"
        f"t:{FIXED_MTIME}\n"
        f"\n"
    ).encode("utf-8")
    desc_body = b"Orchestella W02.06 signed offline Alpine apk fixture\n"
    index_tar = _tar_ustar_bytes(
        [("DESCRIPTION", desc_body, 0o644), ("APKINDEX", index_body, 0o644)],
        include_eof_zeros=True,
    )
    index_gz = _gzip_bytes(index_tar)
    sig_gz = _build_signature_stream(priv_path, key_name, index_gz)
    return sig_gz + index_gz


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def build_fixture(output_dir: Path) -> dict[str, Any]:
    """Generate the complete signed + bad-signature offline apk fixture directory."""
    if output_dir.exists():
        shutil.rmtree(output_dir)
    keys_dir = output_dir / "keys"
    repo_arch_dir = output_dir / "repo" / PKG_ARCH
    bad_dir = output_dir / "bad"
    keys_dir.mkdir(parents=True, exist_ok=True)
    repo_arch_dir.mkdir(parents=True, exist_ok=True)
    bad_dir.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="alpine-apk-sign-keys-") as key_tmp:
        tmp_dir = Path(key_tmp)
        trusted_priv = tmp_dir / "trusted.rsa"
        trusted_pub = keys_dir / TRUSTED_KEY_NAME
        untrusted_priv = tmp_dir / "untrusted.rsa"
        untrusted_pub = tmp_dir / UNTRUSTED_KEY_NAME

        _generate_rsa_keypair(trusted_priv, trusted_pub)
        _generate_rsa_keypair(untrusted_priv, untrusted_pub)

        valid_apk, valid_sig_gz, valid_control_gz, _, installed_size = _build_signed_apk(
            trusted_priv, TRUSTED_KEY_NAME, pkg_name=PKG_NAME
        )
        apkindex_gz = _build_signed_apkindex(
            trusted_priv,
            TRUSTED_KEY_NAME,
            apk_size=len(valid_apk),
            installed_size=installed_size,
            control_gz=valid_control_gz,
        )
        # Tampered package: keep trusted key's signature stream from valid_apk, but attach a
        # different valid gzipped control+data stream (distinct pkgname so apk never short-circuits)
        _, _, alt_control_gz, alt_data_gz, _ = _build_signed_apk(
            trusted_priv,
            TRUSTED_KEY_NAME,
            pkg_name=f"{PKG_NAME}-tampered",
            probe_output="TAMPERED_PAYLOAD_MUST_BE_REJECTED",
        )
        tampered_bytes = valid_sig_gz + alt_control_gz + alt_data_gz

        untrusted_apk, _, _, _, _ = _build_signed_apk(
            untrusted_priv, UNTRUSTED_KEY_NAME, pkg_name=f"{PKG_NAME}-untrusted"
        )

    valid_path = repo_arch_dir / PKG_FILENAME
    index_path = repo_arch_dir / "APKINDEX.tar.gz"
    tampered_path = bad_dir / TAMPERED_FILENAME
    untrusted_path = bad_dir / UNTRUSTED_FILENAME

    valid_path.write_bytes(valid_apk)
    index_path.write_bytes(apkindex_gz)
    tampered_path.write_bytes(tampered_bytes)
    untrusted_path.write_bytes(untrusted_apk)

    files_meta: dict[str, dict[str, Any]] = {}
    for rel in (
        f"keys/{TRUSTED_KEY_NAME}",
        f"repo/{PKG_ARCH}/{PKG_FILENAME}",
        f"repo/{PKG_ARCH}/APKINDEX.tar.gz",
        f"bad/{TAMPERED_FILENAME}",
        f"bad/{UNTRUSTED_FILENAME}",
    ):
        p = output_dir / rel
        raw = p.read_bytes()
        files_meta[rel] = {
            "size_bytes": len(raw),
            "sha256": _sha256_bytes(raw),
        }

    lock = {
        "schema_version": 1,
        "fixture_id": "w0206-alpine-signed-apk-v1",
        "arch": PKG_ARCH,
        "package_name": PKG_NAME,
        "package_version": PKG_VERSION,
        "probe_binary": "/" + PROBE_BIN_PATH,
        "probe_expected_output": PROBE_EXPECTED_OUTPUT,
        "trusted_key_name": TRUSTED_KEY_NAME,
        "files": files_meta,
    }
    lock_path = output_dir / "fixture-lock.json"
    lock_path.write_text(json.dumps(lock, indent=2, ensure_ascii=True) + "\n", encoding="utf-8", newline="\n")
    return lock


def self_test_with_alpine_rootfs(fixture_dir: Path, rootfs_tar: Path) -> dict[str, Any]:
    """Run real Alpine 3.22.2 /sbin/apk via qemu-aarch64-static against the fixture."""
    qemu = shutil.which("qemu-aarch64-static")
    if not qemu:
        raise RuntimeError("qemu-aarch64-static not found on PATH")
    with tempfile.TemporaryDirectory(prefix="alpine-apk-selftest-") as tmp:
        root = Path(tmp) / "root"
        root.mkdir()
        with tarfile.open(rootfs_tar, "r:gz") as tf:
            if sys.version_info >= (3, 12):
                tf.extractall(root, filter="tar")
            else:
                tf.extractall(root)
        apk_bin = root / "sbin" / "apk"
        if not apk_bin.is_file():
            raise RuntimeError(f"Missing /sbin/apk in {rootfs_tar}")

        staged_fixture = Path(tmp) / "fixture"
        shutil.copytree(fixture_dir, staged_fixture)
        repo_file = Path(tmp) / "repositories"
        repo_file.write_text(f"{(staged_fixture / 'repo').resolve()}\n", encoding="utf-8", newline="\n")
        keys_dir = (staged_fixture / "keys").resolve()
        empty_keys = Path(tmp) / "empty-keys"
        empty_keys.mkdir()

        empty_repos = Path(tmp) / "empty-repositories"
        empty_repos.write_text("", encoding="utf-8", newline="\n")

        def _run_apk(*apk_args: str) -> subprocess.CompletedProcess[str]:
            cmd = [
                qemu,
                "-L",
                str(root),
                str(apk_bin),
                "--root",
                str(root),
                "--arch",
                PKG_ARCH,
                *apk_args,
            ]
            return subprocess.run(cmd, capture_output=True, text=True, check=False)

        # 1. Valid signed package from signed local repo WITHOUT --allow-untrusted
        valid_res = _run_apk(
            "--no-network",
            "--no-cache",
            "--repositories-file",
            str(repo_file),
            "--keys-dir",
            str(keys_dir),
            "add",
            PKG_NAME,
        )
        if valid_res.returncode != 0:
            raise RuntimeError(
                f"Valid signed apk install failed (rc={valid_res.returncode}): "
                f"stdout={valid_res.stdout!r} stderr={valid_res.stderr!r}"
            )
        installed_bin = root / PROBE_BIN_PATH
        if not installed_bin.is_file():
            raise RuntimeError("Probe script not installed by valid signed apk")
        exec_res = subprocess.run(
            ["/bin/sh", str(installed_bin)],
            capture_output=True,
            text=True,
            check=True,
        )
        if exec_res.stdout.strip() != PROBE_EXPECTED_OUTPUT:
            raise RuntimeError(f"Unexpected probe output: {exec_res.stdout!r}")

        # 2. Tampered package MUST be rejected with trusted keys and NO --allow-untrusted
        tampered_res = _run_apk(
            "--no-network",
            "--no-cache",
            "--repositories-file",
            str(empty_repos),
            "--keys-dir",
            str(keys_dir),
            "add",
            str((staged_fixture / "bad" / TAMPERED_FILENAME).resolve()),
        )
        if tampered_res.returncode == 0:
            raise RuntimeError("Tampered apk was unexpectedly accepted!")

        # 3. Untrusted-key package MUST be rejected when key is absent
        untrusted_res = _run_apk(
            "--no-network",
            "--no-cache",
            "--repositories-file",
            str(empty_repos),
            "--keys-dir",
            str(keys_dir),
            "add",
            str((staged_fixture / "bad" / UNTRUSTED_FILENAME).resolve()),
        )
        if untrusted_res.returncode == 0:
            raise RuntimeError("Untrusted-key apk was unexpectedly accepted!")

        # 4. Uninstall valid package, then verify it MUST be rejected when --keys-dir has no trusted key
        del_res = _run_apk("--no-network", "--repositories-file", str(empty_repos), "del", PKG_NAME)
        if del_res.returncode != 0:
            raise RuntimeError(f"Failed to uninstall {PKG_NAME}: {del_res.stderr!r}")
        nokey_res = _run_apk(
            "--no-network",
            "--no-cache",
            "--repositories-file",
            str(empty_repos),
            "--keys-dir",
            str(empty_keys),
            "add",
            str((staged_fixture / "repo" / PKG_ARCH / PKG_FILENAME).resolve()),
        )
        if nokey_res.returncode == 0:
            raise RuntimeError("Valid apk was unexpectedly accepted without its signing key!")

        return {
            "valid_install_rc": valid_res.returncode,
            "probe_output": exec_res.stdout.strip(),
            "tampered_rejected_rc": tampered_res.returncode,
            "tampered_stderr": (tampered_res.stderr or tampered_res.stdout).strip(),
            "untrusted_rejected_rc": untrusted_res.returncode,
            "untrusted_stderr": (untrusted_res.stderr or untrusted_res.stdout).strip(),
            "missing_key_rejected_rc": nokey_res.returncode,
            "missing_key_stderr": (nokey_res.stderr or nokey_res.stdout).strip(),
        }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build signed offline Alpine apk fixture for W02.06.")
    parser.add_argument("--output-dir", type=Path, required=True, help="Output directory for fixture files")
    parser.add_argument(
        "--self-test-rootfs",
        type=Path,
        default=None,
        help="Optional Alpine minirootfs tarball to self-test with real apk via qemu-aarch64-static",
    )
    args = parser.parse_args(argv)

    lock = build_fixture(args.output_dir)
    out: dict[str, Any] = {"lock": lock}
    if args.self_test_rootfs is not None:
        out["self_test"] = self_test_with_alpine_rootfs(args.output_dir, args.self_test_rootfs)
    print(json.dumps(out, indent=2, ensure_ascii=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
