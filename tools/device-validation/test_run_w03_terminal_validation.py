import contextlib
import hashlib
import io
import json
from pathlib import Path
import re
import shlex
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


def phase_result_v2(attempted, *, incomplete=0, overlaps=0, uml_rss_kb=65536, uml_hwm_kb=70000, uml_proc_count=2):
    phase = phase_result(attempted, incomplete=incomplete, overlaps=overlaps)
    phase["start"] = {
        **phase["start"],
        "uml_rss_kb": uml_rss_kb,
        "uml_hwm_kb": uml_hwm_kb,
        "uml_proc_count": uml_proc_count,
    }
    phase["end"] = {
        **phase["end"],
        "uml_rss_kb": uml_rss_kb + 128 if uml_rss_kb is not None else None,
        "uml_hwm_kb": uml_hwm_kb + 128 if uml_hwm_kb is not None else None,
        "uml_proc_count": uml_proc_count,
    }
    return phase


def lifecycle_checks_v2(distro="alpine", profile="fast"):
    pkg_modes = {
        "alpine": "alpine-offline-apk",
        "debian": "debian-offline-apt",
        "ubuntu": "ubuntu-online-apt",
    }
    return {
        "pkg_mode": pkg_modes[distro],
        "pkg_ok": True,
        "ctrl_c_interrupted_early": True,
        "ctrl_c_latency_ms": 145.5,
        "osc133_command_blocks": 6 if profile == "full" else 4,
        "decset_2026_frames": 3,
        "stty_landscape_match": True,
        "stty_portrait_match": True,
        "font_sizes_verified": [12, 18, 14],
        "font_stty_all_match": True,
        "drawer_new_ok": True,
        "drawer_rename_ok": True,
        "drawer_switch_ok": True,
        "drawer_close_ok": True,
        "reattach_bg_dwell_ms": 31200,
        "reattach_same_holder": True,
        "reattach_history_preserved": True,
    }


