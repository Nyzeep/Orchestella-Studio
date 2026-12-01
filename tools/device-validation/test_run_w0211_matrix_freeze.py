#!/usr/bin/env python3
"""Unit tests for W02·11 matrix freeze validator and W02·07-10 --qa-purpose support."""

from __future__ import annotations

import copy
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))

import qa_package_guard as qa  # noqa: E402
import run_w0207_arch_validation as w0207  # noqa: E402
import run_w0208_rpm_validation as w0208  # noqa: E402
import run_w0209_fedora_validation as w0209  # noqa: E402
import run_w0210_opensuse_validation as w0210  # noqa: E402
import w0211_matrix_freeze as matrix_freeze  # noqa: E402


def _hex(char: str, length: int = 64) -> str:
    return char * length


def _valid_candidate(**overrides: object) -> dict[str, object]:
    candidate: dict[str, object] = {
        "studio_commit": _hex("a", 40),
        "studio_dirty": False,
        "qa_package": "io.github.nyzeep.orchestella.qa.w0211",
        "app_apk_sha256": _hex("1", 64),
        "test_apk_sha256": _hex("2", 64),
        "signing_cert_sha256s": [_hex("3", 64)],
        "builtin_payloads_digest": _hex("4", 64),
        "device_alias": "device-4k",
        "host_page_size": 4096,
        "physical_16384_device_status": "MISSING",
    }
    candidate.update(overrides)
    return candidate


class CandidateFreezeTest(unittest.TestCase):
    def test_accepts_valid_frozen_candidate_and_normalizes_hex_fields(self) -> None:
        raw = _valid_candidate(
            studio_commit=_hex("A", 40),
            app_apk_sha256=_hex("B", 64),
            test_apk_sha256=_hex("C", 64),
            signing_cert_sha256s=[_hex("D", 64), _hex("E", 64)],
            builtin_payloads_digest=_hex("F", 64),
        )
        frozen = matrix_freeze.validate_candidate_freeze(raw)
        self.assertEqual(frozen["studio_commit"], _hex("a", 40))
        self.assertEqual(frozen["app_apk_sha256"], _hex("b", 64))
        self.assertEqual(frozen["test_apk_sha256"], _hex("c", 64))
        self.assertEqual(frozen["signing_cert_sha256s"], [_hex("d", 64), _hex("e", 64)])
        self.assertEqual(frozen["builtin_payloads_digest"], _hex("f", 64))
        self.assertFalse(frozen["studio_dirty"])
        self.assertEqual(frozen["host_page_size"], 4096)
        self.assertEqual(frozen["physical_16384_device_status"], "MISSING")

    def test_rejects_missing_required_candidate_fields(self) -> None:
        required_fields = (
            "studio_commit",
            "studio_dirty",
            "qa_package",
            "app_apk_sha256",
            "test_apk_sha256",
            "signing_cert_sha256s",
            "builtin_payloads_digest",
            "device_alias",
            "host_page_size",
            "physical_16384_device_status",
        )
        for field in required_fields:
            with self.subTest(missing=field):
                candidate = _valid_candidate()
                del candidate[field]
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_candidate_freeze(candidate)
                self.assertEqual(ctx.exception.code, "MISSING_CANDIDATE_FIELD")

    def test_rejects_non_qa_package(self) -> None:
        for bad_pkg in (
            "io.github.nyzeep.orchestella",
            "io.github.nyzeep.orchestella.dev",
            "io.github.nyzeep.orchestella.qa.",
            "io.github.nyzeep.orchestella.qa.W0211",
            "com.example.other",
        ):
            with self.subTest(qa_package=bad_pkg):
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_candidate_freeze(_valid_candidate(qa_package=bad_pkg))
                self.assertEqual(ctx.exception.code, "INVALID_QA_PACKAGE")

    def test_rejects_invalid_digests_and_candidate_constraints(self) -> None:
        bad_cases = [
            ("studio_commit", "not-a-commit"),
            ("studio_commit", _hex("a", 39)),
            ("studio_dirty", "false"),
            ("app_apk_sha256", _hex("1", 63)),
            ("test_apk_sha256", "z" * 64),
            ("signing_cert_sha256s", []),
            ("signing_cert_sha256s", ["short"]),
            ("builtin_payloads_digest", "bad-digest"),
            ("device_alias", "   "),
            ("host_page_size", 16384),
            ("host_page_size", True),
            ("physical_16384_device_status", "PARTIAL"),
        ]
        for field, value in bad_cases:
            with self.subTest(field=field, value=value):
                candidate = copy.deepcopy(_valid_candidate())
                candidate[field] = value
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_candidate_freeze(candidate)
                self.assertTrue(ctx.exception.code)


