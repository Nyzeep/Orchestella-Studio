"""Self-tests for the G-08 GUI desktop acceptance probes.

All device interaction runs over socketpair-backed fakes (fake guest agent,
fake guest console, fake adb), aligned with the existing device-validation
self-test pattern: parsing/aggregation seams, verdict matrices, channel
protocol behavior and the no-device fail-fast path. No real adb, device or
guest is involved.
"""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest import mock

sys.dont_write_bytecode = True
_THIS_DIR = os.path.dirname(os.path.abspath(__file__))
if _THIS_DIR not in sys.path:
    sys.path.insert(0, _THIS_DIR)

import gui_desktop_acceptance as g08


TOKEN = "a" * 64
INSTANCE = "0f1e2d3c-4b5a-6978-8796-aabbccddeeff"
SERIAL = "qa-device-1"


def socketpair():
    client, server = socket.socketpair()
    client.settimeout(2.0)
    server.settimeout(2.0)
    return client, server


class FakeAdb:
    """Canned adb responses; dispatch by command label like the real Adb.run."""

    def __init__(self, adb, serial, *, logcat_qemu="", logcat_source="",
                 package_present=True, native_dir="/data/app/~~x/pkg-y/lib/arm64",
                 native_listing="libdroidlayer_qemu.so libgvproxy.so libvirglrenderer.so",
                 devices_output="List of devices attached\n" + SERIAL + "\tdevice product:x model:y\n"):
        self.adb, self.serial = adb, serial
        self.logcat_qemu = logcat_qemu
        self.logcat_source = logcat_source
        self.package_present = package_present
        self.native_dir = native_dir
        self.native_listing = native_listing
        self.devices_output = devices_output
        self.history = []
        self.commands = []
        self.forwards = []

    def run(self, label, argv, *, timeout_seconds=None, check=True):
        self.history.append(label)
        self.commands.append((label, list(argv)))
        if label == "discover":
            return self.devices_output
        if label == "package-path":
            return "package:/data/app/x/base.apk\n" if self.package_present else ""
        if label == "logcat-OrchestellaQemu":
            return self.logcat_qemu
        if label == "logcat-AudioSource":
            return self.logcat_source
        if label == "native-library-dir":
            return "  nativeLibraryDir=" + self.native_dir + "\n"
        if label == "native-lib-listing":
            return self.native_listing
        if label == "forward":
            self.forwards.append(argv[-1])
            return "34567"
        if label == "remove-forward":
            return ""
        raise AssertionError("unexpected adb command: " + label)

    def discover(self):
        return self.run("discover", ["devices", "-l"])

    def package_path(self, package):
        return self.run("package-path", ["shell", "pm", "path", package], check=False)

    def logcat(self, tag):
        return self.run("logcat-" + tag, ["logcat", "-d", "-s", tag + ":I"])

    def forward(self, target):
        return int(self.run("forward", ["forward", "tcp:0", "localabstract:" + target]))

    def remove_forward(self, port):
        return self.run("remove-forward", ["forward", "--remove", "tcp:" + str(port)], check=False)

    def native_library_dir(self, package):
        return self.run("native-library-dir", ["shell", "dumpsys", "package", package], check=False)


class FakeAgent:
    """Fake guest bridge agent: HELLO/FEATURES over one socketpair end."""

    def __init__(self, server, status_payloads):
        self.server = server
        self.status_payloads = list(status_payloads)
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.thread.start()

    def reply(self, text):
        self.server.sendall((text + "\n").encode("ascii"))

    def loop(self):
        buffer = b""
        while True:
            try:
                data = self.server.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                return
            if not data:
                return
            buffer += data
            while b"\n" in buffer:
                line, buffer = buffer.split(b"\n", 1)
                text = line.decode("ascii", "replace").strip()
                if text.startswith("ORCHESTELLA/HELLO"):
                    self.reply("ORCHESTELLA/READY 1")
                elif text.startswith("ORCHESTELLA/FEATURES 1 INSTALL"):
                    self.reply("ORCHESTELLA/OK features " +
                               json.dumps({"state": "installing"}))
                elif text.startswith("ORCHESTELLA/FEATURES 1 START"):
                    self.reply("ORCHESTELLA/OK features " +
                               json.dumps({"state": "starting"}))
                elif text.startswith("ORCHESTELLA/FEATURES 1 STATUS"):
                    if self.status_payloads:
                        self.reply("ORCHESTELLA/OK features " +
                                   json.dumps(self.status_payloads.pop(0)))
                    else:
                        self.reply("ORCHESTELLA/ERROR features-unavailable")


class SilentAgent(FakeAgent):
    """Answers HELLO only; every FEATURES request gets the fixed ERROR line."""

    def loop(self):
        buffer = b""
        while True:
            try:
                data = self.server.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                return
            if not data:
                return
            buffer += data
            while b"\n" in buffer:
                line, buffer = buffer.split(b"\n", 1)
                text = line.decode("ascii", "replace").strip()
                if text.startswith("ORCHESTELLA/HELLO"):
                    self.reply("ORCHESTELLA/READY 1")
                elif text.startswith("ORCHESTELLA/FEATURES"):
                    self.reply("ORCHESTELLA/ERROR features-unavailable")


class FakeShell:
    """Fake guest console: answers marker probes with canned blocks."""

    def __init__(self, server, blocks):
        self.server = server
        self.blocks = blocks  # nonce -> canned marker block
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.thread.start()

    def loop(self):
        buffer = ""
        while True:
            try:
                data = self.server.recv(8192)
            except socket.timeout:
                continue
            except OSError:
                return
            if not data:
                return
            buffer += data.decode("utf-8", "replace")
            for nonce, block in self.blocks.items():
                if nonce in buffer:
                    buffer = ""
                    self.server.sendall(block.encode("utf-8"))
                    break


class PairRegistry:
    """Patches g08.socket_factory_for: each connect pops the next scripted pair."""

    def __init__(self):
        self.pairs = {}  # abstract name -> [client sockets in connect order]

    def add_pair(self, name):
        client, server = socketpair()
        self.pairs.setdefault(name, []).append(client)
        return server

    def factory_for(self, adb, name):
        queue = self.pairs.get(name, [])
        if not queue:
            return None, None
        def factory():
            connection = queue.pop(0)
            connection.settimeout(2.0)
            return connection
        return factory, 0


def awaiting_payload(state="awaiting-frame"):
    return {"version": 1, "profile": "desktop-labwc", "state": state, "installed": True,
            "reason": "none", "phase": "host-frame-confirmation", "generation": "ab" * 16,
            "capture": "verified", "protocols": "verified", "renderer": "pixman",
            "transport": "cpu-copy-rfb", "capture_generation": "ab" * 16,
            "capture_width": 1080, "capture_height": 2400,
            "input": {"keyboard": True, "unicodeText": False, "pointer": True},
            "secret_field": "must-not-appear"}


GPU_LOG = ("I OrchestellaQemu: gpu-acceleration state=ACTIVE reason=NONE code=0 "
           "device=virtio-gpu-gl-device quotaMb=1024 robustness=true\n"
           "I OrchestellaQemu: Launching QEMU process with sanitized arguments\n"
           "I OrchestellaQemu: audio-relay consumer-attached replaced=false\n"
           "I OrchestellaQemu: audio-relay transport-ready attempt=1\n")
SOURCE_LOG = "I AudioSource: audio-probe phase=PRIMARY_ACTIVE primary-source-active\n"


def base_args(**overrides):
    namespace = SimpleNamespace(
        device_alias="bench-a",
        adb="/fake/adb",
        serial=SERIAL,
        instance_id=INSTANCE,
        bridge_token=TOKEN,
        sections="all",
        fail_fast=False,
        skip_install=False,
        skip_start=False,
        gpu_enabled=True,
        gpu_benchmark=False,
        pcm_probe=False,
        deadline=600,
        install_deadline=120,
        start_deadline=60,
        confirm_window=5,
        confirm_poll_interval=0.05,
        hello_timeout=2.0,
        walkcheck=None,
        output_root=None,
        output=None,
    )
    for key, value in overrides.items():
        setattr(namespace, key, value)
    return namespace


class ValidationTest(unittest.TestCase):
    def test_alias_rejects_bad_shapes(self):
        for value in ("A-upper", "9start", "x", "ok-alias-" + "z" * 60, None, ""):
            with self.assertRaises(g08.Rejected):
                g08.alias(value)
        self.assertEqual("bench-a", g08.alias("bench-a"))

    def test_serial_and_instance_and_token(self):
        self.assertEqual(SERIAL, g08.serial_value(SERIAL))
        with self.assertRaises(g08.Rejected):
            g08.serial_value("bad serial!")
        self.assertEqual(INSTANCE, g08.instance_value(INSTANCE))
        with self.assertRaises(g08.Rejected):
            g08.instance_value("not-a-uuid")
        self.assertEqual(TOKEN, g08.token_value(TOKEN))
        with self.assertRaises(g08.Rejected):
            g08.token_value("short")

    def test_output_path_rules(self):
        with tempfile.TemporaryDirectory() as root:
            good = g08.output_path(root, "evidence/g08.json")
            self.assertTrue(str(good).replace("\\", "/").endswith("evidence/g08.json"))
            for relative in ("g08.txt", "../escape.json", "a//b.json", "g08.yaml"):
                with self.assertRaises(g08.Rejected):
                    g08.output_path(root, relative)
            # yaml allowed when the extension set says so (walkcheck output).
            g08.output_path(root, "walk.yaml", extensions=(".yaml",))


class ParseGpuLinesTest(unittest.TestCase):
    def test_parses_structured_lines(self):
        lines = g08.parse_gpu_lines(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK reason=NATIVE_UNAVAILABLE "
            "code=0 device=virtio-gpu-device quotaMb=1024 robustness=false\n"
            "I OrchestellaQemu: unrelated\n")
        self.assertEqual(1, len(lines))
        self.assertEqual("FALLBACK", lines[0]["state"])
        self.assertEqual("NATIVE_UNAVAILABLE", lines[0]["reason"])
        self.assertFalse(lines[0]["robustness"])

    def test_parses_qemu_device_model_unsupported_line(self):
        # DW-01 reason literal pinned by VirglGpuLifecycleTest; the probe regex
        # must carry the full structured shape for the packaged-binary downgrade.
        lines = g08.parse_gpu_lines(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK "
            "reason=QEMU_DEVICE_MODEL_UNSUPPORTED "
            "code=0 device=virtio-gpu-device quotaMb=1024 robustness=false\n"
            "I OrchestellaQemu: unrelated\n")
        self.assertEqual(1, len(lines))
        self.assertEqual("FALLBACK", lines[0]["state"])
        self.assertEqual("QEMU_DEVICE_MODEL_UNSUPPORTED", lines[0]["reason"])
        self.assertEqual(0, lines[0]["code"])
        self.assertEqual("virtio-gpu-device", lines[0]["device"])
        self.assertEqual(1024, lines[0]["quota_mb"])
        self.assertFalse(lines[0]["robustness"])

    def test_launch_observed(self):
        self.assertTrue(g08.launch_observed("x Launching QEMU process with sanitized arguments\n"))
        self.assertFalse(g08.launch_observed("nothing\n"))

    def test_structured_log_format_matches_production_shape(self):
        # The production line shape comes from GpuAccelerationStatus.structuredLogLine().
        parsed = g08.parse_gpu_lines(
            "gpu-acceleration state=ACTIVE reason=NONE code=0 device=virtio-gpu-gl-device "
            "quotaMb=1024 robustness=true")
        self.assertEqual(1, len(parsed))
        self.assertEqual("virtio-gpu-gl-device", parsed[0]["device"])


