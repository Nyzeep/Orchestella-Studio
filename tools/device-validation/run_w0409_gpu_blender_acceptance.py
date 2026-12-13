#!/usr/bin/env python3
"""Host-side real-device runner for W04.09 UML GPU & Blender acceptance.

Drives ``W04GpuBlenderAcceptanceProbe`` inside the isolated QA package
``io.github.nyzeep.orchestella.qa.w04`` on a single authorized 4 KB ARM64 Android
device, collects sanitized evidence JSON and PNG screenshots outside the git repo,
restores ``svc power stayon false`` unconditionally, and checks for zero residual
UML/GPU/compositor/Blender processes.
"""

from __future__ import annotations

import argparse
import base64
from contextlib import suppress
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import time
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import qa_package_guard as qa_guard  # noqa: E402

W04_QA_PACKAGE = "io.github.nyzeep.orchestella.qa.w04"
W04_09_PROBE_CLASS = "io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe"
W04_09_RESULT_KEY = "w04_09_result"
W04_09_FALLBACK_PATH = "files/w04-09-probe-result.json"

VALID_PHASES = ("all", "driver_truth", "paired_bench", "blender", "stress_fault")
KNOWN_PNG_ARTIFACTS = (
    "w04-09-hud-hw.png",
    "w04-09-bench-active.png",
    "w04-09-blender-gui.png",
    "w04-09-suzanne-eevee.png",
    "w04-09-suzanne-cycles.png",
    "w04-09-hud-fallback.png",
)
RESIDUAL_TOKENS = (
    "libuml_vk_host",
    "libuml_kernel",
    "libuml_stub",
    "libuml_net",
    "libuml_passt",
    "labwc",
    "wayvnc",
    "blender",
)

ALLOWED_HEX64_KEYS = frozenset({
    "sha256",
    "apk_sha256",
    "app_apk_sha256",
    "test_apk_sha256",
    "installed_app_sha256",
    "installed_test_sha256",
    "runner_sha256",
    "expected_sha256",
    "actual_sha256",
})

SENSITIVE_KEY_NAMES = frozenset({
    "serial",
    "adb_serial",
    "device_serial",
    "model",
    "device_model",
    "build_model",
    "product_model",
    "bridge_token",
    "auth_token",
    "gpu_token",
    "token",
    "secret",
    "password",
    "ip_address",
    "mac_address",
})

