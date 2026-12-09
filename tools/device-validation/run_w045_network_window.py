#!/usr/bin/env python3
"""Controlled W04.5 network stability window runner (SHM / ZRLE, Wi-Fi cycle or soak)."""

from __future__ import annotations

import argparse
import datetime
import json
import os
import re
import secrets
import subprocess
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gui_desktop_acceptance as gda

QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
QA_TEST_PACKAGE = "io.github.nyzeep.orchestella.qa.w04.test"
PROBE_RUNNER = f"{QA_TEST_PACKAGE}/io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe"

LOG_EVENT_PATTERNS = [
    ("ready", re.compile(r"W045NetworkProbe:\s*ready\s+elapsed_ms=(\d+)\s+transport=(\S+)")),
    ("network_status", re.compile(r"OrchestellaUmlNetwork:.*status=(\S+)")),
    ("audio_connected", re.compile(r"audio-relay.*transport-ready.*attempt=(\d+)")),
    ("audio_eof", re.compile(r"audio-relay.*transport-ended\s+(.*)")),
    ("audio_error", re.compile(r"audio-relay.*transport-failed.*attempt=(\d+)\s+(\S+)")),
    ("audio_consumer", re.compile(r"audio-relay.*consumer-attached.*replaced=(\S+)")),
    ("display_resize", re.compile(r"OrchestellaResizeBench:\s*gen=(\d+)\s+size=(\S+)\s+.*totalMs=(\d+)")),
]


def _run(cmd, *, timeout=30, check=False):
    return subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        check=check,
    )


def _adb_base(adb_path, serial):
    base = [adb_path]
    if serial:
        base += ["-s", serial]
    return base


def _adb_shell(adb_path, serial, shell_cmd, *, timeout=30):
    return _run(_adb_base(adb_path, serial) + ["shell", shell_cmd], timeout=timeout)


def _get_setting(adb_path, serial, namespace, key):
    res = _adb_shell(adb_path, serial, f"settings get {namespace} {key}")
    val = res.stdout.strip()
    return val if res.returncode == 0 and val and val != "null" else None


def _put_setting(adb_path, serial, namespace, key, value):
    if value is None:
        return True
    res = _adb_shell(adb_path, serial, f"settings put {namespace} {key} {value}")
    return res.returncode == 0


def _snapshot_settings(adb_path, serial):
    return {
        "global.stay_on_while_plugged_in": _get_setting(adb_path, serial, "global", "stay_on_while_plugged_in"),
        "system.accelerometer_rotation": _get_setting(adb_path, serial, "system", "accelerometer_rotation"),
        "system.user_rotation": _get_setting(adb_path, serial, "system", "user_rotation"),
        "global.wifi_on": _get_setting(adb_path, serial, "global", "wifi_on"),
    }


def _restore_settings(adb_path, serial, before):
    restored = {}
    for full_key, expected in before.items():
        if expected is None:
            restored[full_key] = False
            continue
        ns, key = full_key.split(".", 1)
        if full_key == "global.wifi_on":
            cmd = "svc wifi enable" if expected == "1" else "svc wifi disable"
            _adb_shell(adb_path, serial, cmd)
            time.sleep(1.5)
        else:
            _put_setting(adb_path, serial, ns, key, expected)
        actual = _get_setting(adb_path, serial, ns, key)
        restored[full_key] = actual == expected
    return restored


def _snapshot_processes(adb_path, serial):
    res = _adb_shell(adb_path, serial, "ps -ef")
    groups = {}
    for line in res.stdout.splitlines():
        if "libuml_kernel" in line:
            key = "guest"
        elif "libuml_passt" in line:
            key = "passt"
        elif "libuml_net" in line:
            key = "helper"
        elif "libuml_vk_host" in line:
            key = "gpu_host"
        else:
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1].isdigit():
            groups.setdefault(key, []).append(int(parts[1]))
    return groups


def _apk_sha256(adb_path, serial, package):
    p = _adb_shell(adb_path, serial, f"pm path {package}").stdout.strip()
    if not p.startswith("package:"):
        return None
    apk_path = p.splitlines()[0].split("package:", 1)[1].strip()
    out = _adb_shell(adb_path, serial, f"sha256sum {apk_path}").stdout.strip()
    return out.split()[0] if out else None


