#!/usr/bin/env python3
"""Freeze an RPM-based (AlmaLinux / Rocky Linux / Fedora) ARM64 container base into a UML rootfs.

The output is the container userspace itself: layers are merged with OCI 1.1.1
whiteout semantics and re-emitted byte-for-byte deterministically, with no
files added or removed.  A companion lock records the OCI digest chain and every
fact the verifier can recompute offline.
"""

from __future__ import annotations

import argparse
import json
import tarfile
import tempfile
from pathlib import Path

import oci_rootfs as oci

FIRST_VERIFIED_ON = "2026-11-30"
_DISTRO_ID_NORMALIZATION = {"opensuse-leap": "opensuse"}


def _parse_source(value: str) -> tuple[str, str]:
    kind, separator, target = value.partition(":")
    if not separator or kind not in {"oci-archive", "registry", "rootfs-tar"} or not target:
        raise oci.OciError("SOURCE_INVALID", value)
    return kind, target


def _repo_config_path(inspection: dict) -> str:
    repos = inspection.get("repositories") or []
    if repos and all(str(repo.get("source_file", "")).startswith("etc/zypp/repos.d/") for repo in repos):
        return "/etc/zypp/repos.d"
    if repos and all(str(repo.get("source_file", "")).startswith("usr/share/dnf5/repos.d/") for repo in repos):
        return "/usr/share/dnf5/repos.d"
    return "/etc/yum.repos.d"


def build_lock(
    image,
    artifact: Path,
    inspection: dict,
    signing: dict | None,
    *,
    verified_on: str = FIRST_VERIFIED_ON,
) -> dict:
    facts = oci.artifact_facts(artifact, inspection)
    layers = [
        {"digest": descriptor.digest, "size_bytes": descriptor.size,
         "media_type": descriptor.media_type, "diff_id": diff_id}
        for descriptor, diff_id in zip(image.layers, image.diff_ids)
    ]
    manager = inspection["package_manager_facts"]
    enabled_repos = [repo["id"] for repo in inspection["repositories"] if repo["enabled"]]
    if manager.get("zypper_is_default"):
        zypper_binary = (manager["zypper_resolved_to"] or "/usr/bin/zypper").rsplit("/", 1)[-1]
        package_manager = {
            "id": "rpm-zypper",
            "command": zypper_binary,
            "resolved_path": manager["zypper_resolved_to"],
            "config_path": _repo_config_path(inspection),
            "enabled_repository_ids": enabled_repos,
        }
    else:
        # ``/usr/bin/dnf`` points at dnf5 on Fedora 41+ and at the dnf4 shim on
        # Alma/Rocky 9; the lock names the implementation it actually found.
        dnf5 = manager["dnf5_is_default"]
        dnf_binary = (manager["dnf_resolved_to"] or "/usr/bin/dnf").rsplit("/", 1)[-1]
        package_manager = {
            "id": "rpm-dnf5" if dnf5 else "rpm-dnf",
            "command": dnf_binary,
            "resolved_path": manager["dnf_resolved_to"],
            "config_path": _repo_config_path(inspection),
            "enabled_repository_ids": enabled_repos,
        }
    if getattr(image, "source_kind", "") == "rootfs-tar":
        source = {
            "kind": image.source_kind,
            "reference": image.reference,
            "archive_sha256": image.archive_sha256,
            "archive_size_bytes": image.archive_size_bytes,
            "rootfs_type": "archive",
            "release_signing": signing,
        }
    else:
        source = {
            "kind": image.source_kind,
            "reference": image.reference,
            "index_digest": image.index_digest,
            "platform_manifest_digest": image.manifest_digest,
            "config_digest": image.config_digest,
            "config_size_bytes": image.config_size,
            "rootfs_type": image.config.get("rootfs", {}).get("type"),
            "rootfs_diff_ids": list(image.diff_ids),
            "layers": layers,
            "release_signing": signing,
        }
    raw_distro_id = inspection["os_release"].get("ID")
    distro_id = _DISTRO_ID_NORMALIZATION.get(raw_distro_id, raw_distro_id)
    return {
        "schema_version": 2,
        "distro_id": distro_id,
        "version": inspection["os_release"].get("VERSION_ID"),
        "architecture": "aarch64",
        "first_verified_on": verified_on,
        "package_manager": package_manager,
        "distro_policy": oci.distro_policy_facts(inspection),
        "artifact": facts,
        "source": source,
        "rootfs_inspection": inspection,
    }