def probe_result_v2(extras):
    phases = {
        "typing": phase_result_v2(100),
        "color_flood": phase_result_v2(5),
        "pkg_output": phase_result_v2(4),
        "flood_ctrl_c": phase_result_v2(2),
        "sync_osc133": phase_result_v2(4),
        "scroll_2000": phase_result_v2(3),
        "landscape": phase_result_v2(3),
        "portrait": phase_result_v2(3),
        "font_resize": phase_result_v2(6),
        "session_switch": phase_result_v2(2),
        "reattach": phase_result_v2(2, overlaps=1),
    }
    distro = extras["distro"]
    profile = extras["profile"]
    return {
        "schema": "orchestella-w03-terminal-probe-v2",
        "suite": "pty-e2e",
        "run_token": extras["run_token"],
        "renderer": extras["renderer"],
        "distro": distro,
        "profile": profile,
        "phases": phases,
        "lifecycle_checks": lifecycle_checks_v2(distro, profile),
    }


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
        self.corrupt_fixture_stream = False
        self.fixture_uploads = 0
        self.chvt_stream_error = False
        self.chvt_stream_returncode = 0
        self.stream_fail_code = 0
        self.tmp_files = {}
        self.chmod_calls = []
        self.ps_before_output = "PID NAME ARGS\n1 init /system/bin/init\n"
        self.ps_after_output = "PID NAME ARGS\n1 init /system/bin/init\n"
        self.ps_calls = 0
        self.device_date = "12-03 18:00:00.000\n"
        self.logcat_output = ""
        self.logcat_returncode = 0

    @staticmethod
    def successful_output(extras):
        if extras.get("suite") == "pty-e2e":
            return instrumentation_output(probe_result_v2(extras))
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
                if stdin is None:
                    raise AssertionError("Stream upload missing stdin")
                if self.chvt_stream_error:
                    stdout = f"/system/bin/sh: chvt: can't find tty:  {action[2]}\r\n"
                    code = self.chvt_stream_returncode
                elif self.stream_fail_code != 0:
                    code = self.stream_fail_code
                else:
                    outer = shlex.split(action[2])
                    if outer[:4] != ["run-as", APP, "sh", "-c"] or len(outer) != 5:
                        raise AssertionError(f"Unexpected stream command: {action[2]}")
                    inner = shlex.split(outer[4])
                    if inner[:5] != ["umask", "077", "&&", "cat", ">"] or len(inner) != 6:
                        raise AssertionError(f"Unexpected stream inner command: {outer[4]}")
                    dest_path = inner[5]
                    if dest_path.startswith("files/distro-inputs/"):
                        self.seed_uploads += 1
                        corrupt = self.corrupt_seed_stream
                    elif dest_path.startswith(("files/w0206-apk-fixtures/", "files/w0104-fixtures/")):
                        self.fixture_uploads += 1
                        corrupt = self.corrupt_fixture_stream
                    else:
                        raise AssertionError(f"File was not streamed into allowed w03 app storage: {dest_path}")
                    stream = stdin.read()
                    self.app_files[dest_path] = stream + (b"corrupt" if corrupt else b"")
            elif action[0] == "push" and len(action) == 3 and action[2].startswith("/data/local/tmp/w03-stage-"):
                self.tmp_files[action[2]] = Path(action[1]).read_bytes()
            elif action[:3] == ["shell", "rm", "-f"] and len(action) == 4 and action[3].startswith("/data/local/tmp/w03-stage-"):
                self.tmp_files.pop(action[3], None)
            elif action[:3] == ["shell", "run-as", APP]:
                sub = shlex.split(" ".join(action[3:]))
                if sub[:2] == ["sh", "-c"] and len(sub) == 3:
                    inner = shlex.split(sub[2])
                    if inner[:4] != ["umask", "077", "&&", "cat"] or len(inner) != 7 or inner[5] != ">":
                        raise AssertionError(f"Unexpected fallback copy command: {sub[2]}")
                    src_tmp, dest_path = inner[4], inner[6]
                    if dest_path.startswith("files/distro-inputs/"):
                        self.seed_uploads += 1
                    elif dest_path.startswith(("files/w0206-apk-fixtures/", "files/w0104-fixtures/")):
                        self.fixture_uploads += 1
                    else:
                        raise AssertionError(f"Unexpected fallback dest: {dest_path}")
                    self.app_files[dest_path] = self.tmp_files[src_tmp]
                elif sub[0] == "sha256sum" and len(sub) == 2:
                    path = sub[1]
                    if path in self.app_files:
                        stdout = f"{hashlib.sha256(self.app_files[path]).hexdigest()}  {path}\n"
                    else:
                        code = 1
                elif sub[:2] == ["mkdir", "-p"] and len(sub) == 3 and (
                    sub[2] == "files/distro-inputs"
                    or sub[2] in {"files/w0206-apk-fixtures", "files/w0104-fixtures"}
                    or sub[2].startswith(("files/w0206-apk-fixtures/", "files/w0104-fixtures/"))
                ):
                    pass
                elif sub[:2] == ["mv", "-fT"] and len(sub) == 4:
                    self.app_files[sub[3]] = self.app_files.pop(sub[2])
                elif sub[:2] == ["rm", "-f"] and len(sub) == 3 and ".w03-" in sub[2]:
                    self.app_files.pop(sub[2], None)
                elif sub[:3] == ["chmod", "-R", "a+rX"] and len(sub) == 4 and sub[3] in {
                    "files/w0206-apk-fixtures", "files/w0104-fixtures",
                }:
                    self.chmod_calls.append(sub[3])
                else:
                    raise AssertionError(f"Unexpected app filesystem operation: {action}")
            elif action[:2] == ["shell", "ps"]:
                ps_args = shlex.split(" ".join(action[1:]))
                if ps_args != ["ps", "-A", "-o", "PID,NAME,ARGS"]:
                    raise AssertionError(f"Unexpected ps command: {ps_args}")
                stdout = self.ps_before_output if self.ps_calls == 0 else self.ps_after_output
                self.ps_calls += 1
            elif action[:2] == ["shell", "date"]:
                stdout = self.device_date
            elif action[:2] == ["shell", "logcat"]:
                if action[:9] != ["shell", "logcat", "-d", "-b", "crash", "-b", "system", "-b", "main"]:
                    raise AssertionError(f"Unexpected logcat buffers: {action}")
                stdout = self.logcat_output
                code = self.logcat_returncode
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


