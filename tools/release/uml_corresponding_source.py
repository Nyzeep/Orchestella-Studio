#!/usr/bin/env python3
"""Check UML provenance and package the pinned corresponding source offline.

Supply --upstream-dir and --revision together for a release source bundle.
Without them, package produces the repository-only inventory for local audit.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import re
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path
from typing import Any, BinaryIO

_RELEASE_DIR = Path(__file__).resolve().parent
if str(_RELEASE_DIR) not in sys.path:
    sys.path.insert(0, str(_RELEASE_DIR))

import check_licenses  # noqa: E402

DEFAULT_MANIFEST = Path(__file__).with_name("uml_corresponding_source_manifest.json")
BUNDLE_PREFIX = "orchestella-uml-corresponding-source/"
JAVA_REGISTRY_REL = "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"
GRADLE_BUILD_REL = "app/build.gradle.kts"
GPU_LOCK_REL = "tools/uml-vk-host/uml-vk-host.lock.json"
NOTICE_UML_REL = "app/src/main/assets/NOTICE.UML"
UML_BUILD_INPUTS_REL = "app/src/main/assets/UML-BUILD-INPUTS"
UML_GPL_SOURCES_REL = "app/src/main/assets/UML-GPL-SOURCES.md"

_JAVA_PIN_RE = re.compile(r'"([0-9a-f]{64})  ([A-Za-z0-9._\-]+)"')
_GRADLE_PIN_RE = re.compile(r'"(umnet_bionic|passt_bionic)"\s+to\s+"([0-9a-f]{64})"')
_COMMIT_RE = re.compile(r"[0-9a-f]{40}")
_DIGEST_RE = re.compile(r"[0-9a-f]{64}")


# The full kernel is a separate public opt-in. Do not include QA graphics
# sources (or require the QA Vulkan headers) to account for this pair.
_FULL_PROFILE_ENTRIES = {
    "linux-full": "lib/arm64-v8a/libuml_kernel_full.so",
    "stub_exe_full": "lib/arm64-v8a/libuml_stub_full.so",
}
_FULL_PROFILE_RECIPES = {
    JAVA_REGISTRY_REL,
    "research/uml-full/build-full.sh",
    "research/uml-full/verify-reproducible.sh",
    "research/uml-full/defconfig-full",
    "research/uml-full/defconfig-full.fragment",
    "research/uml-full/initramfs/init",
    "research/uml-full/initramfs/um-command.sh",
    "research/uml-kernel-build/defconfigs/linux-bionic-smp.config",
    "research/uml-kernel-build/check-16kb-kernel.sh",
    "tools/ci/check-elf-16kb.sh",
}
_FULL_PROFILE_UPSTREAM = {
    "upstream/linux-um-arm64-source-169b17ff.tar.gz",
    "upstream/busybox-1.37.0.tar.bz2",
    "upstream/alpine-3.22.2-aports-recipes.tar.gz",
}
_QA_ONLY_IDS = {"uml-vk-host", "uml-vk-guest-icd", "orchestella-shm-capture"}


def _scope_name(include_qa: bool, include_full_profile: bool) -> str:
    return "standard+qa" if include_qa else ("standard+full" if include_full_profile else "standard")


def _selected_artifacts(
    manifest: dict[str, Any], *, include_qa: bool, include_full_profile: bool,
) -> list[dict[str, Any]]:
    return [
        art for art in manifest["artifacts"]
        if include_qa or art["lane"] == "standard"
        or (include_full_profile and art["lane"] == "full_optional")
    ]


class _QuietLicenseChecker(check_licenses.Checker):
    def __init__(self, root: Path) -> None:
        super().__init__(root)
        self.failures: list[str] = []

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        if ok:
            self.passed += 1
        else:
            self.failed += 1
            self.failures.append(f"{name}: {detail}" if detail else name)
        return ok


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_stream(source: BinaryIO) -> str:
    digest = hashlib.sha256()
    for block in iter(lambda: source.read(1024 * 1024), b""):
        digest.update(block)
    return digest.hexdigest()


def _is_bundle_path(name: str) -> bool:
    return not any(char in name for char in "\\:\r\n") and all(
        part not in {"", ".", ".."} for part in name.split("/")
    )


def _upstream_pins(manifest: dict[str, Any], *, include_qa: bool) -> dict[str, dict[str, Any]]:
    pins: dict[str, dict[str, Any]] = {}
    for record in manifest.get("upstream_archives", []):
        filename = record["filename"]
        lane = record["lane"]
        if (not _is_bundle_path(filename) or "/" in filename
                or not _DIGEST_RE.fullmatch(record["sha256"])
                or lane not in {"standard", "qa_optional"}):
            raise ValueError(f"invalid pinned upstream archive: {filename}")
        path = f"upstream/{filename}"
        if path in pins:
            raise ValueError(f"duplicate pinned upstream archive: {filename}")
        pins[path] = record
    return {path: pin for path, pin in pins.items() if include_qa or pin["lane"] == "standard"}


def _parse_java_pins(text: str) -> dict[str, str]:
    pins: dict[str, str] = {}
    for m in _JAVA_PIN_RE.finditer(text):
        pins[m.group(2)] = m.group(1).lower()
    return pins


def _parse_gradle_net_pins(text: str) -> dict[str, str]:
    pins: dict[str, str] = {}
    for m in _GRADLE_PIN_RE.finditer(text):
        pins[m.group(1)] = m.group(2).lower()
    return pins


def _repo_source_paths(
    manifest: dict[str, Any], *, include_qa: bool, include_full_profile: bool = False,
) -> tuple[set[str], set[str]]:
    files = set(manifest["notices_and_offers"])
    dirs: set[str] = set()
    for art in _selected_artifacts(manifest, include_qa=include_qa, include_full_profile=include_full_profile):
        files.update(art.get("repo_sources", []))
        dirs.update(art.get("repo_source_dirs", []))
    for path in files | dirs:
        if not re.fullmatch(r"[A-Za-z0-9._/-]+", path) or not _is_bundle_path(path):
            raise ValueError(f"invalid repository source path: {path}")
    return files, dirs


def _collect_repo_files(
    root: Path, manifest: dict[str, Any], *, include_qa: bool, include_full_profile: bool = False,
) -> list[str]:
    paths, dirs = _repo_source_paths(manifest, include_qa=include_qa, include_full_profile=include_full_profile)
    for directory in dirs:
        dir_path = root / directory
        if not dir_path.is_dir() or dir_path.is_symlink():
            raise ValueError(f"missing or symlinked source directory: {directory}")
        for fp in sorted(dir_path.rglob("*")):
            if fp.is_symlink():
                raise ValueError(f"symlink disallowed in source dir: {fp}")
            if fp.is_file():
                paths.add(fp.relative_to(root).as_posix())
    return sorted(paths)


def check_manifest(root: Path, manifest: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    try:
        java_text = check_licenses.reviewed_path(root, JAVA_REGISTRY_REL).read_text(encoding="utf-8")
    except (OSError, ValueError) as exc:
        return [f"cannot read {JAVA_REGISTRY_REL}: {exc}"]
    java_pins = _parse_java_pins(java_text)

    gradle_pins: dict[str, str] = {}
    gradle_path = root / GRADLE_BUILD_REL
    if gradle_path.is_file():
        gradle_pins = _parse_gradle_net_pins(gradle_path.read_text(encoding="utf-8"))

    try:
        notice_text = check_licenses.reviewed_path(root, NOTICE_UML_REL).read_text(encoding="utf-8")
    except (OSError, ValueError) as exc:
        return [f"cannot read {NOTICE_UML_REL}: {exc}"]

    try:
        check_licenses.reviewed_path(root, UML_GPL_SOURCES_REL)
    except (OSError, ValueError) as exc:
        return [f"cannot read {UML_GPL_SOURCES_REL}: {exc}"]

    # 1. Match the current notice against the disposition recorded for each item.
    normalized_notice = re.sub(r"\s+", " ", notice_text)
    expected_open_count = 0
    for key, item in manifest.get("open_items", {}).items():
        status = item.get("status")
        marker = item.get("notice_marker", "")
        if status == "OPEN":
            expected_open_count += 1
            if not marker.startswith("OPEN:") or marker not in normalized_notice:
                errors.append(
                    f"OPEN item {key} marker absent from {NOTICE_UML_REL}"
                )
        elif status != "CLOSED" or not item.get("closure_evidence"):
            errors.append(f"item {key} lacks a valid disposition and supporting evidence")
    if len(re.findall(r"\bOPEN:", notice_text)) != expected_open_count:
        errors.append(f"unexpected OPEN item count in {NOTICE_UML_REL}")

    # 2. Verify stub_exe provenance decision package against repo recipe.
    stub_pkg = manifest.get("open_items", {}).get("open_2_stub_exe_attribution", {})
    recipe = stub_pkg.get("file_level_provenance", {}).get("project_build_control_recipe", {})
    if recipe:
        try:
            recipe_bytes = check_licenses.reviewed_path(root, recipe["path"]).read_bytes()
            if _sha256_bytes(recipe_bytes) != recipe["sha256"]:
                errors.append(f"stub_exe recipe sha256 mismatch: {recipe['path']}")
        except (OSError, ValueError, KeyError) as exc:
            errors.append(f"stub_exe recipe check failed: {exc}")

    # 3. Verify BusyBox bzip2 notice file and citations via check_licenses gate.
    bz_checker = _QuietLicenseChecker(root)
    check_licenses.check_busybox_bzip2_notice_files(bz_checker)
    errors.extend(bz_checker.failures)
    bzip2 = manifest.get("busybox_bzip2_notice", {})
    if (
        bzip2.get("asset_path") != check_licenses.BUSYBOX_BZIP2_LICENSE_REL
        or bzip2.get("upstream_member") != check_licenses.BUSYBOX_BZIP2_UPSTREAM_MEMBER
        or bzip2.get("bytes") != check_licenses.BUSYBOX_BZIP2_EXPECTED_SIZE
        or bzip2.get("sha256") != check_licenses.BUSYBOX_BZIP2_EXPECTED_SHA256
    ):
        errors.append("manifest busybox_bzip2_notice pin disagrees with check_licenses")

    # 4. Verify all artifact pin bindings and source files.
    seen_ids: set[str] = set()
    for art in manifest.get("artifacts", []):
        aid = art.get("artifact_id", "<unknown>")
        if aid in seen_ids:
            errors.append(f"duplicate UML artifact: {aid}")
        seen_ids.add(aid)
        expected_lane = ("full_optional" if aid in _FULL_PROFILE_ENTRIES else
                         "qa_optional" if aid in _QA_ONLY_IDS else "standard")
        if art.get("lane") != expected_lane:
            errors.append(f"{aid}: expected source lane {expected_lane}")
        pin_name = art.get("java_pin_name")
        if aid in _FULL_PROFILE_ENTRIES:
            if art.get("apk_entry") != _FULL_PROFILE_ENTRIES[aid] or pin_name != aid:
                errors.append(f"{aid}: mismatched APK entry or Java pin binding")
            required = _FULL_PROFILE_RECIPES if aid == "linux-full" else {
                "research/uml-full/build-full.sh", "research/uml-kernel-build/build-stub-16k.sh",
            }
            missing = sorted(required - set(art.get("repo_sources", [])))
            if missing:
                errors.append(f"{aid}: missing full-profile sources: {missing}")
        if pin_name:
            expected_java = java_pins.get(pin_name)
            if expected_java != art.get("sha256"):
                errors.append(
                    f"pin mismatch for {aid} ({pin_name}): manifest={art.get('sha256')} java={expected_java}"
                )
        gpin = art.get("build_gradle_pin_name")
        if gpin and gradle_pins:
            if gradle_pins.get(gpin) != art.get("sha256"):
                errors.append(
                    f"gradle pin mismatch for {aid} ({gpin}): manifest={art.get('sha256')} gradle={gradle_pins.get(gpin)}"
                )
        if re.fullmatch(r"[0-9a-f]{64}", str(art.get("sha256", ""))):
            if art["sha256"] not in notice_text:
                errors.append(f"{NOTICE_UML_REL} missing pinned sha256 for {aid}")

    required_ids = {
        "linux-fast",
        "stub_exe",
        "umnet_bionic",
        "passt_bionic",
        "orchestella_uml_pty",
        "terminal-pty-guest",
        "orchestella_uml_shm",
        "uml-alpine-minirootfs",
        "linux-full",
        "stub_exe_full",
        "uml-vk-host",
        "uml-vk-guest-icd",
        "orchestella-shm-capture",
    }
    missing_ids = sorted(required_ids - seen_ids)
    if missing_ids:
        errors.append(f"manifest missing required artifact_ids: {missing_ids}")

    # 5. Verify GPU lock agreement when present.
    gpu_lock_path = root / GPU_LOCK_REL
    if gpu_lock_path.is_file():
        gpu_lock = json.loads(gpu_lock_path.read_text(encoding="utf-8"))
        host_art = next((a for a in manifest["artifacts"] if a["artifact_id"] == "uml-vk-host"), None)
        if not host_art or gpu_lock.get("host_binary", {}).get("sha256") != host_art.get("sha256"):
            errors.append("uml-vk-host sha256 disagrees with uml-vk-host.lock.json")

    # 6. Verify all declared repo files exist and candidate current sources match expected digests.
    try:
        all_files = _collect_repo_files(root, manifest, include_qa=True)
    except ValueError as exc:
        errors.append(str(exc))
        all_files = []

    file_digests: dict[str, str] = {}
    for rel in all_files:
        try:
            file_digests[rel] = _sha256_bytes(check_licenses.reviewed_path(root, rel).read_bytes())
        except (OSError, ValueError) as exc:
            errors.append(str(exc))

    # Check current candidate JNI/CMake and guest PTY sources.
    cand_hashes = manifest.get("historical_9_of_12_boundary", {}).get("candidate_current_source_sha256", {})
    guest_pty = [a for a in manifest["artifacts"] if a.get("artifact_id") == "terminal-pty-guest"]
    helper = "guest-assets/agent/terminal-pty.c"
    required_pty_sources = {helper, "app/build.gradle.kts", "gradle/libs.versions.toml"}
    if (len(guest_pty) != 1 or guest_pty[0].get("lane") != "standard"
            or guest_pty[0].get("apk_entry") != "terminal_pty_guest"
            or not required_pty_sources.issubset(guest_pty[0].get("repo_sources", []))
            or not _DIGEST_RE.fullmatch(str(cand_hashes.get(helper, "")))):
        errors.append("standard guest PTY lacks a unique artifact, source pin or NDK build recipe")
    for rel, expected_sha in cand_hashes.items():
        if rel in file_digests and file_digests[rel] != expected_sha:
            errors.append(
                f"candidate current source sha256 drift for {rel}: expected={expected_sha} actual={file_digests[rel]}"
            )

    try:
        missing_pins = _FULL_PROFILE_UPSTREAM - _upstream_pins(manifest, include_qa=False).keys()
        if missing_pins:
            errors.append(f"missing full-profile upstream source pins: {sorted(missing_pins)}")
    except (KeyError, ValueError) as exc:
        errors.append(str(exc))

    return errors


def package_source_bundle(
    root: Path,
    manifest: dict[str, Any],
    out_tar: Path,
    *,
    include_qa: bool,
    include_full_profile: bool = False,
    out_index: Path | None = None,
    revision: str | None = None,
    upstream_dir: Path | None = None,
) -> dict[str, Any]:
    if (revision is None) != (upstream_dir is None):
        raise ValueError("release packaging requires both --revision and --upstream-dir")
    errors = check_manifest(root, manifest)
    if errors:
        raise ValueError("pre-package manifest check failed: " + "; ".join(errors))

    files = _collect_repo_files(root, manifest, include_qa=include_qa, include_full_profile=include_full_profile)
    if revision is None:
        raw_blobs = {rel: check_licenses.reviewed_path(root, rel).read_bytes() for rel in files}
        modes = {rel: 0o755 if rel.endswith(".sh") else 0o644 for rel in files}
    else:
        if not _COMMIT_RE.fullmatch(revision):
            raise ValueError("--revision must be a full lowercase Git commit SHA")
        raw_blobs, modes = _committed_files(
            root, revision, manifest, include_qa=include_qa, include_full_profile=include_full_profile,
            check_worktree=True,
        )
    file_records = {
        rel: {"bytes": len(data), "sha256": _sha256_bytes(data)} for rel, data in raw_blobs.items()
    }

    upstream: dict[str, Path] = {}
    upstream_pins: dict[str, dict[str, Any]] = {}
    if upstream_dir is not None:
        upstream_pins = _upstream_pins(manifest, include_qa=include_qa)
        if not upstream_pins:
            raise ValueError("release bundle has no pinned upstream source archives")
        for rel, pin in upstream_pins.items():
            path = check_licenses.reviewed_path(upstream_dir, pin["filename"])
            with path.open("rb") as source:
                digest = _sha256_stream(source)
            if digest != pin["sha256"]:
                raise ValueError(f"upstream sha256 mismatch for {rel}")
            file_records[rel] = {"bytes": path.stat().st_size, "sha256": digest}
            upstream[rel] = path

    included_artifacts = _selected_artifacts(
        manifest, include_qa=include_qa, include_full_profile=include_full_profile,
    )
    index_payload = {
        "schema": 2,
        "bundle_kind": "release" if revision is not None else "inventory-only",
        "source_commit": revision,
        "scope": _scope_name(include_qa, include_full_profile),
        "artifact_count": len(included_artifacts),
        "file_count": len(file_records),
        "artifacts": included_artifacts,
        "upstream_archives": list(upstream_pins.values()),
        "open_items": manifest["open_items"],
        "historical_9_of_12_boundary": manifest["historical_9_of_12_boundary"],
        "files": file_records,
    }
    index_bytes = (json.dumps(index_payload, sort_keys=True, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    raw_blobs["CORRESPONDING-SOURCE-INDEX.json"] = index_bytes

    digests = {name: row["sha256"] for name, row in file_records.items()}
    digests["CORRESPONDING-SOURCE-INDEX.json"] = _sha256_bytes(index_bytes)
    sums_lines = [f"{digests[name]}  {name}\n" for name in sorted(digests)]
    raw_blobs["SHA256SUMS"] = "".join(sums_lines).encode("utf-8")

    out_tar.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=out_tar.parent, suffix=".tar.gz", delete=False) as handle:
        temp_tar = Path(handle.name)
    try:
        with temp_tar.open("wb") as raw_fh:
            with gzip.GzipFile(filename="", mode="wb", fileobj=raw_fh, mtime=0) as gz:
                with tarfile.open(fileobj=gz, mode="w") as tf:
                    for rel in sorted(raw_blobs.keys() | upstream.keys()):
                        info = tarfile.TarInfo(name=BUNDLE_PREFIX + rel)
                        info.mode = modes.get(rel, 0o644)
                        info.uname = "root"
                        info.gname = "root"
                        if rel in upstream:
                            info.size = file_records[rel]["bytes"]
                            with upstream[rel].open("rb") as source:
                                tf.addfile(info, source)
                        else:
                            data = raw_blobs[rel]
                            info.size = len(data)
                            tf.addfile(info, io.BytesIO(data))
        verification = verify_source_bundle(
            temp_tar, include_qa=include_qa, include_full_profile=include_full_profile,
            manifest=manifest, root=root, revision=revision,
        )
        if verification:
            raise ValueError("packaged source verification failed: " + "; ".join(verification))
        temp_tar.replace(out_tar)
    finally:
        temp_tar.unlink(missing_ok=True)

    if out_index is not None:
        out_index.parent.mkdir(parents=True, exist_ok=True)
        out_index.write_bytes(index_bytes)

    with out_tar.open("rb") as source:
        return {
            "tar": str(out_tar),
            "tar_sha256": _sha256_stream(source),
            "file_count": len(raw_blobs) + len(upstream),
            "artifact_count": len(included_artifacts),
            "bundle_kind": index_payload["bundle_kind"],
        }


def _committed_files(
    root: Path, revision: str, manifest: dict[str, Any], *, include_qa: bool,
    include_full_profile: bool = False, check_worktree: bool = False,
) -> tuple[dict[str, bytes], dict[str, int]]:
    if not _COMMIT_RE.fullmatch(revision):
        raise ValueError("repository source snapshot requires a full lowercase commit SHA")
    files, dirs = _repo_source_paths(manifest, include_qa=include_qa, include_full_profile=include_full_profile)
    revision_type = subprocess.run(
        ["git", "cat-file", "-t", revision],
        cwd=root, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False,
    )
    if revision_type.stdout.strip() != b"commit":
        raise ValueError("requested source commit is unavailable locally")
    paths = sorted(files | dirs)
    if check_worktree:
        differences = subprocess.run(
            ["git", "diff", "--quiet", revision, "--", *paths],
            cwd=root, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False,
        )
        if differences.returncode:
            raise ValueError("the reviewed worktree files do not match --revision")
    listed = subprocess.run(
        ["git", "ls-tree", "-r", "-z", revision, "--", *paths],
        cwd=root, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False,
    )
    if listed.returncode:
        raise ValueError("cannot list the reviewed source paths from --revision")
    # git archive applies checkout filters (including CRLF conversion on
    # Windows), so using it both to construct and to verify a bundle can
    # validate transformed bytes instead of the recorded source. Read blob IDs
    # and executable modes directly from the requested commit.
    entries: dict[str, tuple[bytes, int]] = {}
    for record in listed.stdout.split(b"\0"):
        if not record:
            continue
        meta, separator, path = record.partition(b"\t")
        mode, kind, oid = meta.split()
        name = path.decode("utf-8")
        if not separator or not name or name in entries or kind != b"blob" or mode not in (b"100644", b"100755"):
            raise ValueError(f"committed source is not a unique regular file: {name}")
        entries[name] = (oid, int(mode, 8) & 0o777)
    if not files <= entries.keys():
        raise ValueError("selected source inventory differs from --revision")
    result = subprocess.run(
        ["git", "cat-file", "--batch"],
        input=b"".join(oid + b"\n" for oid, _ in entries.values()),
        cwd=root, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False,
    )
    if result.returncode:
        raise ValueError("cannot read the reviewed source paths from --revision")
    blobs: dict[str, bytes] = {}
    modes: dict[str, int] = {}
    batch = io.BytesIO(result.stdout)
    for name, (oid, mode) in entries.items():
        header = batch.readline().split()
        if len(header) != 3 or header[:2] != [oid, b"blob"] or not header[2].isdigit():
            raise ValueError(f"unexpected source blob: {name}")
        size = int(header[2])
        data = batch.read(size)
        if len(data) != size or batch.read(1) != b"\n":
            raise ValueError(f"truncated source blob: {name}")
        if hashlib.sha1(b"blob " + header[2] + b"\0" + data).hexdigest().encode("ascii") != oid:
            raise ValueError(f"source blob differs from commit: {name}")
        blobs[name] = data
        modes[name] = mode
    if batch.read(1):
        raise ValueError("unexpected extra source blobs")
    return blobs, modes


def verify_source_bundle(
    tar_path: Path, *, include_qa: bool, manifest: dict[str, Any], root: Path,
    revision: str | None = None,
    require_complete: bool = False,
    include_full_profile: bool = False,
) -> list[str]:
    errors: list[str] = []
    if not tar_path.is_file():
        return [f"bundle tarball missing: {tar_path}"]

    members: dict[str, dict[str, Any]] = {}
    modes: dict[str, int] = {}
    metadata: dict[str, bytes] = {}
    metadata_paths = {"SHA256SUMS", "CORRESPONDING-SOURCE-INDEX.json"}
    with tarfile.open(tar_path, "r:gz") as tf:
        for member in tf:
            rel = member.name.removeprefix(BUNDLE_PREFIX)
            if not member.isfile() or rel == member.name or not _is_bundle_path(rel):
                errors.append(f"invalid source bundle member: {member.name}")
                continue
            if rel in members:
                errors.append(f"duplicate tar member: {rel}")
                continue
            extracted = tf.extractfile(member)
            assert extracted is not None
            if rel in metadata_paths:
                if member.size > 1024 * 1024:
                    return errors + [f"bundle metadata too large: {rel}"]
                data = extracted.read()
                metadata[rel] = data
                digest = _sha256_bytes(data)
            else:
                digest = _sha256_stream(extracted)
            members[rel] = {"bytes": member.size, "sha256": digest}
            modes[rel] = member.mode

    if set(metadata) != metadata_paths:
        return errors + ["bundle missing SHA256SUMS or CORRESPONDING-SOURCE-INDEX.json"]

    # 1. Reconcile SHA256SUMS against every non-SHA256SUMS member.
    expected_sums: dict[str, str] = {}
    for raw_line in metadata["SHA256SUMS"].decode("utf-8").splitlines():
        if not raw_line.strip():
            continue
        digest, sep, name = raw_line.partition("  ")
        if not sep or not _DIGEST_RE.fullmatch(digest) or name in expected_sums:
            errors.append(f"malformed SHA256SUMS line: {raw_line!r}")
            continue
        expected_sums[name] = digest

    actual_non_sums = {k for k in members if k != "SHA256SUMS"}
    if set(expected_sums) != actual_non_sums:
        missing = sorted(set(expected_sums) - actual_non_sums)
        extra = sorted(actual_non_sums - set(expected_sums))
        errors.append(f"SHA256SUMS inventory mismatch missing={missing} extra={extra}")

    for name, expected in sorted(expected_sums.items()):
        if name in members:
            actual = members[name]["sha256"]
            if actual != expected:
                errors.append(f"sha256 mismatch for {name}: expected={expected} actual={actual}")

    # 2. Reconcile index file digests & required files.
    index = json.loads(metadata["CORRESPONDING-SOURCE-INDEX.json"].decode("utf-8"))
    indexed_files = index.get("files", {})
    if set(indexed_files) != set(members) - metadata_paths:
        errors.append("source index file inventory mismatch")
    for rel, rec in indexed_files.items():
        if rel not in members:
            errors.append(f"index file missing from tarball: {rel}")
        elif members[rel] != rec:
            errors.append(f"index sha256 or size mismatch for {rel}")

    scope = _scope_name(include_qa, include_full_profile)
    expected_artifacts = _selected_artifacts(
        manifest, include_qa=include_qa, include_full_profile=include_full_profile,
    )
    if index.get("artifacts") != expected_artifacts or index.get("artifact_count") != len(expected_artifacts):
        errors.append("bundle artifact bindings do not match the pinned manifest")
    if include_full_profile and not include_qa:
        required_sources = set(_FULL_PROFILE_RECIPES)
        if index.get("bundle_kind") == "release":
            required_sources.update(_FULL_PROFILE_UPSTREAM)
        for rel in sorted(required_sources - members.keys()):
            errors.append(f"bundle missing full-profile source: {rel}")
    if index.get("scope") != scope:
        errors.append(f"bundle scope does not match {scope}")
    if index.get("bundle_kind") == "release":
        commit = index.get("source_commit", "")
        if not isinstance(commit, str) or not _COMMIT_RE.fullmatch(commit) or (revision and commit != revision):
            errors.append("bundle source_commit does not match the requested Git revision")
        else:
            blobs, git_modes = _committed_files(
                root, commit, manifest, include_qa=include_qa, include_full_profile=include_full_profile,
            )
            supplied_repo_paths = {name for name in indexed_files if not name.startswith("upstream/")}
            if set(blobs) != supplied_repo_paths:
                errors.append("bundle repository source inventory does not match the Git revision")
            for name, blob in blobs.items():
                expected = {"bytes": len(blob), "sha256": _sha256_bytes(blob)}
                if members.get(name) != expected or modes.get(name) != git_modes[name]:
                    errors.append(f"bundle repository source differs from the Git revision: {name}")
        pinned = _upstream_pins(manifest, include_qa=include_qa)
        supplied_paths = {name for name in indexed_files if name.startswith("upstream/")}
        if not pinned or set(pinned) != supplied_paths or index.get("upstream_archives") != list(pinned.values()):
            errors.append("bundle upstream source inventory does not match the pinned manifest")
        for name, pin in pinned.items():
            if members.get(name, {}).get("sha256") != pin["sha256"]:
                errors.append(f"bundle upstream sha256 mismatch: {name}")
    elif require_complete or revision:
        errors.append("bundle does not contain release corresponding source")

    for required in (
        "LICENSE",
        "guest-assets/SOURCE-OFFER.txt",
        "app/src/main/assets/NOTICE.UML",
        "app/src/main/assets/UML-GPL-SOURCES.md",
        "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt",
    ):
        if required not in members:
            errors.append(f"required compliance file missing from tarball: {required}")

    required_ids = {
        "linux-fast",
        "stub_exe",
        "umnet_bionic",
        "passt_bionic",
        "orchestella_uml_pty",
        "terminal-pty-guest",
        "orchestella_uml_shm",
        "uml-alpine-minirootfs",
    }
    if include_qa or include_full_profile:
        required_ids.update(_FULL_PROFILE_ENTRIES)
    if include_qa:
        required_ids.update(_QA_ONLY_IDS)
    present_ids = {a.get("artifact_id") for a in index.get("artifacts", [])}
    if not include_qa and present_ids & _QA_ONLY_IDS:
        errors.append("QA-only artifacts are not permitted in a public UML source bundle")
    missing_ids = sorted(required_ids - present_ids)
    if missing_ids:
        errors.append(f"bundle index missing required artifacts: {missing_ids}")

    return errors


def render_table(manifest: dict[str, Any]) -> str:
    lines = [
        "| APK 产物 | 通道 | 固定 SHA-256 | 许可 | 源码 / 配方入口 | 动态链接 (`DT_NEEDED`) | 构建命令 |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for art in manifest["artifacts"]:
        sources = ", ".join(art.get("repo_sources", []) + [d + "/*" for d in art.get("repo_source_dirs", [])])
        lines.append(
            f"| `{art['apk_entry']}` | `{art['lane']}` | `{art['sha256']}` | {art['license']} | "
            f"{sources} | {art['dt_needed']} | `{art['build_command']}` |"
        )
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p_check = sub.add_parser("check")
    p_check.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    p_check.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)

    p_pkg = sub.add_parser("package")
    p_pkg.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    p_pkg.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    pkg_scope = p_pkg.add_mutually_exclusive_group()
    pkg_scope.add_argument("--include-qa", action="store_true")
    pkg_scope.add_argument("--include-full-profile", action="store_true",
                           help="include the public full-smp-arm64 pair and recipes without QA graphics")
    p_pkg.add_argument("--out-tar", type=Path, required=True)
    p_pkg.add_argument("--out-index", type=Path, default=None)
    p_pkg.add_argument("--revision", help="full Git commit SHA for release packaging")
    p_pkg.add_argument("--upstream-dir", type=Path, help="directory containing the pinned upstream source archives")

    p_ver = sub.add_parser("verify-bundle")
    p_ver.add_argument("--tar", type=Path, required=True)
    ver_scope = p_ver.add_mutually_exclusive_group()
    ver_scope.add_argument("--include-qa", action="store_true")
    ver_scope.add_argument("--include-full-profile", action="store_true",
                           help="require a public full-smp-arm64 source bundle without QA graphics")
    p_ver.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    p_ver.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    p_ver.add_argument("--revision", help="expected full Git commit SHA")
    p_ver.add_argument("--require-complete", action="store_true", help="reject repository-only inventories")

    p_tbl = sub.add_parser("render-table")
    p_tbl.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)

    args = parser.parse_args(argv)
    if args.command == "check":
        manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
        errors = check_manifest(args.root.resolve(), manifest)
        if errors:
            for err in errors:
                print(f"FAIL: {err}", file=sys.stderr)
            return 1
        print(f"UML_CORRESPONDING_SOURCE_CHECK_OK artifacts={len(manifest['artifacts'])}")
        return 0
    if args.command == "package":
        manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
        try:
            summary = package_source_bundle(
                args.root.resolve(),
                manifest,
                args.out_tar,
                include_qa=args.include_qa,
                include_full_profile=args.include_full_profile,
                out_index=args.out_index,
                revision=args.revision,
                upstream_dir=args.upstream_dir.resolve() if args.upstream_dir is not None else None,
            )
        except (OSError, ValueError, tarfile.TarError) as exc:
            print(f"FAIL: {exc}", file=sys.stderr)
            return 1
        print(
            f"UML_SOURCE_BUNDLE_PACKAGED files={summary['file_count']} "
            f"artifacts={summary['artifact_count']} sha256={summary['tar_sha256']} "
            f"kind={summary['bundle_kind']}"
        )
        return 0
    if args.command == "verify-bundle":
        try:
            manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
            errors = verify_source_bundle(
                args.tar, include_qa=args.include_qa, manifest=manifest, root=args.root.resolve(), revision=args.revision,
                require_complete=args.require_complete,
                include_full_profile=args.include_full_profile,
            )
        except (OSError, ValueError, tarfile.TarError) as exc:
            errors = [str(exc)]
        if errors:
            for err in errors:
                print(f"FAIL: {err}", file=sys.stderr)
            return 1
        print("UML_SOURCE_BUNDLE_VERIFIED")
        return 0
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    sys.stdout.write(render_table(manifest))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
