#!/usr/bin/env python3
"""Deterministic converter from Orchestella Android Vector Drawables to Flutter SVG assets.

Reads:
  - app/src/main/res/drawable/{oe3_distro_*,ic_distro_*,ic_oe_*,ic_sym_*}.xml
  - app/src/main/res/drawable-nodpi/mascot_original.png

Writes:
  - orchestella_flutter/assets/icons/<name>.svg
  - orchestella_flutter/assets/images/mascot_original.png
  - orchestella_flutter/lib/ui/core/icons/orchestella_icon_assets.g.dart

Re-run whenever Android vector icons change so Flutter stays 1:1 in sync.
"""

from __future__ import annotations

import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
PREFIXES = ("oe3_distro_", "ic_distro_", "ic_oe_", "ic_sym_")


def normalize_android_color(raw: str | None) -> tuple[str | None, float | None]:
    """Converts Android color tokens (#AARRGGBB, #RRGGBB, @android:color/transparent, ?attr) to SVG (color, opacity)."""
    if raw is None:
        return None, None
    val = raw.strip()
    if not val or val in ("@android:color/transparent", "@null", "none"):
        return "none", None
    if val.startswith("?") or val.startswith("@"):
        # Theme-tinted monochrome vector -> render pure black so Flutter ColorFilter tints cleanly.
        return "#000000", None
    if val.startswith("#"):
        hex_part = val[1:]
        if len(hex_part) == 6:
            return f"#{hex_part.upper()}", None
        if len(hex_part) == 8:
            alpha = int(hex_part[0:2], 16) / 255.0
            rgb = hex_part[2:].upper()
            if alpha <= 0.0:
                return "none", None
            opacity = None if alpha >= 0.999 else round(alpha, 4)
            return f"#{rgb}", opacity
        if len(hex_part) == 3:
            rgb = "".join(ch * 2 for ch in hex_part).upper()
            return f"#{rgb}", None
    return "#000000", None


def build_group_transform(elem: ET.Element) -> str | None:
    tx = float(elem.attrib.get(f"{ANDROID_NS}translateX", "0"))
    ty = float(elem.attrib.get(f"{ANDROID_NS}translateY", "0"))
    px = float(elem.attrib.get(f"{ANDROID_NS}pivotX", "0"))
    py = float(elem.attrib.get(f"{ANDROID_NS}pivotY", "0"))
    rot = float(elem.attrib.get(f"{ANDROID_NS}rotation", "0"))
    sx = float(elem.attrib.get(f"{ANDROID_NS}scaleX", "1"))
    sy = float(elem.attrib.get(f"{ANDROID_NS}scaleY", "1"))

    ops: list[str] = []
    if tx != 0.0 or ty != 0.0:
        ops.append(f"translate({tx:g} {ty:g})")
    has_pivot_op = rot != 0.0 or sx != 1.0 or sy != 1.0
    if has_pivot_op and (px != 0.0 or py != 0.0):
        ops.append(f"translate({px:g} {py:g})")
    if rot != 0.0:
        ops.append(f"rotate({rot:g})")
    if sx != 1.0 or sy != 1.0:
        ops.append(f"scale({sx:g} {sy:g})")
    if has_pivot_op and (px != 0.0 or py != 0.0):
        ops.append(f"translate({-px:g} {-py:g})")
    return " ".join(ops) if ops else None


def convert_node(node: ET.Element, indent: str = "  ") -> list[str]:
    tag = node.tag.split("}")[-1]
    lines: list[str] = []

    if tag == "group":
        transform = build_group_transform(node)
        open_tag = f'{indent}<g transform="{transform}">' if transform else f"{indent}<g>"
        lines.append(open_tag)
        for child in node:
            lines.extend(convert_node(child, indent + "  "))
        lines.append(f"{indent}</g>")
        return lines

    if tag == "path":
        path_data = node.attrib.get(f"{ANDROID_NS}pathData", "").strip()
        if not path_data:
            return lines
        fill_raw = node.attrib.get(f"{ANDROID_NS}fillColor")
        fill_color, fill_alpha_from_hex = normalize_android_color(fill_raw)
        fill_alpha_attr = node.attrib.get(f"{ANDROID_NS}fillAlpha")
        fill_opacity = fill_alpha_from_hex
        if fill_alpha_attr is not None:
            a = float(fill_alpha_attr)
            fill_opacity = round((fill_opacity if fill_opacity is not None else 1.0) * a, 4)

        stroke_raw = node.attrib.get(f"{ANDROID_NS}strokeColor")
        stroke_color, stroke_alpha_from_hex = normalize_android_color(stroke_raw)
        stroke_alpha_attr = node.attrib.get(f"{ANDROID_NS}strokeAlpha")
        stroke_opacity = stroke_alpha_from_hex
        if stroke_alpha_attr is not None:
            a = float(stroke_alpha_attr)
            stroke_opacity = round((stroke_opacity if stroke_opacity is not None else 1.0) * a, 4)

        stroke_width = node.attrib.get(f"{ANDROID_NS}strokeWidth")
        stroke_cap = node.attrib.get(f"{ANDROID_NS}strokeLineCap")
        stroke_join = node.attrib.get(f"{ANDROID_NS}strokeLineJoin")
        fill_type = node.attrib.get(f"{ANDROID_NS}fillType")

        attrs: list[str] = [f'd="{path_data}"']
        attrs.append(f'fill="{fill_color if fill_color is not None else "none"}"')
        if fill_opacity is not None and fill_color not in (None, "none"):
            attrs.append(f'fill-opacity="{fill_opacity:g}"')
        if fill_type and fill_type.lower() == "evenodd":
            attrs.append('fill-rule="evenodd"')
        if stroke_color and stroke_color != "none":
            attrs.append(f'stroke="{stroke_color}"')
            if stroke_width:
                attrs.append(f'stroke-width="{stroke_width}"')
            if stroke_opacity is not None:
                attrs.append(f'stroke-opacity="{stroke_opacity:g}"')
            if stroke_cap:
                attrs.append(f'stroke-linecap="{stroke_cap}"')
            if stroke_join:
                attrs.append(f'stroke-linejoin="{stroke_join}"')
        lines.append(f"{indent}<path {' '.join(attrs)} />")
        return lines

    return lines


