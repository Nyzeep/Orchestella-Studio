#!/usr/bin/env python3
"""Freeze an AlmaLinux / Rocky Linux ARM64 container base into a UML rootfs.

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


def _parse_source(value: str) -> tuple[str, str]:
    kind, separator, target = value.partition(":")
    if not separator or kind not in {"oci-archive", "registry"} or not target:
        raise oci.OciError("SOURCE_INVALID", value)
    return kind, target


def build_lock(image: oci.OciImage, artifact: Path, inspection: dict, signing: dict | None) -> dict:
    facts = oci.artifact_facts(artifact, inspection)
    layers = [
        {"digest": descriptor.digest, "size_bytes": descriptor.size,
         "media_type": descriptor.media_type, "diff_id": diff_id}
        for descriptor, diff_id in zip(image.layers, image.diff_ids)
    ]
    return {
        "schema_version": 1,
        "distro_id": inspection["os_release"].get("ID"),
        "version": inspection["os_release"].get("VERSION_ID"),
        "architecture": "aarch64",
        "first_verified_on": FIRST_VERIFIED_ON,
        "package_manager": {
            "id": "rpm-dnf",
            "command": "dnf",
            "config_path": "/etc/yum.repos.d",
            "enabled_repository_ids": [repo["id"] for repo in inspection["repositories"] if repo["enabled"]],
        },
        "artifact": facts,
        "source": {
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
        },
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
                        help="oci-archive:<path> or registry:<repo>@sha256:<digest>")
    parser.add_argument("--output", type=Path, required=True, help="rootfs tar.gz to write")
    parser.add_argument("--lock-out", type=Path, required=True, help="lock.json to write")
    parser.add_argument("--cache-dir", type=Path, default=None,
                        help="blob cache for registry sources (default: alongside the lock)")
    parser.add_argument("--checksum", type=Path, help="upstream CHECKSUM file (optional)")
    parser.add_argument("--checksum-signature", type=Path, help="detached signature over CHECKSUM")
    parser.add_argument("--release-key", type=Path, help="release public key used to sign CHECKSUM")
    parser.add_argument("--release-key-fingerprint", help="independently verified primary fingerprint")
    args = parser.parse_args()

    try:
        kind, target = _parse_source(args.source)
        signing = None
        checksum_args = (args.checksum, args.checksum_signature, args.release_key, args.release_key_fingerprint)
        if any(checksum_args):
            if not all(checksum_args):
                raise oci.OciError("CHECKSUM_ARGS_INCOMPLETE", "provide CHECKSUM, signature, release key and fingerprint")
            if kind != "oci-archive":
                raise oci.OciError("CHECKSUM_SOURCE_UNSUPPORTED", "signed CHECKSUM verification needs an oci-archive source")
            signing = oci.verify_detached_checksum(
                Path(target), args.checksum, args.checksum_signature, args.release_key,
                expected_fingerprint=args.release_key_fingerprint,
            )
        if kind == "oci-archive":
            image = oci.load_image_from_archive(Path(target))
        else:
            if "@sha256:" not in target:
                raise oci.OciError("REGISTRY_DIGEST_REQUIRED", target)
            cache_dir = args.cache_dir or args.lock_out.parent / ".oci-cache"
            image = oci.load_image_from_registry(target, cache_dir)
        try:
            stats = oci.write_rootfs(image, args.output)
        finally:
            image.store.close()
        inspection = oci.inspect_rootfs(args.output)
        record = build_lock(image, args.output, inspection, signing)
        _write_lock(args.lock_out, record)

        summary = {
            "artifact": record["artifact"],
            "source": {
                "kind": image.source_kind,
                "reference": image.reference,
                "index_digest": image.index_digest,
                "platform_manifest_digest": image.manifest_digest,
                "config_digest": image.config_digest,
                "layers": record["source"]["layers"],
            },
            "entries_read_across_layers": stats["entries_read"],
            "package_count": inspection["rpm_database"]["package_count"],
            "os_release": inspection["os_release"],
            "init_mode": inspection["init_mode"],
        }
        print(json.dumps(summary, indent=2))
    except (oci.OciError, OSError, tarfile.TarError, ValueError) as error:
        parser.exit(1, f"rpm rootfs build failed: {error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
