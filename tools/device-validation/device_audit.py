#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only device baseline audit and isolated UML trial runner.

Uses only an already installed isolated QA host (qa.w04 or qa.w0211) and random
private cache/trial-<hex> directories. Never touches files/, shared_prefs/,
user instances, installs, uninstalls, UI, or settings. Always redacts the device
serial number (records only SHA-256[:12]).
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

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))
import run_uml_trial as qa

MIN_MEM_AVAILABLE_KIB = 2300 * 1024
MIN_DATA_FREE_KIB = 7 * 1024 * 1024
MAX_BATTERY_TEMP_TENTH_C = 400


def require(cond, msg):
    if not cond:
        raise RuntimeError(msg)


def _ignore_pipe_noise(text):
    return "\n".join(line for line in text.splitlines() if "Broken pipe" not in line)


def parse_battery_temp(text):
    cleaned = _ignore_pipe_noise(text)
    matches = re.findall(r"(?m)^\s*temperature:\s*(\d+)\b", cleaned)
    require(len(matches) == 1, f"Could not parse battery temperature: {text!r}")
    return int(matches[0])


def parse_mem_available_kib(text):
    cleaned = _ignore_pipe_noise(text)
    matches = re.findall(r"(?m)^MemAvailable:\s*(\d+)\s*kB\b", cleaned)
    require(len(matches) == 1, f"Could not parse MemAvailable: {text!r}")
    return int(matches[0])


def parse_thermal_status(text):
    cleaned = _ignore_pipe_noise(text)
    matches = re.findall(r"Thermal Status:\s*(\d+)\b", cleaned)
    require(bool(matches), f"Could not parse thermal status: {text!r}")
    values = {int(m) for m in matches}
    require(len(values) == 1, f"Ambiguous thermal status values: {sorted(values)}")
    return next(iter(values))


def parse_data_free_kib(text):
    cleaned = _ignore_pipe_noise(text)
    rows = [line.split() for line in cleaned.splitlines() if line.strip()]
    candidates = [cols for cols in rows if len(cols) >= 6 and cols[5] == "/data"]
    if not candidates:
        candidates = [cols for cols in rows[1:] if len(cols) >= 4 and cols[3].isdigit()]
    require(len(candidates) == 1 and candidates[0][3].isdigit(),
            f"Could not parse /data free KiB: {text!r}")
    return int(candidates[0][3])


def adb_cmd(adb, *args, timeout=30):
    return sp.check_output([adb, *args], stderr=sp.STDOUT, timeout=timeout).decode("utf8", "replace").strip()


def adb_sh(adb, script, timeout=30):
    return adb_cmd(adb, "-d", "shell", script, timeout=timeout)


def run_as(adb, package, script, timeout=60):
    return adb_cmd(adb, "-d", "shell", shlex.join(["run-as", package, "sh", "-c", script]), timeout=timeout)


def check_safety(sh_fn):
    # Avoid early-closing pipes such as `grep -m1`, which can make dumpsys emit Broken pipe.
    temp_raw = parse_battery_temp(sh_fn("dumpsys battery"))
    mem_avail = parse_mem_available_kib(sh_fn("cat /proc/meminfo"))
    thermal = parse_thermal_status(sh_fn("dumpsys thermalservice 2>/dev/null || true"))
    data_free_kib = parse_data_free_kib(sh_fn("df -k /data"))
    require(thermal == 0, f"Thermal status not 0: {thermal}")
    require(temp_raw < MAX_BATTERY_TEMP_TENTH_C, f"Battery too warm: {temp_raw}")
    require(mem_avail > MIN_MEM_AVAILABLE_KIB, f"MemAvailable too low: {mem_avail} KiB")
    require(data_free_kib >= MIN_DATA_FREE_KIB, f"/data free too low: {data_free_kib} KiB")
    return {
        "battery_temp_tenth_c": temp_raw,
        "thermal_status": thermal,
        "mem_available_kib": mem_avail,
        "data_free_kib": data_free_kib,
    }


