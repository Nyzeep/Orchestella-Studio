import argparse
import contextlib
import copy
import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

import run_w0209_fedora_validation as validation


FEDORA_FINGERPRINT = "ABCDEF0123456789ABCDEF0123456789ABCD1234"
FEDORA_SIGNER_ID = FEDORA_FINGERPRINT[-8:].lower()


def _sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _lock(artifact: dict | None = None) -> dict:
    return {
        "schema_version": 1,
        "distro_id": "fedora",
        "version": "45",
        "architecture": "aarch64",
        "package_manager": {
            "id": "rpm-dnf5",
            "command": "dnf5",
            "enabled_repository_ids": ["fedora", "updates"],
        },
        "artifact": artifact or {
            "file_name": "Fedora-45-Container-Base-20261201.aarch64-uml-rootfs.tar.gz",
            "size_bytes": 71_000_000,
            "sha256": "a" * 64,
        },
        "rootfs_inspection": {
            "gpg_keys": [{
                "name": "etc/pki/rpm-gpg/RPM-GPG-KEY-fedora-45-primary",
                "sha256": "b" * 64,
                "primary_fingerprints": [FEDORA_FINGERPRINT],
                "parse_status": "parsed",
            }],
        },
    }


class _FakeAdb:
    """Records the adb calls used to stage a fixture and reports chosen digests."""

    digests: list[str] = []
    calls: list[tuple[str, ...]] = []
    present: str | None = None
    panel: str = "Awake"
    settings: dict[tuple[str, str], str] = {}

    def __init__(self, serial: str, *, adb_path: str = "adb") -> None:
        self.serial = serial

    def run(self, *args: str, check: bool = True, timeout: int = 120):
        _FakeAdb.calls.append(args)
        if len(args) >= 5 and args[:3] == ("shell", "settings", "get"):
            val = _FakeAdb.settings.get((args[3], args[4]), "")
            return types.SimpleNamespace(returncode=0, stdout=f"{val}\n" if val else "", stderr="")
        if "dumpsys" in args and "power" in args:
            panel = _FakeAdb.panel
            return types.SimpleNamespace(
                returncode=0,
                stdout=f"  mWakefulness={panel}\n  mScreenOn={'true' if panel == 'Awake' else 'false'}\n",
                stderr="",
            )
        if "mktemp" in args:
            return types.SimpleNamespace(returncode=0, stdout="/data/local/tmp/w0209-stage.Ab123Z\n")
        if "sha256sum" in args:
            if _FakeAdb.present is not None:
                digest = _FakeAdb.present
                _FakeAdb.present = None if check is False else _FakeAdb.present
                return types.SimpleNamespace(returncode=0, stdout=f"{digest}  staged\n")
            if check is False:
                return types.SimpleNamespace(returncode=1, stdout="", stderr="No such file")
            digest = _FakeAdb.digests.pop(0) if _FakeAdb.digests else "0" * 64
            return types.SimpleNamespace(returncode=0, stdout=f"{digest}  staged\n")
        return types.SimpleNamespace(returncode=0, stdout="", stderr="")


