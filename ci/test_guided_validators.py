#!/usr/bin/env python3
"""Regression tests for guided geometry and sequence validators."""
from __future__ import annotations

import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from validate_guided_geometry import check as check_geometry
from validate_guided_sequence import (
    assert_meaningful_camera_steps,
    screenshot_change,
    validate as validate_sequence,
    validate_screenshot_differences,
)
from validate_guided_sequence import CameraTarget

# Hand-marked from the checked-in 400x635 Baozi page-3 fixture. The second rectangle is the
# union of its panel and the speech balloon, independently of PageAnalyzer's output.
BAOZI_PANEL_2 = (0.61, 0.0362, 0.955, 0.4331)
BAOZI_SPEECH_BUBBLE = (0.79, 0.19, 0.95, 0.36)
BAOZI_PANEL_2_REQUIRED = (
    min(BAOZI_PANEL_2[0], BAOZI_SPEECH_BUBBLE[0]),
    min(BAOZI_PANEL_2[1], BAOZI_SPEECH_BUBBLE[1]),
    max(BAOZI_PANEL_2[2], BAOZI_SPEECH_BUBBLE[2]),
    max(BAOZI_PANEL_2[3], BAOZI_SPEECH_BUBBLE[3]),
)
BAOZI_PAGE3_REQUIRED = (
    (0.0375, 0.0362, 0.6025, 0.4331),
    BAOZI_PANEL_2_REQUIRED,
    (0.0375, 0.4488, 0.955, 0.6016),
    (0.0375, 0.6173, 0.955, 0.7811),
    (0.0375, 0.7969, 0.955, 0.948),
)


def png(path: Path, width: int, height: int, rgb: tuple[int, int, int]) -> None:
    def chunk(kind: bytes, payload: bytes) -> bytes:
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)

    row = b"\0" + bytes(rgb) * width
    data = b"\x89PNG\r\n\x1a\n"
    data += chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    data += chunk(b"IDAT", zlib.compress(row * height))
    data += chunk(b"IEND", b"")
    path.write_bytes(data)


def paged_log(
    tag: str,
    zoom: float,
    rect: tuple[float, float, float, float],
    zoom_class: str = "standard",
    page_bounds: tuple[float, float, float, float] = (0.0, 0.0, 1_000.0, 1_000.0),
) -> str:
    left, top, right, bottom = rect
    page_left, page_top, page_right, page_bottom = page_bounds
    l, t, r, b = left / 1000, top / 1000, right / 1000, bottom / 1000
    cut_left = page_left + (page_right - page_left) * l
    cut_top = page_top + (page_bottom - page_top) * t
    cut_right = page_left + (page_right - page_left) * r
    cut_bottom = page_top + (page_bottom - page_top) * b
    required = f"PageRect(left={l}, top={t}, right={r}, bottom={b})"
    return "\n".join(
        [
            f"12:00 D GuidedFrame: frame={tag}",
            f"12:00 D GuidedPanelCamera: mode=paged page=1 stop=1/3 panel={required} required={required} zoomClass={zoom_class} center=500,500 scale={zoom} currentScale=1.0 panOnly=false content=Size(1000, 1000) viewport=Size(1000, 1000)",
            f"12:00 D PanelSpotlight: page=Rect.fromLTRB({page_left}, {page_top}, {page_right}, {page_bottom}) hole={required} viewport=Size(1000, 1000) cut=Rect.fromLTRB({cut_left}, {cut_top}, {cut_right}, {cut_bottom})",
        ]
    )


def webtoon_log(
    tag: str,
    zoom: float,
    rect: tuple[float, float, float, float],
    zoom_class: str = "standard",
) -> str:
    left, top, right, bottom = rect
    required = "PageRect(left=0.25, top=0.1, right=0.75, bottom=0.9)"
    source = f"CameraRect(left=0, top=0, right={(right-left)/zoom}, bottom={(bottom-top)/zoom})"
    return "\n".join(
        [
            f"12:00 D GuidedFrame: frame={tag}",
            f"12:00 D GuidedPanelCamera: mode=webtoon page=1 stop=1/3 panel={required} required={required} zoomClass={zoom_class} center=500,500 scale={zoom} source={source} screen=CameraRect(left={left}, top={top}, right={right}, bottom={bottom}) viewport=1000x1000",
        ]
    )


def camera_target(stop: int, center_x: float, center_y: float, scale: float = 1.0) -> CameraTarget:
    return CameraTarget(
        frame_index=stop,
        page=1,
        stop=stop,
        total=3,
        center_x=center_x,
        center_y=center_y,
        scale=scale,
        viewport_width=1000.0,
        viewport_height=1000.0,
    )


