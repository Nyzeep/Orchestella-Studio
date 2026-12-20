"""POSIX shell execution tests for app/src/main/assets/lan-ssh-session.sh."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "app/src/main/assets/lan-ssh-session.sh"
TEST_KEY = "AAAAC3NzaC1lZDI1NTE5AAAA" + ("A" * 44)
TEST_MARKER = ("01234567" + "89abcdef") * 2


def _write_exec(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8", newline="\n")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


@unittest.skipUnless(sys.platform.startswith("linux"), "POSIX /bin/sh required")
class LanSshSessionScriptTests(unittest.TestCase):
    def test_posix_syntax_check(self) -> None:
        res = subprocess.run(
            ["/bin/sh", "-n", str(SCRIPT_PATH)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, res.returncode, res.stderr)

    def _run_harness(
        self,
        args: list[str],
        *,
        modern_sshd: bool = True,
        fail_all_sshd_t: bool = False,
        privsep_symlink: bool = False,
        pty_stop: bool = False,
        lose_stop: bool = False,
        docker_group: bool = False,
        socket_check: int | None = None,
    ) -> tuple[int, str, str, str, list[str], int | None]:
        with tempfile.TemporaryDirectory(prefix="lan-ssh-test-") as td:
            root = Path(td)
            fake_bin = root / "bin"
            fake_bin.mkdir()
            run_dir = root / "run"
            run_dir.mkdir()
            privsep_dir = root / "privsep-sshd"
            if privsep_symlink:
                target_dir = root / "evil-target"
                target_dir.mkdir()
                privsep_dir.symlink_to(target_dir)
            etc_dir = root / "etc"
            (etc_dir / "ssh").mkdir(parents=True)
            (etc_dir / "sudoers.d").mkdir(parents=True)
            (etc_dir / "shadow").write_text("devuser:$6$hash:19000:0:99999:7:::\n", encoding="utf-8")
            (etc_dir / "ssh/ssh_host_ed25519_key").write_text("PRIVATE\n", encoding="utf-8")
            captured_cfg = root / "captured.conf"
            docker_socket = root / "docker.sock"
            if socket_check is not None:
                with socket.socket(socket.AF_UNIX) as sock:
                    sock.bind(str(docker_socket))
                _write_exec(
                    fake_bin / "setpriv",
                    "#!/bin/sh\n"
                    '[ "$*" = "--reuid=devuser --regid=1000 --init-groups --no-new-privs '
                    f'/usr/bin/test ! -w {docker_socket}" ] || exit 42\n'
                    f"exit {socket_check}\n",
                )

            # Symlink standard utilities except mocked id / sudo / sshd / ssh-keygen
            for tool in ("awk", "cat", "chmod", "cp", "kill", "mkdir", "mktemp", "mv", "printf", "rm", "rmdir", "sh"):
                found = shutil.which(tool)
                if found:
                    (fake_bin / tool).symlink_to(found)

            groups = "devuser docker staff" if docker_group else "devuser staff"
            _write_exec(
                fake_bin / "id",
                "#!/bin/sh\n"
                "if [ \"$#\" = 1 ] && [ \"$1\" = -u ]; then echo 0; exit 0; fi\n"
                "if [ \"$#\" = 2 ] && [ \"$1\" = -u ] && [ \"$2\" = devuser ]; then echo 1000; exit 0; fi\n"
                'if [ "$*" = "-g devuser" ]; then echo 1000; exit 0; fi\n'
                f'if [ "$*" = "-Gn devuser" ]; then echo "{groups}"; exit 0; fi\n'
                "exit 1\n",
            )
            _write_exec(
                fake_bin / "sudo",
                "#!/bin/sh\n"
                "echo 'User devuser is not allowed to run sudo on host.' >&2\n"
                "exit 1\n",
            )
            _write_exec(
                fake_bin / "ssh-keygen",
                "#!/bin/sh\n"
                "if [ \"$1\" = -y ]; then echo 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA'; exit 0; fi\n"
                "if [ \"$1\" = -l ]; then echo '256 SHA256:0123456789abcdef0123456789abcdef0123456789a test (ED25519)'; exit 0; fi\n"
                "exit 1\n",
            )
            sshd_body = [
                "#!/bin/sh",
                "mode=''",
                "cfg=''",
                "while [ $# -gt 0 ]; do",
                "  case \"$1\" in",
                "    -t) mode=test ;;",
                "    -D) mode=run ;;",
                "    -f) shift; cfg=\"$1\" ;;",
                "  esac",
                "  shift",
                "done",
            ]
            if fail_all_sshd_t:
                sshd_body.append("if [ \"$mode\" = test ]; then exit 255; fi")
            elif not modern_sshd:
                sshd_body.append(
                    "if [ \"$mode\" = test ]; then "
                    "if grep -qE '^(ChannelTimeout|UnusedConnectionTimeout) ' \"$cfg\"; then exit 255; fi; exit 0; fi"
                )
            else:
                sshd_body.append("if [ \"$mode\" = test ]; then exit 0; fi")
            sshd_body.append(f"cp \"$cfg\" '{captured_cfg}'")
            if pty_stop:
                sshd_body.append("exec sleep 12")
            sshd_body.append("exit 0")
            _write_exec(fake_bin / "sshd", "\n".join(sshd_body) + "\n")

            # Patch hardcoded /etc, /run, PATH only inside our temp copy for unprivileged test isolation.
            script_text = SCRIPT_PATH.read_text(encoding="utf-8")
            isolated = (
                script_text
                .replace("PATH=/usr/sbin:/usr/bin:/sbin:/bin", f"PATH={fake_bin}:/usr/bin:/bin")
                .replace("/etc/shadow", str(etc_dir / "shadow"))
                .replace("/etc/sudoers.d/99-orchestella-user", str(etc_dir / "sudoers.d/99-orchestella-user"))
                .replace("/etc/ssh/ssh_host_ed25519_key", str(etc_dir / "ssh/ssh_host_ed25519_key"))
                .replace("/run/orch-ssh.XXXXXXXX", str(run_dir / "orch-ssh.XXXXXXXX"))
                .replace("/run/sshd", str(privsep_dir))
                .replace("/var/run/docker.sock", str(root / "absent.sock"))
                .replace("/run/docker.sock", str(docker_socket))
            )
            isolated_script = root / "lan-ssh-session.sh"
            if lose_stop:
                isolated = isolated.replace("min 0 time 150", "min 0 time 6")
            isolated_script.write_text(isolated, encoding="utf-8", newline="\n")

            if pty_stop:
                import pty
                import select
                import time
                master, slave = pty.openpty()
                try:
                    with subprocess.Popen(["/bin/sh", "-s", "--", *args], stdin=slave, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE, text=True) as child:
                        try:
                            os.write(master, isolated.encode("ascii") + b"\n")
                            self.assertTrue(select.select([child.stdout], [], [], 4)[0])
                            self.assertEqual("\n", child.stdout.readline())
                            self.assertIn("ORCHSSH:HOST:", child.stdout.readline())
                            deadline = time.monotonic() + 3
                            while not captured_cfg.exists() and time.monotonic() < deadline:
                                time.sleep(0.01)
                            self.assertTrue(captured_cfg.exists())
                            if lose_stop:
                                for _ in range(4):
                                    time.sleep(0.25)
                                    os.write(master, b"ORCHSSH:ALIVE\n")
                                    self.assertIsNone(child.poll())
                            else:
                                os.write(master, b"ORCHSSH:STOP\n")
                            out, err = child.communicate(timeout=3)
                            res = subprocess.CompletedProcess(child.args, child.returncode, out, err)
                        finally:
                            if child.poll() is None:
                                child.kill()
                finally:
                    os.close(master)
                    os.close(slave)
            else:
                res = subprocess.run(
                    ["/bin/sh", str(isolated_script), *args],
                    capture_output=True,
                    text=True,
                    check=False,
                )
            cfg_text = captured_cfg.read_text(encoding="utf-8") if captured_cfg.exists() else ""
            leftovers = [p.name for p in run_dir.rglob("*")]
            privsep_mode = (
                stat.S_IMODE(privsep_dir.stat().st_mode)
                if privsep_dir.is_dir() and not privsep_dir.is_symlink()
                else None
            )
            return res.returncode, res.stdout, res.stderr, cfg_text, leftovers, privsep_mode

    def test_pty_stop_reaps_live_server_and_deletes_its_key(self) -> None:
        rc, _, err, _, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER], pty_stop=True)
        self.assertEqual(0, rc, err)
        self.assertEqual([], leftovers)

    def test_docker_admin_and_unknown_socket_permissions_fail_before_key_staging(self) -> None:
        args = ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER]
        for group, result in ((True, None), (False, 1), (False, 127)):
            with self.subTest(group=group, permission_check=result):
                rc, out, _, config, leftovers, _ = self._run_harness(
                    args, docker_group=group, socket_check=result)
                self.assertEqual(1, rc)
                self.assertIn("ORCHSSH:ERROR:docker", out)
                self.assertEqual("", config)
                self.assertEqual([], leftovers)

    def test_ordinary_account_with_docker_keeps_socket_forwarding_disabled(self) -> None:
        _, out, _, config, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER, "yes", "127.0.0.1:18080"],
            socket_check=0)
        self.assertIn("ORCHSSH:HOST:", out)
        self.assertIn("DenyGroups docker\n", config)
        self.assertIn("AllowStreamLocalForwarding no\n", config)
        self.assertIn("PermitOpen 127.0.0.1:18080\n", config)
        self.assertEqual([], leftovers)

    def test_lost_stop_expires_after_last_heartbeat_with_pty_still_open(self) -> None:
        rc, _, err, _, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER], pty_stop=True, lose_stop=True)
        self.assertEqual(1, rc, err)
        self.assertEqual([], leftovers)

    def test_modern_openssh_enables_channel_timeout_and_unused_connection_timeout(self) -> None:
        # 5-arg default (600s, DisableForwarding yes)
        rc, out, err, cfg, leftovers, privsep_mode = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER],
            modern_sshd=True,
        )
        self.assertEqual(1, rc, err)  # exits via refuse stopped after fake sshd exits
        self.assertIn("ORCHSSH:HOST:SHA256:", out)
        self.assertEqual(0o755, privsep_mode, "missing /run/sshd must be created with 0755")
        self.assertIn("\nDisableForwarding yes\n", cfg)
        self.assertIn("\nClientAliveInterval 20\n", cfg)
        self.assertIn("\nChannelTimeout *=600\n", cfg)
        self.assertIn("\nUnusedConnectionTimeout 600\n", cfg)
        self.assertEqual([], leftovers, "cleanup trap must remove all temp config/probe/compat files")

        # 6-arg custom idle (90s, no forwarding)
        rc, out, _, cfg, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER, "90"],
            modern_sshd=True,
        )
        self.assertIn("ORCHSSH:HOST:SHA256:", out)
        self.assertIn("\nChannelTimeout *=90\n", cfg)
        self.assertIn("\nUnusedConnectionTimeout 90\n", cfg)
        self.assertIn("\nDisableForwarding yes\n", cfg)
        self.assertEqual([], leftovers)

        # 8-arg forwarding + custom idle (1800s)
        rc, out, _, cfg, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER, "yes", "127.0.0.1:8080,127.0.0.1:3000", "1800"],
            modern_sshd=True,
        )
        self.assertIn("ORCHSSH:HOST:SHA256:", out)
        self.assertIn("\nAllowTcpForwarding local\n", cfg)
        self.assertIn("\nPermitOpen 127.0.0.1:8080\n", cfg)
        self.assertIn("\nPermitOpen 127.0.0.1:3000\n", cfg)
        self.assertIn("\nChannelTimeout *=1800\n", cfg)
        self.assertIn("\nUnusedConnectionTimeout 1800\n", cfg)
        self.assertEqual([], leftovers)

    def test_legacy_openssh_falls_back_to_client_alive_zero_and_tcp_keepalive(self) -> None:
        rc, out, _, cfg, leftovers, privsep_mode = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER, "60"],
            modern_sshd=False,
        )
        self.assertEqual(1, rc)
        self.assertIn("ORCHSSH:HOST:SHA256:", out)
        self.assertEqual(0o755, privsep_mode)
        self.assertNotIn("ChannelTimeout", cfg)
        self.assertNotIn("UnusedConnectionTimeout", cfg)
        self.assertNotIn("ClientAliveInterval 20", cfg)
        self.assertNotIn("ClientAliveCountMax 3", cfg)
        self.assertIn("\nClientAliveInterval 0\n", cfg)
        self.assertIn("\nTCPKeepAlive yes\n", cfg)
        self.assertEqual([], leftovers)

    def test_rejects_invalid_idle_timeout_symlink_privsep_and_broken_sshd_config(self) -> None:
        for bad_idle in ("59", "3601", "060", "abc", ""):
            rc, out, _, cfg, leftovers, _ = self._run_harness(
                ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER, bad_idle],
                modern_sshd=True,
            )
            self.assertEqual(1, rc)
            self.assertIn("ORCHSSH:ERROR:request", out)
            self.assertEqual("", cfg)
            self.assertEqual([], leftovers)

        rc, out, _, cfg, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER],
            modern_sshd=True,
            privsep_symlink=True,
        )
        self.assertEqual(1, rc)
        self.assertIn("ORCHSSH:ERROR:service", out)
        self.assertEqual("", cfg)
        self.assertEqual([], leftovers)

        rc, out, _, cfg, leftovers, _ = self._run_harness(
            ["devuser", TEST_KEY, "127.0.0.1", "25000", TEST_MARKER],
            fail_all_sshd_t=True,
        )
        self.assertEqual(1, rc)
        self.assertIn("ORCHSSH:ERROR:config", out)
        self.assertEqual("", cfg)
        self.assertEqual([], leftovers)


if __name__ == "__main__":
    unittest.main()
