"""Offline ARM64 dynamic applications and seccomp test, also on x86-64.

Run with ORCHESTELLA_COMPAT_BIN_DIR pointing at trusted NDK CMake outputs:
    python3 -B tools/device-validation/test_compat_sql_vm.py -v

Requires qemu-system-aarch64, the pinned project Image, GNU cpio, AArch64
cross GCC with static libc, and AArch64 binutils. No Android device, root,
host mounts, persistent guest disk, network or qemu-user emulation involved.
ORCHESTELLA_COMPAT_KERNEL may point to a cached Image with the same manifest digest.
"""

import gzip
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


BIN_DIR = os.environ.get("ORCHESTELLA_COMPAT_BIN_DIR")


@unittest.skipUnless(BIN_DIR and sys.platform == "linux", "needs the opt-in Linux ARM64 VM fixture")
class CompatSqlVmTest(unittest.TestCase):
    def test_restricted_workers_map_only_their_own_dependencies_before_reading(self):
        here = Path(__file__).resolve().parent
        assets = here.parents[1] / "app/src/main/assets"
        kernel = Path(os.environ.get("ORCHESTELLA_COMPAT_KERNEL", assets / "Image"))
        manifest = (assets / "runtime-artifacts-v1.sha256").read_text(encoding="utf-8")
        digest = hashlib.sha256(kernel.read_bytes()).hexdigest()
        self.assertIn(f"{digest}  Image", manifest.splitlines())
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            (root / "lib").mkdir()
            subprocess.run(["aarch64-linux-gnu-gcc", "-O2", "-static", "-Wall", "-Wextra", "-Werror",
                            here / "compat_sql_vm_init.c", "-o", root / "init"], check=True)
            # Each member expands to 32 KiB, including NULs and all byte values.
            # The guest joins members to exercise the exact limit and overflow.
            (root / "member.gz").write_bytes(gzip.compress(bytes(range(256)) * 128, mtime=0))
            # Use the displayed command text, fixing only the random directory suffix.
            # wlclient needs a real compositor and has its own integration suite.
            source = assets.parents[1] / "debug/java/io/github/nyzeep/orchestella/compat/CompatLinuxApps.kt"
            guide = source.read_text(encoding="utf-8").split("fun sampleProjectGuide(): String =", 1)[1]
            commands = [line.strip() for line in guide.split('""".trim()', 1)[0].splitlines()
                        if line.startswith("   ")]
            self.assertEqual(commands.pop(), "wlclient")
            self.assertEqual(commands[0], "mkdir mdproj")
            self.assertFalse(any(cmd.startswith(("rm ", "rmdir ")) for cmd in commands))
            (root / "sample").write_text("\n".join(commands) + "\n", encoding="utf-8")
            files = ["init", "lib", "member.gz", "sample"]
            for tool in ("musl", "sql", "sqlite", "zlib", "zlibio", "crc32", "gzip", "gunzip", "gzstream", "json",
                         "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
                         "lua54", "lua54cli", "minigzip", "md4c", "md2html", "wlclient",
                         "compat", "wc", "lua"):
                name = f"liborchestella_{tool}.so"
                target = root / "lib" / name
                subprocess.run(["aarch64-linux-gnu-strip", "-s", "-o", target, Path(BIN_DIR) / name], check=True)
                target.chmod(0o755)
                files.append("lib/" + name)
            ramdisk = root / "initramfs.cpio"
            with ramdisk.open("wb") as archive:
                subprocess.run(["cpio", "--quiet", "-o", "-H", "newc", "--owner=0:0"],
                               cwd=root, input=("\n".join(files) + "\n").encode(), stdout=archive, check=True)
            guest = subprocess.run([
                "qemu-system-aarch64", "-machine", "virt", "-cpu", "cortex-a72", "-m", "512",
                "-kernel", kernel, "-initrd", ramdisk, "-nic", "none", "-no-reboot", "-nographic",
                "-monitor", "none", "-append", "console=ttyAMA0 rdinit=/init quiet panic=-1",
            ], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=40)
            if "-v" in sys.argv or "--verbose" in sys.argv:
                # Guest init only emits the fixed, non-user test workload.
                print(guest.stdout.decode("utf-8", errors="replace"), flush=True)
            self.assertEqual(guest.returncode, 0, guest.stdout[-1024:])
            for size in (65535, 65536, 65537, 262144, 1048576, 4194304):
                self.assertIn(f"ARM64_ROUNDTRIP bytes={size} ".encode(), guest.stdout)
                if "-v" in sys.argv or "--verbose" in sys.argv:
                    # The guest checks memcmp after decompression and broker readback.
                    source = (b"ABCDEFGHIJKLMNOPQRSTUVWXYZ" * (size // 26 + 1))[:size]
                    print(f"fixture bytes={size} sha256={hashlib.sha256(source).hexdigest()}")
            self.assertIn(b"ARM64_OUTPUT_REJECTED bytes=4194305", guest.stdout.splitlines())
            self.assertIn(b"PROJECT_UTF8_OK bytes=6 rejected=6", guest.stdout.splitlines())
            self.assertIn(b"PROJECT_PATH_OK bytes=1797 cd=1 edit=1", guest.stdout.splitlines())
            self.assertIn(b"PROJECT_ALIAS_LIST_OK cancelled=1 next=1", guest.stdout.splitlines())
            self.assertIn(b"PROJECT_NATIVE_PARITY_OK bytes=2097159", guest.stdout.splitlines())
            self.assertIn(b"COMPAT_SQL_VM_OK", guest.stdout.splitlines(), guest.stdout[-1024:])


if __name__ == "__main__":
    unittest.main()