_SHA256_HEX_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_HEX_64_RE = re.compile(r"\b[0-9a-fA-F]{64}\b")
_MODEL_KV_RE = re.compile(r"\b(?:model|device|product):[^\s,;]+", re.IGNORECASE)
_MAC_RE = re.compile(r"\b(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}\b")
_IPV4_RE = re.compile(
    r"\b(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])"
    r"(?:\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?[0-9])){3}\b"
)
_TOKEN_KV_RE = re.compile(r"(?i)\b(token|secret|password)\s*([=:])\s*([^\s\"',;]+)")
_SAFE_PNG_NAME_RE = re.compile(r"^w04-09-[A-Za-z0-9._-]{1,64}\.png$")
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]{1,128}$")
_INSTANCE_ID_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")
_ALIAS_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,31}$")
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
SOFTWARE_RENDERER_TOKENS = (
    "llvmpipe",
    "lavapipe",
    "softpipe",
    "swiftshader",
    "swrast",
    "pixman",
    "software",
    "cpu",
)
_FROZEN_BLENDER_ARTIFACT_CORE = {
    "artifact_id": "w05-suzanne-subsurf-metallic-v1",
    "source": "blender_builtin_primitive_monkey",
    "license": "CC0-1.0 / GPL-3.0-or-later (procedural built-in mesh)",
    "contains_user_privacy_data": False,
    "blender_min_version": "4.3",
    "render_resolution": [640, 360],
    "render_percentage": 100,
    "file_format": "PNG",
    "eevee_allowed_engines": ["BLENDER_EEVEE_NEXT", "BLENDER_EEVEE"],
    "cycles_device": "CPU",
    "cycles_samples": 8,
    "viewport_modes": ["SOLID", "MATERIAL"],
    "persistence_checks": [
        "blend_sha256_matched",
        "eevee_sha256_matched",
        "cycles_sha256_matched",
        "reopen_ok",
    ],
}
FROZEN_BLENDER_ARTIFACT_SPEC: dict[str, Any] = {
    **_FROZEN_BLENDER_ARTIFACT_CORE,
    "spec_sha256": hashlib.sha256(
        json.dumps(_FROZEN_BLENDER_ARTIFACT_CORE, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest(),
}


def validate_frozen_blender_artifact_spec(spec: dict[str, Any] | None) -> bool:
    if not isinstance(spec, dict):
        return False
    if spec.get("contains_user_privacy_data") is not False:
        return False
    core = {k: spec.get(k) for k in _FROZEN_BLENDER_ARTIFACT_CORE}
    expected = hashlib.sha256(
        json.dumps(core, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()
    return spec.get("spec_sha256") == expected and core == _FROZEN_BLENDER_ARTIFACT_CORE


class Rejected(Exception):
    """Fail-closed validation or precondition error."""


def validate_w04_qa_package(package: str | None) -> qa_guard.QaTargetSpec:
    if not isinstance(package, str) or not package.strip():
        raise Rejected("PACKAGE_REJECTED")
    try:
        target = qa_guard.resolve_qa_target(
            package=package.strip(),
            default_purpose="w04",
            instrumentation_class=W04_09_PROBE_CLASS,
        )
    except qa_guard.QaGuardError as error:
        raise Rejected(error.code) from None
    if target.app_package != W04_QA_PACKAGE:
        raise Rejected("PACKAGE_NOT_W04_QA")
    return target


def validate_phase(phase: str | None) -> str:
    cleaned = (phase or "").strip()
    if cleaned not in VALID_PHASES:
        raise Rejected("INVALID_PHASE")
    return cleaned


def validate_bounded_int(value: int, min_val: int, max_val: int, error_code: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        raise Rejected(error_code)
    if value < min_val or value > max_val:
        raise Rejected(error_code)
    return value


def validate_device_alias(raw: str | None) -> str:
    val = (raw or "device-4k").strip()
    if not _ALIAS_RE.fullmatch(val):
        raise Rejected("INVALID_DEVICE_ALIAS")
    return val


def validate_evidence_dir(raw_dir: str | Path | None) -> Path:
    if raw_dir is None or not str(raw_dir).strip():
        raise Rejected("EVIDENCE_DIR_REQUIRED")
    raw_path = Path(raw_dir)
    if raw_path.is_symlink():
        raise Rejected("EVIDENCE_DIR_SYMLINK")
    resolved = raw_path.resolve()
    repo_root = Path(__file__).resolve().parents[2].resolve()
    try:
        resolved.relative_to(repo_root)
    except ValueError:
        pass
    else:
        raise Rejected("EVIDENCE_DIR_INSIDE_REPO")
    return resolved


def validate_page_size(raw_output: str | None) -> int:
    text = (raw_output or "").strip()
    first = text.splitlines()[0].strip() if text else ""
    if not first.isdigit():
        raise Rejected("HOST_PAGE_SIZE_INVALID")
    page_size = int(first)
    if page_size != 4096:
        raise Rejected("HOST_PAGE_SIZE_NOT_4K")
    return page_size


def find_residual_processes(ps_output: str | None) -> list[dict[str, Any]]:
    found: list[dict[str, Any]] = []
    for raw in (ps_output or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        for token in RESIDUAL_TOKENS:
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


def sanitize_text(text: str, *, forbidden_literals: tuple[str, ...] = ()) -> str:
    if not isinstance(text, str):
        return text
    cleaned = text
    for literal in forbidden_literals:
        if isinstance(literal, str) and len(literal) >= 4:
            cleaned = cleaned.replace(literal, "[REDACTED]")
    cleaned = _MODEL_KV_RE.sub("[REDACTED_DEVICE_PROP]", cleaned)
    cleaned = _HEX_64_RE.sub("[REDACTED_TOKEN64]", cleaned)
    cleaned = _MAC_RE.sub("[REDACTED_MAC]", cleaned)
    cleaned = _TOKEN_KV_RE.sub(r"\1\2[REDACTED]", cleaned)

    def _mask_ip(match: re.Match[str]) -> str:
        ip = match.group(0)
        return ip if ip in ("127.0.0.1", "10.0.2.2") else "[REDACTED_IP]"

    cleaned = _IPV4_RE.sub(_mask_ip, cleaned)
    return cleaned


def sanitize_value(
    value: Any,
    *,
    key: str | None = None,
    forbidden_literals: tuple[str, ...] = (),
) -> Any:
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for k, v in value.items():
            k_str = str(k)
            if k_str.lower() in SENSITIVE_KEY_NAMES:
                continue
            sanitized[k_str] = sanitize_value(v, key=k_str, forbidden_literals=forbidden_literals)
        return sanitized
    if isinstance(value, list):
        return [sanitize_value(item, key=key, forbidden_literals=forbidden_literals) for item in value]
    if isinstance(value, str):
        key_lower = (key or "").lower()
        if key_lower in ALLOWED_HEX64_KEYS:
            cleaned = value
            for literal in forbidden_literals:
                if isinstance(literal, str) and len(literal) >= 4:
                    cleaned = cleaned.replace(literal, "[REDACTED]")
            return cleaned
        return sanitize_text(value, forbidden_literals=forbidden_literals)
    return value


def find_adb(explicit_adb: str | None = None) -> str:
    if explicit_adb:
        path = Path(explicit_adb)
        if not path.is_file():
            raise Rejected("ADB_NOT_FOUND")
        return str(path.resolve())
    found = shutil.which("adb")
    if found:
        return str(Path(found).resolve())
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_key)
        if not sdk_root:
            continue
        for name in ("adb.exe", "adb"):
            candidate = Path(sdk_root) / "platform-tools" / name
            if candidate.is_file():
                return str(candidate.resolve())
    raise Rejected("ADB_NOT_FOUND")


def run_subprocess(argv: list[str], *, timeout: int = 60, max_bytes: int = 32 * 1024 * 1024) -> tuple[int, str, str]:
    env = os.environ.copy()
    env["MSYS_NO_PATHCONV"] = "1"
    try:
        proc = subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=float(timeout),
            shell=False,
            env=env,
        )
    except subprocess.TimeoutExpired:
        raise Rejected("ADB_TIMEOUT") from None
    except OSError:
        raise Rejected("ADB_UNAVAILABLE") from None
    if len(proc.stdout) > max_bytes:
        raise Rejected("ADB_OUTPUT_TOO_LARGE")
    return (
        proc.returncode,
        proc.stdout.decode("utf-8", errors="replace"),
        proc.stderr.decode("utf-8", errors="replace"),
    )


def resolve_device(
    adb_path: str,
    requested_serial: str | None = None,
    *,
    runner=run_subprocess,
) -> tuple[str, dict[str, Any]]:
    rc, stdout, _ = runner([adb_path, "devices", "-l"], timeout=30)
    if rc != 0:
        raise Rejected("ADB_QUERY_FAILED")
    lines = stdout.splitlines()
    if not lines or lines[0].strip() != "List of devices attached":
        raise Rejected("DISCOVERY_FORMAT_REJECTED")
    authorized: list[str] = []
    other_states: dict[str, str] = {}
    hints_by_serial: dict[str, list[str]] = {}
    for line in lines[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        if state == "device":
            authorized.append(serial)
            hints: list[str] = []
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
        req = requested_serial.strip()
        if not _SERIAL_RE.fullmatch(req):
            raise Rejected("SERIAL_REJECTED")
        if req in authorized:
            return req, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(req, [])}
        if req in other_states:
            raise Rejected("DEVICE_NOT_READY")
        raise Rejected("DEVICE_NOT_FOUND")
    if not authorized:
        raise Rejected("NO_DEVICE")
    if len(authorized) > 1:
        raise Rejected("DEVICE_COUNT_NOT_ONE")
    chosen = authorized[0]
    return chosen, {"ready_devices": len(authorized), "redaction_hints": hints_by_serial.get(chosen, [])}


class AdbClient:
    """Thin mockable ADB wrapper."""

    def __init__(self, adb_path: str, serial: str, *, runner=run_subprocess) -> None:
        self.adb = adb_path
        self.serial = serial
        self.runner = runner

    def run(self, argv: list[str], *, timeout: int = 60) -> tuple[int, str, str]:
        return self.runner([self.adb, "-s", self.serial, *argv], timeout=timeout)


def _parse_sha256_stdout(stdout: str | None) -> str | None:
    for raw in (stdout or "").splitlines():
        parts = raw.strip().split()
        if parts and _SHA256_HEX_RE.fullmatch(parts[0]):
            return parts[0].lower()
    return None


def _parse_pm_path_first(stdout: str | None) -> str | None:
    paths: list[str] = []
    for raw in (stdout or "").splitlines():
        line = raw.strip()
        if line.startswith("package:"):
            path = line[len("package:"):].strip()
            if path:
                paths.append(path)
    if not paths:
        return None
    return next((p for p in paths if p.endswith("/base.apk")), paths[0])


def install_and_verify_apks(
    adb: Any,
    target: qa_guard.QaTargetSpec,
    *,
    app_apk: str | None = None,
    test_apk: str | None = None,
    skip_install: bool = False,
) -> dict[str, Any]:
    manifest: dict[str, Any] = {
        "package": target.app_package,
        "test_package": target.test_package,
        "skip_install": bool(skip_install),
        "app_apk_sha256": None,
        "test_apk_sha256": None,
        "installed_app_sha256": None,
        "installed_test_sha256": None,
        "verified": False,
    }
    specs = (
        ("app", target.app_package, app_apk),
        ("test", target.test_package, test_apk),
    )
    local_hashes: dict[str, str] = {}
    for role, _pkg, apk_raw in specs:
        if apk_raw is None:
            continue
        apk_path = Path(apk_raw)
        if not apk_path.is_file():
            raise Rejected(f"{role.upper()}_APK_MISSING")
        digest = qa_guard.sha256_file(apk_path)
        local_hashes[role] = digest
        manifest[f"{role}_apk_sha256"] = digest
        if not skip_install:
            rc, out, _ = adb.run(["install", "-r", "-t", str(apk_path)], timeout=300)
            if rc != 0 or "Success" not in (out or ""):
                raise Rejected(f"{role.upper()}_APK_INSTALL_FAILED")

    for role, pkg, apk_raw in specs:
        rc_p, out_p, _ = adb.run(["shell", "pm", "path", pkg], timeout=30)
        base_path = _parse_pm_path_first(out_p) if rc_p == 0 else None
        if base_path is None:
            raise Rejected(f"{role.upper()}_NOT_INSTALLED")
        rc_s, out_s, _ = adb.run(["shell", "sha256sum", base_path], timeout=90)
        installed_sha = _parse_sha256_stdout(out_s) if rc_s == 0 else None
        manifest[f"installed_{role}_sha256"] = installed_sha
        if role in local_hashes and installed_sha != local_hashes[role]:
            raise Rejected(f"{role.upper()}_APK_SHA256_MISMATCH")
        if apk_raw is None and installed_sha is not None:
            manifest[f"{role}_apk_sha256"] = installed_sha

    manifest["verified"] = True
    return manifest


def build_instrument_argv(
    target: qa_guard.QaTargetSpec,
    *,
    run_token: str,
    phase: str,
    stress_seconds: int,
    bench_seconds: int,
    instance_id: str | None = None,
    skip_stop: bool = False,
) -> list[str]:
    argv = [
        "shell", "am", "instrument", "-w", "-r",
        "-e", "run_token", run_token,
        "-e", "phase", phase,
        "-e", "stress_seconds", str(int(stress_seconds)),
        "-e", "bench_seconds", str(int(bench_seconds)),
    ]
    if instance_id:
        if not _INSTANCE_ID_RE.fullmatch(instance_id):
            raise Rejected("INVALID_INSTANCE_ID")
        argv.extend(["-e", "instance_id", instance_id])
    if skip_stop:
        argv.extend(["-e", "skip_stop", "true"])
    argv.append(target.instrumentation_component)
    return argv


def _try_parse_json_dict(raw_text: str | None) -> dict[str, Any] | None:
    if not isinstance(raw_text, str) or not raw_text.strip():
        return None
    try:
        parsed = json.loads(raw_text.strip())
    except json.JSONDecodeError:
        return None
    return parsed if isinstance(parsed, dict) else None


def parse_probe_result(
    stdout: str | None,
    *,
    fallback_json_text: str | None = None,
) -> tuple[dict[str, Any] | None, str]:
    marker = W04_09_RESULT_KEY + "="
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


def pull_probe_pngs(adb: Any, package: str, evidence_dir: Path) -> list[str]:
    names: list[str] = list(KNOWN_PNG_ARTIFACTS)
    rc_ls, out_ls, _ = adb.run(["shell", "run-as", package, "ls", "files"], timeout=30)
    if rc_ls == 0 and out_ls:
        for raw in out_ls.splitlines():
            cand = Path(raw.strip()).name
            if _SAFE_PNG_NAME_RE.fullmatch(cand) and cand not in names:
                names.append(cand)

    pulled: list[str] = []
    for name in names:
        rc_b64, b64_out, _ = adb.run(
            ["shell", "run-as", package, "base64", f"files/{name}"],
            timeout=60,
        )
        if rc_b64 != 0 or not (b64_out or "").strip():
            continue
        try:
            raw_bytes = base64.b64decode("".join(b64_out.split()), validate=False)
        except Exception:
            continue
        if not raw_bytes.startswith(PNG_MAGIC):
            continue
        dest = evidence_dir / name
        dest.write_bytes(raw_bytes)
        pulled.append(name)
    return pulled


def query_ps(adb: Any) -> str:
    rc, out, _ = adb.run(["shell", "ps", "-ef"], timeout=30)
    if rc != 0:
        rc2, out2, _ = adb.run(["shell", "ps", "-A"], timeout=30)
        if rc2 != 0:
            raise Rejected("PS_QUERY_FAILED")
        return out2
    return out


def poll_residual_after(
    adb: Any,
    *,
    initial_wait: float = 2.0,
    max_wait: float = 10.0,
    poll_interval: float = 1.0,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
) -> list[dict[str, Any]]:
    if initial_wait > 0:
        sleep_fn(float(initial_wait))
    deadline = clock_fn() + float(max_wait)
    residuals = find_residual_processes(query_ps(adb))
    while residuals and clock_fn() < deadline:
        sleep_fn(float(poll_interval))
        residuals = find_residual_processes(query_ps(adb))
    return residuals


def parse_logcat(raw_logcat: str, package: str) -> dict[str, Any]:
    pkg_re = re.compile(rf"{re.escape(package)}(?:\.test)?(?=$|[\s(/:,])")
    anr_lines: list[str] = []
    fatal_exc_lines: list[str] = []
    fatal_sig_lines: list[str] = []
    summary_lines: list[str] = []

    lines = (raw_logcat or "").splitlines()
    for line in lines:
        if any(tag in line for tag in ("OrchestellaUmlLauncher", "W04GpuBlenderProbe", "UmlGpuBackend")):
            summary_lines.append(line)
        if "ANR in" in line and (pkg_re.search(line) or "orchestella" in line.lower()):
            anr_lines.append(line)
            summary_lines.append(line)
        if "FATAL EXCEPTION" in line and (pkg_re.search(line) or "orchestella" in line.lower()):
            fatal_exc_lines.append(line)
            summary_lines.append(line)
        if "Fatal signal" in line and any(
            tok in line for tok in ("orchestella", "libuml_", "labwc", "wayvnc", "blender")
        ):
            fatal_sig_lines.append(line)
            summary_lines.append(line)

    return {
        "anr_count": len(anr_lines),
        "fatal_exception_count": len(fatal_exc_lines),
        "fatal_signal_count": len(fatal_sig_lines),
        "summary_lines": summary_lines[-400:],
    }


def _eval_driver_truth(phases: dict[str, Any]) -> dict[str, Any]:
    sec = phases.get("driver_truth")
    if not isinstance(sec, dict):
        return {"status": "fail", "reason": "DRIVER_TRUTH_MISSING"}
    vk = sec.get("vulkaninfo") if isinstance(sec.get("vulkaninfo"), dict) else {}
    reasons: list[str] = []
    if sec.get("mesa_gl_version_override_unset") is not True:
        reasons.append("MESA_GL_VERSION_OVERRIDE_SET")
    if vk.get("non_cpu_confirmed") is not True:
        reasons.append("VULKAN_NON_CPU_NOT_CONFIRMED")
    if sec.get("gpu_host_state") != "RUNNING":
        reasons.append("GPU_HOST_STATE_NOT_RUNNING")
    if not isinstance(sec.get("gpu_daemon_pid"), int) or sec.get("gpu_daemon_pid", -1) <= 0:
        reasons.append("GPU_DAEMON_PID_INVALID")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "DRIVER_TRUTH_OK" if ok else ",".join(reasons),
        "gpu_host_state": sec.get("gpu_host_state"),
        "vulkan_api_version": vk.get("api_version"),
        "vulkan_device_type": vk.get("device_type"),
        "vulkan_device_name": vk.get("device_name"),
    }


def _eval_paired_bench(phases: dict[str, Any]) -> dict[str, Any]:
    sec = phases.get("paired_bench")
    if not isinstance(sec, dict):
        return {"status": "fail", "reason": "PAIRED_BENCH_MISSING"}
    es2 = sec.get("glmark2_es2_wayland") if isinstance(sec.get("glmark2_es2_wayland"), dict) else {}
    hw = es2.get("hardware_zink") if isinstance(es2.get("hardware_zink"), dict) else {}
    sw = es2.get("software_llvmpipe") if isinstance(es2.get("software_llvmpipe"), dict) else {}
    reasons: list[str] = []
    if es2.get("available") is not True:
        reasons.append("GLMARK2_ES2_WAYLAND_UNAVAILABLE")
    elif not (hw.get("completed") is True and sw.get("completed") is True):
        reasons.append("GLMARK2_PAIRED_INCOMPLETE")
    elif hw.get("score", 0) <= 0 or sw.get("score", 0) <= 0:
        reasons.append("GLMARK2_SCORE_ZERO")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "PAIRED_BENCH_OK" if ok else ",".join(reasons),
        "hw_es2_score": hw.get("score"),
        "sw_es2_score": sw.get("score"),
        "speedup_ratio": es2.get("speedup_ratio"),
    }


def _eval_blender_workflow_block(wf: Any) -> list[str]:
    if not isinstance(wf, dict):
        return ["BLENDER_WORKFLOW_MISSING"]
    reasons: list[str] = []
    if wf.get("gui_ready") is not True:
        reasons.append("BLENDER_GUI_NOT_READY")
    metrics = wf.get("metrics") if isinstance(wf.get("metrics"), dict) else {}
    if metrics.get("status") != "ok":
        reasons.append("BLENDER_SCENE_RENDER_FAILED")
    eevee_engine = str(metrics.get("eevee_engine_used") or "")
    if eevee_engine not in ("BLENDER_EEVEE_NEXT", "BLENDER_EEVEE"):
        reasons.append("BLENDER_EEVEE_ENGINE_INVALID")
    pers = wf.get("persistence") if isinstance(wf.get("persistence"), dict) else {}
    if not (
        pers.get("blend_sha256_matched") is True
        and pers.get("eevee_sha256_matched") is True
        and pers.get("cycles_sha256_matched") is True
        and pers.get("reopen_ok") is True
    ):
        reasons.append("BLENDER_PERSISTENCE_FAILED")
    return reasons


def _parse_major_minor(version_text: Any) -> tuple[int, int] | None:
    if not isinstance(version_text, str):
        return None
    m = re.search(r"(\d+)\.(\d+)", version_text)
    if not m:
        return None
    return int(m.group(1)), int(m.group(2))


def _is_software_renderer(text: Any) -> bool:
    if not isinstance(text, str) or not text.strip():
        return False
    lowered = text.strip().lower()
    return any(tok in lowered for tok in SOFTWARE_RENDERER_TOKENS)


def _has_positive_vk_capability(
    vk: dict[str, Any],
    driver_sec: dict[str, Any],
    *,
    bool_key: str,
    token: str,
    list_keys: tuple[str, ...],
    missing_caps: list[Any],
    diag_text: str,
) -> bool:
    token_lower = token.lower()
    if any(token_lower in str(item).lower() for item in missing_caps):
        return False
    if token_lower in diag_text:
        return False
    if bool_key in vk:
        if vk.get(bool_key) is False:
            return False
        if vk.get(bool_key) is True:
            return True

    gpu_probe = driver_sec.get("gpu_probe_json") if isinstance(driver_sec.get("gpu_probe_json"), dict) else {}
    for container in (vk, gpu_probe):
        for lk in list_keys:
            items = container.get(lk)
            if isinstance(items, (list, tuple, set)):
                for item in items:
                    if token_lower in str(item).lower():
                        return True

    raw_out = vk.get("raw_output")
    if isinstance(raw_out, str) and raw_out.strip():
        if re.search(rf"\b{re.escape(token)}\b\s*(?:=|:)\s*(?:false|0)\b", raw_out, re.IGNORECASE):
            return False
        if re.search(rf"\b{re.escape(token)}\b", raw_out):
            return True
    return False


def _eval_four_capability_tables(
    probe_payload: dict[str, Any],
    phases: dict[str, Any],
    sections: dict[str, Any],
) -> dict[str, Any]:
    driver_sec = phases.get("driver_truth") if isinstance(phases.get("driver_truth"), dict) else {}
    vk = driver_sec.get("vulkaninfo") if isinstance(driver_sec.get("vulkaninfo"), dict) else {}
    egl = driver_sec.get("eglinfo") if isinstance(driver_sec.get("eglinfo"), dict) else {}
    glx = driver_sec.get("glxinfo") if isinstance(driver_sec.get("glxinfo"), dict) else {}
    blender_sec = phases.get("blender") if isinstance(phases.get("blender"), dict) else {}

    # Table A: Base Vulkan >= 1.1 / Zink 3D
    a_parts = [k for k in ("driver_truth", "paired_bench", "stress_fault") if k in sections]
    if not a_parts:
        table_a = {"status": "not_run", "reason": "TABLE_A_NOT_RUN"}
    else:
        a_reasons = [
            f"{k}:{sections[k].get('reason')}"
            for k in a_parts
            if sections[k].get("status") != "pass"
        ]
        vk_ver = _parse_major_minor(vk.get("api_version"))
        if "driver_truth" in sections and (vk_ver is None or vk_ver < (1, 1)):
            a_reasons.append("VULKAN_API_BELOW_1_1")
        dt = sections.get("driver_truth", {})
        pb = sections.get("paired_bench", {})
        sf = sections.get("stress_fault", {})
        table_a = {
            "status": "pass" if not a_reasons else "fail",
            "reason": "TABLE_A_BASIC_VULKAN_OK" if not a_reasons else ",".join(a_reasons),
            "vulkan_api_version": dt.get("vulkan_api_version"),
            "vulkan_device_type": dt.get("vulkan_device_type"),
            "hw_es2_score": pb.get("hw_es2_score"),
            "sw_es2_score": pb.get("sw_es2_score"),
            "speedup_ratio": pb.get("speedup_ratio"),
            "fallback_transition_ms": sf.get("fallback_transition_ms"),
        }

    # Table B: Tier 1 Hardware Blender (Vulkan >= 1.2 + multiViewport + VK_KHR_dynamic_rendering + GL >= 4.3)
    if "blender" not in sections:
        table_b = {
            "status": "not_run",
            "reason": "TABLE_B_NOT_RUN",
            "public_claim": "硬件 Blender 尚未证实",
        }
    else:
        hw_wf = blender_sec.get("hardware_workflow")
        hw_blocked = blender_sec.get("hw_blender_blocked_by_host_tier2") is True
        claimed_hw = (not hw_blocked) or isinstance(hw_wf, dict)
        if not claimed_hw:
            table_b = {
                "status": "blocked",
                "reason": "BLOCKED_TIER1_HARDWARE_REQUIRED",
                "public_claim": "硬件 Blender 尚未证实",
                "diagnostic_reason": blender_sec.get("hw_block_diagnostic_reason"),
            }
        else:
            b_reasons: list[str] = []
            vk_ver = _parse_major_minor(vk.get("api_version"))
            if vk_ver is None or vk_ver < (1, 2):
                b_reasons.append("TIER1_VK_VERSION_BELOW_1_2")

            hw_metrics = hw_wf.get("metrics") if isinstance(hw_wf, dict) and isinstance(hw_wf.get("metrics"), dict) else {}
            renderer_candidates = [
                egl.get("gl_renderer"),
                glx.get("gl_renderer"),
                hw_metrics.get("gpu_renderer"),
                hw_wf.get("mode") if isinstance(hw_wf, dict) else None,
            ]
            if any(_is_software_renderer(cand) for cand in renderer_candidates):
                b_reasons.append("TIER1_SOFTWARE_RENDERER_REJECTED")

            missing_caps = list(driver_sec.get("missing_capabilities") or []) + list(
                blender_sec.get("missing_capabilities") or []
            )
            diag_text = str(blender_sec.get("hw_block_diagnostic_reason") or "").lower()
            has_multi_viewport = _has_positive_vk_capability(
                vk,
                driver_sec,
                bool_key="multi_viewport",
                token="multiViewport",
                list_keys=("features", "supported_features", "required_features"),
                missing_caps=missing_caps,
                diag_text=diag_text,
            )
            has_dynamic_rendering = _has_positive_vk_capability(
                vk,
                driver_sec,
                bool_key="dynamic_rendering",
                token="VK_KHR_dynamic_rendering",
                list_keys=("extensions", "supported_extensions", "device_extensions"),
                missing_caps=missing_caps,
                diag_text=diag_text,
            )
            if not has_multi_viewport or not has_dynamic_rendering:
                b_reasons.append("TIER1_MISSING_REQUIRED_FEATURES")

            # eglinfo can return 1 for an unavailable platform even if Wayland
            # works. Require a clean probe, and never accept a crash or timeout
            # hidden by partial output, a sibling probe or Blender's VK version.
            probes = [egl, glx] if glx.get("xwayland_display_available") is not False else [egl]
            if any(
                p.get("completed") is not True
                or type(p.get("exit_code")) is not int
                or not 0 <= p["exit_code"] < 124
                for p in probes
            ):
                b_reasons.append("TIER1_ZINK_PROBE_FAILED")
            if not any(
                p.get("exit_code") == 0
                and "zink" in str(p.get("gl_renderer")).lower()
                and (_parse_major_minor(p.get("gl_version")) or (0, 0)) >= (4, 3)
                for p in probes
            ):
                b_reasons.append("TIER1_GL_VERSION_BELOW_4_3")

            if (
                blender_sec.get("mesa_gl_version_override_unset") is not True
                or driver_sec.get("mesa_gl_version_override_unset") is not True
            ):
                b_reasons.append("MESA_GL_VERSION_OVERRIDE_SET")
            b_reasons.extend(_eval_blender_workflow_block(hw_wf))

            table_b = {
                "status": "pass" if not b_reasons else "fail",
                "reason": "TABLE_B_TIER1_HARDWARE_BLENDER_OK" if not b_reasons else ",".join(dict.fromkeys(b_reasons)),
                "public_claim": "Tier 1 硬件加速 Blender 已实测" if not b_reasons else "硬件 Blender 尚未证实",
                "vulkan_api_version": vk.get("api_version"),
            }

    # Table C: Software Fallback (llvmpipe) — strictly decoupled from Table B
    if "blender" not in sections:
        table_c = {
            "status": "not_run",
            "reason": "TABLE_C_NOT_RUN",
            "counts_toward_table_b": False,
        }
    else:
        c_reasons: list[str] = []
        if blender_sec.get("mesa_gl_version_override_unset") is not True:
            c_reasons.append("MESA_GL_VERSION_OVERRIDE_SET")
        c_reasons.extend(_eval_blender_workflow_block(blender_sec.get("software_llvmpipe_workflow")))
        table_c = {
            "status": "pass" if not c_reasons else "fail",
            "reason": "TABLE_C_SOFTWARE_FALLBACK_OK" if not c_reasons else ",".join(dict.fromkeys(c_reasons)),
            "counts_toward_table_b": False,
            "public_claim": "软件渲染回退 (llvmpipe)",
        }

    # Table D: AVF Hardware Virtualization Sub-Matrix (platform preflight != product support)
    avf_guest_verified = (
        probe_payload.get("avf_guest_boot_verified") is True
        and probe_payload.get("avf_graceful_shutdown_verified") is True
        and probe_payload.get("avf_preflight_only") is not True
    )
    table_d = {
        "status": "pass" if avf_guest_verified else "blocked",
        "reason": "AVF_REAL_GUEST_VERIFIED" if avf_guest_verified else "BLOCKED_AVF_DEVICE_REQUIRED",
        "public_claim": (
            "AVF 硬件虚拟化已真机实测"
            if avf_guest_verified
            else "AVF 真机支持待独立验证（平台预检不等同于产品支持）"
        ),
    }

    return {
        "table_a_basic_vulkan_zink": table_a,
        "table_b_tier1_hardware_blender": table_b,
        "table_c_software_fallback_llvmpipe": table_c,
        "table_d_avf_hardware_virtualization": table_d,
    }


def _eval_blender(phases: dict[str, Any]) -> dict[str, Any]:
    sec = phases.get("blender")
    if not isinstance(sec, dict):
        return {"status": "fail", "reason": "BLENDER_MISSING"}
    reasons: list[str] = []
    if sec.get("mesa_gl_version_override_unset") is not True:
        reasons.append("MESA_GL_VERSION_OVERRIDE_SET")
    if not str(sec.get("package_version") or "").startswith("blender "):
        reasons.append("BLENDER_PACKAGE_MISSING")

    hw_blocked = sec.get("hw_blender_blocked_by_host_tier2") is True
    primary_wf = sec.get("software_llvmpipe_workflow") if hw_blocked else sec.get("hardware_workflow")
    reasons.extend(_eval_blender_workflow_block(primary_wf))
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "BLENDER_OK" if ok else ",".join(reasons),
        "package_version": sec.get("package_version"),
        "hardware_path_status": "blocked_by_host_tier2" if hw_blocked else "supported",
        "workflow_path_used": "software_llvmpipe_fallback" if hw_blocked else "hardware_gpu",
        "hw_blender_blocked_by_host_tier2": hw_blocked,
        "hw_block_diagnostic_reason": sec.get("hw_block_diagnostic_reason"),
    }


def _eval_stress_fault(phases: dict[str, Any]) -> dict[str, Any]:
    sec = phases.get("stress_fault")
    if not isinstance(sec, dict):
        return {"status": "fail", "reason": "STRESS_FAULT_MISSING"}
    fault = sec.get("fault_injection") if isinstance(sec.get("fault_injection"), dict) else {}
    rec = sec.get("recovery") if isinstance(sec.get("recovery"), dict) else {}
    reasons: list[str] = []
    if sec.get("gpu_alive_throughout_stress") is not True:
        reasons.append("GPU_DIED_DURING_STRESS")
    if sec.get("oom_detected") is True:
        reasons.append("OOM_DETECTED")
    if fault.get("post_kill_state") != "FALLBACK":
        reasons.append("FAULT_FALLBACK_STATE_MISSING")
    if fault.get("terminal_alive_after_kill") is not True:
        reasons.append("TERMINAL_DEAD_AFTER_GPU_KILL")
    if not (
        rec.get("pid_changed") is True
        and rec.get("recovered_host_state") == "RUNNING"
        and rec.get("vulkaninfo_ok") is True
    ):
        reasons.append("GPU_RECOVERY_FAILED")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "STRESS_FAULT_OK" if ok else ",".join(reasons),
        "fallback_transition_ms": fault.get("fallback_transition_ms"),
        "recovery_vulkaninfo_ok": rec.get("vulkaninfo_ok"),
    }


