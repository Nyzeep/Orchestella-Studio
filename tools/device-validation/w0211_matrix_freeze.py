#!/usr/bin/env python3
"""W02·11 4 KB distro matrix freeze validator and deterministic report renderer.

Uses only the Python standard library. Fail-closed on candidate identity drift,
duplicate rows, missing catalog coverage, unreachable statuses, missing required
evidence, and unverified 16 KB signoff claims.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
from typing import Any

SCHEMA_VERSION = 1
QA_PACKAGE_PREFIX = "io.github.nyzeep.orchestella.qa."
_QA_PURPOSE_RE = re.compile(r"^[a-z0-9]{1,32}$")
_DEVICE_ALIAS_RE = re.compile(r"^[A-Za-z0-9._-]{1,48}$")
_HEX40_RE = re.compile(r"^[0-9a-fA-F]{40}$")
_HEX64_RE = re.compile(r"^[0-9a-fA-F]{64}$")
_FAIL_CAPABILITY_PREFIXES = ("FAIL", "ERROR", "BLOCKED")

PHYSICAL_16384_STATUSES = frozenset({"MISSING", "PASS", "FAIL", "BLOCKED"})
MATRIX_STATUSES = frozenset({"PASS", "PARTIAL", "FAIL", "BLOCKED", "MISSING"})
MATRIX_STATUS_ORDER = ("PASS", "PARTIAL", "FAIL", "BLOCKED", "MISSING")
KERNEL_PROFILES = frozenset({"fast-up-arm64", "full-smp-arm64"})

REQUIRED_CATALOG_ROWS: tuple[tuple[str, str], ...] = (
    ("debian", "full-smp-arm64"),
    ("ubuntu", "full-smp-arm64"),
    ("alpine", "fast-up-arm64"),
    ("arch", "full-smp-arm64"),
    ("almalinux", "full-smp-arm64"),
    ("rocky", "full-smp-arm64"),
    ("fedora", "full-smp-arm64"),
    ("opensuse", "full-smp-arm64"),
)

CATALOG_DISPLAY_ORDER: tuple[tuple[str, str], ...] = (
    ("debian", "full-smp-arm64"),
    ("ubuntu", "full-smp-arm64"),
    ("alpine", "fast-up-arm64"),
    ("alpine", "full-smp-arm64"),
    ("arch", "full-smp-arm64"),
    ("almalinux", "full-smp-arm64"),
    ("rocky", "full-smp-arm64"),
    ("fedora", "full-smp-arm64"),
    ("opensuse", "full-smp-arm64"),
)
_CATALOG_ORDER_INDEX = {key: idx for idx, key in enumerate(CATALOG_DISPLAY_ORDER)}

CORE_PROMISE_KEYS = (
    "bridge_pty",
    "signed_pkg_ops",
    "confirmed_stop",
    "seedless_reboot",
    "persistent_data",
    "saf_restore",
)

REQUIRED_CAPABILITY_KEYS = (
    "offline",
    "online",
    "docker",
    "system_policy",
    "cli_desktop",
)

_IDENTITY_FIELDS = (
    "app_apk_sha256",
    "test_apk_sha256",
    "qa_package",
    "signing_cert_sha256s",
    "studio_commit",
    "device_alias",
    "host_page_size",
    "builtin_payloads_digest",
)

_REQUIRED_CANDIDATE_FIELDS = (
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


class MatrixFreezeError(ValueError):
    """Fail-closed validation error carrying a stable machine code and detail."""

    def __init__(self, code: str, detail: str) -> None:
        super().__init__(f"{code}: {detail}")
        self.code = code
        self.detail = detail


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _normalize_hex64(value: Any, field: str) -> str:
    if not isinstance(value, str) or not _HEX64_RE.fullmatch(value.strip()):
        raise MatrixFreezeError("INVALID_DIGEST_FORMAT", f"{field} must be a 64-character hex SHA-256 digest")
    return value.strip().lower()


def _normalize_signing_certs(value: Any, field: str = "signing_cert_sha256s") -> list[str]:
    if not isinstance(value, list) or not value:
        raise MatrixFreezeError("INVALID_DIGEST_FORMAT", f"{field} must be a non-empty list of 64-hex digests")
    normalized = [_normalize_hex64(item, f"{field}[{idx}]") for idx, item in enumerate(value)]
    return sorted(set(normalized))


def validate_candidate_freeze(candidate: dict[str, Any]) -> dict[str, Any]:
    """Validate and normalize the single frozen W02·11 candidate identity."""
    if not isinstance(candidate, dict):
        raise MatrixFreezeError("INVALID_CANDIDATE_FREEZE", "candidate must be a JSON object")

    for field in _REQUIRED_CANDIDATE_FIELDS:
        if field not in candidate or candidate[field] is None:
            raise MatrixFreezeError("MISSING_CANDIDATE_FIELD", f"Missing required candidate field: {field}")

    studio_commit_raw = candidate["studio_commit"]
    if not isinstance(studio_commit_raw, str) or not _HEX40_RE.fullmatch(studio_commit_raw.strip()):
        raise MatrixFreezeError("INVALID_DIGEST_FORMAT", "studio_commit must be a 40-character hex git SHA")
    studio_commit = studio_commit_raw.strip().lower()

    studio_dirty = candidate["studio_dirty"]
    if not isinstance(studio_dirty, bool):
        raise MatrixFreezeError("INVALID_CANDIDATE_FIELD", "studio_dirty must be a boolean")

    qa_package_raw = candidate["qa_package"]
    if not isinstance(qa_package_raw, str) or not qa_package_raw.startswith(QA_PACKAGE_PREFIX):
        raise MatrixFreezeError(
            "INVALID_QA_PACKAGE",
            f"qa_package must start with {QA_PACKAGE_PREFIX!r}",
        )
    purpose_suffix = qa_package_raw[len(QA_PACKAGE_PREFIX):]
    if not _QA_PURPOSE_RE.fullmatch(purpose_suffix):
        raise MatrixFreezeError(
            "INVALID_QA_PACKAGE",
            f"qa_package suffix {purpose_suffix!r} must match [a-z0-9]{{1,32}}",
        )
    qa_package = qa_package_raw

    app_apk_sha256 = _normalize_hex64(candidate["app_apk_sha256"], "app_apk_sha256")
    test_apk_sha256 = _normalize_hex64(candidate["test_apk_sha256"], "test_apk_sha256")
    signing_cert_sha256s = _normalize_signing_certs(candidate["signing_cert_sha256s"])
    builtin_payloads_digest = _normalize_hex64(candidate["builtin_payloads_digest"], "builtin_payloads_digest")

    device_alias_raw = candidate["device_alias"]
    if not isinstance(device_alias_raw, str) or not _DEVICE_ALIAS_RE.fullmatch(device_alias_raw.strip()):
        raise MatrixFreezeError(
            "INVALID_DEVICE_ALIAS",
            "device_alias must be a stable non-sensitive alias matching ^[A-Za-z0-9._-]{1,48}$",
        )
    device_alias = device_alias_raw.strip()

    host_page_size = candidate["host_page_size"]
    if not _is_strict_int(host_page_size) or host_page_size != 4096:
        raise MatrixFreezeError("INVALID_CANDIDATE_FIELD", "host_page_size must be 4096")

    physical_16384_status = candidate["physical_16384_device_status"]
    if not isinstance(physical_16384_status, str) or physical_16384_status not in PHYSICAL_16384_STATUSES:
        raise MatrixFreezeError(
            "INVALID_CANDIDATE_FIELD",
            f"physical_16384_device_status must be one of {sorted(PHYSICAL_16384_STATUSES)}",
        )

    normalized = dict(candidate)
    normalized.update(
        {
            "studio_commit": studio_commit,
            "studio_dirty": studio_dirty,
            "qa_package": qa_package,
            "app_apk_sha256": app_apk_sha256,
            "test_apk_sha256": test_apk_sha256,
            "signing_cert_sha256s": signing_cert_sha256s,
            "builtin_payloads_digest": builtin_payloads_digest,
            "device_alias": device_alias,
            "host_page_size": host_page_size,
            "physical_16384_device_status": physical_16384_status,
        }
    )
    return normalized


def _normalize_identity_value(field: str, value: Any) -> Any:
    if field in ("app_apk_sha256", "test_apk_sha256", "builtin_payloads_digest", "studio_commit"):
        return value.strip().lower() if isinstance(value, str) else value
    if field == "signing_cert_sha256s":
        if isinstance(value, list) and all(isinstance(item, str) for item in value):
            return sorted(set(item.strip().lower() for item in value))
        return value
    if field in ("qa_package", "device_alias"):
        return value.strip() if isinstance(value, str) else value
    return value


def _non_empty_text(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def _non_empty_text_or_dict(value: Any) -> bool:
    if isinstance(value, str):
        return bool(value.strip())
    if isinstance(value, dict):
        return bool(value)
    return False


def _non_empty_string_items(value: Any) -> list[str]:
    if isinstance(value, str):
        stripped = value.strip()
        return [stripped] if stripped else []
    if isinstance(value, list):
        return [item.strip() for item in value if isinstance(item, str) and item.strip()]
    return []


def _extract_promises(row: dict[str, Any]) -> dict[str, Any]:
    nested = row.get("promises")
    source = nested if isinstance(nested, dict) else {}
    extracted: dict[str, Any] = {}
    for key in CORE_PROMISE_KEYS:
        if key in source:
            extracted[key] = source[key]
        elif key in row:
            extracted[key] = row[key]
    return extracted


def validate_matrix_row(row: dict[str, Any], candidate: dict[str, Any]) -> dict[str, Any]:
    """Validate one W02·11 distro matrix row against the frozen candidate."""
    frozen_candidate = validate_candidate_freeze(candidate)
    if not isinstance(row, dict):
        raise MatrixFreezeError("MISSING_REQUIRED_EVIDENCE", "matrix row must be a JSON object")

    status = row.get("status")
    if not isinstance(status, str) or status not in MATRIX_STATUSES:
        raise MatrixFreezeError(
            "INVALID_MATRIX_STATUS",
            f"status {status!r} must be one of {sorted(MATRIX_STATUSES)}",
        )

    distro_id_raw = row.get("distro_id")
    if not _non_empty_text(distro_id_raw):
        raise MatrixFreezeError("MISSING_REQUIRED_EVIDENCE", "row missing non-empty distro_id")
    distro_id = distro_id_raw.strip().lower()
    kernel_profile_raw = row.get("kernel_profile")
    kernel_profile = kernel_profile_raw.strip().lower() if isinstance(kernel_profile_raw, str) else kernel_profile_raw
    if not isinstance(kernel_profile, str) or kernel_profile not in KERNEL_PROFILES:
        raise MatrixFreezeError(
            "MISSING_REQUIRED_EVIDENCE",
            f"row kernel_profile {kernel_profile_raw!r} must be one of {sorted(KERNEL_PROFILES)}",
        )

    for field in _IDENTITY_FIELDS:
        if field in row and row[field] is not None:
            actual = _normalize_identity_value(field, row[field])
            expected = frozen_candidate[field]
            if field == "host_page_size" and not _is_strict_int(actual):
                raise MatrixFreezeError(
                    "MIXED_CANDIDATE_IDENTITY",
                    f"row {field} {row[field]!r} does not match candidate {expected!r}",
                )
            if actual != expected:
                raise MatrixFreezeError(
                    "MIXED_CANDIDATE_IDENTITY",
                    f"row {field} {actual!r} does not match frozen candidate {expected!r}",
                )
        elif status != "MISSING":
            raise MatrixFreezeError(
                "MISSING_REQUIRED_EVIDENCE",
                f"non-MISSING row missing candidate identity field: {field}",
            )

    if status != "MISSING":
        for text_field in ("version", "entry_mode", "init_mode", "evidence_id"):
            if not _non_empty_text(row.get(text_field)):
                raise MatrixFreezeError(
                    "MISSING_REQUIRED_EVIDENCE",
                    f"row missing required evidence field: {text_field}",
                )
        for rich_field in ("source", "app_entry_evidence", "probe_source"):
            if not _non_empty_text_or_dict(row.get(rich_field)):
                raise MatrixFreezeError(
                    "MISSING_REQUIRED_EVIDENCE",
                    f"row missing required evidence field: {rich_field}",
                )
        for pos_int_field in ("cpu_cores", "ram_mib", "host_page_size", "guest_page_size"):
            val = row.get(pos_int_field)
            if not _is_strict_int(val) or val <= 0:
                raise MatrixFreezeError(
                    "MISSING_REQUIRED_EVIDENCE",
                    f"row {pos_int_field} must be a positive integer",
                )
        capabilities = row.get("capabilities")
        if not isinstance(capabilities, dict):
            raise MatrixFreezeError(
                "MISSING_REQUIRED_EVIDENCE",
                "row capabilities must be a dict with offline/online/docker/system_policy/cli_desktop",
            )
        for cap_key in REQUIRED_CAPABILITY_KEYS:
            if cap_key not in capabilities or not _non_empty_text_or_dict(capabilities[cap_key]):
                raise MatrixFreezeError(
                    "MISSING_REQUIRED_EVIDENCE",
                    f"row capabilities missing required key: {cap_key}",
                )
        flags = row.get("independent_workload_flags")
        if not isinstance(flags, (dict, list)):
            raise MatrixFreezeError(
                "MISSING_REQUIRED_EVIDENCE",
                "row missing required independent_workload_flags (dict or list)",
            )

    limitations = _non_empty_string_items(row.get("limitations"))
    blockers = _non_empty_string_items(row.get("blockers"))
    promises = _extract_promises(row)

    if status == "PASS":
        if limitations:
            raise MatrixFreezeError("UNREACHABLE_STATUS", "PASS row cannot have non-empty limitations")
        if blockers:
            raise MatrixFreezeError("UNREACHABLE_STATUS", "PASS row cannot have non-empty blockers")
        unmet = [key for key in CORE_PROMISE_KEYS if promises.get(key) is not True]
        if unmet:
            raise MatrixFreezeError(
                "UNREACHABLE_STATUS",
                f"PASS row requires all core promises to be True; unmet: {unmet}",
            )
        caps = row.get("capabilities") if isinstance(row.get("capabilities"), dict) else {}
        for cap_key, cap_val in caps.items():
            cap_status = cap_val.get("status") if isinstance(cap_val, dict) else cap_val
            if isinstance(cap_status, str):
                upper_cap = cap_status.strip().upper()
                if any(upper_cap.startswith(prefix) for prefix in _FAIL_CAPABILITY_PREFIXES):
                    raise MatrixFreezeError(
                        "UNREACHABLE_STATUS",
                        f"PASS row cannot declare failing/blocked capability {cap_key}={cap_status!r}",
                    )
    elif status == "PARTIAL":
        if not _non_empty_text(row.get("effective_scope")) or not limitations:
            raise MatrixFreezeError(
                "UNREACHABLE_STATUS",
                "PARTIAL row requires non-empty effective_scope and at least one non-empty limitation",
            )
    elif status == "FAIL":
        if not _non_empty_text_or_dict(row.get("minimal_failure")):
            raise MatrixFreezeError(
                "UNREACHABLE_STATUS",
                "FAIL row requires non-empty minimal_failure",
            )
    elif status == "BLOCKED":
        if not _non_empty_text_or_dict(row.get("upstream_or_capability_blocker")):
            raise MatrixFreezeError(
                "UNREACHABLE_STATUS",
                "BLOCKED row requires non-empty upstream_or_capability_blocker",
            )
    elif status == "MISSING":
        if not _non_empty_text(row.get("missing_reason")):
            raise MatrixFreezeError(
                "UNREACHABLE_STATUS",
                "MISSING row requires non-empty missing_reason",
            )

    normalized = dict(row)
    normalized["distro_id"] = distro_id
    normalized["kernel_profile"] = kernel_profile
    normalized["status"] = status
    if promises:
        normalized["promises"] = {key: promises.get(key) for key in CORE_PROMISE_KEYS if key in promises}
    if limitations:
        normalized["limitations"] = limitations
    if blockers:
        normalized["blockers"] = blockers
    for field in _IDENTITY_FIELDS:
        if field in row and row[field] is not None:
            normalized[field] = frozen_candidate[field]
    return normalized


def _canonical_digest(payload: dict[str, Any]) -> str:
    encoded = json.dumps(
        payload,
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=False,
        allow_nan=False,
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def _catalog_sort_key(row: dict[str, Any]) -> tuple[int, str, str]:
    pair = (str(row["distro_id"]), str(row["kernel_profile"]))
    return (_CATALOG_ORDER_INDEX.get(pair, len(CATALOG_DISPLAY_ORDER)), pair[0], pair[1])


def freeze_matrix(
    candidate: dict[str, Any],
    rows: list[dict[str, Any]],
    *,
    claim_16kb_signoff: bool = False,
    allow_dirty_candidate: bool = False,
    acr_approved: bool = False,
    notice_attribution_closed: bool = False,
    require_evidence_sections: bool = False,
    apk_16kb_alignment: dict[str, Any] | None = None,
    fault_and_compat: dict[str, Any] | None = None,
    multi_instance: dict[str, Any] | None = None,
    perf_summary: dict[str, Any] | None = None,
    wave3_handoff: dict[str, Any] | None = None,
    wave4_handoff: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Freeze the W02·11 distro matrix with full catalog, identity, and 16 KB gates."""
    frozen_candidate = validate_candidate_freeze(candidate)
    if frozen_candidate["studio_dirty"] and not allow_dirty_candidate:
        raise MatrixFreezeError(
            "DIRTY_CANDIDATE_FORBIDDEN",
            "Refusing to freeze W02·11 matrix from a dirty working tree (studio_dirty=True)",
        )
    if not isinstance(rows, list):
        raise MatrixFreezeError("MISSING_REQUIRED_CATALOG_ROW", "rows must be a list")

    for section_name, section_val in (
        ("apk_16kb_alignment", apk_16kb_alignment),
        ("fault_and_compat", fault_and_compat),
        ("multi_instance", multi_instance),
        ("perf_summary", perf_summary),
        ("wave3_handoff", wave3_handoff),
        ("wave4_handoff", wave4_handoff),
    ):
        if section_val is not None and not isinstance(section_val, dict):
            raise MatrixFreezeError("MISSING_REQUIRED_EVIDENCE", f"{section_name} must be a JSON object")
        if require_evidence_sections and section_name in (
            "apk_16kb_alignment",
            "fault_and_compat",
            "multi_instance",
            "perf_summary",
        ):
            if not isinstance(section_val, dict) or not section_val:
                raise MatrixFreezeError(
                    "MISSING_REQUIRED_EVIDENCE",
                    f"Required freeze evidence section {section_name!r} is missing or empty",
                )

    validated_rows: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str]] = set()
    for row in rows:
        validated = validate_matrix_row(row, frozen_candidate)
        key = (validated["distro_id"], validated["kernel_profile"])
        if key in seen_keys:
            raise MatrixFreezeError(
                "DUPLICATE_MATRIX_ROW",
                f"Duplicate matrix row for ({key[0]!r}, {key[1]!r})",
            )
        seen_keys.add(key)
        validated_rows.append(validated)

    missing_required = [pair for pair in REQUIRED_CATALOG_ROWS if pair not in seen_keys]
    if missing_required:
        raise MatrixFreezeError(
            "MISSING_REQUIRED_CATALOG_ROW",
            f"Missing required catalog rows: {missing_required}",
        )

    physical_16kb_passed = frozen_candidate["physical_16384_device_status"] == "PASS"
    if not physical_16kb_passed and claim_16kb_signoff:
        raise MatrixFreezeError(
            "PHYSICAL_16KB_UNVERIFIED",
            "Cannot claim 16 KB signoff when physical_16384_device_status is "
            f"{frozen_candidate['physical_16384_device_status']!r}",
        )

    sorted_rows = sorted(validated_rows, key=_catalog_sort_key)
    status_counts: dict[str, int] = {status: 0 for status in MATRIX_STATUS_ORDER}
    for row in sorted_rows:
        status_counts[row["status"]] += 1
    status_counts["total"] = len(sorted_rows)

    required_row_set = set(REQUIRED_CATALOG_ROWS)
    all_required_pass = all(
        row["status"] == "PASS"
        for row in sorted_rows
        if (row["distro_id"], row["kernel_profile"]) in required_row_set
    )
    signoff_16kb_allowed = physical_16kb_passed
    public_default_uml_allowed = bool(
        physical_16kb_passed and all_required_pass and acr_approved and notice_attribution_closed
    )

    body: dict[str, Any] = {
        "schema_version": SCHEMA_VERSION,
        "candidate": frozen_candidate,
        "signoff_16kb_allowed": signoff_16kb_allowed,
        "public_default_uml_allowed": public_default_uml_allowed,
        "status_counts": status_counts,
        "rows": sorted_rows,
        "apk_16kb_alignment": dict(apk_16kb_alignment) if apk_16kb_alignment is not None else {},
        "fault_and_compat": dict(fault_and_compat) if fault_and_compat is not None else {},
        "multi_instance": dict(multi_instance) if multi_instance is not None else {},
        "perf_summary": dict(perf_summary) if perf_summary is not None else {},
        "wave3_handoff": dict(wave3_handoff) if wave3_handoff is not None else {},
        "wave4_handoff": dict(wave4_handoff) if wave4_handoff is not None else {},
    }
    return {
        "schema_version": SCHEMA_VERSION,
        "matrix_digest": _canonical_digest(body),
        **{k: v for k, v in body.items() if k != "schema_version"},
    }


