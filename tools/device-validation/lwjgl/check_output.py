#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check a private compositor capture and diagnose per-layer presentation breaks."""
import argparse
import hashlib
import io
import json
import math
from pathlib import Path
import re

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
    """Check observed failures before classifying missing evidence, across both streams."""
    phases = ("render_start", "render_done", "gl_finish", "swap_start", "swap_done", "poll_done")
    layers = ("backbuffer", "wl_shm_precommit", "swap_wait", "wl_shm_commit",
              "wl_callback_done", "wl_buffer_release")
    layout = ("format", "width", "height", "stride", "offset", "bytes")
    frames = {1: {}, 2: {}}
    missing = []
    lifecycle = []
    pending = {}
    surface = None
    for pos, rec in enumerate(records):
        if not isinstance(rec, dict) or not isinstance(rec.get("layer"), str):
            return _problem("invalid_record", "expected a named layer")
        layer, gen = rec["layer"], rec.get("gen")
        if layer not in layers and layer != "window_lifecycle":
            continue
        if type(gen) is not int or gen not in (1, 2):
            return _problem("generation_invalid", f"invalid {layer} generation")
        if layer == "window_lifecycle":
            lifecycle.append((gen, rec.get("phase")))
            continue
        event = layer
        if layer == "swap_wait":
            event = rec.get("phase")
            if event not in ("enter", "exit") or rec.get("timedOut"):
                return _problem(layer, "invalid or timed-out swap", gen)
        elif rec.get("phase") is not None:
            return _problem(layer, "unexpected phase", gen)
        if event in frames[gen]:
            point = "generation_invalid" if layer == "backbuffer" else layer
            return _problem(point, f"duplicate {event}", gen)
        frames[gen][event] = (pos, rec)

        checks = {}
        if layer in ("backbuffer", "wl_shm_precommit"):
            checks.update(mismatches=0, allBlack=False, width=WIDTH, height=HEIGHT)
        if layer == "backbuffer":
            checks.update(format="RGBA8", offset=0, stride=WIDTH * 4, bytes=WIDTH * HEIGHT * 4)
        if layer == "wl_shm_precommit" or event == "exit":
            checks["ok"] = True
        if layer == "wl_shm_commit":
            checks["flushOk"] = True
        for key, expected in checks.items():
            if key not in rec:
                missing.append((layer, f"missing {key}", gen))
            elif type(rec[key]) is not type(expected) or rec[key] != expected:
                return _problem(layer, f"invalid {key}", gen)
        if layer == "backbuffer":
            continue
        if layer in ("wl_shm_precommit", "wl_shm_commit"):
            if all(k in rec for k in layout):
                try:
                    validate_shm_layout(*(rec[k] for k in layout))
                except ValueError as err:
                    return _problem("shm_layout_invalid", str(err), gen)
            else:
                missing.append((layer, "incomplete SHM layout", gen))
        if "surface" not in rec:
            missing.append((layer, "missing surface", gen))
        elif (type(rec["surface"]) is not int or rec["surface"] <= 0
              or (surface is not None and rec["surface"] != surface)):
            return _problem(layer, "wrong surface", gen)
        else:
            surface = rec["surface"]

        if layer in ("wl_shm_commit", "wl_buffer_release"):
            if "buffer" not in rec:
                missing.append((layer, "missing buffer", gen))
                continue
            buf = rec["buffer"]
            if type(buf) is not int or buf <= 0:
                return _problem(layer, "invalid buffer", gen)
            if layer == "wl_shm_commit":
                if buf in pending:
                    return _problem("buffer_in_use", f"still held by generation {pending[buf]}", gen)
                pending[buf] = gen
            elif buf in pending and pending[buf] == gen:
                del pending[buf]
            elif buf in pending or ("wl_shm_commit" in frames[gen] and "buffer" in frames[gen]["wl_shm_commit"][1]):
                return _problem(layer, "release does not match commit", gen)

    # Record order is meaningful within each stream. A callback or release
    # may arrive during the next frame, but never before its own commit.
    previous = -1
    for gen, events in frames.items():
        for event in ("wl_shm_precommit", "enter", "exit", "wl_shm_commit"):
            if event in events:
                pos = events[event][0]
                if pos <= previous:
                    return _problem("swap_wait", "invalid submit sequence", gen)
                previous = pos
        if "wl_shm_commit" in events:
            commit_pos, commit = events["wl_shm_commit"]
            for name in ("wl_callback_done", "wl_buffer_release"):
                if name in events and events[name][0] < commit_pos:
                    return _problem(name, "event before commit", gen)
            if "wl_shm_precommit" in events:
                pre = events["wl_shm_precommit"][1]
                for key in layout:
                    if key in pre and key in commit and pre[key] != commit[key]:
                        return _problem("wl_shm_commit", f"inconsistent {key}", gen)
    if ("backbuffer" in frames[1] and "backbuffer" in frames[2]
            and frames[1]["backbuffer"][0] > frames[2]["backbuffer"][0]):
        return _problem("generation_invalid", "out-of-order backbuffers")
    ordered = [(g, p) for g in (1, 2) for p in phases]
    if lifecycle != [key for key in ordered if key in lifecycle]:
        return _problem("window_lifecycle", "invalid or out-of-order Java trace")
    if missing:
        return _problem(*missing[0], missing=True)
    for layer in layers:
        for gen in (1, 2):
            for event in (("enter", "exit") if layer == "swap_wait" else (layer,)):
                if event not in frames[gen]:
                    point = "generation_invalid" if layer == "backbuffer" else layer
                    return _problem(point, f"missing {event}", gen, missing=True)
    if lifecycle != ordered:
        return _problem("window_lifecycle", "incomplete Java trace", missing=True)
    return None