def _create_alpine_fixtures(root: Path) -> Path:
    fixtures = root / "w0206-apk-fixtures"
    payloads = {
        "keys/orchestella-w0206-test@orchestella.local.rsa.pub": b"-----BEGIN PUBLIC KEY-----\nTEST\n",
        "repo/aarch64/orchestella-probe-1.0.0-r0.apk": b"fake-signed-apk-bytes",
        "repo/aarch64/APKINDEX.tar.gz": b"fake-apkindex-bytes",
    }
    files_meta = {}
    for rel, content in payloads.items():
        fp = fixtures / rel
        fp.parent.mkdir(parents=True, exist_ok=True)
        fp.write_bytes(content)
        files_meta[rel] = {
            "size_bytes": len(content),
            "sha256": hashlib.sha256(content).hexdigest(),
        }
    lock = {
        "schema_version": 1,
        "fixture_id": "w0206-alpine-signed-apk-v1",
        "files": files_meta,
    }
    (fixtures / "fixture-lock.json").write_text(json.dumps(lock, indent=2), encoding="utf-8")
    return fixtures


def _create_debian_fixtures(root: Path) -> Path:
    fixtures = root / "w0104-fixtures"
    keyring_rel = "apt-repo/qa-w0104-archive.gpg"
    keyring_bytes = b"fake-gpg-keyring"
    (fixtures / keyring_rel).parent.mkdir(parents=True, exist_ok=True)
    (fixtures / keyring_rel).write_bytes(keyring_bytes)

    pkg_index_rel = "apt-repo/dists/trixie/main/binary-arm64/Packages"
    pkg_index_bytes = b"Package: ca-certificates\nVersion: 20250419+deb13u1\n"
    (fixtures / pkg_index_rel).parent.mkdir(parents=True, exist_ok=True)
    (fixtures / pkg_index_rel).write_bytes(pkg_index_bytes)

    inrelease_rel = "apt-repo/dists/trixie/InRelease"
    inrelease_text = (
        "-----BEGIN PGP SIGNED MESSAGE-----\n"
        "Hash: SHA256\n\n"
        "Suite: trixie\n"
        "SHA256:\n"
        f" {'9' * 64} 262 Release\n"
        f" {hashlib.sha256(pkg_index_bytes).hexdigest()} {len(pkg_index_bytes)} main/binary-arm64/Packages\n"
        "-----BEGIN PGP SIGNATURE-----\n"
        "FAKE\n"
        "-----END PGP SIGNATURE-----\n"
    )
    inrelease_bytes = inrelease_text.encode("utf-8")
    (fixtures / inrelease_rel).write_bytes(inrelease_bytes)

    deb_rel = "pool/main/c/containerd/containerd_1.7.24~ds1-6+deb13u1_arm64.deb"
    deb_bytes = b"fake-deb-payload-with-tilde-name"
    deb_fp = fixtures / "apt-repo" / deb_rel
    deb_fp.parent.mkdir(parents=True, exist_ok=True)
    deb_fp.write_bytes(deb_bytes)

    base_img_bytes = b"fake-base-image-tar"
    (fixtures / "base-image-arm64.tar").write_bytes(base_img_bytes)

    lock = {
        "schema": 1,
        "work_item": "W01.04",
        "offline_apt_repo": {
            "path": "apt-repo",
            "public_keyring": keyring_rel,
            "public_keyring_sha256": hashlib.sha256(keyring_bytes).hexdigest(),
            "inrelease_path": inrelease_rel,
            "inrelease_sha256": hashlib.sha256(inrelease_bytes).hexdigest(),
            "inrelease_size": len(inrelease_bytes),
        },
        "packages": [
            {
                "name": "containerd",
                "version": "1.7.24~ds1-6+deb13u1",
                "filename": deb_rel,
                "size": len(deb_bytes),
                "sha256": hashlib.sha256(deb_bytes).hexdigest(),
            }
        ],
        "base_image": {
            "tar_file": "base-image-arm64.tar",
            "tar_size": len(base_img_bytes),
            "tar_sha256": hashlib.sha256(base_img_bytes).hexdigest(),
        },
    }
    (fixtures / "w0104-lock.json").write_text(json.dumps(lock, indent=2), encoding="utf-8")
    return fixtures


