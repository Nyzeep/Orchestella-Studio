#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""G-08 GUI desktop acceptance probes (desktop-labwc on a real device).

Covers the seven device-window acceptance sections:

  1. profile lifecycle  INSTALL -> START -> STATUS (bridge FEATURES commands)
  2. compositor runtime labwc process + wayland-0 socket + core units (guest
     probes; DW-03 manager split: compositor/wayvnc answer to the guest's
     persistent user manager via systemctl --user with
     XDG_RUNTIME_DIR=/run/user/<uid>, the relays stay on the system manager)
  3. wayvnc capture generation + presentation-gate first frame (STATUS evidence
     and the awaiting-frame -> ready transition performed by the app itself)
  4. display channel E2E STATUS evidence + wayvnc RFB byte diversity (guest probe)
  5. audio relay unit state + host per-instance socket attachment + PCM counting
     (no audio-quality judgment; includes the desktop-labwc pulseaudio check:
     profilectl PACKAGES ships pulseaudio since DW-04, so a missing package is
     a regular missing-item failure now, not a recorded known gap. The honest
     boundary stays: PCM byte counts are presence evidence only, audio quality
     is never judged)
  6. GPU gpuAccelerationEnabled=true launch -> structured log reason assertion
     ("gpu-acceleration state=<State> reason=<GpuFallbackReason> ..." from
     QemuInstanceLauncher). Two honest acceptance gates: ACTIVE passes the real
     3D/VirGL gate; FALLBACK reason=QEMU_DEVICE_MODEL_UNSUPPORTED (the packaged
     QEMU binary deterministically lacks the gl device model) passes as the
     expected 2D downgrade (GPU_EXPECTED_2D_FALLBACK) and never claims 3D
     acceleration; any other FALLBACK reason (NATIVE_UNAVAILABLE / INIT_FAILED)
     fails the real-3D gate. On a native-packaged device the guest glmark2
     benchmark (Ticket58 acceptance surface) runs when --gpu-benchmark is set
  7. pointer capture / IME / dual-mode manual walkthrough checklist (YAML)

Channel ownership boundary (read before running on a GUI instance): QEMU serves
one client per chardev socket (QemuLaunchSpec server=on) and the app holds the
terminal stream from session start (PersistentTerminalSessionPool pump) and the
control channel from the first screen entry (BridgeConnector serveSession). This
script probes that empirically: the control channel must answer an authenticated
HELLO, otherwise the guest-side sections are reported as blocked missing items
(never silently skipped), while the always-available surfaces (logcat structured
evidence, the app-owned @orchestella-audio-<id12>-<gen8> consumer socket) are still harvested.
Best window for a full scripted run: right after the instance starts, before any
screen is opened. A takeover that displaces an app-owned client kills that app
connection (re-enter the terminal/desktop screen afterwards to reattach).

Discipline: device alias only (never Build.MODEL, never the serial, never the
bridge token in any recorded output); fixed command payloads; bounded timeouts;
fail-fast preconditions with an explicit missing-item checklist; --json
evidence. The script never sends CONFIRM-FRAME itself: the presentation-gate
first-frame confirmation must come from the real DesktopActivity surface path.

Exit codes: 0 pass, 1 acceptance failure, 2 blocked / missing preconditions.
"""
from __future__ import annotations

import argparse
import base64
from contextlib import suppress
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import PurePosixPath, Path
import re
import secrets
import shlex
import shutil
import socket
import subprocess
import sys
import time

sys.dont_write_bytecode = True
_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)
import qa_package_guard as qa_guard

PACKAGE = "io.github.nyzeep.orchestella"
PROFILE = "desktop-labwc"
# desktop-labwc systemd units; the guest readiness gate slices [:3], the audio
# relay is best-effort with Restart=always (profilectl.start_profile) and is
# excluded from the ready gate: confirm-frame re-checks only the first three
# display units before committing state=ready, while the audio-relay state is
# reported independently and never blocks the presentation gate.
UNITS = (
    "orchestella-desktop-compositor.service",
    "orchestella-desktop-wayvnc.service",
    "orchestella-display-relay.service",
    "orchestella-audio-relay.service",
)
GUEST_IDENTITY_PREAMBLE = (
    'QA_USER=$(cat /etc/orchestella/instance-user 2>/dev/null); '
    'U=$(id -u -- "$QA_USER" 2>/dev/null); export QA_USER U; '
)
CONSUMER_SOCKET = "droidlayer-audio"
AUDIO_SOCKET_PREFIX = "orchestella-audio-"
CONTROL_SOCKET_PREFIX = "droidlayer-control-"
TERMINAL_SOCKET_PREFIX = "droidlayer-terminal-"
GOOD_STATES = ("awaiting-frame", "ready")


def short_audio_instance_id(instance_id):
    normalized = re.sub(r"[^a-z0-9]", "", str(instance_id or "").lower())
    return normalized[:12] or "unknown"


def audio_socket_prefix(instance_id):
    return AUDIO_SOCKET_PREFIX + short_audio_instance_id(instance_id)


def audio_socket_value(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9._-]{1,96}", value):
        raise Rejected("AUDIO_SOCKET_REJECTED")
    return value


def resolve_audio_socket(args, relay_events=()):
    explicit = getattr(args, "audio_socket", None)
    if explicit is not None:
        return audio_socket_value(explicit)
    prefix = audio_socket_prefix(args.instance_id)
    for event in reversed(list(relay_events)):
        if event.get("source") != "audio-relay" or event.get("event") != "consumer-listening":
            continue
        match = re.search(r"\bsocket=([A-Za-z0-9._-]{1,96})\b", event.get("detail", ""))
        if match:
            candidate = match.group(1)
            if candidate == prefix or candidate.startswith(prefix + "-"):
                return candidate
    return prefix


def control_socket_name(instance_id):
    return CONTROL_SOCKET_PREFIX + instance_id


def terminal_socket_name(instance_id):
    return TERMINAL_SOCKET_PREFIX + instance_id
BAD_STATES = ("failed", "cancelled")
GPU_LOG_RE = re.compile(
    r"gpu-acceleration state=(ACTIVE|FALLBACK|DISABLED) "
    r"reason=(NONE|NATIVE_UNAVAILABLE|INIT_FAILED|QEMU_DEVICE_MODEL_UNSUPPORTED) "
    r"code=(-?[0-9]+) device=([\w-]+) quotaMb=([0-9]+) robustness=(true|false)")
GPU_DEVICE_BY_STATE = {"ACTIVE": "virtio-gpu-gl-device",
                       "FALLBACK": "virtio-gpu-device",
                       "DISABLED": "virtio-gpu-device"}
AUDIO_RELAY_RE = re.compile(r"audio-relay ([\w-]+) ([ -~]{1,120})$")
AUDIO_PROBE_RE = re.compile(r"audio-probe phase=([A-Z_]+) ([ -~]{1,160})$")
QEMU_LAUNCH_RE = re.compile(r"Launching QEMU process with sanitized arguments")
FEATURE_ACTION_RE = re.compile(r"[A-Za-z]+")
FEATURE_ERROR_REASONS = {
    "malformed-handshake", "unauthorized", "unsupported-version", "malformed-command",
    "unsupported-feature-version", "unsupported-feature-command", "features-unavailable",
    "display-confirm-unavailable", "power-unavailable", "resize-unavailable",
    "notify-unavailable", "open-url-unavailable", "display-unavailable",
    "clipboard-unavailable", "payload-too-large",
}
STATUS_KEYS = (
    "version", "profile", "state", "installed", "reason", "phase", "generation",
    "capture", "protocols", "renderer", "transport", "capture_generation",
    "capture_width", "capture_height", "width", "height", "input", "exposed",
    "job_active", "units_version", "updated_at", "verified_boot", "health", "user",
    # DW-08: audio closure fields reported separately from the display chain.
    "audio_relay", "audio_relay_reason",
)
COMPOSITOR_EVIDENCE_KEYS = ("guest_uid", "wayland_display", "audio_relay_substate",
                            "audio_relay_nrestarts", "audio_relay_active",
                            "audio_chardev", "pulseaudio_status")
# The wayvnc RFB frame-diversity probe runs as a fixed python3 payload over the
# guest console; it counts bytes served on the wayvnc socket (no pixels, no
# quality judgment) and prints one bounded result line.
DISPLAY_PROBE_PY = b"""\
import socket, sys, time
path, seconds = sys.argv[1], float(sys.argv[2])
client = socket.socket(socket.AF_UNIX)
client.settimeout(1.0)
client.connect(path)
total, end = 0, time.monotonic() + seconds
while time.monotonic() < end:
    try:
        data = client.recv(65536)
    except Exception:
        continue
    if not data:
        break
    total += len(data)
