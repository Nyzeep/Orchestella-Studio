"""Test the five-entry layout check separately from signing and provenance."""

import contextlib
import io
from pathlib import Path
import struct
import tempfile
import unittest
import warnings
import zipfile

import repack_pvm_payload as repack


class AlignedPayloadTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.apk = Path(tmp.name) / "sample.apk"

    def make(self, bad=None, problem=None):
        with zipfile.ZipFile(self.apk, "w") as z:
            for lib in repack.PAYLOAD_SOS:
                if lib == bad and problem == "absent":
                    continue
                name = repack.LIB_PREFIX + lib
                info = zipfile.ZipInfo(name)
                pad = -(z.fp.tell() + 30 + len(name)) % 16384
                if pad < 4:
                    pad += 16384
                if lib == bad and problem == "misaligned":
                    pad += 1
                if lib == bad and problem == "compressed":
                    info.compress_type = zipfile.ZIP_DEFLATED
                info.extra = struct.pack("<HH", 0xFFFF, pad - 4) + bytes(pad - 4)
                z.writestr(info, b"example")
                info.extra = b""  # Central extra length is not the local length.
                if lib == bad and problem == "duplicate":
                    with warnings.catch_warnings():
                        warnings.simplefilter("ignore", UserWarning)
                        z.writestr(name, b"second")

    def check(self, expected):
        before = self.apk.read_bytes()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            result = repack.main(["--verify-aligned", "--apk", str(self.apk)])
        self.assertEqual(expected, result)
        self.assertEqual(before, self.apk.read_bytes())

    def test_reads_actual_local_offset(self):
        self.make()
        self.check(repack.EXIT_OK)
        self.assertEqual([16384 * i for i in range(1, 6)], list(repack.verify_aligned(self.apk).values()))

    def test_rejects_each_single_bad_library(self):
        for name in repack.PAYLOAD_SOS:
            for problem in ("absent", "duplicate", "compressed", "misaligned"):
                with self.subTest(lib=name, problem=problem):
                    self.make(name, problem)
                    self.check(repack.EXIT_FAIL)

    def test_local_method_cannot_disagree_with_directory(self):
        self.make()
        with self.apk.open("r+b") as f:
            f.seek(8)
            f.write(struct.pack("<H", zipfile.ZIP_DEFLATED))
        self.check(repack.EXIT_FAIL)

    def test_aligned_offset_must_not_overlap_next_entry(self):
        self.make()
        with self.apk.open("r+b") as f:
            f.seek(28)
            extra_size, = struct.unpack("<H", f.read(2))
            f.seek(28)
            f.write(struct.pack("<H", extra_size + 16384))
        self.check(repack.EXIT_FAIL)

    def test_read_only_mode_rejects_incompatible_arguments(self):
        self.make()
        before = self.apk.read_bytes()
        for extra in (["--output", str(self.apk)], ["--compiler-lib-dir", "."],
                      ["--payload-lib-dir", "."], ["--selftest"]):
            with self.subTest(extra=extra), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as e:
                    repack.main(["--verify-aligned", "--apk", str(self.apk), *extra])
                self.assertEqual(2, e.exception.code)
                self.assertEqual(before, self.apk.read_bytes())


if __name__ == "__main__":
    unittest.main()
