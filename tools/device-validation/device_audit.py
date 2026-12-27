#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only device baseline audit and isolated UML trial runner.

Uses only an already installed isolated QA host (qa.w04 or qa.w0211) and random
private cache/trial-<hex> directories. Never writes to files/, shared_prefs/,
no_backup/, user instances, UI, or settings. Identifies the one lab
phone by a fixed alias. The transport and serial stay in process memory.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import stat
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
DEVICE_ALIAS = "qa-arm64-01"
REPO = HERE.parents[1]


def require(cond, msg):
    if not cond:
        raise RuntimeError(msg)


def external_directory(directory):
    """Check every existing component before creating even the first directory."""
    raw = Path(directory)
    path = Path(os.path.abspath(raw))
    require(path != Path(path.anchor) and not path.is_relative_to(REPO),
            "Choose a dedicated evidence directory outside the checkout")
    require(raw.resolve() == path, "Redirected evidence path")
    for part in (*reversed(path.parents), path):
        require(part.name.casefold() != ".git", "Repository metadata is not an evidence directory")
        try:
            info = part.lstat()
        except FileNotFoundError:
            continue
        require(stat.S_ISDIR(info.st_mode) and
                not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
                "Linked or non-directory evidence path")
        require(not os.path.lexists(part / ".git"), "Evidence inside a Git checkout")
    return path


