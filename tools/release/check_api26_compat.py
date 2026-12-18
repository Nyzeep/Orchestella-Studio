#!/usr/bin/env python3
"""Verify Android API 26 (minSdk) JDK compatibility for APK DEX and JVM classes.

Zero-dependency (Python standard library only) verifier supporting two modes:

1. ``--apk <path>``:
   Extracts all ``classes*.dex`` entries from the APK and streams ``dexdump -d``
   output, scanning every class under the configured package prefix(es)
   (default ``Lio/github/nyzeep/``) as well as all D8
   ``$$ExternalSyntheticApiModelOutline*`` classes. Because D8/R8 has already
   desugared everything it supports in the final APK, NO desugar allowlist is
   applied in APK mode: every remaining ``java/*`` or ``javax/*`` reference
   whose Android API level exceeds ``--min-sdk`` (default 26) or is absent from
   ``api-versions.xml`` is reported as a violation.

2. ``--classes-dir <dir>`` (repeatable):
   Parses JVM ``.class`` constant pools directly in pure Python and validates
   every ``java/*`` and ``javax/*`` reference against ``api-versions.xml``,
   exempting only a small, explicit, verified set of D8 +
   ``desugar_jdk_libs:2.1.5`` backports.

Exit codes:
  0 - zero violations found (prints ``API26_COMPAT_OK``)
  1 - one or more API compatibility violations found
  2 - invocation, I/O, SDK discovery, or tool execution error
"""

from __future__ import annotations

import argparse
import heapq
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Optional, Sequence

DEFAULT_MIN_SDK = 26
DEFAULT_PACKAGE_PREFIXES = ("io/github/nyzeep/",)
OUTLINE_MARKER = "$$ExternalSyntheticApiModelOutline"
TARGET_JDK_PREFIXES = ("java/", "javax/")
DEX_ENTRY_RE = re.compile(r"^classes\d*\.dex$")

# Android's api-versions.xml omits the package-private java/lang/AbstractStringBuilder
# superclass and attaches StringBuilder/StringBuffer directly to java/lang/Object.
# All public methods inherited from AbstractStringBuilder below have existed on
# Android since API 1. Newer CharSequence/Comparable/StringBuilder additions
# (e.g. CharSequence.isEmpty @35, Comparable.compareTo @34, StringBuilder.repeat)
# are intentionally NOT listed here and continue to resolve through api-versions.xml.
ABSTRACT_STRING_BUILDER_CLASS = "java/lang/AbstractStringBuilder"
ABSTRACT_STRING_BUILDER_SUBCLASSES = (
    "java/lang/StringBuilder",
    "java/lang/StringBuffer",
)
ABSTRACT_STRING_BUILDER_API1_METHODS: dict[str, int] = {
    "capacity()I": 1,
    "ensureCapacity(I)V": 1,
    "trimToSize()V": 1,
    "setLength(I)V": 1,
    "codePointAt(I)I": 1,
    "codePointBefore(I)I": 1,
    "codePointCount(II)I": 1,
    "offsetByCodePoints(II)I": 1,
    "getChars(II[CI)V": 1,
    "setCharAt(IC)V": 1,
    "substring(I)Ljava/lang/String;": 1,
    "substring(II)Ljava/lang/String;": 1,
    "indexOf(Ljava/lang/String;)I": 1,
    "indexOf(Ljava/lang/String;I)I": 1,
    "lastIndexOf(Ljava/lang/String;)I": 1,
    "lastIndexOf(Ljava/lang/String;I)I": 1,
}

# Verified D8 + desugar_jdk_libs:2.1.5 backports used ONLY in pre-D8
# ``--classes-dir`` mode (NEVER applied in post-D8 ``--apk`` mode).
D8_BACKPORTED_FULL_CLASSES: frozenset[str] = frozenset(
    {
        # Java records are lowered by D8 into regular Object subclasses.
        "java/lang/Record",
        # invokedynamic bootstrap factories rewritten at dex compilation time.
        "java/lang/invoke/StringConcatFactory",
        "java/lang/runtime/ObjectMethods",
        "java/lang/invoke/LambdaMetafactory",
    }
)

# Referenced in invokedynamic bootstrap signatures; class reference itself is
# rewritten/erased (and Lookup itself is API 26), while API 33+ VarHandle
# methods on Lookup must still be rejected.
D8_BACKPORTED_CLASS_REFS_ONLY: frozenset[str] = frozenset(
    {
        "java/lang/invoke/MethodHandles$Lookup",
    }
)

# Methods whose overloads (multiple arities) are all backported by D8.
D8_BACKPORTED_METHOD_NAMES: dict[str, frozenset[str]] = {
    "java/util/List": frozenset({"of", "copyOf"}),
    "java/util/Set": frozenset({"of", "copyOf"}),
    "java/util/Map": frozenset({"of", "copyOf", "entry", "ofEntries"}),
}

# Exact (owner, method_name + descriptor) signatures backported by D8 +
# desugar_jdk_libs:2.1.5.
D8_BACKPORTED_METHOD_SIGNATURES: frozenset[tuple[str, str]] = frozenset(
    {
        ("java/lang/String", "isBlank()Z"),
        ("java/lang/String", "strip()Ljava/lang/String;"),
        ("java/lang/String", "stripLeading()Ljava/lang/String;"),
        ("java/lang/String", "stripTrailing()Ljava/lang/String;"),
        ("java/lang/String", "repeat(I)Ljava/lang/String;"),
        ("java/util/Optional", "isEmpty()Z"),
        ("java/util/Optional", "orElseThrow()Ljava/lang/Object;"),
        (
            "java/util/Objects",
            "requireNonNullElse(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
        ),
        (
            "java/util/Objects",
            "requireNonNullElseGet(Ljava/lang/Object;Ljava/util/function/Supplier;)Ljava/lang/Object;",
        ),
        ("java/util/Objects", "checkFromIndexSize(III)I"),
        ("java/util/Objects", "checkIndex(II)I"),
        ("java/util/stream/Stream", "toList()Ljava/util/List;"),
    }
)

