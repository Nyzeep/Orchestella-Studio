#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check a private compositor capture and diagnose per-layer presentation breaks."""
import argparse
import hashlib
import io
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
    if type(fmt) not in (int, str) or fmt not in VALID_SHM_FORMATS:
        raise ValueError(f"unsupported wl_shm format: {fmt!r}")
    if any(type(v) is not int for v in (width, height, stride, offset, buf_size)):
        raise ValueError("non-integer wl_shm layout")
    if width <= 0 or height <= 0:
        raise ValueError(f"invalid dimensions: {width}x{height}")
    if stride < width * 4 or (stride % 4) != 0:
        raise ValueError(f"invalid stride: {stride} for width {width}")
    if offset < 0 or (offset % 4) != 0:
        raise ValueError(f"invalid offset: {offset}")
    required = offset + stride * height
    if buf_size < required:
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


def android_frame(image, origin, source, gen):
    """Compare all displayed pixels in the screenshot's own encoding.

    The source is the verified sRGB compositor crop. Converting the quantized
    screenshot back to sRGB can lose information, particularly near gamut edges.
    """
    from PIL import Image, ImageCms
    x, y = origin
    if (getattr(image, "is_animated", False) or max(image.size) > 4096 or not 0 <= x <= image.width - WIDTH
            or not 0 <= y <= image.height - HEIGHT or mismatches_frame(source, gen)):
        raise ValueError("invalid Android capture, origin or compositor reference")
    area = image.crop((x, y, x + WIDTH, y + HEIGHT))
    if area.convert("RGBA").getchannel("A").getextrema() != (255, 255):
        raise ValueError("expected an opaque Android output")
    profile = image.info.get("icc_profile")
    expected = source
    encoding = "sRGB"
    if profile is not None:
        native = ImageCms.ImageCmsProfile(io.BytesIO(profile))
        encoding = ImageCms.getProfileDescription(native).strip()
        if encoding not in ("Display P3 Gamut with sRGB Transfer", "Display P3", "sRGB IEC61966-2.1", "sRGB"):
            raise ValueError("unsupported Android color profile")
        expected = ImageCms.profileToProfile(
            Image.frombytes("RGB", (WIDTH, HEIGHT), source), ImageCms.createProfile("sRGB"), native,
            renderingIntent=1, outputMode="RGB",
        ).tobytes()
    rgb = area.convert("RGB").tobytes()
    errors = sum(rgb[i:i+3] != expected[i:i+3] for i in range(0, len(rgb), 3)) if rgb != expected else 0
    return dict(gen=gen, origin=[x, y], encoding=encoding, mismatches=errors,
                profileSha256=hashlib.sha256(profile).hexdigest() if profile else None,
                referenceFnv1a64=fnv1a64(expected), **pixel_stats(rgb))


def _mismatches_zero(rec):
    return rec.get("allBlack") is False and type(rec.get("mismatches")) is int and rec["mismatches"] == 0


def _problem(layer, reason, gen=None, missing=False):
    return dict(status="incomplete" if missing else "failed", breakPoint=layer, gen=gen, reason=reason)