client.close()
print("RFB_BYTES %d" % total)
"""
DISPLAY_PROBE_B64 = base64.b64encode(DISPLAY_PROBE_PY).decode("ascii")

MISSING = []  # aggregated missing-item checklist entries


class Rejected(Exception):
    """Fixed reason codes only; never attach token, serial or OS error text."""


def note_missing(item_id, reason, remediation):
    entry = {"id": item_id, "reason": reason, "remediation": remediation}
    if entry not in MISSING:
        MISSING.append(entry)


def alias(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-z][a-z0-9-]{2,39}", value):
        raise Rejected("ALIAS_REJECTED")
    return value


def serial_value(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}", value):
        raise Rejected("SERIAL_REJECTED")
    return value


def adb_value(value):
    if not isinstance(value, (str, Path)) or not str(value):
        raise Rejected("ADB_REJECTED")
    path = Path(value)
    if not path.is_absolute() or path.name.lower() not in ("adb", "adb.exe") or not path.is_file():
        raise Rejected("ADB_REJECTED")
    return str(path)


def instance_value(value):
    if not isinstance(value, str) or not re.fullmatch(
            r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", value):
        raise Rejected("INSTANCE_ID_REJECTED")
    return value


def token_value(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
        raise Rejected("TOKEN_REJECTED")
    return value


def package_value(value):
    if (not isinstance(value, str) or len(value) > 255
            or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+", value)):
        raise Rejected("PACKAGE_REJECTED")
    return value


def output_path(root_value, relative, *, extensions=(".json",)):
    if not isinstance(root_value, (str, Path)) or not str(root_value):
        raise Rejected("ROOT_REJECTED")
    root = Path(root_value)
    if not root.is_absolute():
        raise Rejected("ROOT_REJECTED")
    if not isinstance(relative, str) or not re.fullmatch(r"[A-Za-z0-9_./-]+", relative) \
            or not relative.endswith(tuple(extensions)):
        raise Rejected("OUTPUT_REJECTED")
    parts = relative.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise Rejected("OUTPUT_REJECTED")
    path = root.joinpath(*PurePosixPath(relative).parts)
    if any(parent.is_symlink() for parent in [path, *path.parents]):
        raise Rejected("LINK_REJECTED")
    return path


def subprocess_runner(argv, timeout_seconds):
    environment = os.environ.copy()
    environment["MSYS_NO_PATHCONV"] = "1"
    try:
        result = subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=timeout_seconds,
                                shell=False, env=environment)
    except subprocess.TimeoutExpired:
        raise Rejected("ADB_TIMEOUT") from None
    except OSError:
        raise Rejected("ADB_UNAVAILABLE") from None
    if len(result.stdout) > 1024 * 1024:
        raise Rejected("ADB_OUTPUT_REJECTED")
    try:
        return result.returncode, result.stdout.decode("utf-8", errors="strict")
    except UnicodeError:
        raise Rejected("ADB_ENCODING_REJECTED") from None


class Adb:
    """Small fixed-command runner. Raw output never reaches the evidence file."""

    def __init__(self, adb, serial, *, timeout_seconds=15, runner=subprocess_runner):
        self.adb, self.serial = adb_value(adb), serial_value(serial)
        self.timeout_seconds = float(timeout_seconds)
        self.runner = runner
        self.history = []

    def run(self, label, argv, *, timeout_seconds=None, check=True):
        try:
            code, text = self.runner([self.adb, "-s", self.serial, *argv],
                                     min(float(timeout_seconds or self.timeout_seconds), 120.0))
        except Rejected as error:
            self.history.append({"command": label, "exit_code": None, "reason": str(error)})
            raise
        self.history.append({"command": label, "exit_code": code})
        if code != 0 and check:
            raise Rejected("ADB_QUERY_FAILED")
        return text

    # Fixed device-side commands only.
    def discover(self):
        return self.run("discover", ["devices", "-l"])

    def package_path(self, package):
        return self.run("package-path", ["shell", "pm", "path", package], check=False)

    def logcat(self, tag):
        return self.run("logcat-" + tag, ["logcat", "-d", "-s", tag + ":I"], timeout_seconds=30)

    def forward(self, target):
        port = self.run("forward", ["forward", "tcp:0", "localabstract:" + target]).strip()
        if not port.isdigit() or not 0 < int(port) < 65536:
            raise Rejected("FORWARD_REJECTED")
        return int(port)

    def remove_forward(self, port):
        return self.run("remove-forward", ["forward", "--remove", "tcp:" + str(port)], check=False)

    def native_library_dir(self, package):
        return self.run("native-library-dir", ["shell", "dumpsys", "package", package],
                        timeout_seconds=20, check=False)


def parse_device_list(raw):
    """Counts only; the target serial is compared but never recorded."""
    lines = raw.splitlines()
    if not lines or lines[0].strip() != "List of devices attached":
        raise Rejected("DISCOVERY_FORMAT_REJECTED")
    ready = 0
    for line in lines[1:]:
        if not line.strip():
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            ready += 1
    return {"ready_devices": ready}


def assert_device_ready(adb):
    counts = parse_device_list(adb.discover())
    if counts["ready_devices"] == 0:
        raise Rejected("NO_DEVICE")
    if counts["ready_devices"] != 1:
        raise Rejected("DEVICE_COUNT_NOT_ONE")
    return counts


def parse_gpu_lines(raw):
    lines = []
    for line in raw.splitlines():
        match = GPU_LOG_RE.search(line)
        if match:
            state, reason, code, device, quota, robustness = match.groups()
            lines.append({"state": state, "reason": reason, "code": int(code),
                          "device": device, "quota_mb": int(quota), "robustness": robustness == "true"})
    return lines


def parse_audio_events(raw):
    events = []
    for line in raw.splitlines():
        match = AUDIO_RELAY_RE.search(line)
        if match:
            events.append({"source": "audio-relay", "event": match.group(1),
                           "detail": match.group(2)})
            continue
        match = AUDIO_PROBE_RE.search(line)
        if match:
            events.append({"source": "audio-probe", "event": match.group(1).lower(),
                           "detail": match.group(2)})
    return events


def launch_observed(raw):
    return any(QEMU_LAUNCH_RE.search(line) for line in raw.splitlines())


class ChannelError(Exception):
    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class ControlChannel:
    """Authenticated bridge control channel (HELLO + FEATURES command surface).

    connect_factory returns a socket-like object (sendall/recv/settimeout/close);
    tests inject socketpair-backed fakes. The token never enters any record.
    """

    def __init__(self, connect_factory, *, reply_timeout=6.0, clock=time.monotonic):
        self.connect_factory = connect_factory
        self.reply_timeout = float(reply_timeout)
        self.clock = clock
        self.connection = None
        self.buffer = b""

    def connect(self, deadline):
        while self.clock() < deadline:
            try:
                self.connection = self.connect_factory()
                return
            except OSError:
                time.sleep(0.3)
        raise ChannelError("control-connect-timeout")

    def close(self):
        if self.connection is not None:
            try:
                self.connection.close()
            except OSError:
                pass
        self.connection = None
        self.buffer = b""

    def _readline(self, deadline):
        while self.clock() < deadline:
            if b"\n" in self.buffer:
                line, self.buffer = self.buffer.split(b"\n", 1)
                return line.decode("ascii", "replace").strip("\r")
            try:
                data = self.connection.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                raise ChannelError("control-transport-failed") from None
            if not data:
                raise ChannelError("control-eof")
            self.buffer += data
            if len(self.buffer) > 65536:
                raise ChannelError("control-message-too-large")
        raise ChannelError("control-reply-timeout")

    def exchange(self, command, deadline, *, prefix="ORCHESTELLA/OK"):
        self.connection.sendall((command + "\n").encode("ascii"))
        while True:
            line = self._readline(deadline)
            if line.startswith("ORCHESTELLA/ERROR "):
                reason = line[len("ORCHESTELLA/ERROR "):]
                if reason in FEATURE_ERROR_REASONS:
                    raise ChannelError("control-rejected-" + reason)
                raise ChannelError("control-rejected")
            if line.startswith(prefix):
                return line
            # Guest-initiated lines (notify/ping) are ignored; the expected
            # answer may follow after them.

    def hello(self, token, deadline):
        deadline = min(deadline, self.clock() + self.reply_timeout)
        try:
            self.exchange("ORCHESTELLA/HELLO 1 1 " + token, deadline,
                          prefix="ORCHESTELLA/READY")
        except (ChannelError, socket.timeout, OSError) as failure:
            reason = failure.reason if isinstance(failure, ChannelError) else "control-transport-failed"
            self.close()
            return {"drivable": False, "reason": reason}
        return {"drivable": True, "reason": "ready"}

    def feature(self, action, profile, deadline):
        if not FEATURE_ACTION_RE.fullmatch(action):
            raise ChannelError("control-rejected-malformed-command")
        line = self.exchange("ORCHESTELLA/FEATURES 1 " + action + " " + profile, deadline)
        prefix = "ORCHESTELLA/OK features "
        if not line.startswith(prefix):
            return None
        try:
            payload = json.loads(line[len(prefix):])
        except json.JSONDecodeError:
            raise ChannelError("control-rejected-malformed-command") from None
        if not isinstance(payload, dict):
            raise ChannelError("control-rejected-malformed-command")
        return payload


def status_evidence(payload):
    """Allow-listed STATUS projection only; unknown keys never reach evidence."""
    return {key: payload[key] for key in STATUS_KEYS if key in payload}


def shell_quote(text):
    return "'" + text.replace("'", "'\"'\"'") + "'"


def guest_probe_command(checks, evidences, nonce):
    """Fixed shell wrapper: one qc() helper, per-check result codes, evidence lines."""
    body = ["printf '\\nQA_BEGIN_" + nonce + "\\n'", "qrc=0",
            "qc() { qn=$1; shift; sh -c \"$1\" >/dev/null 2>&1; qs=$?; "
            "printf 'QA_CHECK_%s=%s\\n' \"$qn\" \"$qs\"; [ \"$qs\" -eq 0 ] || qrc=1; }"]
    body += ["qc " + name + " " + shell_quote(command) for name, command in checks]
    body += evidences
    body.append("printf 'QA_END_" + nonce + "=%s\\n' \"$qrc\"")
    return "; ".join(body), list(checks)


class TerminalProbe:
    """Marker-delimited guest console probes (run_distro_smoke pattern).

    The console is an interactive root shell; every probe is one fixed command
    with a fixed nonce, and only the QA_CHECK_* result codes plus explicitly
    printed QA_EVIDENCE lines are kept.
    """

    def __init__(self, connect_factory, *, settle_seconds=1.5, clock=time.monotonic):
        self.connect_factory = connect_factory
        self.settle_seconds = float(settle_seconds)
        self.clock = clock
        self.connection = None

    def connect(self, deadline):
        while self.clock() < deadline:
            try:
                self.connection = self.connect_factory()
                self.connection.settimeout(1.0)
                return
            except OSError:
                time.sleep(0.3)
        raise ChannelError("terminal-connect-timeout")

    def close(self):
        if self.connection is not None:
            try:
                self.connection.close()
            except OSError:
                pass
        self.connection = None

    def settle(self):
        """Send a harmless newline; give the console a bounded prompt-settle window."""
        try:
            self.connection.sendall(b"\n")
        except OSError:
            raise ChannelError("terminal-transport-failed") from None
        end = self.clock() + self.settle_seconds
        while self.clock() < end:
            try:
                data = self.connection.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                raise ChannelError("terminal-transport-failed") from None
            if not data:
                raise ChannelError("terminal-eof")

    def run(self, command, nonce, deadline):
        begin, end = "QA_BEGIN_" + nonce, "QA_END_" + nonce
        self.connection.sendall((command + "\r").encode("utf-8"))
        collected, size = [], 0
        while self.clock() < deadline:
            try:
                data = self.connection.recv(8192)
            except socket.timeout:
                continue
            except OSError:
                raise ChannelError("terminal-transport-failed") from None
            if not data:
                raise ChannelError("terminal-eof")
            collected.append(data)
            size += len(data)
            if size > 131072:
                raise ChannelError("terminal-output-too-large")
            text = b"".join(collected).decode("utf-8", "replace")
            match = re.search(r"(?ms)^" + begin + r"\n(.*?)^" + end + r"=([0-9]{1,3})[ \t]*$", text)
            if match:
                body, code = match.group(1), int(match.group(2))
                checks = dict(re.findall(r"(?m)^QA_CHECK_([a-z0-9_]+)=([0-9]+)[ \t]*$", body))
                evidence = re.findall(r"(?m)^QA_EVIDENCE ([ -~]{1,200})$", body)
                return {"code": code, "checks": checks, "evidence": evidence}
        raise ChannelError("terminal-reply-timeout")


def compose_compositor_probe():
    """Fixed guest checks: labwc process, wayland socket, wayvnc socket, units.

    Run the compositor and wayvnc probes as the desktop user against its
    persistent manager. The relays belong to the system manager.
    """
    user_systemctl = ('runuser --user "$QA_USER" -- env '
                      'XDG_RUNTIME_DIR="/run/user/$U" '
                      'DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$U/bus" systemctl --user')
    checks = [
        ("labwc_running", "pgrep -x labwc >/dev/null"),
        ("labwc_identity", "test \"$(cat /proc/$(pgrep -n -x labwc)/comm 2>/dev/null)\" = labwc"),
        ("display_marker", "test -f /run/user/$U/orchestella/desktop-clients.json"),
        ("wayland_socket", "d=$(sed -n 's/.*\"display\"[[:space:]]*:[[:space:]]*\"\\([a-z0-9-]*\\)\".*/\\1/p' "
                           "/run/user/$U/orchestella/desktop-clients.json); "
                           "test -n \"$d\" && test -S /run/user/$U/$d"),
        ("wayvnc_socket", "test -S /run/user/$U/orchestella/wayvnc.sock"),
        ("unit_compositor", user_systemctl + " is-active --quiet " + UNITS[0]),
        ("unit_wayvnc", user_systemctl + " is-active --quiet " + UNITS[1]),
        ("unit_display_relay", "systemctl is-active --quiet " + UNITS[2]),
        ("pulseaudio_installed",
         "dpkg-query -W -f='${Status}' pulseaudio 2>/dev/null | grep -qx 'install ok installed'"),
    ]
    evidences = [
        "printf 'QA_EVIDENCE guest_uid=%s\\n' \"$U\"",
        "printf 'QA_EVIDENCE wayland_display=%s\\n' \"$(sed -n "
        "'s/.*\"display\"[[:space:]]*:[[:space:]]*\"\\([a-z0-9-]*\\)\".*/\\1/p' "
        "/run/user/$U/orchestella/desktop-clients.json)\"",
        "printf 'QA_EVIDENCE audio_relay_substate=%s\\n' \"$(systemctl show -p SubState --value "
        + UNITS[3] + " 2>/dev/null)\"",
        "printf 'QA_EVIDENCE audio_relay_nrestarts=%s\\n' \"$(systemctl show -p NRestarts --value "
        + UNITS[3] + " 2>/dev/null)\"",
        "if systemctl is-active --quiet " + UNITS[3] + " 2>/dev/null; then "
        "printf 'QA_EVIDENCE audio_relay_active=yes\\n'; else printf 'QA_EVIDENCE audio_relay_active=no\\n'; fi",
        "if test -e /dev/virtio-ports/orchestella.audio; then "
        "printf 'QA_EVIDENCE audio_chardev=present\\n'; else printf 'QA_EVIDENCE audio_chardev=absent\\n'; fi",
        "printf 'QA_EVIDENCE pulseaudio_status=%s\\n' \"$(dpkg-query -W -f='${Status}' pulseaudio 2>/dev/null)\"",
    ]
    command, check_names = guest_probe_command(checks, evidences, "G08COMPOSITOR")
    # Fixed preamble: resolve the guest uid once, then run the probe body.
    return GUEST_IDENTITY_PREAMBLE + command, check_names


def run_compositor_probe(probe, deadline):
    command, check_names = compose_compositor_probe()
    result = probe.run(command, "G08COMPOSITOR", deadline)
    result["expected_checks"] = [name for name, _ in check_names]
    return result


def run_display_probe(probe, deadline, seconds=3.0):
    """Frame diversity: count bytes wayvnc serves on its RFB socket for a window."""
    evidence = ["out=$(printf '%s' " + shell_quote(DISPLAY_PROBE_B64) + " | base64 -d | "
                "timeout 20 python3 - \"/run/user/$U/orchestella/wayvnc.sock\" "
                + shell_quote(str(seconds)) + " 2>/dev/null); "
                "printf 'QA_EVIDENCE %s\\n' \"$out\""]
    command, _ = guest_probe_command([], evidence, "G08DISPLAY")
    command = GUEST_IDENTITY_PREAMBLE + command
    result = probe.run(command, "G08DISPLAY", deadline)
    bytes_seen = None
    for line in result["evidence"]:
        match = re.fullmatch(r"RFB_BYTES ([0-9]+)", line)
        if match:
            bytes_seen = int(match.group(1))
    result["rfb_bytes"] = bytes_seen
    return result


def run_glmark2_availability_probe(probe, deadline):
    checks = [
        ("glmark2_wayland", "command -v glmark2-es2-wayland >/dev/null"),
        ("glmark2_x11", "command -v glmark2-es2 >/dev/null"),
    ]
    command, _ = guest_probe_command(checks, [], "G08GLCHECK")
    return probe.run(command, "G08GLCHECK", deadline)


def run_guest_benchmark(probe, deadline):
    """Optional Ticket58-surface glmark2 benchmark inside the guest (opt-in).

    Score parsing mirrors Ticket58DeviceBenchmarkVerifier's acceptance metric;
    the score is recorded to evidence, never interpreted as audio- or
    device-identifying data.
    """
    availability = run_glmark2_availability_probe(probe, deadline)
    binary = ("glmark2-es2-wayland" if availability["checks"].get("glmark2_wayland") == "0"
              else "glmark2-es2" if availability["checks"].get("glmark2_x11") == "0" else None)
    if binary is None:
        return {"status": "missing", "reason": "GLMARK2_NOT_INSTALLED",
                "remediation": "apt-get install glmark2-es2-wayland glmark2-es2 inside the guest, "
                               "then rerun with --gpu-benchmark"}
    evidence = ["out=$(timeout 300 " + binary + " --run-forever=false 2>/dev/null | "
                "grep -m1 'glmark2 Score:'); printf 'QA_EVIDENCE glmark2_line=%s\\n' \"$out\""]
    command, _ = guest_probe_command([], evidence, "G08GLBENCH")
    result = probe.run(command, "G08GLBENCH", deadline)
    score = None
    for line in result["evidence"]:
        match = re.search(r"glmark2 Score:\s*([0-9]+)", line)
        if match:
            score = int(match.group(1))
    if score is None:
        return {"status": "fail", "reason": "GLMARK2_SCORE_NOT_PARSED", "score": None}
    return {"status": "pass" if score >= 30 else "fail", "reason": "GLMARK2_SCORE_RECORDED",
            "score": score, "binary": binary}


def count_consumer_pcm(connect_factory, window_seconds, clock=time.monotonic):
    """Attach as the one audio consumer and count PCM bytes only.

    The app-owned relay replaces its consumer with this link; the desktop's
    audio player may need to re-probe afterwards (FallbackAudioSource walk).
    """
    connection = connect_factory()
    total, nonzero, end = 0, 0, clock() + float(window_seconds)
    try:
        while clock() < end:
            try:
                connection.settimeout(max(0.1, min(1.0, end - clock())))
                data = connection.recv(65536)
            except socket.timeout:
                continue
            except OSError:
                return {"pcm_bytes": total, "nonzero_bytes": nonzero, "transport_ended": True}
            if not data:
                return {"pcm_bytes": total, "nonzero_bytes": nonzero, "transport_ended": True}
            total += len(data)
            nonzero += len(data) - data.count(0)
        return {"pcm_bytes": total, "nonzero_bytes": nonzero, "transport_ended": False}
    finally:
        try:
            connection.close()
        except OSError:
            pass


def check_gpu_logcat(adb, gpu_enabled, package=PACKAGE):
    raw = adb.logcat("OrchestellaQemu")
    statuses = parse_gpu_lines(raw)
    launch_seen = launch_observed(raw)
    result = {"launch_seen": launch_seen, "statuses": statuses,
              "native_packaged": None, "native_library_dir_recorded": False}
    dumpsys = adb.native_library_dir(package)
    match = re.search(r"nativeLibraryDir=(/data/app/[^\s]+)", dumpsys)
    if match:
        result["native_library_dir_recorded"] = True
        try:
            listing = adb.run("native-lib-listing", ["shell", "ls", match.group(1)],
                              timeout_seconds=15, check=False)
            result["native_packaged"] = "libvirglrenderer.so" in listing.split()
        except Rejected:
            result["native_packaged"] = None
    verdict = {"status": "fail", "reason": "GPU_LOG_LINE_MISSING"}
    if not statuses:
        if not launch_seen:
            verdict = {"status": "blocked", "reason": "QEMU_LAUNCH_NOT_IN_LOG_BUFFER"}
        return result, verdict
    latest = statuses[-1]
    result["latest"] = latest
    if not gpu_enabled:
        verdict = {"status": "pass", "reason": "GPU_STRUCTURED_LOG_OK"}
    elif latest["state"] == "ACTIVE":
        # Real 3D/VirGL acceptance gate.
        verdict = {"status": "pass", "reason": "GPU_ACTIVE"}
    elif latest["state"] == "FALLBACK" and latest["reason"] == "QEMU_DEVICE_MODEL_UNSUPPORTED":
        # Expected 2D-safe downgrade, not a defect: the packaged QEMU binary
        # deterministically lacks the gl device model (GpuFallbackReason DW-01),
        # so the launch rebinds to the 2D device before the process ever starts.
        # This gate records honest 2D acceptance and never claims 3D acceleration.
        verdict = {"status": "pass", "reason": "GPU_EXPECTED_2D_FALLBACK"}
    elif latest["state"] == "FALLBACK":
        # NATIVE_UNAVAILABLE / INIT_FAILED stay failures on the real-3D gate.
        verdict = {"status": "fail", "reason": "GPU_FALLBACK_" + latest["reason"]}
    else:
        verdict = {"status": "fail", "reason": "GPU_DISABLED_WITH_FLAG"}
    if latest["device"] != GPU_DEVICE_BY_STATE[latest["state"]]:
        verdict = {"status": "fail", "reason": "GPU_DEVICE_ARG_MISMATCH"}
    return result, verdict


WALKCHECK_ITEMS = (
    {"id": "pointer-capture", "surface": "DesktopActivity top bar",
     "steps": ["Open the desktop window for the desktop-labwc instance.",
               "Tap the pointer-capture button and move the finger/pointer.",
               "Verify the guest cursor follows inside the surface and release returns control."],
     "pass_criteria": "Pointer capture engages, guest cursor tracks motion, release restores the Android pointer.",
     "automated_evidence": "compositor probe covers zwlr availability indirectly via the wayland socket; "
                           "the capture section reports input.pointer only."},
    {"id": "touch-right-click-scroll", "surface": "DesktopActivity touch / trackpad / mouse input",
     "steps": ["Tap and drag a guest window on the labwc desktop via touch/trackpad or external mouse.",
               "Perform right-click (secondary click / two-finger tap) on the desktop background to open the labwc context menu.",
               "Perform a two-finger scroll gesture inside a scrollable guest application (e.g. foot terminal)."],
     "pass_criteria": "Touch drag moves windows smoothly, right-click opens the labwc menu, and two-finger scroll scrolls the guest viewport.",
     "automated_evidence": "W04.05 input_ime_clipboard records touch_ok, right_click_ok, scroll_ok, and keymouse_ok."},
    {"id": "ime", "surface": "DesktopActivity + Chinese IME",
     "steps": ["Focus a guest text field (foot terminal or desktop text editor).",
               "Invoke the Android soft keyboard Chinese IME and commit Chinese (CJK) and ASCII text.",
               "Verify committed Chinese text lands in the guest desktop application exactly once without duplication or garbling."],
     "pass_criteria": "Committed Chinese and ASCII text arrives once verbatim, backspace/dead keys behave, and the IME window tracks the caret.",
     "automated_evidence": "W04.05 input_ime_clipboard records ime_chinese_exact_match; QEMU capture records input.keyboard/input.unicodeText negotiation."},
    {"id": "bidirectional-clipboard", "surface": "Android <-> Wayland bidirectional clipboard",
     "steps": ["Copy a test string on Android and paste it into a guest Wayland desktop application.",
               "Copy a different test string inside the guest Wayland desktop application and paste it into Android.",
               "Verify both directions preserve exact UTF-8 content."],
     "pass_criteria": "Both Android -> Wayland and Wayland -> Android clipboard sync succeed verbatim.",
     "automated_evidence": "W04.05 input_ime_clipboard verifies android_to_linux_match and linux_to_android_match via SHA-256 digests."},
    {"id": "dual-mode-navigation", "surface": "DualModeNavigation terminal <-> desktop",
     "steps": ["From the terminal screen use the desktop entry; verify the desktop opens for the same instance.",
               "From the desktop top bar use the terminal switch; verify the terminal reattaches without restarting the VM/UML guest.",
               "Cycle both directions three times and background the app for 15 s then return to foreground."],
     "pass_criteria": "Both screens attach to the same live instance (same guestPid); no instance restart; 15 s background reconnect restores live surface.",
     "automated_evidence": "W04.05 dual_hop_and_reconnect records 3x hops and 15 s background reconnect with invariant guestPid."},
    {"id": "audio-listen", "surface": "DesktopActivity audio loop + speaker audibility",
     "steps": ["With the desktop open, play test audio inside the guest (speaker-test or synthesized sine-wave WAV).",
               "Listen on the physical device speaker; record audible presence/absence (never judge subjective quality).",
               "Cross-check with the per-instance @orchestella-audio-<id12>-<gen8> non-zero PCM evidence."],
     "pass_criteria": "Sound is clearly audible on the host device speaker (presence) and non-zero PCM bytes are counted on @orchestella-audio-<id12>-<gen8>.",
     "automated_evidence": "audio_loop / audio section records socket name, non-zero PCM byte counts, speaker playback state, and relay events."},
    {"id": "pulseaudio-installed", "surface": "desktop-labwc profile",
     "steps": ["Check the audio/compositor probe pulseaudio_status evidence.",
               "If pulseaudio is not installed: that is a probe failure, not a known gap; "
               "install it in the guest (apt-get install pulseaudio) and restart "
               "orchestella-audio-relay.service, then rerun."],
     "pass_criteria": "pulseaudio is installed (desktop-labwc PACKAGES ships it since DW-04) and "
                      "the relay reports transport-ready; PCM/audio quality stays out of scope.",
     "automated_evidence": "compositor probe check pulseaudio_installed + pulseaudio_status evidence line."},
)

WALKCHECK_HEADER = """# G-08 desktop-labwc manual walkthrough checklist
# Generated by tools/device-validation/gui_desktop_acceptance.py; fill `result`
# (pass / fail / n-a) and `notes` for each item on the real device.
# Discipline: record conclusions in the acceptance report; never attach
# screenshots, device model names or serials.
"""


def walkcheck_yaml(device_alias, instance_alias):
    lines = [WALKCHECK_HEADER, "device_alias: " + str(device_alias),
             "instance_alias: " + str(instance_alias), "items:"]
    for item in WALKCHECK_ITEMS:
        lines.append("  - id: " + item["id"])
        lines.append("    surface: " + item["surface"])
        lines.append("    steps:")
        for step in item["steps"]:
            lines.append("      - " + step)
        lines.append("    pass_criteria: " + item["pass_criteria"])
        lines.append("    automated_evidence: " + item["automated_evidence"])
        lines.append("    result: ")
        lines.append("    notes: ")
    return "\n".join(lines) + "\n"


# Report order follows the ticket; the runner executes guest sections in a
# channel-safe order (capture releases the control channel for the operator's
# presentation round and therefore runs last among the control-driven sections).
SECTION_ORDER = ("profile", "compositor", "display", "capture", "audio", "gpu")


def section_requested(selected, name):
    return selected == "all" or name in selected.split(",")


def requested_names(args):
    return [name for name in SECTION_ORDER if section_requested(args.sections, name)]


def socket_factory_for(adb, abstract_name):
    """Returns (factory, port); factory is None when the socket is absent.

    Tests patch this module symbol to return socketpair-backed factories.
    """
    try:
        port = adb.forward(abstract_name)
    except Rejected:
        return None, None

    def factory():
        connection = socket.create_connection(("127.0.0.1", port), timeout=3)
        connection.settimeout(2.0)
        return connection

    return factory, port


def terminal_probe_for(adb, terminal_name, deadline, forwards=None):
    factory, port = socket_factory_for(adb, terminal_name)
    if factory is None:
        return None
    if forwards is not None and port is not None:
        forwards.append(port)
    probe = TerminalProbe(factory)
    try:
        probe.connect(min(deadline, probe.clock() + 15))
        probe.settle()
        return probe
    except ChannelError:
        probe.close()
        return None


def pcm_probe_for(adb, window_seconds=10.0, socket_name=CONSUMER_SOCKET):
    factory, port = socket_factory_for(adb, socket_name)
    if factory is None:
        return {"status": "blocked", "reason": "AUDIO_CONSUMER_SOCKET_ABSENT", "socket": socket_name}
    try:
        counts = count_consumer_pcm(factory, window_seconds)
        counts["socket"] = socket_name
        counts["status"] = "pass" if counts["pcm_bytes"] > 0 else "fail"
        counts["reason"] = ("PCM_BYTES_COUNTED" if counts["pcm_bytes"] > 0
                            else "NO_PCM_WITHIN_WINDOW")
        counts["caveat"] = ("This probe attached as the single @" + socket_name + " consumer and "
                            "replaced the app player link; re-enter the desktop screen to re-probe audio.")
        return counts
    except OSError:
        return {"status": "blocked", "reason": "AUDIO_CONSUMER_CONNECT_FAILED", "socket": socket_name}
    finally:
        try:
            adb.remove_forward(port)
        except Rejected:
            pass


def audio_verdict(audio):
    """No audio-quality judgment: presence/absence only, plus the known gap."""
    if audio.get("pcm", {}).get("status") == "pass":
        return "pass", "PCM_BYTES_COUNTED"
    if audio.get("guest_ready_observed") and audio.get("host_listener_observed"):
        return "pass", "AUDIO_RELAY_READY_WITHOUT_PCM_PROBE"
    if audio.get("relay_failed_observed"):
        return "fail", "AUDIO_RELAY_FAILED_EVENTS_OBSERVED"
    if audio.get("probe_events"):
        return "blocked", "AUDIO_LOOP_PROBING_WITHOUT_READY"
    return "blocked", "AUDIO_EVENTS_NOT_IN_LOG_BUFFER"


def poll_status(control, deadline, interval=1.0,
                stop_states=GOOD_STATES + BAD_STATES):
    while control.clock() < deadline:
        payload = control.feature("STATUS", PROFILE, min(deadline, control.clock() + 10))
        if payload.get("state") in stop_states:
            return payload
        time.sleep(min(interval, max(0.05, deadline - control.clock())))
    raise ChannelError("status-deadline-exceeded")


def wait_for_control(adb, args, deadline, window_seconds):
    """Re-acquire the control channel after the operator's presentation round."""
    end = min(deadline, time.monotonic() + float(window_seconds))
    while time.monotonic() < end:
        print("WAITING: control channel re-acquisition after the desktop-window round; "
              "%d seconds remain (exit/close the desktop window as instructed)"
              % max(0, int(end - time.monotonic())), flush=True)
        time.sleep(float(getattr(args, "confirm_poll_interval", 10.0)))
        factory, _ = socket_factory_for(adb, control_socket_name(args.instance_id))
        if factory is None:
            continue
        control = ControlChannel(factory, reply_timeout=args.hello_timeout)
        control.connect(control.clock() + 15)
        hello = control.hello(args.bridge_token, control.clock() + args.hello_timeout)
        if hello["drivable"]:
            return control
        control.close()
    return None


