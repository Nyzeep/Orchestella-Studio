#!/usr/bin/env python3
"""Build and verify the two additional v0.7.0 source archives offline."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tarfile
import zipfile

import check_guest_agent_runtime as guest
import rebuild_guest_initramfs as cpio

ROOT = Path(__file__).resolve().parents[2]
GUEST = "Guest-initramfs-corresponding-source.tar.gz"
QEMU = "QEMU-engine-corresponding-source.tar"
ENGINE = "qemu-11.1.1-engine-and-static-deps"
INIT = "historical-guest-agent-and-initramfs"
NAMES = {INIT: GUEST, ENGINE: QEMU}
QEMU_PIN = "6c6c02f88cd8078db2c991263544e319f0c6de7ec4431f679cd51ffa89b9022f"
ASSETS = "app/src/main/assets/"
QDIR = "tools/qemu-android/"
DEPS = "inputs/qemu-android-deps-20260924/"
# Ubuntu source descriptors from archive.ubuntu.com, plus the base compiler
# from signed noble-updates main Sources at snapshot 20251017T000000Z.
DSC = {
    "binutils_2.42-4ubuntu2.11": "353f6b47a29fe41d7c7c0bca64953173e958d428f5e78b22ee54793b7927006c",
    "cross-toolchain-base_68ubuntu5": "f58e282297625b3dd0f0e2af3f15aef5fae1096a15b2508210f61066e7c5aef4",
    "gcc-13-cross_14ubuntu4.4": "090afb3b3e7619dc297a23811b92d6cee4f6ab674ada12431710f825909f223a",
    "gcc-13_13.3.0-6ubuntu2~24.04.1": "86b4012c312ac13e3e092877719a62a5b5dbab082ae7e9680780a25c6a13ddc6",
    "glibc_2.39-0ubuntu8": "af44b50b4aba75916f920337523d89698c465fafb720268bb87b2555000bea7a",
    "gcc-13-cross_14ubuntu4.3": "f80f893ba3d1706910279ebf9be0b525d0f4283143ff64a80f17bdba2d119baf",
    "gcc-13_13.3.0-6ubuntu2~24.04": "6e5adac98297d6c684fd4e41b0acf2a2a18129e5e6cd326d5e04d82ed8c01f1b",
}


def locked(data, expected, name):
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("wrong SHA-256: " + name)
    return data


def tracked(path, revision="HEAD"):
    return subprocess.check_output(["git", "show", revision + ":" + path], cwd=ROOT)


def read_lock(path):
    return dict(line.split("=", 1) for line in (ROOT / path).read_text(encoding="utf-8").splitlines()
                if "=" in line and not line.startswith("#"))


def qemu_inputs():
    lock = read_lock(QDIR + "qemu-jni.lock")
    pins = {"inputs/qemu-11.1.1.tar.xz": lock["qemu_archive_sha256"]}
    for name in ("glib", "pixman", "zlib", "pcre2", "libffi", "libiconv"):
        filename = lock[name + "_source_url"].rsplit("/", 1)[1]
        pins[DEPS + filename] = lock[name + "_source_sha256"]
    for name in ("dtc", "proxy_libintl"):
        filename = Path(lock[name + "_vendored_path"]).name
        pins[DEPS + filename] = lock[name + "_git_archive_sha256"]
    for name in ("android_shim_source", "android_shim_header"):
        pins[lock[name + "_path"]] = lock[name + "_sha256"]
    return pins


def engine_files(cache):
    files = {}
    for path, sha in qemu_inputs().items():
        filename = Path(path).name
        if path.startswith(QDIR):
            data = tracked(path)
        elif filename.endswith(".tar"):
            data = tracked(QDIR + "vendor/" + filename)
        else:
            data = (cache / filename).read_bytes()
        files[path] = locked(data, sha, path)
    for path in ("LICENSE", ".github/workflows/qemu-android.yml", QDIR + "qemu-jni.lock",
                 QDIR + "ci/build-in-container.sh", QDIR + "gpl/LICENSE.GPL-2.0",
                 QDIR + "scripts/fetch-ci-inputs.sh", QDIR + "scripts/verify-qemu-jni-lock.sh",
                 ASSETS + "NOTICE.QEMU", ASSETS + "QEMU-BUILD-INPUTS", ASSETS + "QEMU-GPL-SOURCES.md"):
        files[path] = tracked(path)
    files["BUILD.md"] = b"""# QEMU 11.1.1 for arm64-v8a

