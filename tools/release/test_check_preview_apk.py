import io
import unittest
from unittest.mock import patch
from xml.etree import ElementTree as et
import zipfile

import check_preview_apk as gate
from test_verify_three_apk_isolation import _build_axml, _build_dex


def manifest():
    a = gate.A
    root = et.Element("manifest", {
        "package": gate.PACKAGE, a + "versionName": "0.7.1-preview.g1234567", a + "versionCode": "701",
    })
    app = et.SubElement(root, "application", {a + "allowBackup": "false"})
    entry = et.SubElement(app, "activity", {a + "name": gate.LAUNCHER, a + "exported": "true"})
    filt = et.SubElement(entry, "intent-filter")
    for kind, name in (("action", "android.intent.action.MAIN"), ("category", "android.intent.category.LAUNCHER")):
        et.SubElement(filt, kind, {a + "name": name})
    for cls in sorted(gate.PRIVATE):
        et.SubElement(app, "activity", {a + "name": cls, a + "exported": "false"})
    return root


class PreviewTest(unittest.TestCase):
    def check(self, root=None, extra=None, expected_version_name=None):
        entries = {gate.ABI + name: b"content" for name in gate.REQUIRED}
        entries[gate.ABI + "liborchestella_compat.so"] = b"seccomp-v1 broker interpreter lua wc"
        entries[gate.ABI + "liborchestella_sql.so"] = (
            b"restricted-v1\nliborchestella_sqlite.so\0Public domain\0www.sqlite.org/copyright.html\0Rich Felker"
            b"\0zlib 1.3.1\0Jean-loup Gailly and Mark Adler\0Altered source versions"
            b"\0liborchestella_sqlfuncs.so\0SQLite ext/misc"
        )
        entries[gate.ABI + "liborchestella_sqlfuncs.so"] = b"liborchestella_sqlite.so"
        for name in ("query", "csvsql", "sha3sum", "base64", "unbase64"):
            entries[gate.ABI + f"liborchestella_{name}.so"] = (
                b"restricted-v1\nliborchestella_sqlfuncs.so\0liborchestella_sqlite.so")
        for name in ("gzip", "gunzip", "json", "crc32"):
            entries[gate.ABI + f"liborchestella_{name}.so"] = (
                b"restricted-v1\nliborchestella_zlib.so\0liborchestella_gzstream.so\0liborchestella_sqlite.so")
        entries[gate.ABI + "liborchestella_gzstream.so"] = b"liborchestella_zlib.so"
        entries[gate.ABI + "liborchestella_zlibio.so"] = b"liborchestella_zlib.so"
        entries[gate.ABI + "liborchestella_lua54cli.so"] = b"/lib/ld-musl-aarch64.so.1\0liborchestella_lua54.so"
        entries[gate.ABI + "liborchestella_minigzip.so"] = (
            b"/lib/ld-musl-aarch64.so.1\0liborchestella_zlibio.so\0liborchestella_zlib.so")
        entries[gate.ABI + "liborchestella_md2html.so"] = (
            b"/lib/ld-musl-aarch64.so.1\0liborchestella_md4c.so")
        entries[gate.ABI + "liborchestella_wlclient.so"] = b"/lib/ld-musl-aarch64.so.1\0wl_compositor"
        entries["AndroidManifest.xml"] = b"test"
        entries["classes.dex"] = _build_dex(["L" + c.replace(".", "/") + ";" for c in gate.PRIVATE | {gate.LAUNCHER}])
        entries.update(extra or {})
        blob = io.BytesIO()
        with zipfile.ZipFile(blob, "w") as z:
            for key, value in entries.items():
                z.writestr(key, value)
        with zipfile.ZipFile(blob) as z, patch.object(gate, "parse_axml_manifest", return_value=(
                root if root is not None else manifest(), True)):
            gate.check(z, expected_version_name)

    def test_standalone_preview(self):
        self.check()

    def test_compiled_version_code_is_required_and_bound_to_the_numeric_base(self):
        for code in (702, 1, 701, -1, None):
            with self.subTest(code=code):
                doc, _ = gate.parse_axml_manifest(_build_axml(
                    package=gate.PACKAGE, version_name="0.7.2-preview.g1234567", version_code=code,
                ))
                doc.remove(doc.find("application"))
                doc.append(manifest().find("application"))
                if code == 702:
                    self.check(doc)
                else:
                    with self.assertRaisesRegex(gate.InvalidPreview, "^VERSION_CODE$"):
                        self.check(doc)

    def test_rejects_stacked_suffixes_non_decimal_codes_and_high_version_bits(self):
        for version in ("0.7.1-rc.1-preview.g1234567", "0.7.1-preview.2-preview.g1234567",
                        "0.7.1-beta.3-preview.g1234567", "0.7.1-rc.1", "0.6.101-preview.g1234567"):
            doc = manifest()
            doc.set(gate.A + "versionName", version)
            with self.subTest(version=version), self.assertRaisesRegex(gate.InvalidPreview, "^VERSION$"):
                gate.check_manifest(doc)
        for code in ("", "0701", "+701", "701 ", "７０１", "0x2bd"):
            doc = manifest()
            doc.set(gate.A + "versionCode", code)
            with self.subTest(code=code), self.assertRaisesRegex(gate.InvalidPreview, "^VERSION_CODE$"):
                gate.check_manifest(doc)
        doc = manifest()
        doc.set(gate.A + "versionCodeMajor", "1")
        with self.assertRaisesRegex(gate.InvalidPreview, "^VERSION_CODE$"):
            gate.check_manifest(doc)

    def test_preview_from_a_different_build_is_rejected_even_if_internally_consistent(self):
        doc = manifest()
        self.check(doc, expected_version_name="0.7.1-preview.g1234567")
        for expected in ("0.7.2-preview.g1234567", "0.7.1-preview.g2345678"):
            with self.subTest(expected=expected), self.assertRaisesRegex(gate.InvalidPreview, "^VERSION$"):
                self.check(doc, expected_version_name=expected)

    def test_test_helpers_in_secondary_dex_or_private_alias_cannot_ship(self):
        for name in ("R04SelectionGuard", "R04SelectionGuard$Pins", "R05ExportFixture", "W04GuestShell$One",
                     "W05Helper", "TwinHome-IA", "runtime/instance/TwinModel$1", "qa/r04e/Probe",
                     "preview/R04TwinProbe", "bench/Private", "FastLaneDv01Probe", "runtime/instance/R04TwinRecords",
                     "test/R", "FormalBinding"):
            with self.subTest(name=name), self.assertRaisesRegex(gate.InvalidPreview, "^INTERNAL_CLASS$"):
                self.check(extra={"classes2.dex": _build_dex([f"Lio/github/nyzeep/orchestella/{name};"])})
        with self.assertRaisesRegex(gate.InvalidPreview, "^LAYOUT$"):
            self.check(extra={"assets/probe.dex": _build_dex(["Lio/github/nyzeep/orchestella/R04SelectionGuard;"])})
        for prefix in ("", ".", gate.BASE + ".", gate.PACKAGE + "."):
            doc = manifest()
            et.SubElement(doc.find("application"), "activity-alias", {
                gate.A + "name": ".Private", gate.A + "exported": "false",
                gate.A + "targetActivity": prefix + "R04SelectionGuard",
            })
            with self.subTest(prefix=prefix), self.assertRaisesRegex(gate.InvalidPreview, "^INTERNAL_COMPONENT$"):
                self.check(doc)
        self.check(extra={"classes2.dex": _build_dex([
            "Lio/github/nyzeep/orchestella/AvfHostFactsProbe;", "Lorg/example/R04SelectionGuard;",
        ])})

    def test_missing_arm64_gateway_fails_even_with_the_qemu_engine(self):
        with self.assertRaisesRegex(gate.InvalidPreview, "MISSING_LIBRARY"):
            self.check(extra={gate.ABI + "libgvproxy.so": b"", "lib/x86_64/libgvproxy.so": b"wrong ABI"})

    def test_missing_dynamic_program_or_display_fails_closed(self):
        for tool in ("musl", "sqlite", "sql", "wlshm", "zlib", "zlibio", "gzstream", "gzip", "gunzip", "crc32", "json",
                     "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
                     "lua54", "lua54cli", "minigzip", "md4c", "md2html", "wlclient"):
            with self.subTest(tool=tool), self.assertRaisesRegex(gate.InvalidPreview, "MISSING_LIBRARY"):
                self.check(extra={gate.ABI + f"liborchestella_{tool}.so": b""})

    def test_sql_program_requires_embedded_license_and_restriction_marker(self):
        for partial in (b"restricted-v1\nliborchestella_sqlite.so", b"Public domain\0Rich Felker"):
            with self.assertRaisesRegex(gate.InvalidPreview, "SQL_PAYLOAD"):
                self.check(extra={gate.ABI + "liborchestella_sql.so": partial})

    def test_rejects_unrestricted_tools_and_broken_transitive_library_links(self):
        for name in ("gzip", "gunzip", "crc32", "json", "gzstream", "zlibio",
                     "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
                     "lua54cli", "minigzip", "md2html"):
            with self.subTest(name=name), self.assertRaisesRegex(gate.InvalidPreview, "LINUX_PAYLOAD|UPSTREAM_ELF_INTERP"):
                self.check(extra={gate.ABI + f"liborchestella_{name}.so": b"wrong program"})
        with self.assertRaisesRegex(gate.InvalidPreview, "UPSTREAM_ELF_INTERP"):
            self.check(extra={gate.ABI + "liborchestella_wlclient.so": b"no interp"})

    def test_debug_flags_stable_package_and_dirty_sources_are_rejected(self):
        for key, value in (("debuggable", "true"), ("testOnly", "true"), ("allowBackup", "true")):
            m = manifest()
            m.find("application").set(gate.A + key, value)
            with self.assertRaises(gate.InvalidPreview):
                self.check(m)
        for key, value in (("package", gate.BASE), ("package", gate.BASE + ".qa.w04"),
                           (gate.A + "versionName", "0.7.1-preview.gabcdef0.dirty")):
            m = manifest()
            m.set(key, value)
            with self.assertRaises(gate.InvalidPreview):
                self.check(m)

    def test_no_external_console_or_broad_storage(self):
        for cls in gate.PRIVATE:
            m = manifest()
            next(n for n in m.find("application") if n.get(gate.A + "name") == cls).set(gate.A + "exported", "true")
            with self.assertRaises(gate.InvalidPreview):
                self.check(m)
        m = manifest()
        et.SubElement(m, "uses-permission", {gate.A + "name": "android.permission.MANAGE_EXTERNAL_STORAGE"})
        with self.assertRaises(gate.InvalidPreview):
            self.check(m)

    def test_no_qa_runtime_probe_or_unrestricted_tool(self):
        for extra in ({"classes2.dex": _build_dex(["Lio/github/nyzeep/orchestella/W04AcceptanceProbe;"])},
                      {gate.ABI + "libuml_vk_host.so": b"qa"}, {gate.ABI + "liborchestella_compat.so": b"old"},
                      {gate.ABI + "libproot.so": b"qa"}, {gate.ABI + "libloader.so": b"qa"},
                      {gate.ABI + "libroots.so": b"qa"}, {gate.ABI + "libsession.so": b"qa"},
                      {gate.ABI + "libsample.so": b"qa"}, {"assets\\libalpinepty.so": b"qa"},
                      {"assets/pair.bin": b"qa"}, {"assets/alpine.bin": b"qa"},
                      {gate.ABI + "liblitealpine.so": b"qa"}, {"assets/proot.spdx.json": b"qa"},
                      {"classes2.dex": _build_dex(["Lio/github/nyzeep/orchestella/qa/litesession/AlpineActivity;"])},
                      {"assets/uml-gpu-guest/file": b"qa"}, {"assets/liborchestella_lua.so": b"duplicate"}):
            with self.subTest(names=list(extra)), self.assertRaisesRegex(
                    gate.InvalidPreview, "INTERNAL_CLASS|INTERNAL_RUNTIME|MISSING_RESTRICTION_PROTOCOL|DUPLICATE_TOOL"):
                self.check(extra=extra)

    def test_private_qa_components_alias_targets_and_companion_access_are_rejected(self):
        for suffix in ("litesession", "litepair", "litealpine", "litefiles"):
            for prefix in (".", gate.BASE + ".", gate.PACKAGE + "."):
                target = prefix + "qa." + suffix + ".SessionActivity"
                for tag, attr in (("activity", "name"), ("activity-alias", "targetActivity"),
                                  ("service", "name"), ("provider", "name")):
                    doc = manifest()
                    et.SubElement(doc.find("application"), tag, {
                        gate.A + "name": ".Private", gate.A + "exported": "false", gate.A + attr: target,
                    })
                    with self.subTest(target=target, tag=tag), self.assertRaisesRegex(
                            gate.InvalidPreview, "INTERNAL_COMPONENT"):
                        self.check(doc)
            desc = "Lio/github/nyzeep/orchestella/qa/" + suffix + "/Internal;"
            with self.subTest(desc=desc), self.assertRaisesRegex(gate.InvalidPreview, "INTERNAL_CLASS"):
                self.check(extra={"classes2.dex": _build_dex([desc])})
        for tag in ("queries", "uses-permission"):
            doc = manifest()
            name = gate.BASE + ".qa.litealpine"
            if tag == "queries":
                et.SubElement(et.SubElement(doc, tag), "package", {gate.A + "name": name})
            else:
                et.SubElement(doc, tag, {gate.A + "name": name + ".OPEN"})
            with self.subTest(tag=tag), self.assertRaisesRegex(gate.InvalidPreview, "INTERNAL_COMPONENT"):
                self.check(doc)


if __name__ == "__main__":
    unittest.main()