_DISTRO_DISPLAY_NAMES = {
    "debian": "Debian",
    "ubuntu": "Ubuntu",
    "alpine": "Alpine",
    "arch": "Arch ARM",
    "almalinux": "AlmaLinux",
    "rocky": "Rocky Linux",
    "fedora": "Fedora",
    "opensuse": "openSUSE Leap",
}

_PROMISE_SHORT_LABELS = (
    ("bridge_pty", "Bridge/PTY"),
    ("signed_pkg_ops", "签名包操作"),
    ("confirmed_stop", "确认停机"),
    ("seedless_reboot", "无种子重启"),
    ("persistent_data", "持久化"),
    ("saf_restore", "SAF 恢复"),
)


def _escape_md_cell(value: str) -> str:
    return value.replace("\\", "\\\\").replace("|", r"\|").replace("\r\n", " ").replace("\n", " ").strip()


def _summarize_value(value: Any) -> str:
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, dict):
        if "status" in value and "detail" in value:
            return f"{value['status']}({value['detail']})"
        if "status" in value:
            return str(value["status"])
        return json.dumps(value, sort_keys=True, ensure_ascii=False)
    return str(value)


def _format_row_combo(row: dict[str, Any]) -> str:
    distro_id = str(row.get("distro_id", ""))
    profile = str(row.get("kernel_profile", ""))
    label = _DISTRO_DISPLAY_NAMES.get(distro_id, distro_id)
    version = str(row.get("version") or "").strip()
    profile_tag = "fast" if profile == "fast-up-arm64" else ("full" if profile == "full-smp-arm64" else profile)
    if version:
        return f"{label} {version} {profile_tag}"
    return f"{label} {profile_tag}"


