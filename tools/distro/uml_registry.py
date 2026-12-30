# SPDX-License-Identifier: GPL-3.0-or-later
"""Shared, offline metadata gate for trial preparation, preflight and log verification."""
import json
from pathlib import Path
import re

import verify_rpm_rootfs_pin as rpm
from nixos import verify_generation as nixos
from uml_rootfs_lint import LAYOUTS
from uml_source_probe import checked_url

HERE = Path(__file__).resolve().parent
LOCK = HERE / "uml-trials-v1.json"

# Explicit per-distribution authorities. Do not infer mirrors from Location.
HOSTS = {
    "ubuntu26": ("cloud-images.ubuntu.com",),
    "void": ("repo-default.voidlinux.org",),
    "chimera": ("repo.chimera-linux.org",),
    "gentoo": ("distfiles.gentoo.org",),
    "nixos": ("images.linuxcontainers.org", "sgp1mirror01.do.images.linuxcontainers.org"),
    "rocky": ("dl.rockylinux.org",),
    "fedora": ("dl.fedoraproject.org",),
    "opensuse": ("download.opensuse.org",),
}

# Match the architecture, variant and container format expected by the reader.
TRIAL_PATHS = {
    "ubuntu26": r"/releases/26\.04/release/ubuntu-26\.04-server-cloudimg-arm64-root\.tar\.xz",
    "void": r"/live/20250202/void-aarch64-musl-ROOTFS-20250202\.tar\.xz",
    "chimera": r"/live/([0-9]{8})/chimera-linux-aarch64-ROOTFS-\1-full\.tar\.gz",
    "gentoo": r"/releases/arm64/autobuilds/([0-9]{8}T[0-9]{6}Z)/stage3-arm64-systemd-\1\.tar\.xz",
    "nixos": r"/images/nixos/26\.11/arm64/default/[0-9]{8}_[0-9]{2}%3A[0-9]{2}/rootfs\.squashfs",
}


def check_pin(size, sha):
    if (type(size) is not int or not 0 < size <= 3 * 1024**3
            or not isinstance(sha, str) or not re.fullmatch("[a-f0-9]{64}", sha) or sha == "0" * 64):
        raise ValueError("Invalid length or SHA-256")


def sources(name, spec):
    """Yield only pinned URLs. Source archives and derived rootfs are separate objects."""
    if "lock" in spec:
        lock = read_lock(HERE / spec["lock"])
        source = lock["source"]
        if name == "fedora":
            base = "https://dl.fedoraproject.org/pub/fedora/linux/releases/45/Container/aarch64/images/"
            if (source.get("archive_url") != base + "Fedora-WSL-Base-45-1.4.aarch64.wsl"
                    or source.get("checksum_url") != base + "Fedora-Container-45-1.4-aarch64-CHECKSUM"
                    or source["release_signing"]["primary_fingerprint"] != "4F50A6114CD5C6976A7F1179655A4B02F577861E"):
                raise ValueError("Unexpected Fedora release or signing authority")
        if name == "opensuse":
            base = "https://download.opensuse.org/distribution/leap/16.1/"
            stem = "opensuse-leap-image.aarch64-1.0.0-networkd-Build3.29"
            build = base + "appliances/" + stem
            signing = source["release_signing"]
            if (source.get("reference") != stem + ".tar.xz"
                    or source.get("archive_url") != build + ".tar.xz"
                    or source.get("checksum_url") != build + ".tar.xz.sha256"
                    or source.get("signature_url") != build + ".tar.xz.sha256.asc"
                    or source.get("sbom_url") != build + ".cdx.json"
                    or source.get("release_key_url") != base + "repo/oss/repodata/repomd.xml.key"
                    or signing.get("format") != "detached"
                    or signing.get("primary_fingerprint") != "AD485664E901B867051AB15F35A2F86E29B700A4"):
                raise ValueError("Unexpected openSUSE release or signing authority")
            for digest in (source.get("sbom_sha256"), signing.get("checksum_sha256"),
                           signing.get("signature_sha256"), signing.get("release_key_sha256")):
                if not isinstance(digest, str) or not re.fullmatch("[a-f0-9]{64}", digest) or digest == "0" * 64:
                    raise ValueError("Missing openSUSE provenance digest")
        if "archive_url" in source:
            yield ("derivation_input", source["archive_url"], source["archive_size_bytes"],
                   source["release_signing"]["archive_sha256"])
        return
    yield "trial", spec["url"], spec["size"], spec["sha256"]
    if name == "ubuntu26":
        cloud = read_lock(HERE / "ubuntu-26.04.1-uml-arm64-rootfs.lock.json")["upstream_cloudimg"]
        if (cloud["size_bytes"], cloud["sha256"], cloud["trust_fingerprint"]) != (
                spec["size"], spec["sha256"], spec["trust"]):
            raise ValueError("Ubuntu dated image disagrees with trial registry")
        yield "dated", cloud["url"], cloud["size_bytes"], cloud["sha256"]


