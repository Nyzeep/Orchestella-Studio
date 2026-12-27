"""Android observations and interleaved summary helpers for authorized harnesses.

The caller supplies its pinned shell transport. Nothing discovers a device,
changes packages, provisions a disk or obtains a device lease here.
"""
import argparse
from decimal import Decimal
import json
from pathlib import Path
import re
import sys
import time


DEFAULT_INTERLEAVED_ORDER = (2, 4, 4, 2)
DEFAULT_HOST_SAMPLE_INTERVAL_S = 0.5
MAX_HOST_SAMPLE_INTERVAL_S = 1.0
MAX_HOST_SAMPLE_GAP_MS = 1000


def validate_sample_interval(interval_s):
    """Enforce host thermal sampling cadence <= 1.0 s to match ~1.6 s 4-vCPU builds."""
    if type(interval_s) not in (int, float) or not 0 < interval_s <= MAX_HOST_SAMPLE_INTERVAL_S:
        raise ValueError("host sample interval must be within (0, 1.0] seconds")
    return float(interval_s)


def poll_host_samples(shell, stop_event, interval_s=DEFAULT_HOST_SAMPLE_INTERVAL_S,
                      on_sample=None, clock=time.monotonic):
    """Collect deadline-paced Android telemetry samples at <= 1.0 s intervals."""
    interval = validate_sample_interval(interval_s)
    samples = []
    next_at = clock()
    while True:
        sample = android_sample(shell)
        samples.append(sample)
        if on_sample is not None:
            on_sample(sample)
        # Preserve the offending sample for the supervisor before aborting.
        if len(samples) >= 2:
            host_summary(samples[-2:])
        next_at += interval
        delay = next_at - clock()
        if delay < 0:
            next_at = clock()
            delay = 0.0
        if stop_event.wait(delay):
            return samples


def android_sample(shell):
    """One Android uptime sample. Keep guest monotonic timestamps separate."""
    result = shell(
        "cat /proc/uptime; getconf PAGE_SIZE; "
        "dumpsys thermalservice | grep -E '^[[:space:]]*Thermal Status:'; "
        "dumpsys battery | grep -E '^[[:space:]]*temperature:'; "
        "grep '^MemAvailable:' /proc/meminfo"
    )
    values = re.fullmatch(
        r"(\d+\.\d+) +\d+\.\d+\s+(\d+)\s+Thermal Status:\s*([0-6])\s+"
        r"temperature:\s*(-?\d+)\s+MemAvailable:\s*(\d+) kB", result.strip())
    if values is None or int(values[2]) <= 0:
        raise ValueError("incomplete Android telemetry")
    return dict(uptimeMs=int(Decimal(values[1]) * 1000), hostPageBytes=int(values[2]),
                thermalStatus=int(values[3]), batteryDeciC=int(values[4]),
                memAvailableKiB=int(values[5]))


def host_summary(samples, max_sample_gap_ms=MAX_HOST_SAMPLE_GAP_MS):
    """Fold consecutive android_sample results for one uninterrupted host window."""
    if type(max_sample_gap_ms) is not int or not 0 < max_sample_gap_ms <= MAX_HOST_SAMPLE_GAP_MS:
        raise ValueError("host sample gap limit must be within (0, 1000] milliseconds")
    fields = ("uptimeMs", "hostPageBytes", "thermalStatus", "batteryDeciC", "memAvailableKiB")
    for sample in samples:
        if (not isinstance(sample, dict) or any(type(sample.get(k)) is not int for k in fields)
                or sample["uptimeMs"] < 0 or sample["hostPageBytes"] <= 0
                or sample["memAvailableKiB"] < 0 or not 0 <= sample["thermalStatus"] <= 6):
            raise ValueError("invalid Android telemetry")
    if len(samples) < 2 or len({s["hostPageBytes"] for s in samples}) != 1:
        raise ValueError("need multiple samples from the same host")
    gaps = [b["uptimeMs"] - a["uptimeMs"] for a, b in zip(samples, samples[1:])]
    if min(gaps) <= 0:
        raise ValueError("non-monotonic Android uptime")
    max_gap = max(gaps)
    if max_gap > max_sample_gap_ms:
        raise ValueError(f"host sample gap {max_gap}ms exceeds limit {max_sample_gap_ms}ms")
    return dict(samples=len(samples), hostPageBytes=samples[0]["hostPageBytes"],
                elapsedMs=sum(gaps), maxSampleGapMs=max_gap,
                peakThermalStatus=max(s["thermalStatus"] for s in samples),
                peakBatteryDeciC=max(s["batteryDeciC"] for s in samples),
                minAvailableKiB=min(s["memAvailableKiB"] for s in samples))


