#!/usr/bin/env python3
"""Unit tests for the Android API 26 compatibility verifier (no SDK required)."""

from __future__ import annotations

import importlib.util
import io
import json
import os
import struct
import sys
import tempfile
import unittest
import zipfile
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

MODULE_PATH = Path(__file__).with_name("check_api26_compat.py")
SPEC = importlib.util.spec_from_file_location("check_api26_compat", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
compat = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = compat
SPEC.loader.exec_module(compat)

SYNTHETIC_API_VERSIONS_XML = """<?xml version="1.0" encoding="utf-8"?>
<api version="3">
  <class name="java/lang/Object" since="1">
    <method name="&lt;init&gt;()V"/>
    <method name="toString()Ljava/lang/String;"/>
    <method name="equals(Ljava/lang/Object;)Z"/>
    <method name="hashCode()I"/>
  </class>
  <class name="java/lang/Appendable" since="1">
    <extends name="java/lang/Object"/>
    <method name="append(C)Ljava/lang/Appendable;"/>
  </class>
  <class name="java/lang/CharSequence" since="1">
    <extends name="java/lang/Object"/>
    <method name="length()I"/>
    <method name="charAt(I)C"/>
    <method name="isEmpty()Z" since="35"/>
  </class>
  <class name="java/lang/Comparable" since="1">
    <extends name="java/lang/Object"/>
    <method name="compareTo(Ljava/lang/Object;)I"/>
  </class>
  <class name="java/lang/StringBuilder" since="1">
    <extends name="java/lang/Object"/>
    <implements name="java/lang/Appendable"/>
    <implements name="java/lang/CharSequence"/>
    <implements name="java/lang/Comparable" since="34"/>
    <method name="&lt;init&gt;()V"/>
    <method name="append(Ljava/lang/String;)Ljava/lang/StringBuilder;"/>
    <method name="compareTo(Ljava/lang/StringBuilder;)I" since="34"/>
  </class>
  <class name="java/lang/StringBuffer" since="1">
    <extends name="java/lang/Object"/>
    <implements name="java/lang/Appendable"/>
    <implements name="java/lang/CharSequence"/>
    <implements name="java/lang/Comparable" since="34"/>
    <method name="&lt;init&gt;()V"/>
  </class>
  <class name="java/lang/String" since="1">
    <extends name="java/lang/Object"/>
    <implements name="java/lang/CharSequence"/>
    <method name="&lt;init&gt;(Ljava/lang/String;)V"/>
    <method name="isBlank()Z" since="33"/>
    <method name="strip()Ljava/lang/String;" since="33"/>
    <method name="stripLeading()Ljava/lang/String;" since="33"/>
    <method name="stripTrailing()Ljava/lang/String;" since="33"/>
    <method name="repeat(I)Ljava/lang/String;" since="33"/>
    <method name="formatted([Ljava/lang/Object;)Ljava/lang/String;" since="34"/>
  </class>
  <class name="java/lang/Process" since="1">
    <extends name="java/lang/Object"/>
    <method name="exitValue()I"/>
    <method name="isAlive()Z" since="26"/>
  </class>
  <class name="java/lang/ProcessBuilder$Redirect" since="26">
    <extends name="java/lang/Object"/>
    <field name="INHERIT"/>
    <field name="PIPE"/>
  </class>
  <class name="java/lang/Record" since="34">
    <extends name="java/lang/Object"/>
    <method name="&lt;init&gt;()V"/>
  </class>
  <class name="java/lang/runtime/ObjectMethods" since="34">
    <extends name="java/lang/Object"/>
    <method name="bootstrap(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/TypeDescriptor;Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;"/>
  </class>
  <class name="java/lang/Thread" since="1">
    <extends name="java/lang/Object"/>
    <method name="stop(Ljava/lang/Throwable;)V" deprecated="15" removed="36"/>
  </class>
  <class name="java/net/URL" since="1">
    <extends name="java/lang/Object"/>
    <method name="set(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)V" removed="26"/>
  </class>
  <class name="java/io/InputStream" since="1">
    <extends name="java/lang/Object"/>
    <method name="read()I"/>
    <method name="readAllBytes()[B" since="33"/>
    <method name="readNBytes([BII)I" since="33"/>
    <method name="transferTo(Ljava/io/OutputStream;)J" since="33"/>
  </class>
  <class name="java/io/FilterInputStream" since="1">
    <extends name="java/io/InputStream"/>
  </class>
  <class name="java/io/DataInputStream" since="1">
    <extends name="java/io/FilterInputStream"/>
  </class>
  <class name="java/io/ByteArrayOutputStream" since="1">
    <extends name="java/lang/Object"/>
    <method name="toString(Ljava/lang/String;)Ljava/lang/String;"/>
    <method name="toString(Ljava/nio/charset/Charset;)Ljava/lang/String;" since="33"/>
  </class>
  <class name="java/nio/Buffer" since="1">
    <extends name="java/lang/Object"/>
    <method name="flip()Ljava/nio/Buffer;"/>
    <method name="limit(I)Ljava/nio/Buffer;"/>
    <method name="position(I)Ljava/nio/Buffer;"/>
    <method name="clear()Ljava/nio/Buffer;"/>
  </class>
  <class name="java/nio/ByteBuffer" since="1">
    <extends name="java/nio/Buffer"/>
    <method name="allocate(I)Ljava/nio/ByteBuffer;"/>
    <method name="slice(II)Ljava/nio/ByteBuffer;" since="34"/>
  </class>
  <class name="java/nio/file/Path" since="26">
    <extends name="java/lang/Object"/>
    <method name="resolve(Ljava/lang/String;)Ljava/nio/file/Path;"/>
    <method name="of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;" since="34"/>
  </class>
  <class name="java/nio/file/Paths" since="26">
    <extends name="java/lang/Object"/>
    <method name="get(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;"/>
  </class>
  <class name="java/nio/file/Files" since="26">
    <extends name="java/lang/Object"/>
    <method name="readAllBytes(Ljava/nio/file/Path;)[B"/>
  </class>
  <class name="java/util/HexFormat" since="34">
    <extends name="java/lang/Object"/>
    <method name="of()Ljava/util/HexFormat;"/>
    <method name="formatHex([B)Ljava/lang/String;"/>
  </class>
  <class name="java/util/List" since="1">
    <extends name="java/lang/Object"/>
    <method name="of()Ljava/util/List;" since="30"/>
    <method name="of(Ljava/lang/Object;)Ljava/util/List;" since="30"/>
    <method name="copyOf(Ljava/util/Collection;)Ljava/util/List;" since="31"/>
  </class>
  <class name="java/util/Set" since="1">
    <extends name="java/lang/Object"/>
    <method name="of(Ljava/lang/Object;)Ljava/util/Set;" since="30"/>
    <method name="copyOf(Ljava/util/Collection;)Ljava/util/Set;" since="31"/>
  </class>
  <class name="java/util/Map" since="1">
    <extends name="java/lang/Object"/>
    <method name="of(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/Map;" since="30"/>
    <method name="copyOf(Ljava/util/Map;)Ljava/util/Map;" since="31"/>
    <method name="entry(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/Map$Entry;" since="30"/>
  </class>
  <class name="java/util/Optional" since="24">
    <extends name="java/lang/Object"/>
    <method name="isEmpty()Z" since="33"/>
    <method name="orElseThrow()Ljava/lang/Object;" since="33"/>
  </class>
  <class name="java/util/Objects" since="19">
    <extends name="java/lang/Object"/>
    <method name="requireNonNullElse(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" since="30"/>
    <method name="requireNonNullElseGet(Ljava/lang/Object;Ljava/util/function/Supplier;)Ljava/lang/Object;" since="30"/>
    <method name="checkFromIndexSize(III)I" since="30"/>
    <method name="checkIndex(II)I" since="30"/>
  </class>
  <class name="java/util/stream/Stream" since="24">
    <extends name="java/lang/Object"/>
    <method name="toList()Ljava/util/List;" since="34"/>
  </class>
  <class name="java/lang/invoke/MethodHandle" since="26">
    <extends name="java/lang/Object"/>
    <method name="invoke([Ljava/lang/Object;)Ljava/lang/Object;"/>
    <method name="invokeExact([Ljava/lang/Object;)Ljava/lang/Object;"/>
  </class>
  <class name="java/lang/invoke/MethodHandles$Lookup" since="26">
    <extends name="java/lang/Object"/>
    <method name="findVarHandle(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;" since="33"/>
  </class>
  <class name="java/lang/invoke/VarHandle" since="33">
    <extends name="java/lang/Object"/>
    <method name="acquireFence()V"/>
  </class>
</api>
"""


def build_synthetic_class(
    this_class: str,
    *,
    super_class: str = "java/lang/Object",
    method_refs: list[tuple[str, str, str]] | None = None,
    interface_method_refs: list[tuple[str, str, str]] | None = None,
    field_refs: list[tuple[str, str, str]] | None = None,
    extra_classes: list[str] | None = None,
    include_wide_constants: bool = False,
) -> bytes:
    """Build a minimal valid JVM .class binary with the requested constant-pool refs."""
    entries: list[bytes] = []
    utf8_cache: dict[str, int] = {}
    class_cache: dict[str, int] = {}
    nat_cache: dict[tuple[str, str], int] = {}

    # Constant pool indices are 1-based; Long/Double consume two slots.
    next_idx = 1

    def add_entry(raw: bytes, slots: int = 1) -> int:
        nonlocal next_idx
        assigned = next_idx
        entries.append(raw)
        next_idx += slots
        return assigned

    def add_utf8(text: str) -> int:
        if text in utf8_cache:
            return utf8_cache[text]
        encoded = text.encode("utf-8")
        idx = add_entry(struct.pack(">BH", 1, len(encoded)) + encoded)
        utf8_cache[text] = idx
        return idx

    def add_class(name: str) -> int:
        if name in class_cache:
            return class_cache[name]
        name_idx = add_utf8(name)
        idx = add_entry(struct.pack(">BH", 7, name_idx))
        class_cache[name] = idx
        return idx

    def add_nat(name: str, desc: str) -> int:
        key = (name, desc)
        if key in nat_cache:
            return nat_cache[key]
        ni = add_utf8(name)
        di = add_utf8(desc)
        idx = add_entry(struct.pack(">BHH", 12, ni, di))
        nat_cache[key] = idx
        return idx

    this_idx = add_class(this_class)
    super_idx = add_class(super_class)

    if include_wide_constants:
        # Exercise 2-slot CONSTANT_Long (5), CONSTANT_Double (6), and CONSTANT_InvokeDynamic (18).
        add_entry(struct.pack(">BQ", 5, (1 << 40) + 42), slots=2)
        add_entry(struct.pack(">Bd", 6, 3.14159), slots=2)
        indy_nat = add_nat("makeConcatWithConstants", "(Ljava/lang/String;)Ljava/lang/String;")
        add_entry(struct.pack(">BHH", 18, 0, indy_nat))

    for owner, name, desc in method_refs or []:
        ci = add_class(owner)
        ni = add_nat(name, desc)
        add_entry(struct.pack(">BHH", 10, ci, ni))

    for owner, name, desc in interface_method_refs or []:
        ci = add_class(owner)
        ni = add_nat(name, desc)
        add_entry(struct.pack(">BHH", 11, ci, ni))

    for owner, name, desc in field_refs or []:
        ci = add_class(owner)
        ni = add_nat(name, desc)
        add_entry(struct.pack(">BHH", 9, ci, ni))

    for extra_cls in extra_classes or []:
        add_class(extra_cls)

    header = struct.pack(">IHHH", 0xCAFEBABE, 0, 61, next_idx)
    body = b"".join(entries)
    tail = struct.pack(">HHHHHHH", 0x0021, this_idx, super_idx, 0, 0, 0, 0)
    return header + body + tail


class ApiVersionsDatabaseTests(unittest.TestCase):
    def setUp(self) -> None:
        self.db = compat.ApiDatabase.from_xml_text(SYNTHETIC_API_VERSIONS_XML)

    def test_direct_method_checks(self) -> None:
        ok = self.db.check_method(
            "java/nio/file/Paths", "get", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", 26
        )
        self.assertTrue(ok.available)
        self.assertEqual(26, ok.since)

        bad_since = self.db.check_method(
            "java/nio/file/Path", "of", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", 26
        )
        self.assertFalse(bad_since.available)
        self.assertEqual(34, bad_since.since)

        missing = self.db.check_method(
            "java/nio/file/Files", "readString", "(Ljava/nio/file/Path;)Ljava/lang/String;", 26
        )
        self.assertFalse(missing.available)
        self.assertIsNone(missing.since)
        self.assertEqual("method_absent_from_api_versions", missing.reason)

    def test_field_checks(self) -> None:
        ok = self.db.check_field("java/lang/ProcessBuilder$Redirect", "INHERIT", 26)
        self.assertTrue(ok.available)
        self.assertEqual(26, ok.since)

        missing = self.db.check_field("java/lang/ProcessBuilder$Redirect", "DISCARD", 26)
        self.assertFalse(missing.available)
        self.assertIsNone(missing.since)
        self.assertEqual("field_absent_from_api_versions", missing.reason)

    def test_multi_level_inheritance_resolution(self) -> None:
        ok = self.db.check_method("java/io/DataInputStream", "read", "()I", 26)
        self.assertTrue(ok.available)
        self.assertEqual(1, ok.since)

        bad = self.db.check_method("java/io/DataInputStream", "readAllBytes", "()[B", 26)
        self.assertFalse(bad.available)
        self.assertEqual(33, bad.since)

    def test_abstract_string_builder_methods_and_edge_since(self) -> None:
        for sb in ("java/lang/StringBuilder", "java/lang/StringBuffer"):
            for name, desc in (
                ("setLength", "(I)V"),
                ("substring", "(I)Ljava/lang/String;"),
                ("substring", "(II)Ljava/lang/String;"),
                ("indexOf", "(Ljava/lang/String;)I"),
                ("codePointAt", "(I)I"),
                ("codePointCount", "(II)I"),
                ("offsetByCodePoints", "(II)I"),
                ("length", "()I"),
                ("toString", "()Ljava/lang/String;"),
            ):
                with self.subTest(cls=sb, method=name + desc):
                    res = self.db.check_method(sb, name, desc, 26)
                    self.assertTrue(res.available, res)

        # Comparable was added to StringBuilder only in API 34.
        cmp_obj = self.db.check_method("java/lang/StringBuilder", "compareTo", "(Ljava/lang/Object;)I", 26)
        self.assertFalse(cmp_obj.available)
        self.assertEqual(34, cmp_obj.since)

        # CharSequence.isEmpty was added in API 35.
        is_empty = self.db.check_method("java/lang/StringBuilder", "isEmpty", "()Z", 26)
        self.assertFalse(is_empty.available)
        self.assertEqual(35, is_empty.since)

    def test_constructors_are_not_inherited(self) -> None:
        # DataInputStream does not declare <init>()V in XML; it must not inherit Object.<init>()V.
        res = self.db.check_method("java/io/DataInputStream", "<init>", "()V", 26)
        self.assertFalse(res.available)
        self.assertEqual("method_absent_from_api_versions", res.reason)

    def test_removed_methods_respect_min_sdk(self) -> None:
        removed_26 = self.db.check_method(
            "java/net/URL",
            "set",
            "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)V",
            26,
        )
        self.assertFalse(removed_26.available)
        self.assertIn("removed_at_api_26", removed_26.reason)

        removed_36 = self.db.check_method("java/lang/Thread", "stop", "(Ljava/lang/Throwable;)V", 26)
        self.assertTrue(removed_36.available)

    def test_signature_polymorphic_method_handle(self) -> None:
        ok_26 = self.db.check_method("java/lang/invoke/MethodHandle", "invokeExact", "(II)V", 26)
        self.assertTrue(ok_26.available)
        bad_24 = self.db.check_method("java/lang/invoke/MethodHandle", "invokeExact", "(II)V", 24)
        self.assertFalse(bad_24.available)
        self.assertEqual(26, bad_24.since)


class ClassFileParserAndScannerTests(unittest.TestCase):
    def setUp(self) -> None:
        self.db = compat.ApiDatabase.from_xml_text(SYNTHETIC_API_VERSIONS_XML)

    def test_synthetic_class_path_of_fails_and_paths_get_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            bad_dir = Path(tmp) / "bad"
            good_dir = Path(tmp) / "good"
            bad_dir.mkdir()
            good_dir.mkdir()

            bad_bytes = build_synthetic_class(
                "io/github/nyzeep/runtime/BadPathUser",
                interface_method_refs=[
                    (
                        "java/nio/file/Path",
                        "of",
                        "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                    )
                ],
                include_wide_constants=True,
            )
            good_bytes = build_synthetic_class(
                "io/github/nyzeep/runtime/GoodPathUser",
                method_refs=[
                    (
                        "java/nio/file/Paths",
                        "get",
                        "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                    )
                ],
                include_wide_constants=True,
            )
            (bad_dir / "BadPathUser.class").write_bytes(bad_bytes)
            (good_dir / "GoodPathUser.class").write_bytes(good_bytes)

            bad_violations, bad_stats = compat.scan_classes_dir(bad_dir, self.db, 26)
            self.assertEqual(1, bad_stats.classes_scanned)
            self.assertEqual(1, len(bad_violations))
            self.assertEqual("java/nio/file/Path", bad_violations[0].target_class)
            self.assertEqual(
                "of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                bad_violations[0].member,
            )
            self.assertEqual(34, bad_violations[0].since)

            good_violations, good_stats = compat.scan_classes_dir(good_dir, self.db, 26)
            self.assertEqual(1, good_stats.classes_scanned)
            self.assertEqual([], good_violations)

    def test_classes_dir_allows_verified_d8_backports_and_rejects_unbacked_apis(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            d8_ok_dir = Path(tmp) / "d8_ok"
            d8_ok_dir.mkdir()
            ok_bytes = build_synthetic_class(
                "io/github/nyzeep/runtime/BackportedRecord",
                super_class="java/lang/Record",
                method_refs=[
                    ("java/lang/Record", "<init>", "()V"),
                    ("java/lang/String", "isBlank", "()Z"),
                    ("java/lang/String", "strip", "()Ljava/lang/String;"),
                    ("java/lang/String", "stripLeading", "()Ljava/lang/String;"),
                    ("java/lang/String", "stripTrailing", "()Ljava/lang/String;"),
                    ("java/lang/String", "repeat", "(I)Ljava/lang/String;"),
                    ("java/util/Optional", "isEmpty", "()Z"),
                    ("java/util/Optional", "orElseThrow", "()Ljava/lang/Object;"),
                    ("java/util/Objects", "checkFromIndexSize", "(III)I"),
                    ("java/util/Objects", "checkIndex", "(II)I"),
                    (
                        "java/util/Objects",
                        "requireNonNullElse",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
                    ),
                    ("java/nio/ByteBuffer", "flip", "()Ljava/nio/ByteBuffer;"),
                    ("java/nio/ByteBuffer", "limit", "(I)Ljava/nio/ByteBuffer;"),
                    ("java/nio/ByteBuffer", "position", "(I)Ljava/nio/ByteBuffer;"),
                    (
                        "java/lang/invoke/StringConcatFactory",
                        "makeConcatWithConstants",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
                    ),
                    (
                        "java/lang/runtime/ObjectMethods",
                        "bootstrap",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/TypeDescriptor;Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/invoke/MethodHandle;)Ljava/lang/Object;",
                    ),
                    (
                        "java/lang/invoke/LambdaMetafactory",
                        "metafactory",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                    ),
                ],
                interface_method_refs=[
                    ("java/util/List", "of", "(Ljava/lang/Object;)Ljava/util/List;"),
                    ("java/util/List", "copyOf", "(Ljava/util/Collection;)Ljava/util/List;"),
                    ("java/util/Set", "of", "(Ljava/lang/Object;)Ljava/util/Set;"),
                    ("java/util/Map", "of", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/Map;"),
                    ("java/util/Map", "entry", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/util/Map$Entry;"),
                    ("java/util/stream/Stream", "toList", "()Ljava/util/List;"),
                ],
                extra_classes=["java/lang/invoke/MethodHandles$Lookup"],
            )
            (d8_ok_dir / "BackportedRecord.class").write_bytes(ok_bytes)
            ok_violations, _ = compat.scan_classes_dir(d8_ok_dir, self.db, 26)
            self.assertEqual([], ok_violations)

            # Non-backported APIs on the very same classes MUST still fail.
            bad_dir = Path(tmp) / "d8_bad"
            bad_dir.mkdir()
            bad_bytes = build_synthetic_class(
                "io/github/nyzeep/runtime/UnbackportedApis",
                method_refs=[
                    ("java/lang/String", "formatted", "([Ljava/lang/Object;)Ljava/lang/String;"),
                    ("java/nio/ByteBuffer", "slice", "(II)Ljava/nio/ByteBuffer;"),
                    (
                        "java/lang/invoke/MethodHandles$Lookup",
                        "findVarHandle",
                        "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;",
                    ),
                ],
                field_refs=[
                    (
                        "java/lang/ProcessBuilder$Redirect",
                        "DISCARD",
                        "Ljava/lang/ProcessBuilder$Redirect;",
                    )
                ],
                extra_classes=["[Ljava/util/HexFormat;"],
            )
            (bad_dir / "UnbackportedApis.class").write_bytes(bad_bytes)
            bad_violations, _ = compat.scan_classes_dir(bad_dir, self.db, 26)
            found = {(v.kind, v.target_class, v.member) for v in bad_violations}
            self.assertEqual(
                {
                    ("method", "java/lang/String", "formatted([Ljava/lang/Object;)Ljava/lang/String;"),
                    ("method", "java/nio/ByteBuffer", "slice(II)Ljava/nio/ByteBuffer;"),
                    (
                        "method",
                        "java/lang/invoke/MethodHandles$Lookup",
                        "findVarHandle(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/invoke/VarHandle;",
                    ),
                    ("field", "java/lang/ProcessBuilder$Redirect", "DISCARD"),
                    ("class", "java/util/HexFormat", "<class>"),
                },
                found,
            )

    def test_corrupt_class_file_raises_class_format_error(self) -> None:
        with self.assertRaises(compat.ClassFormatError):
            compat.parse_class_file(b"NOT_A_CLASS_FILE")


class DexdumpScannerTests(unittest.TestCase):
    def setUp(self) -> None:
        self.db = compat.ApiDatabase.from_xml_text(SYNTHETIC_API_VERSIONS_XML)

    def test_outline_referencing_path_of_fails_and_resolves_caller(self) -> None:
        dexdump_text = """
  Class descriptor  : 'Lio/github/nyzeep/orchestella/HostUiFacts$$ExternalSyntheticApiModelOutline0;'
  Direct methods    -
    #0              : (in Lio/github/nyzeep/orchestella/HostUiFacts$$ExternalSyntheticApiModelOutline0;)
      name          : 'm'
      type          : '(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;'
175cc0:                                        |[175cc0] io.github.nyzeep.orchestella.HostUiFacts$$ExternalSyntheticApiModelOutline0.m:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;
175cc0: 7120 6286 1000                         |0000: invoke-static {v0, v1}, Ljava/nio/file/Path;.of:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@8662

  Class descriptor  : 'Lio/github/nyzeep/orchestella/runtime/InstanceMetadataCodec;'
  Direct methods    -
210000:                                        |[210000] io.github.nyzeep.orchestella.runtime.InstanceMetadataCodec.decode:(Ljava/lang/String;)Ljava/nio/file/Path;
210010: 7120 1111 1000                         |0000: invoke-static {v0, v1}, Lio/github/nyzeep/orchestella/HostUiFacts$$ExternalSyntheticApiModelOutline0;.m:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@1111
"""
        violations, stats = compat.scan_dexdump_lines(dexdump_text.splitlines(), self.db, 26)
        self.assertEqual(2, stats.classes_scanned)
        self.assertEqual(1, len(violations))
        v = violations[0]
        self.assertEqual("apk", v.source_mode)
        self.assertEqual("method", v.kind)
        self.assertEqual("java/nio/file/Path", v.target_class)
        self.assertEqual("of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;", v.member)
        self.assertEqual(34, v.since)
        self.assertEqual(("io/github/nyzeep/orchestella/runtime/InstanceMetadataCodec",), v.outline_callers)

    def test_third_party_outline_referencing_path_of_also_fails(self) -> None:
        dexdump_text = """
  Class descriptor  : 'Landroidx/core/os/Helper$$ExternalSyntheticApiModelOutline0;'
180000:                                        |[180000] androidx.core.os.Helper$$ExternalSyntheticApiModelOutline0.m:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;
180010: 7120 6286 1000                         |0000: invoke-static {v0, v1}, Ljava/nio/file/Path;.of:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@8662
"""
        violations, _ = compat.scan_dexdump_lines(dexdump_text.splitlines(), self.db, 26)
        self.assertEqual(1, len(violations))
        self.assertEqual("java/nio/file/Path", violations[0].target_class)

    def test_paths_get_in_nyzeep_passes(self) -> None:
        dexdump_text = """
  Class descriptor  : 'Lio/github/nyzeep/orchestella/runtime/SafePath;'
200000:                                        |[200000] io.github.nyzeep.orchestella.runtime.SafePath.resolve:(Ljava/lang/String;)Ljava/nio/file/Path;
200010: 7120 0010 1000                         |0000: invoke-static {v0, v1}, Ljava/nio/file/Paths;.get:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@0010
200016: 6e10 0011 0000                         |0003: invoke-virtual {v2}, Ljava/lang/StringBuilder;.setLength:(I)V // method@0011
"""
        violations, stats = compat.scan_dexdump_lines(dexdump_text.splitlines(), self.db, 26)
        self.assertEqual(1, stats.classes_scanned)
        self.assertEqual(2, stats.refs_checked)
        self.assertEqual([], violations)

    def test_dex_mode_catches_fields_types_and_does_not_exempt_undesugared_apis(self) -> None:
        dexdump_text = """
  Class descriptor  : 'Lio/github/nyzeep/orchestella/runtime/StrictDexCheck;'
300000:                                        |[300000] io.github.nyzeep.orchestella.runtime.StrictDexCheck.run:()V
300010: 6202 9045                              |0000: sget-object v2, Ljava/lang/ProcessBuilder$Redirect;.DISCARD:Ljava/lang/ProcessBuilder$Redirect; // field@4590
300014: 1c00 1234                              |0002: const-class v0, Ljava/util/HexFormat; // type@1234
300018: 7100 5678 0000                         |0004: invoke-static {}, Ljava/util/List;.of:()Ljava/util/List; // method@5678

  Class descriptor  : 'Lcom/thirdparty/IgnoredRegularClass;'
400000:                                        |[400000] com.thirdparty.IgnoredRegularClass.run:()V
400010: 7120 6286 1000                         |0000: invoke-static {v0, v1}, Ljava/nio/file/Path;.of:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@8662
"""
        violations, _ = compat.scan_dexdump_lines(dexdump_text.splitlines(), self.db, 26)
        found = {(v.kind, v.target_class, v.member) for v in violations}
        self.assertEqual(
            {
                ("field", "java/lang/ProcessBuilder$Redirect", "DISCARD"),
                ("class", "java/util/HexFormat", "<class>"),
                ("method", "java/util/List", "of()Ljava/util/List;"),
            },
            found,
        )

    def test_scan_apk_extracts_all_multidex_entries(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "synthetic.apk"
            with zipfile.ZipFile(apk, "w") as zf:
                zf.writestr("classes.dex", b"dex-1")
                zf.writestr("classes2.dex", b"dex-2")
                zf.writestr("assets/ignored.dex", b"not-root-dex")

            captured_cmd: list[str] = []

            class FakePopen:
                def __init__(self, cmd, **kwargs):
                    captured_cmd.extend(cmd)
                    self.stdout = io.StringIO(
                        "  Class descriptor  : 'Lio/github/nyzeep/orchestella/Ok;'\n"
                        "000000: |[000000] io.github.nyzeep.orchestella.Ok.f:()Ljava/nio/file/Path;\n"
                        "000010: 7120 0001 1000 |0000: invoke-static {v0, v1}, Ljava/nio/file/Paths;.get:(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path; // method@0001\n"
                    )

                def wait(self) -> int:
                    return 0

            with mock.patch.object(compat.subprocess, "Popen", side_effect=FakePopen):
                violations, stats = compat.scan_apk(apk, self.db, 26, dexdump="dexdump-mock")

            self.assertEqual([], violations)
            self.assertEqual(1, stats.classes_scanned)
            dex_basenames = [Path(arg).name for arg in captured_cmd[2:]]
            self.assertEqual(["classes.dex", "classes2.dex"], dex_basenames)


class DiscoveryAndCliTests(unittest.TestCase):
    def test_find_api_versions_selects_highest_platform(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            p34 = sdk / "platforms" / "android-34" / "data" / "api-versions.xml"
            p36 = sdk / "platforms" / "android-36" / "data" / "api-versions.xml"
            p34.parent.mkdir(parents=True)
            p36.parent.mkdir(parents=True)
            p34.write_text("<api/>", encoding="utf-8")
            p36.write_text("<api/>", encoding="utf-8")
            with mock.patch.dict(os.environ, {"ANDROID_HOME": str(sdk), "ANDROID_SDK_ROOT": ""}, clear=False):
                found = compat.find_api_versions(None)
            self.assertEqual(p36, found)

    def test_find_dexdump_selects_highest_build_tools(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            exe_name = "dexdump.exe" if os.name == "nt" else "dexdump"
            b35 = sdk / "build-tools" / "35.0.0" / exe_name
            b36 = sdk / "build-tools" / "36.1.0" / exe_name
            b35.parent.mkdir(parents=True)
            b36.parent.mkdir(parents=True)
            b35.write_bytes(b"fake")
            b36.write_bytes(b"fake")
            b35.chmod(0o755)
            b36.chmod(0o755)
            with mock.patch.dict(os.environ, {"ANDROID_HOME": "", "ANDROID_SDK_ROOT": str(sdk)}, clear=False):
                found = compat.find_dexdump(None)
            self.assertEqual(str(b36), found)

    def test_cli_exit_codes_and_json_report(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            xml_path = root / "api-versions.xml"
            xml_path.write_text(SYNTHETIC_API_VERSIONS_XML, encoding="utf-8")
            good_dir = root / "good"
            bad_dir = root / "bad"
            good_dir.mkdir()
            bad_dir.mkdir()
            (good_dir / "Good.class").write_bytes(
                build_synthetic_class(
                    "io/github/nyzeep/Good",
                    method_refs=[
                        (
                            "java/nio/file/Paths",
                            "get",
                            "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                        )
                    ],
                )
            )
            (bad_dir / "Bad.class").write_bytes(
                build_synthetic_class(
                    "io/github/nyzeep/Bad",
                    interface_method_refs=[
                        (
                            "java/nio/file/Path",
                            "of",
                            "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                        )
                    ],
                )
            )

            ok_out = io.StringIO()
            ok_json = root / "ok.json"
            with redirect_stdout(ok_out):
                rc_ok = compat.main(
                    [
                        "--api-versions",
                        str(xml_path),
                        "--classes-dir",
                        str(good_dir),
                        "--json",
                        str(ok_json),
                    ]
                )
            self.assertEqual(0, rc_ok)
            self.assertIn("API26_COMPAT_OK", ok_out.getvalue())
            self.assertEqual("PASS", json.loads(ok_json.read_text(encoding="utf-8"))["result"])

            fail_out = io.StringIO()
            fail_json = root / "fail.json"
            with redirect_stdout(fail_out):
                rc_fail = compat.main(
                    [
                        "--api-versions",
                        str(xml_path),
                        "--classes-dir",
                        str(bad_dir),
                        "--json",
                        str(fail_json),
                    ]
                )
            self.assertEqual(1, rc_fail)
            self.assertIn("java/nio/file/Path.of", fail_out.getvalue())
            self.assertIn("API26_COMPAT_FAIL", fail_out.getvalue())
            fail_payload = json.loads(fail_json.read_text(encoding="utf-8"))
            self.assertEqual("FAIL", fail_payload["result"])
            self.assertEqual(1, fail_payload["violationCount"])

            err_out = io.StringIO()
            with redirect_stderr(err_out):
                rc_err = compat.main(
                    [
                        "--api-versions",
                        str(xml_path),
                        "--classes-dir",
                        str(root / "does-not-exist"),
                    ]
                )
            self.assertEqual(2, rc_err)
            self.assertIn("ERROR:", err_out.getvalue())


if __name__ == "__main__":
    unittest.main()