Run sha256sum -c SHA256SUMS from the archive root. The upstream archives in
inputs/ include all eight dependencies. The original QEMU tarball contains an
absolute edk2 X11IncludeHack link. Exclude it as in the included workflow.

Use the builder_image and Android NDK archive in tools/qemu-android/qemu-jni.lock.
Verify the NDK archive digest before unpacking. Follow the build stages of
.github/workflows/qemu-android.yml with this directory as /workspace, its
inputs/ as /inputs, the extracted NDK as /ndk/android-ndk-r28c, the extracted
QEMU source as /qemu-src-ro/qemu-11.1.1 and a fresh writable /io. In the
disposable pinned container run

    bash /workspace/tools/qemu-android/ci/build-in-container.sh all

The script is the checked-in equivalent of the historical build entrypoint.
It builds dependencies, the Android shim and the aarch64-softmmu target.
Compare qemu-system-aarch64 to qemu_system_aarch64_sha256 in the included
QEMU-BUILD-INPUTS. The APK entry uses the name libdroidlayer_qemu.so.
The guest kernel and initramfs have separate source archives.
"""
    return files


def ubuntu_inputs(cache, pin):
    for name, version in pin["source_packages"].items():
        if name + "_" + version not in DSC:
            raise ValueError("missing Ubuntu source descriptor for " + name)
    files = {}
    for stem, expected in DSC.items():
        folder = cache / "snapshot" if stem.endswith(("14ubuntu4.3", "~24.04")) else cache
        desc = stem + ".dsc"
        data = locked((folder / desc).read_bytes(), expected, desc)
        files["ubuntu/" + desc] = data
        checks = data.decode().split("Checksums-Sha256:\n", 1)[1].split("\nFiles:", 1)[0]
        for row in checks.strip().splitlines():
            sha, size, name = row.split()
            if Path(name).name != name or not re.fullmatch(r"[0-9a-f]{64}", sha):
                raise ValueError("invalid source descriptor " + desc)
            path = folder / name if (folder / name).is_file() else cache / name
            if path.stat().st_size != int(size):
                raise ValueError("wrong source size: " + name)
            files["ubuntu/" + name] = locked(path.read_bytes(), sha, name)
    return files


def guest_files(cache, runtime, evidence, pin):
    files = ubuntu_inputs(cache, pin)
    files["guest-agent.c"] = locked(tracked(pin["source_path"], pin["source_commit"]),
                                    pin["source_sha256"], "agent source")
    files["guest-agent.o"] = locked((cache / "repro/guest-agent.o").read_bytes(),
                                    pin["relink_object_sha256"], "agent object")
    receipt = "guest-agent-runtime-update.json"
    files[receipt] = locked((evidence / receipt).read_bytes(), pin["replay_receipt_sha256"], receipt)
    blob = locked((runtime / "resources/initramfs.cpio.gz").read_bytes(),
                  pin["initramfs_sha256"], "initramfs")
    layout, sources, programs = cpio.unpack(blob)
    if set(programs) != {"bin/busybox", "sbin/mkfs.ext4", pin["path"]}:
        raise ValueError("unexpected initramfs program set")
    files.update(sources)
    files["layout.json"] = json.dumps(layout, indent=2, sort_keys=True).encode() + b"\n"
    for name, path in (("guest-agent", pin["path"]), ("relink", pin["path"]),
                       ("busybox", "bin/busybox"), ("mkfs.ext4", "sbin/mkfs.ext4")):
        if (cache / "repro" / name).read_bytes() != programs[path]:
            raise ValueError("rebuild mismatch: " + name)
    if (cache / "repro/mke2fs.conf").read_bytes() != files["root/etc/mke2fs.conf"]:
        raise ValueError("different filesystem configuration")
    lock = read_lock("guest-assets/inputs/inputs.lock")
    for key in ("BUSYBOX", "MUSL", "E2FSPROGS"):
        name = lock[key + "_URL"].rsplit("/", 1)[1]
        path = cache / name if key == "E2FSPROGS" else runtime / "upstream" / name
        files["upstream/" + name] = locked(path.read_bytes(), lock[key + "_SHA256"], name)
    for path in ("LICENSE", "guest-assets/inputs/inputs.lock", "guest-assets/build.sh",
                 "guest-assets/ci/install-builder-dependencies.sh", "guest-assets/scripts/common.sh",
                 "guest-assets/scripts/repack-guest-agent.py", "guest-assets/GPL-SOURCES.md",
                 ASSETS + "NOTICE.GUEST-RUNTIME", ASSETS + "LICENSE.GPL-2.0",
                 ASSETS + "licenses/BusyBox-bzip2-LICENSE.txt"):
        files[path] = tracked(path)
    for name, sha in pin["license_files"].items():
        files["licenses/" + name] = locked(tracked(ASSETS + "licenses/" + name), sha, name)
    for name in ("base-gcc", "gcc-13-aarch64-linux-gnu", "libgcc-13-dev-arm64-cross",
                 "binutils-aarch64-linux-gnu", "libc6-arm64-cross", "libc6-dev-arm64-cross"):
        files["copyright/" + name] = (cache / "repro/copyright" / name).read_bytes()
    files["rebuild_guest_initramfs.py"] = Path(cpio.__file__).read_bytes().replace(b"\r\n", b"\n")
    files["BUILD.md"] = b"""# Historical guest runtime for Orchestella Studio 0.7.0

