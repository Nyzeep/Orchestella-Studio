#!/usr/bin/env python3
"""Check the output of `apkanalyzer manifest print` on the W04 test APK."""

import sys
from collections import Counter
from xml.etree import ElementTree


APP_PACKAGE = "io.github.nyzeep.orchestella"
QA_PACKAGE = APP_PACKAGE + ".qa.w04"
ANDROID = "{http://schemas.android.com/apk/res/android}"
PROBE_NAMES = (
    "W04DesktopAcceptanceProbe",
    "W04GpuBlenderAcceptanceProbe",
    "W04ShmAbBenchmarkProbe",
)


def check_manifest(source):
    manifest = ElementTree.parse(source).getroot()
    test_package = QA_PACKAGE + ".test"
    if manifest.tag != "manifest" or manifest.get("package") != test_package:
        raise ValueError(f"expected package {test_package}")

    expected = Counter((f"{APP_PACKAGE}.{name}", QA_PACKAGE) for name in PROBE_NAMES)
    actual = Counter(
        (entry.get(ANDROID + "name", ""), entry.get(ANDROID + "targetPackage", ""))
        for entry in manifest.findall("instrumentation")
    )
    if actual != expected:
        def describe(items):
            return ", ".join(f"{name} -> {target} ({count})"
                             for (name, target), count in sorted(items.items())) or "none"

        raise ValueError("instrumentation mismatch. "
                         f"missing: {describe(expected - actual)}. "
                         f"unexpected: {describe(actual - expected)}")


if __name__ == "__main__":
    try:
        check_manifest(sys.stdin.buffer)
    except (ValueError, ElementTree.ParseError) as error:
        sys.exit(f"W04_INSTRUMENTATION_FAIL {error}")
    print("W04_INSTRUMENTATION_OK three registrations, one per probe")
