#!/usr/bin/env python3
"""Solo-maintainer local Android release signing, approval, and verification tool.

Replaces hosted CI signing secrets and remote runtime URLs with an auditable,
fail-closed local workflow:

    preflight -> interactive local TTY approval -> local Gradle release build
    -> independent post-sign verification -> sanitized receipt & SHA256SUMS

Hard invariants:
- Never runs formal signing in CI or non-interactive (non-TTY) environments.
- Never accepts signing passwords on command-line arguments or writes to global
  ~/.gradle/gradle.properties.
- Never auto-approves or impersonates a second reviewer: authority_model is
  explicitly recorded as ``solo-maintainer-local-tty``.
- Signing approval is bound to exact candidate commit, version, runtime archive
  SHA-256, kernel source SHA-256, expected certificate SHA-256, single-use
  nonce, expiry TTL, and ``approval_scope="local-sign-only"`` (never public
  release, tag, or GitHub Release).
"""

from __future__ import annotations

import argparse
import datetime as dt
import getpass
import hashlib
import json
import os
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

import check_uml_payload
import runtime_sources

EXIT_OK = 0
EXIT_ERROR = 1
EXIT_POLICY_REFUSED = 65

AUTHORITY_MODEL = "solo-maintainer-local-tty"
APPROVAL_SCOPE_LOCAL_SIGN_ONLY = "local-sign-only"
DEFAULT_TTL_MINUTES = 30
REQUIRED_APPLICATION_ID = "io.github.nyzeep.orchestella"

AUTOMATION_ENV_VARS = (
    "CI",
    "GITHUB_ACTIONS",
    "GITLAB_CI",
    "JENKINS_URL",
    "BUILD_ID",
    "TF_BUILD",
    "CIRCLECI",
    "TRAVIS",
    "ORCHESTELLA_AGENT_MODE",
)

EXPECTED_RUNTIME_ENTRIES = (
    "Image",
    "QEMU-kernel-corresponding-source.tar",
    "resources/initramfs.cpio.gz",
    "jniLibs/arm64-v8a/libdroidlayer_qemu.so",
    "jniLibs/arm64-v8a/libgvproxy.so",
    "fast-profile/linux-fast",
    "fast-profile/stub_exe",
    "fast-profile/alpine-minirootfs-3.22.2-aarch64.tar.gz",
    "netfwd/passt_bionic",
    "netfwd/umnet_bionic",
    "pvm-payload/arm64-v8a/libfastlane_payload.so",
    "pvm-payload/arm64-v8a/libpvm_compiler_payload.so",
    "pvm-compiler/arm64-v8a/libLLVM.so",
    "pvm-compiler/arm64-v8a/libclang-cpp.so",
    "pvm-compiler/arm64-v8a/libc++_shared.so",
    "pvm-compiler/assets/PVM-COMPILER-MANIFEST",
)

CORRESPONDING_SOURCE_GAPS = (
    {
        "component": "historical-guest-agent-and-initramfs",
        "status": "OPEN_PUBLIC_RELEASE_BLOCKER",
        "detail": (
            "initramfs.cpio.gz (cfb4e95b...) ships historical guest-agent (e39fe5af...) "
            "built from commit 464b7437c997cc049252df5aeed2fabc302e0449 with Ubuntu 24.04 "
            "cross glibc/gcc/binutils plus Ticket 25 BusyBox/e2fsprogs/musl; verify and attach "
            "matching source bundle before public release."
        ),
    },
    {
        "component": "qemu-11.1.1-engine-and-static-deps",
        "status": "OPEN_PUBLIC_RELEASE_BLOCKER",
        "detail": (
            "libdroidlayer_qemu.so (QEMU 11.1.1 + 8 statically linked dependencies listed in "
            "QEMU-GPL-SOURCES.md) requires attaching its verified corresponding-source archive "
            "before public release; QEMU-kernel-corresponding-source.tar covers Linux 7.2.3 only."
        ),
    },
)