class ParseAudioEventsTest(unittest.TestCase):
    def test_relay_and_probe_events(self):
        events = g08.parse_audio_events(
            "I OrchestellaQemu: audio-relay consumer-attached replaced=false\n"
            "I OrchestellaQemu: audio-relay transport-ready attempt=2\n"
            "I AudioSource: audio-probe phase=BACKOFF attempt=3/5\n"
            "I OrchestellaQemu: audio-relay garbage\n")
        kinds = [(event["source"], event["event"]) for event in events]
        self.assertEqual([("audio-relay", "consumer-attached"), ("audio-relay", "transport-ready"),
                          ("audio-probe", "backoff")], kinds)


class ControlChannelTest(unittest.TestCase):
    def test_hello_and_feature_roundtrip(self):
        client, server = socketpair()
        FakeAgent(server, [{"state": "ready"}])
        control = g08.ControlChannel(lambda: client, reply_timeout=2.0)
        control.connect(control.clock() + 2)
        hello = control.hello(TOKEN, control.clock() + 2)
        self.assertTrue(hello["drivable"], hello)
        payload = control.feature("STATUS", "desktop-labwc", control.clock() + 2)
        self.assertEqual("ready", payload["state"])
        control.close()

    def test_hello_timeout_reports_occupied(self):
        client, _ = socketpair()  # silent peer models the app-owned chardev client
        control = g08.ControlChannel(lambda: client, reply_timeout=0.2)
        control.connect(control.clock() + 1)
        hello = control.hello(TOKEN, control.clock() + 1)
        self.assertFalse(hello["drivable"])
        self.assertEqual("control-reply-timeout", hello["reason"])

    def test_error_response_maps_to_fixed_reason(self):
        client, server = socketpair()
        SilentAgent(server, [])
        control = g08.ControlChannel(lambda: client, reply_timeout=2.0)
        control.connect(control.clock() + 2)
        self.assertTrue(control.hello(TOKEN, control.clock() + 2)["drivable"])
        with self.assertRaises(g08.ChannelError) as caught:
            control.feature("STATUS", "desktop-labwc", control.clock() + 2)
        self.assertEqual("control-rejected-features-unavailable", caught.exception.reason)
        control.close()


class TerminalProbeTest(unittest.TestCase):
    COMPOSITOR_BLOCK = (
        "\nQA_BEGIN_G08COMPOSITOR\n"
        "QA_CHECK_labwc_running=0\n"
        "QA_CHECK_pulseaudio_installed=1\n"
        "QA_EVIDENCE guest_uid=10123\n"
        "QA_EVIDENCE pulseaudio_status=\n"
        "QA_END_G08COMPOSITOR=1\n")

    def test_probe_parses_checks_and_evidence(self):
        client, server = socketpair()
        FakeShell(server, {"G08COMPOSITOR": self.COMPOSITOR_BLOCK})
        probe = g08.TerminalProbe(lambda: client, settle_seconds=0.05)
        probe.connect(probe.clock() + 2)
        probe.settle()
        command, names = g08.compose_compositor_probe()
        self.assertIn("qc labwc_running", command)
        self.assertIn("pulseaudio_installed", [name for name, _ in names])
        result = probe.run(command, "G08COMPOSITOR", probe.clock() + 5)
        self.assertEqual(1, result["code"])
        self.assertEqual("0", result["checks"]["labwc_running"])
        self.assertEqual("1", result["checks"]["pulseaudio_installed"])
        self.assertIn("guest_uid=10123", result["evidence"])
        probe.close()

    def test_probe_timeout_raises(self):
        client, _ = socketpair()
        probe = g08.TerminalProbe(lambda: client, settle_seconds=0.05)
        probe.connect(probe.clock() + 2)
        probe.settle()
        with self.assertRaises(g08.ChannelError) as caught:
            probe.run("true", "G08COMPOSITOR", probe.clock() + 0.3)
        self.assertEqual("terminal-reply-timeout", caught.exception.reason)
        probe.close()

    def test_display_probe_extracts_rfb_bytes(self):
        client, server = socketpair()
        block = ("\nQA_BEGIN_G08DISPLAY\n"
                 "QA_EVIDENCE RFB_BYTES 4242\n"
                 "QA_END_G08DISPLAY=0\n")
        FakeShell(server, {"G08DISPLAY": block})
        probe = g08.TerminalProbe(lambda: client, settle_seconds=0.05)
        probe.connect(probe.clock() + 2)
        probe.settle()
        result = g08.run_display_probe(probe, probe.clock() + 5)
        self.assertEqual(4242, result["rfb_bytes"])
        probe.close()


class ConsumerPcmTest(unittest.TestCase):
    def test_counts_bytes_until_eof(self):
        client, server = socketpair()
        server.sendall(b"\x01" * 1000)
        server.close()
        counts = g08.count_consumer_pcm(lambda: client, 2.0)
        self.assertEqual(1000, counts["pcm_bytes"])
        self.assertEqual(1000, counts["nonzero_bytes"])
        self.assertTrue(counts["transport_ended"])

    def test_counts_bytes_until_window(self):
        client, server = socketpair()
        server.sendall(b"\x02" * 10)
        counts = g08.count_consumer_pcm(lambda: client, 0.3)
        self.assertEqual(10, counts["pcm_bytes"])
        self.assertEqual(10, counts["nonzero_bytes"])
        self.assertFalse(counts["transport_ended"])
        client.close()
        server.close()

    def test_audio_socket_resolution_and_override(self):
        events = g08.parse_audio_events(
            "I OrchestellaQemu: audio-relay consumer-listening socket=orchestella-audio-998877665544-othergen\n"
            "I OrchestellaQemu: audio-relay consumer-listening socket=orchestella-audio-0f1e2d3c4b5a-gen77\n"
        )
        self.assertEqual(
            "orchestella-audio-0f1e2d3c4b5a-gen77",
            g08.resolve_audio_socket(base_args(), events),
        )
        self.assertEqual(
            "orchestella-audio-0f1e2d3c4b5a",
            g08.resolve_audio_socket(base_args(), []),
        )
        self.assertEqual(
            "droidlayer-audio",
            g08.resolve_audio_socket(base_args(audio_socket="droidlayer-audio"), events),
        )
        with self.assertRaises(g08.Rejected):
            g08.audio_socket_value("bad;socket!")

    def test_pcm_probe_uses_resolved_per_instance_socket(self):
        registry = PairRegistry()
        sock_name = "orchestella-audio-0f1e2d3c4b5a-gen77"
        server = registry.add_pair(sock_name)
        server.sendall(b"\x00\x00\x11\x22\x33\x44")
        server.close()
        adb = FakeAdb(
            "/fake/adb",
            SERIAL,
            logcat_qemu=(
                "I OrchestellaQemu: audio-relay consumer-listening socket=" + sock_name + "\n"
                "I OrchestellaQemu: audio-relay transport-ready attempt=1\n"
            ),
        )
        sections = {}
        with mock.patch.object(g08, "socket_factory_for", lambda a, name: registry.factory_for(a, name)):
            g08.run_audio_section(base_args(pcm_probe=True), adb, sections)
        audio = sections["audio"]
        self.assertEqual("pass", audio["status"])
        self.assertEqual(sock_name, audio["consumer_socket"])
        self.assertEqual(sock_name, audio["pcm"]["socket"])
        self.assertEqual(6, audio["pcm"]["pcm_bytes"])
        self.assertEqual(4, audio["pcm"]["nonzero_bytes"])


class AudioVerdictTest(unittest.TestCase):
    def test_verdict_matrix(self):
        cases = [
            ({"pcm": {"status": "pass"}}, "pass", "PCM_BYTES_COUNTED"),
            ({"guest_ready_observed": True, "host_listener_observed": True}, "pass",
             "AUDIO_RELAY_READY_WITHOUT_PCM_PROBE"),
            ({"relay_failed_observed": True}, "fail", "AUDIO_RELAY_FAILED_EVENTS_OBSERVED"),
            ({"probe_events": [{"event": "backoff"}]}, "blocked",
             "AUDIO_LOOP_PROBING_WITHOUT_READY"),
            ({}, "blocked", "AUDIO_EVENTS_NOT_IN_LOG_BUFFER"),
        ]
        for audio, status, reason in cases:
            self.assertEqual((status, reason), g08.audio_verdict(audio), audio)


