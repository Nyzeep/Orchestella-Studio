#!/usr/bin/env python3
"""Unit tests for tools/device-validation/run_w0409_gpu_blender_acceptance.py."""

from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import run_w0409_gpu_blender_acceptance as runner  # noqa: E402

PNG_STUB = b"\x89PNG\r\n\x1a\n" + b"\x00" * 32
PNG_STUB_B64 = base64.b64encode(PNG_STUB).decode("ascii")


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def make_green_probe_payload(
    run_token: str = "a" * 32,
    *,
    phase: str = "all",
    hw_blender_blocked: bool = True,
) -> dict:
    blender_wf = {
        "mode": "llvmpipe" if hw_blender_blocked else "zink",
        "gui_cold_start_ms": 4200,
        "gui_ready": True,
        "gui_screenshot_saved": True,
        "gui_screenshot_file": "w04-09-blender-gui.png",
        "workflow_exit_code": 0,
        "metrics": {
            "status": "ok",
            "eevee_engine_used": "BLENDER_EEVEE_NEXT",
            "eevee_render_ms": 1800,
            "cycles_render_ms": 9500,
            "viewport": {
                "SOLID": {"steps": 6, "total_ms": 600.0, "avg_frame_ms": 100.0, "fps": 10.0},
                "MATERIAL": {"steps": 6, "total_ms": 1200.0, "avg_frame_ms": 200.0, "fps": 5.0},
            },
        },
        "blend_file": {"exists": True, "size_bytes": 512000, "sha256": "1" * 64},
        "eevee_render": {"exists": True, "size_bytes": 64000, "sha256": "2" * 64, "width": 640, "height": 360},
        "cycles_render": {"exists": True, "size_bytes": 72000, "sha256": "3" * 64, "width": 640, "height": 360},
        "eevee_pulled_to_app_files": True,
        "cycles_pulled_to_app_files": True,
        "persistence": {
            "blend_sha256_matched": True,
            "eevee_sha256_matched": True,
            "cycles_sha256_matched": True,
            "reopen_ok": True,
            "reopen_output": "REOPEN_OK 4",
        },
    }
    blender_sec = {
        "package_version": "blender 4.3.2+dfsg-2",
        "was_already_installed": False,
        "install_elapsed_ms": 45000,
        "dependency_count": 32,
        "mesa_gl_version_override_unset": True,
        "probe_zink_gl": {"completed": True, "exit_code": 1 if hw_blender_blocked else 0, "hardware_succeeded": not hw_blender_blocked, "raw_output": "OpenGL 3.1"},
        "probe_native_vulkan": {"completed": True, "exit_code": 1, "hardware_succeeded": False, "raw_output": "Vulkan 1.1"},
        "hw_blender_blocked_by_host_tier2": hw_blender_blocked,
        "hw_block_diagnostic_reason": "zink_opengl_below_4_3,vulkan_below_1_2_or_missing_features" if hw_blender_blocked else "",
        "software_llvmpipe_workflow": blender_wf,
    }
    if not hw_blender_blocked:
        blender_sec["hardware_workflow"] = dict(blender_wf, mode="zink")

    return {
        "schema": "orchestella-w04-09-gpu-blender-probe-v1",
        "run_token": run_token,
        "phase": phase,
        "status": "ok",
        "instance_id": "inst-debian-12345678",
        "stress_seconds": 300,
        "bench_seconds": 15,
        "skip_stop": False,
        "phases": {
            "boot_and_desktop": {
                "instance_id": "inst-debian-12345678",
                "ram_mb_active": 3072,
                "gpu_enabled_active": True,
                "gpu_daemon_pid": 4321,
                "gpu_host_state": "RUNNING",
            },
            "driver_truth": {
                "gpu_daemon_pid": 4321,
                "gpu_host_state": "RUNNING",
                "gpu_runtime_verdict": {
                    "present": True,
                    "state": "ACTIVE",
                    "hardware_accelerated": True,
                    "tier": "basic-3d",
                    "renderer": "zink",
                },
                "hud_text": "UML · Wayland · ZRLE · Vulkan/Zink 基础 3D · 60 FPS",
                "hud_hw_screenshot_saved": True,
                "hud_hw_screenshot_file": "w04-09-hud-hw.png",
                "mesa_gl_version_override_unset": True,
                "vulkaninfo": {
                    "completed": True,
                    "exit_code": 0,
                    "api_version": "1.1.128",
                    "device_type": "PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU",
                    "device_name": "Adreno (TM) 640",
                    "non_cpu_confirmed": True,
                    "raw_output": "apiVersion = 1.1.128\ndeviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU",
                },
                "eglinfo": {
                    "completed": True,
                    "exit_code": 0,
                    "mesa_gl_version_override_unset": True,
                    "gl_renderer": "zink Vulkan 1.1(Adreno (TM) 640)",
                    "gl_version": "3.1 Mesa 25.0",
                    "gles_version": "OpenGL ES 3.2 Mesa 25.0",
                },
                "glxinfo": {
                    "completed": True,
                    "exit_code": 0,
                    "xwayland_display_available": True,
                    "mesa_gl_version_override_unset": True,
                    "gl_renderer": "zink Vulkan 1.1(Adreno (TM) 640)",
                    "gl_version": "3.1 Mesa 25.0",
                },
            },
            "paired_bench": {
                "window_size": "800x600",
                "bench_seconds": 15,
                "bench_active_screenshot_saved": True,
                "vkcube_wayland": {
                    "available": True,
                    "hardware_vulkan": {"completed": True, "exit_code": 0, "effective_fps": 58.2},
                    "software_lavapipe": {"skipped": True, "reason": "lvp_icd_not_installed"},
                },
                "glmark2_es2_wayland": {
                    "available": True,
                    "hardware_zink": {"completed": True, "exit_code": 0, "score": 612, "scenes": [{"scene": "build", "fps": 620.0}]},
                    "software_llvmpipe": {"completed": True, "exit_code": 0, "score": 148, "scenes": [{"scene": "build", "fps": 150.0}]},
                    "speedup_ratio": 4.14,
                },
            },
            "blender": blender_sec,
            "stress_fault": {
                "stress_seconds": 300,
                "initial_gpu_pid": 4321,
                "gpu_alive_throughout_stress": True,
                "oom_detected": False,
                "samples": [
                    {"elapsed_s": 0, "thermal_max_c": 38.5, "app_pss_kb": 180000, "gpu_daemon_rss_kb": 42000, "gpu_pid_alive": True, "oom_detected": False},
                    {"elapsed_s": 300, "thermal_max_c": 44.2, "app_pss_kb": 195000, "gpu_daemon_rss_kb": 45000, "gpu_pid_alive": True, "oom_detected": False},
                ],
                "fault_injection": {
                    "pre_kill_gpu_pid": 4321,
                    "pre_kill_state": "RUNNING",
                    "fallback_transition_ms": 420,
                    "post_kill_gpu_pid": -1,
                    "post_kill_state": "FALLBACK",
                    "post_kill_verdict": {"present": True, "state": "FALLBACK", "hardware_accelerated": False},
                    "app_alive_after_kill": True,
                    "terminal_alive_after_kill": True,
                    "post_kill_hud_text": "UML · Wayland · ZRLE · 2D (llvmpipe) · 60 FPS",
                    "hud_fallback_screenshot_saved": True,
                },
                "recovery": {
                    "new_gpu_pid": 5678,
                    "pid_changed": True,
                    "recovered_host_state": "RUNNING",
                    "vulkaninfo_ok": True,
                    "vulkaninfo_device_name": "Adreno (TM) 640",
                },
                "clean_shutdown": {
                    "stopped": True,
                    "forced": False,
                    "gpu_residual_process_count": 0,
                },
            },
            "stop": {
                "stopped": True,
                "forced": False,
                "gpu_residual_process_count": 0,
            },
        },
    }


