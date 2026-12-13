#!/usr/bin/env python3
"""Unit tests for the release APK gate (no Android tools required)."""

from __future__ import annotations

import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest import mock

MODULE_PATH = Path(__file__).with_name("verify_apk.py")
SPEC = importlib.util.spec_from_file_location("verify_apk", MODULE_PATH)
verify_apk = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(verify_apk)

RELEASE_ID = "io.github.nyzeep.orchestella"
VALID_SHA = "a" * 64
PUBLIC_RELEASE_CERT = "c7c2c7dba97dab583991f7c970c5da87ca367b63953f8f939dfecb912caa833e"


class IdentityTests(unittest.TestCase):
    def test_release_identity_is_accepted(self) -> None:
        self.assertEqual(
            [],
            verify_apk.validate_identity(RELEASE_ID, "0.5.3", RELEASE_ID, "0.5.3"),
        )
        self.assertEqual(
            [],
            verify_apk.validate_identity(RELEASE_ID, "0.5.3-rc.1", RELEASE_ID, None),
        )

    def test_internal_suffixes_and_commit_sha_are_rejected(self) -> None:
        for version in ("0.5.3-dev.881e37a", "0.5.3-qa.runtimeperf.881e37a", "0.5.3.dirty", "0.5.3-881e37a"):
            with self.subTest(version=version):
                errors = verify_apk.validate_identity(RELEASE_ID, version, RELEASE_ID, None)
                self.assertTrue(errors, version)

    def test_wrong_application_id_is_rejected(self) -> None:
        errors = verify_apk.validate_identity(
            RELEASE_ID + ".dev", "0.5.3", RELEASE_ID, "0.5.3"
        )
        self.assertTrue(any("applicationId" in error for error in errors))

    def test_version_code_follows_the_version_formula(self) -> None:
        self.assertEqual([], verify_apk.validate_version_code("0.5.3", "503"))
        self.assertTrue(verify_apk.validate_version_code("0.5.3", "502"))

    def test_wrong_expected_version_is_rejected(self) -> None:
        errors = verify_apk.validate_identity(RELEASE_ID, "0.5.3", RELEASE_ID, "0.5.4")
        self.assertTrue(any("expected" in error for error in errors))


class CertificateTests(unittest.TestCase):
    def test_debug_certificate_is_rejected(self) -> None:
        errors = verify_apk.validate_certificate("CN=Android Debug,O=Android,C=US")
        self.assertTrue(any("debug" in error.lower() for error in errors))

    def test_release_certificate_is_accepted(self) -> None:
        self.assertEqual([], verify_apk.validate_certificate("CN=Orchestella Release,O=Nyzeep,C=CN"))
        self.assertTrue(verify_apk.validate_certificate(""))


class MetadataTests(unittest.TestCase):
    def test_complete_fixture_passes(self) -> None:
        errors, details = verify_apk.verify_metadata(
            {
                "applicationId": RELEASE_ID,
                "versionName": "0.5.3",
                "certificateDn": "CN=Orchestella Release,O=Nyzeep,C=CN",
                "apkSha256": VALID_SHA,
            },
            RELEASE_ID,
            "0.5.3",
        )
        self.assertEqual([], errors)
        self.assertEqual("0.5.3", details["versionName"])

    def test_debug_fixture_fails(self) -> None:
        errors, _ = verify_apk.verify_metadata(
            {
                "applicationId": RELEASE_ID,
                "versionName": "0.5.3",
                "certificateDn": "CN=Android Debug,O=Android,C=US",
                "apkSha256": VALID_SHA,
            },
            RELEASE_ID,
            "0.5.3",
        )
        self.assertTrue(errors)

    def test_short_checksum_is_rejected(self) -> None:
        self.assertTrue(verify_apk.validate_sha256("abc"))


class BadgingTests(unittest.TestCase):
    def test_package_line_is_parsed(self) -> None:
        line = (
            "package: name='io.github.nyzeep.orchestella' versionCode='503' "
            "versionName='0.5.3' platformBuildVersionName='16'\n"
        )
        self.assertEqual((RELEASE_ID, "503", "0.5.3"), verify_apk.parse_badging(line))


