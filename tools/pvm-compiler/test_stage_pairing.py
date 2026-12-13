"""No packaged binaries or pairing markers are checked into these tests."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path

import assemble_payload_libs as compiler
import stage_pairing
from test_pvm_compiler_manifest import write_so


class PairingTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.staging = Path(root.name) / "compiler"
        self.libs = self.staging / "arm64-v8a"
        self.payload = Path(root.name) / "payload"
        self.output = Path(root.name) / "generated"
        self.asset = self.output / "accel_token"
        self.llvm = write_so(self.libs, "libLLVM.so", b"llvm", "libc.so")
        write_so(self.libs, "libclang-cpp.so", b"clang", "libLLVM.so")
        self.entry = write_so(self.payload / "arm64-v8a", compiler.DEFAULT_PAYLOAD_BINARY,
                              b"payload", "libclang-cpp.so")
        self.pin()

    def pin(self, engine="clang", version="22.1.8"):
        compiler.write_manifest(compiler.build_manifest(
            self.libs, compiler_version=version, target_triple="aarch64-unknown-linux-android",
            engine=engine, payload_binary=compiler.DEFAULT_PAYLOAD_BINARY, memory_mib=2048,
        ), self.staging / compiler.MANIFEST_RELATIVE)

    def stage(self, identity="app:debug:v1"):
        return stage_pairing.pair(self.staging, self.payload, identity, self.output)

    def test_reproducible_but_bound_to_build_manifest_and_payload(self):
        self.assertTrue(self.stage())
        original = self.asset.read_bytes()
        self.assertTrue(len(original) == 32 and all(c in b"0123456789abcdef" for c in original))
        self.stage()
        self.assertTrue(original == self.asset.read_bytes())
        self.stage("app:debug:v2")
        self.assertTrue(original != self.asset.read_bytes())
        self.pin(version="22.1.9")
        self.stage()
        self.assertTrue(original != self.asset.read_bytes())
        self.pin()
        self.entry.write_bytes(self.entry.read_bytes() + b"new")
        self.stage()
        self.assertTrue(original != self.asset.read_bytes())
        self.assertFalse((self.staging / "assets" / "accel_token").exists())

    def test_placeholder_fake_and_size_only_fixture_never_keep_a_marker(self):
        self.stage()
        self.pin("fake")
        self.assertFalse(self.stage())
        self.assertFalse(self.asset.exists())
        self.llvm.write_bytes(self.llvm.read_bytes() + b"pvm_llvm_stub_entry")
        self.pin()
        self.assertFalse(self.stage())
        (self.staging / compiler.MANIFEST_RELATIVE).write_text('{"engine":"clang","libs":[]}')
        self.assertFalse(self.stage())
        self.assertFalse(self.asset.exists())

    def test_unpinned_compiler_wrong_engine_and_external_marker_are_refused(self):
        with contextlib.redirect_stderr(io.StringIO()):
            self.stage()
            self.llvm.write_bytes(self.llvm.read_bytes() + b"changed")
            with self.assertRaises(SystemExit):
                self.stage()
            self.assertFalse(self.asset.exists())
            self.pin()
            self.entry.write_bytes(b"not-an-elf")
            with self.assertRaises(SystemExit):
                self.stage()
            external = self.staging / "assets" / "accel_token"
            external.write_bytes(b"not-a-marker")
            with self.assertRaises(SystemExit):
                self.stage()
            with self.assertRaises(SystemExit):
                stage_pairing.pair(self.staging, self.payload, "test", external.parent)
            self.assertTrue(external.exists())
            self.assertFalse(self.asset.exists())
