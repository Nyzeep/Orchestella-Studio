"""Inert, independently specified JSON data; no APK, signature, key, or device."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

MODULE = Path(__file__).with_name("record-apk-postbuild.py")
COMMIT = "1234567890abcdef1234567890abcdef12345678"
OTHER = "2" * 40
CERT = "c" * 64
PATH = "app/build/outputs/apk/debug/app-debug.apk"
ENTRY = "lib/arm64-v8a/libexample.so"
MANIFEST = "assets/runtime-artifacts-v1.sha256"
POLICY = {
    "schema_version": "apk-postbuild-v1", "approval_status": "approved",
    "require_pinned_signing_baseline": True, "require_signature_verified": True,
    "expected_signing_cert_sha256": CERT, "expected_apk_output_path": PATH,
    "expected_abi": "arm64-v8a", "expected_apk_entry": ENTRY,
    "expected_apk_sha256": "a" * 64, "expected_prebuild_lock_sha256": "b" * 64,
    "expected_packaging_mode": "extractNativeLibs:true", "expected_manifest_name": MANIFEST,
    "expected_native_entries": [{"path": ENTRY, "sha256": "d" * 64, "dt_needed": ["libc.so"]}],
    "expected_manifest_entries": [{"name": "fixture", "sha256": "e" * 64}],
    "allowed_unpackaged_dt_needed": ["libc.so"],
}
# Frozen synthetic approval pair, NOT computed from the candidate input.
APPROVAL = COMMIT + ":a3301eab28e0a8f972884da4f604a9740a7b4f15a61b9bec5ee7d96ab44ce535"
RECORD = {
    "schema_version": "apk-postbuild-v1", "source_commit": COMMIT,
    "apk_output_path": PATH, "apk_bytes": 25, "apk_sha256": "a" * 64,
    "prebuild_lock_path": "tools/qemu-android/qemu-jni.lock", "prebuild_lock_sha256": "b" * 64,
    "signing_identity_kind": "pinned-baseline", "signature_verified": True,
    "signing_cert_sha256": CERT, "abi": "arm64-v8a",
    "lock_pins": {"apk_abi": "arm64-v8a", "apk_entry": ENTRY,
                  "apk_packaging_mode": "extractNativeLibs:true", "runtime_data": "none"},
    "native_entries": [{"path": ENTRY, "bytes": 9, "stored": False, "sha256": "d" * 64,
                        "elf": {"etype": "ET_DYN", "machine": "AArch64", "dt_needed": ["libc.so"]}}],
    "dt_needed_closure": {"needed": ["libc.so"], "packaged": ["libexample.so"], "unpackaged": ["libc.so"]},
    "packaging_mode_observed": "extractNativeLibs:true", "manifest_name": MANIFEST,
    "manifest_entries": [{"name": "fixture", "sha256": "e" * 64}],
}

def policy_bytes(value):
    return (json.dumps(value, sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")

class ApprovalBindingTest(unittest.TestCase):
    def run_cli(self, *, record=None, policy=None, target=COMMIT, approval=APPROVAL,
                trailing=b"", rc=65, reason="", public=False):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp/"record.json").write_text(json.dumps(RECORD if record is None else record), encoding="ascii")
            (tmp/"policy.json").write_bytes(policy_bytes(POLICY if policy is None else policy) + trailing)
            args = [sys.executable, "-B", str(MODULE), "verify", "--record", str(tmp/"record.json"),
                    "--expectations", str(tmp/"policy.json"), "--require-signing-baseline", "--require-lock-sha256"]
            if target is not None:
                args += ["--candidate-commit", target]
            if approval is not None:
                args += ["--approved-policy-binding", approval]
            if public:
                args.append("--public-errors")
            p = subprocess.run(args, capture_output=True, text=True)
            self.assertEqual(rc, p.returncode, p.stdout + p.stderr)
            self.assertIn(reason, p.stdout + p.stderr)
            self.assertNotIn(str(tmp), p.stdout + p.stderr)

    def test_synthetic_independent_policy_matches(self):
        self.run_cli(rc=0, reason="PINNED_COMPARISON_MATCHED")

    def test_absent_or_malformed_authority_binding(self):
        for binding in (None, "", "PENDING", COMMIT + ":short"):
            with self.subTest(binding=binding):
                self.run_cli(approval=binding, reason="approval-binding-invalid")

    def test_policy_raw_bytes_are_bound(self):
        self.run_cli(trailing=b" ", reason="approval-policy-digest-mismatch")

    def test_approval_not_reusable_across_commits(self):
        self.run_cli(record={**RECORD, "source_commit": OTHER}, target=OTHER,
                     reason="approval-candidate-mismatch")

    def test_measured_checkout_matches_event(self):
        self.run_cli(record={**RECORD, "source_commit": OTHER}, reason="record-candidate-mismatch")

    def test_missing_or_short_source_commit_not_accepted(self):
        self.run_cli(record={k:v for k,v in RECORD.items() if k != "source_commit"},
                     reason="record-commit-invalid")
        self.run_cli(target=COMMIT[:8], reason="candidate-commit-invalid")

    def test_public_errors_emit_only_the_code(self):
        self.run_cli(policy={**POLICY,"approval_status":"sample-other-status"}, public=True,
                     reason="APK_POSTBUILD_REJECTED expectations-not-approved\n")
        self.run_cli(record={**RECORD,"manifest_name":"sample-other-name"}, public=True,
                     reason="APK_POSTBUILD_REJECTED invalid-postbuild-input\n")

    def test_wrong_or_missing_signing_cert(self):
        self.run_cli(record={**RECORD, "signing_cert_sha256": "0"*64}, reason="signing-cert-sha256-mismatch")
        self.run_cli(record={k:v for k,v in RECORD.items() if k != "signing_cert_sha256"},
                     reason="signing-cert-sha256-mismatch")

    def test_ephemeral_debug_or_unverified_signature(self):
        self.run_cli(record={**RECORD, "signing_identity_kind":"ephemeral-debug"},
                     reason="ephemeral-debug-signing-not-pinned-baseline")
        self.run_cli(record={**RECORD, "signature_verified":False}, reason="apk-signature-not-verified")

    def test_missing_asset_or_digest_mismatch(self):
        self.run_cli(record={**RECORD, "manifest_entries":[]}, reason="record-incomplete:manifest_entries")
        self.run_cli(record={**RECORD, "apk_sha256":"3"*64}, reason="apk-sha256-mismatch")

    def test_unknown_receipt_metadata(self):
        self.run_cli(record={**RECORD, "unused_note":"sample"}, reason="unexpected-record-field")
        self.run_cli(record={**RECORD, "lock_pins":{**RECORD["lock_pins"], "unused_note":"sample"}},
                     reason="unexpected-record-field")

    def test_local_lock_path_cannot_become_public_artifact_identity(self):
        self.run_cli(record={**RECORD, "prebuild_lock_path": "/fictional/work/fixture.lock"},
                     reason="invalid-public-artifact-path", public=True)

    def test_pending_template_stays_closed(self):
        self.run_cli(policy={**POLICY,"approval_status":"pending","expected_signing_cert_sha256":"PENDING"},
                     reason="expectations-not-approved")


    def test_repeated_json_field_rejected_in_policy_and_record(self):
        # Small, inert metadata snippets; no APK or credential.
        for name in ("record", "policy"):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                tmp = Path(tmp)
                rec = tmp / "record.json"
                pol = tmp / "policy.json"
                rec.write_bytes(policy_bytes(RECORD))
                pol.write_bytes(policy_bytes(POLICY))
                (rec if name == "record" else pol).write_bytes(b'{"sample":0,"sample":0}')
                p = subprocess.run([sys.executable, "-B", str(MODULE), "verify", "--public-errors",
                                    "--record", str(rec), "--expectations", str(pol), "--require-signing-baseline"],
                                   capture_output=True, text=True)
                self.assertEqual((p.returncode, p.stderr.strip()), (65, "APK_POSTBUILD_REJECTED duplicate-json-field"))

    def test_native_paths_unique_on_both_sides(self):
        self.run_cli(record={**RECORD, "native_entries":RECORD["native_entries"]*2},
                     reason="duplicate-native-path", public=True)
        self.run_cli(policy={**POLICY, "expected_native_entries":POLICY["expected_native_entries"]*2},
                     reason="duplicate-native-path", public=True)

    def test_member_inventory_is_unique_and_has_one_manifest(self):
        from importlib import util
        spec = util.spec_from_file_location("receipt_schema", MODULE)
        mod = util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        # List-of-names tests only. No archive is constructed or modified.
        self.assertIsNone(mod.check_zip_names(["assets/runtime-artifacts-v1.sha256", "docs/fixture"]))
        for names in (["runtime-artifacts-v1.sha256", "docs/fixture", "docs/fixture"],
                      ["assets/runtime-artifacts-v1.sha256", "runtime-artifacts-v1.sha256"], []):
            with self.subTest(names=names), self.assertRaises(mod.Rejected):
                mod.check_zip_names(names)

    def test_manifest_rows_resolve_to_distinct_members(self):
        from importlib import util
        spec = util.spec_from_file_location("receipt_member", MODULE)
        mod = util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        names = {MANIFEST, "assets/fixture"}
        seen = set()
        self.assertEqual(mod.manifest_member(names, "fixture", MANIFEST, seen), "assets/fixture")
        with self.assertRaisesRegex(mod.Rejected, "ambiguous-manifest-member"):
            mod.manifest_member(names, "assets/fixture", MANIFEST, seen)
        with self.assertRaisesRegex(mod.Rejected, "ambiguous-manifest-member"):
            mod.manifest_member(names | {"fixture"}, "fixture", MANIFEST, set())

    def test_hash_and_reader_receive_the_same_frozen_bytes(self):
        from importlib import util
        from unittest import mock
        spec = util.spec_from_file_location("receipt_snapshot", MODULE)
        mod = util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        sample = b"ordinary in-memory text, not an archive"
        lock_text = b"apk_abi=fixture\napk_entry=fixture\napk_packaging_mode=fixture\nruntime_data=none\n"
        class ReachedReader(Exception):
            pass
        captured = []
        def observer(snapshot):
            captured.append(snapshot.read())
            raise ReachedReader
        with tempfile.TemporaryDirectory() as tmp:
            data, lock = Path(tmp)/"fixture.txt", Path(tmp)/"input.lock"
            data.write_bytes(sample)
            lock.write_bytes(lock_text)
            with mock.patch.object(mod, "sha256_bytes", wraps=mod.sha256_bytes) as digest, \
                 mock.patch.object(mod.zipfile, "ZipFile", side_effect=observer), \
                 self.assertRaises(ReachedReader):
                mod.emit(str(data), str(lock))
        self.assertEqual(captured, [sample])
        self.assertEqual(digest.call_args_list, [mock.call(sample), mock.call(lock_text)])

if __name__ == "__main__":
    unittest.main()
