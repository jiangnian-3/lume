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
| `endpoints.popular`, `latest`, `search` | yes | URL templates for catalogue feeds. `search` receives `query` and `page`; the other two receive `page`. Each value can be the legacy URL string (GET) or a request object (GET/POST). |
| `endpoints.details`, `pages` | yes | URL templates; details and reader requests receive `id`, `chapterId`, and `url`. |
| `endpoints.chapters` | no | Chapter-list URL template. If omitted, the `details` template is fetched again. |
| `mapping` | yes | Mode-specific field paths/selectors (below). |

Templates are relative to `baseUrl` unless they are absolute. Supported placeholders are `{query}`, `{page}`, `{id}`, `{chapterId}`, and `{url}`. Query text in URL templates is URL-encoded; IDs and body values are inserted as returned by the site. Imported `baseUrl` values must use HTTPS. The only HTTP exception in the parser is a loopback address used by local unit tests; `AppHttp` still blocks it unless explicitly registered by that test. Use a trusted HTTPS site: a pack can request URLs and selectors, but cannot execute code.

### Bounded request and image options

These optional settings extend the declarative schema without adding a scripting engine:

```json
{
  "engineConfig": {
    "generic": {
      "headers": { "hosts": ["api.example.org"], "values": { "Referer": "https://example.org/", "X-Client": "reader" } },
      "fixedToken": { "header": "X-Source-Token", "value": "public-source-token", "hosts": ["api.example.org"] },
      "imageHeaders": { "hosts": ["img.example.org"], "values": { "Referer": "https://example.org/" } },
      "imageDomainReplacements": [
        { "pattern": "^https://old[.]example[.]org(/images/.*)$", "replacement": "https://img.example.org$1" }
      ]
    }
  }
}
```

- Custom request headers are in `engineConfig.generic.headers`; every value is sent only to an exact, listed HTTPS host and is stripped if the request redirects to another host or cleartext. The old manifest-level `headers` remain accepted but are limited to that pack's exact base host. Header names are checked; `Host`, cookies, connection framing headers and control characters are refused.
- A POST endpoint uses an object such as `{"url":"/api/search","method":"POST","bodyType":"form","body":{"q":"{query}","page":"{page}"}}`; `bodyType` is `form` or `json`. Static bodies and the same bounded placeholders are supported. GET remains the default and accepts the old string syntax.
- `fixedToken` is a **public pack value**, not a place for a user's account token. It is added as one header only for its exact HTTPS `hosts`; those same exact hosts can receive it on an image request too. Never put a personal API key, cookie or password in an imported pack.
- `imageHeaders` is likewise scoped to exact HTTPS image hosts and stripped on cross-host redirects, so an unrelated image URL does not receive the source's headers.
- Image replacements use bounded RE2/J regular expressions (linear-time matching), are applied to URLs returned by a source, and are validated again as HTTP(S) URLs. At most eight expressions, 256 pattern characters and 512 replacement characters are accepted. Backreferences/lookaround and all code execution are unsupported.

Request headers from a generic pack never come from the hot-updated `hosts.json`; behavior and token-policy changes still require a user-updated pack or an App release as appropriate. No JavaScript, expressions, templates with arbitrary method selection, CAPTCHAs or account-login code execute.

The bundled [Baozi HTML generic pack](generic/baozi-html.json) is a real-site example, and the API/HTML capabilities are covered by unit tests. The separate built-in `baozi-generic-live` demo asset is used by the API 33 CI smoke script to exercise listing → details → chapters → a rendered reader image without routing through the native Baozi engine.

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
A source config is data, not a complete arbitrary scraper. Sites that need JavaScript execution, dynamic multi-request flows/response transforms, private per-user credentials, decryption, CAPTCHAs, or unusual pagination need a first-party adapter. POST is limited to a static form/JSON body with simple placeholders; source identity/auth and executable logic still ship in the App.

## Catalogue

[index.json](index.json) lists the family packs installed from **Sources → Check packs and updates**. Lume offers an update when a pack's `version` there is newer than the installed one. Pack `url`s are relative to the index.

Installed apps read the catalogue from `https://raw.githubusercontent.com/TheMiracleOfKein/lume/main/docs/packs/index.json`, so this file must stay at this path. To add a family pack: add its JSON under `madara/`, `libsocial/`, or `hivetoons/`; add an entry to `index.json` (`id`, `name`, `version`, `engine`, `language`, `nsfw`, `url`); increment the version in both locations when it changes.

## Site manifests (not importable)

One-site engines that ship only inside the app remain platform code; these samples are references, not importable packs: [WeebCentral](site/weebcentral.json), [Demonic Scans](site/demonicscans.json).

## Source addresses: `hosts.json`

`hosts.json` lets a source move to a new address without an App update. The client fetches the raw UTF-8 document and its `hosts.json.sig` JSON envelope from the same mirror, verifies the exact document bytes with the pinned Ed25519 metadata key, and only then parses them. The envelope carries the pinned `keyId`; the 32-byte public key is in `SignedMetadataVerifier`, and its private key is separate from the APK signing key. Keep that private key offline and outside both this repository and GitHub Actions. `tools/sign_hosts_document.sh` reads only the local private-key path from `LUME_METADATA_SIGNING_KEY`, self-verifies the signature, updates the Android test fixture and checks the result. Do not put private signing material in this repository, a workflow secret, an update manifest or a mirror.

- `configVersion` is a positive, monotonic address-document version; `schemaVersion` remains a separate format version. `issuedAt` / `expiresAt` are UTC epoch seconds. Expired, future-dated, invalidly signed, oversized or lower-version files are rejected.
- `sources`: keyed by source id or engine; may set `apiBase`, `baseUrl`, and `imageHosts` only. Behavior, headers, auth and engines remain in the signed App/pack.
- `fallbacks`: alternative HTTPS hosts tried when a host fails; they are checked against the same safety rules.
- The verified body/signature cache is one atomic file. A signature, parse, cache or write failure keeps the prior last-known-good (when still valid) and otherwise uses addresses bundled in the APK. The highest accepted version and payload SHA-256 are retained in app-private preferences; turning the feature off deletes cached addresses but does not lower that version.
- The checked-in distribution first reads `https://raw.githubusercontent.com/jiangnian-3/lume/zh-cn/docs/packs/hosts.json`, then its jsDelivr copy, and finally the configured pack-index origin. Raw GitHub and jsDelivr are two URLs for the same GitHub repository, not independent publishers or an independently hosted mirror; the signature protects integrity but cannot make an unavailable origin available. A separately administered mirror (for example Gitee) is **not configured** in this checkout and needs an authorized repository/hosting setup before it can be claimed as failover.
- Apps refresh at most every 6 hours and after a host failure. `settings_remote_hosts` turns requests off.
