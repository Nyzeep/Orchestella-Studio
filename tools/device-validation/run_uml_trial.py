#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Cold-boot a prepared image with a matching isolated Android QA build.

The image is private to this test. It is never installed as a normal instance.
Only use your own output of prepare_uml_trial.py on an idle, authorized phone.
The default tests the distribution's init. Pass --userspace for a separate,
less demanding shell and package-manager check. Native NixOS runs three boots
to check selection and rollback. Neither mode grants public support.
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


def verify_full_payload(name, value):
    lock = SOURCE.parents[1] / "app/src/main/assets/UML-BUILD-INPUTS"
    if f"full_profile_{name}_sha256={value}" not in lock.read_text("utf8").splitlines():
        raise ValueError("Unexpected full UML " + name)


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
    if spec["os"] == "nixos" and (record.get("signer") != spec["trust"]
                                  or record.get("nixos") != preparation.nixos_inputs()):
        raise ValueError("Rebuild the signed NixOS system trial")
    if "void_recovery" in record:
        if spec["os"] != "void" or record["void_recovery"] != preparation.recovery_inputs():
            raise ValueError("Rebuild the Void recovery trial")
        spec = dict(spec, recovery=True)
    return spec, record


def classify_void_interruption(output):
    """Separate pre-unpack download cuts from package transaction failures."""
    lines = output.splitlines()
    if any(line.startswith("OE_VOID_ERROR") for line in lines):
        return "error"
    unpacked = re.search(r":\s*(?:unpacking|configuring)\s+\.\.\.", output) is not None
    if "XBPS_SELF_UPDATE=download_failed" in lines or "OE_XBPS_INTERRUPTED" in lines:
        return "package_transaction_interrupted" if unpacked else "download_interrupted"
    if unpacked and ("ERROR:" in output or "Transaction failed!" in output):
        return "package_transaction_interrupted"
    if "XBPS_SELF_UPDATE=approval_required" in lines and "OE_XBPS_CUT " not in output:
        return "approval_required"
    if any(line.startswith("OE_VOID_RECOVERY ") for line in lines):
        return "completed_after_retry" if "OE_XBPS_RETRIED offset=32768" in lines else "completed"
    return "unknown"


def recovery_receipt(output, nonce, number):
    lines = output.splitlines()
    records = [line for line in lines if line.startswith("OE_VOID_RECOVERY ")]
    if (number not in (1, 2, 3) or len(records) != 1 or "OE_VOID_ERROR" in output
            or lines.count("ORCHESTELLA/READY 1") != 1 or lines.count("ORCHESTELLA/OK power") != 1
            or lines.count("OE_XBPS_INTERRUPTED") != int(number == 1)
            or lines.count("OE_XBPS_RETRIED offset=32768") != int(number == 2)):
        return None
    kind = classify_void_interruption(output)
    if number == 1 and kind != "download_interrupted":
        return None
    expected = "0.59.2_3" if number == 1 else "0.60.7_1"
    match = re.fullmatch(
        rf"OE_VOID_RECOVERY nonce={re.escape(nonce)} pass={number} boot=(?P<boot>[a-f0-9]{{32}}) "
        rf"uid=1101 xbps=xbps-(?P<version>{re.escape(expected)})", records[0])
    if not match:
        return None
    return dict(match.groupdict(), interruption_kind=kind)


def system_receipt(output, nonce, number, backend="uml"):
    if re.search(r"OE_NIXOS_USER_PROFILE|\b(?:profile_scope|generation_scope)=user\b", output):
        return None
    lines = [line for line in output.splitlines() if line.startswith("OE_NIXOS_SYSTEM ")]
    if len(lines) != 1 or number not in (1, 2, 3):
        return None
    match = re.fullmatch(
        rf"OE_NIXOS_SYSTEM nonce={re.escape(nonce)} backend={backend} pass={number} "
        r"boot=(?P<boot>[0-9a-f]{32}) running=(?P<running>[a-z0-9]{32}) "
        rf"selected=(?P<selected>[a-z0-9]{{32}}) uid=1101 daemon=active "
        rf"service={int(number == 2)} persisted=1", lines[0])
    if not match or (match["running"] == match["selected"]) != (number == 3):
        return None
    data = match.groupdict()
    return dict(
        data,
        generation_scope="system",
        system_profile_path="/nix/var/nix/profiles/system",
        user_profile_used=False,
        user_profile_generation=None,
        running_system_hash=data["running"],
        selected_system_hash=data["selected"],
    )


def passes(spec, userspace):
    if not userspace and (spec["os"] == "nixos" or spec.get("recovery")):
        return (1, 2, 3)
    return (1, 2)


