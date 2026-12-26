#!/usr/bin/env python3
"""Automated regression tests for the Arch Linux ARM recovery state machine.

Executes the real shell functions in w0207_arch_guest.sh inside POSIX sh / bash
(WSL/Linux) against isolated temporary directories without touching any Android
device or live repos.

NOTE: The recovery entry tested here is the QA guest shell layer only
(RECOVERY_LAYER=qa_guest_shell). It is not wired into the product UI.
"""

import hashlib
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

import run_w0207_arch_validation as validation


PINNED_BEFORE = hashlib.sha256(b"base=1\n").hexdigest()


@unittest.skipUnless(os.name == "posix", "POSIX guest shell tests run under WSL or Linux")
class ArchRecoveryScenariosTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.probe_dir = self.root / "probe"
        self.cache = self.root / "cache"
        self.home = self.root / "home"
        self.etc_pacman = self.root / "etc"
        self.var_pacman = self.root / "var/lib/pacman"
        self.bin_dir = self.root / "bin"
        self.tx_dir = self.probe_dir / "transaction"
        self.persist = self.home / "w0207-persist.txt"
        self.op_id = "11" * 16
        for d in (
            self.probe_dir, self.tx_dir, self.cache, self.home,
            self.etc_pacman / "pacman.d", self.var_pacman / "local",
            self.var_pacman / "sync", self.bin_dir,
        ):
            d.mkdir(parents=True)
        (self.tx_dir / "op.id").write_text(f"{self.op_id}\n", encoding="utf-8")
        os.chmod(self.tx_dir / "op.id", 0o600)
        (self.etc_pacman / "pacman.conf").write_text("[options]\nDownloadUser = alpm\n", encoding="utf-8")
        (self.etc_pacman / "pacman.d/mirrorlist").write_text(
            "Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo\n", encoding="utf-8"
        )
        (self.probe_dir / "original-mirrors").write_bytes((self.etc_pacman / "pacman.d/mirrorlist").read_bytes())
        conf_hash = hashlib.sha256((self.etc_pacman / "pacman.conf").read_bytes()).hexdigest()
        (self.probe_dir / "system-config").write_text(f"{conf_hash}  {self.etc_pacman / 'pacman.conf'}\n", encoding="utf-8")
        (self.home / "notes.txt").write_text("keep-user-data\n", encoding="utf-8")
        self.user_digest = hashlib.sha256((self.home / "notes.txt").read_bytes()).hexdigest()
        (self.probe_dir / "before").write_text("base=1\n", encoding="utf-8")
        (self.probe_dir / "plan").write_text("base=2\n", encoding="utf-8")
        (self.probe_dir / "payloads").write_text("tree-2.1.0-1-aarch64.pkg.tar.xz\n", encoding="utf-8")
        for repo in ("core", "extra", "alarm", "aur"):
            (self.var_pacman / "sync" / f"{repo}.db").write_text(f"{repo}-v1\n", encoding="utf-8")
        self.db_hashes_text = "".join(
            f"{hashlib.sha256((self.var_pacman / 'sync' / f'{repo}.db').read_bytes()).hexdigest()}  "
            f"/var/lib/pacman/sync/{repo}.db\n"
            for repo in ("core", "extra", "alarm", "aur")
        )
        (self.probe_dir / "database-hashes").write_text(self.db_hashes_text, encoding="utf-8")
        self.sync_db_sha = hashlib.sha256(self.db_hashes_text.encode("utf-8")).hexdigest()
        self.plan_sha = hashlib.sha256((self.probe_dir / "plan").read_bytes()).hexdigest()
        self.verified_pkg = self.cache / "tree-2.1.0-1-aarch64.pkg.tar.xz"
        self.verified_pkg.write_bytes(b"verified-pkg-bytes")
        self.verified_sig = self.cache / "tree-2.1.0-1-aarch64.pkg.tar.xz.sig"
        self.verified_sig.write_bytes(b"valid-sig")

        script = validation.PROBE_SCRIPT.read_text(encoding="utf-8")
        self.functions, _ = script.split("\ncheck_target\ncase ", 1)

    def sh(self, body: str, interpreter: str = "sh", *, before_manifest: str | None = None) -> subprocess.CompletedProcess:
        before_pin = before_manifest if before_manifest is not None else PINNED_BEFORE
        preamble = f"""
probe_dir='{self.probe_dir}'
config='{self.probe_dir}/pacman.conf'
cache='{self.cache}'
system_pacman_conf='{self.etc_pacman / "pacman.conf"}'
system_mirrorlist='{self.etc_pacman / "pacman.d/mirrorlist"}'
state_file='{self.probe_dir}/upgrade-state.env'
backup_dir='{self.probe_dir}/pre-upgrade-backup'
db_lock='{self.var_pacman}/db.lck'
sync_dir='{self.var_pacman}/sync'
persist='{self.persist}'
instance_user=orchdev
run_token='{"a" * 32}'
operation_id='{self.op_id}'
mode=https
cache_digest=none
pinned_before_manifest='{before_pin}'
current_installed_manifest_sha256() {{ echo '{PINNED_BEFORE}'; }}
sync_db_sha256='{self.sync_db_sha}'
plan_sha256='{self.plan_sha}'
"""
        return subprocess.run(
            [interpreter, "-c", self.functions + "\n" + preamble + "\n" + body],
            cwd=self.root,
            text=True,
            capture_output=True,
            timeout=15,
        )

    def _create_backup_snapshot(self):
        bdir = self.probe_dir / "pre-upgrade-backup"
        bdir.mkdir(exist_ok=True)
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
        return bdir

    def _read_state(self) -> dict[str, str]:
        data = {}
        for line in (self.probe_dir / "upgrade-state.env").read_text(encoding="utf-8").splitlines():
            k, v = line.split("=", 1)
            data[k] = v
        return data

    def _full_resume_stubs(self, *, download_drift: bool = False, bad_sig: bool = False,
                           low_disk: bool = False, fail_install: bool = False,
                           require_resync_file: Path | None = None,
                           sync_db_override: str | None = None) -> str:
        before_bytes_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        marker = str(self.probe_dir / "resync-called") if require_resync_file is None else str(require_resync_file)
        sync_dir = self.var_pacman / "sync"
        cache_dir = self.cache
        probe_dir = self.probe_dir
        drift_stmt = f"echo drifted > '{sync_dir}/core.db'" if download_drift else ":"
        sig_rc = "1" if bad_sig else "0"
        install_rc = "1" if fail_install else "0"
        df_avail = "100000" if low_disk else "9000000"
        return f"""
before_hash='{before_bytes_hash}'
check_systemd() {{ :; }}
check_policy() {{ :; }}
active_pacman_pid() {{ :; }}
sync_digest() {{
    {'printf "%s\\n" "' + sync_db_override + '"' if sync_db_override else f"{{ for r in core extra alarm aur; do printf '%s  /var/lib/pacman/sync/%s.db\\n' \"$(sha256sum '{sync_dir}/'$r.db | cut -d' ' -f1)\" \"$r\"; done; }} > '{probe_dir}/database-hashes'; digest '{probe_dir}/database-hashes'"}
}}
df() {{ printf 'Filesystem 1024-blocks Used Available Capacity Mounted\\n/dev/ubda 10000000 1000000 {df_avail} 10%% /\\n'; }}
findmnt() {{ :; }}
manifest() {{
    if [ "${{install_started:-0}}" = 1 ] && [ -f '{probe_dir}/after' ]; then
        if [ "$1" != '{probe_dir}/after' ]; then cp '{probe_dir}/after' "$1"; fi
    else
        cp '{probe_dir}/before' "$1"
    fi
}}
plan_upgrade() {{ printf 'base=2\\n' > "$1"; }}
planned_download_kib() {{ echo 1024; }}
prepare_source() {{ : > "$config"; }}
prepare_backup_snapshot() {{
    mkdir -p "$backup_dir"
    cp "$system_pacman_conf" "$backup_dir/pacman.conf"
    cp "$system_mirrorlist" "$backup_dir/mirrorlist"
    cp "$probe_dir/before" "$backup_dir/before.manifest"
    cp "$probe_dir/plan" "$backup_dir/plan.manifest"
    cp "$probe_dir/payloads" "$backup_dir/payloads.txt"
    cp "$probe_dir/database-hashes" "$backup_dir/database-hashes"
    (cd "$backup_dir" && sha256sum pacman.conf mirrorlist before.manifest plan.manifest payloads.txt database-hashes > backup.sha256)
    backup_ready=1
    backup_kind=config_and_metadata
    echo BACKUP_READY=1
    echo BACKUP_KIND=config_and_metadata
}}
pacman-key() {{ return {sig_rc}; }}
pacman() {{
    case "$*" in
        *-Syy*)
            echo 1 >> '{marker}'
            return 0
            ;;
        *-Sup*)
            printf 'tree-2.1.0-1-aarch64.pkg.tar.xz\\n'
            return 0
            ;;
        *-Suw*)
            mkdir -p '{cache_dir}/download-new'
            chown_stub=1
            {drift_stmt}
            echo 'debug: filesystem access has been restricted to /, Landlock ABI is 10'
            echo 'debug: successfully restricted 12 syscalls via seccomp'
            echo 'downloading tree-2.1.0-1-aarch64.pkg.tar.xz...'
            return 0
            ;;
        *-Su*)
            return {install_rc}
            ;;
        *-S\\ tree*)
            echo 'debug: filesystem access has been restricted to /, Landlock ABI is 10'
            echo 'debug: successfully restricted 12 syscalls via seccomp'
            return 0
            ;;
        *) return 0 ;;
    esac
}}
run_pacman() {{
    name=$1
    shift 3
    case "$name" in
        SYNC)
            echo 1 >> '{marker}'
            echo PACMAN_SYNC_ATTEMPTS=1
            echo PACMAN_SYNC_RC_1=0
            ;;
        DOWNLOAD)
            {drift_stmt}
            echo PACMAN_DOWNLOAD_ATTEMPTS=1
            echo PACMAN_DOWNLOAD_RC_1=0
            echo PACMAN_DOWNLOAD_TEMP_OWNER=alpm
            echo PACMAN_DOWNLOAD_LANDLOCK_COUNT=1
            echo PACMAN_DOWNLOAD_SECCOMP_COUNT=1
            echo PACMAN_DOWNLOAD_CACHE_FILES=1
            echo PACMAN_DOWNLOAD_CACHE_ROOT_OWNED=1
            ;;
        INSTALL_UPGRADE)
            if [ '{install_rc}' != 0 ]; then
                fail_with INTERRUPTED_TRANSACTION 'simulated install fault' 1
            fi
            printf 'base=2\\n' > '{probe_dir}/after'
            echo PACMAN_INSTALL_UPGRADE_ATTEMPTS=1
            echo PACMAN_INSTALL_UPGRADE_RC_1=0
            ;;
        INSTALL)
            echo PACMAN_INSTALL_ATTEMPTS=1
            echo PACMAN_INSTALL_RC_1=0
            echo PACMAN_INSTALL_LANDLOCK_COUNT=1
            echo PACMAN_INSTALL_SECCOMP_COUNT=1
            echo PACMAN_INSTALL_CACHE_FILES=1
            echo PACMAN_INSTALL_CACHE_ROOT_OWNED=1
            ;;
    esac
}}
grep_orig=$(command -v grep)
grep() {{
    if [ "$1" = -Fc ] && [ "$2" = '[ALPM] upgraded ' ]; then
        if [ -f '{probe_dir}/after' ]; then echo 2; else echo 1; fi
        return 0
    fi
    "$grep_orig" "$@"
}}
install() {{ cp "$7" "$8"; }}
id() {{ echo 1000; }}
stat() {{
    if [ "$1" = -c ] && [ "$2" = %U ]; then echo root; return 0; fi
    command stat "$@"
}}
state() {{ echo STATE_CHECK_OK=1; }}
record_boot() {{ echo BOOT_ID_SHA256={'b' * 64}; }}
"""

    def assert_user_file_intact(self):
        self.assertEqual(hashlib.sha256((self.home / "notes.txt").read_bytes()).hexdigest(), self.user_digest)

    def test_01_download_interrupt_resumes_through_verify_install_and_finalize(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        resync_flag = self.probe_dir / "resync-called"
        # Persist interrupted pre-install state in one process, then resume in a fresh process.
        save = self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before_hash,
        )
        self.assertEqual(save.returncode, 0, save.stderr)
        stubs = self._full_resume_stubs(require_resync_file=resync_flag)
        res = self.sh(stubs + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertEqual(res.returncode, 0, res.stdout + "\n" + res.stderr)
        self.assertIn("RESUMED_FROM_FAILURE=DOWNLOAD_INTERRUPTED", res.stdout)
        self.assertIn("RETRY_RESUMED=1", res.stdout)
        self.assertIn("CLEANUP_ONLY=0", res.stdout)
        self.assertIn("SAFE_RETRY_EXECUTED=1", res.stdout)
        self.assertIn("VERIFIED_PACKAGES=1", res.stdout)
        self.assertIn("UPGRADE_FINAL_STAGE=FINALIZED", res.stdout)
        self.assertIn("INSTALL_STARTED=0", res.stdout)
        self.assertIn("INSTALL_COMPLETED=1", res.stdout)
        self.assertIn("INSTALL_EVER_STARTED=1", res.stdout)
        self.assertIn("BACKUP_KIND=config_and_metadata", res.stdout)
        self.assertIn("RECOVERY_LAYER=qa_guest_shell", res.stdout)
        self.assertIn("ORC_W0207_PACKAGES_OK", res.stdout)
        self.assertFalse(resync_flag.exists(), "Should reuse unchanged sync DB and plan when resuming download interrupt")
        state = self._read_state()
        self.assertEqual(state["STAGE"], "FINALIZED")
        self.assertEqual(state["INSTALL_STARTED"], "0")
        self.assertEqual(state["INSTALL_COMPLETED"], "1")
        self.assertEqual(state["INSTALL_EVER_STARTED"], "1")
        self.assertEqual(state["RETRY_SAFE"], "0")
        self.assertEqual(state["OPERATION_ID"], self.op_id)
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
        http_res = self.sh("is_allowed_https_server 'http://ca.us.mirror.archlinuxarm.org/aarch64/core' core")
        self.assertNotEqual(http_res.returncode, 0)
        log.write_text("error: failed retrieving file 'pkg.tar.xz' : The requested URL returned error: 404\n")
        drift = self.sh(f"classify_pacman_failure DOWNLOAD 1 '{log}'")
        self.assertEqual(drift.stdout.strip(), "REPOSITORY_DRIFT")

    def _timeout_download(self, fault=":"):
        return self.sh("""
write_active_pid_marker
write_state DOWNLOAD download NONE
timeout() {
    echo "error: failed retrieving file 'firmware.sig' : SSL connection timeout"
    return 1
}
""" + fault + "\nrun_pacman DOWNLOAD 1 3 -Suw\n")

    def test_lost_rename_never_acknowledges_retry_on_download_timeout(self):
        # Reproduce R17 normal-01's visible disk layout at the receipt boundary.
        result = self._timeout_download('mv() { return 0; }')
        self.assertEqual(self._read_state()["STAGE"], "DOWNLOAD")
        staged, = self.probe_dir.glob(".upgrade-state.*.tmp")
        self.assertIn("STAGE=FAILED\n", staged.read_text())
        self.assertIn("RETRY_SAFE=1\n", staged.read_text())
        self.assertNotIn("RETRY_SAFE=1\n", result.stdout)
        self.assertEqual(result.returncode, 74, result.stdout + result.stderr)
        self.assertTrue((self.tx_dir / "active.pid").exists())
        reopened = self.sh("recover_upgrade plan")
        self.assertNotEqual(reopened.returncode, 0)
        self.assertIn("RETRY_SAFE=0\n", reopened.stdout)
        self.assertIn("POWER_GRACEFUL_ONLY=1\n", reopened.stdout)
        self.assertNotIn("POWER_GRACEFUL_ONLY=1\n", self.sh("recover_upgrade execute").stdout)
        (self.var_pacman / "db.lck").touch()
        self.assertNotIn("POWER_GRACEFUL_ONLY=1\n", self.sh("recover_upgrade plan").stdout)
        self.assertEqual(self._read_state()["STAGE"], "DOWNLOAD")

    def test_timeout_publishes_committed_failure_before_returning_pacman_code(self):
        result = self._timeout_download()
        self.assertEqual(result.returncode, 1, result.stderr)
        state = self._read_state()
        self.assertEqual(state["STAGE"], "FAILED")
        self.assertEqual(state["FAILURE_REASON"], "MIRROR_UNREACHABLE")
        self.assertEqual(state["RETRY_SAFE"], "1")
        self.assertFalse((self.tx_dir / "active.pid").exists())
        self.assertFalse(list(self.probe_dir.glob(".upgrade-state.*")))
        plan = self.sh("recover_upgrade plan")
        self.assertEqual(plan.returncode, 0, plan.stdout + plan.stderr)
        for receipt in (result.stdout, plan.stdout):
            self.assertIn("UPGRADE_STATE_STAGE=FAILED\n", receipt)
            self.assertIn("STATE_UPDATED_AT_UTC=" + state["UPDATED_AT_UTC"], receipt)
            self.assertIn("FAILURE_REASON=MIRROR_UNREACHABLE\n", receipt)
            self.assertIn("RETRY_SAFE=1\n", receipt)
        # An old staged record beside even a valid FAILED record blocks all mutations.
        staged = self.probe_dir / ".upgrade-state.9167.tmp"
        staged.write_bytes((self.probe_dir / "upgrade-state.env").read_bytes())
        for action in ("plan", "execute", "cleanup"):
            refused = self.sh("recover_upgrade " + action)
            self.assertNotEqual(refused.returncode, 0)
            self.assertIn("RETRY_SAFE=0\n", refused.stdout)
            self.assertTrue(staged.is_file())
            self.assertEqual(state, self._read_state())

    def test_io_faults_never_release_runner_or_acknowledge_an_uncommitted_record(self):
        for fault in (
            'chmod() { return 1; }',
            'sync() { case "$1" in *.tmp) return 1;; esac; command sync "$1"; }',
            'mv() { return 1; }',
            'sync() { if [ "$1" = "$probe_dir" ] && grep -qx STAGE=FAILED "$state_file"; '
            'then return 1; fi; command sync "$1"; }',
            'mv() { command mv "$@"; sed -i "s/^RETRY_SAFE=.*/RETRY_SAFE=0/" "$state_file"; }',
        ):
            with self.subTest(fault=fault):
                result = self._timeout_download(fault)
                self.assertEqual(result.returncode, 74, result.stdout + result.stderr)
                self.assertTrue((self.tx_dir / "active.pid").exists())
                for receipt in (result, self.sh("recover_upgrade plan")):
                    self.assertNotEqual(receipt.returncode, 0)
                    self.assertIn("RETRY_SAFE=0\n", receipt.stdout)
                    self.assertNotIn("RETRY_SAFE=1\n", receipt.stdout)
                for item in self.probe_dir.glob(".upgrade-state.*"):
                    item.rmdir() if item.is_dir() else item.unlink()

    def test_timeout_with_plan_drift_cannot_promise_retry(self):
        result = self._timeout_download('echo drift > "$probe_dir/plan"')
        self.assertNotIn("RETRY_SAFE=1\n", result.stdout)
        self.assertIn("RETRY_SAFE=0\n", self.sh("recover_upgrade plan").stdout)

    def test_timeout_preserves_changed_main_file(self):
        result = self._timeout_download('echo changed > "$state_file"')
        self.assertEqual(result.returncode, 74, result.stdout)
        self.assertNotIn("RETRY_SAFE=1\n", result.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_text(), "changed\n")
        self.assertNotIn("POWER_GRACEFUL_ONLY=1\n", self.sh("recover_upgrade plan").stdout)

    def test_timeout_never_releases_a_foreign_runner(self):
        result = self._timeout_download('echo foreign > "$probe_dir/transaction/active.pid"')
        self.assertEqual(result.returncode, 74, result.stdout)
        self.assertNotIn("RETRY_SAFE=1\n", result.stdout)
        self.assertEqual(self._read_state()["STAGE"], "DOWNLOAD")
        self.assertEqual((self.tx_dir / "active.pid").read_text(), "foreign\n")
        self.assertNotIn("POWER_GRACEFUL_ONLY=1\n", self.sh("recover_upgrade plan").stdout)

    def test_failed_resume_never_echoes_the_authorizing_plans_retry_flag(self):
        self.assertEqual(self._timeout_download().returncode, 1)
        lost = self.sh('pgrep() { return 2; }; recover_upgrade plan')
        self.assertNotEqual(lost.returncode, 0)
        self.assertIn("RETRY_SAFE=0\n", lost.stdout)
        result = self.sh(self._full_resume_stubs(fail_install=True) + "\nrecover_upgrade execute", "bash")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION\n", result.stdout)
        self.assertNotIn("RETRY_SAFE=1\n", result.stdout)
        self.assertIn("RETRY_SAFE=0\n", result.stdout)

    def test_live_locked_runner_and_orphan_lock_both_block_but_are_distinct(self):
        lock = self.var_pacman / "db.lck"
        lock.touch()
        for stage, phase in (("SYNC", "download"), ("INSTALL_UPGRADE", "transaction")):
            active = self.sh(f"""
write_active_pid_marker
write_state {stage} {phase} NONE
""")
            self.assertEqual(active.returncode, 0, active.stderr)
            marker = self.tx_dir / "active.pid"
            dead = marker.read_bytes()
            # Substitute a real live PID plus start ticks from this boot.
            pid = os.getpid()
            ticks = Path(f"/proc/{pid}/stat").read_text().rsplit(") ", 1)[1].split()[19]
            boot = hashlib.sha256(Path("/proc/sys/kernel/random/boot_id").read_bytes()).hexdigest()
            marker.write_text(f"PID={pid}\nOPERATION_ID={self.op_id}\nBOOT_ID_SHA256={boot}\nSTART_TICKS={ticks}\n")
            live = self.sh("recover_upgrade plan")
            self.assertIn("RUNNER_STATUS=ACTIVE\n", live.stdout)
            self.assertIn("FAILURE_REASON=UPGRADE_PROCESS_ACTIVE\n", live.stdout)
            marker.write_bytes(dead)
            orphan = self.sh("recover_upgrade plan")
            self.assertIn("RUNNER_STATUS=STALE\n", orphan.stdout)
            self.assertIn("FAILURE_REASON=DB_LOCK_ACTIVE\n", orphan.stdout)
            for reply in (live, orphan):
                self.assertNotEqual(reply.returncode, 0)
                self.assertIn("RETRY_SAFE=0\n", reply.stdout)
                self.assertIn("DB_LOCK_PRESENT=1\n", reply.stdout)
            self.assertTrue(lock.is_file())
            self.assertEqual(marker.read_bytes(), dead)

    def test_03_cleanup_only_mode_and_part_cleanup_failure(self):
        # Add a second planned package so the test covers cleaning an owned .part
        # while preserving an already-complete cached package.
        (self.probe_dir / "payloads").write_text(
            "tree-2.1.0-1-aarch64.pkg.tar.xz\nextra-1.0-1-aarch64.pkg.tar.xz\n",
            encoding="utf-8",
        )
        part = self.cache / "extra-1.0-1-aarch64.pkg.tar.xz.part"
        part.write_bytes(b"partial")
        res = self.sh("pacman-key() { return 0; }; verify_downloads", interpreter="bash")
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("FAILURE_REASON=TRUNCATED_DOWNLOAD", res.stdout)
        self.assertIn("RETRY_SAFE=1", res.stdout)
        # emit_recovery_summary must never count .part files in CACHED_PACKAGE_COUNT.
        self.assertIn("CACHED_PACKAGE_COUNT=1", res.stdout)
        self.assertIn("PARTIAL_FILE_COUNT=1", res.stdout)

        # Cleanup-only reports CLEANUP_ONLY=1 and NEVER claims SAFE_RETRY_EXECUTED=1.
        clean = self.sh("recover_upgrade cleanup")
        self.assertEqual(clean.returncode, 0, clean.stderr)
        self.assertIn("CLEANUP_ONLY=1", clean.stdout)
        self.assertIn("CLEANED_PART_FILES=1", clean.stdout)
        self.assertIn("SAFE_RETRY_EXECUTED=0", clean.stdout)
        self.assertIn("RETRY_RESUMED=0", clean.stdout)
        self.assertIn("UPGRADE_COMPLETED=0", clean.stdout)
        self.assertIn("RECOVERY_RESULT=CLEANUP_ONLY_OK", clean.stdout)
        self.assertFalse(part.exists())
        self.assertTrue(self.verified_pkg.is_file())

        # Unowned .part file (not in payloads) must fail closed without deletion.
        unowned_part = self.cache / "foreign-9.9-1-aarch64.pkg.tar.xz.part"
        unowned_part.write_bytes(b"foreign-partial")
        self.sh("write_state DOWNLOAD download TRUNCATED_DOWNLOAD")
        unowned_res = self.sh("recover_upgrade cleanup")
        self.assertNotEqual(unowned_res.returncode, 0)
        self.assertIn("UNOWNED_CACHE_OBJECT_DETECTED=1", unowned_res.stdout)
        self.assertIn("PART_CLEANUP_FAILED=1", unowned_res.stdout)
        self.assertTrue(unowned_part.is_file(), "unowned .part file must never be deleted")
        unowned_part.unlink()

        # Owned .part inside pacman 7 download-* dir (depth 2) is cleaned and empty dir removed.
        owned_dl_dir = self.cache / "download-owned1"
        owned_dl_dir.mkdir()
        (owned_dl_dir / "extra-1.0-1-aarch64.pkg.tar.xz.part").write_bytes(b"part-in-d2")
        self.sh("write_state DOWNLOAD download TRUNCATED_DOWNLOAD")
        d2_res = self.sh("recover_upgrade cleanup")
        self.assertEqual(d2_res.returncode, 0, d2_res.stdout + "\n" + d2_res.stderr)
        self.assertIn("CLEANED_PART_FILES=1", d2_res.stdout)
        self.assertFalse(owned_dl_dir.exists())

        # Depth-3 nesting inside download-* fails closed without touching files.
        deep_dir = self.cache / "download-deep1" / "sub"
        deep_dir.mkdir(parents=True)
        deep_file = deep_dir / "extra-1.0-1-aarch64.pkg.tar.xz.part"
        deep_file.write_bytes(b"nested")
        self.sh("write_state DOWNLOAD download TRUNCATED_DOWNLOAD")
        deep_res = self.sh("recover_upgrade cleanup")
        self.assertNotEqual(deep_res.returncode, 0)
        self.assertIn("PART_CLEANUP_FAILED=1", deep_res.stdout)
        self.assertTrue(deep_file.is_file())
        deep_file.unlink()
        deep_dir.rmdir()
        deep_dir.parent.rmdir()

        # Failure to delete .part must NEVER be swallowed.
        part.write_bytes(b"undeletable")
        save = self.sh("write_state DOWNLOAD download TRUNCATED_DOWNLOAD")
        self.assertEqual(save.returncode, 0, save.stderr)
        fail_clean = self.sh("rm() { return 1; }; recover_upgrade cleanup", interpreter="bash")
        self.assertNotEqual(fail_clean.returncode, 0)
        self.assertIn("PART_CLEANUP_FAILED=1", fail_clean.stdout)
        self.assertIn("RECOVERY_RESULT=CLEANUP_FAILED", fail_clean.stdout)
        self.assertIn("SAFE_RETRY_EXECUTED=0", fail_clean.stdout)
        self.assertTrue(part.exists())
        self.assert_user_file_intact()

        # Non-empty stale download-* dir with unknown content refuses deletion.
        part.unlink()
        stale = self.cache / "download-abc123"
        stale.mkdir()
        (stale / "unknown.bin").write_bytes(b"keep")
        self.sh("write_state DOWNLOAD download TRUNCATED_DOWNLOAD")
        stale_res = self.sh("recover_upgrade cleanup")
        self.assertNotEqual(stale_res.returncode, 0)
        self.assertIn("STALE_DOWNLOAD_DIR_REMAINS", stale_res.stdout)
        self.assertTrue((stale / "unknown.bin").is_file())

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

        # Package verify failure encountered inside full resume stops before install.
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before_hash,
        )
        res2 = self.sh(
            self._full_resume_stubs(bad_sig=True) + "\nrecover_upgrade execute\n",
            interpreter="bash",
            before_manifest=before_hash,
        )
        self.assertNotEqual(res2.returncode, 0)
        self.assertIn("FAILURE_REASON=BAD_SIGNATURE", res2.stdout)
        self.assertEqual(self._read_state()["INSTALL_STARTED"], "0")
        self.assertEqual(self._read_state()["INSTALL_EVER_STARTED"], "0")

    def test_05_low_disk_space_aborts_before_download_or_install_including_resume(self):
        res = self.sh("""
df() { printf 'Filesystem 1024-blocks Used Available Capacity Mounted\\n/dev/ubda 1000000 900000 100000 90%% /\\n'; }
check_free_space 524288 /
""")
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("FAILURE_REASON=LOW_DISK_SPACE", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        self.assertIn("RECOVERY_ACTION=FREE_DISK_SPACE", res.stdout)
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before_hash,
        )
        res2 = self.sh(
            self._full_resume_stubs(low_disk=True) + "\nrecover_upgrade execute\n",
            interpreter="bash",
            before_manifest=before_hash,
        )
        self.assertNotEqual(res2.returncode, 0)
        self.assertIn("FAILURE_REASON=LOW_DISK_SPACE", res2.stdout)
        self.assert_user_file_intact()

    def test_06_user_cancel_download_preserves_cache_and_resumes_in_new_process(self):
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
        self.assertEqual(self._read_state()["INSTALL_STARTED"], "0")
        self.assertTrue(self.verified_pkg.is_file())
        self.assert_user_file_intact()

    def test_07_process_restart_and_hangup_distinguish_download_vs_install(self):
        dl = self.sh("phase_class=download; install_started=0; handle_signal 129")
        self.assertEqual(dl.returncode, 129)
        self.assertIn("FAILURE_REASON=PROCESS_KILLED", dl.stdout)
        self.assertIn("RETRY_SAFE=1", dl.stdout)
        # Fresh process reloads persisted state and sees identical OPERATION_ID & RETRY_SAFE=1.
        plan = self.sh("recover_upgrade plan")
        self.assertEqual(plan.returncode, 0, plan.stderr)
        self.assertIn(f"OPERATION_ID={self.op_id}", plan.stdout)
        self.assertIn("READ_ONLY=1", plan.stdout)
        self.assertIn("RETRY_SAFE=1", plan.stdout)
        # Install hangup requires backup rollback.
        tx = self.sh("phase_class=transaction; install_started=1; install_ever_started=1; handle_signal 129")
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

    def test_09_interrupted_install_never_reruns_pacman_su_or_accepts_meta_as_volume(self):
        lock = self.var_pacman / "db.lck"
        lock.write_text("", encoding="utf-8")
        self._create_backup_snapshot()
        res = self.sh("""
install_started=1
install_ever_started=1
backup_ready=1
phase_class=transaction
write_state INSTALL_UPGRADE transaction INTERRUPTED_TRANSACTION
recover_upgrade execute
""")
        self.assertNotEqual(res.returncode, 0)
        self.assertTrue(lock.exists())
        self.assertIn("INSTALL_STARTED=1", res.stdout)
        self.assertIn("RETRY_SAFE=0", res.stdout)
        lock.unlink()
        res2 = self.sh("recover_upgrade execute")
        self.assertNotEqual(res2.returncode, 0)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION", res2.stdout)
        self.assertIn("RECOVERY_ACTION=RESTORE_BACKUP", res2.stdout)
        # Even apply refuses to overwrite config or act as volume rollback once install started.
        apply_res = self.sh("rollback_meta apply")
        self.assertNotEqual(apply_res.returncode, 0)
        self.assertIn("ROLLBACK_STATUS=REFUSED_INSTALL_STARTED_COLD_BACKUP_REQUIRED", apply_res.stdout)
        self.assertIn("FULL_COLD_BACKUP_RESTORED=0", apply_res.stdout)
        self.assertIn("HOST_COLD_BACKUP_ROLLBACK_REQUIRED=1", apply_res.stdout)

    def test_10_rollback_meta_verify_is_read_only_and_apply_verifies_before_writing(self):
        self._create_backup_snapshot()
        self.sh("backup_ready=1; write_state FAILED download DOWNLOAD_INTERRUPTED")
        state_before = (self.probe_dir / "upgrade-state.env").read_bytes()
        verify_res = self.sh("rollback_meta verify")
        self.assertEqual(verify_res.returncode, 0, verify_res.stderr)
        self.assertIn("ROLLBACK_STATUS=VERIFY_OK_CONFIG_BACKUP_ONLY", verify_res.stdout)
        self.assertIn("BACKUP_KIND=config_and_metadata", verify_res.stdout)
        self.assertIn("FULL_COLD_BACKUP=0", verify_res.stdout)
        self.assertIn("READ_ONLY=1", verify_res.stdout)
        self.assertIn("CONFIG_RESTORED=0", verify_res.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), state_before,
                         "rollback_meta verify must be strictly read-only")

        # Tamper live config, then run apply and confirm exact digest match before CONFIG_RESTORED.
        (self.etc_pacman / "pacman.conf").write_text("[options]\ntampered\n", encoding="utf-8")
        apply_ok = self.sh("rollback_meta apply")
        self.assertEqual(apply_ok.returncode, 0, apply_ok.stderr)
        self.assertIn("ROLLBACK_STATUS=CONFIG_RESTORED", apply_ok.stdout)
        self.assertIn("CONFIG_RESTORED=1", apply_ok.stdout)
        self.assertIn("FULL_COLD_BACKUP_RESTORED=0", apply_ok.stdout)
        state = self._read_state()
        self.assertEqual(state["STAGE"], "CONFIG_RESTORED")
        self.assertEqual(state["INSTALL_STARTED"], "0")
        self.assertEqual(state["RETRY_SAFE"], "0")

        # Post-restore verification failure must NOT write CONFIG_RESTORED.
        self.sh("backup_ready=1; write_state FAILED download DOWNLOAD_INTERRUPTED")
        bad_verify = self.sh(
            f"digest() {{ if [ \"$1\" = '{self.etc_pacman / 'pacman.conf'}' ]; then echo deadbeef; else command sha256sum \"$1\" | cut -d' ' -f1; fi; }}; rollback_meta apply",
            interpreter="bash",
        )
        self.assertNotEqual(bad_verify.returncode, 0)
        self.assertIn("ROLLBACK_STATUS=CONFIG_RESTORE_VERIFY_FAILED", bad_verify.stdout)
        self.assertEqual(self._read_state()["STAGE"], "FAILED")

        # Install-started verify returns metadata-only cold-backup-required and stays read-only.
        self.sh("install_started=1; install_ever_started=1; backup_ready=1; write_state FAILED transaction INTERRUPTED_TRANSACTION")
        inst_before = (self.probe_dir / "upgrade-state.env").read_bytes()
        inst_verify = self.sh("rollback_meta verify")
        self.assertEqual(inst_verify.returncode, 0, inst_verify.stderr)
        self.assertIn("ROLLBACK_STATUS=METADATA_ONLY_COLD_BACKUP_REQUIRED", inst_verify.stdout)
        self.assertIn("HOST_COLD_BACKUP_ROLLBACK_REQUIRED=1", inst_verify.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), inst_before)

        # Corrupt backup manifest fails closed.
        bdir = self.probe_dir / "pre-upgrade-backup"
        (bdir / "pacman.conf").write_text("tampered\n", encoding="utf-8")
        bad = self.sh("rollback_meta verify")
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn("ROLLBACK_STATUS=BACKUP_CORRUPT", bad.stdout)

        # Host-side cold backup check rejects metadata backup & 65-char digests.
        ok = validation.verify_cold_backup_rollback(
            "f" * 64, "f" * 64, self.user_digest, self.user_digest,
            backup_kind="full_cold_backup", backup_digest="f" * 64, dirty_digest="e" * 64,
        )
        self.assertTrue(ok["rollback_verified"])
        for kwargs in (
            dict(backup_kind="config_and_metadata"),
            dict(backup_digest="f" * 65),
            dict(dirty_digest="f" * 64),
        ):
            with self.assertRaises(ValueError):
                validation.verify_cold_backup_rollback(
                    "f" * 64, "f" * 64, self.user_digest, self.user_digest, **kwargs
                )

    def test_11_terminal_reentry_is_idempotent_without_stale_install_started(self):
        self.sh("write_state FINALIZED done NONE")
        state = self._read_state()
        self.assertEqual(state["STAGE"], "FINALIZED")
        self.assertEqual(state["INSTALL_STARTED"], "0")
        self.assertEqual(state["INSTALL_COMPLETED"], "1")
        self.assertEqual(state["INSTALL_EVER_STARTED"], "1")
        self.assertEqual(state["RETRY_SAFE"], "0")
        raw_before = (self.probe_dir / "upgrade-state.env").read_bytes()
        for cmd in ("recover_upgrade plan", "recover_upgrade cleanup", "recover_upgrade execute",
                    "rollback_meta verify", "rollback_meta apply"):
            res = self.sh(cmd)
            self.assertEqual(res.returncode, 0, f"{cmd}: {res.stdout} {res.stderr}")
            self.assertIn("IDEMPOTENT_TERMINAL=1", res.stdout)
            self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), raw_before)

    def test_12_wrong_copy_and_corrupted_state_stop_read_only(self):
        self.sh("write_state DOWNLOAD download DOWNLOAD_INTERRUPTED")
        good_text = (self.probe_dir / "upgrade-state.env").read_text(encoding="utf-8")
        cases = {
            "LEGACY_STATE_SCHEMA": good_text.replace("STATE_SCHEMA=2", "STATE_SCHEMA=1"),
            "STATE_SCHEMA_MISMATCH": good_text.replace("STATE_SCHEMA=2", "STATE_SCHEMA=99"),
            "INSTANCE_MISMATCH": good_text.replace(f"RUN_TOKEN={'a' * 32}", f"RUN_TOKEN={'b' * 32}"),
            "INSTANCE_HOST_MISMATCH": good_text.replace(
                f"INSTANCE_HOST={os.uname().nodename}", "INSTANCE_HOST=other-guest"
            ),
            "WORKDIR_MISMATCH": good_text.replace(f"WORKDIR={self.probe_dir}", "WORKDIR=/var/tmp/other"),
            "INPUT_SOURCE_MISMATCH": good_text.replace("MODE=https", "MODE=offline"),
            "INPUT_SNAPSHOT_MISMATCH": good_text.replace(f"INPUT_SNAPSHOT={PINNED_BEFORE}", f"INPUT_SNAPSHOT={'0' * 64}"),
            "OPERATION_ID_MISMATCH": good_text.replace(f"OPERATION_ID={self.op_id}", f"OPERATION_ID={'22' * 16}"),
            "STATE_CONTRADICTION": (
                good_text.replace("STAGE=DOWNLOAD", "STAGE=FINALIZED")
                .replace("FAILURE_REASON=DOWNLOAD_INTERRUPTED", "FAILURE_REASON=NONE")
                .replace("INSTALL_STARTED=0", "INSTALL_STARTED=1")
            ),
            "CORRUPT_STATE": good_text + "UNKNOWN_EXTRA=1\n",
        }
        state_path = self.probe_dir / "upgrade-state.env"
        for expected_reason, payload in cases.items():
            with self.subTest(expected_reason=expected_reason):
                state_path.write_text(payload, encoding="utf-8")
                os.chmod(state_path, 0o600)
                before = state_path.read_bytes()
                res = self.sh("recover_upgrade execute")
                self.assertNotEqual(res.returncode, 0)
                self.assertIn(f"FAILURE_REASON={expected_reason}", res.stdout)
                self.assertIn("READ_ONLY=1", res.stdout)
                self.assertEqual(state_path.read_bytes(), before)

        # Group-writable state file rejected.
        state_path.write_text(good_text, encoding="utf-8")
        os.chmod(state_path, 0o660)
        perm_res = self.sh("recover_upgrade plan")
        self.assertNotEqual(perm_res.returncode, 0)
        self.assertIn("FAILURE_REASON=CORRUPT_STATE", perm_res.stdout)

        # Symlink state file rejected.
        other = self.root / "other.env"
        other.write_text(good_text, encoding="utf-8")
        state_path.unlink()
        state_path.symlink_to(other)
        sym_res = self.sh("recover_upgrade plan")
        self.assertNotEqual(sym_res.returncode, 0)
        self.assertIn("FAILURE_REASON=CORRUPT_STATE", sym_res.stdout)

    def test_13_download_drift_fails_and_repository_drift_triggers_replan(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        resync_flag = self.probe_dir / "resync-drift"
        # Drift during download fails closed with REPOSITORY_DRIFT.
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before_hash,
        )
        drift_fail = self.sh(
            self._full_resume_stubs(download_drift=True, require_resync_file=resync_flag) + "\nrecover_upgrade execute\n",
            interpreter="bash",
            before_manifest=before_hash,
        )
        self.assertNotEqual(drift_fail.returncode, 0)
        self.assertIn("FAILURE_REASON=REPOSITORY_DRIFT", drift_fail.stdout)
        self.assertEqual(self._read_state()["INSTALL_STARTED"], "0")

        # Recovering from REPOSITORY_DRIFT triggers -Syy re-sync and re-plan.
        drift_ok = self.sh(
            self._full_resume_stubs(require_resync_file=resync_flag) + "\nrecover_upgrade execute\n",
            interpreter="bash",
            before_manifest=before_hash,
        )
        self.assertEqual(drift_ok.returncode, 0, drift_ok.stdout + "\n" + drift_ok.stderr)
        self.assertIn("RESUME_REPLAN=1", drift_ok.stdout)
        self.assertTrue(resync_flag.exists(), "REPOSITORY_DRIFT recovery must re-sync and re-plan")
        self.assertIn("ORC_W0207_PACKAGES_OK", drift_ok.stdout)

    def test_14_resume_from_preflight_or_keyring_reinitializes_keyring(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        keyring_log = self.probe_dir / "keyring-calls"
        for stage in ("PREFLIGHT", "KEYRING", "FAILED"):
            with self.subTest(stage=stage):
                for stale_file in (
                    keyring_log,
                    self.probe_dir / "keyring.ready",
                    self.probe_dir / "after",
                    self.probe_dir / "persist",
                    self.persist,
                    self.probe_dir / "payloads",
                ):
                    if stale_file.exists():
                        stale_file.unlink()
                self.sh(
                    f"sync_db_sha256=none; plan_sha256=none; write_state {stage} download PROCESS_KILLED",
                    before_manifest=before_hash,
                )
                stubs = self._full_resume_stubs() + f"""
pacman-key() {{
    echo "$*" >> '{keyring_log}'
    return 0
}}
"""
                res = self.sh(stubs + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
                self.assertEqual(res.returncode, 0, res.stdout + "\n" + res.stderr)
                self.assertIn("PACMAN_KEYRING_REINITIALIZED=1", res.stdout)
                self.assertIn("RESUME_REPLAN=1", res.stdout)
                self.assertTrue((self.probe_dir / "keyring.ready").is_file())
                calls = keyring_log.read_text(encoding="utf-8")
                self.assertIn("--init", calls)
                self.assertIn("--populate archlinuxarm", calls)

    def test_15_real_run_pacman_download_all_cached_resume_and_remaining_space(self):
        # Write a real cached package > 2 KiB so cached_planned_kib returns >= 2 KiB.
        self.verified_pkg.write_bytes(b"p" * 4096)
        fake_pacman = self.bin_dir / "pacman"
        fake_pacman.write_text(
            "#!/bin/sh\n"
            "echo 'debug: filesystem access has been restricted to /, Landlock ABI is 10'\n"
            "echo 'debug: successfully restricted 12 syscalls via seccomp'\n"
            "echo ' there is nothing to do'\n"
            "exit 0\n",
            encoding="utf-8",
        )
        os.chmod(fake_pacman, 0o755)
        fake_pacman_script = f"""
export PATH='{self.bin_dir}':"$PATH"
stat() {{
    if [ "$1" = -c ] && [ "$2" = %U ]; then echo root; return 0; fi
    command stat "$@"
}}
find() {{
    if [ "$*" = "{self.cache} -maxdepth 1 -type f -name *.pkg.tar.* -printf %u\\n" ]; then
        echo root
        return 0
    fi
    command find "$@"
}}
"""
        # With resume_mode=1 and all-cached output (no downloading/retrieving lines),
        # real run_pacman DOWNLOAD succeeds with not_required_all_cached and still checks Landlock/seccomp/owners.
        resumed = self.sh(
            fake_pacman_script + "\nresume_mode=1\nrun_pacman DOWNLOAD 1 12 -Suw\n",
            interpreter="bash",
        )
        self.assertEqual(resumed.returncode, 0, resumed.stdout + "\n" + resumed.stderr)
        self.assertIn("PACMAN_DOWNLOAD_TEMP_OWNER=not_required_all_cached", resumed.stdout)
        self.assertIn("PACMAN_DOWNLOAD_LANDLOCK_COUNT=1", resumed.stdout)
        self.assertIn("PACMAN_DOWNLOAD_SECCOMP_COUNT=1", resumed.stdout)
        self.assertIn("PACMAN_DOWNLOAD_CACHE_ROOT_OWNED=1", resumed.stdout)

        # With resume_mode=0 (fresh run), missing alpm temp-owner MUST still fail closed.
        stale_owner = self.probe_dir / "DOWNLOAD.1.log.temp-owner"
        stale_owner.write_text("alpm\n")
        fresh = self.sh(
            fake_pacman_script + "\nresume_mode=0\nrun_pacman DOWNLOAD 1 12 -Suw\n",
            interpreter="bash",
        )
        self.assertNotEqual(fresh.returncode, 0)
        self.assertIn("no alpm-owned temporary download observed", fresh.stderr)
        self.assertIn("FAILURE_REASON=POLICY_VIOLATION", fresh.stdout)
        self.assertEqual(stale_owner.read_text(), "alpm\n")
        self.assertEqual(len(list((self.probe_dir / "attempts").glob("*-DOWNLOAD.*"))), 2)

        # Remaining download KiB subtracts already-cached planned package bytes on resume.
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        (self.probe_dir / "keyring.ready").write_text("", encoding="utf-8")
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before_hash,
        )
        # Set df available = 264000 KiB, min_free_kib = 262144, free_margin_kib = 262144,
        # planned_download_kib = 10 KiB, cached_planned_kib = 4 KiB -> remaining = 6 KiB.
        # Full planned (10 + 262144 = 262154) and remaining (6 + 262144 = 262150); test exact accounting
        # with planned_download_kib=4 and cached_planned_kib=4 -> remaining=0.
        space_stubs = self._full_resume_stubs() + """
min_free_kib=262144
free_margin_kib=262144
planned_download_kib() { echo 4; }
df() { printf 'Filesystem 1024-blocks Used Available Capacity Mounted\\n/dev/ubda 1000000 737856 262144 74%% /\\n'; }
"""
        space_res = self.sh(space_stubs + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertEqual(space_res.returncode, 0, space_res.stdout + "\n" + space_res.stderr)
        self.assertIn("PLANNED_DOWNLOAD_KIB=4", space_res.stdout)
        self.assertIn("CACHED_PLANNED_KIB=4", space_res.stdout)
        self.assertIn("REMAINING_DOWNLOAD_KIB=0", space_res.stdout)

    def test_16_debug_libgpg_error_and_transient_mirror_failover_rc0(self):
        # Regression from R14 real-device capture: `libgpg-error` in a `debug: checking signature`
        # line must never trigger BAD_SIGNATURE, and transient per-mirror `failed retrieving file`
        # errors where pacman fell back and exited 0 must proceed to verify_downloads.
        log = self.root / "mirror-reset.log"
        log.write_text(
            "error: failed retrieving file 'linux-firmware-nvidia-20261124-1-any.pkg.tar.xz' "
            "from ca.us.mirror.archlinuxarm.org : Recv failure: Connection reset by peer\n"
            "debug: checking signature for /var/cache/pacman/pkg/libgpg-error-1.62-1-aarch64.pkg.tar.xz\n",
            encoding="utf-8",
        )
        cls_res = self.sh(f"classify_pacman_failure DOWNLOAD 1 '{log}'")
        self.assertEqual(cls_res.stdout.strip(), "DOWNLOAD_INTERRUPTED", cls_res.stderr)
        retry_res = self.sh(f"log='{log}'; retryable_download DOWNLOAD 1")
        self.assertEqual(retry_res.returncode, 0, retry_res.stderr)

        # Real signature failures MUST still classify BAD_SIGNATURE and refuse retry.
        for bad_line in (
            'error: foo: signature from "Arch Linux ARM Build System" is unknown trust\n',
            "error: foo: invalid or corrupted package (PGP signature)\n",
        ):
            bad_log = self.root / "bad-sig.log"
            bad_log.write_text(
                "debug: checking signature for /var/cache/pacman/pkg/libgpg-error-1.62-1-aarch64.pkg.tar.xz\n"
                + bad_line,
                encoding="utf-8",
            )
            self.assertEqual(self.sh(f"classify_pacman_failure DOWNLOAD 1 '{bad_log}'").stdout.strip(), "BAD_SIGNATURE")
            self.assertNotEqual(self.sh(f"log='{bad_log}'; retryable_download DOWNLOAD 1").returncode, 0)

        # run_pacman DOWNLOAD with transient mirror error + libgpg-error debug line + rc=0 succeeds.
        fake_pacman = self.bin_dir / "pacman-failover"
        fake_pacman.write_text(
            "#!/bin/sh\n"
            "printf 'alpm\\n' > \"$(readlink /proc/$$/fd/1).temp-owner\"\n"
            "echo \"error: failed retrieving file 'linux-firmware-nvidia-20261124-1-any.pkg.tar.xz' "
            "from ca.us.mirror.archlinuxarm.org : Recv failure: Connection reset by peer\"\n"
            "echo 'debug: checking signature for /var/cache/pacman/pkg/libgpg-error-1.62-1-aarch64.pkg.tar.xz'\n"
            "echo 'debug: filesystem access has been restricted to /, Landlock ABI is 10'\n"
            "echo 'debug: successfully restricted 12 syscalls via seccomp'\n"
            "exit 0\n",
            encoding="utf-8",
        )
        os.chmod(fake_pacman, 0o755)
        pacman_bin = self.root / "bin-failover"
        pacman_bin.mkdir(exist_ok=True)
        shutil_copy = pacman_bin / "pacman"
        shutil_copy.write_bytes(fake_pacman.read_bytes())
        os.chmod(shutil_copy, 0o755)
        ok_res = self.sh(
            f"""
export PATH='{pacman_bin}':"$PATH"
stat() {{
    if [ "$1" = -c ] && [ "$2" = %U ]; then echo root; return 0; fi
    command stat "$@"
}}
find() {{
    if [ "$*" = "{self.cache} -maxdepth 1 -type f -name *.pkg.tar.* -printf %u\\n" ]; then
        echo root
        return 0
    fi
    command find "$@"
}}
resume_mode=1
run_pacman DOWNLOAD 1 12 -Suw
""",
            interpreter="bash",
        )
        self.assertEqual(ok_res.returncode, 0, ok_res.stdout + "\n" + ok_res.stderr)
        self.assertIn("PACMAN_DOWNLOAD_RC_1=0", ok_res.stdout)
        self.assertIn("PACMAN_DOWNLOAD_TRANSIENT_MIRROR_ERRORS=1", ok_res.stdout)

        # Non-mirror ^error: or certificate error with rc=0 MUST still fail closed.
        for label, err_line, expected in (
            ("non_mirror", "error: target not found: missingpkg", "UNKNOWN"),
            ("cert_fail", "error: failed retrieving file 'a.pkg.tar.xz' from m.example : SSL certificate problem", "MIRROR_UNREACHABLE"),
            ("sig_fail", "error: failed retrieving file 'a.pkg.tar.xz' : invalid signature", "BAD_SIGNATURE"),
        ):
            with self.subTest(label=label):
                fail_bin = self.root / f"bin-{label}"
                fail_bin.mkdir(exist_ok=True)
                p = fail_bin / "pacman"
                p.write_text(
                    "#!/bin/sh\n"
                    f"echo \"{err_line}\"\n"
                    "exit 0\n",
                    encoding="utf-8",
                )
                os.chmod(p, 0o755)
                fail_res = self.sh(
                    f"export PATH='{fail_bin}':\"$PATH\"\nresume_mode=1\nrun_pacman DOWNLOAD 1 12 -Suw\n",
                    interpreter="bash",
                )
                self.assertNotEqual(fail_res.returncode, 0)
                self.assertIn(f"FAILURE_REASON={expected}", fail_res.stdout)

        # INSTALL_UPGRADE with rc=0 and a mirror ^error: line MUST still fail closed.
        inst_res = self.sh(
            f"export PATH='{pacman_bin}':\"$PATH\"\ninstall_started=1\ninstall_ever_started=1\nrun_pacman INSTALL_UPGRADE 1 12 -Su\n",
            interpreter="bash",
        )
        self.assertNotEqual(inst_res.returncode, 0)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION", inst_res.stdout)

    def test_17_positive_cache_reuse_accounting_excludes_parts_sigs_unrelated_corrupt_and_redownloaded(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        # Plan has 4 packages:
        # 1) reused-1.0: pre-cached, valid sig, unchanged after DOWNLOAD, not transferred -> REUSED
        # 2) replaced-1.0: pre-cached, corrupt before DOWNLOAD -> pacman replaces with valid bytes -> ADDED (REPLACED)
        # 3) redownloaded-1.0: pre-cached valid, but DOWNLOAD log shows pacman re-downloaded it -> ADDED (REPLACED)
        # 4) fresh-1.0: only .part pre-exists, cleaned before DOWNLOAD, then newly fetched -> ADDED
        # Plus unrelated-9.9 in cache (not in plan) -> UNRELATED (excluded from reused and added)
        (self.probe_dir / "plan").write_text(
            "reused=1.0-1\nreplaced=1.0-1\nredownloaded=1.0-1\nfresh=1.0-1\n",
            encoding="utf-8",
        )
        (self.probe_dir / "payloads").write_text(
            "reused-1.0-1-aarch64.pkg.tar.xz\n"
            "replaced-1.0-1-aarch64.pkg.tar.xz\n"
            "redownloaded-1.0-1-aarch64.pkg.tar.xz\n"
            "fresh-1.0-1-aarch64.pkg.tar.xz\n",
            encoding="utf-8",
        )
        self.plan_sha = hashlib.sha256((self.probe_dir / "plan").read_bytes()).hexdigest()
        # Clean default tree fixture so counts are exact.
        self.verified_pkg.unlink()
        self.verified_sig.unlink()

        reused_bytes = b"R" * 2048
        replaced_new_bytes = b"N" * 3072
        redl_bytes = b"D" * 1024
        fresh_bytes = b"F" * 4096

        (self.cache / "reused-1.0-1-aarch64.pkg.tar.xz").write_bytes(reused_bytes)
        (self.cache / "reused-1.0-1-aarch64.pkg.tar.xz.sig").write_bytes(b"GOOD_SIG")

        # Pre-existing corrupt file (bad sig / truncated) -> must NOT count as reused
        (self.cache / "replaced-1.0-1-aarch64.pkg.tar.xz").write_bytes(b"CORRUPT")
        (self.cache / "replaced-1.0-1-aarch64.pkg.tar.xz.sig").write_bytes(b"BAD_SIG")

        # Pre-existing valid file that pacman decides to transfer again -> must NOT count as reused
        (self.cache / "redownloaded-1.0-1-aarch64.pkg.tar.xz").write_bytes(redl_bytes)
        (self.cache / "redownloaded-1.0-1-aarch64.pkg.tar.xz.sig").write_bytes(b"GOOD_SIG")

        # Pre-existing .part for fresh package -> must be cleaned and NOT counted in CACHED_PACKAGE_COUNT
        (self.cache / "fresh-1.0-1-aarch64.pkg.tar.xz.part").write_bytes(b"HALF")

        # Unrelated cached package outside plan -> excluded from reused & added
        (self.cache / "unrelated-9.9-1-aarch64.pkg.tar.xz").write_bytes(b"U" * 8192)
        (self.cache / "unrelated-9.9-1-aarch64.pkg.tar.xz.sig").write_bytes(b"GOOD_SIG")

        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download PROCESS_KILLED",
            before_manifest=before_hash,
        )

        # Ensure tree probe post-install step still passes by creating tree pkg in stub.
        stubs = self._full_resume_stubs() + f"""
pacman-key() {{
    sig="$2"
    if grep -qx GOOD_SIG "$sig" 2>/dev/null; then return 0; fi
    return 1
}}
run_pacman() {{
    name=$1
    shift 3
    case "$name" in
        DOWNLOAD)
            last_pacman_log='{self.probe_dir}/DOWNLOAD.1.log'
            {{
                echo 'debug: checking signature for {self.cache}/reused-1.0-1-aarch64.pkg.tar.xz'
                echo 'downloading replaced-1.0-1-aarch64.pkg.tar.xz...'
                echo 'downloading redownloaded-1.0-1-aarch64.pkg.tar.xz...'
                echo 'downloading fresh-1.0-1-aarch64.pkg.tar.xz...'
            }} > "$last_pacman_log"
            python3 -c "
from pathlib import Path
c = Path('{self.cache}')
(c / 'replaced-1.0-1-aarch64.pkg.tar.xz').write_bytes(b'N' * 3072)
(c / 'replaced-1.0-1-aarch64.pkg.tar.xz.sig').write_bytes(b'GOOD_SIG')
(c / 'fresh-1.0-1-aarch64.pkg.tar.xz').write_bytes(b'F' * 4096)
(c / 'fresh-1.0-1-aarch64.pkg.tar.xz.sig').write_bytes(b'GOOD_SIG')
"
            echo PACMAN_DOWNLOAD_ATTEMPTS=1
            echo PACMAN_DOWNLOAD_RC_1=0
            echo PACMAN_DOWNLOAD_TEMP_OWNER=alpm
            echo PACMAN_DOWNLOAD_LANDLOCK_COUNT=1
            echo PACMAN_DOWNLOAD_SECCOMP_COUNT=1
            echo PACMAN_DOWNLOAD_CACHE_FILES=8
            echo PACMAN_DOWNLOAD_CACHE_ROOT_OWNED=8
            ;;
        INSTALL_UPGRADE)
            printf 'reused=1.0-1\\nreplaced=1.0-1\\nredownloaded=1.0-1\\nfresh=1.0-1\\n' > '{self.probe_dir}/after'
            echo PACMAN_INSTALL_UPGRADE_ATTEMPTS=1
            echo PACMAN_INSTALL_UPGRADE_RC_1=0
            ;;
        INSTALL)
            python3 -c "from pathlib import Path; (Path('{self.cache}') / 'tree-2.1.0-1-aarch64.pkg.tar.xz').write_bytes(b'T' * 512)"
            echo PACMAN_INSTALL_ATTEMPTS=1
            echo PACMAN_INSTALL_RC_1=0
            echo PACMAN_INSTALL_LANDLOCK_COUNT=1
            echo PACMAN_INSTALL_SECCOMP_COUNT=1
            echo PACMAN_INSTALL_CACHE_FILES=9
            echo PACMAN_INSTALL_CACHE_ROOT_OWNED=9
            ;;
    esac
}}
"""
        res = self.sh(stubs + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertEqual(res.returncode, 0, res.stdout + "\n" + res.stderr)
        self.assertIn("CLEANED_PART_FILES=1", res.stdout)
        self.assertIn("PLANNED_PACKAGE_COUNT=4", res.stdout)
        self.assertIn("DOWNLOAD_REUSED_CACHED_PACKAGES=1", res.stdout)
        self.assertIn(f"DOWNLOAD_REUSED_BYTES={len(reused_bytes)}", res.stdout)
        self.assertIn("DOWNLOAD_ADDED_PACKAGES=3", res.stdout)
        self.assertIn(f"DOWNLOAD_ADDED_BYTES={len(replaced_new_bytes) + len(redl_bytes) + len(fresh_bytes)}", res.stdout)
        self.assertIn("DOWNLOAD_REPLACED_PACKAGES=2", res.stdout)
        self.assertIn("UNRELATED_CACHE_PACKAGES=1", res.stdout)
        self.assertIn("VERIFIED_PACKAGES=4", res.stdout)
        self.assertIn("UPGRADE_FINAL_STAGE=FINALIZED", res.stdout)
        attempts = list((self.probe_dir / "attempts").glob(f"{self.op_id}-*.env"))
        self.assertEqual(len(attempts), 1, "Attempt ownership receipt must be persisted")
        receipt_text = attempts[0].read_text(encoding="utf-8")
        self.assertIn(f"OPERATION_ID={self.op_id}", receipt_text)
        self.assertIn("DOWNLOAD_REUSED_CACHED_PACKAGES=1", receipt_text)
        self.assertIn("DOWNLOAD_ADDED_PACKAGES=3", receipt_text)

    def test_18_abrupt_process_exit_download_none_recovers_only_when_all_invariants_hold(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        # Simulate abrupt SIGKILL / power loss during DOWNLOAD: state has STAGE=DOWNLOAD, FAILURE_REASON=NONE,
        # and active.pid points to a dead PID (999999).
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download NONE",
            before_manifest=before_hash,
        )
        (self.tx_dir / "active.pid").write_text(
            f"PID=999999\nOPERATION_ID={self.op_id}\nBOOT_ID_SHA256={'c' * 64}\nSTART_TICKS=1\n",
            encoding="utf-8",
        )
        os.chmod(self.tx_dir / "active.pid", 0o600)
        live_stub = f"current_installed_manifest_sha256() {{ echo '{before_hash}'; }}\n"

        # 1. Read-only `recover plan` recognizes verified abrupt pre-install exit without mutating state.
        state_bytes = (self.probe_dir / "upgrade-state.env").read_bytes()
        plan_res = self.sh(live_stub + "\nrecover_upgrade plan\n", interpreter="bash", before_manifest=before_hash)
        self.assertEqual(plan_res.returncode, 0, plan_res.stdout + "\n" + plan_res.stderr)
        self.assertIn("READ_ONLY=1", plan_res.stdout)
        self.assertIn("ABRUPT_EXIT_VERIFIED=1", plan_res.stdout)
        self.assertIn("INFERRED_FAILURE_REASON=ABRUPT_PROCESS_EXIT", plan_res.stdout)
        self.assertIn("RETRY_SAFE=1", plan_res.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), state_bytes)

        # 2. Contradiction: live installed packages changed -> refuse with SYSTEM_MODIFIED_UNEXPECTEDLY, read-only.
        drift_stub = f"current_installed_manifest_sha256() {{ echo '{'f' * 64}'; }}\n"
        mod_res = self.sh(drift_stub + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertNotEqual(mod_res.returncode, 0)
        self.assertIn("FAILURE_REASON=SYSTEM_MODIFIED_UNEXPECTEDLY", mod_res.stdout)
        self.assertIn("RETRY_SAFE=0", mod_res.stdout)
        self.assertIn("RECOVERY_ACTION=RESTORE_BACKUP", mod_res.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), state_bytes)

        # 3. Contradiction: runner process still alive -> refuse with UPGRADE_PROCESS_ACTIVE.
        alive_stub = live_stub + "runner_process_still_alive() { return 0; }\n"
        alive_res = self.sh(alive_stub + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertNotEqual(alive_res.returncode, 0)
        self.assertIn("FAILURE_REASON=UPGRADE_PROCESS_ACTIVE", alive_res.stdout)
        self.assertIn("RETRY_SAFE=0", alive_res.stdout)
        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), state_bytes)

        # 4. Contradiction: db.lck exists -> refuse with DB_LOCK_ACTIVE and preserve db.lck.
        lock = self.var_pacman / "db.lck"
        lock.write_text("", encoding="utf-8")
        lock_res = self.sh(live_stub + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertNotEqual(lock_res.returncode, 0)
        self.assertIn("FAILURE_REASON=DB_LOCK_ACTIVE", lock_res.stdout)
        self.assertTrue(lock.exists(), "db.lck must never be removed on abrupt exit")
        lock.unlink()

        # 5. Contradiction: INSTALL_UPGRADE / NONE (install already started) -> NEVER whitelisted, refuse.
        self.sh(
            f"install_started=1; install_ever_started=1; sync_db_sha256='{self.sync_db_sha}'; "
            f"plan_sha256='{self.plan_sha}'; write_state INSTALL_UPGRADE transaction NONE",
            before_manifest=before_hash,
        )
        inst_none = self.sh(live_stub + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertNotEqual(inst_none.returncode, 0)
        self.assertIn("FAILURE_REASON=INTERRUPTED_TRANSACTION", inst_none.stdout)
        self.assertIn("RETRY_SAFE=0", inst_none.stdout)
        self.assertIn("RECOVERY_ACTION=RESTORE_BACKUP", inst_none.stdout)

        # 6. Contradiction: system pacman.conf modified -> refuse with CONFIG_CHANGED.
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download NONE",
            before_manifest=before_hash,
        )
        orig_conf = (self.etc_pacman / "pacman.conf").read_bytes()
        (self.etc_pacman / "pacman.conf").write_text("[options]\ntampered\n", encoding="utf-8")
        conf_res = self.sh(live_stub + "\nrecover_upgrade execute\n", interpreter="bash", before_manifest=before_hash)
        self.assertNotEqual(conf_res.returncode, 0)
        self.assertIn("FAILURE_REASON=CONFIG_CHANGED", conf_res.stdout)
        self.assertIn("RETRY_SAFE=0", conf_res.stdout)
        (self.etc_pacman / "pacman.conf").write_bytes(orig_conf)

        # 7. All invariants match -> recover execute resumes same OPERATION_ID through FINALIZED.
        exec_res = self.sh(
            self._full_resume_stubs() + "\n" + live_stub + "\nrecover_upgrade execute\n",
            interpreter="bash",
            before_manifest=before_hash,
        )
        self.assertEqual(exec_res.returncode, 0, exec_res.stdout + "\n" + exec_res.stderr)
        self.assertIn("ABRUPT_EXIT_VERIFIED=1", exec_res.stdout)
        self.assertIn("RESUMED_FROM_FAILURE=ABRUPT_PROCESS_EXIT", exec_res.stdout)
        self.assertIn("UPGRADE_FINAL_STAGE=FINALIZED", exec_res.stdout)
        self.assertEqual(self._read_state()["OPERATION_ID"], self.op_id)
        self.assertFalse((self.tx_dir / "active.pid").exists(), "active.pid cleared on FINALIZED")

    def test_20_recovery_refuses_stale_ownership_and_tampered_inputs_before_cleanup(self):
        before = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        marker = self.tx_dir / "active.pid"
        marker.write_text(f"PID=999999\nOPERATION_ID={self.op_id}\nBOOT_ID_SHA256={'c'*64}\nSTART_TICKS=1\n")
        self.sh(f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
                "write_state DOWNLOAD download NONE", before_manifest=before)
        state = self.probe_dir / "upgrade-state.env"
        prior = state.read_bytes()
        partial = self.cache / (self.verified_pkg.name + ".part")
        partial.write_bytes(b"partial")
        for path, changed in (
            (marker, marker.read_text().replace(self.op_id, "22" * 16).encode()),
            (marker, b"PID=broken\n"),
            (self.probe_dir / "payloads", b"other-1-1-aarch64.pkg.tar.xz\n"),
            (self.probe_dir / "database-hashes", b"stale\n"),
            (self.var_pacman / "sync/core.db", b"other database\n"),
        ):
            with self.subTest(path=path.name):
                original = path.read_bytes()
                try:
                    path.write_bytes(changed)
                    result = self.sh(f"current_installed_manifest_sha256() {{ echo '{before}'; }}\n"
                                     "recover_upgrade cleanup", interpreter="bash", before_manifest=before)
                    self.assertNotEqual(result.returncode, 0, result.stdout)
                    self.assertIn("RETRY_SAFE=0", result.stdout)
                    self.assertEqual(state.read_bytes(), prior)
                    self.assertTrue(partial.is_file())
                finally:
                    path.write_bytes(original)

    def test_21_identical_replacement_is_not_reuse_and_signature_transfer_is_not_payload(self):
        for replaced, downloaded, expected in ((True, "", 0), (False, ".sig", 1)):
            with self.subTest(replaced=replaced):
                change = 'cp "$pkg" "$pkg.new" && mv "$pkg.new" "$pkg"' if replaced else ":"
                transfer = 'echo "downloading $filename.sig..."' if downloaded else ":"
                result = self.sh(f"""
pacman-key() {{ return 0; }}
snapshot_pre_download_verified_cache "$probe_dir/pre" "$probe_dir/existed"
filename=$(cat "$probe_dir/payloads")
pkg="$cache/$filename"
{change}
{transfer} > "$probe_dir/attempt.log"
reconcile_download_cache_reuse "$probe_dir/pre" "$probe_dir/existed" "$probe_dir/attempt.log"
""", interpreter="bash")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(f"DOWNLOAD_REUSED_CACHED_PACKAGES={expected}", result.stdout)
                self.assertIn("DOWNLOAD_ADDED_PACKAGES=0", result.stdout)
                if replaced:
                    self.assertIn("DOWNLOAD_UNCONFIRMED_PACKAGES=1", result.stdout)

    def test_22_recover_needs_same_transaction_and_signature_only_is_not_a_payload(self):
        self.sh("write_state DOWNLOAD download PROCESS_KILLED")
        partial = self.cache / (self.verified_pkg.name + ".part")
        partial.write_bytes(b"partial")
        stale = self.sh(f"W0207_EXPECTED_OP_ID={'e'*32} recover_upgrade cleanup")
        self.assertNotEqual(stale.returncode, 0)
        self.assertIn("OPERATION_ID_MISMATCH", stale.stdout)
        self.assertTrue(partial.is_file())
        self.verified_pkg.write_bytes(b"p" * 4096)
        result = self.sh("""
pacman-key() { return 1; }
snapshot_pre_download_verified_cache "$probe_dir/pre" "$probe_dir/exists"
test "$(cached_planned_kib "$probe_dir/pre")" = 0
echo "downloading $(cat "$probe_dir/payloads").sig..." > "$probe_dir/transfers"
reconcile_download_cache_reuse "$probe_dir/pre" "$probe_dir/exists" "$probe_dir/transfers"
""", interpreter="bash")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("DOWNLOAD_ADDED_PACKAGES=0", result.stdout)
        self.assertIn("DOWNLOAD_REUSED_CACHED_PACKAGES=0", result.stdout)
        self.assertIn("DOWNLOAD_SIGNATURE_ONLY=1", result.stdout)

    def test_23_pacman7_curl_result_requires_exact_filename_and_successful_response(self):
        # W0211 real response grammar. A colon inside an epoch is part of the basename.
        pkg = "lz4-1:1.11.1-1-aarch64.pkg.tar.xz"
        log = self.probe_dir / "transfers"
        for name, result, status, expected in (
            (pkg, 0, 200, True), (pkg, 0, 206, True),
            (pkg + ".sig", 0, 200, False), ("lib" + pkg, 0, 200, False),
            (pkg, 28, 200, False), (pkg, 0, 404, False), (pkg, 0, 0, False),
        ):
            with self.subTest(name=name, result=result, status=status):
                log.write_text(f"debug: {name}: url is https://example.invalid/{name}\n"
                               f"debug: {name}: curl returned result {result} from transfer\n"
                               f"debug: {name}: response code {status}\n"
                               f"debug: checking signature for /var/cache/pacman/pkg/{pkg}\n")
                probe = self.sh(f"package_transferred_in_log '{pkg}' '{log}'")
                self.assertEqual(probe.returncode == 0, expected)
        log.write_text(f"debug: {pkg}: curl returned result 0 from transfer\n"
                       f"debug: {pkg}.sig: response code 200\n"
                       f"debug: {pkg}: url is https://example.invalid/{pkg}\n"
                       f"debug: {pkg}: response code 200\n")
        self.assertNotEqual(self.sh(f"package_transferred_in_log '{pkg}' '{log}'").returncode, 0)
        log.write_text(f"debug: {pkg}: curl returned result 0 from transfer\n"
                       f"debug: {pkg}.sig: curl returned result 28 from transfer\n"
                       f"debug: {pkg}.sig: response code 503\n"
                       f"debug: {pkg}: response code 200\n")
        self.assertEqual(self.sh(f"package_transferred_in_log '{pkg}' '{log}'").returncode, 0)

    def test_19_verify_restored_boot_binds_user_rw_boot_id_op_id_pkgs_and_exit_zero(self):
        before_hash = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download PROCESS_KILLED",
            before_manifest=before_hash,
        )
        uid = os.getuid()
        gid = os.getgid()
        stub = f"""
instance_home='{self.home}'
check_systemd() {{ :; }}
current_boot_id_sha256() {{ echo '{"d" * 64}'; }}
pacman() {{
    if [ "$1" = -Dk ]; then return 0; fi
    if [ "$1" = -Q ]; then printf 'base 1\\n'; return 0; fi
    return 0
}}
id() {{
    if [ "$1" = -u ]; then echo {uid}; elif [ "$1" = -g ]; then echo {gid}; fi
}}
su() {{
    # Emulate ordinary-user shell invocation without requiring root in unit test.
    sh -c "$5"
}}
verify_restored_boot iso-arch-copy-1
"""
        res = self.sh(stub, interpreter="bash", before_manifest=before_hash)
        self.assertEqual(res.returncode, 0, res.stdout + "\n" + res.stderr)
        self.assertIn("RESTORE_INSTANCE_ALIAS=iso-arch-copy-1", res.stdout)
        self.assertIn(f"RESTORE_BOOT_ID_SHA256={'d' * 64}", res.stdout)
        self.assertIn(f"RESTORE_OPERATION_ID={self.op_id}", res.stdout)
        self.assertIn("RESTORE_DB_LOCK_PRESENT=0", res.stdout)
        self.assertIn("RESTORE_PACMAN_DK=OK", res.stdout)
        self.assertIn("RESTORE_SVC_MULTI_USER=ACTIVE", res.stdout)
        self.assertIn("RESTORE_SVC_AGENT=ACTIVE", res.stdout)
        self.assertIn("RESTORE_PKG_COUNT=1", res.stdout)
        self.assertIn(f"RESTORE_PKG_SET_SHA256={before_hash}", res.stdout)
        self.assertIn(f"RESTORE_USER_RW_DIR_STAT={uid}:{gid}:700", res.stdout)
        self.assertIn(f"RESTORE_USER_RW_FILE_STAT={uid}:{gid}:600", res.stdout)
        self.assertIn("RESTORE_USER_RW_CHECK=PASS", res.stdout)
        self.assertIn("RESTORE_VERIFY_EXIT=0", res.stdout)
        self.assertIn("ORC_W0207_RESTORE_BOOT_OK", res.stdout)
        self.assertEqual(list(self.home.glob("r15-restore-rw-*")), [], "dedicated rw dir must be cleaned")
        self.assert_user_file_intact()

    def test_24_transfer_parser_epochs_prefixes_sig_only_mirror_fallback_and_truncation(self):
        # 1. Epoch colons + similar filename prefixes (foo-1.0 vs foo-bar-1.0, libfoo vs libfoo-compat)
        epoch_pkg = "nftables-1:1.1.7-3-aarch64.pkg.tar.xz"
        foo = "foo-1.0-1-aarch64.pkg.tar.xz"
        foo_bar = "foo-bar-1.0-1-aarch64.pkg.tar.xz"
        libfoo = "libfoo-1.0-1-aarch64.pkg.tar.xz"
        libfoo_compat = "libfoo-compat-1.0-1-aarch64.pkg.tar.xz"
        log = self.probe_dir / "r16-transfers.log"
        log.write_text(
            f"debug: {epoch_pkg}: url is https://m1.invalid/{epoch_pkg}\n"
            f"debug: {epoch_pkg}: curl returned result 0 from transfer\n"
            f"debug: {epoch_pkg}: response code 200\n"
            f"debug: {foo_bar}: url is https://m1.invalid/{foo_bar}\n"
            f"debug: {foo_bar}: curl returned result 0 from transfer\n"
            f"debug: {foo_bar}: response code 200\n"
            f"debug: {libfoo_compat}: url is https://m1.invalid/{libfoo_compat}\n"
            f"debug: {libfoo_compat}: curl returned result 0 from transfer\n"
            f"debug: {libfoo_compat}: response code 200\n"
            # Mirror fallback: first mirror fails (28 / 503), second mirror succeeds (0 / 200)
            f"debug: {libfoo}: url is https://m1.invalid/{libfoo}\n"
            f"debug: {libfoo}: curl returned result 28 from transfer\n"
            f"debug: {libfoo}: url is https://m2.invalid/{libfoo}\n"
            f"debug: {libfoo}: curl returned result 0 from transfer\n"
            f"debug: {libfoo}: response code 503\n"
            f"debug: {libfoo}: url is https://m3.invalid/{libfoo}\n"
            f"debug: {libfoo}: curl returned result 0 from transfer\n"
            f"debug: {libfoo}: response code 200\n"
            # Signature-only fetch for foo (no payload transfer)
            f"debug: {foo}.sig: url is https://m1.invalid/{foo}.sig\n"
            f"debug: {foo}.sig: curl returned result 0 from transfer\n"
            f"debug: {foo}.sig: response code 200\n",
            encoding="utf-8",
        )
        for pkg, expected in (
            (epoch_pkg, True),
            (foo_bar, True),
            (libfoo_compat, True),
            (libfoo, True),
            (foo, False),
            (foo + ".sig", False),  # foo.sig IS transferred; check below
        ):
            if pkg == foo + ".sig":
                continue
            with self.subTest(pkg=pkg):
                res = self.sh(f"package_transferred_in_log '{pkg}' '{log}'")
                self.assertEqual(res.returncode == 0, expected, f"{pkg}: {res.stdout} {res.stderr}")
        self.assertEqual(self.sh(f"package_transferred_in_log '{foo}.sig' '{log}'").returncode, 0)

        # 2. Truncated curl logs MUST NOT fall back to bare "downloading" lines.
        for label, body in (
            (
                "missing_http_status",
                f"downloading {foo}...\n"
                f"debug: {foo}: url is https://m1.invalid/{foo}\n"
                f"debug: {foo}: curl returned result 0 from transfer\n",
            ),
            (
                "missing_curl_end",
                f"downloading {foo}...\n"
                f"debug: {foo}: maxsize 4096\n",
            ),
            (
                "curl_timeout_after_downloading",
                f"downloading {foo}...\n"
                f"debug: {foo}: url is https://m1.invalid/{foo}\n"
                f"debug: {foo}: curl returned result 28 from transfer\n",
            ),
            (
                "orphan_200_after_maxsize_reset",
                f"debug: {foo}: curl returned result 0 from transfer\n"
                f"debug: {foo}: maxsize 4096\n"
                f"debug: {foo}: response code 200\n",
            ),
        ):
            with self.subTest(trunc=label):
                tlog = self.probe_dir / f"trunc-{label}.log"
                tlog.write_text(body, encoding="utf-8")
                res = self.sh(f"package_transferred_in_log '{foo}' '{tlog}'")
                self.assertNotEqual(res.returncode, 0, f"{label} falsely counted as transferred")

    def test_25_reconcile_prefix_collision_redownload_unknown_and_byte_range_flag(self):
        # Plan has 5 packages:
        # 1) libfoo-1.0: pre-existed (valid), NOT transferred -> REUSED
        # 2) foo-1.0: NOT pre-existed, newly transferred (HTTP 206) -> ADDED_NEW (NOT replaced despite libfoo prefix!)
        # 3) zlib-1:1.4-1: pre-existed (valid), re-downloaded across attempts -> ADDED + REPLACED
        # 4) sigonly-1.0: pre-existed (no sig), only .sig transferred -> SIGNATURE_ONLY
        # 5) trunc-1.0: NOT pre-existed, truncated curl log -> UNCONFIRMED (NEVER added!)
        pkgs = [
            "libfoo-1.0-1-aarch64.pkg.tar.xz",
            "foo-1.0-1-aarch64.pkg.tar.xz",
            "zlib-1:1.4-1-aarch64.pkg.tar.xz",
            "sigonly-1.0-1-aarch64.pkg.tar.xz",
            "trunc-1.0-1-aarch64.pkg.tar.xz",
        ]
        self.verified_pkg.unlink()
        self.verified_sig.unlink()
        (self.probe_dir / "payloads").write_text("\n".join(pkgs) + "\n", encoding="utf-8")
        for idx, name in enumerate(pkgs, 1):
            (self.cache / name).write_bytes(bytes([65 + idx]) * (1000 * idx))
            if name != "sigonly-1.0-1-aarch64.pkg.tar.xz":
                (self.cache / (name + ".sig")).write_bytes(b"GOOD_SIG")

        # Snapshot before download: libfoo, zlib, sigonly exist; foo and trunc do NOT.
        res = self.sh(f"""
pacman-key() {{
    case "$2" in
        *sigonly*) return 1 ;;
        *) return 0 ;;
    esac
}}
snapshot_pre_download_verified_cache "$probe_dir/pre" "$probe_dir/existed"
# Remove foo and trunc from BOTH pre_verified and pre_existed to simulate fresh transfers.
awk -F'|' '$1 != "foo-1.0-1-aarch64.pkg.tar.xz" && $1 != "trunc-1.0-1-aarch64.pkg.tar.xz"' "$probe_dir/pre" > "$probe_dir/pre.tmp"
mv "$probe_dir/pre.tmp" "$probe_dir/pre"
awk -F'|' '$1 != "foo-1.0-1-aarch64.pkg.tar.xz" && $1 != "trunc-1.0-1-aarch64.pkg.tar.xz"' "$probe_dir/existed" > "$probe_dir/existed.tmp"
mv "$probe_dir/existed.tmp" "$probe_dir/existed"
printf 'GOOD_SIG' > "$cache/sigonly-1.0-1-aarch64.pkg.tar.xz.sig"
cat > "$probe_dir/r16-attempt.log" <<'LOG'
downloading foo-1.0-1-aarch64.pkg.tar.xz...
debug: foo-1.0-1-aarch64.pkg.tar.xz: url is https://m1.invalid/foo-1.0-1-aarch64.pkg.tar.xz
debug: foo-1.0-1-aarch64.pkg.tar.xz: curl returned result 0 from transfer
debug: foo-1.0-1-aarch64.pkg.tar.xz: response code 206
debug: zlib-1:1.4-1-aarch64.pkg.tar.xz: url is https://m1.invalid/zlib-1:1.4-1-aarch64.pkg.tar.xz
debug: zlib-1:1.4-1-aarch64.pkg.tar.xz: curl returned result 28 from transfer
debug: zlib-1:1.4-1-aarch64.pkg.tar.xz: url is https://m2.invalid/zlib-1:1.4-1-aarch64.pkg.tar.xz
debug: zlib-1:1.4-1-aarch64.pkg.tar.xz: curl returned result 0 from transfer
debug: zlib-1:1.4-1-aarch64.pkg.tar.xz: response code 200
debug: sigonly-1.0-1-aarch64.pkg.tar.xz.sig: url is https://m1.invalid/sigonly-1.0-1-aarch64.pkg.tar.xz.sig
debug: sigonly-1.0-1-aarch64.pkg.tar.xz.sig: curl returned result 0 from transfer
debug: sigonly-1.0-1-aarch64.pkg.tar.xz.sig: response code 200
downloading trunc-1.0-1-aarch64.pkg.tar.xz...
debug: trunc-1.0-1-aarch64.pkg.tar.xz: url is https://m1.invalid/trunc-1.0-1-aarch64.pkg.tar.xz
debug: trunc-1.0-1-aarch64.pkg.tar.xz: curl returned result 0 from transfer
LOG
reconcile_download_cache_reuse "$probe_dir/pre" "$probe_dir/existed" "$probe_dir/r16-attempt.log"
""", interpreter="bash")
        self.assertEqual(res.returncode, 0, res.stdout + "\n" + res.stderr)
        fields = dict(line.split("=", 1) for line in res.stdout.splitlines() if "=" in line)
        self.assertEqual(fields["PLANNED_PACKAGE_COUNT"], "5")
        self.assertEqual(fields["DOWNLOAD_REUSED_CACHED_PACKAGES"], "1")
        self.assertEqual(fields["DOWNLOAD_REUSED_BYTES"], "1000")
        self.assertEqual(fields["DOWNLOAD_ADDED_PACKAGES"], "2")
        self.assertEqual(fields["DOWNLOAD_ADDED_NEW_PACKAGES"], "1")  # foo only, NOT libfoo prefix collision!
        self.assertEqual(fields["DOWNLOAD_REPLACED_PACKAGES"], "1")  # zlib only
        self.assertEqual(fields["DOWNLOAD_REPLACED_SUBSET_OF_ADDED"], "1")
        self.assertEqual(fields["DOWNLOAD_ADDED_BYTES"], "5000")  # foo(2000) + zlib(3000)
        self.assertEqual(fields["DOWNLOAD_SIGNATURE_ONLY"], "1")  # sigonly
        self.assertEqual(fields["DOWNLOAD_UNCONFIRMED_PACKAGES"], "1")  # trunc MUST be unknown, never added
        self.assertEqual(fields["BYTE_RANGE_RESUME_VERIFIED"], "0")
        breakdown = validation.classify_transfer_breakdown(fields)
        self.assertTrue(breakdown["accounting_balanced"])
        self.assertFalse(breakdown["byte_range_resume_verified"])
        self.assertTrue(breakdown["overlaps"]["replaced_subset_of_added"])
        with self.assertRaisesRegex(ValueError, "Unconfirmed transfers"):
            validation.verify_positive_cache_reuse(fields | {"VERIFIED_PACKAGES": "5"})

    def test_explicit_interrupt_rechecks_live_state_before_any_mutation(self):
        marker = self.tx_dir / "active.pid"
        partial = self.cache / (self.verified_pkg.name + ".part")
        partial.write_bytes(b"incomplete")
        for reason in ("PROCESS_KILLED", "DOWNLOAD_INTERRUPTED", "USER_CANCELLED"):
            self.assertEqual(self.sh(f"write_active_pid_marker; write_state FAILED download {reason}").returncode, 0)
            for setup, refusal in (
                ("runner_process_still_alive() { return 0; }", "UPGRADE_PROCESS_ACTIVE"),
                ("current_installed_manifest_sha256() { echo none; }", "SYSTEM_MODIFIED_UNEXPECTEDLY"),
                ("printf invalid > \"$probe_dir/plan\"", "STATE_CONTRADICTION"),
            ):
                for action in ("plan", "cleanup", "execute"):
                    with self.subTest(reason=reason, action=action, refusal=refusal):
                        state = (self.probe_dir / "upgrade-state.env").read_bytes()
                        runner = marker.read_bytes()
                        result = self.sh(setup + "\nrecover_upgrade " + action)
                        self.assertNotEqual(result.returncode, 0, result.stdout)
                        self.assertIn("READ_ONLY=1", result.stdout)
                        self.assertIn("FAILURE_REASON=" + refusal, result.stdout)
                        self.assertEqual(marker.read_bytes(), runner)
                        self.assertEqual((self.probe_dir / "upgrade-state.env").read_bytes(), state)
                        self.assertEqual(partial.read_bytes(), b"incomplete")
                (self.probe_dir / "plan").write_bytes(b"base=2\n")

    def test_26_state_updated_at_and_readonly_reject_preserves_lock_pid_and_state(self):
        before = hashlib.sha256((self.probe_dir / "before").read_bytes()).hexdigest()
        self.sh(
            f"sync_db_sha256='{self.sync_db_sha}'; plan_sha256='{self.plan_sha}'; "
            "write_state DOWNLOAD download DOWNLOAD_INTERRUPTED",
            before_manifest=before,
        )
        plan = self.sh("recover_upgrade plan", before_manifest=before)
        self.assertEqual(plan.returncode, 0, plan.stderr)
        self.assertRegex(plan.stdout, r"STATE_UPDATED_AT_UTC=\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z")

        state_path = self.probe_dir / "upgrade-state.env"
        state_bytes = state_path.read_bytes()
        lock = self.var_pacman / "db.lck"
        lock.write_text("lock\n", encoding="utf-8")
        marker = self.tx_dir / "active.pid"
        marker.write_text(
            f"PID=999999\nOPERATION_ID={self.op_id}\nBOOT_ID_SHA256={'c' * 64}\nSTART_TICKS=1\n",
            encoding="utf-8",
        )
        # Lock present: reject read-only, never delete db.lck or mutate state.
        lock_res = self.sh("recover_upgrade execute", before_manifest=before)
        self.assertNotEqual(lock_res.returncode, 0)
        self.assertTrue(lock.exists())
        self.assertEqual(state_path.read_bytes(), state_bytes)
        lock.unlink()

        # Live pacman PID: reject read-only, never mutate state.
        pid_res = self.sh("active_pacman_pid() { echo 4321; }; recover_upgrade execute", before_manifest=before)
        self.assertNotEqual(pid_res.returncode, 0)
        self.assertIn("DB_LOCK_ACTIVE", pid_res.stdout)
        self.assertEqual(state_path.read_bytes(), state_bytes)

        # Snapshot drift: reject read-only, never mutate state.
        orig_state = state_path.read_text(encoding="utf-8")
        drifted = orig_state.replace(f"INPUT_SNAPSHOT={before}", f"INPUT_SNAPSHOT={'0' * 64}")
        state_path.write_text(drifted, encoding="utf-8")
        os.chmod(state_path, 0o600)
        drift_res = self.sh("recover_upgrade execute", before_manifest=before)
        self.assertNotEqual(drift_res.returncode, 0)
        self.assertIn("INPUT_SNAPSHOT_MISMATCH", drift_res.stdout)
        self.assertIn("READ_ONLY=1", drift_res.stdout)
        self.assertEqual(state_path.read_text(encoding="utf-8"), drifted)

        # Install-started: reject execute, never mutate state.
        state_path.write_text(orig_state, encoding="utf-8")
        os.chmod(state_path, 0o600)
        self.sh(
            "install_started=1; install_ever_started=1; write_state INSTALL_UPGRADE transaction NONE",
            before_manifest=before,
        )
        inst_bytes = state_path.read_bytes()
        inst_res = self.sh("recover_upgrade execute", before_manifest=before)
        self.assertNotEqual(inst_res.returncode, 0)
        self.assertIn("INTERRUPTED_TRANSACTION", inst_res.stdout)
        self.assertIn("RETRY_SAFE=0", inst_res.stdout)
        self.assertEqual(state_path.read_bytes(), inst_bytes)


if __name__ == "__main__":
    unittest.main()
