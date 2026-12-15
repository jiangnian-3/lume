# Baozi + generic source packs — implementation report

## Status

Implementation and live source probes are complete. CI, signed APK, and phone copy are pending the branch push; this section will be replaced with verified build/install evidence before final delivery.

## Baozi source choice and live evidence

Reviewed `dddinmx/MangaDock-extensions` (`aidoku/baozimhapp`, `aidoku/baozimhorg`, plus the Android `Baozimh.java` sample). The current `.app` adapter in that repository parses HTML endpoints (`/homepage`, `/search`, comic detail and reader pages); it is not the JSON API implementation its source name initially suggested. The source and its newer parser were used as behavioral references; no external source code was copied. The app-domain `/baozimhapp/homepage` request from this egress returned an empty reply (curl HTTP 000). The `.org` home/search pages were reachable, but the referenced `.org` API host returned HTTP 403, so it was not selected.

The path-compatible Baozi mirror `www.webmota.com` was reachable, so the built-in adapter uses its HTML pages by default. Real GET probes:

| Flow | Request | HTTP/result |
| --- | --- | --- |
| Classification/browse | `/classify?region=cn&type=rexie&page=1` | 200, 108,179-byte HTML |
| Latest | `/list/new?page=1` | 200, 118,555-byte HTML |
| Search | `/search?q=%E6%96%97%E7%BD%97` | 200, 66,836-byte HTML; 9 distinct title-card links |
| Details + chapter list | `/comic/yirenzhixia-dongmantang` | 200, 401,081-byte HTML; title present, 852 chapter-card elements |
| Reader page | `/comic/chapter/yirenzhixia-dongmantang/0_827.html` | 200, 97,240-byte HTML; 22 distinct page-image URLs |
| Cover image range | `static-tw.baozimh.com/cover/yirenzhixia-dongmantang.jpg` | HTTP 206, `image/jpeg`, 1 byte for the requested range |
| Reader image mirror | `static-tw.baozimh.com/scomic/yirenzhixia-dongmantang/0/843-tkv9/1.jpg` | HTTP 200, `image/jpeg`, 324,204 bytes; file signature identifies AVIF |

The reader HTML advertises the corresponding reader image on `s2.bzcdn.net`, which this egress could not fetch (HTTP 000). The verified `static-tw.baozimh.com` mirror serves the same `/scomic/...` path, so the adapter maps `*.bzcdn.net` reader-image links to that host. Android 13 supports AVIF decoding. The origin and base URL remain editable in source settings.

## Generic pack format

`engine: "generic"` selects a data-only API or HTML parser. `engineConfig.generic` contains:

- `mode`: `api` or `html`.
- `endpoints`: templates for `popular`, `latest`, `search`, `details`, `pages`, and optionally `chapters`. Placeholders are `{query}`, `{page}`, `{id}`, `{chapterId}`, `{url}`.
- `mapping`: mode-specific fields for list rows, details, chapter rows and page images.
- API mapping supports `$`, `.field`, `[index]`, `[*]` JSONPath traversal; HTML mappings use Jsoup CSS selectors and `@text` / `@attribute` extraction (attribute fallbacks use `|`).

Import validation reports exact paths such as `engineConfig.generic.mapping.listItems`; unknown keys/placeholders, bad JSONPath, invalid CSS selectors and invalid base URLs are rejected. No scripts or extension APK code execute. Full schema and troubleshooting are in [`docs/packs/README.md`](docs/packs/README.md).

Included complete HTML packs:

- [`docs/packs/generic/guazi.json`](docs/packs/generic/guazi.json) — 瓜子漫画.
- [`docs/packs/generic/baozi-html.json`](docs/packs/generic/baozi-html.json) — 包子漫画 mirror, demonstrating the generic engine alongside the dedicated Baozi adapter.

Import either from **Sources → Import JSON pack from file** or host the JSON and use **Import pack from URL**. After import, change **Settings → Base URL / mirror** rather than re-importing. User sources can also be disabled or deleted from the existing source menu.

## Changed files

- `feature/comics/.../BaoziEngine.kt`, `BaoziParsingTest.kt`, and bundled `sources/baozi.json`.
- `core/data/.../GenericSourceEngine.kt`, `GenericSourceEngineTest.kt`, and generic import validation in `SourceRegistry.kt`.
- `core/model/.../PackIndex.kt`, `Source.kt`, and `SourceBaseUrlSettingsTest.kt` for per-source base URL edits.
- `core/ui/.../SourcesScreen.kt` and `SourcesViewModel.kt` for local JSON file import.
- `core/common/.../values/strings.xml` and `values-zh-rCN/strings.xml` for synchronized UI labels.
- `docs/ENGINES.md`, `docs/packs/README.md`, and `docs/packs/generic/*.json`.
- `.github/workflows/zh-build.yml` now runs model, data, and comics unit tests before building.

## Known limits

- The selected Baozi site template is based on the reachable webmota path structure; a mirror with different routes needs a corresponding generic pack or first-party parser update. The `baseUrl` is editable.
- Generic packs intentionally do not execute JavaScript and do not implement arbitrary POST/login, CAPTCHA, encrypted-image, or custom reader flows. A site needing those still requires a platform adapter.
- The official app-domain endpoint and `.org` API could not be used from this egress; this is documented above rather than represented as a successful request.
