#!/usr/bin/env python3
"""Validate that a UIAutomator screenshot contains a rendered comic frame.

Reads Android `screencap -p` PNGs (8-bit RGB/RGBA, non-interlaced) using only the
Python standard library. The central region excludes status/navigation bars and
reader chrome; a quantized histogram rejects flat loaders, empty canvases, and
solid placeholder frames without requiring an image package on the CI runner.
"""
from __future__ import annotations

import math
import struct
import sys
import zlib
from pathlib import Path

SIGNATURE = b"\x89PNG\r\n\x1a\n"


def decode_png(path: Path) -> tuple[int, int, int, list[bytes]]:
    data = path.read_bytes()
    if not data.startswith(SIGNATURE):
        raise ValueError("invalid PNG signature")
    pos = len(SIGNATURE)
    width = height = depth = color = interlace = None
    compressed = bytearray()
    while pos + 12 <= len(data):
        length = struct.unpack_from(">I", data, pos)[0]
        kind = data[pos + 4 : pos + 8]
        start, end = pos + 8, pos + 8 + length
        if end + 4 > len(data):
            raise ValueError("truncated PNG chunk")
        payload = data[start:end]
        if kind == b"IHDR":
            width, height, depth, color, compression, filtering, interlace = struct.unpack(">IIBBBBB", payload)
            if compression != 0 or filtering != 0 or interlace != 0:
                raise ValueError("unsupported PNG encoding")
        elif kind == b"IDAT":
            compressed.extend(payload)
        elif kind == b"IEND":
            break
        pos = end + 4
    if width is None or height is None or depth != 8 or color not in (2, 6):
        raise ValueError(f"unsupported PNG: {width}x{height}, depth={depth}, color_type={color}")
    channels = 3 if color == 2 else 4
    bpp = channels
    stride = width * channels
    raw = zlib.decompress(compressed)
    if len(raw) != height * (stride + 1):
        raise ValueError("decoded scanline data does not match dimensions")
    rows: list[bytes] = []
    previous = bytearray(stride)
    cursor = 0
    for _ in range(height):
        filter_type = raw[cursor]
        cursor += 1
        row = bytearray(raw[cursor : cursor + stride])
        cursor += stride
        for i in range(stride):
            left = row[i - bpp] if i >= bpp else 0
            above = previous[i]
            upper_left = previous[i - bpp] if i >= bpp else 0
            if filter_type == 1:
                row[i] = (row[i] + left) & 255
            elif filter_type == 2:
                row[i] = (row[i] + above) & 255
            elif filter_type == 3:
                row[i] = (row[i] + ((left + above) >> 1)) & 255
            elif filter_type == 4:
                estimate = left + above - upper_left
                distances = (abs(estimate - left), abs(estimate - above), abs(estimate - upper_left))
                predictor = left if distances[0] <= distances[1] and distances[0] <= distances[2] else above if distances[1] <= distances[2] else upper_left
                row[i] = (row[i] + predictor) & 255
            elif filter_type != 0:
                raise ValueError(f"unknown PNG filter {filter_type}")
        rows.append(bytes(row))
        previous = row
    return width, height, channels, rows


def check_frame(path: Path) -> tuple[int, int, int, float]:
    width, height, channels, rows = decode_png(path)
    x0, x1 = int(width * 0.05), int(width * 0.95)
    y0, y1 = int(height * 0.12), int(height * 0.88)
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
    if len(histogram) < 24 or entropy < 1.5:
        raise ValueError(f"central artwork looks blank (colors={len(histogram)}, entropy={entropy:.2f} bits)")
    return width, height, len(histogram), entropy


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: validate_guided_frame.py <screencap.png>", file=sys.stderr)
        return 2
    path = Path(sys.argv[1])
    try:
        width, height, colors, entropy = check_frame(path)
    except (OSError, ValueError, zlib.error) as error:
        print(f"FRAME_CONTENT_FAIL {path}: {error}", file=sys.stderr)
        return 1
    print(f"FRAME_CONTENT_OK {path} size={width}x{height} quantized_colors={colors} entropy={entropy:.2f}bits")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