class GpuLogcatTest(unittest.TestCase):
    def test_active_passes_with_flag(self):
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=GPU_LOG)
        result, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual("pass", verdict["status"], verdict)
        self.assertEqual("GPU_ACTIVE", verdict["reason"])
        self.assertTrue(result["native_packaged"])
        self.assertTrue(result["launch_seen"])

    def test_fallback_records_reason(self):
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK reason=INIT_FAILED "
            "code=-1 device=virtio-gpu-device quotaMb=700 robustness=false\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual("fail", verdict["status"])
        self.assertEqual("GPU_FALLBACK_INIT_FAILED", verdict["reason"])

    def test_native_unavailable_reason_surfaced(self):
        # Real 3D/VirGL gate: a genuine native-package fallback stays a failure.
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK reason=NATIVE_UNAVAILABLE "
            "code=0 device=virtio-gpu-device quotaMb=1024 robustness=false\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("fail", "GPU_FALLBACK_NATIVE_UNAVAILABLE"),
                         (verdict["status"], verdict["reason"]))

    def test_qemu_model_unsupported_fallback_is_expected_2d_pass(self):
        # DW-01: the packaged QEMU binary deterministically lacks the gl device
        # model, so this FALLBACK is the expected 2D downgrade and must not be
        # reported as a fail. It records honest 2D acceptance, no 3D claim.
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK "
            "reason=QEMU_DEVICE_MODEL_UNSUPPORTED "
            "code=0 device=virtio-gpu-device quotaMb=1024 robustness=false\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("pass", "GPU_EXPECTED_2D_FALLBACK"),
                         (verdict["status"], verdict["reason"]))

    def test_qemu_model_unsupported_device_mismatch_still_fails(self):
        # Even the expected 2D downgrade must not mask a device/state mismatch:
        # a FALLBACK line claiming the gl device is not an honest 2D downgrade.
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK "
            "reason=QEMU_DEVICE_MODEL_UNSUPPORTED "
            "code=0 device=virtio-gpu-gl-device quotaMb=1024 robustness=false\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("fail", "GPU_DEVICE_ARG_MISMATCH"),
                         (verdict["status"], verdict["reason"]))

    def test_device_arg_mismatch_fails(self):
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=ACTIVE reason=NONE code=0 "
            "device=virtio-gpu-device quotaMb=1024 robustness=true\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("fail", "GPU_DEVICE_ARG_MISMATCH"),
                         (verdict["status"], verdict["reason"]))

    def test_disabled_with_flag_fails(self):
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=(
            "I OrchestellaQemu: gpu-acceleration state=DISABLED reason=NONE code=0 "
            "device=virtio-gpu-device quotaMb=0 robustness=false\n"))
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("fail", "GPU_DISABLED_WITH_FLAG"),
                         (verdict["status"], verdict["reason"]))

    def test_missing_line_with_launch_fails(self):
        adb = FakeAdb("/fake/adb", SERIAL,
                      logcat_qemu="I OrchestellaQemu: Launching QEMU process with sanitized arguments\n")
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("fail", "GPU_LOG_LINE_MISSING"), (verdict["status"], verdict["reason"]))

    def test_empty_buffer_blocks(self):
        adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu="")
        _, verdict = g08.check_gpu_logcat(adb, gpu_enabled=True)
        self.assertEqual(("blocked", "QEMU_LAUNCH_NOT_IN_LOG_BUFFER"),
                         (verdict["status"], verdict["reason"]))


class StatusEvidenceTest(unittest.TestCase):
    def test_allow_list_projection(self):
        evidence = g08.status_evidence(awaiting_payload())
        self.assertNotIn("secret_field", evidence)
        self.assertEqual("awaiting-frame", evidence["state"])
        self.assertEqual("ab" * 16, evidence["generation"])


class WalkcheckTest(unittest.TestCase):
    def test_yaml_contains_all_items_and_gap(self):
        text = g08.walkcheck_yaml("bench-a", "instance-0f1e2d3c")
        for item in g08.WALKCHECK_ITEMS:
            self.assertIn("  - id: " + item["id"], text)
        self.assertIn("pointer-capture", text)
        self.assertIn("dual-mode-navigation", text)
        self.assertIn("pulseaudio-installed", text)
        # DW-04: pulseaudio ships in PACKAGES; the checklist no longer carries
        # the outdated known-gap framing.
        self.assertNotIn("known-gap", text)
        self.assertIn("result: ", text)
        self.assertIn("device_alias: bench-a", text)
        self.assertNotIn(SERIAL, text)
        self.assertNotIn(TOKEN, text)


class CompositorProbeCompositionTest(unittest.TestCase):
    """DW-03 manager split inside the fixed compositor probe command."""

    def test_user_manager_units_vs_system_units(self):
        command, names = g08.compose_compositor_probe()
        names = [name for name, _ in names]
        # compositor/wayvnc: persistent guest user manager (linger), probed with
        # the profilectl user_systemctl environment shape.
        self.assertIn("unit_compositor", names)
        self.assertIn("unit_wayvnc", names)
        self.assertIn('runuser --user "$QA_USER" -- env XDG_RUNTIME_DIR="/run/user/$U"', command)
        self.assertIn('DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$U/bus"', command)
        self.assertIn("systemctl --user is-active --quiet " + g08.UNITS[0], command)
        self.assertIn("systemctl --user is-active --quiet " + g08.UNITS[1], command)
        # The relays stay on the system manager: plain systemctl, no --user.
        self.assertIn("qc unit_display_relay 'systemctl is-active --quiet "
                      + g08.UNITS[2] + "'", command)
        self.assertIn("if systemctl is-active --quiet " + g08.UNITS[3], command)
        self.assertNotIn("systemctl --user is-active --quiet " + g08.UNITS[2], command)
        self.assertNotIn("systemctl --user is-active --quiet " + g08.UNITS[3], command)
        # The audio relay systemctl show evidence stays on the system manager too.
        self.assertIn("systemctl show -p SubState --value " + g08.UNITS[3], command)
        self.assertIn("systemctl show -p NRestarts --value " + g08.UNITS[3], command)

    @unittest.skipUnless(os.name == "posix", "requires a POSIX guest shell fixture")
    def test_guest_child_shell_inherits_uid_and_targets_the_user_bus(self):
        command, _ = g08.compose_compositor_probe()
        with tempfile.TemporaryDirectory() as directory:
            for name, script in {
                "cat": (
                    'if [ "$1" = /etc/orchestella/instance-user ]; then echo testdesk; '
                    'else /bin/cat "$@"; fi'
                ),
                "id": 'test "$3" = testdesk && echo 10123',
                "runuser": (
                    'test "$1 $2 $3 $4" = "--user testdesk -- env" && '
                    'test "$5" = "XDG_RUNTIME_DIR=/run/user/10123" && '
                    'test "$6" = "DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/10123/bus" && '
                    'test "$7 $8" = "systemctl --user"'
                ),
            }.items():
                path = Path(directory) / name
                path.write_text("#!/bin/sh\n" + script + "\n", encoding="utf-8")
                path.chmod(0o700)
            env = {**os.environ, "PATH": directory + os.pathsep + os.environ["PATH"]}
            env.pop("U", None)
            env.pop("QA_USER", None)
            result = subprocess.run(["sh", "-c", command], capture_output=True,
                                    text=True, timeout=10, env=env)
        self.assertIn("QA_CHECK_unit_compositor=0", result.stdout)
        self.assertIn("QA_CHECK_unit_wayvnc=0", result.stdout)


class MissingChecklistTest(unittest.TestCase):
    def test_note_missing_deduplicates(self):
        g08.MISSING.clear()
        g08.note_missing("x", "REASON", "do this")
        g08.note_missing("x", "REASON", "do this")
        self.assertEqual(1, len(g08.MISSING))
        g08.MISSING.clear()

    def test_pulseaudio_probe_composition(self):
        # DW-04: the package ships, so the check is a regular expectation
        # (missing = probe failure + missing item, never a known gap).
        command, names = g08.compose_compositor_probe()
        names = [name for name, _ in names]
        self.assertIn("pulseaudio_installed", names)
        self.assertIn("dpkg-query", command)
        self.assertIn("pulseaudio", command)
        self.assertIn("wayland_socket", names)
        self.assertNotIn("unit_audio_relay_active", names)
        self.assertNotIn("audio_chardev", names)


class FailFastTest(unittest.TestCase):
    def test_no_adb_binary_fails_fast_with_missing_list(self):
        g08.MISSING.clear()
        with tempfile.TemporaryDirectory() as root:
            args = base_args(adb="C:/definitely/missing/adb.exe",
                             output_root=root, output="evidence/no-device.json")
            code = g08.check(args)
            self.assertEqual(2, code)
            self.assertEqual("adb-device", g08.MISSING[0]["id"])
            path = g08.output_path(root, "evidence/no-device.json")
            document = json.loads(path.read_text(encoding="utf-8"))
            self.assertFalse(document["passed"])
            self.assertFalse(document["preconditions"]["device_ready"])
            raw = path.read_text(encoding="utf-8")
            self.assertNotIn(TOKEN, raw)
            self.assertNotIn(SERIAL, raw)
        g08.MISSING.clear()

    def test_main_rejects_nonexistent_adb(self):
        g08.MISSING.clear()
        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check", "--adb", "C:/definitely/missing/adb.exe",
                "--serial", SERIAL, "--device-alias", "bench-a",
                "--instance-id", INSTANCE, "--bridge-token", TOKEN,
                "--output-root", root, "--output", "g08.json"])
            self.assertEqual(2, code)
        g08.MISSING.clear()

    def test_emit_walkcheck_writes_yaml(self):
        with tempfile.TemporaryDirectory() as root:
            code = g08.main(["emit-walkcheck", "--device-alias", "bench-a",
                             "--output-root", root, "--output", "walk.yaml",
                             "--instance-id", INSTANCE])
            self.assertEqual(0, code)
            text = (g08.output_path(root, "walk.yaml", extensions=(".yaml",))
                    .read_text(encoding="utf-8"))
            self.assertIn("pulseaudio-installed", text)


