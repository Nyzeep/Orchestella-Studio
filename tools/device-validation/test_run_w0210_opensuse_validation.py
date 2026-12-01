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

import run_w0210_opensuse_validation as validation


DEVICE_VALIDATION_DIR = Path(__file__).resolve().parent
GUEST_SCRIPT = DEVICE_VALIDATION_DIR / "w0210_opensuse_guest.sh"

REQUIRED_MARKERS = (
    "ORC_W0210_BASELINE_OK",
    "ORC_W0210_ZYPPER_OK",
    "ORC_W0210_SELINUX_OK",
    "ORC_W0210_STATE_OK",
    "ORC_W0210_ALL_OK",
)

LEAP_16_1_TRUSTED_KEYS = (
    ("AD485664E901B867051AB15F35A2F86E29B700A4", "29b700a4", "openSUSE Project Signing Key"),
    ("1C59D66FCD52563A16933DBCFEC28EAF09D9EA69", "09d9ea69", "SUSE 16 Package Signing Key"),
    ("BF3F9A67D3A2FF98A73F5E07488C583D287A0027", "287a0027", "openSUSE Backports for SUSE Linux 16"),
    ("7F009157B127B994D5CFBE76F74F09BC3FA1D6CE", "3fa1d6ce", "SUSE Package Signing Key"),
    ("FEAB502539D846DB2C0961CA70AF9E8139DB7C82", "39db7c82", "SuSE Package Signing Key"),
    ("F044C2C507A1262B538AAADD8A49EB0325DB7AE0", "25db7ae0", "openSUSE:Backports OBS Project"),
)

PRIMARY_FP = LEAP_16_1_TRUSTED_KEYS[1][0].lower()
PRIMARY_KEY_ID = LEAP_16_1_TRUSTED_KEYS[1][1]


