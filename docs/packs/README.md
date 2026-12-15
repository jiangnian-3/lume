# Source packs

A source pack is JSON stored in the user's library database. Family packs (`madara`, `libsocial`, `hivetoons`) reuse a known adapter; `generic` describes a new API or HTML source with data only. No DEX, JavaScript, or executable extension is loaded. Generic packs can be imported without an app update.

## Import and manage packs

- **Sources → Import pack from URL** reads a JSON pack from a URL.
- **Sources → Import JSON pack from file** opens the Android file picker and reads a local `.json` file.
- Installed sources can be selected, disabled/enabled, edited through **Settings** (the generic and Baozi adapters expose their base URL/mirror), or removed through the source menu.
- Import validates the manifest and engine configuration. Errors name the exact field, for example `engineConfig.generic.mapping.title`.
- Existing family packs remain compatible. The catalogue (`index.json`) still lists the family packs for its update UI; generic examples below can be imported locally or hosted and imported by URL.

Existing family examples: [Madara LikeManga](madara/likemanga.json), [Madara ToonGod](madara/toongod.json). These sites may show Cloudflare checks; Lume opens them in its built-in browser.

## Generic JSON source schema

A generic pack has the usual manifest fields (`schemaVersion`, `id`, `name`, `version`, `engine`, `baseUrl`, `mediaKind`, `language`, `nsfw`) and an `engineConfig.generic` object:

```json
{
  "schemaVersion": 1,
  "id": "my-source",
  "name": "My source",
  "version": "1.0.0",
  "engine": "generic",
  "baseUrl": "https://manga.example",
  "mediaKind": "comics",
  "language": "zh",
  "engineConfig": {
    "generic": {
      "mode": "html",
      "endpoints": { "popular": "/", "latest": "/latest?page={page}", "search": "/search?q={query}&page={page}", "details": "{id}", "chapters": "{id}", "pages": "{id}" },
      "mapping": { "listItems": ".card", "id": "a@href", "title": "h2@text", "cover": "img@src", "detailTitle": "h1@text", "chapterItems": ".chapter a", "chapterId": "@href", "chapterTitle": "@text", "pageItems": ".reader img", "imageUrl": "@src" }
    }
  }
}
```

### Fields

| Field | Required | Meaning |
| --- | --- | --- |
| `mode` | yes | `api` (JSON responses) or `html` (HTML parsed with Jsoup). |
| `endpoints.popular`, `latest`, `search` | yes | URL templates for catalogue feeds. `search` receives `query` and `page`; the other two receive `page`. |
| `endpoints.details`, `pages` | yes | URL templates; details and reader requests receive `id`, `chapterId`, and `url`. |
| `endpoints.chapters` | no | Chapter-list URL template. If omitted, the `details` template is fetched again. |
| `mapping` | yes | Mode-specific field paths/selectors (below). |

Templates are relative to `baseUrl` unless they are absolute. Supported placeholders are `{query}`, `{page}`, `{id}`, `{chapterId}`, and `{url}`. Query text is URL-encoded; IDs are inserted as given, so map IDs/URLs to relative paths or absolute URLs as returned by the site. `baseUrl` must be an HTTP(S) URL and can later be changed in source settings without re-importing the pack. Use a trusted HTTPS site: a pack can request URLs and selectors, but cannot execute code.

### API mode

The endpoint response is JSON. Mappings are small JSONPath expressions resolved from the response root or (for row fields) the current list/chapter/page object. Supported syntax is `$`, `.field`, `[index]`, and `[*]`, for example `$.data.items[*]`, `$.title`, `$.chapters[0].url`. No filters, recursive descent, scripts, or arbitrary expressions are executed.

| Mapping key | Required | Used for |
| --- | --- | --- |
| `listPath` | yes | Array of title rows for popular/latest/search. |
| `id`, `title`, `cover` | yes | Each title row's identity, display name and cover URL. |
| `detailTitle` | yes | Detail response title. `detailCover`, `description`, `author`, `genres` are optional. |
| `chaptersPath` | yes | Array of chapter rows in the chapter response. |
| `chapterId`, `chapterTitle` | yes | Chapter identity and display name. `chapterUrl` and `chapterNumber` are optional. |
| `pagesPath`, `imageUrl` | yes | Array of page rows and each row's image URL. |
| `latestChapter` | no | Title-row latest chapter label. |

### HTML mode

