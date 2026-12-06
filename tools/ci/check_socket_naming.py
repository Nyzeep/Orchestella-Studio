#!/usr/bin/env python3
"""Verify single-source abstract socket naming consistency across Java and Python.

Prevents regressions where Java launchers/activities and Python device-validation
probes diverge on abstract control, terminal, or per-instance audio socket names
or accidentally reintroduce legacy ``orchestella-<id>-ctrl/-term`` or shared
``@droidlayer-audio`` fallback names.

Standard library only. Run from the repository root:

    python3 tools/ci/check_socket_naming.py
    python3 tools/ci/check_socket_naming.py --root /path/to/checkout
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

CONTROL_PREFIX = "droidlayer-control-"
TERMINAL_PREFIX = "droidlayer-terminal-"
AUDIO_PREFIX = "orchestella-audio-"

LEGACY_CTRL_TERM_RE = re.compile(
    r"orchestella-[^\n\"']*-(?:ctrl|term)\b|orchestella-\"\s*\+[^\n;]+-\s*(?:ctrl|term)"
)

TARGET_FILES: dict[str, str] = {
    "QemuInstanceLauncher.java": "app/src/main/java/io/github/nyzeep/orchestella/QemuInstanceLauncher.java",
    "UmlInstanceLauncher.java": "app/src/main/java/io/github/nyzeep/orchestella/UmlInstanceLauncher.java",
    "TerminalActivity.java": "app/src/main/java/io/github/nyzeep/orchestella/TerminalActivity.java",
    "DesktopPeripheralController.java": "app/src/main/java/io/github/nyzeep/orchestella/DesktopPeripheralController.java",
    "PvmProbeInstrumentation.java": "app/src/androidTest/java/io/github/nyzeep/orchestella/PvmProbeInstrumentation.java",
    "gui_desktop_acceptance.py": "tools/device-validation/gui_desktop_acceptance.py",
    "dv_pvm_crossfire.py": "tools/device-validation/dv_pvm_crossfire.py",
    "UmlNetworkProfile.java": "runtime/engine-uml/src/main/java/io/github/nyzeep/orchestella/runtime/engineuml/UmlNetworkProfile.java",
    "UmlGpuEndpointLayout.java": "runtime/engine-uml/src/main/java/io/github/nyzeep/orchestella/runtime/engineuml/UmlGpuEndpointLayout.java",
    "vk_remoting_proto_limits_gen.h": "tools/uml-vk-host/generated/vk_remoting_proto_limits_gen.h",
}

FORBIDDEN_GPU_SOCKET_NAMES: tuple[str, ...] = (
    "droidlayer-gpu",
    "orchestella-gpu-abstract",
    "/tmp/orchestella-gpu",
)
GPU_SOCKET_SCAN_ROOTS: tuple[str, ...] = (
    "runtime/engine-uml",
    "app/src/main/java",
)

# Symbol-bound patterns so comments or unrelated literals cannot mask prefix drift.
PREFIX_CHECKS: tuple[tuple[str, str, str, str], ...] = (
    (
        "QemuInstanceLauncher.java",
        "control prefix",
        rf'controlSocket\s*=\s*"{re.escape(CONTROL_PREFIX)}"',
        f'expected controlSocket = "{CONTROL_PREFIX}"',
    ),
    (
        "QemuInstanceLauncher.java",
        "terminal prefix",
        rf'terminalSocket\s*=\s*"{re.escape(TERMINAL_PREFIX)}"',
        f'expected terminalSocket = "{TERMINAL_PREFIX}"',
    ),
    (
        "QemuInstanceLauncher.java",
        "audio prefix",
        rf'return\s+"{re.escape(AUDIO_PREFIX)}"\s*\+\s*shortAudioInstanceId\(',
        f'expected return "{AUDIO_PREFIX}" + shortAudioInstanceId(...)',
    ),
    (
        "UmlInstanceLauncher.java",
        "audio socket delegation",
        r'return\s+QemuInstanceLauncher\.audioConsumerSocketName\(',
        "expected delegation to QemuInstanceLauncher.audioConsumerSocketName(...)",
    ),
    (
        "TerminalActivity.java",
        "control prefix",
        rf'CONTROL_SOCKET_PREFIX\s*=\s*"{re.escape(CONTROL_PREFIX)}"',
        f'expected CONTROL_SOCKET_PREFIX = "{CONTROL_PREFIX}"',
    ),
    (
        "TerminalActivity.java",
        "terminal prefix",
        rf'TERMINAL_SOCKET_PREFIX\s*=\s*"{re.escape(TERMINAL_PREFIX)}"',
        f'expected TERMINAL_SOCKET_PREFIX = "{TERMINAL_PREFIX}"',
    ),
    (
        "PvmProbeInstrumentation.java",
        "terminal prefix",
        rf':\s*"{re.escape(TERMINAL_PREFIX)}"\s*\+\s*instance\.id\(\)',
        f'expected "{TERMINAL_PREFIX}" + instance.id()',
    ),
    (
        "gui_desktop_acceptance.py",
        "control prefix",
        rf'CONTROL_SOCKET_PREFIX\s*=\s*"{re.escape(CONTROL_PREFIX)}"',
        f'expected CONTROL_SOCKET_PREFIX = "{CONTROL_PREFIX}"',
    ),
    (
        "gui_desktop_acceptance.py",
        "terminal prefix",
        rf'TERMINAL_SOCKET_PREFIX\s*=\s*"{re.escape(TERMINAL_PREFIX)}"',
        f'expected TERMINAL_SOCKET_PREFIX = "{TERMINAL_PREFIX}"',
    ),
    (
        "gui_desktop_acceptance.py",
        "audio prefix",
        rf'AUDIO_SOCKET_PREFIX\s*=\s*"{re.escape(AUDIO_PREFIX)}"',
        f'expected AUDIO_SOCKET_PREFIX = "{AUDIO_PREFIX}"',
    ),
    (
        "dv_pvm_crossfire.py",
        "terminal prefix",
        rf'TERMINAL_SOCKET_PREFIX\s*=\s*"{re.escape(TERMINAL_PREFIX)}"',
        f'expected TERMINAL_SOCKET_PREFIX = "{TERMINAL_PREFIX}"',
    ),
    (
        "UmlNetworkProfile.java",
        "GPU relay port",
        r"\bGUEST_GPU_RELAY_PORT\s*=\s*65356\b",
        "expected GUEST_GPU_RELAY_PORT = 65356",
    ),
    (
        "UmlGpuEndpointLayout.java",
        "endpoint dir prefix",
        r'GPU_ENDPOINT_DIR_PREFIX\s*=\s*"gpu-"',
        'expected GPU_ENDPOINT_DIR_PREFIX = "gpu-"',
    ),
    (
        "UmlGpuEndpointLayout.java",
        "token file name",
        r'TOKEN_FILE_NAME\s*=\s*"gpu\.token"',
        'expected TOKEN_FILE_NAME = "gpu.token"',
    ),
    (
        "UmlGpuEndpointLayout.java",
        "ready file name",
        r'READY_FILE_NAME\s*=\s*"gpu\.ready"',
        'expected READY_FILE_NAME = "gpu.ready"',
    ),
    (
        "UmlGpuEndpointLayout.java",
        "hostfs subdir name",
        r'HOSTFS_SUBDIR_NAME\s*=\s*"hostfs"',
        'expected HOSTFS_SUBDIR_NAME = "hostfs"',
    ),
    (
        "UmlGpuEndpointLayout.java",
        "probe out file name",
        r'PROBE_OUT_FILE_NAME\s*=\s*"gpu\.probe\.json"',
        'expected PROBE_OUT_FILE_NAME = "gpu.probe.json"',
    ),
    (
        "vk_remoting_proto_limits_gen.h",
        "GPU relay port",
        r"#define\s+GUEST_GPU_RELAY_PORT\s+65356u?\b",
        "expected #define GUEST_GPU_RELAY_PORT 65356",
    ),
)

LEGACY_CTRL_TERM_TARGETS = (
    "QemuInstanceLauncher.java",
    "TerminalActivity.java",
    "PvmProbeInstrumentation.java",
    "gui_desktop_acceptance.py",
    "dv_pvm_crossfire.py",
)

SHARED_AUDIO_BAN_TARGETS = (
    "QemuInstanceLauncher.java",
    "UmlInstanceLauncher.java",
    "DesktopPeripheralController.java",
)


class Result:
    def __init__(self) -> None:
        self.passed = 0
        self.failed = 0

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        if ok:
            self.passed += 1
            print(f"PASS  {name}")
        else:
            self.failed += 1
            print(f"FAIL  {name}" + (f": {detail}" if detail else ""))
        return ok


def load_targets(result: Result, root: Path) -> dict[str, str]:
    contents: dict[str, str] = {}
    for label, rel_path in TARGET_FILES.items():
        path = root / rel_path
        if result.check(f"{label} exists", path.is_file(), rel_path):
            contents[label] = path.read_text(encoding="utf-8", errors="replace")
    return contents


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="repository root (default: two levels above this script)",
    )
    args = parser.parse_args()
    root = args.root.resolve()

    result = Result()
    contents = load_targets(result, root)

    for label, check_name, pattern, detail in PREFIX_CHECKS:
        text = contents.get(label)
        if text is None:
            continue
        result.check(f"{label} {check_name}", re.search(pattern, text) is not None, detail)

    for label in LEGACY_CTRL_TERM_TARGETS:
        text = contents.get(label)
        if text is None:
            continue
        result.check(
            f"{label} forbids legacy control/terminal socket pattern",
            LEGACY_CTRL_TERM_RE.search(text) is None,
            "found legacy orchestella-*-ctrl/-term reference",
        )

    for label in SHARED_AUDIO_BAN_TARGETS:
        text = contents.get(label)
        if text is None:
            continue
        result.check(
            f"{label} forbids shared @droidlayer-audio fallback",
            "droidlayer-audio" not in text,
            "found shared droidlayer-audio reference",
        )

    gpu_socket_violations: list[str] = []
    for scan_rel in GPU_SOCKET_SCAN_ROOTS:
        scan_root = root / scan_rel
        if not scan_root.is_dir():
            continue
        for file_path in sorted(scan_root.rglob("*")):
            if not file_path.is_file() or file_path.suffix not in (".java", ".kt"):
                continue
            rel_parts = file_path.relative_to(scan_root).parts
            if "build" in rel_parts:
                continue
            text = file_path.read_text(encoding="utf-8", errors="replace")
            for forbidden in FORBIDDEN_GPU_SOCKET_NAMES:
                if forbidden in text:
                    rel_display = file_path.relative_to(root).as_posix()
                    gpu_socket_violations.append(f"{rel_display} contains {forbidden!r}")
    result.check(
        "runtime/engine-uml and app/src/main/java forbids legacy/unsafe GPU socket names",
        not gpu_socket_violations,
        "; ".join(gpu_socket_violations),
    )

    print(f"SUMMARY: {result.passed} passed, {result.failed} failed")
    return 0 if result.failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
