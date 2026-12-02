import contextlib
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile


APP = "io.github.nyzeep.orchestella.qa.w03"
TEST = f"{APP}.test"
CLASS = "io.github.nyzeep.orchestella.W03TerminalExperienceProbe"
COMPONENT = f"{TEST}/{CLASS}"
COMMIT = "0123456789abcdef0123456789abcdef01234567"
VERSION = "0.6.3-qa.w03.0123456"
SERIAL = "fake-adb-target"
OTHER_PACKAGES = (
    "io.github.nyzeep.orchestella",
    "io.github.nyzeep.orchestella.dev",
    "io.github.nyzeep.orchestella.qa.w0211",
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def phase_result(attempted, *, incomplete=0, overlaps=0):
    def summary(count, p50=None, p95=None, p99=None):
        if count == 0:
            p50 = p95 = p99 = None
        elif count == 1:
            p95 = p99 = p50
        return {"count": count, "p50_ms": p50, "p95_ms": p95, "p99_ms": p99}

    complete = attempted - incomplete
    start = {
        "refresh_hz": 60.0, "battery_temp_c": None, "battery_percent": 82,
        "battery_plugged": 0, "thermal_status": 0, "pss_kb": 34000,
    }
    return {
        "latency": {
            "submit_to_write": summary(complete, 0.25, 0.5, 0.5),
            "write_to_echo": summary(complete - overlaps, 2.75, 5.5, 5.5),
            "echo_to_present": summary(complete, 1, 2, 2),
            "submit_to_present": summary(complete, 4, 8, 8),
        },
        "queue": {
            "submitted": attempted, "completed": attempted, "dropped": 0, "max_depth": 1,
            "saturated": 0, "pump_chunks": 2 * attempted, "pump_chars": 100 * attempted,
        },
        "frames": {
            **summary(1, 11, 11, 11), "janky": 0, "janky_ratio": 0,
            "max_consecutive_janky": 0, "dropped_reports": 0, "frame_budget_ms": 1000 / 60,
        },
        "attempted": attempted,
        "incomplete": incomplete,
        "write_echo_overlaps": overlaps,
        "start": start,
        "end": {**start, "pss_kb": 34001},
    }


def probe_result(extras):
    phases = {
        "typing": phase_result(100),
        "color_flood": phase_result(5),
        "scroll_2000": phase_result(3),
        "landscape": phase_result(3),
        "portrait": phase_result(3),
        "font_resize": phase_result(6),
        "session_switch": phase_result(2),
        "reattach": phase_result(2, overlaps=1),
    }
    return {"schema": "orchestella-w03-terminal-probe-v1", **extras, "phases": phases}


def instrumentation_output(result):
    return (
        "INSTRUMENTATION_RESULT: w03_terminal_result=" + json.dumps(result) + "\n"
        "INSTRUMENTATION_CODE: -1\n"
    )


class FakeCommands:
    """Fake adb and SDK executables at the command boundary, with real local APK bytes."""

    def __init__(self, root):
        self.app_apk = root / "app.apk"
        self.test_apk = root / "test.apk"
        with zipfile.ZipFile(self.app_apk, "w") as apk:
            apk.writestr("lib/arm64-v8a/libqa.so", b"fake native payload")
        with zipfile.ZipFile(self.test_apk, "w") as apk:
            apk.writestr("fixture", b"fake instrumentation payload")
        self.commands = []
        self.installed = dict.fromkeys(OTHER_PACKAGES, "a" * 64)
        self.version = VERSION
        self.test_version = f"{VERSION}-apk.{digest(self.app_apk)}"
        self.app_package = APP
        self.test_package = TEST
        self.test_target = APP
        self.instrumentation = CLASS
        self.test_certificate = "c" * 64
        self.installed_digests = {}
        self.split_packages = set()
        self.registration = f"instrumentation:{COMPONENT} (target={APP})"
        self.page_size = "4096"
        self.instrument_output = self.successful_output
        self.app_files = {}
        self.corrupt_seed_stream = False
        self.seed_uploads = 0

    @staticmethod
    def successful_output(extras):
        return instrumentation_output(probe_result(extras))

    def __call__(self, cmd, *, check=True, timeout=120, stdin=None):
        self.commands.append(tuple(cmd))
        stdout = ""
        code = 0
        if cmd[0] == "fake-analyzer":
            package = self.app_package
            version = self.version
            instrumentation = ""
            if Path(cmd[-1]) == self.test_apk:
                package = self.test_package
                version = self.test_version
                instrumentation = (
                    f'<instrumentation android:name="{self.instrumentation}" '
                    f'android:targetPackage="{self.test_target}"/>'
                )
            version_attr = "" if version is None else f' android:versionName="{version}"'
            stdout = (
                '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                f'package="{package}"{version_attr} android:versionCode="603">'
                f'<application android:debuggable="true"/>{instrumentation}</manifest>'
            )
        elif cmd[0] == "fake-signer":
            cert = self.test_certificate if Path(cmd[-1]) == self.test_apk else "c" * 64
            stdout = "Verifies\nSigner #1 certificate SHA-256 digest: " + cert + "\n"
        elif cmd == ["fake-adb", "devices", "-l"]:
            stdout = f"List of devices attached\n{SERIAL}\tdevice\n"
        else:
            if cmd[:3] != ["fake-adb", "-s", SERIAL]:
                raise AssertionError(f"Unexpected command: {cmd}")
            action = cmd[3:]
            if action == ["shell", "getconf", "PAGESIZE"]:
                stdout = self.page_size + "\n"
            elif action[:3] == ["install", "-r", "-t"]:
                source = Path(action[3])
                if source.name not in {self.app_apk.name, self.test_apk.name}:
                    raise AssertionError(f"Unknown installation candidate: {source.name}")
                package = APP if source.name == self.app_apk.name else TEST
                self.installed[package] = self.installed_digests.get(package, digest(source))
                stdout = "Success\n"
            elif action[:3] == ["shell", "pm", "path"]:
                if action[-1] in self.installed:
                    stdout = f"package:/data/app/{action[-1]}/base.apk\n"
                    if action[-1] in self.split_packages:
                        stdout += f"package:/data/app/{action[-1]}/split_config.arm64_v8a.apk\n"
                else:
                    code = 1
            elif action[:2] == ["shell", "sha256sum"]:
                stdout = f"{self.installed[Path(action[-1]).parent.name]}  {action[-1]}\n"
            elif action[:3] == ["shell", "dumpsys", "package"]:
                stdout = f"versionName={self.version}\nversionCode=603\n"
            elif action[:4] == ["shell", "pm", "list", "instrumentation"]:
                stdout = self.registration + "\n"
            elif action[:2] == ["shell", "-T"]:
                copy = re.fullmatch(
                    rf"run-as {re.escape(APP)} sh -c 'umask 077 && cat > (files/distro-inputs/[^ ]+)'",
                    action[2],
                )
                if copy is None or stdin is None:
                    raise AssertionError("Seed was not streamed into exact w03 app storage")
                self.seed_uploads += 1
                stream = stdin.read()
                self.app_files[copy[1]] = stream + (b"corrupt" if self.corrupt_seed_stream else b"")
            elif action[:3] == ["shell", "run-as", APP]:
                if action[3] == "sha256sum":
                    path = action[4]
                    if path in self.app_files:
                        stdout = f"{hashlib.sha256(self.app_files[path]).hexdigest()}  {path}\n"
                    else:
                        code = 1
                elif action[3:] == ["mkdir", "-p", "files/distro-inputs"]:
                    pass
                elif action[3:5] == ["mv", "-fT"]:
                    self.app_files[action[6]] = self.app_files.pop(action[5])
                elif action[3:5] == ["rm", "-f"] and ".w03-" in action[5]:
                    self.app_files.pop(action[5], None)
                else:
                    raise AssertionError(f"Unexpected app filesystem operation: {action}")
            elif action[:5] == ["shell", "am", "instrument", "-w", "-r"] and action[-1] == COMPONENT:
                extras = {action[index + 1]: action[index + 2] for index in range(5, len(action) - 1, 3)}
                stdout = self.instrument_output(extras)
            else:
                raise AssertionError(f"Unexpected adb operation: {action}")
        result = subprocess.CompletedProcess(cmd, code, stdout, "")
        if check:
            result.check_returncode()
        return result

    @property
    def adb_writes(self):
        return [cmd[3:] for cmd in self.commands if cmd[:3] == ("fake-adb", "-s", SERIAL) and (
            cmd[3] in {"install", "uninstall", "push"} or cmd[3:6] == ("shell", "am", "instrument")
        )]


class W03TerminalValidationTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.fake = FakeCommands(root)
        self.evidence = root / "evidence"

    def invoke(self, *options, run_cmd=None):
        import run_w03_terminal_validation as runner

        args = [
            "--device-alias", "device-4k", "--renderer", "canvas", "--distro", "alpine",
            "--profile", "fast", "--evidence-dir", str(self.evidence), "--studio-commit", COMMIT,
            "--app-apk", str(self.fake.app_apk), "--test-apk", str(self.fake.test_apk),
            "--adb", "fake-adb", "--apkanalyzer", "fake-analyzer", "--apksigner", "fake-signer",
        ]
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as error:
            status = runner.main(args + list(options), run_cmd=run_cmd or self.fake)
        return status, error.getvalue()

    def records(self):
        return [json.loads(line) for line in (self.evidence / "ledger.jsonl").read_text(encoding="utf-8").splitlines()]

    def test_dry_run_plans_exact_probe_without_adb_or_evidence(self):
        import run_w03_terminal_validation as runner

        def unexpected_command(*args, **kwargs):
            self.fail("offline plan started an external command")

        with tempfile.TemporaryDirectory() as temp, contextlib.redirect_stdout(io.StringIO()) as output:
            evidence = Path(temp) / "evidence"
            status = runner.main([
                "--dry-run", "--device-alias", "device-4k", "--renderer", "canvas",
                "--distro", "alpine", "--profile", "fast", "--evidence-dir", str(evidence),
            ], run_cmd=unexpected_command)
            self.assertEqual(status, 0)
            self.assertFalse(evidence.exists())
        self.assertIn(
            "io.github.nyzeep.orchestella.qa.w03.test/io.github.nyzeep.orchestella.W03TerminalExperienceProbe",
            output.getvalue(),
        )

    def test_evidence_must_be_outside_git_worktree(self):
        self.evidence = Path(__file__).resolve().parents[2] / "w03-evidence-must-not-be-created"
        self.assertEqual(self.invoke("--dry-run"), (1, "EVIDENCE_INSIDE_REPOSITORY: choose an external --evidence-dir\n"))
        self.assertFalse(self.evidence.exists())
        self.assertFalse(self.fake.commands)

    def test_evidence_paths_in_bare_git_repositories_are_rejected_before_preflight(self):
        temp = self.evidence.parent
        for refs_layout in ("refs", "packed-refs"):
            bare = temp / f"bare-{refs_layout}"
            (bare / "objects").mkdir(parents=True)
            (bare / "HEAD").write_text("ref: refs/heads/main\n", encoding="utf-8")
            if refs_layout == "refs":
                (bare / "refs").mkdir()
            else:
                (bare / "packed-refs").touch()
            existing = set(bare.iterdir())
            for mode, path in (((), bare), (("--dry-run",), bare / "nested" / "evidence")):
                with self.subTest(refs_layout=refs_layout, mode=mode):
                    self.evidence = path
                    self.fake.commands.clear()
                    self.assertEqual(self.invoke(*mode), (1, "EVIDENCE_INSIDE_REPOSITORY: choose an external --evidence-dir\n"))
                    self.assertFalse(self.fake.commands)
                    self.assertEqual(set(bare.iterdir()), existing)

    def test_host_rejects_unsupported_distro_profile_before_adb(self):
        self.assertEqual(self.invoke("--profile", "full"), (1, "GUEST_PROFILE_UNSUPPORTED: expected alpine/fast\n"))
        self.assertFalse(any(command[0] == "fake-adb" for command in self.fake.commands))
        self.assertFalse(self.evidence.exists())

    def test_connected_serial_is_rejected_as_alias_and_not_logged(self):
        status, stderr = self.invoke("--device-alias", SERIAL)
        self.assertEqual(status, 1)
        self.assertIn("DEVICE_ALIAS_MATCHES_SERIAL", stderr)
        self.assertNotIn(SERIAL, stderr)
        self.assertFalse(self.fake.adb_writes)

    def test_ipv4_device_alias_is_rejected_even_in_offline_plan(self):
        for mode in ((), ("--dry-run",)):
            for alias in ("192.0.2.42", "198.051.100.042"):
                with self.subTest(mode=mode, alias=alias):
                    self.fake.commands.clear()
                    status, stderr = self.invoke(*mode, "--device-alias", alias, "--serial", f"{alias}:5555")
                    self.assertEqual(status, 1)
                    self.assertIn("DEVICE_ALIAS_IPV4_FORBIDDEN", stderr)
                    self.assertNotIn(alias, stderr)
                    self.assertFalse(self.fake.commands)
                    self.assertFalse(self.evidence.exists())

    def test_records_probe_after_exact_incremental_install_and_byte_verification(self):
        self.assertEqual(self.invoke(), (0, ""))
        writes = self.fake.adb_writes
        self.assertEqual([(*cmd[:3], Path(cmd[-1]).name) for cmd in writes[:2]], [
            ("install", "-r", "-t", "app.apk"), ("install", "-r", "-t", "test.apk"),
        ])
        self.assertEqual(len(writes), 3)
        self.assertEqual(writes[2][:13], (
            "shell", "am", "instrument", "-w", "-r", "-e", "renderer", "canvas",
            "-e", "distro", "alpine", "-e", "profile",
        ))
        self.assertRegex(writes[2][-2], r"^[a-f0-9]{32}$")
        self.assertEqual(set(self.fake.installed), {*OTHER_PACKAGES, APP, TEST})
        [row] = self.records()
        self.assertEqual(row["binding"]["studio_commit"], COMMIT)
        self.assertEqual(row["binding"]["app_apk_sha256"], digest(self.fake.app_apk))
        self.assertEqual(row["binding"]["test_apk_sha256"], digest(self.fake.test_apk))
        self.assertEqual(row["binding"]["app_version_name"], VERSION)
        self.assertEqual(row["binding"]["test_version_name"], f"{VERSION}-apk.{digest(self.fake.app_apk)}")
        self.assertEqual(row["binding"]["device_alias"], "device-4k")
        self.assertEqual(row["binding"]["host_page_size"], 4096)
        self.assertEqual(row["result"]["run_token"], writes[2][-2])
        self.assertEqual(row["result"]["phases"]["typing"]["latency"]["submit_to_present"]["p95_ms"], 8)
        reattach = row["result"]["phases"]["reattach"]
        self.assertEqual(reattach["write_echo_overlaps"], 1)
        self.assertEqual(reattach["latency"]["write_to_echo"]["count"], 1)
        self.assertNotIn(SERIAL, json.dumps(row))

    def test_foreign_or_unverified_host_candidates_never_contact_adb(self):
        for index, (field, value, expected) in enumerate((
            ("app_package", OTHER_PACKAGES[0], "RELEASE_PACKAGE_FORBIDDEN"),
            ("app_package", OTHER_PACKAGES[1], "DEV_PACKAGE_FORBIDDEN"),
            ("app_package", OTHER_PACKAGES[2], "APP_PACKAGE_MISMATCH"),
            ("test_package", f"{OTHER_PACKAGES[2]}.test", "TEST_PACKAGE_MISMATCH"),
            ("test_target", OTHER_PACKAGES[0], "INSTRUMENTATION_TARGET_MISMATCH"),
            ("instrumentation", "io.github.nyzeep.orchestella.OtherProbe", "INSTRUMENTATION_CLASS_MISMATCH"),
            ("test_certificate", "b" * 64, "APK_SIGNATURE_MISMATCH"),
            ("version", "0.6.3-qa.w03.7654321", "STUDIO_COMMIT_MISMATCH"),
        )):
            with self.subTest(field=field, expected=expected), patch.object(self.fake, field, value):
                self.evidence = self.evidence.parent / f"foreign-{index}"
                self.fake.commands.clear()
                status, stderr = self.invoke()
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith(expected))
                self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
                self.assertEqual(set(self.fake.installed), set(OTHER_PACKAGES))

    def test_rejects_stale_or_missing_test_apk_version_before_adb_even_in_dry_run(self):
        app_digest = digest(self.fake.app_apk)
        invalid_versions = (
            None, "", VERSION, f"{VERSION}.dirty-apk.{app_digest}",
            f"{VERSION}-apk.{app_digest.upper()}", f"{VERSION}-apk.{app_digest[:-1]}",
            f"{VERSION}-apk.{app_digest}.extra",
        )
        for mode in ((), ("--dry-run",)):
            for index, test_version in enumerate(invalid_versions):
                with self.subTest(mode=mode, test_version=test_version):
                    self.evidence = self.evidence.parent / f"version-{bool(mode)}-{index}"
                    self.fake.test_version = test_version
                    self.fake.commands.clear()
                    self.assertEqual(self.invoke(*mode), (1, "TEST_APK_VERSION_MISMATCH\n"))
                    self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
                    self.assertFalse(self.evidence.exists())

    def test_dry_run_accepts_matching_qa_versions_including_dirty_suffix(self):
        for version in (VERSION, VERSION + ".dirty"):
            with self.subTest(version=version):
                self.fake.version = version
                self.fake.test_version = f"{version}-apk.{digest(self.fake.app_apk)}"
                self.fake.commands.clear()
                self.assertEqual(self.invoke("--dry-run"), (0, ""))
                self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
                self.assertFalse(self.evidence.exists())

    def test_rejects_old_test_apk_with_a_different_app_apk_at_the_same_dirty_version(self):
        self.fake.version = VERSION + ".dirty"
        first_digest = digest(self.fake.app_apk)
        self.fake.test_version = f"{self.fake.version}-apk.{first_digest}"
        self.assertEqual(self.invoke("--dry-run"), (0, ""))

        with zipfile.ZipFile(self.fake.app_apk, "a") as apk:
            apk.writestr("changed", b"different build at the same Studio HEAD")
        self.assertNotEqual(digest(self.fake.app_apk), first_digest)
        for mode in ((), ("--dry-run",)):
            with self.subTest(mode=mode):
                self.fake.commands.clear()
                self.assertEqual(self.invoke(*mode), (1, "TEST_APK_VERSION_MISMATCH\n"))
                self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
                self.assertFalse(self.evidence.exists())

    def test_installed_candidate_mismatch_never_launches_instrumentation(self):
        expected_registration = self.fake.registration
        for index, (field, value, expected) in enumerate((
            ("installed_digests", {APP: "2" * 64}, "INSTALLED_APP_APK_MISMATCH"),
            ("installed_digests", {TEST: "3" * 64}, "INSTALLED_TEST_APK_MISMATCH"),
            ("split_packages", {APP}, "INSTALLED_APK_SPLIT_UNVERIFIED"),
            ("registration", "forged prefix " + expected_registration, "INSTALLED_INSTRUMENTATION_MISMATCH"),
        )):
            with self.subTest(expected=expected), patch.object(self.fake, field, value):
                self.evidence = self.evidence.parent / f"installed-{index}"
                self.fake.commands.clear()
                status, stderr = self.invoke()
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith(expected))
                self.assertEqual(len(self.fake.adb_writes), 2)
                self.assertTrue(all(cmd[:3] == ("install", "-r", "-t") for cmd in self.fake.adb_writes))
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_package_change_during_probe_discards_result(self):
        def changed_candidate(extras):
            self.fake.installed[APP] = "4" * 64
            return self.fake.successful_output(extras)

        self.fake.instrument_output = changed_candidate
        self.assertEqual(self.invoke(), (1, "INSTALLED_APP_APK_MISMATCH\n"))
        self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_host_candidate_change_during_preflight_never_contacts_adb(self):
        class ChangingCommands:
            def __init__(self, fake):
                self.fake = fake

            def __call__(self, cmd, **kwargs):
                process = self.fake(cmd, **kwargs)
                if cmd[0] == "fake-analyzer" and Path(cmd[-1]) == self.fake.app_apk:
                    with zipfile.ZipFile(self.fake.app_apk, "a") as apk:
                        apk.writestr("replaced-during-inspection", b"different bytes")
                return process

        status, stderr = self.invoke(run_cmd=ChangingCommands(self.fake))
        self.assertEqual((status, stderr), (1, "CANDIDATE_CHANGED: app or test APK bytes changed after preflight\n"))
        self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))

    def test_records_exactly_ninety_percent_complete_with_one_valid_write_to_echo_sample(self):
        def at_threshold(extras):
            result = probe_result(extras)
            result["phases"]["typing"] = phase_result(100, incomplete=10, overlaps=89)
            result["phases"]["scroll_2000"] = phase_result(10, incomplete=1)
            return instrumentation_output(result)

        self.fake.instrument_output = at_threshold
        self.assertEqual(self.invoke(), (0, ""))
        [row] = self.records()
        typing = row["result"]["phases"]["typing"]
        self.assertEqual(typing["latency"]["submit_to_present"]["count"], 90)
        self.assertEqual(typing["write_echo_overlaps"], 89)
        self.assertEqual(typing["latency"]["write_to_echo"]["count"], 1)
        self.assertEqual(row["result"]["phases"]["scroll_2000"]["latency"]["submit_to_present"]["count"], 9)

    def test_rejects_low_completion_wrong_typing_count_or_all_overlaps_without_ledger_rows(self):
        for index, (phase, attempted, incomplete, overlaps, error) in enumerate((
            ("typing", 100, 11, 0, "PROBE_COMPLETION_RATE_TOO_LOW"),
            ("typing", 100, 99, 0, "PROBE_COMPLETION_RATE_TOO_LOW"),
            ("scroll_2000", 9, 1, 0, "PROBE_COMPLETION_RATE_TOO_LOW"),
            ("typing", 99, 0, 0, "PROBE_TYPING_ATTEMPTS_MISMATCH"),
            ("typing", 101, 0, 0, "PROBE_TYPING_ATTEMPTS_MISMATCH"),
            ("reattach", 2, 0, 2, "PROBE_WRITE_TO_ECHO_EMPTY"),
        )):
            with self.subTest(phase=phase, attempted=attempted, incomplete=incomplete, overlaps=overlaps):
                def below_threshold(extras):
                    result = probe_result(extras)
                    result["phases"][phase] = phase_result(attempted, incomplete=incomplete, overlaps=overlaps)
                    return instrumentation_output(result)

                self.evidence = self.evidence.parent / f"quality-{index}"
                self.fake.instrument_output = below_threshold
                self.assertEqual(self.invoke(), (1, f"{error}: {phase}\n"))
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_accepts_exactly_half_hertz_of_refresh_drift(self):
        def at_boundary(extras):
            result = probe_result(extras)
            result["phases"]["scroll_2000"]["end"]["refresh_hz"] = 60.5
            phase = result["phases"]["landscape"]
            phase["start"]["refresh_hz"] = 60.5
            phase["frames"]["frame_budget_ms"] = 1000 / 60.5
            return instrumentation_output(result)

        self.fake.instrument_output = at_boundary
        self.assertEqual(self.invoke(), (0, ""))
        [row] = self.records()
        self.assertEqual(row["result"]["phases"]["scroll_2000"]["end"]["refresh_hz"], 60.5)

    def test_rejects_unmeasured_or_unstable_refresh_rate_without_ledger_rows(self):
        cases = (
            (None, 60, "PROBE_SNAPSHOT_INVALID: landscape.start.refresh_hz"),
            (60, None, "PROBE_SNAPSHOT_INVALID: landscape.end.refresh_hz"),
            (60, 0, "PROBE_SNAPSHOT_INVALID: landscape.end.refresh_hz"),
            (60, 60.51, "PROBE_REFRESH_RATE_DRIFT: landscape"),
            (90, 60, "PROBE_REFRESH_RATE_DRIFT: landscape"),
        )
        for index, (start_hz, end_hz, error) in enumerate(cases):
            with self.subTest(start_hz=start_hz, end_hz=end_hz):
                def invalid_refresh(extras):
                    result = probe_result(extras)
                    phase = result["phases"]["landscape"]
                    phase["start"]["refresh_hz"] = start_hz
                    phase["end"]["refresh_hz"] = end_hz
                    phase["frames"]["frame_budget_ms"] = 1000 / (start_hz or 60)
                    return instrumentation_output(result)

                self.evidence = self.evidence.parent / f"refresh-{index}"
                self.fake.instrument_output = invalid_refresh
                self.assertEqual(self.invoke(), (1, f"{error}\n"))
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_dry_resume_rejects_a_ledger_with_an_under_sampled_phase(self):
        self.assertEqual(self.invoke(), (0, ""))
        [row] = self.records()
        row["result"]["phases"]["typing"] = phase_result(100, incomplete=99)
        canonical = json.dumps(row["result"], sort_keys=True, separators=(",", ":"))
        row["result_sha256"] = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        ledger = self.evidence / "ledger.jsonl"
        recorded = json.dumps(row) + "\n"
        ledger.write_text(recorded, encoding="utf-8")
        self.fake.commands.clear()

        self.assertEqual(self.invoke("--dry-run", "--resume"), (1, "PROBE_COMPLETION_RATE_TOO_LOW: typing\n"))
        self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
        self.assertEqual(ledger.read_text(encoding="utf-8"), recorded)

    def test_rejects_forged_or_incomplete_probe_results_without_ledger_rows(self):
        def invalid_result(extras, case):
            result = probe_result(extras)
            phase = result["phases"]["typing"]
            if case == "stale token":
                result["run_token"] = "0" * 32
            elif case == "wrong renderer":
                result["renderer"] = "textview"
            elif case == "wrong distro":
                result["distro"] = "debian"
            elif case == "wrong profile":
                result["profile"] = "full"
            elif case == "missing phase":
                result["phases"].pop("reattach")
            elif case == "extra phase":
                result["phases"]["synthetic"] = phase
            elif case == "empty phase":
                result["phases"]["typing"] = {}
            elif case == "zero with fabricated percentile":
                result["phases"]["reattach"]["latency"]["write_to_echo"].update(
                    count=0, p50_ms=None, p95_ms=None, p99_ms=0,
                )
            elif case == "zero end-to-end samples":
                phase["latency"]["submit_to_present"] = dict(count=0, p50_ms=None, p95_ms=None, p99_ms=None)
            elif case == "inconsistent overlap count":
                phase["write_echo_overlaps"] = 2
            elif case == "all stimuli incomplete":
                phase["incomplete"] = phase["attempted"]
            elif case == "nonmonotonic percentiles":
                phase["latency"]["submit_to_write"]["p50_ms"] = 50
            elif case == "nonfinite latency":
                phase["latency"]["submit_to_write"]["p99_ms"] = float("inf")
            elif case == "boolean count":
                phase["queue"]["max_depth"] = True
            elif case == "missing callback losses":
                phase["frames"].pop("dropped_reports")
            elif case == "zero frames":
                phase["frames"].update(count=0, p50_ms=None, p95_ms=None, p99_ms=None, janky_ratio=None)
            elif case == "frame budget disagrees with refresh":
                phase["frames"]["frame_budget_ms"] = 8
            elif case == "unrealizable frame streak":
                phase["frames"].update(janky=1, janky_ratio=1, max_consecutive_janky=0)
            elif case == "unspecified snapshot metric":
                phase["start"].pop("battery_temp_c")
            else:
                raise AssertionError(case)
            return instrumentation_output(result)

        for index, case in enumerate((
            "stale token", "wrong renderer", "wrong distro", "wrong profile", "missing phase", "extra phase",
            "empty phase", "zero with fabricated percentile", "zero end-to-end samples", "inconsistent overlap count",
            "all stimuli incomplete", "nonmonotonic percentiles", "nonfinite latency",
            "boolean count", "missing callback losses", "zero frames", "frame budget disagrees with refresh",
            "unrealizable frame streak", "unspecified snapshot metric",
        )):
            with self.subTest(case=case):
                self.evidence = self.evidence.parent / f"result-{index}"
                self.fake.instrument_output = lambda extras: invalid_result(extras, case)
                status, stderr = self.invoke()
                self.assertEqual(status, 1)
                self.assertIn("PROBE_", stderr)
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_requires_one_final_bundle_key_and_one_successful_finish(self):
        for index, transform in enumerate((
            lambda text: text.replace("INSTRUMENTATION_RESULT:", "INSTRUMENTATION_STATUS:"),
            lambda text: text.replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: 0"),
            lambda text: "INSTRUMENTATION_RESULT: shortMsg=crashed\n" + text,
            lambda text: "INSTRUMENTATION_CODE: -1\n" + text,
            lambda text: text.replace('"phases": {', '"phases": {}, "phases": {'),
            lambda text: text.replace('"schema": ', '\n"schema": '),
            lambda text: "INSTRUMENTATION_FAILED: device-dependent detail\n" + text,
        )):
            with self.subTest(case=index):
                self.evidence = self.evidence.parent / f"envelope-{index}"
                self.fake.instrument_output = lambda extras: transform(instrumentation_output(probe_result(extras)))
                status, stderr = self.invoke()
                self.assertEqual(status, 1)
                self.assertIn("PROBE_", stderr)
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_resume_appends_a_fresh_token_without_overwriting_manifest_or_reinstalling(self):
        self.assertEqual(self.invoke(), (0, ""))
        manifest = self.evidence / "candidate-manifest.json"
        original_manifest = manifest.read_bytes()
        self.fake.commands.clear()
        self.assertEqual(self.invoke("--resume", "--skip-install"), (0, ""))
        first, second = self.records()
        self.assertEqual(first["binding"], second["binding"])
        self.assertNotEqual(first["result"]["run_token"], second["result"]["run_token"])
        self.assertEqual(manifest.read_bytes(), original_manifest)
        self.assertEqual(len(self.fake.adb_writes), 1)
        self.assertEqual(self.fake.adb_writes[0][:3], ("shell", "am", "instrument"))

    def test_resume_rejects_changed_binding_before_adb_mutations(self):
        self.assertEqual(self.invoke(), (0, ""))
        ledger = self.evidence / "ledger.jsonl"
        original_ledger = ledger.read_bytes()
        for args, field in (
            (("--device-alias", "other-4k"), "device_alias"),
            (("--renderer", "textview"), "renderer"),
            (("--distro", "debian", "--profile", "full"), "distro"),
            (("--studio-commit", COMMIT[:-1] + "8"), "studio_commit"),
        ):
            with self.subTest(field=field):
                self.fake.commands.clear()
                status, stderr = self.invoke("--resume", *args)
                self.assertEqual(status, 1)
                self.assertIn(f"RESUME_BINDING_MISMATCH: {field}", stderr)
                self.assertFalse(self.fake.adb_writes)
        self.assertEqual(self.invoke("--resume", "--profile", "full"), (1, "GUEST_PROFILE_UNSUPPORTED: expected alpine/fast\n"))
        self.fake.page_size = "16384"
        self.fake.commands.clear()
        self.assertEqual(self.invoke("--resume"), (1, "RESUME_BINDING_MISMATCH: host_page_size\n"))
        self.assertFalse(self.fake.adb_writes)
        self.fake.page_size = "4096"
        original_test_version = self.fake.test_version
        for path, field in ((self.fake.app_apk, "app_apk_sha256"), (self.fake.test_apk, "test_apk_sha256")):
            with self.subTest(field=field):
                self.fake.commands.clear()
                before = path.read_bytes()
                with zipfile.ZipFile(path, "a") as apk:
                    apk.writestr("different", b"different APK bytes")
                self.fake.test_version = f"{self.fake.version}-apk.{digest(self.fake.app_apk)}"
                self.assertEqual(self.invoke("--resume"), (1, f"RESUME_BINDING_MISMATCH: {field}\n"))
                self.assertFalse(self.fake.adb_writes)
                path.write_bytes(before)
                self.fake.test_version = original_test_version
        self.assertEqual(ledger.read_bytes(), original_ledger)

    def test_resume_rejects_corrupt_forged_or_duplicate_evidence_before_adb_mutations(self):
        self.assertEqual(self.invoke(), (0, ""))
        ledger = self.evidence / "ledger.jsonl"
        original = ledger.read_bytes()
        [row] = self.records()
        row["result"]["phases"].pop("portrait")
        for contents in (
            original + original,
            original.rstrip(b"\n"),
            original + b'{"truncated":',
            original + b'\xff\n',
            (json.dumps(row) + "\n").encode("utf-8"),
        ):
            with self.subTest(contents=contents[:12]):
                ledger.write_bytes(contents)
                self.fake.commands.clear()
                status, stderr = self.invoke("--resume")
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith(("RESUME_", "CORRUPT_LEDGER_LINE", "PROBE_")))
                self.assertFalse(self.fake.adb_writes)
                self.assertEqual(ledger.read_bytes(), contents)

    def test_failed_probe_can_resume_same_candidate_and_fresh_mode_cannot_reuse_evidence(self):
        self.fake.instrument_output = lambda extras: "INSTRUMENTATION_CODE: 0\n"
        self.assertEqual(self.invoke()[0], 1)
        self.assertFalse((self.evidence / "ledger.jsonl").exists())
        self.fake.commands.clear()
        self.assertEqual(self.invoke()[0], 1)
        self.assertFalse(self.fake.adb_writes)
        self.fake.instrument_output = self.fake.successful_output
        self.assertEqual(self.invoke("--resume", "--skip-install"), (0, ""))
        self.assertEqual(len(self.records()), 1)

    def test_seed_rejects_unpinned_bytes_before_contacting_adb(self):
        seed = self.evidence.parent / "alpine-minirootfs-3.22.2-aarch64.tar.gz"
        seed.write_bytes(b"untrusted seed")
        self.assertEqual(self.invoke("--seed", str(seed)), (1, "ROOTFS_SEED_MISMATCH: alpine\n"))
        self.assertFalse(any(command[0] == "fake-adb" for command in self.fake.commands))
        self.assertFalse(self.evidence.exists())

    def test_seed_publishes_verified_qa_only_content_and_reuses_matching_cache(self):
        seed = self.evidence.parent / "alpine-minirootfs-3.22.2-aarch64.tar.gz"
        seed.write_bytes(b"fake pinned rootfs\x00\r\n")
        dest = f"files/distro-inputs/{seed.name}"
        self.fake.app_files[dest] = b"old unverified cache"
        self.fake.app_files["files/persistent-root"] = b"retain"
        with patch.dict("run_w03_terminal_validation.ROOTFS_PINS", {"alpine": (seed.name, digest(seed))}):
            self.assertEqual(self.invoke("--seed", str(seed)), (0, ""))
            self.assertEqual(self.fake.app_files, {dest: seed.read_bytes(), "files/persistent-root": b"retain"})
            self.assertEqual(self.fake.seed_uploads, 1)
            self.assertEqual(self.records()[0]["binding"]["seed"], {"filename": seed.name, "sha256": digest(seed)})
            self.assertEqual(self.invoke("--resume", "--skip-install", "--seed", str(seed)), (0, ""))
            self.assertEqual(self.fake.seed_uploads, 1)
            self.assertEqual(self.invoke("--resume", "--skip-install"), (1, "RESUME_BINDING_MISMATCH: seed\n"))

    def test_seed_digest_failure_keeps_existing_cache_and_never_launches_probe(self):
        seed = self.evidence.parent / "debian-13-rootfs.tar.xz"
        seed.write_bytes(b"fake pinned debian rootfs")
        dest = f"files/distro-inputs/{seed.name}"
        self.fake.app_files[dest] = b"retained original cache"
        self.fake.corrupt_seed_stream = True
        with patch.dict("run_w03_terminal_validation.ROOTFS_PINS", {"debian": (seed.name, digest(seed))}):
            status, stderr = self.invoke("--distro", "debian", "--profile", "full", "--seed", str(seed))
        self.assertEqual((status, stderr), (1, "ROOTFS_STAGE_DIGEST_MISMATCH: debian\n"))
        self.assertEqual(self.fake.app_files, {dest: b"retained original cache"})
        self.assertFalse(any(write[:3] == ("shell", "am", "instrument") for write in self.fake.adb_writes))


if __name__ == "__main__":
    unittest.main()