# JDK 9+ javac emits covariant return types (e.g. ByteBuffer.flip()Ljava/nio/ByteBuffer;)
# for java.nio.Buffer methods that returned java.nio.Buffer in Java 8 / API 26.
# D8 automatically rewrites these back to java/nio/Buffer for minSdk < 28.
BUFFER_COVARIANT_SUBCLASSES: dict[str, tuple[str, ...]] = {
    "java/nio/ByteBuffer": ("Ljava/nio/ByteBuffer;",),
    "java/nio/CharBuffer": ("Ljava/nio/CharBuffer;",),
    "java/nio/ShortBuffer": ("Ljava/nio/ShortBuffer;",),
    "java/nio/IntBuffer": ("Ljava/nio/IntBuffer;",),
    "java/nio/LongBuffer": ("Ljava/nio/LongBuffer;",),
    "java/nio/FloatBuffer": ("Ljava/nio/FloatBuffer;",),
    "java/nio/DoubleBuffer": ("Ljava/nio/DoubleBuffer;",),
    "java/nio/MappedByteBuffer": ("Ljava/nio/MappedByteBuffer;", "Ljava/nio/ByteBuffer;"),
}
BUFFER_COVARIANT_METHOD_PARAMS: frozenset[tuple[str, str]] = frozenset(
    {
        ("position", "(I)"),
        ("limit", "(I)"),
        ("mark", "()"),
        ("reset", "()"),
        ("clear", "()"),
        ("flip", "()"),
        ("rewind", "()"),
    }
)

# Dexdump disassembly line patterns.
DEX_CLASS_RE = re.compile(r"^\s*Class descriptor\s*:\s*'([^']+)'")
DEX_METHOD_HEADER_RE = re.compile(r"\|\[[0-9a-fA-F]+\]\s+(.+)$")
DEX_METHOD_INVOKE_RE = re.compile(
    r"\|\w+:\s+(invoke-\S+)\s+.*?,\s*(L(?:java|javax)/[^;]+;)\.([^:]+):(\([^)]*\)\S+)\s+//\s+method@[0-9a-fA-F]+"
)
DEX_FIELD_ACCESS_RE = re.compile(
    r"\|\w+:\s+([is](?:get|put)(?:-\S+)?)\s+.*?,\s*(L(?:java|javax)/[^;]+;)\.([^:]+):(\S+)\s+//\s+field@[0-9a-fA-F]+"
)
DEX_TYPE_REF_RE = re.compile(
    r"\|\w+:\s+(new-instance|const-class|check-cast|instance-of|new-array|filled-new-array(?:/range)?)\s+.*?,\s*(\[*L(?:java|javax)/[^;]+;)\s+//\s+type@[0-9a-fA-F]+"
)
DEX_OUTLINE_CALL_RE = re.compile(
    r"\|\w+:\s+invoke-\S+\s+.*?,\s*(L[^;]*\$\$ExternalSyntheticApiModelOutline[^;]*;)\.([^:]+):(\([^)]*\)\S+)\s+//\s+method@[0-9a-fA-F]+"
)


class ClassFormatError(ValueError):
    """Raised when a JVM .class binary cannot be parsed."""


@dataclass(frozen=True)
class MemberApiEntry:
    since: int
    removed: Optional[int] = None


@dataclass
class ClassApiInfo:
    name: str
    since: int
    removed: Optional[int]
    parents: list[tuple[str, int]]
    methods: dict[str, MemberApiEntry]
    fields: dict[str, MemberApiEntry]


@dataclass(frozen=True)
class ApiLookupResult:
    available: bool
    since: Optional[int]
    reason: str


@dataclass(frozen=True)
class Violation:
    source_mode: str
    caller_class: str
    caller_method: Optional[str]
    kind: str  # "method", "field", or "class"
    target_class: str
    member: str
    since: Optional[int]
    reason: str
    outline_callers: tuple[str, ...] = ()

    def sort_key(self) -> tuple[str, str, str, str, str]:
        return (
            self.target_class,
            self.kind,
            self.member,
            self.caller_class,
            self.caller_method or "",
        )

    def to_dict(self) -> dict[str, object]:
        payload: dict[str, object] = {
            "sourceMode": self.source_mode,
            "callerClass": self.caller_class,
            "kind": self.kind,
            "targetClass": self.target_class,
            "member": self.member,
            "since": self.since,
            "reason": self.reason,
        }
        if self.caller_method:
            payload["callerMethod"] = self.caller_method
        if self.outline_callers:
            payload["outlineCallers"] = list(self.outline_callers)
        return payload


@dataclass(frozen=True)
class ScanStats:
    classes_scanned: int
    refs_checked: int


@dataclass(frozen=True)
class ClassFileRefs:
    this_class: str
    methods: tuple[tuple[str, str, str], ...]  # (owner, name, descriptor)
    fields: tuple[tuple[str, str, str], ...]  # (owner, name, descriptor)
    classes: tuple[str, ...]  # unwrapped internal class names


def _parse_api_int(raw: Optional[str], default: int) -> int:
    if not raw:
        return default
    # Handle both integer ("34") and major.minor ("36.1") forms cleanly.
    return int(raw.split(".", 1)[0])


def _parse_optional_api_int(raw: Optional[str]) -> Optional[int]:
    if not raw:
        return None
    return int(raw.split(".", 1)[0])