class ApkTamperAndCertTests(unittest.TestCase):
    def test_valid_apk_passes_with_release_cert(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "app-release.apk"
            apk.write_bytes(b"synthetic-apk-bytes")
            badging = (
                "package: name='io.github.nyzeep.orchestella' "
                "versionCode='700' versionName='0.7.0'\n"
            )
            certs = (
                "Signer #1 certificate DN: CN=Orchestella Release,O=Nyzeep,C=CN\n"
                f"Signer #1 certificate SHA-256 digest: {PUBLIC_RELEASE_CERT}\n"
                "Source Stamp Signer certificate DN: CN=Store Stamp\n"
                f"Source Stamp Signer certificate SHA-256 digest: {VALID_SHA}\n"
            )
            with mock.patch.object(verify_apk, "run", side_effect=[badging, certs]):
                errors, details = verify_apk.verify_apk(apk, RELEASE_ID, "0.7.0", "aapt2", "apksigner")
            self.assertEqual([], errors)
            self.assertEqual("0.7.0", details["versionName"])
            self.assertEqual(PUBLIC_RELEASE_CERT, details["certificateSha256"])

    def test_unapproved_signer_cannot_inherit_release_identity_from_the_dn(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "wrong-signer.apk"
            apk.write_bytes(b"synthetic-apk-wrong-signer")
            badging = "package: name='io.github.nyzeep.orchestella' versionCode='700' versionName='0.7.0'\n"
            certs = (
                "Signer #1 certificate DN: CN=Orchestella Release,O=Nyzeep,C=CN\n"
                f"Signer #1 certificate SHA-256 digest: {VALID_SHA}\n"
            )
            with mock.patch.object(verify_apk, "run", side_effect=[badging, certs]):
                errors, _ = verify_apk.verify_apk(apk, RELEASE_ID, "0.7.0", "aapt2", "apksigner")
            self.assertTrue(any("release certificate SHA-256 mismatch" in error for error in errors), errors)

    def test_one_byte_tampered_apk_rejected_when_apksigner_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "tampered.apk"
            apk.write_bytes(b"synthetic-apk-tampered")
            badging = (
                "package: name='io.github.nyzeep.orchestella' "
                "versionCode='700' versionName='0.7.0'\n"
            )

            def fake_run(cmd):
                if "aapt2" in cmd[0]:
                    return badging
                raise RuntimeError("command failed (1): apksigner verify\nDOES NOT VERIFY")

            with mock.patch.object(verify_apk, "run", side_effect=fake_run):
                errors, _ = verify_apk.verify_apk(apk, RELEASE_ID, "0.7.0", "aapt2", "apksigner")
            self.assertTrue(any("DOES NOT VERIFY" in e for e in errors), errors)

    def test_debug_signed_apk_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "debug.apk"
            apk.write_bytes(b"synthetic-debug-apk")
            badging = (
                "package: name='io.github.nyzeep.orchestella' "
                "versionCode='700' versionName='0.7.0'\n"
            )
            certs = "Signer #1 certificate DN: CN=Android Debug,O=Android,C=US\n"
            with mock.patch.object(verify_apk, "run", side_effect=[badging, certs]):
                errors, _ = verify_apk.verify_apk(apk, RELEASE_ID, "0.7.0", "aapt2", "apksigner")
            self.assertTrue(any("debug certificate" in e.lower() for e in errors), errors)

    def test_sdk_range_signer_format_is_parsed_without_source_stamp(self) -> None:
        certs = (
            "Signer (minSdkVersion=26, maxSdkVersion=2147483647) certificate DN: CN=Orchestella Studio, O=Nyzeep, C=CN\n"
            f"Signer (minSdkVersion=26, maxSdkVersion=2147483647) certificate SHA-256 digest: {PUBLIC_RELEASE_CERT}\n"
            "Source Stamp Signer certificate DN: CN=Store Stamp\n"
            f"Source Stamp Signer certificate SHA-256 digest: {VALID_SHA}\n"
        )
        parsed = verify_apk.parse_certificates(certs)
        self.assertEqual(1, len(parsed))
        self.assertEqual("CN=Orchestella Studio, O=Nyzeep, C=CN", parsed[0]["dn"])
        self.assertEqual(PUBLIC_RELEASE_CERT, parsed[0]["cert_sha256"])

    def test_multi_signer_with_second_debug_cert_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "multi.apk"
            apk.write_bytes(b"synthetic-multi-apk")
            badging = (
                "package: name='io.github.nyzeep.orchestella' "
                "versionCode='700' versionName='0.7.0'\n"
            )
            certs = (
                "Signer #1 certificate DN: CN=Orchestella Release,O=Nyzeep,C=CN\n"
                "Signer #1 certificate SHA-256 digest: " + ("a" * 64) + "\n"
                "Signer #2 certificate DN: CN=Android Debug,O=Android,C=US\n"
                "Signer #2 certificate SHA-256 digest: " + ("3" * 64) + "\n"
            )
            with mock.patch.object(verify_apk, "run", side_effect=[badging, certs]):
                errors, _ = verify_apk.verify_apk(apk, RELEASE_ID, "0.7.0", "aapt2", "apksigner")
            self.assertTrue(any("debug certificate" in e.lower() for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