def _valid_row(
    candidate: dict[str, object] | None = None,
    *,
    distro_id: str = "debian",
    kernel_profile: str = "full-smp-arm64",
    status: str = "PASS",
    **overrides: object,
) -> dict[str, object]:
    cand = candidate if candidate is not None else _valid_candidate()
    row: dict[str, object] = {
        "distro_id": distro_id,
        "version": "13",
        "source": "pinned-official-rootfs",
        "kernel_profile": kernel_profile,
        "status": status,
        "cpu_cores": 2,
        "ram_mib": 1024,
        "host_page_size": cand["host_page_size"],
        "guest_page_size": 4096,
        "entry_mode": "normal_equivalent_app",
        "init_mode": "native_systemd",
        "evidence_id": f"w0211-{distro_id}-{kernel_profile}",
        "app_entry_evidence": "wizard_create_and_launch_verified",
        "probe_source": "pinned_guest_probe_v1",
        "capabilities": {
            "offline": {"status": "PASS", "detail": "offline boot and commands verified"},
            "online": {"status": "PASS", "detail": "signed pkg op verified"},
            "docker": {"status": "NOT_APPLICABLE", "detail": "not claimed in this row"},
            "system_policy": {"status": "PASS", "detail": "native init and policy checked"},
            "cli_desktop": {"status": "PASS", "detail": "bridge pty cli verified"},
        },
        "independent_workload_flags": {"tui_ready": True, "gui_ready": False},
        "promises": {
            "bridge_pty": True,
            "signed_pkg_ops": True,
            "confirmed_stop": True,
            "seedless_reboot": True,
            "persistent_data": True,
            "saf_restore": True,
        },
        "app_apk_sha256": cand["app_apk_sha256"],
        "test_apk_sha256": cand["test_apk_sha256"],
        "qa_package": cand["qa_package"],
        "signing_cert_sha256s": list(cand["signing_cert_sha256s"]),  # type: ignore[arg-type]
        "studio_commit": cand["studio_commit"],
        "device_alias": cand["device_alias"],
        "builtin_payloads_digest": cand["builtin_payloads_digest"],
    }
    row.update(overrides)
    return row


class MatrixRowIdentityAndStatusTest(unittest.TestCase):
    def test_accepts_valid_pass_row_bound_to_candidate(self) -> None:
        candidate = _valid_candidate()
        row = _valid_row(candidate)
        validated = matrix_freeze.validate_matrix_row(row, candidate)
        self.assertEqual(validated["distro_id"], "debian")
        self.assertEqual(validated["kernel_profile"], "full-smp-arm64")
        self.assertEqual(validated["status"], "PASS")

    def test_rejects_mixed_candidate_identity_on_every_bound_field(self) -> None:
        candidate = _valid_candidate()
        mismatches = [
            ("app_apk_sha256", _hex("9", 64)),
            ("test_apk_sha256", _hex("8", 64)),
            ("qa_package", "io.github.nyzeep.orchestella.qa.w0210"),
            ("signing_cert_sha256s", [_hex("7", 64)]),
            ("studio_commit", _hex("f", 40)),
            ("device_alias", "device-other"),
            ("host_page_size", 16384),
            ("builtin_payloads_digest", _hex("6", 64)),
        ]
        for field, bad_value in mismatches:
            with self.subTest(field=field):
                row = _valid_row(candidate, **{field: bad_value})
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "MIXED_CANDIDATE_IDENTITY")

    def test_rejects_invalid_matrix_status(self) -> None:
        candidate = _valid_candidate()
        for bad_status in ("OK", "PASSED", "DEGRADED", "SKIPPED", "", None):
            with self.subTest(status=bad_status):
                row = _valid_row(candidate, status=bad_status)  # type: ignore[arg-type]
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "INVALID_MATRIX_STATUS")