Each endpoint returns HTML. Mapping values use Jsoup CSS selectors. For item-specific fields the selector is searched under the current list/chapter/page row; `detailTitle`, `detailCover`, `description`, `author`, and `genres` are searched in the full page. Add `@text` or `@attribute` to extract a value (`a@href`, `img@src`). Attribute fallbacks use `|`, e.g. `img@data-src|src`. Without a suffix, text is read. A blank selector before `@` means the current row itself, so `chapterId: "@href"` is valid.

| Mapping key | Required | Used for |
| --- | --- | --- |
| `listItems` | yes | CSS selector for repeated catalogue cards. |
| `id`, `title`, `cover` | yes | Per-card identity/link, title and cover. |
| `detailTitle` | yes | Full detail-page title. `detailCover`, `description`, `author`, `genres` are optional. |
| `chapterItems` | yes | Repeated chapter links/rows. |
| `chapterId`, `chapterTitle` | yes | Per-chapter identity and name. `chapterUrl` and `chapterNumber` are optional. |
| `pageItems`, `imageUrl` | yes | Repeated reader image elements and image URL extraction rule. |
| `latestChapter` | no | Per-card latest chapter label. |

### Complete examples

These complete, importable examples exercise the HTML mode against two existing Chinese manga sites:

- [瓜子漫画 (Guazi)](generic/guazi.json): homepage/catalogue, keyword search, details, chapter links and reader images.
- [包子漫画 HTML mirror](generic/baozi-html.json): search, details, chapter links and image pages; a generic-pack counterpart to the dedicated Baozi adapter.

To import: open the JSON file from this repository, copy/save it to the phone, then go to **Sources → Import JSON pack from file** and select it. Alternatively host the unchanged JSON over HTTPS and use **Import pack from URL**. To change mirrors later, use that source's menu → **Settings → Base URL / mirror**.

## Common errors and troubleshooting

- `engineConfig.generic.mode`: use exactly `api` or `html`.
- `engineConfig.generic.endpoints.<name>`: endpoint is missing, not a string, or has a misspelled URL placeholder. The required names are `popular`, `latest`, `search`, `details`, `pages`; `chapters` can reuse the details page.
- `engineConfig.generic.mapping.<name>`: the field is missing, not a string, an invalid JSONPath, or an invalid CSS selector. JSONPath must start with `$`. For HTML, test selectors against the page in a browser or with Jsoup; selectors are case-sensitive and read the server-returned HTML, not JavaScript-rendered DOM.
- “no titles/chapters/pages found”: confirm the endpoint response shape and row selectors/paths; check whether the site now requires a browser challenge/login.
- HTTP 403/429/5xx: the site may block this network, require cookies, or rate-limit. Try a mirror in **Settings**, respect site terms, and avoid rapid retries. Generic packs do not bypass CAPTCHA or login.
- Covers load but reader images do not: confirm the image selector uses `src` or `data-src`; image CDNs can require a same-site Referer or a site-specific engine.

A source config is data, not a complete arbitrary scraper. Sites that need JavaScript execution, POST/sign-in flows, image decryption, CAPTCHAs, unusual pagination, or custom image headers need a first-party adapter or a future schema feature.

## Catalogue

[index.json](index.json) lists the family packs installed from **Sources → Check packs and updates**. Lume offers an update when a pack's `version` there is newer than the installed one. Pack `url`s are relative to the index.

Installed apps read the catalogue from `https://raw.githubusercontent.com/TheMiracleOfKein/lume/main/docs/packs/index.json`, so this file must stay at this path. To add a family pack: add its JSON under `madara/`, `libsocial/`, or `hivetoons/`; add an entry to `index.json` (`id`, `name`, `version`, `engine`, `language`, `nsfw`, `url`); increment the version in both locations when it changes.

## Site manifests (not importable)

One-site engines that ship only inside the app remain platform code; these samples are references, not importable packs: [WeebCentral](site/weebcentral.json), [Demonic Scans](site/demonicscans.json).

## Source addresses: `hosts.json`

[hosts.json](hosts.json) lets a source move to a new address without an app update. Apps read it from the upstream `docs/packs/hosts.json` (and a jsDelivr copy when GitHub's raw host does not open), at most every 6 hours, and again soon after a host did not answer. Settings → Network → Update source addresses turns it off. Without the file, addresses inside the app are used.

- `sources`: keyed by source id or engine; a source-id entry wins. Each entry may set `apiBase`, `baseUrl`, and `imageHosts` only. Headers, sign-in and engines never come from this file.
- `fallbacks`: alternative HTTPS hosts tried when a host fails to resolve/connect/time out; the first that answers is used for the rest of the session.
- Lib sign-in sources remain limited to their trusted domains because sign-in tokens are sent to their API host. `schemaVersion` is 1; apps ignore higher versions.