Run sha256sum -c SHA256SUMS. Source revision, build pins and runtime licenses
are in app/src/main/assets/NOTICE.GUEST-RUNTIME. Each Ubuntu .dsc in ubuntu/
can be unpacked with dpkg-source -x from that directory. The base and agent
use different cross compiler revisions.

## Base

Extract the companion QEMU-kernel-corresponding-source.tar on Linux. Use its
Linux 7.2.3 tarball and wrapper with the guest-assets tree and pinned builder
in guest-assets/inputs/inputs.lock. Use the disposable Ubuntu builder with
snapshot 20251017T000000Z and GCC 13.3.0-6ubuntu2~24.04cross1 (gcc-13-cross
14ubuntu4.3). Copy the three upstream/ archives into the download cache with
the kernel tarball. Follow the companion kernel build instructions, using
the matching guest-assets/build.sh supplied here for the musl, BusyBox and
e2fsprogs stages. Keep its work directory. Only bin/busybox, sbin/mkfs.ext4
and etc/mke2fs.conf from the initramfs staging tree are needed. The exact
installed scripts and configuration are under root/. layout.json describes
the original cpio metadata, links and ordering. The separate APK guest_init
resource comes from the release checkout, not this initial archive.

## Agent and assembly

Use Ubuntu 24.04 arm64 cross glibc 2.39-0ubuntu8cross1, GCC
13.3.0-6ubuntu2~24.04.1cross1 and binutils 2.42-4ubuntu2.11.
From this source directory, set BASE to the base staging directory ending
in /initramfs. Compile, relink and repack using Python 3.12 and zlib 1.3.1.

    aarch64-linux-gnu-gcc -static -s -Os -o guest-agent guest-agent.c
    aarch64-linux-gnu-gcc -static -s -Os -c -o rebuilt.o guest-agent.c
    cmp guest-agent.o rebuilt.o
    aarch64-linux-gnu-gcc -static -s -Os -o relink guest-agent.o
    cmp guest-agent relink
    python3 rebuild_guest_initramfs.py --base "$BASE" --agent relink --output initramfs.cpio.gz

