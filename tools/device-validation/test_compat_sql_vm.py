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
            files = ["init", "lib", "member.gz"]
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
            self.assertEqual(guest.returncode, 0, guest.stdout[-1024:])
            self.assertIn(b"COMPAT_SQL_VM_OK", guest.stdout.splitlines(), guest.stdout[-1024:])


if __name__ == "__main__":
    unittest.main()
