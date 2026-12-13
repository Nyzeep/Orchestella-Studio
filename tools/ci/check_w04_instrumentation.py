#!/usr/bin/env python3
"""Validate compiled application/test manifests printed by apkanalyzer."""
import argparse
from collections import Counter
import re
import sys
from xml.etree import ElementTree

APP_PACKAGE = "io.github.nyzeep.orchestella"
QA_PACKAGE = APP_PACKAGE + ".qa.w04"
ANDROID = "{http://schemas.android.com/apk/res/android}"
PROBE_NAMES = ("W04DesktopAcceptanceProbe", "W04GpuBlenderAcceptanceProbe", "W04ShmAbBenchmarkProbe")
PACKAGES = {"standard-app": APP_PACKAGE, "qa-app": QA_PACKAGE, "qa-test": QA_PACKAGE + ".test"}


class ManifestError(ValueError):
    def __init__(self, code, detail, missing=0, unexpected=0):
        super().__init__(detail)
        self.code = code
        self.missing = missing
        self.unexpected = unexpected


def check_manifest(source, kind="qa-test"):
    manifest = ElementTree.parse(source).getroot()
    package = PACKAGES[kind]
    if manifest.tag != "manifest" or manifest.get("package") != package:
        raise ManifestError("PACKAGE_MISMATCH", f"expected package {package}")
    entries = manifest.findall("instrumentation")
    if kind != "qa-test":
        if entries:
            raise ManifestError("APP_HAS_INSTRUMENTATION", "unexpected instrumentation in target application",
                                unexpected=len(entries))
        return manifest

    expected = Counter((f"{APP_PACKAGE}.{name}", QA_PACKAGE) for name in PROBE_NAMES)
    actual = Counter((entry.get(ANDROID + "name", ""), entry.get(ANDROID + "targetPackage", ""))
                     for entry in entries)
    if actual != expected:
        def describe(items):
            return ", ".join(f"{name} -> {target} ({count})"
                             for (name, target), count in sorted(items.items())) or "none"
        absent, extra = expected - actual, actual - expected
        raise ManifestError("PROBE_SET_MISMATCH",
                            f"instrumentation mismatch. missing: {describe(absent)}. unexpected: {describe(extra)}",
                            sum(absent.values()), sum(extra.values()))
    return manifest


def check_pair(qa_app_xml, qa_test_xml, qa_apk_sha256):
    app = check_manifest(qa_app_xml, "qa-app")
    test = check_manifest(qa_test_xml, "qa-test")
    version = app.get(ANDROID + "versionName")
    if not version or not version.strip():
        raise ManifestError("QA_VERSION_MISSING", "QA app version missing")
    if not isinstance(qa_apk_sha256, str) or not re.fullmatch(r"[a-f0-9]{64}", qa_apk_sha256):
        raise ManifestError("QA_DIGEST_INVALID", "QA app digest must be a lower-case SHA-256")
    if test.get(ANDROID + "versionName") != f"{version}-apk.{qa_apk_sha256}":
        raise ManifestError("QA_VERSION_BINDING_MISMATCH", "QA test version binding mismatch")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kind", choices=(*PACKAGES, "qa-pair"), default="qa-test")
    parser.add_argument("--qa-app-xml", help="compiled QA target manifest (qa-pair only)")
    parser.add_argument("--qa-apk-sha256", help="measured QA target APK digest (qa-pair only)")
    parser.add_argument("--public-errors", action="store_true", help="log fixed codes and counts only")
    args = parser.parse_args()
    try:
        if args.kind == "qa-pair":
            if not args.qa_app_xml or not args.qa_apk_sha256:
                raise ManifestError("PAIR_INPUT_MISSING", "missing QA pair input")
            with open(args.qa_app_xml, "rb") as app_xml:
                check_pair(app_xml, sys.stdin.buffer, args.qa_apk_sha256)
        else:
            if args.qa_app_xml or args.qa_apk_sha256:
                raise ManifestError("UNEXPECTED_PAIR_INPUT", "QA pair input outside pair check")
            check_manifest(sys.stdin.buffer, args.kind)
    except (ManifestError, ElementTree.ParseError, OSError, LookupError, ValueError) as error:
        if args.public_errors:
            code = error.code if isinstance(error, ManifestError) else "MANIFEST_UNREADABLE"
            missing = error.missing if isinstance(error, ManifestError) else 0
            unexpected = error.unexpected if isinstance(error, ManifestError) else 0
            sys.exit(f"W04_INSTRUMENTATION_FAIL kind={args.kind} code={code} missing={missing} unexpected={unexpected}")
        sys.exit(f"W04_INSTRUMENTATION_FAIL {error}")
    if args.kind == "qa-pair":
        print("W04_INSTRUMENTATION_OK kind=qa-pair app_registrations=0 test_registrations=3 candidate_digest_checked=1")
    elif args.kind == "qa-test":
        print("W04_INSTRUMENTATION_OK three registrations, one per probe")
    else:
        print(f"APP_MANIFEST_GATE_OK kind={args.kind} instrumentation_count=0")