For local changes, relink against your modified library or rebuilt object
and use --modified. The default checks all executables and the resulting
archive against the historical runtime. The historical replacement script
and receipt are included for provenance. Rebuilding needs no previous ELF.
"""
    return files


def write_archive(path, files):
    files["SHA256SUMS"] = "".join(
        f"{guest.digest(data)}  {name}\n" for name, data in sorted(files.items())
    ).encode()
    with path.open("wb") as raw:
        stream = gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=1) \
            if path.name == GUEST else raw
        with stream, tarfile.open(fileobj=stream, mode="w|", format=tarfile.USTAR_FORMAT) as tar:
            for name, data in sorted(files.items()):
                info = tarfile.TarInfo(name)
                info.size = len(data)
                info.mode = 0o755 if name.endswith((".sh", ".py", "/init", "/droidlayer-guest-agent")) else 0o644
                tar.addfile(info, io.BytesIO(data))
    print(path.name, len(files), file_hash(path))


def file_hash(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def check_engine(path):
    if file_hash(path) != QEMU_PIN:
        raise ValueError("wrong QEMU source bundle")
    pins = qemu_inputs()
    with tarfile.open(path, mode="r:") as tar:
        names = set()
        for item in tar:
            if not item.isfile() or item.name in names:
                raise ValueError("duplicate or invalid QEMU archive member")
            names.add(item.name)
            if item.name in pins:
                with tar.extractfile(item) as member:
                    if hashlib.file_digest(member, "sha256").hexdigest() != pins[item.name]:
                        raise ValueError("wrong QEMU input: " + item.name)
        required = set(pins) | {QDIR + "ci/build-in-container.sh", QDIR + "qemu-jni.lock",
                                ASSETS + "NOTICE.QEMU", "BUILD.md", "SHA256SUMS"}
        if required - names:
            raise ValueError("incomplete QEMU corresponding source")


def verify(directory, payload, *, apk=False):
    """Return only fully verified components. Absence stays visible to the caller."""
    done = {}
    if not any((directory / name).exists() for name in NAMES.values()):
        return done
    pin = json.loads(guest.LOCK.read_text(encoding="utf-8"))
    with zipfile.ZipFile(payload) as z:
        if (directory / GUEST).exists():
            guest.check_sources(directory / GUEST, pin)
            if apk:
                guest.check_apk(z, pin)
            else:
                locked(guest.entry(z, "resources/initramfs.cpio.gz", 16 << 20),
                       pin["initramfs_sha256"], "initramfs")
            done[INIT] = pin["source_bundle_sha256"]
        if (directory / QEMU).exists():
            check_engine(directory / QEMU)
            record = read_lock(ASSETS + "QEMU-BUILD-INPUTS")
            path = record["apk_entry"]
            if not apk:
                path = "jniLibs/" + path.removeprefix("lib/")
            if z.namelist().count(path) != 1:
                raise ValueError("missing or ambiguous QEMU executable")
            with z.open(path) as f:
                if hashlib.file_digest(f, "sha256").hexdigest() != record["qemu_system_aarch64_sha256"]:
                    raise ValueError("QEMU executable mismatch")
            done[ENGINE] = QEMU_PIN
    return done


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--out-dir", required=True, type=Path)
    modes = p.add_subparsers(dest="action", required=True)
    build = modes.add_parser("package")
    for name in ("cache", "runtime", "evidence"):
        build.add_argument("--" + name, type=Path, required=True)
    modes.add_parser("verify").add_argument("--apk", required=True, type=Path)
    args = p.parse_args()
    if args.action == "package":
        args.out_dir.mkdir(parents=True, exist_ok=True)
        pin = json.loads(guest.LOCK.read_text(encoding="utf-8"))
        write_archive(args.out_dir / GUEST, guest_files(args.cache, args.runtime, args.evidence, pin))
        write_archive(args.out_dir / QEMU, engine_files(args.cache))
    else:
        done = verify(args.out_dir, args.apk, apk=True)
        if set(done) != set(NAMES):
            p.error("missing corresponding source archive")
        print("RUNTIME_SOURCES_OK", json.dumps(done, sort_keys=True))


if __name__ == "__main__":
    main()