def snapshot(adb_fn, sh_fn, run_as_fn, *, package, apk_path, expected_instances=None):
    devs = [
        line.split()
        for line in adb_fn("devices").splitlines()
        if line.strip() and not line.startswith("*") and not line.startswith("List of devices")
    ]
    require(len(devs) == 1 and len(devs[0]) >= 2 and devs[0][1] == "device", f"Expected 1 online device, got {len(devs)}")
    serial_hash = hashlib.sha256(devs[0][0].encode("utf8")).hexdigest()[:12]

    pkgs = [line for line in sh_fn("pm list packages -u | grep orchestella || true").splitlines() if line.strip()]
    require(pkgs == [f"package:{package}"], f"Unexpected orchestella packages: {pkgs}")
    instr = [line for line in sh_fn("pm list instrumentation | grep orchestella || true").splitlines() if line.strip()]
    require(not instr, f"Unexpected instrumentation: {instr}")
    forwards = adb_fn("-d", "forward", "--list")
    reverses = adb_fn("-d", "reverse", "--list")
    require(not forwards and not reverses, "Unexpected forwards/reverses")
    active_uml = sh_fn("pidof libuml_kernel_full.so libuml_kernel.so libuml_stub_full.so || true")
    require(not active_uml, f"Active UML process: {active_uml}")
    services = sh_fn(f"dumpsys activity services {shlex.quote(package)}")
    require("ServiceRecord{" not in services, f"Active service in {package}")

    sdk = sh_fn("getprop ro.build.version.sdk")
    abi = sh_fn("getprop ro.product.cpu.abi")
    page = sh_fn("getconf PAGE_SIZE")
    qemu = sh_fn("getprop ro.kernel.qemu")
    user = sh_fn("am get-current-user")
    require((sdk, abi, page, user) == ("35", "arm64-v8a", "4096", "0") and qemu != "1", "Unexpected device profile")

    pm_path = sh_fn(f"pm path {shlex.quote(package)}").removeprefix("package:")
    require(bool(re.fullmatch(r"/data/app/[\w~=/+.-]+/base\.apk", pm_path)), f"Unexpected base APK path: {pm_path!r}")
    apk_sha_dev = sh_fn(f"sha256sum {shlex.quote(pm_path)}").split()[0]
    apk_sha_loc = qa.digest(Path(apk_path))
    require(apk_sha_dev == apk_sha_loc, "APK SHA mismatch")

    safety = check_safety(sh_fn)
    settings = sh_fn(
        "wm user-rotation; settings get system user_rotation; "
        "settings get system accelerometer_rotation; settings get system font_scale; "
        "settings get system screen_off_timeout"
    )
    focus = sh_fn("dumpsys window | grep mCurrentFocus || true")
    power_out = _ignore_pipe_noise(sh_fn("dumpsys power 2>/dev/null || true"))
    wake_match = re.search(r"mWakefulness=\S+", power_out)
    dozing = wake_match.group(0) if wake_match else ""

    # Hash user-owned directories (files/ and shared_prefs/) read-only.
    files_raw = run_as_fn(
        "find files shared_prefs -type f 2>/dev/null | sort | while IFS= read -r f; do sha256sum \"$f\"; done",
        timeout=90,
    )
    file_map = {}
    for line in files_raw.splitlines():
        parts = line.split(None, 1)
        if len(parts) == 2:
            file_map[parts[1].strip()] = parts[0].strip()

    inst_states = {}
    for key in sorted(file_map):
        if key.startswith("files/instances/") and key.endswith(".properties"):
            txt = run_as_fn(f"cat {shlex.quote(key)}")
            match = re.search(r"^state=(.*)$", txt, re.M)
            inst_states[key] = match.group(1).strip() if match else "MISSING"
    if expected_instances is not None:
        require(len(inst_states) == expected_instances,
                f"Expected {expected_instances} instances, got {len(inst_states)}")
    require(all(value == "STOPPED" for value in inst_states.values()),
            f"Instances not STOPPED: {inst_states}")

    leftover_trials = run_as_fn("ls -d cache/trial-* 2>/dev/null || true")
    require(not leftover_trials, f"Leftover trial cache dirs: {leftover_trials}")

    files_digest = hashlib.sha256(json.dumps(file_map, sort_keys=True).encode("utf8")).hexdigest()
    return {
        "at": time.strftime("%Y-%m-%dT%H:%M:%S+08:00"),
        "serial_sha256_12": serial_hash,
        "sdk": int(sdk),
        "abi": abi,
        "host_page_bytes": int(page),
        "current_user": int(user),
        "package": package,
        "apk_sha256": apk_sha_dev,
        "packages": pkgs,
        "active_uml": active_uml,
        "forwards": forwards,
        "reverses": reverses,
        "leftover_trials": leftover_trials,
        **safety,
        "settings": settings,
        "wakefulness": dozing,
        "focus_summary": "AOD" if "AOD" in focus else ("launcher" if "launcher" in focus else ("QA" if package in focus else "other")),
        "instance_states": inst_states,
        "file_count": len(file_map),
        "files_sha256_digest": files_digest,
        "files": file_map,
    }


def compare_snapshots(before, snap):
    keys = (
        "serial_sha256_12", "sdk", "abi", "host_page_bytes", "current_user",
        "package", "apk_sha256", "packages", "active_uml", "forwards", "reverses",
        "leftover_trials", "instance_states", "file_count", "files_sha256_digest", "files",
    )
    return [key for key in keys if snap.get(key) != before.get(key)]


