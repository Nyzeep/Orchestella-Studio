#!/usr/bin/env python3
"""Verify a frozen AlmaLinux / Rocky Linux / Fedora ARM64 UML rootfs against its lock.

Recompute archive facts offline and validate the recorded provenance. The
builder verifies upstream signatures against their inputs before derivation.
The pinned distro is taken from the lock (``distro_id``), so one CLI serves the
whole catalog:

    python -B tools/distro/verify_rpm_rootfs_pin.py --rootfs <tar.gz> --lock <lock.json>

Two lock schemas are accepted:

* ``schema_version: 1`` -- ``rootfs_inspection`` must match byte-for-byte. Facts
  introduced by later schemas are projected out, so the frozen Alma 9.9 / Rocky
  9.9 locks keep verifying exactly what they recorded.
* ``schema_version: 2`` -- ``rootfs_inspection`` is a *declared projection*: every
  declared key is recomputed and compared, every key of the required set must be
  declared, and no declared key may be absent from the recomputed inspection.
"""

from __future__ import annotations

import argparse
import json
import re
import tarfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

import oci_rootfs as oci

EXPECTED_INIT_TARGET = "/usr/lib/systemd/systemd"
ROCKY_RELEASE_FINGERPRINT = "21CB256AE16FC54C6E652949702D426D350D275D"
ROCKY_BASEOS_URL = "https://dl.rockylinux.org/pub/rocky/9/BaseOS/aarch64/os/"
SYSIMAGE_RPMDB = "usr/lib/sysimage/rpm/rpmdb.sqlite"
ABSOLUTE_PATH = re.compile(r"^[A-Za-z]:[\\/]")
SHA256 = re.compile(r"[0-9a-f]{64}")
RPM_NEVRA = re.compile(r"([a-z0-9][a-z0-9.+_-]*)-[0-9]+:([0-9A-Za-z._+~^]+)-([0-9A-Za-z._+~^]+)\.(aarch64|noarch)")

# --------------------------------------------------------------------------- #
# Lock schema versions
# --------------------------------------------------------------------------- #
SCHEMA_VERSION_EXACT = 1
SCHEMA_VERSION_PROJECTION = 2
SUPPORTED_SCHEMA_VERSIONS = frozenset({SCHEMA_VERSION_EXACT, SCHEMA_VERSION_PROJECTION})

# The twenty facts schema 1 froze. Spelled out instead of "whatever
# inspect_rootfs returns today" so a fact added later can never silently change
# what a schema-1 lock has to match.
INSPECTION_KEYS_V1 = frozenset({
    "entry_count", "file_payload_bytes", "tar_payload_bytes", "gzip_member_count",
    "regular_file_count", "directory_count", "symlink_count", "hardlink_count",
    "whiteout_entry_count", "has_extended_attributes", "has_acls", "init_mode",
    "required_entries", "os_release", "selinux", "selinux_label_count", "repositories",
    "repository_manifest_sha256", "gpg_keys", "rpm_database",
})
# Schema 2 declares the new facts too, so their semantics are pinned by the lock.
INSPECTION_KEYS_V2 = INSPECTION_KEYS_V1 | {"package_manager_facts", "selinux_policy"}

# Facts that only exist from schema 2 on, dropped when a schema-1 lock is compared.
SCHEMA_1_DROPPED_NESTED_KEYS = {"rpm_database": frozenset({"database_path"})}

# A schema-2 projection may elide optional facts, but never these: a lock that
# declares ``rpm_database: {}`` would otherwise verify vacuously.
REQUIRED_NESTED_KEYS = {
    "rpm_database": frozenset({
        "package_count", "nevra_manifest_sha256", "architecture_counts",
        "signed_package_count", "unsigned_package_count", "signature_key_ids",
    }),
    "os_release": frozenset({"ID", "VERSION_ID"}),
    "init_mode": frozenset({"present", "expectation", "resolved", "systemd_included"}),
    "required_entries": frozenset({"usr/bin/dnf", "usr/bin/rpm"}),
    "selinux_policy": frozenset({"config_present", "label_count", "labeling_granularity"}),
    "package_manager_facts": frozenset({"dnf_resolved_to", "dnf5_is_default"}),
}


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


