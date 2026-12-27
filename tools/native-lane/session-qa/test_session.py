# SPDX-License-Identifier: GPL-3.0-or-later
"""Local control tests. No Android device, adb, user data or network."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from xml.etree import ElementTree as ET

from vm_smoke import check_report, sample

HERE = Path(__file__).resolve().parent
ANDROID = "{http://schemas.android.com/apk/res/android}"


class SessionTest(unittest.TestCase):
    def test_sample_substitution_is_rejected(self):
        with tempfile.TemporaryDirectory() as work:
            with zipfile.ZipFile(Path(work) / "fake.apk", "w") as apk:
                apk.writestr("lib/arm64-v8a/libsample.so", b"QA_LOADED\n")
                with self.assertRaises(ValueError):
                    sample(apk)

    def test_mixed_missing_or_reordered_receipts_fail(self):
        valid = b"trace=ok\npty=ok resize=ok interrupt=ok reaped=ok\nloader=ok exit=0 signal=0\n" \
                b"proot=ok reaped=ok\nSESSION_LINUX_CONTROL_OK\n"
        check_report(valid, False)
        for invalid in (valid + b"SESSION_LINUX_CONTROL_FAILED\n", valid + b"Kernel panic\n",
                        valid + b"loader=left-child\n", valid[9:], valid + valid,
                        b"\n".join(reversed(valid.splitlines()))):
            with self.assertRaises(ValueError):
                check_report(invalid, False)
        with self.assertRaises(ValueError):
            check_report(valid, True)

    def test_private_data_and_ordinary_android_policy(self):
        root = ET.parse(HERE / "AndroidManifest.xml").getroot()
        self.assertEqual(root.get("package"), "io.github.nyzeep.orchestella.qa.litesession")
        self.assertEqual(root.find("uses-sdk").get(ANDROID + "targetSdkVersion"), "36")
        self.assertIsNone(root.get(ANDROID + "sharedUserId"))
        self.assertFalse(any(c.tag.startswith("uses-permission") for c in root))
        app = root.find("application")
        self.assertEqual(app.get(ANDROID + "allowBackup"), "false")
        self.assertEqual(app.get(ANDROID + "debuggable", "false"), "false")
        self.assertEqual([c.tag for c in app], ["activity"])
        self.assertEqual([i.get(ANDROID + "name") for i in app.iter("action")],
                         ["android.intent.action.MAIN"])

    def test_probe_action_stays_below_the_system_bars(self):
        app = ET.parse(HERE / "AndroidManifest.xml").getroot().find("application")
        self.assertIn("NoActionBar", app.get(ANDROID + "theme", ""))
        activity = (HERE / "SessionActivity.java").read_text(encoding="utf-8")
        self.assertIn("WindowInsets.Type.systemBars()", activity)

    def test_pinned_root_inputs_reject_substitution_before_packaging(self):
        from vm_roots import verify_inputs
        from build import build
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "alpine.tar.gz").write_bytes(b"unexpected root")
            with self.assertRaises(ValueError):
                verify_inputs(path)
            with patch("build.images", return_value=(b"", b"")), self.assertRaisesRegex(ValueError, "wrong signed root fixture"):
                build(path / "alpine.tar.gz", path / "out", path / "alpine.tar.gz")
            self.assertFalse((path / "out").exists())

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux C compiler")
    def test_own_child_and_pty_then_stop_on_missing_proot(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libsession.so"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                            HERE / "session.c", "-o", probe], check=True)
            result = subprocess.run([probe], cwd=work, env={}, text=True, timeout=15,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn("trace=ok", result.stdout)
            self.assertIn("pty=ok resize=ok interrupt=ok reaped=ok", result.stdout)
            self.assertIn("proot=blocked", result.stdout)
            self.assertNotIn("proot=ok", result.stdout)
            self.assertEqual(sorted(os.listdir(work)), [probe.name])

    @unittest.skipUnless(sys.platform == "linux" and shutil.which("cc") and os.getuid() != 0,
                         "needs a non-root Linux C compiler")
    def test_root_supervisor_reaps_an_orphan_and_rejects_unknown_roots(self):
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "libroots.so"
            tracer = probe.with_name("libproot.so")
            for target, source in ((probe, HERE / "root_probe.c"), (tracer, "-")):
                subprocess.run(["cc", "-Wall", "-Werror", "-O2", "-x", "c", source, "-o", target],
                               input=b"#include <unistd.h>\nint main(void){if(fork()==0) sleep(12); return 0;}",
                               check=True)
            for name, expected in (("other", 1), ("alpine", 5), ("debian", 5)):
                child = subprocess.run([probe, name], cwd=work, env={}, stdout=subprocess.PIPE, timeout=5)
                self.assertEqual(child.returncode, expected)
                self.assertNotIn(b"install", child.stdout)
                if name != "other":
                    self.assertIn(b"shell exit=0 signal=0 reaped=ok", child.stdout)


if __name__ == "__main__":
    unittest.main()
