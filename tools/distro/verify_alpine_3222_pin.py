#!/usr/bin/env python3
"""Verify the pinned Alpine 3.22.2 AArch64 minirootfs and official signing chain (W02.06).

Verifies:
1. Frozen pin identity (size=3,981,043 B, SHA-256=6bf49190...cea489) without mutating historical pins.
2. Official sidecar .sha256, .sha512, and detached PGP signature (.asc) from dl-cdn.alpinelinux.org
   with automatic retry and fallback mirrors/key sources.
3. Internal rootfs structure: /etc/alpine-release (3.22.2), /etc/apk/repositories (v3.22/main),
   /etc/apk/keys/*.rsa.pub official Alpine aarch64 signing keys, and installed apk-tools version.
4. Optionally emits a deterministic lock manifest JSON.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ALPINE_VERSION = "3.22.2"
ALPINE_BRANCH = "v3.22"
ALPINE_BRANCH_EOL = "2027-05-01"
ALPINE_ARCH = "aarch64"
ALPINE_TAR_NAME = f"alpine-minirootfs-{ALPINE_VERSION}-{ALPINE_ARCH}.tar.gz"
ALPINE_EXPECTED_SIZE = 3_981_043
ALPINE_EXPECTED_SHA256 = "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489"
ALPINE_EXPECTED_MAIN_REPO = f"https://dl-cdn.alpinelinux.org/alpine/{ALPINE_BRANCH}/main"

ALPINE_RELEASE_BASE_URLS: tuple[str, ...] = (
    f"https://dl-cdn.alpinelinux.org/alpine/{ALPINE_BRANCH}/releases/{ALPINE_ARCH}/",
    f"https://mirrors.tuna.tsinghua.edu.cn/alpine/{ALPINE_BRANCH}/releases/{ALPINE_ARCH}/",
    f"https://mirrors.aliyun.com/alpine/{ALPINE_BRANCH}/releases/{ALPINE_ARCH}/",
)
ALPINE_KEY_URLS: tuple[str, ...] = (
    "https://alpinelinux.org/keys/ncopa.asc",
)
ALPINE_RELEASE_KEY_FPR = "0482D84022F52DF1C4E7CD43293ACD0907D9495A"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def sha512_file(path: Path) -> str:
    h = hashlib.sha512()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def fetch_with_retry(
    urls: tuple[str, ...],
    *,
    retries: int = 3,
    timeout: int = 20,
    backoff_sec: float = 1.0,
) -> tuple[bytes, str]:
    """Fetch content from candidate URLs with retry and backoff; returns (bytes, source_url)."""
    last_err: Exception | None = None
    attempts = max(1, retries)
    for attempt in range(attempts):
        for url in urls:
            try:
                req = urllib.request.Request(
                    url,
                    headers={"User-Agent": "Orchestella-W0206-AlpineVerifier/1.0"},
                )
                with urllib.request.urlopen(req, timeout=timeout) as resp:
                    if resp.status != 200:
                        raise urllib.error.HTTPError(url, resp.status, "non-200", resp.headers, None)
                    return resp.read(), url
            except Exception as exc:
                last_err = exc
        if attempt + 1 < attempts:
            time.sleep(backoff_sec * (attempt + 1))
    raise RuntimeError(f"Failed to fetch from {urls} after {attempts} attempts: {last_err}")


def parse_checksum_sidecar(text: str, expected_filename: str) -> str:
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[-1].lstrip("*") == expected_filename:
            return parts[0].lower()
    raise ValueError(f"Checksum entry for {expected_filename} not found in sidecar")


def inspect_alpine_tarball(tar_path: Path) -> dict[str, Any]:
    """Inspect Alpine minirootfs tarball for release, apk repositories, keys, and apk-tools version."""
    release_text = ""
    repos: list[str] = []
    apk_keys: list[str] = []
    apk_key_ids: list[str] = []
    installed_pkgs: dict[str, str] = {}
    has_busybox = False
    has_apk_bin = False
    has_openrc = False

    with tarfile.open(tar_path, "r:gz") as tf:
        for member in tf.getmembers():
            norm = member.name.lstrip("./")
            if norm == "etc/alpine-release" and member.isfile():
                f = tf.extractfile(member)
                if f is not None:
                    release_text = f.read().decode("utf-8", errors="replace").strip()
            elif norm == "etc/apk/repositories" and member.isfile():
                f = tf.extractfile(member)
                if f is not None:
                    repos = [
                        line.strip()
                        for line in f.read().decode("utf-8", errors="replace").splitlines()
                        if line.strip() and not line.strip().startswith("#")
                    ]
            elif norm.startswith("etc/apk/keys/") and norm.endswith(".rsa.pub") and member.isfile():
                fname = Path(norm).name
                apk_keys.append(fname)
                stem = fname[: -len(".rsa.pub")]
                key_id = stem.rsplit("-", 1)[-1] if "-" in stem else stem
                apk_key_ids.append(key_id)
            elif norm == "lib/apk/db/installed" and member.isfile():
                f = tf.extractfile(member)
                if f is not None:
                    cur_p = None
                    cur_v = None
                    for line in f.read().decode("utf-8", errors="replace").splitlines():
                        if not line.strip():
                            if cur_p and cur_v:
                                installed_pkgs[cur_p] = cur_v
                            cur_p = None
                            cur_v = None
                        elif line.startswith("P:"):
                            cur_p = line[2:].strip()
                        elif line.startswith("V:"):
                            cur_v = line[2:].strip()
                    if cur_p and cur_v:
                        installed_pkgs[cur_p] = cur_v
            elif norm == "bin/busybox":
                has_busybox = True
            elif norm == "sbin/apk":
                has_apk_bin = True
            elif norm in ("sbin/openrc", "sbin/openrc-init"):
                has_openrc = True

    return {
        "alpine_release": release_text,
        "repositories": repos,
        "has_expected_v322_main_repo": any(
            r.rstrip("/") == ALPINE_EXPECTED_MAIN_REPO for r in repos
        ),
        "apk_key_count": len(apk_keys),
        "apk_key_ids": sorted(apk_key_ids),
        "installed_package_count": len(installed_pkgs),
        "apk_tools_version": installed_pkgs.get("apk-tools"),
        "busybox_version": installed_pkgs.get("busybox"),
        "musl_version": installed_pkgs.get("musl"),
        "alpine_keys_version": installed_pkgs.get("alpine-keys"),
        "ca_certificates_bundle_version": installed_pkgs.get("ca-certificates-bundle"),
        "has_busybox": has_busybox,
        "has_apk_bin": has_apk_bin,
        "has_openrc": has_openrc,
    }


def verify_gpg_signature(
    tar_path: Path,
    asc_path: Path,
    key_path: Path,
    expected_fpr: str = ALPINE_RELEASE_KEY_FPR,
) -> dict[str, Any]:
    gpg_bin = shutil.which("gpg")
    if not gpg_bin:
        raise RuntimeError("gpg executable not found on PATH")
    with tempfile.TemporaryDirectory(prefix="alpine-gpg-") as tmp:
        env = dict(os.environ)
        env["GNUPGHOME"] = tmp
        os.chmod(tmp, 0o700)
        imp = subprocess.run(
            [gpg_bin, "--batch", "--import", str(key_path)],
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )
        if imp.returncode != 0:
            raise RuntimeError(f"gpg import failed: {imp.stderr.strip()}")
        ver = subprocess.run(
            [gpg_bin, "--batch", "--status-fd", "1", "--verify", str(asc_path), str(tar_path)],
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )
        status_lines = ver.stdout.splitlines()
        validsig = next((line for line in status_lines if "VALIDSIG " in line), None)
        goodsig = next((line for line in status_lines if "GOODSIG " in line), None)
        if ver.returncode != 0 or validsig is None or goodsig is None:
            raise RuntimeError(
                f"PGP signature verification failed (rc={ver.returncode}): {ver.stderr.strip()}"
            )
        tokens = validsig.split()
        # [GNUPG:] VALIDSIG <fpr_in_sig> <sig_creation_date> <sig-timestamp> <expire-timestamp>
        #   <sig-version> <reserved> <pubkey-algo> <hash-algo> <sig-class> [<primary-key-fpr>]
        # Primary key fingerprint is token index 11 when present (>= 12 tokens).
        sig_fpr = tokens[2].upper() if len(tokens) > 2 else ""
        primary_fpr = tokens[11].upper() if len(tokens) >= 12 else sig_fpr
        norm_expected = expected_fpr.replace(" ", "").upper()
        if norm_expected not in (sig_fpr, primary_fpr):
            raise RuntimeError(
                f"PGP signer fingerprint mismatch: expected={norm_expected}, got sig={sig_fpr} primary={primary_fpr}"
            )
        return {
            "verified": True,
            "expected_fingerprint": norm_expected,
            "verified_fingerprint": primary_fpr,
            "goodsig_verified": True,
        }


def verify_pin(
    tar_path: Path,
    *,
    sidecar_dir: Path | None = None,
    key_path: Path | None = None,
    online: bool = False,
    retries: int = 3,
    timeout: int = 20,
) -> dict[str, Any]:
    if not tar_path.is_file():
        raise FileNotFoundError(f"Alpine rootfs tarball not found: {tar_path}")

    actual_size = tar_path.stat().st_size
    if actual_size != ALPINE_EXPECTED_SIZE:
        raise ValueError(
            f"Size mismatch for {tar_path.name}: expected={ALPINE_EXPECTED_SIZE}, actual={actual_size}"
        )
    actual_sha256 = sha256_file(tar_path)
    if actual_sha256 != ALPINE_EXPECTED_SHA256:
        raise ValueError(
            f"SHA-256 mismatch for {tar_path.name}: expected={ALPINE_EXPECTED_SHA256}, actual={actual_sha256}"
        )
    actual_sha512 = sha512_file(tar_path)

    sources_used: dict[str, str] = {"tarball": str(tar_path.name)}
    with tempfile.TemporaryDirectory(prefix="alpine-pin-verify-") as tmp:
        tmp_dir = Path(tmp)

        def _obtain(name: str, candidate_urls: tuple[str, ...]) -> Path:
            if sidecar_dir is not None and (sidecar_dir / name).is_file():
                sources_used[name] = f"local:{name}"
                return sidecar_dir / name
            if not online:
                raise FileNotFoundError(
                    f"Required verification file {name} not found in {sidecar_dir} (pass --online to fetch)"
                )
            data, src = fetch_with_retry(candidate_urls, retries=retries, timeout=timeout)
            sources_used[name] = src
            dest = tmp_dir / name
            dest.write_bytes(data)
            return dest

        sha256_sidecar = _obtain(
            f"{ALPINE_TAR_NAME}.sha256",
            tuple(b + f"{ALPINE_TAR_NAME}.sha256" for b in ALPINE_RELEASE_BASE_URLS),
        )
        sidecar_sha256 = parse_checksum_sidecar(
            sha256_sidecar.read_text(encoding="utf-8"), ALPINE_TAR_NAME
        )
        if sidecar_sha256 != actual_sha256:
            raise ValueError(
                f"Sidecar .sha256 mismatch: sidecar={sidecar_sha256}, actual={actual_sha256}"
            )

        sha512_sidecar = _obtain(
            f"{ALPINE_TAR_NAME}.sha512",
            tuple(b + f"{ALPINE_TAR_NAME}.sha512" for b in ALPINE_RELEASE_BASE_URLS),
        )
        sidecar_sha512 = parse_checksum_sidecar(
            sha512_sidecar.read_text(encoding="utf-8"), ALPINE_TAR_NAME
        )
        if sidecar_sha512 != actual_sha512:
            raise ValueError(
                f"Sidecar .sha512 mismatch: sidecar={sidecar_sha512}, actual={actual_sha512}"
            )

        asc_path = _obtain(
            f"{ALPINE_TAR_NAME}.asc",
            tuple(b + f"{ALPINE_TAR_NAME}.asc" for b in ALPINE_RELEASE_BASE_URLS),
        )
        if key_path is not None:
            if not key_path.is_file():
                raise FileNotFoundError(f"Explicit --key-file not found: {key_path}")
            resolved_key = key_path
            sources_used["ncopa.asc"] = f"local:{key_path.name}"
        else:
            resolved_key = _obtain("ncopa.asc", ALPINE_KEY_URLS)

        gpg_result = verify_gpg_signature(tar_path, asc_path, resolved_key)

    inspection = inspect_alpine_tarball(tar_path)
    if inspection["alpine_release"] != ALPINE_VERSION:
        raise ValueError(
            f"/etc/alpine-release mismatch: expected={ALPINE_VERSION}, got={inspection['alpine_release']!r}"
        )
    if not inspection["has_expected_v322_main_repo"]:
        raise ValueError(
            f"Expected {ALPINE_EXPECTED_MAIN_REPO} in /etc/apk/repositories, got {inspection['repositories']}"
        )
    if not inspection["has_busybox"] or not inspection["has_apk_bin"]:
        raise ValueError("Missing /bin/busybox or /sbin/apk inside Alpine minirootfs")
    if inspection["apk_key_count"] < 1:
        raise ValueError("No official /etc/apk/keys/*.rsa.pub keys found in Alpine minirootfs")

    return {
        "schema_version": 1,
        "distro_id": "alpine",
        "version": ALPINE_VERSION,
        "branch": ALPINE_BRANCH,
        "branch_eol": ALPINE_BRANCH_EOL,
        "architecture": ALPINE_ARCH,
        "package_manager": {
            "id": "alpine-apk",
            "command": "apk",
            "display_label": "Alpine apk (apk-tools)",
            "config_path": "/etc/apk/repositories",
            "expected_primary_repository": ALPINE_EXPECTED_MAIN_REPO,
            "default_signature_verification": True,
        },
        "init_mode": {
            "uml_init_script": "/um-command.sh",
            "init_implementation": "busybox-sh",
            "openrc_included": inspection["has_openrc"],
            "systemd_included": False,
        },
        "artifact": {
            "file_name": ALPINE_TAR_NAME,
            "official_url": ALPINE_RELEASE_BASE_URLS[0] + ALPINE_TAR_NAME,
            "size_bytes": actual_size,
            "sha256": actual_sha256,
            "sha512": actual_sha512,
        },
        "pgp_verification": gpg_result,
        "rootfs_inspection": inspection,
        "verification_sources": sources_used,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify Alpine 3.22.2 pin and official signing chain.")
    parser.add_argument("--tarball", type=Path, required=True, help="Path to alpine-minirootfs-3.22.2-aarch64.tar.gz")
    parser.add_argument("--sidecar-dir", type=Path, default=None, help="Directory holding .sha256/.sha512/.asc sidecars")
    parser.add_argument("--key-file", type=Path, default=None, help="Local Alpine release PGP key (ncopa.asc)")
    parser.add_argument("--online", action="store_true", help="Fetch missing sidecars/keys online with retry")
    parser.add_argument("--retries", type=int, default=3)
    parser.add_argument("--timeout", type=int, default=20)
    parser.add_argument("--write-lock", type=Path, default=None, help="Write deterministic lock JSON to path")
    args = parser.parse_args(argv)

    result = verify_pin(
        args.tarball,
        sidecar_dir=args.sidecar_dir,
        key_path=args.key_file,
        online=args.online,
        retries=args.retries,
        timeout=args.timeout,
    )
    rendered = json.dumps(result, indent=2, ensure_ascii=False) + "\n"
    if args.write_lock is not None:
        args.write_lock.parent.mkdir(parents=True, exist_ok=True)
        args.write_lock.write_text(rendered, encoding="utf-8", newline="\n")
    print(rendered, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
