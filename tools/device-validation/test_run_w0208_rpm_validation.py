import argparse
import contextlib
import copy
import hashlib
import io
import json
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

import run_w0208_rpm_validation as validation


class _FakeAdb:
    """Records the adb calls used to stage a fixture and reports chosen digests."""

    digests: list[str] = []
    calls: list[tuple[str, ...]] = []
    present: str | None = None

    def __init__(self, serial: str, *, adb_path: str = "adb") -> None:
        self.serial = serial

    def run(self, *args: str, check: bool = True, timeout: int = 120):
        _FakeAdb.calls.append(args)
        if "mktemp" in args:
            return types.SimpleNamespace(returncode=0, stdout="/data/local/tmp/w0208-stage.Ab123Z\n")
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


class RpmValidationTest(unittest.TestCase):
    PASS_RESULT: dict = {"code": -1, "result": {"w0105_status": "PASS"}, "stages": []}

    def setUp(self) -> None:
        _FakeAdb.calls = []
        _FakeAdb.digests = []
        _FakeAdb.present = None
        self._real_client = validation.previous._AdbClient
        validation.previous._AdbClient = _FakeAdb
        self.addCleanup(setattr, validation.previous, "_AdbClient", self._real_client)

    def _lifecycle(
        self,
        markers: tuple[str, ...] = validation.REQUIRED_MARKERS,
        *,
        verified: bool = True,
        skip_saf: bool = False,
    ) -> dict:
        installed = {
            "TREE_NEVRA": "tree-0:1.8.0-10.el9.aarch64",
            "CRONIE_NEVRA": "cronie-0:1.5.7-14.el9.aarch64",
            "CROND_ACTIVE": "active",
            "CROND_ENABLED": "enabled",
            "MACHINE_ID_SHA256": "1" * 64,
            "PERSIST_SHA256": "2" * 64,
            "RPMDB_SHA256": "3" * 64,
            "BOOT_ID_SHA256": "4" * 64,
        }
        payload = {
            "verified": verified,
            "stages": [
                {"name": action, "marker": marker, "ok": True}
                for action, marker in zip(
                    ("baseline", "selinux", "packages", "state", "state"),
                    (*markers, "ORC_W0208_STATE_OK") if not skip_saf and markers == validation.REQUIRED_MARKERS
                    else markers,
                )
            ],
            "bridge_ready": True,
            "pty_guest_verified": True,
            "seed_cache_reclaimed": True,
            "rootfs_logical_bytes": 12 * (1 << 30),
            "resolved_vcpus": 2,
            "configured_ram_mib": 5120,
            "package_stage": "VERIFIED",
            "install_stop": "CONFIRMED",
            "reboot_stop": "CONFIRMED",
            "baseline": {
                "OS_ID": "almalinux", "VERSION_ID": "9.9",
                "PID1_COMM": "systemd", "PID1_EXE": "/usr/lib/systemd/systemd",
                "NATIVE_INIT": "1", "INIT_TARGET": "/usr/lib/systemd/systemd",
                "SYSTEMD_NEVRA": "systemd-0:252-79.el9.aarch64",
                "AGENT_ACTIVE": "active", "MULTI_USER_ACTIVE": "active", "ROOT_SHELL_LOCKED": "1",
                "GUEST_PAGE_SIZE": "16384", "GUEST_NPROC": "2", "GUEST_MEMTOTAL_KIB": "4920000",
                "DISK_AVAIL_MB": "11631", "ROOT_FSTYPE": "ext4",
                "DNF_BASEARCH": "aarch64", "DNF_RELEASEVER": "9",
                "DNF_CONF_GPGCHECK": "1", "DNF_CONF_REPO_GPGCHECK": "0",
                "ENABLED_REPO_IDS": "appstream,baseos,extras",
                "APPSTREAM_GPGCHECK": "1", "APPSTREAM_REPO_GPGCHECK": "0",
                "BASEOS_GPGCHECK": "1", "BASEOS_REPO_GPGCHECK": "0",
                "EXTRAS_GPGCHECK": "1", "EXTRAS_REPO_GPGCHECK": "0",
                "RPM_VENDOR_KEY_SHA256": "387a8be6b70ecff4949d28778bf8abd06231654283b6e9515afc9305a1391458",
                "RPMDB_SHA256": "5" * 64,
            },
            "packages": installed | {
                "PKG_CHECKSIG_OK": "1", "RPM_TRANSACTION_VERIFIED": "1",
                "SIGNED_TRANSACTION_COUNT": "4", "TREE_RUNS_OK": "1", "RPM_VERIFY_CLEAN": "1",
                "TREE_SIGNER_KEY_ID": "b86b3716", "CRONIE_SIGNER_KEY_ID": "b86b3716",
                "TREE_REPO": "baseos", "CRONIE_REPO": "baseos",
                "DNF_CACHE_ENTRIES": "0",
            },
            "seedless_reboot": installed | {"BOOT_ID_SHA256": "6" * 64},
            "selinux": {
                "GETENFORCE": "absent", "SELINUXFS_PRESENT": "0", "POLICY_PKG": "absent",
                "LSM_LIST": "absent", "SELINUX_CONFIG_MODE": "absent",
                "SELINUX_CONFIG_TYPE": "absent", "INIT_SELINUX_LABEL": "absent",
            },
            "saf": "SKIPPED" if skip_saf else "RESTORED",
        }
        if not skip_saf:
            payload.update({
                "saf_transport": "ANDROID_CONTENT_RESOLVER_DOWNLOADS",
                "saf_restored_state": installed | {"BOOT_ID_SHA256": "7" * 64},
                "saf_restored_logical_bytes": payload["rootfs_logical_bytes"],
                "saf_root_volume_sha256": "8" * 64,
                "saf_stop": "CONFIRMED",
                "restore_identity": {
                    "distro": "almalinux:9.9", "kernel_profile": "full-smp-arm64",
                    "volume_format": "RAW_SPARSE",
                },
            })
        return payload

    def _stage(self, digest: str, expected: str) -> float:
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "rpm-guest.sh"
            source.write_bytes(b"guest-bytes")
            _FakeAdb.digests = [digest, digest]
            return validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                source, "files/w0208-inputs/rpm-guest.sh", expected,
            )

    def test_delivered_guest_script_is_lf_and_posix(self) -> None:
        validation.check_guest_script(validation.GUEST_SCRIPT)
        self.assertNotIn(b"\r", validation.GUEST_SCRIPT.read_bytes())

    def test_guest_script_must_be_lf_terminated(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "rpm-guest.sh"
            script.write_bytes(b"#!/bin/sh\nset -eu\n")
            validation.check_guest_script(script)
            script.write_bytes(b"#!/bin/sh\r\nset -eu\r\n")
            with self.assertRaises(validation.W0208Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_LF", caught.exception.code)
            script.write_bytes(b"#!/bin/sh\nset -eu")
            with self.assertRaises(validation.W0208Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_LF", caught.exception.code)

    def test_staging_pushes_then_publishes_only_after_both_digests(self) -> None:
        digest = hashlib.sha256(b"guest-bytes").hexdigest()
        self.assertIsInstance(self._stage(digest, digest), float)
        commands = [call[0] for call in _FakeAdb.calls]
        self.assertIn("push", commands)
        self.assertLess(commands.index("push"), max(i for i, c in enumerate(commands) if c == "shell"))
        self.assertTrue(any("cp " in " ".join(call) for call in _FakeAdb.calls))
        self.assertTrue(any(call[:2] == ("shell", "run-as") and call[-1].endswith("rpm-guest.sh")
                            for call in _FakeAdb.calls))

    def test_staging_skips_the_transfer_when_the_bytes_are_already_published(self) -> None:
        digest = hashlib.sha256(b"guest-bytes").hexdigest()
        _FakeAdb.present = digest
        _FakeAdb.digests = []
        self.assertEqual(
            0.0,
            validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                Path(__file__), "files/w0208-inputs/rpm-guest.sh", digest,
            ),
        )
        self.assertNotIn("push", [call[0] for call in _FakeAdb.calls])

    def test_staging_never_publishes_a_corrupt_transfer(self) -> None:
        with self.assertRaises(validation.W0208Failure) as caught:
            self._stage("f" * 64, hashlib.sha256(b"guest-bytes").hexdigest())
        self.assertEqual("STAGING_DIGEST", caught.exception.code)
        self.assertFalse(any("cp " in " ".join(call) for call in _FakeAdb.calls))
        self.assertIn(("shell", "rmdir", "/data/local/tmp/w0208-stage.Ab123Z"), _FakeAdb.calls)

    def test_candidate_requires_4096_page_physical_arm64(self) -> None:
        profile = {"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False}
        validation.require_physical_4k_arm64(profile)
        for mismatch, code in (
            ({"host_page_size": 16384}, "HOST_PAGE_SIZE"),
            ({"host_page_size": 65536}, "HOST_PAGE_SIZE"),
            ({"abi": "x86_64"}, "DEVICE_PROFILE"),
            ({"is_emulator": True}, "DEVICE_PROFILE"),
            ({"is_emulator": None}, "DEVICE_PROFILE"),
        ):
            with self.subTest(mismatch=mismatch):
                with self.assertRaises(validation.W0208Failure) as caught:
                    validation.require_physical_4k_arm64(profile | mismatch)
                self.assertEqual(code, caught.exception.code)

    def test_staged_seed_must_match_pinned_artifact(self) -> None:
        data = b"abc"
        artifact = {
            "file_name": "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz",
            "size_bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
        }
        with tempfile.TemporaryDirectory() as directory:
            seed = Path(directory) / artifact["file_name"]
            seed.write_bytes(data)
            validation.require_pinned_seed(seed, artifact)
            seed.write_bytes(b"abd")
            with self.assertRaises(validation.W0208Failure) as caught:
                validation.require_pinned_seed(seed, artifact)
            self.assertEqual("SEED_SHA256", caught.exception.code)
            seed.write_bytes(b"abcd")
            with self.assertRaises(validation.W0208Failure) as caught:
                validation.require_pinned_seed(seed, artifact)
            self.assertEqual("SEED_SIZE", caught.exception.code)
            self.assertEqual("FAIL_SEED_SIZE", "FAIL_" + validation.reason_token(caught.exception.code))

    def test_installed_package_must_be_the_w0208_application_id(self) -> None:
        expected = validation.QA_APPLICATION_ID
        validation.require_qa_package([expected, expected + ".test"], expected)
        # Earlier waves' QA packages stay installed on the shared device and must not block the run.
        validation.require_qa_package(
            [expected, "io.github.nyzeep.orchestella.qa.w0207"], expected
        )
        self.assertEqual(
            ["io.github.nyzeep.orchestella.qa.w0204", "io.github.nyzeep.orchestella.qa.w0207"],
            validation.sibling_qa_packages(
                [
                    expected,
                    "io.github.nyzeep.orchestella.qa.w0207",
                    "io.github.nyzeep.orchestella.qa.w0204",
                    "io.github.nyzeep.orchestella.qa.w0204.test",
                ],
                expected,
            ),
        )
        for installed in (["io.github.nyzeep.orchestella.qa.w0207"], []):
            with self.subTest(installed=installed):
                with self.assertRaises(validation.W0208Failure) as caught:
                    validation.require_qa_package(installed, expected)
                self.assertEqual("QA_PACKAGE", caught.exception.code)
                self.assertEqual("FAIL_QA_PACKAGE", "FAIL_" + validation.reason_token(caught.exception.code))

    def test_lifecycle_requires_every_guest_marker(self) -> None:
        validation.require_lifecycle_markers(self._lifecycle())
        for markers in (
            validation.REQUIRED_MARKERS[:-1],
            (),
        ):
            with self.subTest(markers=markers):
                with self.assertRaises(validation.W0208Failure) as caught:
                    validation.require_lifecycle_markers(self._lifecycle(markers))
                self.assertEqual("GUEST_MARKER", caught.exception.code)

    def test_verdict_preserves_the_selinux_and_optional_saf_blockers(self) -> None:
        lock = validation.load_lock("almalinux")
        self.assertEqual(
            "PASS_4K_RPM_DEGRADED_SELINUX_POLICY_ABSENT",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(), residual_count=0, lock=lock,
            ),
        )
        self.assertEqual(
            "PASS_4K_RPM_DEGRADED_SELINUX_POLICY_ABSENT_SAF_SKIPPED",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=self._lifecycle(verified=False, skip_saf=True),
                residual_count=0, lock=lock, skip_saf=True,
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
                self.assertEqual(verdict, validation.grade_verdict(**case, lock=validation.load_lock("almalinux")))

    def test_pass_marker_cannot_cover_wrong_signer_policy_or_restored_state(self) -> None:
        lock = validation.load_lock("almalinux")
        lifecycle = self._lifecycle()
        cases = (
            ("packages", "TREE_SIGNER_KEY_ID", "01234567", "FAIL_RPM_TRANSACTION"),
            ("baseline", "BASEOS_GPGCHECK", "0", "FAIL_DNF_POLICY"),
            ("seedless_reboot", "BOOT_ID_SHA256", "4" * 64, "FAIL_REBOOT_STATE"),
            ("saf_restored_state", "RPMDB_SHA256", "9" * 64, "FAIL_SAF_STATE"),
            ("restore_identity", "distro", "rocky:9.9", "FAIL_SAF_EVIDENCE"),
            ("selinux", "GETENFORCE", "unknown", "FAIL_SELINUX_EVIDENCE"),
        )
        for stage, field, value, verdict in cases:
            with self.subTest(stage=stage, field=field):
                invalid = copy.deepcopy(lifecycle)
                invalid[stage][field] = value
                self.assertEqual(verdict, validation.grade_verdict(
                    instrument_rc=0, result=self.PASS_RESULT, lifecycle=invalid, residual_count=0, lock=lock,
                ))

    def test_trace_redacts_serial_addresses_and_paths(self) -> None:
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

    def test_committed_lock_pins_the_almalinux_9_9_artifact(self) -> None:
        lock = validation.load_lock("almalinux")
        self.assertEqual("almalinux", lock["distro_id"])
        self.assertEqual("9.9", lock["version"])
        artifact = lock["artifact"]
        self.assertEqual(68_561_576, artifact["size_bytes"])
        self.assertEqual(
            "ac25b1e954253abf6a1c8214c7ad96c6c99046c50f179dd53888e63ed5a8d951",
            artifact["sha256"],
        )
        self.assertEqual(
            "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz",
            artifact["file_name"],
        )

    def test_rocky_uses_its_own_lock(self) -> None:
        rockylinux = validation.load_lock("rocky")
        almalinux = validation.load_lock("almalinux")
        self.assertEqual("rocky", rockylinux["distro_id"])
        self.assertEqual("9.9", rockylinux["version"])
        self.assertEqual("aarch64", rockylinux["architecture"])
        self.assertNotEqual(almalinux["artifact"]["sha256"], rockylinux["artifact"]["sha256"])

    def test_lifecycle_binds_current_run_distro_and_seed(self) -> None:
        lock = validation.load_lock("almalinux")
        token = "1" * 32
        receipt = {
            "run_token": token,
            "host_page_size": 4096,
            "distro_id": "almalinux",
            "distro_version": "9.9",
            "seed_size_bytes": lock["artifact"]["size_bytes"],
            "seed_sha256": lock["artifact"]["sha256"],
            "guest_script_sha256": "a" * 64,
            "skip_saf": False,
        }
        validation.require_lifecycle_identity(receipt, lock, token, guest_script_sha256="a" * 64, skip_saf=False)
        for key, value in (
            ("run_token", "2" * 32), ("distro_id", "rocky"), ("distro_version", "9.6"),
            ("seed_sha256", "0" * 64), ("seed_size_bytes", 1), ("skip_saf", True),
            ("guest_script_sha256", "b" * 64),
        ):
            with self.subTest(key=key):
                with self.assertRaises(validation.W0208Failure) as caught:
                    validation.require_lifecycle_identity(
                        receipt | {key: value}, lock, token, guest_script_sha256="a" * 64, skip_saf=False,
                    )
                self.assertEqual("LIFECYCLE_IDENTITY", caught.exception.code)

    def test_run_happy_path_writes_pass_summary(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            seed = root / "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz"
            seed.write_bytes(b"seed-bytes")
            out = root / "evidence"
            args = argparse.Namespace(
                adb="adb",
                serial="device-4k",
                device_alias="device-4k",
                distro="almalinux",
                apk=root / "app.apk",
                test_apk=root / "test.apk",
                seed=seed,
                guest_script=validation.GUEST_SCRIPT,
                out=out,
                skip_saf=False,
            )
            artifact = {
                "file_name": seed.name,
                "size_bytes": seed.stat().st_size,
                "sha256": hashlib.sha256(b"seed-bytes").hexdigest(),
            }
            lock = validation.load_lock("almalinux") | {"artifact": artifact}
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
                stack.enter_context(mock.patch.object(validation, "load_lock", return_value=lock))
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
                stack.enter_context(mock.patch.object(validation, "_read_lifecycle", side_effect=lambda *args: {
                    **self._lifecycle(),
                    "run_token": instrument.call_args.kwargs["extras"]["w0208_run_token"],
                    "distro_id": "almalinux",
                    "distro_version": "9.9",
                    "host_page_size": 4096,
                    "seed_size_bytes": artifact["size_bytes"],
                    "seed_sha256": artifact["sha256"],
                    "guest_script_sha256": guest_sha,
                    "skip_saf": False,
                }))
                stack.enter_context(mock.patch.object(validation.previous, "_check_residual_processes", return_value=[]))
                with contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, validation.run(args))
                self.assertEqual("almalinux", instrument.call_args.kwargs["extras"]["distro"])
            summary = json.loads((out / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual("PASS_4K_RPM_DEGRADED_SELINUX_POLICY_ABSENT", summary["verdict"])
            self.assertEqual("complete", summary["stage"])
            self.assertEqual(0, summary["residual_process_count"])
            self.assertIsInstance(summary["staging_seconds"]["files/w0208-inputs/rpm-guest.sh"], float)
            self.assertTrue(summary["lifecycle"]["verified"])
            self.assertIn("instrumentation_trace", summary)
            self.assertTrue((out / "instrumentation.txt").is_file())

    def test_lock_without_provenance_is_refused(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "lock.json"
            path.write_text(json.dumps({"schema_version": 1, "distro_id": "almalinux"}), encoding="utf-8")
            with mock.patch.dict(validation.LOCKS, {"almalinux": path}):
                with self.assertRaises(validation.W0208Failure) as caught:
                    validation.load_lock("almalinux")
                self.assertEqual("LOCK_INVALID", caught.exception.code)


if __name__ == "__main__":
    unittest.main()