class FedoraValidationTest(unittest.TestCase):
    PASS_RESULT: dict = {"code": -1, "result": {"w0105_status": "PASS"}, "stages": []}

    def setUp(self) -> None:
        _FakeAdb.calls = []
        _FakeAdb.digests = []
        _FakeAdb.present = None
        _FakeAdb.panel = "Awake"
        _FakeAdb.settings = {}
        self._real_client = validation.previous._AdbClient
        validation.previous._AdbClient = _FakeAdb
        self.addCleanup(setattr, validation.previous, "_AdbClient", self._real_client)

    # -- fixtures ---------------------------------------------------------

    def _state(self, boot_id: str) -> dict:
        return {
            "BOOT_ID": boot_id,
            "BOOT_ID_SHA256": _sha(boot_id),
            "MACHINE_ID_SHA256": "1" * 64,
            "RPMDB_SHA256": "3" * 64,
            "RPM_COUNT": "401",
            "TREE_NEVRA": "tree-0:2.2.1-2.fc45.aarch64",
            "TREE_QF_SHA256": "4" * 64,
            "TREE_HEADER_SHA256": "5" * 64,
            "TREE_VERIFY_CLEAN": "1",
            "DNF_CACHE_BYTES": "4096",
            "DNF_CACHE_ENTRIES": "0",
            "AGENT_ACTIVE": "active",
            "AGENT_ENABLED": "enabled",
            "SYSTEM_STATE": "running",
            "DISK_AVAIL_MB": "9000",
            "UPTIME_SECONDS": "164",
        }

    def _lifecycle(self, *, verified: bool = True, skip_saf: bool = False) -> dict:
        markers = list(validation.REQUIRED_MARKERS)
        payload = {
            "verified": verified,
            "stages": [
                {"name": name, "marker": marker, "ok": True}
                for name, marker in zip(
                    validation.ACTION_NAMES,
                    markers if skip_saf else markers + ["ORC_W0209_STATE_OK"],
                )
            ],
            "screenshots": [
                "/data/user/0/io.github.nyzeep.orchestella.qa.w0209/files/shots/01-wizard.png",
                "02-provision.png", "03-pty.png", "04-export.png", "05-import.png",
            ],
            "bridge_ready": True,
            "pty_guest_verified": True,
            "seed_cache_reclaimed": True,
            "rootfs_logical_bytes": 12 * (1 << 30),
            "rootfs_allocated_bytes": 750 * (1 << 20),
            "resolved_vcpus": 4,
            "configured_ram_mib": 4096,
            "package_stage": "VERIFIED",
            "install_stop": "CONFIRMED",
            "reboot_stop": "CONFIRMED",
            "baseline": {
                "OS_ID": "fedora", "VERSION_ID": "45",
                "PID1_COMM": "systemd", "PID1_EXE": "/usr/lib/systemd/systemd",
                "INIT_TARGET": "/usr/lib/systemd/systemd", "NATIVE_INIT": "1",
                "SYSTEMD_NEVRA": "systemd-0:257-4.fc45.aarch64",
                "SYSTEM_STATE": "running", "MULTI_USER_ACTIVE": "active",
                "AGENT_ACTIVE": "active", "AGENT_ENABLED": "enabled",
                "ROOT_SHELL_LOCKED": "1", "ROOT_UID0_COUNT": "1",
                "UID_GID_ANOMALY_COUNT": "0",
                "GUEST_PAGE_SIZE": "16384", "GUEST_NPROC": "4",
                "GUEST_MEMTOTAL_KIB": "4000000", "DISK_AVAIL_MB": "9000",
                "ROOT_FSTYPE": "ext4", "RPM_COUNT": "400",
                "MACHINE_ID_SHA256": "1" * 64, "RPMDB_SHA256": "2" * 64,
            },
            "dnf5": {
                "DNF5_PATH": "/usr/bin/dnf", "DNF5_RESOLVED": "/usr/bin/dnf5",
                "DNF5_VERSION": "5.2.15.0",
                "DNF5_RPM_NEVRA": "dnf5-0:5.2.15.0-1.fc45.aarch64",
                "ENABLED_REPO_IDS": "fedora,updates", "REPO_COUNT": "2",
                "REPO_FEDORA_GPGCHECK": "1", "REPO_FEDORA_REPO_GPGCHECK": "0",
                "REPO_FEDORA_SOURCE": "metalink",
                "REPO_FEDORA_URL": "https://mirrors.fedoraproject.org/metalink?repo=fedora-45&arch=aarch64",
                "REPO_UPDATES_GPGCHECK": "1", "REPO_UPDATES_REPO_GPGCHECK": "0",
                "REPO_UPDATES_SOURCE": "metalink",
                "REPO_UPDATES_URL": "https://mirrors.fedoraproject.org/metalink?repo=updates-released-f45&arch=aarch64",
                "DNF_CONFIG_MANAGER": "present",
                "GPGCHECK_LINES": "2", "REPO_FILE_COUNT": "2",
                "TREE_NEVRA": "tree-0:2.2.1-2.fc45.aarch64", "TREE_REPO": "fedora",
                "DOWNLOAD_RPM_COUNT": "1", "RPMKEYS_OK": "1",
                "TREE_SIGNER_KEY_ID": FEDORA_SIGNER_ID,
                "TREE_SIGNER_FINGERPRINT": FEDORA_FINGERPRINT.lower(),
                "RPM_SIGNER_KEY_IDS": FEDORA_SIGNER_ID,
                "RPM_TRANSACTION_VERIFIED": "1", "TREE_RUNS_OK": "1",
                "RPM_VERIFY_CLEAN": "1", "DNF_CACHE_ENTRIES": "0",
                "RPM_COUNT": "401", "RPMDB_SHA256": "3" * 64,
            },
            "state_before_stop": self._state("11111111-2222-3333-4444-555555555555"),
            "state_after_restart": self._state("66666666-7777-8888-9999-000000000000"),
            "selinux": {
                "SELINUX_CONFIG_PRESENT": "1", "SELINUX_CONFIG_MODE": "enforcing",
                "SELINUX_CONFIG_TYPE": "targeted", "SELINUX_MODE": "enforcing",
                "GETENFORCE": "Enforcing", "LSM_LIST": "capability,selinux",
                "SELINUXFS_MOUNTED": "1",
                "POLICY_PKG": "selinux-policy-targeted-0:42.1-1.fc45.noarch",
                "POLICYCOREUTILS_PKG": "policycoreutils-0:3.8-1.fc45.aarch64",
                "SELINUX_POLICY_PRESENT": "1", "SELINUX_LABELS_PRESENT": "1",
                "SELINUX_KERNEL_SUPPORT": "1",
                "INIT_SELINUX_LABEL": "system_u:object_r:systemd_exec_t:s0",
            },
            "saf": "SKIPPED" if skip_saf else "RESTORED",
        }
        if not skip_saf:
            payload.update({
                "saf_transport": "ANDROID_CONTENT_RESOLVER_DOWNLOADS",
                "saf_restored_state": self._state("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                "saf_restored_logical_bytes": payload["rootfs_logical_bytes"],
                "saf_root_volume_sha256": "8" * 64,
                "saf_stop": "CONFIRMED",
                "restore_identity": {
                    "distro": "fedora:45", "kernel_profile": "full-smp-arm64",
                    "volume_format": "RAW_SPARSE",
                },
            })
        return payload

    def _stage(self, digest: str, expected: str) -> float:
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "fedora-guest.sh"
            source.write_bytes(b"guest-bytes")
            _FakeAdb.digests = [digest, digest]
            return validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                source, "files/w0209-inputs/fedora-guest.sh", expected,
            )

    def _run_args(self, root: Path, *, device: str | None = "device-4k") -> argparse.Namespace:
        return argparse.Namespace(
            adb="adb",
            device=device,
            apk=root / "app.apk",
            test_apk=root / "test.apk",
            seed=root / "seed.tar.gz",
            guest_script=validation.GUEST_SCRIPT,
            out=root / "evidence",
            skip_saf=False,
        )

    # -- guest script -----------------------------------------------------

    def test_delivered_guest_script_is_lf_and_posix(self) -> None:
        validation.check_guest_script(validation.GUEST_SCRIPT)
        data = validation.GUEST_SCRIPT.read_bytes()
        text = data.decode("utf-8")
        self.assertNotIn(b"\r", data)
        self.assertTrue(data.startswith(b"#!/bin/sh\n"))
        for marker in validation.REQUIRED_MARKERS:
            self.assertIn(marker, text)
        self.assertIn("fail_w0209", text)

    def test_guest_script_fixes_dnf5_selinux_state_and_repo_parsing(self) -> None:
        text = validation.GUEST_SCRIPT.read_text(encoding="utf-8")

        # 1. DNF5_VERSION parses "dnf5 version 5.4.6.0", never cut -d ' ' -f1.
        self.assertNotIn("dnf --version 2>/dev/null | head -n 1 | cut -d ' ' -f1", text)
        self.assertIn("^dnf5[[:space:]]\\{1,\\}version[[:space:]]\\{1,\\}", text)

        # 2. TREE_REPO uses %{repoid}, never %{reponame}.
        self.assertIn("%{repoid}", text)
        self.assertNotIn("%{reponame}", text)

        # 3. POLICY_PKG & POLICYCOREUTILS_PKG guard rpm -q exit code cleanly.
        self.assertIn("if policy_pkg=$(rpm -q --qf \"$query_format\" selinux-policy-targeted 2>/dev/null)", text)
        self.assertIn("if coreutils_pkg=$(rpm -q --qf \"$query_format\" policycoreutils 2>/dev/null)", text)
        self.assertNotIn("selinux-policy-targeted 2>/dev/null || printf 'absent'", text)

        # 4. check_state waits for systemd readiness.
        check_state_body = text.split("check_state() {", 1)[1]
        self.assertIn("wait_system_ready >/dev/null", check_state_body)

        # 5. DNF5 cache inspection covers both /var/cache/libdnf5 and /var/cache/dnf.
        self.assertIn("/var/cache/libdnf5", text)
        self.assertIn("/var/cache/dnf", text)

        # 6. makecache runs before candidate selection, non-empty repoquery check, deterministic candidates.
        self.assertIn('pkg_candidates="ncdu jq bc patch dos2unix hexedit tree"', text)
        for dropped in ("sl ", "cowsay", "figlet"):
            self.assertNotIn(dropped, text)
        self.assertLess(text.index("dnf -y makecache"), text.index("for candidate in $pkg_candidates; do"))
        self.assertIn(
            '[ -n "$(dnf -q repoquery --available --arch aarch64 --latest-limit 1 "$candidate" 2>/dev/null)" ]',
            text,
        )

        # 7. TREE_SIGNER_FINGERPRINT captures tree_fingerprint directly for tree_nevra.
        self.assertIn("tree_fingerprint=$fingerprint", text)
        self.assertIn('emit TREE_SIGNER_FINGERPRINT "$tree_fingerprint"', text)
        self.assertNotIn('head -n 2 "$transaction/checksig"', text)

        # 8. repo_field resets current per file, matches strict \[*\] headers, allows whitespace around =.
        repo_field_body = text.split("repo_field() {", 1)[1].split("\n}\n", 1)[0]
        self.assertNotIn("\\[*\\]*)", repo_field_body)
        self.assertIn("\\[*\\])", repo_field_body)
        self.assertLess(repo_field_body.index("while IFS= read -r repo_file; do"), repo_field_body.index('current=""'))

        # 9. Minor hygiene: dynamic VERSION_ID key path, clean root:0:0 uid0 output, IFS= read -r name.
        self.assertNotIn("RPM-GPG-KEY-fedora-45-primary", text)
        self.assertIn("RPM-GPG-KEY-fedora-${version_id}-primary", text)
        self.assertNotIn("sed 's/:/:0:/2'", text)
        self.assertIn("while IFS= read -r name; do", text)

        # Optional live POSIX sh syntax & parsing verification when a real POSIX sh is available.
        sh_bin = shutil.which("sh")
        if sh_bin is None and os.name == "nt":
            program_files = os.environ.get("ProgramFiles")
            if program_files:
                for rel in (("Git", "bin", "sh.exe"), ("Git", "usr", "bin", "sh.exe")):
                    candidate = Path(program_files).joinpath(*rel)
                    if candidate.is_file():
                        sh_bin = str(candidate)
                        break
        if sh_bin is not None:
            probe = subprocess.run([sh_bin, "-c", "true"], capture_output=True, text=True, timeout=10)
            if probe.returncode == 0:
                syntax = subprocess.run(
                    [sh_bin, "-n", str(validation.GUEST_SCRIPT)],
                    capture_output=True, text=True, timeout=10,
                )
                self.assertEqual(0, syntax.returncode, syntax.stderr)
                parsed = subprocess.run(
                    [
                        sh_bin, "-c",
                        "printf 'dnf5 version 5.4.6.0\\n' "
                        "| sed -n '1s/^dnf5[[:space:]]\\{1,\\}version[[:space:]]\\{1,\\}\\([^[:space:]]*\\).*/\\1/p'",
                    ],
                    capture_output=True, text=True, timeout=10,
                )
                self.assertEqual("5.4.6.0", parsed.stdout.strip())

    def test_guest_script_must_be_lf_terminated(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "fedora-guest.sh"
            script.write_bytes(b"#!/bin/sh\nset -eu\n")
            validation.check_guest_script(script)
            script.write_bytes(b"#!/bin/sh\r\nset -eu\r\n")
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_LF", caught.exception.code)
            script.write_bytes(b"#!/bin/sh\nset -eu")
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_LF", caught.exception.code)

    # -- staging ----------------------------------------------------------

    def test_staging_pushes_then_publishes_only_after_both_digests(self) -> None:
        digest = hashlib.sha256(b"guest-bytes").hexdigest()
        self.assertIsInstance(self._stage(digest, digest), float)
        commands = [call[0] for call in _FakeAdb.calls]
        self.assertIn("push", commands)
        self.assertLess(commands.index("push"), max(i for i, c in enumerate(commands) if c == "shell"))
        self.assertTrue(any("cp " in " ".join(call) for call in _FakeAdb.calls))
        self.assertTrue(any(call[:2] == ("shell", "run-as") and call[-1].endswith("fedora-guest.sh")
                            for call in _FakeAdb.calls))

    def test_staging_skips_the_transfer_when_the_bytes_are_already_published(self) -> None:
        digest = hashlib.sha256(b"guest-bytes").hexdigest()
        _FakeAdb.present = digest
        _FakeAdb.digests = []
        self.assertEqual(
            0.0,
            validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                Path(__file__), "files/w0209-inputs/fedora-guest.sh", digest,
            ),
        )
        self.assertNotIn("push", [call[0] for call in _FakeAdb.calls])

    def test_staging_never_publishes_a_corrupt_transfer(self) -> None:
        with self.assertRaises(validation.W0209Failure) as caught:
            self._stage("f" * 64, hashlib.sha256(b"guest-bytes").hexdigest())
        self.assertEqual("STAGING_DIGEST", caught.exception.code)
        self.assertFalse(any("cp " in " ".join(call) for call in _FakeAdb.calls))
        self.assertIn(("shell", "rmdir", "/data/local/tmp/w0209-stage.Ab123Z"), _FakeAdb.calls)

    # -- preconditions ----------------------------------------------------

    def test_candidate_requires_4096_page_physical_arm64(self) -> None:
        profile = {"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False}
        validation.require_physical_4k_arm64(profile)
        for mismatch, code in (
            ({"host_page_size": 16384}, "HOST_PAGE_SIZE"),
            ({"host_page_size": 65536}, "HOST_PAGE_SIZE"),
            ({"host_page_size": 0}, "HOST_PAGE_SIZE"),
            ({"abi": "x86_64"}, "DEVICE_PROFILE"),
            ({"is_emulator": True}, "DEVICE_PROFILE"),
            ({"is_emulator": None}, "DEVICE_PROFILE"),
        ):
            with self.subTest(mismatch=mismatch):
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.require_physical_4k_arm64(profile | mismatch)
                self.assertEqual(code, caught.exception.code)
                self.assertEqual(
                    "FAIL_" + code, "FAIL_" + validation.reason_token(caught.exception.code)
                )

    def test_android_15_dump_without_mScreenOn_still_reads_as_awake(self) -> None:
        """Android 15 dropped mScreenOn from `dumpsys power`; that must not look asleep."""
        class _Dump:
            def run(self, *args: str, check: bool = True, timeout: int = 120):
                return types.SimpleNamespace(
                    returncode=0,
                    stdout="  mWakefulness=Awake\n  mScreenState=ON\n",
                    stderr="",
                )

        panel = validation.ensure_panel_awake(_Dump())
        self.assertEqual("Awake", panel["wakefulness"])
        self.assertEqual("true", panel["screen_on"])

    def test_a_dozing_panel_is_refused_before_any_ui_step(self) -> None:
        """A locked screen stalls UiAutomator forever; the run must fail closed instead."""
        adb = _FakeAdb("serial0")
        _FakeAdb.panel = "Dozing"
        with self.assertRaises(validation.W0209Failure) as caught:
            validation.ensure_panel_awake(adb)
        self.assertEqual("DEVICE_ASLEEP", caught.exception.code)
        woke = [call for call in _FakeAdb.calls if call[:4] == ("shell", "input", "keyevent", "KEYCODE_WAKEUP")]
        self.assertEqual(validation.PANEL_WAKE_ATTEMPTS, len(woke),
                         "a dozing panel gets a bounded number of wake attempts, then fails closed")

    def test_an_awake_panel_is_recorded_without_waking_it(self) -> None:
        adb = _FakeAdb("serial0")
        panel = validation.ensure_panel_awake(adb)
        self.assertEqual("Awake", panel["wakefulness"])
        self.assertEqual("true", panel["screen_on"])
        self.assertFalse(any("KEYCODE_WAKEUP" in call for call in _FakeAdb.calls))

    def test_run_restores_power_settings_in_finally_even_on_failure(self) -> None:
        for prev_stay, expect_stayon_false in (("0", True), ("3", False)):
            with self.subTest(prev_stay=prev_stay):
                _FakeAdb.calls = []
                _FakeAdb.settings = {
                    ("system", "screen_off_timeout"): "120000",
                    ("global", "stay_on_while_plugged_in"): prev_stay,
                }
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    args = self._run_args(root)
                    args.seed.write_bytes(b"seed-bytes")
                    args.apk.write_bytes(b"app-bytes")
                    args.test_apk.write_bytes(b"test-bytes")
                    artifact = {
                        "file_name": "Fedora-45-Container-Base-20261201.aarch64-uml-rootfs.tar.gz",
                        "size_bytes": args.seed.stat().st_size,
                        "sha256": hashlib.sha256(b"seed-bytes").hexdigest(),
                    }
                    lock_path = root / validation.LOCK_NAME
                    lock_path.write_text(json.dumps(_lock(artifact)), encoding="utf-8")
                    target = types.SimpleNamespace(
                        app_package=validation.QA_APPLICATION_ID,
                        test_package=validation.QA_APPLICATION_ID + ".test",
                        instrumentation_component=validation.previous.INSTRUMENTATION_CLASS,
                    )
                    with contextlib.ExitStack() as stack:
                        stack.enter_context(mock.patch.object(validation, "LOCK_PATH", lock_path))
                        stack.enter_context(mock.patch.object(validation.qa, "resolve_qa_target", return_value=target))
                        stack.enter_context(mock.patch.object(
                            validation.qa, "verify_qa_apk_pair",
                            return_value={"app_apk": {"sha256": "a" * 64}, "test_apk": {"sha256": "b" * 64}},
                        ))
                        stack.enter_context(mock.patch.object(validation.qa, "resolve_unique_device", return_value="SERIAL123"))
                        stack.enter_context(mock.patch.object(validation.provenance, "extract_apk_builtin_payload_digests", return_value={}))
                        stack.enter_context(mock.patch.object(
                            validation.previous, "_collect_device_facts",
                            return_value={"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False},
                        ))
                        # Force failure right after ensure_panel_awake via DEVICE_BUSY
                        stack.enter_context(mock.patch.object(
                            validation.previous, "_check_residual_processes", return_value=["stale-proc"],
                        ))
                        with contextlib.redirect_stdout(io.StringIO()):
                            self.assertEqual(1, validation.run(args))

                    get_timeout = ("shell", "settings", "get", "system", "screen_off_timeout")
                    put_max = ("shell", "settings", "put", "system", "screen_off_timeout", validation.PANEL_TIMEOUT_MS)
                    restore_timeout = ("shell", "settings", "put", "system", "screen_off_timeout", "120000")
                    restore_stay = ("shell", "settings", "put", "global", "stay_on_while_plugged_in", prev_stay)
                    reenable_idle = ("shell", "dumpsys", "deviceidle", "enable")
                    stayon_false = ("shell", "svc", "power", "stayon", "false")

                    self.assertIn(get_timeout, _FakeAdb.calls)
                    self.assertIn(put_max, _FakeAdb.calls)
                    self.assertLess(_FakeAdb.calls.index(get_timeout), _FakeAdb.calls.index(put_max))
                    self.assertIn(restore_timeout, _FakeAdb.calls)
                    self.assertLess(_FakeAdb.calls.index(put_max), _FakeAdb.calls.index(restore_timeout))
                    self.assertIn(restore_stay, _FakeAdb.calls)
                    self.assertIn(reenable_idle, _FakeAdb.calls)
                    if expect_stayon_false:
                        self.assertIn(stayon_false, _FakeAdb.calls)
                    else:
                        self.assertNotIn(stayon_false, _FakeAdb.calls)

    def test_staged_seed_must_match_pinned_artifact(self) -> None:
        data = b"abc"
        artifact = {
            "file_name": "Fedora-45-Container-Base-20261201.aarch64-uml-rootfs.tar.gz",
            "size_bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }
        with tempfile.TemporaryDirectory() as directory:
            seed = Path(directory) / artifact["file_name"]
            seed.write_bytes(data)
            validation.require_pinned_seed(seed, artifact)
            seed.write_bytes(b"abd")
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.require_pinned_seed(seed, artifact)
            self.assertEqual("SEED_SHA256", caught.exception.code)
            self.assertEqual("FAIL_SEED_SHA256", "FAIL_" + validation.reason_token(caught.exception.code))
            seed.write_bytes(b"abcd")
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.require_pinned_seed(seed, artifact)
            self.assertEqual("SEED_SIZE", caught.exception.code)
            seed.unlink()
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.require_pinned_seed(seed, artifact)
            self.assertEqual("SEED_MISSING", caught.exception.code)

    def test_local_apk_pair_rejects_missing_or_identical_digests(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            app, test_apk = root / "app.apk", root / "test.apk"
            app.write_bytes(b"app-bytes")
            test_apk.write_bytes(b"test-bytes")
            digests = validation.require_local_apks(app, test_apk)
            self.assertEqual(hashlib.sha256(b"app-bytes").hexdigest(), digests["app_apk"]["sha256"])
            self.assertEqual(hashlib.sha256(b"test-bytes").hexdigest(), digests["test_apk"]["sha256"])
            test_apk.write_bytes(b"app-bytes")
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.require_local_apks(app, test_apk)
            self.assertEqual("APK_IDENTICAL", caught.exception.code)
            test_apk.unlink()
            with self.assertRaises(validation.W0209Failure) as caught:
                validation.require_local_apks(app, test_apk)
            self.assertEqual("APK_MISSING", caught.exception.code)

    def test_installed_package_must_be_the_w0209_application_id(self) -> None:
        expected = validation.QA_APPLICATION_ID
        self.assertEqual("io.github.nyzeep.orchestella.qa.w0209", expected)
        validation.require_qa_package([expected, expected + ".test"], expected)
        # Earlier waves' QA packages stay installed on the shared device and must not block the run.
        validation.require_qa_package(
            [expected, "io.github.nyzeep.orchestella.qa.w0208", "io.github.nyzeep.orchestella.qa.w0207"],
            expected,
        )
        self.assertEqual(
            ["io.github.nyzeep.orchestella.qa.w0204", "io.github.nyzeep.orchestella.qa.w0208"],
            validation.sibling_qa_packages(
                [
                    expected,
                    "io.github.nyzeep.orchestella.qa.w0208",
                    "io.github.nyzeep.orchestella.qa.w0204",
                    "io.github.nyzeep.orchestella.qa.w0204.test",
                    "io.github.nyzeep.orchestella.qa.w0209.test",
                ],
                expected,
            ),
        )
        for installed in (["io.github.nyzeep.orchestella.qa.w0208"], []):
            with self.subTest(installed=installed):
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.require_qa_package(installed, expected)
                self.assertEqual("QA_PACKAGE", caught.exception.code)
                self.assertEqual("FAIL_QA_PACKAGE", "FAIL_" + validation.reason_token(caught.exception.code))

    def test_lock_is_absent_until_the_fedora_pin_is_committed(self) -> None:
        self.assertEqual("fedora-45-uml-arm64-rootfs.lock.json", validation.LOCK_NAME)
        self.assertTrue(validation.LOCK_PATH.name.endswith(".lock.json"))
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / validation.LOCK_NAME
            with mock.patch.object(validation, "LOCK_PATH", missing):
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.load_lock()
                self.assertEqual("LOCK_MISSING", caught.exception.code)
                self.assertEqual("FAIL_LOCK_MISSING", "FAIL_" + validation.reason_token(caught.exception.code))

    def test_lock_without_dnf5_policy_or_signer_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / validation.LOCK_NAME
            path.write_text(json.dumps(_lock()), encoding="utf-8")
            with mock.patch.object(validation, "LOCK_PATH", path):
                self.assertEqual(["fedora", "updates"], validation.lock_repositories(validation.load_lock()))
                self.assertEqual({FEDORA_SIGNER_ID}, validation.lock_signer_ids(validation.load_lock()))
                for mutate in (
                    lambda lock: lock.update({"version": "44"}),
                    lambda lock: lock.update({"distro_id": "rocky"}),
                    lambda lock: lock["artifact"].update({"sha256": "not-a-digest"}),
                    lambda lock: lock["artifact"].update({"size_bytes": 0}),
                    lambda lock: lock["package_manager"].update({"enabled_repository_ids": []}),
                    lambda lock: lock["package_manager"].update({"command": "apt"}),
                    lambda lock: lock["rootfs_inspection"].update({"gpg_keys": []}),
                    lambda lock: lock["rootfs_inspection"]["gpg_keys"][0].update({"parse_status": "unparsed"}),
                ):
                    with self.subTest(mutate=mutate):
                        broken = copy.deepcopy(_lock())
                        mutate(broken)
                        path.write_text(json.dumps(broken), encoding="utf-8")
                        with self.assertRaises(validation.W0209Failure) as caught:
                            validation.load_lock()
                        self.assertEqual("LOCK_INVALID", caught.exception.code)

    # -- grading ----------------------------------------------------------

    def test_lifecycle_requires_every_guest_marker(self) -> None:
        validation.require_lifecycle_markers(self._lifecycle())
        validation.require_lifecycle_markers(self._lifecycle(verified=False, skip_saf=True), skip_saf=True)
        for markers in (
            validation.REQUIRED_MARKERS[:-1],
            validation.REQUIRED_MARKERS,
            (),
        ):
            with self.subTest(markers=markers):
                lifecycle = self._lifecycle()
                lifecycle["stages"] = [
                    {"name": name, "marker": marker, "ok": True}
                    for name, marker in zip(validation.ACTION_NAMES, markers)
                ]
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.require_lifecycle_markers(lifecycle, skip_saf=False)
                self.assertEqual("GUEST_MARKER", caught.exception.code)
        # A degraded (SAF-skipped) lifecycle may not claim the post-restore state run.
        skipped = self._lifecycle(verified=False, skip_saf=True)
        skipped["stages"].append({"name": "state", "marker": "ORC_W0209_STATE_OK", "ok": True})
        with self.assertRaises(validation.W0209Failure) as caught:
            validation.require_lifecycle_markers(skipped, skip_saf=True)
        self.assertEqual("GUEST_MARKER", caught.exception.code)

    def test_verdict_records_the_selinux_observation_instead_of_a_bare_pass(self) -> None:
        lock = _lock()
        self.assertEqual(
            "PASS_4K_FEDORA_DEGRADED_SELINUX_ACCESS_UNPROVEN",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(), residual_count=0, lock=lock,
            ),
        )
        lifecycle = self._lifecycle(verified=False, skip_saf=True)
        self.assertEqual(
            "PASS_4K_FEDORA_DEGRADED_SELINUX_ACCESS_UNPROVEN_SAF_SKIPPED",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=lifecycle, residual_count=0,
                lock=lock, skip_saf=True,
            ),
        )
        degraded = self._lifecycle()
        degraded["selinux"].update({
            "SELINUX_MODE": "permissive", "GETENFORCE": "Permissive", "SELINUXFS_MOUNTED": "0",
        })
        self.assertEqual(
            "PASS_4K_FEDORA_DEGRADED_SELINUX_NOT_ENFORCING",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=degraded, residual_count=0, lock=lock,
            ),
        )
        absent = self._lifecycle()
        absent["selinux"].update({"SELINUX_KERNEL_SUPPORT": "0", "SELINUX_MODE": "absent"})
        self.assertEqual(
            "PASS_4K_FEDORA_DEGRADED_SELINUX_KERNEL_UNSUPPORTED",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=absent, residual_count=0, lock=lock,
            ),
        )

    def test_verdict_fails_closed(self) -> None:
        cases = [
            (dict(instrument_rc=1, result=self.PASS_RESULT, lifecycle=self._lifecycle(), residual_count=0),
             "FAIL_INSTRUMENTATION"),
            (dict(instrument_rc=0, result={"code": -1, "result": {"w0105_status": "FAIL"}},
                  lifecycle=self._lifecycle(), residual_count=0), "FAIL_INSTRUMENTATION"),
            (dict(instrument_rc=0, result={"code": 0, "result": {"w0105_status": "PASS"}},
                  lifecycle=self._lifecycle(), residual_count=0), "FAIL_INSTRUMENTATION"),
            (dict(instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(verified=False),
                  residual_count=0), "FAIL_LIFECYCLE"),
            (dict(instrument_rc=0, result=self.PASS_RESULT, lifecycle=None, residual_count=0), "FAIL_LIFECYCLE"),
            (dict(instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(), residual_count=1),
             "FAIL_RESIDUAL_PROCESS"),
        ]
        for case, verdict in cases:
            with self.subTest(verdict=verdict):
                self.assertEqual(verdict, validation.grade_verdict(**case, lock=_lock()))

    def test_pass_marker_cannot_cover_wrong_dnf5_signer_policy_or_restored_state(self) -> None:
        lock = _lock()
        lifecycle = self._lifecycle()
        cases = (
            ("dnf5", "DNF5_RESOLVED", "/usr/bin/dnf", "FAIL_DNF5_IDENTITY"),
            ("dnf5", "DNF5_RPM_NEVRA", "dnf-4.20.0-1.fc45.aarch64", "FAIL_DNF5_IDENTITY"),
            ("dnf5", "ENABLED_REPO_IDS", "fedora", "FAIL_DNF5_IDENTITY"),
            ("dnf5", "REPO_FEDORA_GPGCHECK", "0", "FAIL_DNF_SIGNING"),
            ("dnf5", "REPO_UPDATES_URL", "", "FAIL_DNF_SIGNING"),
            ("dnf5", "GPGCHECK_LINES", "1", "FAIL_DNF_SIGNING"),
            ("dnf5", "TREE_SIGNER_KEY_ID", "01234567", "FAIL_DNF_TRANSACTION"),
            ("dnf5", "TREE_SIGNER_FINGERPRINT", "", "FAIL_DNF_TRANSACTION"),
            ("dnf5", "TREE_SIGNER_FINGERPRINT", "0" * 40, "FAIL_DNF_TRANSACTION"),
            ("dnf5", "RPM_SIGNER_KEY_IDS", "", "FAIL_DNF_TRANSACTION"),
            ("dnf5", "RPM_SIGNER_KEY_IDS", FEDORA_SIGNER_ID + ",deadbeef", "FAIL_DNF_TRANSACTION"),
            ("dnf5", "RPMDB_SHA256", "2" * 64, "FAIL_DNF_TRANSACTION"),
            ("dnf5", "TREE_REPO", "updates-testing", "FAIL_DNF_TRANSACTION"),
            ("baseline", "OS_ID", "centos", "FAIL_BOOT_EVIDENCE"),
            ("baseline", "UID_GID_ANOMALY_COUNT", "3", "FAIL_BOOT_EVIDENCE"),
            ("baseline", "AGENT_ENABLED", "disabled", "FAIL_BOOT_EVIDENCE"),
            ("state_before_stop", "BOOT_ID_SHA256", "9" * 64, "FAIL_BOOT_EVIDENCE"),
            ("state_before_stop", "SYSTEM_STATE", "starting", "FAIL_BOOT_EVIDENCE"),
            ("state_after_restart", "BOOT_ID", "11111111-2222-3333-4444-555555555555", "FAIL_REBOOT_STATE"),
            ("state_after_restart", "SYSTEM_STATE", "starting", "FAIL_REBOOT_STATE"),
            ("state_after_restart", "RPMDB_SHA256", "9" * 64, "FAIL_REBOOT_STATE"),
            ("saf_restored_state", "TREE_NEVRA", "tree-0:9.9-9.fc45.aarch64", "FAIL_SAF_STATE"),
            ("saf_restored_state", "SYSTEM_STATE", "starting", "FAIL_SAF_STATE"),
            ("restore_identity", "distro", "almalinux:9.9", "FAIL_SAF_EVIDENCE"),
            ("selinux", "GETENFORCE", "unknown", "FAIL_SELINUX_EVIDENCE"),
            ("selinux", "SELINUX_LABELS_PRESENT", "maybe", "FAIL_SELINUX_EVIDENCE"),
        )
        for stage, field, value, verdict in cases:
            with self.subTest(stage=stage, field=field):
                invalid = copy.deepcopy(lifecycle)
                if stage in ("state_after_restart", "saf_restored_state") and field == "BOOT_ID":
                    invalid[stage][field] = value
                    invalid[stage]["BOOT_ID_SHA256"] = _sha(value)
                else:
                    invalid[stage][field] = value
                self.assertEqual(verdict, validation.grade_verdict(
                    instrument_rc=0, result=self.PASS_RESULT, lifecycle=invalid, residual_count=0, lock=lock,
                ))

    def test_signer_pinning_restricts_to_active_fedora_45_keys_and_verifies_fingerprint(self) -> None:
        old_fp = "111122223333444455556666777788889999AAAA"
        old_id = old_fp[-8:].lower()
        multi_lock = _lock()
        multi_lock["source"] = {
            "release_signing": {
                "primary_fingerprint": FEDORA_FINGERPRINT,
            },
        }
        multi_lock["rootfs_inspection"]["gpg_keys"].append({
            "name": "usr/share/pki/rpm-gpg/RPM-GPG-KEY-fedora-10-primary",
            "sha256": "c" * 64,
            "primary_fingerprints": [old_fp],
            "parse_status": "parsed",
        })

        self.assertEqual({FEDORA_FINGERPRINT.lower()}, validation.lock_signer_fingerprints(multi_lock))
        self.assertEqual({FEDORA_SIGNER_ID}, validation.lock_signer_ids(multi_lock))

        # Accepting Fedora 45 signer succeeds.
        self.assertEqual(
            "PASS_4K_FEDORA_DEGRADED_SELINUX_ACCESS_UNPROVEN",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(),
                residual_count=0, lock=multi_lock,
            ),
        )

        # Using an old Fedora 10 key present in the rootfs keyring must fail closed.
        old_signed = self._lifecycle()
        old_signed["dnf5"].update({
            "TREE_SIGNER_KEY_ID": old_id,
            "TREE_SIGNER_FINGERPRINT": old_fp.lower(),
            "RPM_SIGNER_KEY_IDS": old_id,
        })
        self.assertEqual(
            "FAIL_DNF_TRANSACTION",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=old_signed,
                residual_count=0, lock=multi_lock,
            ),
        )

        # Single-key synthetic lock with a non-versioned filename falls back cleanly.
        synthetic = _lock()
        synthetic["rootfs_inspection"]["gpg_keys"][0]["name"] = "etc/pki/rpm-gpg/custom-synthetic-key"
        self.assertEqual({FEDORA_FINGERPRINT.lower()}, validation.lock_signer_fingerprints(synthetic))
        self.assertEqual({FEDORA_SIGNER_ID}, validation.lock_signer_ids(synthetic))

    def test_selinux_blocker_rejects_contradictory_policy_and_config_fields(self) -> None:
        base = self._lifecycle()["selinux"]
        # Consistent absent policy & config is accepted and reports SELINUX_POLICY_ABSENT.
        consistent_absent = base | {
            "SELINUX_CONFIG_PRESENT": "0",
            "SELINUX_CONFIG_MODE": "absent",
            "SELINUX_CONFIG_TYPE": "absent",
            "POLICY_PKG": "absent",
            "SELINUX_POLICY_PRESENT": "0",
        }
        self.assertEqual("SELINUX_POLICY_ABSENT", validation.selinux_blocker(consistent_absent))

        contradictions = (
            {"POLICY_PKG": "packageselinux-policy-targetedisnotinstalledabsent", "SELINUX_POLICY_PRESENT": "1"},
            {"POLICY_PKG": "package selinux-policy-targeted is not installed", "SELINUX_POLICY_PRESENT": "1"},
            {"POLICY_PKG": "absent", "SELINUX_POLICY_PRESENT": "1"},
            {"POLICY_PKG": "selinux-policy-targeted-0:42.1-1.fc45.noarch", "SELINUX_POLICY_PRESENT": "0"},
            {"SELINUX_CONFIG_PRESENT": "0", "SELINUX_CONFIG_MODE": "enforcing", "SELINUX_CONFIG_TYPE": "absent"},
            {"SELINUX_CONFIG_PRESENT": "0", "SELINUX_CONFIG_MODE": "absent", "SELINUX_CONFIG_TYPE": "targeted"},
        )
        for override in contradictions:
            with self.subTest(override=override):
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.selinux_blocker(base | override)
                self.assertEqual("SELINUX_EVIDENCE", caught.exception.code)

    def test_lifecycle_without_screenshots_is_not_a_pass(self) -> None:
        lifecycle = self._lifecycle()
        lifecycle["screenshots"] = []
        self.assertEqual(
            "FAIL_SCREENSHOTS",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=lifecycle, residual_count=0, lock=_lock(),
            ),
        )
        self.assertEqual(["01-wizard.png", "02-provision.png"], validation.screenshot_names({
            "screenshots": ["/a/b/01-wizard.png", "02-provision.png", "/a/b/01-wizard.png"],
        }))

    def test_failure_codes_compose_stable_reason_tokens(self) -> None:
        expectations = {
            "LOCK_MISSING": "FAIL_LOCK_MISSING",
            "LOCK_INVALID": "FAIL_LOCK_INVALID",
            "SEED_MISSING": "FAIL_SEED_MISSING",
            "SEED_SIZE": "FAIL_SEED_SIZE",
            "SEED_SHA256": "FAIL_SEED_SHA256",
            "APK_MISSING": "FAIL_APK_MISSING",
            "APK_IDENTICAL": "FAIL_APK_IDENTICAL",
            "GUEST_SCRIPT_MISSING": "FAIL_GUEST_SCRIPT_MISSING",
            "GUEST_SCRIPT_LF": "FAIL_GUEST_SCRIPT_LF",
            "GUEST_SCRIPT_SHEBANG": "FAIL_GUEST_SCRIPT_SHEBANG",
            "HOST_PAGE_SIZE": "FAIL_HOST_PAGE_SIZE",
            "DEVICE_PROFILE": "FAIL_DEVICE_PROFILE",
            "DEVICE_ALIAS": "FAIL_DEVICE_ALIAS",
            "DEVICE_BUSY": "FAIL_DEVICE_BUSY",
            "QA_PACKAGE": "FAIL_QA_PACKAGE",
            "STAGING_PATH": "FAIL_STAGING_PATH",
            "STAGING_DIGEST": "FAIL_STAGING_DIGEST",
            "LIFECYCLE_IDENTITY": "FAIL_LIFECYCLE_IDENTITY",
            "LIFECYCLE": "FAIL_LIFECYCLE",
            "GUEST_MARKER": "FAIL_GUEST_MARKER",
            "BOOT_EVIDENCE": "FAIL_BOOT_EVIDENCE",
            "DNF5_IDENTITY": "FAIL_DNF5_IDENTITY",
            "DNF_SIGNING": "FAIL_DNF_SIGNING",
            "DNF_TRANSACTION": "FAIL_DNF_TRANSACTION",
            "REBOOT_STATE": "FAIL_REBOOT_STATE",
            "SAF_STATE": "FAIL_SAF_STATE",
            "SAF_EVIDENCE": "FAIL_SAF_EVIDENCE",
            "SELINUX_EVIDENCE": "FAIL_SELINUX_EVIDENCE",
            "SCREENSHOTS": "FAIL_SCREENSHOTS",
        }
        for code, verdict in expectations.items():
            with self.subTest(code=code):
                self.assertEqual(verdict, "FAIL_" + validation.reason_token(code))
                self.assertRegex(verdict, r"^FAIL_[A-Z0-9_]+$")
        # Free text still folds into one stable token; a class-name fallback is folded the
        # same way W02·08 does it (no CamelCase splitting, so the token stays stable).
        self.assertEqual(
            "FAIL_DEVICE_UNAVAILABLE_X", "FAIL_" + validation.reason_token("Device unavailable: x")
        )
        self.assertEqual("FAIL_OSERROR", "FAIL_" + validation.reason_token(OSError.__name__))

    # -- sanitisation -----------------------------------------------------

    def test_trace_redacts_serial_addresses_macs_and_paths(self) -> None:
        serial = "R58M" + "123ABC"
        ip = "192.0.2.20"
        mac = ":".join(("AA", "BB", "CC", "DD", "EE", "FF"))
        windows_dir = "D:" + r"\secret"
        work_dir = "C:" + "/work"
        trace = (
            f"device serial: {serial} ip={ip} mac={mac} "
            fr"at {windows_dir}\file.txt and {work_dir}/repo/file.java"
        )
        cleaned = validation.sanitize_trace(trace, serial=serial)
        for leaked in (serial, ip, mac, windows_dir, work_dir):
            self.assertNotIn(leaked, cleaned)
        self.assertIn("<redacted-ip>", cleaned)
        self.assertIn("<redacted-mac>", cleaned)

    def test_trace_preserves_dotted_versions_and_invalid_octets_while_redacting_real_ipv4(self) -> None:
        trace = (
            "dnf5-0:5.4.6.0-3.fc45.aarch64 dnf5 version 5.4.6.0 ip=192.168.1.10 "
            "DNF5_VERSION=5.4.6.0 bare=5.4.6.0 bad=256.1.2.3 "
            "emu=10.0.2.2 lo=127.0.0.1"
        )
        cleaned = validation.sanitize_trace(trace)
        for preserved in ("dnf5-0:5.4.6.0-3.fc45.aarch64", "dnf5 version 5.4.6.0", "DNF5_VERSION=5.4.6.0", "5.4.6.0", "256.1.2.3"):
            self.assertIn(preserved, cleaned)
        for redacted in ("192.168.1.10", "10.0.2.2", "127.0.0.1"):
            self.assertNotIn(redacted, cleaned)
        self.assertEqual(3, cleaned.count("<redacted-ip>"))

    def test_summary_result_and_lifecycle_failure_are_sanitized(self) -> None:
        serial = "R58M" + "123ABC"
        ip = "192.0.2.10"
        windows_dir = "D:" + r"\secret"
        work_dir = "C:" + "/work"
        raw_result = {
            "code": 0,
            "result": {"w0105_status": "FAIL", "w0105_stage": "boot", "w0105_error": f"host {ip} {serial}"},
            "stages": [
                {"name": "boot", "detail": fr"failed on {serial} at 10.0.2.2 path {windows_dir}\log.txt"},
            ],
        }
        summary_res = validation._summary_result(raw_result, serial=serial)
        stage_detail = summary_res["stages"][0]["detail"]
        for leaked in (serial, "10.0.2.2", windows_dir):
            self.assertNotIn(leaked, stage_detail)
        self.assertIn("<redacted-serial>", stage_detail)
        self.assertIn("<redacted-ip>", stage_detail)

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = self._run_args(root, device="device-4k")
            args.seed.write_bytes(b"seed-bytes")
            args.apk.write_bytes(b"app-bytes")
            args.test_apk.write_bytes(b"test-bytes")
            artifact = {
                "file_name": "Fedora-45-Container-Base-20261201.aarch64-uml-rootfs.tar.gz",
                "size_bytes": args.seed.stat().st_size,
                "sha256": hashlib.sha256(b"seed-bytes").hexdigest(),
            }
            lock_path = root / validation.LOCK_NAME
            lock_path.write_text(json.dumps(_lock(artifact)), encoding="utf-8")
            guest_sha = hashlib.sha256(validation.GUEST_SCRIPT.read_bytes()).hexdigest()
            target = types.SimpleNamespace(
                app_package=validation.QA_APPLICATION_ID,
                test_package=validation.QA_APPLICATION_ID + ".test",
                instrumentation_component=validation.previous.INSTRUMENTATION_CLASS
                + " (target=" + validation.QA_APPLICATION_ID + ")",
            )
            proc = types.SimpleNamespace(returncode=1, stdout="INSTRUMENTATION_CODE: 0\n", stderr="")
            _FakeAdb.digests = [artifact["sha256"], artifact["sha256"], guest_sha, guest_sha]
            with contextlib.ExitStack() as stack:
                stack.enter_context(mock.patch.object(validation, "LOCK_PATH", lock_path))
                stack.enter_context(mock.patch.object(validation, "list_qa_packages", return_value=[validation.QA_APPLICATION_ID]))
                stack.enter_context(mock.patch.object(validation.qa, "resolve_qa_target", return_value=target))
                stack.enter_context(mock.patch.object(
                    validation.qa, "verify_qa_apk_pair",
                    return_value={"app_apk": {"sha256": "a" * 64}, "test_apk": {"sha256": "b" * 64}},
                ))
                stack.enter_context(mock.patch.object(validation.qa, "verify_installed_qa_candidate", return_value={"verified": True}))
                stack.enter_context(mock.patch.object(validation.qa, "resolve_unique_device", return_value=serial))
                stack.enter_context(mock.patch.object(validation.provenance, "extract_apk_builtin_payload_digests", return_value={}))
                stack.enter_context(mock.patch.object(
                    validation.previous, "_collect_device_facts",
                    return_value={"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False},
                ))
                stack.enter_context(mock.patch.object(
                    validation.previous, "_run_instrument", return_value=(proc, raw_result),
                ))
                stack.enter_context(mock.patch.object(validation, "_read_lifecycle", return_value={
                    "verified": False,
                    "failure": {"stage": "boot", "message": f"serial {serial} ip {ip} {work_dir}/x"},
                }))
                stack.enter_context(mock.patch.object(validation.previous, "_check_residual_processes", return_value=[]))
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(1, validation.run(args))
            summary_text = (args.out / "summary.json").read_text(encoding="utf-8")
            for leaked in (serial, ip, "10.0.2.2", windows_dir, work_dir):
                self.assertNotIn(leaked, summary_text)

    # -- retry / lifecycle binding ---------------------------------------

    def test_stale_abort_retries_three_times_with_back_refresh(self) -> None:
        stale = {"code": 0, "result": {"w0105_status": "FAIL", "w0105_error": "androidx.test.uiautomator.StaleObjectException"}}
        procs = [types.SimpleNamespace(returncode=1, stdout="INSTRUMENTATION_CODE: 0\n", stderr="") for _ in range(3)]
        settles: list[int] = []
        with mock.patch.object(
            validation.previous, "_run_instrument",
            side_effect=[(procs[0], stale), (procs[1], stale), (procs[2], self.PASS_RESULT)],
        ) as instrument, mock.patch.object(
            validation, "_stale_settle", side_effect=settles.append,
        ):
            proc, result, attempts, traces = validation.drive_lifecycle(
                _FakeAdb("device-4k"), extras={"distro": "fedora"},
                instrumentation_component="component",
            )
        self.assertEqual(3, instrument.call_count)
        self.assertEqual(3, attempts)
        self.assertEqual(self.PASS_RESULT, result)
        self.assertEqual([3, 6], settles)
        self.assertEqual(3, len(traces))
        backs = [call for call in _FakeAdb.calls if call[:4] == ("shell", "input", "keyevent", "KEYCODE_BACK")]
        self.assertEqual(2, len(backs))
        self.assertEqual("w0209_fedora_lifecycle", instrument.call_args.args[1])

    def test_non_stale_failure_is_not_retried(self) -> None:
        failing = {"code": 0, "result": {"w0105_status": "FAIL", "w0105_error": "wizard did not open"}}
        with mock.patch.object(
            validation.previous, "_run_instrument",
            return_value=(types.SimpleNamespace(returncode=1, stdout="", stderr=""), failing),
        ) as instrument:
            _, _, attempts, _ = validation.drive_lifecycle(
                _FakeAdb("device-4k"), extras={}, instrumentation_component="component",
            )
        self.assertEqual(1, instrument.call_count)
        self.assertEqual(1, attempts)
        self.assertFalse(any(call[:3] == ("shell", "input", "keyevent") for call in _FakeAdb.calls))

    def test_lifecycle_binds_current_run_seed_and_page_size(self) -> None:
        lock = _lock()
        token = "1" * 32
        receipt = {
            "run_token": token,
            "host_page_size": 4096,
            "distro_id": "fedora",
            "distro_version": "45",
            "seed_size_bytes": lock["artifact"]["size_bytes"],
            "seed_sha256": lock["artifact"]["sha256"],
            "guest_script_sha256": "a" * 64,
            "skip_saf": False,
        }
        validation.require_lifecycle_identity(receipt, lock, token, guest_script_sha256="a" * 64, skip_saf=False)
        for key, value in (
            ("run_token", "2" * 32), ("distro_id", "rocky"), ("distro_version", "44"),
            ("seed_sha256", "0" * 64), ("seed_size_bytes", 1), ("skip_saf", True),
            ("guest_script_sha256", "b" * 64), ("host_page_size", 16384),
        ):
            with self.subTest(key=key):
                with self.assertRaises(validation.W0209Failure) as caught:
                    validation.require_lifecycle_identity(
                        receipt | {key: value}, lock, token, guest_script_sha256="a" * 64, skip_saf=False,
                    )
                self.assertEqual("LIFECYCLE_IDENTITY", caught.exception.code)

    def test_device_may_be_a_serial_or_the_documented_alias(self) -> None:
        with mock.patch.object(validation.qa, "resolve_unique_device", return_value="SERIAL123") as resolve:
            self.assertEqual(("SERIAL123", "device-4k"), validation.resolve_device("adb", "device-4k"))
            self.assertEqual("device-4k", resolve.call_args.args[1])
            # A matched raw ADB serial must NEVER leak into the evidence alias.
            self.assertEqual(("SERIAL123", "device-4k"), validation.resolve_device("adb", "SERIAL123"))
            self.assertEqual("SERIAL123", resolve.call_args.args[1])
            self.assertEqual(
                ("SERIAL123", "pixel-4k"),
                validation.resolve_device("adb", "SERIAL123", device_alias="pixel-4k"),
            )
        with mock.patch.object(
            validation.qa, "resolve_unique_device",
            side_effect=[validation.qa.QaGuardError("DEVICE_UNAVAILABLE", "no"), "ONLYDEVICE"],
        ) as resolve:
            self.assertEqual(("ONLYDEVICE", "my-phone"), validation.resolve_device("adb", "my-phone"))
            self.assertIsNone(resolve.call_args.args[1])
        with mock.patch.object(
            validation.qa, "resolve_unique_device",
            side_effect=[validation.qa.QaGuardError("DEVICE_UNAVAILABLE", "no"), "ONLYDEVICE"],
        ) as resolve:
            self.assertEqual(
                ("ONLYDEVICE", "explicit-4k"),
                validation.resolve_device("adb", "my-phone", device_alias="explicit-4k"),
            )
            self.assertIsNone(resolve.call_args.args[1])
        with self.assertRaises(validation.W0209Failure) as caught:
            validation.resolve_device("adb", "SERIAL123", device_alias="bad alias!")
        self.assertEqual("DEVICE_ALIAS", caught.exception.code)

    # -- end to end -------------------------------------------------------

    def test_run_refuses_a_missing_lock_before_touching_the_device(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = self._run_args(root)
            args.seed.write_bytes(b"seed")
            args.apk.write_bytes(b"app")
            args.test_apk.write_bytes(b"test")
            with mock.patch.object(validation, "LOCK_PATH", root / "absent.lock.json"), \
                    mock.patch.object(validation.qa, "resolve_unique_device") as resolve:
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(1, validation.run(args))
                resolve.assert_not_called()
            summary = json.loads((args.out / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual("FAIL_LOCK_MISSING", summary["verdict"])
            self.assertFalse(summary["verified"])
            self.assertEqual([], _FakeAdb.calls)

    def test_run_happy_path_writes_pass_summary(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = self._run_args(root)
            args.seed.write_bytes(b"seed-bytes")
            args.apk.write_bytes(b"app-bytes")
            args.test_apk.write_bytes(b"test-bytes")
            artifact = {
                "file_name": "Fedora-45-Container-Base-20261201.aarch64-uml-rootfs.tar.gz",
                "size_bytes": args.seed.stat().st_size,
                "sha256": hashlib.sha256(b"seed-bytes").hexdigest(),
            }
            lock_path = root / validation.LOCK_NAME
            lock_path.write_text(json.dumps(_lock(artifact)), encoding="utf-8")
            guest_sha = hashlib.sha256(validation.GUEST_SCRIPT.read_bytes()).hexdigest()
            target = types.SimpleNamespace(
                app_package=validation.QA_APPLICATION_ID,
                test_package=validation.QA_APPLICATION_ID + ".test",
                instrumentation_component=validation.previous.INSTRUMENTATION_CLASS
                + " (target=" + validation.QA_APPLICATION_ID + ")",
            )
            result = {"code": -1, "result": {"w0105_status": "PASS", "w0105_stage": "complete"}, "stages": []}
            proc = types.SimpleNamespace(returncode=0, stdout="INSTRUMENTATION_CODE: -1\n", stderr="")
            _FakeAdb.digests = [artifact["sha256"], artifact["sha256"], guest_sha, guest_sha]
            with contextlib.ExitStack() as stack:
                stack.enter_context(mock.patch.object(validation, "LOCK_PATH", lock_path))
                stack.enter_context(mock.patch.object(validation, "list_qa_packages", return_value=[validation.QA_APPLICATION_ID]))
                stack.enter_context(mock.patch.object(validation.qa, "resolve_qa_target", return_value=target))
                stack.enter_context(mock.patch.object(
                    validation.qa, "verify_qa_apk_pair",
                    return_value={"app_apk": {"sha256": "a" * 64}, "test_apk": {"sha256": "b" * 64}},
                ))
                stack.enter_context(mock.patch.object(validation.qa, "verify_installed_qa_candidate", return_value={"verified": True}))
                stack.enter_context(mock.patch.object(validation.qa, "resolve_unique_device", return_value="device-4k"))
                stack.enter_context(mock.patch.object(validation.provenance, "extract_apk_builtin_payload_digests", return_value={}))
                stack.enter_context(mock.patch.object(
                    validation.previous, "_collect_device_facts",
                    return_value={"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False},
                ))
                instrument = stack.enter_context(mock.patch.object(
                    validation.previous, "_run_instrument", return_value=(proc, result),
                ))
                stack.enter_context(mock.patch.object(validation, "_read_lifecycle", side_effect=lambda *a: {
                    **self._lifecycle(),
                    "run_token": instrument.call_args.kwargs["extras"]["w0209_run_token"],
                    "distro_id": "fedora",
                    "distro_version": "45",
                    "host_page_size": 4096,
                    "seed_size_bytes": artifact["size_bytes"],
                    "seed_sha256": artifact["sha256"],
                    "guest_script_sha256": guest_sha,
                    "skip_saf": False,
                }))
                stack.enter_context(mock.patch.object(validation.previous, "_check_residual_processes", return_value=[]))
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, validation.run(args))
                self.assertEqual("fedora", instrument.call_args.kwargs["extras"]["distro"])
            summary = json.loads((args.out / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual("PASS_4K_FEDORA_DEGRADED_SELINUX_ACCESS_UNPROVEN", summary["verdict"])
            self.assertEqual("complete", summary["stage"])
            self.assertTrue(summary["verified"])
            self.assertEqual(0, summary["residual_process_count"])
            self.assertEqual(1, summary["stale_retry_attempts"])
            self.assertIsInstance(summary["staging_seconds"]["files/w0209-inputs/fedora-guest.sh"], float)
            self.assertEqual(
                artifact["sha256"], summary["digest_chain"]["seed_sha256"]
            )
            self.assertEqual(_sha("app-bytes"), summary["digest_chain"]["app_apk_sha256"])
            self.assertEqual(_sha("test-bytes"), summary["digest_chain"]["test_apk_sha256"])
            self.assertEqual(guest_sha, summary["digest_chain"]["guest_script_sha256"])
            self.assertEqual(
                ["01-wizard.png", "02-provision.png", "03-pty.png", "04-export.png", "05-import.png"],
                summary["screenshots"],
            )
            self.assertIn("instrumentation_trace", summary)
            self.assertTrue((args.out / "instrumentation.txt").is_file())


if __name__ == "__main__":
    unittest.main()