def _eval_clean_shutdown(
    phases: dict[str, Any],
    logcat_info: dict[str, Any],
    residual_after: list[dict[str, Any]],
    *,
    skip_stop: bool = False,
) -> dict[str, Any]:
    stop_sec = phases.get("stop") if isinstance(phases.get("stop"), dict) else {}
    residual_count = len(residual_after)
    anr_count = int(logcat_info.get("anr_count", 0))
    fatal_exc_count = int(logcat_info.get("fatal_exception_count", 0))
    fatal_sig_count = int(logcat_info.get("fatal_signal_count", 0))

    reasons: list[str] = []
    if not skip_stop:
        if residual_count > 0:
            reasons.append("RESIDUAL_PROCESSES_AFTER_RUN")
        if stop_sec.get("stopped") is not True:
            reasons.append("STOP_NOT_CONFIRMED")
        if stop_sec.get("gpu_residual_process_count", 0) not in (0, None):
            reasons.append("GPU_SUPERVISOR_RESIDUAL_NONZERO")
    if anr_count > 0:
        reasons.append("ANR_DETECTED")
    if fatal_exc_count > 0:
        reasons.append("FATAL_EXCEPTION_DETECTED")
    if fatal_sig_count > 0:
        reasons.append("FATAL_SIGNAL_DETECTED")
    ok = not reasons
    return {
        "status": "pass" if ok else "fail",
        "reason": "CLEAN_SHUTDOWN_OK" if ok else ",".join(reasons),
        "residual_process_count": residual_count,
        "residual_processes": residual_after,
        "anr_count": anr_count,
        "fatal_exception_count": fatal_exc_count,
        "fatal_signal_count": fatal_sig_count,
    }