class EndToEndDriveTest(unittest.TestCase):
    """Full check() round-trip over socketpair fakes with a scripted guest."""

    def setUp(self):
        g08.MISSING.clear()
        self.registry = PairRegistry()
        self.adb = FakeAdb("/fake/adb", SERIAL, logcat_qemu=GPU_LOG, logcat_source=SOURCE_LOG)
        self.patcher = mock.patch.object(g08, "Adb", lambda adb, serial: self.adb)
        self.patcher.start()
        self.factory_patcher = mock.patch.object(
            g08, "socket_factory_for",
            lambda adb, name: self.registry.factory_for(adb, name))
        self.factory_patcher.start()
        self.sockets = []

    def tearDown(self):
        self.patcher.stop()
        self.factory_patcher.stop()
        for sock in self.sockets:
            try:
                sock.close()
            except OSError:
                pass
        g08.MISSING.clear()

    def add_control(self, status_payloads):
        server = self.registry.add_pair("droidlayer-control-" + INSTANCE)
        self.sockets.append(server)
        FakeAgent(server, status_payloads)

    def add_terminal(self, blocks):
        server = self.registry.add_pair("droidlayer-terminal-" + INSTANCE)
        self.sockets.append(server)
        FakeShell(server, blocks)

    def test_full_drive_run_with_missing_pulseaudio_package(self):
        # DW-04: pulseaudio ships in desktop-labwc PACKAGES, so a missing guest
        # package is a regular expectation failure (missing item), not a gap.
        compositor_checks = (
            "labwc_running", "labwc_identity", "display_marker", "wayland_socket",
            "wayvnc_socket", "unit_compositor", "unit_wayvnc", "unit_display_relay")
        compositor = (
            "\nQA_BEGIN_G08COMPOSITOR\n"
            + "".join("QA_CHECK_%s=0\n" % name for name in compositor_checks)
            + "QA_CHECK_pulseaudio_installed=1\n"
            "QA_EVIDENCE guest_uid=10123\n"
            "QA_EVIDENCE wayland_display=wayland-0\n"
            "QA_EVIDENCE audio_relay_substate=running\n"
            "QA_EVIDENCE audio_relay_nrestarts=9\n"
            "QA_EVIDENCE pulseaudio_status=\n"
            "QA_END_G08COMPOSITOR=1\n")
        display = ("\nQA_BEGIN_G08DISPLAY\n"
                   "QA_EVIDENCE RFB_BYTES 4242\n"
                   "QA_END_G08DISPLAY=0\n")
        # One control connection carries the whole session: STATUS planned ->
        # INSTALL -> installed -> START -> awaiting-frame, five display samples,
        # and the capture STATUS before the operator round.
        self.add_control([
            {"version": 1, "state": "planned", "installed": False, "phase": "none",
             "reason": "none"},
            dict(awaiting_payload(), state="installed", phase="installed"),
            awaiting_payload("awaiting-frame"),
        ] + [awaiting_payload("awaiting-frame") for _ in range(6)])
        # Reconnect pair after the presentation round: the app confirmed ready.
        self.add_control([awaiting_payload("ready")])
        # Two console pairs: compositor probe, then the wayvnc RFB probe.
        self.add_terminal({"G08COMPOSITOR": compositor, "G08DISPLAY": display})
        self.add_terminal({"G08COMPOSITOR": compositor, "G08DISPLAY": display})
        with tempfile.TemporaryDirectory() as root:
            args = base_args(output_root=root, output="evidence/run.json")
            code = g08.check(args)
            path = g08.output_path(root, "evidence/run.json")
            document = json.loads(path.read_text(encoding="utf-8"))
            self.assertEqual(1, code)  # compositor failed on the missing pulseaudio package
            self.assertEqual("fail", document["sections"]["compositor"]["status"])
            self.assertEqual("pass", document["sections"]["profile"]["status"])
            self.assertEqual("PROFILE_awaiting-frame", document["sections"]["profile"]["reason"])
            self.assertEqual("pass", document["sections"]["display"]["status"])
            self.assertEqual("first-frame-confirmed",
                             document["sections"]["capture"]["presentation_gate"])
            self.assertEqual("pass", document["sections"]["audio"]["status"])
            self.assertEqual("pass", document["sections"]["gpu"]["status"])
            self.assertEqual(["pulseaudio_installed"],
                             document["sections"]["compositor"]["failed_checks"])
            gap_items = [item for item in document["missing"]
                         if item["id"] == "pulseaudio-installed"]
            self.assertEqual(1, len(gap_items))
            self.assertEqual("PULSEAUDIO_NOT_INSTALLED_IN_GUEST", gap_items[0]["reason"])
            self.assertIn("apt-get install pulseaudio", gap_items[0]["remediation"])
            raw = path.read_text(encoding="utf-8")
            self.assertNotIn(TOKEN, raw)
            self.assertNotIn(SERIAL, raw)
            self.assertNotIn("must-not-appear", raw)
            self.assertIn("device_alias", raw)
        self.assertTrue(any(label.startswith("remove-forward") for label in self.adb.history))

    def test_full_drive_run_passes_video_when_audio_runtime_is_inactive(self):
        # DW-04 regression: with pulseaudio installed the compositor probe is a
        # plain expectation and the whole drive can exit 0 (no missing items).
        compositor_checks = (
            "labwc_running", "labwc_identity", "display_marker", "wayland_socket",
            "wayvnc_socket", "unit_compositor", "unit_wayvnc", "unit_display_relay",
            "pulseaudio_installed")
        compositor = (
            "\nQA_BEGIN_G08COMPOSITOR\n"
            + "".join("QA_CHECK_%s=0\n" % name for name in compositor_checks)
            + "QA_EVIDENCE guest_uid=10123\n"
            "QA_EVIDENCE wayland_display=wayland-0\n"
            "QA_EVIDENCE audio_relay_substate=dead\n"
            "QA_EVIDENCE audio_relay_nrestarts=0\n"
            "QA_EVIDENCE audio_relay_active=no\n"
            "QA_EVIDENCE audio_chardev=absent\n"
            "QA_EVIDENCE pulseaudio_status=install ok installed\n"
            "QA_END_G08COMPOSITOR=0\n")
        display = ("\nQA_BEGIN_G08DISPLAY\n"
                   "QA_EVIDENCE RFB_BYTES 4242\n"
                   "QA_END_G08DISPLAY=0\n")
        self.add_control([
            {"version": 1, "state": "planned", "installed": False, "phase": "none",
             "reason": "none"},
            dict(awaiting_payload(), state="installed", phase="installed"),
            awaiting_payload("awaiting-frame"),
        ] + [awaiting_payload("awaiting-frame") for _ in range(6)])
        self.add_control([awaiting_payload("ready")])
        self.add_terminal({"G08COMPOSITOR": compositor, "G08DISPLAY": display})
        self.add_terminal({"G08COMPOSITOR": compositor, "G08DISPLAY": display})
        with tempfile.TemporaryDirectory() as root:
            args = base_args(output_root=root, output="evidence/run.json")
            code = g08.check(args)
            document = json.loads(g08.output_path(root, "evidence/run.json")
                                  .read_text(encoding="utf-8"))
            self.assertEqual(0, code)
            self.assertTrue(document["passed"])
            self.assertEqual("pass", document["sections"]["compositor"]["status"])
            self.assertEqual("COMPOSITOR_PROBE_OK", document["sections"]["compositor"]["reason"])
            self.assertEqual([], document["sections"]["compositor"]["failed_checks"])
            self.assertEqual("no", document["sections"]["compositor"]["evidence"]["audio_relay_active"])
            self.assertEqual("absent", document["sections"]["compositor"]["evidence"]["audio_chardev"])
            self.assertEqual([], [item for item in document["missing"]
                                  if item["id"].startswith("pulseaudio")])
            self.assertEqual([], document["missing"])

    def test_expected_2d_fallback_skips_the_3d_benchmark(self):
        self.add_control([])
        self.adb.logcat_qemu = (
            "I OrchestellaQemu: gpu-acceleration state=FALLBACK reason=QEMU_DEVICE_MODEL_UNSUPPORTED "
            "code=0 device=virtio-gpu-device quotaMb=1024 robustness=false\n"
        )
        with tempfile.TemporaryDirectory() as root, mock.patch.object(g08, "run_guest_benchmark") as benchmark:
            args = base_args(output_root=root, output="evidence/gpu.json", sections="gpu", gpu_benchmark=True)
            self.assertEqual(0, g08.check(args))
            document = json.loads(g08.output_path(root, "evidence/gpu.json").read_text(encoding="utf-8"))
            gpu = document["sections"]["gpu"]
            self.assertEqual("pass", gpu["status"])
            self.assertEqual("GPU_EXPECTED_2D_FALLBACK", gpu["reason"])
            self.assertEqual("skipped", gpu["benchmark"]["status"])
            benchmark.assert_not_called()

    def test_occupied_channel_blocks_guest_sections(self):
        # A control socket that never answers models the app-owned chardev.
        self.registry.add_pair("droidlayer-control-" + INSTANCE)
        with tempfile.TemporaryDirectory() as root:
            args = base_args(output_root=root, output="evidence/blocked.json",
                             hello_timeout=0.2)
            code = g08.check(args)
            document = json.loads(g08.output_path(root, "evidence/blocked.json")
                                  .read_text(encoding="utf-8"))
            self.assertEqual(2, code)
            self.assertFalse(document["preconditions"]["bridge_drivable"])
            for name in ("profile", "compositor", "display", "capture"):
                self.assertEqual("blocked", document["sections"][name]["status"])
            self.assertEqual("pass", document["sections"]["gpu"]["status"])
            blocked = [item for item in document["missing"]
                       if item["id"] == "section-profile"]
            self.assertEqual(1, len(blocked))
            self.assertIn("CONTROL_CHANNEL_", blocked[0]["reason"])

    def test_absent_instance_socket_fails_fast(self):
        # No pair registered for the control socket name: instance not running.
        with tempfile.TemporaryDirectory() as root:
            args = base_args(output_root=root, output="evidence/no-instance.json")
            code = g08.check(args)
            self.assertEqual(2, code)
            self.assertEqual("instance-running", g08.MISSING[0]["id"])
        g08.MISSING.clear()

    def test_socket_naming_matches_qemu_launcher_and_rejects_legacy_prefix(self):
        import dv_pvm_crossfire as crossfire

        self.assertEqual("droidlayer-control-inst-1", g08.control_socket_name("inst-1"))
        self.assertEqual("droidlayer-terminal-inst-1", g08.terminal_socket_name("inst-1"))
        self.assertEqual(crossfire.TERMINAL_SOCKET_PREFIX, g08.TERMINAL_SOCKET_PREFIX)

        # Register ONLY the obsolete orchestella-<id>-ctrl/-term sockets:
        # g08 must still fail fast with INSTANCE_SOCKET_ABSENT instead of accepting them.
        self.sockets.append(self.registry.add_pair("orchestella-" + INSTANCE + "-ctrl"))
        self.sockets.append(self.registry.add_pair("orchestella-" + INSTANCE + "-term"))
        with tempfile.TemporaryDirectory() as root:
            args = base_args(output_root=root, output="evidence/legacy-prefix.json")
            code = g08.check(args)
            self.assertEqual(2, code)
            self.assertEqual("instance-running", g08.MISSING[0]["id"])
            self.assertEqual("INSTANCE_SOCKET_ABSENT", g08.MISSING[0]["reason"])
        g08.MISSING.clear()

    def test_package_override_and_default_compatibility(self):
        qa_package = "io.github.nyzeep.orchestella.qa.w402"
        self.add_control([])
        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check",
                "--adb", "/fake/adb",
                "--serial", SERIAL,
                "--device-alias", "bench-a",
                "--instance-id", INSTANCE,
                "--bridge-token", TOKEN,
                "--package", qa_package,
                "--sections", "gpu",
                "--output-root", root,
                "--output", "evidence/qa-pkg.json",
            ])
            self.assertEqual(0, code)
            document = json.loads(g08.output_path(root, "evidence/qa-pkg.json").read_text(encoding="utf-8"))
            self.assertEqual(qa_package, document["package"])
            self.assertIn(("package-path", ["shell", "pm", "path", qa_package]), self.adb.commands)
            self.assertIn(("native-library-dir", ["shell", "dumpsys", "package", qa_package]), self.adb.commands)

        self.adb.commands.clear()
        self.add_control([])
        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check",
                "--adb", "/fake/adb",
                "--serial", SERIAL,
                "--device-alias", "bench-a",
                "--instance-id", INSTANCE,
                "--bridge-token", TOKEN,
                "--sections", "gpu",
                "--output-root", root,
                "--output", "evidence/default-pkg.json",
            ])
            self.assertEqual(0, code)
            document = json.loads(g08.output_path(root, "evidence/default-pkg.json").read_text(encoding="utf-8"))
            self.assertEqual(g08.PACKAGE, document["package"])
            self.assertIn(("package-path", ["shell", "pm", "path", g08.PACKAGE]), self.adb.commands)
            self.assertIn(("native-library-dir", ["shell", "dumpsys", "package", g08.PACKAGE]), self.adb.commands)

        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check",
                "--adb", "/fake/adb",
                "--serial", SERIAL,
                "--device-alias", "bench-a",
                "--instance-id", INSTANCE,
                "--bridge-token", TOKEN,
                "--package", "io.github.bad;id",
                "--output-root", root,
                "--output", "evidence/bad-pkg.json",
            ])
            self.assertEqual(2, code)

    def test_audio_socket_cli_flag_and_invalid_value_rejected(self):
        self.add_control([])
        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check",
                "--adb", "/fake/adb",
                "--serial", SERIAL,
                "--device-alias", "bench-a",
                "--instance-id", INSTANCE,
                "--bridge-token", TOKEN,
                "--sections", "audio",
                "--audio-socket", "droidlayer-audio",
                "--output-root", root,
                "--output", "evidence/audio-override.json",
            ])
            self.assertEqual(0, code)
            document = json.loads(g08.output_path(root, "evidence/audio-override.json").read_text(encoding="utf-8"))
            self.assertEqual("droidlayer-audio", document["sections"]["audio"]["consumer_socket"])

        with tempfile.TemporaryDirectory() as root:
            code = g08.main([
                "check",
                "--adb", "/fake/adb",
                "--serial", SERIAL,
                "--device-alias", "bench-a",
                "--instance-id", INSTANCE,
                "--bridge-token", TOKEN,
                "--sections", "audio",
                "--audio-socket", "bad/socket",
                "--output-root", root,
                "--output", "evidence/bad-audio-sock.json",
            ])
            self.assertEqual(2, code)