def run_audio_section(args, adb, sections):
    audio = {"status": "blocked", "reason": "SECTION_INCOMPLETE"}
    try:
        relay_events = parse_audio_events(adb.logcat("OrchestellaQemu"))
        probe_events = parse_audio_events(adb.logcat("AudioSource"))
        audio["relay_events"] = [event for event in relay_events if event["source"] == "audio-relay"][-40:]
        audio["probe_events"] = [event for event in probe_events if event["source"] == "audio-probe"][-40:]
        consumer_socket = resolve_audio_socket(args, audio["relay_events"])
        audio["consumer_socket"] = consumer_socket
        events = {event["event"] for event in audio["relay_events"]}
        audio["host_listener_observed"] = bool(
            {"consumer-listening", "consumer-attached", "transport-ready"} & events)
        audio["guest_ready_observed"] = "transport-ready" in events
        audio["relay_failed_observed"] = bool({"relay-failed", "relay-closed", "token-unavailable"} & events)
        if args.pcm_probe:
            audio["pcm"] = pcm_probe_for(adb, socket_name=consumer_socket)
        audio["status"], audio["reason"] = audio_verdict(audio)
    except Rejected as error:
        audio = {"status": "blocked", "reason": str(error)}
        note_missing("audio-logcat", str(error), "Rerun with the instance alive so logcat still carries the events.")
    sections["audio"] = audio


def run_guest_sections(args, adb, sections, control, terminal_name, deadline, forwards):
    """Sections 1, 2, 4, 3 behind the already-proven HELLO. Returns whether to stop."""
    stop = False

    def blocked(name, reason):
        sections[name] = {"status": "blocked", "reason": reason}
        return args.fail_fast

    # 1: profile lifecycle (INSTALL -> START -> STATUS).
    if "profile" in requested_names(args) and not stop:
        try:
            current = control.feature("STATUS", PROFILE, control.clock() + 10)
            transitions = [{"action": "STATUS", "state": current.get("state"),
                            "phase": current.get("phase"), "reason": current.get("reason")}]
            if not args.skip_install and current.get("state") == "planned":
                control.feature("INSTALL", PROFILE, control.clock() + 15)
                install_deadline = min(deadline, control.clock() + args.install_deadline)
                current = poll_status(control, install_deadline,
                                      stop_states=("installed", "starting", "awaiting-frame", "ready")
                                      + BAD_STATES)
                transitions.append({"action": "INSTALL", "state": current.get("state")})
            if (not args.skip_start and current.get("state") in ("installed", "starting")
                    and current.get("state") not in BAD_STATES):
                control.feature("START", PROFILE, control.clock() + 15)
                start_deadline = min(deadline, control.clock() + args.start_deadline)
                current = poll_status(control, start_deadline)
                transitions.append({"action": "START", "state": current.get("state")})
            state = current.get("state")
            ok = state in GOOD_STATES and current.get("installed") is True
            sections["profile"] = {"status": "pass" if ok else "fail",
                                   "reason": "PROFILE_" + str(state),
                                   "note": "profilectl START lands in awaiting-frame; state=ready "
                                           "additionally requires the presentation-gate confirm "
                                           "(capture section).",
                                   "transitions": transitions,
                                   "final_status": status_evidence(current)}
        except (ChannelError, Rejected) as error:
            if blocked("profile", error.reason if isinstance(error, ChannelError) else str(error)):
                stop = True

    # 2: compositor runtime (guest console probes).
    if "compositor" in requested_names(args) and not stop:
        probe = terminal_probe_for(adb, terminal_name, deadline, forwards)
        if probe is None:
            if blocked("compositor", "TERMINAL_CHANNEL_UNAVAILABLE"):
                stop = True
        else:
            try:
                result = run_compositor_probe(probe, min(deadline, probe.clock() + 60))
                checks = result["checks"]
                failed = [name for name in result["expected_checks"] if checks.get(name) != "0"]
                missing_checks = [name for name in result["expected_checks"] if name not in checks]
                evidence = {}
                for line in result["evidence"]:
                    key, _, value = line.partition("=")
                    if key in COMPOSITOR_EVIDENCE_KEYS:
                        evidence[key] = value
                pulse = evidence.get("pulseaudio_status", "")
                if (checks.get("pulseaudio_installed", "1") != "0"
                        or bool(pulse) and not pulse.endswith("ok installed")):
                    # DW-04: pulseaudio ships in desktop-labwc PACKAGES, so a missing
                    # package is a regular missing item (probe failure), not a recorded
                    # known gap. PCM/audio quality judgment stays out of scope.
                    note_missing("pulseaudio-installed", "PULSEAUDIO_NOT_INSTALLED_IN_GUEST",
                                 "desktop-labwc PACKAGES ships pulseaudio; the guest reports it missing. "
                                 "Repair the guest (apt-get install pulseaudio), restart "
                                 "orchestella-audio-relay.service and rerun. PCM/audio quality "
                                 "judgment remains out of scope.")
                ok = result["code"] == 0 and not failed and not missing_checks
                sections["compositor"] = {"status": "pass" if ok else "fail",
                                          "reason": ("COMPOSITOR_PROBE_OK" if ok
                                                     else "COMPOSITOR_PROBE_FAILED"),
                                          "failed_checks": failed,
                                          "missing_checks": missing_checks,
                                          "evidence": evidence,
                                          "audio_relay_unit_substate": evidence.get("audio_relay_substate")}
            except ChannelError as error:
                if blocked("compositor", error.reason):
                    stop = True
            finally:
                probe.close()

    # 4: display channel E2E (STATUS evidence + wayvnc RFB byte diversity).
    if "display" in requested_names(args) and not stop:
        try:
            samples = []
            for _ in range(5):
                samples.append(status_evidence(
                    control.feature("STATUS", PROFILE, control.clock() + 10)))
                if control.clock() >= deadline:
                    break
                time.sleep(1.0)
            probe = terminal_probe_for(adb, terminal_name, deadline, forwards)
            rfb = None
            if probe is not None:
                try:
                    rfb = run_display_probe(probe, min(deadline, probe.clock() + 40))
                except ChannelError as error:
                    rfb = {"status": "blocked", "reason": error.reason}
                finally:
                    probe.close()
            transport_ok = (bool(samples)
                            and all(sample.get("state") in GOOD_STATES for sample in samples)
                            and samples[0].get("transport") == "cpu-copy-rfb"
                            and samples[0].get("renderer") == "pixman")
            diversity_ok = isinstance(rfb, dict) and isinstance(rfb.get("rfb_bytes"), int) \
                and rfb["rfb_bytes"] > 0
            ok = transport_ok and diversity_ok
            sections["display"] = {"status": "pass" if ok else "fail",
                                   "reason": "DISPLAY_E2E_OK" if ok else "DISPLAY_E2E_INCOMPLETE",
                                   "status_samples": samples[-3:], "wayvnc_probe": rfb}
            if not diversity_ok:
                note_missing("display-rfb-diversity",
                             str(rfb.get("reason", "RFB_BYTES_NOT_OBSERVED")) if isinstance(rfb, dict)
                             else "TERMINAL_CHANNEL_UNAVAILABLE",
                             "Check orchestella-desktop-wayvnc.service inside the guest; the probe "
                             "needs an answerable guest console.")
        except ChannelError as error:
            if blocked("display", error.reason):
                stop = True

    # 3: wayvnc capture evidence + presentation-gate first frame. Runs last:
    # the confirmation needs the app, so this section releases the control
    # channel and never sends CONFIRM-FRAME itself.
    if "capture" in requested_names(args) and not stop:
        try:
            payload = control.feature("STATUS", PROFILE, control.clock() + 10)
            evidence = status_evidence(payload)
            capture_ok = (payload.get("capture") == "verified"
                          and payload.get("protocols") == "verified"
                          and payload.get("generation") == payload.get("capture_generation")
                          and isinstance(payload.get("capture_width"), int)
                          and isinstance(payload.get("capture_height"), int))
            state = payload.get("state")
            result = {"status": "pass", "reason": "CAPTURE_VERIFIED_AND_CONFIRMED",
                      "evidence": evidence, "capture_ok": capture_ok}
            if not capture_ok:
                result.update(status="fail", reason="CAPTURE_EVIDENCE_INVALID")
            elif state == "ready":
                result["presentation_gate"] = "first-frame-confirmed"
            elif state == "awaiting-frame":
                control.close()
                print("ACTION: open the desktop window for this instance and wait for the first "
                      "frame; then exit/close the desktop window so the script can re-probe STATUS.",
                      flush=True)
                reconnected = wait_for_control(adb, args, deadline, args.confirm_window)
                if reconnected is None:
                    result.update(status="blocked", reason="PRESENTATION_CONFIRM_NOT_OBSERVABLE",
                                  presentation_gate="pending-manual")
                    note_missing("presentation-gate", "CONTROL_CHANNEL_NOT_REACQUIRED",
                                 "Re-run with --skip-install --skip-start after closing the desktop "
                                 "window, or record the ready state from the device window manually.")
                else:
                    payload = reconnected.feature("STATUS", PROFILE, reconnected.clock() + 10)
                    final_state = payload.get("state")
                    result["evidence"] = status_evidence(payload)
                    result["presentation_gate"] = ("first-frame-confirmed" if final_state == "ready"
                                                   else "not-observed-state=" + str(final_state))
                    if final_state != "ready":
                        result.update(status="fail", reason="PRESENTATION_FIRST_FRAME_NOT_CONFIRMED")
                    reconnected.close()
            else:
                result.update(status="fail", reason="CAPTURE_STATE_" + str(state))
            sections["capture"] = result
        except ChannelError as error:
            if blocked("capture", error.reason):
                stop = True
    return stop


