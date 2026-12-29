#!/usr/bin/env python3
"""External CLI contracts. Synthetic roots only; never a guest validation claim."""
import argparse
import hashlib
import io
import json
import runpy
import socket
import tarfile
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock
import uuid

FEATURES = Path(__file__).resolve().parents[1] / "features"
OUTPUT = None
SYNTHETIC_ROOTS = None


class ProfileContracts(unittest.TestCase):
    def setUp(self):
        self.root = SYNTHETIC_ROOTS / uuid.uuid4().hex
        self.root.mkdir(parents=True)
        (self.root / ".orchestella-profile-test-root").write_text("synthetic-only\n", encoding="utf-8")
        (self.root / "etc").mkdir()
        (self.root / "etc/os-release").write_text('ID=debian\nVERSION_ID="13"\n', encoding="utf-8")
        (self.root / "fixture.json").write_text(json.dumps({"arch": "aarch64", "identity_mode": 0o600, "services": {"dbus.service": True, "ssh.service": True}}), encoding="utf-8")
        baseline = self.root / "var/lib/orchestella/provision"
        baseline.mkdir(parents=True)
        (baseline / "state").write_text("version=2\nstatus=ready\nstage=verified\n")
        (self.root / "proc/1").mkdir(parents=True)
        (self.root / "proc/1/comm").write_text("systemd\n")
        self.identity()

    def identity(self, username="orchestella", uid=1000, gid=1000):
        marker = self.root / "etc/orchestella/instance-user"
        marker.parent.mkdir(parents=True, exist_ok=True)
        # newline="\n" models the guest's printf-written marker byte-exactly on
        # Windows hosts, where the default text-mode translation would inject
        # CRLF and trip the identity regex.
        marker.write_text(username + "\n", encoding="ascii", newline="\n")
        marker.chmod(0o600)
        home = "/home/" + username
        (self.root / "etc/passwd").write_text(
            "root:x:0:0::/root:/bin/bash\n" + username + ":x:%d:%d::%s:/bin/bash\n" % (uid, gid, home))
        (self.root / home.lstrip("/")).mkdir(parents=True, exist_ok=True)

    def test_configured_identity_drives_private_profile_paths_and_service_user(self):
        self.identity("developer")
        self.code_archive()
        self.ctl("install", "code-server")
        state = self.wait("code-server", {"installed", "failed"})
        self.assertEqual("installed", state["state"])
        unit = (self.root / "etc/systemd/system/orchestella-code-server.service").read_text()
        self.assertIn("User=developer\n", unit)
        self.assertIn("Environment=HOME=/home/developer\n", unit)
        self.assertIn("--config /home/developer/.config/code-server/config.yaml", unit)
        self.assertTrue((self.root / "home/developer/.config/code-server/config.yaml").is_file())
        self.assertFalse((self.root / "home/orchestella/.config/code-server/config.yaml").exists())
        self.assertNotIn("useradd", (self.root / "commands.jsonl").read_text())
        self.assertIn("developer:x:1000:1000:", (self.root / "etc/passwd").read_text())

    def test_unknown_root_missing_and_unsafe_identity_require_action_without_commands(self):
        marker = self.root / "etc/orchestella/instance-user"
        for value, reason in ((None, "ordinary-user-action-required"), ("root\n", "ordinary-user-action-required"),
                              ("developer;id\n", "unsafe-instance-identity"), ("developer", "ordinary-user-missing")):
            marker.unlink(missing_ok=True)
            if value is not None:
                marker.write_text(value)
            rc, state = self.ctl("install", "desktop-labwc")
            self.assertNotEqual(0, rc)
            self.assertEqual(reason, state["reason"])
            self.assertEqual("action-required", state["phase"])
            self.assertFalse((self.root / "commands.jsonl").exists())
        self.identity("developer")
        self.fixture(identity_mode=0o644)
        rc, state = self.ctl("install", "code-server")
        self.assertNotEqual(0, rc)
        self.assertEqual("unsafe-instance-identity", state["reason"])
        self.assertFalse((self.root / "commands.jsonl").exists())

    def test_custom_user_podman_uses_own_subids_uid_and_no_root_account(self):
        self.identity("developer")
        self.ctl("install", "podman")
        state = self.wait("podman", {"installed", "failed"})
        self.assertEqual("installed", state["state"])
        self.assertIn("developer:100000:65536", (self.root / "etc/subuid").read_text())
        self.ctl("start", "podman")
        state = self.wait("podman", {"ready", "failed"})
        self.assertEqual("ready", state["state"])
        calls = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        sessions = [call for call in calls if call[0] == "runuser"]
        self.assertTrue(sessions)
        self.assertTrue(all(call[call.index("--user") + 1] == "developer" for call in sessions))
        probes = [call for call in sessions if any(str(arg).endswith("/rootless-probe.py") for arg in call)]
        self.assertEqual(3, len(probes))
        self.assertTrue(all(call[-1] == "1000" for call in probes))

    def test_exited_leader_stdout_descendant_obeys_deadline(self):
        result = subprocess.run([sys.executable, "-B", str(FEATURES / "tests/fault-process.py"),
                                 str(self.root), "held-stdout-timeout"], capture_output=True, text=True, timeout=5)
        self.assertEqual("", result.stderr)
        observation = json.loads(result.stdout)
        self.assertEqual("command-timeout", observation["reason"])
        self.assertLess(observation["elapsed"], 1.8)
        self.assertFalse(observation["descendant_alive"])
        self.assertEqual(0, observation["thread_delta"])
        self.assertEqual(0, result.returncode)

    def test_exited_leader_stdout_descendant_is_cancelled_and_released(self):
        result = subprocess.run([sys.executable, "-B", str(FEATURES / "tests/fault-process.py"),
                                 str(self.root), "held-stdout-cancel"], capture_output=True, text=True, timeout=5)
        self.assertEqual("", result.stderr)
        observation = json.loads(result.stdout)
        self.assertEqual("cancelled", observation["reason"])
        self.assertLess(observation["elapsed"], 1.8)
        self.assertFalse(observation["descendant_alive"])
        self.assertEqual(0, observation["thread_delta"])
        self.assertEqual(0, result.returncode)

    def test_unavailable_status_storage_retains_safe_job_schema(self):
        result = subprocess.run([sys.executable, "-B", str(FEATURES / "tests/fault-process.py"),
                                 str(self.root), "status-io"], capture_output=True, text=True, timeout=5)
        self.assertEqual("", result.stderr)
        state = json.loads(result.stdout)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("io-failed", state["reason"])
        self.assertEqual("failed", state["state"])
        self.assertIsInstance(state["job_active"], bool)
        self.assertFalse(state["job_active_verified"])
        self.assertFalse(state["installed"])
        self.assertFalse(state["authenticationConfigured"])

    def ctl(self, *args):
        result = subprocess.run(
            [sys.executable, "-B", str(FEATURES / "profilectl.py"),
             "--test-root", str(self.root), "--test-runner", str(FEATURES / "tests/fake-runner.py"), *args],
            capture_output=True, text=True, timeout=15,
            env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
        self.assertEqual("", result.stderr, result.stderr)
        self.assertLessEqual(len(result.stdout.encode()), 4096)
        self.assertEqual(1, len(result.stdout.splitlines()), result.stdout)
        return result.returncode, json.loads(result.stdout)

    def fixture(self, **changes):
        path = self.root / "fixture.json"
        value = json.loads(path.read_text(encoding="utf-8"))
        value.update(changes)
        path.write_text(json.dumps(value), encoding="utf-8")

    def wait(self, profile, expected, *, require_inactive=False):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            rc, value = self.ctl("status", profile)
            if value["state"] in expected and (not require_inactive or not value["job_active"]):
                return value
            time.sleep(0.04)
        self.fail("background job did not finish: " + repr(value))

    def test_signature_failure_is_recoverable_and_never_ready(self):
        self.fixture(fail_on="apt-get update", failure="signature")
        rc, value = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("installing", value["state"])
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("package-signature-failed", value["reason"])
        self.assertFalse(value["installed"])
        self.fixture(fail_on="")
        rc, value = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        value = self.wait("desktop-labwc", {"installed"})
        self.assertNotEqual("ready", value["state"])

    def test_desktop_requires_capture_protocols_and_current_frame_generation(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        rc, value = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        generation = value["generation"]
        value = self.wait("desktop-labwc", {"awaiting-frame", "failed"})
        self.assertEqual("awaiting-frame", value["state"])
        self.assertEqual("verified", value["capture"])
        self.assertEqual("verified", value["protocols"])
        rc, rejected = self.ctl("confirm-frame", "desktop-labwc", "0" * 32)
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", rejected["reason"])
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", generation)
        self.assertEqual(0, rc)
        self.assertEqual("ready", ready["state"])
        rc, repeated = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual(generation, repeated["generation"])
        self.ctl("stop", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        rc, rejected = self.ctl("confirm-frame", "desktop-labwc", generation)
        self.assertNotEqual(0, rc)
        self.assertNotEqual("ready", rejected["state"])

    def code_archive(self, version="4.141.0", extra_files=0):
        archive = self.root / "code-server.tar.gz"
        top = "code-server-" + version + "-linux-arm64"
        with tarfile.open(archive, "w:gz") as tar:
            payload = b"#!/bin/sh\nexit 0\n"
            item = tarfile.TarInfo(top + "/bin/code-server")
            item.size = len(payload)
            item.mode = 0o755
            tar.addfile(item, io.BytesIO(payload))
            for number in range(extra_files):
                content = ("synthetic file %d\n" % number).encode()
                item = tarfile.TarInfo(top + "/lib/fixture-%d" % number)
                item.size = len(content)
                item.mode = 0o644
                tar.addfile(item, io.BytesIO(content))
        inputs = json.loads((FEATURES / "inputs.json").read_text())
        inputs["code_server"]["version"] = version
        inputs["code_server"]["url"] = "https://github.com/coder/code-server/releases/download/v{0}/code-server-{0}-linux-arm64.tar.gz".format(version)
        inputs["code_server"]["size"] = archive.stat().st_size
        inputs["code_server"]["sha256"] = hashlib.sha256(archive.read_bytes()).hexdigest()
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.fixture(archive="code-server.tar.gz")
        return inputs

    def test_code_input_must_be_pinned_and_bytes_verified(self):
        inputs = self.code_archive()
        inputs["code_server"] = None
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "code-server")
        value = self.wait("code-server", {"failed"})
        self.assertEqual("missing-input-pin", value["reason"])
        self.assertFalse((self.root / "commands.jsonl").exists())
        inputs = self.code_archive()
        inputs["code_server"]["sha256"] = "0" * 64
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "code-server")
        value = self.wait("code-server", {"failed"})
        self.assertEqual("input-hash-mismatch", value["reason"])
        self.assertFalse(value["installed"])
        self.assertFalse((self.root / "opt/orchestella/code-server/4.141.0/bin/code-server").exists())
        self.code_archive()
        self.ctl("install", "code-server")
        value = self.wait("code-server", {"installed"})
        self.assertNotEqual("ready", value["state"])
        yaml = self.root / "home/orchestella/.config/code-server/config.yaml"
        password = yaml.read_text().split("password: ", 1)[1].splitlines()[0]
        self.assertEqual(64, len(password))
        self.assertNotIn(password, json.dumps(value))

    def test_rootless_info_is_not_container_run_acceptance(self):
        self.ctl("install", "podman")
        self.wait("podman", {"installed"})
        self.fixture(rootful=True)
        self.ctl("start", "podman")
        value = self.wait("podman", {"failed"})
        self.assertEqual("podman-not-rootless", value["reason"])
        self.assertEqual("unverified", value["container_run"])
        self.fixture(rootful=False, fail_on="podman run", failure="run")
        self.ctl("start", "podman")
        value = self.wait("podman", {"failed"})
        self.assertEqual("verified", value["container_info"])
        self.assertEqual("unverified", value["container_run"])
        self.assertNotEqual("ready", value["state"])

    def test_code_uml_bus_reads_one_generation_and_releases_all_handles(self):
        import ctypes as c
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        failure = module["Failure"]
        first = bytes(range(16))
        for state, before, after, expected in (
                (b"active", first, first, first.hex()),
                (b"inactive", b"", b"", None),
                (b"activating", first, first, None),
                (b"active", first, first[::-1], "restart-required"),
                (b"active", b"\0" * 16, b"\0" * 16, "service-not-active"),
                (b"active", first[:15], first[:15], "service-not-active"),
                (b"active", b"", b"", "service-not-active")):
            with self.subTest(state=state, expected=expected):
                sd = mock.Mock()
                buffers = [c.create_string_buffer(v) for v in (before, after)]
                values = iter(zip(buffers, (before, after)))

                def set_pointer(out):
                    c.cast(out, c.POINTER(c.c_void_p))[0] = 1
                    return 0

                def array(message, kind, data, length):
                    self.assertEqual(b"y", kind)
                    buf, value = next(values)
                    c.cast(data, c.POINTER(c.c_void_p))[0] = c.addressof(buf)
                    c.cast(length, c.POINTER(c.c_size_t))[0] = len(value)
                    return 1

                def basic(message, kind, data):
                    self.assertEqual(b"s", kind)
                    c.cast(data, c.POINTER(c.c_char_p))[0] = state
                    return 1

                sd.sd_bus_open_system.side_effect = set_pointer
                sd.sd_bus_is_ready.side_effect = [0, 0, 1]
                sd.sd_bus_process.side_effect = [1, 0]
                sd.sd_bus_wait.return_value = 1
                sd.sd_bus_set_method_call_timeout.return_value = 0
                sd.sd_bus_get_property.side_effect = lambda *args: set_pointer(args[-2])
                sd.sd_bus_message_read_array.side_effect = array
                sd.sd_bus_message_read_basic.side_effect = basic
                with mock.patch.object(c, "CDLL", return_value=sd):
                    if expected in ("service-not-active", "restart-required"):
                        with self.assertRaisesRegex(failure, expected):
                            module["_code_bus_invocation"](time.monotonic() + 1, lambda: None)
                    else:
                        self.assertEqual(expected, module["_code_bus_invocation"](time.monotonic() + 1, lambda: None))
                sd.sd_bus_wait.assert_called_once()
                self.assertTrue(0 < sd.sd_bus_wait.call_args.args[1] <= 50000)
                calls = sd.sd_bus_get_property.call_args_list
                if expected != "service-not-active":
                    self.assertEqual([b"InvocationID", b"ActiveState", b"InvocationID"], [x.args[4] for x in calls])
                for call in calls:
                    self.assertEqual((b"org.freedesktop.systemd1",
                                      b"/org/freedesktop/systemd1/unit/orchestella_2dcode_2dserver_2eservice",
                                      b"org.freedesktop.systemd1.Unit"), call.args[1:4])
                self.assertEqual(len(calls), sd.sd_bus_message_unref.call_count)
                sd.sd_bus_close.assert_called_once()
                sd.sd_bus_unref.assert_called_once()
                budgets = [x.args[1] for x in sd.sd_bus_set_method_call_timeout.call_args_list]
                self.assertEqual(sorted(budgets, reverse=True), budgets)
                self.assertTrue(all(0 < v <= 1000000 for v in budgets))

    def test_code_uml_bus_absent_falls_back_once_but_timeout_and_malformed_state_fail_closed(self):
        import ctypes
        import errno
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.testing, ctl.job = False, None
        ctl.is_uml_runtime = mock.Mock(return_value=True)
        ctl.distro = mock.Mock(return_value=dict(distro="debian", distro_version="13", architecture="arm64"))
        ctl.run = mock.Mock(return_value=(0, "ActiveState=active\nInvocationID=" + "a" * 32 + "\n"))
        with mock.patch.object(ctypes, "CDLL", side_effect=FileNotFoundError(errno.ENOENT, "absent")):
            self.assertEqual("a" * 32, ctl.code_invocation())
            self.assertEqual(1, ctl.run.call_count)
            self.assertTrue(0.82 < ctl.run.call_args.kwargs["timeout"] <= 1)
        ctl.run.reset_mock()
        for err in (errno.ENOMEM, errno.EACCES):
            with mock.patch.object(ctypes, "CDLL", side_effect=OSError(err, "unavailable")):
                with self.assertRaisesRegex(module["Failure"], "command-failed"):
                    ctl.code_invocation()
        sd = mock.Mock()
        with mock.patch.object(ctypes, "CDLL", return_value=sd):
            for err, reason in ((errno.ETIMEDOUT, "command-timeout"), (errno.EIO, "command-failed")):
                sd.sd_bus_open_system.return_value = -err
                with self.assertRaisesRegex(module["Failure"], reason):
                    ctl.code_invocation()
            with self.assertRaisesRegex(module["Failure"], "command-timeout"):
                ctl.code_invocation(time.monotonic() - 1)
            sd.sd_bus_open_system.side_effect = lambda out: setattr(out._obj, "value", 1) or 0
            sd.sd_bus_is_ready.return_value = 0
            sd.sd_bus_process.return_value = 0
            sd.sd_bus_wait.return_value = 0
            with mock.patch.object(time, "monotonic", side_effect=lambda: 2 if sd.sd_bus_wait.called else 0):
                with self.assertRaisesRegex(module["Failure"], "command-timeout"):
                    ctl.code_invocation()
            sd.sd_bus_get_property.assert_not_called()
            sd.sd_bus_close.assert_called_once()
            sd.sd_bus_unref.assert_called_once()
            with mock.patch.object(ctl, "check_cancel", side_effect=[None, None, module["Cancelled"]()]):
                with self.assertRaises(module["Cancelled"]):
                    ctl.code_invocation()
            self.assertEqual(2, sd.sd_bus_close.call_count)
        ctl.run.assert_not_called()
        ctl.is_uml_runtime.return_value = False
        with mock.patch.object(ctypes, "CDLL", side_effect=AssertionError):
            self.assertEqual("a" * 32, ctl.code_invocation())
            self.assertEqual(0.7, ctl.run.call_args.kwargs["timeout"])

    def test_code_uml_start_timeout_retries_within_deadline_never_changes_generation(self):
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        failure = module["Failure"]
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.job = None
        ctl._uml_code_bus = mock.Mock(return_value=True)
        ctl.testing = False
        ctl.listener_present = mock.Mock(return_value=True)
        ctl.code_health = mock.Mock()
        ctl.code_invocation = mock.Mock(side_effect=[failure("command-timeout"), "a" * 32, "a" * 32])
        deadline = time.monotonic() + 3
        self.assertEqual("a" * 32, ctl._verify_code_start(deadline))
        self.assertEqual([mock.call(deadline)] * 3, ctl.code_invocation.call_args_list)
        ctl.code_health.assert_called_once()
        for values in ([None], ["a" * 32, "b" * 32], ["a" * 32, failure("command-timeout"), "b" * 32]):
            ctl.code_invocation = mock.Mock(side_effect=values)
            with self.assertRaisesRegex(failure, "service-not-active"):
                ctl._verify_code_start(time.monotonic() + 3)
        ctl.code_invocation = mock.Mock(side_effect=module["Cancelled"]())
        with self.assertRaises(module["Cancelled"]):
            ctl._verify_code_start(time.monotonic() + 3)
        ctl.code_invocation = mock.Mock(return_value="a" * 32)
        ctl.code_health = mock.Mock(side_effect=failure("code-server-auth-failed"))
        with self.assertRaisesRegex(failure, "code-server-auth-failed"):
            ctl._verify_code_start(time.monotonic() + 3)
        ctl.code_health.assert_called_once()
        ctl.code_health = mock.Mock()
        with mock.patch.object(time, "monotonic", side_effect=lambda: 2 if ctl.code_health.called else 0):
            with self.assertRaisesRegex(failure, "command-timeout"):
                ctl._verify_code_start(1)
        # QEMU must preserve the pre-existing initial timeout and authentication retry rules.
        ctl._uml_code_bus.return_value = False
        ctl.code_invocation = mock.Mock(side_effect=failure("command-timeout"))
        with self.assertRaisesRegex(failure, "command-timeout"):
            ctl._verify_code_start(time.monotonic() + 3)
        ctl.code_invocation.assert_called_once_with()
        ctl.code_invocation = mock.Mock(return_value="a" * 32)
        ctl.code_health = mock.Mock(side_effect=[failure("code-server-auth-failed"), None])
        self.assertEqual("a" * 32, ctl._verify_code_start(time.monotonic() + 3))
        self.assertEqual(2, ctl.code_health.call_count)

    def test_code_uml_only_explicit_upgrade_changes_exact_old_unit_and_keeps_default_history(self):
        self.code_archive()
        self.ctl("install", "code-server")
        self.wait("code-server", {"installed"}, require_inactive=True)
        unit = self.root / "etc/systemd/system/orchestella-code-server.service"
        original = unit.read_bytes()
        self.assertNotIn(b"--user-data-dir", original)
        self._configure_uml_baseline()
        home = self.root / "home/orchestella"
        config = home / ".config/code-server/config.yaml"
        credentials = config.read_bytes()
        history = home / ".local/share/code-server/coder.json"
        history.parent.mkdir(parents=True)
        history.write_bytes(b'{"query":{"folder":"/previous"}}')
        (self.root / "code-server.tar.gz").unlink()
        self.assertEqual("editor-upgrade-required", self.ctl("probe", "code-server")[1]["reason"])
        self.assertEqual(original, unit.read_bytes())
        self.fixture(stale_unit=True)
        self.ctl("install", "code-server")
        failed = self.wait("code-server", {"failed"}, require_inactive=True)
        self.assertEqual("unit-reload-failed", failed["reason"])
        self.assertEqual("unit-reload-failed", self.ctl("probe", "code-server")[1]["reason"])
        self.assertEqual(original, unit.read_bytes())
        self.fixture(stale_unit=False)
        self.ctl("install", "code-server")
        self.wait("code-server", {"installed"}, require_inactive=True)
        self.assertTrue(self.ctl("probe", "code-server")[1]["editor_unit_current"])
        managed = "/" + (home / ".orchestella-code-server").relative_to(self.root).as_posix()
        self.assertIn("--ignore-last-opened --user-data-dir " + managed, unit.read_text())
        self.assertEqual(original, (self.root / "var/lib/orchestella/features/code-server-before-workspace.service").read_bytes())
        self.assertEqual(credentials, config.read_bytes())
        self.assertEqual(b'{"query":{"folder":"/previous"}}', history.read_bytes())
        modified = original + b"# local override\n"
        unit.write_bytes(modified)
        self.assertNotEqual(0, self.ctl("install", "code-server")[0])
        self.assertEqual(modified, unit.read_bytes())

    @unittest.skipUnless(os.name == "posix", "requires Unix symlinks")
    def test_code_editor_rejects_linked_identity_parents(self):
        from types import SimpleNamespace
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        for relative in ("etc", "etc/orchestella", "etc/orchestella/instance-user"):
            path = self.root / relative
            moved = path.rename(path.with_name(path.name + "-old"))
            path.symlink_to(moved)
            ctl = module["Controller"](SimpleNamespace(test_root=self.root, test_runner="unused",
                                                       profile="code-server", worker=False, action="status"))
            with self.assertRaisesRegex(module["Failure"], "unsafe-instance-identity"):
                _ = ctl.username
            path.unlink()
            moved.rename(path)

    @unittest.skipUnless(os.name == "posix", "requires Unix symlinks")
    def test_code_editor_data_is_not_a_link_to_default_settings(self):
        from types import SimpleNamespace
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        ctl = module["Controller"](SimpleNamespace(test_root=self.root, test_runner="unused",
                                                   profile="code-server", worker=False, action="status"))
        directory = self.root / "home/orchestella/.orchestella-code-server"
        directory.symlink_to(self.root)
        with self.assertRaisesRegex(module["Failure"], "unsafe-directory"):
            ctl.editor_data()
        directory.unlink()
        directory.mkdir()
        (directory / "coder.json").symlink_to(self.root / "fixture.json")
        with self.assertRaisesRegex(module["Failure"], "unsafe-directory"):
            ctl.editor_data()

    def test_code_uml_auth_check_never_reopens_the_last_folder(self):
        import http.client
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        ctl = module["Controller"].__new__(module["Controller"])
        ctl.job, ctl.testing, ctl.profile = None, False, "code-server"
        ctl.directory = self.root
        suffix = "a" * 32
        (self.root / "code-server-cookie.json").write_text(json.dumps({"suffix": suffix}))
        ctl.credentials = mock.Mock(return_value=("synthetic", "same"))
        ctl.code_port = mock.Mock(return_value=8080)
        paths = []

        def respond():
            request = http.return_value.request.call_args
            method, path = request.args
            headers = request.kwargs["headers"]
            paths.append((method, path))
            status, response, body = 302, [], b""
            if path == "/healthz":
                status, body = 200, b'{"status":"alive"}'
            elif method == "POST" and path == "/login":
                response = [("Set-Cookie", "code-server-session-" + suffix + "=synthetic")]
            elif "Cookie" in headers:
                if path == "/?ew=true":
                    status, body = 200, b"vscode workbench"
                else:
                    response = [("Location", "/?folder=%2Fprevious")]
            return mock.Mock(status=status, length=len(body), read=lambda _: body, getheaders=lambda: response)

        with mock.patch.object(http.client, "HTTPConnection") as http:
            http.return_value.getresponse.side_effect = respond
            ctl.code_health(time.monotonic() + 120, "same")
            self.assertEqual([("GET", "/"), ("GET", "/healthz"), ("POST", "/login"),
                              ("GET", "/?ew=true")], paths)
            for path in ("/?folder=/previous", "/?ew=true&folder=/previous", "/?ew=true#other"):
                with self.assertRaisesRegex(module["Failure"], "unsafe-health-endpoint"):
                    ctl.http("GET", path, 8080, {"Cookie": "synthetic"}, deadline=time.monotonic() + 30)

    def test_code_uml_only_one_login_after_listener_even_if_authentication_times_out(self):
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.job, ctl.testing = None, False
        ctl.code_invocation = mock.Mock(return_value="a" * 32)
        ctl.listener_present = mock.Mock(side_effect=[False, True])
        ctl.code_health = mock.Mock(side_effect=module["Failure"]("command-timeout"))
        deadline = time.monotonic() + 2
        with self.assertRaisesRegex(module["Failure"], "command-timeout"):
            ctl._verify_uml_code_start(deadline, "same")
        self.assertEqual(2, ctl.listener_present.call_count)
        ctl.code_health.assert_called_once_with(deadline, "same")

    @unittest.skipUnless(sys.platform.startswith("linux"), "uses the Linux guest worker timer")
    def test_code_uml_http_timeout_never_exceeds_stage_or_remaining_budget(self):
        import http.client
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.job, ctl.testing, ctl.profile = None, False, "code-server"
        # For these clock readings, (now + budget) - now rounds above budget.
        for now, method, path, headers, budget in [
                (4.036, "GET", "/", {}, 12), (3.018, "GET", "/healthz", {}, 5),
                (1.001, "POST", "/login", {}, 15), (2.002, "GET", "/?ew=true", {"Cookie": "synthetic"}, 30)]:
            with self.subTest(budget=budget), mock.patch.object(time, "monotonic", return_value=now), \
                    mock.patch.object(http.client, "HTTPConnection") as connection:
                response = connection.return_value.getresponse.return_value
                response.status, response.length, response.getheaders.return_value = 200, 2, []
                response.read.return_value = b"ok"
                for remaining, expected in [(120, budget), (0.25, 0.25)]:
                    self.assertEqual(200, ctl.http(method, path, 8080, headers, deadline=now + remaining)[0])
                    self.assertEqual(expected, connection.call_args.kwargs["timeout"])
                with self.assertRaisesRegex(module["Failure"], "command-timeout"):
                    ctl.http(method, path, 8080, headers, deadline=now)
                self.assertEqual(2, connection.call_count)
                self.assertEqual(2, connection.return_value.close.call_count)

    @unittest.skipUnless(sys.platform.startswith("linux"), "uses the Linux guest worker timer")
    def test_code_uml_http_stage_limits_wall_time_and_cancellation(self):
        import signal
        import http.client
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.job, ctl.testing, ctl.profile = None, False, "code-server"
        original = signal.getsignal(signal.SIGALRM)
        with mock.patch.object(http.client, "HTTPConnection") as http:
            response = http.return_value.getresponse.return_value
            response.status, response.length, response.getheaders.return_value = 200, 2, []
            response.read.return_value = b"ok"
            for method, path, headers, budget in [
                    ("GET", "/", {}, 12), ("GET", "/healthz", {}, 5), ("POST", "/login", {}, 15),
                    ("GET", "/", {"Cookie": "synthetic"}, 30)]:
                self.assertEqual(200, ctl.http(method, path, 8080, headers, deadline=time.monotonic()+120)[0])
                self.assertTrue(budget-1 < http.call_args.kwargs["timeout"] <= budget)
            ctl.http("POST", "/login", 8080)
            self.assertEqual(1, http.call_args.kwargs["timeout"])
            response.read.side_effect = lambda _: time.sleep(2) or b"ok"
            start = time.monotonic()
            with self.assertRaisesRegex(module["Failure"], "command-timeout"):
                ctl.http("GET", "/", 8080, deadline=start+0.10)
            self.assertLess(time.monotonic()-start, 1.5)
            start = time.monotonic()
            def cancel():
                if time.monotonic()-start >= 0.08:
                    raise module["Cancelled"]()
            ctl.check_cancel = cancel
            with self.assertRaises(module["Cancelled"]):
                ctl.http("POST", "/login", 8080, deadline=start+60)
            self.assertLess(time.monotonic()-start, 1.5)
            self.assertEqual(7, http.return_value.close.call_count)
        self.assertEqual(original, signal.getsignal(signal.SIGALRM))
        self.assertEqual((0, 0), signal.getitimer(signal.ITIMER_REAL))

    def test_code_uml_unavailable_read_allows_stop_but_never_open(self):
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl._uml_code_bus = mock.Mock(return_value=True)
        ctl._reconcile_if_unchanged = mock.Mock(side_effect=lambda _, **changes: changes)
        stored = dict(state="ready", installed=True, generation="g", authenticationConfigured=True,
                      health="authenticated-http", code_invocation="a" * 32)
        for reason in ("command-failed", "command-timeout"):
            ctl.code_invocation = mock.Mock(side_effect=module["Failure"](reason))
            denied = ctl._code_status(stored, None)
            self.assertEqual("failed", denied["state"])
            self.assertEqual("none", denied["generation"])
            self.assertEqual("verification-pending", denied["phase"])
            self.assertFalse(denied["authenticationConfigured"])
            self.assertTrue(denied["installed"])
            self.assertEqual("ready", stored["state"])
            ctl._reconcile_if_unchanged.assert_not_called()
        ctl.port_open = mock.Mock(return_value=True)
        ctl.code_port = mock.Mock(return_value=8080)
        ctl.code_invocation = mock.Mock(return_value="a" * 32)
        self.assertEqual(stored, ctl._code_status(stored, None))
        for value, reason in ((None, "service-not-active"), ("b" * 32, "restart-required")):
            ctl.code_invocation = mock.Mock(return_value=value)
            invalid = ctl._code_status(stored, None)
            self.assertEqual(reason, invalid["reason"])
            self.assertFalse(invalid["authenticationConfigured"])
            self.assertEqual("none", invalid["generation"])
            self.assertEqual("failed", invalid["state"])
        self.assertEqual(2, ctl._reconcile_if_unchanged.call_count)

    def test_code_invalid_http_and_non_object_health_are_controlled_failures(self):
        import http.client
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        controller = module["Controller"]
        ctl = controller.__new__(controller)
        ctl.testing, ctl.job = False, None
        ctl.profile = "code-server"
        ctl.credentials = mock.Mock(return_value="temporary")
        for error in (http.client.BadStatusLine("invalid"), http.client.IncompleteRead(b"partial")):
            with mock.patch.object(http.client, "HTTPConnection") as connection:
                connection.return_value.getresponse.side_effect = error
                with self.assertRaisesRegex(module["Failure"], "code-server-unhealthy"):
                    ctl.code_health()
                connection.return_value.close.assert_called_once()
        with mock.patch.object(http.client, "HTTPConnection") as connection:
            response = connection.return_value.getresponse.return_value
            response.length, response.read.return_value = 123, b"workbench"
            with self.assertRaisesRegex(module["Failure"], "code-server-unhealthy"):
                ctl.code_health()
            connection.return_value.close.assert_called_once()
        for body in (b"[]", b"true", b"null", b"1"):
            ctl.http = mock.Mock(side_effect=[(302, {}, b""), (200, {}, body)])
            with self.assertRaisesRegex(module["Failure"], "code-server-unhealthy"):
                ctl.code_health()
            self.assertEqual(2, ctl.http.call_count)

    def test_code_uml_authentication_pins_config_and_probe_does_not_persist_read_failure(self):
        from types import SimpleNamespace
        module = runpy.run_path(str(FEATURES / "profilectl.py"))
        ctl = module["Controller"](SimpleNamespace(test_root=self.root, test_runner="unused",
                                                   profile="code-server", worker=False, action="status"))
        self.code_archive()
        pin = ctl.code_pin()
        config = self.root / "home/orchestella/.config/code-server/config.yaml"
        config.parent.mkdir(parents=True)
        config.write_text("bind-addr: 127.0.0.1:8080\nauth: password\ncert: false\npassword: " +
                          hashlib.sha256(os.urandom(32)).hexdigest() + "\n", encoding="utf-8")
        original = config.read_bytes()
        digest = hashlib.sha256(original).hexdigest()
        installed = self.root / "opt/orchestella/code-server" / pin["version"]
        installed.mkdir(parents=True)
        (installed / ".orchestella-input.json").write_text(json.dumps(dict(sha256=pin["sha256"])))
        ctl.run = mock.Mock(return_value=(0, ""))
        ctl._uml_code_bus = mock.Mock(return_value=True)
        ctl.listener_present = mock.Mock(return_value=True)
        ctl.code_invocation = mock.Mock(return_value="a" * 32)
        ctl.port_open = mock.Mock(return_value=True)
        ctl.save(state="starting", installed=True, generation="a" * 32)
        with mock.patch.object(ctl, "code_health", side_effect=lambda *_: config.write_bytes(original + b"# changed\n")):
            with self.assertRaisesRegex(module["Failure"], "auth-unverified"):
                ctl.start_code()
        self.assertNotEqual("ready", ctl.state()["state"])
        with self.assertRaisesRegex(module["Failure"], "auth-unverified"):
            ctl.code_health(expected_config=digest)
        config.write_bytes(original)
        with mock.patch.object(ctl, "code_health") as health:
            ctl.start_code()
            self.assertEqual(digest, health.call_args.args[1])
        for action in ("status", "probe"):
            ctl.options.action = action
            with mock.patch.object(ctl, "code_invocation", side_effect=module["Failure"]("command-timeout")):
                denied, rc = ctl.command()
                self.assertEqual((0, "failed", True, "none"), (rc, denied["state"], denied["installed"], denied["generation"]))
                self.assertFalse(denied["authenticationConfigured"])
                self.assertFalse(denied.get("runtime_verified", False))
            recovered, rc = ctl.command()
            self.assertEqual((0, "ready", "a" * 32), (rc, recovered["state"], recovered["generation"]))
            self.assertTrue(recovered["authenticationConfigured"])

    def test_code_same_boot_restart_requires_fresh_authentication(self):
        self.code_archive()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            self.fixture(http_port=available.getsockname()[1])
        try:
            self.ctl("install", "code-server")
            self.wait("code-server", {"installed"})
            self.ctl("start", "code-server")
            first = self.wait("code-server", {"ready"})
            for action in ("status", "probe") * 2:
                rc, active = self.ctl(action, "code-server")
                self.assertEqual(0, rc)
                self.assertEqual("ready", active["state"])
                self.assertTrue(active["authenticationConfigured"])
                self.assertEqual(first["generation"], active["generation"])
                self.assertNotIn("code_invocation", active)
                if action == "probe":
                    self.assertTrue(active["runtime_verified"])
            self.ctl("expose", "code-server")
            self.assertTrue(self.wait("code-server", {"ready"})["exposed"])
            # Same boot, active unit and reachable port, different systemd invocation.
            self.fixture(code_invocation="b" * 32)
            _, stale = self.ctl("status", "code-server")
            self.assertEqual("installed", stale["state"])
            self.assertEqual("restart-required", stale["reason"])
            self.assertEqual("unverified", stale["health"])
            self.assertFalse(stale["authenticationConfigured"])
            self.assertFalse(stale["exposed"])
            self.assertEqual("none", stale["generation"])
            self.ctl("start", "code-server")
            fresh = self.wait("code-server", {"ready"})
            self.assertNotEqual(first["generation"], fresh["generation"])
            self.assertFalse(fresh["exposed"])
            self.fixture(code_invocation="c" * 32)
            self.ctl("start", "code-server")
            restarted = self.wait("code-server", {"ready"}, require_inactive=True)
            self.assertNotEqual(fresh["generation"], restarted["generation"])
            services = json.loads((self.root / "fixture.json").read_text())["services"]
            services["orchestella-code-server.service"] = False
            self.fixture(services=services)
            _, stopped = self.ctl("status", "code-server")
            self.assertEqual("service-not-active", stopped["reason"])
            self.assertFalse(stopped["authenticationConfigured"])
            self.ctl("start", "code-server")
            conflict = self.wait("code-server", {"failed"}, require_inactive=True)
            self.assertEqual("port-conflict", conflict["reason"])
        finally:
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed", "failed"})

    def test_code_active_unit_without_loopback_loses_readiness(self):
        self.code_archive()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            port = available.getsockname()[1]
        self.fixture(http_port=port)
        try:
            self.ctl("install", "code-server")
            self.wait("code-server", {"installed"})
            self.ctl("start", "code-server")
            self.wait("code-server", {"ready"})
            self.ctl("expose", "code-server")
            self.assertTrue(self.wait("code-server", {"ready"}, require_inactive=True)["exposed"])
            # Keep the same active invocation but simulate a refused backend connection.
            with socket.socket() as closed:
                closed.bind(("127.0.0.1", 0))
                self.fixture(http_port=closed.getsockname()[1])
                _, stale = self.ctl("status", "code-server")
                self.assertEqual("failed", stale["state"])
                self.assertEqual("code-server-unhealthy", stale["reason"])
                self.assertEqual("unverified", stale["health"])
                self.assertEqual("none", stale["generation"])
                self.assertFalse(stale["authenticationConfigured"])
                self.assertFalse(stale["exposed"])
                services = json.loads((self.root / "fixture.json").read_text())["services"]
                self.assertFalse(services["orchestella-code-server-relay.service"])
        finally:
            self.fixture(http_port=port)
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed", "failed"})

    def test_code_authenticated_http_listener_lifecycle_and_tamper(self):
        self.code_archive()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            port = available.getsockname()[1]
        self.fixture(http_port=port)
        try:
            self.ctl("install", "code-server")
            self.wait("code-server", {"installed"})
            self.ctl("start", "code-server")
            value = self.wait("code-server", {"ready", "failed"})
            self.assertEqual("ready", value["state"])
            self.assertTrue(value["authenticationConfigured"])
            self.assertEqual("authenticated-http", value["health"])
            with socket.create_connection(("127.0.0.1", port), timeout=1):
                pass
            rc, repeated = self.ctl("start", "code-server")
            self.assertEqual(value["generation"], repeated["generation"])
            yaml = self.root / "home/orchestella/.config/code-server/config.yaml"
            old = yaml.read_text()
            yaml.write_text(old.replace("auth: password", "auth: none"))
            rc, value = self.ctl("status", "code-server")
            self.assertEqual("auth-unverified", value["reason"])
            self.assertFalse(value["authenticationConfigured"])
            rc, value = self.ctl("expose", "code-server")
            self.assertNotEqual(0, rc)
            self.assertEqual("auth-unverified", value["reason"])
            yaml.write_text(old)
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed"})
            with self.assertRaises(OSError):
                socket.create_connection(("127.0.0.1", port), timeout=0.3)
            self.assertFalse((self.root / "run/user/1000/orchestella/code-server-relay.json").exists())
        finally:
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed", "failed"})

    def test_disk_full_and_missing_packages_do_not_install_or_start(self):
        self.fixture(free_bytes=0)
        self.ctl("install", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("disk-full", value["reason"])
        commands = (self.root / "commands.jsonl").read_text()
        self.assertNotIn("apt-get", commands)
        self.fixture(free_bytes=3 << 30, missing_packages=["labwc"])
        self.ctl("install", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("dependency-missing", value["reason"])
        self.assertFalse(value["installed"])

    def test_cancelled_install_holds_global_lock_until_child_stops(self):
        self.fixture(delay_on="apt-get update", delay_seconds=5)
        before = time.monotonic()
        rc, first = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertLess(time.monotonic() - before, 2)
        rc, repeated = self.ctl("install", "desktop-labwc")
        self.assertEqual(first["job_id"], repeated["job_id"])
        rc, denied = self.ctl("install", "podman")
        self.assertNotEqual(0, rc)
        self.assertEqual("busy", denied["reason"])
        rc, value = self.ctl("cancel", "desktop-labwc")
        self.assertEqual(0, rc)
        self.wait("desktop-labwc", {"cancelled"})
        deadline = time.monotonic() + 3
        while (self.root / "var/lib/orchestella/features/install.lock").exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertFalse((self.root / "var/lib/orchestella/features/install.lock").exists())
        self.fixture(delay_on="")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})

    def test_baseline_wait_and_cancel_never_race_package_manager(self):
        baseline = self.root / "var/lib/orchestella/provision/state"
        baseline.write_text("version=2\nstatus=running\n")
        self.ctl("install", "desktop-labwc")
        time.sleep(0.15)
        rc, value = self.ctl("status", "desktop-labwc")
        self.assertEqual("waiting-for-base", value["phase"])
        self.assertFalse((self.root / "commands.jsonl").exists())
        self.ctl("cancel", "desktop-labwc")
        self.wait("desktop-labwc", {"cancelled"})

    def test_user_configs_preserved_and_only_owned_units_upgraded(self):
        legacy_inputs = json.loads((FEATURES / "inputs.json").read_text())
        legacy_inputs["units_version"] = 1
        (self.root / "inputs.json").write_text(json.dumps(legacy_inputs))
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        config = self.root / "home/orchestella/.config/labwc/rc.xml"
        config.write_text("<labwc_config><!-- user choice --></labwc_config>\n")
        inputs = json.loads((FEATURES / "inputs.json").read_text())
        inputs["units_version"] = 3
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"installed"})
        self.assertEqual(3, state["units_version"])
        self.assertIn("user choice", config.read_text())
        unit = self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service"
        self.assertTrue(unit.read_text().startswith("# Orchestella owned unit schema=3"))
        # DW-03: user-manager units run as the owning user and never carry User=/Group=.
        self.assertNotIn("User=", unit.read_text())
        self.assertNotIn("Group=", unit.read_text())
        self.assertNotIn("no-sandbox", unit.read_text())
        self.assertFalse((self.root / "etc/systemd/system/orchestella-desktop-compositor.service").exists())
        inputs["units_version"] = 4
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        unit.write_text("# foreign unit\nExecStart=/bin/false\n")
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("unit-collision", state["reason"])
        self.assertTrue(unit.read_text().startswith("# foreign unit"))

    def test_missing_protocol_or_capture_failure_cannot_confirm_frame(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.fixture(missing_protocol=True)
        self.ctl("start", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("wayland-protocol-unavailable", value["reason"])
        self.assertFalse(value["input"]["keyboard"])
        self.fixture(missing_protocol=False, fail_on="grim -t", failure="capture")
        self.ctl("start", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("capture-unverified", value["reason"])
        rc, value = self.ctl("confirm-frame", "desktop-labwc", value["generation"])
        self.assertNotEqual(0, rc)
        self.assertFalse(value["input"]["pointer"])

    def test_signed_python_bootstrap_waits_for_baseline_and_is_queryable(self):
        runner = FEATURES / "tests/fake-runner.py"
        os.chmod(runner, 0o755)
        def shell(action):
            args = ["bash", str(FEATURES / "bootstrap-python.sh"), "--test-root", self.root.as_posix(),
                    "--test-runner", runner.as_posix(), action, "desktop-labwc"]
            result = subprocess.run(args, capture_output=True, text=True, timeout=5,
                                    env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
            self.assertEqual("", result.stderr)
            return result.returncode, json.loads(result.stdout)
        baseline = self.root / "var/lib/orchestella/provision/state"
        baseline.write_text("version=2\nstatus=running\n")
        rc, value = shell("start")
        self.assertEqual(0, rc)
        self.assertEqual("waiting-for-base", value["phase"])
        self.assertFalse((self.root / "commands.jsonl").exists())
        rc, value = shell("status")
        self.assertEqual("installing", value["state"])
        baseline.write_text("version=2\nstatus=ready\n")
        state = self.wait("desktop-labwc", {"installed", "failed"})
        self.assertEqual("installed", state["state"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        bootstrap = next(cmd for cmd in commands if "install" in cmd and cmd[-1] == "python3")
        self.assertIn("APT::Get::AllowUnauthenticated=false", bootstrap)
        self.assertFalse((self.root / "var/lib/orchestella/features/python-bootstrap.lock").exists())

    def test_podman_acceptance_checks_dns_tls_volume_port_then_removes_probe(self):
        self.ctl("install", "podman")
        self.wait("podman", {"installed"})
        self.ctl("start", "podman")
        state = self.wait("podman", {"ready", "failed"})
        self.assertEqual("ready", state["state"])
        for key in ("container_info", "container_run", "container_dns", "container_tls", "container_volume", "container_port"):
            self.assertEqual("verified", state[key])
        fixture = json.loads((self.root / "fixture.json").read_text())
        self.assertEqual({}, fixture.get("containers"))
        with self.assertRaises(OSError):
            socket.create_connection(("127.0.0.1", fixture["podman_port"]), timeout=0.3)
        commands = (self.root / "commands.jsonl").read_text()
        self.assertNotIn(":latest", commands)
        self.assertIn("sha256:", commands)
        self.assertIn("slirp4netns", commands)
        self.assertIn("unshare", commands)

    def test_unknown_distro_untrusted_sources_and_corrupt_state_fail_closed(self):
        (self.root / "etc/os-release").write_text('ID=ubuntu\nVERSION_ID="24.04"\n')
        rc, value = self.ctl("probe", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("unsupported-distro", value["reason"])
        (self.root / "etc/os-release").write_text('ID=debian\nVERSION_ID="13"\n')
        sources = self.root / "etc/apt"
        sources.mkdir()
        (sources / "sources.list").write_text("deb [trusted=yes] https://example.invalid/ signed main\n")
        self.ctl("install", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("unsafe-package-source", value["reason"])
        self.assertNotIn("apt-get", (self.root / "commands.jsonl").read_text())
        (self.root / "var/lib/orchestella/features/desktop-labwc.json").write_text("{broken")
        rc, value = self.ctl("status", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("corrupt-state", value["reason"])

    def test_archive_paths_and_unknown_download_endpoints_refused_before_extract(self):
        inputs = self.code_archive()
        inputs["code_server"]["url"] = "https://evil.invalid/code-server.tar.gz"
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "code-server")
        value = self.wait("code-server", {"failed"}, require_inactive=True)
        self.assertEqual("invalid-input-pin", value["reason"])
        self.assertFalse((self.root / "commands.jsonl").exists())
        inputs = self.code_archive()
        archive = self.root / "code-server.tar.gz"
        with tarfile.open(archive, "w:gz") as tar:
            entry = tarfile.TarInfo("../../escape")
            entry.size = 4
            tar.addfile(entry, io.BytesIO(b"fail"))
        inputs["code_server"]["size"] = archive.stat().st_size
        inputs["code_server"]["sha256"] = hashlib.sha256(archive.read_bytes()).hexdigest()
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "code-server")
        value = self.wait("code-server", {"failed"})
        self.assertEqual("unsafe-input-archive", value["reason"])
        self.assertFalse(value["installed"])
        self.assertFalse((self.root.parent / "escape").exists())

    def test_display_relay_restarts_clean_eof_and_resize_invalidates_old_frame(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        relay = (self.root / "etc/systemd/system/orchestella-display-relay.service").read_text()
        self.assertIn("Restart=always\nRestartSec=2", relay)
        self.assertIn("KillMode=control-group", relay)
        self.assertNotIn("[Install]", relay)
        # DW-03: the wayvnc dependency cannot cross the manager boundary once
        # wayvnc became a user unit; readiness is sequenced by start instead.
        self.assertNotIn("orchestella-desktop-wayvnc.service", relay)
        self.ctl("start", "desktop-labwc")
        before = self.wait("desktop-labwc", {"awaiting-frame"})
        rc, value = self.ctl("resize", "desktop-labwc", "4096", "4096", "1")
        self.assertNotEqual(0, rc)
        self.assertEqual("invalid-display-size", value["reason"])
        rc, value = self.ctl("resize", "desktop-labwc", "1280", "720", "1")
        self.assertEqual(0, rc)
        self.assertNotEqual(before["generation"], value["generation"])
        self.wait("desktop-labwc", {"awaiting-frame"})
        rc, value = self.ctl("confirm-frame", "desktop-labwc", before["generation"])
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", value["reason"])

    def test_desktop_units_are_persistent_user_units_with_linger(self):
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"installed"})
        self.assertEqual(3, state["units_version"])
        user_dir = self.root / "home/orchestella/.config/systemd/user"
        compositor = (user_dir / "orchestella-desktop-compositor.service").read_text()
        wayvnc = (user_dir / "orchestella-desktop-wayvnc.service").read_text()
        self.assertTrue(compositor.startswith("# Orchestella owned unit schema=3"))
        self.assertIn("WLR_BACKENDS=headless", compositor)
        self.assertIn("UnsetEnvironment=DISPLAY XAUTHORITY", compositor)
        self.assertIn("WLR_XWAYLAND=/bin/false", compositor)
        self.assertIn("GDK_BACKEND=wayland", compositor)
        self.assertIn("QT_QPA_PLATFORM=wayland", compositor)
        self.assertIn("SDL_VIDEODRIVER=wayland", compositor)
        self.assertIn("feature-session.py desktop-apps", compositor)
        self.assertIn("Requires=orchestella-desktop-compositor.service", wayvnc)
        self.assertIn("BindsTo=orchestella-desktop-compositor.service", wayvnc)
        # The root relays stay persistent system units; wayvnc-name dependencies
        # cannot cross the manager boundary (DW-03).
        relay = (self.root / "etc/systemd/system/orchestella-display-relay.service").read_text()
        self.assertIn("display-relay.py --user orchestella", relay)
        self.assertNotIn("orchestella-desktop-wayvnc.service", relay)
        self.assertIn("audio-relay.py --user orchestella", (self.root / "etc/systemd/system/orchestella-audio-relay.service").read_text())
        self.assertFalse((self.root / "etc/systemd/system/orchestella-desktop-compositor.service").exists())
        self.assertFalse((self.root / "etc/systemd/system/orchestella-desktop-wayvnc.service").exists())
        # DW-04: the fixed 9104 PulseAudio endpoint ships with the profile.
        self.assertIn("port=9104", (self.root / "home/orchestella/.config/pulse/default.pa").read_text())
        self.assertEqual("autospawn = no\n", (self.root / "home/orchestella/.config/pulse/client.conf").read_text())
        pulse_unit = (user_dir / "orchestella-desktop-pulseaudio.service").read_text()
        self.assertIn("feature-session.py pulseaudio", pulse_unit)
        self.assertIn("Conflicts=pulseaudio.socket pulseaudio.service", pulse_unit)
        self.assertIn("Restart=always", pulse_unit)
        commands = (self.root / "commands.jsonl").read_text()
        self.assertIn('"enable-linger"', commands)
        self.assertNotIn('"xwayland"', commands)
        self.assertIn('"show-user"', commands)
        self.assertIn('"daemon-reload"', commands)
        user_reloads = [json.loads(line) for line in commands.splitlines()
                        if json.loads(line)[:1] == ["runuser"] and "daemon-reload" in json.loads(line)]
        self.assertEqual(1, len(user_reloads))

    def test_linger_failure_is_honest_and_recoverable(self):
        self.fixture(fail_linger=True)
        self.ctl("install", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("linger-enable-failed", value["reason"])
        self.assertFalse(value["installed"])
        self.assertTrue((self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").exists())
        # enable-linger succeeds but logind does not actually persist the flag:
        # the Linger=yes proof must still fail the install.
        self.fixture(fail_linger="", linger_untracked=True)
        self.ctl("install", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("linger-enable-failed", value["reason"])
        self.fixture(linger_untracked=False)
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"installed"})
        self.assertEqual("installed", state["state"])

    def test_desktop_lifecycle_routes_user_units_through_user_manager(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.ctl("start", "desktop-labwc")
        self.wait("desktop-labwc", {"awaiting-frame"})
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        user_sessions = [call for call in commands if call[:1] == ["runuser"]]
        self.assertTrue(user_sessions)
        self.assertTrue(all(call[call.index("--user") + 1] == "orchestella" for call in user_sessions))
        compositor_starts = [call for call in user_sessions
                             if call[-1] == "orchestella-desktop-compositor.service" and call[-2] == "start"]
        self.assertEqual(1, len(compositor_starts))
        self.assertIn("systemctl", compositor_starts[0])
        self.assertIn("--user", compositor_starts[0])
        # The compositor is never started against the root manager.
        self.assertFalse([call for call in commands if call[0] == "systemctl"
                          and call[-1] == "orchestella-desktop-compositor.service"])
        # The display relay remains a root system unit started by the system manager.
        self.assertTrue([call for call in commands if call[0] == "systemctl"
                         and call[-1] == "orchestella-display-relay.service"])
        self.ctl("stop", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        stops = [call for call in commands if call[0] == "systemctl" and call[-1] == "orchestella-display-relay.service"
                 and call[1] == "stop"]
        user_stops = [call for call in commands if call[:1] == ["runuser"]
                      and call[-1] == "orchestella-desktop-compositor.service" and call[-2] == "stop"]
        self.assertTrue(stops)
        self.assertTrue(user_stops)

    def test_upgrade_retires_legacy_system_desktop_units(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        # Model a pre-DW-03 device whose compositor/wayvnc lived in the root manager.
        legacy = self.root / "etc/systemd/system"
        legacy.mkdir(exist_ok=True)
        (legacy / "orchestella-desktop-compositor.service").write_text("# Orchestella owned unit schema=2\nExecStart=/bin/labwc\n")
        (legacy / "orchestella-desktop-wayvnc.service").write_text("# Orchestella owned unit schema=2\nExecStart=/bin/wayvnc\n")
        self.fixture(services={"dbus.service": True, "ssh.service": True, "orchestella-desktop-compositor.service": True})
        inputs = json.loads((FEATURES / "inputs.json").read_text())
        inputs["units_version"] = 4
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"installed"})
        self.assertEqual(4, state["units_version"])
        self.assertFalse((legacy / "orchestella-desktop-compositor.service").exists())
        self.assertFalse((legacy / "orchestella-desktop-wayvnc.service").exists())
        fixture = json.loads((self.root / "fixture.json").read_text())
        self.assertFalse(fixture["services"].get("orchestella-desktop-compositor.service"))
        self.assertTrue((self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").exists())
        # Foreign unit files in the root manager are never touched.
        (legacy / "orchestella-desktop-compositor.service").write_text("# foreign unit\nExecStart=/bin/false\n")
        inputs["units_version"] = 5
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.assertTrue((legacy / "orchestella-desktop-compositor.service").read_text().startswith("# foreign unit"))
        self.assertTrue((self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text().startswith("# Orchestella owned unit schema=5"))

    def test_code_alive_port_without_auth_never_ready(self):
        self.code_archive()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            port = available.getsockname()[1]
        self.fixture(http_port=port, reject_auth=True)
        try:
            self.ctl("install", "code-server")
            self.wait("code-server", {"installed"})
            self.ctl("start", "code-server")
            value = self.wait("code-server", {"failed"})
            self.assertEqual("code-server-auth-failed", value["reason"])
            self.assertFalse(value["authenticationConfigured"])
            with self.assertRaises(OSError):
                socket.create_connection(("127.0.0.1", port), timeout=0.3)
        finally:
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed", "failed"})

    def test_confirm_frame_cannot_overwrite_stop_during_service_probe(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.ctl("start", "desktop-labwc")
        before = self.wait("desktop-labwc", {"awaiting-frame"})
        self.fixture(stop_during_probe="orchestella-display-relay.service")
        rc, value = self.ctl("confirm-frame", "desktop-labwc", before["generation"])
        self.assertNotEqual(0, rc)
        self.assertNotEqual("ready", value["state"])
        self.assertIn(value["reason"], ("stale-frame", "service-not-active", "command-timeout"))
        state = self.wait("desktop-labwc", {"installed"})
        self.assertFalse(state["input"]["keyboard"])

    def test_audio_endpoint_observed_reports_verified_without_gating(self):
        # DW-08: with the guest PulseAudio endpoint (127.0.0.1:9104) present, the
        # audio closure is reported verified in its own fields while the display
        # chain reaches awaiting-frame exactly as before.
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        rc, value = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        value = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", value["state"])
        self.assertEqual("verified", value["capture"])
        self.assertEqual("verified", value["protocols"])
        self.assertEqual("verified", value["audio_relay"])
        self.assertEqual("none", value["audio_relay_reason"])
        self.assertIn("0100007F:2390", (self.root / "proc/net/tcp").read_text())
        self.ctl("stop", "desktop-labwc")
        value = self.wait("desktop-labwc", {"installed"})
        self.assertEqual("unverified", value["audio_relay"])
        self.assertEqual("none", value["audio_relay_reason"])

    def test_audio_relay_timeout_is_isolated_and_frame_confirm_only_needs_display_chain(self):
        # Simulate a stuck submission to systemd. Verify that the video can
        # confirm its frame while the audio submission is still in flight.
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.fixture(audio_start_seconds=8,
                     delay_on="start --no-block orchestella-audio-relay.service", delay_seconds=12,
                     no_audio_endpoint=True)
        rc, value = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        generation = value["generation"]
        value = self.wait("desktop-labwc", {"awaiting-frame", "failed"})
        self.assertEqual("awaiting-frame", value["state"])
        self.assertEqual("awaiting-host-frame", value["reason"])
        self.assertEqual("verified", value["capture"])
        self.assertEqual("verified", value["protocols"])
        self.assertEqual("unverified", value["audio_relay"])
        self.assertEqual("audio-endpoint-unavailable", value["audio_relay_reason"])
        # Negative: a stale generation is still refused with stale-frame.
        rc, rejected = self.ctl("confirm-frame", "desktop-labwc", "0" * 32)
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", rejected["reason"])
        # Confirm-frame probes only the display chain: the broken audio relay
        # cannot hold the commit hostage.
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", generation)
        self.assertEqual(0, rc, ready.get("reason"))
        self.assertEqual("ready", ready["state"])
        self.assertTrue(ready["job_active"], "the frame must confirm before audio submission returns")
        self.assertEqual("audio-endpoint-unavailable", ready["audio_relay_reason"])
        settled = self.wait("desktop-labwc", {"ready", "failed"}, require_inactive=True)
        self.assertEqual("ready", settled["state"])
        self.assertEqual("command-timeout", settled["audio_relay_reason"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        self.assertEqual(1, commands.count(["systemctl", "start", "--no-block", "orchestella-audio-relay.service"]))
        pulse_starts = [call for call in commands if call[:1] == ["runuser"]
                        and call[-1] == "orchestella-desktop-pulseaudio.service" and "start" in call]
        self.assertEqual(1, len(pulse_starts))
        # Negative: a cancel file against the published job owner still refuses
        # the commit while the on-disk state stays untouched.
        features = self.root / "var/lib/orchestella/features"
        lock = features / "install.lock"
        deadline = time.monotonic() + 5
        while lock.exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertFalse(lock.exists())
        lock.mkdir()
        (lock / "owner.json").write_text(json.dumps({"job_id": generation}), encoding="utf-8")
        (features / (generation + ".cancel")).write_text("{}\n", encoding="utf-8")
        rc, refused = self.ctl("confirm-frame", "desktop-labwc", generation)
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", refused["reason"])
        rc, value = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("ready", value["state"])
        (features / (generation + ".cancel")).unlink()
        (lock / "owner.json").unlink()
        lock.rmdir()

    def test_pulseaudio_start_failure_keeps_video_ready_under_dw08(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.fixture(fail_on="orchestella-desktop-pulseaudio.service", no_audio_endpoint=True)
        rc, value = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        value = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", value["state"])
        self.assertEqual("verified", value["capture"])
        self.assertEqual("verified", value["protocols"])
        self.assertEqual("unverified", value["audio_relay"])
        self.assertEqual("pulseaudio-start-failed", value["audio_relay_reason"])
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", value["generation"])
        self.assertEqual(0, rc, ready.get("reason"))
        self.assertEqual("ready", ready["state"])
        self.assertEqual("unverified", ready["audio_relay"])

    def test_code_expose_unexpose_and_dead_relay_remove_stale_flag(self):
        self.code_archive()
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            port = available.getsockname()[1]
        self.fixture(http_port=port)
        try:
            self.ctl("install", "code-server")
            self.wait("code-server", {"installed"})
            self.ctl("start", "code-server")
            self.wait("code-server", {"ready"})
            rc, accepted = self.ctl("expose", "code-server")
            self.assertEqual(0, rc)
            value = self.wait("code-server", {"ready"})
            self.assertTrue(value["exposed"])
            services = json.loads((self.root / "fixture.json").read_text())["services"]
            services["orchestella-code-server-relay.service"] = False
            self.fixture(services=services)
            (self.root / "proc/net/tcp").unlink()
            rc, value = self.ctl("status", "code-server")
            self.assertFalse(value["exposed"])
            self.assertEqual("guest-relay-unavailable", value["reason"])
            self.assertFalse((self.root / "run/user/1000/orchestella/code-server-relay.json").exists())
            self.ctl("expose", "code-server")
            value = self.wait("code-server", {"ready"})
            self.assertTrue(value["exposed"])
            self.ctl("unexpose", "code-server")
            value = self.wait("code-server", {"ready"})
            self.assertFalse(value["exposed"])
            self.assertFalse((self.root / "proc/net/tcp").exists())
        finally:
            self.ctl("stop", "code-server")
            self.wait("code-server", {"installed", "failed"})

    def test_bootstrap_cancel_reaps_real_child_ignoring_term_before_unlock(self):
        if os.name != "posix":
            self.skipTest("actual process group contract is run under WSL Linux")
        runner = FEATURES / "tests/fake-runner.py"
        os.chmod(runner, 0o755)
        self.fixture(delay_on="apt-get", delay_seconds=30, ignore_term=True)
        args = ["bash", str(FEATURES / "bootstrap-python.sh"), "--test-root", str(self.root), "--test-runner", str(runner)]
        start = subprocess.run([*args, "start", "desktop-labwc"], capture_output=True, text=True, timeout=5)
        self.assertEqual(0, start.returncode)
        deadline = time.monotonic() + 5
        pidfile = self.root / "external-command.pid"
        while not pidfile.exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        self.assertTrue(pidfile.exists())
        pid = int(pidfile.read_text())
        cancelled = subprocess.run([*args, "cancel", "desktop-labwc"], capture_output=True, text=True, timeout=5)
        self.assertEqual(0, cancelled.returncode)
        lock = self.root / "var/lib/orchestella/features/python-bootstrap.lock"
        deadline = time.monotonic() + 8
        while lock.exists() and time.monotonic() < deadline:
            time.sleep(0.1)
        self.assertFalse(lock.exists(), "lock cannot be released while ignoring-TERM command lives")
        statfile = Path("/proc") / str(pid) / "stat"
        if statfile.exists():
            self.assertEqual("Z", statfile.read_text().rsplit(")", 1)[1].split()[0])
        status = subprocess.run([*args, "status", "desktop-labwc"], capture_output=True, text=True, timeout=5)
        value = json.loads(status.stdout)
        self.assertEqual("cancelled", value["state"])
        self.assertEqual("stopped", value["phase"])

    def test_weak_user_credentials_are_preserved_and_never_accepted(self):
        self.code_archive()
        for password in ("0" * 64, "01234567" * 8, "0123456789abcdef" * 4):
            config = self.root / "home/orchestella/.config/code-server/config.yaml"
            config.parent.mkdir(parents=True, exist_ok=True)
            text = "bind-addr: 127.0.0.1:8080\nauth: password\npassword: " + password + "\ncert: false\n"
            config.write_text(text)
            self.ctl("install", "code-server")
            value = self.wait("code-server", {"failed"})
            self.assertEqual("weak-service-credential", value["reason"])
            self.assertFalse(value["authenticationConfigured"])
            self.assertEqual(text, config.read_text())
            rc, value = self.ctl("expose", "code-server")
            self.assertNotEqual(0, rc)
            self.assertEqual("auth-unverified", value["reason"])

    def test_avf_marker_requires_actual_transport_probe_and_boot_rejects_old_proof(self):
        (self.root / "proc/cmdline").write_text("console=hvc0 droidlayer.vsock_control_port=9100\n")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        relay = (self.root / "etc/systemd/system/orchestella-display-relay.service").read_text()
        self.assertIn("--transport vsock", relay)
        self.ctl("start", "desktop-labwc")
        value = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("display-transport-unsupported", value["reason"])
        self.fixture(vsock_supported=True)
        self.ctl("start", "desktop-labwc")
        before = self.wait("desktop-labwc", {"awaiting-frame"})
        self.fixture(boot_id="other-synthetic-boot")
        rc, value = self.ctl("confirm-frame", "desktop-labwc", before["generation"])
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", value["reason"])
        rc, value = self.ctl("status", "desktop-labwc")
        self.assertEqual("installed", value["state"])
        self.assertEqual("restart-required", value["reason"])

    def test_atomic_publish_disk_full_never_orphans_lock_or_background_worker(self):
        for target in ("command.lock/owner.json", "features/desktop-labwc.json", "install.lock/owner.json"):
            with self.subTest(target=target):
                result = subprocess.run([sys.executable, "-B", str(FEATURES / "tests/fault-process.py"), str(self.root), target],
                                        capture_output=True, text=True, timeout=5)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", result.stderr)
                status = json.loads(result.stdout)
                self.assertEqual("disk-full", status["reason"])
                self.assertFalse((self.root / "var/lib/orchestella/features/command.lock").exists())
                self.assertFalse((self.root / "var/lib/orchestella/features/install.lock").exists())
                if (self.root / "launched.pid").exists() and os.name == "posix":
                    statfile = Path("/proc") / (self.root / "launched.pid").read_text() / "stat"
                    self.assertFalse(statfile.exists(), "failed owner publication must kill and reap spawned worker")
                rc, status = self.ctl("status", "desktop-labwc")
                self.assertEqual(0, rc)
                self.assertNotEqual("ready", status["state"])
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})

    def test_root_primary_or_supplementary_group_is_never_an_ordinary_user(self):
        passwd = self.root / "etc/passwd"
        original = "orchestella:x:1000:0::/home/orchestella:/bin/bash\n"
        passwd.write_text(original)
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("unsafe-ordinary-user", state["reason"])
        self.assertEqual(original, passwd.read_text())
        passwd.write_text(original.replace(":1000:0:", ":1000:1000:"))
        self.fixture(groups=[1000, 0])
        self.ctl("install", "desktop-labwc")
        state = self.wait("desktop-labwc", {"failed"})
        self.assertEqual("unsafe-ordinary-user", state["reason"])
        self.assertFalse(state["installed"])

    def test_old_empty_lock_recovers_but_new_owner_creation_window_is_busy(self):
        lock = self.root / "var/lib/orchestella/features/command.lock"
        lock.mkdir(parents=True)
        rc, status = self.ctl("install", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("busy", status["reason"])
        old = time.time() - 60
        os.utime(lock, (old, old))
        rc, status = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        self.wait("desktop-labwc", {"installed"})

    def test_editor_unit_keeps_uidmap_helpers_usable_without_root_or_autoenable(self):
        self.code_archive()
        self.ctl("install", "code-server")
        self.wait("code-server", {"installed"})
        unit = (self.root / "etc/systemd/system/orchestella-code-server.service").read_text()
        self.assertNotIn("NoNewPrivileges=yes", unit)
        self.assertIn("User=orchestella", unit)
        self.assertIn("UMask=0077", unit)
        self.assertNotIn("--no-sandbox", unit)
        self.assertNotIn("[Install]", unit)
        self.assertIn("--cookie-suffix", unit)
        config = (self.root / "home/orchestella/.config/code-server/config.yaml").read_text()
        self.assertIn("bind-addr: 127.0.0.1:8080", config)
        self.assertIn("auth: password", config)

    def test_explicit_install_upgrades_legacy_editor_unit_without_replacing_private_config(self):
        current_inputs = self.code_archive()
        legacy_inputs = json.loads(json.dumps(current_inputs))
        legacy_inputs["units_version"] = 1
        (self.root / "inputs.json").write_text(json.dumps(legacy_inputs))
        self.ctl("install", "code-server")
        legacy_state = self.wait("code-server", {"installed"})
        self.assertEqual(1, legacy_state["units_version"])
        unit = self.root / "etc/systemd/system/orchestella-code-server.service"
        unit.write_text(unit.read_text().replace("[Service]\n", "[Service]\nNoNewPrivileges=yes\n"))
        self.assertTrue(unit.read_text().startswith("# Orchestella owned unit schema=1\n"))
        self.assertIn("NoNewPrivileges=yes", unit.read_text())
        config = self.root / "home/orchestella/.config/code-server/config.yaml"
        config.write_text("# Existing user configuration: keep byte-for-byte.\n" + config.read_text())
        preserved_config = config.read_bytes()
        preserved_cookie = (self.root / "var/lib/orchestella/features/code-server-cookie.json").read_bytes()
        installed_input = self.root / "opt/orchestella/code-server/4.141.0/.orchestella-input.json"
        preserved_input = installed_input.read_bytes()
        (self.root / "inputs.json").write_text(json.dumps(current_inputs))
        rc, accepted = self.ctl("install", "code-server")
        self.assertEqual(0, rc)
        self.assertEqual("installing", accepted["state"], "units_version must force explicit upgrade instead of early return")
        upgraded = self.wait("code-server", {"installed", "failed"})
        self.assertEqual("installed", upgraded["state"])
        self.assertEqual(3, upgraded["units_version"])
        self.assertFalse(upgraded["authenticationConfigured"])
        self.assertTrue(unit.read_text().startswith("# Orchestella owned unit schema=3\n"))
        self.assertNotIn("NoNewPrivileges=yes", unit.read_text())
        self.assertIn("User=orchestella", unit.read_text())
        self.assertNotIn("[Install]", unit.read_text())
        self.assertEqual(preserved_config, config.read_bytes())
        self.assertEqual(preserved_cookie, (self.root / "var/lib/orchestella/features/code-server-cookie.json").read_bytes())
        self.assertEqual(preserved_input, installed_input.read_bytes())
        self.assertEqual("4.141.0", current_inputs["code_server"]["version"])
        commands_before = (self.root / "commands.jsonl").read_bytes()
        rc, repeated = self.ctl("install", "code-server")
        self.assertEqual(0, rc)
        self.assertEqual("installed", repeated["state"])
        self.assertEqual(upgraded["job_id"], repeated["job_id"])
        self.assertEqual(commands_before, (self.root / "commands.jsonl").read_bytes())

    def assert_staging_fault_recovers(self, fault, reason):
        self.code_archive()
        with socket.socket() as unused:
            unused.bind(("127.0.0.1", 0))
            self.fixture(http_port=unused.getsockname()[1])
        self.ctl("install", "code-server")
        self.wait("code-server", {"installed"})
        base = self.root / "opt/orchestella/code-server"
        previous = base / "4.141.0"
        def snapshot(directory):
            return {file.relative_to(directory).as_posix(): file.read_bytes() for file in directory.rglob("*") if file.is_file()}
        previous_bytes = snapshot(previous)
        config = self.root / "home/orchestella/.config/code-server/config.yaml"
        private_bytes = config.read_bytes()
        cookie = self.root / "var/lib/orchestella/features/code-server-cookie.json"
        cookie_bytes = cookie.read_bytes()
        other_stage = base / (".staging-" + "0" * 32)
        other_stage.mkdir()
        (other_stage / "other-job").write_bytes(b"preserve other exact directory\n")
        pin = self.code_archive(version="4.141.1", extra_files=3)["code_server"]
        result = subprocess.run([sys.executable, "-B", str(FEATURES / "tests/fault-process.py"), str(self.root), fault],
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stderr)
        accepted = json.loads(result.stdout)
        self.assertEqual("installing", accepted["state"])
        state = self.wait("code-server", {"failed", "cancelled"})
        self.assertEqual(reason, state["reason"])
        deadline = time.monotonic() + 10
        while state["job_active"] and time.monotonic() < deadline:
            time.sleep(0.05)
            _, state = self.ctl("status", "code-server")
        self.assertFalse(state["job_active"])
        self.assertFalse((base / (".staging-" + accepted["job_id"])).exists(), "failed exact job staging must be removed")
        self.assertFalse((base / "4.141.1").exists(), "failed publication must not install partial target")
        self.assertEqual(previous_bytes, snapshot(previous))
        self.assertEqual(private_bytes, config.read_bytes())
        self.assertEqual(cookie_bytes, cookie.read_bytes())
        self.assertEqual(b"preserve other exact directory\n", (other_stage / "other-job").read_bytes())
        cache = self.root / "var/cache/orchestella/features/code-server-4.141.1.tar.gz"
        self.assertTrue(cache.is_file(), "validated archive is retained for retry")
        self.assertEqual(pin["size"], cache.stat().st_size)
        self.assertEqual(pin["sha256"], hashlib.sha256(cache.read_bytes()).hexdigest())
        if fault == "extract-cancel":
            self.assertEqual("1", (self.root / "extracted-files.txt").read_text(), "cancel must stop before extracting the next file")
        _, retry = self.ctl("install", "code-server")
        self.assertEqual("installing", retry["state"])
        installed = self.wait("code-server", {"installed", "failed"})
        self.assertEqual("installed", installed["state"])
        self.assertEqual(pin["sha256"], installed["input_sha256"])
        self.assertTrue((base / "4.141.1/bin/code-server").is_file())
        self.assertFalse((base / (".staging-" + retry["job_id"])).exists(), "published job leaves no empty staging directory")
        self.assertEqual(previous_bytes, snapshot(previous))
        self.assertEqual(private_bytes, config.read_bytes())
        self.assertEqual(cookie_bytes, cookie.read_bytes())
        self.assertEqual(pin["sha256"], hashlib.sha256(cache.read_bytes()).hexdigest())
        self.assertEqual(b"preserve other exact directory\n", (other_stage / "other-job").read_bytes())

    def test_extraction_cancel_stops_per_file_and_cleans_only_failed_job(self):
        self.assert_staging_fault_recovers("extract-cancel", "cancelled")

    def test_extraction_io_failure_cleans_job_and_preserves_previous_install(self):
        self.assert_staging_fault_recovers("extract-io", "io-failed")

    def test_extraction_disk_full_cleans_job_and_retains_validated_archive(self):
        self.assert_staging_fault_recovers("extract-disk", "disk-full")

    def test_tar_error_after_partial_extract_cleans_job_and_retry_succeeds(self):
        self.assert_staging_fault_recovers("extract-tar", "unsafe-input-archive")

    def test_staging_marker_failure_cleans_unpublished_tree_and_retry_succeeds(self):
        self.assert_staging_fault_recovers("staging-marker-io", "io-failed")

    def test_staging_rename_failure_never_deletes_old_target_and_retry_succeeds(self):
        self.assert_staging_fault_recovers("staging-rename-io", "io-failed")

    def test_planned_and_unknown_profile_never_execute_commands(self):
        rc, status = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("planned", status["state"])
        self.assertFalse(status["installed"])
        rc, status = self.ctl("install", "desktop-labwc;touch-pwned")
        self.assertNotEqual(0, rc)
        self.assertEqual("unknown-profile", status["reason"])
        self.assertFalse((self.root / "commands.jsonl").exists())

    def test_dw07_stale_install_lock_recovers_via_status_recover_and_install(self):
        features = self.root / "var/lib/orchestella/features"
        features.mkdir(parents=True, exist_ok=True)
        state_file = features / "desktop-labwc.json"
        lock = features / "install.lock"
        dead_proc = subprocess.Popen([sys.executable, "-c", "pass"])
        dead_proc.wait(timeout=5)
        dead_owner = {"pid": dead_proc.pid, "identity": "dead-boot:0", "job_id": "1" * 32,
                      "profile": "desktop-labwc", "operation": "install"}

        def plant_stale_lock(state_payload):
            state_file.write_text(json.dumps(state_payload), encoding="utf-8")
            lock.mkdir(exist_ok=True)
            (lock / "owner.json").write_text(json.dumps(dead_owner), encoding="utf-8")
            (lock / "stale.tmp").write_text("partial\n", encoding="utf-8")

        # 1. Interrupted installing state + stale lock -> status marks recovery-required and cleans lock.
        plant_stale_lock({"version": 1, "profile": "desktop-labwc", "state": "installing",
                          "installed": False, "phase": "packages", "reason": "none", "job_id": "1" * 32})
        rc, status = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("failed", status["state"])
        self.assertEqual("interrupted", status["reason"])
        self.assertEqual("recovery-required", status["phase"])
        self.assertFalse(lock.exists())

        # 2. Already failed + recovery-required + stale lock -> status also cleans lock.
        plant_stale_lock({"version": 1, "profile": "desktop-labwc", "state": "failed",
                          "installed": False, "phase": "recovery-required", "reason": "interrupted", "job_id": "1" * 32})
        rc, status = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("failed", status["state"])
        self.assertEqual("recovery-required", status["phase"])
        self.assertFalse(lock.exists())

        # 3. failed + recovery-required + stale lock + .cancel -> recover cleans lock/cancel and resets state.
        cancel_file = features / ("1" * 32 + ".cancel")
        cancel_file.write_text("{}\n", encoding="utf-8")
        plant_stale_lock({"version": 1, "profile": "desktop-labwc", "state": "failed",
                          "installed": False, "phase": "recovery-required", "reason": "interrupted", "job_id": "1" * 32})
        rc, recovered = self.ctl("recover", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("planned", recovered["state"])
        self.assertEqual("recovered", recovered["phase"])
        self.assertEqual("none", recovered["reason"])
        self.assertEqual("none", recovered["job_id"])
        self.assertFalse(lock.exists())
        self.assertFalse(cancel_file.exists())

        # Installed profile recovers to installed rather than planned.
        plant_stale_lock({"version": 1, "profile": "desktop-labwc", "state": "failed",
                          "installed": True, "phase": "recovery-required", "reason": "interrupted", "job_id": "2" * 32})
        rc, recovered = self.ctl("recover", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("installed", recovered["state"])
        self.assertEqual("recovered", recovered["phase"])
        self.assertFalse(lock.exists())

        # 4. Direct install from failed + recovery-required + stale lock cleans lock and completes installed.
        plant_stale_lock({"version": 1, "profile": "desktop-labwc", "state": "failed",
                          "installed": False, "phase": "recovery-required", "reason": "interrupted", "job_id": "3" * 32})
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        final = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", final["state"])
        self.assertFalse(lock.exists())

        # 5. CLI validation: recover rejects extra args and --worker.
        rc, bad = self.ctl("recover", "desktop-labwc", "extra")
        self.assertNotEqual(0, rc)
        self.assertEqual("malformed-command", bad["reason"])
        rc, bad = self.ctl("--worker", "--job-id", "a" * 32, "recover", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("malformed-command", bad["reason"])

    def test_dw07_live_install_lock_pid_causes_busy_and_preserves_lock(self):
        features = self.root / "var/lib/orchestella/features"
        features.mkdir(parents=True, exist_ok=True)
        lock = features / "install.lock"
        live_proc = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
        try:
            if os.name == "posix":
                boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
                fields = Path("/proc", str(live_proc.pid), "stat").read_text().rsplit(")", 1)[1].split()
                identity = boot + ":" + fields[19]
            else:
                identity = str(live_proc.pid)
            lock.mkdir(exist_ok=True)
            owner_file = lock / "owner.json"
            owner_bytes = json.dumps({"pid": live_proc.pid, "identity": identity, "job_id": "4" * 32,
                                      "profile": "podman", "operation": "install"}).encode("utf-8")
            owner_file.write_bytes(owner_bytes)

            rc, install_res = self.ctl("install", "desktop-labwc")
            self.assertNotEqual(0, rc)
            self.assertEqual("busy", install_res["reason"])
            self.assertTrue(lock.exists())
            self.assertEqual(owner_bytes, owner_file.read_bytes())

            rc, recover_res = self.ctl("recover", "desktop-labwc")
            self.assertNotEqual(0, rc)
            self.assertEqual("busy", recover_res["reason"])
            self.assertTrue(lock.exists())
            self.assertEqual(owner_bytes, owner_file.read_bytes())
        finally:
            live_proc.terminate()
            live_proc.wait(timeout=5)

    def test_live_resize_skips_service_restart_rotates_generation_and_is_idempotent(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        gen1 = started["generation"]
        self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", gen1)
        self.assertEqual(0, rc)
        self.assertEqual("ready", ready["state"])

        def command_list():
            return [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]

        def is_unit_start(cmd):
            return "systemctl" in cmd and "start" in cmd and any(
                arg.startswith("orchestella-desktop-") or arg.startswith("orchestella-display-") for arg in cmd
            )

        def is_wlr_randr(cmd):
            return cmd[:1] == ["runuser"] and "wlr-randr" in cmd

        starts_before = sum(1 for cmd in command_list() if is_unit_start(cmd))
        self.assertEqual(0, sum(1 for cmd in command_list() if is_wlr_randr(cmd)))

        # Live resize: calls wlr-randr, does NOT restart services, rotates generation to awaiting-frame.
        rc, resized = self.ctl("resize", "desktop-labwc", "1280", "720", "1")
        self.assertEqual(0, rc)
        self.assertEqual("awaiting-frame", resized["state"])
        gen2 = resized["generation"]
        self.assertNotEqual(gen1, gen2)
        self.assertEqual(gen2, resized["capture_generation"])
        self.assertEqual("verified", resized["capture"])
        self.assertEqual(starts_before, sum(1 for cmd in command_list() if is_unit_start(cmd)))
        self.assertEqual(1, sum(1 for cmd in command_list() if is_wlr_randr(cmd)))

        # Old generation rejected, new generation confirmed.
        rc, rejected = self.ctl("confirm-frame", "desktop-labwc", gen1)
        self.assertNotEqual(0, rc)
        self.assertEqual("stale-frame", rejected["reason"])
        rc, confirmed = self.ctl("confirm-frame", "desktop-labwc", gen2)
        self.assertEqual(0, rc)
        self.assertEqual("ready", confirmed["state"])

        # Idempotent repeat resize at ready with same width/height/scale: no wlr-randr, same generation, stays ready.
        rc, repeated = self.ctl("resize", "desktop-labwc", "1280", "720", "1")
        self.assertEqual(0, rc)
        self.assertEqual("ready", repeated["state"])
        self.assertEqual(gen2, repeated["generation"])
        self.assertEqual(1, sum(1 for cmd in command_list() if is_wlr_randr(cmd)))
        self.assertEqual(starts_before, sum(1 for cmd in command_list() if is_unit_start(cmd)))

        # Fresh stop + start resets stored resize state so the next resize applies again.
        self.ctl("stop", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        rc, restarted = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        gen3 = restarted["generation"]
        self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)
        rc, ready2 = self.ctl("confirm-frame", "desktop-labwc", gen3)
        self.assertEqual(0, rc)
        self.assertEqual("ready", ready2["state"])
        rc, resized2 = self.ctl("resize", "desktop-labwc", "1280", "720", "1")
        self.assertEqual(0, rc)
        self.assertEqual("awaiting-frame", resized2["state"])
        self.assertNotEqual(gen3, resized2["generation"])
        self.assertEqual(2, sum(1 for cmd in command_list() if is_wlr_randr(cmd)))

    def test_resize_enforces_even_alignment_min_edge_and_60hz_fallback(self):
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        self.ctl("start", "desktop-labwc")
        self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)

        for bad_w, bad_h, bad_s in (
            ("1281", "720", "1"),
            ("1280", "721", "1"),
            ("98", "720", "1"),
            ("1280", "98", "1"),
            ("4096", "4096", "1"),
            ("1280", "720", "0.05"),
            ("1280", "720", "5.1"),
        ):
            rc, err = self.ctl("resize", "desktop-labwc", bad_w, bad_h, bad_s)
            self.assertNotEqual(0, rc, (bad_w, bad_h, bad_s))
            self.assertEqual("invalid-display-size", err["reason"], (bad_w, bad_h, bad_s))

        # Primary attempt uses --custom-mode <W>x<H>@60Hz.
        rc, resized = self.ctl("resize", "desktop-labwc", "1280", "720", "1")
        self.assertEqual(0, rc, resized)
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        wlr_calls = [cmd for cmd in commands if cmd[:1] == ["runuser"] and "wlr-randr" in cmd]
        self.assertEqual(1, len(wlr_calls))
        self.assertIn("1280x720@60Hz", wlr_calls[-1])

        # When @60Hz fails, profilectl.py retries once without @60Hz and succeeds.
        self.fixture(fail_on="@60Hz")
        rc, fallback_resized = self.ctl("resize", "desktop-labwc", "1920", "1080", "1.25")
        self.assertEqual(0, rc, fallback_resized)
        self.assertEqual("awaiting-frame", fallback_resized["state"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        wlr_calls = [cmd for cmd in commands if cmd[:1] == ["runuser"] and "wlr-randr" in cmd]
        self.assertEqual(3, len(wlr_calls))
        self.assertIn("1920x1080@60Hz", wlr_calls[-2])
        self.assertIn("1920x1080", wlr_calls[-1])

    def test_profilectl_shell_fast_resize_validation_and_wlr_randr_path(self):
        sh_bin = shutil.which("sh")
        if not sh_bin:
            git_bin = shutil.which("git")
            if git_bin:
                candidate = Path(git_bin).resolve().parent.parent / "bin" / "sh.exe"
                if candidate.is_file():
                    sh_bin = str(candidate)
        if not sh_bin:
            self.skipTest("POSIX sh unavailable on test host")

        def posix_path(p):
            text = p.resolve().as_posix()
            if os.name == "nt" and len(text) >= 2 and text[1] == ":":
                return "/" + text[0].lower() + text[2:]
            return text

        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"})
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc)
        self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", started["generation"])
        self.assertEqual(0, rc)
        self.assertEqual("ready", ready["state"])

        state_path = self.root / "var/lib/orchestella/features/desktop-labwc.json"
        before_state = json.loads(state_path.read_text(encoding="utf-8"))

        # Synthetic /usr/bin/setpriv, /usr/bin/wlr-randr, python3 shim, and uuid source.
        usr_bin = self.root / "usr/bin"
        usr_bin.mkdir(parents=True, exist_ok=True)
        shim_bin = self.root / "test-shim-bin"
        shim_bin.mkdir(parents=True, exist_ok=True)
        wlr_log = self.root / "fast-wlr.log"
        py_exec = posix_path(Path(sys.executable))

        py_shim = shim_bin / "python3"
        py_shim.write_text("#!/bin/sh\nexec '%s' \"$@\"\n" % py_exec, encoding="utf-8", newline="\n")
        py_shim.chmod(0o755)

        setpriv_stub = usr_bin / "setpriv"
        setpriv_stub.write_text(
            "#!/bin/sh\n"
            "while [ \"$#\" -gt 0 ]; do\n"
            "  case \"$1\" in\n"
            "    --reuid=*|--regid=*|--clear-groups) shift ;;\n"
            "    *) break ;;\n"
            "  esac\n"
            "done\n"
            "exec \"$@\"\n",
            encoding="utf-8",
            newline="\n",
        )
        setpriv_stub.chmod(0o755)

        wlr_stub = usr_bin / "wlr-randr"
        wlr_stub.write_text(
            "#!/bin/sh\n"
            "printf '%s\\n' \"$*\" >> '" + posix_path(wlr_log) + "'\n"
            "if [ -f '" + posix_path(self.root / "fail-60hz") + "' ]; then\n"
            "  case \"$*\" in *@60Hz*) exit 1 ;; esac\n"
            "fi\n"
            "exit 0\n",
            encoding="utf-8",
            newline="\n",
        )
        wlr_stub.chmod(0o755)

        uuid_dir = self.root / "proc/sys/kernel/random"
        uuid_dir.mkdir(parents=True, exist_ok=True)
        first_uuid = "12345678-90AB-CDEF-1234-567890ABCDEF"
        expected_first_gen = first_uuid.replace("-", "").lower()
        (uuid_dir / "uuid").write_text(first_uuid + "\n", encoding="utf-8", newline="\n")
        (uuid_dir / "boot_id").write_text("synthetic-boot\n", encoding="utf-8", newline="\n")

        def run_shell(*args, extra_env=None):
            env = {
                **os.environ,
                "PYTHONDONTWRITEBYTECODE": "1",
                "PATH": str(shim_bin) + os.pathsep + os.environ.get("PATH", ""),
                "ORCHESTELLA_PROFILECTL_TEST_ROOT": posix_path(self.root),
                "ORCHESTELLA_PROFILECTL_TEST_RUNNER": posix_path(FEATURES / "tests/fake-runner.py"),
            }
            if extra_env:
                env.update(extra_env)
            proc = subprocess.run(
                [sh_bin, posix_path(FEATURES / "profilectl"), *args],
                capture_output=True, text=True, timeout=10, env=env,
            )
            self.assertEqual("", proc.stderr, proc.stderr)
            raw = proc.stdout.rstrip("\r\n")
            self.assertTrue(2 <= len(raw.encode("utf-8")) <= 4096, raw)
            self.assertEqual(1, len(proc.stdout.splitlines()), proc.stdout)
            self.assertTrue(all(ord(ch) >= 0x20 for ch in raw), raw)
            return proc.returncode, json.loads(raw)

        # 1. Invalid dimensions/scale rejected immediately without invoking wlr-randr or Python.
        for bad in (
            ("1281", "720", "1"),
            ("1280", "721", "1"),
            ("4096", "4096", "1"),
            ("98", "720", "1"),
            ("1280", "720", "0.05"),
            ("1280", "720", "5.01"),
            ("1280", "720", "abc"),
        ):
            rc, err = run_shell("resize", "desktop-labwc", *bad)
            self.assertNotEqual(0, rc, bad)
            self.assertEqual("invalid-display-size", err["reason"], bad)
        self.assertFalse(wlr_log.exists())

        # 2. Valid fast-path resize invokes wlr-randr with @60Hz and atomically updates state.
        rc, fast = run_shell("resize", "desktop-labwc", "1280", "720", "1.25")
        self.assertEqual(0, rc, fast)
        self.assertEqual("awaiting-frame", fast["state"])
        self.assertEqual(expected_first_gen, fast["generation"])
        self.assertEqual(fast["generation"], fast["capture_generation"])
        self.assertEqual(1280, fast["capture_width"])
        self.assertEqual(720, fast["capture_height"])
        self.assertIn("--output HEADLESS-1 --custom-mode 1280x720@60Hz --scale 1.25", wlr_log.read_text(encoding="utf-8"))
        after_state = json.loads(state_path.read_text(encoding="utf-8"))
        self.assertEqual("awaiting-frame", after_state["state"])
        self.assertEqual(expected_first_gen, after_state["generation"])
        self.assertEqual(expected_first_gen, after_state["capture_generation"])
        self.assertEqual(1280, after_state["capture_width"])
        self.assertEqual(720, after_state["capture_height"])
        self.assertEqual(before_state["user"], after_state["user"])
        self.assertEqual(before_state["versions"], after_state["versions"])
        self.assertEqual(before_state["verified_boot"], after_state["verified_boot"])

        # 3. Retry without @60Hz when @60Hz fails.
        (self.root / "fail-60hz").write_text("1", encoding="utf-8")
        second_uuid = "abcdef01-2345-6789-abcd-ef0123456789"
        expected_second_gen = second_uuid.replace("-", "").lower()
        (uuid_dir / "uuid").write_text(second_uuid + "\n", encoding="utf-8", newline="\n")
        rc, retried = run_shell("resize", "desktop-labwc", "1920", "1080", "1.5")
        self.assertEqual(0, rc, retried)
        self.assertEqual(expected_second_gen, retried["generation"])
        lines = wlr_log.read_text(encoding="utf-8").splitlines()
        self.assertIn("--custom-mode 1920x1080@60Hz --scale 1.5", lines[-2])
        self.assertIn("--custom-mode 1920x1080 --scale 1.5", lines[-1])

        # 4. Disable env var bypasses fast path and falls through to profilectl.py.
        (self.root / "fail-60hz").unlink()
        wlr_count_before = len(wlr_log.read_text(encoding="utf-8").splitlines())
        rc, bypassed = run_shell(
            "resize", "desktop-labwc", "1080", "2400", "2.0",
            extra_env={"ORCHESTELLA_PROFILECTL_DISABLE_FAST_RESIZE": "1"},
        )
        self.assertEqual(0, rc, bypassed)
        self.assertEqual("awaiting-frame", bypassed["state"])
        self.assertEqual(wlr_count_before, len(wlr_log.read_text(encoding="utf-8").splitlines()))

    def test_profilectl_shell_fast_docker_status_and_fallbacks(self):
        sh_bin = shutil.which("sh")
        if not sh_bin:
            git_bin = shutil.which("git")
            if git_bin:
                candidate = Path(git_bin).resolve().parent.parent / "bin" / "sh.exe"
                if candidate.is_file():
                    sh_bin = str(candidate)
        if not sh_bin:
            self.skipTest("POSIX sh unavailable on test host")

        def posix_path(p):
            text = p.resolve().as_posix()
            if os.name == "nt" and len(text) >= 2 and text[1] == ":":
                return "/" + text[0].lower() + text[2:]
            return text

        usr_bin = self.root / "usr/bin"
        usr_bin.mkdir(parents=True, exist_ok=True)
        shim_bin = self.root / "fast-docker-shim"
        shim_bin.mkdir(parents=True, exist_ok=True)
        py_log = self.root / "fast-docker-py.log"
        svc_log = self.root / "fast-docker-svc.log"
        svc_out_file = self.root / "svc-out.txt"
        svc_rc_file = self.root / "svc-rc.txt"
        svc_mutate_file = self.root / "svc-mutate.flag"
        py_exec = posix_path(Path(sys.executable))

        py_shim = shim_bin / "python3"
        py_shim.write_text(
            "#!/bin/sh\n"
            f'printf "%s\\n" "$*" >> "{posix_path(py_log)}"\n'
            f'exec "{py_exec}" "$@"\n',
            encoding="utf-8",
            newline="\n",
        )
        py_shim.chmod(0o755)

        state_file = self.root / "var/lib/orchestella/features/docker-engine.json"
        features_dir = state_file.parent
        features_dir.mkdir(parents=True, exist_ok=True)

        race_gen = "a" * 32
        svc_stub = usr_bin / "systemctl"
        svc_stub.write_text(
            "#!/bin/sh\n"
            f'printf "%s\\n" "$*" >> "{posix_path(svc_log)}"\n'
            f'if [ -f "{posix_path(svc_mutate_file)}" ]; then\n'
            f'  rm -f "{posix_path(svc_mutate_file)}"\n'
            f'  printf \'{{"version":1,"profile":"docker-engine","state":"starting","installed":true,"reason":"none","phase":"container-run","generation":"{race_gen}","job_id":"{race_gen}","state_boot":"synthetic-boot","updated_at":999}}\\n\' > "{posix_path(state_file)}"\n'
            "fi\n"
            f'cat "{posix_path(svc_out_file)}"\n'
            f'exit "$(cat "{posix_path(svc_rc_file)}")"\n',
            encoding="utf-8",
            newline="\n",
        )
        svc_stub.chmod(0o755)

        def set_svc(output, rc):
            svc_out_file.write_text(output, encoding="utf-8", newline="\n")
            svc_rc_file.write_text(str(rc), encoding="utf-8", newline="\n")

        def py_calls():
            return py_log.read_text(encoding="utf-8").splitlines() if py_log.exists() else []

        def svc_calls():
            return svc_log.read_text(encoding="utf-8").splitlines() if svc_log.exists() else []

        def run_shell(*args, extra_env=None):
            env = {
                **os.environ,
                "PYTHONDONTWRITEBYTECODE": "1",
                "PATH": str(shim_bin) + os.pathsep + os.environ.get("PATH", ""),
                "ORCHESTELLA_PROFILECTL_TEST_ROOT": posix_path(self.root),
                "ORCHESTELLA_PROFILECTL_TEST_RUNNER": posix_path(FEATURES / "tests/fake-runner.py"),
            }
            if extra_env:
                env.update(extra_env)
            proc = subprocess.run(
                [sh_bin, posix_path(FEATURES / "profilectl"), *args],
                capture_output=True, text=True, timeout=10, env=env,
            )
            self.assertEqual("", proc.stderr, proc.stderr)
            raw = proc.stdout.rstrip("\r\n")
            self.assertTrue(2 <= len(raw.encode("utf-8")) <= 4096, raw)
            self.assertEqual(1, len(proc.stdout.splitlines()), proc.stdout)
            self.assertTrue(all(ord(ch) >= 0x20 for ch in raw), raw)
            return proc.returncode, json.loads(raw)

        # 1. Missing state file emits planned without launching Python or systemctl.
        rc, planned = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, planned)
        self.assertEqual("planned", planned["state"])
        self.assertFalse(planned["installed"])
        self.assertFalse(planned["job_active"])
        self.assertTrue(planned["job_active_verified"])
        self.assertEqual([], py_calls())
        self.assertEqual([], svc_calls())

        # 2. Live background job (installing/starting) skips Python AND systemctl.
        proc_dir = self.root / "proc/sys/kernel/random"
        proc_dir.mkdir(parents=True, exist_ok=True)
        (proc_dir / "boot_id").write_text("proc-boot-1\n", encoding="utf-8", newline="\n")
        fake_pid_dir = self.root / "proc/4242"
        fake_pid_dir.mkdir(parents=True, exist_ok=True)
        # fields after ')': state(1) ppid(2)... starttime(20)
        stat_fields = ["S"] + ["0"] * 18 + ["123456"] + ["0"] * 5
        (fake_pid_dir / "stat").write_text("4242 (python3) " + " ".join(stat_fields) + "\n", encoding="utf-8", newline="\n")
        install_lock = features_dir / "install.lock"
        install_lock.mkdir()
        (install_lock / "owner.json").write_text(
            json.dumps({"pid": 4242, "identity": "proc-boot-1:123456", "job_id": "1" * 32, "profile": "docker-engine", "operation": "start"}),
            encoding="utf-8",
            newline="\n",
        )
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "starting", "installed": True,
                "reason": "none", "phase": "container-dns-tls", "generation": "1" * 32, "job_id": "1" * 32,
                "operation": "start", "resize_scale": 0.0, "state_boot": "synthetic-boot",
                "versions": {"docker.io": "26.1.5+dfsg1-9+deb13u1"},
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        rc, active_job = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, active_job)
        self.assertEqual("starting", active_job["state"])
        self.assertEqual("container-dns-tls", active_job["phase"])
        self.assertTrue(active_job["job_active"])
        self.assertTrue(active_job["job_active_verified"])
        self.assertEqual("26.1.5+dfsg1-9+deb13u1", active_job["versions"]["docker.io"])
        for private_key in ("state_boot", "operation", "resize_scale"):
            self.assertNotIn(private_key, active_job)
        self.assertEqual([], py_calls())
        self.assertEqual([], svc_calls())
        (install_lock / "owner.json").unlink()
        install_lock.rmdir()

        # 3. Same-boot non-daemon failure (container-network-failed / container-tls) skips Python AND systemctl.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "failed", "installed": True,
                "reason": "container-network-failed", "phase": "container-tls",
                "container_dns": "verified", "container_tls": "unverified",
                "generation": "1" * 32, "job_id": "1" * 32, "state_boot": "synthetic-boot",
                "versions": {"docker.io": "26.1.5+dfsg1-9+deb13u1"},
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        rc, failed_tls = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, failed_tls)
        self.assertEqual("failed", failed_tls["state"])
        self.assertEqual("container-network-failed", failed_tls["reason"])
        self.assertEqual("container-tls", failed_tls["phase"])
        self.assertEqual("verified", failed_tls["container_dns"])
        self.assertEqual("unverified", failed_tls["container_tls"])
        self.assertNotIn("state_boot", failed_tls)
        self.assertEqual([], py_calls())
        self.assertEqual([], svc_calls())

        # 4. Cold-boot reconciliation: prior-boot ready + active units -> installed/service-active (never ready), 0 Python calls.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "ready", "installed": True,
                "reason": "none", "phase": "docker-engine-verified", "generation": "2" * 32,
                "job_id": "2" * 32, "state_boot": "prior-boot", "verified_boot": "prior-boot",
                "docker_daemon": "verified", "docker_seccomp": "verified", "docker_storage": "overlay2",
                "container_info": "verified", "container_run": "verified",
                "container_dns": "verified", "container_tls": "verified",
                "versions": {"docker.io": "26.1.5+dfsg1-9+deb13u1"},
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        set_svc("active\nactive\n", 0)
        rc, cold_reconciled = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, cold_reconciled)
        self.assertEqual("installed", cold_reconciled["state"])
        self.assertEqual("service-active", cold_reconciled["phase"])
        self.assertEqual("restart-required", cold_reconciled["reason"])
        self.assertEqual("unverified", cold_reconciled["container_run"])
        self.assertEqual("unverified", cold_reconciled["docker_daemon"])
        self.assertEqual([], py_calls())
        self.assertEqual(["is-active containerd.service docker.service"], svc_calls())
        persisted = json.loads(state_file.read_text(encoding="utf-8"))
        self.assertEqual("installed", persisted["state"])
        self.assertEqual("service-active", persisted["phase"])
        self.assertEqual("synthetic-boot", persisted["state_boot"])

        # 5. Steady-state installed/service-active refresh performs 0 Python calls, 1 systemctl call, and 0 disk writes.
        before_bytes = state_file.read_bytes()
        rc, steady = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, steady)
        self.assertEqual(("installed", "service-active"), (steady["state"], steady["phase"]))
        self.assertEqual(before_bytes, state_file.read_bytes())
        self.assertEqual([], py_calls())

        # 6. Partial active units (inactive + active, rc=0) must NOT stay service-active.
        set_svc("inactive\nactive\n", 0)
        rc, partial = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, partial)
        self.assertEqual(("installed", "stopped"), (partial["state"], partial["phase"]))
        self.assertEqual([], py_calls())

        # 7. Current-boot ready stays ready when both active; drops to failed/docker-daemon-unavailable if a unit dies.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "ready", "installed": True,
                "reason": "none", "phase": "docker-engine-verified", "generation": "3" * 32,
                "job_id": "3" * 32, "state_boot": "synthetic-boot", "verified_boot": "synthetic-boot",
                "docker_daemon": "verified", "docker_seccomp": "verified", "docker_storage": "overlay2",
                "container_info": "verified", "container_run": "verified",
                "versions": {"docker.io": "26.1.5+dfsg1-9+deb13u1"},
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        set_svc("active\nactive\n", 0)
        rc, ready_ok = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, ready_ok)
        self.assertEqual("ready", ready_ok["state"])
        self.assertEqual([], py_calls())
        set_svc("active\ninactive\n", 0)
        rc, ready_lost = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, ready_lost)
        self.assertEqual("failed", ready_lost["state"])
        self.assertEqual("docker-daemon-unavailable", ready_lost["reason"])
        self.assertEqual("unverified", ready_lost["docker_daemon"])
        self.assertEqual([], py_calls())

        # 8. Malformed systemctl reply falls through to Python without persisting.
        snapshot = state_file.read_bytes()
        for bad_out, bad_rc in (("active\n", 0), ("active\nactive\nactive\n", 0), ("garbage\nactive\n", 0), ("active\nactive\n", 3), ("inactive\ninactive\n", 0)):
            with self.subTest(bad_out=bad_out, bad_rc=bad_rc):
                set_svc(bad_out, bad_rc)
                self.fixture(docker_probe_reply=[bad_out, bad_rc])
                rc, bad = run_shell("status", "docker-engine")
                self.assertNotEqual(0, rc)
                self.assertEqual("failed", bad["state"])
                self.assertEqual(snapshot, state_file.read_bytes())
        self.fixture(docker_probe_reply=None)

        # 9. TOCTOU race: concurrent state change during systemctl probe must not be clobbered.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "installed", "installed": True,
                "reason": "none", "phase": "stopped", "generation": "none",
                "job_id": "none", "state_boot": "synthetic-boot",
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        set_svc("active\nactive\n", 0)
        svc_mutate_file.write_text("1", encoding="utf-8")
        # Install a live lock? No, fake-runner/Python fallback will see starting with no lock -> interrupted;
        # verify the fast path itself did NOT overwrite the concurrent starting state back to service-active.
        py_before = len(py_calls())
        run_shell("status", "docker-engine")
        self.assertGreater(len(py_calls()), py_before, "TOCTOU change must fall through without overwriting")
        self.assertNotEqual("service-active", json.loads(state_file.read_text(encoding="utf-8")).get("phase"))

        # 10. Disable flag bypasses fast status path and falls through to Python cleanly.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "installed", "installed": True,
                "reason": "none", "phase": "stopped", "generation": "none",
                "job_id": "none", "state_boot": "synthetic-boot",
            }, separators=(",", ":")) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        py_before = len(py_calls())
        rc, disabled = run_shell(
            "status", "docker-engine",
            extra_env={"ORCHESTELLA_PROFILECTL_DISABLE_FAST_STATUS": "1"},
        )
        self.assertEqual(0, rc, disabled)
        self.assertEqual(py_before + 1, len(py_calls()))

        # 11. Strict RFC 8259 JSON validation & contract parity fail-closed regressions.
        corrupt_payloads = [
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"versions":{CORRUPT}}\n',
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"versions":{"a":"1",}}\n',
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"updated_at":00}\n',
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"updated_at":-01}\n',
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"reason":"\\x"}\n',
        ]
        for payload in corrupt_payloads:
            with self.subTest(corrupt=payload.strip()):
                state_file.write_text(payload, encoding="utf-8", newline="\n")
                py_before = len(py_calls())
                rc, bad = run_shell("status", "docker-engine")
                self.assertNotEqual(0, rc, bad)
                self.assertEqual("corrupt-state", bad["reason"])
                self.assertEqual(py_before + 1, len(py_calls()))

        # Non-ASCII strings must fall back to Python so emit() enforces ensure_ascii=True.
        state_file.write_bytes(
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"reason":"中文"}\n'.encode("utf-8")
        )
        py_before = len(py_calls())
        rc, non_ascii = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, non_ascii)
        self.assertEqual("中文", non_ascii["reason"])
        self.assertEqual(py_before + 1, len(py_calls()))

        # MAX_LINE=4096 includes trailing newline: 4096-byte JSON must fall back to response-too-large.
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"reason":"X"}\n',
            encoding="utf-8",
            newline="\n",
        )
        _, sample = run_shell("status", "docker-engine")
        sample_len = len(json.dumps(sample, separators=(",", ":")).encode("utf-8"))
        pad_4096 = 4096 - sample_len + 1
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false,"reason":"' + ("A" * pad_4096) + '"}\n',
            encoding="utf-8",
            newline="\n",
        )
        py_before = len(py_calls())
        rc, oversized = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, oversized)
        self.assertEqual("response-too-large", oversized["reason"])
        self.assertEqual(py_before + 1, len(py_calls()))

        # Escaped control fields must never misclassify boot/phase or clobber failed state.
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"failed","installed":true,"reason":"container-network-failed","phase":"container-tls","state_boot":"synthetic-\\u0062oot"}\n',
            encoding="utf-8",
            newline="\n",
        )
        set_svc("inactive\ninactive\n", 3)
        self.fixture(docker_probe_reply=["inactive\ninactive\n", 3])
        py_before = len(py_calls())
        rc, escaped_boot = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, escaped_boot)
        self.assertEqual("failed", escaped_boot["state"])
        self.assertEqual("container-tls", escaped_boot["phase"])
        self.assertEqual(py_before + 1, len(py_calls()))

        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"installed","installed":true,"reason":"none","phase":"stop\\u0070ed","state_boot":"synthetic-boot"}\n',
            encoding="utf-8",
            newline="\n",
        )
        set_svc("active\nactive\n", 0)
        self.fixture(docker_probe_reply=["active\nactive\n", 0])
        py_before = len(py_calls())
        rc, escaped_phase = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, escaped_phase)
        self.assertEqual("service-active", escaped_phase["phase"])
        self.assertEqual(py_before + 1, len(py_calls()))

        # state=ready with installed=false must still probe units via Python fallback.
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"ready","installed":false,"verified_boot":"synthetic-boot","state_boot":"synthetic-boot"}\n',
            encoding="utf-8",
            newline="\n",
        )
        set_svc("inactive\ninactive\n", 3)
        self.fixture(docker_probe_reply=["inactive\ninactive\n", 3])
        py_before = len(py_calls())
        rc, ready_uninstalled = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, ready_uninstalled)
        self.assertEqual("failed", ready_uninstalled["state"])
        self.assertEqual("docker-daemon-unavailable", ready_uninstalled["reason"])
        self.assertEqual(py_before + 1, len(py_calls()))

        # Valid 1-line JSON without trailing newline transitions cleanly on the fast path.
        state_file.write_text(
            json.dumps({
                "version": 1, "profile": "docker-engine", "state": "ready", "installed": True,
                "reason": "none", "phase": "docker-engine-verified",
                "state_boot": "prior-boot", "verified_boot": "prior-boot",
            }, separators=(",", ":")),
            encoding="utf-8",
            newline="\n",
        )
        set_svc("active\nactive\n", 0)
        self.fixture(docker_probe_reply=["active\nactive\n", 0])
        py_before = len(py_calls())
        rc, no_nl = run_shell("status", "docker-engine")
        self.assertEqual(0, rc, no_nl)
        self.assertEqual(("installed", "service-active"), (no_nl["state"], no_nl["phase"]))
        self.assertEqual(py_before, len(py_calls()))

        # Multi-line fixture.json with root group 0 must fail closed to unsafe-ordinary-user.
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false}\n',
            encoding="utf-8",
            newline="\n",
        )
        (self.root / "fixture.json").write_text(
            '{\n  "identity_mode": 384,\n  "groups": [\n    0\n  ]\n}\n',
            encoding="utf-8",
            newline="\n",
        )
        py_before = len(py_calls())
        rc, bad_group = run_shell("status", "docker-engine")
        self.assertNotEqual(0, rc, bad_group)
        self.assertEqual("unsafe-ordinary-user", bad_group["reason"])
        self.assertEqual(py_before + 1, len(py_calls()))
        self.fixture(identity_mode=0o600, groups=[1000], docker_probe_reply=None)

        # Oversized provision/state (>4096 bytes) must not bypass missing instance-user on non-UML.
        id_file = self.root / "etc/orchestella/instance-user"
        saved_id = id_file.read_bytes()
        prov_file = self.root / "var/lib/orchestella/provision/state"
        prov_file.parent.mkdir(parents=True, exist_ok=True)
        try:
            id_file.unlink()
            state_file.unlink(missing_ok=True)
            prov_file.write_text("runtime=uml\n" + ("x=1\n" * 1200), encoding="utf-8", newline="\n")
            py_before = len(py_calls())
            rc, oversized_prov = run_shell("status", "docker-engine")
            self.assertNotEqual(0, rc, oversized_prov)
            self.assertEqual("ordinary-user-action-required", oversized_prov["reason"])
            self.assertEqual(py_before + 1, len(py_calls()))
        finally:
            id_file.write_bytes(saved_id)
            id_file.chmod(0o600)
            prov_file.unlink(missing_ok=True)

        # Corrupt, oversized, or escaped install.lock/owner.json must fall back to Python instead of regex-scraping.
        state_file.write_text(
            '{"version":1,"profile":"docker-engine","state":"planned","installed":false}\n',
            encoding="utf-8",
            newline="\n",
        )
        install_lock.mkdir(exist_ok=True)
        try:
            for bad_owner, expected_reason in (
                ('{"pid":999999,"identity":"proc-boot-1:1" GARBAGE}\n', "corrupt-state"),
                ('{"pid":099999,"identity":"proc-boot-1:1"}\n', "corrupt-state"),
                ('{"pid":4242,"identity":"proc-boot-1:123456" BROKEN}\n', "corrupt-state"),
                ('{"pid":999999,"identity":"proc-boot-1:1","pad":"' + ("A" * 70000) + '"}\n', "oversized-state"),
            ):
                with self.subTest(owner_reason=expected_reason, prefix=bad_owner[:48]):
                    (install_lock / "owner.json").write_text(bad_owner, encoding="utf-8", newline="\n")
                    py_before = len(py_calls())
                    rc, bad_ow = run_shell("status", "docker-engine")
                    self.assertNotEqual(0, rc, bad_ow)
                    self.assertEqual(expected_reason, bad_ow["reason"])
                    self.assertEqual(py_before + 1, len(py_calls()))

            # Valid JSON owner with \uXXXX-escaped identity must fall back to Python so live-job decoding matches.
            cur_pid = os.getpid()
            live_ident = None
            try:
                host_boot = Path("/proc/sys/kernel/random/boot_id").read_text(encoding="utf-8").strip()
                host_fields = Path(f"/proc/{cur_pid}/stat").read_text(encoding="utf-8").rsplit(")", 1)[1].split()
                live_ident = f"{host_boot}:{host_fields[19]}"
            except OSError:
                live_ident = None
            if live_ident:
                esc_ident = live_ident[:-1] + f"\\u{ord(live_ident[-1]):04x}"
                (install_lock / "owner.json").write_text(
                    f'{{"pid":{cur_pid},"identity":"{esc_ident}"}}\n',
                    encoding="utf-8",
                    newline="\n",
                )
                py_before = len(py_calls())
                rc, esc_ow = run_shell("status", "docker-engine")
                self.assertEqual(0, rc, esc_ow)
                self.assertTrue(esc_ow["job_active"])
                self.assertEqual(py_before + 1, len(py_calls()))
        finally:
            (install_lock / "owner.json").unlink(missing_ok=True)
            if install_lock.exists():
                install_lock.rmdir()

        # Hardened bytecode import path (-E -S) ignores poisoned PYTHONPATH and produces valid output.
        poison_dir = self.root / "poison-pypath"
        poison_dir.mkdir(exist_ok=True)
        (poison_dir / "profilectl.py").write_text("raise RuntimeError('PYTHONPATH hijack')\n", encoding="utf-8", newline="\n")
        lib_dir = self.root / "cached-lib"
        lib_dir.mkdir(exist_ok=True)
        shutil.copyfile(FEATURES / "profilectl.py", lib_dir / "profilectl.py")
        shutil.copyfile(FEATURES / "inputs.json", lib_dir / "inputs.json")
        py_import = subprocess.run(
            [
                sys.executable, "-E", "-S", "-c",
                f'import sys; sys.path[0] = {str(lib_dir)!r}; import profilectl; sys.exit(profilectl.main())',
                "--test-root", str(self.root), "--test-runner", str(FEATURES / "tests/fake-runner.py"),
                "status", "docker-engine",
            ],
            capture_output=True, text=True, timeout=10,
            env={**os.environ, "PYTHONPATH": str(poison_dir)},
        )
        self.assertEqual(0, py_import.returncode, py_import.stderr)
        self.assertEqual("planned", json.loads(py_import.stdout)["state"])
        self.assertTrue(any((lib_dir / "__pycache__").glob("profilectl.*.pyc")))

    def test_dw07_stale_command_lock_with_orphan_temp_and_corrupt_owner_recovers(self):
        features = self.root / "var/lib/orchestella/features"
        features.mkdir(parents=True, exist_ok=True)
        cmd_lock = features / "command.lock"
        cmd_lock.mkdir()
        orphan = cmd_lock / (".owner.json." + "ab12" * 4)
        orphan.write_text('{"pid":9999}', encoding="utf-8")
        stale_ts = time.time() - 60
        os.utime(cmd_lock, (stale_ts, stale_ts))

        rc, status = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("planned", status["state"])
        self.assertFalse(cmd_lock.exists())

        cmd_lock.mkdir()
        (cmd_lock / "owner.json").write_text("{corrupt", encoding="utf-8")
        os.utime(cmd_lock, (stale_ts, stale_ts))
        rc, status = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertFalse(cmd_lock.exists())

        cmd_lock.mkdir()
        (cmd_lock / "bad-link").symlink_to(features)
        os.utime(cmd_lock, (stale_ts, stale_ts))
        rc, bad = self.ctl("status", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("unsafe-state-directory", bad["reason"])

    def test_dw07_corrupt_install_lock_owner_does_not_block_install_recovery(self):
        features = self.root / "var/lib/orchestella/features"
        features.mkdir(parents=True, exist_ok=True)
        install_lock = features / "install.lock"
        install_lock.mkdir()
        (install_lock / "owner.json").write_text("{corrupt", encoding="utf-8")

        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc)
        self.assertEqual("installing", accepted["state"])
        installed = self.wait("desktop-labwc", {"installed"})
        self.assertEqual("installed", installed["state"])
        self.assertFalse(install_lock.exists())

    def test_docker_cli_available_without_daemon_never_reports_ready(self):
        self.ctl("install", "docker-cli")
        installed = self.wait("docker-cli", {"installed", "failed"})
        self.assertEqual("installed", installed["state"])
        self.ctl("start", "docker-cli")
        started = self.wait("docker-cli", {"installed", "ready", "failed"})
        self.assertEqual("installed", started["state"])
        self.assertNotEqual("ready", started["state"])
        self.assertEqual("daemon-unverified", started["reason"])
        self.assertEqual("verified", started["docker_cli"])
        self.assertEqual("unverified", started["docker_daemon"])

    def test_docker_engine_missing_daemon_or_seccomp_or_vfs_fails_honestly(self):
        self.ctl("install", "docker-engine")
        installed = self.wait("docker-engine", {"installed", "failed"})
        self.assertEqual("installed", installed["state"])

        # Daemon down / unreachable after unit start
        self.fixture(docker_daemon_down=True)
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("docker-daemon-unavailable", failed["reason"])
        self.assertEqual("verified", failed["docker_cli"])
        self.assertEqual("unverified", failed["docker_daemon"])

        # Unconfined / missing seccomp
        self.fixture(docker_daemon_down=False, docker_seccomp_unconfined=True)
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("docker-seccomp-unavailable", failed["reason"])
        self.assertEqual("unverified", failed["docker_seccomp"])

        # Degraded vfs storage driver must not pass
        self.fixture(docker_seccomp_unconfined=False, docker_storage_driver="vfs")
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("docker-storage-degraded", failed["reason"])
        self.assertEqual("vfs", failed["docker_storage"])
        self.assertNotEqual("ready", failed["state"])

    def test_docker_engine_registry_outage_uses_verified_rootfs_and_removes_import(self):
        sample = b"synthetic Alpine input"
        inputs = json.loads((FEATURES / "inputs.json").read_text())
        pin = inputs["docker_engine"]["probe_rootfs"]
        pin.update(size=len(sample), sha256=hashlib.sha256(sample).hexdigest())
        (self.root / "inputs.json").write_text(json.dumps(inputs))
        archive = self.root / "probe.tgz"
        archive.write_bytes(sample)
        self.fixture(archive=archive.name, docker_pull_error="dial tcp: i/o timeout", docker_warning=True)
        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"}, require_inactive=True)
        self.ctl("start", "docker-engine")
        ready = self.wait("docker-engine", {"ready", "failed"}, require_inactive=True)
        self.assertEqual("ready", ready["state"], ready)
        self.assertEqual("alpine-rootfs", ready["docker_probe_source"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        image = "sha256:" + "b" * 64
        runs = [c for c in commands if c[:2] == ["docker", "run"]]
        self.assertEqual(5, len(runs))
        self.assertTrue(all(image in c for c in runs))
        self.assertIn(["docker", "image", "rm", image], commands)
        self.ctl("stop", "docker-engine")
        self.wait("docker-engine", {"installed"}, require_inactive=True)
        archive.unlink()
        self.fixture(docker_limits="max\n32")
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed", "ready"}, require_inactive=True)
        self.assertEqual("container-limits-failed", failed["reason"])
        self.assertEqual("unverified", failed["container_run"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        self.assertEqual(2, commands.count(["docker", "image", "rm", image]))

    def test_docker_engine_bad_registry_or_archive_never_runs_a_container(self):
        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"}, require_inactive=True)
        self.fixture(docker_pull_error="x509 certificate verification timeout")
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed", "ready"}, require_inactive=True)
        self.assertEqual("container-image-failed", failed["reason"])
        (self.root / "probe.tgz").write_bytes(b"truncated")
        self.fixture(archive="probe.tgz", docker_pull_error="context deadline exceeded")
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed", "ready"}, require_inactive=True)
        self.assertEqual("input-size-mismatch", failed["reason"])
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text().splitlines()]
        self.assertFalse(any(c[:3] == ["docker", "image", "import"] or c[:2] == ["docker", "run"]
                             for c in commands))

    def test_docker_engine_network_failure_classifies_and_cleans_probes(self):
        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"}, require_inactive=True)
        self.fixture(docker_network_fail=True)
        rc, _ = self.ctl("start", "docker-engine")
        self.assertEqual(0, rc)
        failed = self.wait("docker-engine", {"failed"}, require_inactive=True)
        self.assertEqual("container-network-failed", failed["reason"])
        self.assertEqual("container-dns", failed["phase"])
        self.assertEqual("verified", failed["container_info"])
        self.assertEqual("verified", failed["container_run"])
        self.assertEqual("unverified", failed["container_dns"])
        self.assertEqual("unverified", failed["container_tls"])
        self.assertNotEqual("ready", failed["state"])
        fixture = json.loads((self.root / "fixture.json").read_text())
        self.assertEqual({}, fixture.get("docker_containers", {}))
        self.assertEqual({}, fixture.get("docker_volumes", {}))

        # When DNS succeeds and HTTPS/TLS fails, state preserves container_dns=verified
        # and phase=container-tls so post-cleanup inspection distinguishes DNS vs TLS.
        self.fixture(docker_network_fail=False, docker_tls_fail=True)
        rc, _ = self.ctl("start", "docker-engine")
        self.assertEqual(0, rc)
        tls_failed = self.wait("docker-engine", {"failed"}, require_inactive=True)
        self.assertEqual("container-network-failed", tls_failed["reason"])
        self.assertEqual("container-tls", tls_failed["phase"])
        self.assertEqual("verified", tls_failed["container_dns"])
        self.assertEqual("unverified", tls_failed["container_tls"])
        self.assertNotEqual("ready", tls_failed["state"])

        # A subsequent start that fails before network must reset stale container_dns.
        self.fixture(docker_tls_fail=False, docker_daemon_down=True)
        rc, _ = self.ctl("start", "docker-engine")
        self.assertEqual(0, rc)
        daemon_failed = self.wait("docker-engine", {"failed"}, require_inactive=True)
        self.assertEqual("docker-daemon-unavailable", daemon_failed["reason"])
        self.assertEqual("unverified", daemon_failed["container_dns"])
        self.assertEqual("unverified", daemon_failed["container_tls"])

    def test_docker_engine_network_probe_shell_contract_dns_transient_eof_and_cert_fail(self):
        sh_bin = shutil.which("sh")
        if not sh_bin:
            git_bin = shutil.which("git")
            if git_bin:
                candidate = Path(git_bin).resolve().parent.parent / "bin" / "sh.exe"
                if candidate.is_file():
                    sh_bin = str(candidate)
        if not sh_bin:
            self.skipTest("POSIX sh unavailable on test host")

        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"})
        self.ctl("start", "docker-engine")
        self.wait("docker-engine", {"ready"}, require_inactive=True)
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text(encoding="utf-8").splitlines()]
        net_cmd = next(cmd for cmd in commands if cmd[:2] == ["docker", "run"] and "w0104-net" in cmd)
        probe_script = net_cmd[net_cmd.index("-ec") + 1]
        self.assertNotIn("--no-check-certificate", probe_script)
        self.assertNotIn("--network=host", " ".join(net_cmd))
        self.assertNotIn("--dns", net_cmd)

        stub_bin = self.root / "probe-bin"
        stub_bin.mkdir(parents=True, exist_ok=True)
        wget_log = self.root / "wget-calls.log"
        mode_file = self.root / "probe-mode.txt"

        def posix_path(p):
            text = p.resolve().as_posix()
            if os.name == "nt" and len(text) >= 2 and text[1] == ":":
                return "/" + text[0].lower() + text[2:]
            return text

        (stub_bin / "sleep").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8", newline="\n")
        (stub_bin / "sleep").chmod(0o755)
        (stub_bin / "nslookup").write_text(
            "#!/bin/sh\n"
            f'mode="$(cat "{posix_path(mode_file)}")"\n'
            '[ "$mode" = "dns-fail" ] && exit 1\n'
            'printf "Name: %s\\nAddress: 198.18.0.31\\n" "$1"\n'
            "exit 0\n",
            encoding="utf-8",
            newline="\n",
        )
        (stub_bin / "nslookup").chmod(0o755)
        (stub_bin / "wget").write_text(
            "#!/bin/sh\n"
            f'printf "%s\\n" "$*" >> "{posix_path(wget_log)}"\n'
            f'count="$(wc -l < "{posix_path(wget_log)}" | tr -d " ")"\n'
            f'mode="$(cat "{posix_path(mode_file)}")"\n'
            'if [ "$mode" = "tls-eof-then-ok" ] && [ "$count" -eq 1 ]; then\n'
            '  printf "error:0A000126:SSL routines::unexpected eof while reading\\nssl_client: SSL_connect\\nwget: error getting response: Connection reset by peer\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "tls-cert-fail" ]; then\n'
            '  printf "ssl_client: SSL_connect: certificate verify failed\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "tls-hostname-mismatch" ]; then\n'
            '  printf "ssl_client: Hostname mismatch\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "tls-x509-fail" ]; then\n'
            '  printf "ssl_client: SSL_connect: X509_V_ERR_DEPTH_ZERO_SELF_SIGNED_CERT\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "tls-alert-unknown-ca" ]; then\n'
            '  printf "ssl_client: tlsv1 alert unknown ca\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "http-403" ]; then\n'
            '  printf "wget: server returned error: HTTP/1.1 403 Forbidden\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "conn-refused" ]; then\n'
            '  printf "wget: can\'t connect to remote host: Connection refused\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            'if [ "$mode" = "tls-persistent-fail" ]; then\n'
            '  printf "wget: error getting response: Connection reset by peer\\n" >&2\n'
            "  exit 1\n"
            "fi\n"
            "exit 0\n",
            encoding="utf-8",
            newline="\n",
        )
        (stub_bin / "wget").chmod(0o755)

        def run_probe(mode):
            wget_log.unlink(missing_ok=True)
            mode_file.write_text(mode, encoding="utf-8", newline="\n")
            env = {**os.environ, "PATH": str(stub_bin) + os.pathsep + os.environ.get("PATH", "")}
            proc = subprocess.run(
                [sh_bin, "-ec", probe_script, "w0104-net", "example.com", "https://example.com/"],
                capture_output=True, text=True, timeout=10, env=env,
            )
            calls = wget_log.read_text(encoding="utf-8").splitlines() if wget_log.exists() else []
            return proc.returncode, proc.stdout, calls

        rc, out, calls = run_probe("dns-fail")
        self.assertEqual(11, rc)
        self.assertNotIn("ORCHESTELLA_CONTAINER_DNS=verified", out)
        self.assertEqual([], calls)

        rc, out, calls = run_probe("tls-eof-then-ok")
        self.assertEqual(0, rc)
        self.assertIn("ORCHESTELLA_CONTAINER_DNS=verified", out.splitlines())
        self.assertEqual(2, len(calls))
        self.assertTrue(all("-T 20" in call for call in calls))

        for non_retry_mode in ("tls-cert-fail", "tls-hostname-mismatch", "tls-x509-fail", "tls-alert-unknown-ca", "http-403", "conn-refused"):
            with self.subTest(mode=non_retry_mode):
                rc, out, calls = run_probe(non_retry_mode)
                self.assertEqual(12, rc)
                self.assertIn("ORCHESTELLA_CONTAINER_DNS=verified", out.splitlines())
                self.assertEqual(1, len(calls), f"{non_retry_mode} must not retry")

        rc, out, calls = run_probe("tls-persistent-fail")
        self.assertEqual(12, rc)
        self.assertIn("ORCHESTELLA_CONTAINER_DNS=verified", out.splitlines())
        self.assertEqual(2, len(calls))

    def test_docker_engine_acceptance_verifies_daemon_limits_volume_port_and_cleans(self):
        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"})
        self.ctl("start", "docker-engine")
        ready = self.wait("docker-engine", {"ready", "failed"})
        self.assertEqual("ready", ready["state"], ready)
        for key in ("docker_cli", "docker_daemon", "docker_seccomp",
                    "container_info", "container_run", "container_dns",
                    "container_tls", "container_volume", "container_port"):
            self.assertEqual("verified", ready[key], key)
        self.assertEqual("overlay2", ready["docker_storage"])
        self.assertEqual("v2", ready["docker_cgroup"])
        # W02·04: the verified package versions persist and ride the status
        # payload so the App feature card can render them.
        versions = ready.get("versions")
        self.assertIsInstance(versions, dict)
        self.assertIn("docker.io", versions)
        self.assertIn("docker-cli", versions)
        self.assertIn("containerd", versions)
        fixture = json.loads((self.root / "fixture.json").read_text())
        self.assertEqual({}, fixture.get("docker_containers", {}))
        self.assertEqual({}, fixture.get("docker_volumes", {}))
        with self.assertRaises(OSError):
            socket.create_connection(("127.0.0.1", fixture["docker_port"]), timeout=0.3)
        commands = (self.root / "commands.jsonl").read_text()
        self.assertIn("--memory=", commands)
        self.assertIn("--pids-limit=", commands)
        self.assertNotIn("--privileged", commands)
        self.assertIn("sha256:", commands)
        self.ctl("stop", "docker-engine")
        stopped = self.wait("docker-engine", {"installed"})
        self.assertEqual("installed", stopped["state"])
        self.assertEqual("unverified", stopped["docker_daemon"])

    def test_uml_runtime_baseline_accepts_dbus_and_guest_agent_without_ssh(self):
        (self.root / "var/lib/orchestella/provision/state").write_text(
            "version=2\nstatus=ready\nruntime=uml\n", encoding="utf-8", newline="\n")
        self.fixture(services={"dbus.service": True, "orchestella-guest-agent.service": True})
        rc, accepted = self.ctl("install", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installing", accepted["state"])
        installed = self.wait("docker-engine", {"installed", "failed"})
        self.assertEqual("installed", installed["state"], installed)

    def test_uml_runtime_baseline_rejects_missing_guest_agent_or_failed_state(self):
        (self.root / "var/lib/orchestella/provision/state").write_text(
            "version=2\nstatus=ready\nruntime=uml\n", encoding="utf-8", newline="\n")
        self.fixture(services={"dbus.service": True, "orchestella-guest-agent.service": False},
                     base_wait_seconds=0.3)
        self.ctl("install", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("base-service-unavailable", failed["reason"])

        (self.root / "var/lib/orchestella/provision/state").write_text(
            "version=2\nstatus=failed\nruntime=uml\n", encoding="utf-8", newline="\n")
        self.ctl("install", "docker-engine")
        failed_base = self.wait("docker-engine", {"failed"})
        self.assertEqual("base-provision-failed", failed_base["reason"])

    def test_docker_engine_idempotent_retry_and_old_disk_version_backfill(self):
        # Simulate an old Debian disk with pre-W02.04 installed state (no "versions" key)
        features_dir = self.root / "var/lib/orchestella/features"
        features_dir.mkdir(parents=True, exist_ok=True)
        (features_dir / "docker-engine.json").write_text(json.dumps({
            "version": 1, "profile": "docker-engine", "state": "installed",
            "installed": True, "reason": "none", "phase": "complete",
            "generation": "none", "units_version": 3, "user": "orchestella",
            "input": {"keyboard": False, "unicodeText": False, "pointer": False},
            "authenticationConfigured": False,
        }), encoding="utf-8")
        self.fixture(packages={
            "docker.io": "26.1.5+dfsg1-9+deb13u1",
            "docker-cli": "26.1.5+dfsg1-9+deb13u1",
            "containerd": "1.7.24~ds1-6",
            "runc": "1.1.15+ds1-2",
            "iptables": "1.8.11-2",
            "nftables": "1.1.3-1",
            "ca-certificates": "20250419",
            "python3": "3.13.3-1",
        })
        # Failure then recovery retry backfills versions and reaches ready
        self.fixture(docker_network_fail=True)
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("container-network-failed", failed["reason"])
        self.assertIsInstance(failed.get("versions"), dict)
        self.assertIn("docker.io", failed["versions"])

        self.fixture(docker_network_fail=False)
        self.ctl("start", "docker-engine")
        ready = self.wait("docker-engine", {"ready", "failed"})
        self.assertEqual("ready", ready["state"], ready)
        self.assertIn("docker.io", ready.get("versions", {}))
        # Idempotent start while already ready keeps the same generation
        rc, repeated = self.ctl("start", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual(ready["generation"], repeated["generation"])

    def test_docker_engine_stale_failure_reconciles_on_reboot_or_service_recovery(self):
        self.ctl("install", "docker-engine")
        self.wait("docker-engine", {"installed"})

        # 1. Same-boot container-run/network failure remains failed while services stay stopped.
        self.fixture(docker_network_fail=True)
        self.ctl("start", "docker-engine")
        failed = self.wait("docker-engine", {"failed"})
        self.assertEqual("container-network-failed", failed["reason"])
        rc, still_failed = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("failed", still_failed["state"])
        self.assertEqual("container-network-failed", still_failed["reason"])
        self.assertNotIn("state_boot", still_failed)

        # 2. After reboot with systemd auto-starting dockerd + containerd, stale prior-boot
        # failure must reconcile honestly to installed/service-active (never ready).
        self.fixture(
            boot_id="rebooted-docker-boot",
            services={"containerd.service": True, "docker.service": True},
        )
        rc, after_reboot = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", after_reboot["state"])
        self.assertEqual("service-active", after_reboot["phase"])
        self.assertEqual("none", after_reboot["reason"])
        self.assertEqual("unverified", after_reboot["container_run"])

        # 3. If services are stopped later, status reflects stopped.
        self.fixture(services={"containerd.service": False, "docker.service": False})
        rc, after_stop = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", after_stop["state"])
        self.assertEqual("stopped", after_stop["phase"])

        # 4. Same-boot daemon failure reconciles when services recover, without claiming ready.
        self.fixture(docker_network_fail=False, docker_daemon_down=True)
        self.ctl("start", "docker-engine")
        down = self.wait("docker-engine", {"failed"})
        self.assertEqual("docker-daemon-unavailable", down["reason"])
        self.fixture(
            docker_daemon_down=False,
            services={"containerd.service": True, "docker.service": True},
        )
        rc, recovered = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", recovered["state"])
        self.assertEqual("service-active", recovered["phase"])
        self.assertEqual("none", recovered["reason"])

        # 5. Legacy pre-state_boot failed state reconciles when services are active.
        features_dir = self.root / "var/lib/orchestella/features"
        (features_dir / "docker-engine.json").write_text(json.dumps({
            "version": 1, "profile": "docker-engine", "state": "failed",
            "installed": True, "reason": "container-run-failed", "phase": "container-run",
            "generation": "legacy-gen", "units_version": 3, "user": "orchestella",
        }), encoding="utf-8")
        rc, legacy_reconciled = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", legacy_reconciled["state"])
        self.assertEqual("service-active", legacy_reconciled["phase"])
        self.assertEqual("none", legacy_reconciled["reason"])

    def test_docker_engine_status_reconciliation_edge_cases_and_race_safety(self):
        self.ctl("install", "docker-engine")
        installed = self.wait("docker-engine", {"installed"})
        self.assertEqual("complete", installed["phase"])

        # 1. Partial active units (only containerd active, docker.service inactive) stay unstarted.
        self.fixture(services={"containerd.service": True, "docker.service": False})
        rc, partial = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", partial["state"])
        self.assertEqual("complete", partial["phase"])

        # systemctl returns 0 when either service is active. Issue a single
        # read (no replay of install/start), but require both individual lines.
        self.fixture(services={"containerd.service": False, "docker.service": True})
        log = self.root / "commands.jsonl"
        before = len(log.read_text().splitlines())
        rc, partial = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual(("installed", "complete"), (partial["state"], partial["phase"]))
        self.assertEqual([["systemctl", "is-active", "containerd.service", "docker.service"]],
                         [json.loads(line) for line in log.read_text().splitlines()[before:]])

        state_path = self.root / "var/lib/orchestella/features/docker-engine.json"
        snapshot = state_path.read_bytes()
        for output, code in (("active\n", 0), ("active\nactive\nactive\n", 0), ("garbage\nactive\n", 0),
                             ("active\nactive\n", 1), ("active\nactive\n", 3), ("inactive\ninactive\n", 0)):
            with self.subTest(output=output, code=code):
                self.fixture(docker_probe_reply=[output, code])
                rc, malformed = self.ctl("status", "docker-engine")
                self.assertNotEqual(0, rc)
                self.assertEqual("failed", malformed["state"])
                self.assertEqual(snapshot, state_path.read_bytes())
        self.fixture(docker_probe_reply=None)

        # 2. Freshly installed phase=complete reconciles to service-active when both units run.
        self.fixture(services={"containerd.service": True, "docker.service": True})
        rc, complete_active = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", complete_active["state"])
        self.assertEqual("service-active", complete_active["phase"])

        # 3. Prior-boot cancelled state on an installed engine reconciles after reboot.
        features_dir = self.root / "var/lib/orchestella/features"
        (features_dir / "docker-engine.json").write_text(json.dumps({
            "version": 1, "profile": "docker-engine", "state": "cancelled",
            "installed": True, "reason": "cancelled", "phase": "stopped",
            "generation": "none", "units_version": 3, "user": "orchestella",
            "state_boot": "prior-cancelled-boot",
        }), encoding="utf-8")
        self.fixture(
            boot_id="rebooted-after-cancel",
            services={"containerd.service": True, "docker.service": True},
        )
        rc, after_cancel_reboot = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertEqual("installed", after_cancel_reboot["state"])
        self.assertEqual("service-active", after_cancel_reboot["phase"])
        self.assertEqual("none", after_cancel_reboot["reason"])

        # 4. TOCTOU race safety: a concurrent start launched during status's unlocked
        # units_active probe must never be clobbered back to installed/service-active.
        (features_dir / "docker-engine.json").write_text(json.dumps({
            "version": 1, "profile": "docker-engine", "state": "failed",
            "installed": True, "reason": "docker-daemon-unavailable", "phase": "docker-daemon",
            "generation": "none", "units_version": 3, "user": "orchestella",
            "state_boot": "rebooted-after-cancel",
        }), encoding="utf-8")
        self.fixture(
            delay_on="docker run",
            delay_seconds=1.5,
            services={"containerd.service": True, "docker.service": True},
            launch_during_probe={
                "unit": "docker.service",
                "action": "start",
                "profile": "docker-engine",
            },
        )
        rc, during_race = self.ctl("status", "docker-engine")
        self.assertEqual(0, rc)
        self.assertIn(during_race["state"], ("starting", "ready"), during_race)
        on_disk = json.loads((features_dir / "docker-engine.json").read_text(encoding="utf-8"))
        self.assertIn(on_disk["state"], ("starting", "ready"), on_disk)
        self.assertNotEqual("service-active", on_disk.get("phase"), on_disk)
        ready = self.wait("docker-engine", {"ready", "failed"}, require_inactive=True)
        self.assertEqual("ready", ready["state"], ready)

    def test_bootstrap_handoff_failure_reports_failed_instead_of_stalling(self):
        runner = FEATURES / "tests/fake-runner.py"
        os.chmod(runner, 0o755)
        features_dir = self.root / "var/lib/orchestella/features"
        features_dir.mkdir(parents=True, exist_ok=True)
        # Simulate pre-state failure during python3 -> profilectl handoff (no <profile>.json created).
        (features_dir / "command.lock").symlink_to("missing-lock-target")
        result = subprocess.run(
            ["bash", str(FEATURES / "bootstrap-python.sh"),
             "--test-root", self.root.as_posix(),
             "--test-runner", runner.as_posix(),
             "start", "docker-engine"],
            capture_output=True, text=True, timeout=5,
            env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
        )
        self.assertEqual(0, result.returncode)
        deadline = time.monotonic() + 10
        state = None
        while time.monotonic() < deadline:
            status_res = subprocess.run(
                ["bash", str(FEATURES / "bootstrap-python.sh"),
                 "--test-root", self.root.as_posix(),
                 "--test-runner", runner.as_posix(),
                 "status", "docker-engine"],
                capture_output=True, text=True, timeout=5,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
            )
            state = json.loads(status_res.stdout)
            if state["state"] == "failed":
                break
            time.sleep(0.05)
        self.assertIsNotNone(state)
        self.assertEqual("failed", state["state"], state)
        self.assertEqual("profilectl-handoff-failed", state["reason"], state)
        self.assertFalse((features_dir / "docker-engine.json").exists())

    def test_bootstrap_status_heals_stale_installing_state_without_live_process(self):
        runner = FEATURES / "tests/fake-runner.py"
        os.chmod(runner, 0o755)
        features_dir = self.root / "var/lib/orchestella/features"
        features_dir.mkdir(parents=True, exist_ok=True)
        lock_dir = features_dir / "python-bootstrap.lock"

        def run_status(profile):
            res = subprocess.run(
                ["bash", str(FEATURES / "bootstrap-python.sh"),
                 "--test-root", self.root.as_posix(),
                 "--test-runner", runner.as_posix(),
                 "status", profile],
                capture_output=True, text=True, timeout=5,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
            )
            self.assertEqual(0, res.returncode, res.stderr)
            self.assertEqual("", res.stderr)
            return json.loads(res.stdout)

        def write_installing(profile):
            state_path = features_dir / f"bootstrap-{profile}.json"
            state_path.write_text(
                json.dumps({
                    "version": 1,
                    "profile": profile,
                    "state": "installing",
                    "installed": False,
                    "reason": "none",
                    "phase": "bootstrap-python",
                    "generation": "none",
                    "input": {"keyboard": False, "unicodeText": False, "pointer": False},
                    "authenticationConfigured": False,
                }, separators=(",", ":")) + "\n",
                encoding="utf-8",
            )
            return state_path

        # 1. Stale installing state with dead lock PID/pgrp heals and clears the stale lock.
        state_file = write_installing("desktop-labwc")
        lock_dir.mkdir(parents=True, exist_ok=True)
        (lock_dir / "pid").write_text("999999\n", encoding="utf-8")
        (lock_dir / "pgrp").write_text("999999\n", encoding="utf-8")
        (lock_dir / "profile").write_text("desktop-labwc\n", encoding="utf-8")
        healed = run_status("desktop-labwc")
        self.assertEqual("failed", healed["state"], healed)
        self.assertEqual("interrupted", healed["reason"], healed)
        self.assertEqual("recovery-required", healed["phase"], healed)
        self.assertFalse(lock_dir.exists(), "stale lock directory must be cleaned on status self-heal")
        persisted = json.loads(state_file.read_text(encoding="utf-8"))
        self.assertEqual("failed", persisted["state"], persisted)
        self.assertEqual("interrupted", persisted["reason"], persisted)
        self.assertEqual("recovery-required", persisted["phase"], persisted)

        # 2. Stale installing state with missing lock directory also self-heals.
        podman_state = write_installing("podman")
        healed_missing_lock = run_status("podman")
        self.assertEqual("failed", healed_missing_lock["state"], healed_missing_lock)
        self.assertEqual("interrupted", healed_missing_lock["reason"], healed_missing_lock)
        self.assertEqual("recovery-required", healed_missing_lock["phase"], healed_missing_lock)
        self.assertEqual("failed", json.loads(podman_state.read_text(encoding="utf-8"))["state"])

        # 3. Active installing state with a live lock PID must remain installing and keep its lock.
        live_state = write_installing("docker-engine")
        lock_dir.mkdir(parents=True, exist_ok=True)
        (lock_dir / "pid").write_text(f"{os.getpid()}\n", encoding="utf-8")
        (lock_dir / "profile").write_text("docker-engine\n", encoding="utf-8")
        live = run_status("docker-engine")
        self.assertEqual("installing", live["state"], live)
        self.assertTrue(lock_dir.exists(), "active lock directory must not be removed")
        self.assertEqual("installing", json.loads(live_state.read_text(encoding="utf-8"))["state"])

    def test_docker_engine_version_pin_accepts_debian_tilde(self):
        # Debian 13 trixie ships containerd 1.7.24~ds1-6+deb13u1; inputs.json must accept it.
        self.fixture(package_versions={"containerd": "1.7.24~ds1-6+deb13u1"})
        rc, _ = self.ctl("install", "docker-engine")
        self.assertEqual(0, rc)
        ok = self.wait("docker-engine", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", ok["state"], ok)
        self.assertEqual("1.7.24~ds1-6+deb13u1", ok["versions"]["containerd"])

    def test_docker_engine_version_pin_rejects_lower_tilde(self):
        # Lower tilde / minor version must fail closed when real dpkg is present.
        if not shutil.which("dpkg"):
            self.skipTest("dpkg binary not available on host")
        self.fixture(package_versions={"containerd": "1.7.24~ds0-1"})
        rc, _ = self.ctl("install", "docker-engine")
        self.assertEqual(0, rc)
        bad = self.wait("docker-engine", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("failed", bad["state"], bad)
        self.assertEqual("package-version-unsupported", bad["reason"])

    def _configure_uml_baseline(self, distro_id="debian", version_id="13"):
        (self.root / "etc/os-release").write_text(
            f'ID={distro_id}\nVERSION_ID="{version_id}"\n',
            encoding="utf-8",
            newline="\n",
        )
        (self.root / "var/lib/orchestella/provision/state").write_text(
            "version=2\nstatus=ready\nruntime=uml\n",
            encoding="utf-8",
            newline="\n",
        )
        self.fixture(services={"dbus.service": True, "orchestella-guest-agent.service": True})

    def test_uml_desktop_labwc_supports_debian13_and_ubuntu2404_full_lifecycle(self):
        for distro_id, version_id in (("debian", "13"), ("ubuntu", "24.04")):
            with self.subTest(distro=distro_id, version=version_id):
                self.setUp()
                self._configure_uml_baseline(distro_id, version_id)
                payload_dir = self.root / "usr/local/lib/orchestella"
                payload_dir.mkdir(parents=True, exist_ok=True)
                (payload_dir / "desktop-labwc-rc.xml").write_text(
                    '<?xml version="1.0"?><labwc_config><!-- payload-rc --></labwc_config>\n',
                    encoding="utf-8",
                    newline="\n",
                )
                (payload_dir / "desktop-labwc-menu.xml").write_text(
                    '<?xml version="1.0"?><openbox_menu><!-- payload-menu --></openbox_menu>\n',
                    encoding="utf-8",
                    newline="\n",
                )
                (payload_dir / "desktop-pulse-default.pa").write_text(
                    "#!/usr/bin/pulseaudio -nF\n# payload-pulse\nload-module module-simple-protocol-tcp port=9104 listen=127.0.0.1\n",
                    encoding="utf-8",
                    newline="\n",
                )

                rc, probed = self.ctl("probe", "desktop-labwc")
                self.assertEqual(0, rc, probed)
                self.assertTrue(probed["selectable"])
                self.assertEqual(distro_id, probed["distro"])
                self.assertEqual(version_id, probed["distro_version"])

                rc, accepted = self.ctl("install", "desktop-labwc")
                self.assertEqual(0, rc, accepted)
                installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
                self.assertEqual("installed", installed["state"], installed)

                self.assertIn("wl-clipboard", (self.root / "commands.jsonl").read_text())

                display_unit = (self.root / "etc/systemd/system/orchestella-display-relay.service").read_text(encoding="utf-8")
                audio_unit = (self.root / "etc/systemd/system/orchestella-audio-relay.service").read_text(encoding="utf-8")
                self.assertIn("--transport uml-loopback", display_unit)
                self.assertIn("audio-relay.py --user orchestella --transport uml-loopback", audio_unit)

                user_home = self.root / "home" / "orchestella"
                self.assertIn("payload-rc", (user_home / ".config/labwc/rc.xml").read_text(encoding="utf-8"))
                self.assertIn("payload-menu", (user_home / ".config/labwc/menu.xml").read_text(encoding="utf-8"))
                self.assertIn("payload-pulse", (user_home / ".config/pulse/default.pa").read_text(encoding="utf-8"))

                rc, started = self.ctl("start", "desktop-labwc")
                self.assertEqual(0, rc, started)
                generation = started["generation"]
                awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
                self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
                clipboard_fifo = self.root / "run/orchestella/clipboard-inbound.fifo"
                if os.name == "posix":
                    self.assertTrue(clipboard_fifo.is_fifo())
                self.assertEqual("uml-loopback", awaiting["display_transport"])
                self.assertEqual("verified", awaiting["capture"])
                self.assertEqual("verified", awaiting["protocols"])
                self.assertEqual("verified", awaiting["audio_relay"])
                self.assertEqual("none", awaiting["audio_relay_reason"])

                rc, ready = self.ctl("confirm-frame", "desktop-labwc", generation)
                self.assertEqual(0, rc, ready)
                self.assertEqual("ready", ready["state"])

                rc, status = self.ctl("status", "desktop-labwc")
                self.assertEqual(0, rc, status)
                self.assertEqual("ready", status["state"])

                rc, _ = self.ctl("stop", "desktop-labwc")
                self.assertEqual(0, rc)
                stopped = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
                self.assertEqual("installed", stopped["state"], stopped)
                self.assertFalse(clipboard_fifo.exists())

                state_file = self.root / "var/lib/orchestella/features/desktop-labwc.json"
                broken = json.loads(state_file.read_text(encoding="utf-8"))
                broken.update(state="failed", phase="recovery-required", reason="interrupted")
                state_file.write_text(json.dumps(broken), encoding="utf-8")
                rc, recovered = self.ctl("recover", "desktop-labwc")
                self.assertEqual(0, rc, recovered)
                self.assertEqual("installed", recovered["state"])
                self.assertEqual("recovered", recovered["phase"])

    def test_uml_desktop_preserves_dw08_decoupled_audio_failure(self):
        self._configure_uml_baseline("ubuntu", "24.04")
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        self.fixture(fail_on="orchestella-desktop-pulseaudio.service", no_audio_endpoint=True)
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        self.assertEqual("unverified", awaiting["audio_relay"])
        self.assertEqual("pulseaudio-start-failed", awaiting["audio_relay_reason"])
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", started["generation"])
        self.assertEqual(0, rc, ready)
        self.assertEqual("ready", ready["state"])

    def test_uml_provisions_orchestella_user_idempotently_and_respects_existing_identity(self):
        self._configure_uml_baseline("ubuntu", "24.04")
        marker = self.root / "etc/orchestella/instance-user"
        marker.unlink(missing_ok=True)
        (self.root / "etc/passwd").write_text("root:x:0:0::/root:/bin/bash\n", encoding="utf-8", newline="\n")

        rc, probed = self.ctl("probe", "desktop-labwc")
        self.assertEqual(0, rc, probed)
        self.assertEqual("planned", probed["state"])

        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        self.assertEqual("orchestella", installed["user"])
        self.assertTrue(marker.is_file())
        self.assertEqual("orchestella\n", marker.read_text(encoding="ascii"))
        if os.name == "posix":
            self.assertEqual(0o600, marker.stat().st_mode & 0o777)
        passwd_text = (self.root / "etc/passwd").read_text(encoding="utf-8")
        self.assertIn("orchestella:x:1000:1000:", passwd_text)
        runtime_dir = self.root / "run/user/1000/orchestella"
        self.assertTrue(runtime_dir.is_dir())
        if os.name == "posix":
            self.assertEqual(0o700, runtime_dir.stat().st_mode & 0o777)
        commands = (self.root / "commands.jsonl").read_text(encoding="utf-8")
        self.assertIn('"useradd"', commands)

        # Idempotent re-install preserves identity and succeeds.
        rc, repeated = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, repeated)
        self.assertEqual("installed", repeated["state"])
        self.assertEqual("orchestella\n", marker.read_text(encoding="ascii"))

        # Existing custom identity on UML is respected idempotently without calling useradd.
        self.setUp()
        self._configure_uml_baseline("ubuntu", "24.04")
        self.identity("developer", uid=1001, gid=1001)
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        self.assertEqual("developer", installed["user"])
        self.assertEqual("developer\n", (self.root / "etc/orchestella/instance-user").read_text(encoding="ascii"))
        self.assertNotIn('"useradd"', (self.root / "commands.jsonl").read_text(encoding="utf-8"))
        self.assertTrue((self.root / "run/user/1001/orchestella").is_dir())

        # Unsafe instance-user still fails closed even on UML.
        self.setUp()
        self._configure_uml_baseline("ubuntu", "24.04")
        (self.root / "etc/orchestella/instance-user").write_text("root\n", encoding="ascii", newline="\n")
        rc, refused = self.ctl("install", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("ordinary-user-action-required", refused["reason"])

    def test_qemu_non_uml_keeps_strict_distro_and_missing_identity_gates(self):
        (self.root / "etc/os-release").write_text('ID=ubuntu\nVERSION_ID="24.04"\n', encoding="utf-8", newline="\n")
        rc, value = self.ctl("probe", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("unsupported-distro", value["reason"])

        (self.root / "etc/os-release").write_text('ID=debian\nVERSION_ID="13"\n', encoding="utf-8", newline="\n")
        (self.root / "etc/orchestella/instance-user").unlink()
        rc, value = self.ctl("install", "desktop-labwc")
        self.assertNotEqual(0, rc)
        self.assertEqual("ordinary-user-action-required", value["reason"])
        self.assertFalse((self.root / "commands.jsonl").exists())

    def test_uml_ubuntu_uses_noble_minimum_package_versions(self):
        self._configure_uml_baseline("ubuntu", "24.04")
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        commands = (self.root / "commands.jsonl").read_text(encoding="utf-8")
        self.assertIn('"0.7.1"', commands)
        self.assertIn('"0.7.2"', commands)
        self.assertIn('"0.3.0"', commands)
        self.assertNotIn('"0.8.3"', commands)

    def test_bootstrap_python_allows_ubuntu2404_desktop_only_on_uml(self):
        runner = FEATURES / "tests/fake-runner.py"
        os.chmod(runner, 0o755)

        def run_bootstrap(action):
            res = subprocess.run(
                ["bash", str(FEATURES / "bootstrap-python.sh"),
                 "--test-root", self.root.as_posix(),
                 "--test-runner", runner.as_posix(),
                 action, "desktop-labwc"],
                capture_output=True, text=True, timeout=5,
                env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
            )
            self.assertEqual("", res.stderr)
            return res.returncode, json.loads(res.stdout)

        # Non-UML Ubuntu 24.04 desktop-labwc must still fail closed with unsupported-distro.
        (self.root / "etc/os-release").write_text('ID=ubuntu\nVERSION_ID="24.04"\n', encoding="utf-8", newline="\n")
        (self.root / "var/lib/orchestella/provision/state").write_text(
            "version=2\nstatus=ready\n", encoding="utf-8", newline="\n"
        )
        rc, started = run_bootstrap("start")
        self.assertEqual(0, rc, started)
        deadline = time.monotonic() + 5
        state = None
        while time.monotonic() < deadline:
            _, state = run_bootstrap("status")
            if state["state"] == "failed":
                break
            time.sleep(0.05)
        self.assertIsNotNone(state)
        self.assertEqual("failed", state["state"], state)
        self.assertEqual("unsupported-distro", state["reason"], state)
        self.assertEqual("bootstrap", state["phase"], state)
        self.assertFalse((self.root / "commands.jsonl").exists())

        # UML Ubuntu 24.04 (runtime=uml in provision/state) must bootstrap python3 and hand off cleanly.
        self.setUp()
        self._configure_uml_baseline("ubuntu", "24.04")
        rc, started = run_bootstrap("start")
        self.assertEqual(0, rc, started)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text(encoding="utf-8").splitlines()]
        bootstrap = next(cmd for cmd in commands if "install" in cmd and cmd[-1] == "python3")
        self.assertIn("APT::Get::AllowUnauthenticated=false", bootstrap)

    def test_desktop_compositor_unit_selects_labwc_startup_or_session_flag(self):
        unit_rel = "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service"

        # Ubuntu 24.04 (labwc 0.7.1) defaults to -s (--startup), never invalid -S.
        self._configure_uml_baseline("ubuntu", "24.04")
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        ubuntu_unit = (self.root / unit_rel).read_text(encoding="utf-8")
        guest_home = "/" + "home" + "/orchestella"
        self.assertIn(
            f"/usr/bin/labwc -C {guest_home}/.config/labwc -s '/usr/bin/python3 -B /usr/local/lib/orchestella/feature-session.py desktop-apps'",
            ubuntu_unit,
        )
        self.assertNotIn(" -S ", ubuntu_unit)

        # Explicit labwc_supports_session=True overrides fallback to -S on start rewrite.
        self.fixture(labwc_supports_session=True)
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        rewritten_unit = (self.root / unit_rel).read_text(encoding="utf-8")
        self.assertIn(" -S '", rewritten_unit)
        self.assertNotIn(" -s '", rewritten_unit)

        # Debian 13 (labwc 0.8.x) keeps -S by default.
        self.setUp()
        self._configure_uml_baseline("debian", "13")
        rc, accepted = self.ctl("install", "desktop-labwc")
        self.assertEqual(0, rc, accepted)
        installed = self.wait("desktop-labwc", {"installed", "failed"}, require_inactive=True)
        self.assertEqual("installed", installed["state"], installed)
        debian_unit = (self.root / unit_rel).read_text(encoding="utf-8")
        self.assertIn(" -S '", debian_unit)
        self.assertNotIn(" -s '", debian_unit)

        # Explicit labwc_supports_session=False on Debian 13 switches unit to -s.
        self.fixture(labwc_supports_session=False)
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        debian_rewritten = (self.root / unit_rel).read_text(encoding="utf-8")
        self.assertIn(" -s '", debian_rewritten)
        self.assertNotIn(" -S '", debian_rewritten)

    def _plant_vulkan_icd(self, filename="orchestella_icd.json", libname="libvulkan_orchestella.so"):
        vk_dir = self.root / "etc/orchestella/vulkan"
        vk_dir.mkdir(parents=True, exist_ok=True)
        so_path = vk_dir / libname
        so_path.write_bytes(b"\x7fELFsynthetic-icd\n")
        icd_path = vk_dir / filename
        icd_path.write_text(
            json.dumps({
                "file_format_version": "1.0.0",
                "ICD": {"library_path": "/etc/orchestella/vulkan/" + libname, "api_version": "1.2.0"},
            }) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        return "/etc/orchestella/vulkan/" + filename

    def _plant_gpu_probe(self, payload):
        probe_path = self.root / "run/orchestella/gpu.probe.json"
        probe_path.parent.mkdir(parents=True, exist_ok=True)
        probe_path.write_text(json.dumps(payload) + "\n", encoding="utf-8", newline="\n")

    def test_desktop_vulkan_zink_launches_hardware_compositor_and_reports_structured_fields(self):
        self._configure_uml_baseline("debian", "13")
        icd_guest_path = self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
            "blender_gl43_supported": True,
            "blender_vk12_supported": True,
        })
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text(encoding="utf-8")
        self.assertIn("Environment=WLR_RENDERER=gles2\n", unit)
        self.assertIn("Environment=GALLIUM_DRIVER=zink\n", unit)
        self.assertIn("Environment=VK_ICD_FILENAMES=" + icd_guest_path + "\n", unit)
        self.assertNotIn("MESA_GL_VERSION_OVERRIDE", unit)
        self.assertNotIn("MESA_GLES_VERSION_OVERRIDE", unit)
        self.assertEqual("vulkan-zink", awaiting["renderer"])
        self.assertEqual("gles2", awaiting["compositor_renderer"])
        self.assertEqual("4.6", awaiting["gl_version"])
        self.assertEqual("1.2.198", awaiting["vk_api_version"])
        self.assertIs(True, awaiting["hardware_accelerated"])
        self.assertEqual("", awaiting["fallback_reason"])
        self.assertIs(True, awaiting["blender_gl43_supported"])
        self.assertIs(True, awaiting["blender_vk12_supported"])
        rc, probed = self.ctl("probe", "desktop-labwc")
        self.assertEqual(0, rc, probed)
        self.assertEqual("vulkan-zink", probed["renderer"])
        self.assertIs(True, probed["hardware_accelerated"])

        # Tier 2 basic-3d (device-4k: Vulkan 1.1.128, Zink GLES 3.2, no GL 4.3)
        self.setUp()
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "basic-3d",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.1.128",
            "gl_version": "3.1",
            "hardware_accelerated": True,
            "blender_gl43_supported": False,
            "blender_vk12_supported": False,
        })
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.ctl("start", "desktop-labwc")
        tier2 = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", tier2["state"], tier2)
        self.assertEqual("vulkan-gles3", tier2["renderer"])
        self.assertEqual("gles2", tier2["compositor_renderer"])
        self.assertEqual("3.1", tier2["gl_version"])
        self.assertEqual("1.1.128", tier2["vk_api_version"])
        self.assertIs(True, tier2["hardware_accelerated"])
        self.assertEqual("", tier2["fallback_reason"])
        self.assertIs(False, tier2["blender_gl43_supported"])
        self.assertIs(False, tier2["blender_vk12_supported"])

    def test_desktop_hardware_compositor_failure_falls_back_once_to_pixman(self):
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
            "blender_gl43_supported": True,
            "blender_vk12_supported": True,
        })
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.fixture(fail_hw_compositor=True)
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        self.assertEqual("pixman", awaiting["renderer"])
        self.assertEqual("pixman", awaiting["compositor_renderer"])
        self.assertIs(False, awaiting["hardware_accelerated"])
        self.assertEqual("compositor-init-failed", awaiting["fallback_reason"])
        self.assertIs(False, awaiting["blender_gl43_supported"])
        self.assertIs(False, awaiting["blender_vk12_supported"])
        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text(encoding="utf-8")
        self.assertIn("Environment=WLR_RENDERER=pixman\n", unit)
        self.assertIn("Environment=GALLIUM_DRIVER=llvmpipe\n", unit)
        self.assertNotIn("VK_ICD_FILENAMES", unit)
        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text(encoding="utf-8").splitlines()]
        compositor_starts = [
            call for call in commands
            if call[:1] == ["runuser"] and call[-2:] == ["start", "orchestella-desktop-compositor.service"]
        ]
        self.assertEqual(2, len(compositor_starts), compositor_starts)
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", started["generation"])
        self.assertEqual(0, rc, ready)
        self.assertEqual("ready", ready["state"])
        self.assertEqual("pixman", ready["renderer"])
        self.assertIs(False, ready["hardware_accelerated"])
        self.assertEqual("compositor-init-failed", ready["fallback_reason"])

    @unittest.skipUnless(os.name == "posix", "desktop applications use POSIX accounts")
    def test_uml_desktop_presets_are_private_and_leave_existing_profiles_alone(self):
        self._configure_uml_baseline("debian", "13")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        home = self.root / "home/orchestella"
        unit = home / ".config/systemd/user/orchestella-desktop-compositor.service"
        session = runpy.run_path(str(FEATURES / "feature-session.py"))
        stock = session["stock_workspace"]
        self.assertTrue(stock(home))
        self.assertIn("Environment=ORCHESTELLA_DESKTOP_PANEL=1", unit.read_text())
        panel = self.root / "panel"
        panel.mkdir()
        config = home / ".config/waybar/config"
        original = config.read_bytes()
        for theme in ("night", "day"):
            session["write_workspace"](panel, theme)
            bar = json.loads((panel / (theme + ".json")).read_text())
            self.assertTrue(bar["exclusive"])
            self.assertEqual("activate", bar["wlr/taskbar"]["on-click"])
            self.assertIn("/usr/bin/foot", bar["custom/shell"]["on-click"])
            self.assertNotIn("exec", bar["custom/shell"])
            self.assertTrue((panel / (theme + ".css")).is_file())
            self.assertIn("[colors]", (panel / (theme + ".ini")).read_text())
        self.assertEqual(original, config.read_bytes())
        style = config.with_name("style.css")
        style.write_text("/* user style */")
        self.assertFalse(stock(home))
        style.unlink()
        config.write_text("{}")
        self.assertFalse(stock(home))
        config.write_bytes(original)
        (home / ".config/foot/foot.ini").write_text("[main]\nfont=MyFont\n")
        self.assertFalse(stock(home))

    def test_uml_blend_preloads_only_the_system_driver_on_labwc_not_user_apps(self):
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({"available": True, "tier": "basic-3d",
                               "deviceType": "INTEGRATED_GPU", "deviceApiVersion": "1.1.128",
                               "hardware_accelerated": True})
        token = self.root / "run/orchestella/gpu.token"
        token.write_text("a" * 64, encoding="ascii")
        driver = self.root / "usr/local/lib/orchestella/libvulkan_orchestella.so"
        driver.parent.mkdir(parents=True, exist_ok=True)
        driver.write_bytes(b"ORCHESTELLA_DESKTOP_BLEND\x00")
        driver.chmod(0o755)
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.ctl("start", "desktop-labwc")
        state = self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)
        self.assertEqual("pixman", state["compositor_renderer"])
        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service")
        body = unit.read_text(encoding="utf-8")
        self.assertIn("LD_PRELOAD=/usr/local/lib/orchestella/libvulkan_orchestella.so /usr/bin/labwc", body)
        self.assertNotIn("Environment=LD_PRELOAD", body)
        self.assertIn("Environment=WLR_XWAYLAND=/bin/false", body)
        self.assertIn("Environment=WLR_RENDERER=pixman", body)

    def test_desktop_headless_pixman_compositor_preserves_client_vulkan_remoting(self):
        # Tier 2 basic-3d UML (no /dev/dri/renderD128) with live Orchestella Vulkan remoting
        # token + probe: labwc headless gles2 fails -> retries once with WLR_RENDERER=pixman
        # while preserving hardware Vulkan/Zink client acceleration and honest status fields.
        self._configure_uml_baseline("debian", "13")
        icd_guest_path = self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "basic-3d",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.1.128",
            "gl_version": "3.1",
            "hardware_accelerated": True,
            "blender_gl43_supported": False,
            "blender_vk12_supported": False,
        })
        token_path = self.root / "run/orchestella/gpu.token"
        token_path.parent.mkdir(parents=True, exist_ok=True)
        token_path.write_text("a" * 64 + "\n", encoding="ascii", newline="\n")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.fixture(fail_hw_compositor=True)

        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        self.assertEqual("vulkan-gles3", awaiting["renderer"])
        self.assertEqual("pixman", awaiting["compositor_renderer"])
        self.assertIs(True, awaiting["hardware_accelerated"])
        self.assertEqual("", awaiting["fallback_reason"])
        self.assertEqual("headless-compositor-pixman", awaiting["compositor_fallback_reason"])
        self.assertEqual("3.1", awaiting["gl_version"])
        self.assertEqual("1.1.128", awaiting["vk_api_version"])
        self.assertIs(False, awaiting["blender_gl43_supported"])
        self.assertIs(False, awaiting["blender_vk12_supported"])

        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text(encoding="utf-8")
        self.assertIn("Environment=WLR_RENDERER=pixman\n", unit)
        self.assertIn("Environment=GALLIUM_DRIVER=zink\n", unit)
        self.assertIn("Environment=VK_ICD_FILENAMES=" + icd_guest_path + "\n", unit)
        self.assertIn("Environment=ORCHESTELLA_VK_HOST=10.0.2.2\n", unit)
        self.assertIn("Environment=ORCHESTELLA_VK_TOKEN_FILE=/run/orchestella/gpu.token\n", unit)

        commands = [json.loads(line) for line in (self.root / "commands.jsonl").read_text(encoding="utf-8").splitlines()]
        compositor_starts = [
            call for call in commands
            if call[:1] == ["runuser"] and call[-2:] == ["start", "orchestella-desktop-compositor.service"]
        ]
        self.assertEqual(2, len(compositor_starts), compositor_starts)

        rc, ready = self.ctl("confirm-frame", "desktop-labwc", started["generation"])
        self.assertEqual(0, rc, ready)
        self.assertEqual("ready", ready["state"])
        self.assertEqual("vulkan-gles3", ready["renderer"])
        self.assertEqual("pixman", ready["compositor_renderer"])
        self.assertIs(True, ready["hardware_accelerated"])
        self.assertEqual("", ready["fallback_reason"])
        self.assertEqual("headless-compositor-pixman", ready["compositor_fallback_reason"])

        rc, _ = self.ctl("stop", "desktop-labwc")
        self.assertEqual(0, rc)
        stopped = self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.assertEqual("pixman", stopped["renderer"])
        self.assertIs(False, stopped["hardware_accelerated"])
        self.assertEqual("", stopped["compositor_fallback_reason"])

        # Tier 1 vulkan-zink-gl43 without /dev/dri/renderD128 preserves Tier 1 client acceleration too.
        self.setUp()
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
            "blender_gl43_supported": True,
            "blender_vk12_supported": True,
        })
        token_path = self.root / "run/orchestella/gpu.token"
        token_path.parent.mkdir(parents=True, exist_ok=True)
        token_path.write_text("b" * 64 + "\n", encoding="ascii", newline="\n")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.fixture(fail_hw_compositor=True)
        self.ctl("start", "desktop-labwc")
        tier1 = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", tier1["state"], tier1)
        self.assertEqual("vulkan-zink", tier1["renderer"])
        self.assertEqual("pixman", tier1["compositor_renderer"])
        self.assertIs(True, tier1["hardware_accelerated"])
        self.assertEqual("", tier1["fallback_reason"])
        self.assertEqual("headless-compositor-pixman", tier1["compositor_fallback_reason"])
        self.assertIs(True, tier1["blender_gl43_supported"])
        self.assertIs(True, tier1["blender_vk12_supported"])

        # Guardrail: if /dev/dri/renderD128 exists and hw compositor still fails, fall back fully to llvmpipe.
        self.setUp()
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
        })
        token_path = self.root / "run/orchestella/gpu.token"
        token_path.parent.mkdir(parents=True, exist_ok=True)
        token_path.write_text("c" * 64 + "\n", encoding="ascii", newline="\n")
        dri_node = self.root / "dev/dri/renderD128"
        dri_node.parent.mkdir(parents=True, exist_ok=True)
        dri_node.write_text("", encoding="ascii")
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.fixture(fail_hw_compositor=True)
        self.ctl("start", "desktop-labwc")
        drm_fallback = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", drm_fallback["state"], drm_fallback)
        self.assertEqual("pixman", drm_fallback["renderer"])
        self.assertIs(False, drm_fallback["hardware_accelerated"])
        self.assertEqual("compositor-init-failed", drm_fallback["fallback_reason"])

    def test_desktop_rejects_lavapipe_and_gpu_disabled_from_hardware_acceleration(self):
        # 1. CPU Vulkan / lavapipe must never launch hardware renderer or claim hardware_accelerated=True
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd("lvp_icd.aarch64.json", "libvulkan_lvp.so")
        self._plant_gpu_probe({
            "available": False,
            "tier": "llvmpipe",
            "deviceName": "llvmpipe (LLVM 19.1.7)",
            "deviceType": "VK_PHYSICAL_DEVICE_TYPE_CPU",
            "deviceApiVersion": "1.3.289",
            "hardware_accelerated": False,
        })
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.ctl("start", "desktop-labwc")
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", awaiting["state"], awaiting)
        self.assertEqual("pixman", awaiting["renderer"])
        self.assertEqual("pixman", awaiting["compositor_renderer"])
        self.assertIs(False, awaiting["hardware_accelerated"])
        self.assertEqual("cpu-vulkan-rejected", awaiting["fallback_reason"])
        self.assertIs(False, awaiting["blender_gl43_supported"])
        self.assertIs(False, awaiting["blender_vk12_supported"])
        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text(encoding="utf-8")
        self.assertIn("Environment=WLR_RENDERER=pixman\n", unit)
        self.assertNotIn("VK_ICD_FILENAMES", unit)

        # 2. ORCHESTELLA_GPU_DISABLED=1 / cmdline orchestella.gpu=0 forces pixman even with hardware probe
        self.setUp()
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
        })
        self.fixture(gpu_env={"ORCHESTELLA_GPU_DISABLED": "1"})
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.ctl("start", "desktop-labwc")
        disabled = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertEqual("awaiting-frame", disabled["state"], disabled)
        self.assertEqual("pixman", disabled["renderer"])
        self.assertEqual("pixman", disabled["compositor_renderer"])
        self.assertIs(False, disabled["hardware_accelerated"])
        self.assertEqual("disabled", disabled["fallback_reason"])
        unit = (self.root / "home/orchestella/.config/systemd/user/orchestella-desktop-compositor.service").read_text(encoding="utf-8")
        self.assertIn("Environment=WLR_RENDERER=pixman\n", unit)
        self.assertIn("Environment=GALLIUM_DRIVER=llvmpipe\n", unit)
        self.assertNotIn("VK_ICD_FILENAMES", unit)

        # 3. softpipe and swrast software renderers must also be rejected from hardware acceleration
        for sw_name in ("softpipe", "swrast"):
            with self.subTest(software_renderer=sw_name):
                self.setUp()
                self._configure_uml_baseline("debian", "13")
                self._plant_vulkan_icd()
                self._plant_gpu_probe({
                    "available": True,
                    "tier": "vulkan-zink-gl43",
                    "deviceName": f"Mesa {sw_name} software renderer",
                    "deviceType": "INTEGRATED_GPU",
                    "deviceApiVersion": "1.3.289",
                    "gl_version": "4.6",
                    "hardware_accelerated": True,
                })
                self.ctl("install", "desktop-labwc")
                self.wait("desktop-labwc", {"installed"}, require_inactive=True)
                self.ctl("start", "desktop-labwc")
                sw = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
                self.assertEqual("awaiting-frame", sw["state"], sw)
                self.assertEqual("pixman", sw["renderer"])
                self.assertEqual("pixman", sw["compositor_renderer"])
                self.assertIs(False, sw["hardware_accelerated"])
                self.assertEqual("cpu-vulkan-rejected", sw["fallback_reason"])
                self.assertIs(False, sw["blender_gl43_supported"])
                self.assertIs(False, sw["blender_vk12_supported"])

    def test_desktop_stop_and_boot_id_mismatch_reset_stale_gpu_fields(self):
        self._configure_uml_baseline("debian", "13")
        self._plant_vulkan_icd()
        self._plant_gpu_probe({
            "available": True,
            "tier": "vulkan-zink-gl43",
            "deviceName": "Orchestella Virtual Vulkan GPU (Host NDK)",
            "deviceType": "INTEGRATED_GPU",
            "deviceApiVersion": "1.2.198",
            "gl_version": "4.6",
            "hardware_accelerated": True,
            "blender_gl43_supported": True,
            "blender_vk12_supported": True,
        })
        self.ctl("install", "desktop-labwc")
        self.wait("desktop-labwc", {"installed"}, require_inactive=True)

        # 1. Start and confirm hardware-accelerated session, then stop -> status must reset GPU fields
        rc, started = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, started)
        awaiting = self.wait("desktop-labwc", {"awaiting-frame", "failed"}, require_inactive=True)
        self.assertIs(True, awaiting["hardware_accelerated"])
        rc, ready = self.ctl("confirm-frame", "desktop-labwc", started["generation"])
        self.assertEqual(0, rc, ready)
        self.assertEqual("ready", ready["state"])
        self.assertIs(True, ready["hardware_accelerated"])

        rc, _ = self.ctl("stop", "desktop-labwc")
        self.assertEqual(0, rc)
        stopped = self.wait("desktop-labwc", {"installed"}, require_inactive=True)
        self.assertEqual("pixman", stopped["renderer"])
        self.assertEqual("pixman", stopped["compositor_renderer"])
        self.assertIs(False, stopped["hardware_accelerated"])
        self.assertEqual("", stopped["fallback_reason"])
        self.assertEqual("", stopped["gl_version"])
        self.assertEqual("", stopped["vk_api_version"])
        self.assertIs(False, stopped["blender_gl43_supported"])
        self.assertIs(False, stopped["blender_vk12_supported"])

        # 2. Start again and confirm ready, then simulate reboot (boot_id mismatch) -> status must reset GPU fields
        rc, restarted = self.ctl("start", "desktop-labwc")
        self.assertEqual(0, rc, restarted)
        self.wait("desktop-labwc", {"awaiting-frame"}, require_inactive=True)
        rc, ready2 = self.ctl("confirm-frame", "desktop-labwc", restarted["generation"])
        self.assertEqual(0, rc, ready2)
        self.assertIs(True, ready2["hardware_accelerated"])

        self.fixture(boot_id="rebooted-synthetic-boot")
        rc, after_reboot = self.ctl("status", "desktop-labwc")
        self.assertEqual(0, rc, after_reboot)
        self.assertEqual("installed", after_reboot["state"])
        self.assertEqual("restart-required", after_reboot["reason"])
        self.assertEqual("pixman", after_reboot["renderer"])
        self.assertEqual("pixman", after_reboot["compositor_renderer"])
        self.assertIs(False, after_reboot["hardware_accelerated"])
        self.assertEqual("", after_reboot["fallback_reason"])
        self.assertEqual("", after_reboot["gl_version"])
        self.assertEqual("", after_reboot["vk_api_version"])
        self.assertIs(False, after_reboot["blender_gl43_supported"])
        self.assertIs(False, after_reboot["blender_vk12_supported"])

    def test_desktop_launch_script_hardware_gles2_and_single_shot_pixman_fallback(self):
        if os.name != "posix":
            self.skipTest("bash desktop launcher contract runs under POSIX/WSL")
        launch_script = FEATURES.parent / "scripts/orchestella-desktop-launch.sh"
        gfx_script = FEATURES.parent / "shell/10-orchestella-graphics.sh"
        icd_dir = self.root / "etc/orchestella/vulkan"
        icd_dir.mkdir(parents=True, exist_ok=True)
        so_path = icd_dir / "libvulkan_orchestella.so"
        so_path.write_bytes(b"\x7fELFsynthetic-icd\n")
        icd_path = icd_dir / "orchestella_icd.json"
        icd_path.write_text(
            json.dumps({
                "file_format_version": "1.0.0",
                "ICD": {"library_path": str(so_path), "api_version": "1.2.0"},
            }, ensure_ascii=False) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        probe_path = self.root / "gpu.probe.json"
        probe_path.write_text(
            json.dumps({
                "available": True,
                "tier": "vulkan-zink-gl43",
                "deviceType": "INTEGRATED_GPU",
                "deviceApiVersion": "1.2.198",
                "gl_version": "4.6",
                "hardware_accelerated": True,
            }) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        empty_dir = self.root / "empty"
        empty_dir.mkdir(exist_ok=True)
        cmdline = self.root / "cmdline"
        cmdline.write_text("console=ttyAMA0\n", encoding="utf-8", newline="\n")
        runtime_dir = self.root / "xdg-runtime"
        runtime_dir.mkdir(exist_ok=True)
        stub_bin = self.root / "launch-bin"
        stub_bin.mkdir(exist_ok=True)
        log_file = self.root / "labwc-calls.log"
        labwc_stub = stub_bin / "labwc"
        labwc_stub.write_text(
            "#!/bin/sh\n"
            'printf "renderer=%s gallium=%s icd=%s gl_ovr=%s reason=%s\\n" '
            '"${WLR_RENDERER:-}" "${GALLIUM_DRIVER:-}" "${VK_ICD_FILENAMES:-}" '
            '"${MESA_GL_VERSION_OVERRIDE:-__UNSET__}" "${ORCHESTELLA_GPU_FALLBACK_REASON:-}" '
            '>> "$ORCHESTELLA_TEST_LABWC_LOG"\n'
            'if [ "${ORCHESTELLA_TEST_FAIL_HW:-0}" = "1" ] && [ "${WLR_RENDERER:-}" != "pixman" ]; then\n'
            '    exit 1\n'
            'fi\n'
            'exit 0\n',
            encoding="utf-8",
            newline="\n",
        )
        labwc_stub.chmod(0o755)

        def run_launch(extra_env=None):
            log_file.unlink(missing_ok=True)
            fallback_file = runtime_dir / "orchestella-compositor-fallback"
            fallback_file.unlink(missing_ok=True)
            env = {
                "PATH": str(stub_bin) + os.pathsep + "/usr/bin:/bin",
                "XDG_RUNTIME_DIR": str(runtime_dir),
                "ORCHESTELLA_GRAPHICS_SCRIPT": str(gfx_script),
                "ORCHESTELLA_PROC_CMDLINE": str(cmdline),
                "ORCHESTELLA_VK_ICD_DIRS": str(icd_dir),
                "ORCHESTELLA_DRI_DIR": str(empty_dir),
                "ORCHESTELLA_SYS_DRM_DIR": str(empty_dir),
                "ORCHESTELLA_GPU_PROBE_FILE": str(probe_path),
                "ORCHESTELLA_VULKANINFO_BIN": str(empty_dir / "no-vulkaninfo"),
                "ORCHESTELLA_SKIP_DISPLAY_AGENT": "1",
                "ORCHESTELLA_SKIP_PGREP": "1",
                "ORCHESTELLA_SKIP_SOCKET_WATCHER": "1",
                "ORCHESTELLA_TEST_LABWC_LOG": str(log_file),
            }
            if extra_env:
                env.update(extra_env)
            proc = subprocess.run(
                ["bash", str(launch_script)],
                capture_output=True, text=True, timeout=10, env=env,
            )
            calls = log_file.read_text(encoding="utf-8").splitlines() if log_file.exists() else []
            return proc, calls, fallback_file

        # 1. Hardware Vulkan/Zink succeeds with WLR_RENDERER=gles2 on headless backend
        proc, calls, fb = run_launch()
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(1, len(calls), calls)
        self.assertIn("renderer=gles2 gallium=zink icd=" + str(icd_path), calls[0])
        self.assertIn("gl_ovr=__UNSET__", calls[0])
        self.assertFalse(fb.exists())

        # 2. Hardware gles2 fails -> single-shot automatic fallback to pixman + llvmpipe
        proc, calls, fb = run_launch({"ORCHESTELLA_TEST_FAIL_HW": "1"})
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(2, len(calls), calls)
        self.assertIn("renderer=gles2 gallium=zink", calls[0])
        self.assertIn("renderer=pixman gallium=llvmpipe icd= gl_ovr=__UNSET__ reason=compositor-init-failed", calls[1])
        self.assertIn("ORCHESTELLA_DESKTOP_FALLBACK", proc.stderr)
        self.assertTrue(fb.is_file())
        self.assertIn("compositor-init-failed", fb.read_text(encoding="utf-8"))

        # 3. ORCHESTELLA_GPU_DISABLED=1 goes straight to pixman in 1 call
        proc, calls, fb = run_launch({"ORCHESTELLA_GPU_DISABLED": "1"})
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(1, len(calls), calls)
        self.assertIn("renderer=pixman gallium=llvmpipe icd= gl_ovr=__UNSET__ reason=disabled", calls[0])


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("tests", nargs="*")
    options = parser.parse_args()
    OUTPUT = options.output.resolve()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    SYNTHETIC_ROOTS = OUTPUT / "synthetic-roots"
    temp_roots = None
    if os.name == "posix":
        probe = OUTPUT / (".posix-chmod-probe-" + uuid.uuid4().hex)
        try:
            probe.write_text("probe\n", encoding="ascii")
            probe.chmod(0o600)
            if (probe.stat().st_mode & 0o777) != 0o600:
                temp_roots = Path(tempfile.mkdtemp(prefix="orchestella-phase5-roots-"))
                SYNTHETIC_ROOTS = temp_roots
        finally:
            probe.unlink(missing_ok=True)
    suite = unittest.defaultTestLoader.loadTestsFromNames(options.tests, sys.modules[__name__]) if options.tests else unittest.defaultTestLoader.loadTestsFromTestCase(ProfileContracts)
    try:
        with (OUTPUT / "profile-contracts.log.txt").open("w", encoding="utf-8") as evidence:
            result = unittest.TextTestRunner(stream=evidence, verbosity=2).run(suite)
    finally:
        if temp_roots is not None:
            shutil.rmtree(temp_roots, ignore_errors=True)
    print(json.dumps({"suite": "synthetic-profile-cli", "tests": result.testsRun,
                      "failures": len(result.failures), "errors": len(result.errors), "skips": len(result.skipped),
                      "guestValidated": False}, separators=(",", ":")))
    sys.exit(0 if result.wasSuccessful() else 1)
