# SPDX-License-Identifier: GPL-3.0-or-later
"""Deterministic offline tests. No keys, package manager, network or wall-clock dependency."""
from datetime import datetime, timedelta, timezone
import hashlib
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import verify_debian_cache as cache


NOW = datetime(2030, 1, 1, tzinfo=timezone.utc)
DAY = timedelta(days=1)
INDEX = b"Filename: pool/main/p/p.deb\nArchitecture: arm64\nSize: 7\nSHA256: " + b"a" * 64 + b"\n"
RELEASE = (b"Origin: Debian\nCodename: trixie-updates\nArchitectures: all arm64\n"
           b"Date: Mon, 31 Dec 2029 00:00:00 UTC\nValid-Until: Tue, 01 Jan 2030 12:00:00 UTC\n"
           b"SHA256:\n " + hashlib.sha256(INDEX).hexdigest().encode() +
           b"  " + str(len(INDEX)).encode() + b" main/binary-arm64/Packages\n")


class CacheTest(unittest.TestCase):
    def test_warning_and_expiry_are_inclusive(self):
        dates = {"trixie": (NOW - DAY, None), "trixie-security": (NOW - DAY, NOW + DAY),
                 "trixie-updates": (NOW - DAY, NOW + 2 * DAY)}
        details = cache.freshness(dates, NOW, 24)
        self.assertEqual((details["status"], details["first_suite"], details["remaining_seconds"]),
                         ("expiring", "trixie-security", 86400))
        self.assertEqual(cache.freshness(dates, NOW, 23)["status"], "valid")
        self.assertEqual(cache.freshness(dates, NOW + DAY - timedelta(seconds=1), 0)["remaining_seconds"], 1)
        with self.assertRaisesRegex(ValueError, "expired"):
            cache.freshness(dates, NOW + DAY, 24)
        with self.assertRaisesRegex(ValueError, "future"):
            cache.freshness(dates, NOW - 2 * DAY, 24)

    def test_rollback_or_shorter_signature_window_rejected(self):
        old = NOW, NOW + DAY
        cache.check_update(old, (NOW + DAY, NOW + 2 * DAY))
        cache.check_update((NOW, None), (NOW + DAY, None))
        for candidate in ((NOW - DAY, NOW + 2 * DAY), old, (NOW + DAY, NOW + DAY), (NOW + DAY, None)):
            with self.assertRaises(ValueError):
                cache.check_update(old, candidate)

    def test_release_identity_expiry_and_index_binding(self):
        suite = "trixie-updates"
        self.assertEqual(cache.release_info(suite, RELEASE, INDEX), (NOW - DAY, NOW + DAY / 2))
        for broken in (RELEASE.replace(b"arm64", b"armhf"), RELEASE.replace(b"Debian", b"Other"),
                       RELEASE.replace(b"trixie-updates", b"trixie-security"),
                       RELEASE.replace(b"Valid-Until", b"Omitted"), RELEASE.replace(b"UTC", b""),
                       RELEASE.replace(b"SHA256:", b"MD5Sum:"), RELEASE + b"Origin: Debian\n"):
            with self.assertRaises(ValueError):
                cache.release_info(suite, broken, INDEX)
        with self.assertRaises(ValueError):
            cache.release_info(suite, RELEASE, INDEX + b"\n")

    def test_only_authenticated_cleartext_is_parsed(self):
        key = Path("fixture.gpg")
        envelope = (b"-----BEGIN PGP SIGNED MESSAGE-----\n\nOrigin: Bogus\n"
                    b"-----BEGIN PGP SIGNATURE-----\n\n-----END PGP SIGNATURE-----\n")
        valid = b"[GNUPG:] VALIDSIG " + b"A" * 40 + b" 2029-12-31\n"
        for code, status in ((1, valid), (0, b""), (0, valid + b"[GNUPG:] EXPKEYSIG key\n")):
            reply = subprocess.CompletedProcess([], code, RELEASE, status)
            with patch.object(cache.subprocess, "run", return_value=reply), self.assertRaises(ValueError):
                cache.authenticated(envelope, key)
        with patch.object(cache.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, RELEASE, valid)):
            self.assertEqual(cache.authenticated(envelope, key), RELEASE)
            with self.assertRaises(ValueError):
                cache.authenticated(envelope + envelope, key)

    def test_package_stanza_including_first_and_last_record(self):
        pool = {b"pool/main/p/p.deb": (7, "a" * 64)}
        self.assertEqual(cache.covered_paths(INDEX, pool), set(pool))
        for body in (INDEX + b"Size: 7\n", INDEX.replace(b"arm64", b"amd64"),
                     INDEX.replace(b"Size: 7", b"Size: 8"), INDEX.replace(b"a" * 64, b"b" * 64),
                     INDEX + b"\n" + INDEX):
            with self.assertRaises(ValueError):
                cache.covered_paths(body, pool)

    def test_duplicate_and_non_regular_members_rejected_without_extraction(self):
        with tempfile.TemporaryDirectory() as tmp:
            for kind in (tarfile.REGTYPE, tarfile.SYMTYPE):
                path = Path(tmp) / "cache.tar.gz"
                with tarfile.open(path, "w:gz") as archive:
                    for _ in range(2):
                        entry = tarfile.TarInfo("pool/main/p/p.deb")
                        entry.size, entry.type = 1, kind
                        archive.addfile(entry, io.BytesIO(b"x"))
                with self.assertRaisesRegex(ValueError, "member"):
                    cache.read_bundle(path)
                with self.assertRaisesRegex(ValueError, "reference"):
                    cache.read_bundle(path, reference=True)

    def test_candidate_cannot_change_package_or_avoid_signature_check(self):
        pool = {b"pool/main/p/p.deb": (7, "a" * 64)}
        metadata = {}
        for suite in cache.SUITES:
            metadata[f"dists/{suite}/InRelease"] = RELEASE.replace(b"trixie-updates", suite.encode())
            metadata[f"dists/{suite}/{cache.INDEX}"] = INDEX
        base = ("base", metadata, pool)
        with patch.object(cache, "read_bundle", side_effect=[base, ("new", metadata, {})]):
            with self.assertRaisesRegex(ValueError, "fixed package"):
                cache.verify(None, "base", "new")
        with patch.object(cache, "read_bundle", side_effect=[base, base]), patch.object(cache, "seed_keyring"), \
             patch.object(cache, "authenticated", side_effect=lambda signed, _: signed) as validate, \
             patch.object(cache, "datetime") as clock:
            clock.now.return_value = NOW
            result = cache.verify(None, "base", "candidate")
            self.assertEqual(validate.call_count, 3)
            self.assertEqual(result["renewed"], [])
            self.assertEqual(result["status"], "expiring")


if __name__ == "__main__":
    unittest.main()
