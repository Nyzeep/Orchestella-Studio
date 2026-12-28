#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Generate an optional QA-only full sRGB->P3 table from a display profile.

No reference pixels are sampled. The table is indexed by all 2^24 possible
colors, independently of the editor, its state and the captured frame.
"""
import argparse
import hashlib
import io
from pathlib import Path


def build(profile, output):
    from PIL import Image, ImageCms
    destination = ImageCms.ImageCmsProfile(io.BytesIO(profile))
    if ImageCms.getProfileDescription(destination).strip() not in (
            "Display P3 Gamut with sRGB Transfer", "Display P3"):
        raise ValueError("expected a Display P3 profile")
    transform = ImageCms.buildTransform(ImageCms.createProfile("sRGB"), destination,
                                        "RGB", "RGB", renderingIntent=1)
    b = Image.frombytes("L", (256, 256), bytes(range(256)) * 256)
    g = b.transpose(Image.Transpose.TRANSPOSE)
    with output.open("xb") as f:
        for r in range(256):
            colors = Image.merge("RGB", (Image.new("L", g.size, r), g, b))
            f.write(ImageCms.applyTransform(colors, transform).tobytes())
    return hashlib.sha256(profile).hexdigest()


if __name__ == "__main__":
    from PIL import Image
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    with Image.open(args.capture, formats=["PNG"]) as screen:
        print(build(screen.info["icc_profile"], args.output))