class MatrixRowReachabilityAndEvidenceTest(unittest.TestCase):
    def test_pass_rejects_limitations_blockers_or_unmet_core_promises(self) -> None:
        candidate = _valid_candidate()

        for extra in (
            {"limitations": ["selinux degraded"]},
            {"blockers": ["upstream mirror blocked"]},
        ):
            with self.subTest(extra=extra):
                row = _valid_row(candidate, status="PASS", **extra)
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

        core_promises = (
            "bridge_pty",
            "signed_pkg_ops",
            "confirmed_stop",
            "seedless_reboot",
            "persistent_data",
            "saf_restore",
        )
        for promise_key in core_promises:
            with self.subTest(promise_false=promise_key):
                row = _valid_row(candidate, status="PASS")
                promises = dict(row["promises"])  # type: ignore[arg-type]
                promises[promise_key] = False
                row["promises"] = promises
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

            with self.subTest(promise_missing=promise_key):
                row = _valid_row(candidate, status="PASS")
                promises = dict(row["promises"])  # type: ignore[arg-type]
                del promises[promise_key]
                row["promises"] = promises
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

    def test_pass_accepts_top_level_core_promises(self) -> None:
        candidate = _valid_candidate()
        row = _valid_row(candidate, status="PASS")
        promises = row.pop("promises")
        row.update(promises)  # type: ignore[arg-type]
        validated = matrix_freeze.validate_matrix_row(row, candidate)
        self.assertEqual(validated["status"], "PASS")
        self.assertTrue(validated["promises"]["saf_restore"])

    def test_partial_fail_blocked_missing_reachability_rules(self) -> None:
        candidate = _valid_candidate()

        # PARTIAL valid and invalid cases
        valid_partial = _valid_row(
            candidate,
            status="PARTIAL",
            effective_scope="4 KB QA offline + signed pkg ops without SELinux",
            limitations=["SELinux kernel config missing"],
        )
        self.assertEqual(matrix_freeze.validate_matrix_row(valid_partial, candidate)["status"], "PARTIAL")

        for bad_partial in (
            {"effective_scope": "", "limitations": ["limitation"]},
            {"effective_scope": "scope only", "limitations": []},
            {"effective_scope": "scope only", "limitations": ["   "]},
        ):
            with self.subTest(partial=bad_partial):
                row = _valid_row(candidate, status="PARTIAL", **bad_partial)
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

        # FAIL valid and invalid cases
        valid_fail = _valid_row(candidate, status="FAIL", minimal_failure="dnf5 transaction exited 1")
        self.assertEqual(matrix_freeze.validate_matrix_row(valid_fail, candidate)["status"], "FAIL")

        for bad_fail in ({}, {"minimal_failure": "   "}):
            with self.subTest(fail=bad_fail):
                row = _valid_row(candidate, status="FAIL", **bad_fail)
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

        # BLOCKED valid and invalid cases
        valid_blocked = _valid_row(
            candidate,
            status="BLOCKED",
            upstream_or_capability_blocker="upstream mirror signature expired",
        )
        self.assertEqual(matrix_freeze.validate_matrix_row(valid_blocked, candidate)["status"], "BLOCKED")

        for bad_blocked in ({}, {"upstream_or_capability_blocker": ""}):
            with self.subTest(blocked=bad_blocked):
                row = _valid_row(candidate, status="BLOCKED", **bad_blocked)
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

        # MISSING valid and invalid cases
        valid_missing = {
            "distro_id": "opensuse",
            "kernel_profile": "full-smp-arm64",
            "status": "MISSING",
            "missing_reason": "pending device execution window",
        }
        self.assertEqual(matrix_freeze.validate_matrix_row(valid_missing, candidate)["status"], "MISSING")

        for bad_missing in (
            {"distro_id": "opensuse", "kernel_profile": "full-smp-arm64", "status": "MISSING"},
            {"distro_id": "opensuse", "kernel_profile": "full-smp-arm64", "status": "MISSING", "missing_reason": "  "},
        ):
            with self.subTest(missing=bad_missing):
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(bad_missing, candidate)
                self.assertEqual(ctx.exception.code, "UNREACHABLE_STATUS")

    def test_missing_required_evidence_rejected_for_non_missing_rows(self) -> None:
        candidate = _valid_candidate()
        required_fields = (
            "distro_id",
            "version",
            "source",
            "kernel_profile",
            "cpu_cores",
            "ram_mib",
            "host_page_size",
            "guest_page_size",
            "entry_mode",
            "init_mode",
            "evidence_id",
            "app_entry_evidence",
            "probe_source",
            "capabilities",
            "independent_workload_flags",
        )
        for field in required_fields:
            with self.subTest(missing_field=field):
                row = _valid_row(candidate)
                del row[field]
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "MISSING_REQUIRED_EVIDENCE")

        for bad_override in (
            {"kernel_profile": "custom-arm64"},
            {"cpu_cores": 0},
            {"cpu_cores": True},
            {"ram_mib": -256},
            {"guest_page_size": 0},
        ):
            with self.subTest(invalid_evidence=bad_override):
                row = _valid_row(candidate, **bad_override)
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "MISSING_REQUIRED_EVIDENCE")

        for cap_key in ("offline", "online", "docker", "system_policy", "cli_desktop"):
            with self.subTest(missing_capability=cap_key):
                row = _valid_row(candidate)
                caps = dict(row["capabilities"])  # type: ignore[arg-type]
                del caps[cap_key]
                row["capabilities"] = caps
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.validate_matrix_row(row, candidate)
                self.assertEqual(ctx.exception.code, "MISSING_REQUIRED_EVIDENCE")