class Glmark2ProbeTest(unittest.TestCase):
    def test_missing_binary_reports_remediation(self):
        client, server = socketpair()
        block = ("\nQA_BEGIN_G08GLCHECK\n"
                 "QA_CHECK_glmark2_wayland=1\n"
                 "QA_CHECK_glmark2_x11=1\n"
                 "QA_END_G08GLCHECK=1\n")
        FakeShell(server, {"G08GLCHECK": block})
        probe = g08.TerminalProbe(lambda: client, settle_seconds=0.05)
        probe.connect(probe.clock() + 2)
        probe.settle()
        result = g08.run_guest_benchmark(probe, probe.clock() + 5)
        self.assertEqual("missing", result["status"])
        self.assertIn("apt-get install glmark2", result["remediation"])
        probe.close()

    def test_score_parsed_and_threshold(self):
        client, server = socketpair()
        blocks = {
            "G08GLCHECK": ("\nQA_BEGIN_G08GLCHECK\n"
                           "QA_CHECK_glmark2_wayland=0\n"
                           "QA_CHECK_glmark2_x11=1\n"
                           "QA_END_G08GLCHECK=0\n"),
            "G08GLBENCH": ("\nQA_BEGIN_G08GLBENCH\n"
                           "QA_EVIDENCE glmark2_line=glmark2 Score: 214\n"
                           "QA_END_G08GLBENCH=0\n"),
        }
        FakeShell(server, blocks)
        probe = g08.TerminalProbe(lambda: client, settle_seconds=0.05)
        probe.connect(probe.clock() + 2)
        probe.settle()
        result = g08.run_guest_benchmark(probe, probe.clock() + 10)
        self.assertEqual("pass", result["status"])
        self.assertEqual(214, result["score"])
        self.assertEqual("glmark2-es2-wayland", result["binary"])
        probe.close()


class UmlCliRoutingTest(unittest.TestCase):
    def test_top_level_flags_without_check_route_to_check_strategy_uml(self):
        parser = g08.build_parser()
        normalized = g08.normalize_argv([
            "--strategy", "uml",
            "--package", "io.github.nyzeep.orchestella.qa.w04",
            "--adb-serial", "dev-4k-ser",
            "--phase", "smoke",
            "--bench-seconds", "15",
            "--reuse-from-package", "io.github.nyzeep.orchestella.qa.w03",
        ])
        self.assertEqual("check", normalized[0])
        args = parser.parse_args(normalized)
        self.assertEqual("check", args.operation)
        self.assertEqual("uml", args.strategy)
        self.assertEqual("io.github.nyzeep.orchestella.qa.w04", args.package)
        self.assertEqual("dev-4k-ser", args.serial)
        self.assertEqual("device-4k", args.device_alias)
        self.assertEqual("smoke", args.phase)
        self.assertEqual(15, args.bench_seconds)
        self.assertEqual("io.github.nyzeep.orchestella.qa.w03", args.reuse_from_package)
        self.assertIsNone(args.instance_id)

    def test_explicit_subcommands_not_rewritten(self):
        self.assertEqual(["check", "--strategy", "qemu"],
                         g08.normalize_argv(["check", "--strategy", "qemu"]))
        self.assertEqual(["emit-walkcheck", "--device-alias", "bench-a"],
                         g08.normalize_argv(["emit-walkcheck", "--device-alias", "bench-a"]))
        self.assertEqual(["--help"], g08.normalize_argv(["--help"]))

    def test_defaults_on_check_command(self):
        parser = g08.build_parser()
        args = parser.parse_args(g08.normalize_argv(["--strategy", "uml", "--package", "io.github.nyzeep.orchestella.qa.w04"]))
        self.assertEqual("uml", args.strategy)
        self.assertEqual("full", args.phase)
        self.assertEqual(20, args.bench_seconds)
        self.assertEqual("device-4k", args.device_alias)
        self.assertIsNone(args.app_apk)
        self.assertIsNone(args.test_apk)
        self.assertIsNone(args.seed)
        self.assertIsNone(args.evidence_dir)


class FakeUmlAdb:
    """Fake ADB runner for --strategy uml tests; records all invoked argv lists."""

    def __init__(self, handler):
        self.handler = handler
        self.calls = []
        self.serial = SERIAL
        self.adb = "/fake/adb"

    def run(self, argv, *, timeout=60, stdin_path=None):
        self.calls.append((list(argv), stdin_path))
        return self.handler(list(argv), stdin_path)

    def run_bytes(self, argv, *, timeout=60):
        self.calls.append((list(argv), None))
        return self.handler(list(argv), None)