class FakeAdb:
    """In-memory fake ADB client recording commands and serving deterministic replies."""

    def __init__(
        self,
        *,
        serial: str = "FAKE_SERIAL_998877",
        page_size: str = "4096\n",
        app_sha: str | None = None,
        test_sha: str | None = None,
        instrument_rc: int = 0,
        instrument_stdout: str = "",
        instrument_raises: Exception | None = None,
        fallback_json: str | None = None,
        png_files: dict[str, str] | None = None,
        ps_before: str = "u0_a1 100 1 0 0 /system/bin/sh\n",
        ps_after: str = "u0_a1 100 1 0 0 /system/bin/sh\n",
        logcat_out: str = "I/OrchestellaUmlLauncher: boot ok\n",
    ) -> None:
        self.serial = serial
        self.page_size = page_size
        self.app_sha = app_sha or ("a" * 64)
        self.test_sha = test_sha or ("b" * 64)
        self.instrument_rc = instrument_rc
        self.instrument_stdout = instrument_stdout
        self.instrument_raises = instrument_raises
        self.fallback_json = fallback_json
        self.png_files = png_files if png_files is not None else {
            "w04-09-hud-hw.png": PNG_STUB_B64,
            "w04-09-bench-active.png": PNG_STUB_B64,
            "w04-09-blender-gui.png": PNG_STUB_B64,
            "w04-09-suzanne-eevee.png": PNG_STUB_B64,
            "w04-09-suzanne-cycles.png": PNG_STUB_B64,
            "w04-09-hud-fallback.png": PNG_STUB_B64,
        }
        self.ps_before = ps_before
        self.ps_after = ps_after
        self.logcat_out = logcat_out
        self.commands: list[list[str]] = []
        self._after_instrument = False

    def run(self, argv: list[str], *, timeout: int = 60) -> tuple[int, str, str]:
        self.commands.append(list(argv))
        if argv == ["shell", "getconf", "PAGESIZE"]:
            return 0, self.page_size, ""
        if argv[:3] == ["shell", "svc", "power"]:
            return 0, "", ""
        if argv[:1] == ["install"]:
            return 0, "Success\n", ""
        if argv[:3] == ["shell", "pm", "path"]:
            pkg = argv[3]
            if pkg.endswith(".test"):
                return 0, "package:/data/app/test/base.apk\n", ""
            return 0, "package:/data/app/app/base.apk\n", ""
        if argv[:2] == ["shell", "sha256sum"]:
            path = argv[2]
            if "/test/" in path:
                return 0, f"{self.test_sha}  {path}\n", ""
            return 0, f"{self.app_sha}  {path}\n", ""
        if argv[:2] == ["shell", "ps"]:
            return 0, self.ps_after if self._after_instrument else self.ps_before, ""
        if argv == ["logcat", "-c"]:
            return 0, "", ""
        if argv == ["logcat", "-d"]:
            return 0, self.logcat_out, ""
        if argv[:3] == ["shell", "am", "instrument"]:
            self._after_instrument = True
            if self.instrument_raises is not None:
                raise self.instrument_raises
            return self.instrument_rc, self.instrument_stdout, ""
        if len(argv) >= 5 and argv[:2] == ["shell", "run-as"] and argv[3] == "cat" and argv[4].endswith("w04-09-probe-result.json"):
            if self.fallback_json is not None:
                return 0, self.fallback_json, ""
            return 1, "", "No such file"
        if len(argv) >= 5 and argv[:2] == ["shell", "run-as"] and argv[3] == "ls":
            listing = "\n".join(f"files/{name}" for name in sorted(self.png_files))
            return 0, listing + ("\n" if listing else ""), ""
        if len(argv) >= 5 and argv[:2] == ["shell", "run-as"] and argv[3] == "base64":
            fname = Path(argv[4]).name
            if fname in self.png_files:
                return 0, self.png_files[fname] + "\n", ""
            return 1, "", "No such file"
        return 0, "", ""