def _session_receipts(root, layers):
    """Corroborate the local live receiver and guest run, independently of pixel equality."""
    def read(name):
        path = root / name
        if path.is_symlink() or path.stat().st_nlink != 1:
            raise ValueError("aliased evidence")
        return path.read_bytes()

    log = read("receiver.log").decode("utf-8").splitlines()
    events = [re.fullmatch(r"I/OEFrameQA\(\s*([1-9]\d*)\): (.+)", line) for line in log]
    if (len(events) != 3 or not all(events) or len({m[1] for m in events}) != 1
            or [m[2] for m in events] != ["receiver_ready", "committed gen=1", "committed gen=2"]):
        raise ValueError("missing or inconsistent receiver commits")
    result = json.loads(read("result.json"))
    window = result["window"]
    if (result["requireInput"] is not True or result["traceLayers"] is not True
            or type(result["returncode"]) is not int or result["returncode"] != 0
            or result["layers"] != layers or window["stage"] != "done" or window["cleanup"] != "complete"
            or window["verifiedFrames"] != "2" or window["verifiedPixels"] != str(2 * WIDTH * HEIGHT)
            or window["firstCorrectFrame"] != "0" or window["input"] != "complete"
            or any(window[k] != "true" for k in ("left", "right", "relative", "scroll", "wPressed",
                                                   "wReleased", "escape"))
            or read("inputs.txt").strip() != b"Wayland isolated seat events dispatched"):
        raise ValueError("guest input or trace does not match the receiver batch")

    previous = 0
    for gen, key in enumerate(("first", "actual"), 1):
        receipt = json.loads(read(f"stream-{gen}.json"))
        source = read(key + ".png")
        screen = read("screen-" + key + ".png")
        if (type(receipt["gen"]) is not int or receipt["gen"] != gen or source == screen
                or source != read("fresh-" + key + ".png")
                or receipt["sha256"] != hashlib.sha256(source).hexdigest()):
            raise ValueError("source or generation does not match the receiver batch")
        start = float(receipt["readyPhoneUptimeS"])
        received, committed = receipt["receiverNs"], receipt["commitNs"]
        end = receipt["afterScreencapS"]
        if (type(received) is not int or type(committed) is not int or type(end) not in (int, float)
                or not math.isfinite(end) or not previous < start <= received / 1e9 <= committed / 1e9 <= end):
            raise ValueError("invalid receiver timeline")
        previous = end
        yield gen, source, screen, receipt["display"]