def _version_sort_key(text: str) -> list[int]:
    parts = [int(part) for part in re.findall(r"\d+", text)]
    return parts if parts else [0]


class ApiDatabase:
    """Android SDK API level lookup table parsed from ``api-versions.xml``."""

    def __init__(self, classes: dict[str, ClassApiInfo]) -> None:
        self.classes = classes
        self._inject_abstract_string_builder()
        self._method_cache: dict[tuple[str, str, str, int], ApiLookupResult] = {}
        self._field_cache: dict[tuple[str, str, int], ApiLookupResult] = {}

    def _inject_abstract_string_builder(self) -> None:
        present_subclasses = [
            name for name in ABSTRACT_STRING_BUILDER_SUBCLASSES if name in self.classes
        ]
        if not present_subclasses:
            return
        if ABSTRACT_STRING_BUILDER_CLASS not in self.classes:
            asb_parents: list[tuple[str, int]] = []
            for parent in ("java/lang/Object", "java/lang/CharSequence", "java/lang/Appendable"):
                if parent in self.classes:
                    asb_parents.append((parent, 1))
            self.classes[ABSTRACT_STRING_BUILDER_CLASS] = ClassApiInfo(
                name=ABSTRACT_STRING_BUILDER_CLASS,
                since=1,
                removed=None,
                parents=asb_parents,
                methods={
                    sig: MemberApiEntry(since=since)
                    for sig, since in ABSTRACT_STRING_BUILDER_API1_METHODS.items()
                },
                fields={},
            )
        for sub_name in present_subclasses:
            sub_info = self.classes[sub_name]
            if not any(p == ABSTRACT_STRING_BUILDER_CLASS for p, _ in sub_info.parents):
                sub_info.parents.append((ABSTRACT_STRING_BUILDER_CLASS, sub_info.since))

    @classmethod
    def from_xml(cls, path: Path) -> "ApiDatabase":
        tree = ET.parse(path)
        return cls._from_root(tree.getroot())

    @classmethod
    def from_xml_text(cls, xml_text: str) -> "ApiDatabase":
        root = ET.fromstring(xml_text)
        return cls._from_root(root)

    @classmethod
    def _from_root(cls, root: ET.Element) -> "ApiDatabase":
        classes: dict[str, ClassApiInfo] = {}
        for elem in root.findall("class"):
            name = elem.attrib.get("name")
            if not name:
                continue
            class_since = _parse_api_int(elem.attrib.get("since"), 1)
            class_removed = _parse_optional_api_int(elem.attrib.get("removed"))
            parents: list[tuple[str, int]] = []
            for tag in ("extends", "implements"):
                for rel in elem.findall(tag):
                    parent_name = rel.attrib.get("name")
                    if parent_name:
                        edge_since = _parse_api_int(rel.attrib.get("since"), class_since)
                        parents.append((parent_name, edge_since))
            methods: dict[str, MemberApiEntry] = {}
            for method_elem in elem.findall("method"):
                sig = method_elem.attrib.get("name")
                if not sig:
                    continue
                m_since = _parse_api_int(method_elem.attrib.get("since"), class_since)
                m_removed = _parse_optional_api_int(method_elem.attrib.get("removed"))
                methods[sig] = MemberApiEntry(since=m_since, removed=m_removed)
            fields: dict[str, MemberApiEntry] = {}
            for field_elem in elem.findall("field"):
                fname = field_elem.attrib.get("name")
                if not fname:
                    continue
                f_since = _parse_api_int(field_elem.attrib.get("since"), class_since)
                f_removed = _parse_optional_api_int(field_elem.attrib.get("removed"))
                fields[fname] = MemberApiEntry(since=f_since, removed=f_removed)
            classes[name] = ClassApiInfo(
                name=name,
                since=class_since,
                removed=class_removed,
                parents=parents,
                methods=methods,
                fields=fields,
            )
        return cls(classes)

    def check_class(self, class_name: str, min_sdk: int) -> ApiLookupResult:
        info = self.classes.get(class_name)
        if info is None:
            return ApiLookupResult(False, None, "class_absent_from_api_versions")
        if info.removed is not None and info.removed <= min_sdk:
            return ApiLookupResult(False, info.since, f"class_removed_at_api_{info.removed}")
        if info.since > min_sdk:
            return ApiLookupResult(False, info.since, f"since={info.since} > min_sdk={min_sdk}")
        return ApiLookupResult(True, info.since, "ok")

    def _resolve_member(
        self,
        class_name: str,
        member_key: str,
        *,
        is_field: bool,
        is_constructor: bool,
        min_sdk: int,
    ) -> ApiLookupResult:
        info = self.classes.get(class_name)
        if info is None:
            return ApiLookupResult(False, None, "class_absent_from_api_versions")
        if info.removed is not None and info.removed <= min_sdk:
            return ApiLookupResult(False, info.since, f"class_removed_at_api_{info.removed}")

        # Dijkstra min-max search over inheritance edges so edge-specific
        # ``since`` values (e.g. StringBuilder implements Comparable @34) are
        # faithfully enforced while still finding the earliest valid path.
        best_reach: dict[str, int] = {class_name: info.since}
        heap: list[tuple[int, str]] = [(info.since, class_name)]
        best_since: Optional[int] = None
        removed_hit: Optional[tuple[int, int]] = None  # (since, removed)

        while heap:
            reach_since, current = heapq.heappop(heap)
            if reach_since > best_reach.get(current, sys.maxsize):
                continue
            if best_since is not None and reach_since >= best_since:
                break
            cur_info = self.classes.get(current)
            if cur_info is None:
                continue
            table = cur_info.fields if is_field else cur_info.methods
            entry = table.get(member_key)
            if entry is not None:
                eff_since = max(reach_since, entry.since)
                if entry.removed is not None and entry.removed <= min_sdk:
                    if removed_hit is None or eff_since < removed_hit[0]:
                        removed_hit = (eff_since, entry.removed)
                elif best_since is None or eff_since < best_since:
                    best_since = eff_since
            if is_constructor:
                break
            for parent_name, edge_since in cur_info.parents:
                next_since = max(reach_since, edge_since)
                if next_since < best_reach.get(parent_name, sys.maxsize):
                    best_reach[parent_name] = next_since
                    heapq.heappush(heap, (next_since, parent_name))

        if best_since is not None:
            if best_since > min_sdk:
                return ApiLookupResult(False, best_since, f"since={best_since} > min_sdk={min_sdk}")
            return ApiLookupResult(True, best_since, "ok")

        if removed_hit is not None:
            kind_label = "field" if is_field else "method"
            return ApiLookupResult(
                False,
                removed_hit[0],
                f"{kind_label}_removed_at_api_{removed_hit[1]}",
            )

        if info.since > min_sdk:
            return ApiLookupResult(False, info.since, f"since={info.since} > min_sdk={min_sdk}")

        missing_reason = (
            "field_absent_from_api_versions" if is_field else "method_absent_from_api_versions"
        )
        return ApiLookupResult(False, None, missing_reason)

    def check_method(
        self, class_name: str, method_name: str, descriptor: str, min_sdk: int
    ) -> ApiLookupResult:
        cache_key = (class_name, method_name, descriptor, min_sdk)
        cached = self._method_cache.get(cache_key)
        if cached is not None:
            return cached

        # Signature-polymorphic methods on java.lang.invoke.MethodHandle carry
        # call-site-specific descriptors in bytecode while api-versions.xml
        # lists the canonical Object[] varargs signature.
        lookup_sig = method_name + descriptor
        if class_name == "java/lang/invoke/MethodHandle" and method_name in (
            "invoke",
            "invokeExact",
        ):
            lookup_sig = f"{method_name}([Ljava/lang/Object;)Ljava/lang/Object;"

        result = self._resolve_member(
            class_name,
            lookup_sig,
            is_field=False,
            is_constructor=method_name in ("<init>", "<clinit>"),
            min_sdk=min_sdk,
        )
        self._method_cache[cache_key] = result
        return result

    def check_field(self, class_name: str, field_name: str, min_sdk: int) -> ApiLookupResult:
        cache_key = (class_name, field_name, min_sdk)
        cached = self._field_cache.get(cache_key)
        if cached is not None:
            return cached
        result = self._resolve_member(
            class_name,
            field_name,
            is_field=True,
            is_constructor=False,
            min_sdk=min_sdk,
        )
        self._field_cache[cache_key] = result
        return result


