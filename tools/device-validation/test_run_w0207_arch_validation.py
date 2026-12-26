import base64
import contextlib
import gzip
import hashlib
import io
import os
import re
import subprocess
import tempfile
import types
import unittest
import unittest.mock
from pathlib import Path

import run_w0207_arch_validation as validation


class _FakeAdb:
    """Records the adb calls used to stage a fixture and reports chosen digests."""

    digests: list[str] = []
    calls: list[tuple[str, ...]] = []
    present: str | None = None

    def __init__(self, serial: str, *, adb_path: str = "adb") -> None:
        self.serial = serial

    def run(self, *args: str, check: bool = True, timeout: int = 120):
        _FakeAdb.calls.append(args)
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


class ArchValidationTest(unittest.TestCase):
    def setUp(self) -> None:
        _FakeAdb.calls = []
        _FakeAdb.digests = []
        _FakeAdb.present = None
        self._real_client = validation.previous._AdbClient
        validation.previous._AdbClient = _FakeAdb
        self.addCleanup(setattr, validation.previous, "_AdbClient", self._real_client)

    def _stage(self, digest: str, expected: str) -> float:
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "sandbox-probe"
            source.write_bytes(b"probe-bytes")
            _FakeAdb.digests = [digest, digest]
            return validation.upload_app_file(
                "adb", "device-4k", "io.github.nyzeep.orchestella.qa.w0207",
                source, "files/w0207-inputs/sandbox-probe", expected,
            )

    def test_guest_script_must_be_lf_terminated(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "arch-guest.sh"
            script.write_bytes(b"#!/bin/sh\nset -eu\n")
            validation.check_guest_script(script)
            script.write_bytes(b"#!/bin/sh\r\nset -eu\r\n")
            with self.assertRaisesRegex(ValueError, "LF line endings"):
                validation.check_guest_script(script)

    def test_guest_script_fits_within_probe_fixture_cap(self) -> None:
        probe_java = (
            validation.ROOT
            / "app/src/w0105Qa/java/io/github/nyzeep/orchestella/W0105FullValidationProbe.java"
        ).read_text(encoding="utf-8")
        match = re.search(r"MAX_GUEST_FIXTURE_BYTES\s*=\s*([0-9_]+)L?", probe_java)
        self.assertIsNotNone(match, "Missing MAX_GUEST_FIXTURE_BYTES constant in W0105FullValidationProbe.java")
        cap = int(match.group(1).replace("_", ""))
        validation.check_guest_script(validation.PROBE_SCRIPT)
        script_size = validation.PROBE_SCRIPT.stat().st_size
        self.assertGreater(script_size, 0)
        self.assertLessEqual(
            script_size,
            cap,
            f"w0207_arch_guest.sh ({script_size} B) exceeds probe cap ({cap} B)",
        )

    def test_resolve_adb_refuses_legacy_windows_stub(self) -> None:
        legacy_adb = "\\".join(("C:", "Windows", "adb.exe"))
        sdk_adb = "\\".join(("C:", "Sdk", "platform-tools", "adb.exe"))
        with unittest.mock.patch.object(validation.os, "name", "nt"), \
             unittest.mock.patch.dict(validation.os.environ, {}, clear=True):
            with self.assertRaisesRegex(ValueError, "Legacy Windows adb.exe"):
                validation.resolve_adb_path(legacy_adb)
            self.assertEqual(
                sdk_adb,
                validation.resolve_adb_path(sdk_adb),
            )

    def test_staging_pushes_then_publishes_only_after_both_digests(self) -> None:
        digest = hashlib.sha256(b"probe-bytes").hexdigest()
        self.assertIsInstance(self._stage(digest, digest), float)
        commands = [call[0] for call in _FakeAdb.calls]
        self.assertIn("push", commands)
        self.assertLess(commands.index("push"), max(i for i, c in enumerate(commands) if c == "shell"))
        self.assertTrue(any("cp " in " ".join(call) for call in _FakeAdb.calls))
        self.assertTrue(any(call[:2] == ("shell", "run-as") and call[-1].endswith("probe") for call in _FakeAdb.calls))

    def test_staging_skips_the_transfer_when_the_bytes_are_already_published(self) -> None:
        digest = hashlib.sha256(b"probe-bytes").hexdigest()
        _FakeAdb.present = digest
        _FakeAdb.digests = []
        self.assertEqual(
            0.0,
            validation.upload_app_file(
                "adb", "device-4k", "io.github.nyzeep.orchestella.qa.w0207",
                Path(__file__), "files/w0207-inputs/sandbox-probe", digest,
            ),
        )
        self.assertNotIn("push", [call[0] for call in _FakeAdb.calls])

    def test_staging_never_publishes_a_corrupt_transfer(self) -> None:
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            self._stage("f" * 64, hashlib.sha256(b"probe-bytes").hexdigest())
        self.assertFalse(any("cp " in " ".join(call) for call in _FakeAdb.calls))

    def test_staging_keeps_existing_seed_even_if_wrong(self) -> None:
        _FakeAdb.present = "b" * 64
        with self.assertRaisesRegex(ValueError, "Refusing to replace"):
            self._stage("a" * 64, "a" * 64)
        self.assertEqual(len(_FakeAdb.calls), 1)

    def test_process_listing_failure_does_not_mean_idle(self) -> None:
        for rc, output in ((1, ""), (0, ""), (0, "PID NAME ARGS\n"), (0, "error\nunknown\n")):
            with self.subTest(rc=rc, output=output), self.assertRaises(ValueError):
                validation.residual_count(types.SimpleNamespace(
                    run=lambda *a, **kw: types.SimpleNamespace(returncode=rc, stdout=output)))

    def test_candidate_requires_4096_page_physical_arm64_device(self) -> None:
        profile = {"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False}
        validation.require_physical_4k_arm64(profile)
        for mismatch in (
            {"host_page_size": 16384},
            {"abi": "x86_64"},
            {"is_emulator": True},
            {"is_emulator": None},
        ):
            with self.subTest(mismatch=mismatch), self.assertRaisesRegex(ValueError, "physical 4 KB ARM64"):
                validation.require_physical_4k_arm64(profile | mismatch)

    def test_staged_rootfs_must_match_snapshot_receipt(self) -> None:
        entry = {
            "file_name": "ArchLinuxARM-aarch64-latest.tar.gz",
            "size_bytes": 3,
            "sha256": "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        }
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / entry["file_name"]
            archive.write_bytes(b"abc")
            validation.require_pinned_archive(archive, entry)
            archive.write_bytes(b"abd")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                validation.require_pinned_archive(archive, entry)
            archive.write_bytes(b"abcd")
            with self.assertRaisesRegex(ValueError, "size"):
                validation.require_pinned_archive(archive, entry)


class PackageCacheTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.pins = []
        for repo in validation.REPOS:
            (self.root / repo).mkdir()
            db = self.root / repo / (repo + ".db")
            db.write_bytes(repo.encode())
            self.pins.append(hashlib.sha256(db.read_bytes()).hexdigest())
        self.tree = self.root / "extra/tree-2.1-1-aarch64.pkg.tar.xz"
        self.tree.write_bytes(b"tree")
        (self.root / "core/test+1-1-aarch64.pkg.tar.zst").write_bytes(b"package")

    def test_windows_epoch_names_preserve_the_repository_spelling(self):
        epoch = self.root / "core/lz4-1\uf03a1.11.1-1-aarch64.pkg.tar.xz"
        epoch.write_bytes(b"epoch")
        Path(str(epoch) + ".sig").write_bytes(b"signature")
        files, info = validation.package_cache(self.root, self.pins)
        actual = "core/lz4-1:1.11.1-1-aarch64.pkg.tar.xz"
        self.assertEqual(files[actual][0], epoch)
        self.assertIn(actual + ".sig", files)
        self.assertEqual(info["package_count"], 3)
        if os.name == "posix":
            (self.root / actual).write_bytes(b"other")
            with self.assertRaisesRegex(ValueError, "Two local files"):
                validation.package_cache(self.root, self.pins)

    def test_unpinned_databases_are_never_staged(self):
        files, info = validation.package_cache(self.root, None)
        self.assertEqual(info["mode"], "packages")
        self.assertEqual(len(files), 2)
        self.assertFalse(any(name.endswith(".db") for name in files))
        self.assertEqual(validation.package_cache(None, None)[1]["mode"], "https")

    def test_offline_binds_all_databases_and_package_bytes(self):
        files, info = validation.package_cache(self.root, self.pins)
        self.assertEqual((len(files), info["mode"], info["package_count"]), (6, "offline", 2))
        db_lines = "".join(f"{pin}  /var/lib/pacman/sync/{repo}.db\n"
                           for pin, repo in zip(self.pins, validation.REPOS))
        self.assertEqual(info["sync_db_sha256"], hashlib.sha256(db_lines.encode()).hexdigest())
        if os.name == "posix":
            digest = subprocess.check_output(["sh", "-ec", "LC_ALL=C; export LC_ALL; sha256sum -- */* | sha256sum"],
                                             cwd=self.root, text=True).split()[0]
            self.assertEqual(info["sha256"], digest)
        self.tree.write_bytes(b"different")
        self.assertNotEqual(info["sha256"], validation.package_cache(self.root, self.pins)[1]["sha256"])
        (self.root / "aur/aur.db").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "aur.db SHA-256"):
            validation.package_cache(self.root, self.pins)

    def test_missing_inconsistent_or_unsafe_cache_entries(self):
        for bad in ("unrelated", "wrong.db", "extra.pkg.tar.zst.sig", "bad;name.pkg.tar.xz", "a.pkg.tar.zst.part"):
            file = self.root / "extra" / bad
            file.write_bytes(b"data")
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                validation.package_cache(self.root, self.pins)
            file.unlink()
        self.tree.unlink()
        with self.assertRaisesRegex(ValueError, "tree"):
            validation.package_cache(self.root, self.pins)
        (self.root / "core/core.db").unlink()
        with self.assertRaisesRegex(ValueError, "Missing pinned"):
            validation.package_cache(self.root, self.pins)
        with self.assertRaisesRegex(ValueError, "requires --package-cache"):
            validation.package_cache(None, self.pins)

    @unittest.skipUnless(os.name == "posix", "requires unprivileged symlinks")
    def test_symlink_not_staged(self):
        (self.root / "core/link.pkg.tar.zst").symlink_to(self.tree)
        with self.assertRaisesRegex(ValueError, "Non-regular"):
            validation.package_cache(self.root, None)

    def test_manual_w04_inputs_are_bound_to_one_new_host_and_never_grade(self):
        out = self.root / "manual"
        token = "ab" * 16
        with contextlib.redirect_stdout(io.StringIO()):
            validation.prepare_w04_console(out, self.tree, token)
        self.assertEqual(sorted(p.stem for p in out.iterdir()), ["01-upgrade", "02-reboot", "03-restore"])
        setup, reboot, restore = (p.read_text() for p in sorted(out.iterdir()))
        self.assertLess(setup.index("w0207-arch-" + token[:12]), setup.index("mkdir "))
        self.assertNotIn("mkdir -p", setup)
        encoded = re.findall(r"<<'W0207_DATA'.*?\n(.*?)\nW0207_DATA", setup, re.S)
        self.assertEqual([gzip.decompress(base64.b64decode(blob)) for blob in encoded],
                         [validation.PROBE_SCRIPT.read_bytes(), self.tree.read_bytes()])
        for command, stage in zip((setup, reboot, restore), ("packages", "seedless_reboot", "saf_seedless_restore")):
            self.assertIn(f"{token} https none {stage}", command)
            if os.name == "posix":
                subprocess.run(["sh", "-n"], input=command, text=True, check=True)


class ArchEvidenceTest(unittest.TestCase):
    """In-memory unit fixtures only. No device receipts are emitted."""
    def setUp(self):
        self.lock = validation.load_snapshot_lock()
        token = "a" * 32
        self.receipt = dict(run_token=token, qa_package="qa.w0211", guest_script_sha256="1" * 64, manual_create=False,
                            sandbox_probe_sha256="2" * 64,
                            package_cache=dict(mode="offline", sha256="3" * 64, sync_db_sha256="4" * 64))
        self.state = dict(RUN_TOKEN=token, W0207_RC="0", DOWNLOAD_USER="alpm", SIGNATURE_POLICY=validation.POLICY,
                          SUDO_PRESENT="0", PACKAGE_SIGNATURE_VERIFIED="1", SYSTEM_CONFIG_UNCHANGED="1",
                          MIRRORLIST_REFRESH="unchanged", MIRRORLIST_SHA256="9" * 64,
                          PENDING_UPGRADES="0", INSTANCE_UID="1000", SYSTEMD_VERSION="261", GUEST_KERNEL="uml",
                          PACKAGE_VERSION="2.1-1", PACMAN_VERSION="7.1", SIGNED_PLAN_COUNT="5",
                          MACHINE_ID_SHA256="5" * 64, PACKAGE_SET_SHA256="6" * 64, PLAN_SHA256="7" * 64,
                          SYNC_DB_SHA256="4" * 64, SYNC_CORE_DB_SHA256="8" * 64, TREE_SHA256="9" * 64,
                          PERSIST_SHA256=hashlib.sha256(f"orchestella w0207 arch {token}\n".encode()).hexdigest())
        snapshot = self.lock["rootfs_inspection"]
        self.packages = dict(self.state, BOOT_ID_SHA256="a" * 64, CACHE_MODE="offline", CACHE_SHA256="3" * 64,
                             UPGRADE_COUNT="4", PACMAN_DOWNLOAD_TEMP_OWNER="alpm", PACMAN_CACHE_OWNER="root",
                             UPGRADE_FINAL_STAGE="FINALIZED", INSTALL_STARTED="0",
                             INSTALL_EVER_STARTED="1", INSTALL_COMPLETED="1",
                             BACKUP_READY="1", BACKUP_KIND="config_and_metadata",
                             VERIFIED_PACKAGES="5",
                             BEFORE_MANIFEST_SHA256=snapshot["installed_package_manifest_sha256"],
                             PACMAN_BEFORE=snapshot["package_versions"]["pacman"])
        for op in ("SYNC", "DOWNLOAD", "INSTALL_UPGRADE", "INSTALL"):
            self.packages[f"PACMAN_{op}_ATTEMPTS"] = "1"
            self.packages[f"PACMAN_{op}_RC_1"] = "0"
            if op in ("DOWNLOAD", "INSTALL"):
                for field in ("CACHE_FILES", "CACHE_ROOT_OWNED", "LANDLOCK_COUNT", "SECCOMP_COUNT"):
                    self.packages[f"PACMAN_{op}_{field}"] = "5"
        self.life = dict(verified=True, run_token=token, hostname="w0207-arch-" + token[:12], qa_package="qa.w0211",
                         host_page_size=4096, snapshot_id=self.lock["snapshot_id"], seed_restored=True, manual_create=False,
                         seed_sha256=self.lock["artifact"]["sha256"], seed_size_bytes=self.lock["artifact"]["size_bytes"],
                         guest_script_sha256="1" * 64, sandbox_probe_sha256="2" * 64, first_boot="FIRST_PROVISION",
                         authenticated_bridge_pty="34 116", package_stage="VERIFIED", reboot_cred_outcome="HIT",
                         restore_cred_outcome="HIT", saf_independent_root=True, saf_transport="ANDROID_CONTENT_RESOLVER_DOWNLOADS",
                         saf_root_volume_sha256="f" * 64, rootfs_logical_bytes=100, saf_restored_logical_bytes=100,
                         restore_identity=dict(distro="arch:rolling", default_user="orchdev", kernel_profile="full-smp-arm64",
                                               volume_format="RAW_SPARSE", strategy="EXPLICIT_KNOWN(USER_MODE_KERNEL)"),
                         kernel=dict(RUN_TOKEN=token, W0207_RC="0", GUEST_PAGE_SIZE="16384", LANDLOCK_ABI="3", LANDLOCK_ALLOW="1",
                                     LANDLOCK_DENY_ERRNO="13", SECCOMP_MODE="2", SECCOMP_DENY_ERRNO="1"),
                         packages=self.packages, seedless_reboot=dict(self.state, BOOT_ID_SHA256="b" * 64),
                         saf_seedless_restore=dict(self.state, BOOT_ID_SHA256="c" * 64))
        for stop in ("upgrade_stop", "reboot_stop", "saf_stop"):
            self.life.update({stop: "CONFIRMED", stop + "_forced": False, stop + "_exit_code": 0})
        self.receipt["lifecycle"] = self.life

    def reject_changes(self, block, **changes):
        for key, value in changes.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                validation.require_lifecycle(self.receipt | {"lifecycle": self.life | {
                    block: self.life[block] | {key: value}}}, self.lock)

    def test_full_contract_and_fail_closed_summary(self):
        validation.require_lifecycle(self.receipt, self.lock)
        for key, value in (("run_token", "b" * 32), ("verified", "true"), ("manual_create", True), ("seed_sha256", "1" * 64),
                           ("package_stage", "DEGRADED"), ("package_stage_error", "timeout"), ("seed_restored", False),
                           ("reboot_cred_outcome", "FIRST_PROVISION"), ("saf_independent_root", False),
                           ("saf_restored_logical_bytes", 101), ("saf_stop_forced", True), ("upgrade_stop_exit_code", 137),
                           ("guest_script_sha256", "f" * 64), ("seedless_reboot", None), ("saf_seedless_restore", {})):
            with self.subTest(key=key), self.assertRaises(ValueError):
                validation.require_lifecycle(self.receipt | {"lifecycle": self.life | {key: value}}, self.lock)

    def test_signed_comment_refresh_requires_one_known_file_and_stable_configuration(self):
        for stage in ("packages", "seedless_reboot", "saf_seedless_restore"):
            self.life[stage].update(SYSTEM_CONFIG_UNCHANGED="0", MIRRORLIST_REFRESH="signed_comments",
                                    MIRRORLIST_SHA256="f6b8e8a22e6cb5008fe86455c3ae24b2965f210162819dfc663dcf42c5433344")
        validation.require_lifecycle(self.receipt, self.lock)
        self.reject_changes("seedless_reboot", MIRRORLIST_SHA256="f" * 64, MIRRORLIST_REFRESH="unchanged")
        for stage in ("packages", "seedless_reboot", "saf_seedless_restore"):
            self.life[stage]["MIRRORLIST_SHA256"] = "f" * 64
        with self.assertRaises(ValueError):
            validation.require_lifecycle(self.receipt, self.lock)

    def test_online_and_offline_verdicts_are_distinct(self):
        self.assertEqual(validation.expected_verdict_for_mode("https"), "PASS_4K_ARCH_ONLINE")
        self.assertEqual(validation.expected_verdict_for_mode("packages"), "PASS_4K_ARCH_HYBRID_CACHE")
        self.assertEqual(validation.expected_verdict_for_mode("offline"), "PASS_4K_ARCH_OFFLINE_CACHE")
        with self.assertRaises(ValueError):
            validation.expected_verdict_for_mode("http")
        # Online mode must not accept a local package cache digest.
        online_receipt = self.receipt | {"package_cache": {"mode": "https", "sha256": "3" * 64}}
        online_life = self.life | {"packages": self.packages | {"CACHE_MODE": "https", "CACHE_SHA256": "3" * 64}}
        with self.assertRaises(ValueError):
            validation.require_lifecycle(online_receipt | {"lifecycle": online_life}, self.lock)
        # Offline mode must not accept signed_comments_online.
        self.life["packages"]["MIRRORLIST_REFRESH"] = "signed_comments_online"
        with self.assertRaises(ValueError):
            validation.require_lifecycle(self.receipt, self.lock)
        self.life["packages"]["MIRRORLIST_REFRESH"] = "unchanged"
        # Clean online mode accepts signed_comments_online with sha256="none".
        online_receipt = self.receipt | {"package_cache": {"mode": "https", "sha256": "none"}}
        online_life = self.life | {
            "packages": self.packages | {
                "CACHE_MODE": "https", "CACHE_SHA256": "none",
                "SYSTEM_CONFIG_UNCHANGED": "0", "MIRRORLIST_REFRESH": "signed_comments_online",
            },
            "seedless_reboot": self.life["seedless_reboot"] | {
                "SYSTEM_CONFIG_UNCHANGED": "0", "MIRRORLIST_REFRESH": "signed_comments_online",
            },
            "saf_seedless_restore": self.life["saf_seedless_restore"] | {
                "SYSTEM_CONFIG_UNCHANGED": "0", "MIRRORLIST_REFRESH": "signed_comments_online",
            },
        }
        validation.require_lifecycle(online_receipt | {"lifecycle": online_life}, self.lock)

    def test_no_partial_upgrade_sandbox_bypass_or_unbound_cache(self):
        self.reject_changes("kernel", LANDLOCK_ABI="0", SECCOMP_DENY_ERRNO="0", W0207_RC="1")
        self.reject_changes("packages", UPGRADE_COUNT="0", SIGNED_PLAN_COUNT="3", PACMAN_INSTALL_UPGRADE_ATTEMPTS="2",
                            PACMAN_INSTALL_UPGRADE_RC_1="124", PACMAN_DOWNLOAD_SECCOMP_COUNT="0",
                            PACMAN_DOWNLOAD_CACHE_ROOT_OWNED="4", PACMAN_INSTALL_LANDLOCK_COUNT=None,
                            PACMAN_INSTALL_CACHE_ROOT_OWNED=None, PACMAN_DOWNLOAD_TEMP_OWNER="root",
                            PACMAN_CACHE_OWNER="alpm", UPGRADE_FINAL_STAGE="DOWNLOAD", INSTALL_STARTED="1",
                            INSTALL_COMPLETED="0", BACKUP_READY="0", BACKUP_KIND="none", VERIFIED_PACKAGES="4",
                            CACHE_SHA256="0" * 64, SYNC_DB_SHA256="f" * 64, BEFORE_MANIFEST_SHA256=None,
                            SIGNATURE_POLICY="Optional", PACKAGE_SIGNATURE_VERIFIED=True, PENDING_UPGRADES="1")

    def test_both_readbacks_require_distinct_boot_and_identical_upgraded_system(self):
        for stage in ("seedless_reboot", "saf_seedless_restore"):
            self.reject_changes(stage, PACKAGE_SET_SHA256="0" * 64, PACKAGE_VERSION="absent", BOOT_ID_SHA256="a" * 64,
                                PERSIST_SHA256=None, TREE_SHA256=None, PACKAGE_SIGNATURE_VERIFIED="0",
                                SYSTEM_CONFIG_UNCHANGED="0", INSTANCE_UID="0", SYNC_DB_SHA256="b" * 64)
        self.reject_changes("saf_seedless_restore", BOOT_ID_SHA256="b" * 64, W0207_RC="124")


@unittest.skipUnless(os.name == "posix", "POSIX guest shell tests run under WSL or Linux")
class ArchShellTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        script = validation.PROBE_SCRIPT.read_text()
        self.functions, entry = script.split("\ncheck_target\ncase ", 1)
        self.assertIn("seedless_reboot|saf_seedless_restore", entry)
        self.assertIn(validation.load_snapshot_lock()["rootfs_inspection"]["installed_package_manifest_sha256"], script)

    def shell(self, command, interpreter="sh"):
        return subprocess.run([interpreter, "-c", self.functions + "\nprobe_dir=$PWD\n" + command], cwd=self.root,
                              text=True, capture_output=True, timeout=5)

    def test_mirror_change_does_not_accept_other_comments_or_active_servers(self):
        (self.root / "old").write_text("Server = https://example.invalid\n")
        (self.root / "plan").write_text("pacman-mirrorlist=20261124-2\n")
        for new, ok in (("Server = https://example.invalid\n", True),
                        ("Server = https://other.invalid\n", False),
                        ("# unrecognized\nServer = https://example.invalid\n", False)):
            (self.root / "new").write_text(new)
            result = self.shell("check_mirrorlist old new")
            self.assertEqual(ok, result.returncode == 0, result.stderr)

    def test_policy_checks_global_and_per_repo_settings(self):
        # Bash allows a shell function with the same hyphenated name as the real pacman-conf.
        query = """
id() { echo 970; }
pacman-conf() {
    shift 2
    case "$*" in
        '') echo "$option" ;;
        DownloadUser) echo alpm ;;
        SigLevel) echo 'PackageRequired PackageTrustedOnly DatabaseOptional DatabaseTrustedOnly' ;;
        --repo-list) printf '%s\\n' core extra alarm aur ;;
        '--repo extra SigLevel') echo "$override" ;;
        '--repo '*' Server') printf '%s\\n' "${server:-https://ca.us.mirror.archlinuxarm.org/aarch64/core}" ;;
    esac
}
"""
        for option, override, ok in (("", "", True), ("DisableSandboxSyscalls", "", False),
                                     ("IgnorePkg = linux", "", False), ("XferCommand = custom", "", False),
                                     ("", "PackageOptional", False)):
            result = self.shell(query + f"mode=https; config=/tmp/test.conf; option='{option}'; override='{override}'; check_policy /etc/pacman.conf", "bash")
            self.assertEqual(ok, result.returncode == 0, result.stderr)
        # Verify vetted HTTPS allowlist vs HTTP / broken-TLS mirror.archlinuxarm.org.
        for server, ok in (
            ("https://mirrors.ustc.edu.cn/archlinuxarm/aarch64/core", True),
            ("https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/aarch64/core", True),
            ("https://mirrors.bfsu.edu.cn/archlinuxarm/aarch64/core", True),
            ("https://ca.us.mirror.archlinuxarm.org/aarch64/core", True),
            ("https://fl.us.mirror.archlinuxarm.org/aarch64/core", True),
            ("https://de3.mirror.archlinuxarm.org/aarch64/core", True),
            ("http://mirror.archlinuxarm.org/aarch64/core", False),
            ("https://mirror.archlinuxarm.org/aarch64/core", False),
            ("file:///run/w0207-cache/core", False),
        ):
            repo_query = query.replace("https://ca.us.mirror.archlinuxarm.org/aarch64/core", server)
            repo_query = repo_query.replace("--repo '*' Server", "--repo core Server")
            # Emit matching repo path for every repo in the loop.
            dyn_query = """
id() { echo 970; }
pacman-conf() {
    shift 2
    case "$*" in
        '') echo "" ;;
        DownloadUser) echo alpm ;;
        SigLevel) echo 'PackageRequired PackageTrustedOnly DatabaseOptional DatabaseTrustedOnly' ;;
        --repo-list) printf '%s\\n' core extra alarm aur ;;
        '--repo '*' SigLevel') echo "" ;;
        '--repo '*' Server') r="$2"; printf '%s/%s\\n' "$base_url" "$r" ;;
    esac
}
"""
            base = server.rsplit("/", 1)[0]
            result = self.shell(dyn_query + f"mode=https; config=/tmp/test.conf; base_url='{base}'; check_policy /tmp/test.conf", "bash")
            self.assertEqual(ok, result.returncode == 0, f"{server}: {result.stderr}")

    def test_repeat_or_unrelated_guest_cannot_start_upgrade(self):
        wrong_target = self.shell('uname() { echo other; }; run_token=' + 'a' * 32 + '; check_target')
        self.assertNotEqual(wrong_target.returncode, 0)
        self.assertIn("not the new QA instance", wrong_target.stderr)
        (self.root / "transaction").mkdir()
        repeated = self.shell('check_systemd() { :; }; check_policy() { :; }; persist=$PWD/test; upgrade_and_install')
        self.assertNotEqual(repeated.returncode, 0)
        self.assertIn("refusing to reuse", repeated.stderr)

    def test_offline_cache_must_be_a_read_only_verified_mount(self):
        for options, error in (("rw,nodev", "cache is writable"), ("ro,nodev", "cache digest mismatch")):
            (self.root / "core").mkdir(exist_ok=True)
            (self.root / "core/core.db").write_bytes(b"modified")
            result = self.shell('mirror=$PWD; mode=offline; cache_digest=wrong; umount() { :; }\n'
                                'findmnt() { case "$*" in *FSTYPE*) echo hostfs ;; *) echo ' + options + ' ;; esac; }\n'
                                'prepare_source')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn(error, result.stderr)

    def test_stale_download_cannot_be_used_as_temporary_owner_evidence(self):
        (self.root / "download-prior").mkdir()
        result = self.shell('cache=$PWD; run_pacman DOWNLOAD 1 12 -Suw')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("stale pacman download directory", result.stderr)
        self.assertNotIn("PACMAN_DOWNLOAD_TEMP_OWNER=", result.stdout)
        self.assertTrue((self.root / "download-prior").is_dir())

    def test_retries_only_transient_downloads(self):
        for stage, code, message, retry in (
            ("DOWNLOAD", 124, "", True), ("SYNC", 1, "connection reset", True),
            ("INSTALL_UPGRADE", 124, "timed out", False), ("INSTALL", 1, "failed to connect", False),
            ("DOWNLOAD", 1, "timed out\ninvalid or corrupted package", False),
            ("DOWNLOAD", 124, "certificate error", False), ("DOWNLOAD", 1, "bad signature", False),
            ("DOWNLOAD", 1, "no space left", False), ("DOWNLOAD", 1, "unknown failure", False),
        ):
            with self.subTest(stage=stage, message=message):
                (self.root / "failure").write_text(message)
                result = self.shell(f"log=failure; retryable_download {stage} {code}")
                self.assertEqual(retry, result.returncode == 0, result.stderr)

    def test_actual_transaction_must_match_every_planned_version(self):
        (self.root / "before").write_text("base=1\nlib=1\n")
        (self.root / "plan").write_text("new=1\nbase=2\n")
        for after, ok in (("base=2\nlib=1\nnew=1\n", True), ("base=2\nlib=1\n", False),
                          ("base=2\nlib=2\nnew=1\n", False), ("base=3\nlib=1\nnew=1\n", False)):
            (self.root / "after").write_text(after)
            result = self.shell("verify_plan")
            self.assertEqual(ok, result.returncode == 0, result.stderr)

    def test_signed_tree_cannot_mask_unsigned_upgrade(self):
        (self.root / "plan").write_text("base=2\n")
        for base, tree in (("Signature", "Signature"), ("SHA-256", "Signature"), ("Signature", "None")):
            (self.root / "query").write_text(f"Name  : base\nVersion : 2\nValidated By : {base}\n\n"
                                             f"Name  : tree\nVersion : 1\nValidated By : {tree}\n")
            result = self.shell('pacman() { if [ "$1" = -Qi ]; then cat query; else echo "tree 1"; fi; }\n'
                                'verify_signatures')
            self.assertEqual(base == tree == "Signature", result.returncode == 0, result.stderr)

    def test_verify_positive_cache_reuse_and_restored_boot_validators(self):
        good = {
            "DOWNLOAD_REUSED_CACHED_PACKAGES": "3",
            "DOWNLOAD_REUSED_BYTES": "12288",
            "DOWNLOAD_ADDED_PACKAGES": "97",
            "DOWNLOAD_ADDED_BYTES": "400000",
            "PLANNED_PACKAGE_COUNT": "100",
            "VERIFIED_PACKAGES": "100",
        }
        res = validation.verify_positive_cache_reuse(good)
        self.assertTrue(res["positive_reuse_verified"])
        for bad in (
            dict(good, DOWNLOAD_REUSED_CACHED_PACKAGES="0", DOWNLOAD_ADDED_PACKAGES="100"),
            dict(good, DOWNLOAD_REUSED_BYTES="0"),
            dict(good, DOWNLOAD_ADDED_PACKAGES="0", DOWNLOAD_REUSED_CACHED_PACKAGES="100"),
            dict(good, PLANNED_PACKAGE_COUNT="99"),
            dict(good, VERIFIED_PACKAGES="99"),
            dict(good, DOWNLOAD_UNCONFIRMED_PACKAGES="1", DOWNLOAD_ADDED_PACKAGES="96"),
            dict(good, DOWNLOAD_REPLACED_PACKAGES="98"),
        ):
            with self.assertRaises(ValueError):
                validation.verify_positive_cache_reuse(bad)
        self.assertFalse(res["byte_range_resume_verified"])
        self.assertTrue(res["overlaps"]["replaced_subset_of_added"])

        mixed = validation.classify_transfer_breakdown({
            "PLANNED_PACKAGE_COUNT": "10",
            "DOWNLOAD_REUSED_CACHED_PACKAGES": "2",
            "DOWNLOAD_REUSED_BYTES": "4096",
            "DOWNLOAD_ADDED_PACKAGES": "5",
            "DOWNLOAD_ADDED_NEW_PACKAGES": "3",
            "DOWNLOAD_ADDED_BYTES": "10240",
            "DOWNLOAD_REPLACED_PACKAGES": "2",
            "DOWNLOAD_SIGNATURE_ONLY": "1",
            "DOWNLOAD_UNCONFIRMED_PACKAGES": "2",
            "UNRELATED_CACHE_PACKAGES": "4",
        })
        self.assertTrue(mixed["accounting_balanced"])
        self.assertTrue(mixed["whole_package_reuse_verified"])
        self.assertFalse(mixed["byte_range_resume_verified"])
        self.assertEqual(mixed["unconfirmed_packages"], 2)
        self.assertEqual(mixed["added_new_packages"], 3)
        self.assertEqual(mixed["replaced_packages"], 2)
        self.assertTrue(mixed["overlaps"]["added_includes_replaced"])

        boot_ev = {
            "RESTORE_INSTANCE_ALIAS": "arch-copy-1",
            "RESTORE_BOOT_ID_SHA256": "a" * 64,
            "RESTORE_OPERATION_ID": "11" * 16,
            "RESTORE_DB_LOCK_PRESENT": "0",
            "RESTORE_PACMAN_DK": "OK",
            "RESTORE_SVC_MULTI_USER": "ACTIVE",
            "RESTORE_SVC_AGENT": "ACTIVE",
            "RESTORE_PKG_SET_SHA256": "b" * 64,
            "RESTORE_USER_RW_CHECK": "PASS",
            "RESTORE_USER_RW_SHA256": "c" * 64,
            "RESTORE_VERIFY_EXIT": "0",
        }
        checked = validation.verify_restored_boot_evidence(
            boot_ev,
            expected_alias="arch-copy-1",
            expected_pkg_sha256="b" * 64,
            prior_boot_id_sha256="9" * 64,
            expected_operation_id="11" * 16,
        )
        self.assertTrue(checked["restored_boot_verified"])
        for bad in (
            dict(boot_ev, RESTORE_BOOT_ID_SHA256="9" * 64),
            dict(boot_ev, RESTORE_OPERATION_ID="22" * 16),
            dict(boot_ev, RESTORE_DB_LOCK_PRESENT="1"),
            dict(boot_ev, RESTORE_PACMAN_DK="FAIL"),
            dict(boot_ev, RESTORE_USER_RW_CHECK="FAIL"),
            dict(boot_ev, RESTORE_VERIFY_EXIT="1"),
        ):
            with self.assertRaises(ValueError):
                validation.verify_restored_boot_evidence(
                    bad,
                    expected_alias="arch-copy-1",
                    expected_pkg_sha256="b" * 64,
                    prior_boot_id_sha256="9" * 64,
                    expected_operation_id="11" * 16,
                )


if __name__ == "__main__":
    unittest.main()