class ValidationAndGuardTests(unittest.TestCase):
    def test_rejects_non_w04_qa_packages(self) -> None:
        for bad_pkg in (
            "io.github.nyzeep.orchestella",
            "io.github.nyzeep.orchestella.dev",
            "io.github.nyzeep.orchestella.qa.w03",
            "",
        ):
            with self.assertRaises(runner.Rejected):
                runner.validate_w04_qa_package(bad_pkg)
        target = runner.validate_w04_qa_package("io.github.nyzeep.orchestella.qa.w04")
        self.assertEqual(target.app_package, "io.github.nyzeep.orchestella.qa.w04")
        self.assertEqual(
            target.instrumentation_component,
            "io.github.nyzeep.orchestella.qa.w04.test/io.github.nyzeep.orchestella.W04GpuBlenderAcceptanceProbe",
        )

    def test_rejects_evidence_dir_inside_repo_and_symlinks(self) -> None:
        repo_root = Path(__file__).resolve().parents[2]
        with self.assertRaises(runner.Rejected) as ctx:
            runner.validate_evidence_dir(repo_root / "evidence" / "w04-09-bad")
        self.assertEqual(str(ctx.exception), "EVIDENCE_DIR_INSIDE_REPO")

    def test_validates_4kb_page_size(self) -> None:
        self.assertEqual(runner.validate_page_size("4096\n"), 4096)
        with self.assertRaises(runner.Rejected) as ctx:
            runner.validate_page_size("16384\n")
        self.assertEqual(str(ctx.exception), "HOST_PAGE_SIZE_NOT_4K")

    def test_rejects_out_of_bounds_args(self) -> None:
        with self.assertRaises(runner.Rejected):
            runner.validate_phase("invalid_phase")
        with self.assertRaises(runner.Rejected):
            runner.validate_bounded_int(10, 30, 360, "STRESS_SECONDS_OUT_OF_RANGE")
        with self.assertRaises(runner.Rejected):
            runner.validate_bounded_int(120, 5, 60, "BENCH_SECONDS_OUT_OF_RANGE")

    def test_detects_residual_gpu_and_blender_processes(self) -> None:
        ps_out = (
            "u0_a1 1200 1 0 0 /data/app/lib/arm64/libuml_vk_host.so --port 65356\n"
            "u0_a1 1201 1 0 0 /usr/bin/blender --factory-startup\n"
            "u0_a1 1202 1 0 0 /system/bin/sh\n"
        )
        found = runner.find_residual_processes(ps_out)
        tokens = [entry["token"] for entry in found]
        self.assertEqual(tokens, ["libuml_vk_host", "blender"])