def percentile(values, p):
    """Linear-interpolation percentile matching statistics.median at p=50."""
    if not values:
        raise ValueError("cannot compute percentile of empty values")
    if not 0 <= p <= 100:
        raise ValueError("percentile must be within [0, 100]")
    ordered = sorted(values)
    if len(ordered) == 1:
        return round(float(ordered[0]), 3)
    pos = (len(ordered) - 1) * (p / 100.0)
    lo = int(pos)
    hi = min(lo + 1, len(ordered) - 1)
    frac = pos - lo
    return round(float(ordered[lo] + (ordered[hi] - ordered[lo]) * frac), 3)


def validate_schedule(order):
    """Require balanced slots with the smallest attainable position-sum difference."""
    seq = tuple(order)
    if len(seq) < 4 or len(seq) % 2 != 0:
        raise ValueError("interleaved schedule must have even length >= 4")
    if any(type(n) is not int for n in seq) or set(seq) != {2, 4}:
        raise ValueError("interleaved schedule must include both 2 and 4 vCPUs")
    if seq.count(2) != seq.count(4):
        raise ValueError("interleaved schedule must balance 2 and 4 vCPU slots")
    pos2 = sum(i for i, v in enumerate(seq) if v == 2)
    pos4 = sum(i for i, v in enumerate(seq) if v == 4)
    # Six slots sum to 15. A 7:8 split is optimal but still has residual bias.
    if abs(pos2 - pos4) != (pos2 + pos4) % 2:
        raise ValueError("interleaved schedule has linear thermal-order bias")
    return seq


