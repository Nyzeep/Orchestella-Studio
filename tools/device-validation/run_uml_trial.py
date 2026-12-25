#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Cold-boot a prepared image twice using a matching isolated Android QA build.

The image is private to this test. It is never installed as a normal instance.
Only use your own output of prepare_uml_trial.py on an idle, authorized phone.
The default tests the distribution's init. Pass --userspace for a separate,
less demanding shell and package-manager check. Neither grants public support.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess as sp
import sys
import time
import zipfile

SOURCE = Path(__file__).resolve().parents[1] / "distro"
sys.path.insert(0, str(SOURCE))
import prepare_uml_trial as preparation

QA = "io.github.nyzeep.orchestella.qa."
KERNEL = "libuml_kernel_full.so"
STUB = "libuml_stub_full.so"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def validate(directory):
    record = json.loads((directory / "trial.json").read_text(encoding="utf8"))
    image = directory / "root.ext4.gz"
    spec = preparation.profiles().get(record.get("profile"))
    if (not spec or record.get("input") != spec["sha256"] or
            record.get("probe") != digest(SOURCE / "uml_trial_init.c") or
            not re.fullmatch("[0-9a-f]{64}", record.get("image", "")) or
            type(record.get("size")) is not int or not 0 < record["size"] <= 3 * 1024**3 or
            image.is_symlink() or not image.is_file() or record.get("gzip") != digest(image)):
        raise ValueError("Local trial receipt mismatch")
    return spec, record


def check_output(output, spec, nonce, number, userspace):
    expected = "oe-trial" if userspace else spec["init"]
    mode = "userspace" if userspace else "native"
    marker = (f"OE_TRIAL_RESULT id={spec['os']} init={expected} mode={mode} "
              f"pass={number} tools=1 disk=1 nonce={nonce}")
    lines = output.splitlines()
    return lines.count(marker) == 1 and not any(
        "Kernel panic" in line or "UM_INIT_ERROR" in line for line in lines)