def check_transport(records):
    """Require both generations. Java and native streams need not interleave."""
    layers = ("backbuffer", "wl_shm_precommit", "swap_wait", "wl_shm_commit",
              "wl_callback_done", "wl_buffer_release")
    by_layer = {name: [] for name in layers}
    lifecycle = []
    for pos, rec in enumerate(records):
        if not isinstance(rec, dict) or not isinstance(rec.get("layer"), str):
            return _problem("invalid_record", "expected a named layer")
        layer, gen = rec.get("layer"), rec.get("gen")
        if layer == "window_lifecycle":
            if type(gen) is not int:
                return _problem(layer, "invalid window generation")
            lifecycle.append((gen, rec.get("phase")))
        if layer not in by_layer:
            continue
        if type(gen) is not int or gen not in (1, 2):
            return _problem("generation_invalid", f"invalid {layer} generation")
        if layer == "swap_wait" and rec.get("timedOut"):
            return _problem(layer, "swap wait timed out", gen)
        by_layer[layer].append((pos, rec))

    # Async events may be interleaved with a later frame. Never borrow its release.
    frames = {1: {}, 2: {}}
    for layer, items in by_layer.items():
        expected = [(1, None), (2, None)]
        if layer == "swap_wait":
            expected = [(g, phase) for g in (1, 2) for phase in ("enter", "exit")]
        keys = [(r["gen"], r.get("phase")) for _, r in items]
        point = "generation_invalid" if layer == "backbuffer" else layer
        if len(keys) > len(expected) or any(k not in expected or keys.count(k) != 1 for k in keys):
            return _problem(point, f"unexpected or duplicate {layer} event")
        for gen, phase in expected:
            if (gen, phase) not in keys:
                return _problem(point, f"missing {layer} {phase or 'event'}", gen, missing=True)
        if layer not in ("wl_buffer_release", "wl_callback_done") and keys != expected:
            return _problem(point, f"out-of-order {layer}")
        for pos, rec in items:
            gen = rec["gen"]
            frames[gen][rec.get("phase") or layer] = (pos, rec)
            if layer == "wl_shm_precommit":
                try:
                    validate_shm_layout(*(rec.get(k) for k in ("format", "width", "height", "stride", "offset", "bytes")))
                except ValueError as err:
                    return _problem("shm_layout_invalid", str(err), gen)
            if layer in ("backbuffer", "wl_shm_precommit"):
                if not _mismatches_zero(rec):
                    return _problem(layer, "black or mismatched pixels", gen,
                                    "allBlack" not in rec or "mismatches" not in rec)
                if (type(rec.get("width")) is not int or type(rec.get("height")) is not int
                        or rec["width"] != WIDTH or rec["height"] != HEIGHT):
                    return _problem(layer, "unexpected frame dimensions", gen)
                if layer == "backbuffer":
                    for key, value in (("format", "RGBA8"), ("offset", 0), ("stride", WIDTH * 4),
                                       ("bytes", WIDTH * HEIGHT * 4)):
                        if type(rec.get(key)) is not type(value) or rec[key] != value:
                            return _problem(layer, f"invalid {key}", gen, key not in rec)
            if layer == "wl_shm_precommit" or rec.get("phase") == "exit":
                if rec.get("ok") is not True:
                    return _problem(layer, "operation not confirmed", gen, "ok" not in rec)
            if layer == "wl_shm_commit" and rec.get("flushOk") is not True:
                return _problem(layer, "flush not confirmed", gen, "flushOk" not in rec)

    surface = frames[1]["wl_shm_precommit"][1].get("surface")
    previous_commit = -1
    for gen, events in frames.items():
        pre_pos, pre = events["wl_shm_precommit"]
        commit_pos, commit = events["wl_shm_commit"]
        if not previous_commit < pre_pos < events["enter"][0] < events["exit"][0] < commit_pos:
            return _problem("swap_wait", "invalid submit sequence", gen)
        previous_commit = commit_pos
        for name, (pos, rec) in events.items():
            if name == "backbuffer":
                continue
            if type(rec.get("surface")) is not int or rec["surface"] != surface or surface <= 0:
                return _problem(rec["layer"], "wrong surface", gen, "surface" not in rec)
            if name in ("wl_callback_done", "wl_buffer_release") and pos < commit_pos:
                return _problem(name, "event before commit", gen)
        for key in ("format", "width", "height", "stride", "offset", "bytes"):
            if type(commit.get(key)) is not type(pre[key]) or commit[key] != pre[key]:
                return _problem("wl_shm_commit", f"inconsistent {key}", gen, key not in commit)
        buffer = commit.get("buffer")
        release = events["wl_buffer_release"][1].get("buffer")
        if type(buffer) is not int or buffer <= 0 or type(release) is not int or buffer != release:
            return _problem("wl_buffer_release", "wrong buffer", gen, None in (buffer, release))
    phases = ("render_start", "render_done", "gl_finish", "swap_start", "swap_done", "poll_done")
    expected = [(g, p) for g in (1, 2) for p in phases]
    if lifecycle != expected:
        return _problem("window_lifecycle", "incomplete or out-of-order Java trace",
                        missing=len(lifecycle) < len(expected))
    return None


def diagnose_layers(records, compositor=None, android=None):
    problem = check_transport(records)
    if problem:
        return problem
    if compositor is None:
        return _problem("compositor_unmeasured", "no compositor capture", missing=True)
    if type(compositor.get("gen")) is not int or compositor["gen"] not in (1, 2):
        return _problem("generation_invalid", "invalid compositor generation", missing="gen" not in compositor)
    if not _mismatches_zero(compositor):
        return _problem("compositor", "compositor output black or mismatched", compositor.get("gen"))
    if android is None:
        return dict(status="passed", breakPoint="none_headless_only", android="unmeasured",
                    reason="headless compositor passed; Android display not measured")
    if (type(android.get("gen")) is not int or android["gen"] not in (1, 2)
            or android["gen"] != compositor.get("gen") or not _mismatches_zero(android)):
        return _problem("android_output", "Android frame mismatched", android.get("gen"))
    return dict(status="passed", breakPoint="none", android="pass")


def load_layer_log(path):
    records = []
    for raw in Path(path).read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("OE_FRAME_LAYER "):
            line = line[len("OE_FRAME_LAYER "):]
        elif line.startswith("OE_WINDOW_LAYER "):
            rec = json.loads(line[len("OE_WINDOW_LAYER "):])
            rec.setdefault("layer", "window_lifecycle")
            records.append(rec)
            continue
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
    parser.add_argument("--android", type=Path, help="unscaled PNG screenshot of this generation")
    parser.add_argument("--android-origin", nargs=2, type=int, metavar=("X", "Y"))
    args = parser.parse_args()
    if args.android and not args.layers:
        parser.error("--android requires --layers")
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
        if args.android and not count:
            with Image.open(args.android, formats=["PNG"]) as image:
                origin = args.android_origin or ((image.width - WIDTH) // 2, (image.height - HEIGHT) // 2)
                out["android"] = android_frame(image, origin, rgb, args.gen)
        out["diagnosis"] = diagnose_layers(load_layer_log(args.layers), compositor=out, android=out.get("android"))
    print(json.dumps(out))
    return int(count != 0 or (args.layers is not None and out["diagnosis"]["status"] != "passed"))


if __name__ == "__main__":
    raise SystemExit(main())
