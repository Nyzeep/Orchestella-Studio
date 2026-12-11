"""Verify the BusyBox bzip2 notice in a pair of already-identified W05 APKs.

This guard checks content, not package roles, signing or source compliance.
Run after package identity checks; no Android SDK or device is needed.
"""
from __future__ import annotations

import argparse
import hashlib
import re
import sys
import zipfile
from pathlib import Path

NOTICE_LINK = "licenses/BusyBox-bzip2-LICENSE.txt"
MEMBER = "assets/" + NOTICE_LINK
NOTICE = "assets/NOTICE.UML"
SOURCES = "assets/UML-GPL-SOURCES.md"
EXPECTED_SIZE = 1999
EXPECTED_SHA = "b5a136ed67798e51fe2e0ca0b2a21cb01b904ff0c9f7d563a6292e276607e58f"
UPSTREAM_MEMBER = "busybox-1.37.0/archival/libarchive/bz/LICENSE"


def verify(archive: zipfile.ZipFile) -> list[str]:
    errors: list[str] = []
    for name in (MEMBER, NOTICE, SOURCES):
        infos = [i for i in archive.infolist() if i.filename == name]
        if len(infos) != 1:
            errors.append(f"{name}: expected one entry, found {len(infos)}")
            continue
        info = infos[0]
        if info.is_dir() or info.file_size > 128 * 1024:
            errors.append(f"{name}: invalid entry type or size")
            continue
        if name == MEMBER and info.file_size != EXPECTED_SIZE:
            errors.append(f"{name}: length mismatch")
            continue
        data = archive.read(info)
        if name == MEMBER:
            if hashlib.sha256(data).hexdigest() != EXPECTED_SHA:
                errors.append(f"{name}: upstream member SHA-256 mismatch")
        else:
            text = data.decode("utf-8", errors="strict")
            # Accept our exact relative link; reject a suffix or a prefix
            # of e.g. an obsolete '.bak' file.
            ref = re.compile(r"(?<![\w./-])" + re.escape(NOTICE_LINK) + r"(?![\w./-])")
            if not ref.search(text):
                errors.append(f"{name}: exact license reference absent")
            if name == SOURCES:
                if UPSTREAM_MEMBER not in text or EXPECTED_SHA not in text:
                    errors.append(f"{name}: upstream path or SHA-256 absent")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, help="verify a single APK")
    parser.add_argument("--standard", type=Path)
    parser.add_argument("--qa", type=Path)
    args = parser.parse_args()
    targets: list[tuple[str, Path]]
    if args.apk is not None:
        if args.standard is not None or args.qa is not None:
            parser.error("--apk cannot be combined with --standard/--qa")
        targets = [("apk", args.apk)]
    else:
        if args.standard is None or args.qa is None:
            parser.error("supply either --apk or both --standard and --qa")
        if args.standard.resolve() == args.qa.resolve():
            parser.error("supply two distinct prevalidated variant paths")
        targets = [("standard", args.standard), ("qa", args.qa)]

    failed = False
    for label, path in targets:
        try:
            with zipfile.ZipFile(path) as archive:
                errors = verify(archive)
        except (OSError, UnicodeError, RuntimeError, NotImplementedError, zipfile.BadZipFile) as exc:
            errors = [str(exc)]
        if errors:
            failed = True
            for error in errors:
                print(f"{label}: FAIL: {error}", file=sys.stderr)
        else:
            print(f"{label}: PASS: scoped BusyBox bzip2 license, references, and source pin")
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