def check(args):
    if getattr(args, "strategy", "qemu") == "uml":
        return check_uml(args)
    started = time.monotonic()
    deadline = started + float(args.deadline)
    alias(args.device_alias)
    token_value(args.bridge_token)
    instance_value(args.instance_id)
    if getattr(args, "audio_socket", None) is not None:
        audio_socket_value(args.audio_socket)
    token_sha256 = hashlib.sha256(args.bridge_token.encode("ascii")).hexdigest()

    package = package_value(getattr(args, "package", PACKAGE) or PACKAGE)
    sections = {name: {"status": "not-tested", "reason": "SECTION_NOT_REQUESTED"}
                for name in SECTION_ORDER}
    preconditions = {"device_ready": False, "app_installed": False,
                     "instance_socket_present": False, "bridge_drivable": False}
    report = {"schema_version": 1, "kind": "gui_desktop_acceptance",
              "device_alias": args.device_alias,
              "instance_alias": "instance-" + args.instance_id[:8],
              "package": package, "profile": PROFILE,
              "bridge_token_sha256": token_sha256,
              "serials_recorded": False, "raw_output_recorded": False, "tokens_recorded": False,
              "preconditions": preconditions, "sections": sections, "missing": MISSING,
              "passed": False}
    code = 2
    forwards = []
    adb = None
    control = None
    try:
        # ---- Preconditions (always fail-fast) --------------------------------
        try:
            adb = Adb(args.adb, args.serial)
            counts = assert_device_ready(adb)
            preconditions["device_ready"] = True
            report["device_counts"] = counts
        except Rejected as error:
            note_missing("adb-device", str(error),
                         "Provide --adb (absolute adb path) and --serial of exactly one ready device.")
            return finish(report, args, 2, started)
        try:
            if "package:" in adb.package_path(package):
                preconditions["app_installed"] = True
            else:
                raise Rejected("APP_NOT_INSTALLED")
        except Rejected as error:
            note_missing("app-installed", str(error),
                         "Install the Orchestella APK and start the desktop-labwc instance.")
            return finish(report, args, 2, started)

        control_name = control_socket_name(args.instance_id)
        terminal_name = terminal_socket_name(args.instance_id)
        factory, port = socket_factory_for(adb, control_name)
        if factory is None:
            note_missing("instance-running", "INSTANCE_SOCKET_ABSENT",
                         "Start the desktop-labwc instance in the device window, then rerun.")
            return finish(report, args, 2, started)
        forwards.append(port)
        preconditions["instance_socket_present"] = True

        control = ControlChannel(factory, reply_timeout=args.hello_timeout)
        control.connect(min(deadline, control.clock() + 15))
        hello = control.hello(args.bridge_token,
                              min(deadline, control.clock() + args.hello_timeout))
        preconditions["bridge_drivable"] = bool(hello["drivable"])

        # ---- Section 6 (GPU; logcat surfaces available without the channels) --
        if section_requested(args.sections, "gpu"):
            try:
                gpu_result, gpu_verdict = check_gpu_logcat(adb, gpu_enabled=args.gpu_enabled, package=package)
                sections["gpu"] = {"status": gpu_verdict["status"], "reason": gpu_verdict["reason"],
                                   "evidence": gpu_result}
                if gpu_verdict["status"] == "fail":
                    sections["gpu"]["remediation"] = (
                        "Launch the instance with gpuAccelerationEnabled=true. The real 3D/VirGL gate "
                        "fails on FALLBACK reasons NATIVE_UNAVAILABLE / INIT_FAILED; a "
                        "QEMU_DEVICE_MODEL_UNSUPPORTED fallback is the expected packaged-binary 2D "
                        "downgrade and passes as GPU_EXPECTED_2D_FALLBACK (no 3D claim).")
            except Rejected as error:
                sections["gpu"] = {"status": "blocked", "reason": str(error)}
                note_missing("gpu-logcat", str(error),
                             "Rerun with the instance freshly launched so the buffer holds the line.")
            if args.gpu_benchmark and sections["gpu"]["reason"] == "GPU_EXPECTED_2D_FALLBACK":
                sections["gpu"]["benchmark"] = {"status": "skipped", "reason": "GPU_EXPECTED_2D_FALLBACK"}
            if args.gpu_benchmark and sections["gpu"]["reason"] == "GPU_ACTIVE" and hello["drivable"]:
                probe = terminal_probe_for(adb, terminal_name, deadline, forwards)
                if probe is not None:
                    try:
                        bench = run_guest_benchmark(probe, min(deadline, probe.clock() + 420))
                        sections["gpu"]["benchmark"] = bench
                        if bench["status"] == "missing":
                            note_missing("glmark2", bench["reason"], bench["remediation"])
                        elif bench["status"] == "fail":
                            sections["gpu"]["status"] = "fail"
                            sections["gpu"]["reason"] = bench["reason"]
                    except ChannelError as error:
                        sections["gpu"]["benchmark"] = {"status": "blocked", "reason": error.reason}
                    finally:
                        probe.close()

        # ---- Section 5 (audio; logcat surfaces always, PCM probe opt-in) ------
        if section_requested(args.sections, "audio"):
            run_audio_section(args, adb, sections)

        # ---- Guest-side sections 1/2/4/3 (need an answerable HELLO) -----------
        if not hello["drivable"]:
            remediation = ("Run right after instance start before any screen is opened (the app "
                           "owns the QEMU chardev clients once a screen attaches), or use a "
                           "channel-free instance; otherwise use the manual walkthrough checklist.")
            for name, item_id in (("profile", "section-profile"),
                                  ("compositor", "section-compositor"),
                                  ("display", "section-display"),
                                  ("capture", "section-capture")):
                if section_requested(args.sections, name):
                    sections[name] = {"status": "blocked", "reason": "CONTROL_CHANNEL_OCCUPIED"}
                    note_missing(item_id, "CONTROL_CHANNEL_" + hello["reason"].upper(), remediation)
        else:
            run_guest_sections(args, adb, sections, control, terminal_name, deadline, forwards)

        requested = requested_names(args)
        statuses = [sections[name]["status"] for name in requested]
        if any(status == "fail" for status in statuses):
            code = 1
        elif any(status == "blocked" for status in statuses):
            code = 2
        else:
            code = 0
    finally:
        if control is not None:
            control.close()
        if adb is not None:
            for port in forwards:
                try:
                    adb.remove_forward(port)
                except Rejected:
                    pass
    return finish(report, args, code, started)


def finish(report, args, code, started):
    report["missing"] = MISSING
    report["passed"] = code == 0
    report["seconds"] = round(time.monotonic() - started, 3)
    path = output_path(args.output_root, args.output)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as stream:
        stream.write(json.dumps(report, ensure_ascii=True, indent=2, sort_keys=True) + "\n")
    if getattr(args, "walkcheck", None):
        walkcheck = output_path(args.output_root, args.walkcheck, extensions=(".yaml",))
        walkcheck.parent.mkdir(parents=True, exist_ok=True)
        with walkcheck.open("x", encoding="utf-8") as stream:
            stream.write(walkcheck_yaml(args.device_alias, report["instance_alias"]))
    print(json.dumps({"exit": code, "missing": MISSING,
                      "sections": {name: section["status"]
                                   for name, section in report["sections"].items()},
                      "evidence": str(path)}, sort_keys=True))
    return code


def emit_walkcheck(args):
    alias(args.device_alias)
    instance = args.instance_id or "00000000-0000-0000-0000-000000000000"
    instance_value(instance)
    path = output_path(args.output_root, args.output, extensions=(".yaml",))
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as stream:
        stream.write(walkcheck_yaml(args.device_alias, "instance-" + instance[:8]))
    print(json.dumps({"exit": 0, "walkcheck": str(path)}, sort_keys=True))
    return 0


# ============================================================================
# W04.05 --strategy uml 4 KB real-device acceptance harness
# ============================================================================

UML_PROBE_CLASS = "io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe"
UML_PROBE_RESULT_KEY = "w04_desktop_result"
UML_PROBE_RESULT_FALLBACK_PATH = "files/w04-probe-result.json"
UML_DEBIAN_SEED_REL = "files/distro-inputs/debian-13-rootfs.tar.xz"
UML_RESIDUAL_TOKENS = (
    "libuml_kernel",
    "libuml_stub",
    "libuml_net",
    "libuml_passt",
    "labwc",
    "wayvnc",
    "display-relay",
    "audio-relay",
)
_SHA256_HEX_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_HEX_32_RE = re.compile(r"^[0-9a-f]{32}$")
_HEX_64_RE = re.compile(r"\b[0-9a-fA-F]{64}\b")
_UML_AUDIO_SOCKET_RE = re.compile(r"^@?orchestella-audio-[a-z0-9]{1,12}-[a-z0-9]{8}$")


def validate_uml_qa_package(package):
    if not isinstance(package, str) or not package.strip():
        raise Rejected("PACKAGE_REJECTED")
    try:
        target = qa_guard.resolve_qa_target(
            package=package.strip(),
            default_purpose="w04",
            instrumentation_class=UML_PROBE_CLASS,
        )
    except qa_guard.QaGuardError as error:
        raise Rejected(error.code) from None
    if target.app_package != "io.github.nyzeep.orchestella.qa.w04":
        raise Rejected("PACKAGE_NOT_W04_QA")
    return target


def validate_uml_page_size(raw_output):
    text = (raw_output or "").strip()
    first = text.splitlines()[0].strip() if text else ""
    if not first.isdigit():
        raise Rejected("HOST_PAGE_SIZE_INVALID")
    page_size = int(first)
    if page_size != 4096:
        raise Rejected("HOST_PAGE_SIZE_NOT_4K")
    return page_size


def find_uml_residual_processes(ps_output):
    found = []
    for raw in (ps_output or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        for token in UML_RESIDUAL_TOKENS:
            if token in line:
                parts = line.split()
                pid = None
                for part in parts:
                    if part.isdigit():
                        pid = int(part)
                        break
                found.append({
                    "pid": pid,
                    "token": token,
                    "summary": " ".join(parts[:4])[:120],
                })
                break
    return found


def _parse_sha256_stdout(stdout):
    for raw in (stdout or "").splitlines():
        parts = raw.strip().split()
        if parts and _SHA256_HEX_RE.fullmatch(parts[0]):
            return parts[0].lower()
    return None


def _parse_pm_path_first(stdout):
    paths = []
    for raw in (stdout or "").splitlines():
        line = raw.strip()
        if line.startswith("package:"):
            path = line[len("package:"):].strip()
            if path:
                paths.append(path)
    if not paths:
        return None
    return next((p for p in paths if p.endswith("/base.apk")), paths[0])


def find_uml_adb(explicit_adb=None):
    if explicit_adb:
        return adb_value(explicit_adb)
    found = shutil.which("adb")
    if found:
        return adb_value(os.path.abspath(found))
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_key)
        if not sdk_root:
            continue
        for name in ("adb.exe", "adb"):
            candidate = Path(sdk_root) / "platform-tools" / name
            if candidate.is_file():
                return adb_value(str(candidate.resolve()))
    raise Rejected("ADB_REJECTED")


def run_uml_subprocess(argv, *, timeout=60, stdin_path=None, binary_stdout=False, max_bytes=16 * 1024 * 1024):
    environment = os.environ.copy()
    environment["MSYS_NO_PATHCONV"] = "1"
    stdin_handle = None
    try:
        if stdin_path is not None:
            stdin_handle = Path(stdin_path).open("rb")
        result = subprocess.run(
            argv,
            stdin=stdin_handle if stdin_handle is not None else subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=float(timeout),
            shell=False,
            env=environment,
        )
    except subprocess.TimeoutExpired:
        raise Rejected("ADB_TIMEOUT") from None
    except OSError:
        raise Rejected("ADB_UNAVAILABLE") from None
    finally:
        if stdin_handle is not None:
            with suppress(OSError):
                stdin_handle.close()
    if len(result.stdout) > max_bytes:
        raise Rejected("ADB_OUTPUT_REJECTED")
    stderr_text = result.stderr.decode("utf-8", errors="replace")
    if binary_stdout:
        return result.returncode, result.stdout, stderr_text
    return result.returncode, result.stdout.decode("utf-8", errors="replace"), stderr_text


def resolve_uml_device(adb_path, requested_serial=None, *, runner=run_uml_subprocess):
    rc, stdout, _ = runner([adb_path, "devices", "-l"], timeout=30)
    if rc != 0:
        raise Rejected("ADB_QUERY_FAILED")
    lines = stdout.splitlines()
    if not lines or lines[0].strip() != "List of devices attached":
        raise Rejected("DISCOVERY_FORMAT_REJECTED")
    authorized = []
    other_states = {}
    hints_by_serial = {}
    for line in lines[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        if state == "device":
            authorized.append(serial)
            hints = []
            for token in parts[2:]:
                for prefix in ("model:", "product:", "device:"):
                    if token.startswith(prefix):
                        val = token[len(prefix):].strip()
                        if len(val) >= 4:
                            hints.append(val)
                            spaced = val.replace("_", " ")
                            if spaced != val:
                                hints.append(spaced)
            hints_by_serial[serial] = sorted(set(hints))
        else:
            other_states[serial] = state
    if requested_serial:
        req = serial_value(requested_serial.strip())
        if req in authorized:
            return req, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(req, [])}
        if req in other_states:
            raise Rejected("DEVICE_NOT_READY")
        raise Rejected("DEVICE_NOT_FOUND")
    if not authorized:
        raise Rejected("NO_DEVICE")
    if len(authorized) > 1:
        raise Rejected("DEVICE_COUNT_NOT_ONE")
    chosen = serial_value(authorized[0])
    return chosen, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(chosen, [])}


class UmlAdb:
    """Thin mockable ADB command wrapper for --strategy uml."""

    def __init__(self, adb_path, serial, *, runner=run_uml_subprocess):
        self.adb = adb_value(adb_path)
        self.serial = serial_value(serial)
        self.runner = runner
        self.history = []

    def run(self, argv, *, timeout=60, stdin_path=None):
        full = [self.adb, "-s", self.serial, *argv]
        rc, out, err = self.runner(full, timeout=timeout, stdin_path=stdin_path, binary_stdout=False)
        self.history.append({"cmd": argv[:3], "exit_code": rc})
        return rc, out, err

    def run_bytes(self, argv, *, timeout=60):
        full = [self.adb, "-s", self.serial, *argv]
        rc, out, err = self.runner(full, timeout=timeout, stdin_path=None, binary_stdout=True)
        self.history.append({"cmd": argv[:3], "exit_code": rc})
        return rc, out, err


def resolve_default_debian_seed():
    repo_root = Path(__file__).resolve().parents[2]
    for candidate in (
        repo_root.parent / "artifacts" / "distro-rootfs" / "debian-13-rootfs.tar.xz",
        repo_root / "artifacts" / "distro-rootfs" / "debian-13-rootfs.tar.xz",
    ):
        if candidate.is_file():
            return str(candidate)
    return None


