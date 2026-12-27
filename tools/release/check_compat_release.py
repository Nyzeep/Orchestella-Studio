#!/usr/bin/env python3
"""Reject internal Linux payloads, debug components and probes in a formal APK."""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import struct
import zipfile

from verify_three_apk_isolation import (
    ANDROID_NS,
    QA_DEX_PROBE_RE,
    parse_axml_manifest,
    parse_dex_defined_classes,
)


BASE = "io.github.nyzeep.orchestella"
INTERNAL_LIBS = {f"liborchestella_{tool}.so" for tool in (
    "compat", "wc", "lua", "vkplot", "musl", "sqlite", "sql", "wlshm",
    "zlib", "zlibio", "gzstream", "gzip", "gunzip", "crc32", "json",
    "sqlfuncs", "query", "csvsql", "sha3sum", "base64", "unbase64",
    "lua54", "lua54cli", "minigzip", "md4c", "md2html", "wlclient",
)}
SESSION_QA_PAYLOADS = {
    "libproot.so", "libloader.so", "libroots.so", "libsession.so", "libsample.so",
    "libalpinepty.so", "liblitealpine.so", "pair.bin", "alpine.bin", "proot.spdx.json",
}
SESSION_QA_PACKAGES = ("qa.litesession", "qa.litepair", "qa.litealpine", "qa.litefiles")
INTERNAL_CLASSES = ("compat.", "CompatTerminalPane", "bench.TerminalBenchActivity", "GatewaySlotProbeProvider")


def session_qa_name(name: str) -> bool:
    # Both manifest-relative and fully-qualified names may appear in an APK.
    relative = name.removeprefix(BASE + ".").removeprefix("preview.").lstrip(".")
    return any(relative == pkg or relative.startswith(pkg + ".") for pkg in SESSION_QA_PACKAGES)


def session_qa_manifest(root) -> bool:
    if session_qa_name(root.get("package", "")):
        return True
    return any(session_qa_name(node.get(f"{{{ANDROID_NS}}}{attr}", "")) for node in root.iter()
               for attr in ("name", "targetActivity", "permission"))


class IsolationError(ValueError):
    """Stable failure codes only. Never echo a path or a DEX string."""


def internal_class(name: str) -> bool:
    if session_qa_name(name):
        return True
    if name.startswith("."):
        name = BASE + name
    elif "." not in name:
        name = f"{BASE}.{name}"
    return name.startswith(BASE + ".") and name.removeprefix(BASE + ".").startswith(INTERNAL_CLASSES)


def check(archive: zipfile.ZipFile) -> None:
    names = archive.namelist()
    if len(names) != len(set(names)) or "classes.dex" not in names:
        raise IsolationError("INVALID_APK_LAYOUT")
    blocked = INTERNAL_LIBS | SESSION_QA_PAYLOADS
    if any(name.replace("\\", "/").rsplit("/", 1)[-1] in blocked for name in names):
        raise IsolationError("INTERNAL_LINUX_BINARY")

    manifest, _ = parse_axml_manifest(archive.read("AndroidManifest.xml"))
    app = manifest.find("application")
    if app is None or manifest.find("instrumentation") is not None:
        raise IsolationError("INVALID_RELEASE_MANIFEST")
    if session_qa_manifest(manifest):
        raise IsolationError("INTERNAL_COMPONENT")
    for child in app:
        for attr in ("name", "targetActivity"):
            if internal_class(child.get(f"{{{ANDROID_NS}}}{attr}", "")):
                raise IsolationError("INTERNAL_COMPONENT")

    # Check definitions in every DEX, including classes absent from the
    # manifest. A package-private activity or a disabled provider still leaks.
    for name in names:
        if not re.fullmatch(r"classes[0-9]*\.dex", name):
            continue
        classes = parse_dex_defined_classes(archive.read(name))
        if not classes:
            raise IsolationError("EMPTY_DEX")
        for descriptor in classes:
            if not descriptor.startswith("L") or not descriptor.endswith(";"):
                raise IsolationError("INVALID_CLASS")
            if QA_DEX_PROBE_RE.fullmatch(descriptor) or internal_class(descriptor[1:-1].replace("/", ".")):
                raise IsolationError("INTERNAL_CLASS")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.apk) as archive:
            check(archive)
    except IsolationError as error:
        print(f"COMPAT_RELEASE_ISOLATION_FAILED code={error}")
        return 1
    except (OSError, KeyError, IndexError, ValueError, struct.error, zipfile.BadZipFile):
        print("COMPAT_RELEASE_ISOLATION_FAILED code=UNREADABLE_APK")
        return 1
    print("COMPAT_RELEASE_ISOLATION_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
