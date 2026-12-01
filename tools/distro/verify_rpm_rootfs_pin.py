#!/usr/bin/env python3
"""Verify a frozen AlmaLinux / Rocky Linux ARM64 UML rootfs against its lock.

Recompute archive facts offline and validate the recorded provenance. The
builder verifies upstream signatures against their inputs before derivation.
"""

from __future__ import annotations

import argparse
import json
import re
import tarfile
from pathlib import Path

import oci_rootfs as oci

EXPECTED_VERSION_ID = "9.9"
EXPECTED_INIT_TARGET = "/usr/lib/systemd/systemd"
KNOWN_DISTROS = {"almalinux", "rocky"}
ROCKY_RELEASE_FINGERPRINT = "21CB256AE16FC54C6E652949702D426D350D275D"
ROCKY_BASEOS_URL = "https://dl.rockylinux.org/pub/rocky/9/BaseOS/aarch64/os/"
ABSOLUTE_PATH = re.compile(r"^[A-Za-z]:[\\/]")
SHA256 = re.compile(r"[0-9a-f]{64}")
RPM_NEVRA = re.compile(r"([a-z0-9][a-z0-9.+_-]*)-[0-9]+:([0-9A-Za-z._+~^]+)-([0-9A-Za-z._+~^]+)\.(aarch64|noarch)")


def _require(condition: bool, reason: str, detail: str = "") -> None:
    if not condition:
        raise oci.OciError(reason, detail)


def _walk_strings(value):
    if isinstance(value, dict):
        for item in value.values():
            yield from _walk_strings(item)
    elif isinstance(value, list):
        for item in value:
            yield from _walk_strings(item)
    elif isinstance(value, str):
        yield value


def _check_source(source: dict) -> None:
    _require(source.get("kind") in {"oci-archive", "registry"}, "LOCK_SOURCE_KIND_INVALID", str(source.get("kind")))
    _require(source.get("rootfs_type") == "layers", "LOCK_SOURCE_ROOTFS_TYPE_INVALID")
    for key in ("platform_manifest_digest", "config_digest"):
        oci.split_digest(source.get(key, ""))
    _require(isinstance(source.get("config_size_bytes"), int) and source["config_size_bytes"] > 0,
             "LOCK_SOURCE_CONFIG_SIZE_INVALID")
    if source.get("index_digest"):
        oci.split_digest(source["index_digest"])
    if source["kind"] == "registry":
        pinned = source.get("index_digest") or source["platform_manifest_digest"]
        _require(source.get("reference", "").endswith("@" + pinned), "LOCK_REGISTRY_PIN_MISMATCH")
    layers = source.get("layers")
    _require(isinstance(layers, list) and layers, "LOCK_SOURCE_LAYERS_MISSING")
    diff_ids = [layer.get("diff_id") for layer in layers]
    _require(diff_ids == source.get("rootfs_diff_ids"), "LOCK_SOURCE_DIFF_ID_CHAIN_MISMATCH")
    for layer in layers:
        _require(bool(re.fullmatch(r"sha256:[0-9a-f]{64}", str(layer.get("digest")))), "LOCK_SOURCE_DIGEST_INVALID")
        _require(bool(re.fullmatch(r"sha256:[0-9a-f]{64}", str(layer.get("diff_id")))), "LOCK_SOURCE_DIFF_ID_INVALID")
        _require(isinstance(layer.get("size_bytes"), int) and layer["size_bytes"] > 0, "LOCK_SOURCE_LAYER_SIZE_INVALID")
    _require(all(str(value).startswith("sha256:") for value in diff_ids), "LOCK_SOURCE_DIFF_ID_INVALID")


