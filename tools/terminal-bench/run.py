#!/usr/bin/env python3
"""Host-side gate for the debug terminal frame benchmark (OE_BENCH).

One command: install the debug APK, launch ``TerminalBenchActivity``, collect the
``OE_BENCH`` logcat lines, compare them with the captured baseline bucket and
exit with a verdict. Only ``adb`` and the Python standard library are used.

Exit codes:

* ``0`` - every fixture is within the thresholds, or there is nothing to judge
  (missing baseline bucket / missing baseline fixture);
* ``1`` - at least one fixture regressed;
* ``2`` - environment or harness failure (no adb, no device, install failed,
  benchmark timeout, activity reported an error), or a missing/unusable
  baseline when ``--require-baseline`` is set (``BASELINE_PENDING``).

The measurements themselves are produced on a device by the debug activity.
This script never invents numbers. ``--dry-run`` needs neither adb nor an APK
and is the offline acceptance path.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import secrets
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

EXIT_OK = 0
EXIT_REGRESSION = 1
EXIT_ENV = 2

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
DEFAULT_BASELINE = SCRIPT_DIR / "baseline.json"
DEFAULT_APK = (
    REPO_ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
)
DEFAULT_PACKAGE = "io.github.nyzeep.orchestella"
# The debug activity keeps its namespace class name in every channel build; only
# the package (applicationId) carries the dev/qa suffix. ``am start`` resolves a
# leading-dot component against the applicationId, so a channel build has to be
# addressed by the fully qualified class (release builds accepted either form).
ACTIVITY_CLASS = "io.github.nyzeep.orchestella.bench.TerminalBenchActivity"
DEFAULT_TIMEOUT_SECONDS = 240.0
POLL_INTERVAL_SECONDS = 2.0
QUICK_COMMAND_TIMEOUT_SECONDS = 30.0
INSTALL_TIMEOUT_SECONDS = 300.0

SCHEMA = "terminal-bench-baseline-v1"
AB_SCHEMA = "terminal-bench-ab-v1"
AB_EVIDENCE_FILENAME = "ab-evidence.json"
OFFLINE_BASELINE_SOURCE = "legacy-logcat"
FIXTURES = ("flood_seq", "flood_color", "scroll_2000", "type_100", "resize_font")
FIXTURE_CHOICES = ("all",) + FIXTURES + ("grapheme_scroll",)
RENDERERS = ("textview", "canvas")
DEFAULT_AB_PAIRS = 2
REFRESH_TOLERANCE_HZ = 0.5
MAX_BATTERY_SPREAD_C = 2.0
POWER_SOURCES = ("ac", "dock", "usb", "wireless")

DEFAULT_THRESHOLDS = {
    "p95MaxRegressionRatio": 0.15,
    "jankyMaxRegressionPoints": 5.0,
    "fpsMaxDrop": 3.0,
}

ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
ALIAS_RE = re.compile(r"[A-Za-z0-9._-]{1,48}")
IPV4_LITERAL_RE = re.compile(r"(?:[0-9]{1,3}\.){3}[0-9]{1,3}")
PACKAGE_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
ISOLATED_PACKAGE_RE = re.compile(rf"{re.escape(DEFAULT_PACKAGE)}\.(?:dev|qa\.[a-z0-9]{{1,32}})")
SHA256_RE = re.compile(r"[0-9a-f]{64}")
RUN_TOKEN_RE = re.compile(r"[0-9a-f]{32}")
UTC_TIMESTAMP_RE = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
APK_PATH_RE = re.compile(r"package:(/[A-Za-z0-9./_~+=-]+\.apk)")
SYNTHETIC_LOG_MARKER = "synthetic replay fixture; no device measurements"
BRIEF_RE = re.compile(
    r"^(?P<level>[VDIWEFA])/(?P<tag>[^(]+?)\s*\(\s*(?P<pid>\d+)\s*\):\s?(?P<message>.*)$"
)
# Underscore is a word character, so this never matches OE_BENCH_DONE / OE_BENCH_ERROR.
RESULT_TAG_RE = re.compile(r"\bOE_BENCH\b")
DONE_TAG = "OE_BENCH_DONE"
ERROR_TAG = "OE_BENCH_ERROR"

# Metrics written into a captured bucket, in diff order.
CAPTURE_FIELDS = (
    "frames",
    "janky",
    "p50",
    "p95",
    "p99",
    "max",
    "fps",
    "javaKb",
    "nativeKb",
    "jankyRatio",
    "maxConsecutiveJanky",
    "frameBudgetMs",
    "pssKb",
)
# Extra diagnostics kept for humans; never used by the regression rules.
EXTRA_FIELDS = (
    "cols",
    "rows",
    "historyRows",
    "refreshHz",
    "durationMs",
    "drawP95",
    "layoutP95",
    "dropped",
)


class BenchError(Exception):
    """A failure that maps to exit code 2 with a stable ASCII token."""

    def __init__(self, token: str, detail: str | None = None) -> None:
        super().__init__(token)
        self.token = token
        self.detail = detail


# --- parsing -----------------------------------------------------------------


def parse_logcat(text: str, *, run_token: str | None = None) -> dict:
    """Parse ``adb logcat -d -v brief`` output into fixtures, errors and DONE.

    Tolerates CRLF (adb on Windows), CR-only line endings and ANSI color codes.
    Lines outside the brief format are ignored. ``OE_BENCH_DONE`` and
    ``OE_BENCH_ERROR`` are matched as whole tags, never as fixture results.
    """
    results: dict[str, dict] = {}
    errors: list[dict] = []
    duplicates: set[str] = set()
    tokens: set[str | None] = set()
    pids: set[str] = set()
    done_count = 0
    done_payload: dict = {}
    result_after_done = False
    for raw_line in text.replace("\r\n", "\n").replace("\r", "\n").split("\n"):
        line = ANSI_RE.sub("", raw_line).rstrip()
        if not line:
            continue
        match = BRIEF_RE.match(line)
        if match is None:
            continue
        tag = match.group("tag").strip()
        if tag not in (DONE_TAG, ERROR_TAG) and not is_result_tag(tag):
            continue
        message = match.group("message").strip()
        payload = _parse_object(message) or {}
        token = payload.get("runToken")
        if run_token is not None and token != run_token:
            continue
        tokens.add(token if isinstance(token, str) else None)
        pids.add(match.group("pid"))
        if tag == DONE_TAG:
            done_count += 1
            done_payload = payload
            continue
        if tag == ERROR_TAG:
            errors.append(payload or {"error": message})
            continue
        fixture = payload.get("fixture")
        if not isinstance(fixture, str):
            continue
        if "error" in payload:
            errors.append(payload)
            continue
        if fixture in results:
            duplicates.add(fixture)
        result_after_done |= done_count > 0
        results[fixture] = payload
    return {
        "results": results, "errors": errors, "done": done_count > 0,
        "complete": done_count == 1 and done_payload.get("ok") is True and not result_after_done,
        "donePayload": done_payload,
        "duplicates": duplicates, "tokens": tokens, "pids": pids, "doneCount": done_count,
    }


def _parse_object(message: str) -> dict | None:
    try:
        payload = json.loads(message)
    except (ValueError, RecursionError):
        return None
    return payload if isinstance(payload, dict) else None


def is_result_tag(tag: str) -> bool:
    """True only for the exact ``OE_BENCH`` tag, not for its DONE/ERROR children."""
    return RESULT_TAG_RE.fullmatch(tag.strip()) is not None


# --- baseline ----------------------------------------------------------------


def default_baseline() -> dict:
    return {
        "schema": SCHEMA,
        "status": "pending-device",
        "capturedAt": None,
        "thresholds": dict(DEFAULT_THRESHOLDS),
        "buckets": {},
    }


def load_baseline(path: Path, *, create: bool) -> dict:
    if not path.is_file():
        if create:
            return default_baseline()
        raise BenchError("BASELINE_MISSING", f"baseline not found: {path}")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except OSError as error:
        raise BenchError("BASELINE_INVALID", f"{path}: {error}") from None
    except (ValueError, RecursionError) as error:
        raise BenchError("BASELINE_INVALID", f"{path}: {error}") from None
    if not isinstance(data, dict):
        raise BenchError("BASELINE_INVALID", f"{path}: top level is not an object")
    if data.get("schema") != SCHEMA:
        raise BenchError(
            "BASELINE_INVALID",
            f"{path}: schema is {data.get('schema')!r}, expected {SCHEMA!r}",
        )
    buckets = data.setdefault("buckets", {})
    if not isinstance(buckets, dict):
        raise BenchError("BASELINE_INVALID", f"{path}: buckets is not an object")
    data["thresholds"] = merged_thresholds(data.get("thresholds"))
    return data


def merged_thresholds(raw: object) -> dict:
    merged = dict(DEFAULT_THRESHOLDS)
    if isinstance(raw, dict):
        for key in DEFAULT_THRESHOLDS:
            value = _number(raw.get(key))
            if value is not None:
                merged[key] = value
    return merged


def require_captured_baseline(baseline: dict, path: Path) -> None:
    """Release gate: only a real captured bucket may satisfy ``--require-baseline``.

    ``status`` starts as ``pending-device`` and only ``--update-baseline`` writes
    ``captured``. The offline replay fixture uses ``synthetic``, so it can never
    stand in for a device baseline here.
    """
    if baseline.get("synthetic"):
        raise BenchError(
            "BASELINE_PENDING",
            f"{path}: synthetic replay fixture; "
            "--require-baseline needs a captured device baseline",
        )
    status = baseline.get("status")
    buckets = baseline.get("buckets") or {}
    if status == "captured" and any(
        isinstance(bucket, dict) and bucket.get("source") != OFFLINE_BASELINE_SOURCE
        for bucket in buckets.values()
    ):
        return
    raise BenchError(
        "BASELINE_PENDING",
        f"{path}: status={status!r} buckets={len(buckets)}; "
        "--require-baseline needs a captured device baseline "
        "(run --update-baseline on the target device first)",
    )


def bucket_key(device: str, api: int, renderer: str | None = None) -> str:
    key = f"{str(device).replace('/', '_').strip()}/{int(api)}"
    return f"{key}/{renderer}" if renderer else key


def measured_renderer(results: dict, requested: str | None) -> str | None:
    renderer = next(iter(results.values())).get("renderer")
    if any(result.get("renderer") != renderer for result in results.values()):
        raise BenchError("RENDERER_MISMATCH", "the capture mixes renderer labels")
    if renderer not in (None, *RENDERERS):
        raise BenchError("RENDERER_MISMATCH", "the capture has an unknown renderer label")
    if requested is not None and requested != (renderer or "textview"):
        raise BenchError("RENDERER_MISMATCH", f"the capture does not measure {requested}")
    return renderer


def comparison_key(buckets: dict, alias: str, api: int, renderer: str | None) -> str:
    key = bucket_key(alias, api, renderer)
    legacy = bucket_key(alias, api)
    if renderer == "textview" and key not in buckets and legacy in buckets:
        return legacy
    return key


def require_alias(value: object) -> str:
    if value is None or value == "":
        raise BenchError("ALIAS_REQUIRED", "the capture requires a stable device alias")
    if not isinstance(value, str) or not ALIAS_RE.fullmatch(value):
        raise BenchError("ALIAS_INVALID", "the alias must use 1-48 ASCII letters, digits, . _ or -")
    if IPV4_LITERAL_RE.fullmatch(value) and all(int(octet) <= 255 for octet in value.split(".")):
        raise BenchError("ALIAS_INVALID", "the stable alias cannot be an IPv4 address")
    return value


def measured_identity(
    results: dict, expected_alias: str | None, expected_api: int | None,
) -> tuple[str, int]:
    alias, api = expected_alias, expected_api
    for result in results.values():
        measured_alias = require_alias(result.get("alias"))
        measured_api = result.get("api")
        if type(measured_api) is not int or measured_api <= 0:
            raise BenchError("BENCH_NO_DEVICE_IDENTITY", "every result must report a positive integer API")
        if alias is not None and measured_alias != alias:
            raise BenchError("ALIAS_MISMATCH", "the capture disagrees with the expected device alias")
        if api is not None and measured_api != api:
            raise BenchError("API_MISMATCH", f"measured API {measured_api} != expected API {api}")
        alias, api = measured_alias, measured_api
    assert alias is not None and api is not None
    return alias, api


def utc_now() -> str:
    return (
        datetime.now(timezone.utc)
        .replace(microsecond=0)
        .isoformat()
        .replace("+00:00", "Z")
    )


def evidence_timestamp(value: object) -> str | None:
    return value if isinstance(value, str) and UTC_TIMESTAMP_RE.fullmatch(value) else None


def exported_result(result: dict) -> dict:
    """Assemble an evidence record from a result with verified fixture, alias and API."""
    record = {field: result[field] for field in ("fixture", "alias", "api")}
    record.update({
        field: result[field] for field in CAPTURE_FIELDS + EXTRA_FIELDS
        if _number(result.get(field)) is not None or (field == "pssKb" and field in result and result[field] is None)
    })
    if result.get("renderer") in RENDERERS:
        record["renderer"] = result["renderer"]
    for field, pattern in (("runToken", RUN_TOKEN_RE), ("apkSha256", SHA256_RE)):
        value = result.get(field)
        if isinstance(value, str) and pattern.fullmatch(value):
            record[field] = value
    return record


def write_json(path: Path, payload: dict, token: str) -> None:
    temporary = None
    try:
        body = json.dumps(payload, indent=2, ensure_ascii=False, allow_nan=False) + "\n"
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", newline="\n", dir=path.parent, delete=False,
        ) as stream:
            temporary = Path(stream.name)
            stream.write(body)
        temporary.replace(path)
    except (OSError, ValueError) as error:
        raise BenchError(token, f"{path}: {error}") from None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def fixture_map(bucket: object) -> dict:
    fixtures = bucket.get("fixtures") if isinstance(bucket, dict) else None
    return fixtures if isinstance(fixtures, dict) else {}


def captured_fixtures(measured: dict, provenance: dict) -> dict:
    fixtures = {}
    for fixture, result in measured.items():
        entry = {
            field: result[field]
            for field in CAPTURE_FIELDS + EXTRA_FIELDS
            if _number(result.get(field)) is not None
        }
        if entry:
            fixtures[fixture] = {**entry, **provenance}
    if not fixtures:
        raise BenchError("BENCH_NO_RESULTS", "no numeric metrics to record")
    return fixtures


def update_baselines(
    path: Path, by_renderer: dict, alias: str, api: int, *,
    dry_run: bool, provenance: dict | None = None, offline_import: bool = False,
) -> str | None:
    keys = {renderer: bucket_key(alias, api, renderer) for renderer in by_renderer}
    if dry_run:
        for key in keys.values():
            print(f"DRY_RUN baseline update skipped for bucket={key}")
        return None

    if offline_import:
        try:
            path = assert_outside_repo(path)
        except BenchError:
            raise BenchError("BASELINE_REPLAY_READONLY", "saved logs can update only a local baseline outside Git repositories") from None

    lock = path.with_name(f".{path.name}.lock")
    try:
        with lock.open("x", encoding="utf-8"):
            pass
    except OSError as error:
        raise BenchError("BASELINE_WRITE_FAILED", f"could not acquire baseline write lock: {error}") from None
    try:
        baseline = load_baseline(path, create=True)
        if baseline.get("synthetic"):
            raise BenchError("BASELINE_SYNTHETIC_READONLY", "the baseline is a synthetic replay fixture")
        buckets = baseline["buckets"]
        captured_at = utc_now()
        changes = {}
        for renderer, measured in by_renderer.items():
            key = keys[renderer]
            prior_bucket = buckets.get(key)
            previous = fixture_map(prior_bucket)
            if not offline_import and isinstance(prior_bucket, dict) and prior_bucket.get("source") == OFFLINE_BASELINE_SOURCE:
                previous = {}
            captured = captured_fixtures(measured, provenance or {})
            if renderer:
                check_bucket_refresh(previous, captured)
            bucket = {
                "alias": alias, "api": api, "capturedAt": captured_at,
                "fixtures": {**previous, **captured},
            }
            if renderer:
                bucket["renderer"] = renderer
            if offline_import:
                bucket["source"] = OFFLINE_BASELINE_SOURCE
            changes[key] = bucket
        if offline_import:
            assert_outside_repo(path)
        write_json(
            path, {**baseline, "buckets": {**buckets, **changes}, "capturedAt": captured_at, "status": "captured"},
            "BASELINE_WRITE_FAILED",
        )
    finally:
        lock.unlink(missing_ok=True)

    for key, bucket in changes.items():
        print(f"BASELINE_UPDATE bucket={key}")
        for line in baseline_diff(fixture_map(buckets.get(key)), bucket["fixtures"]) or ["  (no metric changes)"]:
            print(line)
        print(f"BASE_STATUS status=captured fixtures={len(bucket['fixtures'])}")
    print(f"WROTE_BASELINE {path}")
    return captured_at


def baseline_diff(old: dict, new: dict) -> list[str]:
    lines: list[str] = []
    for fixture in new:
        old_entry = old.get(fixture) if isinstance(old.get(fixture), dict) else {}
        new_entry = new[fixture]
        fields = [field for field in CAPTURE_FIELDS if field in old_entry or field in new_entry]
        fields += sorted((set(old_entry) | set(new_entry)) - set(CAPTURE_FIELDS))
        for field in fields:
            old_value = old_entry.get(field)
            new_value = new_entry.get(field)
            if old_value == new_value:
                continue
            suffix = ""
            if field == "p95":
                old_number = _number(old_value)
                new_number = _number(new_value)
                if old_number and new_number is not None:
                    suffix = f"  ({((new_number / old_number) - 1.0) * 100.0:+.1f}%)"
            lines.append(
                f"  {fixture}.{field}: {_show(old_value)} -> {_show(new_value)}{suffix}"
            )
    return lines


# --- comparison --------------------------------------------------------------


def evaluate(measured: dict, bucket: dict, thresholds: dict) -> dict:
    """Apply the regression rules and return per-fixture lines plus failures.

    A fixture or metric missing on the baseline side is reported but never
    fails; only a fixture with a numeric value on both sides is judged.
    """
    p95_ratio = _threshold(thresholds, "p95MaxRegressionRatio")
    janky_points = _threshold(thresholds, "jankyMaxRegressionPoints")
    fps_drop = _threshold(thresholds, "fpsMaxDrop")

    baseline_fixtures = fixture_map(bucket)

    failures: dict[str, list[str]] = {}
    lines: list[str] = []
    judged = 0
    for fixture, result in measured.items():
        base = baseline_fixtures.get(fixture)
        if not isinstance(base, dict) or not base:
            lines.append(
                f"SKIP {fixture}  {_metrics(result)} [no baseline fixture: report only]"
            )
            continue
        reasons: list[str] = []
        checked = 0

        measured_p95 = _number(result.get("p95"))
        baseline_p95 = _number(base.get("p95"))
        if measured_p95 is not None and baseline_p95 is not None:
            checked += 1
            limit = baseline_p95 * (1.0 + p95_ratio)
            if measured_p95 > limit:
                if baseline_p95 > 0:
                    change = f"{((measured_p95 / baseline_p95) - 1.0) * 100.0:+.1f}% of baseline"
                else:
                    change = "baseline is zero"
                reasons.append(
                    f"p95 {_fmt(measured_p95)} > {_fmt(limit)} "
                    f"({change}, allowed +{p95_ratio * 100.0:.1f}%)"
                )

        measured_janky = _number(result.get("janky"))
        measured_frames = _number(result.get("frames"))
        baseline_janky = _number(base.get("janky"))
        baseline_frames = _number(base.get("frames"))
        if (
            measured_janky is not None
            and measured_frames is not None
            and baseline_janky is not None
            and baseline_frames is not None
            and measured_frames > 0
            and baseline_frames > 0
        ):
            checked += 1
            measured_ratio = measured_janky / measured_frames * 100.0
            baseline_ratio = baseline_janky / baseline_frames * 100.0
            if measured_ratio > baseline_ratio + janky_points:
                reasons.append(
                    f"janky {measured_ratio:.1f}% > {baseline_ratio + janky_points:.1f}% "
                    f"(baseline {baseline_ratio:.1f}% +{janky_points:.1f}pp)"
                )

        measured_fps = _number(result.get("fps"))
        baseline_fps = _number(base.get("fps"))
        if measured_fps is not None and baseline_fps is not None:
            checked += 1
            limit = baseline_fps - fps_drop
            if measured_fps < limit:
                reasons.append(
                    f"fps {_fmt(measured_fps)} < {_fmt(limit)} "
                    f"(baseline {_fmt(baseline_fps)} -{_fmt(fps_drop)})"
                )

        if checked == 0:
            lines.append(
                f"SKIP {fixture}  {_metrics(result)} [no baseline metric: report only]"
            )
            continue

        judged += 1
        if reasons:
            failures[fixture] = reasons
            lines.append(f"FAIL {fixture}  " + "; ".join(reasons))
        else:
            lines.append(f"PASS {fixture}  {_metrics(result)}")

    return {"failures": failures, "lines": lines, "judged": judged}


def _threshold(thresholds: dict, key: str) -> float:
    value = _number(thresholds.get(key))
    return DEFAULT_THRESHOLDS[key] if value is None else value


def check_bucket_refresh(previous: dict, measured: dict) -> None:
    rates = []
    for result in (*previous.values(), *measured.values()):
        if isinstance(result, dict):
            rate = _number(result.get("refreshHz"))
            if rate is not None:
                rates.append(rate)
    if rates and max(rates) - min(rates) > REFRESH_TOLERANCE_HZ:
        raise BenchError("REFRESH_MISMATCH", "results and baseline must use the same refresh tier")


def gate_baselines(
    baseline: dict, by_renderer: dict, alias: str, api: int, *, require: bool,
) -> tuple[int, dict]:
    buckets = baseline["buckets"]
    references = {}
    judged, failures = 0, 0
    evaluated = False
    for renderer, measured in by_renderer.items():
        key = comparison_key(buckets, alias, api, renderer)
        bucket = buckets.get(key)
        print(f"BUCKET {key}")
        captured_at = bucket.get("capturedAt") if isinstance(bucket, dict) else None
        references[renderer] = {
            "bucket": key,
            "capturedAt": evidence_timestamp(captured_at) or evidence_timestamp(baseline.get("capturedAt")),
        }
        fixtures = fixture_map(bucket)
        if not fixtures:
            if require:
                raise BenchError("BASELINE_PENDING", f"no baseline fixtures for bucket {key}; run --update-baseline")
            print(f"NO_BASELINE bucket={key}")
            for fixture, result in measured.items():
                print(f"  {fixture} {_metrics(result)}")
            print("NOTE report only; no judgment")
            continue
        if require and bucket.get("source") == OFFLINE_BASELINE_SOURCE:
            raise BenchError("BASELINE_PENDING", f"bucket {key} is a local logcat import; capture it live to gate releases")
        if bucket.get("alias", alias) != alias or bucket.get("api", api) != api:
            raise BenchError("BASELINE_INVALID", f"device identity disagrees with bucket {key}")
        expected_renderer = renderer or "textview"
        if bucket.get("renderer", expected_renderer) != expected_renderer:
            raise BenchError("BASELINE_INVALID", f"renderer disagrees with bucket {key}")
        if renderer is not None:
            check_bucket_refresh(fixtures, measured)
        report = evaluate(measured, bucket, baseline["thresholds"])
        for line in report["lines"]:
            print(line)
        if require and report["judged"] < len(measured):
            raise BenchError(
                "BASELINE_PENDING",
                f"only {report['judged']}/{len(measured)} fixtures have baseline metrics; "
                f"capture every fixture for bucket {key} before gating",
            )
        evaluated = True
        judged += report["judged"]
        failures += len(report["failures"])
    if failures:
        print(f"RESULT=REGRESSION failures={failures}")
        return EXIT_REGRESSION, references
    if evaluated:
        print(f"RESULT=PASS judged={judged}")
    return EXIT_OK, references


# --- paired comparison -------------------------------------------------------


def pair_order(index: int) -> tuple[str, str]:
    return RENDERERS if index % 2 == 0 else RENDERERS[::-1]


def read_pair_evidence(path: Path) -> dict:
    try:
        evidence = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, RecursionError):
        raise BenchError("REPLAY_INVALID", "could not read paired evidence JSON") from None
    if not isinstance(evidence, dict) or evidence.get("schema") != AB_SCHEMA:
        raise BenchError("REPLAY_INVALID", f"paired evidence requires schema {AB_SCHEMA}")
    if evidence.get("fixture") not in FIXTURE_CHOICES:
        raise BenchError("REPLAY_INVALID", "paired evidence has an unknown fixture selection")
    package = evidence.get("package")
    if not isinstance(package, str) or not PACKAGE_RE.fullmatch(package):
        raise BenchError("REPLAY_INVALID", "paired evidence has no valid applicationId")
    return evidence


def checked_results(parsed: dict, expected: tuple[str, ...], *, require_done: bool = False) -> dict:
    if parsed["errors"]:
        print("BENCH_ERROR activity reported a benchmark failure")
        raise BenchError("BENCH_ERROR", "the activity reported a benchmark failure")
    if parsed["duplicates"] or parsed["doneCount"] > 1 or len(parsed["tokens"]) > 1:
        raise BenchError("BENCH_MIXED_RUNS", "multiple samples appear in one logcat capture")
    if require_done and len(parsed["pids"]) > 1:
        raise BenchError("BENCH_MIXED_RUNS", "benchmark sample logcat spans multiple activity processes")
    results = parsed["results"]
    if not results:
        raise BenchError("BENCH_NO_RESULTS", "no OE_BENCH result lines parsed")
    missing = [fixture for fixture in expected if fixture not in results]
    if missing:
        raise BenchError(
            "BENCH_INCOMPLETE", f"missing fixtures: {','.join(missing)} (expected {','.join(expected)})",
        )
    if require_done and (not parsed["complete"] or set(results) != set(expected)):
        raise BenchError("BENCH_INCOMPLETE", "the run requires the selected fixtures and one successful DONE")
    return results


def validate_paired_metrics(result: dict) -> float:
    p50, p95, janky_ratio, refresh, budget = (
        _number(result.get(field))
        for field in ("p50", "p95", "jankyRatio", "refreshHz", "frameBudgetMs")
    )
    frames = result.get("frames")
    legacy_janky = result.get("janky")
    streak = result.get("maxConsecutiveJanky")
    pss = result.get("pssKb")
    if (type(frames) is not int or frames <= 0
            or type(legacy_janky) is not int or not 0 <= legacy_janky <= frames
            or type(streak) is not int or not 0 <= streak <= frames
            or p50 is None or p95 is None or not 0 <= p50 <= p95
            or janky_ratio is None or not 0 <= janky_ratio <= 1
            or "pssKb" not in result or (pss is not None and (type(pss) is not int or pss <= 0))):
        raise BenchError("BENCH_INVALID_METRICS", "paired sample has missing or invalid frame/PSS metrics")
    if (refresh is None or refresh <= 0 or budget is None or budget <= 0
            or not math.isclose(budget, 1000.0 / refresh, rel_tol=0.0, abs_tol=0.01)):
        raise BenchError("REFRESH_MISMATCH", "refreshHz and frameBudgetMs must report the same frame period")
    return refresh


def validate_snapshot(snapshot: object, digest: str, api: int) -> tuple[float, tuple[str, ...], int]:
    if not isinstance(snapshot, dict) or snapshot.get("apkSha256") != digest:
        raise BenchError("APK_MISMATCH", "every snapshot must verify the same candidate APK SHA-256")
    if type(snapshot.get("api")) is not int or snapshot["api"] != api:
        raise BenchError("API_MISMATCH", "snapshot API disagrees with the selected device")
    temperature = _number(snapshot.get("batteryTempC"))
    thermal_status = snapshot.get("thermalStatus")
    if temperature is None or type(thermal_status) is not int or not 0 <= thermal_status <= 6:
        raise BenchError("THERMAL_MISMATCH", "missing or invalid battery temperature or thermal status")
    power = snapshot.get("powerSources")
    if (not isinstance(power, list) or any(source not in POWER_SOURCES for source in power)
            or len(power) != len(set(power))):
        raise BenchError("POWER_MISMATCH", "missing or invalid power sources")
    return temperature, tuple(sorted(power)), thermal_status


def candidate_results(parsed: dict, expected: tuple[str, ...], digest: str) -> dict:
    results = checked_results(parsed, expected, require_done=True)
    if parsed["donePayload"].get("apkSha256") != digest or any(
        result.get("apkSha256") != digest for result in results.values()
    ):
        raise BenchError("APK_MISMATCH", "every result and DONE must bind the Activity's candidate APK")
    return results


def validate_paired_log(
    parsed: dict, expected: tuple[str, ...], renderer: str, alias: str, api: int, digest: str,
) -> tuple[dict, list[float]]:
    results = candidate_results(parsed, expected, digest)
    if measured_renderer(results, renderer) is None:
        raise BenchError("RENDERER_MISMATCH", "every paired sample must report its renderer")
    measured_identity(results, alias, api)
    return results, [validate_paired_metrics(result) for result in results.values()]


def export_paired_logcat(parsed: dict, results: dict) -> str:
    pid, = parsed["pids"]
    done = parsed["donePayload"]
    completion = {field: done[field] for field in ("ok", "runToken", "apkSha256")}
    if done.get("requested") in FIXTURE_CHOICES:
        completion["requested"] = done["requested"]
    if type(done.get("completed")) is int and done["completed"] == len(results):
        completion["completed"] = done["completed"]
    lines = [f"I/OE_BENCH ({pid}): {json.dumps(exported_result(result))}" for result in results.values()]
    lines.append(f"I/{DONE_TAG} ({pid}): {json.dumps(completion)}")
    return "\n".join(lines) + "\n"


def check_pair_conditions(observations: list[tuple[float, tuple[str, ...], int]], rates: list[float]) -> None:
    temperatures, power_sources, thermal_statuses = zip(*observations)
    if len(set(power_sources)) != 1:
        raise BenchError("POWER_MISMATCH", "power sources changed during the paired experiment")
    if (len(set(thermal_statuses)) != 1
            or max(temperatures) - min(temperatures) > MAX_BATTERY_SPREAD_C + 1e-9):
        raise BenchError(
            "THERMAL_MISMATCH",
            f"thermal status changed or battery spread exceeded {MAX_BATTERY_SPREAD_C:g} C",
        )
    if rates and max(rates) - min(rates) > REFRESH_TOLERANCE_HZ:
        raise BenchError("REFRESH_MISMATCH", "paired samples span different refresh rates")


def paired_results(
    evidence: dict, expected: tuple[str, ...], count: int | None,
    *, expected_alias: str | None, expected_api: int | None,
) -> tuple[list[dict], dict]:
    alias = require_alias(evidence.get("alias"))
    api = evidence.get("api")
    if type(api) is not int or api <= 0 or (expected_api is not None and expected_api != api):
        raise BenchError("API_MISMATCH", "paired evidence has a missing or unexpected API")
    if expected_alias is not None and expected_alias != alias:
        raise BenchError("ALIAS_MISMATCH", "paired evidence disagrees with the requested alias")
    digest = evidence.get("apkSha256")
    if not isinstance(digest, str) or not SHA256_RE.fullmatch(digest):
        raise BenchError("APK_MISMATCH", "paired evidence requires a candidate APK SHA-256")
    runs = evidence.get("runs")
    if not isinstance(runs, list) or not runs or len(runs) % 2:
        raise BenchError("AB_ORDER_MISMATCH", "paired evidence requires two runs per pair")
    if count is not None and len(runs) != 2 * count:
        raise BenchError("AB_ORDER_MISMATCH", "evidence run count disagrees with --ab-pairs")

    pairs, exported_runs = [], []
    tokens: set[str] = set()
    refresh_rates = []
    observations = []
    for index in range(len(runs) // 2):
        pair = {}
        for offset, renderer in enumerate(pair_order(index)):
            run = runs[index * 2 + offset]
            if not isinstance(run, dict) or run.get("renderer") != renderer:
                raise BenchError("AB_ORDER_MISMATCH", "paired evidence must follow AB, BA, AB ... order")
            token, log = run.get("runToken"), run.get("logcat")
            if (not isinstance(token, str) or not RUN_TOKEN_RE.fullmatch(token)
                    or token in tokens or not isinstance(log, str)):
                raise BenchError("BENCH_MIXED_RUNS", "each paired sample needs a unique runToken and its logcat")
            tokens.add(token)
            parsed = parse_logcat(log)
            if parsed["tokens"] != {token}:
                raise BenchError("BENCH_MIXED_RUNS", "logcat is not bound to this paired sample's runToken")
            results, rates = validate_paired_log(parsed, expected, renderer, alias, api, digest)
            refresh_rates.extend(rates)
            pair[renderer] = results
            exported_run = {"renderer": renderer, "runToken": token, "logcat": export_paired_logcat(parsed, results)}
            for when in ("before", "after"):
                snapshot = run.get(when)
                conditions = validate_snapshot(snapshot, digest, api)
                observations.append(conditions)
                temperature, power, thermal = conditions
                exported_run[when] = {
                    "apkSha256": digest, "api": api, "batteryTempC": temperature,
                    "powerSources": list(power), "thermalStatus": thermal,
                }
                observed_at = evidence_timestamp(snapshot.get("observedAt"))
                if observed_at is not None:
                    exported_run[when]["observedAt"] = observed_at
            exported_runs.append(exported_run)
        pairs.append(pair)
    check_pair_conditions(observations, refresh_rates)
    exported = {
        "schema": AB_SCHEMA, "package": evidence["package"], "alias": alias, "api": api,
        "apkSha256": digest, "fixture": evidence["fixture"], "runs": exported_runs,
    }
    captured_at = evidence_timestamp(evidence.get("capturedAt"))
    if captured_at is not None:
        exported["capturedAt"] = captured_at
    return pairs, exported


def compare_pairs(pairs: list[dict], expected: tuple[str, ...]) -> dict:
    comparison = {}
    for fixture in expected:
        rows = [(pair["textview"][fixture], pair["canvas"][fixture]) for pair in pairs]
        speedups = [a["p50"] / b["p50"] for a, b in rows if b["p50"] > 0]
        reductions = [100 * (1 - b["p95"] / a["p95"]) for a, b in rows if a["p95"] > 0]
        pss_deltas = [b["pssKb"] - a["pssKb"] for a, b in rows
                      if a["pssKb"] is not None and b["pssKb"] is not None]
        streaks = [(a["maxConsecutiveJanky"], b["maxConsecutiveJanky"]) for a, b in rows]
        comparison[fixture] = {
            "pairs": len(rows),
            "p50ImprovementRatio": statistics.median(speedups) if speedups else None,
            "p95ReductionPercent": statistics.median(reductions) if reductions else None,
            "jankyReductionPoints": statistics.median(
                100 * (a["jankyRatio"] - b["jankyRatio"]) for a, b in rows
            ),
            "maxConsecutiveJanky": {
                "textview": statistics.median(a for a, _ in streaks),
                "canvas": statistics.median(b for _, b in streaks),
                "reduction": statistics.median(a - b for a, b in streaks),
            },
            "pssDeltaKb": statistics.median(pss_deltas) if pss_deltas else None,
            "pssPairs": len(pss_deltas),
        }
    return comparison


def summarize_renderers(pairs: list[dict], expected: tuple[str, ...]) -> dict:
    summaries = {}
    for renderer in RENDERERS:
        by_fixture = {}
        for fixture in expected:
            samples = [pair[renderer][fixture] for pair in pairs]
            summary = {}
            for metric in CAPTURE_FIELDS + EXTRA_FIELDS:
                values = [sample[metric] for sample in samples if _number(sample.get(metric)) is not None]
                if values:
                    # Keep historical janky/frames meaningful for v1 gates.
                    summary[metric] = sum(values) if metric in ("frames", "janky", "dropped") else statistics.median(values)
            by_fixture[fixture] = summary
        summaries[renderer] = by_fixture
    return summaries


def print_comparison(comparison: dict) -> None:
    for fixture, row in comparison.items():
        streak = row["maxConsecutiveJanky"]
        print(
            f"AB_COMPARE {fixture} pairs={row['pairs']} "
            f"p50Speedup={_show(row['p50ImprovementRatio'])}x "
            f"p95Reduction={_show(row['p95ReductionPercent'])}% "
            f"jankyReduction={_show(row['jankyReductionPoints'])}pp "
            f"maxConsecutiveJanky={_show(streak['textview'])}->{_show(streak['canvas'])} "
            f"streakReduction={_show(streak['reduction'])} "
            f"pssDeltaKb={_show(row['pssDeltaKb'])} pssPairs={row['pssPairs']}"
        )


# --- adb ---------------------------------------------------------------------


def resolve_adb(explicit: str | None) -> str:
    """``--adb`` first, then PATH, then the SDK environment roots.

    An explicit path is authoritative: a bad explicit path is an error, never a
    silent fallback. Mirrors tools/fastlane-device/run_dv01.py.
    """
    if explicit:
        candidate = Path(explicit).expanduser()
        if candidate.is_file():
            return str(candidate.resolve())
        raise BenchError("ADB_UNAVAILABLE", f"--adb is not a file: {explicit}")
    found = shutil.which("adb")
    if found:
        return found
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        root = os.environ.get(variable)
        if not root:
            continue
        for executable in ("adb", "adb.exe"):
            candidate = Path(root).expanduser() / "platform-tools" / executable
            if candidate.is_file():
                return str(candidate)
    raise BenchError(
        "ADB_UNAVAILABLE", "adb not found on PATH, $ANDROID_HOME or $ANDROID_SDK_ROOT"
    )


def resolve_apkanalyzer(explicit: str | None) -> str:
    selected = explicit or os.environ.get("APKANALYZER")
    if selected:
        candidate = Path(selected).expanduser()
        if candidate.is_file():
            return str(candidate.resolve())
        raise BenchError("APK_INSPECTOR_UNAVAILABLE", "the configured apkanalyzer is not a file")
    found = shutil.which("apkanalyzer")
    if found:
        return found
    executable = "apkanalyzer.bat" if os.name == "nt" else "apkanalyzer"
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(variable)
        if not sdk:
            continue
        tools = Path(sdk).expanduser() / "cmdline-tools"
        versions = [tools / "latest", *sorted(tools.glob("[0-9]*"), reverse=True)]
        for version in versions:
            candidate = version / "bin" / executable
            if candidate.is_file():
                return str(candidate.resolve())
    raise BenchError("APK_INSPECTOR_UNAVAILABLE", "install Android SDK Command-Line Tools or pass --apkanalyzer")


def verify_apk_manifest(apk: Path, package: str, analyzer: str) -> None:
    def manifest_value(field: str) -> str:
        try:
            result = command([analyzer, "manifest", field, str(apk)], 60.0, "APK_UNVERIFIED")
        except BenchError:
            raise BenchError("APK_UNVERIFIED", "could not run apkanalyzer for the candidate manifest") from None
        if result.returncode != 0:
            raise BenchError("APK_UNVERIFIED", "apkanalyzer could not read the candidate manifest")
        return result.stdout.strip()

    actual = manifest_value("application-id")
    if not PACKAGE_RE.fullmatch(actual) or actual != package:
        raise BenchError("APK_PACKAGE_MISMATCH", "candidate APK applicationId disagrees with --package")
    if manifest_value("debuggable") != "true":
        raise BenchError("APK_NOT_DEBUGGABLE", "candidate APK must have android:debuggable=true")


def resolve_serial(adb: str, explicit: str | None) -> str:
    """Explicit ``--serial`` / ``$ANDROID_SERIAL`` first, else the single device."""
    serial = explicit or os.environ.get("ANDROID_SERIAL") or None
    if serial:
        proc = command(
            [adb, "-s", serial, "get-state"],
            QUICK_COMMAND_TIMEOUT_SECONDS,
            "ADB_UNAVAILABLE",
        )
        if proc.returncode != 0 or proc.stdout.strip() != "device":
            raise BenchError("NO_DEVICE", "the selected adb device is unavailable")
        return serial

    proc = command([adb, "devices"], QUICK_COMMAND_TIMEOUT_SECONDS, "ADB_UNAVAILABLE")
    if proc.returncode != 0:
        raise BenchError("ADB_UNAVAILABLE", "adb devices failed")
    available: list[str] = []
    blocked: list[str] = []
    for line in proc.stdout.splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        if parts[1] == "device":
            available.append(parts[0])
        elif parts[1] in {"unauthorized", "offline", "no"}:
            blocked.append(parts[1])
    if not available:
        detail = "no device in 'device' state"
        if blocked:
            detail += "; saw " + ", ".join(blocked)
        raise BenchError("NO_DEVICE", detail)
    if len(available) > 1:
        raise BenchError(
            "NO_DEVICE",
            f"{len(available)} devices are available; pass --serial",
        )
    return available[0]


def command(cmd: list[str], timeout: float, token: str) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError:
        raise BenchError("ADB_UNAVAILABLE", f"cannot execute {cmd[0]}") from None
    except OSError as error:
        raise BenchError("ADB_UNAVAILABLE", f"cannot execute {cmd[0]}: {error}") from None
    except subprocess.TimeoutExpired:
        raise BenchError("BENCH_TIMEOUT", f"command timed out after {timeout:.0f}s")


def _device_args(adb: str, serial: str | None) -> list[str]:
    return [adb] + (["-s", serial] if serial else [])


def _combined(proc: subprocess.CompletedProcess) -> str:
    return "\n".join(part.strip() for part in (proc.stdout, proc.stderr) if part.strip())


def _device_detail(proc: subprocess.CompletedProcess, serial: str) -> str:
    detail = _combined(proc)
    return detail.replace(serial, "<serial>") if serial else detail


def install_apk(adb: str, serial: str, apk: Path, timeout: float) -> None:
    if not apk.is_file():
        raise BenchError(
            "INSTALL_FAILED",
            f"APK not found: {apk} (build :app:assembleDebug first)",
        )
    proc = command(
        _device_args(adb, serial) + ["install", "-r", "-t", str(apk)],
        timeout,
        "INSTALL_FAILED",
    )
    if proc.returncode != 0 or "Success" not in proc.stdout:
        raise BenchError("INSTALL_FAILED", _device_detail(proc, serial) or "adb install failed")
    print("INSTALL_OK")


def force_stop(adb: str, serial: str, package: str) -> None:
    """Start every run from a fresh process so the JIT and view caches match."""
    proc = command(
        _device_args(adb, serial) + ["shell", "am", "force-stop", package],
        QUICK_COMMAND_TIMEOUT_SECONDS,
        "BENCH_ERROR",
    )
    if proc.returncode != 0:
        raise BenchError("BENCH_ERROR", "am force-stop failed before benchmark launch")


def launch_activity(
    adb: str, serial: str, package: str, fixture: str, alias: str | None,
    renderer: str | None = None,
    *, run_token: str | None = None,
) -> None:
    component = f"{package}/{ACTIVITY_CLASS}"
    cmd = [adb]
    if serial:
        cmd += ["-s", serial]
    cmd += ["shell", "am", "start", "-W", "-n", component, "--es", "fixture", fixture]
    if alias:
        # The alias is what the baseline bucket may key on; Build.MODEL never leaves the device.
        cmd += ["--es", "alias", alias]
    if renderer:
        cmd += ["--es", "renderer", renderer]
    if run_token:
        cmd += ["--es", "runToken", run_token]
    proc = command(cmd, QUICK_COMMAND_TIMEOUT_SECONDS, "BENCH_ERROR")
    output = _combined(proc)
    if proc.returncode != 0 or "Error:" in output or "Exception" in output:
        raise BenchError("BENCH_ERROR", "activity launch failed: " + (_device_detail(proc, serial) or "no output"))
    print("LAUNCH_OK")


def poll_logcat(adb: str, serial: str, timeout: float, *, run_token: str | None = None) -> dict:
    """Poll ``logcat -d`` every ~2 s until DONE (or an activity error) arrives."""
    deadline = time.monotonic() + timeout
    while True:
        proc = command(
            _device_args(adb, serial)
            + [
                "logcat",
                "-d",
                "-v",
                "brief",
                "-s",
                "OE_BENCH:V",
                "OE_BENCH_DONE:V",
                "OE_BENCH_ERROR:V",
            ],
            QUICK_COMMAND_TIMEOUT_SECONDS,
            "BENCH_ERROR",
        )
        if proc.returncode != 0:
            raise BenchError("BENCH_ERROR", "adb logcat -d failed: " + _device_detail(proc, serial))
        parsed = parse_logcat(proc.stdout, run_token=run_token)
        if parsed["done"] or parsed["errors"]:
            return parsed
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise BenchError(
                "BENCH_TIMEOUT",
                f"no OE_BENCH_DONE within {timeout:.0f}s",
            )
        time.sleep(min(POLL_INTERVAL_SECONDS, remaining))


def capture_activity(
    adb: str, serial: str, package: str, fixture: str, alias: str,
    renderer: str | None, timeout: float, token: str,
) -> dict:
    force_stop(adb, serial, package)
    launch_activity(adb, serial, package, fixture, alias, renderer, run_token=token)
    return poll_logcat(adb, serial, timeout, run_token=token)


def apk_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    try:
        with path.open("rb") as candidate:
            for chunk in iter(lambda: candidate.read(1024 * 1024), b""):
                digest.update(chunk)
    except OSError:
        raise BenchError("APK_UNVERIFIED", "paired capture requires a readable candidate APK") from None
    return digest.hexdigest()


def installed_apk_sha256(adb: str, serial: str, package: str) -> str:
    prefix = _device_args(adb, serial) + ["shell"]
    paths = command(prefix + ["pm", "path", package], QUICK_COMMAND_TIMEOUT_SECONDS, "APK_UNVERIFIED")
    lines = paths.stdout.strip().splitlines()
    base = APK_PATH_RE.fullmatch(lines[0].strip()) if len(lines) == 1 else None
    if paths.returncode != 0 or base is None:
        raise BenchError("APK_UNVERIFIED", "expected one installed APK for the selected applicationId")
    hashed = command(prefix + ["sha256sum", base[1]], 60.0, "APK_UNVERIFIED")
    parts = hashed.stdout.strip().split()
    if (hashed.returncode != 0 or len(parts) != 2 or not SHA256_RE.fullmatch(parts[0])
            or parts[1].removeprefix("*") != base[1]):
        raise BenchError("APK_UNVERIFIED", "could not verify installed APK SHA-256")
    return parts[0]


def verify_installed_apk(adb: str, serial: str, package: str, digest: str) -> None:
    if installed_apk_sha256(adb, serial, package) != digest:
        raise BenchError("APK_MISMATCH", "installed APK differs from the selected candidate")


def capture_snapshot(adb: str, serial: str, package: str, digest: str) -> dict:
    verify_installed_apk(adb, serial, package, digest)
    prefix = _device_args(adb, serial) + ["shell"]
    api = command(prefix + ["getprop", "ro.build.version.sdk"], QUICK_COMMAND_TIMEOUT_SECONDS, "API_MISMATCH")
    level = api.stdout.strip()
    if api.returncode != 0 or not re.fullmatch(r"[1-9][0-9]{0,3}", level):
        raise BenchError("API_MISMATCH", "could not read the selected device API")

    thermal = command(prefix + ["dumpsys", "thermalservice"], QUICK_COMMAND_TIMEOUT_SECONDS, "THERMAL_MISMATCH")
    thermal_fields = dict(re.findall(r"^\s*([^:\r\n]+):[ \t]*([^\r\n]*)", thermal.stdout, re.MULTILINE))
    status = thermal_fields.get("Thermal Status", "").strip()
    if (thermal.returncode != 0 or not re.fullmatch(r"[0-6]", status)
            or thermal_fields.get("IsStatusOverride", "").strip() == "true"
            or thermal_fields.get("HAL Ready", "").strip() == "false"):
        raise BenchError("THERMAL_MISMATCH", "could not read an active device thermal status")

    battery = command(prefix + ["dumpsys", "battery"], QUICK_COMMAND_TIMEOUT_SECONDS, "THERMAL_MISMATCH")
    battery_fields = dict(re.findall(r"^\s*([^:\r\n]+):[ \t]*([^\r\n]*)", battery.stdout, re.MULTILINE))
    temp = battery_fields.get("temperature", "").strip()
    if battery.returncode != 0 or "UPDATES STOPPED" in battery.stdout or not re.fullmatch(r"-?[0-9]{1,4}", temp):
        raise BenchError("THERMAL_MISMATCH", "could not read an active battery temperature")
    power = []
    for source in POWER_SOURCES:
        key = f"{source.upper() if source in ('ac', 'usb') else source.title()} powered"
        value = battery_fields.get(key, "").strip()
        if source == "dock" and not value:
            continue  # Older firmware does not report a separate dock supply.
        if value not in ("true", "false"):
            raise BenchError("POWER_MISMATCH", "could not read the device power sources")
        if value == "true":
            power.append(source)
    return {
        "apkSha256": digest, "api": int(level), "batteryTempC": int(temp) / 10,
        "powerSources": power, "thermalStatus": int(status), "observedAt": utc_now(),
    }


def capture_pairs(
    adb: str, serial: str, *, package: str, fixture: str, digest: str,
    timeout: float, alias: str, api: int | None, count: int, expected: tuple[str, ...],
) -> dict:
    runs = []
    observations = []
    refresh_rates = []
    for index in range(count):
        for renderer in pair_order(index):
            print(f"AB_RUN pair={index + 1}/{count} renderer={renderer}")
            before = capture_snapshot(adb, serial, package, digest)
            if api is None:
                api = before["api"]
            observations.append(validate_snapshot(before, digest, api))
            check_pair_conditions(observations, refresh_rates)
            token = secrets.token_hex(16)
            parsed = capture_activity(adb, serial, package, fixture, alias, renderer, timeout, token)
            results, rates = validate_paired_log(parsed, expected, renderer, alias, api, digest)
            refresh_rates.extend(rates)
            after = capture_snapshot(adb, serial, package, digest)
            observations.append(validate_snapshot(after, digest, api))
            check_pair_conditions(observations, refresh_rates)
            runs.append({
                "renderer": renderer, "runToken": token, "logcat": export_paired_logcat(parsed, results),
                "before": before, "after": after,
            })
    return {
        "schema": AB_SCHEMA, "package": package, "fixture": fixture,
        "alias": alias, "api": api, "apkSha256": digest, "capturedAt": utc_now(), "runs": runs,
    }


def capture_live(
    args: argparse.Namespace, adb: str, apk: Path, timeout: float, expected: tuple[str, ...],
) -> dict:
    analyzer = resolve_apkanalyzer(args.apkanalyzer)
    # Keep the inspected bytes isolated from a concurrent rebuild of the input APK.
    with tempfile.TemporaryDirectory(prefix="terminal-bench-") as directory:
        staged = Path(directory) / "candidate.apk"
        try:
            shutil.copyfile(apk, staged)
        except OSError:
            raise BenchError("APK_UNVERIFIED", "could not stage the local candidate APK") from None
        verify_apk_manifest(staged, args.package, analyzer)
        digest = apk_sha256(staged)
        serial = resolve_serial(adb, args.serial)
        if args.model.casefold() == serial.casefold():
            raise BenchError("ALIAS_INVALID", "the stable alias cannot be the selected adb serial")
        if not args.no_install:
            install_apk(adb, serial, staged, max(INSTALL_TIMEOUT_SECONDS, timeout))
        if args.renderer == "both":
            return capture_pairs(
                adb, serial, package=args.package, fixture=args.fixture, digest=digest, timeout=timeout,
                alias=args.model, api=args.api, count=args.ab_pairs or DEFAULT_AB_PAIRS, expected=expected,
            )
        verify_installed_apk(adb, serial, args.package, digest)
        parsed = capture_activity(
            adb, serial, args.package, args.fixture, args.model, args.renderer, timeout, secrets.token_hex(16),
        )
        verify_installed_apk(adb, serial, args.package, digest)
        results = candidate_results(parsed, expected, digest)
        if measured_renderer(results, args.renderer) is None:
            raise BenchError("RENDERER_MISMATCH", "live measurements must label their renderer")
        return parsed


# --- cli ---------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Install the debug APK, run the terminal frame fixtures "
            "and gate on the baseline."
        )
    )
    parser.add_argument(
        "--require-baseline",
        action="store_true",
        help=(
            "release gate: refuse to report-only; exit 2 when the baseline is "
            "not a captured device baseline (pending-device, empty buckets, "
            "synthetic fixtures or a missing/incomplete device bucket)"
        ),
    )
    parser.add_argument(
        "--serial",
        default=None,
        help="adb serial (default: $ANDROID_SERIAL or the single device)",
    )
    parser.add_argument("--fixture", choices=FIXTURE_CHOICES, help="fixture selection (default all)")
    parser.add_argument(
        "--renderer", choices=(*RENDERERS, "both"),
        help="force a renderer or run paired AB/BA (default: activity setting)",
    )
    parser.add_argument(
        "--ab-pairs", type=int,
        help=f"AB/BA pair count for --renderer both (default {DEFAULT_AB_PAIRS}, or read from replay)",
    )
    parser.add_argument(
        "--baseline",
        default=None,
        help="baseline JSON (default: <script_dir>/baseline.json)",
    )
    parser.add_argument("--update-baseline", action="store_true")
    parser.add_argument(
        "--apk",
        default=None,
        help="debug APK (default: app/build/outputs/apk/debug/app-debug.apk)",
    )
    parser.add_argument(
        "--package",
        help="applicationId override for channel builds (or read from replay)",
    )
    parser.add_argument("--adb", default=None, help="explicit adb path")
    parser.add_argument("--apkanalyzer", help="Android SDK apkanalyzer executable for live APK verification")
    parser.add_argument(
        "--model", "--alias",
        dest="model",
        default=None,
        help=(
            "stable device alias for the bucket key and --update-baseline "
            "(never Build.MODEL or a serial)"
        ),
    )
    parser.add_argument("--api", type=int, help="expected device API, required to update the baseline")
    parser.add_argument(
        "--timeout",
        type=float,
        default=None,
        help="seconds to wait for OE_BENCH_DONE (default 240)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="no adb, no APK; print the plan and validate the baseline",
    )
    evidence = parser.add_mutually_exclusive_group()
    evidence.add_argument(
        "--logcat", default=None, help="parse a saved logcat instead of running adb"
    )
    evidence.add_argument("--replay", help="validate and compare a saved paired evidence JSON")
    parser.add_argument(
        "--json-out",
        default=None,
        help="write a result envelope to an external path (inside the repo is refused)",
    )
    parser.add_argument("--out-dir", help="write paired evidence to a new external directory")
    parser.add_argument(
        "--no-install",
        action="store_true",
        help="skip adb install (APK already on the device)",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return execute(args)
    except BenchError as error:
        print(f"ERROR={error.token}", file=sys.stderr)
        if error.detail:
            print(error.detail, file=sys.stderr)
        return EXIT_ENV


def execute(args: argparse.Namespace) -> int:
    baseline_path = Path(args.baseline).expanduser() if args.baseline else DEFAULT_BASELINE
    apk_path = Path(args.apk).expanduser() if args.apk else DEFAULT_APK
    timeout = args.timeout if args.timeout is not None else DEFAULT_TIMEOUT_SECONDS
    if not math.isfinite(timeout) or timeout <= 0:
        raise BenchError("BAD_ARGUMENT", "--timeout must be a positive number")
    evidence = read_pair_evidence(Path(args.replay).expanduser()) if args.replay else None
    if evidence is not None:
        if args.renderer not in (None, "both"):
            raise BenchError("BAD_ARGUMENT", "--replay requires --renderer both")
        args.renderer = "both"
        if args.fixture is not None and args.fixture != evidence["fixture"]:
            raise BenchError("REPLAY_INVALID", "paired evidence disagrees with --fixture")
        if args.package is not None and args.package != evidence["package"]:
            raise BenchError("REPLAY_INVALID", "paired evidence disagrees with --package")
        args.fixture, args.package = evidence["fixture"], evidence["package"]
    args.fixture = args.fixture or "all"
    args.package = args.package or DEFAULT_PACKAGE
    if not PACKAGE_RE.fullmatch(args.package):
        raise BenchError("BAD_ARGUMENT", "--package must be an Android applicationId")
    expected = FIXTURES if args.fixture == "all" else (args.fixture,)
    if args.ab_pairs is not None and (args.renderer != "both" or args.ab_pairs <= 0):
        raise BenchError("BAD_ARGUMENT", "--ab-pairs needs a positive integer and --renderer both")
    if args.renderer == "both" and args.logcat:
        raise BenchError("BAD_ARGUMENT", "paired replay needs --replay with APK and device evidence")
    if evidence is not None and args.apk and apk_sha256(apk_path) != evidence.get("apkSha256"):
        raise BenchError("APK_MISMATCH", "paired evidence disagrees with the supplied candidate APK")
    if args.require_baseline and args.update_baseline:
        raise BenchError(
            "BAD_ARGUMENT",
            "--require-baseline gates a run; it cannot be combined with --update-baseline",
        )
    if args.update_baseline:
        if not args.model:
            raise BenchError("MODEL_REQUIRED", "--update-baseline requires --model")
        if args.api is None:
            raise BenchError("API_REQUIRED", "--update-baseline requires --api")
        if args.replay and not args.dry_run:
            raise BenchError("BASELINE_REPLAY_READONLY", "use live paired capture to update renderer baselines")
    if args.api is not None and args.api <= 0:
        raise BenchError("BAD_ARGUMENT", "--api must be a positive integer")
    if args.model is not None:
        require_alias(args.model)

    baseline = load_baseline(baseline_path, create=bool(args.update_baseline))
    if args.update_baseline and baseline.get("synthetic"):
        raise BenchError(
            "BASELINE_SYNTHETIC_READONLY",
            f"{baseline_path} is the synthetic replay fixture; "
            "capture real numbers into baseline.json instead",
        )
    if args.require_baseline:
        require_captured_baseline(baseline, baseline_path)
    thresholds = baseline["thresholds"]
    json_out: Path | None = Path(args.json_out).expanduser() if args.json_out else None
    if json_out is not None:
        json_out = assert_outside_repo(json_out)
        input_paths = [baseline_path, apk_path]
        if args.replay or args.logcat:
            input_paths.append(Path(args.replay or args.logcat).expanduser())
        if any(json_out.resolve() == path.resolve() for path in input_paths):
            raise BenchError("BAD_ARGUMENT", "--json-out must be separate from the inputs")
    out_dir = Path(args.out_dir).expanduser() if args.out_dir else None
    if out_dir is not None:
        if args.renderer != "both":
            raise BenchError("BAD_ARGUMENT", "--out-dir requires a paired run")
        out_dir = assert_outside_repo(out_dir)
        if out_dir.exists():
            raise BenchError("ARTIFACT_DIRECTORY_EXISTS", "--out-dir requires a new evidence directory")

    needs_device = not (args.dry_run or args.logcat or args.replay)
    adb: str | None = None
    if needs_device:
        if not ISOLATED_PACKAGE_RE.fullmatch(args.package):
            raise BenchError("LIVE_PACKAGE_REQUIRED", "live capture requires an explicit Orchestella .dev or .qa.<purpose> --package")
        if args.model is None:
            raise BenchError("MODEL_REQUIRED", "live capture requires --alias (or --model)")
        adb = resolve_adb(args.adb)
        adb_display, serial_display = adb, "<serial>"
    elif args.dry_run:
        try:
            adb_display = resolve_adb(args.adb)
        except BenchError as error:
            adb_display = f"<{error.token}>"
        serial_display = "<serial>" if (
            args.serial or os.environ.get("ANDROID_SERIAL")
        ) else "<auto>"
    else:
        adb_display = serial_display = "not-used"

    print_plan(
        args,
        baseline_path,
        apk_path,
        baseline,
        thresholds,
        adb_display,
        serial_display,
        timeout,
    )

    if args.renderer == "both" and evidence is None:
        count = args.ab_pairs or DEFAULT_AB_PAIRS
        print(f"AB_PLAN pairs={count} order=AB/BA A=textview B=canvas")

    live_capture = capture_live(args, adb, apk_path, timeout, expected) if adb is not None else None
    if args.renderer == "both" and live_capture is not None:
        evidence = live_capture

    if evidence is not None:
        pairs, report = paired_results(
            evidence, expected, args.ab_pairs, expected_alias=args.model, expected_api=args.api,
        )
        comparison = compare_pairs(pairs, expected)
        summaries = summarize_renderers(pairs, expected)
        print_comparison(comparison)
        report.update(comparison=comparison, rendererSummaries=summaries)
        if out_dir is not None:
            assert_outside_repo(out_dir)
            try:
                out_dir.mkdir(parents=True)
            except OSError as error:
                raise BenchError("JSON_OUT_FAILED", f"could not create evidence directory: {error}") from None
            write_json(assert_outside_repo(out_dir / AB_EVIDENCE_FILENAME), report, "JSON_OUT_FAILED")
        if json_out is not None and (out_dir is None or json_out.resolve() != (out_dir / AB_EVIDENCE_FILENAME).resolve()):
            write_json(assert_outside_repo(json_out), report, "JSON_OUT_FAILED")
        alias, api = evidence["alias"], evidence["api"]
        if args.update_baseline:
            update_baselines(
                baseline_path, summaries, alias, api, dry_run=args.dry_run,
                provenance={"apkSha256": evidence["apkSha256"], "abPairs": len(pairs)},
            )
            return EXIT_OK
        status, _ = gate_baselines(baseline, summaries, alias, api, require=args.require_baseline)
        return status

    if args.logcat:
        try:
            text = Path(args.logcat).expanduser().read_text(encoding="utf-8", errors="replace")
        except OSError as error:
            raise BenchError("LOG_READ_FAILED", f"{args.logcat}: {error}") from None
        if args.update_baseline and not args.dry_run and SYNTHETIC_LOG_MARKER in text:
            raise BenchError("BASELINE_SYNTHETIC_READONLY", "the logcat file is a synthetic replay fixture")
        parsed = parse_logcat(text)
        if not parsed["done"]:
            print("WARN logcat has no OE_BENCH_DONE; comparing whatever was parsed")
    elif args.dry_run:
        replay_option = "--replay" if args.renderer == "both" else "--logcat"
        print(f"DRY_RUN no measurements (pass {replay_option} FILE to compare a saved capture)")
        return EXIT_OK
    else:
        assert live_capture is not None
        parsed = live_capture
    results = checked_results(parsed, expected)
    renderer = measured_renderer(results, args.renderer)
    device, api = measured_identity(results, args.model, args.api)
    measured = {fixture: results[fixture] for fixture in expected}
    by_renderer = {renderer: measured}
    if args.update_baseline:
        if args.logcat and renderer is not None and not args.dry_run:
            raise BenchError("BASELINE_REPLAY_READONLY", "use live capture to update renderer baselines")
        captured_at = update_baselines(
            baseline_path, by_renderer, device, api, dry_run=args.dry_run, offline_import=bool(args.logcat),
        )
        if captured_at is None:
            return EXIT_OK
        reference = {"bucket": bucket_key(device, api, renderer), "capturedAt": captured_at}
        status = EXIT_OK
    else:
        status, references = gate_baselines(
            baseline, by_renderer, device, api, require=args.require_baseline,
        )
        reference = references[renderer]
    if json_out is not None:
        exported = {fixture: exported_result(result) for fixture, result in measured.items()}
        write_json(assert_outside_repo(json_out), {**reference, "results": exported}, "JSON_OUT_FAILED")
    return status


def print_plan(
    args: argparse.Namespace,
    baseline_path: Path,
    apk_path: Path,
    baseline: dict,
    thresholds: dict,
    adb_display: str,
    serial_display: str,
    timeout: float,
) -> None:
    print(
        f"PLAN fixture={args.fixture} package={args.package} "
        f"serial={serial_display} adb={adb_display} renderer={args.renderer or 'default'}"
    )
    print(f"PLAN apk={apk_path} exists={'yes' if apk_path.is_file() else 'no'}")
    print(
        f"PLAN baseline={baseline_path} status={baseline.get('status')} "
        f"buckets={len(baseline.get('buckets') or {})}"
    )
    print(
        "PLAN thresholds "
        f"p95MaxRegressionRatio={_fmt(thresholds['p95MaxRegressionRatio'])} "
        f"jankyMaxRegressionPoints={_fmt(thresholds['jankyMaxRegressionPoints'])} "
        f"fpsMaxDrop={_fmt(thresholds['fpsMaxDrop'])}"
    )
    mode = "device"
    if args.dry_run:
        mode = "dry-run"
    elif args.replay:
        mode = "replay"
    elif args.logcat:
        mode = "logcat"
    print(f"PLAN timeout={_fmt(timeout)}s mode={mode}")


# --- formatting --------------------------------------------------------------


def _number(value: object) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    try:
        number = float(value)
    except OverflowError:
        return None
    return number if math.isfinite(number) else None


def _fmt(value: float) -> str:
    number = float(value)
    if number.is_integer():
        return str(int(number))
    return f"{number:.4f}".rstrip("0").rstrip(".")


def _show(value: object) -> str:
    number = _number(value)
    if number is not None:
        return _fmt(number)
    return "-" if value is None else str(value)


def _metrics(result: dict) -> str:
    parts = []
    for key in ("frames", "janky", "p95", "fps"):
        value = _number(result.get(key))
        if value is not None:
            parts.append(f"{key}={_fmt(value)}")
    return " ".join(parts) or "no metrics"


def assert_outside_repo(path: Path) -> Path:
    """Resolve evidence paths and refuse repository directories, including linked worktrees."""
    rejected = "write evidence outside Studio, Specs and other Git repositories"
    try:
        absolute = path.expanduser().absolute()
        resolved = absolute.resolve()
        studio = REPO_ROOT.resolve()
        specs = (REPO_ROOT.parent / "Orchestella_spec").resolve()
        for location in (absolute, resolved):
            if location.is_relative_to(studio) or location.is_relative_to(specs):
                raise BenchError("ARTIFACT_ROOT_REJECTED", rejected)
            for parent in (location, *location.parents):
                marker = parent / ".git"
                if (parent.name.casefold() == ".git" or marker.exists() or marker.is_symlink()
                        or ((parent / "HEAD").is_file() and (parent / "objects").is_dir()
                            and ((parent / "refs").is_dir() or (parent / "packed-refs").is_file()))
                        or ((parent / "gitdir").is_file() and (parent / "commondir").is_file())):
                    raise BenchError("ARTIFACT_ROOT_REJECTED", rejected)
    except (OSError, RuntimeError, ValueError):
        raise BenchError("ARTIFACT_ROOT_REJECTED", "could not resolve an external evidence path") from None
    return resolved


if __name__ == "__main__":
    sys.exit(main())