class UmlPreconditionsAndStagingTest(unittest.TestCase):
    def test_qa_package_guard_accepts_qa_and_rejects_non_qa(self):
        target = g08.validate_uml_qa_package("io.github.nyzeep.orchestella.qa.w04")
        self.assertEqual("io.github.nyzeep.orchestella.qa.w04", target.app_package)
        self.assertEqual("io.github.nyzeep.orchestella.qa.w04.test", target.test_package)
        self.assertEqual(
            "io.github.nyzeep.orchestella.qa.w04.test/io.github.nyzeep.orchestella.W04DesktopAcceptanceProbe",
            target.instrumentation_component,
        )
        for bad in (
            "io.github.nyzeep.orchestella",
            "io.github.nyzeep.orchestella.dev",
            "io.github.nyzeep.orchestella.qa.w03",
            "com.example.other",
            "io.github.nyzeep.orchestella.qa.BAD-NAME",
        ):
            with self.assertRaises(g08.Rejected):
                g08.validate_uml_qa_package(bad)

    def test_page_size_validation(self):
        self.assertEqual(4096, g08.validate_uml_page_size("4096\n"))
        for bad in ("16384\n", "65536\n", "", "not-a-number"):
            with self.assertRaises(g08.Rejected):
                g08.validate_uml_page_size(bad)

    def test_residual_process_detection_covers_all_required_tokens(self):
        ps_out = (
            "u0_a312 1001 1 0 00:00:00 /data/app/lib/arm64/libuml_kernel.so\n"
            "u0_a312 1002 1 0 00:00:00 libuml_stub\n"
            "u0_a312 1003 1 0 00:00:00 libuml_net\n"
            "u0_a312 1004 1 0 00:00:00 libuml_passt\n"
            "u0_a312 1005 1 0 00:00:00 labwc -s foot\n"
            "u0_a312 1006 1 0 00:00:00 wayvnc 127.0.0.1 5900\n"
            "u0_a312 1007 1 0 00:00:00 python3 display-relay.py\n"
            "u0_a312 1008 1 0 00:00:00 python3 audio-relay.py\n"
            "u0_a312 1009 1 0 00:00:00 com.android.systemui\n"
        )
        found = g08.find_uml_residual_processes(ps_out)
        self.assertEqual(8, len(found))
        self.assertEqual(
            {
                "libuml_kernel", "libuml_stub", "libuml_net", "libuml_passt",
                "labwc", "wayvnc", "display-relay", "audio-relay",
            },
            {item["token"] for item in found},
        )
        self.assertEqual([], g08.find_uml_residual_processes("u0_a1 42 1 0 com.android.phone\n"))

    def test_install_uml_apks_streaming_and_sha256_verify_without_uninstall(self):
        import hashlib
        target = g08.validate_uml_qa_package("io.github.nyzeep.orchestella.qa.w04")
        with tempfile.TemporaryDirectory() as tmp:
            app_apk = Path(tmp) / "app.apk"
            test_apk = Path(tmp) / "test.apk"
            app_apk.write_bytes(b"fake-app-apk-bytes")
            test_apk.write_bytes(b"fake-test-apk-bytes")
            app_sha = hashlib.sha256(b"fake-app-apk-bytes").hexdigest()
            test_sha = hashlib.sha256(b"fake-test-apk-bytes").hexdigest()

            def handler(argv, _stdin):
                if argv[:3] == ["install", "-r", "-t"]:
                    return 0, "Success\n", ""
                if argv == ["shell", "pm", "path", target.app_package]:
                    return 0, "package:/data/app/w04/base.apk\n", ""
                if argv == ["shell", "pm", "path", target.test_package]:
                    return 0, "package:/data/app/w04test/base.apk\n", ""
                if argv == ["shell", "sha256sum", "/data/app/w04/base.apk"]:
                    return 0, f"{app_sha}  /data/app/w04/base.apk\n", ""
                if argv == ["shell", "sha256sum", "/data/app/w04test/base.apk"]:
                    return 0, f"{test_sha}  /data/app/w04test/base.apk\n", ""
                raise AssertionError(f"unexpected argv: {argv}")

            adb = FakeUmlAdb(handler)
            manifest = g08.install_uml_apks(adb, target, app_apk=str(app_apk), test_apk=str(test_apk))
            self.assertEqual(app_sha, manifest["app_apk_sha256"])
            self.assertEqual(test_sha, manifest["test_apk_sha256"])
            self.assertTrue(manifest["verified"])
            # Must never call uninstall
            self.assertFalse(any("uninstall" in c[0] for c in adb.calls))

    def test_seed_skips_when_sha256_matches_and_falls_back_with_cleanup_when_missing(self):
        import hashlib
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        with tempfile.TemporaryDirectory() as tmp:
            seed = Path(tmp) / "debian-13-rootfs.tar.xz"
            seed.write_bytes(b"debian-seed-content")
            seed_sha = hashlib.sha256(b"debian-seed-content").hexdigest()

            # Case 1: SHA-256 already matches -> skip push
            def hit_handler(argv, _stdin):
                if argv[:4] == ["shell", "run-as", pkg, "sha256sum"]:
                    return 0, f"{seed_sha}  files/distro-inputs/debian-13-rootfs.tar.xz\n", ""
                raise AssertionError(f"unexpected call on hit: {argv}")

            adb_hit = FakeUmlAdb(hit_handler)
            res_hit = g08.ensure_debian_rootfs_seed(adb_hit, pkg, seed_path=str(seed))
            self.assertEqual("skipped_sha256_match", res_hit["status"])
            self.assertEqual(seed_sha, res_hit["seed_sha256"])

            # Case 2: Miss + shell -T fails with chvt -> fallback /data/local/tmp + rm -f in finally
            staged_files = set()
            removed_tmp = []

            def fallback_handler(argv, stdin_path):
                if argv[:4] == ["shell", "run-as", pkg, "sha256sum"]:
                    target_file = argv[4]
                    if target_file in staged_files:
                        return 0, f"{seed_sha}  {target_file}\n", ""
                    return 1, "", "No such file"
                if argv[:4] == ["shell", "run-as", pkg, "mkdir"]:
                    return 0, "", ""
                if argv[:2] == ["shell", "-T"]:
                    return 1, "", "chvt: can't find tty"
                if argv[0] == "push":
                    return 0, "1 file pushed\n", ""
                if len(argv) == 2 and argv[0] == "shell" and f"run-as {pkg} sh -c" in argv[1] and "/data/local/tmp/" in argv[1]:
                    # Record temp target created inside app
                    dest = argv[1].split(">")[-1].strip().strip("'\"")
                    staged_files.add(dest)
                    return 0, "", ""
                if argv[:4] == ["shell", "run-as", pkg, "mv"]:
                    staged_files.add(argv[-1])
                    return 0, "", ""
                if argv[:3] == ["shell", "rm", "-f"]:
                    removed_tmp.append(argv[3])
                    return 0, "", ""
                if argv[:4] == ["shell", "run-as", pkg, "rm"]:
                    return 0, "", ""
                raise AssertionError(f"unexpected fallback call: {argv}")

            adb_fb = FakeUmlAdb(fallback_handler)
            res_fb = g08.ensure_debian_rootfs_seed(adb_fb, pkg, seed_path=str(seed))
            self.assertEqual("staged_via_tmp_fallback", res_fb["status"])
            self.assertEqual(seed_sha, res_fb["seed_sha256"])
            self.assertEqual(1, len(removed_tmp))
            self.assertTrue(removed_tmp[0].startswith("/data/local/tmp/"))

    def test_seed_reuse_from_package_readonly_without_uninstall(self):
        import hashlib
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        src_pkg = "io.github.nyzeep.orchestella.qa.w03"
        src_sha = hashlib.sha256(b"w03-debian-seed").hexdigest()
        target_ready = {"done": False}
        removed_tmp = []

        def reuse_handler(argv, _stdin):
            if argv[:4] == ["shell", "run-as", pkg, "sha256sum"]:
                if target_ready["done"]:
                    return 0, f"{src_sha}  {argv[4]}\n", ""
                return 1, "", "No such file"
            if argv[:4] == ["shell", "run-as", src_pkg, "sha256sum"]:
                return 0, f"{src_sha}  {argv[4]}\n", ""
            if argv[:4] == ["shell", "run-as", pkg, "mkdir"]:
                return 0, "", ""
            if len(argv) == 2 and argv[0] == "shell" and src_pkg in argv[1]:
                target_ready["done"] = True
                return 0, "", ""
            if argv[:4] == ["shell", "run-as", pkg, "mv"]:
                return 0, "", ""
            if argv[:4] == ["shell", "run-as", pkg, "rm"]:
                return 0, "", ""
            if argv[:3] == ["shell", "rm", "-f"]:
                removed_tmp.append(argv[3])
                return 0, "", ""
            raise AssertionError(f"unexpected reuse call: {argv}")

        adb = FakeUmlAdb(reuse_handler)
        res = g08.ensure_debian_rootfs_seed(adb, pkg, seed_path=None, reuse_from_package=src_pkg)
        self.assertEqual("reused_from_package", res["status"])
        self.assertEqual(src_sha, res["seed_sha256"])
        self.assertEqual(src_pkg, res["source_package"])
        self.assertFalse(any("uninstall" in c[0] for c in adb.calls))


def make_green_w04_probe_payload(run_token):
    return {
        "schema_version": 1,
        "run_token": run_token,
        "instance_id": INSTANCE,
        "desktop_first_frame_ready": {
            "state": "ready",
            "non_solid_first_frame": True,
            "generation": "ab" * 16,
            "renderer": "pixman",
            "width": 1280,
            "height": 720,
        },
        "input_ime_clipboard": {
            "touch_ok": True,
            "right_click_ok": True,
            "scroll_ok": True,
            "keymouse_ok": True,
            "ime_chinese_exact_match": True,
            "ime_sample": "你好世界",
            "android_to_linux_match": True,
            "linux_to_android_match": True,
            "android_to_linux_sha256": "1" * 64,
            "linux_to_android_sha256": "2" * 64,
            "clipboard_sha256": "1" * 64,
        },
        "resize_three_stage": {
            "stale_confirmations_dropped": 0,
            "timeout_count": 0,
            "rotations": [
                {
                    "orientation": "landscape",
                    "t_resize_enqueued_ms": 100,
                    "t_compositor_applied_ms": 420,
                    "t_generation_first_frame_presented_ms": 880,
                    "total_ms": 780,
                    "timed_out": False,
                },
                {
                    "orientation": "portrait",
                    "t_resize_enqueued_ms": 1000,
                    "t_compositor_applied_ms": 1350,
                    "t_generation_first_frame_presented_ms": 1900,
                    "total_ms": 900,
                    "timed_out": False,
                },
                {
                    "orientation": "landscape",
                    "t_resize_enqueued_ms": 2000,
                    "t_compositor_applied_ms": 2300,
                    "t_generation_first_frame_presented_ms": 2750,
                    "total_ms": 750,
                    "timed_out": False,
                },
            ],
        },
        "dual_hop_and_reconnect": {
            "hop_count": 3,
            "guest_pid": 4321,
            "same_guest_pid": True,
            "background_dwell_ms": 15200,
            "reconnect_ok": True,
            "reconnect_guest_pid": 4321,
        },
        "audio_loop": {
            "socket": "@orchestella-audio-0f1e2d3c4b5a-abcd1234",
            "pcm_bytes": 65536,
            "nonzero_bytes": 48120,
            "speaker_playback_state": "playing",
        },
        "zrle_2d_baseline": {
            "window_seconds": 20,
            "static": {
                "rx_fps": 1.5,
                "presented_fps": 1.5,
                "latency_ms": 12.4,
                "app_cpu_pct": 2.1,
                "uml_cpu_pct": 4.3,
                "total_pss_mb": 215.0,
            },
            "terminal": {
                "rx_fps": 38.2,
                "presented_fps": 37.9,
                "latency_ms": 18.7,
                "app_cpu_pct": 11.4,
                "uml_cpu_pct": 34.8,
                "total_pss_mb": 248.5,
            },
            "drag": {
                "rx_fps": 31.6,
                "presented_fps": 31.2,
                "latency_ms": 24.1,
                "app_cpu_pct": 14.2,
                "uml_cpu_pct": 42.6,
                "total_pss_mb": 262.0,
            },
        },
        "clean_shutdown": {
            "shutdown_confirmed": True,
        },
    }