def verify_android_session(capture, screen, layers, gen):
    """A matching image alone never establishes Android provenance.

    Check the original batch layout and both receiver receipts. This is
    consistency checking of externally collected evidence, not attestation.
    """
    from PIL import Image
    root = capture.parent
    key = "first" if gen == 1 else "actual"
    if (capture.name != key + ".png" or screen.name != "screen-" + key + ".png"
            or layers.name != "layers.jsonl" or layers.is_symlink()
            or screen.parent.resolve() != root.resolve() or layers.parent.resolve() != root.resolve()):
        return dict(status="failed", reason="expected distinct files from the same receiver session")
    try:
        records = load_layer_log(layers)
        if problem := check_transport(records):
            return problem
        for number, source, screenshot, receipt in _session_receipts(root, records):
            with Image.open(io.BytesIO(source), formats=["PNG"]) as image:
                if (image.size != (1280, 720) or image.is_animated
                        or image.convert("RGBA").getchannel("A").getextrema() != (255, 255)):
                    raise ValueError("invalid live compositor frame")
                rgb = image.crop((160, 90, 1120, 630)).convert("RGB").tobytes()
            with Image.open(io.BytesIO(screenshot), formats=["PNG"]) as image:
                if image.size != (WIDTH, HEIGHT):
                    raise ValueError("expected the original client crop")
                frame = android_frame(image, (0, 0), rgb, number)
                frame["rawSrgbMismatches"] = mismatches_frame(image.convert("RGB").tobytes(), number)
            # The receiver records the on-screen origin. The saved crop starts at zero.
            origin = receipt["origin"]
            if (not isinstance(origin, list) or len(origin) != 2
                    or any(type(v) is not int or not 0 <= v <= 4096 for v in origin)):
                raise ValueError("invalid display origin")
            frame["origin"] = origin
            if (frame["mismatches"] or any(type(receipt[k]) is not type(v) or receipt[k] != v
                                          for k, v in frame.items())):
                raise ValueError("display receipt mismatch")
    except (FileNotFoundError, KeyError):
        return dict(status="incomplete", reason="missing receiver or guest evidence")
    except (OSError, ValueError, TypeError, OverflowError):
        return dict(status="failed", reason="inconsistent receiver or guest evidence")
    return dict(status="corroborated", source="live_receiver", generations=[1, 2])


def diagnose_layers(records, compositor=None, android=None, *, evidence=None):
    problem = check_transport(records)
    if problem:
        if problem["status"] == "incomplete":
            # A missing earlier observation limits attribution, not the fact
            # that an independently measured image already failed.
            for name, frame in (("compositor", compositor), ("android_output", android)):
                if frame and (frame.get("allBlack") is True or frame.get("mismatches", 0) != 0):
                    return dict(problem, status="failed", observedFailure=name)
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
    if not evidence or evidence.get("status") != "corroborated":
        result = _problem("android_evidence", (evidence or {}).get("reason", "no receiver evidence"),
                          android["gen"], missing=not evidence or evidence.get("status") == "incomplete")
        return dict(result, android="unverified")
    return dict(status="passed", breakPoint="none", android="pass", source="live_receiver")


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
    parser.add_argument("--android", type=Path,
                        help="compare a client PNG and verify the live receiver batch beside the capture")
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
            out["pixelMatch"] = _mismatches_zero(out["android"])
            out["androidEvidence"] = verify_android_session(args.capture, args.android, args.layers, args.gen)
        out["diagnosis"] = diagnose_layers(load_layer_log(args.layers), compositor=out,
                                           android=out.get("android"), evidence=out.get("androidEvidence"))
    print(json.dumps(out))
    return int(count != 0 or (args.layers is not None and out["diagnosis"]["status"] != "passed"))


if __name__ == "__main__":
    raise SystemExit(main())