class W03TerminalValidationV2Test(unittest.TestCase):
    def setUp(self):
        self.temp_root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.fake = FakeCommands(self.temp_root)
        self.evidence = self.temp_root / "evidence"

    def invoke(self, *options, distro="alpine", profile="fast", renderer="canvas", run_cmd=None):
        import run_w03_terminal_validation as runner

        args = [
            "--device-alias", "device-4k", "--renderer", renderer, "--distro", distro,
            "--profile", profile, "--evidence-dir", str(self.evidence), "--studio-commit", COMMIT,
            "--app-apk", str(self.fake.app_apk), "--test-apk", str(self.fake.test_apk),
            "--adb", "fake-adb", "--apkanalyzer", "fake-analyzer", "--apksigner", "fake-signer",
        ]
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
            status = runner.main(args + list(options), run_cmd=run_cmd or self.fake)
        return status, stdout_buf.getvalue(), stderr_buf.getvalue()

    def records(self):
        return [json.loads(line) for line in (self.evidence / "ledger.jsonl").read_text(encoding="utf-8").splitlines()]

    def test_v2_dry_run_plans_pty_e2e_with_fixtures_and_instance_id_offline(self):
        fixtures = _create_alpine_fixtures(self.temp_root)
        status, stdout, stderr = self.invoke(
            "--dry-run", "--suite", "pty-e2e",
            "--fixtures-dir", str(fixtures), "--instance-id", "w03_alpine-1.0",
        )
        self.assertEqual((status, stderr), (0, ""))
        self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))
        self.assertFalse(self.evidence.exists())
        plan = json.loads(stdout)
        self.assertEqual(plan["suite"], "pty-e2e")
        self.assertEqual(plan["instance_id"], "w03_alpine-1.0")
        self.assertEqual(plan["fixtures"]["lock_file"], "fixture-lock.json")
        self.assertEqual(plan["fixtures"]["lock_sha256"], digest(fixtures / "fixture-lock.json"))
        self.assertEqual(plan["fixtures"]["file_count"], 4)
        instr = plan["instrumentation_args"]
        self.assertIn("pty-e2e", instr)
        self.assertEqual(instr[instr.index("suite") - 1:instr.index("suite") + 2], ["-e", "suite", "pty-e2e"])
        self.assertEqual(
            instr[instr.index("instance_id") - 1:instr.index("instance_id") + 2],
            ["-e", "instance_id", "w03_alpine-1.0"],
        )

    def test_v2_records_pty_e2e_probe_11_phases_lifecycle_and_host_checks(self):
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--instance-id", "inst-01")
        self.assertEqual((status, stderr), (0, ""))
        manifest = json.loads((self.evidence / "candidate-manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(manifest["schema"], "orchestella-w03-terminal-validation-v2")
        self.assertEqual(manifest["binding"]["suite"], "pty-e2e")
        self.assertEqual(manifest["binding"]["instance_id"], "inst-01")
        self.assertIsNone(manifest["binding"]["fixtures"])
        [row] = self.records()
        self.assertEqual(row["schema"], "orchestella-w03-terminal-validation-v2")
        self.assertEqual(row["result"]["schema"], "orchestella-w03-terminal-probe-v2")
        self.assertEqual(row["result"]["suite"], "pty-e2e")
        self.assertEqual(len(row["result"]["phases"]), 11)
        self.assertIn("pkg_output", row["result"]["phases"])
        self.assertIn("flood_ctrl_c", row["result"]["phases"])
        self.assertIn("sync_osc133", row["result"]["phases"])
        self.assertEqual(row["result"]["phases"]["typing"]["start"]["uml_proc_count"], 2)
        self.assertEqual(row["result"]["lifecycle_checks"]["pkg_mode"], "alpine-offline-apk")
        self.assertEqual(row["host_checks"], {
            "residual_before_count": 0,
            "residual_after_count": 0,
            "residual_after_processes": [],
            "anr_detected": False,
            "logcat_file": f"run-{row['result']['run_token']}-logcat.txt",
        })
        instr_writes = [w for w in self.fake.adb_writes if w[:3] == ("shell", "am", "instrument")]
        self.assertEqual(len(instr_writes), 1)
        self.assertIn("suite", instr_writes[0])
        self.assertIn("pty-e2e", instr_writes[0])
        self.assertIn("instance_id", instr_writes[0])
        self.assertIn("inst-01", instr_writes[0])

    def test_v2_resume_appends_and_validates_host_and_lifecycle_checks(self):
        self.assertEqual(self.invoke("--suite", "pty-e2e")[0], 0)
        manifest_bytes = (self.evidence / "candidate-manifest.json").read_bytes()
        self.fake.commands.clear()
        self.fake.ps_calls = 0
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--resume", "--skip-install")
        self.assertEqual((status, stderr), (0, ""))
        self.assertEqual((self.evidence / "candidate-manifest.json").read_bytes(), manifest_bytes)
        first, second = self.records()
        self.assertNotEqual(first["result"]["run_token"], second["result"]["run_token"])

        # Cross-suite resume (v1 against v2 manifest) must fail before ADB mutations.
        self.fake.commands.clear()
        status, _, stderr = self.invoke("--resume", "--skip-install")
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("RESUME_"))
        self.assertFalse(self.fake.adb_writes)

        # Tampering host_checks or lifecycle_checks in ledger must fail on --resume before ADB.
        ledger = self.evidence / "ledger.jsonl"
        original_ledger = ledger.read_bytes()
        for label, mutate in (
            ("anr_detected true", lambda r: r["host_checks"].__setitem__("anr_detected", True)),
            ("residual_after_count 1", lambda r: r["host_checks"].__setitem__("residual_after_count", 1)),
            ("residual_after_processes non-empty", lambda r: r["host_checks"].__setitem__("residual_after_processes", [{"pid": 99}])),
            ("missing host_checks", lambda r: r.pop("host_checks")),
            ("low bg dwell", lambda r: (
                r["result"]["lifecycle_checks"].__setitem__("reattach_bg_dwell_ms", 10000),
                r.__setitem__(
                    "result_sha256",
                    hashlib.sha256(json.dumps(r["result"], sort_keys=True, separators=(",", ":")).encode("utf-8")).hexdigest(),
                ),
            )),
        ):
            with self.subTest(case=label):
                tampered = json.loads(json.dumps(first))
                mutate(tampered)
                ledger.write_text(json.dumps(tampered) + "\n", encoding="utf-8")
                self.fake.commands.clear()
                status, _, stderr = self.invoke("--suite", "pty-e2e", "--resume", "--skip-install")
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith(("RESUME_", "PROBE_")))
                self.assertFalse(self.fake.adb_writes)
        ledger.write_bytes(original_ledger)

    def test_v2_accepts_null_uml_rss_hwm_and_full_profile_osc133_threshold(self):
        def debian_null_rss(extras):
            res = probe_result_v2(extras)
            res["phases"]["typing"]["start"]["uml_rss_kb"] = None
            res["phases"]["typing"]["start"]["uml_hwm_kb"] = None
            res["phases"]["typing"]["start"]["uml_proc_count"] = 0
            res["lifecycle_checks"]["osc133_command_blocks"] = 6
            return instrumentation_output(res)

        self.fake.instrument_output = debian_null_rss
        status, _, stderr = self.invoke("--suite", "pty-e2e", distro="debian", profile="full")
        self.assertEqual((status, stderr), (0, ""))
        [row] = self.records()
        self.assertIsNone(row["result"]["phases"]["typing"]["start"]["uml_rss_kb"])
        self.assertEqual(row["result"]["lifecycle_checks"]["pkg_mode"], "debian-offline-apt")

    def test_v2_rejects_invalid_lifecycle_checks_and_v2_schema_violations(self):
        cases = (
            ("bg dwell too short", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("reattach_bg_dwell_ms", 29999)),
            ("drawer_rename_ok false", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("drawer_rename_ok", False)),
            ("pkg_ok int instead of bool", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("pkg_ok", 1)),
            ("osc133 < 6 on full", "debian", "full", lambda r: r["lifecycle_checks"].__setitem__("osc133_command_blocks", 5)),
            ("decset_2026_frames 0", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("decset_2026_frames", 0)),
            ("pkg_mode mismatch", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("pkg_mode", "debian-offline-apt")),
            ("wrong font_sizes_verified", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("font_sizes_verified", [12, 16, 14])),
            ("float in font_sizes_verified", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("font_sizes_verified", [12.0, 18, 14])),
            ("negative ctrl_c_latency_ms", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("ctrl_c_latency_ms", -0.5)),
            ("nan ctrl_c_latency_ms", "alpine", "fast", lambda r: r["lifecycle_checks"].__setitem__("ctrl_c_latency_ms", float("nan"))),
            ("missing lifecycle key", "alpine", "fast", lambda r: r["lifecycle_checks"].pop("drawer_close_ok")),
            ("missing v2 phase", "alpine", "fast", lambda r: r["phases"].pop("flood_ctrl_c")),
            ("wrong v2 schema", "alpine", "fast", lambda r: r.__setitem__("schema", "orchestella-w03-terminal-probe-v1")),
            ("wrong v2 suite", "alpine", "fast", lambda r: r.__setitem__("suite", "v1")),
            ("null uml_proc_count", "alpine", "fast", lambda r: r["phases"]["typing"]["start"].__setitem__("uml_proc_count", None)),
            ("negative uml_rss_kb", "alpine", "fast", lambda r: r["phases"]["typing"]["start"].__setitem__("uml_rss_kb", -1)),
            ("bool uml_hwm_kb", "alpine", "fast", lambda r: r["phases"]["typing"]["start"].__setitem__("uml_hwm_kb", True)),
        )
        for index, (label, distro, profile, mutate) in enumerate(cases):
            with self.subTest(case=label):
                self.evidence = self.temp_root / f"v2-invalid-{index}"
                self.fake.ps_calls = 0

                def emit(extras, fn=mutate):
                    res = probe_result_v2(extras)
                    fn(res)
                    return instrumentation_output(res)

                self.fake.instrument_output = emit
                status, _, stderr = self.invoke("--suite", "pty-e2e", distro=distro, profile=profile)
                self.assertEqual(status, 1)
                self.assertIn("PROBE_", stderr)
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_v2_fail_closed_on_residual_uml_processes_before_and_after_run(self):
        # Residual process before run must abort before am instrument.
        self.fake.ps_before_output = "PID NAME ARGS\n4321 libuml_kernel_full.so /data/local/libuml_kernel_full.so\n"
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("RESIDUAL_UML_PROCESSES_BEFORE_RUN"))
        self.assertFalse(any(w[:3] == ("shell", "am", "instrument") for w in self.fake.adb_writes))
        self.assertFalse((self.evidence / "ledger.jsonl").exists())

        # Residual process after run must abort and discard ledger row.
        self.evidence = self.temp_root / "evidence-residual-after"
        self.fake.commands.clear()
        self.fake.ps_calls = 0
        self.fake.ps_before_output = "PID NAME ARGS\n1 init /system/bin/init\n"
        self.fake.ps_after_output = "PID NAME ARGS\n9876 libuml_stub_full.so /data/user/0/libuml_stub_full.so\n"
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("RESIDUAL_UML_PROCESSES_AFTER_RUN"))
        self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_v2_fail_closed_on_anr_or_fatal_exception_but_ignores_other_apps(self):
        # Unrelated app ANR should NOT fail the run.
        self.fake.logcat_output = "12-03 18:01:00.000  1000  1001 E ActivityManager: ANR in com.example.other\n"
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual((status, stderr), (0, ""))

        # Target app ANR must fail closed with ANR_DETECTED.
        for index, log_text in enumerate((
            f"12-03 18:01:05.000  1000  1001 E ActivityManager: ANR in {APP} ({APP}/.MainActivity)\n",
            f"12-03 18:01:06.000  2000  2001 E AndroidRuntime: FATAL EXCEPTION: main\n"
            f"12-03 18:01:06.001  2000  2001 E AndroidRuntime: Process: {APP}, PID: 2000\n",
        )):
            with self.subTest(index=index):
                self.evidence = self.temp_root / f"evidence-anr-{index}"
                self.fake.ps_calls = 0
                self.fake.logcat_output = log_text
                status, _, stderr = self.invoke("--suite", "pty-e2e")
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith("ANR_DETECTED"))
                self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_alpine_fixtures_validation_and_idempotent_staging(self):
        fixtures = _create_alpine_fixtures(self.temp_root)
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--fixtures-dir", str(fixtures))
        self.assertEqual((status, stderr), (0, ""))
        self.assertEqual(self.fake.fixture_uploads, 4)
        self.assertIn("files/w0206-apk-fixtures/fixture-lock.json", self.fake.app_files)
        self.assertIn("files/w0206-apk-fixtures/repo/aarch64/orchestella-probe-1.0.0-r0.apk", self.fake.app_files)
        self.assertEqual(self.fake.chmod_calls, ["files/w0206-apk-fixtures"])

        # Second run reuses staged files with ZERO re-uploads.
        self.fake.ps_calls = 0
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--resume", "--skip-install", "--fixtures-dir", str(fixtures))
        self.assertEqual((status, stderr), (0, ""))
        self.assertEqual(self.fake.fixture_uploads, 4)

        # Resume without --fixtures-dir mismatches binding.
        self.fake.ps_calls = 0
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--resume", "--skip-install")
        self.assertEqual(status, 1)
        self.assertIn("RESUME_BINDING_MISMATCH: fixtures", stderr)

        # Stream corruption keeps existing cache and never launches probe.
        self.evidence = self.temp_root / "evidence-corrupt-stage"
        self.fake.commands.clear()
        self.fake.app_files.clear()
        self.fake.app_files["files/w0206-apk-fixtures/repo/aarch64/APKINDEX.tar.gz"] = b"old-cache"
        self.fake.corrupt_fixture_stream = True
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--fixtures-dir", str(fixtures))
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("FIXTURES_STAGE_DIGEST_MISMATCH"))
        self.assertEqual(self.fake.app_files["files/w0206-apk-fixtures/repo/aarch64/APKINDEX.tar.gz"], b"old-cache")
        self.assertFalse(any(w[:3] == ("shell", "am", "instrument") for w in self.fake.adb_writes))

        # Host file tamper rejected offline before ADB.
        self.fake.corrupt_fixture_stream = False
        self.fake.commands.clear()
        (fixtures / "repo/aarch64/APKINDEX.tar.gz").write_bytes(b"tampered")
        status, _, stderr = self.invoke("--dry-run", "--suite", "pty-e2e", "--fixtures-dir", str(fixtures))
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("FIXTURES_"))
        self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))

    def test_debian_fixtures_validation_and_idempotent_staging(self):
        fixtures = _create_debian_fixtures(self.temp_root)
        status, _, stderr = self.invoke(
            "--suite", "pty-e2e", "--fixtures-dir", str(fixtures),
            distro="debian", profile="full", renderer="canvas",
        )
        self.assertEqual((status, stderr), (0, ""))
        # 6 files: w0104-lock.json, base-image-arm64.tar, keyring, InRelease, Packages, .deb
        self.assertEqual(self.fake.fixture_uploads, 6)
        self.assertIn(
            "files/w0104-fixtures/apt-repo/pool/main/c/containerd/containerd_1.7.24~ds1-6+deb13u1_arm64.deb",
            self.fake.app_files,
        )
        self.assertIn("files/w0104-fixtures/apt-repo/dists/trixie/main/binary-arm64/Packages", self.fake.app_files)
        self.assertEqual(self.records()[0]["binding"]["fixtures"]["file_count"], 6)

        # Repeated run with TextView renderer reuses all 6 already-staged files with ZERO re-uploads!
        self.evidence = self.temp_root / "evidence-debian-textview"
        self.fake.ps_calls = 0
        status, _, stderr = self.invoke(
            "--suite", "pty-e2e", "--skip-install", "--fixtures-dir", str(fixtures),
            distro="debian", profile="full", renderer="textview",
        )
        self.assertEqual((status, stderr), (0, ""))
        self.assertEqual(self.fake.fixture_uploads, 6)

        # Corrupt .deb rejected offline before ADB.
        self.fake.commands.clear()
        (fixtures / "apt-repo/pool/main/c/containerd/containerd_1.7.24~ds1-6+deb13u1_arm64.deb").write_bytes(b"bad")
        status, _, stderr = self.invoke(
            "--dry-run", "--suite", "pty-e2e", "--fixtures-dir", str(fixtures),
            distro="debian", profile="full",
        )
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("FIXTURES_"))
        self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))

    def test_fixtures_dir_rejected_for_ubuntu_offline(self):
        fixtures = _create_alpine_fixtures(self.temp_root)
        for mode in (("--dry-run",), ()):
            with self.subTest(mode=mode):
                self.fake.commands.clear()
                status, _, stderr = self.invoke(
                    *mode, "--suite", "pty-e2e", "--fixtures-dir", str(fixtures),
                    distro="ubuntu", profile="full",
                )
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith("FIXTURES_UNSUPPORTED_FOR_DISTRO"))
                self.assertFalse(any(cmd[0] == "fake-adb" for cmd in self.fake.commands))

    def test_instance_id_validation_and_resume_binding(self):
        for bad_id in ("", "bad/id", "bad id", "a" * 65, "id;rm"):
            with self.subTest(instance_id=bad_id):
                self.fake.commands.clear()
                status, _, stderr = self.invoke("--dry-run", "--suite", "pty-e2e", "--instance-id", bad_id)
                self.assertEqual(status, 1)
                self.assertTrue(stderr.startswith("INSTANCE_ID_INVALID"))
                self.assertFalse(self.fake.commands)

        self.assertEqual(self.invoke("--suite", "pty-e2e", "--instance-id", "inst-A")[0], 0)
        self.fake.commands.clear()
        self.fake.ps_calls = 0
        status, _, stderr = self.invoke("--suite", "pty-e2e", "--resume", "--skip-install", "--instance-id", "inst-B")
        self.assertEqual(status, 1)
        self.assertIn("RESUME_BINDING_MISMATCH: instance_id", stderr)
        self.assertFalse(self.fake.adb_writes)

    def test_chvt_stream_error_falls_back_to_push_and_cleans_tmp(self):
        seed = self.temp_root / "alpine-minirootfs-3.22.2-aarch64.tar.gz"
        seed.write_bytes(b"fake pinned rootfs for chvt fallback")
        self.fake.chvt_stream_error = True
        self.fake.chvt_stream_returncode = 1
        with patch.dict("run_w03_terminal_validation.ROOTFS_PINS", {"alpine": (seed.name, digest(seed))}):
            status, _, stderr = self.invoke("--suite", "pty-e2e", "--seed", str(seed))
        self.assertEqual((status, stderr), (0, ""))
        self.assertEqual(self.fake.seed_uploads, 1)
        self.assertEqual(self.fake.app_files[f"files/distro-inputs/{seed.name}"], seed.read_bytes())
        self.assertEqual(self.fake.tmp_files, {})

        # Non-chvt stream error must fail closed instead of silently skipping upload.
        self.evidence = self.temp_root / "evidence-stream-fail"
        self.fake.app_files.clear()
        self.fake.chvt_stream_error = False
        self.fake.stream_fail_code = 2
        with patch.dict("run_w03_terminal_validation.ROOTFS_PINS", {"alpine": (seed.name, digest(seed))}):
            status, _, stderr = self.invoke("--suite", "pty-e2e", "--seed", str(seed))
        self.assertEqual(status, 1)
        self.assertIn("COMMAND_FAILED", stderr)

    def test_v2_logcat_archives_file_and_fails_closed_on_logcat_error(self):
        self.fake.logcat_output = "12-03 18:01:00.000  1000  1001 I ActivityManager: normal line\n"
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual((status, stderr), (0, ""))
        logcat_name = self.records()[0]["host_checks"]["logcat_file"]
        logcat_path = self.evidence / logcat_name
        self.assertTrue(logcat_path.is_file())
        self.assertEqual(logcat_path.read_text(encoding="utf-8"), self.fake.logcat_output)

        self.evidence = self.temp_root / "evidence-logcat-fail"
        self.fake.ps_calls = 0
        self.fake.logcat_returncode = 1
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual(status, 1)
        self.assertIn("COMMAND_FAILED", stderr)
        self.assertFalse((self.evidence / "ledger.jsonl").exists())

    def test_v2_rejects_non_zero_write_queue_drops(self):
        def dropped_output(extras):
            payload = probe_result_v2(extras)
            payload["phases"]["color_flood"]["queue"]["dropped"] = 1
            return instrumentation_output(payload)

        self.fake.instrument_output = dropped_output
        status, _, stderr = self.invoke("--suite", "pty-e2e")
        self.assertEqual(status, 1)
        self.assertTrue(stderr.startswith("PROBE_WRITE_QUEUE_DROPPED: color_flood"))
        self.assertFalse((self.evidence / "ledger.jsonl").exists())


if __name__ == "__main__":
    unittest.main()
