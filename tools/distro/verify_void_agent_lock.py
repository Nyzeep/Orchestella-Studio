#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Cross-check the isolated Void QA guest-agent source and constant hash locks.

Covers guest-assets/agent/guest-agent.c, build_void_agent.py, OfficialVoidCatalog.java,
w0211_distro_guest.sh, prepare_uml_trial.py, and the Flutter import hint. Optionally
cross-checks an external reproduction checklist Markdown file and/or build.json.

Does NOT touch tools/release/guest_agent_runtime.json (which pins the release QEMU initramfs).
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))
import build_void_agent as agent_builder

DEFAULT_FILES = {
    "source": ROOT / "guest-assets/agent/guest-agent.c",
    "catalog": ROOT / "runtime/distro/src/main/java/io/github/nyzeep/orchestella/runtime/distro/OfficialVoidCatalog.java",
    "guest_script": ROOT / "tools/device-validation/w0211_distro_guest.sh",
    "prepare_script": ROOT / "tools/distro/prepare_uml_trial.py",
    "wizard_dart": ROOT / "orchestella_flutter/lib/ui/features/distros/install_wizard_screen.dart",
}
PINNED_SIZE = 663560
PINNED_OBJECT_SHA256 = agent_builder.OBJECT_SHA256
PINNED_AGENT_NAME = "void-runit-agent"


