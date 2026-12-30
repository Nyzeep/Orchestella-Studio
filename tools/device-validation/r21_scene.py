#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare one-pass and layered diagnostic scenes independently of the original R21."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct

import r21_oracle as oracle
from r21_precision import capture, CURSOR_SHA, indices, POINTER, STRIPS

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


def rounded(value, fmt):
    return struct.unpack(fmt, struct.pack(fmt, value))[0]


def cursor_model(texture, background, sample_format):
    """Hypotheses only. Compare the source sample before one float blend and the 8-bit projection."""
    dst = rounded(background / 1023, "<f")
    for b, g, r, a in struct.iter_unpack("4B", texture):
        if not (b == g == r <= a):
            raise ValueError("expected premultiplied gray cursor")
        color, alpha = rounded(r / 255, sample_format), rounded(a / 255, sample_format)
        value = rounded(color + rounded((1 - alpha) * dst, "<f"), "<f")
        # Independent hypothesis for a separately composited 8-bit output cursor.
        yield struct.pack("<f", value), min(255, math.floor(256 * value)), round(r + (255 - a) * (background >> 2) / 255)


def cursor_diagnostics(texture, raw, reference, original):
    if hashlib.sha256(texture).hexdigest() != CURSOR_SHA:
        raise ValueError("unexpected cursor")
    result = {}
    for label, rect, background in (("inner", POINTER, 256), ("outer", OUTER, 153)):
        positions = list(indices(rect))
        report = result[label] = dict(samples=len(positions))
        for fmt, key in (("<e", "half"), ("<f", "single")):
            model = list(cursor_model(texture, background, fmt))
            pairs = list(zip(positions, model, strict=True))
            report[key] = dict(
                floatMismatches=sum(raw[i*16:i*16+4] != value for i, (value, _, _) in pairs),
                projectedVsSoftware=sum(reference[i] != high for i, (_, high, _) in pairs),
                projectedVsOriginal=sum(original[i] != high for i, (_, high, _) in pairs))
            if key == "single":
                report["separate8VsSoftware"] = sum(reference[i] != low for i, (_, _, low) in pairs)
                report["separate8VsOriginal"] = sum(original[i] != low for i, (_, _, low) in pairs)
    return result


def overlay(image, texture, positions):
    """Premultiplied 8-bit source-over. No reference or other trial enters this composition."""
    result = bytearray(image)
    for i, (b, g, r, a) in zip(positions, struct.iter_unpack("4B", texture), strict=True):
        if not (b == g == r <= a):
            raise ValueError("expected premultiplied gray cursor")
        result[i] = r + ((255 - a) * image[i] + 127) // 255
    return bytes(result)


def evaluate(software, actual, directory, cursor=None):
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
            if cursor is not None and name == "scene32nearest":
                raise ValueError("missing nearest 32F trial")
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
        if cursor is not None and name == "scene32nearest":
            # Never splice predicted pixels into the measured image or the oracle.
            modes[name]["cursorDiagnostics"] = cursor_diagnostics(cursor.read_bytes(), raw, reference, original[::3])
    if not modes["scene8"]["measured"]:
        raise ValueError("missing 8-bit control")
    result = dict(originalSha256=digest, original=oracle.score_overview(original, ref),
                  originalRegions=counts(original[::3], reference), singleTargetTrials=modes,
                  productionGateChanged=False)
    base = directory/"scene32base"
    if cursor is not None and base.exists():
        if base.samefile(directory/"scene32nearest"):
            raise ValueError("separate base render required")
        texture = cursor.read_bytes()
        if hashlib.sha256(texture).hexdigest() != CURSOR_SHA:
            raise ValueError("unexpected cursor")
        raw = base.read_bytes()
        projected = convert(raw, 32, oracle.WIDTH*oracle.HEIGHT)
        if any(projected[i] != 38 for i in indices(OUTER)):
            raise ValueError("unexpected content under output cursor")
        image = overlay(projected, texture, indices(OUTER))
        rgb = bytearray(len(ref))
        rgb[0::3] = rgb[1::3] = rgb[2::3] = image
        score = oracle.score_overview(bytes(rgb), ref)
        result["layeredTrial"] = dict(
            baseSha256=hashlib.sha256(raw).hexdigest(), cursorSha256=CURSOR_SHA,
            outputSha256=hashlib.sha256(rgb).hexdigest(), pixels=len(image),
            failures=score["failures"], vsSoftware=score["difference"], regions=counts(image, reference),
            vsOriginal=counts(image, original[::3]))
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("software", "actual", "directory"):
        parser.add_argument("--"+arg, required=True, type=Path)
    parser.add_argument("--cursor", type=Path, help="pinned BGRA cursor for the 32F nearest diagnostic")
    result = evaluate(**vars(parser.parse_args()))
    print(json.dumps(result, indent=2))
    raise SystemExit(int(not result["original"]["passed"]))
