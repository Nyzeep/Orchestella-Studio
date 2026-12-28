# SPDX-License-Identifier: GPL-3.0-or-later
"""Local control tests. No Android device, adb, user data or network."""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from xml.etree import ElementTree as ET

from vm_smoke import check_report, sample

HERE = Path(__file__).resolve().parent
ANDROID = "{http://schemas.android.com/apk/res/android}"


class SessionTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform == "linux" and os.getuid() and shutil.which("cc"), "unprivileged Linux")
    def test_fixture_install_requires_commit_and_refuses_aliases_and_replacement(self):
        def entry(kind, name, content=b""):
            return struct.pack(">BHI", kind, len(name), len(content)) + name + content

        with tempfile.TemporaryDirectory() as base:
            root = Path(base)
            probe = root / "libroots.so"
            subprocess.run(["cc", "-Wall", "-Wextra", "-Werror", "-O2", HERE / "root_probe.c",
                            "-o", probe], check=True)
            directory = entry(1, b"alpine")
            data = bytes(range(256)) * 800
            payload = directory + entry(3, b"alpine/body", data)
            valid = payload + entry(4, b"alpine/link", b"body") + b"\0!"

            def install(work, packet):
                return subprocess.run([probe, "unpack", "terminal"], cwd=work, input=packet,
                                      env={}, timeout=5).returncode

            for i, packet in enumerate((payload + b"\0", payload[:-1], valid + b"extra",
                                        directory + entry(3, b"alpine/../escaped", b"x") + b"\0!",
                                        directory + entry(4, b"alpine/link", b"..") +
                                        entry(4, b"alpine/link/alias", b"elsewhere") + b"\0!",
                                        payload + entry(3, b"alpine/body", b"other") + b"\0!")):
                work = root / str(i)
                work.mkdir()
                self.assertEqual(install(work, packet), 9)
                self.assertFalse((work / "terminal").exists())
                self.assertEqual(install(work, valid), 9)
                self.assertFalse((work / ".fixture-incomplete/escaped").exists())
            work = root / "stable"
            work.mkdir()
            outside = root / "old"
            outside.mkdir()
            (work / "terminal").symlink_to(outside)
            self.assertEqual(install(work, valid), 9)
            self.assertEqual(list(outside.iterdir()), [])
            (work / "terminal").unlink()
            self.assertEqual(install(work, valid), 0)
            saved = work / "terminal/alpine/body"
            self.assertEqual(saved.read_bytes(), data)
            saved.write_bytes(b"new user content")
            self.assertEqual(install(work, valid), 9)
            self.assertEqual(saved.read_bytes(), b"new user content")

    def test_alpine_companion_requires_private_qa_signature_and_no_permissions(self):
        manifest = ET.parse(HERE / "AlpineManifest.xml").getroot()
        package = "io.github.nyzeep.orchestella.qa.litealpine"
        self.assertEqual(manifest.get("package"), package)
        self.assertIsNone(manifest.get(ANDROID + "sharedUserId"))
        self.assertFalse(any(node.tag.startswith("uses-permission") for node in manifest))
        self.assertEqual(manifest.find("uses-sdk").get(ANDROID + "targetSdkVersion"), "36")
        permission = manifest.find("permission")
        self.assertEqual(permission.get(ANDROID + "name"), package + ".OPEN")
        self.assertEqual(permission.get(ANDROID + "protectionLevel"), "signature")
        app = manifest.find("application")
        self.assertEqual(app.get(ANDROID + "allowBackup"), "false")
        self.assertEqual([node.tag for node in app], ["activity"])
        self.assertEqual(app[0].get(ANDROID + "permission"), package + ".OPEN")
        self.assertIsNone(app[0].find("intent-filter"))

    def test_alpine_only_rejects_other_roots_and_partial_receipts(self):
        from build import build
        from vm_pty import check_report as check_pty
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "alpine.tar.gz").write_bytes(b"wrong")
            with self.assertRaisesRegex(ValueError, "digest"):
                build(path / "apk", path / "out", alpine=path)
            with self.assertRaisesRegex(ValueError, "one fixture"):
                build(path / "apk", path / "out", roots=path, alpine=path)
            self.assertFalse((path / "out").exists())
        for report in ("", "matched=32 96", "ALPINE_PTY_OK uid=1001 sessions=2 children=0",
                       "control exit=12 signal=0\nSESSION_LINUX_CONTROL_OK"):
            with self.assertRaises(ValueError):
                check_pty(report)

    def test_session_task_survives_rotation_and_resets_after_failure(self):
        sdk = Path(os.environ.get("ANDROID_HOME", "")) / "platforms/android-36/android.jar"
        if not sdk.is_file() or not shutil.which("javac") or not shutil.which("java"):
            self.skipTest("needs Android SDK 36 and JDK")
        with tempfile.TemporaryDirectory() as out:
            subprocess.run(["javac", "--release", "11", "-encoding", "UTF-8", "-classpath", sdk,
                            "-d", out, HERE / "SessionActivity.java", HERE / "RootSession.java",
                            HERE / "AlpineTerminal.java", HERE / "AlpineActivity.java",
                            HERE / "SessionTaskTest.java"], check=True)
            subprocess.run(["java", "-ea", "-classpath", os.pathsep.join((out, str(sdk))),
                            "io.github.nyzeep.orchestella.qa.litesession.SessionTaskTest"], check=True)

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs non-root Linux")
    def test_diagnostics_stop_after_unconfirmed_reap_or_pre_exec_timeout(self):
        # Fake only the wait result after a real exit, or stall the child
        # before exec while the error pipe would still block a reader.
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libroots.so"
            tracer = probe.with_name("libproot.so")
            tracer.write_text("#!/bin/sh\nexit 0\n")
            tracer.chmod(0o700)
            for symbol, body, expected in (
                ("waitpid", "int __real_waitpid(int,int*,int); int __wrap_waitpid(int p,int*s,int f) "
                 "{return p==-1 ? 0 : __real_waitpid(p,s,f);}", "reaped=blocked"),
                ("setsid", "#include <unistd.h>\nint __wrap_setsid(void){sleep(30); return -1;}", "timeout=1"),
            ):
                subprocess.run(["cc", "-Wall", "-Werror", "-O2", HERE / "root_probe.c",
                                "-Wl,--wrap=" + symbol, "-x", "c", "-", "-o", probe], input=body,
                               text=True, check=True)
                result = subprocess.run([probe, "alpine", "diag"], cwd=work, capture_output=True,
                                        env={}, timeout=15, text=True)
                self.assertEqual(result.returncode, 9, result.stdout)
                self.assertIn(expected, result.stdout)
                self.assertNotIn("diag_shell_v9", result.stdout)
                self.assertNotIn("diag=end", result.stdout)

    def test_ram_init_requires_pid_one_before_any_side_effect(self):
        # Inspect the entry point only. Never run the VM init on the host.
        source = (HERE / "vm_init.c").read_text(encoding="utf-8")
        body = source.split("int main(void) {", 1)[1].lstrip()
        self.assertTrue(body.startswith("if (getpid() != 1) return 1;"))

    def test_sample_substitution_is_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            with zipfile.ZipFile(Path(work) / "fake.apk", "w") as apk:
                apk.writestr("lib/arm64-v8a/libsample.so", b"QA_LOADED\n")
                with self.assertRaises(ValueError):
                    sample(apk)

    def test_mixed_missing_or_reordered_receipts_fail(self):
        valid = b"trace=ok\npty=ok resize=ok interrupt=ok reaped=ok\nloader=ok exit=0 signal=0\n" \
                b"proot=ok reaped=ok\nSESSION_LINUX_CONTROL_OK\n"
        check_report(valid, False)
        for invalid in (valid + b"SESSION_LINUX_CONTROL_FAILED\n", valid + b"Kernel panic\n",
                        valid + b"loader=left-child\n", valid[9:], valid + valid,
                        b"\n".join(reversed(valid.splitlines()))):
            with self.assertRaises(ValueError):
                check_report(invalid, False)
        with self.assertRaises(ValueError):
            check_report(valid, True)
        both = valid
        for name in (b"alpine", b"debian"):
            both += (b"shell exit=0 signal=0 reaped=ok\ninstall exit=0 signal=0 reaped=ok\n"
                     b"reentry exit=0 signal=0 reaped=ok\nroot=" + name + b" mode=install exit=0 signal=0\n"
                     b"shell exit=0 signal=0 reaped=ok\npersistence exit=0 signal=0 reaped=ok\n"
                     b"root=" + name + b" mode=verify exit=0 signal=0\n")
        both += b"SESSION_ROOTS alpine=1 debian=1 host_uid=1001\nSESSION_ROOTS_OK\n"
        check_report(both, True)
        for mixed in (both.replace(b"persistence ", b"install ", 1),
                      both.replace(b"mode=verify", b"mode=install", 1),
                      both + b"persistence exit=1 signal=0 reaped=ok\n"):
            with self.assertRaises(ValueError):
                check_report(mixed, True)
        with self.assertRaises(ValueError):
            check_report(both, True, diag=True)
        with_diag = both.replace(
            b"SESSION_ROOTS ",
            b"diag=end all_ok=1\nroot=alpine mode=diag exit=0 signal=0\n"
            b"diag=end all_ok=1\nroot=debian mode=diag exit=0 signal=0\nSESSION_ROOTS ",
        )
        check_report(with_diag, True, diag=True)
        with self.assertRaises(ValueError):
            check_report(with_diag.replace(b"all_ok=1", b"all_ok=0", 1), True, diag=True)

    def test_private_data_and_ordinary_android_policy(self):
        root = ET.parse(HERE / "AndroidManifest.xml").getroot()
        self.assertEqual(root.get("package"), "io.github.nyzeep.orchestella.qa.litesession")
        self.assertEqual(root.get(ANDROID + "versionName"), "0.0.1-qa.litesession")
        self.assertEqual(root.get(ANDROID + "versionCode"), "1")
        self.assertEqual(root.find("uses-sdk").get(ANDROID + "targetSdkVersion"), "36")
        self.assertIsNone(root.get(ANDROID + "sharedUserId"))
        self.assertFalse(any(c.tag.startswith("uses-permission") for c in root))
        app = root.find("application")
        self.assertEqual(app.get(ANDROID + "allowBackup"), "false")
        self.assertEqual(app.get(ANDROID + "debuggable", "false"), "false")
        self.assertEqual([c.tag for c in app], ["activity"])
        self.assertEqual([i.get(ANDROID + "name") for i in app.iter("action")],
                         ["android.intent.action.MAIN"])

    def test_probe_action_stays_below_the_system_bars(self):
        app = ET.parse(HERE / "AndroidManifest.xml").getroot().find("application")
        self.assertIn("NoActionBar", app.get(ANDROID + "theme", ""))
        activity = (HERE / "SessionActivity.java").read_text(encoding="utf-8")
        self.assertIn("WindowInsets.Type.systemBars()", activity)

    def test_pinned_root_inputs_reject_substitution_before_packaging(self):
        from vm_roots import verify_inputs
        from build import build
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "alpine.tar.gz").write_bytes(b"unexpected root")
            with self.assertRaises(ValueError):
                verify_inputs(path)
            with patch("build.images", return_value=(b"", b"")), self.assertRaisesRegex(ValueError, "wrong signed root fixture"):
                build(path / "alpine.tar.gz", path / "out", path / "alpine.tar.gz")
            self.assertFalse((path / "out").exists())

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux C compiler")
    def test_own_child_and_pty_then_stop_on_missing_proot(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libsession.so"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                            HERE / "session.c", "-o", probe], check=True)
            result = subprocess.run([probe], cwd=work, env={}, text=True, timeout=15,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn("trace=ok", result.stdout)
            self.assertIn("pty=ok resize=ok interrupt=ok reaped=ok", result.stdout)
            self.assertIn("proot=blocked", result.stdout)
            self.assertNotIn("proot=ok", result.stdout)
            self.assertEqual(sorted(os.listdir(work)), [probe.name])

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs a non-root Linux C compiler")
    def test_root_supervisor_reaps_an_orphan_and_rejects_unknown_roots(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libroots.so"
            tracer = probe.with_name("libproot.so")
            for target, source in ((probe, HERE / "root_probe.c"), (tracer, "-")):
                subprocess.run(["cc", "-Wall", "-Werror", "-O2", "-x", "c", source, "-o", target],
                               input=b"#include <unistd.h>\nint main(void){if(fork()==0) sleep(12); return 0;}",
                               check=True)
            for name, expected in (("other", 1), ("alpine", 5), ("debian", 5)):
                child = subprocess.run([probe, name, "install"], cwd=work, env={}, stdout=subprocess.PIPE, timeout=5)
                self.assertEqual(child.returncode, expected)
                self.assertNotIn(b"install", child.stdout)
                if name != "other":
                    self.assertIn(b"shell exit=0 signal=0 reaped=ok", child.stdout)
                    self.assertIn(b"orphans=1", child.stdout)

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs a non-root Linux C compiler")
    def test_root_supervisor_reports_exit_255_sanitized_stderr_and_diag_bisect(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libroots.so"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                            HERE / "root_probe.c", "-o", probe], check=True)
            tracer = probe.with_name("libproot.so")
            loader = probe.with_name("libloader.so")
            loader.write_bytes(b"stub")
            loader.chmod(0o700)
            debian = Path(work) / "debian"
            (debian / "usr/bin").mkdir(parents=True)
            (debian / "usr/lib/aarch64-linux-gnu").mkdir(parents=True)
            (debian / "bin").symlink_to("usr/bin")
            (debian / "lib").symlink_to("usr/lib")
            dash = debian / "usr/bin/dash"
            dash.write_bytes(b"stub")
            dash.chmod(0o700)
            (debian / "usr/bin/sh").symlink_to("dash")
            # Mode 1: zero-byte stderr exit 255
            tracer.write_text("#!/bin/sh\nexit 255\n", encoding="utf-8")
            tracer.chmod(0o700)
            silent = subprocess.run([probe, "debian", "install"], cwd=work, env={}, text=True,
                                    timeout=10, stdout=subprocess.PIPE)
            self.assertEqual(silent.returncode, 5)
            self.assertIn("shell exit=255 signal=0 reaped=ok\n", silent.stdout)
            self.assertIn("stdout_bytes=0\n", silent.stdout)
            self.assertIn("stderr_bytes=0\n", silent.stdout)
            # Mode 2: stderr with host path + guest path
            tracer.write_text(
                "#!/bin/sh\n"
                "echo 'out-hint' \n"
                "printf 'proot error: execve(\"%s/debian/bin/sh\") /secret/host/path /lib/ld-linux-aarch64.so.1 missing\\n' \"$PWD\" >&2\n"
                "exit 255\n",
                encoding="utf-8",
            )
            tracer.chmod(0o700)
            noisy = subprocess.run([probe, "debian", "install"], cwd=work, env={}, text=True,
                                   timeout=10, stdout=subprocess.PIPE)
            self.assertEqual(noisy.returncode, 5)
            self.assertIn("stdout_bytes=9\n", noisy.stdout)
            self.assertIn("[work]/debian/bin/sh", noisy.stdout)
            self.assertIn("[path]", noisy.stdout)
            self.assertIn("/lib/ld-linux-aarch64.so.1", noisy.stdout)
            self.assertNotIn("/secret/host/path", noisy.stdout)
            self.assertNotIn(work, noisy.stdout)
            # Mode 3: diag mode runs read-only bisect probes and reports preflight
            tracer.write_text(
                "#!/bin/sh\n"
                "case \"$*\" in\n"
                "  *'--version'*) echo 'proot 5.4.0'; exit 0 ;;\n"
                "  *'/usr/bin/dash'*) echo 'DIRECT_OK'; exit 0 ;;\n"
                "  *'/bin/sh'*) echo 'proot info: seccomp_filter = enabled' >&2; exit 255 ;;\n"
                "esac\n"
                "exit 0\n",
                encoding="utf-8",
            )
            tracer.chmod(0o700)
            diag = subprocess.run([probe, "debian", "diag"], cwd=work, env={}, text=True,
                                  timeout=15, stdout=subprocess.PIPE)
            self.assertEqual(diag.returncode, 8, diag.stdout)
            self.assertIn("diag=begin", diag.stdout)
            self.assertIn("seccomp_obs=skipped reason=requires_android_arm64", diag.stdout)
            self.assertNotIn("seccomp_obs ", diag.stdout)
            self.assertIn("check usr/bin/dash kind=reg mode=0700 rwx=rwx", diag.stdout)
            self.assertIn("check bin/sh kind=lnk", diag.stdout)
            self.assertIn("diag_proot_version exit=0", diag.stdout)
            self.assertIn("diag_shell_v9 exit=255", diag.stdout)
            self.assertIn("seccomp_filter = enabled", diag.stdout)
            self.assertIn("diag_direct_dash exit=0", diag.stdout)
            self.assertIn("diag=end all_ok=0", diag.stdout)
            self.assertIn("debian_siginfo=skipped reason=missing_ld", diag.stdout)
            self.assertNotIn(work, diag.stdout)
            self.assertFalse((debian / "tmp/persist").exists())
            # Mode 4: read-only siginfo_t observer captures SIGSYS, sanitizes map paths,
            # forwards SIGSYS untouched, and reaps cleanly without spoofing -ENOSYS.
            fake_ld = debian / "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2", "-x", "c", "-", "-o", fake_ld],
                           input=b"#include <signal.h>\nint main(void){raise(SIGSYS);return 0;}\n",
                           check=True)
            diag_sig = subprocess.run([probe, "debian", "diag"], cwd=work, env={}, text=True,
                                      timeout=15, stdout=subprocess.PIPE)
            self.assertEqual(diag_sig.returncode, 8, diag_sig.stdout)
            self.assertIn("debian_siginfo=captured\n", diag_sig.stdout)
            self.assertIn("siginfo si_signo=31 ", diag_sig.stdout)
            self.assertIn("debian_siginfo_exit exit=-1 signal=31 reaped=ok\n", diag_sig.stdout)
            self.assertNotIn(work, diag_sig.stdout)
            self.assertNotIn("/usr/lib/aarch64-linux-gnu", diag_sig.stdout.split("debian_siginfo=captured\n", 1)[1])
            subprocess.run(["cc", "-Wall", "-Werror", HERE / "root_probe.c", "-Wl,--wrap=ptrace",
                            "-x", "c", "-", "-o", probe], check=True,
                           input=b"#include <errno.h>\nlong __wrap_ptrace(int op,...){errno=EPERM;return -1;}")
            denied = subprocess.run([probe, "debian", "diag"], cwd=work, env={}, text=True,
                                    timeout=10, stdout=subprocess.PIPE)
            self.assertIn("child_step=traceme child_errno=1", denied.stdout)
            self.assertNotIn("child_step=exec", denied.stdout)

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs a non-root Linux C compiler")
    def test_session_reaps_orphan_grandchild_and_sanitizes_loader_failure(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libsession.so"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                            HERE / "session.c", "-o", probe], check=True)
            loader = probe.with_name("libloader.so")
            loader.write_bytes(b"stub")
            loader.chmod(0o700)
            tracer = probe.with_name("libproot.so")
            # Scenario 1: tracer prints QA_LOADED, spawns an orphan grandchild, exits 0 early
            subprocess.run(["cc", "-Wall", "-Werror", "-O2", "-x", "c", "-", "-o", tracer],
                           input=b"#include <stdio.h>\n#include <unistd.h>\n"
                                 b"int main(void){if(fork()==0){sleep(10);return 0;}puts(\"QA_LOADED\");return 0;}",
                           check=True)
            left = subprocess.run([probe], cwd=work, env={}, text=True, timeout=15, stdout=subprocess.PIPE)
            self.assertNotEqual(left.returncode, 0, left.stdout)
            self.assertIn("pty=ok resize=ok interrupt=ok reaped=ok", left.stdout)
            self.assertIn("loader=left-child", left.stdout)
            self.assertIn("proot=blocked", left.stdout)
            # Scenario 2: tracer exits 255 with stderr containing host path
            tracer.write_text("#!/bin/sh\necho \"fatal $PWD/x /secret/y\" >&2\nexit 255\n", encoding="utf-8")
            tracer.chmod(0o700)
            err = subprocess.run([probe], cwd=work, env={}, text=True, timeout=15, stdout=subprocess.PIPE)
            self.assertNotEqual(err.returncode, 0, err.stdout)
            self.assertIn("loader=blocked exit=255 signal=0", err.stdout)
            self.assertIn("loader_stderr_bytes=", err.stdout)
            self.assertIn("[work]", err.stdout)
            self.assertNotIn("/secret/y", err.stdout)
            self.assertNotIn(work, err.stdout)
            # Scenario 3: tracer killed by signal -> no lingering files
            subprocess.run(["cc", "-Wall", "-Werror", "-O2", "-x", "c", "-", "-o", tracer],
                           input=b"#include <signal.h>\nint main(void){raise(SIGKILL);return 1;}",
                           check=True)
            sig = subprocess.run([probe], cwd=work, env={}, text=True, timeout=15, stdout=subprocess.PIPE)
            self.assertNotEqual(sig.returncode, 0, sig.stdout)
            self.assertIn("loader=blocked exit=-1 signal=9", sig.stdout)
            self.assertEqual(sorted(os.listdir(work)), ["libloader.so", "libproot.so", "libsession.so"])

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs a non-root Linux C compiler")
    def test_persistence_never_runs_an_install_even_when_the_marker_is_missing(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libroots.so"
            subprocess.run(["cc", "-Wall", "-Wextra", "-Werror", "-O2", HERE / "root_probe.c",
                            "-o", probe], check=True)
            # Record the commands without executing them or using the host package manager.
            tracer = probe.with_name("libproot.so")
            tracer.write_text("""#!/bin/sh
for command do :; done
printf '%s\\n' "$command" >> commands
case "$command" in
    *'cat /tmp/persist'*) test -f marker ;;
esac
""", encoding="utf-8")
            tracer.chmod(0o700)
            commands = Path(work) / "commands"
            marker = Path(work) / "marker"

            def run(*args):
                return subprocess.run([probe, *args], cwd=work, env={}, text=True, timeout=5,
                                      stdout=subprocess.PIPE)

            for args in (("alpine",), ("debian", "other")):
                self.assertEqual(run(*args).returncode, 1)
            self.assertFalse(commands.exists())
            ok = " exit=0 signal=0 reaped=ok\n"
            for root, package in (("alpine", "tree.apk"), ("debian", "hello.deb")):
                marker.touch()
                first = run(root, "install")
                self.assertEqual(first.returncode, 0, first.stdout)
                self.assertEqual(first.stdout, "shell" + ok + "install" + ok + "reentry" + ok)
                setup = commands.read_text().splitlines()
                self.assertEqual(len(setup), 3)
                self.assertIn(package, setup[1])
                self.assertTrue(setup[1].startswith("test ! -e /tmp/persist;"))
                self.assertNotIn(package, setup[2])
                commands.unlink()
                for present in (True, False):
                    if not present:
                        marker.unlink()
                    cold = run(root, "verify")
                    self.assertEqual(cold.returncode, 0 if present else 7, cold.stdout)
                    self.assertEqual(commands.read_text().splitlines(), [setup[0], setup[2]])
                    self.assertNotIn("install", cold.stdout)
                    if present:
                        self.assertEqual(cold.stdout, "shell" + ok + "persistence" + ok)
                    else:
                        self.assertIn("persistence exit=1", cold.stdout)
                    commands.unlink()


if __name__ == "__main__":
    unittest.main()
