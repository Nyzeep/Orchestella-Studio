#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare a complete one-pass diagnostic scene and the original R21, independently."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct

import r21_oracle as oracle
from r21_precision import capture, POINTER, STRIPS

OUTER = (96, 72, 120, 96)
MODES = {f"scene{depth}{suffix}": depth for depth in (8, 16, 32) for suffix in ("", "nearest")}


def convert(raw, depth, pixels):
    """RGBA16F and RGBA32F test the same high-eight-bit projection at every pixel."""
    if depth not in (8, 16, 32) or len(raw) != pixels * (depth//2):
        raise ValueError("wrong color attachment size")
    if depth == 8:
        if raw[3::4] != b"\xff" * pixels or raw[::4] != raw[1::4] or raw[::4] != raw[2::4]:
            raise ValueError("expected opaque grayscale BGRA8")
        return raw[::4]
    data = bytearray(pixels)
    for n, (r, g, b, a) in enumerate(struct.iter_unpack("<4e" if depth == 16 else "<4f", raw)):
        if not (a == 1 and r == g == b and 0 <= r <= 1):
            raise ValueError("unexpected scene value")
        data[n] = min(255, math.floor(256*r))
    return bytes(data)


def counts(image, target):
    regions = dict(shadow=0, innerCursor=0, outerCursor=0, other=0)
    for index, (a, b) in enumerate(zip(image, target, strict=True)):
        if a == b:
            continue
        y, x = divmod(index, oracle.WIDTH)

        def inside(rect):
            return rect[0] <= x < rect[2] and rect[1] <= y < rect[3]

        name = ("innerCursor" if inside(POINTER) else "outerCursor" if inside(OUTER)
                else "shadow" if any(inside(rect) for rect in STRIPS) else "other")
        regions[name] += 1
    return regions


def evaluate(software, actual, directory):
    ref_path, = software.glob("*-overview.png")
    actual_path, = actual.glob("*-overview.png")
    if software.samefile(actual) or ref_path.samefile(actual_path):
        raise ValueError("separate software and hardware captures required")
    ref, _ = capture(software, "overview", oracle.REFERENCE_PNG_SHA256)
    original, digest = capture(actual, "overview")
    reference = ref[::3]
    modes = {}
    for name, depth in MODES.items():
        path = directory/name
        if not path.exists():
            modes[name] = {"measured": False}
            continue
        raw = path.read_bytes()
        image = convert(raw, depth, oracle.WIDTH*oracle.HEIGHT)
        rgb = bytearray(len(ref))
        rgb[0::3] = rgb[1::3] = rgb[2::3] = image
        score = oracle.score_overview(bytes(rgb), ref)
        modes[name] = dict(measured=True, sha256=hashlib.sha256(raw).hexdigest(),
                           pixels=len(image), alphaBits=depth, opaque=True, failures=score["failures"],
                           vsSoftware=score["difference"], regions=counts(image, reference),
                           vsOriginal=counts(image, original[::3]))
    if not modes["scene8"]["measured"]:
        raise ValueError("missing 8-bit control")
    return dict(originalSha256=digest, original=oracle.score_overview(original, ref),
                originalRegions=counts(original[::3], reference), singleTargetTrials=modes,
                productionGateChanged=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("software", "actual", "directory"):
        parser.add_argument("--"+arg, required=True, type=Path)
    result = evaluate(**vars(parser.parse_args()))
    print(json.dumps(result, indent=2))
    raise SystemExit(int(not result["original"]["passed"]))