def is_d8_backported_class(class_name: str) -> bool:
    """Return True if ``class_name`` is rewritten/erased by D8 in ``--classes-dir`` mode."""
    return class_name in D8_BACKPORTED_FULL_CLASSES or class_name in D8_BACKPORTED_CLASS_REFS_ONLY


def is_d8_backported_method(
    owner: str,
    method_name: str,
    descriptor: str,
    api_db: ApiDatabase,
    min_sdk: int,
) -> bool:
    """Return True if ``owner.method_name+descriptor`` is a verified D8 + desugar_jdk_libs:2.1.5 backport."""
    if owner in D8_BACKPORTED_FULL_CLASSES:
        return True
    allowed_names = D8_BACKPORTED_METHOD_NAMES.get(owner)
    if allowed_names is not None and method_name in allowed_names:
        return True
    if (owner, method_name + descriptor) in D8_BACKPORTED_METHOD_SIGNATURES:
        return True
    covariant_returns = BUFFER_COVARIANT_SUBCLASSES.get(owner)
    if covariant_returns is not None:
        close_paren = descriptor.find(")")
        if close_paren != -1:
            params = descriptor[: close_paren + 1]
            ret_type = descriptor[close_paren + 1 :]
            if (method_name, params) in BUFFER_COVARIANT_METHOD_PARAMS and ret_type in covariant_returns:
                base_check = api_db.check_method(
                    "java/nio/Buffer", method_name, params + "Ljava/nio/Buffer;", min_sdk
                )
                if base_check.available:
                    return True
    return False


def find_api_versions(explicit: Optional[str]) -> Path:
    if explicit:
        path = Path(explicit)
        if not path.is_file():
            raise FileNotFoundError(f"api-versions.xml does not exist: {path}")
        return path

    candidates: list[Path] = []
    seen_roots: set[str] = set()
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(variable)
        if not root or root in seen_roots:
            continue
        seen_roots.add(root)
        platforms = Path(root) / "platforms"
        if not platforms.is_dir():
            continue
        for entry in platforms.iterdir():
            if not entry.is_dir() or not entry.name.startswith("android-"):
                continue
            candidate = entry / "data" / "api-versions.xml"
            if candidate.is_file():
                candidates.append(candidate)

    if candidates:
        candidates.sort(key=lambda p: _version_sort_key(p.parent.parent.name), reverse=True)
        return candidates[0]

    raise FileNotFoundError(
        "cannot find Android api-versions.xml; pass --api-versions or set ANDROID_HOME/ANDROID_SDK_ROOT"
    )