def _format_source_and_profile(row: dict[str, Any]) -> str:
    if row.get("status") == "MISSING":
        profile = str(row.get("kernel_profile") or "-")
        return f"profile={profile}；未执行实测"
    parts = [
        f"版本={row.get('version', '-')}",
        f"来源={_summarize_value(row.get('source', '-'))}",
        f"profile={row.get('kernel_profile', '-')}",
        f"vCPU/RAM={row.get('cpu_cores', '-')}C/{row.get('ram_mib', '-')}MiB",
        f"页={row.get('host_page_size', '-')}/{row.get('guest_page_size', '-')}",
        f"入口={row.get('entry_mode', '-')}",
        f"init={row.get('init_mode', '-')}",
    ]
    return "；".join(parts)


def _format_runtime_and_capabilities(row: dict[str, Any]) -> str:
    if row.get("status") == "MISSING":
        return "待实测"
    promises = _extract_promises(row)
    promise_parts = [
        f"{label}={'OK' if promises.get(key) is True else ('NO' if key in promises else '-')}"
        for key, label in _PROMISE_SHORT_LABELS
    ]
    caps = row.get("capabilities") if isinstance(row.get("capabilities"), dict) else {}
    cap_parts = [
        f"{cap_key}={_summarize_value(caps[cap_key])}"
        for cap_key in REQUIRED_CAPABILITY_KEYS
        if cap_key in caps
    ]
    return "；".join([", ".join(promise_parts), ", ".join(cap_parts)])


