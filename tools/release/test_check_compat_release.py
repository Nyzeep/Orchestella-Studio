"""Release isolation checks use the same synthetic AXML/DEX fixtures as the APK trio."""

import io
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as et
import zipfile

import check_compat_release as gate
from test_verify_three_apk_isolation import _build_axml, _build_dex


class CompatReleaseTest(unittest.TestCase):
    def check(self, extra=None):
        entries = {
            "AndroidManifest.xml": _build_axml(package=gate.BASE, version_name="0.7.1"),
            "classes.dex": _build_dex(["Lio/github/nyzeep/orchestella/flutterbridge/CompatLaunchPolicy;"]),
            "lib/arm64-v8a/liborchestella_uml_pty.so": b"independent engine",
        }
        entries.update(extra or {})
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as apk:
            for name, content in entries.items():
                apk.writestr(name, content)
        with zipfile.ZipFile(data) as apk:
            gate.check(apk)

    def test_release_bridge_can_exist_without_any_debug_implementation(self):
        self.check({"classes2.dex": _build_dex([
            "Lio/github/nyzeep/orchestella/QemuReadinessProbe;", "Lorg/example/R04SelectionGuard;",
        ])})

    def test_debug_commands_are_not_allowed_in_any_abi_or_asset(self):
        for folder in ("lib/arm64-v8a", "lib/x86_64", "assets"):
            for binary in ("compat", "wc", "lua", "vkplot", "musl", "sqlite", "sql", "wlshm",
                           "zlib", "zlibio", "gzstream", "gzip", "gunzip", "crc32", "json",
                           "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
                           "lua54", "lua54cli", "minigzip", "md4c", "md2html", "wlclient"):
                with self.subTest(folder=folder, binary=binary), self.assertRaisesRegex(ValueError, "INTERNAL_LINUX_BINARY"):
                    self.check({f"{folder}/liborchestella_{binary}.so": b"payload"})

    def test_isolated_session_payloads_cannot_ship(self):
        for name in ("libproot.so", "libloader.so", "libsession.so", "libroots.so", "libsample.so",
                     "libalpinepty.so", "liblitealpine.so", "pair.bin", "alpine.bin", "proot.spdx.json"):
            for folder in ("lib/arm64-v8a/", "lib/x86_64/", "assets\\nested\\"):
                with self.subTest(name=name, folder=folder), self.assertRaisesRegex(ValueError, "INTERNAL_LINUX_BINARY"):
                    self.check({folder + name: b"qa"})

    def test_secondary_dex_cannot_ship_disabled_pages_or_probes(self):
        for name in ("compat/CompatConsoleActivity", "compat/CompatVulkanActivity", "compat/CompatSession",
                     "CompatTerminalPane", "bench/TerminalBenchActivity", "GatewaySlotProbeProvider", "W04ExampleProbe",
                     "qa/litesession/AlpineActivity", "R04SelectionGuard", "R04SelectionGuard$Proof",
                     "R05SelectionGuard", "W04GuestShell$One", "W05WindowHelper", "qa/r04e/Probe",
                     "preview/R04TwinProbe", "TwinPlan", "runtime/instance/TwinModel$State", "InspectTree",
                     "runtime/instance/R04TwinRecords", "test/BuildConfig", "PageWatch$One",
                     "AvfQaProbeInstrumentation", "W0204UiDriver", "W303UmlProbe"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "INTERNAL_CLASS"):
                self.check({"classes2.dex": _build_dex([f"Lio/github/nyzeep/orchestella/{name};"])})

    def test_test_components_are_rejected_even_without_dex_definitions(self):
        for name in ("R04SelectionGuard", ".R04SelectionAndroid", gate.BASE + ".TwinHome",
                     gate.BASE + ".preview.W05Helper", ".qa.r04e.Probe"):
            for tag, field in (("service", "name"), ("activity-alias", "targetActivity")):
                doc = et.Element("manifest", {"package": gate.BASE})
                app = et.SubElement(doc, "application")
                et.SubElement(app, tag, {f"{{{gate.ANDROID_NS}}}{field}": name})
                with patch.object(gate, "parse_axml_manifest", return_value=(doc, True)), \
                        self.subTest(tag=tag, name=name), self.assertRaisesRegex(gate.IsolationError, "INTERNAL_COMPONENT"):
                    self.check()

    def test_private_session_aliases_and_companion_classes_cannot_ship(self):
        for suffix in ("litesession", "litepair", "litealpine", "litefiles"):
            name = ".qa." + suffix + ".AlpineActivity"
            for tag, field in (("activity", "name"), ("activity-alias", "targetActivity")):
                doc = et.Element("manifest", {"package": gate.BASE})
                app = et.SubElement(doc, "application")
                et.SubElement(app, tag, {f"{{{gate.ANDROID_NS}}}{field}": name})
                with patch.object(gate, "parse_axml_manifest", return_value=(doc, True)), \
                        self.subTest(tag=tag, suffix=suffix), self.assertRaisesRegex(ValueError, "INTERNAL_COMPONENT"):
                    self.check()
            with self.subTest(suffix=suffix), self.assertRaisesRegex(ValueError, "INTERNAL_CLASS"):
                self.check({"classes2.dex": _build_dex(["L" + (gate.BASE + name).replace(".", "/") + ";"])})

    def test_instrumentation_and_unreadable_dex_fail_closed(self):
        with self.assertRaisesRegex(gate.IsolationError, "INVALID_APK_LAYOUT"):
            self.check({"assets/probe.dex": _build_dex(["Lio/github/nyzeep/orchestella/R04SelectionGuard;"])})
        with self.assertRaisesRegex(ValueError, "INVALID_RELEASE_MANIFEST"):
            self.check({"AndroidManifest.xml": _build_axml(package=gate.BASE, version_name="0.7.1",
                                                           instrumentations=[("TestRunner", gate.BASE)])})
        with self.assertRaises(ValueError):
            self.check({"classes3.dex": b"broken"})


if __name__ == "__main__":
    unittest.main()