def guest_facts(output, spec):
    lines = [line for line in output.splitlines() if line.startswith("OE_TRIAL_GUEST ")]
    if len(lines) != 1:
        return None
    match = re.fullmatch(
        r"OE_TRIAL_GUEST id=(?P<id>\w+) version=(?P<version>[\w.-]+) init=(?P<init>\w+) "
        r"arch=(?P<arch>aarch64) uid=(?P<uid>1101) euid=(?P<euid>1101) "
        r"online=(?P<online>[\d,-]+) affinity=(?P<affinity>[\d,-]+) "
        r"page_bytes=(?P<page_bytes>4096|16384|65536) total_kib=(?P<total_kib>[1-9]\d*) "
        r"available_kib=(?P<available_kib>\d+)", lines[0])
    if (not match or match["id"] != spec["os"] or match["init"] != spec["init"]
            or (spec["os"] == "nixos" and match["version"] != "26.11")):
        return None
    return match.groupdict()


def complete(spec, rows, userspace):
    if not all(row["passed"] for row in rows):
        return False
    if len(rows) != len(passes(spec, userspace)):
        return False
    if not userspace and spec.get("recovery"):
        return len({row["recovery"]["boot"] for row in rows if row.get("recovery")}) == 3
    if userspace or spec["os"] != "nixos":
        return True
    if any(not row.get("system") for row in rows):
        return False
    first, second, last = (row["system"] for row in rows)
    return (len({row["system"]["boot"] for row in rows}) == 3
            and first["running"] == second["selected"] == last["running"] == last["selected"]
            and first["selected"] == second["running"] != first["running"])


def check_output(output, spec, nonce, number, userspace):
    if "Kernel panic" in output or "UM_INIT_ERROR" in output:
        return False
    if not userspace and (spec.get("recovery") or spec["os"] == "nixos"):
        # The offline host prints its own power-down line after UML exits.
        # Only count a guest shutdown after the final in-guest acknowledgement.
        guest = output.partition("OE_UML_EXIT ")[0]
        marker = "ORCHESTELLA/OK power" if spec.get("recovery") else "OE_NIXOS_SYSTEM "
        _, found, tail = guest.rpartition(marker)
        if not found or not re.search(r"\[\s*\d+\.\d+\] reboot: Power down\r?$", tail, re.M):
            return False
        # Both trial launchers pin ncpus=1. Keep the observed values in
        # guest_facts for diagnostics even when they disqualify this run.
        facts = guest_facts(guest, spec)
        if not facts or facts["online"] != "0" or facts["affinity"] != "0":
            return False
        output = guest
    if not userspace and spec.get("recovery"):
        return recovery_receipt(output, nonce, number) is not None
    if not userspace and spec["os"] == "nixos":
        return (system_receipt(output, nonce, number) is not None and "OE_NIXOS_ERROR" not in output
                and "missing_dev_fd" not in extract_diagnostics(output))
    expected = "oe-trial" if userspace else spec["init"]
    mode = "userspace" if userspace else "native"
    marker = (f"OE_TRIAL_RESULT id={spec['os']} init={expected} mode={mode} "
              f"pass={number} tools=1 disk=1 nonce={nonce}")
    lines = output.splitlines()
    return lines.count(marker) == 1


DIAGNOSTIC_TOKENS = (
    ("missing_dev_fd", ("/dev/fd/",)),
    ("missing_kexec_sysctl", ("kexec_load_disabled",)),
    ("missing_yama_sysctl", ("yama.ptrace_scope", "yama/ptrace_scope")),
    ("missing_perf_sysctl", ("perf_event_paranoid",)),
    ("dinit_start_timeout", ("start-timeout",)),
    ("dinit_stop_timeout", ("stop-timeout",)),
    ("service_timed_out", ("timed out",)),
    ("stage2_init", ("stage-2-init",)),
)


def parse_timing(output, spec, number, userspace, host_seconds):
    expected = "oe-trial" if userspace else spec["init"]
    mode = "userspace" if userspace else "native"
    pattern = re.compile(
        rf"^OE_TRIAL_TIMING id={re.escape(spec['os'])} init={re.escape(expected)} "
        rf"mode={mode} pass={number} "
        r"start_ms=(-?\d+) tools_ms=(-?\d+) disk_ms=(-?\d+) sync_ms=(-?\d+)$"
    )
    matches = [m for line in output.splitlines() if (m := pattern.match(line))]
    if len(matches) != 1:
        return None
    start_ms, tools_ms, disk_ms, sync_ms = (int(v) for v in matches[0].groups())
    if start_ms < 0 or tools_ms < start_ms or disk_ms < tools_ms or sync_ms < disk_ms:
        return None
    sync_s = sync_ms / 1000.0
    shutdown_s = round(host_seconds - sync_s, 3) if host_seconds >= sync_s else None
    return {
        "start_ms": start_ms,
        "tools_ms": tools_ms,
        "disk_ms": disk_ms,
        "sync_ms": sync_ms,
        "userspace_check_ms": tools_ms - start_ms,
        "persistence_ms": disk_ms - tools_ms,
        "sync_wait_ms": sync_ms - disk_ms,
        "estimated_shutdown_s": shutdown_s,
    }


