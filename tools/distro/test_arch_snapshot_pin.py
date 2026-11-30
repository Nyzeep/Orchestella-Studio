import gzip
import hashlib
import io
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

import verify_arch_snapshot_pin as arch_pin


def fixture_tarball(path: Path, *, policy_override: bytes = b"") -> None:
    entries = {
        "usr/lib/os-release": b"NAME=Arch Linux ARM\nID=archarm\n",
        "etc/passwd": b"alpm:x:970:970:package downloader:/:/usr/bin/nologin\n",
        "etc/machine-id": b"",
        "etc/pacman.conf": (
            b"[options]\nArchitecture = aarch64\nDownloadUser = alpm\n"
            b"SigLevel = Required DatabaseOptional\nLocalFileSigLevel = Optional\n"
            b"#DisableSandboxFilesystem\n#DisableSandboxSyscalls\n"
            + policy_override
            + b"[core]\nInclude = /etc/pacman.d/mirrorlist\n"
        ),
        "etc/pacman.d/mirrorlist": b"Server = http://mirror.archlinuxarm.org/$arch/$repo\n",
        "usr/bin/pacman": b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00",
        "usr/lib/systemd/systemd": b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00",
        "usr/share/pacman/keyrings/archlinuxarm.gpg": b"fixture-keyring-marker",
    }
    for name, version in {
        "archlinuxarm-keyring": "20240419-2",
        "pacman": "7.1-2",
        "systemd": "261-1",
    }.items():
        entries[f"var/lib/pacman/local/{name}-{version}/desc"] = (
            f"%NAME%\n{name}\n\n%VERSION%\n{version}\n\n%VALIDATION%\npgp\n"
        ).encode()

    with path.open("wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode="w", format=tarfile.PAX_FORMAT) as archive:
            for name, payload in entries.items():
                entry = tarfile.TarInfo(name)
                entry.size = len(payload)
                archive.addfile(entry, io.BytesIO(payload))
            init = tarfile.TarInfo("usr/bin/init")
            init.type = tarfile.SYMTYPE
            init.linkname = "../lib/systemd/systemd"
            archive.addfile(init)


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


@unittest.skipUnless(shutil.which("gpg"), "requires GnuPG")
class ArchSnapshotPinTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.fixture_dir = Path(temporary.name)
        home = cls.fixture_dir / "signing-home"
        home.mkdir(mode=0o700)
        cls.gpg = ["gpg", "--no-options", "--homedir", home.name, "--batch", "--no-tty"]
        # Fix the fixture date so the test behaves consistently at midnight and across hosts.
        cls.fixture_time = ["--faked-system-time", "946684800!"]
        subprocess.run(
            cls.gpg + cls.fixture_time + [
                "--pinentry-mode", "loopback", "--passphrase", "", "--quick-generate-key",
                "Arch snapshot test signer", "rsa2048", "sign", "0",
            ],
            cwd=cls.fixture_dir, check=True, capture_output=True,
        )
        keys = subprocess.check_output(
            cls.gpg + ["--with-colons", "--list-keys"], cwd=cls.fixture_dir,
            text=True, stderr=subprocess.DEVNULL,
        )
        fingerprint = next(line.split(":")[9] for line in keys.splitlines() if line.startswith("fpr:"))
        cls.signer = fingerprint
        cls.keyring = cls.fixture_dir / "test-keyring.gpg"
        cls.keyring.write_bytes(subprocess.check_output(cls.gpg + ["--export", fingerprint], cwd=cls.fixture_dir))

        cls.tarball = cls.fixture_dir / arch_pin.ARCH_PIN.file_name
        cls.signature = cls.tarball.with_suffix(".gz.sig")
        fixture_tarball(cls.tarball)
        cls._sign(cls.tarball, cls.signature)
        cls.pin = replace(
            arch_pin.ARCH_PIN,
            size_bytes=cls.tarball.stat().st_size,
            sha256=sha256(cls.tarball),
            signature_sha256=sha256(cls.signature),
            keyring_sha256=sha256(cls.keyring),
            signer_fingerprint=fingerprint,
            upstream_signed_on="2000-01-01",
        )

    @classmethod
    def _sign(cls, tarball: Path, signature: Path) -> None:
        signed = subprocess.run(
            cls.gpg + cls.fixture_time + [
                "--local-user", cls.signer, "--pinentry-mode", "loopback", "--passphrase", "",
                "--output", signature.name, "--detach-sign", tarball.name,
            ],
            cwd=cls.fixture_dir, capture_output=True, encoding="utf-8", errors="replace",
        )
        if signed.returncode:
            raise RuntimeError(f"Fixture signing failed: {signed.stderr}")

    def test_signed_tarball_produces_repeatable_snapshot_lock(self) -> None:
        lock = arch_pin.verify_snapshot(self.tarball, self.signature, self.keyring, pin=self.pin)
        self.assertEqual(lock, arch_pin.verify_snapshot(self.tarball, self.signature, self.keyring, pin=self.pin))
        self.assertEqual(lock["snapshot_id"], "2026-10")
        self.assertEqual(lock["artifact"]["sha256"], sha256(self.tarball))
        self.assertEqual(lock["pgp_verification"]["verified_fingerprint"], self.pin.signer_fingerprint)
        self.assertEqual(lock["pgp_verification"]["signature_sha256"], sha256(self.signature))
        self.assertIsNone(lock["pgp_verification"]["signer_key_expires_at_utc"])
        self.assertEqual(lock["rootfs_inspection"]["package_versions"]["pacman"], "7.1-2")
        self.assertEqual(lock["rootfs_inspection"]["download_user"], "alpm")

    def test_archive_change_is_detected_even_at_the_same_size(self) -> None:
        modified = self.fixture_dir / "modified.tar.gz"
        data = self.tarball.read_bytes()
        modified.write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
        with self.assertRaisesRegex(ValueError, "frozen SHA-256"):
            arch_pin.verify_snapshot(modified, self.signature, self.keyring, pin=self.pin)

    def test_other_archive_with_correct_hash_still_needs_a_matching_signature(self) -> None:
        other = self.fixture_dir / "other.tar.gz"
        other.write_bytes(self.tarball.read_bytes() + b"\x00")
        pin = replace(self.pin, sha256=sha256(other), size_bytes=other.stat().st_size)
        with self.assertRaisesRegex(ValueError, "Detached PGP signature verification failed"):
            arch_pin.verify_snapshot(other, self.signature, self.keyring, pin=pin)

    def test_valid_signature_from_unpinned_primary_is_rejected(self) -> None:
        pin = replace(self.pin, signer_fingerprint="1234567890ABCDEF1234567890ABCDEF12345678")
        with self.assertRaisesRegex(ValueError, "pinned primary fingerprint"):
            arch_pin.verify_snapshot(self.tarball, self.signature, self.keyring, pin=pin)

    def test_signature_sidecar_change_is_detected(self) -> None:
        modified = self.fixture_dir / "modified.sig"
        modified.write_bytes(self.signature.read_bytes() + b"\x00")
        with self.assertRaisesRegex(ValueError, "Detached signature does not match"):
            arch_pin.verify_snapshot(self.tarball, modified, self.keyring, pin=self.pin)

    def test_signed_archive_cannot_disable_download_sandbox(self) -> None:
        unsafe = self.fixture_dir / "unsafe-policy.tar.gz"
        fixture_tarball(unsafe, policy_override=b"DisableSandboxFilesystem\n")
        signature = unsafe.with_suffix(".gz.sig")
        self._sign(unsafe, signature)
        pin = replace(self.pin, size_bytes=unsafe.stat().st_size, sha256=sha256(unsafe), signature_sha256=sha256(signature))
        with self.assertRaisesRegex(ValueError, "default pacman download sandbox"):
            arch_pin.verify_snapshot(unsafe, signature, self.keyring, pin=pin)


if __name__ == "__main__":
    unittest.main()