class PolicyRefusal(RuntimeError):
    """Fail-closed authorization or integrity refusal (exits with code 65)."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message


def utc_now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc).replace(microsecond=0)


def format_utc(ts: dt.datetime) -> str:
    return ts.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_utc(text: str) -> dt.datetime:
    if not isinstance(text, str) or not text.endswith("Z"):
        raise PolicyRefusal("INVALID_TIMESTAMP", f"Expected UTC ISO-8601 timestamp ending in Z, got: {text!r}")
    try:
        return dt.datetime.strptime(text, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=dt.timezone.utc)
    except ValueError as exc:
        raise PolicyRefusal("INVALID_TIMESTAMP", f"Malformed UTC timestamp: {text!r}") from exc


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def canonical_json_bytes(payload: Mapping[str, Any]) -> bytes:
    return json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def compute_payload_digest(payload: Mapping[str, Any], exclude_key: str) -> str:
    body = {k: v for k, v in payload.items() if k != exclude_key}
    return hashlib.sha256(canonical_json_bytes(body)).hexdigest()


def compute_manifest_digest(manifest: Mapping[str, Any]) -> str:
    return compute_payload_digest(manifest, "manifest_sha256")


def compute_receipt_digest(receipt: Mapping[str, Any]) -> str:
    return compute_payload_digest(receipt, "receipt_sha256")


def _run_git(repo_root: Path, args: Sequence[str]) -> str:
    env = dict(os.environ)
    env["GIT_CONFIG_COUNT"] = "0"
    proc = subprocess.run(
        ["git", *args],
        cwd=repo_root,
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.stdout.strip()


def read_repo_state(repo_root: Path) -> dict[str, Any]:
    head = _run_git(repo_root, ["rev-parse", "HEAD"])
    if not re.fullmatch(r"[0-9a-f]{40}", head):
        raise PolicyRefusal("INVALID_GIT_HEAD", f"Expected 40-hex git HEAD, got {head!r}")
    branch = _run_git(repo_root, ["rev-parse", "--abbrev-ref", "HEAD"])
    status_lines = [
        line for line in _run_git(repo_root, ["status", "--porcelain=v1", "--untracked-files=all"]).splitlines()
        if line.strip()
    ]
    return {
        "head_sha": head,
        "branch": branch,
        "dirty": bool(status_lines),
        "dirty_count": len(status_lines),
    }


def parse_gradle_release_identity(repo_root: Path) -> dict[str, Any]:
    gradle_path = repo_root / "app/build.gradle.kts"
    text = gradle_path.read_text(encoding="utf-8")
    m_block = re.search(r"^\s*defaultConfig\s*\{", text, re.MULTILINE)
    if not m_block:
        raise PolicyRefusal("MISSING_DEFAULT_CONFIG", "Cannot find defaultConfig in app/build.gradle.kts")
    depth = 0
    block = ""
    for idx in range(m_block.end() - 1, len(text)):
        if text[idx] == "{":
            depth += 1
        elif text[idx] == "}":
            depth -= 1
            if depth == 0:
                block = text[m_block.end() : idx]
                break
    app_id = re.search(r'applicationId\s*=\s*"([^"]+)"', block)
    ver_name = re.search(r'versionName\s*=\s*"([^"]+)"', block)
    ver_code = re.search(r"versionCode\s*=\s*([0-9]+)", block)
    if not app_id or not ver_name or not ver_code:
        raise PolicyRefusal("INCOMPLETE_RELEASE_IDENTITY", "Missing applicationId/versionName/versionCode")
    return {
        "application_id": app_id.group(1),
        "version_name": ver_name.group(1),
        "version_code": int(ver_code.group(1)),
    }


def load_release_bundle_manifest(repo_root: Path) -> dict[str, Any]:
    path = repo_root / "tools/release/release_bundle_manifest.json"
    data = json.loads(path.read_text(encoding="utf-8"))
    cert = str(data.get("release_signing_certificate_sha256", "")).strip().lower()
    rt_sha = str(data.get("runtime_archive_sha256", "")).strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", cert):
        raise PolicyRefusal("INVALID_CERT_PIN", "release_signing_certificate_sha256 pin is missing or malformed")
    if not re.fullmatch(r"[0-9a-f]{64}", rt_sha):
        raise PolicyRefusal("INVALID_RUNTIME_PIN", "runtime_archive_sha256 pin is missing or malformed")
    return data


def load_kernel_source_pin(repo_root: Path) -> dict[str, str]:
    path = repo_root / "app/src/main/assets/QEMU-BUILD-INPUTS"
    pins: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("guest_kernel_"):
            k, _, v = line.partition("=")
            pins[k.strip()] = v.strip()
    return pins


def refuse_automation_environment(env: Mapping[str, str]) -> None:
    for key in AUTOMATION_ENV_VARS:
        val = env.get(key, "")
        if val and val.strip().lower() not in ("0", "false", "no"):
            raise PolicyRefusal(
                "CI_ENVIRONMENT_REFUSED",
                f"Local maintainer signing is forbidden when automation variable {key} is set.",
            )


def refuse_non_interactive_tty(stdin_obj: Any) -> None:
    isatty = getattr(stdin_obj, "isatty", None)
    if not callable(isatty) or not isatty():
        raise PolicyRefusal(
            "NON_INTERACTIVE_APPROVAL_REFUSED",
            "Formal signing requires an interactive local terminal (TTY); piped or scripted input is refused.",
        )


def verify_runtime_archive(runtime_zip: Path, expected_sha256: str) -> dict[str, Any]:
    if not runtime_zip.is_file():
        raise PolicyRefusal("RUNTIME_ARCHIVE_MISSING", f"Runtime archive not found: {runtime_zip.name}")
    actual = sha256_file(runtime_zip)
    if actual != expected_sha256.lower():
        raise PolicyRefusal(
            "RUNTIME_ARCHIVE_SHA256_MISMATCH",
            f"Runtime archive digest mismatch: expected {expected_sha256}, observed {actual}",
        )
    with zipfile.ZipFile(runtime_zip) as zf:
        names = set(zf.namelist())
        missing = [item for item in EXPECTED_RUNTIME_ENTRIES if item not in names]
        if missing:
            raise PolicyRefusal(
                "RUNTIME_ARCHIVE_INCOMPLETE",
                f"Runtime archive missing required entries: {', '.join(missing)}",
            )
        upstream_count = sum(1 for n in names if n.startswith("upstream/") and not n.endswith("/"))
        if upstream_count < 12:
            raise PolicyRefusal(
                "RUNTIME_ARCHIVE_UPSTREAM_INCOMPLETE",
                f"Expected >=12 upstream UML source entries, found {upstream_count}",
            )
    return {
        "archive_name": runtime_zip.name,
        "archive_sha256": actual,
        "entry_count": len(names),
        "upstream_source_count": upstream_count,
    }


def source_status(directory: Path, payload: Path, *, apk: bool = False) -> dict[str, Any]:
    try:
        verified = runtime_sources.verify(directory, payload, apk=apk)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as exc:
        raise PolicyRefusal("SOURCE_CHECK_FAILED", str(exc)) from exc
    return {
        "verified_archives": {runtime_sources.NAMES[key]: sha for key, sha in verified.items()},
        "open_public_release_blockers": [
            gap for gap in CORRESPONDING_SOURCE_GAPS if gap["component"] not in verified
        ],
    }


def build_presign_manifest(
    repo_root: Path,
    runtime_zip: Path,
    out_dir: Path,
    *,
    ttl_minutes: int = DEFAULT_TTL_MINUTES,
    now: dt.datetime | None = None,
    allow_dirty_for_preview: bool = False,
) -> dict[str, Any]:
    repo_state = read_repo_state(repo_root)
    if repo_state["dirty"] and not allow_dirty_for_preview:
        raise PolicyRefusal(
            "DIRTY_WORKTREE_REFUSED",
            f"Worktree has {repo_state['dirty_count']} uncommitted change(s); commit or clean before signing preflight.",
        )
    identity = parse_gradle_release_identity(repo_root)
    if identity["application_id"] != REQUIRED_APPLICATION_ID:
        raise PolicyRefusal(
            "INVALID_APPLICATION_ID",
            f"Expected {REQUIRED_APPLICATION_ID}, found {identity['application_id']}",
        )
    bundle_manifest = load_release_bundle_manifest(repo_root)
    kernel_pins = load_kernel_source_pin(repo_root)
    runtime_info = verify_runtime_archive(runtime_zip, bundle_manifest["runtime_archive_sha256"])

    created = now or utc_now()
    expires = created + dt.timedelta(minutes=max(1, ttl_minutes))
    manifest: dict[str, Any] = {
        "schema": 1,
        "kind": "orchestella-local-presign-manifest",
        "authority_model": AUTHORITY_MODEL,
        "approval_scope": APPROVAL_SCOPE_LOCAL_SIGN_ONLY,
        "public_release_authorized": False,
        "candidate_commit": repo_state["head_sha"],
        "candidate_branch": repo_state["branch"],
        "worktree_clean": not repo_state["dirty"],
        "application_id": identity["application_id"],
        "version_name": identity["version_name"],
        "version_code": identity["version_code"],
        "expected_certificate_sha256": bundle_manifest["release_signing_certificate_sha256"].lower(),
        "runtime_archive_sha256": runtime_info["archive_sha256"],
        "runtime_archive_entries": runtime_info["entry_count"],
        "guest_kernel_image_sha256": kernel_pins.get("guest_kernel_image_sha256", ""),
        "guest_kernel_source_bundle": kernel_pins.get("guest_kernel_source_bundle", ""),
        "guest_kernel_source_bundle_sha256": kernel_pins.get("guest_kernel_source_bundle_sha256", ""),
        "output_directory_name": out_dir.name,
        "nonce": secrets.token_hex(16),
        "created_at_utc": format_utc(created),
        "expires_at_utc": format_utc(expires),
        "corresponding_source_status": {
            "linux_guest_kernel": "CLOSED",
            "uml_corresponding_source": "CLOSED",
            **source_status(out_dir, runtime_zip),
        },
    }
    manifest["manifest_sha256"] = compute_manifest_digest(manifest)
    return manifest


def load_consumed_ledger(ledger_path: Path) -> set[str]:
    if not ledger_path.is_file():
        return set()
    data = json.loads(ledger_path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not isinstance(data.get("consumed"), list):
        raise PolicyRefusal("CORRUPT_APPROVAL_LEDGER", "Approval replay ledger is malformed.")
    return {str(item) for item in data["consumed"]}


def record_consumed_ledger(ledger_path: Path, key: str) -> None:
    consumed = load_consumed_ledger(ledger_path)
    consumed.add(key)
    ledger_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = ledger_path.with_suffix(".tmp")
    tmp.write_text(json.dumps({"schema": 1, "consumed": sorted(consumed)}, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, ledger_path)


def validate_presign_manifest(
    manifest: Mapping[str, Any],
    repo_root: Path,
    runtime_zip: Path,
    ledger_path: Path,
    *,
    now: dt.datetime | None = None,
    out_dir: Path | None = None,
) -> None:
    if manifest.get("kind") != "orchestella-local-presign-manifest" or manifest.get("schema") != 1:
        raise PolicyRefusal("INVALID_MANIFEST_KIND", "Unsupported pre-sign manifest schema or kind.")
    if manifest.get("authority_model") != AUTHORITY_MODEL:
        raise PolicyRefusal(
            "INVALID_AUTHORITY_MODEL",
            f"Expected authority_model={AUTHORITY_MODEL!r}, got {manifest.get('authority_model')!r}",
        )
    if manifest.get("approval_scope") != APPROVAL_SCOPE_LOCAL_SIGN_ONLY:
        raise PolicyRefusal(
            "INVALID_APPROVAL_SCOPE",
            f"Only approval_scope={APPROVAL_SCOPE_LOCAL_SIGN_ONLY!r} is permitted.",
        )
    if manifest.get("public_release_authorized") is not False:
        raise PolicyRefusal(
            "PUBLIC_RELEASE_FORBIDDEN",
            "Local signing approval cannot authorize public release.",
        )
    expected_digest = compute_manifest_digest(manifest)
    if manifest.get("manifest_sha256") != expected_digest:
        raise PolicyRefusal("TAMPERED_MANIFEST", "Pre-sign manifest digest mismatch.")

    current_time = now or utc_now()
    expires = parse_utc(str(manifest.get("expires_at_utc", "")))
    if current_time > expires:
        raise PolicyRefusal("APPROVAL_EXPIRED", f"Pre-sign manifest expired at {format_utc(expires)}.")

    nonce = str(manifest.get("nonce", ""))
    if not re.fullmatch(r"[0-9a-f]{32}", nonce):
        raise PolicyRefusal("INVALID_NONCE", "Pre-sign manifest nonce must be 32 lowercase hex chars.")
    replay_key = f"{manifest['manifest_sha256']}:{nonce}"
    if replay_key in load_consumed_ledger(ledger_path):
        raise PolicyRefusal("APPROVAL_REPLAYED", "This pre-sign approval manifest/nonce was already consumed.")

    repo_state = read_repo_state(repo_root)
    if repo_state["dirty"]:
        raise PolicyRefusal("DIRTY_WORKTREE_REFUSED", "Git worktree is dirty; refusing to sign.")
    if repo_state["head_sha"] != manifest.get("candidate_commit"):
        raise PolicyRefusal(
            "CANDIDATE_COMMIT_MISMATCH",
            f"HEAD {repo_state['head_sha']} differs from approved candidate {manifest.get('candidate_commit')}.",
        )

    identity = parse_gradle_release_identity(repo_root)
    if (
        identity["application_id"] != manifest.get("application_id")
        or identity["version_name"] != manifest.get("version_name")
        or identity["version_code"] != manifest.get("version_code")
    ):
        raise PolicyRefusal("VERSION_IDENTITY_MISMATCH", "Gradle version/appId changed after preflight.")

    bundle_manifest = load_release_bundle_manifest(repo_root)
    if bundle_manifest["release_signing_certificate_sha256"].lower() != str(
        manifest.get("expected_certificate_sha256", "")
    ).lower():
        raise PolicyRefusal("CERTIFICATE_PIN_MISMATCH", "Expected certificate fingerprint changed after preflight.")
    if bundle_manifest["runtime_archive_sha256"].lower() != str(
        manifest.get("runtime_archive_sha256", "")
    ).lower():
        raise PolicyRefusal("RUNTIME_PIN_MISMATCH", "Runtime archive pin changed after preflight.")
    verify_runtime_archive(runtime_zip, str(manifest["runtime_archive_sha256"]))
    if out_dir is not None:
        status = source_status(out_dir, runtime_zip)
        approved = manifest.get("corresponding_source_status", {})
        if any(approved.get(key) != value for key, value in status.items()):
            raise PolicyRefusal("SOURCE_SET_CHANGED", "Source attachments changed since preflight.")


def expected_confirmation_phrase(version_name: str, candidate_commit: str) -> str:
    return f"APPROVE SIGN {version_name} {candidate_commit[:8]}"


def inspect_keystore_certificate_sha256(
    keystore: Path,
    key_alias: str,
    store_password: str,
    *,
    keytool_bin: str = "keytool",
) -> str:
    if not keystore.is_file():
        raise PolicyRefusal("KEYSTORE_MISSING", "Keystore path does not exist or is not a regular file.")
    # Pass password through stdin (never command-line arguments) to prevent process-list leaks.
    proc = subprocess.run(
        [keytool_bin, "-list", "-v", "-keystore", str(keystore), "-alias", key_alias],
        input=store_password + "\n",
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise PolicyRefusal("KEYSTORE_UNREADABLE", "keytool failed to inspect the keystore/alias.")
    match = re.search(r"SHA256:\s*([0-9A-Fa-f:]{95})", proc.stdout)
    if not match:
        raise PolicyRefusal("CERTIFICATE_FINGERPRINT_UNAVAILABLE", "Could not parse SHA256 certificate digest.")
    return match.group(1).replace(":", "").lower()


def write_ephemeral_signing_properties(
    temp_dir: Path,
    *,
    keystore: Path,
    store_password: str,
    key_alias: str,
    key_password: str,
) -> Path:
    temp_dir.mkdir(parents=True, exist_ok=True)
    props_path = temp_dir / f"signing-{secrets.token_hex(8)}.properties"

    def _escape(val: str) -> str:
        # Gradle calls Properties.load(InputStream), which interprets bytes as
        # Latin-1. Escape UTF-16 code units so a non-ASCII keystore path survives.
        value = val.encode("utf-16-be")
        result = []
        for offset in range(0, len(value), 2):
            code = int.from_bytes(value[offset:offset + 2], "big")
            if code == 92:
                result.append("\\\\")
            elif 32 <= code < 127 and not (offset == 0 and code == 32):
                result.append(chr(code))
            else:
                result.append(f"\\u{code:04x}")
        return "".join(result)

    content = (
        f"orchestella.signing.storeFile={_escape(str(keystore.resolve()))}\n"
        f"orchestella.signing.storePassword={_escape(store_password)}\n"
        f"orchestella.signing.keyAlias={_escape(key_alias)}\n"
        f"orchestella.signing.keyPassword={_escape(key_password)}\n"
    )
    fd = os.open(str(props_path), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        os.write(fd, content.encode("utf-8"))
    finally:
        os.close(fd)
    try:
        os.chmod(props_path, stat.S_IRUSR | stat.S_IWUSR)
    except OSError:
        pass
    return props_path


def shred_file(path: Path | None) -> None:
    if path is None or not path.exists():
        return
    try:
        size = path.stat().st_size
        if size > 0:
            with path.open("r+b") as fh:
                fh.write(b"\x00" * size)
                fh.flush()
    except OSError:
        pass
    try:
        path.unlink(missing_ok=True)
    except OSError:
        pass


def build_approval_receipt(
    manifest: Mapping[str, Any],
    *,
    approved_at: dt.datetime | None = None,
) -> dict[str, Any]:
    ts = approved_at or utc_now()
    receipt = {
        "schema": 1,
        "kind": "orchestella-local-signing-approval",
        "authority_model": AUTHORITY_MODEL,
        "approval_scope": APPROVAL_SCOPE_LOCAL_SIGN_ONLY,
        "public_release_authorized": False,
        "presign_manifest_sha256": manifest["manifest_sha256"],
        "candidate_commit": manifest["candidate_commit"],
        "application_id": manifest["application_id"],
        "version_name": manifest["version_name"],
        "version_code": manifest["version_code"],
        "expected_certificate_sha256": manifest["expected_certificate_sha256"],
        "runtime_archive_sha256": manifest["runtime_archive_sha256"],
        "nonce": manifest["nonce"],
        "approved_at_utc": format_utc(ts),
        "expires_at_utc": manifest["expires_at_utc"],
    }
    receipt["receipt_sha256"] = compute_receipt_digest(receipt)
    return receipt


def validate_approval_receipt(
    receipt: Mapping[str, Any],
    repo_root: Path,
    *,
    env: Mapping[str, str] | None = None,
    now: dt.datetime | None = None,
) -> None:
    """Validates an approval receipt before Gradle touches the release keystore."""
    refuse_automation_environment(env if env is not None else os.environ)
    if receipt.get("kind") != "orchestella-local-signing-approval" or receipt.get("schema") != 1:
        raise PolicyRefusal("INVALID_RECEIPT_KIND", "Unsupported signing approval receipt kind or schema.")
    if receipt.get("authority_model") != AUTHORITY_MODEL:
        raise PolicyRefusal(
            "INVALID_AUTHORITY_MODEL",
            f"Expected authority_model={AUTHORITY_MODEL!r}, got {receipt.get('authority_model')!r}",
        )
    if receipt.get("approval_scope") != APPROVAL_SCOPE_LOCAL_SIGN_ONLY:
        raise PolicyRefusal(
            "INVALID_APPROVAL_SCOPE",
            f"Only approval_scope={APPROVAL_SCOPE_LOCAL_SIGN_ONLY!r} is permitted.",
        )
    if receipt.get("public_release_authorized") is not False:
        raise PolicyRefusal(
            "PUBLIC_RELEASE_FORBIDDEN",
            "Local signing approval receipt cannot authorize public release.",
        )
    if receipt.get("receipt_sha256") != compute_receipt_digest(receipt):
        raise PolicyRefusal("TAMPERED_APPROVAL_RECEIPT", "Approval receipt digest mismatch.")
    if not re.fullmatch(r"[0-9a-f]{32}", str(receipt.get("nonce", ""))):
        raise PolicyRefusal("INVALID_NONCE", "Approval receipt nonce is missing or malformed.")

    current_time = now or utc_now()
    expires = parse_utc(str(receipt.get("expires_at_utc", "")))
    if current_time > expires:
        raise PolicyRefusal("APPROVAL_EXPIRED", f"Approval receipt expired at {format_utc(expires)}.")

    repo_state = read_repo_state(repo_root)
    if repo_state["dirty"]:
        raise PolicyRefusal("DIRTY_WORKTREE_REFUSED", "Git worktree is dirty; refusing release signing.")
    if repo_state["head_sha"] != receipt.get("candidate_commit"):
        raise PolicyRefusal(
            "CANDIDATE_COMMIT_MISMATCH",
            f"HEAD {repo_state['head_sha']} differs from approved commit {receipt.get('candidate_commit')}.",
        )

    identity = parse_gradle_release_identity(repo_root)
    if (
        identity["application_id"] != receipt.get("application_id")
        or identity["version_name"] != receipt.get("version_name")
        or identity["version_code"] != receipt.get("version_code")
    ):
        raise PolicyRefusal("VERSION_IDENTITY_MISMATCH", "Gradle version/appId does not match approval receipt.")

    bundle_manifest = load_release_bundle_manifest(repo_root)
    if bundle_manifest["release_signing_certificate_sha256"].lower() != str(
        receipt.get("expected_certificate_sha256", "")
    ).lower():
        raise PolicyRefusal("CERTIFICATE_PIN_MISMATCH", "Certificate pin does not match approval receipt.")
    if bundle_manifest["runtime_archive_sha256"].lower() != str(
        receipt.get("runtime_archive_sha256", "")
    ).lower():
        raise PolicyRefusal("RUNTIME_PIN_MISMATCH", "Runtime archive pin does not match approval receipt.")


def request_interactive_approval(
    manifest: Mapping[str, Any],
    *,
    env: Mapping[str, str] | None = None,
    stdin_obj: Any = None,
    input_fn: Callable[[str], str] = input,
    secret_fn: Callable[[str], str] = getpass.getpass,
    cert_inspector: Callable[[Path, str, str], str] = inspect_keystore_certificate_sha256,
) -> tuple[dict[str, Any], Path, str, str, str]:
    refuse_automation_environment(env if env is not None else os.environ)
    refuse_non_interactive_tty(stdin_obj if stdin_obj is not None else sys.stdin)

    phrase = expected_confirmation_phrase(str(manifest["version_name"]), str(manifest["candidate_commit"]))
    print("\n================ Orchestella 本地正式签名审批清单 ================")
    print(f"授权模式       : {AUTHORITY_MODEL}（单人维护者本机亲自审批，不冒充第二审批人）")
    print(f"本次授权范围   : {APPROVAL_SCOPE_LOCAL_SIGN_ONLY}（仅本地签名，不含打 tag / 推送 / 公开 Release）")
    print(f"包名与版本     : {manifest['application_id']}  v{manifest['version_name']} (code={manifest['version_code']})")
    print(f"候选完整 SHA   : {manifest['candidate_commit']}")
    print(f"工作树干净     : {manifest['worktree_clean']}")
    print(f"运行包 SHA-256 : {manifest['runtime_archive_sha256']}")
    print(f"内核源码 SHA   : {manifest['guest_kernel_source_bundle_sha256']}")
    for name, sha in manifest["corresponding_source_status"]["verified_archives"].items():
        print(f"{name}  {sha}")
    print(f"预期证书 SHA   : {manifest['expected_certificate_sha256']}")
    print(f"清单摘要       : {manifest['manifest_sha256']}")
    print(f"有效期至 (UTC) : {manifest['expires_at_utc']}")
    print("==================================================================\n")

    typed = input_fn(f"请输入确认口令 [{phrase}]（直接回车取消）: ").strip()
    if not typed:
        raise PolicyRefusal("APPROVAL_CANCELLED", "Maintainer cancelled signing confirmation.")
    if typed != phrase:
        raise PolicyRefusal("APPROVAL_PHRASE_MISMATCH", "Confirmation phrase did not match candidate.")

    keystore_raw = input_fn("请输入正式签名密钥库文件路径: ").strip().strip('"').strip("'")
    if not keystore_raw:
        raise PolicyRefusal("KEYSTORE_MISSING", "No keystore path entered.")
    keystore = Path(keystore_raw).expanduser()
    key_alias = input_fn("请输入密钥别名 [orchestella-release]: ").strip() or "orchestella-release"
    store_password = secret_fn("请输入密钥库口令: ")
    key_password = secret_fn("请输入密钥口令（与库口令相同可直接回车）: ") or store_password
    if not store_password or not key_password:
        raise PolicyRefusal("KEYSTORE_PASSWORD_EMPTY", "Keystore and key passwords must be non-empty.")

    observed_cert = cert_inspector(keystore, key_alias, store_password)
    expected_cert = str(manifest["expected_certificate_sha256"]).lower()
    if observed_cert != expected_cert:
        raise PolicyRefusal(
            "WRONG_SIGNING_CERTIFICATE",
            f"Keystore certificate SHA-256 {observed_cert} does not match pinned release certificate {expected_cert}.",
        )
    return build_approval_receipt(manifest), keystore, store_password, key_alias, key_password


def stage_runtime_into_worktree(repo_root: Path, runtime_dir: Path) -> list[Path]:
    """Copies pinned runtime payloads from extracted runtime_dir into gitignored worktree locations."""
    staged: list[Path] = []
    copies = [
        (runtime_dir / "Image", repo_root / "app/src/main/assets/Image"),
        (runtime_dir / "resources/initramfs.cpio.gz", repo_root / "app/src/main/resources/initramfs.cpio.gz"),
        (runtime_dir / "jniLibs/arm64-v8a/libdroidlayer_qemu.so", repo_root / "app/src/main/jniLibs/arm64-v8a/libdroidlayer_qemu.so"),
        (runtime_dir / "jniLibs/arm64-v8a/libgvproxy.so", repo_root / "app/src/main/jniLibs/arm64-v8a/libgvproxy.so"),
    ]
    for src, dst in copies:
        if not src.is_file():
            raise PolicyRefusal("STAGING_INPUT_MISSING", f"Missing extracted runtime file: {src.name}")
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        staged.append(dst)
    return staged


def cleanup_staged_files(paths: Sequence[Path]) -> None:
    for path in paths:
        try:
            path.unlink(missing_ok=True)
        except OSError:
            pass


def _release_uml_profile(
    apk_path: Path, upstream_dir: Path | None, expected_full_profile: bool | None,
) -> bool:
    """Select the source scope from shipped bytes, not the manifest alone."""
    entries = [check_uml_payload.FULL_MANIFEST_ENTRY] + [
        check_uml_payload.LIB_DIR + name for name in check_uml_payload.REQUIRED_FULL_NAMES
    ]
    with zipfile.ZipFile(apk_path) as archive:
        names = archive.namelist()
    full_profile = any(entry in names for entry in entries)
    if full_profile and any(names.count(entry) != 1 for entry in entries):
        raise PolicyRefusal("UML_PROFILE_INCOMPLETE", "Expected one full kernel, stub and accounting manifest.")
    if expected_full_profile is not None and full_profile != expected_full_profile:
        raise PolicyRefusal("UML_PROFILE_MISMATCH", "APK profile differs from the approved runtime inputs.")
    if full_profile and (upstream_dir is None or not upstream_dir.is_dir()):
        raise PolicyRefusal("UML_SOURCE_INPUTS_MISSING", "A full UML release requires --upstream-dir.")
    return full_profile


def run_post_sign_verification(
    repo_root: Path,
    apk_path: Path,
    *,
    kernel_source: Path,
    upstream_dir: Path | None,
    candidate_commit: str,
    version_name: str,
    out_dir: Path,
    guest_agent_source_bundle: Path | None = None,
    expected_full_profile: bool | None = None,
) -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    py = sys.executable
    checks: list[dict[str, Any]] = []

    def _run_gate(name: str, cmd: list[str]) -> str:
        proc = subprocess.run(cmd, cwd=repo_root, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if proc.returncode != 0:
            raise PolicyRefusal(
                "POST_SIGN_GATE_FAILED",
                f"Verification gate '{name}' failed (rc={proc.returncode}): {(proc.stdout + proc.stderr).strip()[:600]}",
            )
        checks.append({"gate": name, "status": "PASS"})
        return proc.stdout.strip()

    verify_json = out_dir / "release-verification.json"
    _run_gate(
        "verify_apk",
        [
            py, "tools/release/verify_apk.py",
            "--apk", str(apk_path),
            "--expected-application-id", REQUIRED_APPLICATION_ID,
            "--expected-version-name", version_name,
            "--json", str(verify_json),
        ],
    )
    _run_gate(
        "check_compat_release",
        [py, "-B", "tools/release/check_compat_release.py", "--apk", str(apk_path)],
    )
    _run_gate(
        "repack_pvm_payload_verify_aligned",
        [py, "tools/release/repack_pvm_payload.py", "--verify-aligned", "--apk", str(apk_path)],
    )
    uml_payload_cmd = [
        py, "tools/release/check_uml_payload.py",
        "--apk", str(apk_path),
        "--fullpkg",
        "--require-release-attribution-closed",
    ]
    full_profile = _release_uml_profile(apk_path, upstream_dir, expected_full_profile)
    if full_profile:
        uml_payload_cmd.extend([
            "--require-full-profile", "--pin-source",
            str(repo_root / "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"),
        ])
    _run_gate(
        "check_uml_payload_fullpkg",
        uml_payload_cmd,
    )
    _run_gate(
        "check_runtime_payload_with_kernel_source",
        [
            py, "tools/release/check_runtime_payload.py",
            "--apk", str(apk_path),
            "--kernel-source", str(kernel_source),
        ],
    )
    _run_gate(
        "check_busybox_uml_notice",
        [py, "tools/release/check_busybox_uml_notice.py", "--apk", str(apk_path)],
    )
    licenses_cmd = [py, "tools/release/check_licenses.py"]
    uml_inputs = repo_root / "tools/release/candidate-uml-build-inputs.txt"
    if uml_inputs.is_file():
        licenses_cmd.extend(["--uml-build-inputs", str(uml_inputs)])
    _run_gate("check_licenses", licenses_cmd)

    sources = source_status(out_dir, apk_path, apk=True)
    verified = sources["verified_archives"]
    if runtime_sources.QEMU in verified:
        checks.append({"gate": "check_qemu_engine_and_static_sources", "status": "PASS"})
    if runtime_sources.GUEST in verified and guest_agent_source_bundle is None:
        guest_agent_source_bundle = out_dir / runtime_sources.GUEST
    if guest_agent_source_bundle is not None:
        _run_gate(
            "check_guest_agent_runtime",
            [
                py, "tools/release/check_guest_agent_runtime.py",
                "--apk", str(apk_path),
                "--source-bundle", str(guest_agent_source_bundle),
            ],
        )
    else:
        # Always verify the in-APK initramfs & guest-agent pin; record missing source bundle honestly.
        script_dir = str((repo_root / "tools/release").resolve())
        if script_dir not in sys.path:
            sys.path.insert(0, script_dir)
        import check_guest_agent_runtime as guest_check

        pin = json.loads((repo_root / "tools/release/guest_agent_runtime.json").read_text(encoding="utf-8"))
        try:
            with zipfile.ZipFile(apk_path) as archive:
                guest_check.check_apk(archive, pin)
        except Exception as exc:
            raise PolicyRefusal("POST_SIGN_GATE_FAILED", f"check_guest_agent_runtime APK gate failed: {exc}") from exc
        checks.append({"gate": "check_guest_agent_runtime_apk", "status": "PASS"})
        checks.append({"gate": "check_guest_agent_source_bundle", "status": "OPEN_PUBLIC_RELEASE_BLOCKER"})

    uml_source_tar: Path | None = None
    if upstream_dir is not None and upstream_dir.is_dir():
        uml_source_tar = out_dir / "UML-corresponding-source.tar.gz"
        scope_flags = ["--include-full-profile"] if full_profile else []
        _run_gate(
            "uml_corresponding_source_package",
            [
                py, "tools/release/uml_corresponding_source.py", "package", *scope_flags,
                "--revision", candidate_commit,
                "--upstream-dir", str(upstream_dir),
                "--out-tar", str(uml_source_tar),
            ],
        )
        _run_gate(
            "uml_corresponding_source_verify",
            [
                py, "tools/release/uml_corresponding_source.py", "verify-bundle", *scope_flags,
                "--tar", str(uml_source_tar),
                "--revision", candidate_commit,
                "--require-complete",
            ],
        )

        if not uml_source_tar.is_file() or not uml_source_tar.stat().st_size:
            raise PolicyRefusal("UML_SOURCE_ARCHIVE_MISSING", "Verified UML source archive is missing or empty.")

    final_apk_name = f"Orchestella-Studio-v{version_name}-release.apk"
    final_apk = out_dir / final_apk_name
    if apk_path.resolve() != final_apk.resolve():
        shutil.copy2(apk_path, final_apk)
    final_kernel_tar = out_dir / kernel_source.name
    if kernel_source.resolve() != final_kernel_tar.resolve():
        shutil.copy2(kernel_source, final_kernel_tar)

    sums_lines = [
        f"{sha256_file(final_apk)}  {final_apk.name}",
        f"{sha256_file(final_kernel_tar)}  {final_kernel_tar.name}",
    ]
    if uml_source_tar is not None and uml_source_tar.is_file():
        sums_lines.append(f"{sha256_file(uml_source_tar)}  {uml_source_tar.name}")
    sums_lines.extend(f"{sha}  {name}" for name, sha in verified.items())
    (out_dir / "SHA256SUMS").write_text("\n".join(sums_lines) + "\n", encoding="utf-8")

    return {
        "apk_name": final_apk.name,
        "apk_sha256": sha256_file(final_apk),
        "kernel_source_name": final_kernel_tar.name,
        "kernel_source_sha256": sha256_file(final_kernel_tar),
        "uml_source_name": uml_source_tar.name if uml_source_tar else None,
        "uml_source_sha256": sha256_file(uml_source_tar) if uml_source_tar else None,
        "checks": checks,
        "verified_source_archives": verified,
        "corresponding_source_gaps": sources["open_public_release_blockers"],
    }


def _cmd_preflight(args: argparse.Namespace) -> int:
    manifest = build_presign_manifest(
        args.repo_root.resolve(),
        args.runtime_zip.resolve(),
        args.out_dir.resolve(),
        ttl_minutes=args.ttl_minutes,
    )
    args.out_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = args.out_dir / "presign-manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"LOCAL_PRESIGN_PREFLIGHT_OK manifest={manifest_path.name} sha256={manifest['manifest_sha256']}")
    print(f"  candidate_commit={manifest['candidate_commit']} version={manifest['version_name']} ({manifest['version_code']})")
    print(f"  expected_cert_sha256={manifest['expected_certificate_sha256']}")
    print(f"  open_public_release_blockers={len(manifest['corresponding_source_status']['open_public_release_blockers'])}")
    return EXIT_OK


def _cmd_sign(args: argparse.Namespace) -> int:
    repo_root = args.repo_root.resolve()
    runtime_zip = args.runtime_zip.resolve()
    out_dir = args.out_dir.resolve()
    manifest_path = args.manifest.resolve()
    ledger_path = args.ledger.resolve()

    if not manifest_path.is_file():
        raise PolicyRefusal("MISSING_PRESIGN_MANIFEST", "Pre-sign manifest file does not exist.")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    validate_presign_manifest(manifest, repo_root, runtime_zip, ledger_path, out_dir=out_dir)

    approval_receipt, keystore, store_pass, key_alias, key_pass = request_interactive_approval(manifest)

    # Consume replay token BEFORE invoking Gradle so failed/cancelled/replayed runs cannot reuse it.
    replay_key = f"{manifest['manifest_sha256']}:{manifest['nonce']}"
    record_consumed_ledger(ledger_path, replay_key)

    ephemeral_dir = Path(tempfile.mkdtemp(prefix="orchestella-local-sign-"))
    signing_props: Path | None = None
    staged_files: list[Path] = []
    try:
        runtime_dir = ephemeral_dir / "runtime"
        with zipfile.ZipFile(runtime_zip) as zf:
            zf.extractall(runtime_dir)

        approval_path = ephemeral_dir / "approval-receipt.json"
        approval_path.write_text(json.dumps(approval_receipt, indent=2) + "\n", encoding="utf-8")
        signing_props = write_ephemeral_signing_properties(
            ephemeral_dir,
            keystore=keystore,
            store_password=store_pass,
            key_alias=key_alias,
            key_password=key_pass,
        )
        staged_files = stage_runtime_into_worktree(repo_root, runtime_dir)

        gradlew = repo_root / ("gradlew.bat" if os.name == "nt" else "gradlew")
        env = dict(os.environ)
        env["GIT_CONFIG_COUNT"] = "0"
        env["ORCHESTELLA_LOCAL_SIGNING_PROPS"] = str(signing_props)
        env["ORCHESTELLA_LOCAL_APPROVAL_RECEIPT"] = str(approval_path)
        for bad in AUTOMATION_ENV_VARS:
            env.pop(bad, None)

        gradle_cmd = [
            str(gradlew),
            ":app:assembleRelease",
            "-Porchestella.buildChannel=release",
            "-Porchestella.acceleratorLane=true",
            "-Porchestella.uml.bundledFastProfile=true",
            "-Porchestella.uml.fastProfile=true",
            "-Porchestella.uml.compileBridge=true",
            "-Porchestella.uml.rootfsDownload=true",
            f"-Porchestella.uml.fastProfileDir={runtime_dir / 'fast-profile'}",
            f"-Porchestella.uml.netHelperDir={runtime_dir / 'netfwd'}",
            f"-Porchestella.fastlane.payloadLibDir={runtime_dir / 'pvm-payload'}",
            f"-Porchestella.pvmCompiler.libDir={runtime_dir / 'pvm-compiler'}",
            *(
                [f"-Porchestella.uml.fullProfileDir={runtime_dir / 'full-profile'}"]
                if (runtime_dir / "full-profile").is_dir()
                else []
            ),
            "--no-daemon",
            "--stacktrace",
        ]
        proc = subprocess.run(gradle_cmd, cwd=repo_root, env=env)
        if proc.returncode != 0:
            raise RuntimeError(f"Gradle :app:assembleRelease failed with exit code {proc.returncode}")

        apk_path = repo_root / "app/build/outputs/apk/release-fullpkg/app-release-fullpkg.apk"
        if not apk_path.is_file():
            raise PolicyRefusal("RELEASE_APK_MISSING", "Expected release-fullpkg APK was not produced.")

        verification = run_post_sign_verification(
            repo_root,
            apk_path,
            kernel_source=runtime_dir / "QEMU-kernel-corresponding-source.tar",
            upstream_dir=runtime_dir / "upstream",
            candidate_commit=str(manifest["candidate_commit"]),
            version_name=str(manifest["version_name"]),
            out_dir=out_dir,
            guest_agent_source_bundle=args.guest_agent_source_bundle,
            expected_full_profile=(runtime_dir / "full-profile").is_dir(),
        )
        if verification["verified_source_archives"] != manifest["corresponding_source_status"]["verified_archives"]:
            raise PolicyRefusal("SOURCE_SET_CHANGED", "Source attachments changed during signing.")
        final_receipt = {
            "schema": 1,
            "kind": "orchestella-local-release-receipt",
            "authority_model": AUTHORITY_MODEL,
            "approval_scope": APPROVAL_SCOPE_LOCAL_SIGN_ONLY,
            "public_release_authorized": False,
            "presign_manifest": manifest,
            "approval_receipt": approval_receipt,
            "post_sign_verification": verification,
            "completed_at_utc": format_utc(utc_now()),
        }
        receipt_path = out_dir / "release-receipt.json"
        receipt_path.write_text(json.dumps(final_receipt, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"LOCAL_RELEASE_SIGN_OK apk={verification['apk_name']} sha256={verification['apk_sha256']}")
        return EXIT_OK
    finally:
        shred_file(signing_props)
        cleanup_staged_files(staged_files)
        shutil.rmtree(ephemeral_dir, ignore_errors=True)


def _cmd_verify(args: argparse.Namespace) -> int:
    result = run_post_sign_verification(
        args.repo_root.resolve(),
        args.apk.resolve(),
        kernel_source=args.kernel_source.resolve(),
        upstream_dir=args.upstream_dir.resolve() if args.upstream_dir else None,
        candidate_commit=args.commit,
        version_name=args.version_name,
        out_dir=args.out_dir.resolve(),
        guest_agent_source_bundle=args.guest_agent_source_bundle,
    )
    print(f"LOCAL_RELEASE_VERIFY_OK apk={result['apk_name']} sha256={result['apk_sha256']}")
    return EXIT_OK


def _cmd_verify_receipt(args: argparse.Namespace) -> int:
    receipt_path = args.receipt.resolve()
    if not receipt_path.is_file():
        raise PolicyRefusal("MISSING_APPROVAL_RECEIPT", "Local signing approval receipt file does not exist.")
    try:
        receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise PolicyRefusal("CORRUPT_APPROVAL_RECEIPT", f"Approval receipt is unreadable JSON: {exc}") from exc
    if not isinstance(receipt, dict):
        raise PolicyRefusal("CORRUPT_APPROVAL_RECEIPT", "Approval receipt root must be a JSON object.")
    validate_approval_receipt(receipt, args.repo_root.resolve())
    print(
        f"LOCAL_APPROVAL_RECEIPT_OK authority={receipt['authority_model']} "
        f"scope={receipt['approval_scope']} commit={receipt['candidate_commit'][:8]}"
    )
    return EXIT_OK


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_pre = sub.add_parser("preflight", help="Validate clean repo, pins, and runtime archive; emit presign-manifest.json")
    p_pre.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    p_pre.add_argument("--runtime-zip", type=Path, required=True)
    p_pre.add_argument("--out-dir", type=Path, required=True)
    p_pre.add_argument("--ttl-minutes", type=int, default=DEFAULT_TTL_MINUTES)

    p_sign = sub.add_parser("sign", help="Interactive local TTY approval + signed fullpkg build + independent verification")
    p_sign.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    p_sign.add_argument("--runtime-zip", type=Path, required=True)
    p_sign.add_argument("--manifest", type=Path, required=True)
    p_sign.add_argument("--out-dir", type=Path, required=True)
    p_sign.add_argument("--ledger", type=Path, required=True)
    p_sign.add_argument("--guest-agent-source-bundle", type=Path, default=None)

    p_ver = sub.add_parser("verify", help="Independent post-sign verification of an already-signed fullpkg APK")
    p_ver.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    p_ver.add_argument("--apk", type=Path, required=True)
    p_ver.add_argument("--kernel-source", type=Path, required=True)
    p_ver.add_argument("--upstream-dir", type=Path, default=None)
    p_ver.add_argument("--commit", required=True)
    p_ver.add_argument("--version-name", required=True)
    p_ver.add_argument("--out-dir", type=Path, required=True)
    p_ver.add_argument("--guest-agent-source-bundle", type=Path, default=None)

    p_rec = sub.add_parser("verify-receipt", help="Verify pre-sign local approval receipt before Gradle signing")
    p_rec.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    p_rec.add_argument("--receipt", type=Path, required=True)

    args = parser.parse_args(argv)
    try:
        if args.command == "preflight":
            return _cmd_preflight(args)
        if args.command == "sign":
            return _cmd_sign(args)
        if args.command == "verify":
            return _cmd_verify(args)
        if args.command == "verify-receipt":
            return _cmd_verify_receipt(args)
    except PolicyRefusal as refused:
        print(f"POLICY_REFUSED {refused}", file=sys.stderr)
        return EXIT_POLICY_REFUSED
    return EXIT_ERROR


if __name__ == "__main__":
    sys.exit(main())