class UmlStrategyEndToEndTest(unittest.TestCase):
    def _build_fake_adb(
        self,
        *,
        pkg="io.github.nyzeep.orchestella.qa.w04",
        pagesize="4096\n",
        ps_before="u0_a1 10 1 0 com.android.systemui\n",
        ps_after="u0_a1 10 1 0 com.android.systemui\n",
        probe_payload_fn=None,
        truncate_stdout=False,
        logcat_text=None,
        seed_sha="e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
        app_sha="3" * 64,
        test_sha="4" * 64,
    ):
        state = {"inst_ran": False, "last_token": None}
        default_logcat = (
            "I OrchestellaUmlLauncher: audio-relay consumer-listening socket=orchestella-audio-0f1e2d3c4b5a-abcd1234\n"
            "I OrchestellaUmlLauncher: audio-relay transport-ready attempt=1\n"
            "I OrchestellaRfbBench: zrle=true frames=630 updates=630 rects=1240 receivedBytes=2048000 pixelBytes=12000000 decodeMs=810 fps=31.50\n"
            "I OrchestellaRenderBench: scenario=drag presentedFps=31.20 swapMs=6.4\n"
            "I OrchestellaResizeBench: stage=all enqueuedMs=100 appliedMs=420 presentedMs=880 totalMs=780\n"
        )

        def handler(argv, _stdin):
            if argv == ["shell", "getconf", "PAGESIZE"]:
                return 0, pagesize, ""
            if argv == ["shell", "svc", "power", "stayon", "usb"]:
                return 0, "", ""
            if argv[:3] == ["install", "-r", "-t"]:
                return 0, "Success\n", ""
            if argv == ["shell", "pm", "path", pkg]:
                return 0, "package:/data/app/w04/base.apk\n", ""
            if argv == ["shell", "pm", "path", pkg + ".test"]:
                return 0, "package:/data/app/w04test/base.apk\n", ""
            if argv == ["shell", "sha256sum", "/data/app/w04/base.apk"]:
                return 0, f"{app_sha}  /data/app/w04/base.apk\n", ""
            if argv == ["shell", "sha256sum", "/data/app/w04test/base.apk"]:
                return 0, f"{test_sha}  /data/app/w04test/base.apk\n", ""
            if argv[:4] == ["shell", "run-as", pkg, "sha256sum"]:
                return 0, f"{seed_sha}  {argv[4]}\n", ""
            if argv == ["shell", "ps", "-ef"]:
                return 0, (ps_after if state["inst_ran"] else ps_before), ""
            if argv == ["logcat", "-c"]:
                return 0, "", ""
            if argv[:3] == ["shell", "am", "instrument"]:
                state["inst_ran"] = True
                idx = argv.index("run_token")
                tok = argv[idx + 1]
                state["last_token"] = tok
                payload = probe_payload_fn(tok) if probe_payload_fn else make_green_w04_probe_payload(tok)
                if truncate_stdout:
                    return 0, "INSTRUMENTATION_RESULT: w04_desktop_result={\"truncated\":\nINSTRUMENTATION_CODE: -1\n", ""
                return 0, f"INSTRUMENTATION_RESULT: w04_desktop_result={json.dumps(payload)}\nINSTRUMENTATION_CODE: -1\n", ""
            if argv == ["shell", "run-as", pkg, "cat", "files/w04-probe-result.json"]:
                tok = state["last_token"]
                payload = probe_payload_fn(tok) if probe_payload_fn else make_green_w04_probe_payload(tok)
                return 0, json.dumps(payload), ""
            if argv == ["logcat", "-d"]:
                return 0, (default_logcat if logcat_text is None else logcat_text), ""
            if argv == ["exec-out", "screencap", "-p"]:
                return 0, b"\x89PNG\r\n\x1a\nFAKEPNG", ""
            raise AssertionError(f"unexpected uml adb argv: {argv}")

        return FakeUmlAdb(handler)

    def test_uml_full_green_path_and_evidence_archive(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(pkg=pkg)
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "w04-05"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml",
                "--package", pkg,
                "--evidence-dir", str(ev_dir),
                "--phase", "full",
                "--bench-seconds", "20",
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
                run_token_factory=lambda: "f" * 32,
            )
            self.assertEqual(0, code)
            report_path = ev_dir / "w04-05-acceptance.json"
            self.assertTrue(report_path.is_file())
            self.assertTrue((ev_dir / "logcat-summary.txt").is_file())
            self.assertTrue((ev_dir / "desktop-screencap.png").is_file())
            self.assertTrue((ev_dir / "candidate-manifest.json").is_file())
            doc = json.loads(report_path.read_text(encoding="utf-8"))
            self.assertTrue(doc["passed"])
            self.assertEqual("uml", doc["strategy"])
            self.assertEqual("device-4k", doc["device_alias"])
            self.assertEqual(4096, doc["preconditions"]["host_page_size"])
            self.assertEqual(0, doc["preconditions"]["residual_before_count"])
            self.assertEqual(0, doc["sections"]["clean_shutdown"]["residual_process_count"])
            for section_name in (
                "desktop_first_frame_ready",
                "input_ime_clipboard",
                "resize_three_stage",
                "dual_hop_and_reconnect",
                "audio_loop",
                "zrle_2d_baseline",
                "clean_shutdown",
            ):
                self.assertEqual("pass", doc["sections"][section_name]["status"], section_name)
            self.assertEqual(1, len(doc["logcat_summary"]["rfb_bench"]))
            self.assertEqual(1, len(doc["logcat_summary"]["render_bench"]))
            self.assertEqual(1, len(doc["logcat_summary"]["resize_bench"]))

    def test_uml_fallback_reads_probe_result_file_when_stdout_truncated(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(pkg=pkg, truncate_stdout=True)
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(0, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fallback_file", doc["probe_result_source"])

    def test_uml_non_4k_page_size_blocks_with_exit_2(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(pkg=pkg, pagesize="16384\n")
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(2, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertFalse(doc["passed"])
            self.assertEqual("HOST_PAGE_SIZE_NOT_4K", doc["blocked_reason"])

    def test_uml_residual_process_after_returns_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(
            pkg=pkg,
            ps_after="u0_a312 9999 1 0 00:00:01 /data/app/lib/arm64/libuml_kernel.so\n",
        )
        ticks = iter([0.0, 2.0, 5.0, 11.0, 15.0])
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
                clock_fn=lambda: next(ticks, 20.0),
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fail", doc["sections"]["clean_shutdown"]["status"])
            self.assertEqual(1, doc["sections"]["clean_shutdown"]["residual_process_count"])

    def test_uml_resize_over_3000ms_returns_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"

        def slow_resize(tok):
            p = make_green_w04_probe_payload(tok)
            p["resize_three_stage"]["rotations"][1]["total_ms"] = 3050
            return p

        adb = self._build_fake_adb(pkg=pkg, probe_payload_fn=slow_resize)
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fail", doc["sections"]["resize_three_stage"]["status"])

    def test_w045_full_resize_requires_both_current_generation_groups_and_live_workload(self):
        def rotations():
            return [
                {
                    "orientation": orientation,
                    "t_resize_enqueued_ms": i * 1000 + 1,
                    "t_compositor_applied_ms": i * 1000 + 200,
                    "t_generation_first_frame_presented_ms": i * 1000 + 300,
                    "total_ms": 299,
                    "timed_out": False,
                    "current_capture_confirmed": True,
                    "stale_confirmations_dropped": 0,
                }
                for i, orientation in enumerate(("landscape", "portrait", "landscape"))
            ]

        def evaluate():
            probe = g08._normalize_w04_probe_payload({"phases": {"resize": fixture}})
            return g08._eval_resize_three_stage(probe)

        fixture = {
            "requires_static_transitions": True,
            "load_ready": True,
            "load_cleanup_ok": True,
            "max_stale_confirmations_dropped": 0,
            "transitions": rotations(),
            "static_transitions": rotations(),
        }
        self.assertEqual("pass", evaluate()["status"])
        del fixture["static_transitions"][0]["stale_confirmations_dropped"]
        self.assertEqual("fail", evaluate()["status"])
        fixture["static_transitions"][0]["stale_confirmations_dropped"] = False
        self.assertEqual("fail", evaluate()["status"])
        fixture["static_transitions"] = rotations()
        fixture["static_transitions"][0]["t_generation_first_frame_presented_ms"] = 3500
        self.assertEqual("fail", evaluate()["status"])
        fixture["static_transitions"] = rotations()
        fixture["static_transitions"][1]["current_capture_confirmed"] = False
        self.assertEqual("fail", evaluate()["status"])
        fixture["static_transitions"] = rotations()[:2]
        self.assertEqual("fail", evaluate()["status"])
        fixture["static_transitions"] = rotations()
        fixture["load_ready"] = False
        self.assertEqual("fail", evaluate()["status"])

    def test_w045_network_window_enforces_transport_route_events_cleanup_and_restore(self):
        def base_receipt():
            return {
                "transport_requested": "shm",
                "cycle_requested": True,
                "diagnostic_only": False,
                "probe_record": {"phase": "network", "status": "ok"},
                "actions": [{"command": "disable"}, {"command": "enable"}],
                "network": {
                    "passed": True,
                    "initial_transport": "SHM",
                    "final_transport": "SHM",
                    "guest_pid_before": 1234,
                    "guest_pid_after": 1234,
                    "keyboard_echo": "both",
                    "fixture_cleanup_acknowledged": True,
                    "gap_reporting_floor_ms": 500,
                    "host_rendered_frames": {"delta": 100, "max_observed_gap_ms": 1100, "final_gap_ms": 0},
                    "received_frames": {"delta": 100, "max_observed_gap_ms": 1100, "final_gap_ms": 0},
                    "audio_track_bytes": {"delta": 500000, "max_observed_gap_ms": 2200, "final_gap_ms": 0},
                    "default_network_events": [
                        {"route": "wifi", "validated": True, "elapsed_ms": 1000},
                        {"route": "lost", "validated": False, "elapsed_ms": 2000},
                        {"route": "wifi", "validated": True, "elapsed_ms": 5000},
                    ],
                },
                "stop": {"stopped": True, "forced": False},
                "processes_after_probe": {},
                "restored": {"global.wifi_on": True, "global.stay_on_while_plugged_in": True},
            }

        self.assertEqual("PASS", g08.evaluate_network_window(base_receipt())["status"])

        # SHM requested but silently running on ZRLE must fail!
        r = base_receipt()
        r["network"]["initial_transport"] = "ZRLE"
        r["network"]["final_transport"] = "ZRLE"
        self.assertEqual("FAIL", g08.evaluate_network_window(r)["status"])

        # Diagnostic-only audio mode must never pass formal acceptance!
        r = base_receipt()
        r["diagnostic_only"] = True
        self.assertEqual("FAIL", g08.evaluate_network_window(r)["status"])

        # Missing real default route lost->validated transition when cycle requested must fail!
        r = base_receipt()
        r["network"]["default_network_events"] = [{"route": "wifi", "validated": True, "elapsed_ms": 1000}]
        self.assertEqual("FAIL", g08.evaluate_network_window(r)["status"])

        # Unrestored device setting or residual process must fail!
        r = base_receipt()
        r["restored"]["global.wifi_on"] = False
        self.assertEqual("FAIL", g08.evaluate_network_window(r)["status"])

        r = base_receipt()
        r["processes_after_probe"] = {"guest": [1234]}
        self.assertEqual("FAIL", g08.evaluate_network_window(r)["status"])

    def test_uml_audio_zero_nonzero_bytes_returns_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"

        def silent_audio(tok):
            p = make_green_w04_probe_payload(tok)
            p["audio_loop"]["nonzero_bytes"] = 0
            return p

        adb = self._build_fake_adb(pkg=pkg, probe_payload_fn=silent_audio)
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fail", doc["sections"]["audio_loop"]["status"])

    def test_uml_logcat_fatal_or_anr_returns_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(
            pkg=pkg,
            logcat_text=(
                f"E AndroidRuntime: FATAL EXCEPTION: main\n"
                f"E AndroidRuntime: Process: {pkg}, PID: 5555\n"
            ),
        )
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fail", doc["sections"]["clean_shutdown"]["status"])
            self.assertGreaterEqual(doc["sections"]["clean_shutdown"]["fatal_exception_count"], 1)

    def test_uml_run_token_mismatch_returns_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(
            pkg=pkg,
            probe_payload_fn=lambda _tok: make_green_w04_probe_payload("0" * 32),
        )
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
                run_token_factory=lambda: "f" * 32,
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("RUN_TOKEN_MISMATCH", doc["failure_reason"])

    def test_uml_pre_run_residual_blocks_with_exit_2(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        adb = self._build_fake_adb(
            pkg=pkg,
            ps_before="u0_a312 8888 1 0 00:00:01 wayvnc 127.0.0.1 5900\n",
        )
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(2, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("RESIDUAL_PROCESSES_BEFORE_RUN", doc["blocked_reason"])


class UmlSanitizationAndWalkcheckTest(unittest.TestCase):
    def test_sanitization_strips_serial_model_and_bridge_tokens_but_keeps_allowlisted_digests(self):
        real_serial = "R5CT99887766"
        real_model = "SM_S9280"
        leaked_token = "e" * 64
        allowed_apk_sha = "1" * 64
        allowed_seed_sha = "2" * 64
        allowed_clip_sha = "3" * 64
        allowed_gen = "ab" * 16

        dirty = {
            "device_alias": "device-4k",
            "serial": real_serial,
            "device_model": real_model,
            "bridge_token": leaked_token,
            "apk_sha256": allowed_apk_sha,
            "seed_sha256": allowed_seed_sha,
            "clipboard_sha256": allowed_clip_sha,
            "generation": allowed_gen,
            "notes": f"connected {real_serial} model:{real_model} auth={leaked_token} model_raw={real_model}",
            "nested": [
                {"token": leaked_token, "summary": f"device {real_serial} token {leaked_token}"}
            ],
        }
        cleaned = g08.sanitize_uml_value(dirty, forbidden_literals=(real_serial, real_model))
        serialized = json.dumps(cleaned, sort_keys=True)
        self.assertNotIn(real_serial, serialized)
        self.assertNotIn(real_model, serialized)
        self.assertNotIn(leaked_token, serialized)
        self.assertNotIn("bridge_token", cleaned)
        self.assertNotIn("serial", cleaned)
        self.assertNotIn("device_model", cleaned)
        # Allowlisted digests and 32-hex generation MUST be preserved
        self.assertEqual(allowed_apk_sha, cleaned["apk_sha256"])
        self.assertEqual(allowed_seed_sha, cleaned["seed_sha256"])
        self.assertEqual(allowed_clip_sha, cleaned["clipboard_sha256"])
        self.assertEqual(allowed_gen, cleaned["generation"])

    def test_resolve_uml_device_extracts_device_model_hints_for_redaction(self):
        devices_raw = (
            "List of devices attached\n"
            "R5CT99887766\tdevice usb:1-1 product:dm3qxxx model:SM_S9280 device:dm3q transport_id:1\n"
        )
        serial, info = g08.resolve_uml_device(
            "/fake/adb",
            None,
            runner=lambda _argv, **_kw: (0, devices_raw, ""),
        )
        self.assertEqual("R5CT99887766", serial)
        self.assertEqual(1, info["ready_devices"])
        self.assertIn("SM_S9280", info["redaction_hints"])

    def test_uml_end_to_end_sanitizes_output_json_and_logcat_summary(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        secret_serial = "ZX99SERIAL8877"
        secret_token = "c" * 64
        secret_model = "Pixel_9_Pro"

        def payload_with_leaks(tok):
            p = make_green_w04_probe_payload(tok)
            p["bridge_token"] = secret_token
            p["device_model"] = secret_model
            p["desktop_first_frame_ready"]["renderer"] = f"pixman on {secret_serial} token {secret_token}"
            return p

        test_case = UmlStrategyEndToEndTest()
        adb = test_case._build_fake_adb(
            pkg=pkg,
            probe_payload_fn=payload_with_leaks,
            logcat_text=(
                f"I OrchestellaUmlLauncher: audio-relay consumer-listening socket=orchestella-audio-0f1e2d3c4b5a-abcd1234 serial={secret_serial} token={secret_token} model:{secret_model}\n"
            ),
        )
        adb.serial = secret_serial
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1, "redaction_hints": [secret_model]}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(0, code)
            raw_json = (ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8")
            raw_log = (ev_dir / "logcat-summary.txt").read_text(encoding="utf-8")
            for forbidden in (secret_serial, secret_token, secret_model):
                self.assertNotIn(forbidden, raw_json)
                self.assertNotIn(forbidden, raw_log)
            doc = json.loads(raw_json)
            self.assertEqual("1" * 64, doc["sections"]["input_ime_clipboard"]["clipboard_sha256"])

    def test_main_top_level_omitting_check_routes_to_check_uml_and_rejects_release_pkg(self):
        code = g08.main([
            "--strategy", "uml",
            "--package", "io.github.nyzeep.orchestella",
        ])
        self.assertEqual(2, code)

    def test_stale_confirmations_and_fatal_signal_return_exit_1(self):
        pkg = "io.github.nyzeep.orchestella.qa.w04"
        test_case = UmlStrategyEndToEndTest()

        def stale_payload(tok):
            p = make_green_w04_probe_payload(tok)
            p["resize_three_stage"]["stale_confirmations_dropped"] = 1
            return p

        adb = test_case._build_fake_adb(
            pkg=pkg,
            probe_payload_fn=stale_payload,
            logcat_text=f"F libc    : Fatal signal 11 (SIGSEGV), code 1, pid 4321 ({pkg})\n",
        )
        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            args = g08.build_parser().parse_args(g08.normalize_argv([
                "--strategy", "uml", "--package", pkg, "--evidence-dir", str(ev_dir),
            ]))
            code = g08.check_uml(
                args,
                adb_factory=lambda _args: (adb, {"ready_devices": 1}),
                sleep_fn=lambda _s: None,
            )
            self.assertEqual(1, code)
            doc = json.loads((ev_dir / "w04-05-acceptance.json").read_text(encoding="utf-8"))
            self.assertEqual("fail", doc["sections"]["resize_three_stage"]["status"])
            self.assertEqual("fail", doc["sections"]["clean_shutdown"]["status"])
            self.assertEqual(1, doc["sections"]["clean_shutdown"]["fatal_signal_count"])

    def test_nested_w04_probe_v1_schema_normalizes_and_passes(self):
        tok = "a" * 32
        sha_a = "1" * 64
        sha_b = "2" * 64
        nested = {
            "schema": "orchestella-w04-desktop-probe-v1",
            "run_token": tok,
            "phase": "full",
            "status": "ok",
            "renderer_honesty": "2D software (Pixman)",
            "phases": {
                "first_frame": {
                    "guest_state": "ready",
                    "generation": "b" * 32,
                    "unique_colors": 42,
                    "frame_width": 1280,
                    "frame_height": 720,
                    "first_frame_ms": 180,
                },
                "interactive": {
                    "trackpad_moved": True,
                    "right_click_frame_changed": True,
                    "two_finger_scroll_dispatched": True,
                    "external_key_dispatched": True,
                    "external_pointer_dispatched": True,
                    "ime": {"matched": True},
                    "clipboard": {
                        "android_to_wayland": {"matched": True, "actual_sha256": sha_a},
                        "wayland_to_android": {"matched": True, "actual_sha256": sha_b},
                    },
                },
                "resize": {
                    "transitions": [
                        {"enqueue_to_compositor_ms": 40, "compositor_to_first_frame_ms": 120, "total_ms": 160},
                        {"enqueue_to_compositor_ms": 35, "compositor_to_first_frame_ms": 110, "total_ms": 145},
                        {"enqueue_to_compositor_ms": 50, "compositor_to_first_frame_ms": 130, "total_ms": 180},
                    ],
                    "max_stale_confirmations_dropped": 0,
                },
                "dual_hop": {
                    "initial_guest_pid": 4242,
                    "hops": [{"hop": 1}, {"hop": 2}, {"hop": 3}],
                    "background_dwell_ms": 15000,
                    "frames_before_background": 100,
                    "frames_after_background": 115,
                    "guest_pid_preserved": True,
                },
                "audio": {
                    "audio_socket": "orchestella-audio-0f1e2d3c4b5a-1a2b3c4d",
                    "direct_socket_probe": {"pcm_bytes": 384000, "nonzero_bytes": 350000, "rms": 11000.0},
                    "speaker_player": {"state": "RUNNING", "written_bytes_delta": 384000},
                },
                "bench": {
                    "bench_seconds": 20,
                    "scenarios": {
                        "static": {"rx_fps": 0.5, "presented_fps": 0.5, "present_ms": 2.1, "app_cpu_pct": 1.2, "uml_cpu_pct": 2.0, "total_pss_mb": 180.0},
                        "terminal": {"rx_fps": 38.0, "presented_fps": 36.5, "present_ms": 3.4, "app_cpu_pct": 9.5, "uml_cpu_pct": 42.0, "total_pss_mb": 210.0},
                        "drag": {"rx_fps": 32.0, "presented_fps": 30.8, "present_ms": 3.9, "app_cpu_pct": 11.2, "uml_cpu_pct": 48.0, "total_pss_mb": 215.0},
                    },
                },
                "stop": {"stopped": True},
            },
        }
        ev = g08.evaluate_uml_acceptance(
            nested,
            {"audio_consumer_sockets": ["orchestella-audio-0f1e2d3c4b5a-1a2b3c4d"], "anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
            [],
            expected_run_token=tok,
            bench_seconds=20,
        )
        self.assertTrue(ev["passed"], ev)
        self.assertEqual("pass", ev["sections"]["audio_loop"]["status"])
        self.assertEqual("pass", ev["sections"]["zrle_2d_baseline"]["status"])

    def test_walkcheck_items_cover_w04_05_manual_checks(self):
        text = g08.walkcheck_yaml("device-4k", "instance-0f1e2d3c")
        item_ids = {item["id"] for item in g08.WALKCHECK_ITEMS}
        self.assertIn("touch-right-click-scroll", item_ids)
        self.assertIn("bidirectional-clipboard", item_ids)
        self.assertIn("ime", item_ids)
        self.assertIn("audio-listen", item_ids)
        lowered = text.lower()
        self.assertIn("right-click", lowered)
        self.assertIn("two-finger scroll", lowered)
        self.assertIn("chinese", lowered)
        self.assertIn("clipboard", lowered)
        self.assertIn("speaker", lowered)

    def test_uml_evidence_dir_rejects_inside_repo_path(self):
        repo_inside = Path(g08.__file__).resolve().parents[2] / "evidence-should-not-write"
        args = g08.argparse.Namespace(evidence_dir=str(repo_inside), output_root=None, output=None, walkcheck=None, device_alias="device-4k")
        with self.assertRaises(g08.Rejected) as ctx:
            g08._write_uml_outputs(args, {"passed": True})
        self.assertEqual("EVIDENCE_DIR_INSIDE_REPO", str(ctx.exception))

    def test_skipped_or_forced_stop_fails_clean_shutdown(self):
        tok = "a" * 32
        for stop_obj in ({"skipped": True}, {"stopped": True, "forced": True}):
            ev = g08.evaluate_uml_acceptance(
                {"run_token": tok, "phases": {"stop": stop_obj}},
                {"anr_count": 0, "fatal_exception_count": 0, "fatal_signal_count": 0},
                [],
                expected_run_token=tok,
            )
            self.assertEqual("fail", ev["sections"]["clean_shutdown"]["status"])
            self.assertIn("SHUTDOWN_NOT_CONFIRMED", ev["sections"]["clean_shutdown"]["reason"])


if __name__ == "__main__":
    unittest.main()
