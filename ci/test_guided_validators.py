#!/usr/bin/env python3
"""Regression tests for guided geometry and screenshot-difference validators."""
from __future__ import annotations

import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from validate_guided_geometry import check as check_geometry
from validate_guided_sequence import screenshot_change, validate as validate_sequence, validate_screenshot_differences


def png(path: Path, width: int, height: int, rgb: tuple[int, int, int]) -> None:
    def chunk(kind: bytes, payload: bytes) -> bytes:
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)

    row = b"\0" + bytes(rgb) * width
    data = b"\x89PNG\r\n\x1a\n"
    data += chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    data += chunk(b"IDAT", zlib.compress(row * height))
    data += chunk(b"IEND", b"")
    path.write_bytes(data)


def paged_log(tag: str, zoom: float, rect: tuple[float, float, float, float]) -> str:
    left, top, right, bottom = rect
    return "\n".join(
        [
            f"12:00 D GuidedFrame: frame={tag}",
            f"12:00 D GuidedPanelCamera: mode=paged page=1 stop=1/3 panel=PageRect scale={zoom}",
            f"12:00 D PanelSpotlight: page=Rect.fromLTRB(0, 0, 1000, 1000) hole=PageRect(left={left / 1000}, top={top / 1000}, right={right / 1000}, bottom={bottom / 1000}) viewport=Size(1000, 1000) cut=Rect.fromLTRB({left}, {top}, {right}, {bottom})",
        ]
    )


def webtoon_log(tag: str, zoom: float, rect: tuple[float, float, float, float]) -> str:
    left, top, right, bottom = rect
    return "\n".join(
        [
            f"12:00 D GuidedFrame: frame={tag}",
            f"12:00 D GuidedPanelCamera: mode=webtoon page=1 stop=1/3 panel=PageRect scale={zoom} screen=CameraRect(left={left}, top={top}, right={right}, bottom={bottom}) viewport=1000x1000",
        ]
    )


class GuidedValidatorTests(unittest.TestCase):
    def test_contained_panel_smaller_than_viewport_is_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.8, (100, 250, 900, 750)))
            result = check_geometry("paged", log, "paged-frame-01")
            self.assertIsNotNone(result)
            self.assertLess(result[2], 0.94)
            self.assertAlmostEqual(result[3], 1.8)

    def test_webtoon_whole_panel_can_be_contained_without_filling_viewport(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(webtoon_log("webtoon-frame-01", 0.42, (250, 100, 750, 900)))
            result = check_geometry("webtoon", log, "webtoon-frame-01")
            self.assertIsNotNone(result)
            self.assertLess(result[2], 0.94)
            self.assertAlmostEqual(result[3], 0.42)

    def test_clipped_panel_is_rejected_even_when_its_center_is_correct(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.0, (-20, 100, 1020, 900)))
            with self.assertRaisesRegex(ValueError, "clipped"):
                check_geometry("paged", log, "paged-frame-01")

    def test_automatic_zoom_above_limit_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 2.8, (30, 30, 970, 970)))
            with self.assertRaisesRegex(ValueError, "zoom"):
                check_geometry("paged", log, "paged-frame-01")

    def test_page_turn_without_panel_target_is_skipped(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text("12:00 D GuidedFrame: frame=paged-frame-02\n")
            self.assertIsNone(check_geometry("paged", log, "paged-frame-02"))

    def test_meaningful_camera_move_has_sufficient_screenshot_difference(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            previous = Path(directory) / "previous.png"
            current = Path(directory) / "current.png"
            png(previous, 80, 80, (20, 20, 20))
            png(current, 80, 80, (100, 100, 100))
            changed, mean_delta = screenshot_change(previous, current)
            self.assertGreaterEqual(changed, 0.15)
            self.assertGreaterEqual(mean_delta, 18)

    def test_full_sequence_validates_stop_order_and_screenshot_change(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            shades = (10, 100, 220, 30)
            for index, shade in enumerate(shades):
                png(root / f"paged-frame-{index:02d}.png", 80, 80, (shade, shade, shade))
            for stop in range(1, 4):
                tag = f"paged-frame-{stop:02d}"
                (root / f"{tag}.logcat.txt").write_text(
                    f"12:00 D GuidedFrame: frame={tag}\n12:00 D GuidedPanelCamera: mode=paged page=1 stop={stop}/3\n"
                )
            self.assertEqual((3, 3, 4), validate_sequence("paged", root))

    def test_sequence_validator_rejects_near_duplicate_frames(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            png(root / "paged-frame-00.png", 80, 80, (20, 20, 20))
            png(root / "paged-frame-01.png", 80, 80, (25, 25, 25))
            with self.assertRaisesRegex(ValueError, "near-duplicates"):
                validate_screenshot_differences("paged", root)

    def test_near_duplicate_screenshots_do_not_meet_pixel_change_floor(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            previous = Path(directory) / "previous.png"
            current = Path(directory) / "current.png"
            png(previous, 80, 80, (20, 20, 20))
            png(current, 80, 80, (25, 25, 25))
            changed, _ = screenshot_change(previous, current)
            self.assertLess(changed, 0.15)


if __name__ == "__main__":
    unittest.main()
