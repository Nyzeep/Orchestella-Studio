# SPDX-License-Identifier: GPL-3.0-or-later
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import niri_dms_session as session


class NestedDesktopTest(unittest.TestCase):
    def test_requires_both_nested_surfaces(self):
        foot = [{"app_id": session.APP}]
        bar = [{"namespace": "dms:bar"}]
        self.assertTrue(session.ready(foot, bar))
        self.assertFalse(session.ready(foot, [{"namespace": "quickshell"}]))
        self.assertFalse(session.ready([{"app_id": "foot"}], bar))
        self.assertFalse(session.ready([], []))

    def test_private_wayland_environment(self):
        parent = dict(WAYLAND_DISPLAY="wayland-0", PATH="/usr/bin", WAYLAND_SOCKET="4",
                      GALLIUM_DRIVER="zink", MESA_LOADER_DRIVER_OVERRIDE="zink", VK_ICD_FILENAMES="host",
                      NIRI_SOCKET="old", DISPLAY=":0", XAUTHORITY="old", WAYLAND_DEBUG="1")
        env = session.configured(parent, None, False)
        self.assertEqual(env["OE_PARENT"], "wayland-0")
        self.assertEqual(env["QT_QPA_PLATFORM"], "wayland")
        self.assertEqual(env["QT_QUICK_BACKEND"], "software")
        self.assertEqual(env["LIBGL_ALWAYS_SOFTWARE"], "1")
        self.assertEqual(env["GALLIUM_DRIVER"], "llvmpipe")
        self.assertNotIn("MESA_LOADER_DRIVER_OVERRIDE", env)
        self.assertNotIn("VK_ICD_FILENAMES", env)
        self.assertEqual(session.configured(parent, None, True)["GALLIUM_DRIVER"], "zink")
        self.assertNotIn("LIBGL_ALWAYS_SOFTWARE", session.configured(parent, None, True))
        gl = session.configured(parent, None, False, True)
        self.assertNotIn("QT_QUICK_BACKEND", gl)
        self.assertEqual(gl["QSG_RHI_BACKEND"], "opengl")
        self.assertEqual(gl["LIBGL_ALWAYS_SOFTWARE"], "1")
        for key in ("DISPLAY", "XAUTHORITY", "NIRI_SOCKET", "WAYLAND_SOCKET", "WAYLAND_DEBUG"):
            self.assertNotIn(key, env)
            self.assertIn(key, parent)
        self.assertIn("xwayland-satellite { off; }", session.CONFIG)

    def test_optional_private_prefix(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder).resolve()
            env = session.configured({"WAYLAND_DISPLAY": "wayland-0"}, path, False)
            self.assertIn(str(path), env["LD_LIBRARY_PATH"])
            self.assertIn(str(path / "share") + "/dux-qt-runtime/qml", env["QML_IMPORT_PATH"])
            self.assertNotIn("PIPEWIRE_CONFIG_DIR", env)

    def test_dms_validates_the_same_private_config_without_cli_arguments(self):
        with tempfile.TemporaryDirectory() as temp:
            old = Path(temp) / "personal.kdl"
            old.write_text("untouched", encoding="utf-8")
            env = {"NIRI_CONFIG": str(old)}
            cfg = session.prepare_profile(Path(temp), env)
            self.assertEqual(cfg, Path(env["XDG_CONFIG_HOME"]) / "niri" / "config.kdl")
            self.assertEqual(cfg.read_text(encoding="utf-8"), session.CONFIG)
            self.assertNotIn("NIRI_CONFIG", env)
            with self.assertRaises(FileExistsError):
                session.prepare_profile(Path(temp), env)
            self.assertEqual(old.read_text(encoding="utf-8"), "untouched")

    @patch.object(session.sp, "check_output")
    def test_never_resize_an_ambiguous_window(self, listing):
        listing.return_value = "niri: one\nniri: two\nfoot: niri\n"
        self.assertEqual(len(session.fit_target({}, "wlrctl")), 2)
        listing.side_effect = subprocess.TimeoutExpired("wlrctl", 4)
        self.assertIsNone(session.fit_target({}, "wlrctl"))


if __name__ == "__main__":
    unittest.main()