def extract_diagnostics(output):
    lowered = output.lower()
    return [label for label, needles in DIAGNOSTIC_TOKENS
            if any(needle.lower() in lowered for needle in needles)]


class Phone:
    def __init__(self, adb, purpose):
        if purpose not in ("w04", "w0211"):
            raise ValueError("Unsupported QA purpose")
        self.adb = adb
        self.package = QA + purpose
        self.leaf = "cache/trial-" + secrets.token_hex(6)
        self.owned = False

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
                verify_full_payload("kernel" if name == KERNEL else "stub", wanted)
                if self.private("sha256sum " + base + name).split()[0] != wanted:
                    raise RuntimeError("UML payload differs")
        self.idle()
        return base

    def stage(self, directory, record):
        name = self.leaf + "/disk.gz"
        self.private("umask 077; mkdir " + self.leaf)
        self.owned = True
        self.private("umask 077; mkdir " + self.leaf + "/tmp")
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
        system = spec["os"] == "nixos" and not userspace
        if system:
            init = "/oe-nixos-init"
        limit = 270 if system or spec.get("recovery") else 180
        target = "systemd.unit=oe-trial.service" if spec["init"] == "systemd" and not userspace else ""
        # Keep the standalone probe deterministic. ADB is noninteractive and
        # init writes the receipt through /dev/console, which must reach fd 1.
        command = (f"cd {self.leaf} && export TMPDIR=$PWD/tmp HOME=$PWD && "
                   f"exec timeout -k 8 {limit} {base}{KERNEL} mem=1536M ncpus=1 rw console=tty0 loglevel=4 "
                   f"con=null ssl=null con0=fd:0,fd:1 seccomp=on panic=1 stub_exe={base}{STUB} "
                   f"ubd0=$PWD/disk umroot=/dev/ubda umrootfstype=ext4 uminit={init} "
                   f"um.standalone=1 orchestella.gpu=0 oe.trial={nonce} oe.pass={number} {target} < /dev/null")
        before = time.monotonic()
        try:
            text = self.private(command, limit + 45)
            code = 0
        except sp.CalledProcessError as error:
            text = error.stdout.decode("utf8", "replace")
            code = error.returncode
        elapsed = round(time.monotonic() - before, 3)
        booted = check_output(text, spec, nonce, number, userspace)
        reasons = [word for word in ("Kernel panic", "UM_INIT_ERROR", "Permission denied",
                   "OE_TRIAL_START", "OE_TRIAL_RESULT", "tools=0", "disk=0",
                   "Failed to execute", "No such file")
                   if word in text]
        timing = parse_timing(text, spec, number, userspace, elapsed)
        diagnostics = extract_diagnostics(text)
        self.idle()
        row = dict(boot=number, returncode=code, seconds=elapsed,
                   markers=reasons, timing=timing, diagnostics=diagnostics,
                   passed=booted and code == 0, requested_cpus=1, guest=guest_facts(text, spec))
        if system:
            row["system"] = system_receipt(text, nonce, number)
        if not userspace and spec.get("recovery"):
            row["recovery"] = recovery_receipt(text, nonce, number)
        return row

    def release(self):
        if not self.owned:
            return
        self.idle()
        # Never remove an instance or parent directory, only the two files
        # and empty folders of this run.
        self.private(f"test ! -L {self.leaf} && cd {self.leaf} || exit 1; "
                     "rm -f disk.gz disk || exit 1; "
                     "for d in tmp .uml; do if test -d \"$d\"; then rmdir \"$d\" || exit 1; fi; done")
        self.private(f"rmdir {self.leaf} && test ! -e {self.leaf}")
        self.owned = False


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
    result["host_page_bytes"] = 4096
    nonce = secrets.token_hex(16)
    try:
        phone.stage(args.trial, record)
        for number in passes(spec, args.userspace):
            observation = phone.boot(base, spec, nonce, number, args.userspace)
            result["boots"].append(observation)
            if not observation["passed"]:
                break
        result["passed"] = complete(spec, result["boots"], args.userspace)
    finally:
        phone.release()
        result["released"] = True
    print(json.dumps(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
