#!/usr/bin/env python3
"""Verify guided stop coverage and camera geometry; screenshots are a secondary signal."""
from __future__ import annotations

import math
import re
import sys
from dataclasses import dataclass
from pathlib import Path

from validate_guided_frame import decode_png

NUMBER = r"[-+0-9.eE]+"
CAMERA = re.compile(r"GuidedPanelCamera: mode=(paged|webtoon) page=(\d+) stop=(\d+)/(\d+)")
CENTER = re.compile(rf"\bcenter=({NUMBER}),({NUMBER})\b")
SCALE = re.compile(rf"\bscale=({NUMBER})\b")
VIEWPORT = re.compile(rf"\bviewport=(?:Size\()?({NUMBER})[,x]\s*({NUMBER})\)?")
FRAME_FILE = re.compile(r"^(paged|webtoon)-frame-(\d+)\.png$")
DIFF_SAMPLE_STEP = 4
DIFF_PIXEL_THRESHOLD = 18
MIN_CHANGED_FRACTION = 0.15
MIN_CAMERA_ADVANCE = 0.25
MERGE_SCALE_RATIO = 1.2


@dataclass(frozen=True)
class CameraTarget:
    frame_index: int
    page: int
    stop: int
    total: int
    center_x: float
    center_y: float
    scale: float
    viewport_width: float
    viewport_height: float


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
        raise ValueError(f"need at least two {mode} frame screenshots as a secondary visual signal")
    indexes = [index for index, _ in images]
    if indexes != list(range(indexes[0], indexes[-1] + 1)) or indexes[0] != 0:
        raise ValueError(f"{mode} screenshot sequence has gaps or does not start at frame 00: {indexes}")

    for (previous_index, previous), (current_index, current) in zip(images, images[1:]):
        changed_fraction, mean_delta = screenshot_change(previous, current)
        status = "OK" if changed_fraction >= MIN_CHANGED_FRACTION else "NOTE"
        print(
            f"GUIDED_IMAGE_DIFF_{status} mode={mode} frames={previous_index:02d}->{current_index:02d} "
            f"changed_pixels={changed_fraction:.3f} mean_rgb_delta={mean_delta:.1f} "
            f"(secondary; camera geometry is the movement gate)"
        )
    return len(images)


def parse_target(line: str, frame_index: int, match: re.Match[str]) -> CameraTarget:
    center_match = CENTER.search(line)
    scale_match = SCALE.search(line)
    viewport_match = VIEWPORT.search(line)
    if center_match is None or scale_match is None or viewport_match is None:
        raise ValueError(f"camera target lacks center, scale or viewport geometry: {line}")
    page, stop, total = map(int, match.groups()[1:])
    center_x, center_y = map(float, center_match.groups())
    scale = float(scale_match.group(1))
    viewport_width, viewport_height = map(float, viewport_match.groups())
    values = (center_x, center_y, scale, viewport_width, viewport_height)
    if not all(math.isfinite(value) for value in values) or scale <= 0 or viewport_width <= 0 or viewport_height <= 0:
        raise ValueError(f"invalid camera target geometry: {values}")
    return CameraTarget(frame_index, page, stop, total, center_x, center_y, scale, viewport_width, viewport_height)


def assert_meaningful_camera_steps(targets: dict[int, CameraTarget], mode: str) -> None:
    ordered = [targets[index] for index in sorted(targets)]
    for previous, current in zip(ordered, ordered[1:]):
        if previous.page != current.page:
            continue
        smaller_scale = min(previous.scale, current.scale)
        scale_ratio = max(previous.scale, current.scale) / smaller_scale
        shift_px = math.hypot(
            (current.center_x - previous.center_x) * smaller_scale,
            (current.center_y - previous.center_y) * smaller_scale,
        )
        short_viewport = min(
            previous.viewport_width,
            previous.viewport_height,
            current.viewport_width,
            current.viewport_height,
        )
        minimum = short_viewport * MIN_CAMERA_ADVANCE
        if shift_px < minimum and scale_ratio < MERGE_SCALE_RATIO:
            raise ValueError(
                f"{mode} adjacent camera stops {previous.stop}->{current.stop} should have merged: "
                f"center_shift={shift_px:.1f}px (<{minimum:.1f}), scale_ratio={scale_ratio:.3f} (<{MERGE_SCALE_RATIO:.1f})"
            )
        print(
            f"GUIDED_CAMERA_STEP_OK mode={mode} stops={previous.stop}->{current.stop} "
            f"center_shift={shift_px:.1f}px minimum={minimum:.1f}px scale_ratio={scale_ratio:.3f}"
        )


def validate(mode: str, frames_dir: Path, target_page: int = 1) -> tuple[int, int, int]:
    seen: list[int] = []
    expected: set[int] | None = None
    targets: dict[int, CameraTarget] = {}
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
            targets[stop_i] = parse_target(line, int(path.name.split("-")[-1].split(".")[0]), match)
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
    if set(targets) != expected:
        raise ValueError(f"{mode} page {target_page} camera targets lack geometry for stops {sorted(expected - set(targets))}")
    assert_meaningful_camera_steps(targets, mode)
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
        f"screenshots={screenshots} minimum_camera_advance={MIN_CAMERA_ADVANCE:.2f} "
        f"merge_scale_ratio={MERGE_SCALE_RATIO:.1f} image_diff_secondary_threshold={MIN_CHANGED_FRACTION:.2f}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
