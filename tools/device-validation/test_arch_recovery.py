#!/usr/bin/env python3
"""Automated 10-scenario interruption recovery tests for Arch Linux ARM upgrades.

Executes the real shell functions in w0207_arch_guest.sh inside POSIX sh (WSL/Linux)
against isolated temporary directories without touching any Android device or live repos.
"""

import hashlib
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import run_w0207_arch_validation as validation


@unittest.skipUnless(os.name == "posix", "POSIX guest shell tests run under WSL or Linux")
class ArchRecoveryTenScenariosTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.probe_dir = self.root / "probe"
        self.cache = self.root / "cache"
        self.home = self.root / "home"
        self.etc_pacman = self.root / "etc"
        self.var_pacman = self.root / "var/lib/pacman"
        for d in (self.probe_dir, self.cache, self.home, self.etc_pacman / "pacman.d", self.var_pacman / "local"):
            d.mkdir(parents=True)
        (self.etc_pacman / "pacman.conf").write_text("[options]\nDownloadUser = alpm\n", encoding="utf-8")
        (self.etc_pacman / "pacman.d/mirrorlist").write_text(
            "Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo\n", encoding="utf-8"
        )
        (self.home / "notes.txt").write_text("keep-user-data\n", encoding="utf-8")
        self.user_digest = hashlib.sha256((self.home / "notes.txt").read_bytes()).hexdigest()
        (self.probe_dir / "before").write_text("base=1\n", encoding="utf-8")
        (self.probe_dir / "plan").write_text("tree=2.1.0-1\n", encoding="utf-8")
        (self.probe_dir / "payloads").write_text("tree-2.1.0-1-aarch64.pkg.tar.xz\n", encoding="utf-8")
        (self.probe_dir / "database-hashes").write_text("dbhash\n", encoding="utf-8")
        self.verified_pkg = self.cache / "tree-2.1.0-1-aarch64.pkg.tar.xz"
        self.verified_pkg.write_bytes(b"verified-pkg-bytes")
        self.verified_sig = self.cache / "tree-2.1.0-1-aarch64.pkg.tar.xz.sig"
        self.verified_sig.write_bytes(b"valid-sig")

        script = validation.PROBE_SCRIPT.read_text(encoding="utf-8")
        self.functions, _ = script.split("\ncheck_target\ncase ", 1)

    def sh(self, body: str, interpreter: str = "sh") -> subprocess.CompletedProcess:
        preamble = f"""
probe_dir='{self.probe_dir}'
cache='{self.cache}'
state_file='{self.probe_dir}/upgrade-state.env'
backup_dir='{self.probe_dir}/pre-upgrade-backup'
db_lock='{self.var_pacman}/db.lck'
run_token='{"a" * 32}'
mode=https
"""
        return subprocess.run(
            [interpreter, "-c", self.functions + "\n" + preamble + "\n" + body],
            cwd=self.root,
            text=True,
            capture_output=True,
            timeout=10,
        )

    def assert_user_file_intact(self):
        self.assertEqual(hashlib.sha256((self.home / "notes.txt").read_bytes()).hexdigest(), self.user_digest)

    def test_01_download_interrupt_preserves_verified_packages_and_retries_safely(self):
        res = self.sh("""
write_state DOWNLOAD download DOWNLOAD_INTERRUPTED
recover_upgrade execute
""")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("FAILURE_REASON=DOWNLOAD_INTERRUPTED", res.stdout)
        self.assertIn("RETRY_SAFE=1", res.stdout)
        self.assertIn("RECOVERY_ACTION=RETRY_DOWNLOAD", res.stdout)
        self.assertIn("SAFE_RETRY_EXECUTED=1", res.stdout)
        self.assertIn("PRESERVED_CACHE_PACKAGES=1", res.stdout)
        self.assertTrue(self.verified_pkg.is_file())
        self.assert_user_file_intact()

    def test_02_unreachable_mirror_classifies_without_http_downgrade(self):
        log = self.root / "mirror.log"
        log.write_text("error: failed retrieving file 'core.db' from ca.us.mirror.archlinuxarm.org : Could not resolve host\n")
        res = self.sh(f"""
log='{log}'
reason=$(classify_pacman_failure SYNC 1 "$log")
write_state SYNC download "$reason"
emit_recovery_summary
""")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("FAILURE_REASON=MIRROR_UNREACHABLE", res.stdout)
        self.assertIn("RETRY_SAFE=1", res.stdout)
        self.assertIn("RECOVERY_ACTION=CHECK_MIRROR_OR_TLS", res.stdout)
        # Ensure HTTPS policy rejects HTTP fallback.
        http_res = self.sh("is_allowed_https_server 'http://ca.us.mirror.archlinuxarm.org/aarch64/core' core")
        self.assertNotEqual(http_res.returncode, 0)
        # Mid-sync 404 classifies as REPOSITORY_DRIFT with REFRESH_AND_REPLAN.
        log.write_text("error: failed retrieving file 'pkg.tar.xz' : The requested URL returned error: 404\n")
        drift = self.sh(f"classify_pacman_failure DOWNLOAD 1 '{log}'")
        self.assertEqual(drift.stdout.strip(), "REPOSITORY_DRIFT")

    def test_03_truncated_download_rejected_and_part_cleaned_on_safe_retry(self):
        part = self.cache / "extra-1.0-1-aarch64.pkg.tar.xz.part"
        part.write_bytes(b"partial")
        res = self.sh("pacman-key() { return 0; }; verify_downloads", interpreter="bash")
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("FAILURE_REASON=TRUNCATED_DOWNLOAD", res.stdout)
        self.assertIn("RETRY_SAFE=1", res.stdout)
        retry = self.sh("recover_upgrade execute")
        self.assertEqual(retry.returncode, 0, retry.stderr)
        self.assertFalse(part.exists())
        self.assertTrue(self.verified_pkg.is_file())
        self.assert_user_file_intact()

    def test_04_bad_package_signature_blocks_install_and_refuses_auto_retry(self):
        res = self.sh("pacman-key() { echo 'gpg: BAD signature' >&2; return 1; }; verify_downloads", interpreter="bash")
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("FAILURE_REASON=BAD_SIGNATURE", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        self.assertIn("RECOVERY_ACTION=CHECK_MIRROR_OR_TLS", res.stdout)
        refuse = self.sh("recover_upgrade execute")
        self.assertNotEqual(refuse.returncode, 0)
        self.assertIn("refusing unsafe retry for BAD_SIGNATURE", refuse.stderr)
        self.assert_user_file_intact()

    def test_05_low_disk_space_aborts_before_download_or_install(self):
        res = self.sh("""
df() { printf 'Filesystem 1024-blocks Used Available Capacity Mounted\\n/dev/ubda 1000000 900000 100000 90%% /\\n'; }
check_free_space 524288 /
""")
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("FAILURE_REASON=LOW_DISK_SPACE", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        self.assertIn("RECOVERY_ACTION=FREE_DISK_SPACE", res.stdout)
        self.assertIn("FREE_SPACE_AVAILABLE_KIB=100000", res.stdout)
        self.assertIn("FREE_SPACE_REQUIRED_KIB=524288", res.stdout)
        self.assert_user_file_intact()

    def test_06_user_cancel_download_preserves_cache_and_marks_retry_safe(self):
        res = self.sh("""
current_stage=DOWNLOAD
phase_class=download
install_started=0
handle_signal 130
""")
        self.assertEqual(res.returncode, 130)
        self.assertIn("FAILURE_REASON=USER_CANCELLED", res.stdout)
        self.assertIn("RETRY_SAFE=1", res.stdout)
        self.assertIn("RECOVERY_ACTION=RETRY_DOWNLOAD", res.stdout)
        self.assertTrue(self.verified_pkg.is_file())
        self.assert_user_file_intact()

    def test_07_app_backgrounded_hangup_distinguishes_download_vs_install(self):
        dl = self.sh("phase_class=download; install_started=0; handle_signal 129")
        self.assertEqual(dl.returncode, 129)
        self.assertIn("FAILURE_REASON=PROCESS_KILLED", dl.stdout)
        self.assertIn("RETRY_SAFE=1", dl.stdout)
        tx = self.sh("phase_class=transaction; install_started=1; handle_signal 129")
        self.assertEqual(tx.returncode, 129)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION", tx.stdout)
        self.assertIn("RETRY_SAFE=0", tx.stdout)
        self.assertIn("RECOVERY_ACTION=RESTORE_BACKUP", tx.stdout)

    def test_08_unexpected_kill_with_db_lock_never_removes_lock(self):
        lock = self.var_pacman / "db.lck"
        lock.write_text("", encoding="utf-8")
        res = self.sh("""
write_state DOWNLOAD download PROCESS_KILLED
recover_upgrade execute
""")
        self.assertNotEqual(res.returncode, 0)
        self.assertTrue(lock.exists(), "db.lck must never be blindly deleted")
        self.assertIn("DB_LOCK_PRESENT=1", res.stdout)
        self.assertIn("FAILURE_REASON=DB_LOCK_ACTIVE", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        self.assertIn("RECOVERY_ACTION=INSPECT_LOCK_AND_PROCESS", res.stdout)
        self.assert_user_file_intact()

    def test_09_interrupted_install_transaction_never_reruns_pacman_su(self):
        lock = self.var_pacman / "db.lck"
        lock.write_text("", encoding="utf-8")
        res = self.sh("""
install_started=1
phase_class=transaction
write_state INSTALL_UPGRADE transaction INTERRUPTED_TRANSACTION
recover_upgrade execute
""")
        self.assertNotEqual(res.returncode, 0)
        self.assertTrue(lock.exists())
        self.assertIn("INSTALL_STARTED=1", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        # Even without db.lck, an interrupted install transaction MUST require backup rollback.
        lock.unlink()
        res2 = self.sh("recover_upgrade execute")
        self.assertNotEqual(res2.returncode, 0)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION", res2.stdout)
        self.assertIn("RETRY_SAFE=0", res2.stdout)
        self.assertIn("RECOVERY_ACTION=RESTORE_BACKUP", res2.stdout)

    def test_10_backup_rollback_after_recovery_failure_verifies_checksum_and_cold_backup(self):
        # Create a real backup snapshot directory matching prepare_backup_snapshot layout.
        bdir = self.probe_dir / "pre-upgrade-backup"
        bdir.mkdir()
        for name in ("pacman.conf", "mirrorlist", "before.manifest", "plan.manifest", "payloads.txt", "database-hashes"):
            src = (
                self.etc_pacman / "pacman.conf" if name == "pacman.conf"
                else self.etc_pacman / "pacman.d/mirrorlist" if name == "mirrorlist"
                else self.probe_dir / name.replace(".manifest", "").replace(".txt", "")
            )
            (bdir / name).write_bytes(src.read_bytes())
        hashes = "".join(
            f"{hashlib.sha256((bdir / n).read_bytes()).hexdigest()}  {n}\n"
            for n in ("pacman.conf", "mirrorlist", "before.manifest", "plan.manifest", "payloads.txt", "database-hashes")
        )
        (bdir / "backup.sha256").write_text(hashes, encoding="utf-8")
        # Install started -> metadata rollback refuses to claim full system rollback.
        res = self.sh("""
install_started=1
backup_ready=1
phase_class=transaction
write_state FAILED transaction INTERRUPTED_TRANSACTION
rollback_meta verify
""")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("ROLLBACK_STATUS=METADATA_ONLY_COLD_BACKUP_REQUIRED", res.stdout)
        self.assertIn("HOST_COLD_BACKUP_ROLLBACK_REQUIRED=1", res.stdout)
        # Corrupt backup manifest fails closed.
        (bdir / "pacman.conf").write_text("tampered\n", encoding="utf-8")
        bad = self.sh("install_started=1; backup_ready=1; write_state FAILED transaction INTERRUPTED_TRANSACTION; rollback_meta verify")
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn("ROLLBACK_STATUS=BACKUP_CORRUPT", bad.stdout)
        self.assertIn("HOST_COLD_BACKUP_ROLLBACK_REQUIRED=1", bad.stdout)
        # Host-side cold backup rollback check confirms exact disk digest & user marker.
        ok = validation.verify_cold_backup_rollback("f" * 64, "f" * 64, self.user_digest, self.user_digest)
        self.assertTrue(ok["rollback_verified"])
        with self.assertRaises(ValueError):
            validation.verify_cold_backup_rollback("f" * 64, "e" * 64, self.user_digest, self.user_digest)
        with self.assertRaises(ValueError):
            validation.verify_cold_backup_rollback("f" * 64, "f" * 64, self.user_digest, "0" * 64)


if __name__ == "__main__":
    unittest.main()
