#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run a fresh NixOS or Void trial with the actual full UML kernel.

QEMU provides the disposable ARM64 Linux host only. This does not test Android.
Use a native Linux filesystem for TMPDIR, a new evidence directory, and trusted
local outputs of prepare_uml_trial.py. No networking, guest mounts or ADB.
"""
import argparse
import gzip
import json
from pathlib import Path
import re
import secrets
import shutil
import subprocess as sp
import tempfile
import time

import run_uml_trial as trial

HERE = Path(__file__).resolve().parent
ASSETS = HERE.parents[1] / "app/src/main/assets"


def prepare_host(tmp, full, image):
    hashes = (ASSETS / "runtime-artifacts-v1.sha256").read_text().splitlines()
    if trial.digest(image) + "  Image" not in hashes:
        raise ValueError("Unexpected host kernel")
    for name, source, key in (("linux", "linux-full", "kernel"), ("stub", "stub_exe_full", "stub")):
        target = tmp / name
        shutil.copyfile(full / source, target)
        trial.verify_full_payload(key, trial.digest(target))
        target.chmod(0o755)
    sp.run(["aarch64-linux-gnu-gcc", "-static", "-Os", "-s", "-Wall", "-Wextra", "-Werror",
            HERE / "uml_trial_host.c", "-o", tmp / "init"], check=True)
    with (tmp / "boot.cpio").open("xb") as ram:
        sp.run(["cpio", "-oH", "newc", "--owner=0:0"], cwd=tmp,
               input=b"init\nlinux\nstub\n", stdout=ram, check=True)


def boot(tmp, image, dest, spec, nonce, number):
    if number not in trial.passes(spec, False):
        raise ValueError("Pass not enabled for this trial")
    nixos = spec["os"] == "nixos"
    cmd = ["qemu-system-aarch64", "-machine", "virt", "-cpu", "cortex-a72", "-m", "2560",
           "-smp", "1", "-kernel", image, "-initrd", "boot.cpio", "-nic", "none",
           "-drive", "if=none,id=d0,format=raw,file=disk", "-device", "virtio-blk-device,drive=d0",
           "-no-reboot", "-nographic", "-monitor", "none", "-append",
           f"console=ttyAMA0 panic=-1 loglevel=4 lab.id={nonce} lab.pass={number} lab.nixos={int(nixos)}"]
    log = dest / f"boot-{number}.log"
    start = time.monotonic()
    with log.open("xb") as stream:
        try:
            code = sp.run(cmd, cwd=tmp, stdin=sp.DEVNULL, stdout=stream, stderr=sp.STDOUT,
                          timeout=1200).returncode
        except sp.TimeoutExpired:
            code = None
    output = log.read_text(errors="replace")
    page = re.findall(r"^OE_UML_HOST_PAGE bytes=(\d+)$", output, re.MULTILINE)
    passed = (code == 0 and len(page) == 1 and output.splitlines().count("OE_UML_HOST uid=1000") == 1
              and output.splitlines().count("OE_UML_EXIT status=0") == 1
              and trial.check_output(output, spec, nonce, number, False))
    return dict(boot=number, seconds=round(time.monotonic() - start, 3), returncode=code,
                host_page_bytes=int(page[0]) if len(page) == 1 else None, requested_cpus=1,
                guest=trial.guest_facts(output, spec),
                passed=passed, diagnostics=trial.extract_diagnostics(output),
                fault=trial.write_fault_receipt(output, nonce) if spec.get("write_fault") else None,
                system=trial.system_receipt(output, nonce, number) if nixos else None,
                recovery=trial.recovery_receipt(output, nonce, number) if spec.get("recovery") else None)


def require_disk_space(directory, required_bytes, label):
    if type(required_bytes) is not int or required_bytes <= 0:
        raise ValueError(f"Invalid size for {label}")
    free = shutil.disk_usage(directory).free
    if free < required_bytes:
        raise ValueError(
            f"Insufficient disk space for {label}: need {required_bytes} bytes, have {free} bytes"
        )
    return free


def restore_disk(packed, disk, size, expected):
    if disk.exists() or disk.is_symlink():
        raise FileExistsError(disk)
    require_disk_space(disk.parent, size, "disk restore")
    with gzip.open(packed) as src, disk.open("xb") as out:
        remaining = size
        while remaining:
            chunk = src.read(min(remaining, 1024 * 1024))
            if not chunk:
                raise ValueError("Short disk")
            if chunk.count(0) == len(chunk):
                out.seek(len(chunk), 1)
            else:
                out.write(chunk)
            remaining -= len(chunk)
        out.truncate()
        if src.read(1):
            raise ValueError("Oversized disk")
    if trial.digest(disk) != expected:
        raise ValueError("Unexpected raw disk")


def cold_copy(disk, dest):
    # Only after a successful poweroff. Retain the source until verification.
    require_disk_space(dest, disk.stat().st_size, "cold snapshot")
    sp.run(["e2fsck", "-fn", disk], check=True)
    snapshot = dest / "cold.ext4.gz"
    raw = trial.digest(disk)
    with disk.open("rb") as src, gzip.open(snapshot, "xb", compresslevel=1) as packed:
        shutil.copyfileobj(src, packed, length=1024 * 1024)
    copy = disk.with_name("restored")
    restore_disk(snapshot, copy, disk.stat().st_size, raw)
    disk.replace(disk.with_name("original"))
    copy.replace(disk)
    return dict(image=raw, gzip=trial.digest(snapshot))


def run(directory, full, image, dest, restore=False, *, write_fault=False):
    if write_fault and restore:
        raise ValueError("A damaged trial disk must not be restored")
    spec, record = trial.validate(directory, write_fault=write_fault)
    if record["profile"] not in ("nixos", "void"):
        raise ValueError("Only the offline NixOS and Void profiles are supported")
    dest.mkdir(parents=True, exist_ok=False)
    nonce = secrets.token_hex(16)
    rows = []
    backup = None
    with tempfile.TemporaryDirectory() as work:
        tmp = Path(work)
        prepare_host(tmp, full, image)
        disk = tmp / "disk"
        restore_disk(directory / "root.ext4.gz", disk, record["size"], record["image"])
        passes = trial.passes(spec, False)
        for number in passes:
            if restore and number == passes[-1]:
                backup = cold_copy(disk, dest)
            row = boot(tmp, image.resolve(), dest, spec, nonce, number)
            rows.append(row)
            print(json.dumps(row), flush=True)
            if not row["passed"]:
                break
        fsck = sp.run(["e2fsck", "-fn", disk], capture_output=True, text=True)
        (dest / "fsck.log").write_text(fsck.stdout + fsck.stderr)
    passed = fsck.returncode == 0 and trial.complete(spec, rows, False)
    result = dict(profile=record["profile"], image=record["image"], boots=rows,
                  fsck=fsck.returncode, passed=passed, backend="uml-on-qemu", backup=backup)
    (dest / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    return passed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("trial", "full", "image", "dest"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--restore", action="store_true", help="Last boot from a verified cold copy")
    parser.add_argument("--void-write-fault", action="store_true", help="Run the disposable write fault only")
    args = parser.parse_args()
    raise SystemExit(0 if run(args.trial, args.full, args.image, args.dest, args.restore,
                              write_fault=args.void_write_fault) else 1)