def summarize_run(measured, resumed=None, host_samples=None, host_ncpus_arg=None,
                  require_reboot=True, allow_affinity_subset=False):
    """Summarize one verified uml_daily run (and optional reboot resume + host telemetry)."""
    if require_reboot and resumed is None:
        raise ValueError("missing required reboot resume")
    if measured.get("status") != "passed" or measured.get("command") != "run":
        raise ValueError("measured run did not pass")
    if measured.get("storageIntegrity") != "passed" or measured.get("listenerClosed") is not True:
        raise ValueError("measured run storage or listener check failed")
    if measured.get("serviceRestarted") is not True:
        raise ValueError("measured run did not verify service restart")
    if measured.get("incrementalObjects") != ["price.c.o"]:
        raise ValueError("unexpected incremental objects")
    if measured.get("fullSha256") == measured.get("incrementalSha256"):
        raise ValueError("binary digest did not change on incremental build")
    timings = measured.get("timings") or []
    rounds = measured.get("rounds")
    writes = measured.get("writes") or {}
    health = measured.get("health") or {}
    if not timings or rounds != len(timings) or measured.get("rows") != rounds:
        raise ValueError("round count mismatch")
    if writes.get("attempts") != rounds or writes.get("successes") != rounds or writes.get("errorRate") != 0:
        raise ValueError("write verification failed")
    if not health.get("attempts") or health.get("attempts") != health.get("successes") or health.get("errorRate") != 0:
        raise ValueError("health check verification failed")
    guest = measured["guest"]
    end_guest = measured["endGuest"]
    keys = ("online", "onlineVcpus", "sysconfVcpus", "affinity", "ncpus",
            "uid", "euid", "pid1", "arch", "distro", "version", "guestPageBytes", "standalone")
    for key in keys:
        if guest[key] != end_guest[key]:
            raise ValueError(f"guest identity drifted for {key}")
    jobs = measured["jobs"]
    if (guest["onlineVcpus"] != guest["sysconfVcpus"] or guest["onlineVcpus"] != len(guest["online"])
            or sorted(set(guest["online"])) != guest["online"]):
        raise ValueError("guest online CPU or sysconf mismatch")
    if allow_affinity_subset:
        if host_ncpus_arg is not None:
            raise ValueError("cannot relax affinity check when host ncpus arg is set")
        if len(guest["affinity"]) != jobs or not set(guest["affinity"]).issubset(guest["online"]):
            raise ValueError("guest affinity subset does not match requested jobs")
    elif guest["affinity"] != guest["online"]:
        raise ValueError("guest online CPU or affinity mismatch")
    if host_ncpus_arg is not None:
        if (host_ncpus_arg != jobs or guest["onlineVcpus"] != host_ncpus_arg
                or measured.get("requestedVcpus") != host_ncpus_arg):
            raise ValueError("host ncpus arg does not match guest online vCPUs")
        if guest["ncpus"] != host_ncpus_arg and not (guest["ncpus"] is None and guest["standalone"] is True):
            raise ValueError("guest cmdline ncpus contradicts host launch arg")
    boot_changed = None
    if resumed is not None:
        if resumed.get("status") != "passed" or resumed.get("command") != "resume":
            raise ValueError("resumed run did not pass")
        if resumed.get("storageIntegrity") != "passed" or resumed.get("listenerClosed") is not True:
            raise ValueError("resumed run storage or listener check failed")
        if require_reboot and resumed.get("bootChanged") is not True:
            raise ValueError("resume did not cross a reboot")
        for key in ("seal", "runId", "rows", "sourceCommit", "requestedVcpus"):
            if key not in measured or key not in resumed or measured[key] != resumed[key]:
                raise ValueError(f"resume mismatch for {key}")
        for g in (resumed["guest"], resumed["endGuest"]):
            for key in keys:
                if guest[key] != g[key]:
                    raise ValueError(f"resume guest mismatch for {key}")
        boot_changed = resumed.get("bootChanged")
    full_ms = [float(row[0]) for row in timings]
    inc_ms = [float(row[1]) for row in timings]
    host_info = None
    thermal_curve = []
    if host_samples is not None:
        host_info = host_summary(host_samples)
        if host_info["elapsedMs"] < health["elapsedMs"]:
            raise ValueError("host telemetry shorter than guest observation")
        t0 = host_samples[0]["uptimeMs"]
        thermal_curve = [
            {"uptimeMs": s["uptimeMs"], "elapsedMs": s["uptimeMs"] - t0,
             "thermalStatus": s["thermalStatus"], "batteryDeciC": s["batteryDeciC"],
             "memAvailableKiB": s["memAvailableKiB"]}
            for s in host_samples
        ]
    summary = {
        "jobs": jobs,
        "rounds": rounds,
        "sourceCommit": measured["sourceCommit"],
        "fullP50Ms": percentile(full_ms, 50),
        "fullP95Ms": percentile(full_ms, 95),
        "incrementalP50Ms": percentile(inc_ms, 50),
        "incrementalP95Ms": percentile(inc_ms, 95),
        "fullTimingsMs": full_ms,
        "incrementalTimingsMs": inc_ms,
        "healthAttempts": health["attempts"],
        "healthSuccesses": health["successes"],
        "healthErrorRate": health["errorRate"],
        "healthMaxGapMs": health["maxGapMs"],
        "healthElapsedMs": health["elapsedMs"],
        "writesMaxGapMs": writes["maxGapMs"],
        "minGuestAvailableKiB": measured["minAvailableKiB"],
        "minHostAvailableKiB": host_info["minAvailableKiB"] if host_info else None,
        "peakThermalStatus": host_info["peakThermalStatus"] if host_info else None,
        "peakBatteryDeciC": host_info["peakBatteryDeciC"] if host_info else None,
        "hostElapsedMs": host_info["elapsedMs"] if host_info else None,
        "hostMaxSampleGapMs": host_info["maxSampleGapMs"] if host_info else None,
        "thermalCurve": thermal_curve,
        "onlineVcpus": guest["onlineVcpus"],
        "online": guest["online"],
        "affinity": guest["affinity"],
        "ncpusCmdline": guest["ncpus"],
        "hostNcpusArg": host_ncpus_arg,
        "guestPageBytes": guest["guestPageBytes"],
        "hostPageBytes": host_info["hostPageBytes"] if host_info else None,
        "uid": guest["uid"],
        "euid": guest["euid"],
        "arch": guest["arch"],
        "bootChanged": boot_changed,
        "fullSha256": measured["fullSha256"],
        "incrementalSha256": measured["incrementalSha256"],
    }
    round_summaries = measured.get("roundSummaries")
    if round_summaries is not None:
        if len(round_summaries) != rounds:
            raise ValueError("roundSummaries count mismatch")
        drifts = [abs(float(r["wallMinusMonoDriftMs"])) for r in round_summaries]
        waits = [int(r["tickWaitLoops"]) for r in round_summaries]
        deltas = [int(r["editDeltaNs"]) for r in round_summaries if r.get("editDeltaNs") is not None]
        diffs = [int(r["minPositiveMtimeDiffNs"]) for r in round_summaries
                 if r.get("minPositiveMtimeDiffNs") is not None]
        summary["roundTelemetry"] = {
            "count": len(round_summaries),
            "maxAbsWallMinusMonoDriftMs": max(drifts) if drifts else None,
            "maxTickWaitLoops": max(waits) if waits else None,
            "minEditDeltaNs": min(deltas) if deltas else None,
            "minPositiveMtimeDiffNs": min(diffs) if diffs else None,
            "nonListeningRounds": sum(1 for r in round_summaries if r.get("portStatus") != "listening"),
        }
    return summary


