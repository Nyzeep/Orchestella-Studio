#!/usr/bin/env python3
"""Validate the opt-in preview's application boundary before local signing.

This gate checks the contents of the APK. Signature, alignment, and on-device
enforcement of the restricted Linux session are separate acceptance checks.
"""
import argparse
from pathlib import Path
import re
import struct
import zipfile

from check_compat_release import INTERNAL_LIBS, SESSION_QA_PAYLOADS, qa_manifest, qa_name, valid_apk_layout
from check_release_fields import BASE_VERSION_PATTERN
from verify_apk import validate_version_code
from verify_three_apk_isolation import ANDROID_NS, parse_axml_manifest, parse_dex_defined_classes

BASE = "io.github.nyzeep.orchestella"
PACKAGE = BASE + ".preview"
A = "{" + ANDROID_NS + "}"
LAUNCHER = BASE + ".PreviewLauncherActivity"
PRIVATE = {
    BASE + "." + name for name in (
        "MainActivity", "TerminalActivity", "DesktopActivity", "flutterbridge.OrchestellaFlutterActivity",
        "compat.CompatConsoleActivity", "compat.CompatVulkanActivity",
    )
}
GUARDED = {
    ("provider", "rikka.shizuku.ShizukuProvider"): "android.permission.INTERACT_ACROSS_USERS_FULL",
    ("receiver", "androidx.profileinstaller.ProfileInstallReceiver"): "android.permission.DUMP",
}
ABI = "lib/arm64-v8a/"
TOOLS = INTERNAL_LIBS
REQUIRED = TOOLS | {"libapp.so", "libflutter.so", "libdroidlayer_qemu.so", "libgvproxy.so", "libuml_kernel.so"}
INTERNAL = {
    "libuml_kernel_full.so", "libuml_stub_full.so", "libuml_vk_host.so", "libvulkan_orchestella.so",
} | SESSION_QA_PAYLOADS
BLOCKED = {"MANAGE_EXTERNAL_STORAGE", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "REQUEST_INSTALL_PACKAGES",
           "QUERY_ALL_PACKAGES", "SYSTEM_ALERT_WINDOW", "WRITE_SECURE_SETTINGS"}


class InvalidPreview(ValueError):
    """Never include device, path, key or application input in public diagnostics."""


def require(condition, code):
    if not condition:
        raise InvalidPreview(code)


def check_manifest(root, expected_version_name=None):
    require(root.get("package") == PACKAGE, "PACKAGE")
    require(not qa_manifest(root), "INTERNAL_COMPONENT")
    version = root.get(A + "versionName", "")
    base, _, revision = version.partition("-preview.g")
    require(BASE_VERSION_PATTERN.fullmatch(base) and re.fullmatch(r"[0-9a-f]{7,40}", revision)
            and (expected_version_name is None or version == expected_version_name), "VERSION")
    code = root.get(A + "versionCode", "")
    require(root.get(A + "versionCodeMajor", "0") == "0" and re.fullmatch(r"[1-9][0-9]{0,9}", code)
            and int(code) <= 0x7FFFFFFF and not validate_version_code(base, code), "VERSION_CODE")
    require(root.find("instrumentation") is None and root.get(A + "sharedUserId") is None, "INSTRUMENTATION_OR_SHARED_UID")
    for p in root:
        if p.tag.startswith("uses-permission"):
            name = p.get(A + "name", "").removeprefix("android.permission.")
            require(name not in BLOCKED and not name.startswith("READ_MEDIA_"), "BROAD_PERMISSION")
    app = root.find("application")
    require(app is not None and app.get(A + "allowBackup") == "false", "BACKUP")
    for flag in ("debuggable", "testOnly"):
        require(app.get(A + flag, "false") == "false", "DEBUG_OR_TEST")
    require(not any(p.get(A + "shell") != "false" for p in app.findall("profileable")), "SHELL_PROFILE")
    seen = set()
    for c in app:
        if c.tag not in ("activity", "activity-alias", "provider", "service", "receiver"):
            continue
        name = c.get(A + "name", "")
        if name.startswith("."):
            name = BASE + name
        require(name and name not in seen, "DUPLICATE_COMPONENT")
        seen.add(name)
        exported = c.get(A + "exported", "true" if c.find("intent-filter") is not None else "false")
        if name == LAUNCHER:
            require(c.tag == "activity" and exported == "true", "LAUNCHER")
            require(any(any(a.get(A + "name") == "android.intent.action.MAIN" for a in f.findall("action")) and
                        any(a.get(A + "name") == "android.intent.category.LAUNCHER" for a in f.findall("category"))
                        for f in c.findall("intent-filter")), "LAUNCHER_FILTER")
        elif exported != "false":
            permission = GUARDED.get((c.tag, name))
            require(permission and c.get(A + "permission") == permission, "EXPORTED_COMPONENT")
        if name in PRIVATE:
            require(c.tag == "activity" and c.get(A + "exported") == "false", "PRIVATE_ACTIVITY")
    require((PRIVATE | {LAUNCHER}) <= seen, "MISSING_COMPONENT")


