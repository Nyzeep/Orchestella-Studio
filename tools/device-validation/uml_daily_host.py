"""Android observations for an existing, authorized device harness.

The caller supplies its pinned shell transport. Nothing discovers a device,
changes packages, provisions a disk or obtains a device lease here.
"""
from decimal import Decimal
import re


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


def host_summary(samples):
    """Fold consecutive android_sample results for one uninterrupted host window."""
    if len(samples) < 2 or len({s["hostPageBytes"] for s in samples}) != 1:
        raise ValueError("need multiple samples from the same host")
    gaps = [b["uptimeMs"] - a["uptimeMs"] for a, b in zip(samples, samples[1:])]
    if min(gaps) <= 0:
        raise ValueError("non-monotonic Android uptime")
    return dict(samples=len(samples), hostPageBytes=samples[0]["hostPageBytes"],
                elapsedMs=sum(gaps), maxSampleGapMs=max(gaps),
                peakThermalStatus=max(s["thermalStatus"] for s in samples),
                peakBatteryDeciC=max(s["batteryDeciC"] for s in samples),
                minAvailableKiB=min(s["memAvailableKiB"] for s in samples))