def _required_eight_rows(candidate: dict[str, object]) -> list[dict[str, object]]:
    specs = [
        ("debian", "full-smp-arm64", "13"),
        ("ubuntu", "full-smp-arm64", "24.04"),
        ("alpine", "fast-up-arm64", "3.21"),
        ("arch", "full-smp-arm64", "2026-10"),
        ("almalinux", "full-smp-arm64", "9"),
        ("rocky", "full-smp-arm64", "9"),
        ("fedora", "full-smp-arm64", "45"),
        ("opensuse", "full-smp-arm64", "16.1"),
    ]
    return [
        _valid_row(candidate, distro_id=distro, kernel_profile=profile, version=version)
        for distro, profile, version in specs
    ]


class FreezeMatrixTest(unittest.TestCase):
    def test_rejects_duplicate_distro_profile_row(self) -> None:
        candidate = _valid_candidate()
        rows = _required_eight_rows(candidate)
        rows.append(_valid_row(candidate, distro_id="debian", kernel_profile="full-smp-arm64"))
        with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
            matrix_freeze.freeze_matrix(candidate, rows)
        self.assertEqual(ctx.exception.code, "DUPLICATE_MATRIX_ROW")

    def test_rejects_missing_any_required_catalog_row(self) -> None:
        candidate = _valid_candidate()
        base_rows = _required_eight_rows(candidate)
        for idx in range(len(base_rows)):
            missing_key = (base_rows[idx]["distro_id"], base_rows[idx]["kernel_profile"])
            with self.subTest(missing=missing_key):
                subset = [row for j, row in enumerate(base_rows) if j != idx]
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.freeze_matrix(candidate, subset)
                self.assertEqual(ctx.exception.code, "MISSING_REQUIRED_CATALOG_ROW")

    def test_enforces_16kb_physical_device_gate(self) -> None:
        for status in ("MISSING", "FAIL", "BLOCKED"):
            with self.subTest(physical_16384=status):
                candidate = _valid_candidate(physical_16384_device_status=status)
                rows = _required_eight_rows(candidate)
                frozen = matrix_freeze.freeze_matrix(candidate, rows)
                self.assertFalse(frozen["signoff_16kb_allowed"])
                self.assertFalse(frozen["public_default_uml_allowed"])
                with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
                    matrix_freeze.freeze_matrix(candidate, rows, claim_16kb_signoff=True)
                self.assertEqual(ctx.exception.code, "PHYSICAL_16KB_UNVERIFIED")

        passed_candidate = _valid_candidate(physical_16384_device_status="PASS")
        passed_rows = _required_eight_rows(passed_candidate)
        frozen_passed = matrix_freeze.freeze_matrix(passed_candidate, passed_rows, claim_16kb_signoff=True)
        self.assertTrue(frozen_passed["signoff_16kb_allowed"])

    def test_produces_deterministic_frozen_matrix_with_optional_alpine_full_and_sections(self) -> None:
        candidate = _valid_candidate()
        rows = _required_eight_rows(candidate)
        rows.append(
            _valid_row(
                candidate,
                distro_id="alpine",
                kernel_profile="full-smp-arm64",
                version="3.21",
                status="PARTIAL",
                effective_scope="4 KB QA optional full profile",
                limitations=["optional recommendation pending Wave 3 check"],
            )
        )
        rows[-2] = _valid_row(
            candidate,
            distro_id="opensuse",
            kernel_profile="full-smp-arm64",
            version="16.1",
            status="PARTIAL",
            effective_scope="4 KB QA zypper signed ops without SELinux",
            limitations=["SELinux kernel config missing"],
        )

        sections = {
            "apk_16kb_alignment": {"zipalign_16kb": "PASS", "physical_16kb": "MISSING"},
            "fault_and_compat": {"seedless_reboot": "PASS", "legacy_qemu_read": "PASS"},
            "multi_instance": {"isolated_pair": "PASS"},
            "perf_summary": {"debian_cold_p50_ms": 14200, "alpine_fast_p50_ms": 3100},
            "wave3_handoff": {"fast_candidate": "alpine/fast-up-arm64", "full_candidates": ["debian/full-smp-arm64"]},
            "wave4_handoff": {"native_init_verified": ["debian", "ubuntu", "fedora", "opensuse"]},
        }

        frozen_a = matrix_freeze.freeze_matrix(candidate, rows, **sections)
        frozen_b = matrix_freeze.freeze_matrix(candidate, list(reversed(rows)), **sections)

        self.assertEqual(frozen_a["schema_version"], 1)
        self.assertEqual(len(frozen_a["matrix_digest"]), 64)
        self.assertEqual(frozen_a["matrix_digest"], frozen_b["matrix_digest"])
        self.assertEqual(
            [(r["distro_id"], r["kernel_profile"]) for r in frozen_a["rows"]],
            [
                ("debian", "full-smp-arm64"),
                ("ubuntu", "full-smp-arm64"),
                ("alpine", "fast-up-arm64"),
                ("alpine", "full-smp-arm64"),
                ("arch", "full-smp-arm64"),
                ("almalinux", "full-smp-arm64"),
                ("rocky", "full-smp-arm64"),
                ("fedora", "full-smp-arm64"),
                ("opensuse", "full-smp-arm64"),
            ],
        )
        self.assertEqual(
            frozen_a["status_counts"],
            {"PASS": 7, "PARTIAL": 2, "FAIL": 0, "BLOCKED": 0, "MISSING": 0, "total": 9},
        )
        for key, value in sections.items():
            self.assertEqual(frozen_a[key], value)


