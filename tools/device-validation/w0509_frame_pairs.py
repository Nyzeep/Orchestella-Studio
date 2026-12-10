#!/usr/bin/env python3
"""Offline W05.09 paired Android UI frame diagnostics, never a release verdict.

Usage: python -B w0509_frame_pairs.py manifest.json
See test_w0509_frame_pairs.py for a small executable manifest example.
One manifest = one device boot, experiment, APK, physical display mode, source
and glass candidate. Use separate manifests for other Hz, APKs, tiers or boots.
One run = one scenario, bracketed [start_ns, end_ns) in the source clock at
frame start (do not censor slow frames finishing after end_ns). Collect five
or more alternating AB/BA pairs per scene; A=Solid, B=the stated glass tier.
S6 synthetic examples require the exact desktop QA identity known at a4c34d64.
Real S6 device-export is intentionally closed until the new isolated role has
been qualified; do not repurpose the protected W04 app. An identifier alone
neither authorizes device use nor proves runtime enrollment. setup_sha256 is a
caller-declared equality tag; setup/temperature sidecars are not verified.

gfxinfo: original text with Window:/PROFILEDATA and actual FrameInterval.
perfetto: normalized UTF-8 CSV exported from actual *app surface* FrameTimeline
rows, scoped to the package/layer; source clock ts_ns; columns in PERF_FIELDS.
duration_ns is actual app duration; jank is FrameTimeline classification, NOT
a GPU-duration or gfxinfo over-budget surrogate. interval_ns is the observed
display period for that frame, not CPU span/deadline; exclude guest streams.
The SQL export and its original trace must be archived separately for audit.
Neither CSV labels nor a hash authenticate hardware. This tool reports only
frame diagnostics: no TTFD, PSS, attribution, touch latency, guest performance,
blur compilation, runtime fallback or ticket acceptance is inferred.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import re
import sys
from fractions import Fraction
from pathlib import Path

import frame_stats

SCENES = tuple("S" + str(i) for i in range(1, 7))
# a4c34d64 app/build.gradle.kts:120,282,345,367: only the named W04
# main app registers the desktop probe. No substring match, unbound QA or future W507D.
SYNTHETIC_DESKTOP_PACKAGES = frozenset({"io.github.nyzeep.orchestella.qa.w04"})
PERF_FIELDS = ("package", "layer", "ts_ns", "duration_ns", "interval_ns", "jank")
SHA = re.compile(r"[0-9a-f]{64}")
LABEL = re.compile(r"[A-Za-z0-9_.:-]{1,120}")


def expect(ok, message):
    if not ok:
        raise ValueError(message)


def exact(obj, keys, label):
    expect(isinstance(obj, dict) and set(obj) == set(keys.split()), "invalid fields: " + label)


def natural(v):
    return type(v) is int and 0 < v < 2**63 - 1


def tag(v):
    return isinstance(v, str) and bool(LABEL.fullmatch(v))


def nearest(values, pct):
    """Nearest-rank quantile (1-based ceil), no interpolation across runs."""
    return sorted(values)[(len(values) * pct + 99) // 100 - 1]


def read_capture(root, relative, digest):
    # No absolute, parent traversal, alternate streams, UNC or reparse escape.
    expect(isinstance(relative, str) and re.fullmatch(r"[A-Za-z0-9_./-]+", relative),
           "invalid relative capture path")
    parts = relative.split("/")
    expect(all(p and p not in (".", "..") for p in parts), "invalid capture path")
    path = root.joinpath(*parts).resolve(strict=True)
    expect(path.is_relative_to(root) and path.is_file(), "capture outside run directory")
    expect(isinstance(digest, str) and SHA.fullmatch(digest), "invalid capture SHA-256")
    data = path.read_bytes()
    expect(hashlib.sha256(data).hexdigest() == digest, "capture SHA-256 mismatch")
    return data.decode("utf-8-sig")


def gfx(text, package, layer):
    expect(layer.startswith(package + "/"), "gfxinfo layer is not the package window")
    window, block, rows = None, None, []
    found = 0
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("Window:"):
            expect(block is None, "unterminated PROFILEDATA")
            window = line.partition(":")[2].strip()
        elif line == "---PROFILEDATA---":
            if block is None:
                block = []
            else:
                if window == layer:
                    found += 1
                    rows = block
                block = None
        elif block is not None:
            block.append(line)
    expect(block is None and found == 1, "missing or ambiguous gfxinfo window")
    expect(rows and rows[0].startswith("Flags,"), "missing frame header")
    header = rows[0].rstrip(",").split(",")
    expect(len(set(header)) == len(header) and "FrameInterval" in header,
           "missing refresh evidence or ambiguous columns")
    parsed = frame_stats.parse_framestats("\n".join(rows))
    expect(len(parsed) == sum(bool(row) for row in rows[1:]), "malformed gfxinfo record")
    return [(row["IntendedVsync"], row["FrameCompleted"], row["FrameInterval"],
             None, row["Flags"]) for row in parsed]


def perf(text, package, layer):
    reader = csv.DictReader(io.StringIO(text))
    expect(tuple(reader.fieldnames or ()) == PERF_FIELDS, "unexpected FrameTimeline columns")
    records = []
    for row in reader:
        expect(None not in row and None not in row.values(), "malformed FrameTimeline record")
        if (row["package"], row["layer"]) != (package, layer):
            continue
        t, duration, period = (int(row[k]) for k in ("ts_ns", "duration_ns", "interval_ns"))
        expect(row["jank"] in ("0", "1"), "invalid FrameTimeline jank")
        records.append((t, t + duration, period, int(row["jank"]), 0))
    return records


def observe(records, start, end, hz, scene):
    seen, durations, janks = set(), [], []
    excluded = 0
    for t, done, period, jank, flags in records:
        if not start <= t < end:
            continue
        if flags:
            excluded += 1
            continue
        expect(t not in seen, "duplicate frame start")
        seen.add(t)
        expect(natural(done) and done > t and natural(period), "invalid completed frame")
        # Allows 59.94/119.88 and integer-ns rounding, rejects a mixed-rate run.
        expect(abs(period * hz - 10**9) <= 10**7, "observed display period mismatches Hz")
        durations.append((t, done - t))
        janks.append((t, int((done - t) * hz > 10**9) if jank is None else jank))
    expect(bool(durations), "zero attributable frames")
    durations.sort()
    janks.sort()
    if scene == "S1":
        expect(len(durations) >= 60, "S1 needs first 60 startup frames")
        durations, janks = durations[6:60], janks[6:60]
    times = [v for _, v in durations]
    return {"frames": len(times), "flagged_excluded": excluded,
            **{f"p{n}_ns": nearest(times, n) for n in (50, 95, 99)},
            "jank_frames": sum(v for _, v in janks)}


def compare(a, b):
    delta = b["p95_ns"] - a["p95_ns"]
    p95 = Fraction(delta * 100, a["p95_ns"])
    jank = 100 * (Fraction(b["jank_frames"], b["frames"]) -
                  Fraction(a["jank_frames"], a["frames"]))
    return {"p95_delta_ms": delta / 10**6, "p95_delta_pct": float(p95),
            "jank_delta_pp": float(jank), "above_common_ui_lines": p95 > 10 or jank > 1}


def analyze(manifest, root):
    exact(manifest, "schema session package apk_sha256 device_page_bytes hz source "
          "tier run_kind runs", "manifest")
    m = manifest
    expect(m["schema"] == "w0509-frame-pairs-v1" and tag(m["session"]), "bad session/schema")
    expect(tag(m["package"]) and isinstance(m["apk_sha256"], str)
           and SHA.fullmatch(m["apk_sha256"]), "bad package identity")
    expect(type(m["device_page_bytes"]) is int and m["device_page_bytes"] == 4096,
           "not the required 4 KiB page-size matrix")
    hz, source = m["hz"], m["source"]
    expect(type(hz) is int and hz in (60, 120), "explicit 60/120 Hz required")
    expect(source in ("gfxinfo", "perfetto_app_ui"), "only Android UI sources supported")
    expect(m["tier"] in ("L0", "L1", "L2") and m["run_kind"] in
           ("synthetic", "device-export"), "invalid tier or evidence kind")
    expect(isinstance(m["runs"], list) and m["runs"], "no runs")
    groups, control, used, spans = {}, {}, set(), []
    reader = gfx if source == "gfxinfo" else perf
    for r in m["runs"]:
        exact(r, "scene pair side layer fixture setup_sha256 start_ns end_ns file sha256", "run")
        scene, pair, side = r["scene"], r["pair"], r["side"]
        start, end, layer = r["start_ns"], r["end_ns"], r["layer"]
        expect(scene in SCENES and natural(pair) and side in ("A", "B"), "bad scene/pair/side")
        if scene == "S6":
            expect(m["package"] in SYNTHETIC_DESKTOP_PACKAGES,
                   "S6 requires an exactly recognized isolated desktop package")
            expect(m["run_kind"] == "synthetic",
                   "S6 device-export has no qualified isolated role in this revision")
        expect(natural(start) and natural(end) and end > start, "invalid capture bounds")
        expect(isinstance(layer, str) and 0 < len(layer) <= 250 and
               all(ch >= " " for ch in layer) and tag(r["fixture"]), "invalid scope")
        expect(isinstance(r["setup_sha256"], str) and SHA.fullmatch(r["setup_sha256"]),
               "missing matched setup digest")
        # Points to the shared per-scene setup: workload, viewport, thermal window,
        # refresh, package role, transition boundaries and other controlled settings.
        scope = (layer, r["fixture"], r["setup_sha256"])
        expect(control.setdefault(scene, scope) == scope, "unequal within-scene controls")
        bucket = groups.setdefault(scene, {}).setdefault(pair, {})
        expect(side not in bucket and r["sha256"] not in used, "reused sample/side")
        data = read_capture(root, r["file"], r["sha256"])
        used.add(r["sha256"])
        bucket[side] = (start, observe(reader(data, m["package"], layer), start, end, hz, scene))
        spans.append((start, end))
    spans.sort()
    expect(all(x[1] <= y[0] for x, y in zip(spans, spans[1:])), "overlapping run windows")
    out = {}
    for scene in SCENES:
        if scene not in groups:
            out[scene] = {"coverage": "MISSING"}
            continue
        pairs = groups[scene]
        expect(set(pairs) == set(range(1, len(pairs) + 1)), "non-contiguous pair numbers")
        history, previous_order, last_start = [], None, -1
        for i in range(1, len(pairs) + 1):
            rows = pairs[i]
            expect(set(rows) == {"A", "B"}, "unpaired sample")
            order = "".join(sorted(rows, key=lambda s: rows[s][0]))
            expect(min(v[0] for v in rows.values()) > last_start, "pair chronology mismatch")
            last_start = max(v[0] for v in rows.values())
            expect(order != previous_order, "pairs did not alternate AB/BA")
            previous_order = order
            a, b = rows["A"][1], rows["B"][1]
            delta = compare(a, b)
            if scene in ("S5", "S6"):
                delta.pop("above_common_ui_lines")  # different hot-path metrics required
            history.append({"pair": i, "order": order, "A": a, "B": b, **delta})
        out[scene] = {"coverage": "FIVE_OR_MORE_PAIRS" if len(history) >= 5
                       else "INSUFFICIENT_PAIRS", "pairs": history}
    return {"source": source, "run_kind": m["run_kind"], "hz": hz, "tier": m["tier"],
            "apk_sha256": m["apk_sha256"], "quantile": "nearest-rank",
            "jank_definition": "over nominal frame budget" if source == "gfxinfo"
            else "exported app FrameTimeline classification",
            "controls_provenance": "caller-declared setup digest; sidecar not verified",
            "ticket_acceptance": "NOT_EVALUATED", "scenes": out}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args(argv)
    try:
        path = args.manifest.resolve(strict=True)
        result = analyze(json.loads(path.read_text(encoding="utf-8-sig")), path.parent)
    except OSError:
        print("w0509_frame_pairs: capture or manifest unavailable", file=sys.stderr)
        return 2
    except (ValueError, TypeError) as exc:
        print(f"w0509_frame_pairs: {exc}", file=sys.stderr)
        return 2
    print(json.dumps(result, indent=2, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())