def find_dexdump(explicit: Optional[str]) -> str:
    if explicit:
        return explicit

    seen_roots: set[str] = set()
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(variable)
        if not root or root in seen_roots:
            continue
        seen_roots.add(root)
        build_tools = Path(root) / "build-tools"
        if not build_tools.is_dir():
            continue
        filenames = ("dexdump.exe", "dexdump.bat") if os.name == "nt" else ("dexdump",)
        candidates = sorted(
            (
                tool_dir / filename
                for tool_dir in build_tools.iterdir()
                if tool_dir.is_dir()
                for filename in filenames
            ),
            key=lambda p: _version_sort_key(p.parent.name),
            reverse=True,
        )
        for candidate in candidates:
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)

    found = shutil.which("dexdump")
    if found:
        return found
    raise FileNotFoundError(
        "cannot find dexdump; pass --dexdump or set ANDROID_HOME/ANDROID_SDK_ROOT"
    )


def normalize_package_prefix(prefix: str) -> str:
    """Normalize a package prefix to a DEX descriptor prefix like ``Lio/github/nyzeep/``."""
    cleaned = prefix.strip().replace(".", "/")
    if cleaned.startswith("L"):
        cleaned = cleaned[1:]
    if cleaned.endswith(";"):
        cleaned = cleaned[:-1]
    if cleaned and not cleaned.endswith("/"):
        cleaned += "/"
    return "L" + cleaned


def _unwrap_class_name(raw: str) -> Optional[str]:
    """Convert a JVM CONSTANT_Class name (internal or array descriptor) to an internal name."""
    if not raw:
        return None
    if raw.startswith("["):
        stripped = raw.lstrip("[")
        if stripped.startswith("L") and stripped.endswith(";"):
            return stripped[1:-1]
        return None
    return raw


def parse_class_file(data: bytes) -> ClassFileRefs:
    """Parse a JVM ``.class`` binary in pure Python and extract constant-pool references."""
    if len(data) < 10:
        raise ClassFormatError("class file is shorter than 10-byte JVM header")
    magic, _minor, _major, cp_count = struct.unpack_from(">IHHH", data, 0)
    if magic != 0xCAFEBABE:
        raise ClassFormatError(f"invalid JVM class magic: 0x{magic:08x}")

    pos = 10
    cp: dict[int, tuple[object, ...]] = {}
    idx = 1

    def ensure_bytes(needed: int) -> None:
        if pos + needed > len(data):
            raise ClassFormatError(f"truncated constant pool at entry {idx}")

    while idx < cp_count:
        ensure_bytes(1)
        tag = data[pos]
        pos += 1
        if tag == 1:  # CONSTANT_Utf8
            ensure_bytes(2)
            (length,) = struct.unpack_from(">H", data, pos)
            pos += 2
            ensure_bytes(length)
            text = data[pos : pos + length].decode("utf-8", errors="replace")
            pos += length
            cp[idx] = ("utf8", text)
        elif tag in (3, 4):  # CONSTANT_Integer, CONSTANT_Float
            ensure_bytes(4)
            pos += 4
        elif tag in (5, 6):  # CONSTANT_Long, CONSTANT_Double (occupy two CP slots)
            ensure_bytes(8)
            pos += 8
            idx += 1
        elif tag == 7:  # CONSTANT_Class
            ensure_bytes(2)
            (name_idx,) = struct.unpack_from(">H", data, pos)
            pos += 2
            cp[idx] = ("class", name_idx)
        elif tag in (8, 16, 19, 20):  # String, MethodType, Module, Package
            ensure_bytes(2)
            pos += 2
        elif tag in (9, 10, 11):  # Fieldref, Methodref, InterfaceMethodref
            ensure_bytes(4)
            class_idx, nat_idx = struct.unpack_from(">HH", data, pos)
            pos += 4
            kind = "field" if tag == 9 else "method"
            cp[idx] = (kind, class_idx, nat_idx)
        elif tag == 12:  # CONSTANT_NameAndType
            ensure_bytes(4)
            name_idx, desc_idx = struct.unpack_from(">HH", data, pos)
            pos += 4
            cp[idx] = ("nat", name_idx, desc_idx)
        elif tag == 15:  # CONSTANT_MethodHandle
            ensure_bytes(3)
            pos += 3
        elif tag in (17, 18):  # CONSTANT_Dynamic, CONSTANT_InvokeDynamic
            ensure_bytes(4)
            pos += 4
        else:
            raise ClassFormatError(f"unknown constant pool tag {tag} at index {idx}")
        idx += 1

    if pos + 6 > len(data):
        raise ClassFormatError("truncated class header after constant pool")
    _access_flags, this_class_idx, _super_class_idx = struct.unpack_from(">HHH", data, pos)

    def resolve_utf8(cp_index: int) -> str:
        entry = cp.get(cp_index)
        if not entry or entry[0] != "utf8":
            raise ClassFormatError(f"constant pool index {cp_index} is not CONSTANT_Utf8")
        return str(entry[1])

    def resolve_class_raw(cp_index: int) -> str:
        entry = cp.get(cp_index)
        if not entry or entry[0] != "class":
            raise ClassFormatError(f"constant pool index {cp_index} is not CONSTANT_Class")
        return resolve_utf8(int(entry[1]))

    def resolve_nat(cp_index: int) -> tuple[str, str]:
        entry = cp.get(cp_index)
        if not entry or entry[0] != "nat":
            raise ClassFormatError(f"constant pool index {cp_index} is not CONSTANT_NameAndType")
        return resolve_utf8(int(entry[1])), resolve_utf8(int(entry[2]))

    this_class = resolve_class_raw(this_class_idx) if this_class_idx else "<unknown>"
    methods: list[tuple[str, str, str]] = []
    fields: list[tuple[str, str, str]] = []
    classes: list[str] = []

    for entry in cp.values():
        kind = entry[0]
        if kind == "method":
            owner = resolve_class_raw(int(entry[1]))
            name, desc = resolve_nat(int(entry[2]))
            methods.append((owner, name, desc))
        elif kind == "field":
            owner = resolve_class_raw(int(entry[1]))
            name, desc = resolve_nat(int(entry[2]))
            fields.append((owner, name, desc))
        elif kind == "class":
            unwrapped = _unwrap_class_name(resolve_utf8(int(entry[1])))
            if unwrapped:
                classes.append(unwrapped)

    return ClassFileRefs(
        this_class=this_class,
        methods=tuple(methods),
        fields=tuple(fields),
        classes=tuple(classes),
    )