def _write_lock(path: Path, record: dict) -> None:
    rendered = json.dumps(record, indent=2) + "\n"
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False, suffix=".tmp") as handle:
        temporary = Path(handle.name)
        handle.write(rendered.encode("utf-8"))
    try:
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True,
                        help="oci-archive:<path>, registry:<repo>@sha256:<digest> or rootfs-tar:<path>")
    parser.add_argument("--output", type=Path, required=True, help="rootfs tar.gz to write")
    parser.add_argument("--lock-out", type=Path, required=True, help="lock.json to write")
    parser.add_argument("--cache-dir", type=Path, default=None,
                        help="blob cache for registry sources (default: alongside the lock)")
    parser.add_argument("--checksum", type=Path, help="upstream CHECKSUM file (optional)")
    parser.add_argument("--checksum-signature", type=Path,
                        help="detached signature over CHECKSUM (omit for a clearsigned CHECKSUM)")
    parser.add_argument("--release-key", type=Path, help="release public key used to sign CHECKSUM")
    parser.add_argument("--release-key-fingerprint", help="independently verified primary fingerprint")
    parser.add_argument("--verified-on", default=FIRST_VERIFIED_ON,
                        help="first_verified_on ISO date recorded in lock.json")
    args = parser.parse_args()

    try:
        kind, target = _parse_source(args.source)
        signing = None
        required_checksum_args = (args.checksum, args.release_key, args.release_key_fingerprint)
        if any(required_checksum_args) or args.checksum_signature:
            if not all(required_checksum_args):
                raise oci.OciError("CHECKSUM_ARGS_INCOMPLETE",
                                   "provide CHECKSUM, release key and fingerprint (plus a signature when detached)")
            if kind == "registry":
                raise oci.OciError("CHECKSUM_SOURCE_UNSUPPORTED",
                                   "signed CHECKSUM verification needs a local archive source")
            if args.checksum_signature:
                signing = oci.verify_detached_checksum(
                    Path(target), args.checksum, args.checksum_signature, args.release_key,
                    expected_fingerprint=args.release_key_fingerprint,
                )
            else:
                signing = oci.verify_clearsigned_checksum(
                    Path(target), args.checksum, args.release_key,
                    expected_fingerprint=args.release_key_fingerprint,
                )
        if kind == "oci-archive":
            image = oci.load_image_from_archive(Path(target))
        elif kind == "rootfs-tar":
            image = oci.load_rootfs_tar(Path(target))
        else:
            if "@sha256:" not in target:
                raise oci.OciError("REGISTRY_DIGEST_REQUIRED", target)
            cache_dir = args.cache_dir or args.lock_out.parent / ".oci-cache"
            image = oci.load_image_from_registry(target, cache_dir)
        try:
            if kind == "rootfs-tar":
                stats = oci.reemit_rootfs_tar(Path(target), args.output)
            else:
                stats = oci.write_rootfs(image, args.output)
        finally:
            image.store.close()
        inspection = oci.inspect_rootfs(args.output)
        record = build_lock(image, args.output, inspection, signing, verified_on=args.verified_on)
        _write_lock(args.lock_out, record)

        summary = {
            "artifact": record["artifact"],
            "source": {key: value for key, value in record["source"].items() if key != "release_signing"},
            "entries_read_across_layers": stats["entries_read"],
            "package_count": inspection["rpm_database"]["package_count"],
            "os_release": inspection["os_release"],
            "package_manager": record["package_manager"],
            "distro_policy": record["distro_policy"],
            "init_mode": inspection["init_mode"],
        }
        print(json.dumps(summary, indent=2))
    except (oci.OciError, OSError, tarfile.TarError, ValueError) as error:
        parser.exit(1, f"rpm rootfs build failed: {error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