def write_new(path, data):
    path = Path(path)
    parent = external_directory(path.parent)
    # Never follow an existing file link, hard link or overwrite a prior receipt.
    with (parent / path.name).open("xb") as stream:
        stream.write(data if isinstance(data, bytes) else
                     (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf8"))


def check_cold_host(out, size):
    require(all(shutil.which(tool) for tool in ("debugfs", "e2fsck")),
            "NixOS cold restore requires debugfs and e2fsck on the host")
    qa.nixos.require_disk_headroom(out, 2 * size + 64 * 1024**2, "cold backup and inspection")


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


def online_transport(adb):
    devices = [line.split() for line in adb_cmd(adb, "devices", "-l").splitlines()
               if line.strip() and not line.startswith(("*", "List of devices"))]
    require(len(devices) == 1 and len(devices[0]) >= 3 and devices[0][1] == "device",
            "Expected exactly one online device")
    ids = [field.split(":")[1] for field in devices[0] if re.fullmatch(r"transport_id:[1-9]\d*", field)]
    require(len(ids) == 1, "Missing or ambiguous device transport")
    return devices[0][0], ids[0]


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


def complete_settings(settings):
    lines = settings.splitlines() if isinstance(settings, str) else []
    return len(lines) == 5 and all(line.strip() for line in lines)


def snapshot(phone, *, apk_path, expected_instances=None):
    package = phone.package
    sh_fn = phone.shell
    run_as_fn = phone.private
    phone.check_identity()
    pkgs = [line for line in sh_fn("pm list packages -u | grep orchestella || true").splitlines() if line.strip()]
    require(pkgs == [f"package:{package}"], f"Unexpected orchestella packages: {pkgs}")
    instr = [line for line in sh_fn("pm list instrumentation | grep orchestella || true").splitlines() if line.strip()]
    require(not instr, f"Unexpected instrumentation: {instr}")
    forwards = phone.call("forward", "--list")
    reverses = phone.call("reverse", "--list")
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
        "wm user-rotation && settings get system user_rotation && "
        "settings get system accelerometer_rotation && settings get system font_scale && "
        "settings get system screen_off_timeout"
    )
    require(complete_settings(settings), "Incomplete settings snapshot, manual review required")
    focus = sh_fn("dumpsys window | grep mCurrentFocus || true")
    power_out = _ignore_pipe_noise(sh_fn("dumpsys power 2>/dev/null || true"))
    wake_match = re.search(r"mWakefulness=\S+", power_out)
    dozing = wake_match.group(0) if wake_match else ""

    # Retain no_backup alongside user volumes and preferences.
    files_raw = run_as_fn(
        "find files shared_prefs no_backup -type f -exec sha256sum {} +",
        timeout=600,
    )
    file_map = {}
    for line in files_raw.splitlines():
        parts = line.split(None, 1)
        require(len(parts) == 2 and re.fullmatch("[a-f0-9]{64}", parts[0]) and
                parts[1].startswith(("files/", "shared_prefs/", "no_backup/")) and parts[1] not in file_map,
                "Invalid or duplicate file in device inventory")
        file_map[parts[1]] = parts[0]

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
    phone.check_identity()
    return {
        "at": time.strftime("%Y-%m-%dT%H:%M:%S+08:00"),
        "device_alias": DEVICE_ALIAS,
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
        "device_alias", "sdk", "abi", "host_page_bytes", "current_user",
        "package", "apk_sha256", "packages", "active_uml", "forwards", "reverses",
        "leftover_trials", "instance_states", "file_count", "files_sha256_digest", "files", "settings",
    )
    changes = [key for key in keys if key not in before or key not in snap or snap[key] != before[key]]
    if "settings" not in changes and not complete_settings(snap["settings"]):
        changes.append("settings")
    return changes


class LoggedPhone(qa.Phone):
    def __init__(self, adb, purpose, out_dir=None):
        super().__init__(adb, purpose)
        self.out_dir = external_directory(out_dir) if out_dir is not None else None
        self._identity = online_transport(adb)
        self.target = ("-t", self._identity[1])
        self.boot_seq = 0

    def check_identity(self):
        require(online_transport(self.adb) == self._identity, "Device or transport changed during audit")

    def call(self, *args, timeout=30):
        output = super().call(*args, timeout=timeout)
        require(self._identity[0] not in output, "Device identifier in command output")
        return output

    def shell(self, script):
        return self.call("shell", script)

    def idle(self):
        self.check_identity()
        super().idle()
        require(not self.shell("pidof libuml_kernel_full.so libuml_kernel.so libuml_stub_full.so || true"),
                "Active UML process")
        require("ServiceRecord{" not in self.shell(f"dumpsys activity services {shlex.quote(self.package)}"),
                "Active service")

    def private(self, script, timeout=30):
        if "um.standalone=1" not in script:
            return super().private(script, timeout)
        self.boot_seq += 1
        require(self.out_dir is not None, "Missing trial output directory")
        safety = check_safety(self.shell)
        proc = sp.run(
            [self.adb, *self.target, "shell", shlex.join(["run-as", self.package, "sh", "-c", script])],
            stdout=sp.PIPE, stderr=sp.STDOUT, timeout=timeout, check=False,
        )
        self.check_identity()
        require(self._identity[0].encode() not in proc.stdout, "Device identifier in trial output")
        write_new(self.out_dir / f"boot-{self.boot_seq}.log", proc.stdout)
        write_new(self.out_dir / f"boot-{self.boot_seq}-safety.json", safety)
        if proc.returncode:
            raise sp.CalledProcessError(proc.returncode, "UML", output=proc.stdout)
        return proc.stdout.decode("utf8", "replace")

    def stage(self, directory, record):
        self.idle()
        check_safety(self.shell)
        super().stage(directory, record)

    def cold_backup(self, size):
        """Only the stopped, disposable NixOS fixture is eligible for this transfer."""
        require(self.owned and self.boot_seq == 2, "Cold backup requires two completed boots")
        self.idle()
        check_safety(self.shell)
        out = external_directory(self.out_dir / "cold")
        check_cold_host(out, size)
        source = self.leaf + "/disk"
        require(self.private(f"test ! -L {source} && stat -c %s {source}") == str(size),
                "Unexpected source disk size")
        raw = self.private(f"sha256sum {source}", timeout=480).split()[0]
        require(re.fullmatch("[0-9a-f]{64}", raw), "Invalid source digest")
        out.mkdir()
        packed = external_directory(out) / "root.ext4.gz"
        with packed.open("xb") as target:
            sp.run([self.adb, *self.target, "exec-out", "run-as", self.package, "gzip", "-c", source],
                   stdout=target, stderr=sp.PIPE, check=True, timeout=1800)
        self.idle()
        receipt = dict(image=raw, gzip=qa.digest(packed), size=size)
        closure = qa.nixos.inspect_cold_image(
            packed, raw, size, boot1_log=(self.out_dir / "boot-1.log").read_text("utf8", errors="replace"),
            temp_dir=out)
        write_new(out / "verified.json", dict(receipt, **closure))
        return out, receipt


def run_trial(name, *, adb, purpose, apk_path, trial_dir, out_dir, attempt=1, phone_factory=LoggedPhone):
    require(name in ("void", "nixos") and type(attempt) is int and attempt >= 1,
            "Invalid audit action or attempt")
    out_dir = external_directory(out_dir)
    trial_dir = Path(trial_dir)
    spec, record = qa.validate(trial_dir)
    qa.verify_audit_profile(name, spec, record)
    run_out = out_dir / f"phone-{name}-{attempt}"
    run_out.mkdir(parents=True, exist_ok=False)
    if name == "nixos":
        check_cold_host(run_out, record["size"])
    phone = phone_factory(adb, purpose, run_out)
    base = phone.preflight(Path(apk_path))
    nonce = secrets.token_hex(16)
    rows = []
    restored = None
    backup = None
    write_new(run_out / "location.json",
              {"leaf": phone.leaf, "trial": name, "raw_sha256": record["image"]})
    t0 = time.monotonic()
    try:
        phone.stage(trial_dir, record)
        for number in qa.passes(spec, False):
            if name == "nixos" and number == 3:
                directory, backup = phone.cold_backup(record["size"])
                restored = phone_factory(adb, purpose, run_out)
                phone.check_identity()
                require(phone.target == restored.target and phone.leaf != restored.leaf,
                        "Restore needs a separate disk on the original transport")
                require(restored.preflight(Path(apk_path)) == base, "Host changed before restore")
                restored.boot_seq = 2
                write_new(run_out / "restore.json", {"leaf": restored.leaf, **backup})
                restored.stage(directory, backup)
            row = (restored or phone).boot(base, spec, nonce, number, False)
            rows.append(row)
            write_new(run_out / f"boot-{number}.json", row)
            print(json.dumps({"trial": name, **row}), flush=True)
            if not row["passed"]:
                break
    finally:
        try:
            if restored is not None:
                restored.release()
        finally:
            phone.release()
    result = {
        "device_alias": DEVICE_ALIAS,
        "trial": name,
        "host_page_bytes": 4096,
        "image": record["image"],
        "boots": rows,
        "backup": backup,
        "passed": qa.complete(spec, rows, False) and (name != "nixos" or restored is not None),
        "released": not phone.owned and (restored is None or not restored.owned),
        "total_seconds": round(time.monotonic() - t0, 3),
        "at": time.strftime("%Y-%m-%dT%H:%M:%S+08:00"),
    }
    write_new(run_out / "result.json", result)
    return result["passed"] and result["released"]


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

    args.out_dir = external_directory(args.out_dir)
    if args.action in ("before", "after"):
        require(args.trial_dir is None, "Do not supply a trial for a snapshot")
        target = args.out_dir / f"{args.action}.json"
        require(not os.path.lexists(target), "Audit output already exists")
        if args.action == "after":
            prior = args.out_dir / "before.json"
            require(not prior.is_symlink() and prior.is_file(), "Missing prior snapshot")
            before = json.loads(prior.read_text(encoding="utf8"))
            require(before.get("device_alias") == DEVICE_ALIAS, "Wrong or missing device alias")
        args.out_dir.mkdir(parents=True, exist_ok=True)
        snap = snapshot(LoggedPhone(args.adb, args.purpose), apk_path=args.apk,
                        expected_instances=args.expected_instances)
        write_new(target, snap)
        if args.action == "after":
            diffs = compare_snapshots(before, snap)
            require(not diffs, f"Baseline drift detected: {diffs}. Manual review required, no changes reverted.")
            print("AFTER_MATCHES_BEFORE=True")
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