class SanitizationPolicyTests(unittest.TestCase):
    def test_sanitizes_serial_model_ip_mac_and_tokens_while_keeping_sha256(self) -> None:
        synthetic_mac = ":".join(["AA", "BB", "CC", "DD", "EE", "FF"])
        raw = {
            "serial": "ABC123456789",
            "device_model": "OEM_SECRET_99",
            "bridge_token": "f" * 64,
            "gpu_token": "e" * 64,
            "app_apk_sha256": "a" * 64,
            "log_line": (
                "device ABC123456789 model:OEM_Phone_X ip=192.168.1.42 "
                f"mac={synthetic_mac} local=127.0.0.1 gw=10.0.2.2 secret_tok="
                + ("c" * 64)
            ),
        }
        cleaned = runner.sanitize_value(
            raw,
            forbidden_literals=("ABC123456789", "OEM_Phone_X"),
        )
        self.assertNotIn("serial", cleaned)
        self.assertNotIn("device_model", cleaned)
        self.assertNotIn("bridge_token", cleaned)
        self.assertNotIn("gpu_token", cleaned)
        self.assertEqual(cleaned["app_apk_sha256"], "a" * 64)
        line = cleaned["log_line"]
        self.assertNotIn("ABC123456789", line)
        self.assertNotIn("OEM_Phone_X", line)
        self.assertNotIn("192.168.1.42", line)
        self.assertNotIn(synthetic_mac, line)
        self.assertNotIn("c" * 64, line)
        self.assertIn("127.0.0.1", line)
        self.assertIn("10.0.2.2", line)