def rocky_derivation(lock: dict) -> dict:
    """Return a validated recipe for the frozen Rocky ARM64 systemd seed."""
    recipe = lock.get("derivation") or {}
    signing = (lock.get("source") or {}).get("release_signing") or {}
    _require(lock.get("distro_id") == "rocky" and lock.get("version") == EXPECTED_VERSION_ID
             and lock.get("architecture") == "aarch64", "ROCKY_DERIVATION_IDENTITY_INVALID")
    _require(recipe.get("method") == "offline-signed-rpm-arm64-chroot", "ROCKY_DERIVATION_METHOD_INVALID")
    _require(signing.get("verified") is True and signing.get("primary_fingerprint") == ROCKY_RELEASE_FINGERPRINT,
             "ROCKY_SOURCE_SIGNER_INVALID")
    _require(recipe.get("rpm_signing_fingerprint") == ROCKY_RELEASE_FINGERPRINT
             and recipe.get("rpm_signing_key_id") == ROCKY_RELEASE_FINGERPRINT[-8:].lower(), "ROCKY_RPM_SIGNER_INVALID")
    _require(recipe.get("rpm_repo_id") == "baseos" and recipe.get("rpm_repo_url") == ROCKY_BASEOS_URL,
             "ROCKY_DERIVATION_REPO_INVALID")
    _require(recipe.get("tar_mtime_limit") == "2026-11-30 00:00:00 UTC", "ROCKY_DERIVATION_MTIME_INVALID")
    base = recipe.get("base_artifact") or {}
    _require(base.get("file_name") == "Rocky-9.9-Container-Base-20261112.0.aarch64-uml-rootfs.tar.gz"
             and SHA256.fullmatch(base.get("sha256", "")) is not None
             and isinstance(base.get("size_bytes"), int) and base["size_bytes"] > 0, "ROCKY_BASE_ARTIFACT_INVALID")

    resolved = recipe.get("resolved_packages")
    _require(isinstance(resolved, list) and bool(resolved), "ROCKY_RPMS_MISSING")
    names = set()
    for package in resolved:
        fields = RPM_NEVRA.fullmatch(package.get("nevra", ""))
        _require(fields is not None, "ROCKY_RPM_NEVRA_INVALID")
        name, version, release, arch = fields.groups()
        file_name = f"{name}-{version}-{release}.{arch}.rpm"
        _require(name not in names and package.get("file_name") == file_name
                 and package.get("repo_path") == f"Packages/{name[0]}/{file_name}", "ROCKY_RPM_PATH_INVALID", file_name)
        _require(SHA256.fullmatch(package.get("sha256", "")) is not None
                 and isinstance(package.get("size_bytes"), int) and package["size_bytes"] > 0,
                 "ROCKY_RPM_IDENTITY_INVALID", file_name)
        names.add(name)
    _require(recipe.get("requested_packages") == ["dbus-broker", "systemd", "systemd-udev"]
             and set(recipe["requested_packages"]) <= names, "ROCKY_REQUESTED_RPMS_MISSING")
    return recipe


def _check_invariants(inspection: dict, facts: dict, expected: dict) -> None:
    _require(facts["gzip_member_count"] == 1, "GZIP_MEMBER_COUNT_INVALID", str(facts["gzip_member_count"]))
    _require(inspection["whiteout_entry_count"] == 0, "WHITEOUT_ENTRY_LEAKED", str(inspection["whiteout_entry_count"]))
    _require(bool(re.fullmatch(r"[0-9a-f]{64}", facts["sha256"])), "ARTIFACT_DIGEST_INVALID")
    _require(expected.get("distro_id") in KNOWN_DISTROS, "LOCK_DISTRO_ID_INVALID", str(expected.get("distro_id")))
    _require(expected.get("architecture") == "aarch64", "LOCK_ARCHITECTURE_INVALID")

    os_release = inspection["os_release"]
    _require(os_release.get("ID") == expected.get("distro_id"), "OS_RELEASE_ID_MISMATCH")
    _require(os_release.get("VERSION_ID") == EXPECTED_VERSION_ID, "OS_RELEASE_VERSION_MISMATCH",
             str(os_release.get("VERSION_ID")))
    _require(expected.get("version") == os_release.get("VERSION_ID"), "LOCK_VERSION_MISMATCH")

    for name, entry in inspection["required_entries"].items():
        _require(entry["present"], "REQUIRED_ENTRY_MISSING", name)
        _require(entry.get("terminal_type") in {"0", "\x00", "7"}, "REQUIRED_ENTRY_NOT_A_FILE", name)

    init = inspection["init_mode"]
    expectation = init.get("expectation")
    _require(expectation in {"systemd", "absent"}, "INIT_EXPECTATION_INVALID", str(expectation))
    if expectation == "systemd":
        _require(init["present"], "INIT_MISSING", init["path"])
        _require(init.get("resolved") == EXPECTED_INIT_TARGET, "INIT_TARGET_MISMATCH", str(init.get("resolved")))
        _require(init.get("systemd_included") is True, "INIT_NOT_SYSTEMD")
        _require(init.get("executable_arm64") is True, "INIT_EXECUTABLE_ARM64_REQUIRED")
    else:
        _require(not init["present"], "INIT_UNEXPECTEDLY_PRESENT", init["path"])
        _require(bool(init.get("absent_reason")), "INIT_ABSENCE_UNEXPLAINED")
        _require(init.get("systemd_included") is False, "INIT_SYSTEMD_FLAG_INVALID")

    rpm_database = inspection["rpm_database"]
    _require(rpm_database["package_count"] > 0, "RPMDB_EMPTY")
    _require(rpm_database["signed_package_count"] + rpm_database["unsigned_package_count"]
             == rpm_database["package_count"], "RPM_SIGNATURE_TALLY_MISMATCH")
    _require(bool(inspection["repositories"]), "REPOSITORIES_MISSING")
    enabled = [repo["id"] for repo in inspection["repositories"] if repo["enabled"]]
    _require(expected.get("package_manager", {}).get("enabled_repository_ids") == enabled, "LOCK_ENABLED_REPOS_MISMATCH")
    _require(bool(re.fullmatch(r"[0-9a-f]{64}", rpm_database["nevra_manifest_sha256"])), "NEVRA_MANIFEST_INVALID")


