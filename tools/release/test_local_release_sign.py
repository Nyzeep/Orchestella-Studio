#!/usr/bin/env python3
"""Unit and negative authorization tests for tools/release/local_release_sign.py."""

from __future__ import annotations

import datetime as dt
import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import local_release_sign as lrs


def _make_runtime_zip(path: Path) -> str:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as zf:
        for entry in lrs.EXPECTED_RUNTIME_ENTRIES:
            zf.writestr(entry, f"fixture:{entry}\n".encode("utf-8"))
        for i in range(12):
            zf.writestr(f"upstream/pkg-{i}.tar.gz", b"src")
    return lrs.sha256_file(path)


def _init_fixture_repo(root: Path, runtime_sha: str, cert_sha: str) -> str:
    (root / "app/src/main/assets").mkdir(parents=True, exist_ok=True)
    (root / "tools/release").mkdir(parents=True, exist_ok=True)
    (root / "app/build.gradle.kts").write_text(
        'android {\n  defaultConfig {\n    applicationId = "io.github.nyzeep.orchestella"\n'
        '    versionCode = 700\n    versionName = "0.7.0"\n  }\n}\n',
        encoding="utf-8",
    )
    (root / "tools/release/release_bundle_manifest.json").write_text(
        json.dumps(
            {
                "schema": 1,
                "runtime_archive_sha256": runtime_sha,
                "release_signing_certificate_sha256": cert_sha,
                "files": [],
            }
        ),
        encoding="utf-8",
    )
    (root / "app/src/main/assets/QEMU-BUILD-INPUTS").write_text(
        "guest_kernel_image_sha256=" + "a" * 64 + "\n"
        "guest_kernel_source_bundle=QEMU-kernel-corresponding-source.tar\n"
        "guest_kernel_source_bundle_sha256=" + "b" * 64 + "\n",
        encoding="utf-8",
    )
    env = dict(os.environ)
    env["GIT_CONFIG_COUNT"] = "0"
    for cmd in (
        ["git", "init", "-b", "review/test"],
        ["git", "config", "user.name", "Fixture"],
        ["git", "config", "user.email", "git@github.com"],
        ["git", "add", "."],
        ["git", "commit", "-m", "fixture commit"],
    ):
        subprocess.run(cmd, cwd=root, env=env, check=True, capture_output=True)
    return lrs._run_git(root, ["rev-parse", "HEAD"])