class MarkdownRenderAndCliTest(unittest.TestCase):
    def test_render_markdown_table_covers_all_statuses_and_escapes_pipes(self) -> None:
        candidate = _valid_candidate()
        rows = _required_eight_rows(candidate)
        rows[4] = _valid_row(
            candidate,
            distro_id="almalinux",
            kernel_profile="full-smp-arm64",
            version="9",
            status="PARTIAL",
            effective_scope="4 KB QA offline + online | no SELinux",
            limitations=["SELinux kernel config absent"],
        )
        rows[5] = _valid_row(
            candidate,
            distro_id="rocky",
            kernel_profile="full-smp-arm64",
            version="9",
            status="BLOCKED",
            upstream_or_capability_blocker="mirror timeout",
        )
        rows[6] = _valid_row(
            candidate,
            distro_id="fedora",
            kernel_profile="full-smp-arm64",
            version="45",
            status="FAIL",
            minimal_failure="dnf5 rc=1",
        )
        rows[7] = {
            "distro_id": "opensuse",
            "kernel_profile": "full-smp-arm64",
            "status": "MISSING",
            "missing_reason": "pending scheduled run",
        }
        frozen = matrix_freeze.freeze_matrix(candidate, rows)
        md = matrix_freeze.render_markdown_table(frozen)
        lines = [line for line in md.splitlines() if line.strip()]
        self.assertEqual(
            lines[0],
            "| 目录组合 | 实验状态 | 来源、版本与 profile | 实机包安装、停启、持久化与恢复 | 证据 ID 或未通过原因 |",
        )
        self.assertEqual(lines[1], "| --- | --- | --- | --- | --- |")
        self.assertEqual(len(lines), 10)  # header + separator + 8 rows
        self.assertIn("Debian", lines[2])
        self.assertIn("PASS", lines[2])
        self.assertIn("SELinux kernel config absent", md)
        self.assertIn("mirror timeout", md)
        self.assertIn("dnf5 rc=1", md)
        self.assertIn("pending scheduled run", md)
        # Escaped pipe inside cell content preserves 5-column Markdown structure
        self.assertIn(r"4 KB QA offline + online \| no SELinux", md)

    def test_cli_freezes_json_and_markdown_and_fails_closed_on_invalid_input(self) -> None:
        candidate = _valid_candidate()
        rows = _required_eight_rows(candidate)
        payload = {
            "candidate": candidate,
            "rows": rows,
            "apk_16kb_alignment": {"zipalign_16kb": "PASS"},
            "fault_and_compat": {"seedless_reboot": "PASS"},
            "multi_instance": {"isolated_pair": "PASS"},
            "perf_summary": {"alpine_fast_p50_ms": 3000},
            "wave3_handoff": {"fast": "alpine/fast-up-arm64"},
            "wave4_handoff": {"native_init": ["debian"]},
        }
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_path = root / "matrix-input.json"
            out_json = root / "frozen-matrix.json"
            out_md = root / "frozen-matrix.md"
            in_path.write_text(json.dumps(payload), encoding="utf-8")

            rc = matrix_freeze.main(
                ["--input", str(in_path), "--out-json", str(out_json), "--out-md", str(out_md)]
            )
            self.assertEqual(rc, 0)
            frozen_disk = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(frozen_disk["schema_version"], 1)
            self.assertEqual(frozen_disk["status_counts"]["PASS"], 8)
            self.assertFalse(frozen_disk["signoff_16kb_allowed"])
            self.assertIn("| 目录组合 |", out_md.read_text(encoding="utf-8"))

            bad_payload = copy.deepcopy(payload)
            bad_payload["claim_16kb_signoff"] = True
            bad_in = root / "bad-input.json"
            bad_json = root / "bad-out.json"
            bad_md = root / "bad-out.md"
            bad_in.write_text(json.dumps(bad_payload), encoding="utf-8")

            with contextlib.redirect_stderr(io.StringIO()):
                bad_rc = matrix_freeze.main(
                    ["--input", str(bad_in), "--out-json", str(bad_json), "--out-md", str(bad_md)]
                )
            self.assertNotEqual(bad_rc, 0)
            self.assertFalse(bad_json.exists())
            self.assertFalse(bad_md.exists())