class GuidedValidatorTests(unittest.TestCase):
    def test_complete_independently_supplied_required_rect_is_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.4, (100, 250, 900, 750)))
            result = check_geometry("paged", log, "paged-frame-01")
            self.assertIsNotNone(result)
            self.assertLess(result[2], 0.94)
            self.assertAlmostEqual(result[3], 1.4)

    def test_checked_in_baozi_required_annotations_cover_the_camera_frame(self) -> None:
        annotation = BAOZI_PAGE3_REQUIRED[1]
        required_px = tuple(value * 1_000 for value in annotation)
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(
                paged_log(
                    "paged-frame-01",
                    1.5,
                    required_px,
                    page_bounds=(-282.5, 265.35, 717.5, 1265.35),
                )
            )
            result = check_geometry("paged", log, "paged-frame-01")
            for actual, expected in zip(result[4], (327.5, 301.55, 672.5, 698.45)):
                self.assertAlmostEqual(expected, actual, places=5)
            self.assertLessEqual(result[0], 6.0)
            self.assertLessEqual(result[1], 6.0)

    def test_small_text_and_special_spread_have_separate_zoom_caps(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.85, (100, 100, 900, 900), "smalltext"))
            self.assertAlmostEqual(1.85, check_geometry("paged", log, "paged-frame-01")[3])
            log.write_text(paged_log("paged-frame-01", 2.35, (100, 100, 900, 900), "specialspread"))
            self.assertAlmostEqual(2.35, check_geometry("paged", log, "paged-frame-01")[3])

    def test_standard_zoom_above_ordinary_target_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.6, (100, 100, 900, 900)))
            with self.assertRaisesRegex(ValueError, "standard zoom"):
                check_geometry("paged", log, "paged-frame-01")

    def test_webtoon_required_source_bounds_are_contained(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(webtoon_log("webtoon-frame-01", 0.42, (250, 100, 750, 900)))
            result = check_geometry("webtoon", log, "webtoon-frame-01")
            self.assertIsNotNone(result)
            self.assertLess(result[2], 0.94)
            self.assertAlmostEqual(result[3], 0.42)

    def test_clipped_required_rect_is_rejected_even_when_its_center_is_correct(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 1.0, (-20, 100, 1020, 900)))
            with self.assertRaisesRegex(ValueError, "invalid required rect"):
                check_geometry("paged", log, "paged-frame-01")

    def test_required_rect_and_paged_spotlight_must_match(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            text = paged_log("paged-frame-01", 1.0, (100, 100, 900, 900))
            log.write_text(text.replace("hole=PageRect(left=0.1", "hole=PageRect(left=0.2"))
            with self.assertRaisesRegex(ValueError, "differs from required rect"):
                check_geometry("paged", log, "paged-frame-01")

    def test_automatic_zoom_above_special_cap_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "capture.logcat.txt"
            log.write_text(paged_log("paged-frame-01", 2.6, (30, 30, 970, 970), "specialspread"))
            with self.assertRaisesRegex(ValueError, "specialspread zoom"):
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

    def test_geometry_rejects_near_identical_camera_targets_even_if_pixels_change(self) -> None:
        targets = {1: camera_target(1, 10, 20), 2: camera_target(2, 100, 120)}
        with self.assertRaisesRegex(ValueError, "should have merged"):
            assert_meaningful_camera_steps(targets, "paged")

    def test_camera_shift_at_quarter_viewport_or_scale_ratio_at_1_2_is_not_merged(self) -> None:
        assert_meaningful_camera_steps({1: camera_target(1, 0, 0), 2: camera_target(2, 250, 0)}, "paged")
        assert_meaningful_camera_steps({1: camera_target(1, 0, 0), 2: camera_target(2, 1, 1, 1.2)}, "paged")

    def test_full_sequence_validates_stop_order_geometry_and_image_notes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            shades = (10, 100, 220, 30)
            centers = (0, 300, 600)
            for index, shade in enumerate(shades):
                png(root / f"paged-frame-{index:02d}.png", 80, 80, (shade, shade, shade))
            for stop, center in enumerate(centers, start=1):
                tag = f"paged-frame-{stop:02d}"
                (root / f"{tag}.logcat.txt").write_text(
                    f"12:00 D GuidedFrame: frame={tag}\n"
                    f"12:00 D GuidedPanelCamera: mode=paged page=1 stop={stop}/3 required=PageRect(left=0, top=0, right=1, bottom=1) zoomClass=standard center={center},0 scale=1.0 content=Size(1000, 1000) viewport=Size(1000, 1000)\n"
                )
            self.assertEqual((3, 3, 4), validate_sequence("paged", root))

    def test_near_duplicate_screenshots_are_only_a_secondary_note(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            png(root / "paged-frame-00.png", 80, 80, (20, 20, 20))
            png(root / "paged-frame-01.png", 80, 80, (25, 25, 25))
            self.assertEqual(2, validate_screenshot_differences("paged", root))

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