def _first_difference(declared: dict, recomputed: dict) -> str:
    for key, value in recomputed.items():
        if declared.get(key) != value:
            return key
    return next((key for key in declared if key not in recomputed), "?")


def _schema_1_projection(inspection: dict) -> dict:
    """Recompute the schema-1 view of an inspection (new facts projected out)."""
    projected = {key: value for key, value in inspection.items() if key in INSPECTION_KEYS_V1}
    for key, dropped in SCHEMA_1_DROPPED_NESTED_KEYS.items():
        if isinstance(projected.get(key), dict):
            projected[key] = {name: value for name, value in projected[key].items() if name not in dropped}
    if isinstance(projected.get("repositories"), list):
        projected["repositories"] = [
            {name: value for name, value in repo.items() if name != "metalink"}
            if isinstance(repo, dict) else repo
            for repo in projected["repositories"]
        ]
        repository_manifest = json.dumps(
            projected["repositories"], sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
        projected["repository_manifest_sha256"] = oci.sha256_bytes(repository_manifest)
    return projected


def _verify_inspection(
    declared,
    inspection: dict,
    schema_version: int,
    expectation: DistroExpectation | None = None,
) -> None:
    _require(isinstance(declared, dict), "LOCK_INSPECTION_MISMATCH", "rootfs_inspection")
    if schema_version == SCHEMA_VERSION_EXACT:
        recomputed = _schema_1_projection(inspection)
        _require(declared == recomputed, "LOCK_INSPECTION_MISMATCH",
                 _first_difference(declared, recomputed))
        return

    recomputed = {key: inspection[key] for key in INSPECTION_KEYS_V2 if key in inspection}
    for key in sorted(declared):
        # Declared by the lock but not derivable from the artifact: either the key
        # does not exist any more or the schema never defined it.
        _require(key in recomputed, "INSPECTION_KEY_UNDECLARED", key)
    missing = sorted(INSPECTION_KEYS_V2 - set(declared))
    _require(not missing, "INSPECTION_KEY_MISSING", missing[0] if missing else "")
    required_nested = dict(REQUIRED_NESTED_KEYS)
    if expectation is not None:
        required_nested["required_entries"] = frozenset({expectation.required_pm_entry, "usr/bin/rpm"})
        if expectation.zypper_target is not None:
            required_nested["package_manager_facts"] = (
                REQUIRED_NESTED_KEYS["package_manager_facts"]
                | frozenset({"zypper_resolved_to", "zypper_is_default"})
            )
    for key, nested in required_nested.items():
        _require(isinstance(declared[key], dict), "INSPECTION_PROJECTION_MISMATCH", key)
        absent = sorted(nested - set(declared[key]))
        _require(not absent, "INSPECTION_PROJECTION_MISMATCH",
                 f"{key}.{absent[0]}" if absent else key)
    for key in sorted(declared):
        _require(declared[key] == recomputed[key], "LOCK_INSPECTION_MISMATCH", key)


def _check_source(source: dict) -> None:
    kind = source.get("kind")
    _require(kind in {"oci-archive", "registry", "rootfs-tar"}, "LOCK_SOURCE_KIND_INVALID", str(kind))
    if kind == "rootfs-tar":
        # A release tarball carries no layer chain, so its provenance *is* the
        # signed CHECKSUM: refuse the lock unless the signature covers these bytes.
        _require(source.get("rootfs_type") == "archive", "LOCK_SOURCE_ROOTFS_TYPE_INVALID")
        _require(bool(re.fullmatch(r"[0-9a-f]{64}", str(source.get("archive_sha256")))),
                 "LOCK_SOURCE_ARCHIVE_DIGEST_INVALID")
        _require(type(source.get("archive_size_bytes")) is int and source["archive_size_bytes"] > 0,
                 "LOCK_SOURCE_ARCHIVE_SIZE_INVALID")
        signing = source.get("release_signing") or {}
        _require(signing.get("verified") is True and signing.get("format") in {"clearsigned", "detached"},
                 "LOCK_SOURCE_SIGNING_MISSING")
        _require(signing.get("archive_sha256") == source["archive_sha256"]
                 and signing.get("archive_size_bytes") == source["archive_size_bytes"],
                 "LOCK_SOURCE_SIGNING_MISMATCH")
        _require(bool(re.fullmatch(r"[0-9A-F]{40}", str(signing.get("primary_fingerprint")))),
                 "LOCK_SOURCE_SIGNER_INVALID")
        return
    _require(source.get("rootfs_type") == "layers", "LOCK_SOURCE_ROOTFS_TYPE_INVALID")
    for key in ("platform_manifest_digest", "config_digest"):
        oci.split_digest(source.get(key, ""))
    _require(type(source.get("config_size_bytes")) is int and source["config_size_bytes"] > 0,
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
        _require(type(layer.get("size_bytes")) is int and layer["size_bytes"] > 0, "LOCK_SOURCE_LAYER_SIZE_INVALID")
    _require(all(str(value).startswith("sha256:") for value in diff_ids), "LOCK_SOURCE_DIFF_ID_INVALID")


def rocky_derivation(lock: dict) -> dict:
    """Return a validated recipe for the frozen Rocky ARM64 systemd seed."""
    recipe = lock.get("derivation") or {}
    signing = (lock.get("source") or {}).get("release_signing") or {}
    _require(lock.get("distro_id") == "rocky"
             and lock.get("version") == DISTRO_EXPECTATIONS["rocky"].version_id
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
             and type(base.get("size_bytes")) is int and base["size_bytes"] > 0, "ROCKY_BASE_ARTIFACT_INVALID")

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
                 and type(package.get("size_bytes")) is int and package["size_bytes"] > 0,
                 "ROCKY_RPM_IDENTITY_INVALID", file_name)
        names.add(name)
    _require(recipe.get("requested_packages") == ["dbus-broker", "systemd", "systemd-udev"]
             and set(recipe["requested_packages"]) <= names, "ROCKY_REQUESTED_RPMS_MISSING")
    return recipe


# --------------------------------------------------------------------------- #
# Per-distro expectations
# --------------------------------------------------------------------------- #
@dataclass(frozen=True)
class DistroExpectation:
    """What the catalog promises about one pinned distro."""

    version_id: str
    # Where this release keeps the RPM database. Alma/Rocky 9 still use the legacy
    # path; Fedora 41+ and openSUSE Leap 16.1 keep it under /usr/lib/sysimage.
    rpmdb_paths: frozenset[str]
    # When set, ``os_release["ID"]`` must equal this instead of the lock ``distro_id``.
    os_release_id: str | None = None
    # Primary package manager entry recorded in ``required_entries``.
    required_pm_entry: str = "usr/bin/dnf"
    # When set, ``required_entries["usr/bin/dnf"]["resolved"]`` must equal it.
    dnf_target: str | None = None
    # When set, ``required_entries["usr/bin/zypper"]["resolved"]`` must equal it.
    zypper_target: str | None = None
    # When set, the lock's ``package_manager.id`` must equal it.
    package_manager_id: str | None = None
    # When set, a ``derivation`` block is validated by this recipe checker.
    derivation_check: Callable[[dict], dict] | None = None


DISTRO_EXPECTATIONS: dict[str, DistroExpectation] = {
    "almalinux": DistroExpectation(version_id="9.9", rpmdb_paths=frozenset(oci.RPMDB_ENTRY_PATHS)),
    "rocky": DistroExpectation(version_id="9.9", rpmdb_paths=frozenset(oci.RPMDB_ENTRY_PATHS),
                               derivation_check=rocky_derivation),
    "fedora": DistroExpectation(version_id="45", rpmdb_paths=frozenset({SYSIMAGE_RPMDB}),
                                dnf_target="/usr/bin/dnf5", package_manager_id="rpm-dnf5"),
    "opensuse": DistroExpectation(
        version_id="16.1",
        rpmdb_paths=frozenset({"usr/lib/sysimage/rpm/Packages.db", SYSIMAGE_RPMDB}),
        os_release_id="opensuse-leap",
        required_pm_entry="usr/bin/zypper",
        zypper_target="/usr/bin/zypper",
        package_manager_id="rpm-zypper",
    ),
}


def _check_invariants(inspection: dict, facts: dict, expected: dict, expectation: DistroExpectation) -> None:
    _require(facts["gzip_member_count"] == 1, "GZIP_MEMBER_COUNT_INVALID", str(facts["gzip_member_count"]))
    _require(inspection["whiteout_entry_count"] == 0, "WHITEOUT_ENTRY_LEAKED", str(inspection["whiteout_entry_count"]))
    _require(bool(re.fullmatch(r"[0-9a-f]{64}", facts["sha256"])), "ARTIFACT_DIGEST_INVALID")
    _require(expected.get("architecture") == "aarch64", "LOCK_ARCHITECTURE_INVALID")

    os_release = inspection["os_release"]
    expected_os_id = expectation.os_release_id or expected.get("distro_id")
    _require(os_release.get("ID") == expected_os_id, "OS_RELEASE_ID_MISMATCH")
    _require(os_release.get("VERSION_ID") == expectation.version_id, "OS_RELEASE_VERSION_MISMATCH",
             str(os_release.get("VERSION_ID")))
    _require(expected.get("version") == os_release.get("VERSION_ID"), "LOCK_VERSION_MISMATCH")

    _require(expectation.required_pm_entry in inspection["required_entries"],
             "REQUIRED_ENTRY_MISSING", expectation.required_pm_entry)
    _require("usr/bin/rpm" in inspection["required_entries"], "REQUIRED_ENTRY_MISSING", "usr/bin/rpm")
    for name, entry in inspection["required_entries"].items():
        _require(entry["present"], "REQUIRED_ENTRY_MISSING", name)
        _require(entry.get("terminal_type") in {"0", "\x00", "7"}, "REQUIRED_ENTRY_NOT_A_FILE", name)

    init = inspection["init_mode"]
    expectation_name = init.get("expectation")
    _require(expectation_name in {"systemd", "absent"}, "INIT_EXPECTATION_INVALID", str(expectation_name))
    if expectation_name == "systemd":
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
    _require(rpm_database.get("database_path") in expectation.rpmdb_paths, "RPMDB_PATH_INVALID",
             str(rpm_database.get("database_path")))
    _require(bool(inspection["repositories"]), "REPOSITORIES_MISSING")
    enabled = [repo["id"] for repo in inspection["repositories"] if repo["enabled"]]
    _require(expected.get("package_manager", {}).get("enabled_repository_ids") == enabled, "LOCK_ENABLED_REPOS_MISMATCH")
    _require(bool(re.fullmatch(r"[0-9a-f]{64}", rpm_database["nevra_manifest_sha256"])), "NEVRA_MANIFEST_INVALID")

    # The package manager the release actually ships: Fedora 41+ resolves the
    # compat ``/usr/bin/dnf`` name straight onto the dnf5 binary; openSUSE ships zypper.
    manager = inspection["package_manager_facts"]
    if expectation.dnf_target is not None:
        resolved = inspection["required_entries"]["usr/bin/dnf"].get("resolved")
        _require(resolved == expectation.dnf_target, "PACKAGE_MANAGER_BINARY_MISMATCH", str(resolved))
        _require(manager["dnf5_is_default"] is True, "PACKAGE_MANAGER_DNF5_NOT_DEFAULT")
    if expectation.zypper_target is not None:
        resolved = inspection["required_entries"]["usr/bin/zypper"].get("resolved")
        _require(resolved == expectation.zypper_target, "PACKAGE_MANAGER_BINARY_MISMATCH", str(resolved))
        _require(manager.get("zypper_is_default") is True, "PACKAGE_MANAGER_ZYPPER_NOT_DEFAULT")
    if expectation.package_manager_id is not None:
        declared_manager = expected.get("package_manager") or {}
        _require(declared_manager.get("id") == expectation.package_manager_id, "PACKAGE_MANAGER_ID_MISMATCH",
                 str(declared_manager.get("id")))
        if expectation.zypper_target is not None:
            pm_binary = (manager.get("zypper_resolved_to") or "").rsplit("/", 1)[-1]
        else:
            pm_binary = (manager["dnf_resolved_to"] or "").rsplit("/", 1)[-1]
        _require(declared_manager.get("command") == pm_binary, "PACKAGE_MANAGER_COMMAND_MISMATCH",
                 str(declared_manager.get("command")))

    # A lock that declares a distro policy pins the SELinux readiness of the tree.
    if "distro_policy" in expected:
        declared_policy = expected["distro_policy"]
        _require(isinstance(declared_policy, dict), "DISTRO_POLICY_MISMATCH", "distro_policy")
        recomputed = oci.distro_policy_facts(inspection)
        _require(declared_policy == recomputed, "DISTRO_POLICY_MISMATCH",
                 _first_difference(declared_policy, recomputed))


def verify(rootfs: Path, lock_path: Path) -> dict:
    expected = json.loads(lock_path.read_text(encoding="utf-8"))
    schema_version = expected.get("schema_version")
    _require(type(schema_version) is int and schema_version in SUPPORTED_SCHEMA_VERSIONS,
             "INSPECTION_SCHEMA_UNKNOWN", str(schema_version))
    distro_id = expected.get("distro_id")
    expectation = DISTRO_EXPECTATIONS.get(distro_id) if isinstance(distro_id, str) else None
    _require(expectation is not None, "LOCK_DISTRO_ID_INVALID", str(distro_id))

    absolute = next((text for text in _walk_strings(expected) if ABSOLUTE_PATH.match(text)), None)
    _require(absolute is None, "LOCK_ABSOLUTE_PATH_PRESENT", absolute or "")
    _require(not lock_path.name.startswith("."), "LOCK_PATH_INVALID")

    inspection = oci.inspect_rootfs(rootfs)
    facts = oci.artifact_facts(rootfs, inspection)
    _require(expected.get("artifact") == facts, "LOCK_ARTIFACT_MISMATCH", facts["sha256"])
    _verify_inspection(expected.get("rootfs_inspection"), inspection, schema_version, expectation)
    _check_source(expected.get("source") or {})
    _check_invariants(inspection, facts, expected, expectation)
    if "derivation" in expected:
        _require(expectation.derivation_check is not None, "LOCK_DERIVATION_UNSUPPORTED", str(distro_id))
        recipe = expectation.derivation_check(expected)
        installed = set(inspection["rpm_database"]["packages"])
        _require(all(rpm["nevra"] in installed for rpm in recipe["resolved_packages"]), "ROCKY_DERIVATION_RPM_MISSING")
        _require(inspection["init_mode"]["present"], "INIT_MISSING", "/sbin/init")

    return {
        "schema_version": schema_version,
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
        "selinux_policy": inspection["selinux_policy"],
        "package_manager_facts": inspection["package_manager_facts"],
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
        f"  schema_version={summary['schema_version']}",
        f"  sha256={artifact['sha256']} size_bytes={artifact['size_bytes']}",
        f"  entries={artifact['entry_count']} tar_payload_bytes={artifact['tar_payload_bytes']} "
        f"gzip_members={artifact['gzip_member_count']} file_payload_bytes={artifact['file_payload_bytes']}",
        f"  packages={summary['package_count']} arch={summary['architecture_counts']} "
        f"signed={summary['signed_package_count']} unsigned={summary['unsigned_package_count']}",
        f"  signature_key_ids={summary['signature_key_ids']}",
        f"  repositories={summary['repositories']}",
        f"  os_release={summary['os_release']}",
        f"  selinux={summary['selinux']} selinux_label_count={summary['selinux_label_count']}",
        (
            f"  zypper_resolved_to={summary['package_manager_facts']['zypper_resolved_to']} "
            f"zypper_is_default={summary['package_manager_facts']['zypper_is_default']}"
            if summary["package_manager_facts"].get("zypper_is_default")
            else f"  dnf_resolved_to={summary['package_manager_facts']['dnf_resolved_to']} "
            f"dnf5_is_default={summary['package_manager_facts']['dnf5_is_default']}"
        ),
        f"  selinux_policy store_present={summary['selinux_policy']['policy_store_present']} "
        f"labels={summary['selinux_policy']['label_count']} "
        f"granularity={summary['selinux_policy']['labeling_granularity']}",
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
