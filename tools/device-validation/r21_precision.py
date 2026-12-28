#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Separate attachment quantization from cursor filtering on the fixed R21 captures.

This is a diagnostic. The only verdict comes from the unchanged full-client
oracle on the unmodified PNGs. Never splice the isolated trials into either one.
"""
import argparse
from collections import Counter
import hashlib
import io
import json
import math
from pathlib import Path
import struct

import r21_oracle as oracle

STRIPS = ((297, 519, 982, 546), (959, 173, 982, 519),
          (297, 173, 320, 519), (297, 153, 982, 173))
POINTER = (637, 399, 661, 423)
CURSOR_SHA = "849af2466ad1de9b620436d70a30686967b46aeea7300a7abdbda9445573f14f"
SOFTWARE_STILL = "834237007d5db5b0daae8c3b0fa73f1a65302196d2e2c14c3cd4eaf135487308"
MODES = ("static", "source8", "source32", "packed10", "linear", "nearest",
         "linear8", "nearest8", "linear10", "nearest10")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def indices(rect):
    x, y, right, bottom = rect
    for row in range(y, bottom):
        for col in range(x, right):
            yield row * oracle.WIDTH + col


def display10(color, alpha, background):
    """Test a normalized 10-bit destination with truncation, then retain its high 8 bits."""
    if not (0 <= color <= alpha <= 1 and 0 <= background <= 1023):
        raise ValueError("invalid premultiplied sample")
    return min(255, math.floor(256 * (color + (1-alpha)*background/1023)))


def gray(raw, index, packed=False):
    if packed:
        word, = struct.unpack_from("<I", raw, index*4)
        b, g, r, a = word & 1023, (word >> 10) & 1023, (word >> 20) & 1023, word >> 30
        if a != 3 or r != g or g != b:
            raise ValueError("expected opaque gray RGB10_A2")
        return r >> 2
    b, g, r, a = struct.unpack_from("<4B", raw, index*4)
    if a != 255 or r != g or g != b:
        raise ValueError("expected opaque gray BGRA8")
    return r


def differences(values, reference):
    delta = Counter(v-b for v, b in zip(values, reference, strict=True) if v != b)
    return dict(points=sum(delta.values()), peak=max(map(abs, delta), default=0), signed=dict(delta))


def trial(folder, bands, cursor, sw, actual, pointer):
    inputs = {}
    for name in MODES:
        path = folder / name
        size = oracle.WIDTH * oracle.HEIGHT * (16 if name == "source32" else 4)
        if path.stat().st_size != size:
            raise ValueError("truncated trial " + name)
        inputs[name] = path.read_bytes()
    alpha = []
    for i in bands:
        r, g, b, a = struct.unpack_from("<4f", inputs["source32"], i*16)
        if not (r == g == b == 0 and 0 <= a <= 1):
            raise ValueError("invalid float shadow source")
        alpha.append(a)
    quantized = [inputs["source8"][i*4+3] for i in bands]
    values = [gray(inputs["static"], i) for i in bands]
    baseline = [sw[i] for i in bands]
    shadow = dict(
        samples=len(values),
        rawVsFloat8=differences(quantized, [round(a*255) for a in alpha]),
        blendVsModel8=differences(values, [round(38*(255-a)/255) for a in quantized]),
        blendVsActual=differences(values, [actual[i] for i in bands]),
        blendVsSoftware=differences(values, baseline),
        model10VsSoftware=differences([display10(0, a, 153) for a in alpha], baseline),
        native10VsSoftware=differences([gray(inputs["packed10"], i, True) for i in bands], baseline))
    target = [sw[i] for i in cursor]
    model = [display10(r/255, a/255, 256) for b, g, r, a in struct.iter_unpack("4B", pointer)]
    icon = dict(samples=len(cursor), model10VsSoftware=differences(model, target))
    for mode in ("linear", "nearest"):
        source = inputs[mode+"8"]
        changed = [[i % oracle.WIDTH, i // oracle.WIDTH] for j, i in enumerate(cursor)
                   if source[4*i:4*i+4] != pointer[4*j:4*j+4]]
        color = [gray(inputs[mode], i) for i in cursor]
        native = [gray(inputs[mode+"10"], i, True) for i in cursor]
        icon[mode] = dict(sourceChanges=changed,
                          blendVsActual=differences(color, [actual[i] for i in cursor]),
                          blendVsSoftware=differences(color, target),
                          native10VsSoftware=differences(native, target))
    return dict(shadow=shadow, cursor=icon, hashes={k: sha(v) for k, v in inputs.items()}), alpha


def capture(folder, phase, pinned=None):
    path, = folder.glob("*-" + phase + ".png")
    data = path.read_bytes()
    if pinned and sha(data) != pinned:
        raise ValueError("unexpected software " + phase)
    rgb = oracle.read_png(io.BytesIO(data))
    if rgb[::3] != rgb[1::3] or rgb[::3] != rgb[2::3]:
        raise ValueError("not the isolated gray scene")
    return rgb, sha(data)


def evaluate(software, actual, device, cpu, cursor):
    if software.samefile(actual) or device.samefile(cpu):
        raise ValueError("independent captures and replay directories required")
    pointer = cursor.read_bytes()
    if sha(pointer) != CURSOR_SHA:
        raise ValueError("unexpected cursor")
    reference, reference_sha = capture(software, "overview", oracle.REFERENCE_PNG_SHA256)
    verify, verify_sha = capture(actual, "overview")
    score = oracle.score_overview(verify, reference)
    sw, image = reference[::3], verify[::3]
    bands = [i for rect in STRIPS for i in indices(rect)]
    icon = list(indices(POINTER))
    band_set, cursor_set = set(bands), set(icon)
    outside = {i: (a, b) for i, (a, b) in enumerate(zip(image, sw)) if a != b and i not in band_set}
    stills = {}
    for phase in ("initial", "returned"):
        ref, h1 = capture(software, phase, SOFTWARE_STILL)
        frame, h2 = capture(actual, phase)
        changed = {i: (a, b) for i, (a, b) in enumerate(zip(frame[::3], ref[::3])) if a != b}
        stills[phase] = dict(reference=h1, actual=h2, points=len(changed), identicalToOutside=changed == outside)
    results = {}
    alphas = []
    for name, folder in (("device", device), ("cpu", cpu)):
        result, values = trial(folder, bands, icon, sw, image, pointer)
        results[name] = result
        alphas.append(values)
    dist = differences([image[i] for i in bands], [sw[i] for i in bands])
    return dict(oracle=score, overview=dict(reference=reference_sha, actual=verify_sha),
                band=dist, outside=len(outside), outsideCursor=len(set(outside)-cursor_set), stills=stills,
                alpha8Identical=results["device"]["hashes"]["source8"] == results["cpu"]["hashes"]["source8"],
                alpha32Peak=max(abs(a-b) for a, b in zip(*alphas)), trials=results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ("software", "actual", "device", "cpu", "cursor"):
        parser.add_argument("--"+flag, type=Path, required=True)
    report = evaluate(**vars(parser.parse_args()))
    print(json.dumps(report, indent=2))
    raise SystemExit(int(not report["oracle"]["passed"]))
