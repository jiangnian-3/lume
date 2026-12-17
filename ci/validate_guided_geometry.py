#!/usr/bin/env python3
"""Check that guided camera frames are centered, fully contained, and zoom-capped."""
from __future__ import annotations

import math
import re
import sys
from pathlib import Path

NUMBER = r"[-+0-9.eE]+"
PAGED = re.compile(
    rf"page=Rect\.fromLTRB\(\s*({NUMBER}),\s*({NUMBER}),\s*({NUMBER}),\s*({NUMBER})\)"
    rf".*?hole=PageRect\(left=({NUMBER}), top=({NUMBER}), right=({NUMBER}), bottom=({NUMBER})\)"
    rf".*?viewport=Size\(\s*({NUMBER}),\s*({NUMBER})\)"
)
WEBTOON = re.compile(
    rf"screen=CameraRect\(left=({NUMBER}), top=({NUMBER}), right=({NUMBER}), bottom=({NUMBER})\)"
    rf" viewport=({NUMBER})x({NUMBER})"
)
SCALE = re.compile(rf"\bscale=({NUMBER})\b")

# GUIDED_PANEL_MAX_SCALE (2.5) times the 0.94 safety fill. A small numeric
# tolerance covers float formatting only; it must not mask a real zoom regression.
MAX_AUTOMATIC_ZOOM = 2.5 * 0.94 + 0.015
FRAME_FRACTION_LIMIT = 0.96


def last(lines: list[str], marker: str) -> str | None:
    matches = [line for line in lines if marker in line]
    return matches[-1] if matches else None


def check(mode: str, log_path: Path, tag: str) -> tuple[float, float, float, float, tuple[float, float, float, float]] | None:
    lines = log_path.read_text(encoding="utf-8", errors="replace").splitlines()
    marker = last(lines, f" D GuidedFrame: frame={tag}")
    if marker is None:
        if tag.endswith("-frame-00"):
            return None
        raise ValueError(f"missing frame marker for {tag}")
    frame_lines = lines[lines.index(marker) + 1 :]

    if mode == "paged":
        camera = last(frame_lines, " D GuidedPanelCamera: mode=paged ")
        if camera is None:
            # A page-turn frame shows the whole page, not a guided panel aperture.
            return None
        spotlight = last(frame_lines, " D PanelSpotlight: ")
        if spotlight is None:
            raise ValueError("paged camera moved but PanelSpotlight emitted no aperture geometry")
        match = PAGED.search(spotlight)
        if match is None:
            raise ValueError(f"cannot parse paged panel geometry: {spotlight}")
        page_left, page_top, page_right, page_bottom, left_f, top_f, right_f, bottom_f, width, height = map(float, match.groups())
        left = page_left + (page_right - page_left) * left_f
        top = page_top + (page_bottom - page_top) * top_f
        right = page_left + (page_right - page_left) * right_f
        bottom = page_top + (page_bottom - page_top) * bottom_f
    elif mode == "webtoon":
        camera = last(frame_lines, " D GuidedPanelCamera: mode=webtoon ")
        if camera is None:
            raise ValueError("webtoon frame has no guided panel camera record")
        match = WEBTOON.search(camera)
        if match is None:
            raise ValueError(f"cannot parse webtoon panel geometry: {camera}")
        left, top, right, bottom, width, height = map(float, match.groups())
    else:
        raise ValueError(f"unknown mode {mode!r}")

    scale_match = SCALE.search(camera)
    if scale_match is None:
        raise ValueError(f"camera record has no target scale for zoom-cap validation: {camera}")
    scale = float(scale_match.group(1))

    values = (left, top, right, bottom, width, height, scale)
    if not all(math.isfinite(value) for value in values):
        raise ValueError(f"non-finite panel geometry or scale: {values}")
    if width <= 0 or height <= 0 or right <= left or bottom <= top:
        raise ValueError(f"empty panel geometry: {values}")
    if scale <= 0 or scale > MAX_AUTOMATIC_ZOOM:
        raise ValueError(
            f"automatic zoom {scale:.3f}x exceeds the safe cap {MAX_AUTOMATIC_ZOOM:.3f}x"
        )

    center_x = abs((left + right) / 2 - width / 2)
    center_y = abs((top + bottom) / 2 - height / 2)
    fill = max((right - left) / width, (bottom - top) / height)
    tolerance_x = max(6.0, width * 0.03)
    tolerance_y = max(8.0, height * 0.03)
    if center_x > tolerance_x or center_y > tolerance_y:
        raise ValueError(
            f"selected panel center error={center_x:.1f}px,{center_y:.1f}px "
            f"(limits {tolerance_x:.1f}px,{tolerance_y:.1f}px), rect={left:.1f},{top:.1f},{right:.1f},{bottom:.1f}"
        )

    # The target rectangle represents the entire selected panel, so all four edges
    # must remain within the viewport. Unlike the old test, a panel need not fill it.
    edge_tolerance_x = max(2.0, width * 0.01)
    edge_tolerance_y = max(2.0, height * 0.01)
    if left < -edge_tolerance_x or right > width + edge_tolerance_x or top < -edge_tolerance_y or bottom > height + edge_tolerance_y:
        raise ValueError(
            f"selected panel is clipped by viewport: rect={left:.1f},{top:.1f},{right:.1f},{bottom:.1f} "
            f"viewport={width:.1f}x{height:.1f}"
        )
    if fill > FRAME_FRACTION_LIMIT:
        raise ValueError(
            f"selected panel exceeds safety-frame limit: max_dimension_ratio={fill:.3f} "
            f"(limit {FRAME_FRACTION_LIMIT:.2f})"
        )
    return center_x, center_y, fill, scale, (left, top, right, bottom)


def main() -> int:
    if len(sys.argv) != 4:
        print("usage: validate_guided_geometry.py <paged|webtoon> <frame-tag> <logcat.txt>", file=sys.stderr)
        return 2
    mode, tag, path = sys.argv[1], sys.argv[2], Path(sys.argv[3])
    try:
        result = check(mode, path, tag)
    except (OSError, ValueError) as error:
        print(f"GUIDED_PANEL_GEOMETRY_FAIL mode={mode} tag={tag}: {error}", file=sys.stderr)
        return 1
    if result is None:
        print(f"GUIDED_PANEL_GEOMETRY_SKIP mode={mode} tag={tag}: whole-page turn frame")
        return 0
    cx, cy, fill, scale, rect = result
    print(
        f"GUIDED_PANEL_GEOMETRY_OK mode={mode} tag={tag} center_error={cx:.1f}px,{cy:.1f}px "
        f"fill={fill:.3f} zoom={scale:.3f}x rect={rect[0]:.1f},{rect[1]:.1f},{rect[2]:.1f},{rect[3]:.1f}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
