#!/usr/bin/env python3
"""Unit tests for tools/release/check_release_fields.py."""

from __future__ import annotations

import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_release_fields as gate

REPO_ROOT = Path(__file__).resolve().parents[2]


class CheckReleaseFieldsTest(unittest.TestCase):
    def _copy_repo_files(self, tmp: Path) -> Path:
        for rel in ("app/build.gradle.kts", ".github/workflows/release.yml"):
            dst = tmp / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(REPO_ROOT / rel, dst)
        return tmp

    def test_real_repo_passes(self) -> None:
        self.assertEqual([], gate.check(REPO_ROOT))

    def test_rejects_release_inheriting_development_preview_true(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = self._copy_repo_files(Path(tmp))
            gradle = root / "app/build.gradle.kts"
            text = gradle.read_text(encoding="utf-8")
            mutated = text.replace(
                'buildConfigField("boolean", "DEVELOPMENT_PREVIEW", "false")',
                "",
                1,
            )
            self.assertNotEqual(text, mutated)
            gradle.write_text(mutated, encoding="utf-8")
            errors = gate.check(root)
            self.assertTrue(any("DEVELOPMENT_PREVIEW" in e for e in errors), errors)

    def test_rejects_missing_release_pvm_repack_chain(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = self._copy_repo_files(Path(tmp))
            gradle = root / "app/build.gradle.kts"
            text = gradle.read_text(encoding="utf-8")
            gradle.write_text(text.replace("signReleaseFullpkg", "removedTask"), encoding="utf-8")
            errors = gate.check(root)
            self.assertTrue(any("signReleaseFullpkg" in e for e in errors), errors)

    def test_rejects_missing_v4_verify_or_signing_cache_guard(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = self._copy_repo_files(Path(tmp))
            gradle = root / "app/build.gradle.kts"
            text = gradle.read_text(encoding="utf-8")
            gradle.write_text(
                text.replace('"--v4-signature-file"', '"--removed-v4-flag"').replace(
                    "outputs.upToDateWhen { false }", ""
                ),
                encoding="utf-8",
            )
            errors = gate.check(root)
            self.assertTrue(any("--v4-signature-file" in e for e in errors), errors)
            self.assertTrue(any("UP-TO-DATE" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
