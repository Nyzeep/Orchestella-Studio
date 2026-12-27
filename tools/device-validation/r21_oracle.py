#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare R21 Niri overview PNGs, including the full client and gray shadow."""
import argparse
from collections import Counter
from dataclasses import asdict
import hashlib
import json
from pathlib import Path

from gfx_layered_harness import evaluate_visual_oracle


CLIENT = (1, 27, 1279, 719)
BOTTOM = (297, 520, 982, 546)
WIDTH, HEIGHT = 1278, 692


def measure(rgb):
    if len(rgb) != WIDTH * HEIGHT * 3:
        raise ValueError("expected a complete RGB client")
    score = evaluate_visual_oracle(WIDTH, HEIGHT, rgb, gray_regions=[(0, 0, WIDTH, HEIGHT)],
                                   shadow_regions=[BOTTOM])
    return asdict(score)


def compare_rgb(actual, reference):
    """Measure every differing pixel. A correct color histogram cannot prove spatial equality."""
    if len(actual) != len(reference) or len(actual) != WIDTH * HEIGHT * 3:
        raise ValueError("missing or truncated client")
    changed = peak = gray_changed = 0
    tiles = Counter()
    delta = Counter()
    first = None
    for off in range(0, len(actual), 3):
        a, b = actual[off:off+3], reference[off:off+3]
        if a == b:
            continue
        y, x = divmod(off // 3, WIDTH)
        if first is None:
            first = (x, y)
        peak = max(peak, *(abs(u-v) for u, v in zip(a, b)))
        changed += 1
        if a[0] == a[1] == a[2] and b[0] == b[1] == b[2]:
            gray_changed += 1
            delta[a[0] - b[0]] += 1
            tiles[x // 16, y // 4] += 1
    return dict(pixels=WIDTH * HEIGHT, changed=changed, peak=peak, first_difference=first,
                gray_changed=gray_changed, signed_gray_delta=dict(sorted(delta.items())),
                touched_gray_tiles_16x4=len(tiles), full_gray_tiles_16x4=sum(v == 64 for v in tiles.values()))


def score_overview(actual, reference):
    diff = compare_rgb(actual, reference)
    frame, ref = measure(actual), measure(reference)
    failures = list(frame["failures"])
    if not ref["passed"] or ref["distinct_shadow_levels"] < 4:
        failures.append("invalid_shadow_reference")
    if frame["distinct_shadow_levels"] < ref["distinct_shadow_levels"]:
        failures.append("missing_shadow_levels")
    if diff["changed"]:
        failures.append("client_mismatch")
    return dict(passed=not failures, failures=failures, frame=frame, reference=ref, difference=diff)


def read_png(path):
    from PIL import Image
    with Image.open(path, formats=["PNG"]) as image:
        if image.size != (1280, 720) or image.is_animated:
            raise ValueError("expected a single 1280x720 R21 overview")
        if image.convert("RGBA").getchannel("A").getextrema() != (255, 255):
            raise ValueError("non-opaque overview")
        return image.crop(CLIENT).convert("RGB").tobytes()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("--reference", required=True, type=Path)
    args = parser.parse_args()
    report = score_overview(read_png(args.capture), read_png(args.reference))
    report["sha256"] = {key: hashlib.sha256(path.read_bytes()).hexdigest()
                        for key, path in vars(args).items()}
    print(json.dumps(report, sort_keys=True))
    return int(not report["passed"])


if __name__ == "__main__":
    raise SystemExit(main())
