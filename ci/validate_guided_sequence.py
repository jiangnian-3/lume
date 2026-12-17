#!/usr/bin/env python3
"""Verify first content page's every guided camera stop was captured, in order."""
from __future__ import annotations

import re
import sys
from pathlib import Path

CAMERA = re.compile(r"GuidedPanelCamera: mode=(paged|webtoon) page=(\d+) stop=(\d+)/(\d+)")


def validate(mode: str, frames_dir: Path, target_page: int = 1) -> tuple[int, int]:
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
    # Each target must first appear in reading order. Repeated log lines are tolerated
    # only if they repeat the same stop as the preceding one; the observed distinct
    # sequence must be monotonic and cover every numbered stop exactly once.
    distinct: list[int] = []
    for stop in seen:
        if not distinct or distinct[-1] != stop:
            distinct.append(stop)
    if distinct != list(range(1, len(expected) + 1)):
        raise ValueError(f"{mode} page {target_page} stops were not captured in reading order: {distinct}")
    return len(expected), len(seen)


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: validate_guided_sequence.py <paged|webtoon> <frames-dir>", file=sys.stderr)
        return 2
    mode, directory = sys.argv[1], Path(sys.argv[2])
    if mode not in {"paged", "webtoon"}:
        print("mode must be paged or webtoon", file=sys.stderr)
        return 2
    try:
        total, records = validate(mode, directory)
    except (OSError, ValueError) as error:
        print(f"GUIDED_SEQUENCE_FAIL mode={mode}: {error}", file=sys.stderr)
        return 1
    print(f"GUIDED_SEQUENCE_OK mode={mode} page=1 stops={total}/{total} camera_records={records}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
