import io
import json
import os
import shutil
import stat
import struct
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

SCRIPT_PATH = Path(__file__).resolve().parent / "build_ubuntu_2404_uml_rootfs.sh"
LOCK_PATH = Path(__file__).resolve().parent / "ubuntu-24.04.5-uml-arm64-rootfs.lock.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
ARTIFACTS_DIR = REPO_ROOT.parent / "artifacts" / "distro-rootfs"


def _minimal_arm64_elf() -> bytes:
    # Minimal ELF64 LE ET_EXEC EM_AARCH64 (183) header
    e_ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    header = struct.pack("<HHIQQQIHHHHHH", 2, 183, 1, 0x400000, 64, 0, 0, 64, 56, 0, 0, 0, 0)
    return e_ident + header


def _add_dir(tf: tarfile.TarFile, name: str, mode: int = 0o755) -> None:
    ti = tarfile.TarInfo(name)
    ti.type = tarfile.DIRTYPE
    ti.mode = mode
    tf.addfile(ti)


def _add_symlink(tf: tarfile.TarFile, name: str, target: str) -> None:
    ti = tarfile.TarInfo(name)
    ti.type = tarfile.SYMTYPE
    ti.linkname = target
    ti.mode = 0o777
    tf.addfile(ti)


def _add_file(tf: tarfile.TarFile, name: str, data: bytes, mode: int = 0o644) -> None:
    ti = tarfile.TarInfo(name)
    ti.type = tarfile.REGTYPE
    ti.size = len(data)
    ti.mode = mode
    tf.addfile(ti, io.BytesIO(data))


def _make_synthetic_ubuntu_base(dest: Path, include_init: bool) -> None:
    elf = _minimal_arm64_elf()
    with tarfile.open(dest, "w:gz") as tf:
        for d in ("usr", "usr/bin", "usr/sbin", "usr/lib", "usr/lib/systemd", "etc", "var", "var/lib", "var/lib/dpkg"):
            _add_dir(tf, d)
        _add_symlink(tf, "bin", "usr/bin")
        _add_symlink(tf, "lib", "usr/lib")
        _add_symlink(tf, "sbin", "usr/sbin")
        _add_file(tf, "usr/bin/tar", elf, 0o755)
        _add_file(tf, "usr/bin/dpkg", elf, 0o755)
        _add_file(
            tf,
            "etc/os-release",
            b'ID=ubuntu\nVERSION_ID="24.04"\nVERSION_CODENAME=noble\n',
            0o644,
        )
        _add_file(
            tf,
            "var/lib/dpkg/status",
            b"Package: base-files\nStatus: install ok installed\nArchitecture: arm64\nVersion: 13ubuntu10\n\n",
            0o644,
        )
        if include_init:
            _add_file(tf, "usr/lib/systemd/systemd", elf, 0o755)
            _add_symlink(tf, "usr/sbin/init", "../lib/systemd/systemd")


class UbuntuRootfsDerivationTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "posix", "build_ubuntu_2404_uml_rootfs.sh requires POSIX shell")
    def test_inspect_distinguishes_bootable_base_and_missing_init_base(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            bootable = tmp_dir / "bootable.tar.gz"
            no_init = tmp_dir / "no-init.tar.gz"
            _make_synthetic_ubuntu_base(bootable, include_init=True)
            _make_synthetic_ubuntu_base(no_init, include_init=False)

            res_boot = subprocess.run(
                [str(SCRIPT_PATH), "--inspect-only", str(bootable)],
                check=True,
                capture_output=True,
                text=True,
            )
            boot_report = json.loads(res_boot.stdout.strip())
            self.assertTrue(boot_report["usrmerge"])
            self.assertTrue(boot_report["tar_arm64_elf"])
            self.assertTrue(boot_report["dpkg_arm64_elf"])
            self.assertTrue(boot_report["dpkg_status_valid"])
            self.assertTrue(boot_report["init_present"])
            self.assertFalse(boot_report["requires_derivation"])

            res_no_init = subprocess.run(
                [str(SCRIPT_PATH), "--inspect-only", str(no_init)],
                check=True,
                capture_output=True,
                text=True,
            )
            no_init_report = json.loads(res_no_init.stdout.strip())
            self.assertTrue(no_init_report["usrmerge"])
            self.assertFalse(no_init_report["init_present"])
            self.assertTrue(no_init_report["requires_derivation"])

    @unittest.skipUnless(os.name == "posix" and os.geteuid() == 0, "requires Linux root for GPG/chroot/xattr checks")
    def test_rejects_bad_gpg_signature_or_checksum_tamper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            stage = tmp_dir / "stage"
            stage.mkdir()
            (stage / "SHA256SUMS").write_text("0" * 64 + " *ubuntu-base-24.04.5-base-arm64.tar.gz\n", encoding="utf-8")
            (stage / "SHA256SUMS.gpg").write_bytes(b"not-a-valid-gpg-signature")
            (stage / "ubuntu-base-24.04.5-base-arm64.tar.gz").write_bytes(b"corrupt")
            out_tar = tmp_dir / "out.tar.gz"

            proc = subprocess.run(
                [str(SCRIPT_PATH), "--input-dir", str(stage), "--output", str(out_tar)],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertFalse(out_tar.exists())

    def test_lock_manifest_matches_canonical_pin_and_excludes_debian_or_insecure_apt(self) -> None:
        if not LOCK_PATH.is_file():
            self.skipTest("lock file not yet generated")
        lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
        base = lock["upstream_canonical_base"]
        self.assertEqual("ubuntu-base-24.04.5-base-arm64.tar.gz", base["file_name"])
        self.assertEqual(29_936_675, base["size_bytes"])
        self.assertEqual(
            "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
            base["sha256"],
        )
        self.assertEqual("843938DF228D22F7B3742BC0D94AA3F0EFE21092", base["gpg_signing_key_fpr"])
        self.assertFalse(base["inspection"]["init_present"])
        self.assertTrue(base["inspection"]["requires_derivation"])

        deriv = lock["derivation"]
        self.assertEqual("http://ports.ubuntu.com/ubuntu-ports/", deriv["apt_uri"])
        self.assertEqual("/usr/share/keyrings/ubuntu-archive-keyring.gpg", deriv["signed_by"])
        self.assertIn("systemd-sysv", deriv["requested_packages"])
        self.assertIn("ubuntu", deriv["removed_default_users"])

        derived = lock["derived_rootfs"]
        self.assertEqual("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz", derived["file_name"])
        self.assertGreater(derived["size_bytes"], 30_000_000)
        pkg_map = {p["package"]: p for p in derived["packages"]}
        self.assertIn("systemd-sysv", pkg_map)
        self.assertIn("dbus", pkg_map)
        self.assertIn("ca-certificates", pkg_map)
        self.assertIn("sudo", pkg_map)
        self.assertNotIn("curl", pkg_map)
        self.assertNotIn("systemd-resolved", pkg_map)
        for pkg in ("systemd-sysv", "dbus", "sudo"):
            self.assertEqual("arm64", pkg_map[pkg]["architecture"])

    @unittest.skipUnless(os.name == "posix" and os.geteuid() == 0, "requires POSIX root for numeric UID/GID, ACL, xattr, and atomic publish fixture")
    def test_pax_hardlink_symlink_acl_xattr_and_atomic_publish_across_apt_and_alpine_formats(self) -> None:
        if not shutil.which("tar"):
            self.skipTest("tar not installed")
        # Exercise identical PAX preservation (hardlink, symlink, UID/GID, mode, POSIX ACL, xattr/caps)
        # and atomic .part -> target publication for .tar.xz (Debian), .tar.gz (Ubuntu), and .tar.gz (Alpine).
        for fmt_name, compression in (("debian-xz", "xz"), ("ubuntu-gz", "gz"), ("alpine-gz", "gz")):
            with self.subTest(fmt=fmt_name), tempfile.TemporaryDirectory() as tmp:
                tmp_dir = Path(tmp)
                src = tmp_dir / "src"
                dst = tmp_dir / "dst"
                src.mkdir()
                dst.mkdir()

                real_file = src / "bin-target"
                real_file.write_bytes(b"payload-" + fmt_name.encode("ascii"))
                os.chown(real_file, 1000, 1000)
                os.chmod(real_file, 0o750)

                hardlink = src / "bin-hardlink"
                os.link(real_file, hardlink)

                symlink = src / "bin-symlink"
                os.symlink("bin-target", symlink)

                if shutil.which("setfacl"):
                    subprocess.run(["setfacl", "-m", "u:1001:r--", str(real_file)], check=True)
                if shutil.which("setfattr"):
                    subprocess.run(["setfattr", "-n", "user.orchestella", "-v", fmt_name, str(real_file)], check=True)

                archive = tmp_dir / f"{fmt_name}.tar.{compression}"
                tar_flag = "-J" if compression == "xz" else "-z"
                subprocess.run(
                    [
                        "tar",
                        "--numeric-owner",
                        "--acls",
                        "--xattrs",
                        "--xattrs-include=*",
                        tar_flag,
                        "-cf",
                        str(archive),
                        "-C",
                        str(src),
                        ".",
                    ],
                    check=True,
                )

                part_dir = tmp_dir / "publish.part"
                part_dir.mkdir()
                subprocess.run(
                    [
                        "tar",
                        "--numeric-owner",
                        "-xpf",
                        str(archive),
                        "--acls",
                        "--xattrs",
                        "--xattrs-include=*",
                        "--keep-directory-symlink",
                        "-C",
                        str(part_dir),
                    ],
                    check=True,
                )
                target_dir = dst / "published"
                os.replace(part_dir, target_dir)
                self.assertFalse(part_dir.exists())

                out_file = target_dir / "bin-target"
                out_hard = target_dir / "bin-hardlink"
                out_sym = target_dir / "bin-symlink"
                st_file = os.stat(out_file)
                st_hard = os.stat(out_hard)
                self.assertEqual(1000, st_file.st_uid)
                self.assertEqual(1000, st_file.st_gid)
                self.assertEqual(0o750, stat.S_IMODE(st_file.st_mode))
                self.assertEqual(st_file.st_ino, st_hard.st_ino)
                self.assertTrue(out_sym.is_symlink())
                self.assertEqual("bin-target", os.readlink(out_sym))
                if shutil.which("getfattr"):
                    xattr_out = subprocess.check_output(
                        ["getfattr", "-n", "user.orchestella", "--only-values", str(out_file)],
                        text=True,
                    )
                    self.assertEqual(fmt_name, xattr_out)
                if shutil.which("getfacl"):
                    acl_out = subprocess.check_output(["getfacl", "-n", str(out_file)], text=True)
                    self.assertIn("user:1001:r--", acl_out)


if __name__ == "__main__":
    unittest.main()