def check(archive, expected_version_name=None):
    names = archive.namelist()
    require(valid_apk_layout(names), "LAYOUT")
    root, extract = parse_axml_manifest(archive.read("AndroidManifest.xml"))
    check_manifest(root, expected_version_name)
    require(extract is True, "EXTRACTION")
    for lib in REQUIRED:
        require(ABI + lib in names and archive.getinfo(ABI + lib).file_size > 0, "MISSING_LIBRARY")
    classes = set()
    for name in names:
        leaf = name.replace("\\", "/").split("/")[-1]
        require(leaf not in INTERNAL and not name.startswith(("assets/uml-gpu-guest/", "assets/uml-display-guest/")),
                "INTERNAL_RUNTIME")
        if leaf in TOOLS:
            require(name == ABI + leaf, "DUPLICATE_TOOL")
        if name.endswith(".dex"):
            entries = parse_dex_defined_classes(archive.read(name))
            require(entries, "EMPTY_DEX")
            for entry in entries:
                require(entry.startswith("L") and entry.endswith(";"), "INVALID_CLASS")
                require(not qa_name(entry[1:-1].replace("/", ".")), "INTERNAL_CLASS")
            classes.update(entries)
    for name in PRIVATE | {LAUNCHER}:
        require("L" + name.replace(".", "/") + ";" in classes, "MISSING_CLASS")
    # A packaging sanity check only. The target runs active restriction probes too.
    require(b"seccomp-v1 broker interpreter lua wc" in archive.read(ABI + "liborchestella_compat.so"),
            "MISSING_RESTRICTION_PROTOCOL")
    sql = archive.read(ABI + "liborchestella_sql.so")
    require(all(marker in sql for marker in (
        b"restricted-v1\n", b"liborchestella_sqlite.so", b"Public domain",
        b"liborchestella_sqlfuncs.so", b"SQLite ext/misc",
        b"www.sqlite.org/copyright.html", b"Rich Felker",
        b"zlib 1.3.1", b"Jean-loup Gailly and Mark Adler", b"Altered source versions",
    )), "SQL_PAYLOAD")
    for name, imports in (
        ("gzip", ("gzstream",)), ("gunzip", ("gzstream",)), ("crc32", ("zlib",)),
        ("json", ("sqlite", "gzstream")), ("gzstream", ("zlib",)), ("zlibio", ("zlib",)),
        ("query", ("sqlfuncs", "sqlite")), ("csvsql", ("sqlfuncs", "sqlite")), ("sqlfuncs", ("sqlite",)),
        ("base64", ("sqlfuncs",)), ("unbase64", ("sqlfuncs",)), ("sha3sum", ("sqlfuncs",)),
    ):
        image = archive.read(ABI + f"liborchestella_{name}.so")
        require(name in ("gzstream", "sqlfuncs", "zlibio") or b"restricted-v1\n" in image, "LINUX_PAYLOAD")
        require(all(f"liborchestella_{lib}.so".encode() in image for lib in imports), "LINUX_PAYLOAD")
    for name, imports in (
        ("lua54cli", ("lua54",)),
        ("minigzip", ("zlibio",)),
        ("md2html", ("md4c",)),
        ("wlclient", ()),
    ):
        image = archive.read(ABI + f"liborchestella_{name}.so")
        require(b"/lib/ld-musl-aarch64.so.1" in image, "UPSTREAM_ELF_INTERP")
        require(all(f"liborchestella_{lib}.so".encode() in image for lib in imports), "LINUX_PAYLOAD")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--expected-version-name", help="Exact preview version from the source build")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.apk) as archive:
            check(archive, args.expected_version_name)
    except InvalidPreview as exc:
        print(f"PREVIEW_REJECTED code={exc}")
        return 1
    except (ValueError, KeyError, OSError, IndexError, struct.error, zipfile.BadZipFile):
        print("PREVIEW_REJECTED code=UNREADABLE")
        return 1
    print("PREVIEW_BOUNDARY_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