def _pct_delta(new_val, old_val):
    if old_val == 0:
        return None
    return round((new_val - old_val) * 100.0 / old_val, 2)


def summarize_interleaved(raw_slots):
    """Validate each raw slot here so CLI and Python callers share the same checks."""
    order = validate_schedule([slot["jobs"] for slot in raw_slots])
    slots = []
    labels, runs = set(), set()
    for item in raw_slots:
        if ("summary" in item or item.get("requireReboot", True) is not True
                or item.get("allowAffinitySubset", False) is not False):
            raise ValueError("precomputed summary or relaxed checks in a benchmark slot")
        if (not item.get("hostSamples") or item.get("hostNcpusArg") != item["jobs"]
                or not item.get("measured") or not item.get("resumed")):
            raise ValueError("missing raw run, resume, host launch or telemetry")
        label, measured = item["label"], item["measured"]
        if not label or label in labels or not measured.get("runId") or measured["runId"] in runs:
            raise ValueError("missing or repeated slot label or run")
        labels.add(label)
        runs.add(measured["runId"])
        summary = summarize_run(measured, item["resumed"], item["hostSamples"], item["hostNcpusArg"])
        slots.append(dict(label=label, jobs=item["jobs"], summary=summary))
    first = slots[0]["summary"]
    invariants = ("sourceCommit", "fullSha256", "incrementalSha256",
                  "guestPageBytes", "hostPageBytes", "uid", "euid", "arch")
    for slot in slots:
        s = slot["summary"]
        if s["jobs"] != slot["jobs"] or len(s["affinity"]) != slot["jobs"]:
            raise ValueError(f"slot {slot['label']} vCPU mismatch")
        if s.get("hostNcpusArg") is not None and s["onlineVcpus"] != slot["jobs"]:
            raise ValueError(f"slot {slot['label']} online vCPU mismatch")
        for key in invariants:
            if s.get(key) != first.get(key):
                raise ValueError(f"slot {slot['label']} invariant mismatch for {key}")
    groups = {}
    for vcpu in (2, 4):
        subset = [slot for slot in slots if slot["jobs"] == vcpu]
        full_all = [x for slot in subset for x in slot["summary"]["fullTimingsMs"]]
        inc_all = [x for slot in subset for x in slot["summary"]["incrementalTimingsMs"]]
        min_host_vals = [slot["summary"]["minHostAvailableKiB"] for slot in subset
                         if slot["summary"]["minHostAvailableKiB"] is not None]
        peak_therm_vals = [slot["summary"]["peakThermalStatus"] for slot in subset
                           if slot["summary"]["peakThermalStatus"] is not None]
        peak_batt_vals = [slot["summary"]["peakBatteryDeciC"] for slot in subset
                          if slot["summary"]["peakBatteryDeciC"] is not None]
        first_s, last_s = subset[0]["summary"], subset[-1]["summary"]
        groups[str(vcpu)] = {
            "slots": [slot["label"] for slot in subset],
            "totalRounds": sum(slot["summary"]["rounds"] for slot in subset),
            "totalHealthAttempts": sum(slot["summary"]["healthAttempts"] for slot in subset),
            "totalHealthSuccesses": sum(slot["summary"]["healthSuccesses"] for slot in subset),
            "fullP50Ms": percentile(full_all, 50),
            "fullP95Ms": percentile(full_all, 95),
            "incrementalP50Ms": percentile(inc_all, 50),
            "incrementalP95Ms": percentile(inc_all, 95),
            "maxHealthGapMs": max(slot["summary"]["healthMaxGapMs"] for slot in subset),
            "maxWritesGapMs": max(slot["summary"]["writesMaxGapMs"] for slot in subset),
            "minGuestAvailableKiB": min(slot["summary"]["minGuestAvailableKiB"] for slot in subset),
            "minHostAvailableKiB": min(min_host_vals) if min_host_vals else None,
            "peakThermalStatus": max(peak_therm_vals) if peak_therm_vals else None,
            "peakBatteryDeciC": max(peak_batt_vals) if peak_batt_vals else None,
            "observedOnlineVcpus": sorted({slot["summary"]["onlineVcpus"] for slot in subset}),
            "observedAffinity": [slot["summary"]["affinity"] for slot in subset],
            "slotDrift": {
                "fullP50Ms": round(last_s["fullP50Ms"] - first_s["fullP50Ms"], 3),
                "incrementalP50Ms": round(last_s["incrementalP50Ms"] - first_s["incrementalP50Ms"], 3),
                "peakBatteryDeciC": (None if first_s["peakBatteryDeciC"] is None or last_s["peakBatteryDeciC"] is None
                                     else last_s["peakBatteryDeciC"] - first_s["peakBatteryDeciC"]),
            },
        }
    g2, g4 = groups["2"], groups["4"]
    comparison = {
        "fullP50DeltaPct": _pct_delta(g4["fullP50Ms"], g2["fullP50Ms"]),
        "fullP95DeltaPct": _pct_delta(g4["fullP95Ms"], g2["fullP95Ms"]),
        "incrementalP50DeltaPct": _pct_delta(g4["incrementalP50Ms"], g2["incrementalP50Ms"]),
        "incrementalP95DeltaPct": _pct_delta(g4["incrementalP95Ms"], g2["incrementalP95Ms"]),
    }
    total_elapsed_ms = sum(slot["summary"]["healthElapsedMs"] for slot in slots)
    # Short single-device interleaved runs do not justify changing the product
    # default vCPU count or claiming multi-hour endurance.
    return {
        "schema": "orchestella.daily.interleaved.v1",
        "schedule": list(order),
        "positionSum4Minus2": sum(i if n == 4 else -i for i, n in enumerate(order)),
        "guestPageBytes": first["guestPageBytes"],
        "hostPageBytes": first["hostPageBytes"],
        "sourceCommit": first["sourceCommit"],
        "fullSha256": first["fullSha256"],
        "incrementalSha256": first["incrementalSha256"],
        "totalElapsedMs": round(total_elapsed_ms, 3),
        "slots": [
            {key: val for key, val in {"label": slot["label"], **slot["summary"]}.items()
             if key not in ("fullTimingsMs", "incrementalTimingsMs")}
            for slot in slots
        ],
        "groups": groups,
        "comparison4vs2": comparison,
        "defaultVcpuRecommendation": {
            "action": "keep_current_default",
            "sufficientForGlobalDefaultChange": False,
            "reason": "交错顺序只减小位置偏差，单机小项目不足以调整全局默认核数。",
        },
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    agg = sub.add_parser("summarize", help="aggregate a balanced interleaved benchmark manifest")
    agg.add_argument("--input", type=Path, required=True)
    agg.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    raw = json.loads(args.input.read_text(encoding="utf-8-sig"))
    result = summarize_interleaved(raw["slots"])
    text = json.dumps(result, ensure_ascii=False, indent=2, sort_keys=False)
    if args.output is not None:
        args.output.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
