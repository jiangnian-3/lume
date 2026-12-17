#!/usr/bin/env python3
"""Confirm the first visible Baozi catalog cover is actual image art, not a placeholder."""
from __future__ import annotations

import math
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from validate_guided_frame import decode_png

BOUNDS = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")


def rect(node: ET.Element) -> tuple[int, int, int, int] | None:
    match = BOUNDS.fullmatch(node.get("bounds", ""))
    return tuple(map(int, match.groups())) if match else None


def first_cover_region(xml_path: Path) -> tuple[int, int, int, int]:
    root = ET.parse(xml_path).getroot()
    parents = {child: parent for parent in root.iter() for child in parent}
    titles = []
    for node in root.iter("node"):
        text = (node.get("text") or "").strip()
        bounds = rect(node)
        if text and bounds and bounds[0] >= 60 and 140 <= bounds[1] < 582:
            titles.append((bounds[1], node, bounds))
    if not titles:
        raise ValueError("no visible catalog title text was found in the UI hierarchy")
    _, title_node, title = min(titles, key=lambda item: item[0])
    row = None
    ancestor = parents.get(title_node)
    while ancestor is not None:
        bounds = rect(ancestor)
        if bounds and ancestor.get("clickable") == "true":
            left, top, right, bottom = bounds
            if left <= title[0] and right >= title[2] and 48 <= bottom - top <= 140:
                row = bounds
                break
        ancestor = parents.get(ancestor)
    if row is None:
        raise ValueError("could not locate the title row bounds for its cover")
    left, top, right, bottom = row
    row_height = bottom - top
    # The catalog card places its cover at the row's leading inset and the title
    # after a small gap; these margins scale from the UIAutomator row bounds.
    x0 = left + round(row_height * 0.19)
    x1 = title[0] - round(row_height * 0.14)
    y0 = top + round(row_height * 0.12)
    y1 = bottom - round(row_height * 0.12)
    if x1 - x0 < 24 or y1 - y0 < 24:
        raise ValueError(f"derived cover crop is too small: {(x0, y0, x1, y1)}")
    return x0, y0, x1, y1


def check_cover(png_path: Path, xml_path: Path) -> tuple[tuple[int, int, int, int], int, float]:
    width, height, channels, rows = decode_png(png_path)
    x0, y0, x1, y1 = first_cover_region(xml_path)
    if x0 < 0 or y0 < 0 or x1 > width or y1 > height:
        raise ValueError(f"cover crop is outside screenshot bounds: {(x0, y0, x1, y1)} in {width}x{height}")
    histogram: dict[tuple[int, int, int], int] = {}
    count = 0
    for y in range(y0, y1):
        row = rows[y]
        for x in range(x0, x1):
            i = x * channels
            key = (row[i] >> 4, row[i + 1] >> 4, row[i + 2] >> 4)
            histogram[key] = histogram.get(key, 0) + 1
            count += 1
    entropy = -sum((n / count) * math.log2(n / count) for n in histogram.values())
    if len(histogram) < 96 or entropy < 4.5:
        raise ValueError(f"cover crop looks like a placeholder (colors={len(histogram)}, entropy={entropy:.2f} bits)")
    return (x0, y0, x1, y1), len(histogram), entropy


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: validate_baozi_cover.py <screenshot.png> <ui-hierarchy.xml>", file=sys.stderr)
        return 2
    try:
        crop, colors, entropy = check_cover(Path(sys.argv[1]), Path(sys.argv[2]))
    except Exception as error:
        print(f"BAOZI_COVER_FAIL: {error}", file=sys.stderr)
        return 1
    print(f"BAOZI_COVER_OK crop={crop} quantized_colors={colors} entropy={entropy:.2f}bits")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