class UmlReleaseProfileTest(unittest.TestCase):
    def test_full_release_requires_bound_sources_and_excludes_stray_profile(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / "fixture.apk"
            entries = ("assets/uml-full-profile-v1.sha256", "lib/arm64-v8a/libuml_kernel_full.so",
                       "lib/arm64-v8a/libuml_stub_full.so")
            for count in range(4):
                with self.subTest(count=count):
                    with zipfile.ZipFile(apk, "w") as archive:
                        for name in entries[:count]:
                            archive.writestr(name, b"fixture")
                    if count == 0:
                        self.assertFalse(lrs._release_uml_profile(apk, None, False))
                        with self.assertRaisesRegex(lrs.PolicyRefusal, "UML_PROFILE_MISMATCH"):
                            lrs._release_uml_profile(apk, root, True)
                    elif count < 3:
                        with self.assertRaisesRegex(lrs.PolicyRefusal, "UML_PROFILE_INCOMPLETE"):
                            lrs._release_uml_profile(apk, root, None)
                    else:
                        with self.assertRaisesRegex(lrs.PolicyRefusal, "UML_SOURCE_INPUTS_MISSING"):
                            lrs._release_uml_profile(apk, None, None)
                        with self.assertRaisesRegex(lrs.PolicyRefusal, "UML_PROFILE_MISMATCH"):
                            lrs._release_uml_profile(apk, root, False)
                        self.assertTrue(lrs._release_uml_profile(apk, root, True))

    def test_signed_full_apk_binds_pins_and_both_source_gates_without_qa(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk = root / "fixture.apk"
            kernel = root / "fixture-kernel.tar"
            kernel.write_bytes(b"kernel")
            with zipfile.ZipFile(apk, "w") as archive:
                for name in ("assets/uml-full-profile-v1.sha256", "lib/arm64-v8a/libuml_kernel_full.so",
                             "lib/arm64-v8a/libuml_stub_full.so"):
                    archive.writestr(name, b"fixture")
            calls = []

            def fake_gate(cmd, **kwargs):
                calls.append(cmd)
                return subprocess.CompletedProcess(cmd, 0, "", "")

            with patch.object(lrs.subprocess, "run", side_effect=fake_gate), patch.object(
                lrs, "source_status", return_value={"verified_archives": {}, "open_public_release_blockers": []},
            ):
                with self.assertRaisesRegex(lrs.PolicyRefusal, "UML_SOURCE_ARCHIVE_MISSING"):
                    lrs.run_post_sign_verification(
                        root, apk, kernel_source=kernel, upstream_dir=root, candidate_commit="a" * 40,
                        version_name="0.7.0", out_dir=root, guest_agent_source_bundle=kernel,
                    )
            self.assertIn([sys.executable, "-B", "tools/release/check_compat_release.py", "--apk", str(apk)], calls)
            payload = next(cmd for cmd in calls if cmd[1].endswith("check_uml_payload.py"))
            self.assertIn("--require-full-profile", payload)
            self.assertIn("--pin-source", payload)
            source_calls = [cmd for cmd in calls if cmd[1].endswith("uml_corresponding_source.py")]
            self.assertEqual(["package", "verify-bundle"], [cmd[2] for cmd in source_calls])
            for cmd in source_calls:
                self.assertIn("--include-full-profile", cmd)
                self.assertNotIn("--include-qa", cmd)
            self.assertIn("--require-complete", source_calls[1])


class _FakeTty(io.StringIO):
    def __init__(self, tty: bool) -> None:
        super().__init__()
        self._tty = tty

    def isatty(self) -> bool:
        return self._tty


class LocalReleaseSignTest(unittest.TestCase):
    def setUp(self) -> None:
        self._td = tempfile.TemporaryDirectory(prefix="local-release-sign-test-")
        self.base = Path(self._td.name)
        self.repo = self.base / "repo"
        self.repo.mkdir()
        self.runtime_zip = self.base / "runtime-inputs.zip"
        self.out_dir = self.base / "out"
        self.ledger = self.base / "ledger.json"
        self.expected_cert = "c" * 64
        self.runtime_sha = _make_runtime_zip(self.runtime_zip)
        self.head = _init_fixture_repo(self.repo, self.runtime_sha, self.expected_cert)
        self.fixed_now = dt.datetime(2026, 12, 15, 4, 0, 0, tzinfo=dt.timezone.utc)

    def tearDown(self) -> None:
        self._td.cleanup()

    def _fresh_manifest(self) -> dict:
        return lrs.build_presign_manifest(
            self.repo, self.runtime_zip, self.out_dir, ttl_minutes=30, now=self.fixed_now
        )

    def test_preflight_succeeds_on_clean_repo_and_rejects_dirty_worktree(self) -> None:
        manifest = self._fresh_manifest()
        self.assertEqual(manifest["candidate_commit"], self.head)
        self.assertEqual(manifest["authority_model"], lrs.AUTHORITY_MODEL)
        self.assertEqual(manifest["approval_scope"], lrs.APPROVAL_SCOPE_LOCAL_SIGN_ONLY)
        self.assertFalse(manifest["public_release_authorized"])
        self.assertEqual(len(manifest["corresponding_source_status"]["open_public_release_blockers"]), 2)
        lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)

        # Dirty worktree must fail closed on both preflight and validate.
        (self.repo / "untracked.txt").write_text("dirty\n", encoding="utf-8")
        with self.assertRaises(lrs.PolicyRefusal) as ctx1:
            lrs.build_presign_manifest(self.repo, self.runtime_zip, self.out_dir, now=self.fixed_now)
        self.assertEqual(ctx1.exception.code, "DIRTY_WORKTREE_REFUSED")
        with self.assertRaises(lrs.PolicyRefusal) as ctx2:
            lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)
        self.assertEqual(ctx2.exception.code, "DIRTY_WORKTREE_REFUSED")

    def test_source_set_is_bound_to_the_approved_manifest(self) -> None:
        archives = lrs.runtime_sources
        both = {archives.INIT: "a" * 64, archives.ENGINE: "b" * 64}
        with patch.object(archives, "verify", return_value=both):
            manifest = self._fresh_manifest()
        sources = manifest["corresponding_source_status"]
        self.assertEqual(sources["open_public_release_blockers"], [])
        self.assertEqual(sources["verified_archives"],
                         {archives.GUEST: "a" * 64, archives.QEMU: "b" * 64})
        self.assertFalse(manifest["public_release_authorized"])
        with self.assertRaisesRegex(lrs.PolicyRefusal, "SOURCE_SET_CHANGED"):
            lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger,
                                          now=self.fixed_now, out_dir=self.out_dir)
        with patch.object(archives, "verify", return_value={archives.INIT: "a" * 64}):
            partial = self._fresh_manifest()["corresponding_source_status"]
        self.assertEqual([g["component"] for g in partial["open_public_release_blockers"]],
                         [archives.ENGINE])

    def test_properties_escape_unicode_for_gradle_input_stream(self) -> None:
        props = lrs.write_ephemeral_signing_properties(
            self.base, keystore=self.base / "测试.jks", key_alias="demo",
            store_password=" x", key_password="\\demo")
        try:
            data = props.read_text(encoding="ascii")
            self.assertIn(r"\u6d4b\u8bd5.jks", data)
            self.assertIn(r"storePassword=\u0020x", data)
            self.assertIn(r"keyPassword=\\demo", data)
        finally:
            lrs.shred_file(props)

    def test_preflight_rejects_corrupt_source_attachments(self) -> None:
        self.out_dir.mkdir()
        for name in lrs.runtime_sources.NAMES.values():
            with self.subTest(name=name), self.assertRaisesRegex(lrs.PolicyRefusal, "SOURCE_CHECK_FAILED"):
                (self.out_dir / name).write_bytes(b"bad source archive")
                self._fresh_manifest()
            (self.out_dir / name).unlink()

    def test_rejects_ci_environment_and_non_tty_approval(self) -> None:
        manifest = self._fresh_manifest()
        for ci_env in ({"CI": "1"}, {"GITHUB_ACTIONS": "true"}, {"ORCHESTELLA_AGENT_MODE": "1"}):
            with self.assertRaises(lrs.PolicyRefusal) as ctx:
                lrs.request_interactive_approval(manifest, env=ci_env, stdin_obj=_FakeTty(True))
            self.assertEqual(ctx.exception.code, "CI_ENVIRONMENT_REFUSED")

        with self.assertRaises(lrs.PolicyRefusal) as ctx_tty:
            lrs.request_interactive_approval(manifest, env={}, stdin_obj=_FakeTty(False))
        self.assertEqual(ctx_tty.exception.code, "NON_INTERACTIVE_APPROVAL_REFUSED")

    def test_rejects_cancel_wrong_phrase_and_wrong_certificate(self) -> None:
        manifest = self._fresh_manifest()
        fake_ks = self.base / "test.keystore"
        fake_ks.write_bytes(b"synthetic-keystore")

        # Cancel (empty input)
        with self.assertRaises(lrs.PolicyRefusal) as ctx_cancel:
            lrs.request_interactive_approval(
                manifest, env={}, stdin_obj=_FakeTty(True), input_fn=lambda _: ""
            )
        self.assertEqual(ctx_cancel.exception.code, "APPROVAL_CANCELLED")

        # Wrong confirmation phrase
        with self.assertRaises(lrs.PolicyRefusal) as ctx_phrase:
            lrs.request_interactive_approval(
                manifest, env={}, stdin_obj=_FakeTty(True), input_fn=lambda _: "yes"
            )
        self.assertEqual(ctx_phrase.exception.code, "APPROVAL_PHRASE_MISMATCH")

        # Wrong certificate fingerprint
        phrase = lrs.expected_confirmation_phrase("0.7.0", self.head)
        inputs = iter([phrase, str(fake_ks), "orchestella-release"])
        secrets_in = iter(["storepass1234", "keypass1234"])
        with self.assertRaises(lrs.PolicyRefusal) as ctx_cert:
            lrs.request_interactive_approval(
                manifest,
                env={},
                stdin_obj=_FakeTty(True),
                input_fn=lambda _: next(inputs),
                secret_fn=lambda _: next(secrets_in),
                cert_inspector=lambda _k, _a, _p: "f" * 64,
            )
        self.assertEqual(ctx_cert.exception.code, "WRONG_SIGNING_CERTIFICATE")

    def test_rejects_expired_replayed_tampered_wrong_scope_and_mutated_inputs(self) -> None:
        manifest = self._fresh_manifest()

        # Expired
        later = self.fixed_now + dt.timedelta(minutes=31)
        with self.assertRaises(lrs.PolicyRefusal) as ctx_exp:
            lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger, now=later)
        self.assertEqual(ctx_exp.exception.code, "APPROVAL_EXPIRED")

        # Replayed
        replay_key = f"{manifest['manifest_sha256']}:{manifest['nonce']}"
        lrs.record_consumed_ledger(self.ledger, replay_key)
        with self.assertRaises(lrs.PolicyRefusal) as ctx_rep:
            lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)
        self.assertEqual(ctx_rep.exception.code, "APPROVAL_REPLAYED")
        self.ledger.unlink()

        # Tampered manifest without recomputing digest
        tampered = dict(manifest, version_name="0.7.1")
        with self.assertRaises(lrs.PolicyRefusal) as ctx_tamp:
            lrs.validate_presign_manifest(tampered, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)
        self.assertEqual(ctx_tamp.exception.code, "TAMPERED_MANIFEST")

        # Wrong scope even if re-hashed
        bad_scope = dict(manifest, approval_scope="public-release")
        bad_scope["manifest_sha256"] = lrs.compute_manifest_digest(bad_scope)
        with self.assertRaises(lrs.PolicyRefusal) as ctx_scope:
            lrs.validate_presign_manifest(bad_scope, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)
        self.assertEqual(ctx_scope.exception.code, "INVALID_APPROVAL_SCOPE")

        # Runtime archive tampered after preflight
        self.runtime_zip.write_bytes(b"corrupted")
        with self.assertRaises(lrs.PolicyRefusal) as ctx_rt:
            lrs.validate_presign_manifest(manifest, self.repo, self.runtime_zip, self.ledger, now=self.fixed_now)
        self.assertEqual(ctx_rt.exception.code, "RUNTIME_ARCHIVE_SHA256_MISMATCH")

    def test_happy_path_interactive_approval_and_ephemeral_properties_cleanup(self) -> None:
        manifest = self._fresh_manifest()
        fake_ks = self.base / "synthetic.keystore"
        fake_ks.write_bytes(b"synthetic")
        phrase = lrs.expected_confirmation_phrase("0.7.0", self.head)
        inputs = iter([phrase, str(fake_ks), "orchestella-release"])
        secrets_in = iter(["storepass1234", ""])

        receipt, ks, sp, alias, kp = lrs.request_interactive_approval(
            manifest,
            env={},
            stdin_obj=_FakeTty(True),
            input_fn=lambda _: next(inputs),
            secret_fn=lambda _: next(secrets_in),
            cert_inspector=lambda _k, _a, _p: self.expected_cert,
        )
        self.assertEqual(ks, fake_ks)
        self.assertEqual(sp, "storepass1234")
        self.assertEqual(kp, "storepass1234")
        self.assertEqual(alias, "orchestella-release")
        self.assertEqual(receipt["authority_model"], lrs.AUTHORITY_MODEL)
        self.assertEqual(receipt["presign_manifest_sha256"], manifest["manifest_sha256"])

        props = lrs.write_ephemeral_signing_properties(
            self.base / "ephem",
            keystore=ks,
            store_password=sp,
            key_alias=alias,
            key_password=kp,
        )
        self.assertTrue(props.is_file())
        self.assertIn("orchestella.signing.keyAlias=orchestella-release", props.read_text(encoding="utf-8"))
        lrs.shred_file(props)
        self.assertFalse(props.exists())

    def test_verify_receipt_enforces_integrity_expiry_commit_clean_tree_and_no_ci(self) -> None:
        manifest = self._fresh_manifest()
        receipt = lrs.build_approval_receipt(manifest, approved_at=self.fixed_now)

        # Valid receipt passes with clean non-CI env
        lrs.validate_approval_receipt(receipt, self.repo, env={}, now=self.fixed_now)

        # CI env is refused even for a valid receipt
        with self.assertRaises(lrs.PolicyRefusal) as ctx_ci:
            lrs.validate_approval_receipt(receipt, self.repo, env={"GITHUB_ACTIONS": "true"}, now=self.fixed_now)
        self.assertEqual(ctx_ci.exception.code, "CI_ENVIRONMENT_REFUSED")

        # Tampered receipt fails digest check
        bad = dict(receipt, version_name="0.7.9")
        with self.assertRaises(lrs.PolicyRefusal) as ctx_tamp:
            lrs.validate_approval_receipt(bad, self.repo, env={}, now=self.fixed_now)
        self.assertEqual(ctx_tamp.exception.code, "TAMPERED_APPROVAL_RECEIPT")

        # Expired receipt fails
        with self.assertRaises(lrs.PolicyRefusal) as ctx_exp:
            lrs.validate_approval_receipt(
                receipt, self.repo, env={}, now=self.fixed_now + dt.timedelta(minutes=31)
            )
        self.assertEqual(ctx_exp.exception.code, "APPROVAL_EXPIRED")

        # Dirty worktree fails
        (self.repo / "stray.txt").write_text("dirty\n", encoding="utf-8")
        with self.assertRaises(lrs.PolicyRefusal) as ctx_dirty:
            lrs.validate_approval_receipt(receipt, self.repo, env={}, now=self.fixed_now)
        self.assertEqual(ctx_dirty.exception.code, "DIRTY_WORKTREE_REFUSED")
        (self.repo / "stray.txt").unlink()

        # CLI verify-receipt refuses missing receipt with exit code 65
        rc_missing = lrs.main(
            ["verify-receipt", "--repo-root", str(self.repo), "--receipt", str(self.base / "missing.json")]
        )
        self.assertEqual(rc_missing, lrs.EXIT_POLICY_REFUSED)

    def test_synthetic_keytool_keystore_rejects_wrong_certificate_fingerprint(self) -> None:
        import shutil

        keytool = shutil.which("keytool")
        if not keytool:
            self.skipTest("keytool not available on PATH")
        ks = self.base / "synthetic.p12"
        subprocess.run(
            [
                keytool,
                "-genkeypair",
                "-storetype", "PKCS12",
                "-keystore", str(ks),
                "-alias", "orchestella-test",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-dname", "CN=Orchestella Synthetic Test",
                "-storepass", "testpass1234",
                "-keypass", "testpass1234",
            ],
            check=True,
            capture_output=True,
        )
        fp = lrs.inspect_keystore_certificate_sha256(ks, "orchestella-test", "testpass1234", keytool_bin=keytool)
        self.assertEqual(len(fp), 64)
        self.assertNotEqual(fp, self.expected_cert)

        manifest = self._fresh_manifest()
        phrase = lrs.expected_confirmation_phrase("0.7.0", self.head)
        inputs = iter([phrase, str(ks), "orchestella-test"])
        secrets_in = iter(["testpass1234", ""])
        with self.assertRaises(lrs.PolicyRefusal) as ctx:
            lrs.request_interactive_approval(
                manifest,
                env={},
                stdin_obj=_FakeTty(True),
                input_fn=lambda _: next(inputs),
                secret_fn=lambda _: next(secrets_in),
                cert_inspector=lambda k, a, p: lrs.inspect_keystore_certificate_sha256(
                    k, a, p, keytool_bin=keytool
                ),
            )
        self.assertEqual(ctx.exception.code, "WRONG_SIGNING_CERTIFICATE")

    def test_release_workflow_has_no_remote_signing_secrets_or_runtime_url(self) -> None:
        real_workflow = Path(__file__).resolve().parents[2] / ".github/workflows/release.yml"
        text = real_workflow.read_text(encoding="utf-8")
        for forbidden in (
            "RELEASE_KEYSTORE_BASE64",
            "RELEASE_STORE_PASSWORD",
            "RELEASE_KEY_ALIAS",
            "RELEASE_KEY_PASSWORD",
            "RELEASE_RUNTIME_URL",
        ):
            self.assertNotIn(forbidden, text)
        self.assertIn("exit 65", text)
        self.assertIn("local_release_sign.py", text)


if __name__ == "__main__":
    unittest.main()
