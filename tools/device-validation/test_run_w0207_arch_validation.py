import hashlib
import tempfile
import types
import unittest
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


if __name__ == "__main__":
    unittest.main()
