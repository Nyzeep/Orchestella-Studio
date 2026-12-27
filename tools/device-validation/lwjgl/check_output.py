#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check a private compositor capture and diagnose per-layer presentation breaks."""
import argparse
import json
from pathlib import Path

WIDTH, HEIGHT = 960, 540
WL_SHM_FORMAT_ARGB8888 = 0
WL_SHM_FORMAT_XRGB8888 = 1
VALID_SHM_FORMATS = (WL_SHM_FORMAT_ARGB8888, WL_SHM_FORMAT_XRGB8888, "ARGB8888", "XRGB8888")


def fnv1a64(data):
    h = (0xCBF29CE4 << 32) | 0x84222325
    mask = (1 << 64) - 1
    for b in data:
        h = ((h ^ b) * 0x100000001B3) & mask
    return f"{h:016x}"


def pixel_stats(rgb, width=WIDTH, height=HEIGHT):
    if len(rgb) != width * height * 3:
        raise ValueError(f"expected a {width}x{height} RGB buffer")
    nonzero = sum(1 for i in range(0, len(rgb), 3) if rgb[i] or rgb[i + 1] or rgb[i + 2])
    return dict(
        pixels=width * height,
        nonzeroPixels=nonzero,
        allBlack=(nonzero == 0),
        fnv1a64=fnv1a64(rgb),
    )


def validate_shm_layout(fmt, width, height, stride, offset, buf_size):
    """Strictly validate wl_shm buffer layout parameters."""
    if fmt not in VALID_SHM_FORMATS:
        raise ValueError(f"unsupported wl_shm format: {fmt!r}")
    if not isinstance(width, int) or not isinstance(height, int) or width <= 0 or height <= 0:
        raise ValueError(f"invalid dimensions: {width}x{height}")
    if not isinstance(stride, int) or stride < width * 4 or (stride % 4) != 0:
        raise ValueError(f"invalid stride: {stride} for width {width}")
    if not isinstance(offset, int) or offset < 0 or (offset % 4) != 0:
        raise ValueError(f"invalid offset: {offset}")
    required = offset + stride * height
    if not isinstance(buf_size, int) or buf_size < required:
        raise ValueError(f"buffer too small: {buf_size} < {required}")
    return dict(format=fmt, width=width, height=height, stride=stride, offset=offset, requiredBytes=required)


