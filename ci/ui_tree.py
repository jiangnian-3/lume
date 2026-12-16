#!/usr/bin/env python3
"""Read Android UIAutomator XML and compute interaction points from node bounds."""
from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Iterable

BOUNDS_RE = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")


def tree(path: str) -> tuple[ET.Element, list[ET.Element]]:
    root = ET.parse(path).getroot()
    return root, list(root.iter("node"))


def bounds(node: ET.Element) -> tuple[int, int, int, int] | None:
    match = BOUNDS_RE.fullmatch(node.get("bounds", ""))
    if not match:
        return None
    rect = tuple(map(int, match.groups()))
    if rect[2] <= rect[0] or rect[3] <= rect[1]:
        return None
    return rect


def value(node: ET.Element) -> str:
    return " ".join(part for part in (node.get("text", "").strip(), node.get("content-desc", "").strip()) if part)


def visible_nodes(nodes: Iterable[ET.Element]) -> list[ET.Element]:
    return [node for node in nodes if bounds(node) and node.get("visible-to-user", "true") != "false"]


def area(node: ET.Element) -> int:
    rect = bounds(node)
    return 0 if rect is None else (rect[2] - rect[0]) * (rect[3] - rect[1])


def describe(node: ET.Element) -> dict[str, object]:
    rect = bounds(node)
    if rect is None:
        raise ValueError("node has no non-empty bounds")
    x1, y1, x2, y2 = rect
    return {
        "text": node.get("text", ""),
        "content_desc": node.get("content-desc", ""),
        "package": node.get("package", ""),
        "class": node.get("class", ""),
        "bounds": f"[{x1},{y1}][{x2},{y2}]",
        "x": (x1 + x2) // 2,
        "y": (y1 + y2) // 2,
        "clickable": node.get("clickable", "false") == "true",
        "checkable": node.get("checkable", "false") == "true",
        "checked": node.get("checked"),
        "selected": node.get("selected"),
        "scrollable": node.get("scrollable", "false") == "true",
        "enabled": node.get("enabled", "true") == "true",
    }


def matching(nodes: Iterable[ET.Element], *, text: str | None, pattern: str | None, mode: str) -> list[ET.Element]:
    compiled = re.compile(pattern) if pattern else None
    out = []
    for node in visible_nodes(nodes):
        fields = (node.get("text", "").strip(), node.get("content-desc", "").strip())
        if text is not None:
            ok = any(field == text if mode == "exact" else text in field for field in fields)
        else:
            assert compiled is not None
            ok = any(compiled.search(field) for field in fields)
        if ok:
            out.append(node)
    return out


def pick_node(candidates: list[ET.Element]) -> ET.Element:
    if not candidates:
        raise LookupError("no visible UI node matched the selector")
    # Prefer a single semantic control (clickable/toggleable), but keep the label node as a
    # valid target when Compose exposes the label separately from its clickable parent.
    return max(
        candidates,
        key=lambda node: (
            node.get("enabled", "true") == "true",
            node.get("clickable", "false") == "true" or node.get("checkable", "false") == "true",
            node.get("checked") is not None,
            area(node),
        ),
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    has = sub.add_parser("has", help="exit 0 when text or content-description is present")
    has.add_argument("xml")
    selector = has.add_mutually_exclusive_group(required=True)
    selector.add_argument("--text")
    selector.add_argument("--regex")
    has.add_argument("--exact", action="store_true")

    pick = sub.add_parser("pick", help="select a UI node and return its bounds-derived center")
    pick.add_argument("xml")
    selector = pick.add_mutually_exclusive_group(required=True)
    selector.add_argument("--text")
    selector.add_argument("--regex")
    pick.add_argument("--exact", action="store_true")

    control = sub.add_parser("control", help="resolve the checkable/clickable ancestor for a semantic label")
    control.add_argument("xml")
    selector = control.add_mutually_exclusive_group(required=True)
    selector.add_argument("--text")
    selector.add_argument("--regex")
    control.add_argument("--exact", action="store_true")

    root_cmd = sub.add_parser("root", help="return center of the largest app-owned UI node")
    root_cmd.add_argument("xml")
    root_cmd.add_argument("--package", default="com.lume.app")

    scroll = sub.add_parser("scroll", help="derive a swipe inside the largest scrollable node")
    scroll.add_argument("xml")
    scroll.add_argument("--direction", choices=("up", "down"), default="up")
    scroll.add_argument("--package", default="com.lume.app")

    listing = sub.add_parser("list", help="list visible semantic nodes for diagnostics")
    listing.add_argument("xml")
    listing.add_argument("--package", default="")

    args = parser.parse_args()
    try:
        root, nodes = tree(args.xml)
        if args.command == "has":
            found = matching(nodes, text=args.text, pattern=args.regex, mode="exact" if args.exact else "contains")
            return 0 if found else 1
        if args.command in ("pick", "control"):
            candidates = matching(nodes, text=args.text, pattern=args.regex, mode="exact" if args.exact else "contains")
            if args.command == "pick":
                print(json.dumps(describe(pick_node(candidates)), ensure_ascii=False))
                return 0

            parents = {child: parent for parent in root.iter() for child in parent}
            controls: list[ET.Element] = []
            for candidate in candidates:
                ancestor = candidate
                while ancestor in parents:
                    ancestor = parents[ancestor]
                    if ancestor.get("checkable", "false") == "true" or ancestor.get("clickable", "false") == "true":
                        controls.append(ancestor)
                        break
            if not controls:
                raise LookupError("matching label has no checkable/clickable semantic ancestor")
            selected = max(
                controls,
                key=lambda node: (
                    node.get("checked") == "true" or node.get("selected") == "true",
                    node.get("checkable", "false") == "true",
                    node.get("clickable", "false") == "true",
                    area(node),
                ),
            )
            print(json.dumps(describe(selected), ensure_ascii=False))
            return 0
        if args.command == "root":
            candidates = [n for n in visible_nodes(nodes) if n.get("package") == args.package]
            if not candidates:
                raise LookupError(f"no visible node for package {args.package!r}")
            print(json.dumps(describe(max(candidates, key=area)), ensure_ascii=False))
            return 0
        if args.command == "scroll":
            candidates = [
                n for n in visible_nodes(nodes)
                if n.get("scrollable", "false") == "true" and (not n.get("package") or n.get("package") == args.package)
            ]
            if not candidates:
                raise LookupError("no visible scrollable node in UI hierarchy")
            node = max(candidates, key=area)
            x1, y1, x2, y2 = bounds(node)  # type: ignore[misc]
            x = (x1 + x2) // 2
            top = y1 + (y2 - y1) // 5
            bottom = y2 - (y2 - y1) // 5
            start, end = (bottom, top) if args.direction == "up" else (top, bottom)
            print(json.dumps({"bounds": describe(node)["bounds"], "x1": x, "y1": start, "x2": x, "y2": end}, ensure_ascii=False))
            return 0
        for index, node in enumerate(visible_nodes(nodes)):
            if args.package and node.get("package") != args.package:
                continue
            text = value(node)
            if not text and node.get("clickable") != "true" and node.get("scrollable") != "true":
                continue
            info = describe(node)
            print(
                f"{index:04d} text={info['text']!r} desc={info['content_desc']!r} "
                f"clickable={info['clickable']} checked={info['checked']} selected={info['selected']} "
                f"scrollable={info['scrollable']} bounds={info['bounds']}"
            )
        return 0
    except (ET.ParseError, OSError, LookupError, ValueError) as error:
        print(f"ui_tree: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