class RunnerQaPurposeBackwardsCompatTest(unittest.TestCase):
    def test_w0207_to_w0210_cli_defaults_and_accepts_qa_purpose_w0211(self) -> None:
        cases = [
            (
                w0207,
                "w0207",
                [
                    "prog",
                    "--app-apk", "a.apk",
                    "--test-apk", "t.apk",
                    "--arch-tar", "arch.tar.gz",
                    "--sandbox-probe", "probe",
                    "--evidence-dir", "out",
                ],
            ),
            (
                w0208,
                "w0208",
                [
                    "prog",
                    "--apk", "a.apk",
                    "--test-apk", "t.apk",
                    "--seed", "seed.tar.xz",
                    "--out", "out",
                ],
            ),
            (
                w0209,
                "w0209",
                [
                    "prog",
                    "--apk", "a.apk",
                    "--test-apk", "t.apk",
                    "--seed", "seed.tar.xz",
                    "--out", "out",
                ],
            ),
            (
                w0210,
                "w0210",
                [
                    "prog",
                    "--apk", "a.apk",
                    "--test-apk", "t.apk",
                    "--seed", "seed.tar.xz",
                    "--out", "out",
                ],
            ),
        ]

        for module, default_purpose, base_argv in cases:
            with self.subTest(runner=module.__name__, mode="default"):
                captured: dict[str, object] = {}

                def _capture(ns: object) -> int:
                    captured["ns"] = ns
                    return 0

                with mock.patch.object(sys, "argv", base_argv), mock.patch.object(module, "run", side_effect=_capture):
                    rc = module.main()
                self.assertEqual(rc, 0)
                self.assertEqual(getattr(captured["ns"], "qa_purpose"), default_purpose)

            with self.subTest(runner=module.__name__, mode="w0211"):
                captured = {}

                def _capture_override(ns: object) -> int:
                    captured["ns"] = ns
                    return 0

                override_argv = base_argv + ["--qa-purpose", "w0211"]
                with mock.patch.object(sys, "argv", override_argv), mock.patch.object(module, "run", side_effect=_capture_override):
                    rc = module.main()
                self.assertEqual(rc, 0)
                self.assertEqual(getattr(captured["ns"], "qa_purpose"), "w0211")

    def test_w0207_to_w0210_run_resolves_w0211_target_and_package_check(self) -> None:
        class _StopAfterCheck(RuntimeError):
            pass

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app_apk = root / "app.apk"
            test_apk = root / "test.apk"
            app_apk.write_bytes(b"app-apk-bytes")
            test_apk.write_bytes(b"test-apk-bytes")
            seed = root / "seed.tar.xz"
            seed.write_bytes(b"seed-bytes")
            guest = root / "guest.sh"
            guest.write_bytes(b"#!/bin/sh\necho ok\n")
            fake_proof = {
                "app_apk": {"sha256": _hex("1", 64)},
                "test_apk": {"sha256": _hex("2", 64)},
            }
            fake_facts = {"host_page_size": 4096, "abi": "arm64-v8a", "is_emulator": False}

            # W02·07 resolves qa.w0211 target
            probe = root / "probe"
            probe.write_bytes(b"\x7fELF\x02\x01" + b"\x00" * 12 + b"\xb7\x00" + b"\x00" * 16)
            w0207_ns = mock.Mock(
                adb=None,
                serial=None,
                device_alias="device-4k",
                app_apk=app_apk,
                test_apk=test_apk,
                arch_tar=seed,
                sandbox_probe=probe,
                evidence_dir=root / "out-07",
                qa_purpose="w0211",
            )
            seen_07: list[qa.QaTargetSpec] = []

            def _verify_07(_a: Path, _t: Path, target: qa.QaTargetSpec) -> dict[str, object]:
                seen_07.append(target)
                raise _StopAfterCheck()

            with (
                mock.patch.object(w0207, "load_snapshot_lock", return_value={"snapshot_id": "2026-10", "artifact": {"file_name": "a.tar.gz", "size_bytes": 10, "sha256": _hex("a", 64)}, "pgp_verification": {}}),
                mock.patch.object(w0207, "require_pinned_archive"),
                mock.patch.object(w0207.qa, "verify_qa_apk_pair", side_effect=_verify_07),
            ):
                with self.assertRaises(_StopAfterCheck):
                    w0207.run(w0207_ns)
            self.assertEqual(seen_07[0].app_package, "io.github.nyzeep.orchestella.qa.w0211")

            # W02·08, W02·09, W02·10 resolve qa.w0211 and pass expected=target.app_package to require_qa_package
            for label, mod, extra_patches in (
                (
                    "w0208",
                    w0208,
                    {
                        "lock_fn": ("load_lock", {"version": "9", "artifact": {"file_name": "s.tar.xz", "size_bytes": 10, "sha256": _hex("a", 64)}}),
                        "resolve_device": None,
                        "extra_ns": {"distro": "almalinux", "serial": None, "device_alias": "device-4k"},
                    },
                ),
                (
                    "w0209",
                    w0209,
                    {
                        "lock_fn": ("load_lock", {"version": "45", "artifact": {"file_name": "s.tar.xz", "size_bytes": 10, "sha256": _hex("a", 64)}}),
                        "resolve_device": ("resolve_device", ("device-serial", "device-4k")),
                        "extra_ns": {"device": None, "device_alias": "device-4k"},
                    },
                ),
                (
                    "w0210",
                    w0210,
                    {
                        "lock_fn": ("load_lock", {"version": "16.1", "artifact": {"file_name": "s.tar.xz", "size_bytes": 10, "sha256": _hex("a", 64)}}),
                        "resolve_device": ("resolve_device", ("device-serial", "device-4k")),
                        "extra_ns": {"device": None, "device_alias": "device-4k", "skip_install": True, "clean_install": False},
                    },
                ),
            ):
                with self.subTest(runner=label):
                    out_dir = root / f"out-{label}"
                    ns = mock.Mock(
                        adb=None,
                        apk=app_apk,
                        test_apk=test_apk,
                        seed=seed,
                        guest_script=guest,
                        out=out_dir,
                        skip_saf=False,
                        qa_purpose="w0211",
                        **extra_patches["extra_ns"],
                    )
                    installed_w0211 = [
                        "io.github.nyzeep.orchestella.qa.w0211",
                        f"io.github.nyzeep.orchestella.qa.{label}",
                    ]
                    seen_targets: list[qa.QaTargetSpec] = []

                    def _verify_installed(_adb: object, *, target: qa.QaTargetSpec, **_kw: object) -> None:
                        seen_targets.append(target)
                        raise _StopAfterCheck()

                    lock_name, lock_val = extra_patches["lock_fn"]
                    stack = contextlib.ExitStack()
                    with stack:
                        stack.enter_context(mock.patch.object(mod, lock_name, return_value=lock_val))
                        stack.enter_context(mock.patch.object(mod, "require_pinned_seed"))
                        stack.enter_context(mock.patch.object(mod.qa, "verify_qa_apk_pair", return_value=fake_proof))
                        stack.enter_context(mock.patch.object(mod.provenance, "extract_apk_builtin_payload_digests", return_value={}))
                        stack.enter_context(mock.patch.object(mod.previous, "_collect_device_facts", return_value=dict(fake_facts)))
                        stack.enter_context(mock.patch.object(mod.previous, "_check_residual_processes", return_value=[]))
                        stack.enter_context(mock.patch.object(mod, "list_qa_packages", return_value=installed_w0211))
                        stack.enter_context(mock.patch.object(mod.qa, "verify_installed_qa_candidate", side_effect=_verify_installed))
                        if extra_patches["resolve_device"] is None:
                            stack.enter_context(mock.patch.object(mod.qa, "resolve_unique_device", return_value="device-serial"))
                        else:
                            rd_name, rd_val = extra_patches["resolve_device"]
                            stack.enter_context(mock.patch.object(mod, rd_name, return_value=rd_val))
                            stack.enter_context(mock.patch.object(mod, "snapshot_panel_settings", return_value={}))
                            stack.enter_context(mock.patch.object(mod, "ensure_panel_awake", return_value={}))
                            stack.enter_context(mock.patch.object(mod, "restore_panel_settings"))
                        with self.assertRaises(_StopAfterCheck):
                            mod.run(ns)

                    self.assertEqual(seen_targets[0].app_package, "io.github.nyzeep.orchestella.qa.w0211")
                    receipt = json.loads((out_dir / "summary.json").read_text(encoding="utf-8"))
                    self.assertEqual(receipt["qa_package"], "io.github.nyzeep.orchestella.qa.w0211")
                    self.assertEqual(
                        receipt["qa_sibling_packages"],
                        [f"io.github.nyzeep.orchestella.qa.{label}"],
                    )

    def test_review_hardening_rejects_bad_alias_case_dupes_dirty_and_failing_pass_caps(self) -> None:
        bad_alias = _valid_candidate(device_alias="bad alias/with space")
        with self.assertRaises(matrix_freeze.MatrixFreezeError) as ctx:
            matrix_freeze.validate_candidate_freeze(bad_alias)
        self.assertEqual(ctx.exception.code, "INVALID_DEVICE_ALIAS")

        dirty_cand = _valid_candidate(studio_dirty=True)
        with self.assertRaises(matrix_freeze.MatrixFreezeError) as dirty_ctx:
            matrix_freeze.freeze_matrix(dirty_cand, _required_eight_rows(dirty_cand))
        self.assertEqual(dirty_ctx.exception.code, "DIRTY_CANDIDATE_FORBIDDEN")

        cand = _valid_candidate()
        rows = _required_eight_rows(cand)
        dup_case = dict(rows[0])
        dup_case["distro_id"] = "Debian"
        with self.assertRaises(matrix_freeze.MatrixFreezeError) as dup_ctx:
            matrix_freeze.freeze_matrix(cand, rows + [dup_case])
        self.assertEqual(dup_ctx.exception.code, "DUPLICATE_MATRIX_ROW")

        bad_cap_row = dict(rows[0])
        bad_cap_row["capabilities"] = dict(rows[0]["capabilities"], online="FAIL: mirror blocked")
        with self.assertRaises(matrix_freeze.MatrixFreezeError) as cap_ctx:
            matrix_freeze.validate_matrix_row(bad_cap_row, cand)
        self.assertEqual(cap_ctx.exception.code, "UNREACHABLE_STATUS")

        cand_16k = _valid_candidate(physical_16384_device_status="PASS")
        frozen_16k = matrix_freeze.freeze_matrix(cand_16k, _required_eight_rows(cand_16k))
        self.assertTrue(frozen_16k["signoff_16kb_allowed"])
        self.assertFalse(frozen_16k["public_default_uml_allowed"])

        with self.assertRaises(matrix_freeze.MatrixFreezeError) as sec_ctx:
            matrix_freeze.freeze_matrix(cand, rows, require_evidence_sections=True)
        self.assertEqual(sec_ctx.exception.code, "MISSING_REQUIRED_EVIDENCE")


if __name__ == "__main__":
    unittest.main()