def expected_frame(gen, width=WIDTH, height=HEIGHT):
    """Build top-down RGB reference frame for generation 1 (green) or 2 (red)."""
    if gen not in (1, 2):
        raise ValueError(f"unsupported frame generation: {gen}")
    if width != WIDTH or height != HEIGHT:
        raise ValueError(f"expected {WIDTH}x{HEIGHT} frame")
    fg = b"\x00\xff\x00" if gen == 1 else b"\xff\x00\x00"
    blue = b"\x00\x00\xff"
    out = bytearray()
    for y in range(HEIGHT):
        row = 59 - y // 9
        margin = (6 + (row - 5) // 2) * 16 if 6 <= row < 54 else WIDTH // 2
        out += blue * margin + fg * (WIDTH - margin * 2) + blue * margin
    return bytes(out)


def mismatches_frame(rgb, gen=2, width=WIDTH, height=HEIGHT):
    """Count every incorrect pixel in the given frame generation, including all-black."""
    if gen not in (1, 2):
        raise ValueError(f"unsupported frame generation: {gen}")
    if width != WIDTH or height != HEIGHT or len(rgb) != WIDTH * HEIGHT * 3:
        raise ValueError("expected a 960x540 RGB client area")
    errors = 0
    fg = b"\x00\xff\x00" if gen == 1 else b"\xff\x00\x00"
    blue = b"\x00\x00\xff"
    for y in range(HEIGHT):
        row = 59 - y // 9
        margin = (6 + (row - 5) // 2) * 16 if 6 <= row < 54 else WIDTH // 2
        expected = blue * margin + fg * (WIDTH - margin * 2) + blue * margin
        start = y * WIDTH * 3
        actual = rgb[start:start + len(expected)]
        if actual != expected:
            errors += sum(actual[x:x + 3] != expected[x:x + 3] for x in range(0, len(expected), 3))
    return errors


def mismatches(rgb):
    """Count every incorrect pixel in the second frame, including a completely black window."""
    return mismatches_frame(rgb, gen=2)


def _mismatches_zero(rec):
    m = rec.get("mismatches")
    return not rec.get("allBlack") and isinstance(m, int) and not isinstance(m, bool) and m == 0


def diagnose_layers(records, compositor=None, android=None):
    """Attribute the exact break point across backbuffer -> wl_shm -> compositor -> android."""
    by_layer = {}
    for rec in records:
        layer = rec.get("layer")
        if layer:
            by_layer.setdefault(layer, []).append(rec)

    bb = by_layer.get("backbuffer", [])
    gens = [r.get("gen") for r in bb]
    if gens != [1, 2]:
        return dict(breakPoint="generation_invalid", reason=f"expected backbuffer gens [1, 2], got {gens}")

    for rec in bb:
        if not _mismatches_zero(rec):
            return dict(breakPoint="backbuffer", gen=rec.get("gen"), reason="backbuffer black or mismatched")

    pre = by_layer.get("wl_shm_precommit", [])
    if pre:
        if [r.get("gen") for r in pre] != [1, 2]:
            return dict(breakPoint="generation_invalid", reason="wl_shm_precommit generations do not match [1, 2]")
        for rec in pre:
            try:
                validate_shm_layout(
                    rec.get("format"),
                    rec.get("width"),
                    rec.get("height"),
                    rec.get("stride"),
                    rec.get("offset"),
                    rec.get("bytes"),
                )
            except ValueError as err:
                return dict(breakPoint="shm_layout_invalid", gen=rec.get("gen"), reason=str(err))
            if not _mismatches_zero(rec):
                return dict(breakPoint="wl_shm_precommit", gen=rec.get("gen"),
                            reason="wl_shm buffer black or mismatched before commit")

    commits = by_layer.get("wl_shm_commit", [])
    if pre and [r.get("gen") for r in commits] != [1, 2]:
        return dict(breakPoint="wl_shm_commit", reason=f"expected commits [1, 2], got {[r.get('gen') for r in commits]}")

    waits = by_layer.get("swap_wait", [])
    for rec in waits:
        if rec.get("timedOut"):
            return dict(breakPoint="wl_buffer_release_or_callback", gen=rec.get("gen"),
                        reason=rec.get("reason", "swap wait timed out"))

    if compositor is None:
        return dict(breakPoint="compositor_unmeasured", reason="no compositor capture provided")
    if not _mismatches_zero(compositor):
        return dict(breakPoint="compositor", gen=compositor.get("gen", 2),
                    reason="compositor output black or mismatched",
                    mismatches=compositor.get("mismatches"))

    if android is None:
        return dict(breakPoint="none_headless_only", android="unmeasured",
                    reason="headless compositor passed; Android display not measured")
    if not _mismatches_zero(android):
        return dict(breakPoint="android_output", reason="Android surface black or mismatched")
    return dict(breakPoint="none", android="pass")


def load_layer_log(path):
    records = []
    for raw in Path(path).read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("OE_FRAME_LAYER "):
            line = line[len("OE_FRAME_LAYER "):]
        elif line.startswith("OE_WINDOW_LAYER "):
            line = line[len("OE_WINDOW_LAYER "):]
        records.append(json.loads(line))
    return records


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path, help="PNG of the focused, unscaled, undecorated test window")
    parser.add_argument("--origin", nargs=2, type=int, metavar=("X", "Y"),
                        help="client origin in output pixels, default centred")
    parser.add_argument("--gen", type=int, choices=(1, 2), default=2,
                        help="expected frame generation (1=green, 2=red, default=2)")
    parser.add_argument("--layers", type=Path, default=None,
                        help="optional JSONL layer trace from WindowProbe/shm_layer_trace")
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
        rgb = area.convert("RGB").tobytes()
        count = mismatches_frame(rgb, gen=args.gen)
        stats = pixel_stats(rgb)
    out = dict(origin=[x, y], gen=args.gen, pixels=WIDTH * HEIGHT, mismatches=count,
               fnv1a64=stats["fnv1a64"], nonzeroPixels=stats["nonzeroPixels"], allBlack=stats["allBlack"])
    if args.layers is not None:
        out["diagnosis"] = diagnose_layers(load_layer_log(args.layers), compositor=out)
    print(json.dumps(out))
    return int(count != 0)


if __name__ == "__main__":
    raise SystemExit(main())
