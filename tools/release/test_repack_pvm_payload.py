"""Regression coverage for AGP/zipfuse modes during pVM ZIP rewriting."""

import contextlib
import io
from pathlib import Path
import tempfile
import unittest
import zipfile

import repack_pvm_payload as repack


class RepackModeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.src = root / "before.apk"
        self.dst = root / "after.apk"
        self.staging = {}
        self.attributes = {
            "bin/sh": (0, 0),                         # AGP: zipfuse default
            "bin/explicit": (3, 0o100755 << 16),      # explicit executable
            "assets/private": (3, 0o100600 << 16),    # do not grant execute
            "assets/text": (0, 0x20),                 # DOS archive bit
        }
        with zipfile.ZipFile(self.src, "w") as z:
            for name, (platform, attrs) in self.attributes.items():
                info = zipfile.ZipInfo(name)
                info.create_system = platform
                z.writestr(info, b"data")
                # Model AGP's actual central directory, including zero.
                info.external_attr = attrs
            for name in repack.PAYLOAD_SOS:
                path = root / name
                path.write_bytes(name.encode())
                self.staging[name] = path
                z.writestr(repack.LIB_PREFIX + name, path.read_bytes(), zipfile.ZIP_DEFLATED)
        repack.rewrite(self.src, self.dst)

    def test_zero_and_explicit_permissions_survive(self):
        repack.postverify(self.src, self.dst, self.staging)
        with zipfile.ZipFile(self.dst) as z:
            for name, expected in self.attributes.items():
                with self.subTest(name=name):
                    info = z.getinfo(name)
                    self.assertEqual(expected, (info.create_system, info.external_attr))

    def test_reject_mode_drift_even_when_all_bytes_match(self):
        with zipfile.ZipFile(self.dst, "a") as z:
            z.getinfo("bin/sh").external_attr = 0o600 << 16
            # Mark the archive dirty so zipfile emits the modified directory.
            z.comment = b"test"
        with self.assertRaises(SystemExit) as error, contextlib.redirect_stderr(io.StringIO()) as log:
            repack.postverify(self.src, self.dst, self.staging)
        self.assertEqual(repack.EXIT_FAIL, error.exception.code)
        self.assertIn("bin/sh: ZIP platform or external attributes changed", log.getvalue())


if __name__ == "__main__":
    unittest.main()
