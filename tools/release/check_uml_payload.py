#!/usr/bin/env python3
"""Release gate: a flag-on UML build must ship the fast profile it accounts for.

Why this exists
---------------
review P2-1 (UML payload productization round, 2026-11-12): when
`-Porchestella.uml.bundledFastProfile=true` is passed without
`-Porchestella.uml.fastProfileDir`, the gradle task `stageUmlFastProfile`
records the absence and skips with only a WARN in the build log. The hosted
release gate is the sanctioned exemption (ACR D1: a clean checkout cannot
carry the git-ignored U1 artifacts), but a packaging machine that forgets the
dir would still ship a "flag-on" APK whose UML lane answers MISSING_ASSET —
and the only evidence would be that dead log line. This gate re-proves the
payload at the artifact level, from the APK alone:

  - `assets/uml-fast-profile-v1.sha256` (the accounting manifest
    `stageUmlFastProfile` writes) and `assets/uml-net-helper-v1.sha256`
    (the Gate 2 pair `stageUmlNetHelper` writes, added 2026-11-14) are read
    FROM the APK, never from the build tree. The script carries no pins of
    its own: the pins live in `UmlKernelAssets.FastProfile.PIN_MANIFEST` and
    the gradle `umlNetHelperPins` map, and the build already failed the
    staged files against them, so this gate only needs the APK's internal
    consistency — shipped bytes vs the manifests shipped alongside them.
  - every manifest line must match the APK entry it accounts for: the native
    libraries ship under `lib/arm64-v8a/` (jniLibs unpacking), every other
    accounted artifact (the optional rootfs tar) ships as a java resource at
    the APK root (the `initramfs.cpio.gz` precedent). A digest mismatch, a
    missing entry, or an unparsable manifest line fails the gate with the
    full diff.
  - an APK with neither manifest is the honest-degradation shape (a flag-off
    build, or the sanctioned hosted exemption): the runtime answers
    MISSING_ASSET at width 0 and the app still boots, so — unlike the QEMU
    gate, which must refuse — this gate SKIPs with the reason and exits 0.
    `--require-payload` (and `--fullpkg`, which implies it) flips that: the
    packaging machine, which KNOWS it staged the UML artifacts, asserts
    positively that the payload is really in the APK; there a skip is a
    failure, and BOTH manifests are required — a fast-profile-only or
    net-helper-only half-package fails the gate (the review fix, 2026-11-14:
    a single missing manifest is exactly the SPAWN_FAILED-at-runtime shape
    the release pipeline claims to refuse). That is the closing move for
    P2-1: the exemption stays honest, and the machine that promised the
    payload proves it.
  - `--fullpkg` (2026-11-14 single-package round) is the complete-package
    smoke: both UML manifests, the embedded rootfs tar, the pVM compiler
    manifest (`assets/PVM-COMPILER-MANIFEST`, its three pinned libraries
    reconciled against the shipped APK entries) and the QEMU manifest
    (`assets/runtime-artifacts-v1.sha256`, every entry reconciled) in one
    pass. A fullpkg build carries every engine in one APK; this is the
    artifact-level proof that nothing was left behind. W1-04 (R-08,
    2026-11-22) adds the GPL notice itself to that proof: the packaged
    `assets/NOTICE.UML` text is parsed for its declared UML-lane entries
    (the `lib/<abi>/libuml_*.so` native libraries and the declared Alpine
    rootfs tar) and reconciled against the APK in both directions — every
    declared entry must be really shipped, and every shipped `lib/<abi>/`
    `libuml_*` entry must be declared. Missing notice, missing entries or
    undeclared entries all fail the gate. The declaration set is read from
    the shipped notice text; this script pins no notice content of its own.
    W3-05 (R-05, 2026-11-24) surfaces any unresolved `OPEN:` markers in
    `assets/NOTICE.UML` as informational `UML_NOTICE_OPEN_ITEM` lines during
    `--fullpkg`, and adds `--require-release-attribution-closed` to fail
    closed whenever any `OPEN:` item remains or `assets/UML-BUILD-INPUTS` /
    `assets/UML-GPL-SOURCES.md` is missing from the APK.

Standard library only; no network.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import re
import string
import struct
import sys
import tempfile
import zipfile
import zlib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Sequence

FAST_MANIFEST_ENTRY = "assets/uml-fast-profile-v1.sha256"
FULL_MANIFEST_ENTRY = "assets/uml-full-profile-v1.sha256"
GPU_BACKEND_MANIFEST_ENTRY = "assets/uml-gpu-backend-v1.sha256"
GPU_GUEST_ASSETS_PREFIX = "assets/uml-gpu-guest/"
SHM_CAPTURE_PREFIX = "assets/uml-display-guest/"
SHM_CAPTURE_NAME = "orchestella-shm-capture"
GPU_GUEST_ICD_SO_ENTRY = GPU_GUEST_ASSETS_PREFIX + "libvulkan_orchestella.so"
GPU_GUEST_ICD_JSON_ENTRY = GPU_GUEST_ASSETS_PREFIX + "orchestella_icd.json"
GPU_GUEST_ALLOWED_ENTRIES: frozenset[str] = frozenset({
    GPU_GUEST_ICD_SO_ENTRY,
    GPU_GUEST_ICD_JSON_ENTRY,
})
NET_HELPER_MANIFEST_ENTRY = "assets/uml-net-helper-v1.sha256"
PVM_MANIFEST_ENTRY = "assets/PVM-COMPILER-MANIFEST"
QEMU_MANIFEST_ENTRY = "assets/runtime-artifacts-v1.sha256"
LIB_DIR = "lib/arm64-v8a/"
# The two artifacts stageUmlFastProfile always stages (linux-fast -> the kernel
# image, stub_exe -> the 16 KB-relinked helper). Named under their packaged
# names; the manifest itself spells packaged names for exactly these two.
REQUIRED_FAST_NAMES: tuple[str, ...] = ("libuml_kernel.so", "libuml_stub.so")
# W01-02 full-smp-arm64 artifacts staged by stageUmlFullProfile.
REQUIRED_FULL_NAMES: tuple[str, ...] = ("libuml_kernel_full.so", "libuml_stub_full.so")
# W04-07 uml-vk-host-arm64 optional QA GPU backend staged by stageUmlGpuBackend.
REQUIRED_GPU_BACKEND_NAMES: tuple[str, ...] = ("libuml_vk_host.so",)
# Strict W04-06 §4.1.1 DT_NEEDED allowlist for libuml_vk_host.so (dlopen-only Vulkan).
ALLOWED_GPU_DT_NEEDED: frozenset[str] = frozenset({"libdl.so", "libc.so", "liblog.so"})
# The Gate 2 pair stageUmlNetHelper always stages (umnet supervisor + passt).
REQUIRED_NET_HELPER_NAMES: tuple[str, ...] = ("libuml_net.so", "libuml_passt.so")
# The embedded rootfs tar a full-package build must carry (the provisioner's
# embedded channel consumes it; the CDN chain stays the repair channel).
FULLPKG_ROOTFS_TAR = "alpine-minirootfs-3.22.2-aarch64.tar.gz"
# The pVM payload entries a full-package build must carry: the manifest-pinned
# compiler libraries plus the two payload libraries (payload_binary per the
# manifest, and the AVF lane payload).
PVM_REQUIRED_SOS: tuple[str, ...] = (
    "libfastlane_payload.so",
    "libpvm_compiler_payload.so",
    "libLLVM.so",
    "libclang-cpp.so",
    "libc++_shared.so",
)
# QEMU manifest key -> APK entry. The kernel and the notices ship under
# assets/, the initramfs as a java resource at the APK root, the native
# library under lib/<abi>/.
QEMU_ENTRY_FOR_KEY: dict[str, str] = {
    "Image": "assets/Image",
    "initramfs.cpio.gz": "initramfs.cpio.gz",
    "QEMU-BUILD-INPUTS": "assets/QEMU-BUILD-INPUTS",
    "QEMU-GPL-SOURCES.md": "assets/QEMU-GPL-SOURCES.md",
    "LICENSE.GPL-2.0": "assets/LICENSE.GPL-2.0",
    "NOTICE.QEMU": "assets/NOTICE.QEMU",
}
# The GPL notice of record for the UML lane (W1-04, R-08): AGP ships
# app/src/main/assets/NOTICE.UML at assets/NOTICE.UML, and the fullpkg smoke
# reconciles its declarations against the shipped entries.
NOTICE_UML_ENTRY = "assets/NOTICE.UML"
# W3-05 (R-05): UML corresponding-source companion records required when
# --require-release-attribution-closed is asserted on a release fullpkg APK.
UML_BUILD_INPUTS_ENTRY = "assets/UML-BUILD-INPUTS"
UML_GPL_SOURCES_ENTRY = "assets/UML-GPL-SOURCES.md"
UML_RELEASE_ATTRIBUTION_ENTRIES: tuple[str, ...] = (
    UML_BUILD_INPUTS_ENTRY,
    UML_GPL_SOURCES_ENTRY,
)
# Shipped UML native libraries are exactly the APK entries matching
# lib/<abi>/libuml_*; every one of them must be declared by the notice.
_APK_UML_LIB_ENTRY = re.compile(r"lib/[^/]+/libuml_")
_FULL_PROFILE_LIB_ENTRY = re.compile(r"^lib/[^/]+/libuml_.*_full\.so$")
_GPU_BACKEND_LIB_ENTRY = re.compile(r"^lib/[^/]+/libuml_vk_host\.so$")
_PIN_SOURCE_LINE_RE = re.compile(r'"([0-9a-f]{64})  ([A-Za-z0-9._\-]+)"')
_FULL_PROFILE_HEADER_RE = re.compile(r"^#\s*profile\s*=\s*(\S+)\s*$")
# The declaration grammar NOTICE.UML actually uses (pinned by the tests
# against the real asset): path tokens `lib/<abi>/libuml_*.so`, bare packaged
# names `libuml_*.so` in running text, and the declared `.tar.gz` baseline.
_NOTICE_LIB_PATH_TOKEN = re.compile(r"lib/[^/\s]+/libuml_[A-Za-z0-9._+-]+\.so")
_NOTICE_LIB_NAME_TOKEN = re.compile(r"libuml_[A-Za-z0-9._+-]+\.so")
_NOTICE_TAR_TOKEN = re.compile(r"[A-Za-z0-9][A-Za-z0-9._+-]*\.tar\.gz")
_NOTICE_OPEN_MARKER = re.compile(r"\bOPEN:")
_NOTICE_LIST_ITEM_RE = re.compile(r"^\s*-\s+")
_NOTICE_HEADING_RULE_RE = re.compile(r"^\s*[-=]{3,}\s*$")
_NOTICE_OPTIONAL_FULL_SECTION_RE = re.compile(
    r"(?ms)^full-smp-arm64 optional (?:QA )?profile.*?(?=^[A-Za-z0-9_./() -]+\n[-=]{3,}\s*$|\Z)"
)
_NOTICE_OPTIONAL_GPU_SECTION_RE = re.compile(
    r"(?ms)^uml-vk-host-arm64 optional QA GPU backend.*?(?=^[A-Za-z0-9_./() -]+\n[-=]{3,}\s*$|\Z)"
)


@dataclass(frozen=True)
class Problem:
    entry: str
    reason: str
    code: str = ""


@dataclass(frozen=True)
class Verified:
    entry: str
    digest: str


@dataclass
class Result:
    status: str  # "ok" | "skip" | "fail" | "error"
    problems: list[Problem] = field(default_factory=list)
    verified: list[Verified] = field(default_factory=list)
    reason: str = ""
    notice_open_items: list[str] = field(default_factory=list)
    failure_codes: list[str] = field(default_factory=list)
    verified_scope: str = "uml-payload"


def parse_manifest(text: str, manifest_entry: str) -> tuple[dict[str, str], list[Problem]]:
    """`<sha256>  <name>` lines -> ({name: digest}, unparsable-line problems).

    The manifests are machine-written by the staging tasks, so unlike the
    QEMU gate's lenient parser this one treats every non-blank, non-comment
    line that does not match the grammar as a finding: a manifest that cannot
    be parsed must not be waved through as "no evidence of a problem".
    """
    digests: dict[str, str] = {}
    problems: list[Problem] = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        # hexdigits via the stdlib constant: a literal alphabet here would read
        # as a 16-hex run to the sensitive-data gate (token_shape) for no gain.
        if len(parts) != 2 or len(parts[0]) != 64 or any(c not in string.hexdigits for c in parts[0]):
            problems.append(Problem(manifest_entry, f"unparsable manifest line: {line!r}"))
            continue
        digest, name = parts[0].lower(), parts[1]
        if name in digests and digests[name] != digest:
            problems.append(Problem(name, f"manifest accounts for {name!r} twice with different digests"))
        digests[name] = digest
    return digests, problems


def apk_entry_for(manifest_name: str) -> str:
    """The APK entry a packaged manifest name accounts for.

    The gradle staging writes packaged names: the native libraries unpack
    from jniLibs under `lib/<abi>/`, everything else (the optional rootfs
    tar) ships as a java resource at the APK root.
    """
    if manifest_name.endswith(".so"):
        return LIB_DIR + manifest_name
    return manifest_name


def sha256_of(zip_file: zipfile.ZipFile, entry: str) -> str | None:
    if entry not in zip_file.namelist():
        return None
    digest = hashlib.sha256()
    with zip_file.open(entry) as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def reconcile_manifest(
    archive: zipfile.ZipFile,
    manifest_entry: str,
    required_names: tuple[str, ...],
) -> tuple[list[Problem], list[Verified], bool]:
    """One accounting manifest against the APK entries. Returns
    (problems, verified, manifest_present)."""
    problems: list[Problem] = []
    verified: list[Verified] = []
    if manifest_entry not in archive.namelist():
        return problems, verified, False
    digests, parse_problems = parse_manifest(
        archive.read(manifest_entry).decode("utf-8"), manifest_entry)
    problems.extend(parse_problems)
    for name in required_names:
        if name not in digests:
            problems.append(Problem(
                name,
                f"the accounting manifest {manifest_entry} does not account for {name!r} — "
                "staging always stages it, so the manifest is incomplete"
            ))
    for name, expected in digests.items():
        entry = apk_entry_for(name)
        actual = sha256_of(archive, entry)
        if actual is None:
            problems.append(Problem(entry, "accounted by the manifest but missing from the APK"))
        elif actual != expected:
            problems.append(Problem(
                entry,
                f"sha256 {actual[:16]}… != manifest {expected[:16]}… "
                "(the shipped bytes are not the staged, pinned bytes)"
            ))
        else:
            verified.append(Verified(entry, actual))
    return problems, verified, True


def check_pvm_manifest(archive: zipfile.ZipFile) -> tuple[list[Problem], list[Verified]]:
    """assets/PVM-COMPILER-MANIFEST against the shipped lib/arm64-v8a/ entries.

    The manifest is the build's own pin source (generated by
    tools/pvm-compiler/assemble_payload_libs.py): its declared libraries and
    digests must match the APK's shipped bytes. Also asserts the two payload
    libraries the manifest describes (payload_binary) or carries implicitly
    (the AVF lane payload) are present — presence-level, since the manifest
    pins only the compiler-side libraries.
    """
    problems: list[Problem] = []
    verified: list[Verified] = []
    names = archive.namelist()
    if PVM_MANIFEST_ENTRY not in names:
        problems.append(Problem(PVM_MANIFEST_ENTRY, "missing from the APK"))
        return problems, verified
    try:
        manifest = json.loads(archive.read(PVM_MANIFEST_ENTRY).decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        problems.append(Problem(PVM_MANIFEST_ENTRY, f"unreadable JSON: {exc}"))
        return problems, verified
    declared = manifest.get("libs") if isinstance(manifest, dict) else None
    if not isinstance(declared, list) or not declared:
        problems.append(Problem(PVM_MANIFEST_ENTRY, "field 'libs' must be a non-empty array"))
        declared = []
    for item in declared:
        if not isinstance(item, dict):
            problems.append(Problem(PVM_MANIFEST_ENTRY, "every libs entry must be a JSON object"))
            continue
        name = item.get("name")
        pin = item.get("sha256")
        if not isinstance(name, str) or not isinstance(pin, str):
            problems.append(Problem(PVM_MANIFEST_ENTRY, f"malformed libs entry: {item!r}"))
            continue
        entry = LIB_DIR + name
        actual = sha256_of(archive, entry)
        if actual is None:
            problems.append(Problem(entry, "pinned by PVM-COMPILER-MANIFEST but missing from the APK"))
        elif actual != pin.lower():
            problems.append(Problem(
                entry,
                f"sha256 {actual[:16]}… != PVM-COMPILER-MANIFEST pin {pin[:16]}… "
                "(strip or packaging corruption; the shipped bytes are not the pinned bytes)",
            ))
        else:
            verified.append(Verified(entry, actual))
    payload_binary = manifest.get("payload_binary") if isinstance(manifest, dict) else None
    if isinstance(payload_binary, str) and sha256_of(archive, LIB_DIR + payload_binary) is None:
        problems.append(Problem(
            LIB_DIR + payload_binary,
            "the manifest's payload_binary is missing from the APK",
        ))
    for name in PVM_REQUIRED_SOS:
        if LIB_DIR + name not in names:
            problems.append(Problem(LIB_DIR + name, "pVM payload entry missing from the APK"))
    return problems, verified


def check_qemu_manifest(archive: zipfile.ZipFile) -> tuple[list[Problem], list[Verified]]:
    """assets/runtime-artifacts-v1.sha256: every entry reconciled, full-strength.

    The dedicated QEMU gate (check_runtime_payload.py) reconciles the three
    runtime-critical entries; the single-package smoke is stricter — all
    seven entries (the two notice/build-input text files too) because a
    fullpkg APK claiming the complete engine set has no honest excuse for a
    partially stale manifest.
    """
    problems: list[Problem] = []
    verified: list[Verified] = []
    if QEMU_MANIFEST_ENTRY not in archive.namelist():
        problems.append(Problem(QEMU_MANIFEST_ENTRY, "missing from the APK"))
        return problems, verified
    digests, _ = parse_manifest(
        archive.read(QEMU_MANIFEST_ENTRY).decode("utf-8"), QEMU_MANIFEST_ENTRY)
    for key, expected in digests.items():
        entry = QEMU_ENTRY_FOR_KEY.get(key, key)
        actual = sha256_of(archive, entry)
        if actual is None:
            problems.append(Problem(entry, f"manifest names {key!r} but the entry is missing from the APK"))
        elif actual != expected:
            problems.append(Problem(entry, f"sha256 {actual[:16]}… != manifest {expected[:16]}…"))
        else:
            verified.append(Verified(entry, actual))
    if "lib/arm64-v8a/libdroidlayer_qemu.so" not in digests:
        problems.append(Problem(
            "lib/arm64-v8a/libdroidlayer_qemu.so",
            "the QEMU manifest does not account for the QEMU native library",
        ))
    return problems, verified


def _extract_notice_lib_entries(text: str, *, full_only: bool = False) -> set[str]:
    declared: set[str] = set()
    for token in _NOTICE_LIB_PATH_TOKEN.findall(text):
        if not full_only or "_full.so" in token:
            declared.add(token)
    remainder = _NOTICE_LIB_PATH_TOKEN.sub(" ", text)
    for name in _NOTICE_LIB_NAME_TOKEN.findall(remainder):
        if not full_only or "_full.so" in name:
            declared.add(apk_entry_for(name))
    return declared


def parse_notice_uml_entries(text: str) -> tuple[set[str], set[str]]:
    """NOTICE.UML text -> (declared baseline APK entries, declared rootfs tars).

    Dynamic by design: the notice is the GPL declaration of record, so this
    gate pins none of its contents — the packaged text is the one source and
    this parser only recognizes the grammar the notice actually uses. Path
    tokens (`lib/<abi>/libuml_*.so`) are declared APK entries verbatim, ABI
    included; bare packaged names (`libuml_*.so`) reconcile through the same
    jniLibs unpacking rule the accounting manifests use (apk_entry_for), so
    both spellings land on the same APK entry.

    The optional `full-smp-arm64` and QA `uml-vk-host-arm64` sections are parsed
    separately by `parse_notice_uml_full_entries` and
    `parse_notice_uml_gpu_entries` so historical fast-only `--fullpkg` builds
    and baseline declaration tests keep exact parity.
    """
    baseline_text = _NOTICE_OPTIONAL_FULL_SECTION_RE.sub("", text)
    baseline_text = _NOTICE_OPTIONAL_GPU_SECTION_RE.sub("", baseline_text)
    return _extract_notice_lib_entries(baseline_text), set(_NOTICE_TAR_TOKEN.findall(baseline_text))


def parse_notice_uml_full_entries(text: str) -> set[str]:
    """Extract declared full-profile UML native library entries from NOTICE.UML."""
    return _extract_notice_lib_entries(text, full_only=True)


def parse_notice_uml_gpu_entries(text: str) -> set[str]:
    """Extract declared optional QA GPU backend native library entries from NOTICE.UML."""
    declared: set[str] = set()
    for match in _NOTICE_OPTIONAL_GPU_SECTION_RE.finditer(text):
        declared.update(_extract_notice_lib_entries(match.group(0)))
    for entry in _extract_notice_lib_entries(text):
        if entry.endswith("/libuml_vk_host.so"):
            declared.add(entry)
    return declared


def check_notice_uml_consistency(
    archive: zipfile.ZipFile,
    *,
    include_full_profile: bool = False,
    qa_full_only: bool = False,
    include_gpu_backend: bool = False,
    qa_gpu_only: bool = False,
) -> list[Problem]:
    """assets/NOTICE.UML's declared UML lane <-> the APK's shipped entries.

    W1-04 (R-08, 2026-11-22): the notice says "Shipped bytes and this notice
    must never disagree", so the fullpkg smoke enforces exactly that, in both
    directions. When `include_full_profile` or `include_gpu_backend` is True,
    the corresponding optional libraries must also agree with NOTICE.UML.
    """
    problems: list[Problem] = []
    names = set(archive.namelist())
    if NOTICE_UML_ENTRY not in names:
        problems.append(Problem(
            NOTICE_UML_ENTRY,
            "the single-package build ships the UML engine and must ship its notice",
            code="MANIFEST_APK_MISMATCH",
        ))
        return problems
    try:
        text = archive.read(NOTICE_UML_ENTRY).decode("utf-8")
    except UnicodeDecodeError as exc:
        problems.append(Problem(
            NOTICE_UML_ENTRY,
            f"unreadable notice text: {exc}",
            code="MANIFEST_APK_MISMATCH",
        ))
        return problems
    declared_libs, declared_tars = parse_notice_uml_entries(text)
    declared_full = parse_notice_uml_full_entries(text)
    declared_gpu = parse_notice_uml_gpu_entries(text)
    full_shipped = {
        entry for entry in names
        if _APK_UML_LIB_ENTRY.match(entry) and "_full.so" in entry
    }
    check_full = include_full_profile or bool(full_shipped) or (FULL_MANIFEST_ENTRY in names)
    if qa_gpu_only:
        mandatory_gpu = {LIB_DIR + n for n in REQUIRED_GPU_BACKEND_NAMES}
        shipped = {
            entry for entry in names
            if _APK_UML_LIB_ENTRY.match(entry)
        }
        declared_all_libs = declared_libs | declared_gpu | (declared_full if include_full_profile else set())
        declared = mandatory_gpu | (declared_all_libs & shipped)
        for missing_decl in sorted(mandatory_gpu - declared_gpu):
            problems.append(Problem(
                missing_decl,
                f"required for --qa-gpu-backend but not declared by {NOTICE_UML_ENTRY}",
                code="MANIFEST_APK_MISMATCH",
            ))
    elif qa_full_only:
        mandatory_qa = {
            LIB_DIR + n for n in (REQUIRED_FULL_NAMES + REQUIRED_NET_HELPER_NAMES)
        }
        if include_gpu_backend:
            mandatory_qa |= {LIB_DIR + n for n in REQUIRED_GPU_BACKEND_NAMES}
        shipped = {
            entry for entry in names
            if _APK_UML_LIB_ENTRY.match(entry)
        }
        declared_all_libs = declared_libs | declared_full | (declared_gpu if include_gpu_backend else set())
        # In --qa-full-profile mode, full-profile + net-helper libs are required
        # in both NOTICE.UML and the APK; co-shipped fast-profile libs (in a
        # dual-profile fullpkg APK) are allowed whenever NOTICE.UML declares them.
        declared = mandatory_qa | (declared_all_libs & shipped)
        for missing_decl in sorted(mandatory_qa - declared_all_libs):
            problems.append(Problem(
                missing_decl,
                f"required for --qa-full-profile but not declared by {NOTICE_UML_ENTRY}",
                code="MANIFEST_APK_MISMATCH",
            ))
    else:
        declared = declared_libs | declared_tars
        shipped = {entry for entry in names if _APK_UML_LIB_ENTRY.match(entry)}
        shipped.update(names & {FULLPKG_ROOTFS_TAR})
        if check_full:
            declared = declared | declared_full
        if include_gpu_backend:
            declared = declared | declared_gpu
    for entry in sorted(declared - names):
        problems.append(Problem(
            entry,
            f"declared by {NOTICE_UML_ENTRY} but missing from the APK "
            "(the notice and the shipped payload must never disagree)",
            code="MISSING_STUB" if entry.endswith("libuml_stub_full.so") else "MANIFEST_APK_MISMATCH",
        ))
    for entry in sorted(shipped - declared):
        problems.append(Problem(
            entry,
            f"shipped in the APK but not declared by {NOTICE_UML_ENTRY} "
            "(the GPL notice of record is incomplete)",
            code="MANIFEST_APK_MISMATCH",
        ))
    return problems


def find_notice_uml_open_items(text: str) -> list[str]:
    """Extract unresolved `OPEN:` items from NOTICE.UML text.

    Items may begin mid-paragraph and wrap across subsequent lines until a
    blank line, a new list item, a section underline, or another `OPEN:`
    marker. Each returned item is normalized to single-line whitespace and
    retains its `OPEN:` prefix.
    """
    blocks: list[list[str]] = []
    current: list[str] = []
    for raw_line in text.splitlines():
        stripped = raw_line.strip()
        if not stripped or _NOTICE_HEADING_RULE_RE.match(raw_line):
            if current:
                blocks.append(current)
                current = []
            continue
        if _NOTICE_LIST_ITEM_RE.match(raw_line) and current:
            blocks.append(current)
            current = [stripped]
            continue
        current.append(stripped)
    if current:
        blocks.append(current)

    items: list[str] = []
    for block in blocks:
        paragraph = " ".join(block)
        matches = list(_NOTICE_OPEN_MARKER.finditer(paragraph))
        for index, match in enumerate(matches):
            end = matches[index + 1].start() if index + 1 < len(matches) else len(paragraph)
            items.append(paragraph[match.start():end].strip())
    return items


def _read_notice_uml_open_items(archive: zipfile.ZipFile) -> list[str]:
    if NOTICE_UML_ENTRY not in archive.namelist():
        return []
    try:
        text = archive.read(NOTICE_UML_ENTRY).decode("utf-8")
    except UnicodeDecodeError:
        return []
    return find_notice_uml_open_items(text)


def check_release_attribution_closed(
    archive: zipfile.ZipFile,
    notice_open_items: Sequence[str],
    *,
    notice_already_checked: bool = True,
) -> list[Problem]:
    """W3-05 (R-05): fail closed until UML release attribution is complete.

    Requires assets/UML-BUILD-INPUTS and assets/UML-GPL-SOURCES.md to ship
    non-empty in the APK, and refuses any remaining `OPEN:` item in
    assets/NOTICE.UML.
    """
    problems: list[Problem] = []
    names = set(archive.namelist())
    if not notice_already_checked:
        if NOTICE_UML_ENTRY not in names:
            problems.append(Problem(
                NOTICE_UML_ENTRY,
                "required for --require-release-attribution-closed but missing from the APK",
            ))
        else:
            try:
                archive.read(NOTICE_UML_ENTRY).decode("utf-8")
            except UnicodeDecodeError as exc:
                problems.append(Problem(NOTICE_UML_ENTRY, f"unreadable notice text: {exc}"))
    for entry in UML_RELEASE_ATTRIBUTION_ENTRIES:
        if entry not in names:
            problems.append(Problem(
                entry,
                "required for --require-release-attribution-closed but missing from the APK",
            ))
        elif not archive.read(entry).strip():
            problems.append(Problem(
                entry,
                "required for --require-release-attribution-closed but empty in the APK",
            ))
    for item in notice_open_items:
        problems.append(Problem(
            NOTICE_UML_ENTRY,
            f"unresolved attribution open item blocks --require-release-attribution-closed: {item}",
        ))
    return problems


def _classify_manifest_problems(problems: list[Problem]) -> list[Problem]:
    classified: list[Problem] = []
    for p in problems:
        if p.code:
            classified.append(p)
            continue
        code = "MANIFEST_APK_MISMATCH"
        if p.entry.endswith("libuml_stub_full.so") or p.entry == "libuml_stub_full.so":
            if "missing" in p.reason:
                code = "MISSING_STUB"
            elif "!=" in p.reason:
                code = "STUB_CONFIG_MISMATCH"
        elif p.entry.endswith("libuml_kernel_full.so") or p.entry == "libuml_kernel_full.so":
            if "missing" in p.reason:
                code = "MISSING_PAYLOAD"
            elif "!=" in p.reason:
                code = "SHA256_MISMATCH"
        elif "!=" in p.reason:
            code = "SHA256_MISMATCH"
        elif "missing from the APK" in p.reason:
            code = "MISSING_PAYLOAD"
        classified.append(Problem(p.entry, p.reason, code=code))
    return classified


def _detect_forbidden_full_profile_entries(names: set[str]) -> list[Problem]:
    """Fast-only verification must never silently accept a second kernel profile."""
    forbidden: list[Problem] = []
    if FULL_MANIFEST_ENTRY in names:
        forbidden.append(Problem(
            FULL_MANIFEST_ENTRY,
            "full-smp-arm64 manifest requires explicit --require-full-profile or --qa-full-profile",
            code="FULL_PROFILE_FORBIDDEN",
        ))
    for entry in sorted(names):
        if _FULL_PROFILE_LIB_ENTRY.match(entry):
            forbidden.append(Problem(
                entry,
                "full-smp-arm64 native payload requires explicit full-profile verification",
                code="FULL_PROFILE_FORBIDDEN",
            ))
    return forbidden


def _detect_forbidden_gpu_backend_entries(names: set[str]) -> list[Problem]:
    """Standard/release builds must never carry uml-vk-host-arm64 QA GPU artifacts."""
    forbidden: list[Problem] = []
    if GPU_BACKEND_MANIFEST_ENTRY in names:
        forbidden.append(Problem(
            GPU_BACKEND_MANIFEST_ENTRY,
            "uml-vk-host-arm64 GPU backend accounting manifest is restricted to isolated QA builds "
            "(rebuild without -Porchestella.uml.gpuBackendDir)",
            code="GPU_BACKEND_FORBIDDEN",
        ))
    for entry in sorted(names):
        if _GPU_BACKEND_LIB_ENTRY.match(entry):
            forbidden.append(Problem(
                entry,
                "uml-vk-host-arm64 GPU backend binary is restricted to isolated QA builds",
                code="GPU_BACKEND_FORBIDDEN",
            ))
        elif entry.startswith(GPU_GUEST_ASSETS_PREFIX):
            forbidden.append(Problem(
                entry,
                "uml-gpu-guest Vulkan ICD asset is restricted to isolated QA builds "
                "(rebuild without -Porchestella.uml.gpuBackendDir)",
                code="GPU_BACKEND_FORBIDDEN",
            ))
    return forbidden


def _parse_gpu_backend_pin_from_source(pin_source: Path) -> str:
    text = pin_source.read_text(encoding="utf-8")
    for match in _PIN_SOURCE_LINE_RE.finditer(text):
        if match.group(2) == "uml-vk-host":
            return match.group(1).lower()
    raise ValueError(f"pin source {pin_source} is missing GPU backend pin for 'uml-vk-host'")


def _is_w04_gpu_manifest(archive: zipfile.ZipFile, names: set[str]) -> bool:
    if GPU_BACKEND_MANIFEST_ENTRY not in names:
        return False
    try:
        text = archive.read(GPU_BACKEND_MANIFEST_ENTRY).decode("utf-8")
    except (KeyError, UnicodeDecodeError):
        return False
    return any(line.strip() == "# qa_purpose=w04" for line in text.splitlines())


def _check_wayland_launcher(archive: zipfile.ZipFile, entry: str) -> tuple[list[Problem], list[Verified]]:
    """Verify the packaged W04 command without loading or executing guest code."""
    manifest = entry + ".sha256"
    if any(archive.namelist().count(name) != 1 for name in (entry, manifest)):
        return [Problem(entry, "missing or duplicate launcher or digest", code="MANIFEST_APK_MISMATCH")], []
    if archive.getinfo(entry).file_size > 131072 or archive.getinfo(manifest).file_size > 74:
        return [Problem(entry, "oversized launcher or digest", code="MANIFEST_APK_MISMATCH")], []
    raw = archive.read(entry)
    digest = hashlib.sha256(raw).hexdigest()
    if archive.read(manifest).rstrip() != f"{digest}  wl-vk".encode("ascii"):
        return [Problem(entry, "launcher does not match its digest", code="SHA256_MISMATCH")], []
    source = Path(__file__).resolve().parents[1] / "device-validation"
    scripts = {"__main__.py": "gfx_wayland_app.py", "gfx_wayland_window.py": "gfx_wayland_window.py"}
    try:
        if not raw.startswith(b"#!/usr/bin/python3 -IB\nPK\x03\x04"):
            raise ValueError("wrong interpreter")
        with zipfile.ZipFile(io.BytesIO(raw)) as bundle:
            if sorted(bundle.namelist()) != sorted([*scripts, "icd.so"]):
                raise ValueError("unexpected launcher members")
            if any(info.file_size > 262144 or info.compress_type != zipfile.ZIP_DEFLATED
                   for info in bundle.infolist()):
                raise ValueError("invalid archive members")
            for member, filename in scripts.items():
                if bundle.read(member) != (source / filename).read_bytes():
                    raise ValueError("unexpected launcher code")
            driver = bundle.read("icd.so")
    except (OSError, RuntimeError, ValueError, zipfile.BadZipFile, zlib.error):
        return [Problem(entry, "invalid W04 Wayland zipapp or source mismatch", code="MANIFEST_APK_MISMATCH")], []
    problems = check_elf64_aarch64_guest_binary(driver, entry + "!icd.so")
    return problems, [] if problems else [Verified(entry, digest)]


def _check_shm_capture(
    archive: zipfile.ZipFile, names: set[str], allow: bool, *, require: bool = False,
) -> tuple[list[Problem], list[Verified]]:
    entries = {name for name in names if name.startswith(SHM_CAPTURE_PREFIX) and not name.endswith("/")}
    if not entries:
        if require:
            return [
                Problem(
                    SHM_CAPTURE_PREFIX + SHM_CAPTURE_NAME,
                    "W04 QA APK requires the verified SHM capturer and its SHA-256",
                    code="SHM_CAPTURE_MISSING",
                )
            ], []
        return [], []
    if not allow:
        return [
            Problem(entry, "SHM capturer is restricted to isolated W04 QA builds",
                    code="SHM_CAPTURE_FORBIDDEN")
            for entry in sorted(entries)
        ], []
    capture_entry = SHM_CAPTURE_PREFIX + SHM_CAPTURE_NAME
    manifest = capture_entry + ".sha256"
    launcher = SHM_CAPTURE_PREFIX + "wl-vk"
    with_launcher = require and entries == {capture_entry, manifest, launcher, launcher + ".sha256"}
    if entries != {capture_entry, manifest} and not with_launcher:
        return [Problem(capture_entry, "expected the SHM capturer and its digest",
                        code="MANIFEST_APK_MISMATCH")], []
    binary = archive.read(capture_entry)
    sha = hashlib.sha256(binary).hexdigest()
    if archive.read(manifest).rstrip() != f"{sha}  {SHM_CAPTURE_NAME}".encode("ascii"):
        return [Problem(capture_entry, "SHM capturer does not match its digest",
                        code="SHA256_MISMATCH")], []
    problems = check_elf64_aarch64_guest_binary(binary, capture_entry)
    if problems:
        return problems, []
    if not with_launcher:
        return [], [Verified(capture_entry, sha)]
    problems, verified = _check_wayland_launcher(archive, launcher)
    return problems, [] if problems else [Verified(capture_entry, sha), *verified]


def _parse_gpu_backend_pin_from_lock(gpu_lock: Path) -> str:
    data = json.loads(gpu_lock.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError(f"gpu lock {gpu_lock} must be a JSON object")
    host_binary = data.get("host_binary")
    raw = host_binary.get("sha256") if isinstance(host_binary, dict) else data.get("sha256")
    if not isinstance(raw, str) or len(raw) != 64 or any(c not in string.hexdigits for c in raw):
        raise ValueError(f"gpu lock {gpu_lock} is missing a valid 64-hex host_binary.sha256")
    return raw.lower()


def check_elf64_gpu_backend_binary(data: bytes, entry: str) -> list[Problem]:
    """Pure-Python fail-closed ELF64 AArch64 16 KB PT_LOAD + RELRO + BIND_NOW + DT_NEEDED audit."""
    problems: list[Problem] = []
    if len(data) < 64 or data[0:4] != b"\x7fELF":
        return [Problem(entry, "not a valid ELF binary", code="ELF_16KB_UNALIGNED")]
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != 2 or ei_data != 1:
        return [Problem(
            entry,
            f"expected 64-bit little-endian ELF (class=2, data=1), got class={ei_class} data={ei_data}",
            code="ELF_16KB_UNALIGNED",
        )]
    (
        _e_ident, _e_type, e_machine, _e_version, _e_entry,
        e_phoff, e_shoff, _e_flags, _e_ehsize, e_phentsize, e_phnum,
        e_shentsize, e_shnum, _e_shstrndx,
    ) = struct.unpack_from("<16sHHIQQQIHHHHHH", data, 0)
    if e_machine != 183:
        return [Problem(
            entry,
            f"expected EM_AARCH64 (183), got e_machine={e_machine}",
            code="ELF_16KB_UNALIGNED",
        )]
    if e_phnum == 0 or e_phentsize < 56 or e_phoff + e_phnum * e_phentsize > len(data):
        return [Problem(entry, "missing or truncated ELF64 program header table", code="ELF_16KB_UNALIGNED")]

    pt_loads: list[tuple[int, int, int, int]] = []  # (p_offset, p_vaddr, p_filesz, p_align)
    pt_dynamic: tuple[int, int] | None = None
    has_gnu_relro = False

    for index in range(e_phnum):
        ph_off = e_phoff + index * e_phentsize
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, ph_off
        )
        if p_type == 1:  # PT_LOAD
            pt_loads.append((p_offset, p_vaddr, p_filesz, p_align))
            is_pow2 = p_align > 0 and (p_align & (p_align - 1)) == 0
            if (
                p_align < 16384
                or (p_align % 16384) != 0
                or not is_pow2
                or (p_vaddr % 16384) != (p_offset % 16384)
            ):
                problems.append(Problem(
                    entry,
                    f"PT_LOAD[{index}] violates 16 KB power-of-two alignment: p_align={p_align}, "
                    f"p_vaddr=0x{p_vaddr:x}, p_offset=0x{p_offset:x}",
                    code="ELF_16KB_UNALIGNED",
                ))
        elif p_type == 2:  # PT_DYNAMIC
            pt_dynamic = (p_offset, p_filesz)
        elif p_type == 0x6474E552:  # PT_GNU_RELRO
            has_gnu_relro = True

    if not pt_loads:
        problems.append(Problem(entry, "ELF64 contains no PT_LOAD segments", code="ELF_16KB_UNALIGNED"))
    if not has_gnu_relro:
        problems.append(Problem(entry, "ELF64 is missing PT_GNU_RELRO segment", code="ELF_16KB_UNALIGNED"))

    # Fail-closed PT_DYNAMIC parsing (required for BIND_NOW and DT_NEEDED audit).
    if pt_dynamic is None:
        problems.append(Problem(
            entry,
            "ELF64 is missing PT_DYNAMIC segment; cannot audit BIND_NOW or DT_NEEDED",
            code="ELF_MISSING_DYNAMIC",
        ))
        return problems
    dyn_off, dyn_size = pt_dynamic
    if dyn_size < 16 or dyn_off + dyn_size > len(data):
        problems.append(Problem(
            entry,
            f"ELF64 PT_DYNAMIC is truncated or out of bounds (offset=0x{dyn_off:x}, size={dyn_size})",
            code="ELF_MISSING_DYNAMIC",
        ))
        return problems

    dyn_entries: list[tuple[int, int]] = []
    for pos in range(dyn_off, dyn_off + dyn_size - 15, 16):
        d_tag, d_val = struct.unpack_from("<qQ", data, pos)
        if d_tag == 0:
            break
        dyn_entries.append((d_tag, d_val))

    if not dyn_entries:
        problems.append(Problem(
            entry,
            "ELF64 PT_DYNAMIC contains no dynamic entries; cannot audit BIND_NOW or DT_NEEDED",
            code="ELF_MISSING_DYNAMIC",
        ))
        return problems

    strtab_bytes: bytes | None = None
    strtab_vaddr: int | None = None
    strtab_size: int | None = None
    needed_offsets: list[int] = []
    has_bind_now = False
    for d_tag, d_val in dyn_entries:
        if d_tag == 1:  # DT_NEEDED
            needed_offsets.append(d_val)
        elif d_tag == 5:  # DT_STRTAB
            strtab_vaddr = d_val
        elif d_tag == 10:  # DT_STRSZ
            strtab_size = d_val
        elif d_tag == 24:  # DT_BIND_NOW
            has_bind_now = True
        elif d_tag == 30 and (d_val & 0x8):  # DT_FLAGS & DF_BIND_NOW
            has_bind_now = True
        elif d_tag == 0x6FFFFFFB and (d_val & 0x1):  # DT_FLAGS_1 & DF_1_NOW
            has_bind_now = True

    if not has_bind_now:
        problems.append(Problem(
            entry,
            "ELF64 is missing BIND_NOW (require DT_BIND_NOW, DT_FLAGS:DF_BIND_NOW, or DT_FLAGS_1:DF_1_NOW)",
            code="ELF_NO_BIND_NOW",
        ))

    if strtab_vaddr is not None:
        for p_offset, p_vaddr, p_filesz, _p_align in pt_loads:
            if p_vaddr <= strtab_vaddr < p_vaddr + p_filesz:
                file_off = p_offset + (strtab_vaddr - p_vaddr)
                max_len = (p_offset + p_filesz) - file_off
                length = min(strtab_size, max_len) if (strtab_size and strtab_size > 0) else max_len
                if file_off + length <= len(data):
                    strtab_bytes = data[file_off:file_off + length]
                break

    if strtab_bytes is None and e_shoff > 0 and e_shnum > 0 and e_shentsize >= 64:
        sh_end = e_shoff + e_shnum * e_shentsize
        if sh_end <= len(data):
            sections = [
                struct.unpack_from("<IIQQQQIIQQ", data, e_shoff + idx * e_shentsize)
                for idx in range(e_shnum)
            ]
            for sec in sections:
                sh_type = sec[1]
                if sh_type == 6:  # SHT_DYNAMIC
                    sh_link = sec[6]
                    if 0 <= sh_link < len(sections):
                        link_sec = sections[sh_link]
                        l_off, l_size = link_sec[4], link_sec[5]
                        if l_off + l_size <= len(data):
                            strtab_bytes = data[l_off:l_off + l_size]
                    break

    if strtab_bytes is None:
        problems.append(Problem(
            entry,
            "ELF64 DT_STRTAB cannot be resolved via PT_LOAD or SHT_STRTAB; refusing to skip DT_NEEDED audit",
            code="FORBIDDEN_DT_NEEDED",
        ))
        return problems

    for off in needed_offsets:
        if off < 0 or off >= len(strtab_bytes):
            problems.append(Problem(
                entry,
                f"ELF64 DT_NEEDED string offset {off} out of DT_STRTAB bounds ({len(strtab_bytes)})",
                code="FORBIDDEN_DT_NEEDED",
            ))
            continue
        end = strtab_bytes.find(b"\x00", off)
        if end == -1:
            problems.append(Problem(
                entry,
                f"ELF64 DT_NEEDED entry at offset {off} is not NUL-terminated",
                code="FORBIDDEN_DT_NEEDED",
            ))
            continue
        lib_name = strtab_bytes[off:end].decode("utf-8", errors="replace")
        if lib_name not in ALLOWED_GPU_DT_NEEDED:
            problems.append(Problem(
                entry,
                f"forbidden DT_NEEDED {lib_name!r} (only {sorted(ALLOWED_GPU_DT_NEEDED)} allowed)",
                code="FORBIDDEN_DT_NEEDED",
            ))
    return problems


def check_elf64_aarch64_guest_binary(data: bytes, entry: str) -> list[Problem]:
    """Fail-closed ELF64 little-endian EM_AARCH64 check for QA guest binaries."""
    if len(data) < 64 or data[0:4] != b"\x7fELF":
        return [Problem(entry, "guest payload is not a valid ELF binary", code="MANIFEST_APK_MISMATCH")]
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != 2 or ei_data != 1:
        return [Problem(
            entry,
            f"expected 64-bit little-endian guest ELF (class=2, data=1), "
            f"got class={ei_class} data={ei_data}",
            code="MANIFEST_APK_MISMATCH",
        )]
    (
        _e_ident, _e_type, e_machine, _e_version, _e_entry,
        _e_phoff, _e_shoff, _e_flags, _e_ehsize, _e_phentsize, _e_phnum,
        _e_shentsize, _e_shnum, _e_shstrndx,
    ) = struct.unpack_from("<16sHHIQQQIHHHHHH", data, 0)
    if e_machine != 183:
        return [Problem(
            entry,
            f"expected EM_AARCH64 (183) for guest ELF, got e_machine={e_machine}",
            code="MANIFEST_APK_MISMATCH",
        )]
    return []


def _check_optional_gpu_guest_icd_assets(
    archive: zipfile.ZipFile,
    names: set[str],
) -> tuple[list[Problem], list[Verified]]:
    """Validate optional QA assets/uml-gpu-guest/{libvulkan_orchestella.so,orchestella_icd.json}."""
    guest_entries = sorted(
        entry for entry in names
        if entry.startswith(GPU_GUEST_ASSETS_PREFIX) and not entry.endswith("/")
    )
    if not guest_entries:
        return [], []
    problems: list[Problem] = []
    verified: list[Verified] = []
    for entry in guest_entries:
        if entry not in GPU_GUEST_ALLOWED_ENTRIES:
            problems.append(Problem(
                entry,
                f"unexpected entry under {GPU_GUEST_ASSETS_PREFIX} "
                f"(only {sorted(GPU_GUEST_ALLOWED_ENTRIES)} allowed)",
                code="MANIFEST_APK_MISMATCH",
            ))
    for required in sorted(GPU_GUEST_ALLOWED_ENTRIES):
        if required not in names:
            problems.append(Problem(
                required,
                f"incomplete {GPU_GUEST_ASSETS_PREFIX} pair: missing {required}",
                code="MISSING_PAYLOAD",
            ))
    if GPU_GUEST_ICD_SO_ENTRY in names:
        so_bytes = archive.read(GPU_GUEST_ICD_SO_ENTRY)
        if not so_bytes:
            problems.append(Problem(
                GPU_GUEST_ICD_SO_ENTRY,
                "guest Vulkan ICD binary is empty",
                code="MANIFEST_APK_MISMATCH",
            ))
        else:
            elf_problems = check_elf64_aarch64_guest_binary(so_bytes, GPU_GUEST_ICD_SO_ENTRY)
            problems.extend(elf_problems)
            if not elf_problems:
                verified.append(Verified(GPU_GUEST_ICD_SO_ENTRY, hashlib.sha256(so_bytes).hexdigest()))
    if GPU_GUEST_ICD_JSON_ENTRY in names:
        json_bytes = archive.read(GPU_GUEST_ICD_JSON_ENTRY)
        if not json_bytes.strip():
            problems.append(Problem(
                GPU_GUEST_ICD_JSON_ENTRY,
                "guest Vulkan ICD manifest JSON is empty",
                code="MANIFEST_APK_MISMATCH",
            ))
        else:
            try:
                parsed = json.loads(json_bytes.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                problems.append(Problem(
                    GPU_GUEST_ICD_JSON_ENTRY,
                    f"unreadable guest Vulkan ICD JSON: {exc}",
                    code="MANIFEST_APK_MISMATCH",
                ))
            else:
                icd = parsed.get("ICD") if isinstance(parsed, dict) else None
                lib_path = icd.get("library_path") if isinstance(icd, dict) else None
                if not isinstance(lib_path, str) or not lib_path.strip():
                    problems.append(Problem(
                        GPU_GUEST_ICD_JSON_ENTRY,
                        "guest Vulkan ICD JSON is missing a non-empty ICD.library_path",
                        code="MANIFEST_APK_MISMATCH",
                    ))
                else:
                    verified.append(Verified(GPU_GUEST_ICD_JSON_ENTRY, hashlib.sha256(json_bytes).hexdigest()))
    return problems, verified


def _check_gpu_backend_manifest_and_binary(
    archive: zipfile.ZipFile,
    names: set[str],
    *,
    pin_source: Path | None = None,
    gpu_lock: Path | None = None,
) -> tuple[list[Problem], list[Verified]]:
    problems: list[Problem] = []
    verified: list[Verified] = []
    gpu_problems, gpu_verified, gpu_present = reconcile_manifest(
        archive, GPU_BACKEND_MANIFEST_ENTRY, REQUIRED_GPU_BACKEND_NAMES
    )
    problems.extend(_classify_manifest_problems(gpu_problems))
    verified.extend(gpu_verified)
    if not gpu_present:
        problems.append(Problem(
            GPU_BACKEND_MANIFEST_ENTRY,
            f"missing GPU backend accounting manifest {GPU_BACKEND_MANIFEST_ENTRY}",
            code="MISSING_PAYLOAD",
        ))
    else:
        try:
            text = archive.read(GPU_BACKEND_MANIFEST_ENTRY).decode("utf-8")
        except UnicodeDecodeError as exc:
            problems.append(Problem(
                GPU_BACKEND_MANIFEST_ENTRY, f"unreadable manifest: {exc}", code="MANIFEST_APK_MISMATCH"
            ))
            text = ""
        if text:
            profile_headers = [
                m.group(1)
                for raw in text.splitlines()
                if (m := _FULL_PROFILE_HEADER_RE.match(raw.strip())) is not None
            ]
            if profile_headers != ["uml-vk-host-arm64"]:
                problems.append(Problem(
                    GPU_BACKEND_MANIFEST_ENTRY,
                    f"expected exactly one '# profile=uml-vk-host-arm64' header in "
                    f"{GPU_BACKEND_MANIFEST_ENTRY}; got {profile_headers!r}",
                    code="MANIFEST_APK_MISMATCH",
                ))
            digests, _ = parse_manifest(text, GPU_BACKEND_MANIFEST_ENTRY)
            allowed = set(REQUIRED_GPU_BACKEND_NAMES)
            for extra_name in sorted(set(digests) - allowed):
                problems.append(Problem(
                    extra_name,
                    f"unexpected entry {extra_name!r} inside {GPU_BACKEND_MANIFEST_ENTRY} "
                    f"(only {REQUIRED_GPU_BACKEND_NAMES} allowed)",
                    code="MANIFEST_APK_MISMATCH",
                ))
            manifest_sha = digests.get("libuml_vk_host.so")
            if pin_source is not None:
                expected_pin = _parse_gpu_backend_pin_from_source(pin_source)
                if manifest_sha is None or manifest_sha != expected_pin:
                    problems.append(Problem(
                        GPU_BACKEND_MANIFEST_ENTRY,
                        f"manifest pin for 'libuml_vk_host.so' ({manifest_sha}) does not match "
                        f"source pin ({expected_pin})",
                        code="MANIFEST_APK_MISMATCH",
                    ))
            if gpu_lock is not None:
                expected_lock_sha = _parse_gpu_backend_pin_from_lock(gpu_lock)
                if manifest_sha is None or manifest_sha != expected_lock_sha:
                    problems.append(Problem(
                        GPU_BACKEND_MANIFEST_ENTRY,
                        f"manifest pin for 'libuml_vk_host.so' ({manifest_sha}) does not match "
                        f"gpu lock ({expected_lock_sha})",
                        code="MANIFEST_APK_MISMATCH",
                    ))

    host_entry = LIB_DIR + "libuml_vk_host.so"
    if host_entry in names:
        problems.extend(check_elf64_gpu_backend_binary(archive.read(host_entry), host_entry))
    elif not gpu_present:
        problems.append(Problem(
            host_entry,
            f"GPU backend native binary {host_entry} is missing from the APK",
            code="MISSING_PAYLOAD",
        ))
    guest_problems, guest_verified = _check_optional_gpu_guest_icd_assets(archive, names)
    problems.extend(guest_problems)
    verified.extend(guest_verified)
    return problems, verified


def _parse_full_profile_pins_from_source(pin_source: Path) -> dict[str, str]:
    text = pin_source.read_text(encoding="utf-8")
    raw_pins: dict[str, str] = {}
    for match in _PIN_SOURCE_LINE_RE.finditer(text):
        raw_pins[match.group(2)] = match.group(1).lower()
    mapping = {
        "linux-full": "libuml_kernel_full.so",
        "stub_exe_full": "libuml_stub_full.so",
    }
    resolved: dict[str, str] = {}
    for src_key, packaged_name in mapping.items():
        if src_key not in raw_pins:
            raise ValueError(f"pin source {pin_source} is missing full-profile pin for {src_key!r}")
        resolved[packaged_name] = raw_pins[src_key]
    return resolved


def _check_full_profile_manifest_hygiene(
    archive: zipfile.ZipFile,
    names: set[str],
    pin_source: Path | None,
    *,
    release: bool = False,
) -> list[Problem]:
    if FULL_MANIFEST_ENTRY not in names:
        return []
    problems: list[Problem] = []
    try:
        text = archive.read(FULL_MANIFEST_ENTRY).decode("utf-8")
    except UnicodeDecodeError as exc:
        return [Problem(FULL_MANIFEST_ENTRY, f"unreadable manifest: {exc}", code="MANIFEST_APK_MISMATCH")]

    profile_headers: list[str] = []
    for raw in text.splitlines():
        header_match = _FULL_PROFILE_HEADER_RE.match(raw.strip())
        if header_match:
            profile_headers.append(header_match.group(1))
    if release:
        markers = [line.strip() for line in text.splitlines() if re.match(r"^\s*#\s*(build_channel|qa_purpose)\s*=", line)]
        if markers != ["# build_channel=release"]:
            problems.append(Problem(
                FULL_MANIFEST_ENTRY, "release full-profile requires one release channel and no QA marker",
                code="FULL_PROFILE_FORBIDDEN",
            ))
        if pin_source is None:
            problems.append(Problem(
                FULL_MANIFEST_ENTRY, "release full-profile requires --pin-source for both shipped libraries",
                code="MANIFEST_APK_MISMATCH",
            ))
    if profile_headers != ["full-smp-arm64"]:
        problems.append(Problem(
            FULL_MANIFEST_ENTRY,
            f"expected exactly one '# profile=full-smp-arm64' header in {FULL_MANIFEST_ENTRY}; got {profile_headers!r}",
            code="MANIFEST_APK_MISMATCH",
        ))

    digests, _ = parse_manifest(text, FULL_MANIFEST_ENTRY)
    allowed_names = set(REQUIRED_FULL_NAMES)
    for name in sorted(set(digests) - allowed_names):
        problems.append(Problem(
            name,
            f"unexpected entry {name!r} inside {FULL_MANIFEST_ENTRY} (only {REQUIRED_FULL_NAMES} allowed)",
            code="MANIFEST_APK_MISMATCH",
        ))

    if pin_source is not None:
        expected_pins = _parse_full_profile_pins_from_source(pin_source)
        for name, expected_pin in expected_pins.items():
            actual_manifest_pin = digests.get(name)
            if actual_manifest_pin is None or actual_manifest_pin != expected_pin:
                problems.append(Problem(
                    FULL_MANIFEST_ENTRY,
                    f"manifest pin for {name!r} ({actual_manifest_pin}) does not match "
                    f"source pin ({expected_pin})",
                    code="MANIFEST_APK_MISMATCH",
                ))
    return problems


def _missing_full_manifest_problem(fast_present: bool, names: set[str]) -> Problem:
    has_fast = fast_present or ((LIB_DIR + "libuml_kernel.so") in names)
    return Problem(
        FULL_MANIFEST_ENTRY,
        "missing full-profile accounting manifest " + FULL_MANIFEST_ENTRY
        + (" (only fast-up-arm64 payload detected)" if has_fast else ""),
        code="PROFILE_MISMATCH" if has_fast else "MISSING_PAYLOAD",
    )


def _check_qa_full_profile(
    archive: zipfile.ZipFile,
    names: set[str],
    require_attribution_closed: bool,
    pin_source: Path | None = None,
    require_gpu_backend: bool = False,
    gpu_lock: Path | None = None,
) -> Result:
    problems: list[Problem] = []
    verified: list[Verified] = []
    full_problems, full_verified, full_present = reconcile_manifest(
        archive, FULL_MANIFEST_ENTRY, REQUIRED_FULL_NAMES)
    net_problems, net_verified, net_present = reconcile_manifest(
        archive, NET_HELPER_MANIFEST_ENTRY, REQUIRED_NET_HELPER_NAMES)
    problems.extend(_classify_manifest_problems(full_problems))
    problems.extend(_classify_manifest_problems(net_problems))
    problems.extend(_check_full_profile_manifest_hygiene(archive, names, pin_source))
    verified.extend(full_verified)
    verified.extend(net_verified)
    fast_present = FAST_MANIFEST_ENTRY in names
    if not full_present:
        problems.append(_missing_full_manifest_problem(fast_present, names))
    if not net_present:
        problems.append(Problem(
            NET_HELPER_MANIFEST_ENTRY,
            "missing UML net-helper manifest " + NET_HELPER_MANIFEST_ENTRY,
            code="MISSING_PAYLOAD",
        ))
    if require_gpu_backend:
        gpu_problems, gpu_verified = _check_gpu_backend_manifest_and_binary(
            archive, names, pin_source=pin_source, gpu_lock=gpu_lock
        )
        problems.extend(gpu_problems)
        verified.extend(gpu_verified)
    else:
        problems.extend(_detect_forbidden_gpu_backend_entries(names))
    problems.extend(check_notice_uml_consistency(
        archive,
        include_full_profile=True,
        qa_full_only=True,
        include_gpu_backend=require_gpu_backend,
    ))
    w04_gpu = require_gpu_backend and _is_w04_gpu_manifest(archive, names)
    shm_problems, shm_verified = _check_shm_capture(
        archive, names, allow=require_gpu_backend, require=w04_gpu,
    )
    problems.extend(shm_problems)
    verified.extend(shm_verified)
    notice_open_items = _read_notice_uml_open_items(archive)
    if require_attribution_closed:
        problems.extend(check_release_attribution_closed(
            archive, notice_open_items, notice_already_checked=True))
    return Result(
        status="fail" if problems else "ok",
        problems=problems,
        verified=verified,
        notice_open_items=notice_open_items,
        failure_codes=sorted({p.code for p in problems if p.code}),
        verified_scope="qa-uml-full-profile+gpu" if require_gpu_backend else "qa-uml-full-profile",
    )


def _check_qa_gpu_backend(
    archive: zipfile.ZipFile,
    names: set[str],
    *,
    require_full_profile: bool = False,
    pin_source: Path | None = None,
    gpu_lock: Path | None = None,
) -> Result:
    problems: list[Problem] = []
    verified: list[Verified] = []
    gpu_problems, gpu_verified = _check_gpu_backend_manifest_and_binary(
        archive, names, pin_source=pin_source, gpu_lock=gpu_lock
    )
    problems.extend(gpu_problems)
    verified.extend(gpu_verified)
    w04_gpu = _is_w04_gpu_manifest(archive, names)
    shm_problems, shm_verified = _check_shm_capture(
        archive, names, allow=w04_gpu, require=w04_gpu,
    )
    problems.extend(shm_problems)
    verified.extend(shm_verified)
    if not require_full_profile:
        problems.extend(_detect_forbidden_full_profile_entries(names))
    problems.extend(check_notice_uml_consistency(
        archive,
        include_full_profile=require_full_profile,
        include_gpu_backend=True,
        qa_gpu_only=True,
    ))
    notice_open_items = _read_notice_uml_open_items(archive)
    return Result(
        status="fail" if problems else "ok",
        problems=problems,
        verified=verified,
        notice_open_items=notice_open_items,
        failure_codes=sorted({p.code for p in problems if p.code}),
        verified_scope="qa-uml-gpu-backend",
    )


def check_apk(
    apk: Path,
    require_payload: bool,
    fullpkg: bool,
    require_attribution_closed: bool = False,
    require_full_profile: bool = False,
    qa_full_profile: bool = False,
    pin_source: Path | None = None,
    require_gpu_backend: bool = False,
    qa_gpu_backend: bool = False,
    gpu_lock: Path | None = None,
) -> Result:
    """The artifact-level verdict: ok / skip / fail (error is the caller's)."""
    problems: list[Problem] = []
    verified: list[Verified] = []
    notice_open_items: list[str] = []
    allow_gpu_backend = require_gpu_backend or qa_gpu_backend
    if require_attribution_closed and (allow_gpu_backend or qa_full_profile):
        problem = Problem(
            GPU_BACKEND_MANIFEST_ENTRY if allow_gpu_backend else FULL_MANIFEST_ENTRY,
            "release attribution cannot be combined with QA-only verification flags",
            code="GPU_BACKEND_FORBIDDEN" if allow_gpu_backend else "FULL_PROFILE_FORBIDDEN",
        )
        return Result(status="fail", problems=[problem], failure_codes=[problem.code])
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
        if qa_full_profile:
            return _check_qa_full_profile(
                archive,
                names,
                require_attribution_closed,
                pin_source=pin_source,
                require_gpu_backend=allow_gpu_backend,
                gpu_lock=gpu_lock,
            )
        if qa_gpu_backend and not fullpkg and not require_payload:
            return _check_qa_gpu_backend(
                archive,
                names,
                require_full_profile=require_full_profile,
                pin_source=pin_source,
                gpu_lock=gpu_lock,
            )

        fast_problems, fast_verified, fast_present = reconcile_manifest(
            archive, FAST_MANIFEST_ENTRY, REQUIRED_FAST_NAMES)
        net_problems, net_verified, net_present = reconcile_manifest(
            archive, NET_HELPER_MANIFEST_ENTRY, REQUIRED_NET_HELPER_NAMES)
        problems.extend(_classify_manifest_problems(fast_problems))
        problems.extend(_classify_manifest_problems(net_problems))
        verified.extend(fast_verified)
        verified.extend(net_verified)

        full_present = False
        if require_full_profile:
            full_problems, full_verified, full_present = reconcile_manifest(
                archive, FULL_MANIFEST_ENTRY, REQUIRED_FULL_NAMES)
            problems.extend(_classify_manifest_problems(full_problems))
            problems.extend(_check_full_profile_manifest_hygiene(
                archive, names, pin_source, release=require_attribution_closed,
            ))
            verified.extend(full_verified)
            if not full_present:
                problems.append(_missing_full_manifest_problem(fast_present, names))
        else:
            problems.extend(_detect_forbidden_full_profile_entries(names))

        if allow_gpu_backend:
            gpu_problems, gpu_verified = _check_gpu_backend_manifest_and_binary(
                archive, names, pin_source=pin_source, gpu_lock=gpu_lock
            )
            problems.extend(gpu_problems)
            verified.extend(gpu_verified)
        else:
            problems.extend(_detect_forbidden_gpu_backend_entries(names))

        shm_problems, _ = _check_shm_capture(archive, names, allow=False)
        problems.extend(shm_problems)

        if fullpkg:
            pvm_problems, pvm_verified = check_pvm_manifest(archive)
            qemu_problems, qemu_verified = check_qemu_manifest(archive)
            problems.extend(pvm_problems)
            problems.extend(qemu_problems)
            verified.extend(pvm_verified)
            verified.extend(qemu_verified)
            fast_digests, _ = parse_manifest(
                archive.read(FAST_MANIFEST_ENTRY).decode("utf-8"), FAST_MANIFEST_ENTRY
            ) if FAST_MANIFEST_ENTRY in names else ({}, [])
            if FULLPKG_ROOTFS_TAR not in fast_digests:
                problems.append(Problem(
                    FULLPKG_ROOTFS_TAR,
                    "the single-package build must embed the rootfs baseline tar "
                    "(the fast-profile accounting manifest must name it)",
                    code="MISSING_PAYLOAD",
                ))
            elif FULLPKG_ROOTFS_TAR not in names:
                problems.append(Problem(
                    FULLPKG_ROOTFS_TAR,
                    "accounted by the fast-profile manifest but missing from the APK",
                    code="MISSING_PAYLOAD",
                ))
            for name in REQUIRED_NET_HELPER_NAMES:
                if LIB_DIR + name not in names:
                    problems.append(Problem(
                        LIB_DIR + name, "net-helper entry missing from the APK",
                        code="MISSING_PAYLOAD",
                    ))
            for name in REQUIRED_FAST_NAMES:
                if LIB_DIR + name not in names:
                    problems.append(Problem(
                        LIB_DIR + name, "fast-profile entry missing from the APK",
                        code="MISSING_STUB" if name == "libuml_stub.so" else "MISSING_PAYLOAD",
                    ))
            if require_full_profile:
                for name in REQUIRED_FULL_NAMES:
                    if LIB_DIR + name not in names:
                        problems.append(Problem(
                            LIB_DIR + name, "full-profile entry missing from the APK",
                            code="MISSING_STUB" if name == "libuml_stub_full.so" else "MISSING_PAYLOAD",
                        ))
            problems.extend(check_notice_uml_consistency(
                archive,
                include_full_profile=require_full_profile,
                qa_full_only=False,
                include_gpu_backend=allow_gpu_backend,
            ))
            notice_open_items = _read_notice_uml_open_items(archive)
            if require_attribution_closed:
                problems.extend(check_release_attribution_closed(
                    archive, notice_open_items, notice_already_checked=True))
        elif require_attribution_closed:
            notice_open_items = _read_notice_uml_open_items(archive)
            problems.extend(check_release_attribution_closed(
                archive, notice_open_items, notice_already_checked=False))

    if require_payload or fullpkg:
        missing = [
            entry for entry, present in (
                (FAST_MANIFEST_ENTRY, fast_present),
                (NET_HELPER_MANIFEST_ENTRY, net_present),
            ) if not present
        ]
        if missing:
            all_problems = [Problem(
                " / ".join(missing),
                "missing UML accounting manifest(s): " + ", ".join(missing)
                + " — this mode requires BOTH ("
                + ("--fullpkg" if fullpkg else "--require-payload")
                + "; were -Porchestella.uml.fastProfileDir and "
                "-Porchestella.uml.netHelperDir actually passed?)",
                code="MISSING_PAYLOAD",
            )] + problems
            return Result(
                status="fail",
                problems=all_problems,
                notice_open_items=notice_open_items,
                failure_codes=sorted({p.code for p in all_problems if p.code}),
                verified_scope="fullpkg" if fullpkg else "uml-payload",
            )
    if (
        not fast_present
        and not net_present
        and not full_present
        and not require_full_profile
        and not allow_gpu_backend
        and not require_attribution_closed
        and not problems
    ):
        return Result(
            status="skip",
            reason=(
                "no UML accounting manifests in the APK: either the build did not enable "
                "the UML flags, or the staged staging exemption applied (no fastProfileDir "
                "/ netHelperDir). The APK ships no UML kernel and UmlFaceLauncher answers "
                "MISSING_ASSET at width 0 — the honest-degradation shape. Pass "
                "--require-payload to assert the payload positively on a packaging machine."
            ),
            verified_scope="uml-payload",
        )

    scope = (
        "fullpkg+full-profile" if (fullpkg and require_full_profile)
        else ("fullpkg" if fullpkg else ("uml-full-profile" if require_full_profile else "uml-payload"))
    )
    failure_codes = sorted({p.code for p in problems if p.code})
    if problems:
        return Result(
            status="fail",
            problems=problems,
            verified=verified,
            notice_open_items=notice_open_items,
            failure_codes=failure_codes,
            verified_scope=scope,
        )
    return Result(
        status="ok",
        verified=verified,
        notice_open_items=notice_open_items,
        failure_codes=[],
        verified_scope=scope,
    )


def _write_zip(path: Path, entries: dict[str, bytes]) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        for name, payload in entries.items():
            archive.writestr(name, payload)


def _fast_manifest_text(kernel: bytes, stub: bytes, rootfs: bytes | None) -> str:
    lines = [
        f"{hashlib.sha256(kernel).hexdigest()}  libuml_kernel.so",
        f"{hashlib.sha256(stub).hexdigest()}  libuml_stub.so",
    ]
    if rootfs is not None:
        lines.append(f"{hashlib.sha256(rootfs).hexdigest()}  alpine-minirootfs-3.22.2-aarch64.tar.gz")
    return "".join(line + "\n" for line in lines)


def _net_manifest_text(umnet: bytes, passt: bytes) -> str:
    return (
        f"{hashlib.sha256(umnet).hexdigest()}  libuml_net.so\n"
        f"{hashlib.sha256(passt).hexdigest()}  libuml_passt.so\n"
    )


def _pvm_manifest_text(llvm: bytes, cppshared: bytes, clang: bytes) -> str:
    return json.dumps({
        "schema": 1,
        "engine": "clang",
        "payload_binary": "libpvm_compiler_payload.so",
        "libs": [
            {"name": "libLLVM.so", "size": len(llvm), "sha256": hashlib.sha256(llvm).hexdigest()},
            {"name": "libc++_shared.so", "size": len(cppshared), "sha256": hashlib.sha256(cppshared).hexdigest()},
            {"name": "libclang-cpp.so", "size": len(clang), "sha256": hashlib.sha256(clang).hexdigest()},
        ],
    }).encode("utf-8")


def _qemu_manifest_text(qemu_lib: bytes) -> str:
    image = b"qemu-image-bytes"
    initramfs = b"qemu-initramfs-bytes"
    build_inputs = b"qemu-build-inputs"
    gpl_sources = b"qemu-gpl-sources"
    license_gpl = b"qemu-license"
    notice = b"qemu-notice"
    return "".join([
        f"{hashlib.sha256(image).hexdigest()}  Image\n",
        f"{hashlib.sha256(initramfs).hexdigest()}  initramfs.cpio.gz\n",
        f"{hashlib.sha256(build_inputs).hexdigest()}  QEMU-BUILD-INPUTS\n",
        f"{hashlib.sha256(gpl_sources).hexdigest()}  QEMU-GPL-SOURCES.md\n",
        f"{hashlib.sha256(license_gpl).hexdigest()}  LICENSE.GPL-2.0\n",
        f"{hashlib.sha256(notice).hexdigest()}  NOTICE.QEMU\n",
        f"{hashlib.sha256(qemu_lib).hexdigest()}  lib/arm64-v8a/libdroidlayer_qemu.so\n",
    ])


# The --selftest must run with zero inputs (packaging machine included), so
# the fullpkg fixture embeds a synthetic equivalent of the declaration lines
# app/src/main/assets/NOTICE.UML carries (same grammar, same entries, built
# from the same constants as the rest of the fixture). The notice gate parses
# whatever text the APK ships — it reads no pin from here.
_SELFTEST_NOTICE_UML = (
    "NOTICE — UML engine components shipped in this application\n"
    f"the pinned fast-profile kernel pair ({LIB_DIR}libuml_kernel.so and "
    f"{LIB_DIR}libuml_stub.so), the umnet/passt network helper pair "
    f"({LIB_DIR}libuml_net.so and {LIB_DIR}libuml_passt.so) and the "
    f"Alpine minirootfs baseline tar ({FULLPKG_ROOTFS_TAR},\n"
    "packaged as a java resource at the APK root).\n"
).encode("utf-8")


def _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm, cppshared, clang, payload, compiler, qemu_lib) -> dict[str, bytes]:
    return {
        LIB_DIR + "libuml_kernel.so": kernel,
        LIB_DIR + "libuml_stub.so": stub,
        FULLPKG_ROOTFS_TAR: rootfs,
        LIB_DIR + "libuml_net.so": umnet,
        LIB_DIR + "libuml_passt.so": passt,
        LIB_DIR + "libLLVM.so": llvm,
        LIB_DIR + "libc++_shared.so": cppshared,
        LIB_DIR + "libclang-cpp.so": clang,
        LIB_DIR + "libfastlane_payload.so": payload,
        LIB_DIR + "libpvm_compiler_payload.so": compiler,
        LIB_DIR + "libdroidlayer_qemu.so": qemu_lib,
        "assets/Image": b"qemu-image-bytes",
        "initramfs.cpio.gz": b"qemu-initramfs-bytes",
        NOTICE_UML_ENTRY: _SELFTEST_NOTICE_UML,
        UML_BUILD_INPUTS_ENTRY: b"schema=uml-build-inputs-1\n",
        UML_GPL_SOURCES_ENTRY: b"# UML GPL Sources\n",
        "assets/QEMU-BUILD-INPUTS": b"qemu-build-inputs",
        "assets/QEMU-GPL-SOURCES.md": b"qemu-gpl-sources",
        "assets/LICENSE.GPL-2.0": b"qemu-license",
        "assets/NOTICE.QEMU": b"qemu-notice",
        FAST_MANIFEST_ENTRY: _fast_manifest_text(kernel, stub, rootfs).encode(),
        NET_HELPER_MANIFEST_ENTRY: _net_manifest_text(umnet, passt).encode(),
        PVM_MANIFEST_ENTRY: _pvm_manifest_text(llvm, cppshared, clang),
        QEMU_MANIFEST_ENTRY: _qemu_manifest_text(qemu_lib).encode(),
    }


