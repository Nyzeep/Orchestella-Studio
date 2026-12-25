#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare a disposable ARM64 root for tools/device-validation/run_uml_trial.py.

Linux or WSL with GNU tar, libarchive, squashfs-tools, e2fsprogs and a static
aarch64-linux-gnu-gcc toolchain. Input is an explicitly supplied, locked image.
The host never executes programs from the image and does not mount it.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess as sp
import tempfile

HERE = Path(__file__).resolve().parent
LOCK = HERE / "uml-trials-v1.json"
MiB = 1024 * 1024


def sha(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def profiles():
    data = json.loads(LOCK.read_text("utf8"))
    if (data["format"], data["arch"], data["engine"]) != (1, "aarch64", "full-smp-arm64"):
        raise ValueError("Incompatible UML trial registry")
    result = data["profiles"]
    # Reuse the signed-source derivation locks for existing QA distributions.
    # A derived tarball and its upstream archive have different digests.
    for key, name in (
        ("fedora", "fedora-45"), ("almalinux", "almalinux-9.9"),
        ("rocky", "rocky-9.9"), ("opensuse", "opensuse-leap-16.1"),
    ):
        lock = HERE / (name + "-uml-arm64-rootfs.lock.json")
        base = json.loads(lock.read_text("utf8"))
        if key in result or base["architecture"] != "aarch64" or base["distro_id"] != key:
            raise ValueError("Mismatched inherited trial profile")
        root = base["artifact"]
        result[key] = dict(os="opensuse-leap" if key == "opensuse" else key,
                           init="systemd", sha256=root["sha256"], size=root["size_bytes"],
                           display=name, lock=lock.name)
    return result


def check_source(file, spec):
    if (file.is_symlink() or not file.is_file() or file.stat().st_size != spec["size"]
            or sha(file) != spec["sha256"]):
        raise ValueError("The input is not the pinned root filesystem")


def inside(root, relative):
    """Reject redirects from an unpacked root into the host."""
    if Path(relative).anchor:
        raise ValueError("Absolute guest path")
    path = root
    for part in Path(relative).parts:
        if part in ("..", "/"):
            raise ValueError("Invalid guest path")
        path /= part
        if path.is_symlink():
            raise ValueError("Unexpected symlink in guest path")
    return path


def install_file(root, name, data, mode=0o644):
    dest = inside(root, name)
    dest.parent.mkdir(parents=True, exist_ok=True)
    with dest.open("x", encoding="utf8", newline="\n") as out:
        out.write(data)
    dest.chmod(mode)


def commands(root, name):
    if name != "nixos":
        return "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "/etc/os-release"
    # Nix store links are absolute guest paths and must not resolve on the host.
    init = str((root / "sbin/init").readlink())
    if not re.fullmatch(r"/nix/store/[a-z0-9]{32}-nixos-system-[\w.-]+/init", init):
        raise ValueError("Unexpected NixOS init link")
    base = init.rsplit("/", 1)[0]
    return base + "/sw/bin:/run/current-system/sw/bin:/bin", base + "/etc/os-release"


def prepare_service(root, spec):
    manager = spec["init"]
    if manager == "systemd":
        install_file(root, "etc/systemd/system/oe-trial.service", """[Unit]
Description=Orchestella offline userspace check
DefaultDependencies=no
After=systemd-remount-fs.service
SuccessAction=poweroff
FailureAction=poweroff
[Service]
Type=oneshot
ExecStart=/oe-trial
StandardOutput=journal+console
TimeoutStartSec=90
""")
    elif manager == "runit":
        install_file(root, "etc/runit/runsvdir/default/oe-trial/run",
                     "#!/bin/sh\nexec /oe-trial\n", 0o755)
    elif manager == "dinit":
        install_file(root, "etc/dinit.d/oe-trial", "type = scripted\ndepends-on: early-root-rw.target\ncommand = /oe-trial\n")
        link = inside(root, "etc/dinit.d/boot.d/oe-trial")
        link.parent.mkdir(parents=True, exist_ok=True)
        link.symlink_to("../oe-trial")
    else:
        raise ValueError("No native trial service for this init system")


def build(name, source, dest):
    spec = profiles()[name]
    check_source(source, spec)
    dest.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        temp = Path(tmp)
        root = temp / "root"
        if name == "nixos":
            sp.run(["unsquashfs", "-processors", "2", "-no-progress", "-d", root, source], check=True)
        else:
            root.mkdir()
            sp.run(["bsdtar", "--numeric-owner", "-xpf", source, "-C", root], check=True)
        for folder in ("dev/pts", "proc", "sys/fs/cgroup", "run", "root"):
            inside(root, folder).mkdir(parents=True, exist_ok=True)
        search, release = commands(root, name)
        exe = inside(root, "oe-trial")
        if exe.exists():
            raise ValueError("Unexpected probe in base image")
        sp.run(["aarch64-linux-gnu-gcc", "-static", "-O2", "-s", "-std=gnu11",
                "-Wall", "-Wextra", "-Werror", '-DOS_ID="' + spec["os"] + '"',
                '-DINIT_NAME="' + spec["init"] + '"', '-DTRIAL_PATH="' + search + '"',
                '-DRELEASE_FILE="' + release + '"', HERE / "uml_trial_init.c", "-o", exe], check=True)
        prepare_service(root, spec)
        size = {"void": 768, "chimera": 1280}.get(name, 2304) * MiB
        disk = temp / "root.ext4"
        with disk.open("xb") as f:
            f.truncate(size)
        sp.run(["mke2fs", "-q", "-t", "ext4", "-b", "4096", "-m", "0",
                "-E", "lazy_itable_init=0,lazy_journal_init=0", "-d", root, disk], check=True)
        sp.run(["e2fsck", "-fn", disk], check=True)
        packed = dest / "root.ext4.gz"
        with packed.open("xb") as wr:
            sp.run(["gzip", "-1nc", disk], stdout=wr, check=True)
        record = {"profile": name, "input": spec["sha256"], "size": size,
                  "image": sha(disk), "gzip": sha(packed), "probe": sha(HERE / "uml_trial_init.c")}
        (dest / "trial.json").write_text(json.dumps(record, indent=2) + "\n", encoding="utf8")
        print("UML_TRIAL_PREPARED", name, packed.stat().st_size)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=profiles())
    parser.add_argument("source", type=Path)
    parser.add_argument("dest", type=Path)
    args = parser.parse_args()
    build(args.profile, args.source, args.dest)