def evaluate_acceptance(
    probe_payload: dict[str, Any] | None,
    logcat_info: dict[str, Any],
    residual_after: list[dict[str, Any]],
    *,
    phase: str = "all",
    expected_run_token: str | None = None,
    skip_stop: bool = False,
) -> dict[str, Any]:
    if not isinstance(probe_payload, dict):
        return {
            "passed": False,
            "failure_reason": "PROBE_RESULT_MISSING",
            "sections": {
                "clean_shutdown": _eval_clean_shutdown({}, logcat_info, residual_after, skip_stop=skip_stop),
            },
        }
    if expected_run_token is not None and probe_payload.get("run_token") != expected_run_token:
        return {
            "passed": False,
            "failure_reason": "RUN_TOKEN_MISMATCH",
            "sections": {
                "clean_shutdown": _eval_clean_shutdown({}, logcat_info, residual_after, skip_stop=skip_stop),
            },
        }
    phases = probe_payload.get("phases") if isinstance(probe_payload.get("phases"), dict) else {}
    sections: dict[str, Any] = {}
    if phase in ("all", "driver_truth"):
        sections["driver_truth"] = _eval_driver_truth(phases)
    if phase in ("all", "paired_bench"):
        sections["paired_bench"] = _eval_paired_bench(phases)
    if phase in ("all", "blender"):
        sections["blender"] = _eval_blender(phases)
    if phase in ("all", "stress_fault"):
        sections["stress_fault"] = _eval_stress_fault(phases)
    sections["clean_shutdown"] = _eval_clean_shutdown(phases, logcat_info, residual_after, skip_stop=skip_stop)
    capability_tables = _eval_four_capability_tables(probe_payload, phases, sections)

    failed = [name for name, item in sections.items() if item.get("status") != "pass"]
    for table_name, table_item in capability_tables.items():
        if table_item.get("status") == "fail" and table_name not in failed:
            failed.append(table_name)
    if probe_payload.get("status") != "ok" and "PROBE_STATUS_ERROR" not in failed:
        failed.append("PROBE_STATUS_ERROR")
    return {
        "passed": len(failed) == 0,
        "failure_reason": None if not failed else ",".join(failed),
        "sections": sections,
        "capability_tables": capability_tables,
        "blender_artifact_spec": FROZEN_BLENDER_ARTIFACT_SPEC,
    }


