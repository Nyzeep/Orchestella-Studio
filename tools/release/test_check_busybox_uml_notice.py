"""Run: python -B -m unittest discover -s tools/release -p test_check_busybox_uml_notice.py"""
import io
import subprocess
import sys
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_busybox_uml_notice as gate


class NoticeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        assets = Path(__file__).resolve().parents[2] / "app/src/main/assets"
        cls.assets = {n: (assets / n.removeprefix("assets/")).read_bytes()
                      for n in (gate.MEMBER, gate.NOTICE, gate.SOURCES)}

    def check(self, replace=None, omit=(), duplicate=None):
        raw = io.BytesIO()
        with zipfile.ZipFile(raw, "w") as z:
            for n, b in (self.assets | (replace or {})).items():
                if n not in omit:
                    z.writestr(n, b)
            if duplicate:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    z.writestr(duplicate, self.assets[duplicate])
        with zipfile.ZipFile(raw) as z:
            return gate.verify(z)

    def test_committed_notice_and_references(self):
        self.assertEqual([], self.check())

    def test_missing_duplicate_or_tampered(self):
        for n in self.assets:
            with self.subTest(missing=n):
                self.assertTrue(self.check(omit=[n]))
            with self.subTest(duplicate=n):
                self.assertTrue(self.check(duplicate=n))
        b = self.assets[gate.MEMBER]
        self.assertTrue(self.check({gate.MEMBER: b"B" + b[1:]}))

    def test_stale_link_or_source(self):
        for n in (gate.NOTICE, gate.SOURCES):
            key = gate.NOTICE_LINK.encode()
            with self.subTest(stale=n):
                self.assertTrue(self.check({n: self.assets[n].replace(key, key + b".bak")}))
        for field in (gate.EXPECTED_SHA, gate.UPSTREAM_MEMBER):
            with self.subTest(source=field):
                self.assertTrue(self.check({gate.SOURCES: self.assets[gate.SOURCES].replace(field.encode(), b"wrong")}))

    def test_cli_single_apk_mode(self):
        script = Path(__file__).resolve().with_name("check_busybox_uml_notice.py")
        with tempfile.TemporaryDirectory() as tmp:
            good_apk = Path(tmp) / "good.apk"
            bad_apk = Path(tmp) / "bad.apk"
            with zipfile.ZipFile(good_apk, "w") as z:
                for n, b in self.assets.items():
                    z.writestr(n, b)
            with zipfile.ZipFile(bad_apk, "w") as z:
                for n, b in self.assets.items():
                    if n != gate.MEMBER:
                        z.writestr(n, b)
            res_ok = subprocess.run(
                [sys.executable, "-B", str(script), "--apk", str(good_apk)],
                capture_output=True, text=True, check=False,
            )
            self.assertEqual(0, res_ok.returncode, res_ok.stdout + res_ok.stderr)
            self.assertIn("PASS", res_ok.stdout)
            res_bad = subprocess.run(
                [sys.executable, "-B", str(script), "--apk", str(bad_apk)],
                capture_output=True, text=True, check=False,
            )
            self.assertNotEqual(0, res_bad.returncode)
            self.assertIn("FAIL", res_bad.stderr)
