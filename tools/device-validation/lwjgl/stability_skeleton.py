#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Reusable S2-R02 stability-cycle skeleton: desktop -> rotate -> multi-window -> background -> terminal.

Dry-run by default. Contains no ADB transport logic so Phase 1 stays strictly offline.
Future authorized device runs inject a Driver implementation and fail closed on any
RenderThread SIGSEGV, fatal signal, missing teardown, or out-of-order phase transition.
"""
import argparse
from dataclasses import dataclass
import json
import re

PHASES = (
    "enter_desktop",
    "rotate_landscape",
    "rotate_portrait",
    "multi_window_open",
    "multi_window_switch",
    "background_app",
    "foreground_app",
    "return_terminal",
)

CRASH_PATTERNS = (
    re.compile(r"Fatal signal \d+ \(SIG(?:SEGV|ABRT|BUS|ILL)\).*RenderThread", re.I),
    re.compile(r"backtrace:.*libhwui\.so", re.I | re.S),
    re.compile(r"TOMBSTONE|ANR in io\.github\.nyzeep\.orchestella", re.I),
)


@dataclass(frozen=True)
class PhaseResult:
    phase: str
    ok: bool
    elapsed_ms: int
    log_excerpt: str = ""
    detail: str = ""


def detect_crash_markers(log_text: str) -> list[str]:
    hits = []
    for pattern in CRASH_PATTERNS:
        m = pattern.search(log_text)
        if m:
            hits.append(m.group(0)[:160])
    return hits


def evaluate_cycle(results: list[PhaseResult], combined_log: str = "") -> dict:
    seen = [r.phase for r in results]
    crashes = detect_crash_markers(combined_log + "\n" + "\n".join(r.log_excerpt for r in results))
    if crashes:
        return dict(ok=False, reason="crash_detected", crashes=crashes, phases=seen)
    if tuple(seen) != PHASES:
        return dict(ok=False, reason="phase_sequence_mismatch", expected=list(PHASES), phases=seen)
    for r in results:
        if not r.ok:
            return dict(ok=False, reason=f"phase_failed:{r.phase}", detail=r.detail, phases=seen)
    return dict(ok=True, reason="dry_or_completed", crashes=[], phases=seen)


def dry_run_plan() -> dict:
    return dict(
        mode="dry_run",
        requiresDeviceLease=True,
        phases=list(PHASES),
        crashMarkers=[p.pattern for p in CRASH_PATTERNS],
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", action="store_true", help="print dry-run phase plan as JSON")
    args = parser.parse_args()
    print(json.dumps(dry_run_plan(), ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