def scan_classes_dir(
    classes_dir: Path, api_db: ApiDatabase, min_sdk: int
) -> tuple[list[Violation], ScanStats]:
    """Scan all JVM ``.class`` files under ``classes_dir`` with D8 backport exemptions."""
    if not classes_dir.is_dir():
        raise FileNotFoundError(f"classes directory does not exist: {classes_dir}")

    violations: dict[tuple[str, str, str, str], Violation] = {}
    classes_scanned = 0
    refs_checked = 0

    for class_path in sorted(classes_dir.rglob("*.class")):
        if not class_path.is_file():
            continue
        refs = parse_class_file(class_path.read_bytes())
        classes_scanned += 1
        caller_class = refs.this_class
        offending_member_targets: set[str] = set()

        for owner, name, desc in refs.methods:
            if not owner.startswith(TARGET_JDK_PREFIXES):
                continue
            refs_checked += 1
            if is_d8_backported_method(owner, name, desc, api_db, min_sdk):
                continue
            lookup = api_db.check_method(owner, name, desc, min_sdk)
            if not lookup.available:
                sig = name + desc
                offending_member_targets.add(owner)
                vkey = (caller_class, "method", owner, sig)
                violations.setdefault(
                    vkey,
                    Violation(
                        source_mode="classes-dir",
                        caller_class=caller_class,
                        caller_method=None,
                        kind="method",
                        target_class=owner,
                        member=sig,
                        since=lookup.since,
                        reason=lookup.reason,
                    ),
                )

        for owner, name, _desc in refs.fields:
            if not owner.startswith(TARGET_JDK_PREFIXES):
                continue
            refs_checked += 1
            lookup = api_db.check_field(owner, name, min_sdk)
            if not lookup.available:
                offending_member_targets.add(owner)
                vkey = (caller_class, "field", owner, name)
                violations.setdefault(
                    vkey,
                    Violation(
                        source_mode="classes-dir",
                        caller_class=caller_class,
                        caller_method=None,
                        kind="field",
                        target_class=owner,
                        member=name,
                        since=lookup.since,
                        reason=lookup.reason,
                    ),
                )

        for target_cls in refs.classes:
            if not target_cls.startswith(TARGET_JDK_PREFIXES):
                continue
            refs_checked += 1
            if target_cls in offending_member_targets or is_d8_backported_class(target_cls):
                continue
            lookup = api_db.check_class(target_cls, min_sdk)
            if not lookup.available:
                vkey = (caller_class, "class", target_cls, "<class>")
                violations.setdefault(
                    vkey,
                    Violation(
                        source_mode="classes-dir",
                        caller_class=caller_class,
                        caller_method=None,
                        kind="class",
                        target_class=target_cls,
                        member="<class>",
                        since=lookup.since,
                        reason=lookup.reason,
                    ),
                )

    ordered = sorted(violations.values(), key=lambda v: v.sort_key())
    return ordered, ScanStats(classes_scanned=classes_scanned, refs_checked=refs_checked)


def _descriptor_to_internal(descriptor: str) -> str:
    if descriptor.startswith("L") and descriptor.endswith(";"):
        return descriptor[1:-1]
    return descriptor


def _extract_outline_method_key(
    caller_class_desc: str, caller_method: Optional[str]
) -> Optional[tuple[str, str, str]]:
    if not caller_method or OUTLINE_MARKER not in caller_class_desc:
        return None
    # Header looks like: "io.github.nyzeep.Foo$$ExternalSyntheticApiModelOutline0.m:(...)R"
    tail = caller_method.rsplit(".", 1)[-1]
    if ":" not in tail:
        return None
    mname, mdesc = tail.split(":", 1)
    return (caller_class_desc, mname, mdesc)


