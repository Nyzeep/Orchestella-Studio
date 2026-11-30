import gzip
import hashlib
import io
import json
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS_DISTRO_DIR = Path(__file__).resolve().parent
if str(TOOLS_DISTRO_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DISTRO_DIR))

import build_alpine_signed_apk_fixture as apk_fixture  # noqa: E402
import verify_alpine_3222_pin as alpine_pin  # noqa: E402

REPO_ROOT = TOOLS_DISTRO_DIR.parents[1]
EMBEDDED_ALPINE_TAR = REPO_ROOT / "app" / "src" / "main" / "resources" / alpine_pin.ALPINE_TAR_NAME
LOCK_FILE = TOOLS_DISTRO_DIR / "alpine-3.22.2-uml-arm64-rootfs.lock.json"


class AlpinePinAndSignedApkFixtureTest(unittest.TestCase):
    def test_embedded_alpine_tarball_matches_frozen_pin_and_inspection(self) -> None:
        self.assertTrue(EMBEDDED_ALPINE_TAR.is_file(), f"Missing {EMBEDDED_ALPINE_TAR}")
        self.assertEqual(EMBEDDED_ALPINE_TAR.stat().st_size, alpine_pin.ALPINE_EXPECTED_SIZE)
        self.assertEqual(alpine_pin.sha256_file(EMBEDDED_ALPINE_TAR), alpine_pin.ALPINE_EXPECTED_SHA256)

        info = alpine_pin.inspect_alpine_tarball(EMBEDDED_ALPINE_TAR)
        self.assertEqual(info["alpine_release"], "3.22.2")
        self.assertTrue(info["has_expected_v322_main_repo"])
        self.assertTrue(info["has_busybox"])
        self.assertTrue(info["has_apk_bin"])
        self.assertFalse(info["has_openrc"])
        self.assertTrue(
            any(k.startswith("alpine-devel@lists.alpinelinux.org-") and k.endswith(".rsa.pub") for k in info["apk_keys"])
        )
        self.assertIsNotNone(info["apk_tools_version"])

    def test_fetch_with_retry_retries_transient_error_and_succeeds(self) -> None:
        calls = {"n": 0}

        class _Resp:
            status = 200

            def read(self) -> bytes:
                return b"ok-data"

            def __enter__(self) -> "_Resp":
                return self

            def __exit__(self, *args: object) -> None:
                return None

        def _fake_urlopen(_req: object, timeout: int = 20) -> _Resp:
            calls["n"] += 1
            if calls["n"] < 2:
                raise OSError("transient network reset")
            return _Resp()

        with mock.patch.object(alpine_pin.urllib.request, "urlopen", side_effect=_fake_urlopen):
            data, src = alpine_pin.fetch_with_retry(
                ("https://example.invalid/a",), retries=3, timeout=5, backoff_sec=0.0
            )
        self.assertEqual(data, b"ok-data")
        self.assertEqual(src, "https://example.invalid/a")
        self.assertEqual(calls["n"], 2)

    def test_parse_checksum_sidecar_rejects_missing_entry(self) -> None:
        good = f"{alpine_pin.ALPINE_EXPECTED_SHA256}  {alpine_pin.ALPINE_TAR_NAME}\n"
        self.assertEqual(
            alpine_pin.parse_checksum_sidecar(good, alpine_pin.ALPINE_TAR_NAME),
            alpine_pin.ALPINE_EXPECTED_SHA256,
        )
        with self.assertRaises(ValueError):
            alpine_pin.parse_checksum_sidecar("deadbeef  other.tar.gz\n", alpine_pin.ALPINE_TAR_NAME)

    @unittest.skipUnless(shutil.which("openssl") is not None, "requires openssl on PATH")
    def test_build_signed_apk_fixture_has_valid_streams_and_no_private_keys(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "w0206-apk-fixtures"
            lock = apk_fixture.build_fixture(out)
            self.assertEqual(lock["fixture_id"], "w0206-alpine-signed-apk-v1")
            self.assertEqual(lock["package_name"], apk_fixture.PKG_NAME)
            self.assertEqual(len(lock["files"]), 5)

            # Ensure zero private keys exist anywhere in output directory
            for p in out.rglob("*"):
                if p.is_file():
                    self.assertFalse(p.name.endswith(".rsa"), f"Private key leaked: {p}")
                    raw = p.read_bytes()
                    self.assertNotIn(b"PRIVATE KEY", raw)

            # Verify every file matches its recorded SHA-256 and size
            for rel, meta in lock["files"].items():
                fp = out / rel
                self.assertTrue(fp.is_file(), f"Missing fixture file {rel}")
                data = fp.read_bytes()
                self.assertEqual(len(data), meta["size_bytes"])
                self.assertEqual(hashlib.sha256(data).hexdigest(), meta["sha256"])

            # Verify valid apk contains signature stream, .PKGINFO with datahash, and executable probe
            valid_apk = (out / "repo" / "aarch64" / apk_fixture.PKG_FILENAME).read_bytes()
            with gzip.GzipFile(fileobj=io.BytesIO(valid_apk), mode="rb") as gz:
                decompressed = gz.read()
            self.assertIn(f".SIGN.RSA256.{apk_fixture.TRUSTED_KEY_NAME}".encode("utf-8"), decompressed)
            self.assertIn(b".PKGINFO", decompressed)
            self.assertIn(b"datahash =", decompressed)
            self.assertIn(apk_fixture.PROBE_EXPECTED_OUTPUT.encode("utf-8"), decompressed)

            # Cryptographically verify RSA-256 signature over raw control gzip stream using openssl:
            # valid apk MUST verify OK, tampered apk MUST fail verification.
            def _split_gzip_members(blob: bytes) -> list[bytes]:
                members: list[bytes] = []
                # Standard gzip header (1f 8b 08 00 00 00 00 00 02 ff) from our deterministic gzip
                magic = b"\x1f\x8b\x08\x00\x00\x00\x00\x00"
                starts: list[int] = []
                pos = 0
                while True:
                    idx = blob.find(magic, pos)
                    if idx < 0:
                        break
                    starts.append(idx)
                    pos = idx + 1
                for i, s in enumerate(starts):
                    e = starts[i + 1] if i + 1 < len(starts) else len(blob)
                    members.append(blob[s:e])
                return members

            pub_key = out / "keys" / apk_fixture.TRUSTED_KEY_NAME
            for apk_rel, expect_ok in (
                (f"repo/aarch64/{apk_fixture.PKG_FILENAME}", True),
                (f"bad/{apk_fixture.TAMPERED_FILENAME}", False),
                (f"bad/{apk_fixture.UNTRUSTED_FILENAME}", False),
            ):
                members = _split_gzip_members((out / apk_rel).read_bytes())
                self.assertEqual(len(members), 3, f"expected 3 gzip streams in {apk_rel}")
                sig_tar_bytes = gzip.decompress(members[0])
                with tarfile.open(fileobj=io.BytesIO(sig_tar_bytes), mode="r:") as stf:
                    sig_member = stf.getmembers()[0]
                    sig_bytes = stf.extractfile(sig_member).read()
                sig_file = Path(tmp) / "sig.bin"
                ctrl_file = Path(tmp) / "ctrl.gz"
                sig_file.write_bytes(sig_bytes)
                ctrl_file.write_bytes(members[1])
                v = subprocess.run(
                    ["openssl", "dgst", "-sha256", "-verify", str(pub_key), "-signature", str(sig_file), str(ctrl_file)],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if expect_ok:
                    self.assertEqual(v.returncode, 0, f"expected valid signature for {apk_rel}: {v.stderr}")
                else:
                    self.assertNotEqual(v.returncode, 0, f"expected rejected signature for {apk_rel}")

    def test_lock_file_matches_embedded_pin_when_present(self) -> None:
        if not LOCK_FILE.is_file():
            self.skipTest("lock file not yet generated")
        data = json.loads(LOCK_FILE.read_text(encoding="utf-8"))
        self.assertEqual(data["version"], "3.22.2")
        self.assertEqual(data["branch"], "v3.22")
        self.assertEqual(data["artifact"]["size_bytes"], alpine_pin.ALPINE_EXPECTED_SIZE)
        self.assertEqual(data["artifact"]["sha256"], alpine_pin.ALPINE_EXPECTED_SHA256)
        self.assertTrue(data["pgp_verification"]["verified"])
        self.assertEqual(
            data["package_manager"]["expected_primary_repository"],
            alpine_pin.ALPINE_EXPECTED_MAIN_REPO,
        )


if __name__ == "__main__":
    unittest.main()
