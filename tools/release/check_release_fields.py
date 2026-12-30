#!/usr/bin/env python3
"""Lightweight PR gate for release identity fields.

This does not build an APK. It checks the shared release/preview version base,
the matching versionCode and the dispatch-only release workflow.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

RELEASE_APPLICATION_ID = "io.github.nyzeep.orchestella"
# Preview appends its own suffix. An RC number belongs in the external
# candidate record, even though verify_apk accepts standalone release RCs.
# The versionCode mapping allocates exactly two digits each to minor and patch.
BASE_VERSION_PATTERN = re.compile(r"(?:0|[1-9][0-9]{0,5})(?:\.(?:0|[1-9][0-9]?)){2}")


def block_at(text: str, marker: str) -> str:
    match = re.search(r"^\s*" + re.escape(marker) + r"\s*\{", text, re.MULTILINE)
    if not match:
        raise ValueError("missing block: " + marker)
    brace = match.end() - 1
    depth = 0
    for index in range(brace, len(text)):
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
            if depth == 0:
                return text[brace + 1 : index]
    raise ValueError("unterminated block: " + marker)


def field(block: str, name: str) -> str:
    values = re.findall(r"^\s*" + re.escape(name) + r"\s*=\s*(.*)$", block, re.MULTILINE)
    literal = r"([0-9]{1,10})" if name == "versionCode" else r'"([^"]*)"'
    match = re.fullmatch(literal + r"\s*(?://.*)?", values[0]) if len(values) == 1 else None
    if match is None:
        raise ValueError("expected one literal defaultConfig " + name)
    return match.group(1)


def check(root: Path) -> list[str]:
    errors: list[str] = []
    build = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
    try:
        default_config = block_at(build, "defaultConfig")
        application_id = field(default_config, "applicationId")
        version_name = field(default_config, "versionName")
        version_code = int(field(default_config, "versionCode"))
    except ValueError as failure:
        return [str(failure)]

    if application_id != RELEASE_APPLICATION_ID:
        errors.append("defaultConfig applicationId is '%s', expected '%s'" % (application_id, RELEASE_APPLICATION_ID))
    if not BASE_VERSION_PATTERN.fullmatch(version_name):
        errors.append("shared release/preview defaultConfig versionName must be MAJOR.MINOR.PATCH without a suffix")
    else:
        major, minor, patch = map(int, version_name.split("."))
        expected_code = major * 10000 + minor * 100 + patch
        if version_code != expected_code:
            errors.append(
                "versionCode %d does not equal MAJOR*10000+MINOR*100+PATCH (%d)" % (version_code, expected_code)
            )
    if not 0 < version_code <= 0x7FFFFFFF:
        errors.append("versionCode must be a positive signed 32-bit integer")
    lowered = version_name.lower()
    for marker in ("dev", "qa", "dirty"):
        if marker in lowered:
            errors.append("defaultConfig versionName '%s' contains internal marker '%s'" % (version_name, marker))
    if re.search(r"(?:^|[.-])[0-9a-f]{7,40}(?:[.-]|$)", lowered):
        errors.append("defaultConfig versionName '%s' contains a commit SHA" % version_name)
    if "applicationIdSuffix" in default_config:
        errors.append("defaultConfig must not carry an applicationIdSuffix; use the build channel")
    if re.search(r"^\s*versionNameSuffix\s*=", default_config, re.MULTILINE):
        errors.append("defaultConfig must not carry a shared versionNameSuffix")
    if '?: "release"' not in build or "orchestella.buildChannel" not in build:
        errors.append("orchestella.buildChannel must default to release")
    if "orchestella2026" in build:
        errors.append("app/build.gradle.kts still contains the historical fallback signing password")

    try:
        build_types = block_at(build, "buildTypes")
        release_block = block_at(build_types, "release")
    except ValueError as failure:
        errors.append(str(failure))
    else:
        if re.search(r"^\s*versionNameSuffix\s*=", release_block, re.MULTILINE):
            errors.append("release must not add a versionNameSuffix to the shared version")
        if not re.search(
            r'buildConfigField\(\s*"boolean"\s*,\s*"DEVELOPMENT_PREVIEW"\s*,\s*"false"\s*\)',
            release_block,
        ):
            errors.append(
                'release buildType must set buildConfigField("boolean", "DEVELOPMENT_PREVIEW", "false") '
                "so formal releases stay on the stable update channel"
            )

    for required_task in (
        "repackReleasePvmPayloadStore",
        "zipalignReleaseFullpkg",
        "verifyReleaseAlignedBeforeSign",
        "signReleaseFullpkg",
        "verifyReleaseFullpkgAligned",
        "verifyReleaseFullpkgSignature",
    ):
        if required_task not in build:
            errors.append(f"app/build.gradle.kts is missing release pVM repack task '{required_task}'")
    if '"--v4-signature-file"' not in build:
        errors.append(
            "verifyReleaseFullpkgSignature must pass --v4-signature-file to verify the generated v4 .idsig"
        )
    if 'inputs.property("signingStoreFile"' not in build or "outputs.upToDateWhen { false }" not in build:
        errors.append(
            "signReleaseFullpkg must track signing inputs and disable stale UP-TO-DATE caching"
        )

    workflow = root / ".github/workflows/release.yml"
    if not workflow.is_file():
        errors.append("missing .github/workflows/release.yml")
    else:
        workflow_text = workflow.read_text(encoding="utf-8")
        if "workflow_dispatch" not in workflow_text:
            errors.append("release workflow has no workflow_dispatch trigger")
        if re.search(r"^\s*push\s*:", workflow_text, re.MULTILINE):
            errors.append("release workflow must not trigger on push")
        if "tools/release/verify_apk.py" not in workflow_text:
            errors.append("release workflow does not run the APK gate")
    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    arguments = parser.parse_args(argv)
    errors = check(arguments.root)
    if errors:
        for error in errors:
            print("FAIL: " + error)
        print("RESULT=FAIL")
        return 1
    print("defaultConfig release identity: PASS")
    print("release workflow dispatch-only gate: PASS")
    print("RESULT=PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