class Phone:
    def __init__(self, adb, purpose):
        if purpose not in ("w04", "w0211"):
            raise ValueError("Unsupported QA purpose")
        self.adb = adb
        self.package = QA + purpose
        self.leaf = "cache/trial-" + secrets.token_hex(6)

    def call(self, *args, timeout=30):
        raw = sp.run([self.adb, "-d", *args], stdout=sp.PIPE, stderr=sp.STDOUT,
                     timeout=timeout, check=True)
        return raw.stdout.decode("utf8", "replace").strip()

    def private(self, script, timeout=30):
        return self.call("shell", shlex.join(["run-as", self.package, "sh", "-c", script]),
                         timeout=timeout)

    def idle(self):
        if self.call("shell", "pidof libuml_kernel_full.so libuml_kernel.so || true"):
            raise RuntimeError("A UML process is active")
        states = self.private("for f in files/instances/*.properties; do "
                              "if test -f \"$f\"; then grep '^state=' \"$f\" || exit 1; fi; done")
        if any(s != "state=STOPPED" for s in states.splitlines()):
            raise RuntimeError("Stop every instance before a trial")

    def preflight(self, apk):
        if (self.call("shell", "getprop ro.kernel.qemu") == "1" or
                self.call("shell", "getconf PAGE_SIZE") != "4096" or
                self.call("shell", "getprop ro.product.cpu.abi") != "arm64-v8a"):
            raise RuntimeError("Expected a physical 4 KiB ARM64 phone")
        source = self.call("shell", "pm path " + self.package).removeprefix("package:")
        if not re.fullmatch(r"/data/app/[\w~=/+.-]+/base\.apk", source):
            raise RuntimeError("Expected one base APK")
        base = source.removesuffix("/base.apk") + "/lib/arm64/"
        if self.call("shell", "sha256sum " + source).split()[0] != digest(apk):
            raise RuntimeError("Installed APK differs")
        with zipfile.ZipFile(apk) as package:
            for name in (KERNEL, STUB):
                with package.open("lib/arm64-v8a/" + name) as library:
                    wanted = hashlib.file_digest(library, "sha256").hexdigest()
                if self.private("sha256sum " + base + name).split()[0] != wanted:
                    raise RuntimeError("UML payload differs")
        self.idle()
        return base

    def stage(self, directory, record):
        name = self.leaf + "/disk.gz"
        self.private("umask 077; mkdir " + self.leaf + " && mkdir " + self.leaf + "/tmp")
        with (directory / "root.ext4.gz").open("rb") as source:
            sp.run([self.adb, "-d", "exec-in", "run-as", self.package,
                    "dd", "of=" + name, "bs=65536"], stdin=source, stdout=sp.DEVNULL,
                   stderr=sp.PIPE, check=True, timeout=1800)
        if self.private(f"sha256sum {name}", 240).split()[0] != record["gzip"]:
            raise RuntimeError("Incomplete compressed image")
        disk = self.leaf + "/disk"
        self.private(f"umask 077; gzip -dc {name} > {disk}", 480)
        if self.private(f"stat -c %s {disk}") != str(record["size"]):
            raise RuntimeError("Unexpected disk length")
        if self.private(f"sha256sum {disk}", 480).split()[0] != record["image"]:
            raise RuntimeError("Device disk differs")

    def boot(self, base, spec, nonce, number, userspace):
        self.idle()
        init = "/oe-trial" if userspace else "/sbin/init"
        target = "systemd.unit=oe-trial.service" if spec["init"] == "systemd" and not userspace else ""
        # Keep the standalone probe deterministic. ADB is noninteractive and
        # init writes the receipt through /dev/console, which must reach fd 1.
        command = (f"cd {self.leaf} && export TMPDIR=$PWD/tmp HOME=$PWD && "
                   f"exec timeout -k 8 180 {base}{KERNEL} mem=1536M ncpus=1 rw console=tty0 loglevel=4 "
                   f"con=null ssl=null con0=fd:0,fd:1 seccomp=on panic=1 stub_exe={base}{STUB} "
                   f"ubd0=$PWD/disk umroot=/dev/ubda umrootfstype=ext4 uminit={init} "
                   f"um.standalone=1 orchestella.gpu=0 oe.trial={nonce} oe.pass={number} {target} < /dev/null")
        before = time.monotonic()
        try:
            text = self.private(command, 225)
            code = 0
        except sp.CalledProcessError as error:
            text = error.stdout.decode("utf8", "replace")
            code = error.returncode
        booted = check_output(text, spec, nonce, number, userspace)
        reasons = [word for word in ("Kernel panic", "UM_INIT_ERROR", "Permission denied",
                   "OE_TRIAL_START", "OE_TRIAL_RESULT", "tools=0", "disk=0",
                   "Failed to execute", "No such file")
                   if word in text]
        self.idle()
        return dict(boot=number, returncode=code, seconds=round(time.monotonic() - before, 3),
                    markers=reasons, passed=booted and code == 0)

    def release(self):
        self.idle()
        # Never remove an instance or parent directory, only the two files
        # and empty folders of this run.
        self.private(f"rm -f {self.leaf}/disk.gz {self.leaf}/disk")
        self.private(f"rmdir {self.leaf}/tmp {self.leaf} 2>/dev/null || true")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default=os.getenv("ADB", "adb"))
    parser.add_argument("--purpose", choices=("w04", "w0211"), default="w04")
    parser.add_argument("--app-apk", type=Path, required=True)
    parser.add_argument("--trial", type=Path, required=True)
    parser.add_argument("--userspace", action="store_true")
    args = parser.parse_args()
    spec, record = validate(args.trial)
    phone = Phone(args.adb, args.purpose)
    result = dict(profile=record["profile"], userspace_only=args.userspace, boots=[], passed=False)
    base = phone.preflight(args.app_apk)
    nonce = secrets.token_hex(16)
    try:
        phone.stage(args.trial, record)
        for number in (1, 2):
            observation = phone.boot(base, spec, nonce, number, args.userspace)
            result["boots"].append(observation)
            if not observation["passed"]:
                break
        result["passed"] = len(result["boots"]) == 2 and all(b["passed"] for b in result["boots"])
    finally:
        phone.release()
    print(json.dumps(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