def _sha(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _find_posix_sh() -> str | None:
    candidates: list[Path] = []
    which_sh = shutil.which("sh")
    if which_sh:
        candidates.append(Path(which_sh))
    if os.name == "nt":
        git_bases: list[Path] = []
        which_git = shutil.which("git")
        if which_git:
            git_bases.append(Path(which_git).resolve().parent.parent)
        program_files = os.environ.get("ProgramFiles")
        if program_files:
            git_bases.append(Path(program_files) / "Git")
        for base in git_bases:
            candidates.append(base / "usr" / "bin" / "sh.exe")
            candidates.append(base / "bin" / "sh.exe")
    for cand in candidates:
        if cand.is_file():
            probe = subprocess.run([str(cand), "-c", "true"], capture_output=True, text=True, timeout=10)
            if probe.returncode == 0:
                return str(cand)
    return None


def _lock(artifact: dict | None = None) -> dict:
    return {
        "schema_version": 2,
        "distro_id": "opensuse",
        "version": "16.1",
        "architecture": "aarch64",
        "package_manager": {
            "id": "rpm-zypper",
            "command": "zypper",
            "enabled_repository_ids": ["openSUSE:repo-oss", "openSUSE:repo-openh264"],
        },
        "artifact": artifact or {
            "file_name": "opensuse-leap-16.1-aarch64-uml-rootfs.tar.gz",
            "size_bytes": 92_000_000,
            "sha256": "a" * 64,
        },
        "rootfs_inspection": {
            "gpg_keys": [
                {
                    "name": f"usr/lib/rpm/gnupg/keys/gpg-pubkey-{short_id}.asc",
                    "sha256": _sha(fp),
                    "primary_fingerprints": [fp],
                    "parse_status": "parsed",
                }
                for fp, short_id, _ in LEAP_16_1_TRUSTED_KEYS
            ],
        },
    }


def _state(boot_id: str) -> dict:
    return {
        "SYSTEM_STATE": "running",
        "BOOT_ID": boot_id,
        "BOOT_ID_SHA256": _sha(boot_id),
        "MACHINE_ID_SHA256": "1" * 64,
        "RPMDB_PATH": "/usr/lib/sysimage/rpm/Packages.db",
        "RPMDB_SHA256": "3" * 64,
        "RPM_COUNT": "261",
        "PKG_NAME": "tree",
        "PKG_NEVRA": "tree-0:2.1.1-160000.2.2.aarch64",
        "PKG_QF_SHA256": "4" * 64,
        "PKG_HEADER_SHA256": "5" * 64,
        "PKG_EXEC_OK": "1",
        "PKG_VERIFY_CLEAN": "1",
        "USER_DATA_PATH": "/home/" + "orchdev/.orchestella-w0210-user-data",
        "USER_DATA_SHA256": "6" * 64,
        "FSTAB_VALID_FOR_EXT4": "1",
        "ZYPPER_CACHE_BYTES": "4096",
        "ZYPPER_CACHE_RPM_COUNT": "0",
        "AGENT_ACTIVE": "active",
        "AGENT_ENABLED": "enabled",
        "MEM_TOTAL_KIB": "4000000",
        "MEM_AVAILABLE_KIB": "3400000",
        "MEM_USED_KIB": "600000",
        "LOADAVG_1M": "0.18",
        "DISK_AVAIL_MB": "9000",
        "UPTIME_SECONDS": "120",
    }


def _lifecycle(*, verified: bool = True, skip_saf: bool = False, full_selinux: bool = False) -> dict:
    markers = list(validation.REQUIRED_MARKERS)
    selinux = (
        {
            "SELINUX_KERNEL_SUPPORT": "1",
            "SELINUX_POLICY_PRESENT": "1",
            "POLICY_PKG": "selinux-policy-targeted-0:20250901-160000.1.1.noarch",
            "POLICYCOREUTILS_PKG": "policycoreutils-0:3.8-160000.1.1.aarch64",
            "SELINUX_CONFIG_PRESENT": "1",
            "SELINUX_CONFIG_MODE": "enforcing",
            "SELINUX_CONFIG_TYPE": "targeted",
            "GETENFORCE": "Enforcing",
            "SELINUX_MODE": "enforcing",
            "LSM_LIST": "capability,selinux",
            "SELINUXFS_MOUNTED": "1",
            "SELINUX_LABELED_SAMPLE": "200",
            "SELINUX_LABELED_DENOM": "200",
            "SELINUX_LABELS_PRESENT": "1",
            "SELINUX_CONFINED_ALLOW_OK": "1",
            "SELINUX_CONFINED_DENY_OK": "1",
            "SELINUX_STATUS": "enforcing_verified",
        }
        if full_selinux
        else {
            "SELINUX_KERNEL_SUPPORT": "0",
            "SELINUX_POLICY_PRESENT": "0",
            "POLICY_PKG": "absent",
            "POLICYCOREUTILS_PKG": "absent",
            "SELINUX_CONFIG_PRESENT": "0",
            "SELINUX_CONFIG_MODE": "absent",
            "SELINUX_CONFIG_TYPE": "absent",
            "GETENFORCE": "absent",
            "SELINUX_MODE": "absent",
            "LSM_LIST": "capability",
            "SELINUXFS_MOUNTED": "0",
            "SELINUX_LABELED_SAMPLE": "0",
            "SELINUX_LABELED_DENOM": "200",
            "SELINUX_LABELS_PRESENT": "0",
            "SELINUX_CONFINED_ALLOW_OK": "not_applicable",
            "SELINUX_CONFINED_DENY_OK": "not_applicable",
            "SELINUX_STATUS": "not_applicable_kernel_unsupported",
        }
    )
    payload = {
        "verified": verified,
        "stages": [
            {"name": name, "marker": marker, "ok": True}
            for name, marker in zip(
                validation.ACTION_NAMES,
                markers if skip_saf else markers + ["ORC_W0210_STATE_OK"],
            )
        ],
        "screenshots": [
            "/data/user/0/io.github.nyzeep.orchestella.qa.w0210/files/shots/01-wizard.png",
            "02-provision.png",
            "03-pty.png",
            "04-export.png",
            "05-import.png",
        ],
        "bridge_ready": True,
        "pty_guest_verified": True,
        "seed_cache_reclaimed": True,
        "staged_seed_status_after_eviction": "NOT_STAGED",
        "reboot_credentials_outcome": "HIT",
        "rootfs_logical_bytes": 12 * (1 << 30),
        "rootfs_allocated_bytes": 680 * (1 << 20),
        "resolved_vcpus": 4,
        "configured_ram_mib": 4096,
        "package_stage": "VERIFIED",
        "install_stop": "CONFIRMED",
        "reboot_stop": "CONFIRMED",
        "baseline": {
            "OS_ID": "opensuse-leap",
            "OS_VERSION_ID": "16.1",
            "VERSION_ID": "16.1",
            "KERNEL_RELEASE": "6.12.23-orchestella-uml-arm64",
            "ARCH": "aarch64",
            "GUEST_PAGE_SIZE": "16384",
            "NPROC": "4",
            "GUEST_NPROC": "4",
            "MEM_TOTAL_KIB": "4000000",
            "GUEST_MEMTOTAL_KIB": "4000000",
            "MEM_AVAILABLE_KIB": "3500000",
            "MEM_USED_KIB": "500000",
            "LOADAVG_1M": "0.12",
            "CPU_STAT_TICKS": "412",
            "DISK_AVAIL_MB": "9000",
            "ELF_HWCAP": "0xffffffff",
            "ELF_HWCAP2": "0x1",
            "ELF_PLATFORM": "aarch64",
            "CPU_FEATURES": "fp,asimd,evtstrm,aes,pmull,sha1,sha2,crc32,atomics",
            "GLIBC_VERSION": "2.40",
            "RPM_VERSION": "4.20.1",
            "ZYPPER_VERSION": "1.14.101",
            "CORE_ELF_OK": "1",
            "PID1_COMM": "systemd",
            "PID1_EXE": "/usr/lib/systemd/systemd",
            "INIT_TARGET": "/usr/lib/systemd/systemd",
            "NATIVE_INIT": "1",
            "SYSTEMD_NEVRA": "systemd-0:257.13-160000.1.1.aarch64",
            "SYSTEM_STATE": "running",
            "MULTI_USER_ACTIVE": "active",
            "AGENT_ACTIVE": "active",
            "AGENT_ENABLED": "enabled",
            "ROOT_FSTYPE": "ext4",
            "ROOT_MOUNT_OPTS": "rw,relatime",
            "FSTAB_PRESENT": "1",
            "FSTAB_SHA256": "7" * 64,
            "FSTAB_ROOT_ENTRY": "/dev/ubda_/_ext4_defaults_0_1",
            "FSTAB_VALID_FOR_EXT4": "1",
            "UID_GID_ANOMALY_COUNT": "0",
            "ROOT_SHELL_LOCKED": "1",
            "ROOT_UID0_COUNT": "1",
            "DEFAULT_USER": "orchdev",
            "BOOT_ID": "11111111-2222-3333-4444-555555555555",
            "BOOT_ID_SHA256": _sha("11111111-2222-3333-4444-555555555555"),
            "MACHINE_ID_SHA256": "1" * 64,
            "RPMDB_PATH": "/usr/lib/sysimage/rpm/Packages.db",
            "RPMDB_SHA256": "2" * 64,
            "RPM_COUNT": "260",
        },
        "zypper": {
            "ZYPPER_PATH": "/usr/bin/zypper",
            "ZYPPER_RESOLVED": "/usr/bin/zypper",
            "ZYPPER_VERSION": "1.14.101",
            "ZYPPER_RPM_NEVRA": "zypper-0:1.14.101-160000.1.1.aarch64",
            "ZYPP_CONF_PATH": "/usr/etc/zypp/zypp.conf",
            "ZYPP_GPGCHECK_EFFECTIVE": "1",
            "ENABLED_REPOS": "openSUSE:repo-openh264,openSUSE:repo-oss",
            "REPO_COUNT": "2",
            "ALL_ENABLED_GPGCHECK": "1",
            "REPO_URL_CHECK": "ok",
            "PKG_NAME": "tree",
            "PKG_NEVRA": "tree-0:2.1.1-160000.2.2.aarch64",
            "PKG_REPO": "openSUSE:repo-oss",
            "DOWNLOAD_RPM_COUNT": "1",
            "RPMKEYS_OK": "1",
            "PKG_SIGNER_KEY_ID": PRIMARY_KEY_ID,
            "PKG_SIGNER_FINGERPRINT": PRIMARY_FP,
            "RPM_SIGNER_KEY_IDS": PRIMARY_KEY_ID,
            "PKG_EXEC_OK": "1",
            "PKG_VERIFY_CLEAN": "1",
            "PKG_QF_SHA256": "4" * 64,
            "PKG_HEADER_SHA256": "5" * 64,
            "USER_DATA_PATH": "/home/" + "orchdev/.orchestella-w0210-user-data",
            "USER_DATA_SHA256": "6" * 64,
            "ZYPPER_CACHE_RPM_COUNT": "0",
            "ZYPPER_CACHE_ENTRIES": "0",
            "ZYPPER_CACHE_BYTES": "4096",
            "RPM_COUNT_AFTER": "261",
            "RPMDB_SHA256_AFTER": "3" * 64,
            "RPM_COUNT": "261",
            "RPMDB_SHA256": "3" * 64,
        },
        "selinux": selinux,
        "state_before_stop": _state("11111111-2222-3333-4444-555555555555"),
        "state_after_restart": _state("66666666-7777-8888-9999-000000000000"),
        "saf": "SKIPPED" if skip_saf else "RESTORED",
    }
    if not skip_saf:
        payload.update({
            "saf_transport": "ANDROID_CONTENT_RESOLVER_DOWNLOADS",
            "saf_credentials_outcome": "HIT",
            "saf_restored_state": _state("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
            "saf_restored_logical_bytes": payload["rootfs_logical_bytes"],
            "saf_root_volume_sha256": "8" * 64,
            "saf_stop": "CONFIRMED",
            "restore_identity": {
                "distro": "opensuse:16.1",
                "kernel_profile": "full-smp-arm64",
                "volume_format": "RAW_SPARSE",
            },
        })
    return payload


class OpenSuseGuestScriptTest(unittest.TestCase):
    def test_guest_script_is_lf_posix_and_clean(self) -> None:
        validation.check_guest_script(GUEST_SCRIPT)
        data = GUEST_SCRIPT.read_bytes()
        text = data.decode("utf-8")
        self.assertNotIn(b"\r", data, "guest script must use LF line endings only")
        self.assertTrue(data.endswith(b"\n"), "guest script must end with LF")
        self.assertTrue(data.startswith(b"#!/bin/sh\n"), "guest script must use POSIX #!/bin/sh")

        for marker in REQUIRED_MARKERS:
            self.assertIn(marker, text)
        self.assertIn("fail_w0210", text)
        self.assertIn("ORC_W0210_FAILURE=", text)

        for forbidden in (
            "findmnt",
            "--no-gpg-checks",
            "--gpg-auto-import-keys",
            "--allow-unsigned-rpm",
        ):
            self.assertNotIn(forbidden, text, f"guest script must not use forbidden token {forbidden!r}")

        self.assertIn("/proc/mounts", text)
        self.assertIn("/usr/lib/sysimage/rpm/Packages.db", text)
        for subcmd in ("baseline", "zypper", "selinux", "state", "all"):
            self.assertIn(f"{subcmd})", text)

        for _, short_id, _ in LEAP_16_1_TRUSTED_KEYS:
            self.assertIn(short_id, text)

        state_body = text.split("check_state() {", 1)[1].split("\n}\n", 1)[0]
        self.assertIn("wait_system_ready", state_body)

        sh_bin = _find_posix_sh()
        self.assertIsNotNone(sh_bin, "a POSIX sh binary is required to verify sh -n syntax")
        syntax = subprocess.run(
            [sh_bin, "-n", str(GUEST_SCRIPT)],
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(0, syntax.returncode, syntax.stderr)

    def test_guest_script_classify_zypper_failure_via_posix_sh(self) -> None:
        sh_bin = _find_posix_sh()
        self.assertIsNotNone(sh_bin, "a POSIX sh binary is required")
        text = GUEST_SCRIPT.read_text(encoding="utf-8")
        func_start = text.index("classify_zypper_failure() {")
        func_end = text.index("\n}\n", func_start) + 3
        func_src = text[func_start:func_end]

        samples = {
            "Download (curl) error for 'https://cdn.opensuse.org/': Connection timed out": "NETWORK_TIMEOUT",
            "Could not resolve host: cdn.opensuse.org": "NETWORK_TIMEOUT",
            "HTTP response: 404 Not Found; Valid metadata not found at specified URL": "REPO_EXPIRED_OR_404",
            "No provider of 'tree.aarch64' found; wrong architecture x86_64": "WRONG_ARCH_OR_REPO",
            "Signature verification failed for file 'repomd.xml': Unknown key": "GPG_KEY_VERIFY_FAILED",
            "Package tree-2.1.1.aarch64.rpm has a BADSIG / bad signature": "PKG_SIGNATURE_FAILED",
            "Root privileges are required for running this command": "PERMISSION_DENIED",
            "Digest verification failed for file 'primary.xml.gz'": "METADATA_CHECKSUM_FAILED",
            "Some completely unexpected error string": "UNKNOWN",
        }
        for sample_log, expected_code in samples.items():
            with self.subTest(expected=expected_code):
                cmd = (
                    f"{func_src}\n"
                    "tmp=$(mktemp)\n"
                    "trap 'rm -f \"$tmp\"' EXIT\n"
                    "printf '%s\\n' \"$1\" > \"$tmp\"\n"
                    "classify_zypper_failure \"$tmp\"\n"
                )
                env = os.environ.copy()
                env["PATH"] = str(Path(sh_bin).parent) + os.pathsep + env.get("PATH", "")
                proc = subprocess.run(
                    [sh_bin, "-c", cmd, "_", sample_log],
                    capture_output=True, text=True, timeout=10, env=env,
                )
                self.assertEqual(0, proc.returncode, proc.stderr)
                self.assertEqual(expected_code, proc.stdout.strip())


class OpenSuseValidationGradingTest(unittest.TestCase):
    PASS_RESULT: dict = {"code": -1, "result": {"w0105_status": "PASS"}, "stages": []}

    def test_lock_validation_accepts_leap_16_1_and_refuses_invalid_pins(self) -> None:
        self.assertEqual("opensuse-leap-16.1-uml-arm64-rootfs.lock.json", validation.LOCK_NAME)
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / validation.LOCK_NAME
            with mock.patch.object(validation, "LOCK_PATH", missing):
                with self.assertRaises(validation.W0210Failure) as caught:
                    validation.load_lock()
                self.assertEqual("LOCK_MISSING", caught.exception.code)

            path = Path(directory) / validation.LOCK_NAME
            path.write_text(json.dumps(_lock()), encoding="utf-8")
            with mock.patch.object(validation, "LOCK_PATH", path):
                loaded = validation.load_lock()
                self.assertEqual(["openSUSE:repo-openh264", "openSUSE:repo-oss"], validation.lock_repositories(loaded))
                self.assertEqual(6, len(validation.lock_signer_ids(loaded)))
                self.assertIn(PRIMARY_KEY_ID, validation.lock_signer_ids(loaded))
                for mutate in (
                    lambda lock: lock.update({"version": "15.6"}),
                    lambda lock: lock.update({"distro_id": "fedora"}),
                    lambda lock: lock["artifact"].update({"sha256": "not-a-digest"}),
                    lambda lock: lock["artifact"].update({"size_bytes": 0}),
                    lambda lock: lock["package_manager"].update({"command": "dnf5"}),
                    lambda lock: lock["package_manager"].update({"id": "rpm-dnf5"}),
                    lambda lock: lock["package_manager"].update({"enabled_repository_ids": []}),
                    lambda lock: lock["rootfs_inspection"].update({"gpg_keys": []}),
                    lambda lock: lock["rootfs_inspection"]["gpg_keys"][0].update({"parse_status": "unparsed"}),
                ):
                    with self.subTest(mutate=mutate):
                        broken = copy.deepcopy(_lock())
                        mutate(broken)
                        path.write_text(json.dumps(broken), encoding="utf-8")
                        with self.assertRaises(validation.W0210Failure) as caught:
                            validation.load_lock()
                        self.assertEqual("LOCK_INVALID", caught.exception.code)

    def test_verdict_grades_degraded_selinux_and_full_selinux_honestly(self) -> None:
        lock = _lock()
        self.assertEqual(
            "PASS_4K_OPENSUSE_DEGRADED_SELINUX_KERNEL_UNSUPPORTED",
            validation.grade_verdict(
                instrument_rc=0,
                result=self.PASS_RESULT,
                lifecycle=_lifecycle(full_selinux=False),
                residual_count=0,
                lock=lock,
            ),
        )
        self.assertEqual(
            "PASS_4K_OPENSUSE",
            validation.grade_verdict(
                instrument_rc=0,
                result=self.PASS_RESULT,
                lifecycle=_lifecycle(full_selinux=True),
                residual_count=0,
                lock=lock,
            ),
        )
        self.assertEqual(
            "PASS_4K_OPENSUSE_DEGRADED_SELINUX_KERNEL_UNSUPPORTED_SAF_SKIPPED",
            validation.grade_verdict(
                instrument_rc=0,
                result=self.PASS_RESULT,
                lifecycle=_lifecycle(verified=False, skip_saf=True, full_selinux=False),
                residual_count=0,
                lock=lock,
                skip_saf=True,
            ),
        )
        # Enforcing without confined allow/deny proof cannot fake a full PASS_4K_OPENSUSE.
        unproven = _lifecycle(full_selinux=True)
        unproven["selinux"]["SELINUX_CONFINED_DENY_OK"] = "0"
        self.assertEqual(
            "PASS_4K_OPENSUSE_DEGRADED_SELINUX_ACCESS_UNPROVEN",
            validation.grade_verdict(
                instrument_rc=0,
                result=self.PASS_RESULT,
                lifecycle=unproven,
                residual_count=0,
                lock=lock,
            ),
        )
        # Contradictory SELinux fields fail closed.
        contradictory = _lifecycle(full_selinux=False)
        contradictory["selinux"]["SELINUX_POLICY_PRESENT"] = "1"
        self.assertEqual(
            "FAIL_SELINUX_EVIDENCE",
            validation.grade_verdict(
                instrument_rc=0,
                result=self.PASS_RESULT,
                lifecycle=contradictory,
                residual_count=0,
                lock=lock,
            ),
        )

    def test_host_classify_zypper_failure_covers_all_categories(self) -> None:
        samples = {
            "Download (curl) error: Connection timed out": "NETWORK_TIMEOUT",
            "HTTP 404 Not Found: Valid metadata not found": "REPO_EXPIRED_OR_404",
            "No provider of tree.aarch64; wrong architecture x86_64": "WRONG_ARCH_OR_REPO",
            "Signature verification failed: Unknown key": "GPG_KEY_VERIFY_FAILED",
            "Package foo.rpm has BADSIG bad signature": "PKG_SIGNATURE_FAILED",
            "Root privileges are required (permission denied)": "PERMISSION_DENIED",
            "Digest verification failed for primary.xml.gz": "METADATA_CHECKSUM_FAILED",
            "unrecognized error": "UNKNOWN",
        }
        for sample, expected in samples.items():
            with self.subTest(expected=expected):
                self.assertEqual(expected, validation.classify_zypper_failure(sample))

    def test_grading_rejects_hwcap_fstab_signer_reboot_and_saf_violations(self) -> None:
        lock = _lock()
        base = _lifecycle(full_selinux=False)
        cases = (
            ("baseline", "ELF_HWCAP", "absent", "FAIL_HWCAP_ELF_EVIDENCE"),
            ("baseline", "CORE_ELF_OK", "0", "FAIL_HWCAP_ELF_EVIDENCE"),
            ("baseline", "GLIBC_VERSION", "absent", "FAIL_HWCAP_ELF_EVIDENCE"),
            ("baseline", "ROOT_FSTYPE", "btrfs", "FAIL_FSTAB_MOUNT_EVIDENCE"),
            ("baseline", "FSTAB_VALID_FOR_EXT4", "0", "FAIL_FSTAB_MOUNT_EVIDENCE"),
            ("baseline", "OS_ID", "fedora", "FAIL_BOOT_EVIDENCE"),
            ("baseline", "SYSTEM_STATE", "starting", "FAIL_BOOT_EVIDENCE"),
            ("baseline", "UID_GID_ANOMALY_COUNT", "2", "FAIL_BOOT_EVIDENCE"),
            ("zypper", "ZYPPER_RESOLVED", "/usr/bin/dnf5", "FAIL_ZYPPER_IDENTITY"),
            ("zypper", "ZYPP_GPGCHECK_EFFECTIVE", "0", "FAIL_ZYPPER_SIGNING"),
            ("zypper", "ALL_ENABLED_GPGCHECK", "0", "FAIL_ZYPPER_SIGNING"),
            ("zypper", "REPO_URL_CHECK", "invalid", "FAIL_ZYPPER_SIGNING"),
            ("zypper", "PKG_SIGNER_KEY_ID", "deadbeef", "FAIL_ZYPPER_TRANSACTION"),
            ("zypper", "PKG_SIGNER_FINGERPRINT", "0" * 40, "FAIL_ZYPPER_TRANSACTION"),
            ("zypper", "RPM_SIGNER_KEY_IDS", PRIMARY_KEY_ID + ",deadbeef", "FAIL_ZYPPER_TRANSACTION"),
            ("zypper", "ZYPPER_CACHE_RPM_COUNT", "1", "FAIL_ZYPPER_TRANSACTION"),
            ("zypper", "RPMDB_SHA256_AFTER", "2" * 64, "FAIL_ZYPPER_TRANSACTION"),
            ("state_before_stop", "SYSTEM_STATE", "starting", "FAIL_BOOT_EVIDENCE"),
            ("state_after_restart", "BOOT_ID", "11111111-2222-3333-4444-555555555555", "FAIL_REBOOT_STATE"),
            ("state_after_restart", "USER_DATA_SHA256", "9" * 64, "FAIL_REBOOT_STATE"),
            ("state_after_restart", "FSTAB_VALID_FOR_EXT4", "0", "FAIL_REBOOT_STATE"),
            ("saf_restored_state", "BOOT_ID", "66666666-7777-8888-9999-000000000000", "FAIL_SAF_STATE"),
            ("saf_restored_state", "PKG_NEVRA", "tree-0:9.9-9.aarch64", "FAIL_SAF_STATE"),
            ("saf_restored_state", "USER_DATA_SHA256", "9" * 64, "FAIL_SAF_STATE"),
            ("restore_identity", "distro", "opensuse:15.6", "FAIL_SAF_EVIDENCE"),
        )
        for stage, field, value, verdict in cases:
            with self.subTest(stage=stage, field=field):
                invalid = copy.deepcopy(base)
                if stage in ("state_after_restart", "saf_restored_state") and field == "BOOT_ID":
                    invalid[stage][field] = value
                    invalid[stage]["BOOT_ID_SHA256"] = _sha(value)
                else:
                    invalid[stage][field] = value
                self.assertEqual(
                    verdict,
                    validation.grade_verdict(
                        instrument_rc=0, result=self.PASS_RESULT, lifecycle=invalid, residual_count=0, lock=lock,
                    ),
                )

        # Residual processes fail closed.
        self.assertEqual(
            "FAIL_RESIDUAL_PROCESS",
            validation.grade_verdict(
                instrument_rc=0, result=self.PASS_RESULT, lifecycle=base, residual_count=1, lock=lock,
            ),
        )

    def test_redaction_preserves_opensuse_versions_while_stripping_serials_and_ips(self) -> None:
        serial = "R58M999XYZ"
        mac = ":".join(["AA", "BB", "CC", "DD", "EE", "FF"])
        win_dir = "D:" + "\\secret"
        win_log = win_dir + "\\private.log"
        trace = (
            f"device serial={serial} ip=192.168.1.42 lo=127.0.0.1 mac={mac} "
            "zypper 1.14.101 libzypp 17.38.16 openSUSE Leap 16.1 systemd 257.13 "
            f"zypper-0:1.14.101-160000.1.1.aarch64 {win_log}"
        )
        cleaned = validation.sanitize_trace(trace, serial=serial)
        for preserved in ("1.14.101", "17.38.16", "16.1", "257.13", "zypper-0:1.14.101-160000.1.1.aarch64"):
            self.assertIn(preserved, cleaned)
        for leaked in (serial, "192.168.1.42", "127.0.0.1", mac, win_dir):
            self.assertNotIn(leaked, cleaned)
        self.assertIn("<redacted-ip>", cleaned)
        self.assertIn("<redacted-mac>", cleaned)


class _FakeAdb:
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
            return types.SimpleNamespace(returncode=0, stdout="/data/local/tmp/w0210-stage.Ab123Z\n")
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


class OpenSuseValidationOrchestrationTest(unittest.TestCase):
    PASS_RESULT: dict = {"code": -1, "result": {"w0105_status": "PASS", "w0105_stage": "complete"}, "stages": []}

    def setUp(self) -> None:
        _FakeAdb.calls = []
        _FakeAdb.digests = []
        _FakeAdb.present = None
        _FakeAdb.panel = "Awake"
        _FakeAdb.settings = {
            ("system", "screen_off_timeout"): "120000",
            ("global", "stay_on_while_plugged_in"): "0",
        }
        self._real_client = validation.previous._AdbClient
        validation.previous._AdbClient = _FakeAdb
        self.addCleanup(setattr, validation.previous, "_AdbClient", self._real_client)

    def _run_args(
        self,
        root: Path,
        *,
        device: str | None = "device-4k",
        skip_install: bool = False,
        clean_install: bool = False,
        skip_saf: bool = False,
    ) -> argparse.Namespace:
        return argparse.Namespace(
            adb="adb",
            device=device,
            device_alias=None,
            apk=root / "app.apk",
            test_apk=root / "test.apk",
            seed=root / "seed.tar.gz",
            guest_script=validation.GUEST_SCRIPT,
            out=root / "evidence",
            skip_install=skip_install,
            clean_install=clean_install,
            skip_saf=skip_saf,
        )

    def test_guest_script_rejects_crlf_and_bad_shebang(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "opensuse-guest.sh"
            script.write_bytes(b"#!/bin/sh\r\nset -eu\r\n")
            with self.assertRaises(validation.W0210Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_LF", caught.exception.code)

            script.write_bytes(b"#!/bin/bash\nset -eu\n")
            with self.assertRaises(validation.W0210Failure) as caught:
                validation.check_guest_script(script)
            self.assertEqual("GUEST_SCRIPT_SHEBANG", caught.exception.code)

    def test_staging_reuses_matching_seed_with_zero_push_and_publishes_atomically(self) -> None:
        digest = hashlib.sha256(b"seed-bytes").hexdigest()
        _FakeAdb.present = digest
        self.assertEqual(
            0.0,
            validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                Path(__file__), "files/distro-inputs/opensuse-leap-16.1-aarch64-uml-rootfs.tar.gz", digest,
            ),
        )
        self.assertNotIn("push", [call[0] for call in _FakeAdb.calls])

        _FakeAdb.calls = []
        _FakeAdb.present = None
        _FakeAdb.digests = [digest, digest]
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "opensuse-guest.sh"
            source.write_bytes(b"seed-bytes")
            elapsed = validation.upload_app_file(
                "adb", "device-4k", validation.QA_APPLICATION_ID,
                source, "files/w0210-inputs/opensuse-guest.sh", digest,
            )
            self.assertIsInstance(elapsed, float)
            self.assertIn("push", [call[0] for call in _FakeAdb.calls])

            # Corrupt transfer cleans up staging dir and never copies into app-private dir.
            _FakeAdb.calls = []
            _FakeAdb.digests = ["f" * 64]
            with self.assertRaises(validation.W0210Failure) as caught:
                validation.upload_app_file(
                    "adb", "device-4k", validation.QA_APPLICATION_ID,
                    source, "files/w0210-inputs/opensuse-guest.sh", digest,
                )
            self.assertEqual("STAGING_DIGEST", caught.exception.code)
            self.assertIn(("shell", "rmdir", "/data/local/tmp/w0210-stage.Ab123Z"), _FakeAdb.calls)

    def test_preconditions_require_physical_4k_arm64_and_w0210_qa_package(self) -> None:
        profile = {"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False}
        validation.require_physical_4k_arm64(profile)
        with self.assertRaises(validation.W0210Failure) as caught:
            validation.require_physical_4k_arm64(profile | {"host_page_size": 16384})
        self.assertEqual("HOST_PAGE_SIZE", caught.exception.code)
        with self.assertRaises(validation.W0210Failure) as caught:
            validation.require_physical_4k_arm64(profile | {"is_emulator": True})
        self.assertEqual("DEVICE_PROFILE", caught.exception.code)

        self.assertEqual("io.github.nyzeep.orchestella.qa.w0210", validation.QA_APPLICATION_ID)
        validation.require_qa_package([validation.QA_APPLICATION_ID, "io.github.nyzeep.orchestella.qa.w0209"])
        with self.assertRaises(validation.W0210Failure) as caught:
            validation.require_qa_package(["io.github.nyzeep.orchestella.qa.w0209"])
        self.assertEqual("QA_PACKAGE", caught.exception.code)

    def test_lifecycle_identity_and_markers_enforce_exact_contract(self) -> None:
        lock = _lock()
        token = "1" * 32
        receipt = {
            "run_token": token,
            "host_page_size": 4096,
            "distro_id": "opensuse",
            "distro_version": "16.1",
            "seed_size_bytes": lock["artifact"]["size_bytes"],
            "seed_sha256": lock["artifact"]["sha256"],
            "guest_script_sha256": "a" * 64,
            "skip_saf": False,
        }
        validation.require_lifecycle_identity(receipt, lock, token, guest_script_sha256="a" * 64, skip_saf=False)
        with self.assertRaises(validation.W0210Failure) as caught:
            validation.require_lifecycle_identity(
                receipt | {"distro_version": "15.6"}, lock, token, guest_script_sha256="a" * 64, skip_saf=False,
            )
        self.assertEqual("LIFECYCLE_IDENTITY", caught.exception.code)

        validation.require_lifecycle_markers(_lifecycle())
        broken = _lifecycle()
        broken["stages"].pop()
        with self.assertRaises(validation.W0210Failure) as caught:
            validation.require_lifecycle_markers(broken)
        self.assertEqual("GUEST_MARKER", caught.exception.code)

    def test_stale_object_abort_retries_with_back_refresh_on_w0210_action(self) -> None:
        stale = {"code": 0, "result": {"w0105_status": "FAIL", "w0105_error": "StaleObjectException"}}
        procs = [types.SimpleNamespace(returncode=1, stdout="INSTRUMENTATION_CODE: 0\n", stderr="") for _ in range(2)]
        pass_proc = types.SimpleNamespace(returncode=0, stdout="INSTRUMENTATION_CODE: -1\n", stderr="")
        settles: list[int] = []
        with mock.patch.object(
            validation.previous, "_run_instrument",
            side_effect=[(procs[0], stale), (procs[1], stale), (pass_proc, self.PASS_RESULT)],
        ) as instrument, mock.patch.object(validation, "_stale_settle", side_effect=settles.append):
            _, result, attempts, traces = validation.drive_lifecycle(
                _FakeAdb("device-4k"), extras={"distro": "opensuse"}, instrumentation_component="component",
            )
        self.assertEqual(3, attempts)
        self.assertEqual(self.PASS_RESULT, result)
        self.assertEqual([3, 6], settles)
        self.assertEqual(3, len(traces))
        self.assertEqual("w0210_opensuse_lifecycle", instrument.call_args.args[1])

    def test_run_refuses_missing_lock_before_touching_device(self) -> None:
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
            self.assertEqual([], _FakeAdb.calls)

    def test_run_enforces_incremental_install_reuses_seed_and_restores_panel_settings(self) -> None:
        for mode, kwargs, expect_install_call, expect_clean in (
            ("incremental", {}, True, False),
            ("clean", {"clean_install": True}, True, True),
            ("skip", {"skip_install": True}, False, False),
        ):
            with self.subTest(mode=mode):
                _FakeAdb.calls = []
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    args = self._run_args(root, **kwargs)
                    args.seed.write_bytes(b"seed-bytes")
                    args.apk.write_bytes(b"app-bytes")
                    args.test_apk.write_bytes(b"test-bytes")
                    seed_sha = hashlib.sha256(b"seed-bytes").hexdigest()
                    artifact = {
                        "file_name": "opensuse-leap-16.1-aarch64-uml-rootfs.tar.gz",
                        "size_bytes": args.seed.stat().st_size,
                        "sha256": seed_sha,
                    }
                    lock_path = root / validation.LOCK_NAME
                    lock_path.write_text(json.dumps(_lock(artifact)), encoding="utf-8")
                    guest_sha = hashlib.sha256(validation.GUEST_SCRIPT.read_bytes()).hexdigest()
                    target = types.SimpleNamespace(
                        app_package=validation.QA_APPLICATION_ID,
                        test_package=validation.QA_APPLICATION_ID + ".test",
                        instrumentation_component=validation.previous.INSTRUMENTATION_CLASS,
                    )
                    proc = types.SimpleNamespace(returncode=0, stdout="INSTRUMENTATION_CODE: -1\n", stderr="")
                    # Seed is already staged on device (0.0 s push), guest script gets pushed cleanly.
                    _FakeAdb.present = seed_sha
                    _FakeAdb.digests = [guest_sha, guest_sha]
                    with contextlib.ExitStack() as stack:
                        stack.enter_context(mock.patch.object(validation, "LOCK_PATH", lock_path))
                        stack.enter_context(mock.patch.object(validation, "list_qa_packages", return_value=[validation.QA_APPLICATION_ID]))
                        stack.enter_context(mock.patch.object(validation.qa, "resolve_qa_target", return_value=target))
                        stack.enter_context(mock.patch.object(
                            validation.qa, "verify_qa_apk_pair",
                            return_value={"app_apk": {"sha256": "a" * 64}, "test_apk": {"sha256": "b" * 64}},
                        ))
                        install_mock = stack.enter_context(mock.patch.object(
                            validation.qa, "install_qa_candidate",
                            return_value={"mode": "clean_qa_only" if expect_clean else "incremental"},
                        ))
                        stack.enter_context(mock.patch.object(validation.qa, "verify_installed_qa_candidate", return_value={"verified": True}))
                        stack.enter_context(mock.patch.object(validation.qa, "resolve_unique_device", return_value="SERIAL4K"))
                        stack.enter_context(mock.patch.object(validation.provenance, "extract_apk_builtin_payload_digests", return_value={}))
                        stack.enter_context(mock.patch.object(
                            validation.previous, "_collect_device_facts",
                            return_value={"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False},
                        ))
                        instrument = stack.enter_context(mock.patch.object(
                            validation.previous, "_run_instrument", return_value=(proc, self.PASS_RESULT),
                        ))
                        stack.enter_context(mock.patch.object(validation, "_read_lifecycle", side_effect=lambda *a: {
                            **_lifecycle(full_selinux=False),
                            "run_token": instrument.call_args.kwargs["extras"]["w0210_run_token"],
                            "distro_id": "opensuse",
                            "distro_version": "16.1",
                            "host_page_size": 4096,
                            "seed_size_bytes": artifact["size_bytes"],
                            "seed_sha256": artifact["sha256"],
                            "guest_script_sha256": guest_sha,
                            "skip_saf": False,
                        }))
                        stack.enter_context(mock.patch.object(validation.previous, "_check_residual_processes", return_value=[]))
                        with contextlib.redirect_stdout(io.StringIO()):
                            self.assertEqual(0, validation.run(args))
                        if expect_install_call:
                            install_mock.assert_called_once()
                            self.assertEqual(expect_clean, install_mock.call_args.kwargs["clean_install"])
                        else:
                            install_mock.assert_not_called()

                    summary = json.loads((args.out / "summary.json").read_text(encoding="utf-8"))
                    self.assertEqual("PASS_4K_OPENSUSE_DEGRADED_SELINUX_KERNEL_UNSUPPORTED", summary["verdict"])
                    self.assertEqual("complete", summary["stage"])
                    self.assertTrue(summary["verified"])
                    self.assertEqual(0.0, summary["staging_seconds"][f"files/distro-inputs/{artifact['file_name']}"])
                    self.assertIn(("shell", "settings", "put", "system", "screen_off_timeout", "120000"), _FakeAdb.calls)
                    self.assertIn(("shell", "svc", "power", "stayon", "false"), _FakeAdb.calls)
                    self.assertIn(("shell", "dumpsys", "deviceidle", "enable"), _FakeAdb.calls)
                    self.assertNotIn("SERIAL4K", (args.out / "summary.json").read_text(encoding="utf-8"))

        # Mutually exclusive install flags fail closed before touching device.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            args = self._run_args(root, skip_install=True, clean_install=True)
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(1, validation.run(args))
            summary = json.loads((args.out / "summary.json").read_text(encoding="utf-8"))
            self.assertEqual("FAIL_INSTALL_FLAG_CONFLICT", summary["verdict"])


if __name__ == "__main__":
    unittest.main()
