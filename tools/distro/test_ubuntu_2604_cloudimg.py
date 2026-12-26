"""Offline tests for Ubuntu 26.04.1 LTS (resolute) cloudimg identity and coexistence."""

from __future__ import annotations

import hashlib
import io
import json
import os
import struct
import tarfile
import tempfile
import unittest
from pathlib import Path

import verify_ubuntu_2604_cloudimg as verifier

HERE = Path(__file__).resolve().parent
LOCK_2404 = HERE / "ubuntu-24.04.5-uml-arm64-rootfs.lock.json"
LOCK_2604 = HERE / "ubuntu-26.04.1-uml-arm64-rootfs.lock.json"
REPO_ROOT = HERE.parents[1]
LOCAL_CLOUDIMG = (
    Path(os.environ.get("ORCHESTELLA_ARTIFACTS", REPO_ROOT.parent / "artifacts"))
    / "distro-rootfs"
    / "uml-trials-r12"
    / "sources"
    / "ubuntu-26.04-server-cloudimg-arm64-root.tar.xz"
)
R12_TRIAL_GZIP_SHA256 = "23f5a0462eaf2b9c30b63c8a118bd68e613d637f2347d35057f70693a4d8f935"
R12_TRIAL_RAW_SHA256 = "5cd9eda8ee00df3f08ac72522ee994b7d4157f9e18d4b17887231326c7ffa032"


def _minimal_arm64_elf() -> bytes:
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


def _make_synthetic_ubuntu_cloudimg(
    dest: Path,
    *,
    compression: str = "xz",
    version_id: str = "26.04",
    pretty_name: str = "Ubuntu 26.04.1 LTS",
    codename: str = "resolute",
    ubuntu_sources: bytes | None = None,
    include_init: bool = True,
    include_ssh_host_key: bool = False,
    machine_id: bytes = b"",
    include_default_user: bool = False,
    include_ca: bool = True,
    include_keyring: bool = True,
) -> tuple[int, str]:
    elf = _minimal_arm64_elf()
    if ubuntu_sources is None:
        ubuntu_sources = (
            b"Types: deb\n"
            b"URIs: http://archive.ubuntu.com/ubuntu/\n"
            b"Suites: resolute resolute-updates resolute-backports\n"
            b"Components: main universe restricted multiverse\n"
            b"Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n\n"
            b"Types: deb\n"
            b"URIs: http://security.ubuntu.com/ubuntu/\n"
            b"Suites: resolute-security\n"
            b"Components: main universe restricted multiverse\n"
            b"Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n"
        )
    mode = f"w:{compression}"
    with tarfile.open(dest, mode) as tf:
        for d in (
            "usr",
            "usr/bin",
            "usr/sbin",
            "usr/lib",
            "usr/lib/systemd",
            "usr/share",
            "usr/share/keyrings",
            "etc",
            "etc/apt",
            "etc/apt/sources.list.d",
            "etc/ssh",
            "etc/ssl",
            "etc/ssl/certs",
            "var",
            "var/lib",
            "var/lib/dpkg",
        ):
            _add_dir(tf, d)
        _add_symlink(tf, "bin", "usr/bin")
        _add_symlink(tf, "lib", "usr/lib")
        _add_symlink(tf, "sbin", "usr/sbin")
        _add_file(tf, "usr/bin/tar", elf, 0o755)
        _add_file(tf, "usr/bin/dpkg", elf, 0o755)
        _add_file(
            tf,
            "usr/lib/os-release",
            (
                f'PRETTY_NAME="{pretty_name}"\n'
                f'ID=ubuntu\n'
                f'VERSION_ID="{version_id}"\n'
                f'VERSION_CODENAME={codename}\n'
                f'UBUNTU_CODENAME={codename}\n'
            ).encode("utf-8"),
        )
        _add_file(tf, "etc/apt/sources.list.d/ubuntu.sources", ubuntu_sources)
        _add_file(tf, "etc/machine-id", machine_id)
        passwd = b"root:x:0:0:root:/root:/bin/bash\n"
        if include_default_user:
            guest_user = "ubuntu"
            guest_home = f"/home/{guest_user}"
            passwd += f"{guest_user}:x:1000:1000:Ubuntu:{guest_home}:/bin/bash\n".encode("ascii")
        _add_file(tf, "etc/passwd", passwd)
        _add_file(
            tf,
            "var/lib/dpkg/status",
            (
                b"Package: systemd-sysv\nStatus: install ok installed\nArchitecture: arm64\nVersion: 259.9-0ubuntu0.1\n\n"
                b"Package: apt\nStatus: install ok installed\nArchitecture: arm64\nVersion: 3.2.2ubuntu0.1\n\n"
            ),
        )
        if include_init:
            _add_file(tf, "usr/lib/systemd/systemd", elf, 0o755)
            _add_symlink(tf, "usr/sbin/init", "../lib/systemd/systemd")
        if include_ssh_host_key:
            _add_file(tf, "etc/ssh/ssh_host_ed25519_key", b"baked-key", 0o600)
        if include_ca:
            _add_file(tf, "etc/ssl/certs/ca-certificates.crt", b"-----BEGIN CERTIFICATE-----\n")
        if include_keyring:
            _add_file(tf, "usr/share/keyrings/ubuntu-archive-keyring.gpg", b"gpg-keyring")
    raw = dest.read_bytes()
    return len(raw), hashlib.sha256(raw).hexdigest()