def run_selftest() -> int:
    """Synthetic zip-as-APK fixtures, positive and negative, through main().

    No binary fixtures in the repo: every case builds its own minimal APK in a
    throwaway directory, so the gate's contract is testable anywhere python
    runs (packaging machine included) with zero inputs.
    """
    kernel = b"uml-kernel-bytes"
    stub = b"uml-stub-bytes"
    rootfs = b"rootfs-tar-bytes"
    umnet = b"umnet-bytes"
    passt = b"passt-bytes"
    llvm = b"llvm-bytes" * 100
    cppshared = b"cpp-shared-bytes"
    clang = b"clang-bytes" * 100
    payload = b"fastlane-payload-bytes"
    compiler = b"pvm-compiler-payload-bytes"
    qemu_lib = b"qemu-lib-bytes" * 100

    full_manifest = _fast_manifest_text(kernel, stub, rootfs)
    no_tar_manifest = _fast_manifest_text(kernel, stub, None)
    net_manifest = _net_manifest_text(umnet, passt)

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)

        def apk(name: str, entries: dict[str, bytes]) -> str:
            path = root / name
            _write_zip(path, entries)
            return str(path)

        kernel_entry = LIB_DIR + "libuml_kernel.so"
        stub_entry = LIB_DIR + "libuml_stub.so"
        rootfs_entry = FULLPKG_ROOTFS_TAR
        net_entry = LIB_DIR + "libuml_net.so"
        passt_entry = LIB_DIR + "libuml_passt.so"

        cases: list[tuple[str, list[str], str, str]] = []
        # (label, argv, expected exit code, expected output marker)

        # Positive: full UML payload with the optional rootfs tar, digests agree.
        cases.append((
            "ok-full-payload",
            ["--apk", apk("ok.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                rootfs_entry: rootfs,
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
            })],
            "0", "UML_PAYLOAD_GATE_OK",
        ))
        # Positive: payload without the optional rootfs tar.
        cases.append((
            "ok-without-optional-tar",
            ["--apk", apk("ok_no_tar.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                FAST_MANIFEST_ENTRY: no_tar_manifest.encode(),
            })],
            "0", "UML_PAYLOAD_GATE_OK",
        ))
        # Positive: the net-helper manifest reconciles alongside the fast one
        # (the fast manifest here spells the no-tar shape, matching the fixture).
        cases.append((
            "ok-with-net-helper",
            ["--apk", apk("ok_net.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                net_entry: umnet,
                passt_entry: passt,
                FAST_MANIFEST_ENTRY: no_tar_manifest.encode(),
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
            })],
            "0", "UML_PAYLOAD_GATE_OK",
        ))
        # Negative: shipped kernel bytes are not the manifest's bytes.
        cases.append((
            "fail-digest-mismatch",
            ["--apk", apk("mismatch.apk", {
                kernel_entry: b"different-kernel-bytes",
                stub_entry: stub,
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Negative: the manifest accounts for the stub but the APK lacks it.
        cases.append((
            "fail-missing-stub",
            ["--apk", apk("missing_stub.apk", {
                kernel_entry: kernel,
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Negative: manifest present but incomplete (no kernel line).
        cases.append((
            "fail-incomplete-manifest",
            ["--apk", apk("incomplete.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                FAST_MANIFEST_ENTRY: (
                    f"{hashlib.sha256(stub).hexdigest()}  libuml_stub.so\n"
                ).encode(),
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Negative: an unparsable manifest line is a finding, not noise.
        cases.append((
            "fail-unparsable-manifest",
            ["--apk", apk("unparsable.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                FAST_MANIFEST_ENTRY: b"not-a-digest  libuml_kernel.so\n",
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Negative: the optional tar is accounted but its bytes were swapped.
        cases.append((
            "fail-rootfs-mismatch",
            ["--apk", apk("rootfs_mismatch.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                rootfs_entry: b"swapped-rootfs-bytes",
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Negative: the net-helper manifest ships but passt's bytes were swapped.
        cases.append((
            "fail-net-helper-mismatch",
            ["--apk", apk("net_mismatch.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                net_entry: umnet,
                passt_entry: b"swapped-passt-bytes",
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
            })],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Skip (auto mode): no manifest — the honest-degradation shape.
        cases.append((
            "skip-no-manifest",
            ["--apk", apk("exempt.apk", {kernel_entry: b"unrelated-native-lib"})],
            "0", "UML_PAYLOAD_GATE_SKIP",
        ))
        # Require mode: the same exempt APK must now FAIL.
        cases.append((
            "fail-require-no-manifest",
            ["--apk", apk("exempt.apk", {kernel_entry: b"unrelated-native-lib"}),
             "--require-payload"],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Require mode (review fix, 2026-11-14): BOTH manifests are required —
        # a fast-profile-only APK must fail, not slip out the door.
        cases.append((
            "fail-require-fast-only",
            ["--apk", apk("fast_only.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                FAST_MANIFEST_ENTRY: no_tar_manifest.encode(),
            }), "--require-payload"],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # ...and so must a net-helper-only APK.
        cases.append((
            "fail-require-net-only",
            ["--apk", apk("net_only.apk", {
                net_entry: umnet,
                passt_entry: passt,
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
            }), "--require-payload"],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # Require mode: a real payload build asserts positively and passes —
        # both manifests present (the single-package discipline).
        cases.append((
            "ok-require-full-payload",
            ["--apk", apk("ok.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                rootfs_entry: rootfs,
                net_entry: umnet,
                passt_entry: passt,
                FAST_MANIFEST_ENTRY: full_manifest.encode(),
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
            }), "--require-payload"],
            "0", "UML_PAYLOAD_GATE_OK",
        ))

        # Fullpkg positive: the complete single-package APK passes the smoke.
        cases.append((
            "ok-fullpkg",
            ["--apk", apk("fullpkg.apk", _fullpkg_entries(
                kernel, stub, rootfs, umnet, passt, llvm, cppshared, clang,
                payload, compiler, qemu_lib)), "--fullpkg"],
            "0", "FULLPKG_GATE_OK",
        ))
        # Fullpkg negative: a UML digest mismatch is still a fail there.
        cases.append((
            "fail-fullpkg-kernel-mismatch",
            ["--apk", apk("fullpkg_bad.apk", {
                **_fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm, cppshared,
                                   clang, payload, compiler, qemu_lib),
                kernel_entry: b"different-kernel-bytes",
            }), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg negative: the manifest pins wrong LLVM bytes (strip/corruption).
        cases.append((
            "fail-fullpkg-pvm-pin",
            ["--apk", apk("fullpkg_pvm.apk", {
                **_fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm, cppshared,
                                   clang, payload, compiler, qemu_lib),
                LIB_DIR + "libLLVM.so": b"stripped-llvm-bytes",
            }), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg negative: the embedded rootfs tar is absent.
        no_tar_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                          cppshared, clang, payload, compiler, qemu_lib)
        del no_tar_entries[rootfs_entry]
        no_tar_manifest_only_kernel = no_tar_manifest.encode()
        no_tar_entries[FAST_MANIFEST_ENTRY] = no_tar_manifest_only_kernel
        cases.append((
            "fail-fullpkg-no-rootfs-tar",
            ["--apk", apk("fullpkg_notar.apk", no_tar_entries), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg negative: the QEMU native library is missing from the APK.
        no_qemu_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                           cppshared, clang, payload, compiler, qemu_lib)
        del no_qemu_entries[LIB_DIR + "libdroidlayer_qemu.so"]
        cases.append((
            "fail-fullpkg-no-qemu-lib",
            ["--apk", apk("fullpkg_noqemu.apk", no_qemu_entries), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg negatives, the W1-04 (R-08) NOTICE.UML reconciliation
        # (mirrored by test_check_uml_payload.py): a notice-declared UML
        # library missing from the APK, a shipped-but-undeclared libuml_*.so,
        # and the notice itself absent.
        no_passt_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                            cppshared, clang, payload, compiler, qemu_lib)
        del no_passt_entries[passt_entry]
        cases.append((
            "fail-fullpkg-notice-declared-lib-missing",
            ["--apk", apk("fullpkg_nopasst.apk", no_passt_entries), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        undeclared_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                              cppshared, clang, payload, compiler, qemu_lib)
        undeclared_entries[LIB_DIR + "libuml_extra.so"] = b"undeclared-uml-bytes"
        cases.append((
            "fail-fullpkg-undeclared-uml-lib",
            ["--apk", apk("fullpkg_undeclared.apk", undeclared_entries), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        no_notice_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                             cppshared, clang, payload, compiler, qemu_lib)
        del no_notice_entries[NOTICE_UML_ENTRY]
        cases.append((
            "fail-fullpkg-no-notice-uml",
            ["--apk", apk("fullpkg_nonotice.apk", no_notice_entries), "--fullpkg"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg W3-05 (R-05) attribution closure cases:
        # 1. Informational open item in plain --fullpkg passes and logs UML_NOTICE_OPEN_ITEM.
        open_notice_entries = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                               cppshared, clang, payload, compiler, qemu_lib)
        open_notice_entries[NOTICE_UML_ENTRY] = (
            _SELFTEST_NOTICE_UML + b"OPEN: pending release source packaging.\n"
        )
        cases.append((
            "ok-fullpkg-open-item-info",
            ["--apk", apk("fullpkg_open.apk", open_notice_entries), "--fullpkg"],
            "0", "UML_NOTICE_OPEN_ITEM",
        ))
        # 2. Closed notice + companion records passes --require-release-attribution-closed.
        cases.append((
            "ok-fullpkg-attribution-closed",
            ["--apk", apk("fullpkg_closed.apk", _fullpkg_entries(
                kernel, stub, rootfs, umnet, passt, llvm, cppshared, clang,
                payload, compiler, qemu_lib)),
             "--fullpkg", "--require-release-attribution-closed"],
            "0", "FULLPKG_GATE_OK",
        ))
        # 3. Any OPEN: marker in NOTICE.UML fails --require-release-attribution-closed.
        cases.append((
            "fail-fullpkg-attribution-open-item",
            ["--apk", apk("fullpkg_open_fail.apk", open_notice_entries),
             "--fullpkg", "--require-release-attribution-closed"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # 4. Missing UML-BUILD-INPUTS or UML-GPL-SOURCES.md fails --require-release-attribution-closed.
        no_uml_inputs = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                         cppshared, clang, payload, compiler, qemu_lib)
        del no_uml_inputs[UML_BUILD_INPUTS_ENTRY]
        cases.append((
            "fail-fullpkg-attribution-no-build-inputs",
            ["--apk", apk("fullpkg_noumlinputs.apk", no_uml_inputs),
             "--fullpkg", "--require-release-attribution-closed"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        no_uml_sources = _fullpkg_entries(kernel, stub, rootfs, umnet, passt, llvm,
                                          cppshared, clang, payload, compiler, qemu_lib)
        del no_uml_sources[UML_GPL_SOURCES_ENTRY]
        cases.append((
            "fail-fullpkg-attribution-no-gpl-sources",
            ["--apk", apk("fullpkg_noumlsources.apk", no_uml_sources),
             "--fullpkg", "--require-release-attribution-closed"],
            "1", "FULLPKG_GATE_FAIL",
        ))
        # Fullpkg require shape: neither manifest fails even without --fullpkg.
        cases.append((
            "fail-fullpkg-no-manifests",
            ["--apk", apk("empty.apk", {kernel_entry: b"unrelated-native-lib"}), "--fullpkg"],
            "1", "UML_PAYLOAD_GATE_FAIL",
        ))
        # W01-02 dual-profile selftest cases:
        full_kernel = b"full-kernel-bytes"
        full_stub = b"full-stub-bytes"
        full_profile_manifest = (
            "# profile=full-smp-arm64\n"
            f"{hashlib.sha256(full_kernel).hexdigest()}  libuml_kernel_full.so\n"
            f"{hashlib.sha256(full_stub).hexdigest()}  libuml_stub_full.so\n"
        ).encode("utf-8")
        qa_full_notice = (
            "NOTICE — UML engine components shipped in this application\n"
            f"{LIB_DIR}libuml_net.so and {LIB_DIR}libuml_passt.so.\n\n"
            "full-smp-arm64 optional QA profile (staged via -Porchestella.uml.fullProfileDir)\n"
            "------------------------------------------------------------------------------\n"
            f"ships {LIB_DIR}libuml_kernel_full.so and {LIB_DIR}libuml_stub_full.so.\n"
        ).encode("utf-8")
        cases.append((
            "ok-qa-full-profile",
            ["--apk", apk("qa_full.apk", {
                LIB_DIR + "libuml_kernel_full.so": full_kernel,
                LIB_DIR + "libuml_stub_full.so": full_stub,
                net_entry: umnet,
                passt_entry: passt,
                FULL_MANIFEST_ENTRY: full_profile_manifest,
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
                NOTICE_UML_ENTRY: qa_full_notice,
            }), "--qa-full-profile"],
            "0", "UML_QA_FULL_PROFILE_GATE_OK",
        ))
        cases.append((
            "fail-require-full-profile-mismatch",
            ["--apk", apk("fast_only_for_full.apk", {
                kernel_entry: kernel,
                stub_entry: stub,
                net_entry: umnet,
                passt_entry: passt,
                FAST_MANIFEST_ENTRY: no_tar_manifest.encode(),
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
            }), "--require-full-profile"],
            "1", "PROFILE_MISMATCH",
        ))
        # W02-02 isolation selftest cases: standard/release modes reject full-profile;
        # QA mode rejects forged profile header.
        leaked_full_entries = _fullpkg_entries(
            kernel, stub, rootfs, umnet, passt, llvm, cppshared, clang, payload, compiler, qemu_lib
        )
        leaked_full_entries[LIB_DIR + "libuml_kernel_full.so"] = full_kernel
        leaked_full_entries[LIB_DIR + "libuml_stub_full.so"] = full_stub
        leaked_full_entries[FULL_MANIFEST_ENTRY] = full_profile_manifest
        leaked_full_entries[NOTICE_UML_ENTRY] = qa_full_notice
        cases.append((
            "fail-fullpkg-forbids-full-profile",
            ["--apk", apk("leaked_fullpkg.apk", leaked_full_entries), "--fullpkg"],
            "1", "FULL_PROFILE_FORBIDDEN",
        ))
        cases.append((
            "fail-auto-forbids-stray-full-profile",
            ["--apk", apk("stray_full.apk", {LIB_DIR + "libuml_kernel_full.so": full_kernel})],
            "1", "FULL_PROFILE_FORBIDDEN",
        ))
        cases.append((
            "fail-qa-full-profile-fake-header",
            ["--apk", apk("qa_fake_hdr.apk", {
                LIB_DIR + "libuml_kernel_full.so": full_kernel,
                LIB_DIR + "libuml_stub_full.so": full_stub,
                net_entry: umnet,
                passt_entry: passt,
                FULL_MANIFEST_ENTRY: (
                    "# profile=fast-up-arm64\n"
                    f"{hashlib.sha256(full_kernel).hexdigest()}  libuml_kernel_full.so\n"
                    f"{hashlib.sha256(full_stub).hexdigest()}  libuml_stub_full.so\n"
                ).encode("utf-8"),
                NET_HELPER_MANIFEST_ENTRY: net_manifest.encode(),
                NOTICE_UML_ENTRY: qa_full_notice,
            }), "--qa-full-profile"],
            "1", "MANIFEST_APK_MISMATCH",
        ))
        # W04-07 GPU backend selftest cases: valid 16 KB AArch64 ELF64 + isolation + ELF guards.
        def _selftest_elf64(
            align: int = 16384,
            needed: tuple[str, ...] = ("libc.so", "libdl.so"),
            bind_now: bool = True,
        ) -> bytes:
            st = bytearray(b"\x00")
            offs = []
            for lib in needed:
                offs.append(len(st))
                st.extend(lib.encode("utf-8") + b"\x00")
            st_off, dyn_off = 512, 1024
            dyn = [(5, st_off), (10, len(st))]
            if bind_now:
                dyn.append((0x6FFFFFFB, 0x1))  # DT_FLAGS_1 = DF_1_NOW
            dyn += [(1, o) for o in offs] + [(0, 0)]
            dyn_b = b"".join(struct.pack("<qQ", t, v) for t, v in dyn)
            sz = dyn_off + len(dyn_b)
            ph = b"".join([
                struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, sz, sz, align),
                struct.pack("<IIQQQQQQ", 2, 6, dyn_off, dyn_off, dyn_off, len(dyn_b), len(dyn_b), 8),
                struct.pack("<IIQQQQQQ", 0x6474E552, 4, dyn_off, dyn_off, dyn_off, len(dyn_b), len(dyn_b), 1),
            ])
            eh = struct.pack(
                "<16sHHIQQQIHHHHHH",
                b"\x7fELF" + bytes([2, 1, 1, 0]) + b"\x00" * 8,
                3, 183, 1, 0, 64, 0, 0, 64, 56, 3, 0, 0, 0,
            )
            buf = bytearray(sz)
            buf[0:len(eh)] = eh
            buf[64:64 + len(ph)] = ph
            buf[st_off:st_off + len(st)] = st
            buf[dyn_off:dyn_off + len(dyn_b)] = dyn_b
            return bytes(buf)

        vk_ok = _selftest_elf64()
        vk_4k = _selftest_elf64(align=4096)
        vk_dt = _selftest_elf64(needed=("libc.so", "libvulkan.so"))
        vk_nobind = _selftest_elf64(bind_now=False)
        gpu_notice = (
            "uml-vk-host-arm64 optional QA GPU backend\n"
            "-----------------------------------------\n"
            f"ships {LIB_DIR}libuml_vk_host.so\n"
        ).encode("utf-8")
        gpu_manifest_ok = (
            "# profile=uml-vk-host-arm64\n"
            f"{hashlib.sha256(vk_ok).hexdigest()}  libuml_vk_host.so\n"
        ).encode("utf-8")
        cases.append((
            "ok-qa-gpu-backend",
            ["--apk", apk("qa_gpu_ok.apk", {
                LIB_DIR + "libuml_vk_host.so": vk_ok,
                GPU_BACKEND_MANIFEST_ENTRY: gpu_manifest_ok,
                NOTICE_UML_ENTRY: gpu_notice,
            }), "--qa-gpu-backend"],
            "0", "UML_QA_GPU_BACKEND_GATE_OK",
        ))
        cases.append((
            "fail-auto-forbids-stray-gpu-backend",
            ["--apk", apk("stray_gpu.apk", {LIB_DIR + "libuml_vk_host.so": vk_ok})],
            "1", "GPU_BACKEND_FORBIDDEN",
        ))
        cases.append((
            "fail-qa-gpu-backend-4kb",
            ["--apk", apk("qa_gpu_4kb.apk", {
                LIB_DIR + "libuml_vk_host.so": vk_4k,
                GPU_BACKEND_MANIFEST_ENTRY: (
                    "# profile=uml-vk-host-arm64\n"
                    f"{hashlib.sha256(vk_4k).hexdigest()}  libuml_vk_host.so\n"
                ).encode("utf-8"),
                NOTICE_UML_ENTRY: gpu_notice,
            }), "--qa-gpu-backend"],
            "1", "ELF_16KB_UNALIGNED",
        ))
        cases.append((
            "fail-qa-gpu-backend-dt-needed-libvulkan",
            ["--apk", apk("qa_gpu_dt.apk", {
                LIB_DIR + "libuml_vk_host.so": vk_dt,
                GPU_BACKEND_MANIFEST_ENTRY: (
                    "# profile=uml-vk-host-arm64\n"
                    f"{hashlib.sha256(vk_dt).hexdigest()}  libuml_vk_host.so\n"
                ).encode("utf-8"),
                NOTICE_UML_ENTRY: gpu_notice,
            }), "--qa-gpu-backend"],
            "1", "FORBIDDEN_DT_NEEDED",
        ))
        cases.append((
            "fail-qa-gpu-backend-no-bind-now",
            ["--apk", apk("qa_gpu_nobind.apk", {
                LIB_DIR + "libuml_vk_host.so": vk_nobind,
                GPU_BACKEND_MANIFEST_ENTRY: (
                    "# profile=uml-vk-host-arm64\n"
                    f"{hashlib.sha256(vk_nobind).hexdigest()}  libuml_vk_host.so\n"
                ).encode("utf-8"),
                NOTICE_UML_ENTRY: gpu_notice,
            }), "--qa-gpu-backend"],
            "1", "ELF_NO_BIND_NOW",
        ))

        # Usage error: not a zip at all.
        not_zip = root / "not-a-zip.apk"
        not_zip.write_bytes(b"definitely not a zip")
        cases.append((
            "error-not-a-zip",
            ["--apk", str(not_zip)],
            "2", "UML_PAYLOAD_GATE_ERROR",
        ))
        # Usage error: missing file.
        cases.append((
            "error-missing-file",
            ["--apk", str(root / "does-not-exist.apk")],
            "2", "UML_PAYLOAD_GATE_ERROR",
        ))

        import contextlib
        import io

        failures: list[str] = []
        for label, argv, expected_code, expected_marker in cases:
            buffer = io.StringIO()
            try:
                with contextlib.redirect_stdout(buffer), contextlib.redirect_stderr(buffer):
                    code = main(argv)
            except SystemExit as exc:  # argparse errors, should not happen here
                code = 3
                buffer.write(f"SystemExit({exc.code})")
            output = buffer.getvalue()
            if str(code) != expected_code:
                failures.append(f"{label}: exit {code} != expected {expected_code}\n{output}")
            elif expected_marker not in output:
                failures.append(f"{label}: output missing {expected_marker!r}\n{output}")

        if failures:
            print(f"UML_PAYLOAD_SELFTEST_FAIL {len(failures)}/{len(cases)} cases failed:")
            for failure in failures:
                print("  - " + failure)
            return 1
        print(f"UML_PAYLOAD_SELFTEST_OK all {len(cases)} fixture cases passed "
              "(positive, negative, skip, require, fullpkg and usage-error paths)")
        return 0


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, help="APK to inspect")
    parser.add_argument("--require-payload", action="store_true",
                        help="a missing accounting manifest is a failure, not a skip "
                             "(packaging machine mode: the build DID stage the UML payloads)")
    parser.add_argument("--fullpkg", action="store_true",
                        help="single-package completeness smoke: both UML manifests, the "
                             "embedded rootfs tar, the pVM compiler manifest pins, the "
                             "QEMU manifest and the NOTICE.UML declaration "
                             "reconciliation, all in one pass (implies --require-payload)")
    parser.add_argument("--require-release-attribution-closed", action="store_true",
                        help="when enabled alongside --fullpkg, fail closed if "
                             "assets/NOTICE.UML still contains any OPEN: marker or if "
                             "assets/UML-BUILD-INPUTS / assets/UML-GPL-SOURCES.md is "
                             "missing from the APK")
    parser.add_argument("--require-full-profile", action="store_true",
                        help="require the full-smp-arm64 kernel, relinked stub, and manifest "
                             "to be shipped and reconciled (never fall back to fast-up-arm64)")
    parser.add_argument("--qa-full-profile", action="store_true",
                        help="isolated QA check for full-smp-arm64 + net-helper + NOTICE.UML "
                             "without requiring QEMU/pVM fullpkg entries")
    parser.add_argument("--require-gpu-backend", action="store_true",
                        help="require the optional QA uml-vk-host-arm64 GPU backend "
                             "(libuml_vk_host.so + uml-gpu-backend-v1.sha256 + 16 KB ELF/RELRO/DT_NEEDED)")
    parser.add_argument("--qa-gpu-backend", action="store_true",
                        help="isolated QA check for uml-vk-host-arm64 GPU backend + NOTICE.UML "
                             "without requiring QEMU/pVM fullpkg entries")
    parser.add_argument("--gpu-lock", type=Path,
                        help="optional tools/uml-vk-host/uml-vk-host.lock.json to verify the "
                             "shipped GPU backend digest against the build-input lock")
    parser.add_argument("--pin-source", type=Path,
                        help="optional UmlKernelAssets.java source file to verify full-profile "
                             "or GPU backend pins; required for release full-profile attribution")
    parser.add_argument("--json", type=Path, help="write a machine-readable result")
    parser.add_argument("--selftest", action="store_true",
                        help="run the built-in synthetic fixture cases and exit")
    args = parser.parse_args(argv)

    if args.selftest:
        return run_selftest()
    if args.apk is None:
        parser.error("--apk is required (or use --selftest)")
    if args.require_release_attribution_closed and not args.fullpkg:
        parser.error("--require-release-attribution-closed requires --fullpkg")
    if args.qa_full_profile and args.fullpkg:
        parser.error("--qa-full-profile cannot be combined with --fullpkg")
    if args.qa_gpu_backend and args.fullpkg:
        parser.error("--qa-gpu-backend cannot be combined with --fullpkg")
    if args.pin_source is not None and not (
        args.qa_full_profile or args.require_full_profile
        or args.qa_gpu_backend or args.require_gpu_backend
    ):
        parser.error(
            "--pin-source requires --qa-full-profile, --require-full-profile, "
            "--qa-gpu-backend, or --require-gpu-backend"
        )
    if args.gpu_lock is not None and not (args.qa_gpu_backend or args.require_gpu_backend):
        parser.error("--gpu-lock requires --qa-gpu-backend or --require-gpu-backend")
    if args.pin_source is not None and not args.pin_source.is_file():
        print(f"UML_PAYLOAD_GATE_ERROR pin source not found: {args.pin_source}", file=sys.stderr)
        return 2
    if args.gpu_lock is not None and not args.gpu_lock.is_file():
        print(f"UML_PAYLOAD_GATE_ERROR gpu lock not found: {args.gpu_lock}", file=sys.stderr)
        return 2
    require_payload = args.require_payload or args.fullpkg

    if not args.apk.is_file():
        print(f"UML_PAYLOAD_GATE_ERROR apk not found: {args.apk}", file=sys.stderr)
        return 2

    try:
        result = check_apk(
            args.apk,
            require_payload,
            args.fullpkg,
            require_attribution_closed=args.require_release_attribution_closed,
            require_full_profile=args.require_full_profile,
            qa_full_profile=args.qa_full_profile,
            pin_source=args.pin_source,
            require_gpu_backend=args.require_gpu_backend,
            qa_gpu_backend=args.qa_gpu_backend,
            gpu_lock=args.gpu_lock,
        )
    except (zipfile.BadZipFile, ValueError, json.JSONDecodeError) as exc:
        result = Result(status="error", reason=f"invalid input: {exc}")
        print(f"UML_PAYLOAD_GATE_ERROR {result.reason}", file=sys.stderr)
        _write_json(args.json, args, result)
        return 2

    for problem in result.problems:
        code_tag = f" [{problem.code}]" if problem.code else ""
        print(f"UML_PAYLOAD_GATE_FAIL{code_tag} {problem.entry}: {problem.reason}")
    for item in result.verified:
        print(f"UML_PAYLOAD_GATE_VERIFIED {item.entry}: sha256 {item.digest}")
    for open_item in result.notice_open_items:
        print(f"UML_NOTICE_OPEN_ITEM {NOTICE_UML_ENTRY}: {open_item}")

    if result.status == "skip":
        print(f"UML_PAYLOAD_GATE_SKIP {result.reason}")
    elif result.status == "ok":
        names = ", ".join(item.entry for item in result.verified)
        if args.fullpkg:
            print(f"FULLPKG_GATE_OK the single-package APK carries every engine it accounts "
                  f"for (scope={result.verified_scope}): {names}")
        elif args.qa_full_profile:
            print(f"UML_QA_FULL_PROFILE_GATE_OK scope={result.verified_scope}: {names}")
        elif args.qa_gpu_backend:
            print(f"UML_QA_GPU_BACKEND_GATE_OK scope={result.verified_scope}: {names}")
        else:
            print(f"UML_PAYLOAD_GATE_OK every accounted payload artifact is present "
                  f"and matches the in-APK manifest: {names}")

    if result.status == "fail":
        if args.fullpkg:
            print(f"FULLPKG_GATE_FAIL {len(result.problems)} single-package integrity "
                  "problems (see the UML_PAYLOAD_GATE_FAIL lines above)")
            print(
                "FULLPKG_GATE_HINT the single-package build must ship every engine it "
                "accounts for. Rebuild with all staging parameters "
                "(-Porchestella.uml.fastProfileDir / -Porchestella.uml.netHelperDir / "
                "-Porchestella.fastlane.payloadLibDir / -Porchestella.pvmCompiler.libDir) "
                "and rerun the repack pipeline; shipped bytes, the manifests and "
                "NOTICE.UML must all agree.",
                file=sys.stderr,
            )
        elif args.qa_full_profile or args.require_full_profile:
            print(
                "UML_PAYLOAD_GATE_HINT full-profile manifest, NOTICE.UML, and shipped bytes must agree. "
                "Rebuild with -Porchestella.uml.fullProfileDir pointing at the reproducible "
                "full-smp-arm64 artifacts (research/uml-full/manifest.md).",
                file=sys.stderr,
            )
        else:
            print(
                "UML_PAYLOAD_GATE_HINT the manifest and the shipped bytes must agree. "
                "Rebuild on the packaging machine with -Porchestella.uml.fastProfileDir "
                "pointing at the pinned U1 artifacts (research/uml-fastboot/manifest.md §3), "
                "or build without the UML flags to ship the honest MISSING_ASSET shape.",
                file=sys.stderr,
            )

    _write_json(args.json, args, result)
    return {"ok": 0, "skip": 0, "fail": 1, "error": 2}[result.status]


def _write_json(path: Path | None, args: argparse.Namespace, result: Result) -> None:
    if path is None:
        return
    path.write_text(
        json.dumps(
            {
                "apk": str(args.apk) if args.apk else None,
                "require_payload": args.require_payload,
                "fullpkg": args.fullpkg,
                "require_full_profile": args.require_full_profile,
                "qa_full_profile": args.qa_full_profile,
                "require_gpu_backend": args.require_gpu_backend,
                "qa_gpu_backend": args.qa_gpu_backend,
                "require_release_attribution_closed": args.require_release_attribution_closed,
                "status": result.status,
                "verified_scope": result.verified_scope,
                "failure_codes": list(result.failure_codes),
                "reason": result.reason,
                "verified": [{"entry": v.entry, "sha256": v.digest} for v in result.verified],
                "problems": [
                    {"entry": p.entry, "code": p.code, "reason": p.reason}
                    for p in result.problems
                ],
                "notice_open_items": list(result.notice_open_items),
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )


if __name__ == "__main__":
    raise SystemExit(main())