def install_uml_apks(adb, target, app_apk=None, test_apk=None, *, skip_install=False):
    manifest = {
        "package": target.app_package,
        "test_package": target.test_package,
        "skip_install": bool(skip_install),
        "app_apk_sha256": None,
        "test_apk_sha256": None,
        "installed_app_path": None,
        "installed_test_path": None,
        "installed_app_sha256": None,
        "installed_test_sha256": None,
        "verified": False,
    }
    apk_specs = [
        ("app", target.app_package, app_apk),
        ("test", target.test_package, test_apk),
    ]
    local_hashes = {}
    for role, _pkg, apk_raw in apk_specs:
        if apk_raw is None:
            continue
        apk_path = Path(apk_raw)
        if not apk_path.is_file():
            raise Rejected(f"{role.upper()}_APK_MISSING")
        digest = qa_guard.sha256_file(apk_path)
        local_hashes[role] = digest
        manifest[f"{role}_apk_sha256"] = digest
        if not skip_install:
            rc, out, _err = adb.run(["install", "-r", "-t", str(apk_path)], timeout=300)
            if rc != 0 or "Success" not in (out or ""):
                raise Rejected(f"{role.upper()}_APK_INSTALL_FAILED")

    for role, pkg, apk_raw in apk_specs:
        rc_p, out_p, _ = adb.run(["shell", "pm", "path", pkg], timeout=30)
        base_path = _parse_pm_path_first(out_p) if rc_p == 0 else None
        if base_path is None:
            raise Rejected(f"{role.upper()}_NOT_INSTALLED")
        manifest[f"installed_{role}_path"] = base_path
        rc_s, out_s, _ = adb.run(["shell", "sha256sum", base_path], timeout=90)
        installed_sha = _parse_sha256_stdout(out_s) if rc_s == 0 else None
        manifest[f"installed_{role}_sha256"] = installed_sha
        if role in local_hashes and installed_sha != local_hashes[role]:
            raise Rejected(f"{role.upper()}_APK_SHA256_MISMATCH")
        if apk_raw is None and installed_sha is not None:
            manifest[f"{role}_apk_sha256"] = installed_sha

    manifest["verified"] = True
    return manifest


def _app_file_sha256(adb, package, rel_path):
    rc, out, _ = adb.run(["shell", "run-as", package, "sha256sum", rel_path], timeout=300)
    if rc != 0:
        return None
    return _parse_sha256_stdout(out)


def ensure_debian_rootfs_seed(adb, package, *, seed_path=None, reuse_from_package=None):
    dest = UML_DEBIAN_SEED_REL
    if seed_path is not None:
        local = Path(seed_path)
        if not local.is_file():
            raise Rejected("ROOTFS_SEED_MISSING")
        expected_sha = qa_guard.sha256_file(local)
        existing_sha = _app_file_sha256(adb, package, dest)
        if existing_sha == expected_sha:
            return {
                "status": "skipped_sha256_match",
                "seed_sha256": expected_sha,
                "destination": dest,
            }
        tok = secrets.token_hex(8)
        tmp_dest = f"{dest}.tmp.{tok}"
        rc_mk, _, _ = adb.run(["shell", "run-as", package, "mkdir", "-p", "files/distro-inputs"], timeout=60)
        if rc_mk != 0:
            raise Rejected("ROOTFS_SEED_MKDIR_FAILED")
        mode = "staged_via_stream"
        try:
            copy_cmd = f"umask 077 && cat > {shlex.quote(tmp_dest)}"
            stream_cmd = f"run-as {package} sh -c {shlex.quote(copy_cmd)}"
            rc_st, out_st, err_st = adb.run(["shell", "-T", stream_cmd], timeout=1800, stdin_path=local)
            staged_sha = _app_file_sha256(adb, package, tmp_dest) if rc_st == 0 else None
            if rc_st != 0 or "chvt: can't find tty" in (out_st + err_st) or staged_sha != expected_sha:
                mode = "staged_via_tmp_fallback"
                remote_tmp = f"/data/local/tmp/w04-seed-{tok}.tar.xz"
                try:
                    rc_push, _, _ = adb.run(["push", str(local), remote_tmp], timeout=1800)
                    if rc_push != 0:
                        raise Rejected("ROOTFS_SEED_PUSH_FAILED")
                    copy_tmp = f"umask 077 && cat {shlex.quote(remote_tmp)} > {shlex.quote(tmp_dest)}"
                    rc_cp, _, _ = adb.run(
                        ["shell", f"run-as {shlex.quote(package)} sh -c {shlex.quote(copy_tmp)}"],
                        timeout=1800,
                    )
                    if rc_cp != 0:
                        raise Rejected("ROOTFS_SEED_COPY_FAILED")
                finally:
                    with suppress(Exception):
                        adb.run(["shell", "rm", "-f", remote_tmp], timeout=60)
                staged_sha = _app_file_sha256(adb, package, tmp_dest)
            if staged_sha != expected_sha:
                raise Rejected("ROOTFS_SEED_SHA256_MISMATCH")
            rc_mv, _, _ = adb.run(["shell", "run-as", package, "mv", "-f", tmp_dest, dest], timeout=60)
            if rc_mv != 0:
                raise Rejected("ROOTFS_SEED_MOVE_FAILED")
            final_sha = _app_file_sha256(adb, package, dest)
            if final_sha != expected_sha:
                raise Rejected("ROOTFS_SEED_SHA256_MISMATCH")
        finally:
            with suppress(Exception):
                adb.run(["shell", "run-as", package, "rm", "-f", tmp_dest], timeout=60)
        return {
            "status": mode,
            "seed_sha256": expected_sha,
            "destination": dest,
        }

    existing_sha = _app_file_sha256(adb, package, dest)
    if existing_sha is not None:
        return {
            "status": "reused_existing",
            "seed_sha256": existing_sha,
            "destination": dest,
        }

    if reuse_from_package:
        src_pkg = package_value(reuse_from_package)
        src_sha = _app_file_sha256(adb, src_pkg, dest)
        if src_sha is None:
            raise Rejected("REUSE_SEED_MISSING")
        tok = secrets.token_hex(8)
        remote_tmp = f"/data/local/tmp/w04-reuse-{tok}.tar.xz"
        tmp_dest = f"{dest}.tmp.{tok}"
        rc_mk, _, _ = adb.run(["shell", "run-as", package, "mkdir", "-p", "files/distro-inputs"], timeout=60)
        if rc_mk != 0:
            raise Rejected("ROOTFS_SEED_MKDIR_FAILED")
        try:
            copy_inner = f"umask 077 && cat {shlex.quote(remote_tmp)} > {shlex.quote(tmp_dest)}"
            shell_script = (
                f"run-as {shlex.quote(src_pkg)} cat {shlex.quote(dest)} > {shlex.quote(remote_tmp)} "
                f"&& chmod 0644 {shlex.quote(remote_tmp)} "
                f"&& run-as {shlex.quote(package)} sh -c {shlex.quote(copy_inner)}"
            )
            rc_cp, _, _ = adb.run(["shell", shell_script], timeout=1800)
            if rc_cp != 0:
                raise Rejected("REUSE_SEED_COPY_FAILED")
            staged_sha = _app_file_sha256(adb, package, tmp_dest)
            if staged_sha != src_sha:
                raise Rejected("ROOTFS_SEED_SHA256_MISMATCH")
            rc_mv, _, _ = adb.run(["shell", "run-as", package, "mv", "-f", tmp_dest, dest], timeout=60)
            if rc_mv != 0:
                raise Rejected("ROOTFS_SEED_MOVE_FAILED")
            final_sha = _app_file_sha256(adb, package, dest)
            if final_sha != src_sha:
                raise Rejected("ROOTFS_SEED_SHA256_MISMATCH")
        finally:
            with suppress(Exception):
                adb.run(["shell", "rm", "-f", remote_tmp], timeout=60)
            with suppress(Exception):
                adb.run(["shell", "run-as", package, "rm", "-f", tmp_dest], timeout=60)
        return {
            "status": "reused_from_package",
            "seed_sha256": src_sha,
            "source_package": src_pkg,
            "destination": dest,
        }

    raise Rejected("ROOTFS_SEED_MISSING")


UML_ALLOWED_HEX64_KEYS = frozenset({
    "apk_sha256",
    "app_apk_sha256",
    "test_apk_sha256",
    "installed_app_sha256",
    "installed_test_sha256",
    "seed_sha256",
    "clipboard_sha256",
    "android_to_linux_sha256",
    "linux_to_android_sha256",
    "expected_sha256",
    "actual_sha256",
    "sha256",
    "bridge_token_sha256",
    "runner_sha256",
})

UML_SENSITIVE_KEY_NAMES = frozenset({
    "serial",
    "adb_serial",
    "device_serial",
    "model",
    "device_model",
    "build_model",
    "product_model",
    "bridge_token",
    "auth_token",
    "token",
    "secret",
})

_MODEL_KV_RE = re.compile(r"\b(?:model|device|product):[^\s,;]+", re.IGNORECASE)
_KV_PAIR_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)=([^\s]+)")


def _is_finite_number(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def sanitize_uml_text(text, *, forbidden_literals=()):
    if not isinstance(text, str):
        return text
    cleaned = text
    for literal in forbidden_literals:
        if isinstance(literal, str) and len(literal) >= 4:
            cleaned = cleaned.replace(literal, "[REDACTED]")
    cleaned = _MODEL_KV_RE.sub("[REDACTED_DEVICE_PROP]", cleaned)
    cleaned = _HEX_64_RE.sub("[REDACTED_TOKEN64]", cleaned)
    return cleaned


def sanitize_uml_value(value, *, key=None, forbidden_literals=()):
    if isinstance(value, dict):
        sanitized = {}
        for k, v in value.items():
            k_str = str(k)
            if k_str.lower() in UML_SENSITIVE_KEY_NAMES:
                continue
            sanitized[k_str] = sanitize_uml_value(v, key=k_str, forbidden_literals=forbidden_literals)
        return sanitized
    if isinstance(value, list):
        return [sanitize_uml_value(item, key=key, forbidden_literals=forbidden_literals) for item in value]
    if isinstance(value, str):
        key_lower = (key or "").lower()
        if key_lower in UML_ALLOWED_HEX64_KEYS:
            cleaned = value
            for literal in forbidden_literals:
                if isinstance(literal, str) and len(literal) >= 4:
                    cleaned = cleaned.replace(literal, "[REDACTED]")
            return cleaned
        return sanitize_uml_text(value, forbidden_literals=forbidden_literals)
    return value


def build_uml_instrument_argv(target, *, run_token, phase="full", bench_seconds=20, instance_id=None):
    argv = [
        "shell", "am", "instrument", "-w", "-r",
        "-e", "run_token", str(run_token),
        "-e", "phase", str(phase),
        "-e", "bench_seconds", str(int(bench_seconds)),
    ]
    if instance_id:
        argv.extend(["-e", "instance_id", str(instance_id)])
    argv.append(target.instrumentation_component)
    return argv


def _try_parse_json_dict(raw_text):
    if not isinstance(raw_text, str) or not raw_text.strip():
        return None
    try:
        parsed = json.loads(raw_text.strip())
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None


def parse_w04_probe_result(stdout, *, fallback_json_text=None):
    marker = UML_PROBE_RESULT_KEY + "="
    for line in (stdout or "").splitlines():
        if marker in line:
            _, _, candidate = line.partition(marker)
            parsed = _try_parse_json_dict(candidate)
            if parsed is not None:
                return parsed, "instrumentation_stdout"
    if fallback_json_text is not None:
        parsed = _try_parse_json_dict(fallback_json_text)
        if parsed is not None:
            return parsed, "fallback_file"
    return None, "missing_or_invalid"


def _parse_kv_fields(line):
    parsed = {}
    for key, raw_val in _KV_PAIR_RE.findall(line):
        low = raw_val.lower()
        if low == "true":
            parsed[key] = True
        elif low == "false":
            parsed[key] = False
        elif re.fullmatch(r"-?\d+", raw_val):
            parsed[key] = int(raw_val)
        elif re.fullmatch(r"-?\d+\.\d+", raw_val):
            parsed[key] = float(raw_val)
        else:
            parsed[key] = raw_val
    return parsed


def parse_uml_logcat(raw_logcat, package):
    pkg_re = re.compile(rf"{re.escape(package)}(?:\.test)?(?=$|[\s(/:,])")
    anr_any_pkg_re = re.compile(r"\bANR in\s+([A-Za-z][A-Za-z0-9_.]*)")
    proc_line_re = re.compile(r"Process:\s+([A-Za-z][A-Za-z0-9_.]*)")
    fatal_sig_proc_re = re.compile(r"\(([A-Za-z][A-Za-z0-9_.:/-]*)\)")

    uml_launcher_lines = []
    audio_relay_events = []
    audio_consumer_sockets = []
    rfb_bench = []
    render_bench = []
    resize_bench = []
    anr_lines = []
    fatal_exception_lines = []
    fatal_signal_lines = []
    summary_lines = []

    lines = (raw_logcat or "").splitlines()
    for idx, line in enumerate(lines):
        if "OrchestellaUmlLauncher" in line:
            uml_launcher_lines.append(line)
            summary_lines.append(line)
            for event in parse_audio_events(line):
                audio_relay_events.append(event)
                if event.get("source") == "audio-relay" and event.get("event") == "consumer-listening":
                    m_sock = re.search(r"\bsocket=([@A-Za-z0-9._-]{1,96})\b", event.get("detail", ""))
                    if m_sock:
                        audio_consumer_sockets.append(m_sock.group(1))
            m_direct_sock = re.search(
                r"audio-relay\s+consumer-listening\b.*\bsocket=([@A-Za-z0-9._-]{1,96})\b",
                line,
            )
            if m_direct_sock and m_direct_sock.group(1) not in audio_consumer_sockets:
                audio_consumer_sockets.append(m_direct_sock.group(1))
        if "OrchestellaRfbBench" in line:
            rfb_bench.append(_parse_kv_fields(line))
            summary_lines.append(line)
        if "OrchestellaRenderBench" in line:
            render_bench.append(_parse_kv_fields(line))
            summary_lines.append(line)
        if "OrchestellaResizeBench" in line:
            resize_bench.append(_parse_kv_fields(line))
            summary_lines.append(line)

        if "ANR in" in line:
            m_anr = anr_any_pkg_re.search(line)
            if not m_anr or pkg_re.search(line) or "orchestella" in m_anr.group(1).lower():
                anr_lines.append(line)
                summary_lines.append(line)
        if "FATAL EXCEPTION" in line:
            matched_pkg = bool(pkg_re.search(line))
            saw_other_proc = False
            for follow in lines[idx + 1: idx + 6]:
                m_proc = proc_line_re.search(follow)
                if m_proc:
                    proc_name = m_proc.group(1)
                    if pkg_re.search(proc_name) or "orchestella" in proc_name.lower():
                        matched_pkg = True
                    else:
                        saw_other_proc = True
                    break
            if matched_pkg or not saw_other_proc:
                fatal_exception_lines.append(line)
                summary_lines.append(line)
        if "Fatal signal" in line:
            procs = fatal_sig_proc_re.findall(line)
            relevant = (
                bool(pkg_re.search(line))
                or any(tok in line for tok in ("orchestella", "libuml_", "labwc", "wayvnc"))
                or not any("." in p for p in procs)
            )
            if relevant:
                fatal_signal_lines.append(line)
                summary_lines.append(line)

    return {
        "uml_launcher_count": len(uml_launcher_lines),
        "audio_relay_events": audio_relay_events[-40:],
        "audio_consumer_sockets": audio_consumer_sockets[-10:],
        "rfb_bench": rfb_bench[-40:],
        "render_bench": render_bench[-40:],
        "resize_bench": resize_bench[-40:],
        "anr_count": len(anr_lines),
        "fatal_exception_count": len(fatal_exception_lines),
        "fatal_signal_count": len(fatal_signal_lines),
        "summary_lines": summary_lines[-400:],
    }


def _query_uml_ps(adb):
    rc, out, _ = adb.run(["shell", "ps", "-ef"], timeout=30)
    if rc != 0:
        rc2, out2, _ = adb.run(["shell", "ps", "-A"], timeout=30)
        if rc2 != 0:
            raise Rejected("PS_QUERY_FAILED")
        return out2
    return out


def poll_uml_residual_after(
    adb,
    *,
    initial_wait=2.0,
    max_wait=10.0,
    poll_interval=1.0,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
):
    if initial_wait > 0:
        sleep_fn(float(initial_wait))
    deadline = clock_fn() + float(max_wait)
    residuals = find_uml_residual_processes(_query_uml_ps(adb))
    while residuals and clock_fn() < deadline:
        sleep_fn(float(poll_interval))
        residuals = find_uml_residual_processes(_query_uml_ps(adb))
    return residuals


def _eval_first_frame(payload):
    sec = payload.get("desktop_first_frame_ready")
    if not isinstance(sec, dict):
        sec = payload.get("first_frame") if isinstance(payload.get("first_frame"), dict) else {}
    state = sec.get("state")
    non_solid = sec.get("non_solid_first_frame")
    if non_solid is None:
        non_solid = sec.get("non_solid_frame")
    generation = sec.get("generation")
    gen_ok = isinstance(generation, str) and bool(_HEX_32_RE.fullmatch(generation))
    ok = (state == "ready") and (non_solid is True) and gen_ok
    reasons = []
    if state != "ready":
        reasons.append("STATE_NOT_READY")
    if non_solid is not True:
        reasons.append("SOLID_OR_MISSING_FIRST_FRAME")
    if not gen_ok:
        reasons.append("GENERATION_NOT_32HEX")
    return {
        "status": "pass" if ok else "fail",
        "reason": "FIRST_FRAME_READY" if ok else ",".join(reasons),
        "state": state,
        "non_solid_first_frame": bool(non_solid is True),
        "generation": generation if gen_ok else None,
        "renderer": sec.get("renderer", "2D software (Pixman)"),
        "gpu_acceleration_claimed": False,
        "width": sec.get("width"),
        "height": sec.get("height"),
    }


def _eval_input_ime_clipboard(payload):
    sec = payload.get("input_ime_clipboard")
    if not isinstance(sec, dict):
        sec = {}
    inp = sec.get("input") if isinstance(sec.get("input"), dict) else {}
    touch_ok = (sec.get("touch_ok") if "touch_ok" in sec else inp.get("touch")) is True
    right_click_ok = (sec.get("right_click_ok") if "right_click_ok" in sec else inp.get("right_click")) is True
    scroll_ok = (sec.get("scroll_ok") if "scroll_ok" in sec else inp.get("scroll")) is True
    keymouse_ok = (sec.get("keymouse_ok") if "keymouse_ok" in sec else inp.get("keymouse")) is True

    ime = sec.get("ime") if isinstance(sec.get("ime"), dict) else {}
    ime_ok = (sec.get("ime_chinese_exact_match") if "ime_chinese_exact_match" in sec else ime.get("exact_match")) is True

    clip = sec.get("clipboard") if isinstance(sec.get("clipboard"), dict) else {}
    a2l_ok = (sec.get("android_to_linux_match") if "android_to_linux_match" in sec else clip.get("android_to_linux_match")) is True
    l2a_ok = (sec.get("linux_to_android_match") if "linux_to_android_match" in sec else clip.get("linux_to_android_match")) is True
    a2l_sha = sec.get("android_to_linux_sha256") or clip.get("android_to_linux_sha256")
    l2a_sha = sec.get("linux_to_android_sha256") or clip.get("linux_to_android_sha256")
    clip_sha = sec.get("clipboard_sha256") or clip.get("clipboard_sha256") or a2l_sha

    sha_valid = True
    for candidate in (a2l_sha, l2a_sha, clip_sha):
        if candidate is not None and not (isinstance(candidate, str) and _SHA256_HEX_RE.fullmatch(candidate)):
            sha_valid = False

    reasons = []
    if not (touch_ok and right_click_ok and scroll_ok and keymouse_ok):
        reasons.append("INPUT_CHECK_FAILED")
    if not ime_ok:
        reasons.append("IME_CHINESE_MISMATCH")
    if not (a2l_ok and l2a_ok and sha_valid):
        reasons.append("CLIPBOARD_BIDIRECTIONAL_MISMATCH")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "INPUT_IME_CLIPBOARD_OK" if ok else ",".join(reasons),
        "touch_ok": touch_ok,
        "right_click_ok": right_click_ok,
        "scroll_ok": scroll_ok,
        "keymouse_ok": keymouse_ok,
        "ime_chinese_exact_match": ime_ok,
        "android_to_linux_match": a2l_ok,
        "linux_to_android_match": l2a_ok,
        "android_to_linux_sha256": a2l_sha.lower() if isinstance(a2l_sha, str) and _SHA256_HEX_RE.fullmatch(a2l_sha) else None,
        "linux_to_android_sha256": l2a_sha.lower() if isinstance(l2a_sha, str) and _SHA256_HEX_RE.fullmatch(l2a_sha) else None,
        "clipboard_sha256": clip_sha.lower() if isinstance(clip_sha, str) and _SHA256_HEX_RE.fullmatch(clip_sha) else None,
    }