class Ubuntu2604CloudimgTest(unittest.TestCase):
    def test_parse_ubuntu_codename_rejects_unknown_and_separates_resolute_from_noble(self) -> None:
        self.assertEqual("noble", verifier.parse_ubuntu_codename(None))
        self.assertEqual("noble", verifier.parse_ubuntu_codename(""))
        self.assertEqual("noble", verifier.parse_ubuntu_codename("latest"))
        self.assertEqual("noble", verifier.parse_ubuntu_codename("24.04"))
        self.assertEqual("noble", verifier.parse_ubuntu_codename("24.04.5"))
        self.assertEqual("noble", verifier.parse_ubuntu_codename("noble"))
        self.assertEqual("jammy", verifier.parse_ubuntu_codename("22.04"))
        self.assertEqual("jammy", verifier.parse_ubuntu_codename("jammy"))
        self.assertEqual("resolute", verifier.parse_ubuntu_codename("26.04"))
        self.assertEqual("resolute", verifier.parse_ubuntu_codename("26.04.1"))
        self.assertEqual("resolute", verifier.parse_ubuntu_codename("resolute"))

        for bad in ("25.04", "26.10", "20.04", "99.04", "unknown", "focal", "26.04 noble", "24.04 resolute"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                verifier.parse_ubuntu_codename(bad)

    def test_lock_separates_2604_cloudimg_from_2404_derived_and_r12_ext4_trial(self) -> None:
        lock24 = json.loads(LOCK_2404.read_text(encoding="utf-8"))
        lock26 = json.loads(LOCK_2604.read_text(encoding="utf-8"))

        self.assertEqual("ubuntu", lock26["distro_id"])
        self.assertEqual("26.04.1", lock26["version"])
        self.assertEqual("resolute", lock26["codename"])
        self.assertEqual("aarch64", lock26["architecture"])
        self.assertEqual("full-smp-arm64", lock26["kernel_profile"])
        self.assertEqual("FULL_PROFILE_4K_OPT_IN", lock26["public_admission"])
        self.assertEqual("pinned-https-or-local", lock26["delivery_mode"])
        self.assertEqual(4096, lock26["required_host_page_size_bytes"])
        self.assertEqual("https://archive.ubuntu.com/ubuntu/", lock26["apt_policy"]["primary_uri"])
        self.assertEqual("https://security.ubuntu.com/ubuntu/", lock26["apt_policy"]["security_uri"])
        self.assertIsNone(lock26["redistributable_release_asset"])

        raw = lock26["upstream_cloudimg"]
        self.assertEqual("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", raw["file_name"])
        self.assertEqual("https://cloud-images.ubuntu.com/releases/resolute/release-20261212/" + raw["file_name"],
                         raw["url"])
        self.assertEqual(241_502_076, raw["size_bytes"])
        self.assertEqual(
            "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335",
            raw["sha256"],
        )
        self.assertEqual("tar.xz", raw["archive_format"])
        self.assertNotEqual(R12_TRIAL_GZIP_SHA256, raw["sha256"])
        self.assertNotEqual(R12_TRIAL_RAW_SHA256, raw["sha256"])
        self.assertFalse(raw["url"].startswith("https://github.com/Nyzeep/"))

        apt = lock26["apt_policy"]
        self.assertEqual("deb822", apt["format"])
        self.assertEqual("/etc/apt/sources.list.d/ubuntu.sources", apt["config_path"])
        self.assertEqual("/usr/share/keyrings/ubuntu-archive-keyring.gpg", apt["signed_by"])
        self.assertIn("resolute", apt["suites"])
        self.assertNotIn("noble", apt["suites"])

        verifier.check_coexistence(lock24, lock26)

    def test_opt_in_rejects_other_profiles_unknown_page_sizes_and_changed_publishers(self) -> None:
        old = json.loads(LOCK_2404.read_text(encoding="utf-8"))
        current = json.loads(LOCK_2604.read_text(encoding="utf-8"))
        for key, value in (("kernel_profile", "fast-up-arm64"), ("required_host_page_size_bytes", None),
                           ("required_host_page_size_bytes", 16384), ("public_admission", "DEFAULT")):
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                verifier.check_coexistence(old, {**current, key: value})
        for key, value in (("trust_fingerprint", ""), ("url", "https://example.invalid/root.tar.xz"),
                           ("local_sha256sums_lists_exact_digest", False)):
            seed = {**current["upstream_cloudimg"], key: value}
            with self.subTest(key=key), self.assertRaises(ValueError):
                verifier.check_coexistence(old, {**current, "upstream_cloudimg": seed})

    def test_inspect_accepts_valid_resolute_tar_xz_and_rejects_bad_identity_or_apt(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            good = root / "ubuntu-26.04-server-cloudimg-arm64-root.tar.xz"
            size, digest = _make_synthetic_ubuntu_cloudimg(good)
            report = verifier.inspect_cloudimg(good)
            self.assertTrue(report["ok"])
            self.assertEqual("resolute", report["codename"])
            self.assertTrue(report["init_present"])
            self.assertTrue(report["deb822_signed_by"])
            self.assertFalse(report["requires_derivation"])

            spec = {
                "file_name": good.name,
                "size_bytes": size,
                "sha256": digest,
                "archive_format": "tar.xz",
                "codename": "resolute",
            }
            verifier.verify_cloudimg_file(good, spec)

            # Reject .part download file.
            part = root / "ubuntu-26.04-server-cloudimg-arm64-root.tar.xz.part"
            part.write_bytes(good.read_bytes())
            with self.assertRaises(ValueError):
                verifier.verify_cloudimg_file(part, spec)

            # Reject wrong digest / corrupted byte.
            bad_digest = root / "ubuntu-26.04-corrupt.tar.xz"
            data = bytearray(good.read_bytes())
            data[-1] ^= 0xFF
            bad_digest.write_bytes(data)
            with self.assertRaises(ValueError):
                verifier.verify_cloudimg_file(bad_digest, spec)

            # Reject 24.04 noble tarball disguised as 26.04.1 resolute.
            noble = root / "noble.tar.gz"
            _make_synthetic_ubuntu_cloudimg(
                noble,
                compression="gz",
                version_id="24.04",
                pretty_name="Ubuntu 24.04.5 LTS",
                codename="noble",
                ubuntu_sources=(
                    b"Types: deb\nURIs: http://ports.ubuntu.com/ubuntu-ports/\n"
                    b"Suites: noble noble-updates noble-security\n"
                    b"Components: main restricted universe multiverse\n"
                    b"Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n"
                ),
            )
            noble_report = verifier.inspect_cloudimg(noble)
            self.assertFalse(noble_report["ok"])
            self.assertIn("codename_mismatch", noble_report["errors"])
            self.assertIn("noble_suite_detected", noble_report["errors"])

            # Reject insecure APT directive / missing Signed-By / baked ssh host key / non-empty machine-id.
            insecure = root / "insecure.tar.xz"
            _make_synthetic_ubuntu_cloudimg(
                insecure,
                ubuntu_sources=(
                    b"Types: deb\nURIs: http://archive.ubuntu.com/ubuntu/\n"
                    b"Suites: resolute\nComponents: main\nTrusted: yes\n"
                ),
            )
            ins_report = verifier.inspect_cloudimg(insecure)
            self.assertFalse(ins_report["ok"])
            self.assertIn("insecure_apt_directive", ins_report["errors"])
            self.assertIn("missing_signed_by", ins_report["errors"])

            dirty = root / "dirty.tar.xz"
            _make_synthetic_ubuntu_cloudimg(
                dirty,
                include_ssh_host_key=True,
                machine_id=b"1234\n",
                include_default_user=True,
            )
            dirty_report = verifier.inspect_cloudimg(dirty)
            self.assertFalse(dirty_report["ok"])
            self.assertIn("baked_ssh_host_key", dirty_report["errors"])
            self.assertIn("non_empty_machine_id", dirty_report["errors"])
            self.assertIn("default_ubuntu_user_present", dirty_report["errors"])

    def test_coexistence_rejects_digest_filename_or_suite_collision(self) -> None:
        lock24 = json.loads(LOCK_2404.read_text(encoding="utf-8"))
        lock26 = json.loads(LOCK_2604.read_text(encoding="utf-8"))

        bad_digest = json.loads(json.dumps(lock26))
        bad_digest["upstream_cloudimg"]["sha256"] = lock24["derived_rootfs"]["sha256"]
        with self.assertRaises(ValueError):
            verifier.check_coexistence(lock24, bad_digest)

        bad_name = json.loads(json.dumps(lock26))
        bad_name["upstream_cloudimg"]["file_name"] = lock24["derived_rootfs"]["file_name"]
        with self.assertRaises(ValueError):
            verifier.check_coexistence(lock24, bad_name)

        bad_suite = json.loads(json.dumps(lock26))
        bad_suite["apt_policy"]["suites"] = ["noble", "noble-updates"]
        with self.assertRaises(ValueError):
            verifier.check_coexistence(lock24, bad_suite)

        reused_r12 = json.loads(json.dumps(lock26))
        reused_r12["upstream_cloudimg"]["sha256"] = R12_TRIAL_GZIP_SHA256
        with self.assertRaises(ValueError):
            verifier.check_coexistence(lock24, reused_r12)

    @unittest.skipUnless(LOCAL_CLOUDIMG.is_file(), "local Ubuntu 26.04.1 cloudimg cache absent")
    def test_local_cached_ubuntu_2604_cloudimg_matches_lock_metadata(self) -> None:
        lock26 = json.loads(LOCK_2604.read_text(encoding="utf-8"))
        verifier.verify_cloudimg_file(LOCAL_CLOUDIMG, lock26["upstream_cloudimg"])


if __name__ == "__main__":
    unittest.main()