class LoggedPhone(qa.Phone):
    def __init__(self, adb, purpose, out_dir):
        super().__init__(adb, purpose)
        self.out_dir = Path(out_dir)
        self.boot_seq = 0

    def idle(self):
        super().idle()
        require(not adb_sh(self.adb, "pidof libuml_kernel_full.so libuml_kernel.so libuml_stub_full.so || true"),
                "Active UML process")
        require("ServiceRecord{" not in adb_sh(self.adb, f"dumpsys activity services {shlex.quote(self.package)}"),
                "Active service")

    def private(self, script, timeout=30):
        if "um.standalone=1" not in script:
            return super().private(script, timeout)
        self.boot_seq += 1
        safety = check_safety(lambda cmd, t=30: adb_sh(self.adb, cmd, timeout=t))
        proc = sp.run(
            [self.adb, "-d", "shell", shlex.join(["run-as", self.package, "sh", "-c", script])],
            stdout=sp.PIPE, stderr=sp.STDOUT, timeout=timeout, check=False,
        )
        (self.out_dir / f"boot-{self.boot_seq}.log").write_bytes(proc.stdout)
        (self.out_dir / f"boot-{self.boot_seq}-safety.json").write_text(
            json.dumps(safety, indent=2) + "\n", encoding="utf8"
        )
        if proc.returncode:
            raise sp.CalledProcessError(proc.returncode, "UML", output=proc.stdout)
        return proc.stdout.decode("utf8", "replace")


def run_trial(name, *, adb, purpose, apk_path, trial_dir, out_dir, attempt=1, phone_factory=LoggedPhone):
    trial_dir = Path(trial_dir)
    spec, record = qa.validate(trial_dir)
    run_out = Path(out_dir) / f"phone-{name}-{attempt}"
    run_out.mkdir(parents=True, exist_ok=False)
    phone = phone_factory(adb, purpose, run_out)
    base = phone.preflight(Path(apk_path))
    nonce = secrets.token_hex(16)
    rows = []
    (run_out / "location.json").write_text(
        json.dumps({"leaf": phone.leaf, "trial": trial_dir.name, "raw_sha256": record["image"]}, indent=2) + "\n",
        encoding="utf8",
    )
    t0 = time.monotonic()
    try:
        phone.stage(trial_dir, record)
        for number in qa.passes(spec, False):
            row = phone.boot(base, spec, nonce, number, False)
            rows.append(row)
            (run_out / f"boot-{number}.json").write_text(json.dumps(row, indent=2) + "\n", encoding="utf8")
            print(json.dumps({"trial": name, **row}), flush=True)
            if not row["passed"]:
                break
    finally:
        phone.release()
    result = {
        "trial": name,
        "host_page_bytes": 4096,
        "image": record["image"],
        "boots": rows,
        "passed": qa.complete(spec, rows, False),
        "released": not phone.owned,
        "total_seconds": round(time.monotonic() - t0, 3),
        "at": time.strftime("%Y-%m-%dT%H:%M:%S+08:00"),
    }
    (run_out / "result.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf8")
    return result["passed"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("before", "void", "nixos", "after"))
    parser.add_argument("--adb", default=os.environ.get("ADB", "adb"))
    parser.add_argument("--purpose", choices=("w04", "w0211"), default="w04")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, required=True)
    parser.add_argument("--trial-dir", type=Path)
    parser.add_argument("--expected-instances", type=int)
    parser.add_argument("--attempt", type=int, default=1)
    args = parser.parse_args()

    package = qa.QA + args.purpose
    args.out_dir.mkdir(parents=True, exist_ok=True)
    if args.action in ("before", "after"):
        snap = snapshot(
            lambda *a, timeout=30: adb_cmd(args.adb, *a, timeout=timeout),
            lambda cmd, timeout=30: adb_sh(args.adb, cmd, timeout=timeout),
            lambda cmd, timeout=60: run_as(args.adb, package, cmd, timeout=timeout),
            package=package,
            apk_path=args.apk,
            expected_instances=args.expected_instances,
        )
        (args.out_dir / f"{args.action}.json").write_text(
            json.dumps(snap, indent=2, ensure_ascii=False) + "\n", encoding="utf8"
        )
        if args.action == "after":
            before = json.loads((args.out_dir / "before.json").read_text(encoding="utf8"))
            diffs = compare_snapshots(before, snap)
            require(not diffs, f"Baseline drift detected: {diffs}")
            print("AFTER_MATCHES_BEFORE=True", "SETTINGS_EQUAL=", snap["settings"] == before["settings"])
        print(json.dumps({k: v for k, v in snap.items() if k != "files"}, indent=2, ensure_ascii=False))
    else:
        require(args.trial_dir is not None, "--trial-dir is required for void/nixos actions")
        ok = run_trial(
            args.action,
            adb=args.adb,
            purpose=args.purpose,
            apk_path=args.apk,
            trial_dir=args.trial_dir,
            out_dir=args.out_dir,
            attempt=args.attempt,
        )
        raise SystemExit(0 if ok else 1)


if __name__ == "__main__":
    main()