def _eval_resize_three_stage(payload):
    sec = payload.get("resize_three_stage")
    if not isinstance(sec, dict):
        sec = {}
    rotations = sec.get("rotations")
    if not isinstance(rotations, list):
        rotations = []
    require_static = sec.get("requires_static_transitions") is True
    static_rotations = sec.get("static_rotations")
    if not isinstance(static_rotations, list):
        static_rotations = []
    stale = sec.get("stale_confirmations_dropped")
    timeout_count = sec.get("timeout_count", 0)
    durations = []
    static_durations = []
    stages_valid = True
    any_over_budget = False
    stale_on_w045_rotation = False
    for index, rot in enumerate(rotations + static_rotations):
        if not isinstance(rot, dict):
            stages_valid = False
            continue
        t_enq = rot.get("t_resize_enqueued_ms", rot.get("t_resize_enqueued"))
        t_app = rot.get("t_compositor_applied_ms", rot.get("t_compositor_applied"))
        t_pre = rot.get("t_generation_first_frame_presented_ms", rot.get("t_generation_first_frame_presented"))
        if not (_is_finite_number(t_enq) and _is_finite_number(t_app) and _is_finite_number(t_pre)):
            stages_valid = False
        elif require_static and not (0 < t_enq <= t_app <= t_pre):
            stages_valid = False
        if require_static:
            if rot.get("current_capture_confirmed") is not True:
                stages_valid = False
            per_rotation_stale = rot.get("stale_confirmations_dropped")
            if type(per_rotation_stale) is not int or per_rotation_stale != 0:
                stale_on_w045_rotation = True
        total = rot.get("total_ms")
        if require_static and _is_finite_number(t_pre) and _is_finite_number(t_enq):
            elapsed = t_pre - t_enq
            if not _is_finite_number(total) or not math.isclose(total, elapsed, rel_tol=0, abs_tol=0.01):
                stages_valid = False
            total = elapsed
        elif total is None and _is_finite_number(t_pre) and _is_finite_number(t_enq):
            total = t_pre - t_enq if t_pre >= t_enq else t_pre
        if not _is_finite_number(total) or total < 0:
            stages_valid = False
        else:
            target_durations = durations if index < len(rotations) else static_durations
            target_durations.append(float(total))
            if total >= 3000.0 or rot.get("timed_out") is True:
                any_over_budget = True

    reasons = []
    if len(rotations) < 3:
        reasons.append("ROTATION_COUNT_LT_3")
    if require_static and len(static_rotations) < 3:
        reasons.append("STATIC_ROTATION_COUNT_LT_3")
    if require_static and sec.get("load_ready") is not True:
        reasons.append("RESIZE_LOAD_NOT_READY")
    if require_static and sec.get("load_cleanup_ok") is not True:
        reasons.append("RESIZE_LOAD_CLEANUP_FAILED")
    if not stages_valid:
        reasons.append("RESIZE_STAGES_INVALID")
    if any_over_budget or (isinstance(timeout_count, int) and timeout_count > 0):
        reasons.append("RESIZE_TIMEOUT_OR_OVER_3000MS")
    if stale != 0 or isinstance(stale, bool) or stale_on_w045_rotation:
        reasons.append("STALE_CONFIRMATIONS_NONZERO")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "RESIZE_THREE_STAGE_OK" if ok else ",".join(reasons),
        "rotation_count": len(rotations),
        "max_total_ms": max(durations + static_durations, default=None),
        "durations_ms": durations,
        "static_rotation_count": len(static_rotations),
        "static_durations_ms": static_durations,
        "stale_confirmations_dropped": stale,
        "timeout_count": timeout_count,
    }


def _eval_dual_hop_and_reconnect(payload):
    sec = payload.get("dual_hop_and_reconnect")
    if not isinstance(sec, dict):
        sec = {}
    hop_count = sec.get("hop_count")
    if hop_count is None and isinstance(sec.get("hops"), list):
        hop_count = len(sec["hops"])
    guest_pid = sec.get("guest_pid", sec.get("guestPid"))
    reconnect_pid = sec.get("reconnect_guest_pid", sec.get("reconnectGuestPid", guest_pid))
    same_pid = sec.get("same_guest_pid") is True
    if not same_pid and isinstance(guest_pid, int) and guest_pid > 0 and reconnect_pid == guest_pid:
        same_pid = True
    dwell_ms = sec.get("background_dwell_ms")
    if dwell_ms is None and _is_finite_number(sec.get("background_seconds")):
        dwell_ms = float(sec["background_seconds"]) * 1000.0
    reconnect_ok = sec.get("reconnect_ok") is True

    reasons = []
    if not isinstance(hop_count, int) or isinstance(hop_count, bool) or hop_count < 3:
        reasons.append("DUAL_HOP_COUNT_LT_3")
    if not same_pid or (isinstance(guest_pid, int) and isinstance(reconnect_pid, int) and guest_pid != reconnect_pid):
        reasons.append("GUEST_PID_CHANGED")
    if not _is_finite_number(dwell_ms) or float(dwell_ms) < 15000.0:
        reasons.append("BACKGROUND_DWELL_LT_15S")
    if not reconnect_ok:
        reasons.append("BACKGROUND_RECONNECT_FAILED")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "DUAL_HOP_AND_RECONNECT_OK" if ok else ",".join(reasons),
        "hop_count": hop_count,
        "guest_pid": guest_pid,
        "reconnect_guest_pid": reconnect_pid,
        "same_guest_pid": same_pid,
        "background_dwell_ms": dwell_ms,
        "reconnect_ok": reconnect_ok,
    }


def _eval_audio_loop(payload, logcat_info):
    sec = payload.get("audio_loop")
    if not isinstance(sec, dict):
        sec = {}
    sock = sec.get("socket") or sec.get("audio_socket")
    if not sock and logcat_info.get("audio_consumer_sockets"):
        sock = "@" + logcat_info["audio_consumer_sockets"][-1].lstrip("@")
    sock_ok = isinstance(sock, str) and bool(_UML_AUDIO_SOCKET_RE.fullmatch(sock))
    nonzero = sec.get("nonzero_bytes")
    nonzero_ok = isinstance(nonzero, int) and not isinstance(nonzero, bool) and nonzero > 0
    speaker_state = sec.get("speaker_playback_state")
    speaker_ok = (
        sec.get("speaker_playback_ok") is True
        or (isinstance(speaker_state, str) and speaker_state.strip().lower() in ("running", "playing", "active", "started", "ok", "audible", "completed"))
    )

    reasons = []
    if not sock_ok:
        reasons.append("AUDIO_SOCKET_FORMAT_INVALID")
    if not nonzero_ok:
        reasons.append("AUDIO_NONZERO_BYTES_ZERO")
    if not speaker_ok:
        reasons.append("AUDIO_SPEAKER_PLAYBACK_NOT_READY")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "AUDIO_LOOP_OK" if ok else ",".join(reasons),
        "socket": sock,
        "pcm_bytes": sec.get("pcm_bytes"),
        "nonzero_bytes": nonzero,
        "speaker_playback_state": speaker_state,
        "logcat_consumer_sockets": logcat_info.get("audio_consumer_sockets", []),
    }


def _eval_zrle_2d_baseline(payload, *, bench_seconds=20):
    sec = payload.get("zrle_2d_baseline")
    if not isinstance(sec, dict):
        sec = {}
    scenarios_out = {}
    reasons = []
    for name in ("static", "terminal", "drag"):
        sc = sec.get(name)
        if not isinstance(sc, dict):
            reasons.append(f"MISSING_SCENARIO_{name.upper()}")
            continue
        rx_fps = sc.get("rx_fps")
        presented_fps = sc.get("presented_fps")
        latency = sc.get("latency_ms", sc.get("latency", sc.get("frame_latency_ms", sc.get("p95_latency_ms"))))
        app_cpu = sc.get("app_cpu_pct")
        uml_cpu = sc.get("uml_cpu_pct")
        total_pss = sc.get("total_pss_mb")
        metrics = (rx_fps, presented_fps, latency, app_cpu, uml_cpu, total_pss)
        if not all(_is_finite_number(m) and float(m) >= 0.0 for m in metrics):
            reasons.append(f"INVALID_METRICS_{name.upper()}")
        elif float(total_pss) <= 0.0:
            reasons.append(f"INVALID_PSS_{name.upper()}")
        elif name in ("terminal", "drag") and (float(rx_fps) <= 0.0 or float(presented_fps) <= 0.0):
            reasons.append(f"ZERO_FPS_{name.upper()}")
        scenarios_out[name] = {
            "rx_fps": rx_fps,
            "presented_fps": presented_fps,
            "latency_ms": latency,
            "input_to_display_ms": sc.get("input_to_display_ms"),
            "present_ms": sc.get("present_ms"),
            "app_cpu_pct": app_cpu,
            "uml_cpu_pct": uml_cpu,
            "total_pss_mb": total_pss,
        }
    window_sec = sec.get("window_seconds", bench_seconds)
    if not _is_finite_number(window_sec) or float(window_sec) <= 0:
        reasons.append("INVALID_BENCH_WINDOW")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "ZRLE_2D_BASELINE_OK" if ok else ",".join(reasons),
        "window_seconds": window_sec,
        "scenarios": scenarios_out,
    }


def _eval_clean_shutdown(payload, logcat_info, residual_after):
    sec = payload.get("clean_shutdown") if isinstance(payload.get("clean_shutdown"), dict) else {}
    residual_count = len(residual_after)
    anr_count = int(logcat_info.get("anr_count", 0))
    fatal_exc_count = int(logcat_info.get("fatal_exception_count", 0))
    fatal_sig_count = int(logcat_info.get("fatal_signal_count", 0))
    shutdown_confirmed = sec.get("shutdown_confirmed", True) is not False

    reasons = []
    if residual_count > 0:
        reasons.append("RESIDUAL_PROCESSES_AFTER_RUN")
    if anr_count > 0:
        reasons.append("ANR_DETECTED")
    if fatal_exc_count > 0:
        reasons.append("FATAL_EXCEPTION_DETECTED")
    if fatal_sig_count > 0:
        reasons.append("FATAL_SIGNAL_DETECTED")
    if not shutdown_confirmed:
        reasons.append("SHUTDOWN_NOT_CONFIRMED")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "CLEAN_SHUTDOWN_OK" if ok else ",".join(reasons),
        "residual_process_count": residual_count,
        "residual_processes": residual_after,
        "anr_count": anr_count,
        "fatal_exception_count": fatal_exc_count,
        "fatal_signal_count": fatal_sig_count,
        "shutdown_confirmed": shutdown_confirmed,
    }