def convert_vector_xml_to_svg(xml_path: Path) -> str:
    tree = ET.parse(xml_path)
    root = tree.getroot()
    if root.tag.split("}")[-1] != "vector":
        raise ValueError(f"Expected <vector> root in {xml_path}, got {root.tag}")

    vw = root.attrib.get(f"{ANDROID_NS}viewportWidth", "24").strip()
    vh = root.attrib.get(f"{ANDROID_NS}viewportHeight", "24").strip()
    width = root.attrib.get(f"{ANDROID_NS}width", "24dp").replace("dp", "").strip()
    height = root.attrib.get(f"{ANDROID_NS}height", "24dp").replace("dp", "").strip()

    body_lines: list[str] = []
    for child in root:
        body_lines.extend(convert_node(child, indent="  "))

    svg_lines = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {vw} {vh}">',
        *body_lines,
        "</svg>",
        "",
    ]
    return "\n".join(svg_lines)


def to_camel_case(stem: str) -> str:
    parts = stem.split("_")
    return parts[0] + "".join(p.capitalize() for p in parts[1:])


def generate_dart_manifest(stems: list[str], out_path: Path) -> None:
    lines = [
        "// GENERATED CODE - DO NOT MODIFY BY HAND.",
        "// Generated by tools/flutter/sync_vector_assets.py from Android Vector Drawables.",
        "",
        "class OrchestellaIconAssets {",
        "  const OrchestellaIconAssets._();",
        "",
        "  static const String mascotOriginal = 'assets/images/mascot_original.png';",
        "",
    ]
    for stem in stems:
        const_name = to_camel_case(stem)
        lines.append(f"  static const String {const_name} = 'assets/icons/{stem}.svg';")
    lines.append("")
    lines.append("  static const List<String> allIcons = <String>[")
    for stem in stems:
        lines.append(f"    {to_camel_case(stem)},")
    lines.append("  ];")
    lines.append("}")
    lines.append("")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines), encoding="utf-8", newline="\n")


def main() -> int:
    repo_root = Path(__file__).resolve().parents[2]
    drawable_dir = repo_root / "app" / "src" / "main" / "res" / "drawable"
    nodpi_dir = repo_root / "app" / "src" / "main" / "res" / "drawable-nodpi"
    out_icons_dir = repo_root / "orchestella_flutter" / "assets" / "icons"
    out_images_dir = repo_root / "orchestella_flutter" / "assets" / "images"
    manifest_path = (
        repo_root
        / "orchestella_flutter"
        / "lib"
        / "ui"
        / "core"
        / "icons"
        / "orchestella_icon_assets.g.dart"
    )

    if not drawable_dir.is_dir():
        print(f"ERROR: drawable directory not found: {drawable_dir}", file=sys.stderr)
        return 1

    out_icons_dir.mkdir(parents=True, exist_ok=True)
    out_images_dir.mkdir(parents=True, exist_ok=True)

    xml_files = sorted(
        p for p in drawable_dir.glob("*.xml") if p.name.startswith(PREFIXES)
    )
    if not xml_files:
        print("ERROR: no matching vector XML drawables found.", file=sys.stderr)
        return 1

    stems: list[str] = []
    for xml_path in xml_files:
        svg_text = convert_vector_xml_to_svg(xml_path)
        svg_out = out_icons_dir / f"{xml_path.stem}.svg"
        svg_out.write_text(svg_text, encoding="utf-8", newline="\n")
        stems.append(xml_path.stem)

    mascot_src = nodpi_dir / "mascot_original.png"
    if not mascot_src.is_file():
        print(f"ERROR: mascot asset missing: {mascot_src}", file=sys.stderr)
        return 1
    shutil.copy2(mascot_src, out_images_dir / "mascot_original.png")

    generate_dart_manifest(stems, manifest_path)
    print(
        f"[sync_vector_assets] Exported {len(stems)} SVG icons + mascot_original.png -> "
        f"{out_icons_dir.relative_to(repo_root)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
