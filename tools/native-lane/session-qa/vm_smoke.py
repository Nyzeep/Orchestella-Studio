#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the packaged tracer, loader and sample under a pinned Linux kernel."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

from build import HERE, SAMPLE, checked, images


def sample(apk):
    if apk.getinfo("lib/arm64-v8a/libsample.so").file_size != 1704:
        raise ValueError("unexpected sample size")
    return checked(apk.read("lib/arm64-v8a/libsample.so"), SAMPLE)


def check_report(report, roots, diag=False):
    if any(marker in report for marker in (b"unpacking failed", b"Kernel panic", b"FAILED",
                                           b"=blocked", b"=timeout", b"=left-child")):
        raise ValueError("Linux control reported a failure")
    stages = [b"trace=ok", b"pty=ok resize=ok interrupt=ok reaped=ok", b"loader=ok exit=0 signal=0",
              b"proot=ok reaped=ok", b"SESSION_LINUX_CONTROL_OK"]
    if roots:
        for name in (b"alpine", b"debian"):
            for mode, checks in ((b"install", (b"shell", b"install", b"reentry")),
                                 (b"verify", (b"shell", b"persistence"))):
                stages.extend(s + b" exit=0 signal=0 reaped=ok" for s in checks)
                stages.append(b"root=" + name + b" mode=" + mode + b" exit=0 signal=0")
        if diag:
            for name in (b"alpine", b"debian"):
                stages.append(b"diag=end all_ok=1")
                stages.append(b"root=" + name + b" mode=diag exit=0 signal=0")
        stages += [b"SESSION_ROOTS alpine=1 debian=1 host_uid=1001", b"SESSION_ROOTS_OK"]
    root_lines = (b"shell ", b"install ", b"reentry ", b"persistence ", b"root=", b"SESSION_ROOTS", b"diag=end")
    if [line for line in report.splitlines() if line in stages or line.startswith(root_lines)] != stages:
        raise ValueError("Incomplete or inconsistent Linux control report")


def run(archive, apk, inputs=None, diag=False):
    assets = HERE.parents[2] / "app/src/main/assets"
    kernel = assets / "Image"
    digest = hashlib.sha256(kernel.read_bytes()).hexdigest()
    if digest + "  Image" not in (assets / "runtime-artifacts-v1.sha256").read_text().splitlines():
        raise ValueError("unexpected control kernel")
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(apk) as package:
        root = Path(tmp)
        (root / "lib").mkdir()
        binaries = (*images(archive), sample(package))
        for name, expected in zip(("libproot.so", "libloader.so", "libsample.so"), binaries):
            if package.getinfo("lib/arm64-v8a/" + name).file_size != len(expected) or \
                    expected != package.read("lib/arm64-v8a/" + name):
                raise ValueError("unexpected runtime in QA component")
            path = root / "lib" / name
            path.write_bytes(expected)
            path.chmod(0o755)
        programs = [("session.c", "lib/libsession.so"), ("vm_init.c", "init")]
        if inputs:
            programs.append(("root_probe.c", "lib/libroots.so"))
        for source, target in programs:
            extra = ["-DSESSION_ROOTS", HERE / "roots.c"] if inputs and source == "vm_init.c" else []
            if diag and inputs and source == "vm_init.c":
                extra.insert(0, "-DSESSION_ROOTS_DIAG")
            subprocess.run(["aarch64-linux-gnu-gcc", "-Wall", "-Wextra", "-Werror", "-O2", "-static",
                            HERE / source, *extra, "-o", root / target], check=True)
        members = ["init", "lib"] + ["lib/" + name for name in sorted(os.listdir(root / "lib"))]
        with (root / "ram.cpio").open("wb") as out:
            subprocess.run(["cpio", "--quiet", "-o", "-H", "newc", "--owner=0:0"], cwd=root,
                           input=("\n".join(members) + "\n").encode(), stdout=out, check=True)
        if inputs:
            from vm_roots import append_roots
            append_roots(inputs.resolve(), root, root / "ram.cpio")
        result = subprocess.run([
            "qemu-system-aarch64", "-machine", "virt", "-cpu", "cortex-a72", "-m", "1024" if inputs else "384", "-nic", "none",
            "-kernel", kernel, "-initrd", root / "ram.cpio", "-nographic", "-monitor", "none", "-no-reboot",
            "-append", "console=ttyAMA0 rdinit=/init rootfstype=ramfs quiet panic=-1",
        ], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=240 if inputs else 40, check=True)
        print(result.stdout.decode("utf-8", "replace"))
        check_report(result.stdout, bool(inputs), diag=diag)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--proot-apk", required=True, type=Path)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--roots", type=Path, help="optional directory of pinned offline test inputs")
    parser.add_argument("--diag", action="store_true", help="also emit read-only diag probes after root checks")
    args = parser.parse_args()
    run(args.proot_apk, args.apk, args.roots, args.diag)