def run_acceptance(
    args: argparse.Namespace,
    *,
    adb_factory=None,
    run_token_factory=None,
    sleep_fn=time.sleep,
    clock_fn=time.monotonic,
) -> int:
    started = clock_fn()
    device_alias = validate_device_alias(getattr(args, "device_alias", "device-4k"))
    phase = validate_phase(getattr(args, "phase", "all"))
    stress_seconds = validate_bounded_int(
        int(getattr(args, "stress_seconds", 300)), 30, 360, "STRESS_SECONDS_OUT_OF_RANGE"
    )
    bench_seconds = validate_bounded_int(
        int(getattr(args, "bench_seconds", 15)), 5, 60, "BENCH_SECONDS_OUT_OF_RANGE"
    )
    evidence_dir = validate_evidence_dir(getattr(args, "evidence_dir", None))
    evidence_dir.mkdir(parents=True, exist_ok=True)

    forbidden_literals: list[str] = []
    if getattr(args, "serial", None):
        forbidden_literals.append(str(args.serial))

    preconditions: dict[str, Any] = {
        "qa_package_valid": False,
        "device_ready": False,
        "host_page_size": None,
        "stayon_usb_applied": False,
        "stayon_restored": False,
        "apks_verified": False,
        "residual_before_count": None,
        "logcat_cleared": False,
    }
    report: dict[str, Any] = {
        "schema_version": 1,
        "kind": "w04_09_gpu_blender_acceptance",
        "device_alias": device_alias,
        "package": getattr(args, "package", W04_QA_PACKAGE),
        "phase": phase,
        "stress_seconds": stress_seconds,
        "bench_seconds": bench_seconds,
        "skip_stop": bool(getattr(args, "skip_stop", False)),
        "serials_recorded": False,
        "models_recorded": False,
        "tokens_recorded": False,
        "preconditions": preconditions,
        "sections": {},
        "capability_tables": {},
        "blender_artifact_spec": FROZEN_BLENDER_ARTIFACT_SPEC,
        "pulled_pngs": [],
        "residual_process_count": None,
        "residual_processes": [],
        "blocked_reason": None,
        "failure_reason": None,
        "probe_result_source": None,
        "passed": False,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
    }
    manifest: dict[str, Any] = {
        "device_alias": device_alias,
        "package": getattr(args, "package", W04_QA_PACKAGE),
        "runner_sha256": qa_guard.sha256_file(Path(__file__)),
        "timestamp_utc": report["timestamp_utc"],
    }
    probe_payload: dict[str, Any] | None = None
    logcat_summary_lines: list[str] = []

    def finish(exit_code: int) -> int:
        report["passed"] = exit_code == 0
        report["seconds"] = round(max(0.0, clock_fn() - started), 3)
        forbidden = tuple(forbidden_literals)
        sanitized_report = sanitize_value(report, forbidden_literals=forbidden)
        sanitized_manifest = sanitize_value(manifest, forbidden_literals=forbidden)

        report_file = evidence_dir / "w04-09-acceptance-report.json"
        report_file.write_text(
            json.dumps(sanitized_report, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        manifest_file = evidence_dir / "candidate-manifest.json"
        manifest_file.write_text(
            json.dumps(sanitized_manifest, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        if isinstance(probe_payload, dict):
            sanitized_probe = sanitize_value(probe_payload, forbidden_literals=forbidden)
            (evidence_dir / "w04-09-probe-result.json").write_text(
                json.dumps(sanitized_probe, ensure_ascii=True, indent=2, sort_keys=True) + "\n",
                encoding="utf-8",
            )
        sanitized_logcat = [sanitize_text(line, forbidden_literals=forbidden) for line in logcat_summary_lines]
        (evidence_dir / "logcat-summary.txt").write_text(
            "\n".join(sanitized_logcat) + ("\n" if sanitized_logcat else ""),
            encoding="utf-8",
        )
        print(json.dumps({
            "exit": exit_code,
            "passed": sanitized_report["passed"],
            "blocked_reason": sanitized_report.get("blocked_reason"),
            "failure_reason": sanitized_report.get("failure_reason"),
            "residual_process_count": sanitized_report.get("residual_process_count"),
            "pulled_pngs": sanitized_report.get("pulled_pngs", []),
            "sections": {k: v.get("status") for k, v in sanitized_report.get("sections", {}).items()},
            "report": str(report_file),
        }, sort_keys=True))
        return exit_code

    # 1. Validate isolated QA package
    try:
        target = validate_w04_qa_package(getattr(args, "package", W04_QA_PACKAGE))
        preconditions["qa_package_valid"] = True
        report["package"] = target.app_package
        manifest["package"] = target.app_package
        manifest["test_package"] = target.test_package
    except Rejected as error:
        report["blocked_reason"] = str(error)
        return finish(2)

    # 2. Resolve single authorized ADB device
    try:
        if adb_factory is not None:
            adb, counts = adb_factory(args)
        else:
            adb_bin = find_adb(getattr(args, "adb", None))
            resolved_serial, counts = resolve_device(adb_bin, getattr(args, "serial", None))
            adb = AdbClient(adb_bin, resolved_serial)
        if getattr(adb, "serial", None):
            forbidden_literals.append(str(adb.serial))
        if isinstance(counts, dict):
            for hint in counts.get("redaction_hints") or ():
                if isinstance(hint, str) and len(hint) >= 4:
                    forbidden_literals.append(hint)
        preconditions["device_ready"] = True
    except Rejected as error:
        report["blocked_reason"] = str(error)
        return finish(2)

    # 3. Verify host page size == 4096
    try:
        rc_pg, out_pg, _ = adb.run(["shell", "getconf", "PAGESIZE"], timeout=15)
        if rc_pg != 0:
            raise Rejected("HOST_PAGE_SIZE_QUERY_FAILED")
        page_size = validate_page_size(out_pg)
        preconditions["host_page_size"] = page_size
        manifest["host_page_size"] = page_size
    except Rejected as error:
        report["blocked_reason"] = str(error)
        return finish(2)

    # 4. Apply stayon usb and ALWAYS restore stayon false in finally before writing final report
    exit_code = 2
    try:
        rc_stay, _, _ = adb.run(["shell", "svc", "power", "stayon", "usb"], timeout=15)
        preconditions["stayon_usb_applied"] = rc_stay == 0

        # 5. Install (unless --skip-install) and verify APK SHA-256
        try:
            apk_manifest = install_and_verify_apks(
                adb,
                target,
                app_apk=getattr(args, "app_apk", None),
                test_apk=getattr(args, "test_apk", None),
                skip_install=bool(getattr(args, "skip_install", False)),
            )
            preconditions["apks_verified"] = True
            manifest.update(apk_manifest)
            report["app_apk_sha256"] = apk_manifest.get("app_apk_sha256")
            report["test_apk_sha256"] = apk_manifest.get("test_apk_sha256")
        except Rejected as error:
            report["blocked_reason"] = str(error)
            exit_code = 2
        else:
            # 6. Pre-run residual check & logcat clear
            try:
                residuals_before = find_residual_processes(query_ps(adb))
                preconditions["residual_before_count"] = len(residuals_before)
                if residuals_before and not getattr(args, "allow_preexisting_residuals", False):
                    report["blocked_reason"] = "RESIDUAL_PROCESSES_BEFORE_RUN"
                    exit_code = 2
                else:
                    rc_lc, _, _ = adb.run(["logcat", "-c"], timeout=15)
                    preconditions["logcat_cleared"] = rc_lc == 0
                    # Best-effort POST_NOTIFICATIONS grant so fresh Android 13+ installs never block on permission UI
                    adb.run(
                        ["shell", "pm", "grant", target.app_package, "android.permission.POST_NOTIFICATIONS"],
                        timeout=15,
                    )

                    # 7. Run W04GpuBlenderAcceptanceProbe instrumentation
                    run_token = run_token_factory() if run_token_factory is not None else secrets.token_hex(16)
                    inst_argv = build_instrument_argv(
                        target,
                        run_token=run_token,
                        phase=phase,
                        stress_seconds=stress_seconds,
                        bench_seconds=bench_seconds,
                        instance_id=getattr(args, "instance_id", None),
                        skip_stop=bool(getattr(args, "skip_stop", False)),
                    )
                    inst_timeout = max(600, int(getattr(args, "deadline", 2400)))
                    rc_inst, out_inst, _ = adb.run(inst_argv, timeout=inst_timeout)

                    probe_payload, source = parse_probe_result(out_inst)
                    if probe_payload is None:
                        rc_fb, out_fb, _ = adb.run(
                            ["shell", "run-as", target.app_package, "cat", W04_09_FALLBACK_PATH],
                            timeout=30,
                        )
                        if rc_fb == 0:
                            probe_payload, source = parse_probe_result(out_inst, fallback_json_text=out_fb)
                    report["probe_result_source"] = source
                    report["instrumentation_exit_code"] = rc_inst

                    # 8. Pull captured PNG screenshots from app files/
                    report["pulled_pngs"] = pull_probe_pngs(adb, target.app_package, evidence_dir)

                    # 9. Capture logcat summary
                    rc_dump, raw_logcat, _ = adb.run(["logcat", "-d"], timeout=60)
                    logcat_info = parse_logcat(raw_logcat if rc_dump == 0 else "", target.app_package)
                    logcat_summary_lines = list(logcat_info.pop("summary_lines", ()))
                    report["logcat_summary"] = logcat_info

                    # 10. Poll post-run residual processes
                    residuals_after = poll_residual_after(
                        adb,
                        initial_wait=2.0,
                        max_wait=10.0,
                        poll_interval=1.0,
                        sleep_fn=sleep_fn,
                        clock_fn=clock_fn,
                    )
                    report["residual_process_count"] = len(residuals_after)
                    report["residual_processes"] = residuals_after

                    # 11. Evaluate acceptance sections
                    evaluation = evaluate_acceptance(
                        probe_payload,
                        logcat_info,
                        residuals_after,
                        phase=phase,
                        expected_run_token=run_token,
                        skip_stop=bool(getattr(args, "skip_stop", False)),
                    )
                    report["sections"] = evaluation["sections"]
                    report["capability_tables"] = evaluation.get("capability_tables", {})
                    report["failure_reason"] = evaluation["failure_reason"]
                    exit_code = 0 if evaluation["passed"] else 1
            except Rejected as error:
                report["blocked_reason"] = str(error)
                exit_code = 2
    finally:
        with suppress(Exception):
            rc_off, _, _ = adb.run(["shell", "svc", "power", "stayon", "false"], timeout=15)
            preconditions["stayon_restored"] = rc_off == 0

    return finish(exit_code)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="run_w0409_gpu_blender_acceptance", description=__doc__)
    parser.add_argument("--evidence-dir", required=True, help="Output directory strictly outside the git repository")
    parser.add_argument("--device-alias", default="device-4k", help="Sanitized device alias (never serial/model)")
    parser.add_argument("--adb", default=None, help="Explicit adb executable path")
    parser.add_argument("--serial", "--adb-serial", dest="serial", default=None, help="Explicit ADB serial if >1 device")
    parser.add_argument("--package", default=W04_QA_PACKAGE, help="Target isolated QA package (must be qa.w04)")
    parser.add_argument("--app-apk", default=None, help="Path to qa.w04 app APK for install & SHA-256 verification")
    parser.add_argument("--test-apk", default=None, help="Path to qa.w04 androidTest APK")
    parser.add_argument("--skip-install", action="store_true", help="Skip adb install and verify installed APKs read-only")
    parser.add_argument("--phase", default="all", choices=VALID_PHASES, help="Probe phase to execute")
    parser.add_argument("--instance-id", default=None, help="Optional existing Debian 13 desktop instance ID")
    parser.add_argument("--stress-seconds", type=int, default=300, help="Sustained 3D stress duration (30..360)")
    parser.add_argument("--bench-seconds", type=int, default=15, help="Benchmark duration hint (5..60)")
    parser.add_argument("--skip-stop", action="store_true", help="Leave instance running after single-phase probe")
    parser.add_argument("--allow-preexisting-residuals", action="store_true", help="Do not block on pre-existing UML/GPU processes")
    parser.add_argument("--deadline", type=int, default=2400, help="Instrumentation timeout in seconds")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return run_acceptance(args)
    except Rejected as error:
        print(json.dumps({"exit": 2, "error": str(error)}, sort_keys=True))
        return 2


if __name__ == "__main__":
    sys.exit(main())