def _normalize_w04_probe_payload(probe_payload):
    """Normalize W04DesktopAcceptanceProbe nested `phases` schema to flat evaluation keys."""
    if not isinstance(probe_payload, dict):
        return probe_payload
    phases = probe_payload.get("phases")
    if not isinstance(phases, dict):
        return probe_payload

    normalized = dict(probe_payload)

    # 1. First-frame gate
    if "desktop_first_frame_ready" not in normalized and isinstance(phases.get("first_frame"), dict):
        ff = phases["first_frame"]
        unique_colors = ff.get("unique_colors")
        non_solid = ff.get("non_solid_first_frame")
        if non_solid is None and isinstance(unique_colors, int) and not isinstance(unique_colors, bool):
            non_solid = unique_colors > 1
        normalized["desktop_first_frame_ready"] = {
            "state": ff.get("state", ff.get("guest_state")),
            "non_solid_first_frame": bool(non_solid),
            "generation": ff.get("generation"),
            "renderer": probe_payload.get("renderer_honesty", "2D software (Pixman)"),
            "width": ff.get("frame_width", ff.get("width")),
            "height": ff.get("frame_height", ff.get("height")),
            "first_frame_ms": ff.get("first_frame_ms"),
            "unique_colors": unique_colors,
            "hud_text": ff.get("hud_text"),
            "zrle_enabled": ff.get("zrle_enabled"),
        }

    # 2. Input, IME & bidirectional clipboard
    if "input_ime_clipboard" not in normalized and isinstance(phases.get("interactive"), dict):
        inter = phases["interactive"]
        ime = inter.get("ime") if isinstance(inter.get("ime"), dict) else {}
        clip = inter.get("clipboard") if isinstance(inter.get("clipboard"), dict) else {}
        a2w = clip.get("android_to_wayland") if isinstance(clip.get("android_to_wayland"), dict) else {}
        w2a = clip.get("wayland_to_android") if isinstance(clip.get("wayland_to_android"), dict) else {}
        normalized["input_ime_clipboard"] = {
            "touch_ok": inter.get("trackpad_moved") is True,
            "right_click_ok": inter.get("right_click_frame_changed") is True,
            "scroll_ok": inter.get("two_finger_scroll_dispatched") is True,
            "keymouse_ok": (inter.get("external_key_dispatched") is True and inter.get("external_pointer_dispatched") is True),
            "ime_chinese_exact_match": ime.get("matched") is True,
            "android_to_linux_match": a2w.get("matched") is True,
            "linux_to_android_match": w2a.get("matched") is True,
            "android_to_linux_sha256": a2w.get("actual_sha256") or a2w.get("expected_sha256"),
            "linux_to_android_sha256": w2a.get("actual_sha256") or w2a.get("expected_sha256"),
        }

    # 3. Static and high-load three-stage resize, preserving historical W04 receipts.
    if "resize_three_stage" not in normalized and isinstance(phases.get("resize"), dict):
        rz = phases["resize"]
        if rz.get("requires_static_transitions") is True:
            normalized["resize_three_stage"] = {
                "rotations": rz.get("transitions"),
                "static_rotations": rz.get("static_transitions"),
                "requires_static_transitions": True,
                "stale_confirmations_dropped": rz.get("max_stale_confirmations_dropped"),
                "load_ready": rz.get("load_ready"),
                "load_cleanup_ok": rz.get("load_cleanup_ok"),
            }
    if "resize_three_stage" not in normalized and isinstance(phases.get("resize"), dict):
        rz = phases["resize"]
        raw_transitions = rz.get("transitions") if isinstance(rz.get("transitions"), list) else []
        rotations = []
        timeout_count = 0
        for item in raw_transitions:
            if not isinstance(item, dict):
                continue
            enq_to_comp = item.get("enqueue_to_compositor_ms")
            comp_to_frame = item.get("compositor_to_first_frame_ms")
            total = item.get("total_ms")
            if _is_finite_number(total) and float(total) >= 3000.0:
                timeout_count += 1
            rotations.append({
                "t_resize_enqueued_ms": (
                    float(item["t_resize_enqueued_ms"])
                    if _is_finite_number(item.get("t_resize_enqueued_ms"))
                    else 0.0
                ),
                "t_compositor_applied_ms": (
                    float(item["t_compositor_applied_ms"])
                    if _is_finite_number(item.get("t_compositor_applied_ms"))
                    else (float(enq_to_comp) if _is_finite_number(enq_to_comp) else None)
                ),
                "t_generation_first_frame_presented_ms": (
                    float(item["t_generation_first_frame_presented_ms"])
                    if _is_finite_number(item.get("t_generation_first_frame_presented_ms"))
                    else (
                        float(enq_to_comp) + float(comp_to_frame)
                        if _is_finite_number(enq_to_comp) and _is_finite_number(comp_to_frame)
                        else total
                    )
                ),
                "total_ms": total,
                "width": item.get("width"),
                "height": item.get("height"),
                "orientation": item.get("orientation"),
            })
        normalized["resize_three_stage"] = {
            "rotations": rotations,
            "stale_confirmations_dropped": rz.get("max_stale_confirmations_dropped", rz.get("stale_confirmations_dropped")),
            "timeout_count": timeout_count,
        }

    # 4. Dual-hop & 15s background reconnect
    if "dual_hop_and_reconnect" not in normalized and isinstance(phases.get("dual_hop"), dict):
        dh = phases["dual_hop"]
        hops = dh.get("hops") if isinstance(dh.get("hops"), list) else []
        frames_before = dh.get("frames_before_background")
        frames_after = dh.get("frames_after_background")
        reconnect_ok = (
            dh.get("guest_pid_preserved") is True
            and isinstance(frames_before, int)
            and isinstance(frames_after, int)
            and frames_after > frames_before
        )
        normalized["dual_hop_and_reconnect"] = {
            "hop_count": len(hops),
            "guest_pid": dh.get("initial_guest_pid"),
            "reconnect_guest_pid": dh.get("initial_guest_pid") if dh.get("guest_pid_preserved") is True else -1,
            "same_guest_pid": dh.get("guest_pid_preserved") is True,
            "background_dwell_ms": dh.get("background_dwell_ms"),
            "background_reconnect_ms": dh.get("background_reconnect_ms"),
            "reconnect_ok": reconnect_ok,
        }

    # 5. Audio closed loop
    if "audio_loop" not in normalized and isinstance(phases.get("audio"), dict):
        au = phases["audio"]
        direct = au.get("direct_socket_probe") if isinstance(au.get("direct_socket_probe"), dict) else {}
        speaker = au.get("speaker_player") if isinstance(au.get("speaker_player"), dict) else {}
        written_delta = speaker.get("written_bytes_delta")
        normalized["audio_loop"] = {
            "socket": au.get("audio_socket"),
            "pcm_bytes": direct.get("pcm_bytes"),
            "nonzero_bytes": direct.get("nonzero_bytes"),
            "rms": direct.get("rms"),
            "first_byte_latency_ms": direct.get("first_byte_latency_ms"),
            "speaker_playback_state": speaker.get("state"),
            "speaker_playback_ok": (
                isinstance(speaker.get("state"), str)
                and speaker.get("state").strip().lower() in ("running", "playing")
                and isinstance(written_delta, int)
                and written_delta > 0
            ),
        }

    # 6. 2D ZRLE 3-scenario baseline
    if "zrle_2d_baseline" not in normalized and isinstance(phases.get("bench"), dict):
        bn = phases["bench"]
        raw_sc = bn.get("scenarios") if isinstance(bn.get("scenarios"), dict) else {}
        mapped = {
            "window_seconds": bn.get("bench_seconds"),
            "frame_width": bn.get("frame_width"),
            "frame_height": bn.get("frame_height"),
            "display_refresh_hz": bn.get("display_refresh_hz"),
        }
        for name in ("static", "terminal", "drag"):
            sc = raw_sc.get(name)
            if isinstance(sc, dict):
                sc_copy = dict(sc)
                if "latency_ms" not in sc_copy:
                    i2d = sc.get("input_to_display_ms")
                    if _is_finite_number(i2d) and float(i2d) > 0.0:
                        sc_copy["latency_ms"] = i2d
                    else:
                        sc_copy["latency_ms"] = sc.get("present_ms", sc.get("frame_interval_p50_ms", sc.get("first_frame_ms")))
                mapped[name] = sc_copy
        normalized["zrle_2d_baseline"] = mapped

    # 7. Clean shutdown
    if "clean_shutdown" not in normalized and isinstance(phases.get("stop"), dict):
        st = phases["stop"]
        normalized["clean_shutdown"] = {
            "shutdown_confirmed": (
                st.get("stopped") is True
                and st.get("forced") is not True
                and st.get("skipped") is not True
            ),
        }

    return normalized


def evaluate_uml_acceptance(probe_payload, logcat_info, residual_after, *, expected_run_token=None, bench_seconds=20):
    if not isinstance(probe_payload, dict):
        return {
            "passed": False,
            "failure_reason": "PROBE_RESULT_MISSING",
            "sections": {
                "clean_shutdown": _eval_clean_shutdown({}, logcat_info, residual_after),
            },
        }
    actual_token = probe_payload.get("run_token", probe_payload.get("runToken"))
    if expected_run_token is not None and actual_token != expected_run_token:
        return {
            "passed": False,
            "failure_reason": "RUN_TOKEN_MISMATCH",
            "sections": {
                "clean_shutdown": _eval_clean_shutdown(probe_payload, logcat_info, residual_after),
            },
        }
    eval_payload = _normalize_w04_probe_payload(probe_payload)
    sections = {
        "desktop_first_frame_ready": _eval_first_frame(eval_payload),
        "input_ime_clipboard": _eval_input_ime_clipboard(eval_payload),
        "resize_three_stage": _eval_resize_three_stage(eval_payload),
        "dual_hop_and_reconnect": _eval_dual_hop_and_reconnect(eval_payload),
        "audio_loop": _eval_audio_loop(eval_payload, logcat_info),
        "zrle_2d_baseline": _eval_zrle_2d_baseline(eval_payload, bench_seconds=bench_seconds),
        "clean_shutdown": _eval_clean_shutdown(eval_payload, logcat_info, residual_after),
    }
    failed = [name for name, item in sections.items() if item.get("status") != "pass"]
    if probe_payload.get("status") == "error":
        failed.append("instrumentation_error")
    return {
        "passed": len(failed) == 0,
        "failure_reason": None if not failed else ",".join(failed),
        "sections": sections,
    }


def evaluate_network_window(receipt):
    """Evaluate a W04.5 network stability window receipt against strict P0 acceptance rules."""
    errors = []
    if not isinstance(receipt, dict):
        return {"status": "FAIL", "errors": ["RECEIPT_NOT_DICT"]}
    if receipt.get("diagnostic_only") is True:
        errors.append("DIAGNOSTIC_ONLY_NOT_ACCEPTANCE")

    probe_record = receipt.get("probe_record")
    if not isinstance(probe_record, dict) or probe_record.get("status") != "ok":
        errors.append("PROBE_RECORD_NOT_OK")

    net = receipt.get("network")
    if not isinstance(net, dict):
        return {"status": "FAIL", "errors": errors + ["NETWORK_SECTION_MISSING"]}

    if net.get("passed") is not True:
        errors.append("NETWORK_PROBE_NOT_PASSED")

    req_transport = str(receipt.get("transport_requested", "")).strip().lower()
    expected_label = {"shm": "SHM", "zrle": "ZRLE"}.get(req_transport)
    initial_transport = net.get("initial_transport")
    final_transport = net.get("final_transport")
    if expected_label is None:
        errors.append("TRANSPORT_REQUESTED_INVALID")
    else:
        if initial_transport != expected_label:
            errors.append(f"INITIAL_TRANSPORT_MISMATCH:{initial_transport}!={expected_label}")
        if final_transport != expected_label:
            errors.append(f"FINAL_TRANSPORT_MISMATCH:{final_transport}!={expected_label}")

    pid_before = net.get("guest_pid_before")
    pid_after = net.get("guest_pid_after")
    if not (isinstance(pid_before, int) and not isinstance(pid_before, bool) and pid_before > 0
            and pid_before == pid_after):
        errors.append("GUEST_PID_MISMATCH")

    if net.get("keyboard_echo") != "both":
        errors.append("KEYBOARD_ECHO_INCOMPLETE")

    if net.get("fixture_cleanup_acknowledged") is not True:
        errors.append("FIXTURE_CLEANUP_UNACKNOWLEDGED")

    gap_floor = net.get("gap_reporting_floor_ms", 500)
    for metric_key in ("host_rendered_frames", "received_frames", "audio_track_bytes"):
        metric = net.get(metric_key)
        if not isinstance(metric, dict):
            errors.append(f"{metric_key.upper()}_MISSING")
            continue
        delta = metric.get("delta")
        final_gap = metric.get("final_gap_ms")
        if not _is_finite_number(delta) or delta <= 0:
            errors.append(f"{metric_key.upper()}_NO_PROGRESS")
        if not _is_finite_number(final_gap) or final_gap >= gap_floor:
            errors.append(f"{metric_key.upper()}_NOT_RECOVERED")

    if receipt.get("cycle_requested") is True:
        actions = receipt.get("actions")
        if not isinstance(actions, list) or len(actions) < 2:
            errors.append("ROUTE_ACTIONS_MISSING")
        events = net.get("default_network_events")
        if not isinstance(events, list):
            errors.append("DEFAULT_NETWORK_EVENTS_MISSING")
        else:
            saw_lost = False
            saw_validated_after_lost = False
            saw_route_change = False
            prev_route = None
            for ev in events:
                if not isinstance(ev, dict):
                    continue
                route = ev.get("route")
                validated = ev.get("validated") is True
                if route == "lost":
                    saw_lost = True
                elif saw_lost and validated:
                    saw_validated_after_lost = True
                if prev_route is not None and route != prev_route:
                    saw_route_change = True
                prev_route = route
            if not (saw_lost and saw_validated_after_lost) and not saw_route_change:
                errors.append("DEFAULT_ROUTE_TRANSITION_NOT_OBSERVED")

    stop = receipt.get("stop")
    if not isinstance(stop, dict) or stop.get("stopped") is not True or stop.get("forced") is not False:
        errors.append("CLEAN_STOP_NOT_CONFIRMED")

    procs_after = receipt.get("processes_after_probe")
    if not isinstance(procs_after, dict) or len(procs_after) != 0:
        errors.append("RESIDUAL_PROCESSES_PRESENT")

    restored = receipt.get("restored")
    if not isinstance(restored, dict) or not restored or not all(v is True for v in restored.values()):
        errors.append("DEVICE_SETTINGS_NOT_RESTORED")

    return {"status": "PASS" if not errors else "FAIL", "errors": errors}


