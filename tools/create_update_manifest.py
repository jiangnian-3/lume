#!/usr/bin/env python3
"""Create deterministic, detached-signature update metadata from already verified release APKs."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

REPO = "jiangnian-3/lume"
APP_PACKAGE = "com.lume.app"
ADDON_PACKAGE = "com.lume.translate"
APP_FLAVORS = ("full", "manga", "ranobe")


def build_manifest(kind: str, tag: str, version_name: str, version_code: int, apk_root: Path) -> dict:
    if version_code <= 0:
        raise ValueError("version-code must be positive")
    if kind == "app":
        if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z][0-9A-Za-z.-]*)?", tag):
            raise ValueError("app tag must be vMAJOR.MINOR.PATCH with an optional -suffix")
        flavors = APP_FLAVORS
        package_name = APP_PACKAGE
        expected_version = tag[1:]
    elif kind == "translate":
        if not re.fullmatch(r"translate-v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z][0-9A-Za-z.-]*)?", tag):
            raise ValueError("translate tag must be translate-vMAJOR.MINOR.PATCH with an optional -suffix")
        flavors = ("translate",)
        package_name = ADDON_PACKAGE
        expected_version = tag.removeprefix("translate-v")
    else:
        raise ValueError(f"unknown kind: {kind}")
    if version_name != expected_version:
        raise ValueError(f"version-name {version_name!r} does not match tag {tag!r}")

    assets: dict[str, dict] = {}
    for flavor in flavors:
        source = apk_root / flavor / "release" / f"app-{flavor}-release.apk" if kind == "app" else apk_root / "translate-addon-release.apk"
        if not source.is_file() or source.stat().st_size <= 0:
            raise ValueError(f"missing or empty {flavor} release APK: {source}")
        name = f"lume-{tag}-{flavor}.apk" if kind == "app" else f"lume-{tag}.apk"
        assets[flavor] = {
            "name": name,
            "url": f"https://github.com/{REPO}/releases/download/{tag}/{name}",
            "size": source.stat().st_size,
            "sha256": hashlib.sha256(source.read_bytes()).hexdigest(),
        }
    return {
        "schemaVersion": 1,
        "packageName": package_name,
        "tag": tag,
        "versionName": version_name,
        "versionCode": version_code,
        "assets": assets,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--kind", choices=("app", "translate"), required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--apk-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        manifest = build_manifest(args.kind, args.tag, args.version_name, args.version_code, args.apk_root)
        # Stable exact UTF-8 bytes: the detached Ed25519 envelope covers these bytes including the LF.
        payload = (json.dumps(manifest, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(payload)
        print(f"UPDATE_MANIFEST_OK kind={args.kind} tag={args.tag} versionCode={args.version_code} flavors={','.join(manifest['assets'])} sha256={hashlib.sha256(payload).hexdigest()}")
        return 0
    except Exception as error:
        print(f"UPDATE_MANIFEST_FAIL: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