def verify(rootfs: Path, lock_path: Path) -> dict:
    expected = json.loads(lock_path.read_text(encoding="utf-8"))
    _require(expected.get("schema_version") == 1, "LOCK_SCHEMA_UNSUPPORTED", str(expected.get("schema_version")))

    absolute = next((text for text in _walk_strings(expected) if ABSOLUTE_PATH.match(text)), None)
    _require(absolute is None, "LOCK_ABSOLUTE_PATH_PRESENT", absolute or "")
    _require(not lock_path.name.startswith("."), "LOCK_PATH_INVALID")

    inspection = oci.inspect_rootfs(rootfs)
    facts = oci.artifact_facts(rootfs, inspection)
    _require(expected.get("artifact") == facts, "LOCK_ARTIFACT_MISMATCH", facts["sha256"])
    _require(expected.get("rootfs_inspection") == inspection, "LOCK_INSPECTION_MISMATCH",
             next((key for key in inspection if expected.get("rootfs_inspection", {}).get(key) != inspection[key]), "?"))
    _check_source(expected.get("source") or {})
    _check_invariants(inspection, facts, expected)
    if "derivation" in expected:
        recipe = rocky_derivation(expected)
        installed = set(inspection["rpm_database"]["packages"])
        _require(all(rpm["nevra"] in installed for rpm in recipe["resolved_packages"]), "ROCKY_DERIVATION_RPM_MISSING")
        _require(inspection["init_mode"]["present"], "INIT_MISSING", "/sbin/init")

    return {
        "distro_id": expected["distro_id"],
        "version": expected["version"],
        "artifact": facts,
        "package_count": inspection["rpm_database"]["package_count"],
        "architecture_counts": inspection["rpm_database"]["architecture_counts"],
        "signed_package_count": inspection["rpm_database"]["signed_package_count"],
        "unsigned_package_count": inspection["rpm_database"]["unsigned_package_count"],
        "signature_key_ids": inspection["rpm_database"]["signature_key_ids"],
        "repositories": [repo["id"] for repo in inspection["repositories"]],
        "os_release": inspection["os_release"],
        "selinux": inspection["selinux"].get("SELINUX"),
        "selinux_label_count": inspection["selinux_label_count"],
        "init_mode": inspection["init_mode"],
        "gpg_keys": [
            {"name": key["name"], "primary_fingerprints": key["primary_fingerprints"], "parse_status": key["parse_status"]}
            for key in inspection["gpg_keys"]
        ],
    }


def _render(summary: dict) -> str:
    artifact = summary["artifact"]
    lines = [
        f"PASS {summary['distro_id']} {summary['version']} ({artifact['file_name']})",
        f"  sha256={artifact['sha256']} size_bytes={artifact['size_bytes']}",
        f"  entries={artifact['entry_count']} tar_payload_bytes={artifact['tar_payload_bytes']} "
        f"gzip_members={artifact['gzip_member_count']} file_payload_bytes={artifact['file_payload_bytes']}",
        f"  packages={summary['package_count']} arch={summary['architecture_counts']} "
        f"signed={summary['signed_package_count']} unsigned={summary['unsigned_package_count']}",
        f"  signature_key_ids={summary['signature_key_ids']}",
        f"  repositories={summary['repositories']}",
        f"  os_release={summary['os_release']}",
        f"  selinux={summary['selinux']} selinux_label_count={summary['selinux_label_count']}",
    ]
    init = summary["init_mode"]
    lines.append(
        f"  init={init['path']} present={init['present']} resolved={init.get('resolved')} "
        f"systemd_included={init['systemd_included']}"
    )
    for key in summary["gpg_keys"]:
        lines.append(f"  gpg_key={key['name']} status={key['parse_status']} fingerprints={key['primary_fingerprints']}")
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rootfs", type=Path, required=True, help="Frozen rootfs tar.gz")
    parser.add_argument("--lock", type=Path, required=True, help="Companion lock.json")
    parser.add_argument("--json", action="store_true", help="Emit the verification summary as JSON")
    args = parser.parse_args()
    try:
        summary = verify(args.rootfs, args.lock)
        print(json.dumps(summary, indent=2) if args.json else _render(summary), end="")
    except (oci.OciError, OSError, ValueError, tarfile.TarError) as error:
        parser.exit(1, f"rpm rootfs verification failed: {error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
