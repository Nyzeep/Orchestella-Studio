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
from urllib.parse import unquote

HERE = Path(__file__).resolve().parent
LOCK = HERE / "uml-trials-v1.json"
MiB = 1024 * 1024
NIXOS_FILES = {"init.sh": "oe-nixos-init", "guest.sh": "oe-nixos/guest.sh",
               "system.nix": "oe-nixos/system.nix", "oe-trial.service": "oe-nixos/oe-trial.service"}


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


def nixos_inputs():
    return {**{name: sha(HERE / "nixos" / name) for name in NIXOS_FILES},
            "identity": sha(HERE / "uml_trial_identity.sh")}


VOID_CHECK = HERE.parent / "device-validation/w0211_distro_guest.sh"


def recovery_inputs():
    import build_void_agent as agent
    if agent.SOURCE.is_symlink() or sha(agent.SOURCE) != agent.SOURCE_SHA256:
        raise ValueError("Void agent source lock changed")
    files = (VOID_CHECK, HERE / "uml_trial_identity.sh", HERE / "void/recovery.sh",
             HERE / "void/loopback.c", HERE / "void/xbps.sha256")
    return dict({f.name: sha(f) for f in files},
                agent=agent.AGENT_SHA256, agent_source=agent.SOURCE_SHA256)


def void_transaction():
    check = VOID_CHECK.read_text("utf8")
    start = check.index("install_void_tree() {")
    return check[start:check.index("\n}", start) + 2]


def copy_checked(source, target, digest, size=None):
    if source.is_symlink() or not source.is_file():
        raise ValueError("Expected a regular fixture file")
    data = source.read_bytes()
    if (size is not None and len(data) != size) or hashlib.sha256(data).hexdigest() != digest:
        raise ValueError("Invalid Void fixture: " + source.name)
    with target.open("xb") as output:
        output.write(data)


def prepare_void_recovery(root, repo, agent):
    inputs = recovery_inputs()
    dest = inside(root, "oe-void")
    dest.mkdir()
    copy_checked(agent, dest / "agent", inputs["agent"], 663560)
    (dest / "agent").chmod(0o755)
    (dest / "repo").mkdir()
    for line in (HERE / "void/xbps.sha256").read_text().splitlines():
        digest, name = line.split()
        if not re.fullmatch(r"[a-z0-9][a-z0-9._+-]+", name):
            raise ValueError("Invalid XBPS fixture name")
        copy_checked(repo / name, dest / "repo" / name, digest)
    sp.run(["aarch64-linux-gnu-gcc", "-static", "-Os", "-s", "-Wall", "-Wextra", "-Werror",
            HERE / "void/loopback.c", "-o", dest / "server"], check=True)
    # Exercise the same self-update approval, download and install steps as W0211.
    install_file(root, "oe-void/transaction", 'set -eu\nallow_xbps=$1\nadmin() { "$@"; }\n'
                 + void_transaction() + "\ninstall_void_tree\n")
    install_file(root, "etc/xbps.d/00-repository-main.conf", "repository=http://127.0.0.1:19223\n")
    install_file(root, "etc/runit/shutdown.d/00-oe-trial.sh",
                 "cat /proc/sys/kernel/random/boot_id > /oe-void/stopped\n")
    install_file(root, "etc/runit/runsvdir/default/oe-trial/run",
                 (HERE / "void/recovery.sh").read_text("utf8"), 0o755)
    return inputs


def verify_nixos(source, spec, index, signature, keyring):
    """Authenticate the signed catalog entry and the detached image separately."""
    if not all((index, signature, keyring)):
        raise ValueError("NixOS requires --index, --signature and --keyring")
    with tempfile.TemporaryDirectory() as home:
        gpg = ["gpgv", "--homedir", home, "--keyring", keyring.resolve(), "--status-fd", "1"]
        for files in (["--output", str(Path(home) / "index"), index], [signature, source]):
            status = sp.check_output([*gpg, *files], text=True)
            signers = [line.split()[2] for line in status.splitlines()
                       if line.startswith("[GNUPG:] VALIDSIG ")]
            if signers != [spec["trust"]]:
                raise ValueError("Unexpected Linux Containers signing key")
        catalog = json.loads((Path(home) / "index").read_bytes())
    rows = [item for product in catalog["products"].values()
            for version in product["versions"].values() for item in version["items"].values()
            if item.get("sha256") == spec["sha256"]]
    if (len(rows) != 1 or rows[0]["size"] != spec["size"]
            or "https://images.linuxcontainers.org/" + rows[0]["path"] != unquote(spec["url"])):
        raise ValueError("Signed NixOS catalog does not match the trial registry")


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
    if spec["os"] == "nixos":
        # Activation owns /etc/systemd/system. Install the QA unit on tmpfs at boot.
        for name, dest in NIXOS_FILES.items():
            install_file(root, dest, (HERE / "nixos" / name).read_text("utf8"),
                         0o755 if name.endswith(".sh") else 0o644)
        inside(root, "oe-nixos").chmod(0o755)
    elif manager == "systemd":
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


def build(name, source, dest, *, index=None, signature=None, keyring=None,
          void_repo=None, void_agent=None):
    spec = profiles()[name]
    check_source(source, spec)
    if void_repo or void_agent:
        if name != "void" or not (void_repo and void_agent):
            raise ValueError("Void recovery requires both --void-repo and --void-agent")
        from verify_uml_qa_seeds import verify_void
        verify_void(source.parent)
    if name == "nixos":
        verify_nixos(source, spec, index, signature, keyring)
    dest.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=dest) as tmp:
        temp = Path(tmp)
        root = temp / "root"
        if name == "nixos":
            sp.run(["unsquashfs", "-processors", "2", "-no-progress", "-d", root, source], check=True)
        else:
            root.mkdir()
            tar = ["tar", "--numeric-owner", "-xJpf"] if name == "void" else ["bsdtar", "--numeric-owner", "-xpf"]
            sp.run([*tar, source, "-C", root], check=True)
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
        if name == "nixos" or void_repo:
            install_file(root, "oe-identity", (HERE / "uml_trial_identity.sh").read_text("utf8"))
        if void_repo:
            recovery = prepare_void_recovery(root, void_repo, void_agent)
        else:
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
        if name == "nixos":
            record["nixos"] = nixos_inputs()
            record["signer"] = spec["trust"]
        if void_repo:
            record["void_recovery"] = recovery
        (dest / "trial.json").write_text(json.dumps(record, indent=2) + "\n", encoding="utf8")
        print("UML_TRIAL_PREPARED", name, packed.stat().st_size)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=profiles())
    parser.add_argument("source", type=Path)
    parser.add_argument("dest", type=Path)
    parser.add_argument("--index", type=Path, help="Linux Containers signed images.sjson")
    parser.add_argument("--signature", type=Path, help="rootfs.squashfs.asc")
    parser.add_argument("--keyring", type=Path, help="Linux Containers public keyring")
    parser.add_argument("--void-repo", type=Path, help="Pinned signed XBPS repository fixture")
    parser.add_argument("--void-agent", type=Path, help="Rebuilt isolated runit agent")
    args = parser.parse_args()
    build(args.profile, args.source, args.dest, index=args.index,
          signature=args.signature, keyring=args.keyring, void_repo=args.void_repo, void_agent=args.void_agent)
