from __future__ import annotations

import hashlib
from pathlib import Path
import tempfile
import unittest

from create_update_manifest import ADDON_PACKAGE, APP_FLAVORS, APP_PACKAGE, build_manifest


class UpdateManifestTests(unittest.TestCase):
    def test_app_manifest_covers_every_flavor_with_exact_hash_and_release_url(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            expected: dict[str, bytes] = {}
            for flavor in APP_FLAVORS:
                path = root / flavor / "release" / f"app-{flavor}-release.apk"
                path.parent.mkdir(parents=True)
                expected[flavor] = f"fake-{flavor}-apk".encode()
                path.write_bytes(expected[flavor])

            manifest = build_manifest("app", "v1.2.3", "1.2.3", 42, root)
            self.assertEqual(APP_PACKAGE, manifest["packageName"])
            self.assertEqual(set(APP_FLAVORS), set(manifest["assets"]))
            for flavor, data in expected.items():
                asset = manifest["assets"][flavor]
                name = f"lume-v1.2.3-{flavor}.apk"
                self.assertEqual(name, asset["name"])
                self.assertEqual(f"https://github.com/jiangnian-3/lume/releases/download/v1.2.3/{name}", asset["url"])
                self.assertEqual(len(data), asset["size"])
                self.assertEqual(hashlib.sha256(data).hexdigest(), asset["sha256"])

            localized = build_manifest("app", "v1.2.3-zh", "1.2.3-zh", 43, root)
            self.assertEqual("v1.2.3-zh", localized["tag"])
            self.assertEqual("1.2.3-zh", localized["versionName"])

    def test_translate_manifest_uses_its_own_tag_package_and_filename(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "translate-addon-release.apk").write_bytes(b"fake-translate-apk")
            manifest = build_manifest("translate", "translate-v2.1.0", "2.1.0", 7, root)
        asset = manifest["assets"]["translate"]
        self.assertEqual(ADDON_PACKAGE, manifest["packageName"])
        self.assertEqual("lume-translate-v2.1.0.apk", asset["name"])
        self.assertEqual(
            "https://github.com/jiangnian-3/lume/releases/download/translate-v2.1.0/lume-translate-v2.1.0.apk",
            asset["url"],
        )

    def test_invalid_tag_version_and_missing_apk_are_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with self.assertRaises(ValueError):
                build_manifest("app", "v1.2", "1.2", 42, root)
            with self.assertRaises(ValueError):
                build_manifest("app", "v1.2.3", "1.2.2", 42, root)
            with self.assertRaises(ValueError):
                build_manifest("app", "v1.2.3", "1.2.3", 0, root)
            with self.assertRaises(ValueError):
                build_manifest("app", "v1.2.3", "1.2.3", 42, root)


if __name__ == "__main__":
    unittest.main()