def _read_regular_bytes(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Expected regular file: {path}")
    return path.read_bytes()


def _require_match(pattern, text, expected, label):
    match = re.search(pattern, text, re.S)
    if not match or match.group(1) != expected:
        found = match.group(1) if match else None
        raise ValueError(f"{label}: expected {expected!r}, found {found!r}")


def verify_checklist(checklist_path, *, source_sha256, agent_sha256,
                     object_sha256=PINNED_OBJECT_SHA256, size=PINNED_SIZE,
                     packages=None):
    text = _read_regular_bytes(checklist_path).decode("utf8")
    expected_pkgs = agent_builder.PACKAGES if packages is None else packages
    formatted_size = f"{size:,}"
    required_literals = (
        ("source path", "guest-assets/agent/guest-agent.c"),
        ("agent name", PINNED_AGENT_NAME),
        ("source sha256", source_sha256),
        ("object sha256", object_sha256),
        ("agent sha256", agent_sha256),
        ("formatted size", formatted_size),
        ("size", str(size)),
    )
    for label, literal in required_literals:
        if literal not in text:
            raise ValueError(f"Checklist missing {label}: {literal}")
    # Cross-check both the summary table and section 4 reproduction receipt lines.
    _require_match(r"\| 源码 SHA-256 \| `([0-9a-f]{64})` \|", text, source_sha256, "checklist table source_sha256")
    _require_match(r"\| 目标文件 SHA-256 \| `([0-9a-f]{64})` \|", text, object_sha256, "checklist table object_sha256")
    _require_match(r"\| 产物 SHA-256 \| `([0-9a-f]{64})` \|", text, agent_sha256, "checklist table agent_sha256")
    _require_match(r"\| 产物体积 \| `([0-9,]+)` 字节 \|", text, formatted_size, "checklist table size")
    _require_match(r"`source_sha256`: `([0-9a-f]{64})`", text, source_sha256, "checklist receipt source_sha256")
    _require_match(r"`object_sha256`: `([0-9a-f]{64})`", text, object_sha256, "checklist receipt object_sha256")
    _require_match(r"`agent_sha256`: `([0-9a-f]{64})`", text, agent_sha256, "checklist receipt agent_sha256")
    _require_match(r"`size`: `([0-9]+)`", text, str(size), "checklist receipt size")
    for pkg, ver in expected_pkgs.items():
        _require_match(
            rf"\| `{re.escape(pkg)}` \| `([^`]+)` \|",
            text,
            ver,
            f"checklist package {pkg}",
        )


def verify_build_json(build_json_path, *, source_sha256, agent_sha256,
                      object_sha256=PINNED_OBJECT_SHA256, size=PINNED_SIZE,
                      packages=None):
    data = json.loads(_read_regular_bytes(build_json_path).decode("utf8"))
    # Original receipts predate the in-memory delta and omit this field.
    if "delta_input_sha256" in data and data["delta_input_sha256"] != agent_builder.CURRENT_SOURCE_SHA256:
        raise ValueError("build.json delta_input_sha256 differs")
    expected_pkgs = agent_builder.PACKAGES if packages is None else packages
    expected = {
        "source": "guest-assets/agent/guest-agent.c",
        "source_sha256": source_sha256,
        "object_sha256": object_sha256,
        "agent_sha256": agent_sha256,
        "size": size,
        "packages": expected_pkgs,
        "scope": "void-musl-qa-only",
    }
    for key, value in expected.items():
        if data.get(key) != value:
            raise ValueError(f"build.json {key}: expected {value!r}, found {data.get(key)!r}")


def verify_void_agent_lock(*, files=None, checklist=None, build_json=None,
                           source_sha256=agent_builder.SOURCE_SHA256,
                           agent_sha256=agent_builder.AGENT_SHA256,
                           object_sha256=PINNED_OBJECT_SHA256,
                           size=PINNED_SIZE,
                           packages=None):
    paths = dict(DEFAULT_FILES)
    if files:
        paths.update(files)

    actual_source_sha = hashlib.sha256(agent_builder.pinned_source(paths["source"])).hexdigest()
    if actual_source_sha != source_sha256:
        raise ValueError(
            f"guest-agent.c SHA-256 mismatch: expected {source_sha256}, found {actual_source_sha}"
        )

    catalog = _read_regular_bytes(paths["catalog"]).decode("utf8")
    _require_match(r'AGENT\s*=\s*"([^"]+)"', catalog, PINNED_AGENT_NAME, "OfficialVoidCatalog.AGENT")
    size_match = re.search(r"AGENT_SIZE\s*=\s*([0-9_]+)L\s*;", catalog)
    if not size_match or int(size_match.group(1).replace("_", "")) != size:
        raise ValueError(f"OfficialVoidCatalog.AGENT_SIZE mismatch: found {size_match.group(1) if size_match else None!r}")
    _require_match(r'AGENT_SHA256\s*=\s*"([0-9a-f]{64})"', catalog, agent_sha256, "OfficialVoidCatalog.AGENT_SHA256")

    guest_script = _read_regular_bytes(paths["guest_script"]).decode("utf8")
    _require_match(
        r"/usr/bin/orchestella-guest-agent \| cut -d' ' -f1\)\" = ([0-9a-f]{64})",
        guest_script,
        agent_sha256,
        "w0211_distro_guest.sh agent SHA-256",
    )

    prepare_script = _read_regular_bytes(paths["prepare_script"]).decode("utf8")
    _require_match(
        r'copy_checked\(agent, dest / "agent", inputs\["agent"\], ([0-9]+)\)',
        prepare_script,
        str(size),
        "prepare_uml_trial.py agent size",
    )

    wizard_dart = _read_regular_bytes(paths["wizard_dart"]).decode("utf8")
    if f"{PINNED_AGENT_NAME}（{size} 字节，SHA-256 前缀 {agent_sha256[:12]}）" not in wizard_dart:
        raise ValueError("install_wizard_screen.dart void agent hint disagrees with lock")

    if checklist is not None:
        verify_checklist(
            checklist,
            source_sha256=source_sha256,
            agent_sha256=agent_sha256,
            object_sha256=object_sha256,
            size=size,
            packages=packages,
        )
    if build_json is not None:
        verify_build_json(
            build_json,
            source_sha256=source_sha256,
            agent_sha256=agent_sha256,
            object_sha256=object_sha256,
            size=size,
            packages=packages,
        )

    return {
        "scope": "void-musl-qa-only",
        "source_sha256": actual_source_sha,
        "object_sha256": object_sha256,
        "agent_sha256": agent_sha256,
        "size": size,
        "checklist_verified": checklist is not None,
        "build_json_verified": build_json is not None,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checklist", type=Path, help="Optional Void reproduction checklist Markdown")
    parser.add_argument("--build-json", type=Path, help="Optional build.json receipt from build_void_agent.py")
    args = parser.parse_args()
    print(json.dumps(verify_void_agent_lock(checklist=args.checklist, build_json=args.build_json), indent=2))