class EndToEndRunnerTests(unittest.TestCase):
    def test_full_run_installs_verifies_pulls_pngs_and_restores_stayon(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            ev_dir = tmp_path / "evidence-w04-09"
            app_apk = tmp_path / "app-qa.apk"
            test_apk = tmp_path / "test-qa.apk"
            app_apk.write_bytes(b"fake-app-apk")
            test_apk.write_bytes(b"fake-test-apk")

            run_tok = "1" * 32
            probe_payload = make_green_probe_payload(run_token=run_tok, hw_blender_blocked=True)
            fake_adb = FakeAdb(
                app_sha=_sha256_bytes(b"fake-app-apk"),
                test_sha=_sha256_bytes(b"fake-test-apk"),
                instrument_stdout=f"INSTRUMENTATION_RESULT: w04_09_result={json.dumps(probe_payload)}\nINSTRUMENTATION_CODE: -1\n",
            )

            args = runner.build_parser().parse_args([
                "--evidence-dir", str(ev_dir),
                "--app-apk", str(app_apk),
                "--test-apk", str(test_apk),
                "--phase", "all",
                "--stress-seconds", "60",
                "--bench-seconds", "10",
            ])

            rc = runner.run_acceptance(
                args,
                adb_factory=lambda _args: (fake_adb, {"ready_devices": 1, "redaction_hints": ["OEM_Model_X"]}),
                run_token_factory=lambda: run_tok,
                sleep_fn=lambda _s: None,
                clock_fn=lambda: 100.0,
            )
            self.assertEqual(rc, 0)

            # Verify stayon usb applied and ALWAYS restored to false.
            self.assertIn(["shell", "svc", "power", "stayon", "usb"], fake_adb.commands)
            self.assertIn(["shell", "svc", "power", "stayon", "false"], fake_adb.commands)
            self.assertEqual(fake_adb.commands[-1], ["shell", "svc", "power", "stayon", "false"])

            # Verify all artifacts written & sanitized.
            report_path = ev_dir / "w04-09-acceptance-report.json"
            probe_path = ev_dir / "w04-09-probe-result.json"
            self.assertTrue(report_path.is_file())
            self.assertTrue(probe_path.is_file())
            report_text = report_path.read_text(encoding="utf-8")
            self.assertNotIn("FAKE_SERIAL_998877", report_text)
            self.assertNotIn("OEM_Model_X", report_text)

            report = json.loads(report_text)
            self.assertTrue(report["passed"])
            self.assertTrue(report["preconditions"]["stayon_restored"])
            self.assertEqual(report["residual_process_count"], 0)
            self.assertEqual(report["sections"]["driver_truth"]["status"], "pass")
            self.assertEqual(report["sections"]["paired_bench"]["status"], "pass")
            self.assertEqual(report["sections"]["blender"]["status"], "pass")
            self.assertEqual(report["sections"]["stress_fault"]["status"], "pass")
            self.assertEqual(report["sections"]["clean_shutdown"]["status"], "pass")

            for png_name in (
                "w04-09-hud-hw.png",
                "w04-09-bench-active.png",
                "w04-09-blender-gui.png",
                "w04-09-suzanne-eevee.png",
                "w04-09-suzanne-cycles.png",
                "w04-09-hud-fallback.png",
            ):
                p = ev_dir / png_name
                self.assertTrue(p.is_file(), f"missing {png_name}")
                self.assertTrue(p.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"))

    def test_restores_stayon_false_even_when_instrumentation_times_out(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev-timeout"
            fake_adb = FakeAdb(instrument_raises=runner.Rejected("ADB_TIMEOUT"))
            args = runner.build_parser().parse_args([
                "--evidence-dir", str(ev_dir),
                "--skip-install",
            ])
            rc = runner.run_acceptance(
                args,
                adb_factory=lambda _args: (fake_adb, {"ready_devices": 1, "redaction_hints": []}),
                run_token_factory=lambda: "2" * 32,
                sleep_fn=lambda _s: None,
                clock_fn=lambda: 100.0,
            )
            self.assertEqual(rc, 2)
            self.assertIn(["shell", "svc", "power", "stayon", "usb"], fake_adb.commands)
            self.assertIn(["shell", "svc", "power", "stayon", "false"], fake_adb.commands)

    def test_fails_when_residual_processes_remain_after_run(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev-residual"
            run_tok = "3" * 32
            probe_payload = make_green_probe_payload(run_token=run_tok)
            fake_adb = FakeAdb(
                instrument_stdout=f"INSTRUMENTATION_RESULT: w04_09_result={json.dumps(probe_payload)}\n",
                ps_after="u0_a1 9999 1 0 0 /data/app/lib/arm64/libuml_vk_host.so\n",
            )
            args = runner.build_parser().parse_args([
                "--evidence-dir", str(ev_dir),
                "--skip-install",
            ])
            ticks = iter(range(100, 200, 3))
            rc = runner.run_acceptance(
                args,
                adb_factory=lambda _args: (fake_adb, {"ready_devices": 1, "redaction_hints": []}),
                run_token_factory=lambda: run_tok,
                sleep_fn=lambda _s: None,
                clock_fn=lambda: float(next(ticks)),
            )
            self.assertEqual(rc, 1)
            report = json.loads((ev_dir / "w04-09-acceptance-report.json").read_text(encoding="utf-8"))
            self.assertFalse(report["passed"])
            self.assertEqual(report["residual_process_count"], 1)
            self.assertEqual(report["sections"]["clean_shutdown"]["status"], "fail")

    def test_falls_back_to_app_private_result_file_for_single_phase(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev-fallback"
            run_tok = "4" * 32
            probe_payload = make_green_probe_payload(run_token=run_tok, phase="driver_truth")
            fake_adb = FakeAdb(
                instrument_stdout="INSTRUMENTATION_CODE: -1\n",
                fallback_json=json.dumps(probe_payload),
            )
            args = runner.build_parser().parse_args([
                "--evidence-dir", str(ev_dir),
                "--skip-install",
                "--phase", "driver_truth",
            ])
            rc = runner.run_acceptance(
                args,
                adb_factory=lambda _args: (fake_adb, {"ready_devices": 1, "redaction_hints": []}),
                run_token_factory=lambda: run_tok,
                sleep_fn=lambda _s: None,
                clock_fn=lambda: 100.0,
            )
            self.assertEqual(rc, 0)
            report = json.loads((ev_dir / "w04-09-acceptance-report.json").read_text(encoding="utf-8"))
            self.assertEqual(report["probe_result_source"], "fallback_file")
            self.assertEqual(sorted(report["sections"].keys()), ["clean_shutdown", "driver_truth"])

    def test_rejects_workbench_masquerading_as_eevee(self) -> None:
        payload = make_green_probe_payload(run_token="5" * 32)
        payload["phases"]["blender"]["software_llvmpipe_workflow"]["metrics"]["eevee_engine_used"] = "BLENDER_WORKBENCH"
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="5" * 32,
        )
        self.assertFalse(ev["passed"])
        self.assertEqual(ev["sections"]["blender"]["status"], "fail")
        self.assertIn("BLENDER_EEVEE_ENGINE_INVALID", ev["sections"]["blender"]["reason"])

    def test_four_table_separation_and_frozen_blender_artifact_spec(self) -> None:
        spec = runner.FROZEN_BLENDER_ARTIFACT_SPEC
        self.assertEqual(spec["artifact_id"], "w05-suzanne-subsurf-metallic-v1")
        self.assertFalse(spec["contains_user_privacy_data"])
        self.assertTrue(runner.validate_frozen_blender_artifact_spec(spec))

        # Tier 2 device (Vulkan 1.1.128, llvmpipe Blender fallback) -> Table A & C pass, Table B & D blocked.
        payload = make_green_probe_payload(run_token="6" * 32, hw_blender_blocked=True)
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="6" * 32,
        )
        self.assertTrue(ev["passed"])
        tables = ev["capability_tables"]
        self.assertEqual(tables["table_a_basic_vulkan_zink"]["status"], "pass")
        self.assertEqual(tables["table_b_tier1_hardware_blender"]["status"], "blocked")
        self.assertEqual(tables["table_c_software_fallback_llvmpipe"]["status"], "pass")
        self.assertFalse(tables["table_c_software_fallback_llvmpipe"]["counts_toward_table_b"])
        self.assertEqual(tables["table_d_avf_hardware_virtualization"]["status"], "blocked")
        self.assertIn("尚未证实", tables["table_b_tier1_hardware_blender"]["public_claim"])

    def test_rejects_llvmpipe_or_vulkan_11_spoofing_table_b_hardware_blender(self) -> None:
        # 1. Vulkan 1.1.128 claiming hw_blender_blocked=False (hardware_workflow) MUST FAIL Table B.
        vk11_spoof = make_green_probe_payload(run_token="7" * 32, hw_blender_blocked=False)
        vk11_spoof["phases"]["driver_truth"]["vulkaninfo"]["api_version"] = "1.1.128"
        ev_vk11 = runner.evaluate_acceptance(
            vk11_spoof,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="7" * 32,
        )
        self.assertFalse(ev_vk11["passed"])
        self.assertEqual(ev_vk11["capability_tables"]["table_b_tier1_hardware_blender"]["status"], "fail")
        self.assertIn(
            "TIER1_VK_VERSION_BELOW_1_2",
            ev_vk11["capability_tables"]["table_b_tier1_hardware_blender"]["reason"],
        )

        # 2. GL_RENDERER = "llvmpipe ..." claiming Table B hardware_workflow MUST FAIL Table B.
        llvmpipe_spoof = make_green_probe_payload(run_token="8" * 32, hw_blender_blocked=False)
        llvmpipe_spoof["phases"]["driver_truth"]["vulkaninfo"]["api_version"] = "1.3.275"
        llvmpipe_spoof["phases"]["driver_truth"]["eglinfo"]["gl_renderer"] = "llvmpipe (LLVM 19.1.7)"
        llvmpipe_spoof["phases"]["blender"]["hardware_workflow"]["metrics"]["gpu_renderer"] = "llvmpipe (LLVM 19.1.7)"
        ev_llvmpipe = runner.evaluate_acceptance(
            llvmpipe_spoof,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="8" * 32,
        )
        self.assertFalse(ev_llvmpipe["passed"])
        self.assertEqual(ev_llvmpipe["capability_tables"]["table_b_tier1_hardware_blender"]["status"], "fail")
        self.assertIn(
            "TIER1_SOFTWARE_RENDERER_REJECTED",
            ev_llvmpipe["capability_tables"]["table_b_tier1_hardware_blender"]["reason"],
        )

    def test_avf_preflight_pass_never_marks_table_d_passed_without_real_guest_boot(self) -> None:
        payload = make_green_probe_payload(run_token="9" * 32, hw_blender_blocked=True)
        payload["avf_preflight_passed"] = True
        payload["avf_guest_boot_verified"] = False
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="9" * 32,
        )
        table_d = ev["capability_tables"]["table_d_avf_hardware_virtualization"]
        self.assertEqual(table_d["status"], "blocked")
        self.assertEqual(table_d["reason"], "BLOCKED_AVF_DEVICE_REQUIRED")

    def test_table_b_requires_gl43_even_when_native_vulkan_succeeds(self) -> None:
        payload = make_green_probe_payload(run_token="a" * 32, hw_blender_blocked=False)
        payload["phases"]["driver_truth"]["vulkaninfo"]["api_version"] = "1.3.275"
        payload["phases"]["driver_truth"]["vulkaninfo"]["raw_output"] = (
            "apiVersion = 1.3.275\nmultiViewport = true\nVK_KHR_dynamic_rendering\n"
        )
        payload["phases"]["driver_truth"]["eglinfo"]["gl_version"] = "3.1 Mesa 25.0"
        payload["phases"]["driver_truth"]["glxinfo"]["gl_version"] = "3.1 Mesa 25.0"
        payload["phases"]["blender"]["probe_native_vulkan"]["hardware_succeeded"] = True
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="a" * 32,
        )
        self.assertFalse(ev["passed"])
        table_b = ev["capability_tables"]["table_b_tier1_hardware_blender"]
        self.assertEqual(table_b["status"], "fail")
        self.assertIn("TIER1_GL_VERSION_BELOW_4_3", table_b["reason"])

    def test_table_b_requires_positive_multiviewport_and_dynamic_rendering_in_vulkaninfo(self) -> None:
        payload = make_green_probe_payload(run_token="b" * 32, hw_blender_blocked=False)
        payload["phases"]["driver_truth"]["vulkaninfo"]["api_version"] = "1.3.275"
        payload["phases"]["driver_truth"]["vulkaninfo"]["raw_output"] = "apiVersion = 1.3.275\n"
        payload["phases"]["driver_truth"]["eglinfo"]["gl_version"] = "4.5 Mesa 25.0"
        payload["phases"]["driver_truth"]["glxinfo"]["gl_version"] = "4.5 Mesa 25.0"
        payload["phases"]["blender"]["probe_native_vulkan"]["hardware_succeeded"] = True
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="b" * 32,
        )
        self.assertFalse(ev["passed"])
        table_b = ev["capability_tables"]["table_b_tier1_hardware_blender"]
        self.assertEqual(table_b["status"], "fail")
        self.assertIn("TIER1_MISSING_REQUIRED_FEATURES", table_b["reason"])

    def test_table_b_passes_only_when_all_positive_gates_hold(self) -> None:
        payload = make_green_probe_payload(run_token="c" * 32, hw_blender_blocked=False)
        payload["phases"]["driver_truth"]["vulkaninfo"]["api_version"] = "1.3.275"
        payload["phases"]["driver_truth"]["vulkaninfo"]["raw_output"] = (
            "apiVersion = 1.3.275\n"
            "deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU\n"
            "multiViewport = true\n"
            "VK_KHR_dynamic_rendering : extension revision 1\n"
        )
        payload["phases"]["driver_truth"]["eglinfo"]["gl_version"] = "4.5 Mesa 25.0"
        payload["phases"]["driver_truth"]["glxinfo"]["gl_version"] = "4.5 Mesa 25.0"
        ev = runner.evaluate_acceptance(
            payload,
            {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token="c" * 32,
        )
        self.assertTrue(ev["passed"])
        table_b = ev["capability_tables"]["table_b_tier1_hardware_blender"]
        self.assertEqual(table_b["status"], "pass")
        self.assertEqual(table_b["reason"], "TABLE_B_TIER1_HARDWARE_BLENDER_OK")

    def test_table_b_rejects_zink_crash_even_after_partial_version_output(self) -> None:
        for failed_probe in ("eglinfo", "glxinfo"):
            with self.subTest(probe=failed_probe):
                payload = make_green_probe_payload(run_token="d" * 32, hw_blender_blocked=False)
                driver = payload["phases"]["driver_truth"]
                driver["vulkaninfo"].update(
                    api_version="1.4.295",
                    raw_output="multiViewport = true\nVK_KHR_dynamic_rendering : extension revision 1\n",
                )
                for probe in ("eglinfo", "glxinfo"):
                    driver[probe]["gl_version"] = "4.5 Mesa 25.0.7"
                driver[failed_probe]["exit_code"] = 139
                ev = runner.evaluate_acceptance(
                    payload,
                    {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
                    [],
                    expected_run_token="d" * 32,
                )
                self.assertEqual(ev["capability_tables"]["table_a_basic_vulkan_zink"]["status"], "pass")
                b = ev["capability_tables"]["table_b_tier1_hardware_blender"]
                self.assertEqual(b["status"], "fail")
                self.assertIn("TIER1_ZINK_PROBE_FAILED", b["reason"])


if __name__ == "__main__":
    unittest.main()