def _write_uml_outputs(
    args,
    report,
    *,
    logcat_lines=(),
    screencap_bytes=None,
    manifest=None,
    forbidden_literals=(),
):
    sanitized_report = sanitize_uml_value(report, forbidden_literals=forbidden_literals)
    written_paths = {}

    if getattr(args, "evidence_dir", None):
        raw_ev_dir = Path(args.evidence_dir)
        if raw_ev_dir.is_symlink():
            raise Rejected("EVIDENCE_DIR_SYMLINK")
        ev_dir = raw_ev_dir.resolve()
        repo_root = Path(__file__).resolve().parents[2]
        try:
            ev_dir.relative_to(repo_root)
        except ValueError:
            pass
        else:
            raise Rejected("EVIDENCE_DIR_INSIDE_REPO")
        ev_dir.mkdir(parents=True, exist_ok=True)
        report_file = ev_dir / "w04-05-acceptance.json"
        report_file.write_text(
            json.dumps(sanitized_report, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        written_paths["report"] = str(report_file)

        sanitized_logcat = [
            sanitize_uml_text(line, forbidden_literals=forbidden_literals)
            for line in logcat_lines
        ]
        logcat_file = ev_dir / "logcat-summary.txt"
        logcat_file.write_text("\n".join(sanitized_logcat) + ("\n" if sanitized_logcat else ""), encoding="utf-8")
        written_paths["logcat_summary"] = str(logcat_file)

        if isinstance(screencap_bytes, (bytes, bytearray)) and bytes(screencap_bytes).startswith(b"\x89PNG\r\n\x1a\n"):
            cap_file = ev_dir / "desktop-screencap.png"
            cap_file.write_bytes(bytes(screencap_bytes))
            written_paths["screencap"] = str(cap_file)

        if manifest is not None:
            sanitized_manifest = sanitize_uml_value(manifest, forbidden_literals=forbidden_literals)
            manifest_file = ev_dir / "candidate-manifest.json"
            manifest_file.write_text(
                json.dumps(sanitized_manifest, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
                encoding="utf-8",
            )
            written_paths["candidate_manifest"] = str(manifest_file)

    if getattr(args, "output_root", None) and getattr(args, "output", None):
        out_file = output_path(args.output_root, args.output)
        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_text(
            json.dumps(sanitized_report, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        written_paths["output"] = str(out_file)

    if getattr(args, "walkcheck", None) and getattr(args, "output_root", None):
        walk_file = output_path(args.output_root, args.walkcheck, extensions=(".yaml",))
        walk_file.parent.mkdir(parents=True, exist_ok=True)
        walk_file.write_text(
            walkcheck_yaml(args.device_alias, sanitized_report.get("instance_alias", "instance-auto")),
            encoding="utf-8",
        )
        written_paths["walkcheck"] = str(walk_file)

    return sanitized_report, written_paths


def check_uml(
    args,
    *,
    adb_factory=None,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
    run_token_factory=None,
    default_seed_resolver=resolve_default_debian_seed,
):
    started = clock_fn()
    device_alias = alias(getattr(args, "device_alias", None) or "device-4k")
    forbidden_literals = []
    if getattr(args, "serial", None):
        forbidden_literals.append(str(args.serial))

    uml_missing = []

    def note_uml_missing(item_id, reason, remediation):
        entry = {"id": item_id, "reason": reason, "remediation": remediation}
        if entry not in uml_missing:
            uml_missing.append(entry)

    preconditions = {
        "qa_package_valid": False,
        "device_ready": False,
        "host_page_size": None,
        "stayon_usb_applied": False,
        "apks_verified": False,
        "seed_ready": False,
        "residual_before_count": None,
        "logcat_cleared": False,
    }
    report = {
        "schema_version": 2,
        "kind": "gui_desktop_acceptance",
        "strategy": "uml",
        "device_alias": device_alias,
        "instance_alias": "instance-" + str(args.instance_id)[:8] if getattr(args, "instance_id", None) else "instance-auto",
        "package": getattr(args, "package", None),
        "profile": PROFILE,
        "phase": getattr(args, "phase", "full"),
        "bench_seconds": int(getattr(args, "bench_seconds", 20)),
        "renderer": "2D software (Pixman)",
        "gpu_acceleration_claimed": False,
        "serials_recorded": False,
        "tokens_recorded": False,
        "models_recorded": False,
        "preconditions": preconditions,
        "sections": {},
        "missing": uml_missing,
        "blocked_reason": None,
        "failure_reason": None,
        "probe_result_source": None,
        "logcat_summary": {},
        "passed": False,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
    }
    manifest = {
        "device_alias": device_alias,
        "package": getattr(args, "package", None),
        "runner_sha256": qa_guard.sha256_file(Path(__file__)),
        "timestamp_utc": report["timestamp_utc"],
    }
    logcat_summary_lines = []
    screencap_bytes = None

    def finish_uml(exit_code):
        report["passed"] = exit_code == 0
        report["seconds"] = round(max(0.0, clock_fn() - started), 3)
        sanitized, paths = _write_uml_outputs(
            args,
            report,
            logcat_lines=logcat_summary_lines,
            screencap_bytes=screencap_bytes,
            manifest=manifest,
            forbidden_literals=tuple(forbidden_literals),
        )
        print(json.dumps({
            "exit": exit_code,
            "strategy": "uml",
            "passed": sanitized["passed"],
            "blocked_reason": sanitized.get("blocked_reason"),
            "failure_reason": sanitized.get("failure_reason"),
            "sections": {k: v.get("status") for k, v in sanitized.get("sections", {}).items()},
            "outputs": paths,
        }, sort_keys=True))
        return exit_code

    # 1. Validate isolated QA package
    try:
        target = validate_uml_qa_package(getattr(args, "package", None))
        preconditions["qa_package_valid"] = True
        report["package"] = target.app_package
        manifest["package"] = target.app_package
        manifest["test_package"] = target.test_package
    except Rejected as error:
        report["blocked_reason"] = str(error)
        note_uml_missing("qa-package", str(error), "Pass an isolated QA package like --package io.github.nyzeep.orchestella.qa.w04.")
        return finish_uml(2)

    # 2. Resolve ADB + device
    try:
        if adb_factory is not None:
            adb, counts = adb_factory(args)
        else:
            adb_bin = find_uml_adb(getattr(args, "adb", None))
            resolved_serial, counts = resolve_uml_device(adb_bin, getattr(args, "serial", None))
            adb = UmlAdb(adb_bin, resolved_serial)
        if getattr(adb, "serial", None):
            forbidden_literals.append(str(adb.serial))
        if isinstance(counts, dict):
            for hint in counts.get("redaction_hints") or ():
                if isinstance(hint, str) and len(hint) >= 4:
                    forbidden_literals.append(hint)
        preconditions["device_ready"] = True
        report["device_counts"] = {"ready_devices": int(counts.get("ready_devices", 1)) if isinstance(counts, dict) else 1}
    except Rejected as error:
        report["blocked_reason"] = str(error)
        note_uml_missing("adb-device", str(error), "Connect a 4 KB authorized ADB device (pass --serial/--adb-serial if multiple devices).")
        return finish_uml(2)

    # 3. Verify host page size == 4096
    try:
        rc_pg, out_pg, _ = adb.run(["shell", "getconf", "PAGESIZE"], timeout=15)
        if rc_pg != 0:
            raise Rejected("HOST_PAGE_SIZE_QUERY_FAILED")
        page_size = validate_uml_page_size(out_pg)
        preconditions["host_page_size"] = page_size
        manifest["host_page_size"] = page_size
    except Rejected as error:
        report["blocked_reason"] = str(error)
        note_uml_missing("host-page-size", str(error), "W04.05 requires a 4 KB (4096 byte) ARM64 Android device.")
        return finish_uml(2)

    # 4. Stay awake over USB
    rc_stay, _, _ = adb.run(["shell", "svc", "power", "stayon", "usb"], timeout=15)
    preconditions["stayon_usb_applied"] = rc_stay == 0

    # 5. Optional incremental APK install & SHA-256 verification
    try:
        apk_manifest = install_uml_apks(
            adb,
            target,
            app_apk=getattr(args, "app_apk", None),
            test_apk=getattr(args, "test_apk", None),
            skip_install=bool(getattr(args, "skip_install", False)),
        )
        preconditions["apks_verified"] = True
        manifest.update(apk_manifest)
        report["apk_sha256"] = apk_manifest.get("app_apk_sha256")
        report["test_apk_sha256"] = apk_manifest.get("test_apk_sha256")
    except Rejected as error:
        report["blocked_reason"] = str(error)
        note_uml_missing("apk-candidate", str(error), "Provide matching qa.w04 app/test APKs or ensure qa.w04 is installed.")
        return finish_uml(2)

    # 6. Debian 13 rootfs seed staging / reuse
    try:
        explicit_seed = getattr(args, "seed", None)
        reuse_pkg = getattr(args, "reuse_from_package", None)
        effective_seed = explicit_seed
        if effective_seed is None and reuse_pkg is None:
            # Prefer existing target seed if present when no explicit --seed was given;
            # fall back to default local seed if target lacks one.
            if _app_file_sha256(adb, target.app_package, UML_DEBIAN_SEED_REL) is None:
                effective_seed = default_seed_resolver()
        seed_info = ensure_debian_rootfs_seed(
            adb,
            target.app_package,
            seed_path=effective_seed,
            reuse_from_package=reuse_pkg,
        )
        preconditions["seed_ready"] = True
        preconditions["seed"] = seed_info
        manifest["seed_sha256"] = seed_info.get("seed_sha256")
        report["seed_sha256"] = seed_info.get("seed_sha256")
    except Rejected as error:
        report["blocked_reason"] = str(error)
        note_uml_missing("debian-seed", str(error), "Provide --seed <debian-13-rootfs.tar.xz> or --reuse-from-package io.github.nyzeep.orchestella.qa.w03.")
        return finish_uml(2)

    # 7. Pre-run zero residual process gate
    try:
        residuals_before = find_uml_residual_processes(_query_uml_ps(adb))
        preconditions["residual_before_count"] = len(residuals_before)
        preconditions["residual_before_processes"] = residuals_before
        if residuals_before:
            report["blocked_reason"] = "RESIDUAL_PROCESSES_BEFORE_RUN"
            note_uml_missing("residual-before", "RESIDUAL_PROCESSES_BEFORE_RUN", "Stop lingering UML/Wayland/relay processes before starting acceptance.")
            return finish_uml(2)
    except Rejected as error:
        report["blocked_reason"] = str(error)
        return finish_uml(2)

    # 8. Clear logcat buffer
    rc_lc, _, _ = adb.run(["logcat", "-c"], timeout=15)
    preconditions["logcat_cleared"] = rc_lc == 0

    # 9. Run W04DesktopAcceptanceProbe instrumentation
    run_token = run_token_factory() if run_token_factory is not None else secrets.token_hex(16)
    inst_argv = build_uml_instrument_argv(
        target,
        run_token=run_token,
        phase=getattr(args, "phase", "full"),
        bench_seconds=getattr(args, "bench_seconds", 20),
        instance_id=getattr(args, "instance_id", None),
    )
    inst_timeout = max(300, int(getattr(args, "deadline", 1800)))
    try:
        rc_inst, out_inst, _err_inst = adb.run(inst_argv, timeout=inst_timeout)
    except Rejected as error:
        report["blocked_reason"] = str(error)
        return finish_uml(2)

    # Retrieve probe JSON (instrumentation stdout with fallback to app-private result file)
    probe_payload, source = parse_w04_probe_result(out_inst)
    if probe_payload is None:
        rc_fb, out_fb, _ = adb.run(
            ["shell", "run-as", target.app_package, "cat", UML_PROBE_RESULT_FALLBACK_PATH],
            timeout=30,
        )
        if rc_fb == 0:
            probe_payload, source = parse_w04_probe_result(out_inst, fallback_json_text=out_fb)
    report["probe_result_source"] = source
    report["instrumentation_exit_code"] = rc_inst
    if probe_payload is None:
        report["instrumentation_stdout_tail"] = sanitize_uml_text(out_inst[-1500:]) if out_inst else ""
        report["instrumentation_stderr_tail"] = sanitize_uml_text(_err_inst[-1500:]) if _err_inst else ""

    if isinstance(probe_payload, dict) and probe_payload.get("instance_id"):
        report["instance_alias"] = "instance-" + str(probe_payload["instance_id"])[:8]

    # Best-effort screencap for evidence directory: prefer live DesktopActivity ready capture
    # written by W04DesktopAcceptanceProbe before clean shutdown (transferred as ASCII base64
    # to avoid run-as PTY CRLF corruption), else fall back to device screencap.
    if getattr(args, "evidence_dir", None):
        with suppress(Exception):
            rc_probe_cap, b64_probe_cap, _ = adb.run(
                ["shell", "run-as", target.app_package, "base64", "files/w04-desktop-ready.png"],
                timeout=30,
            )
            if rc_probe_cap == 0 and b64_probe_cap and b64_probe_cap.strip():
                decoded_png = base64.b64decode("".join(b64_probe_cap.split()), validate=False)
                if decoded_png.startswith(b"\x89PNG\r\n\x1a\n"):
                    screencap_bytes = decoded_png
        if screencap_bytes is None:
            with suppress(Exception):
                rc_cap, raw_cap, _ = adb.run_bytes(["exec-out", "screencap", "-p"], timeout=30)
                if rc_cap == 0 and isinstance(raw_cap, (bytes, bytearray)):
                    screencap_bytes = bytes(raw_cap)

    # 10. Capture full logcat and parse structured lines + crash scan
    rc_dump, raw_logcat, _ = adb.run(["logcat", "-d"], timeout=60)
    logcat_info = parse_uml_logcat(raw_logcat if rc_dump == 0 else "", target.app_package)
    logcat_summary_lines = list(logcat_info.pop("summary_lines", ()))
    report["logcat_summary"] = logcat_info

    # 11. Post-run residual process gate (initial wait + retry up to 10s)
    residuals_after = poll_uml_residual_after(
        adb,
        initial_wait=2.0,
        max_wait=10.0,
        poll_interval=1.0,
        sleep_fn=sleep_fn,
        clock_fn=clock_fn,
    )

    # 12. Evaluate structured acceptance criteria
    evaluation = evaluate_uml_acceptance(
        probe_payload,
        logcat_info,
        residuals_after,
        expected_run_token=run_token,
        bench_seconds=int(getattr(args, "bench_seconds", 20)),
    )
    report["sections"] = evaluation["sections"]
    report["failure_reason"] = evaluation["failure_reason"]
    if isinstance(probe_payload, dict):
        report["probe_payload"] = probe_payload
    exit_code = 0 if evaluation["passed"] else 1
    return finish_uml(exit_code)


def normalize_argv(argv=None):
    raw = list(sys.argv[1:] if argv is None else argv)
    if raw and raw[0] not in ("check", "emit-walkcheck", "-h", "--help") and raw[0].startswith("-"):
        return ["check", *raw]
    return raw


def build_parser():
    parser = argparse.ArgumentParser(prog="gui_desktop_acceptance", description=__doc__)
    sub = parser.add_subparsers(dest="operation", required=True)

    check_command = sub.add_parser("check")
    check_command.add_argument("--strategy", choices=("qemu", "uml"), default="qemu",
                               help="acceptance strategy: qemu (legacy G-08) or uml (W04.05 4 KB device probe)")
    check_command.add_argument("--device-alias", default="device-4k")
    check_command.add_argument("--output-root", default=None,
                               help="explicit absolute evidence output root (outside the repo)")
    check_command.add_argument("--output", default=None, help="new relative evidence/*.json path")
    check_command.add_argument("--walkcheck", default=None,
                               help="optional relative *.yaml path for the manual checklist")
    check_command.add_argument("--adb", default=None)
    check_command.add_argument("--serial", "--adb-serial", dest="serial", default=None,
                               help="target ADB device serial (auto-detected on single device under --strategy uml)")
    check_command.add_argument("--instance-id", default=None,
                               help="target instance UUID (required for qemu; optional for uml)")
    check_command.add_argument("--bridge-token", default=None,
                               help="64-hex bridge token (required for qemu; unused for uml)")
    check_command.add_argument("--package", default=PACKAGE,
                               help="target Android applicationId to inspect")
    check_command.add_argument("--app-apk", default=None,
                               help="optional app APK path for SHA-256 binding and incremental install (--strategy uml)")
    check_command.add_argument("--test-apk", default=None,
                               help="optional instrumentation test APK path (--strategy uml)")
    check_command.add_argument("--seed", default=None,
                               help="optional local Debian 13 rootfs seed path (--strategy uml)")
    check_command.add_argument("--reuse-from-package", default=None,
                               help="optional QA package to read-only copy Debian 13 rootfs seed from (--strategy uml)")
    check_command.add_argument("--evidence-dir", default=None,
                               help="optional evidence archive directory (--strategy uml)")
    check_command.add_argument("--phase", default="full",
                               help="probe phase passed to W04DesktopAcceptanceProbe (--strategy uml)")
    check_command.add_argument("--bench-seconds", type=int, default=20,
                               help="benchmark window seconds passed to W04DesktopAcceptanceProbe (--strategy uml)")
    check_command.add_argument("--sections", default="all",
                               help="comma list of profile,compositor,display,capture,audio,gpu")
    check_command.add_argument("--fail-fast", action="store_true")
    check_command.add_argument("--skip-install", action="store_true")
    check_command.add_argument("--skip-start", action="store_true")
    check_command.add_argument("--gpu-enabled", action="store_true",
                               help="the instance was launched with gpuAccelerationEnabled=true")
    check_command.add_argument("--gpu-benchmark", action="store_true",
                               help="run the guest glmark2 (Ticket58 surface) after a passing GPU log verdict")
    check_command.add_argument("--pcm-probe", action="store_true",
                               help="attach as the audio consumer and count PCM bytes")
    check_command.add_argument("--audio-socket", default=None,
                               help="override abstract audio consumer socket name (defaults to per-instance derivation)")
    check_command.add_argument("--deadline", type=int, default=1800)
    check_command.add_argument("--install-deadline", type=int, default=900)
    check_command.add_argument("--start-deadline", type=int, default=240)
    check_command.add_argument("--confirm-window", type=int, default=300)
    check_command.add_argument("--confirm-poll-interval", type=float, default=10.0)
    check_command.add_argument("--hello-timeout", type=float, default=6.0)

    walk_command = sub.add_parser("emit-walkcheck")
    walk_command.add_argument("--device-alias", default="device-4k")
    walk_command.add_argument("--output-root", required=True,
                              help="explicit absolute evidence output root (outside the repo)")
    walk_command.add_argument("--output", required=True, help="new relative evidence/*.yaml path")
    walk_command.add_argument("--walkcheck", default=None,
                              help="optional relative *.yaml path for the manual checklist")
    walk_command.add_argument("--instance-id", default=None)
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(normalize_argv(argv))
    try:
        if args.operation == "check":
            return check(args)
        return emit_walkcheck(args)
    except Rejected as error:
        print(json.dumps({"error": str(error), "missing": MISSING}, sort_keys=True))
        return 2


if __name__ == "__main__":
    sys.exit(main())
