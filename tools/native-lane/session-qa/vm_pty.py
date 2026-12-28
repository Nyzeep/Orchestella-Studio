# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline ARM64 control, using the exact single-root APK input and QA protocol."""
import argparse
import hashlib
import re
import shutil
from pathlib import Path
import struct
import subprocess
import tempfile
import zipfile

from build import ALPINE, HERE, checked, images
from pack_roots import alpine_fixture


def unpack(data, pair):
    pos = 0
    while data[pos]:
        kind, length, size = struct.unpack_from(">BHI", data, pos)
        pos += 7
        path = pair / data[pos:pos + length].decode()
        pos += length
        content = data[pos:pos + size]
        pos += size
        if kind == 1:
            path.mkdir(mode=0o700)
        elif kind in (2, 3):
            path.write_bytes(content)
            path.chmod(0o700 if kind == 2 else 0o600)
        elif kind == 4:
            path.symlink_to(content.decode())
        else:
            raise ValueError("bad fixture")
    if pos + 1 != len(data):
        raise ValueError("trailing data")


def check_report(text):
    lines = text.splitlines()
    expected = ["shell exit=0 signal=0 reaped=ok", "install exit=0 signal=0 reaped=ok",
                "reentry exit=0 signal=0 reaped=ok", "control exit=0 signal=0",
                "matched=qa# ", "matched=32 96", "matched=40 120", "matched=32 96",
                "matched=value-47", "matched=SLEEP-START", "matched=qa# ", "matched=INT-OK"]
    expected += [f"matched=tick-{n}" for n in range(1, 33)]
    expected += ["control exit=0 signal=0", "shell exit=0 signal=0 reaped=ok",
                 "persistence exit=0 signal=0 reaped=ok", "control exit=0 signal=0",
                 "matched=qa# ", "matched=COLD-47", "matched=v2.3.2", "matched=STOP-ACTIVE",
                 "control exit=0 signal=0"]
    # Exit 10 is a reaped nonzero guest exit, valid only on an intentional disconnect.
    interrupted = {len(expected) - 1}
    markers = [line for line in lines if line.startswith(("pressure ", "tracer_", "fixture_expired="))]
    for index, mode in enumerate(("stop", "disconnect")):
        if len(markers) < 3:
            raise ValueError("missing pressure receipts")
        match = re.fullmatch(rf"pressure mode={mode} lines=(\d+) elapsed_ms=(\d+) clean=1", markers[index])
        if not match or int(match[1]) < 5 or int(match[2]) >= 6000:
            raise ValueError("unconfirmed or late shutdown")
        expected.extend(["matched=qa# ", "matched=BUSY-OK", "control exit=0 signal=0"])
        interrupted.add(len(expected) - 1)
        expected.append(markers[index])
    if markers[2] != "tracer_brief code=13 empty=1" or markers[3:] not in (
            ["tracer_loss code=13 empty=1"], ["tracer_loss code=12 empty=0", "fixture_expired=1 empty=1"]):
        raise ValueError("unexpected tracer loss receipt")
    expected.extend(markers[2:])
    expected.extend(["ALPINE_PTY_OK uid=1001 sessions=2 children=0", "SESSION_LINUX_CONTROL_OK"])
    actual = [
        line for line in lines if line.startswith(("shell ", "install ", "reentry ", "control ", "matched=",
                                                    "persistence ", "ALPINE_", "SESSION_", "pressure ",
                                                    "tracer_", "fixture_expired="))
    ]
    for index in interrupted:
        if len(actual) == len(expected) and actual[index] == "control exit=10 signal=0":
            actual[index] = "control exit=0 signal=0"
    if any(s in text for s in ("FAILED", "Kernel panic", "missing=", "unpacking failed")) or actual != expected:
        raise ValueError("incomplete, mixed or failed Alpine PTY receipt")


def run(inputs, apk):
    assets = HERE.parents[2] / "app/src/main/assets"
    kernel = assets / "Image"
    digest = hashlib.sha256(kernel.read_bytes()).hexdigest()
    if digest + "  Image" not in (assets / "runtime-artifacts-v1.sha256").read_text().splitlines():
        raise ValueError("unexpected kernel")
    fixture = checked(alpine_fixture(inputs), ALPINE)
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "lib").mkdir()
        (root / "fault").mkdir()
        (root / "pair").mkdir()
        unpack(fixture, root / "pair")
        proot, loader = images(inputs / "proot-static.apk")
        if apk:
            with zipfile.ZipFile(apk) as package:
                for name, data in (("assets/alpine.bin", fixture), ("lib/arm64-v8a/libproot.so", proot),
                                   ("lib/arm64-v8a/libloader.so", loader)):
                    if package.read(name) != data:
                        raise ValueError("QA input mismatch")
        for name, data in (("libproot.so", proot), ("libloader.so", loader)):
            binary = root / "lib" / name
            binary.write_bytes(data)
            binary.chmod(0o755)
        for name, sources in (("init", ["vm_init.c", "pty_control.c"]),
                              ("fault/libproot.so", ["tracer_fault.c"]),
                              ("lib/libroots.so", ["root_probe.c"]), ("lib/libalpinepty.so", ["alpine_pty.c"])):
            subprocess.run(["aarch64-linux-gnu-gcc", "-Wall", "-Wextra", "-Werror", "-O2", "-static",
                            "-DSESSION_PTY", *(HERE / src for src in sources), "-o", root / name], check=True)
        shutil.copyfile(root / "lib/libalpinepty.so", root / "fault/libalpinepty.so")
        (root / "fault/libalpinepty.so").chmod(0o755)
        ram = root / "ram.cpio"
        with ram.open("wb") as out:
            for owner, members in (("0:0", ["init", "lib", "fault"]), ("1001:1001", ["pair"])):
                paths = subprocess.check_output(["find", *members, "-print0"], cwd=root)
                subprocess.run(["cpio", "--quiet", "--null", "-o", "-H", "newc", "--owner=" + owner],
                               cwd=root, input=paths, stdout=out, check=True)
        result = subprocess.run([
            "qemu-system-aarch64", "-machine", "virt", "-cpu", "cortex-a72", "-m", "384", "-nic", "none",
            "-kernel", kernel, "-initrd", ram, "-nographic", "-monitor", "none", "-no-reboot",
            "-append", "console=ttyAMA0 rdinit=/init rootfstype=ramfs quiet panic=-1",
        ], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120, check=True)
        text = result.stdout.decode("utf-8", "replace")
        print(text)
        check_report(text)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inputs", required=True, type=Path)
    parser.add_argument("--apk", type=Path)
    args = parser.parse_args()
    run(args.inputs, args.apk)
