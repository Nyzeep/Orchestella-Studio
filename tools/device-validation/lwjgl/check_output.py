#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check a private compositor capture independently of GL window readback."""
import argparse
import json
from pathlib import Path

WIDTH, HEIGHT = 960, 540


def mismatches(rgb):
    """Count every incorrect pixel in the second frame, including a completely black window."""
    if len(rgb) != WIDTH * HEIGHT * 3:
        raise ValueError("expected a 960x540 RGB client area")
    errors = 0
    red, blue = b"\xff\0\0", b"\0\0\xff"
    # Rebuild scanlines top-down. The 60x60 mask scales by 16 horizontally and 9 vertically.
    for y in range(HEIGHT):
        row = 59 - y // 9
        margin = (6 + (row - 5) // 2) * 16 if 6 <= row < 54 else WIDTH // 2
        expected = blue * margin + red * (WIDTH - margin * 2) + blue * margin
        start = y * WIDTH * 3
        actual = rgb[start:start + len(expected)]
        if actual != expected:
            errors += sum(actual[x:x + 3] != expected[x:x + 3] for x in range(0, len(expected), 3))
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path, help="PNG of the focused, unscaled, undecorated test window")
    parser.add_argument("--origin", nargs=2, type=int, metavar=("X", "Y"),
                        help="client origin in output pixels, default centred")
    args = parser.parse_args()
    from PIL import Image
    with Image.open(args.capture, formats=["PNG"]) as image:
        if image.width > 4096 or image.height > 4096 or image.is_animated:
            parser.error("expected a single output up to 4096x4096")
        dx, dy = image.width - WIDTH, image.height - HEIGHT
        x, y = args.origin or (dx // 2, dy // 2)
        if not (0 <= x <= dx and 0 <= y <= dy):
            parser.error("client area outside capture")
        area = image.crop((x, y, x + WIDTH, y + HEIGHT))
        if area.convert("RGBA").getchannel("A").getextrema() != (255, 255):
            parser.error("expected an opaque compositor frame")
        count = mismatches(area.convert("RGB").tobytes())
    print(json.dumps(dict(origin=[x, y], pixels=WIDTH * HEIGHT, mismatches=count)))
    return int(count != 0)


if __name__ == "__main__":
    raise SystemExit(main())