def _elapsed_ms(adb_path, serial):
    out = _adb_shell(adb_path, serial, "cat /proc/uptime").stdout.strip()
    if not out:
        return None
    try:
        return int(float(out.split()[0]) * 1000)
    except ValueError:
        return None


def _parse_log_events(lines):
    events = []
    for line in lines:
        for name, pattern in LOG_EVENT_PATTERNS:
            m = pattern.search(line)
            if m:
                events.append({"event": name, "value": list(m.groups())})
                break
    return events


def _default_adb():
    for env_key in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        sdk = os.environ.get(env_key)
        if sdk:
            exe = "adb.exe" if os.name == "nt" else "adb"
            candidate = Path(sdk) / "platform-tools" / exe
            if candidate.is_file():
                return str(candidate)
    return "adb"


def main(argv=None):
    parser = argparse.ArgumentParser(description="Run W04.5 controlled network stability probe.")
    parser.add_argument("--adb", default=_default_adb())
    parser.add_argument("--serial", default=None)
    parser.add_argument("--device-alias", default="device-4k")
    parser.add_argument("--instance-id", required=True)
    parser.add_argument("--transport", choices=("shm", "zrle"), required=True)
    parser.add_argument("--seconds", type=int, default=30)
    parser.add_argument("--cycle-wifi", action="store_true")
    parser.add_argument("--cycle-delay-s", type=float, default=3.0)
    parser.add_argument("--down-seconds", type=float, default=6.0)
    parser.add_argument("--studio-sha", default="unknown")
    parser.add_argument("--evidence-dir", required=True)
    args = parser.parse_args(argv)

    ev_dir = Path(args.evidence_dir).resolve()
    repo_root = Path(__file__).resolve().parents[2]
    try:
        ev_dir.relative_to(repo_root)
    except ValueError:
        pass
    else:
        raise SystemExit("ERROR: --evidence-dir must be outside the Git repository")
    ev_dir.mkdir(parents=True, exist_ok=True)

    page_out = _adb_shell(args.adb, args.serial, "getconf PAGESIZE").stdout.strip()
    host_page_bytes = int(page_out) if page_out.isdigit() else None
    before_settings = _snapshot_settings(args.adb, args.serial)
    run_token = secrets.token_hex(16)
    display_shm_arg = "true" if args.transport == "shm" else "false"

    receipt = {
        "device_alias": args.device_alias,
        "transport_requested": args.transport,
        "cycle_requested": bool(args.cycle_wifi),
        "diagnostic_only": False,
        "utc_start": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "host_page_bytes": host_page_bytes,
        "main_apk_sha256": _apk_sha256(args.adb, args.serial, QA_PACKAGE),
        "test_apk_sha256": _apk_sha256(args.adb, args.serial, QA_TEST_PACKAGE),
        "studio_sha": args.studio_sha,
        "before": before_settings,
        "actions": [],
        "log_events": [],
        "armed": False,
        "probe_record": {},
        "network": {},
        "stop": {},
        "processes_after_probe": {},
        "after": {},
        "restored": {},
    }

    log_lines = []
    ready_event = threading.Event()
    stop_logcat = threading.Event()
    logcat_proc = None
    instr_output = ""

    try:
        _put_setting(args.adb, args.serial, "global", "stay_on_while_plugged_in", "3")
        _adb_shell(args.adb, args.serial, "logcat -c")

        logcat_cmd = _adb_base(args.adb, args.serial) + [
            "logcat",
            "-v",
            "epoch",
            "W045NetworkProbe:I",
            "W04DesktopProbe:I",
            "OrchestellaUmlNetwork:I",
            "OrchestellaUml:I",
            "OrchestellaResizeBench:I",
            "*:S",
        ]
        logcat_proc = subprocess.Popen(
            logcat_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

        def _drain_logcat():
            assert logcat_proc.stdout is not None
            for line in logcat_proc.stdout:
                line = line.rstrip("\r\n")
                log_lines.append(line)
                if "W045NetworkProbe: ready" in line:
                    ready_event.set()
                if stop_logcat.is_set():
                    break

        t_log = threading.Thread(target=_drain_logcat, daemon=True)
        t_log.start()

        instr_cmd = _adb_base(args.adb, args.serial) + [
            "shell",
            "am",
            "instrument",
            "-w",
            "-e",
            "phase",
            "network",
            "-e",
            "run_token",
            run_token,
            "-e",
            "instance_id",
            args.instance_id,
            "-e",
            "display_shm",
            display_shm_arg,
            "-e",
            "network_seconds",
            str(args.seconds),
            PROBE_RUNNER,
        ]
        instr_proc = subprocess.Popen(
            instr_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

        if ready_event.wait(timeout=180.0):
            receipt["armed"] = True
            if args.cycle_wifi:
                time.sleep(args.cycle_delay_s)
                for action_cmd, setting_expect, wait_after in (
                    ("disable", "0", args.down_seconds),
                    ("enable", "1", 0.0),
                ):
                    entry = {
                        "command": action_cmd,
                        "elapsed_before_ms": _elapsed_ms(args.adb, args.serial),
                        "processes_before": _snapshot_processes(args.adb, args.serial),
                    }
                    _adb_shell(args.adb, args.serial, f"svc wifi {action_cmd}")
                    time.sleep(0.5)
                    entry["elapsed_after_ms"] = _elapsed_ms(args.adb, args.serial)
                    entry["wifi_setting"] = _get_setting(args.adb, args.serial, "global", "wifi_on")
                    entry["processes_after"] = _snapshot_processes(args.adb, args.serial)
                    receipt["actions"].append(entry)
                    if wait_after > 0:
                        time.sleep(wait_after)

        instr_output, _ = instr_proc.communicate(timeout=args.seconds + 240)
        (ev_dir / "instrument.log").write_text(instr_output, encoding="utf-8")

        probe_json = None
        for line in instr_output.splitlines():
            marker = "INSTRUMENTATION_RESULT: w04_desktop_result="
            if marker in line:
                raw_json = line.split(marker, 1)[1].strip()
                if raw_json:
                    probe_json = json.loads(raw_json)
                    break
        if probe_json is None:
            raw_res = _adb_shell(args.adb, args.serial, f"run-as {QA_PACKAGE} cat files/w04-desktop-probe-result.json")
            if raw_res.returncode == 0 and raw_res.stdout.strip():
                probe_json = json.loads(raw_res.stdout)
        if isinstance(probe_json, dict):
            receipt["probe_record"] = {
                "phase": probe_json.get("phase"),
                "status": probe_json.get("status"),
                "error": probe_json.get("error"),
                "failed_stage": probe_json.get("failed_stage"),
                "requested_display_shm": probe_json.get("requested_display_shm"),
                "display_transport": probe_json.get("display_transport"),
            }
            phases = probe_json.get("phases") or {}
            receipt["network"] = phases.get("network") or {}
            receipt["stop"] = phases.get("stop") or {}
            (ev_dir / "probe-raw.json").write_text(
                json.dumps(probe_json, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
                encoding="utf-8",
            )
    finally:
        stop_logcat.set()
        if logcat_proc is not None:
            try:
                logcat_proc.terminate()
                logcat_proc.wait(timeout=3)
            except Exception:
                try:
                    logcat_proc.kill()
                except Exception:
                    pass
        time.sleep(1.0)
        receipt["processes_after_probe"] = _snapshot_processes(args.adb, args.serial)
        receipt["restored"] = _restore_settings(args.adb, args.serial, before_settings)
        receipt["after"] = _snapshot_settings(args.adb, args.serial)
        receipt["log_events"] = _parse_log_events(log_lines)
        receipt["verdict"] = gda.evaluate_network_window(receipt)

        forbidden = [args.serial] if args.serial else []
        sanitized_receipt = gda.sanitize_uml_value(receipt, forbidden_literals=forbidden)
        (ev_dir / "network-window.json").write_text(
            json.dumps(sanitized_receipt, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        sanitized_logs = [gda.sanitize_uml_text(l, forbidden_literals=forbidden) for l in log_lines]
        (ev_dir / "logcat-summary.txt").write_text("\n".join(sanitized_logs) + "\n", encoding="utf-8")

    print(json.dumps(receipt["verdict"], ensure_ascii=True))
    return 0 if receipt["verdict"]["status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