def _format_evidence_or_reason(row: dict[str, Any]) -> str:
    status = row.get("status")
    parts: list[str] = []
    evidence_id = row.get("evidence_id")
    if _non_empty_text(evidence_id):
        parts.append(f"evidence={evidence_id.strip()}")
    if status == "PARTIAL":
        parts.append(f"有效范围={str(row.get('effective_scope', '')).strip()}")
        lims = _non_empty_string_items(row.get("limitations"))
        if lims:
            parts.append(f"限制={'; '.join(lims)}")
    elif status == "FAIL":
        parts.append(f"最小失败={_summarize_value(row.get('minimal_failure', ''))}")
    elif status == "BLOCKED":
        parts.append(f"前置阻碍={_summarize_value(row.get('upstream_or_capability_blocker', ''))}")
    elif status == "MISSING":
        parts.append(f"缺口原因={str(row.get('missing_reason', '')).strip()}")
    return "；".join(parts) if parts else "-"


def render_markdown_table(frozen: dict[str, Any]) -> str:
    """Render a frozen W02·11 matrix into a Chinese execution-report Markdown table."""
    rows = frozen.get("rows") if isinstance(frozen, dict) else None
    if not isinstance(rows, list):
        raise MatrixFreezeError("INVALID_FROZEN_MATRIX", "frozen matrix must contain a rows list")

    lines = [
        "| 目录组合 | 实验状态 | 来源、版本与 profile | 实机包安装、停启、持久化与恢复 | 证据 ID 或未通过原因 |",
        "| --- | --- | --- | --- | --- |",
    ]
    for row in rows:
        cells = [
            _escape_md_cell(_format_row_combo(row)),
            _escape_md_cell(str(row.get("status", "-"))),
            _escape_md_cell(_format_source_and_profile(row)),
            _escape_md_cell(_format_runtime_and_capabilities(row)),
            _escape_md_cell(_format_evidence_or_reason(row)),
        ]
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines) + "\n"


