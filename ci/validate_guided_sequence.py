#!/usr/bin/env python3
"""Verify guided camera stop coverage and meaningful image changes between captures."""
from __future__ import annotations

import re
import sys
from pathlib import Path

from validate_guided_frame import decode_png

CAMERA = re.compile(r"GuidedPanelCamera: mode=(paged|webtoon) page=(\d+) stop=(\d+)/(\d+)")
FRAME_FILE = re.compile(r"^(paged|webtoon)-frame-(\d+)\.png$")
DIFF_SAMPLE_STEP = 4
DIFF_PIXEL_THRESHOLD = 18
MIN_CHANGED_FRACTION = 0.15


def screenshot_change(previous: Path, current: Path) -> tuple[float, float]:
    width_a, height_a, channels_a, rows_a = decode_png(previous)
    width_b, height_b, channels_b, rows_b = decode_png(current)
    if (width_a, height_a) != (width_b, height_b):
        raise ValueError(f"frame dimensions changed between {previous.name} and {current.name}")
    x0, x1 = int(width_a * 0.05), int(width_a * 0.95)
    y0, y1 = int(height_a * 0.12), int(height_a * 0.88)
    changed = 0
    total = 0
    absolute_delta = 0
    for y in range(y0, y1, DIFF_SAMPLE_STEP):
        row_a, row_b = rows_a[y], rows_b[y]
        for x in range(x0, x1, DIFF_SAMPLE_STEP):
            ia, ib = x * channels_a, x * channels_b
            delta = sum(abs(row_a[ia + c] - row_b[ib + c]) for c in range(3)) // 3
            absolute_delta += delta
            changed += delta >= DIFF_PIXEL_THRESHOLD
            total += 1
    if total == 0:
        raise ValueError("screenshot has no pixels in the guided-artwork comparison region")
    return changed / total, absolute_delta / total


def validate_screenshot_differences(mode: str, frames_dir: Path) -> int:
    images = []
    for path in frames_dir.glob(f"{mode}-frame-*.png"):
        match = FRAME_FILE.fullmatch(path.name)
        if match and match.group(1) == mode:
            images.append((int(match.group(2)), path))
    images.sort()
    if len(images) < 2:
        raise ValueError(f"need at least two {mode} frame screenshots to assess camera movement")
    indexes = [index for index, _ in images]
    if indexes != list(range(indexes[0], indexes[-1] + 1)) or indexes[0] != 0:
        raise ValueError(f"{mode} screenshot sequence has gaps or does not start at frame 00: {indexes}")

    for (previous_index, previous), (current_index, current) in zip(images, images[1:]):
        changed_fraction, mean_delta = screenshot_change(previous, current)
        if changed_fraction < MIN_CHANGED_FRACTION:
            raise ValueError(
                f"{mode} adjacent screenshots {previous_index:02d}->{current_index:02d} are near-duplicates: "
                f"changed_pixels={changed_fraction:.3f} (minimum {MIN_CHANGED_FRACTION:.2f}), "
                f"mean_rgb_delta={mean_delta:.1f}"
            )
        print(
            f"GUIDED_IMAGE_DIFF_OK mode={mode} frames={previous_index:02d}->{current_index:02d} "
            f"changed_pixels={changed_fraction:.3f} mean_rgb_delta={mean_delta:.1f}"
        )
    return len(images)


def validate(mode: str, frames_dir: Path, target_page: int = 1) -> tuple[int, int, int]:
    seen: list[int] = []
    expected: set[int] | None = None
    for path in sorted(frames_dir.glob(f"{mode}-frame-*.logcat.txt")):
        text = path.read_text(encoding="utf-8", errors="replace")
        lines = text.splitlines()
        expected_marker = f" D GuidedFrame: frame={path.name.removesuffix('.logcat.txt')}"
        markers = [index for index, line in enumerate(lines) if expected_marker in line]
        for index, line in enumerate(lines):
            match = CAMERA.search(line)
            if not match:
                continue
            line_mode, page, stop, total = match.groups()
            if line_mode != mode or int(page) != target_page:
                continue
            if not markers:
                raise ValueError(f"camera target in {path.name} has no matching GuidedFrame marker")
            if index < markers[-1]:
                continue
            stop_i, total_i = int(stop), int(total)
            if expected is None:
                expected = set(range(1, total_i + 1))
            elif expected != set(range(1, total_i + 1)):
                raise ValueError(f"camera stop total changed during {mode} page {target_page}: {len(expected)} -> {total_i}")
            seen.append(stop_i)
    if expected is None:
        raise ValueError(f"no guided camera target was captured for {mode} page {target_page}")
    if len(expected) < 3:
        raise ValueError(f"expected a multi-panel content page, found only {len(expected)} guided stop(s)")
    unique = set(seen)
    missing = sorted(expected - unique)
    if missing:
        raise ValueError(f"{mode} page {target_page} camera stops incomplete: saw {sorted(unique)}, missing {missing} of {len(expected)}")
    distinct: list[int] = []
    for stop in seen:
        if not distinct or distinct[-1] != stop:
            distinct.append(stop)
    if distinct != list(range(1, len(expected) + 1)):
        raise ValueError(f"{mode} page {target_page} stops were not captured in reading order: {distinct}")
    screenshot_count = validate_screenshot_differences(mode, frames_dir)
    return len(expected), len(seen), screenshot_count


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: validate_guided_sequence.py <paged|webtoon> <frames-dir>", file=sys.stderr)
        return 2
    mode, directory = sys.argv[1], Path(sys.argv[2])
    if mode not in {"paged", "webtoon"}:
        print("mode must be paged or webtoon", file=sys.stderr)
        return 2
    try:
        total, records, screenshots = validate(mode, directory)
    except (OSError, ValueError) as error:
        print(f"GUIDED_SEQUENCE_FAIL mode={mode}: {error}", file=sys.stderr)
        return 1
    print(
        f"GUIDED_SEQUENCE_OK mode={mode} page=1 stops={total}/{total} camera_records={records} "
        f"screenshots={screenshots} minimum_changed_pixels={MIN_CHANGED_FRACTION:.2f}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