def lint(profiles):
    if profiles.keys() != LAYOUTS.keys():
        raise ValueError("Every trial needs a reviewed rootfs layout")
    for name, spec in profiles.items():
        layout = LAYOUTS[name]
        if ((spec["os"], spec["init"]) != (layout.os_id, layout.init)
                or not isinstance(spec["display"], str) or not spec["display"].strip()):
            raise ValueError(f"Unexpected identity or init for {name}")
        check_pin(spec["size"], spec["sha256"])
        if name in ("fedora", "rocky", "opensuse", "almalinux"):
            lock = read_lock(HERE / spec["lock"])
            rpm._check_source(lock["source"])
            if name == "rocky":
                rpm.rocky_derivation(lock)
            if (lock["distro_id"] != name or lock["architecture"] != "aarch64"
                    or lock["version"] != layout.version
                    or lock["source"]["kind"] != {"almalinux": "registry", "rocky": "oci-archive"}.get(name, "rootfs-tar")
                    or (lock["artifact"]["size_bytes"], lock["artifact"]["sha256"]) != (spec["size"], spec["sha256"])):
                raise ValueError(f"Unexpected derivation lock for {name}")
        else:
            fields = {"url", "verification", "trust", "os", "init", "size", "sha256", "display"}
            if (spec.keys() != fields or not isinstance(spec["verification"], str)
                    or not spec["verification"].strip() or not isinstance(spec["trust"], str)):
                raise ValueError(f"Missing or unexpected source metadata for {name}")
            if name in ("void", "chimera"):
                key = checked_url(spec["trust"], ("raw.githubusercontent.com",))
                prefix = "/void-linux/void-packages/" if name == "void" else "/chimera-linux/cports/"
                if not key.path.startswith(prefix) or not key.path.endswith(".pub"):
                    raise ValueError("Unexpected release key")
            elif not re.fullmatch("[0-9A-F]{40}", spec["trust"]):
                raise ValueError("Invalid signer fingerprint")
        for tier, url, size, digest in sources(name, spec):
            check_pin(size, digest)
            path = checked_url(url, HOSTS[name][:1]).path
            if tier == "trial" and not re.fullmatch(TRIAL_PATHS[name], path):
                raise ValueError(f"Unexpected source path for {name}")
            if tier == "derivation_input" and path.rsplit("/", 1)[-1] != lock["source"]["reference"]:
                raise ValueError("Archive reference mismatch")
            if tier == "dated" and not re.fullmatch(
                    r"/releases/resolute/release-[0-9]{8}/ubuntu-26\.04-server-cloudimg-arm64-root\.tar\.xz", path):
                raise ValueError("Unexpected dated Ubuntu path")
    nixos.verify_root_lock()


def read_lock(path):
    def unique(pairs):
        obj = dict(pairs)
        if len(obj) != len(pairs):
            raise ValueError(f"Duplicate field in {path.name}")
        return obj
    return json.loads(path.read_text("utf8"), object_pairs_hook=unique)


def profiles():
    data = read_lock(LOCK)
    if (type(data["format"]) is not int or
            (data["format"], data["arch"], data["engine"]) != (1, "aarch64", "full-smp-arm64")):
        raise ValueError("Incompatible UML trial registry")
    result = data["profiles"]
    # Reuse the signed-source derivation locks for existing QA distributions.
    # A derived tarball and its upstream archive have different digests.
    for key, name in (
        ("fedora", "fedora-45"), ("almalinux", "almalinux-9.9"),
        ("rocky", "rocky-9.9"), ("opensuse", "opensuse-leap-16.1"),
    ):
        lock = HERE / (name + "-uml-arm64-rootfs.lock.json")
        base = read_lock(lock)
        if key in result or base["architecture"] != "aarch64" or base["distro_id"] != key:
            raise ValueError("Mismatched inherited trial profile")
        root = base["artifact"]
        result[key] = dict(os="opensuse-leap" if key == "opensuse" else key,
                           init="systemd", sha256=root["sha256"], size=root["size_bytes"],
                           display=name, lock=lock.name)
    lint(result)
    return result