def _atomic_write_text(path: Path, text: str) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.", suffix=".tmp", dir=str(target.parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, target)
    except BaseException:
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def freeze_matrix_document(payload: dict[str, Any]) -> dict[str, Any]:
    """Freeze a JSON document containing candidate, rows, and optional report sections."""
    if not isinstance(payload, dict):
        raise MatrixFreezeError("INVALID_INPUT_DOCUMENT", "input JSON must be an object")
    return freeze_matrix(
        payload.get("candidate"),  # type: ignore[arg-type]
        payload.get("rows"),  # type: ignore[arg-type]
        claim_16kb_signoff=bool(payload.get("claim_16kb_signoff", False)),
        apk_16kb_alignment=payload.get("apk_16kb_alignment"),
        fault_and_compat=payload.get("fault_and_compat"),
        multi_instance=payload.get("multi_instance"),
        perf_summary=payload.get("perf_summary"),
        wave3_handoff=payload.get("wave3_handoff"),
        wave4_handoff=payload.get("wave4_handoff"),
    )


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, required=True, help="input matrix JSON file")
    parser.add_argument("--out-json", type=Path, required=True, help="output frozen matrix JSON path")
    parser.add_argument("--out-md", type=Path, required=True, help="output Markdown table path")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)
    try:
        raw_text = args.input.read_text(encoding="utf-8")
        payload = json.loads(raw_text)
        frozen = freeze_matrix_document(payload)
        markdown = render_markdown_table(frozen)
        _atomic_write_text(
            args.out_json,
            json.dumps(frozen, indent=2, sort_keys=True, ensure_ascii=False, allow_nan=False) + "\n",
        )
        _atomic_write_text(args.out_md, markdown)
    except (OSError, json.JSONDecodeError, MatrixFreezeError, ValueError) as exc:
        print(str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