def scan_dexdump_lines(
    lines: Iterable[str],
    api_db: ApiDatabase,
    min_sdk: int,
    package_prefixes: Sequence[str] = DEFAULT_PACKAGE_PREFIXES,
) -> tuple[list[Violation], ScanStats]:
    """Scan streaming ``dexdump -d`` lines with zero D8 exemptions."""
    normalized_prefixes = tuple(normalize_package_prefix(p) for p in package_prefixes)

    cur_class_desc: Optional[str] = None
    cur_method: Optional[str] = None
    in_scope = False
    classes_scanned = 0
    refs_checked = 0

    raw_violations: dict[tuple[str, str, str, str, str], Violation] = {}
    member_targets_per_method: set[tuple[str, str, str]] = set()
    pending_type_violations: dict[tuple[str, str, str], Violation] = {}
    outline_callers: dict[tuple[str, str, str], set[str]] = {}

    for line in lines:
        if "Class descriptor" in line:
            cmatch = DEX_CLASS_RE.match(line)
            if cmatch:
                cur_class_desc = cmatch.group(1)
                cur_method = None
                in_scope = cur_class_desc.startswith(normalized_prefixes) or (
                    OUTLINE_MARKER in cur_class_desc
                )
                if in_scope:
                    classes_scanned += 1
                continue

        if cur_class_desc is None:
            continue

        if "|[" in line and "] " in line:
            hmatch = DEX_METHOD_HEADER_RE.search(line)
            if hmatch:
                cur_method = hmatch.group(1).strip()
                continue

        # Record callers of D8 API-model outline stubs across all classes so
        # violations inside synthetic outline classes point back to their callers.
        if OUTLINE_MARKER in line and "// method@" in line:
            omatch = DEX_OUTLINE_CALL_RE.search(line)
            if omatch:
                okey = (omatch.group(1), omatch.group(2), omatch.group(3))
                outline_callers.setdefault(okey, set()).add(_descriptor_to_internal(cur_class_desc))

        if not in_scope:
            continue

        if "// method@" in line and ("Ljava/" in line or "Ljavax/" in line):
            mmatch = DEX_METHOD_INVOKE_RE.search(line)
            if mmatch:
                owner = mmatch.group(2)[1:-1]
                mname = mmatch.group(3)
                mdesc = mmatch.group(4)
                refs_checked += 1
                lookup = api_db.check_method(owner, mname, mdesc, min_sdk)
                if not lookup.available:
                    caller_internal = _descriptor_to_internal(cur_class_desc)
                    method_label = cur_method or ""
                    sig = mname + mdesc
                    member_targets_per_method.add((caller_internal, method_label, owner))
                    vkey = (caller_internal, method_label, "method", owner, sig)
                    raw_violations.setdefault(
                        vkey,
                        Violation(
                            source_mode="apk",
                            caller_class=caller_internal,
                            caller_method=cur_method,
                            kind="method",
                            target_class=owner,
                            member=sig,
                            since=lookup.since,
                            reason=lookup.reason,
                        ),
                    )
                continue

        if "// field@" in line and ("Ljava/" in line or "Ljavax/" in line):
            fmatch = DEX_FIELD_ACCESS_RE.search(line)
            if fmatch:
                owner = fmatch.group(2)[1:-1]
                fname = fmatch.group(3)
                refs_checked += 1
                lookup = api_db.check_field(owner, fname, min_sdk)
                if not lookup.available:
                    caller_internal = _descriptor_to_internal(cur_class_desc)
                    method_label = cur_method or ""
                    member_targets_per_method.add((caller_internal, method_label, owner))
                    vkey = (caller_internal, method_label, "field", owner, fname)
                    raw_violations.setdefault(
                        vkey,
                        Violation(
                            source_mode="apk",
                            caller_class=caller_internal,
                            caller_method=cur_method,
                            kind="field",
                            target_class=owner,
                            member=fname,
                            since=lookup.since,
                            reason=lookup.reason,
                        ),
                    )
                continue

        if "// type@" in line and ("Ljava/" in line or "Ljavax/" in line):
            tmatch = DEX_TYPE_REF_RE.search(line)
            if tmatch:
                raw_type = tmatch.group(2).lstrip("[")
                target_cls = raw_type[1:-1]
                refs_checked += 1
                lookup = api_db.check_class(target_cls, min_sdk)
                if not lookup.available:
                    caller_internal = _descriptor_to_internal(cur_class_desc)
                    method_label = cur_method or ""
                    tkey = (caller_internal, method_label, target_cls)
                    pending_type_violations.setdefault(
                        tkey,
                        Violation(
                            source_mode="apk",
                            caller_class=caller_internal,
                            caller_method=cur_method,
                            kind="class",
                            target_class=target_cls,
                            member="<class>",
                            since=lookup.since,
                            reason=lookup.reason,
                        ),
                    )

    for tkey, violation in pending_type_violations.items():
        if tkey not in member_targets_per_method:
            caller_internal, method_label, target_cls = tkey
            raw_violations[(caller_internal, method_label, "class", target_cls, "<class>")] = (
                violation
            )

    # Attach resolved outline callers where available.
    enriched: list[Violation] = []
    for violation in raw_violations.values():
        caller_desc = f"L{violation.caller_class};"
        okey = _extract_outline_method_key(caller_desc, violation.caller_method)
        resolved_callers: tuple[str, ...] = ()
        if okey is not None and okey in outline_callers:
            resolved_callers = tuple(sorted(outline_callers[okey]))
        enriched.append(
            Violation(
                source_mode=violation.source_mode,
                caller_class=violation.caller_class,
                caller_method=violation.caller_method,
                kind=violation.kind,
                target_class=violation.target_class,
                member=violation.member,
                since=violation.since,
                reason=violation.reason,
                outline_callers=resolved_callers,
            )
        )

    enriched.sort(key=lambda v: v.sort_key())
    return enriched, ScanStats(classes_scanned=classes_scanned, refs_checked=refs_checked)


def _dex_entry_sort_key(name: str) -> tuple[int, str]:
    digits = re.findall(r"\d+", name)
    return (int(digits[0]) if digits else 1, name)


