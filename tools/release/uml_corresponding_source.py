#!/usr/bin/env python3
"""1-to-1 UML corresponding-source, stub_exe provenance & deterministic bundle tool (W05-13).

Standard library only; no network; never uploads or modifies historical 9/12 receipts.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import re
import sys
import tarfile
from pathlib import Path
from typing import Any

_RELEASE_DIR = Path(__file__).resolve().parent
if str(_RELEASE_DIR) not in sys.path:
    sys.path.insert(0, str(_RELEASE_DIR))

import check_licenses  # noqa: E402

DEFAULT_MANIFEST = Path(__file__).with_name("uml_corresponding_source_manifest.json")
JAVA_REGISTRY_REL = "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"
GRADLE_BUILD_REL = "app/build.gradle.kts"
GPU_LOCK_REL = "tools/uml-vk-host/uml-vk-host.lock.json"
NOTICE_UML_REL = "app/src/main/assets/NOTICE.UML"
UML_BUILD_INPUTS_REL = "app/src/main/assets/UML-BUILD-INPUTS"
UML_GPL_SOURCES_REL = "app/src/main/assets/UML-GPL-SOURCES.md"

_JAVA_PIN_RE = re.compile(r'"([0-9a-f]{64})  ([A-Za-z0-9._\-]+)"')
_GRADLE_PIN_RE = re.compile(r'"(umnet_bionic|passt_bionic)"\s+to\s+"([0-9a-f]{64})"')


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


def _collect_repo_files(root: Path, manifest: dict[str, Any], *, include_qa: bool) -> list[str]:
    paths: set[str] = set(manifest["notices_and_offers"])
    for art in manifest["artifacts"]:
        if not include_qa and art.get("lane") != "standard":
            continue
        for rel in art.get("repo_sources", []):
            paths.add(rel)
        for d in art.get("repo_source_dirs", []):
            dir_path = root / d
            if not dir_path.is_dir() or dir_path.is_symlink():
                raise ValueError(f"missing or symlinked source directory: {d}")
            for fp in sorted(dir_path.iterdir()):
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

    # 1. Verify OPEN markers remain honestly preserved in NOTICE.UML until maintainer signoff.
    normalized_notice = re.sub(r"\s+", " ", notice_text)
    for key, item in manifest.get("open_items", {}).items():
        if item.get("status") == "OPEN":
            marker = item.get("notice_marker", "")
            if marker not in normalized_notice:
                errors.append(
                    f"OPEN item {key} marker absent from {NOTICE_UML_REL} (must not strip OPEN: without signoff)"
                )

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
        seen_ids.add(aid)
        pin_name = art.get("java_pin_name")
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

    # Check current candidate JNI/CMake sources if full repo tree is checked (all present).
    cand_hashes = manifest.get("historical_9_of_12_boundary", {}).get("candidate_current_source_sha256", {})
    for rel, expected_sha in cand_hashes.items():
        if rel in file_digests and file_digests[rel] != expected_sha:
            errors.append(
                f"candidate current source sha256 drift for {rel}: expected={expected_sha} actual={file_digests[rel]}"
            )

    return errors


def package_source_bundle(
    root: Path,
    manifest: dict[str, Any],
    out_tar: Path,
    *,
    include_qa: bool,
    out_index: Path | None = None,
) -> dict[str, Any]:
    errors = check_manifest(root, manifest)
    if errors:
        raise ValueError("pre-package manifest check failed: " + "; ".join(errors))

    files = _collect_repo_files(root, manifest, include_qa=include_qa)
    file_records: dict[str, dict[str, Any]] = {}
    raw_blobs: dict[str, bytes] = {}
    for rel in files:
        data = check_licenses.reviewed_path(root, rel).read_bytes()
        raw_blobs[rel] = data
        file_records[rel] = {"bytes": len(data), "sha256": _sha256_bytes(data)}

    included_artifacts = [
        art for art in manifest["artifacts"] if include_qa or art.get("lane") == "standard"
    ]
    index_payload = {
        "schema": 1,
        "scope": "standard+qa" if include_qa else "standard",
        "artifact_count": len(included_artifacts),
        "file_count": len(files),
        "artifacts": included_artifacts,
        "open_items": manifest["open_items"],
        "historical_9_of_12_boundary": manifest["historical_9_of_12_boundary"],
        "files": file_records,
    }
    index_bytes = (json.dumps(index_payload, sort_keys=True, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    raw_blobs["CORRESPONDING-SOURCE-INDEX.json"] = index_bytes

    sums_lines = [
        f"{_sha256_bytes(raw_blobs[name])}  {name}\n"
        for name in sorted(raw_blobs)
    ]
    raw_blobs["SHA256SUMS"] = "".join(sums_lines).encode("utf-8")

    out_tar.parent.mkdir(parents=True, exist_ok=True)
    prefix = "orchestella-uml-corresponding-source/"
    with out_tar.open("wb") as raw_fh:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_fh, mtime=0) as gz:
            with tarfile.open(fileobj=gz, mode="w") as tf:
                for rel in sorted(raw_blobs):
                    data = raw_blobs[rel]
                    info = tarfile.TarInfo(name=prefix + rel)
                    info.size = len(data)
                    info.mtime = 0
                    info.mode = 0o755 if rel.endswith(".sh") else 0o644
                    info.uid = 0
                    info.gid = 0
                    info.uname = "root"
                    info.gname = "root"
                    tf.addfile(info, io.BytesIO(data))

    if out_index is not None:
        out_index.parent.mkdir(parents=True, exist_ok=True)
        out_index.write_bytes(index_bytes)

    return {
        "tar": str(out_tar),
        "tar_sha256": _sha256_bytes(out_tar.read_bytes()),
        "file_count": len(raw_blobs),
        "artifact_count": len(included_artifacts),
    }


def verify_source_bundle(tar_path: Path, *, include_qa: bool) -> list[str]:
    errors: list[str] = []
    if not tar_path.is_file():
        return [f"bundle tarball missing: {tar_path}"]

    members: dict[str, bytes] = {}
    with tarfile.open(tar_path, "r:gz") as tf:
        for member in tf.getmembers():
            if not member.isfile():
                continue
            rel = member.name.split("/", 1)[1] if member.name.startswith("orchestella-uml-corresponding-source/") else member.name
            if rel in members:
                errors.append(f"duplicate tar member: {rel}")
                continue
            extracted = tf.extractfile(member)
            assert extracted is not None
            members[rel] = extracted.read()

    if "SHA256SUMS" not in members or "CORRESPONDING-SOURCE-INDEX.json" not in members:
        return errors + ["bundle missing SHA256SUMS or CORRESPONDING-SOURCE-INDEX.json"]

    # 1. Reconcile SHA256SUMS against every non-SHA256SUMS member.
    expected_sums: dict[str, str] = {}
    for raw_line in members["SHA256SUMS"].decode("utf-8").splitlines():
        if not raw_line.strip():
            continue
        digest, sep, name = raw_line.partition("  ")
        if not sep or not re.fullmatch(r"[0-9a-f]{64}", digest):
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
            actual = _sha256_bytes(members[name])
            if actual != expected:
                errors.append(f"sha256 mismatch for {name}: expected={expected} actual={actual}")

    # 2. Reconcile index file digests & required files.
    index = json.loads(members["CORRESPONDING-SOURCE-INDEX.json"].decode("utf-8"))
    for rel, rec in index.get("files", {}).items():
        if rel not in members:
            errors.append(f"index file missing from tarball: {rel}")
        elif _sha256_bytes(members[rel]) != rec.get("sha256"):
            errors.append(f"index sha256 mismatch for {rel}")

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
        "orchestella_uml_shm",
        "uml-alpine-minirootfs",
    }
    if include_qa:
        required_ids |= {
            "linux-full",
            "stub_exe_full",
            "uml-vk-host",
            "uml-vk-guest-icd",
            "orchestella-shm-capture",
        }
    present_ids = {a.get("artifact_id") for a in index.get("artifacts", [])}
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
    p_pkg.add_argument("--include-qa", action="store_true")
    p_pkg.add_argument("--out-tar", type=Path, required=True)
    p_pkg.add_argument("--out-index", type=Path, default=None)

    p_ver = sub.add_parser("verify-bundle")
    p_ver.add_argument("--tar", type=Path, required=True)
    p_ver.add_argument("--include-qa", action="store_true")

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
        summary = package_source_bundle(
            args.root.resolve(),
            manifest,
            args.out_tar,
            include_qa=args.include_qa,
            out_index=args.out_index,
        )
        print(
            f"UML_SOURCE_BUNDLE_PACKAGED files={summary['file_count']} "
            f"artifacts={summary['artifact_count']} sha256={summary['tar_sha256']}"
        )
        return 0
    if args.command == "verify-bundle":
        errors = verify_source_bundle(args.tar, include_qa=args.include_qa)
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
