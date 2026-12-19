#!/usr/bin/env python3
"""Check release licence, NOTICE and corresponding-source consistency.

Standard library only. Run from the repository root:

    python3 tools/release/check_licenses.py
    python3 tools/release/check_licenses.py --root /path/to/checkout

Exit status is 0 only when every check passes.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

PROJECT_LICENSE_MARKERS = (
    "GNU GENERAL PUBLIC LICENSE",
    "Version 3, 29 June 2007",
)

REQUIRED_FILES = (
    "LICENSE",
    "guest-assets/SOURCE-OFFER.txt",
    "tools/qemu-android/gpl/QEMU-GPL-SOURCES.md",
    "app/src/main/assets/NOTICE.GUEST-RUNTIME",
    "app/src/main/assets/NOTICE.QEMU",
    # Single-package round (2026-11-14): the UML engine ships in the main APK,
    # so its notice ships with it (the formalized NOTICE.UML asset).
    "app/src/main/assets/NOTICE.UML",
    # W3-05 (R-05): UML corresponding-source manifest and build-input pin record.
    "app/src/main/assets/UML-BUILD-INPUTS",
    "app/src/main/assets/UML-GPL-SOURCES.md",
    "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt",
)

REFERENCE_DOCS = (
    "app/src/main/assets/NOTICE.QEMU",
    "app/src/main/assets/NOTICE.GUEST-RUNTIME",
    "app/src/main/assets/NOTICE.PHASE5",
    "app/src/main/assets/NOTICE.UML",
    "app/src/main/assets/UML-BUILD-INPUTS",
    "app/src/main/assets/UML-GPL-SOURCES.md",
    "app/src/main/assets/QEMU-GPL-SOURCES.md",
    "guest-assets/GPL-SOURCES.md",
    "guest-assets/SOURCE-OFFER.txt",
    "tools/qemu-android/gpl/QEMU-GPL-SOURCES.md",
    "tools/qemu-android/gpl/NOTICE.QEMU",
)

REFERENCE_RE = re.compile(
    r"(?<![\w/.\-])((?:app/src/main/(?:assets|cpp|java)|guest-assets|tools|docs|research)/[A-Za-z0-9._/\-]+)"
)
# Internal ADR retired from the public tree in commit 9bef053a; its text stays
# in git history while legacy QEMU/Phase-5/guest-runtime records still cite the
# historical path. Every other cited repository path must exist in the checkout.
RETIRED_HISTORICAL_REFS = frozenset({
    "docs/adr/0014-licensing.md",
})
MUSL_MENTION_RE = re.compile(r"\bmusl\s+(\d+\.\d+\.\d+)(?:-r(\d+))?", re.IGNORECASE)
VERSION_RE = re.compile(r"^(\d+\.\d+\.\d+)(?:-r(\d+))?$")

MANIFEST_REL = "tools/release/release_bundle_manifest.json"
MANIFEST_REQUIRED_BASENAMES = (
    "LICENSE",
    "SOURCE-OFFER.txt",
    "QEMU-GPL-SOURCES.md",
    "LICENSE.GPL-2.0",
    "NOTICE.QEMU",
    "NOTICE.GUEST-RUNTIME",
    # Single-package round (2026-11-14): the UML notice rides the bundle too.
    "NOTICE.UML",
    # W3-05 (R-05): UML build inputs and corresponding-source manifest.
    "UML-BUILD-INPUTS",
    "UML-GPL-SOURCES.md",
    "BusyBox-bzip2-LICENSE.txt",
)

BUSYBOX_BZIP2_LICENSE_REL = "app/src/main/assets/licenses/BusyBox-bzip2-LICENSE.txt"
BUSYBOX_BZIP2_NOTICE_LINK = "licenses/BusyBox-bzip2-LICENSE.txt"
BUSYBOX_BZIP2_UPSTREAM_MEMBER = "busybox-1.37.0/archival/libarchive/bz/LICENSE"
BUSYBOX_BZIP2_EXPECTED_SIZE = 1999
BUSYBOX_BZIP2_EXPECTED_SHA256 = "b5a136ed67798e51fe2e0ca0b2a21cb01b904ff0c9f7d563a6292e276607e58f"


class Checker:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.passed = 0
        self.failed = 0

    def check(self, name: str, ok: bool, detail: str = "") -> bool:
        if ok:
            self.passed += 1
            print(f"PASS  {name}")
        else:
            self.failed += 1
            suffix = f": {detail}" if detail else ""
            print(f"FAIL  {name}{suffix}")
        return ok

    def path(self, rel: str) -> Path:
        return self.root / rel

    def exists(self, rel: str) -> bool:
        return self.path(rel).exists()

    def read(self, rel: str) -> str:
        return self.path(rel).read_text(encoding="utf-8", errors="replace")


UML_SOURCE_FIELDS = {'build_entrypoint': 'research/uml-fastboot/build-fast.sh', 'stub_16k_recipe': 'research/uml-kernel-build/build-stub-16k.sh', 'base_defconfig': 'research/uml-kernel-build/defconfigs/linux-bionic.config', 'fast_defconfig': 'research/uml-fastboot/defconfig-fast', 'fast_defconfig_fragment': 'research/uml-fastboot/defconfig-fast.fragment', 'elf_16kb_check_script': 'research/uml-kernel-build/check-16kb-kernel.sh', 'initramfs_init_script': 'research/uml-fastboot/initramfs/init', 'initramfs_launcher_script': 'research/uml-fastboot/initramfs/um-command.sh', 'uml_pty_jni_source': 'app/src/main/cpp/uml_pty_jni.cpp', 'uml_pty_jni_cmake': 'app/src/main/cpp/CMakeLists.txt', 'uml_shm_jni_source': 'app/src/main/cpp/uml_shm_jni.cpp', 'uml_shm_jni_cmake': 'app/src/main/cpp/CMakeLists.txt'}


# The guest PTY is built separately from the JNI PTY; both source receipts
# must match the raw bytes, without changing the historical binary pins.
UML_SOURCE_FIELDS["terminal_pty_guest_source"] = "guest-assets/agent/terminal-pty.c"
UML_SOURCE_FIELDS["udp_relay_guest_source"] = "guest-assets/agent/udp-relay.c"

# In the pinned notice/Java registry these SHA-256 fields occur in stable order.
# A new manifest shape requires review instead of silently skipping an unknown pin.
NOTICE_PIN_SEQUENCE = (
    "uml_kernel_source_tarball", "uml_kernel", "uml_kernel_noinitrd", "uml_stub", "uml_initramfs",
    "rootfs", "uml_net", "uml_passt", "busybox_static_aarch64_bin", "full_profile_kernel",
    "full_profile_stub", "full_profile_initramfs", "gpu_backend_vk_xml", "gpu_backend_host",
)
JAVA_PIN_SEQUENCE = (
    "uml_kernel", "uml_kernel_noinitrd", "uml_stub", "uml_initramfs", "rootfs",
    "full_profile_kernel", "full_profile_kernel_noinitrd", "full_profile_stub",
    "full_profile_initramfs", "full_config_from_manifest", "gpu_backend_vk_xml", "gpu_backend_host",
)
JAVA_REGISTRY = "app/src/main/java/io/github/nyzeep/orchestella/UmlKernelAssets.java"


def reviewed_path(root: Path, relative: str) -> Path:
    current=root
    for part in Path(relative).parts:
        current=current/part
        if current.is_symlink() or getattr(current.lstat(),"st_file_attributes",0)&0x400:
            raise ValueError("link/reparse point in reviewed source path")
    resolved_root = root.resolve()
    resolved_target = current.resolve()
    try:
        resolved_target.relative_to(resolved_root)
    except ValueError as exc:
        raise ValueError("path escapes repository root") from exc
    if not current.is_file():
        raise ValueError("not a regular file")
    return current


def check_uml_registry_digests(checker, fields):
    hex64 = r"(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])"
    for path, sequence in (("app/src/main/assets/NOTICE.UML", NOTICE_PIN_SEQUENCE),
                           (JAVA_REGISTRY, JAVA_PIN_SEQUENCE)):
        try:
            expected=[fields.get(k+"_sha256") for k in sequence]
            if sequence == JAVA_PIN_SEQUENCE:
                manifest=reviewed_path(checker.root,"research/uml-full/manifest.md").read_text(encoding="utf8")
                lines=[v for v in manifest.splitlines() if v.startswith("| " + chr(96) + "kernel-full.config" + chr(96) + " |")]
                if len(lines)!=1:raise ValueError("ambiguous or missing full config row")
                digests=re.findall(hex64,lines[0])
                if len(digests)!=2 or digests[0]!=digests[1]:raise ValueError("full config evidence differs")
                expected[sequence.index("full_config_from_manifest")]=digests[0]
            text=reviewed_path(checker.root,path).read_text(encoding="utf8")
            observed=re.findall(hex64,text)
            ok=all(isinstance(v,str) and re.fullmatch("[0-9a-f]{64}",v) for v in expected) and observed==expected
            checker.check("UML registry digests "+path,ok)
        except (ValueError,OSError,UnicodeError) as exc:
            checker.check("UML registry digests "+path,False,str(exc))

def check_uml_source_receipt(
    checker: Checker,
    uml_build_inputs_rel: str = "app/src/main/assets/UML-BUILD-INPUTS",
) -> None:
    """Bind declared source paths AND raw bytes. This is not a source-bundle or licence ruling."""
    fields = {}
    try:
        path = reviewed_path(checker.root, uml_build_inputs_rel)
        for line in path.read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            key, sep, value = line.partition("=")
            if not sep or not key or key in fields:
                raise ValueError("duplicate or malformed key: " + key)
            fields[key] = value
    except (OSError, UnicodeError, ValueError) as exc:
        checker.check("UML source receipt is readable and unambiguous", False, str(exc))
        return
    check_uml_registry_digests(checker,fields)
    for key, canonical in UML_SOURCE_FIELDS.items():
        label = "UML source receipt " + key
        if not checker.check(label+" matches the required path", fields.get(key) == canonical, canonical):
            continue
        if not checker.check(label+" has a SHA-256", bool(re.fullmatch("[0-9a-f]{64}", fields.get(key+"_sha256","")))):
            continue
        try:
            target=reviewed_path(checker.root,canonical)
            digest=hashlib.sha256(target.read_bytes()).hexdigest()
        except (OSError, ValueError) as exc:
            checker.check(label+" matches raw source bytes",False,str(exc))
            continue
        checker.check(label+" matches raw source bytes",digest==fields[key+"_sha256"],"observed="+digest)


def split_version(value: str) -> tuple[str, str | None] | None:
    match = VERSION_RE.match(value.strip())
    if not match:
        return None
    return match.group(1), match.group(2)


def check_root_license(checker: Checker) -> None:
    rel = "LICENSE"
    if not checker.check("root LICENSE exists", checker.exists(rel)):
        return
    text = checker.read(rel)
    missing = [marker for marker in PROJECT_LICENSE_MARKERS if marker not in text]
    checker.check(
        "root LICENSE is the GNU GPL version 3 text",
        not missing,
        f"missing {missing}",
    )


def check_required_files(checker: Checker) -> None:
    for rel in REQUIRED_FILES:
        checker.check(f"required file exists: {rel}", checker.exists(rel))


def load_agent_musl_version(checker: Checker, rel: str) -> tuple[str, str | None] | None:
    if not checker.exists(rel):
        checker.check("guest-agent input lock is readable", False, f"missing {rel}")
        return None
    try:
        data = json.loads(checker.read(rel))
    except (json.JSONDecodeError, OSError) as exc:
        checker.check("guest-agent input lock is valid JSON", False, str(exc))
        return None
    packages = {
        package.get("name"): package.get("version")
        for package in data.get("provenance", {}).get("packages", [])
    }
    raw = packages.get("musl")
    if not raw:
        checker.check(
            "guest-agent input lock pins musl",
            False,
            "provenance.packages has no musl entry",
        )
        return None
    parsed = split_version(raw)
    if parsed is None:
        checker.check(
            "guest-agent input lock musl version is parseable",
            False,
            f"unexpected version {raw!r}",
        )
        return None
    return parsed


def check_notice_musl(checker: Checker) -> None:
    lock_rel = "tools/phase5/guest-agent-inputs.lock.json"
    notice_rel = "app/src/main/assets/NOTICE.GUEST-RUNTIME"
    expected = load_agent_musl_version(checker, lock_rel)
    if expected is None or not checker.exists(notice_rel):
        if not checker.exists(notice_rel):
            checker.check("NOTICE.GUEST-RUNTIME exists", False, f"missing {notice_rel}")
        return

    text = checker.read(notice_rel)
    expected_base, expected_revision = expected
    mentions = MUSL_MENTION_RE.findall(text)
    if not checker.check(
        "NOTICE.GUEST-RUNTIME names a musl version",
        bool(mentions),
        "no 'musl X.Y.Z' mention found",
    ):
        return

    exact = any(
        base == expected_base and revision == (expected_revision or "")
        for base, revision in mentions
    )
    checker.check(
        "NOTICE.GUEST-RUNTIME musl package matches the guest-agent lock",
        exact,
        f"expected musl {expected_base}"
        + (f"-r{expected_revision}" if expected_revision else "")
        + f", found {mentions}",
    )
    conflicting = [
        (base, revision)
        for base, revision in mentions
        if base != expected_base or (revision and revision != expected_revision)
    ]
    checker.check(
        "NOTICE.GUEST-RUNTIME has no conflicting musl version",
        not conflicting,
        f"conflicting mentions {conflicting}",
    )
    checker.check(
        "NOTICE.GUEST-RUNTIME cites the agent build-input lock",
        lock_rel in text,
        f"{lock_rel} is not referenced",
    )
    checker.check(
        "NOTICE.GUEST-RUNTIME separates the initramfs musl pin",
        "guest-assets/inputs/inputs.lock" in text
        and "MUSL_VERSION=1.2.5" in text,
        "agent and initramfs musl pins are not distinguished",
    )


def check_gpl_sources_musl(checker: Checker) -> None:
    lock_rel = "guest-assets/inputs/inputs.lock"
    manifest_rel = "guest-assets/GPL-SOURCES.md"
    if not checker.check(
        "guest-assets inputs.lock exists", checker.exists(lock_rel)
    ):
        return
    lock_text = checker.read(lock_rel)
    match = re.search(r"^MUSL_VERSION=(\S+)\s*$", lock_text, re.MULTILINE)
    if not match:
        checker.check(
            "inputs.lock defines MUSL_VERSION", False, "MUSL_VERSION not found"
        )
        return
    lock_version = match.group(1)
    if not checker.check("GPL-SOURCES.md exists", checker.exists(manifest_rel)):
        return
    text = checker.read(manifest_rel)
    section_match = re.search(
        r"^##\s+musl[^\n]*\n(.*?)(?=^##\s|\Z)", text, re.MULTILINE | re.DOTALL
    )
    if not section_match:
        checker.check(
            "GPL-SOURCES.md has a musl section", False, "no '## musl' heading"
        )
        return
    section = section_match.group(1)
    listed_versions = re.findall(r"Version:\s*`?([^`\s]+)`?", section)
    archive_versions = re.findall(r"musl-(\d+\.\d+\.\d+)\.tar", section)
    ok = (
        lock_version in listed_versions
        and listed_versions
        and all(version == lock_version for version in listed_versions)
        and all(version == lock_version for version in archive_versions)
    )
    checker.check(
        "GPL-SOURCES.md initramfs musl matches inputs.lock",
        bool(ok),
        f"inputs.lock MUSL_VERSION={lock_version}, "
        f"manifest versions={listed_versions}, archive versions={archive_versions}",
    )
    checker.check(
        "GPL-SOURCES.md cites the initramfs input lock",
        lock_rel in text,
        f"{lock_rel} is not referenced",
    )
    checker.check(
        "GPL-SOURCES.md states the project GPL-3.0-or-later licence",
        "GPL-3.0-or-later" in text
        and "repository's Apache-2.0 license" not in text,
        "project code licence statement is missing or still Apache-2.0",
    )


PROJECT_SPDX_FILES = (
    "guest-assets/display/display-relay.py",
    "guest-assets/initramfs/init",
    "tools/uml-vk-host/src/uml_vk_host.c",
    "app/src/main/cpp/uml_shm_jni.cpp",
)

GPU_BACKEND_LOCK_REL = "tools/uml-vk-host/uml-vk-host.lock.json"
GPU_BACKEND_SRC_DIR_REL = "tools/uml-vk-host/src"
GPU_GUEST_ICD_SRC_DIR_REL = "tools/uml-vk-guest-icd/src"
SHM_CAPTURE_SRC_DIR_REL = "tools/uml-shm-capture/src"
GPU_BACKEND_SRC_SUFFIXES = (".c", ".h", ".inc")
GPU_BACKEND_VK_XML_SHA256 = "26a2b1c954526c92fb4e2178e1b3ed3eddfacd6f1b64897c0e7ef6feebf30c82"
GPU_BACKEND_ATTRIBUTION_DOCS = (
    "app/src/main/assets/NOTICE.UML",
    "app/src/main/assets/UML-BUILD-INPUTS",
    "app/src/main/assets/UML-GPL-SOURCES.md",
)


def check_gpu_backend_lock_and_attribution(checker: Checker) -> None:
    if checker.check(
        f"GPU backend lock exists: {GPU_BACKEND_LOCK_REL}",
        checker.exists(GPU_BACKEND_LOCK_REL),
    ):
        try:
            data = json.loads(checker.read(GPU_BACKEND_LOCK_REL))
        except (json.JSONDecodeError, OSError) as exc:
            checker.check("uml-vk-host.lock.json is valid JSON", False, str(exc))
            data = None
        if isinstance(data, dict):
            checker.check("uml-vk-host.lock.json is valid JSON", True)
            upstream = data.get("upstream_vulkan_headers")
            upstream = upstream if isinstance(upstream, dict) else {}
            host_binary = data.get("host_binary")
            host_binary = host_binary if isinstance(host_binary, dict) else {}

            checker.check(
                "uml-vk-host.lock.json locks Vulkan-Headers license",
                upstream.get("license") == "Apache-2.0 OR MIT",
                f"expected 'Apache-2.0 OR MIT', got {upstream.get('license')!r}",
            )
            checker.check(
                "uml-vk-host.lock.json locks registry/vk.xml sha256",
                upstream.get("vk_xml_sha256") == GPU_BACKEND_VK_XML_SHA256,
                f"expected {GPU_BACKEND_VK_XML_SHA256}, got {upstream.get('vk_xml_sha256')!r}",
            )
            checker.check(
                "uml-vk-host.lock.json locks host_binary license",
                host_binary.get("license") == "GPL-3.0-or-later",
                f"expected 'GPL-3.0-or-later', got {host_binary.get('license')!r}",
            )
            align = host_binary.get("pt_load_align_min")
            align_ok = isinstance(align, int) and not isinstance(align, bool) and align >= 16384
            checker.check(
                "uml-vk-host.lock.json enforces 16 KB PT_LOAD alignment",
                align_ok,
                f"expected integer >= 16384, got {align!r}",
            )
        elif data is not None:
            checker.check("uml-vk-host.lock.json is valid JSON", False, "root must be a JSON object")

    for rel in GPU_BACKEND_ATTRIBUTION_DOCS:
        if not checker.exists(rel):
            continue
        text = checker.read(rel)
        ok = (
            "libuml_vk_host.so" in text
            and "Vulkan-Headers" in text
            and "v1.4.309" in text
        )
        checker.check(
            f"{rel} declares libuml_vk_host.so and Vulkan-Headers v1.4.309",
            ok,
            "missing libuml_vk_host.so, Vulkan-Headers, or v1.4.309 attribution",
        )


def check_phase5_notice(checker: Checker) -> None:
    rel = "app/src/main/assets/NOTICE.PHASE5"
    if not checker.check(f"Phase 5 notice exists: {rel}", checker.exists(rel)):
        return
    text = checker.read(rel)
    checker.check(
        "NOTICE.PHASE5 states the project GPL-3.0-or-later licence",
        "GPL-3.0-or-later" in text and "under Apache License 2.0" not in text,
        "project code is still labelled Apache-2.0",
    )


def check_busybox_bzip2_notice_files(checker: Checker) -> None:
    try:
        lic = reviewed_path(checker.root, BUSYBOX_BZIP2_LICENSE_REL)
        raw = lic.read_bytes()
        ok = (
            len(raw) == BUSYBOX_BZIP2_EXPECTED_SIZE
            and hashlib.sha256(raw).hexdigest() == BUSYBOX_BZIP2_EXPECTED_SHA256
        )
        checker.check(
            "BusyBox-bzip2-LICENSE.txt matches pinned upstream bytes",
            ok,
            f"bytes={len(raw)} sha256={hashlib.sha256(raw).hexdigest()}",
        )
    except (OSError, ValueError) as exc:
        checker.check("BusyBox-bzip2-LICENSE.txt matches pinned upstream bytes", False, str(exc))

    ref_re = re.compile(r"(?<![\w./-])" + re.escape(BUSYBOX_BZIP2_NOTICE_LINK) + r"(?![\w./-])")
    for rel in ("app/src/main/assets/NOTICE.UML", "app/src/main/assets/UML-GPL-SOURCES.md"):
        if not checker.exists(rel):
            continue
        text = checker.read(rel)
        checker.check(
            f"{rel} references {BUSYBOX_BZIP2_NOTICE_LINK}",
            bool(ref_re.search(text)),
            f"missing exact reference to {BUSYBOX_BZIP2_NOTICE_LINK}",
        )
        if rel.endswith("UML-GPL-SOURCES.md"):
            checker.check(
                f"{rel} cites BusyBox bzip2 upstream member and SHA-256",
                BUSYBOX_BZIP2_UPSTREAM_MEMBER in text and BUSYBOX_BZIP2_EXPECTED_SHA256 in text,
                f"missing {BUSYBOX_BZIP2_UPSTREAM_MEMBER} or {BUSYBOX_BZIP2_EXPECTED_SHA256}",
            )


def check_project_spdx(checker: Checker) -> None:
    checked: set[str] = set()
    for rel in PROJECT_SPDX_FILES:
        checked.add(rel)
        if not checker.check(f"project source exists: {rel}", checker.exists(rel)):
            continue
        text = checker.read(rel)
        checker.check(
            f"project source carries GPL-3.0-or-later SPDX: {rel}",
            "SPDX-License-Identifier: GPL-3.0-or-later" in text
            and "SPDX-License-Identifier: Apache-2.0" not in text,
            "expected GPL-3.0-or-later SPDX and no Apache-2.0 SPDX",
        )

    for label, src_dir_rel in (
        ("GPU backend", GPU_BACKEND_SRC_DIR_REL),
        ("GPU guest ICD", GPU_GUEST_ICD_SRC_DIR_REL),
        ("SHM capture", SHM_CAPTURE_SRC_DIR_REL),
    ):
        gpu_src_dir = checker.path(src_dir_rel)
        if checker.check(
            f"{label} source dir exists: {src_dir_rel}",
            gpu_src_dir.is_dir(),
        ):
            gpu_src_files = sorted(
                p for p in gpu_src_dir.iterdir()
                if p.is_file() and p.suffix in GPU_BACKEND_SRC_SUFFIXES
            )
            checker.check(
                f"{label} source dir contains C/header/inc sources: {src_dir_rel}",
                bool(gpu_src_files),
                f"no *{GPU_BACKEND_SRC_SUFFIXES} files found",
            )
            for path in gpu_src_files:
                rel = path.relative_to(checker.root).as_posix()
                if rel in checked:
                    continue
                checked.add(rel)
                text = checker.read(rel)
                checker.check(
                    f"project source carries GPL-3.0-or-later SPDX: {rel}",
                    "SPDX-License-Identifier: GPL-3.0-or-later" in text
                    and "SPDX-License-Identifier: Apache-2.0" not in text,
                    "expected GPL-3.0-or-later SPDX and no Apache-2.0 SPDX",
                )


def extract_references(text: str) -> set[str]:
    references: set[str] = set()
    for match in REFERENCE_RE.finditer(text):
        reference = match.group(1).rstrip(".,;:)")
        if reference and not reference.endswith("//"):
            references.add(reference)
    return references


def check_references(checker: Checker) -> None:
    missing: dict[str, list[str]] = {}
    for rel in REFERENCE_DOCS:
        if not checker.exists(rel):
            continue
        for reference in sorted(extract_references(checker.read(rel))):
            if reference in RETIRED_HISTORICAL_REFS:
                continue
            if not checker.exists(reference):
                missing.setdefault(rel, []).append(reference)
    detail = "; ".join(
        f"{doc}: {', '.join(refs)}" for doc, refs in sorted(missing.items())
    )
    checker.check(
        "all repository-relative paths cited by NOTICE/GPL records exist",
        not missing,
        detail,
    )


def check_release_manifest(checker: Checker) -> None:
    if not checker.check(
        "release bundle manifest exists", checker.exists(MANIFEST_REL)
    ):
        return
    try:
        data = json.loads(checker.read(MANIFEST_REL))
    except json.JSONDecodeError as exc:
        checker.check("release bundle manifest is valid JSON", False, str(exc))
        return
    files = data.get("files")
    if not isinstance(files, list) or not all(isinstance(item, str) for item in files):
        checker.check(
            "release bundle manifest lists file paths",
            False,
            "'files' must be a list of repository-relative strings",
        )
        return
    checker.check(
        "release bundle manifest lists at least one file", bool(files), "empty list"
    )
    missing = [rel for rel in files if not checker.exists(rel)]
    checker.check(
        "every release bundle manifest file exists",
        not missing,
        f"missing {missing}",
    )
    basenames = {Path(rel).name for rel in files}
    for name in MANIFEST_REQUIRED_BASENAMES:
        checker.check(
            f"release bundle manifest includes {name}",
            name in basenames,
            f"{name} not listed",
        )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--root",
        default=str(Path(__file__).resolve().parents[2]),
        help="repository root to check (default: the checkout containing this script)",
    )
    parser.add_argument(
        "--uml-build-inputs",
        default="app/src/main/assets/UML-BUILD-INPUTS",
        help="repo-relative UML-BUILD-INPUTS receipt to verify (for candidate verification without mutating historical receipts)",
    )
    args = parser.parse_args(argv)

    checker = Checker(Path(args.root).resolve())
    print(f"License consistency check: {checker.root}")
    check_root_license(checker)
    check_required_files(checker)
    check_uml_source_receipt(checker, args.uml_build_inputs)
    check_notice_musl(checker)
    check_gpl_sources_musl(checker)
    check_project_spdx(checker)
    check_gpu_backend_lock_and_attribution(checker)
    check_busybox_bzip2_notice_files(checker)
    check_phase5_notice(checker)
    check_references(checker)
    check_release_manifest(checker)

    print(f"SUMMARY: {checker.passed} passed, {checker.failed} failed")
    return 0 if checker.failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