def scan_apk(
    apk_path: Path,
    api_db: ApiDatabase,
    min_sdk: int,
    dexdump: Optional[str] = None,
    package_prefixes: Sequence[str] = DEFAULT_PACKAGE_PREFIXES,
) -> tuple[list[Violation], ScanStats]:
    """Extract all ``classes*.dex`` from an APK and scan via streaming ``dexdump -d``."""
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK does not exist: {apk_path}")

    dexdump_bin = find_dexdump(dexdump)
    with tempfile.TemporaryDirectory(prefix="api26-compat-dex-") as tmp_raw:
        tmp_dir = Path(tmp_raw)
        dex_paths: list[str] = []
        with zipfile.ZipFile(apk_path, "r") as archive:
            dex_entries = sorted(
                (name for name in archive.namelist() if DEX_ENTRY_RE.fullmatch(name)),
                key=_dex_entry_sort_key,
            )
            if not dex_entries:
                raise RuntimeError(f"APK contains no classes*.dex entries: {apk_path}")
            for entry in dex_entries:
                extracted = tmp_dir / entry
                extracted.write_bytes(archive.read(entry))
                dex_paths.append(str(extracted))

        command = [dexdump_bin, "-d", *dex_paths]
        if os.name == "nt" and command[0].lower().endswith(".bat"):
            command = ["cmd", "/c", *command]

        with tempfile.TemporaryFile(mode="w+", encoding="utf-8", errors="replace") as stderr_file:
            proc = subprocess.Popen(
                command,
                stdout=subprocess.PIPE,
                stderr=stderr_file,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            assert proc.stdout is not None
            try:
                violations, stats = scan_dexdump_lines(
                    proc.stdout,
                    api_db=api_db,
                    min_sdk=min_sdk,
                    package_prefixes=package_prefixes,
                )
            finally:
                proc.stdout.close()
                returncode = proc.wait()
            if returncode != 0:
                stderr_file.seek(0)
                err_text = stderr_file.read().strip()
                raise RuntimeError(
                    f"dexdump failed ({returncode}): {' '.join(command)}\n{err_text}"
                )
    return violations, stats


def format_violation(violation: Violation) -> str:
    since_text = str(violation.since) if violation.since is not None else "absent"
    target_text = (
        violation.target_class
        if violation.kind == "class"
        else f"{violation.target_class}.{violation.member}"
    )
    caller_text = violation.caller_method or violation.caller_class
    extra = ""
    if violation.outline_callers:
        shown = ", ".join(violation.outline_callers[:5])
        if len(violation.outline_callers) > 5:
            shown += f" (+{len(violation.outline_callers) - 5} more)"
        extra = f" outline_callers=[{shown}]"
    return (
        f"VIOLATION [{violation.source_mode}] {violation.kind} {target_text} "
        f"(since={since_text}, reason={violation.reason}) in {caller_text}{extra}"
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Verify Android API 26 (minSdk) JDK compatibility for APK DEX and JVM classes."
    )
    parser.add_argument(
        "--apk",
        type=Path,
        help="APK file to inspect via dexdump across all classes*.dex entries",
    )
    parser.add_argument(
        "--classes-dir",
        type=Path,
        action="append",
        default=[],
        help="Directory of compiled JVM .class files to inspect (repeatable)",
    )
    parser.add_argument(
        "--min-sdk",
        type=int,
        default=DEFAULT_MIN_SDK,
        help=f"Minimum supported Android API level (default: {DEFAULT_MIN_SDK})",
    )
    parser.add_argument(
        "--api-versions",
        help="Explicit path to Android SDK api-versions.xml (default: auto-discover)",
    )
    parser.add_argument(
        "--dexdump",
        help="Explicit path to dexdump binary (default: auto-discover from SDK build-tools)",
    )
    parser.add_argument(
        "--package-prefix",
        action="append",
        dest="package_prefixes",
        help=(
            "Package prefix to scan in --apk mode (repeatable; default: "
            f"{DEFAULT_PACKAGE_PREFIXES[0]}). D8 {OUTLINE_MARKER}* classes are always scanned."
        ),
    )
    parser.add_argument(
        "--json",
        type=Path,
        help="Optional path to write a machine-readable JSON report",
    )
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.apk is None and not args.classes_dir:
        parser.error("at least one of --apk or --classes-dir is required")

    package_prefixes = (
        tuple(args.package_prefixes) if args.package_prefixes else DEFAULT_PACKAGE_PREFIXES
    )

    try:
        api_versions_path = find_api_versions(args.api_versions)
        api_db = ApiDatabase.from_xml(api_versions_path)

        all_violations: list[Violation] = []
        total_classes = 0
        total_refs = 0

        if args.apk is not None:
            apk_violations, apk_stats = scan_apk(
                args.apk,
                api_db=api_db,
                min_sdk=args.min_sdk,
                dexdump=args.dexdump,
                package_prefixes=package_prefixes,
            )
            all_violations.extend(apk_violations)
            total_classes += apk_stats.classes_scanned
            total_refs += apk_stats.refs_checked

        for classes_dir in args.classes_dir:
            dir_violations, dir_stats = scan_classes_dir(
                classes_dir, api_db=api_db, min_sdk=args.min_sdk
            )
            all_violations.extend(dir_violations)
            total_classes += dir_stats.classes_scanned
            total_refs += dir_stats.refs_checked
    except (OSError, RuntimeError, ValueError, ET.ParseError, zipfile.BadZipFile) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    all_violations.sort(key=lambda v: v.sort_key())
    unique_apis = sorted({(v.kind, v.target_class, v.member) for v in all_violations})

    if args.json is not None:
        payload = {
            "result": "FAIL" if all_violations else "PASS",
            "minSdk": args.min_sdk,
            "classesScanned": total_classes,
            "refsChecked": total_refs,
            "violationCount": len(all_violations),
            "uniqueApiCount": len(unique_apis),
            "violations": [v.to_dict() for v in all_violations],
        }
        args.json.write_text(
            json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
        )

    if all_violations:
        for violation in all_violations:
            print(format_violation(violation))
        print(
            f"API26_COMPAT_FAIL (min_sdk={args.min_sdk}, classes_scanned={total_classes}, "
            f"refs_checked={total_refs}, violations={len(all_violations)}, "
            f"unique_apis={len(unique_apis)})"
        )
        return 1

    print(
        f"API26_COMPAT_OK (min_sdk={args.min_sdk}, classes_scanned={total_classes}, "
        f"refs_checked={total_refs}, violations=0)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
