# Group B CopyManga / WNACG audit

Audit date: **2026-12-17**. I inspected the current working tree under `lume-ci` read-only. I did not run Gradle/tests, make network requests, use credentials, or modify source files. The repository origin recorded locally is `https://github.com/TheMiracleOfKein/lume`. The two native Group B engine files are untracked in this checkout and several Generic/test files are working-tree modifications, so the exact current content is cited with `file://` URLs below; the date on each citation is the inspection date, not an invented upstream publication date.

## Concrete findings

### 1. [P2] Invalid CopyManga API-host settings are persisted before the engine is rebuilt

- **Location:** `core/data/src/main/java/com/lume/app/data/source/SourceRegistry.kt:334-340`; `feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt:284-293`.
- **Evidence:** `saveSettings()` writes `prefs.setSourceSettings(id, values)` at line 336, then calls `createEngine(base, values)` at line 339. CopyManga's `normalizeApiBase()` rejects malformed/non-HTTPS/path values with `require` at lines 287-291. Therefore a user can save an invalid `apiBase`, receive an exception during rebuild, and leave the invalid value in preferences. A later source reload can fail again before the source is usable.
- **Impact:** a bad text-field value can poison the source configuration rather than being rejected atomically; this is a real settings/reload acceptance gap, not a live-site assumption.
- **Minimal fix:** construct/validate the replacement engine before committing preferences, or catch the construction failure and restore the previous settings; preferably validate `apiBase` in the setting flow and return a field error.
- **Source/date:** [`SourceRegistry.kt#L334-L340`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/SourceRegistry.kt#L334-L340) and [`CopyMangaEngine.kt#L284-L293`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L284-L293), inspected 2026-12-17.

### 2. [P2] WNACG advertises Popular and Latest but makes identical requests

- **Location:** `feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt:38-53`.
- **Evidence:** both `getPopular(page)` and `getLatest(page)` call `listPage(page)` at lines 38-39. With a blank query, `listPage()` always builds `/albums-index-page-$safePage.html` at lines 44-48. `getHome()` also uses that one feed for both spotlight and latest at lines 33-35.
- **Impact:** the UI's separate Popular/Latest surfaces and home sections are duplicates. This is a code-level finding; I did **not** claim that an alternate WNACG route exists because no new network probe was allowed.
- **Minimal fix:** implement the site's distinct sort/feed if it is documented and stable, or override `supportsLatest`/adjust the UI so the source does not present a duplicate feed as a distinct Latest result.
- **Source/date:** [`WnacgEngine.kt#L33-L53`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L33-L53), inspected 2026-12-17.

### 3. [P2] CopyManga listing pagination can overflow its Int offset

- **Location:** `feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt:78-84`.
- **Evidence:** `page` is clamped only to `>= 1`; `(safePage - 1) * LIST_LIMIT` is an `Int` multiplication at line 80. A sufficiently large valid `Int` page wraps to a negative or otherwise incorrect offset before being sent at line 83.
- **Impact:** malformed API pagination and possible unrelated results/failure for an extreme page value. The normal UI may never generate this value, but the engine contract accepts an `Int` and there is no guard.
- **Minimal fix:** calculate in `Long`, cap/reject values outside the API's supported offset range, and only then serialize the offset.
- **Source/date:** [`CopyMangaEngine.kt#L78-L86`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L78-L86), inspected 2026-12-17.

### 4. [P3] CopyManga chapter pagination silently truncates after 100 full API pages

- **Location:** `feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt:109-127`, especially `MAX_CHAPTER_PAGES = 100` at line 265.
- **Evidence:** the loop stops solely on `pagesFetched < MAX_CHAPTER_PAGES`. It breaks early when `total` proves completion or a short/empty batch arrives, but when 100 full batches have been received it exits without checking whether `offset + batch.size` reached `total`. The returned list is then presented normally after `distinctBy`.
- **Impact:** a title/group with more than 10,000 chapters is silently incomplete; a server that ignores `offset` can also be queried 100 times and then return a misleading deduplicated list.
- **Minimal fix:** detect the cap while `total` still says more rows exist and fail/report truncation; also detect repeated page identity or non-advancing offsets.
- **Source/date:** [`CopyMangaEngine.kt#L109-L127`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L109-L127) and [`CopyMangaEngine.kt#L260-L273`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L260-L273), inspected 2026-12-17.

### 5. [P2 acceptance gap] LiveSourcesTest can pass after hiding the first four page failures

- **Location:** `feature/comics/src/test/java/com/lume/app/data/source/LiveSourcesTest.kt:170-193`.
- **Evidence:** the test builds candidates from up to five titles, catches every `SourceFetchException` from `getPages()` and converts it to `emptyList()` at lines 177-184, then reports success as soon as any later candidate returns pages at lines 186-190. It records only a note that the sample came from another title at line 202; it does not preserve the failure reasons or fail/warn for the failed candidates.
- **Impact:** a source can fail for the selected/popular title(s) while the live gate reports OK because one later title happens to be readable. That is not proof that the source's ordinary reader flow works; it is only proof that one of up to five sampled titles worked.
- **Minimal fix:** retain per-candidate failures in the report, distinguish fallback success from normal success, and either require the initial candidate or make fallback an explicit WARN/acceptance result. Do not silently collapse all parser/HTTP `SourceFetchException`s into “no pages.”
- **Source/date:** [`LiveSourcesTest.kt#L170-L202`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/java/com/lume/app/data/source/LiveSourcesTest.kt#L170-L202), inspected 2026-12-17.

### 6. [P2 fixture-integrity gap] Live fallback can leave chapters from one title beside pages/details from another

- **Location:** `feature/comics/src/test/java/com/lume/app/data/source/LiveSourcesTest.kt:163-199`.
- **Evidence:** when a later candidate supplies pages, `pageTitleId` changes at lines 186-189. The cleanup block at lines 195-199 re-records only `details`; it never re-records the `chapters` phase for `pageTitleId`. Thus the saved fixture set can contain details/pages for the fallback title and chapters for the earlier `chapterTitle`, despite the comment claiming they are kept together.
- **Impact:** offline parser fixtures can be internally inconsistent and can exercise a chapter response that does not belong to the recorded details/pages title.
- **Minimal fix:** when selecting a fallback title, re-record both details and chapters for that same title before/with its pages, or keep per-title fixture directories rather than overwriting phase names.
- **Source/date:** [`LiveSourcesTest.kt#L149-L199`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/java/com/lume/app/data/source/LiveSourcesTest.kt#L149-L199), inspected 2026-12-17.

### 7. [P3] WNACG uses the shared retry policy, which caps a server Retry-After at 10 seconds

- **Location:** `feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt:27-30`; shared `core/data/src/main/java/com/lume/app/data/network/Interceptors.kt:10-52`.
- **Evidence:** WNACG only registers a 0.5 request/second spacing limit and calls the normal `AppHttp.get()` path. The shared `RetryInterceptor` retries GET 429 responses and converts numeric `Retry-After` to milliseconds with `.coerceIn(0, maxDelayMs)`, where `maxDelayMs` is 10,000. A WNACG response asking the client to wait longer than ten seconds would therefore be retried early, potentially worsening a throttle/block.
- **Impact:** conditional on the site returning a longer Retry-After; this was not live-probed in this audit. It is a concrete backoff-policy mismatch, not evidence that WNACG currently returns 429.
- **Minimal fix:** give WNACG a source-specific client/policy that honors the full header (as CopyManga does), or make the shared retry policy configurable per source and avoid retrying 429 until the server's requested time.
- **Source/date:** [`WnacgEngine.kt#L27-L30`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L27-L30) and [`Interceptors.kt#L10-L52`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/network/Interceptors.kt#L10-L52), inspected 2026-12-17.

### 8. [P2 schema/URL-safety gap] Generic `{id}`, `{chapterId}`, and `{url}` substitutions are not encoded or same-origin constrained

- **Location:** current `core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt:144-153,244-249`; schema allows the placeholders at `GenericSourceEngine.kt:275,303`.
- **Evidence:** `substitute()` URL-encodes only `{query}` at line 248. IDs, chapter IDs, and URLs are inserted verbatim. The resolved URL is then accepted by `safeHttpUri()` if it is any HTTPS URL; the current guard rejects cleartext/userinfo but does not require the resolved host to equal the pack's base host. A server-returned ID such as an absolute HTTPS URL can therefore redirect a details/pages request to another HTTPS host; path/query delimiters in an ID can also alter the intended request shape.
- **Impact:** Generic is data-driven, but this is an important unsafe-URL and source-boundary limitation. It is not a confirmed failure of the two native Group B engines, and the current documentation intentionally says IDs/URLs are inserted as returned; it still leaves imported packs dependent on trusted source IDs and trusted pack authors.
- **Minimal fix:** distinguish path-segment, query, and explicitly absolute placeholders; encode path/query values in the corresponding context; reject dynamic absolute hosts unless the pack explicitly allowlists them (and ideally require the base origin for title/chapter endpoints).
- **Source/date:** [`GenericSourceEngine.kt#L144-L153`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L144-L153), [`GenericSourceEngine.kt#L244-L249`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L244-L249), and [`GenericSourceEngine.kt#L275-L305`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L275-L305), inspected 2026-12-17.

### 9. [P2 schema limitation] Generic pagination has no response-driven next-page shape

- **Location:** current `GenericSourceEngine.kt:59-88`; `PAGE_SIZE = 30` at line 251; schema mapping in `docs/packs/README.md:84-92`.
- **Evidence:** Generic returns `hasNext = rows.size >= PAGE_SIZE` regardless of the server's actual page size or an API `total/next` field. The schema has no mapping for total, next URL, cursor, or page size. A source returning fewer than 30 rows on a non-final page is cut off; a final page containing exactly 30 rows produces a false positive next page.
- **Impact:** Generic cannot faithfully model many catalogue pagination contracts end-to-end. This is separate from CopyManga/WNACG, whose native adapters implement their own site-specific pagination.
- **Minimal fix:** add bounded response mappings for total/has-next/next cursor (or a declared page-size/termination rule) and use them in `PagedResult`.
- **Source/date:** [`GenericSourceEngine.kt#L59-L88`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L59-L88), [`GenericSourceEngine.kt#L244-L251`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L244-L251), and [`docs/packs/README.md#L84-L92`](file:///home/hatch/workspace/lume-zh/lume-ci/docs/packs/README.md#L84-L92), inspected 2026-12-17.

### 10. [P3 documentation gap] The engine inventory does not list CopyManga or WNACG

- **Location:** `docs/ENGINES.md:44-63,94`; manifests are present at `feature/comics/src/main/assets/sources/copymanga.json` and `wnacg.json`.
- **Evidence:** the bundled-assets table lists older assets through `local` at line 63, but no `copymanga` or `wnacg` row. The one-site paragraph at line 94 mentions only `weebcentral` and `demonic`. The current code does include both identifiers and native factories in `SourceEngines`/`ComicsModule`, and the registration test asserts the keys.
- **Impact:** release/developer documentation is stale and does not explain that these two sources are app-update-only site engines.
- **Minimal fix:** add both IDs, engine behavior/URL notes, and their site-only status to the inventory.
- **Source/date:** [`ENGINES.md#L44-L63`](file:///home/hatch/workspace/lume-zh/lume-ci/docs/ENGINES.md#L44-L63), [`ENGINES.md#L94`](file:///home/hatch/workspace/lume-zh/lume-ci/docs/ENGINES.md#L94), [`copymanga.json`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/assets/sources/copymanga.json), and [`wnacg.json`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/assets/sources/wnacg.json), inspected 2026-12-17.

### 11. [P3 coverage gap, not a confirmed live failure] WNACG promotion filtering only recognizes one exact raw path

- **Location:** `feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt:197-203,267-270`; test `feature/comics/src/test/java/com/lume/app/data/source/WnacgParsingTest.kt` (`galleryDropsTheSiteBookmarkPromotionAfterRealPages`).
- **Evidence:** filtering compares `URI(url).rawPath` to exactly `/themes/weitu/images/bg/shoucang.jpg`, case-insensitively. It catches query/fragment variants because only `rawPath` is compared, and the saved fixture test verifies the exact known promotion. It does not cover percent-encoded path spellings or a changed/alternate promotion asset.
- **Disposition:** I found no confirmed defect in the known current promotion: the parser filter is applied before page indexes are assigned, and the fixture test leaves the real page at index 0. This is an acceptance-coverage gap only; do not describe it as a live failure without a fresh probe.
- **Minimal fix:** add fixture cases for URL-encoded equivalent paths and any known promotion URL variants, or make the rule a narrowly scoped normalized path/asset rule backed by a recorded live fixture.
- **Source/date:** [`WnacgEngine.kt#L197-L203`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L197-L203), [`WnacgEngine.kt#L267-L270`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L267-L270), and [`WnacgParsingTest.kt`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/java/com/lume/app/data/source/WnacgParsingTest.kt), inspected 2026-12-17.

## Generic end-to-end sufficiency

**Generic is not sufficient end-to-end for either current Group B source.**

- **CopyManga:** the native flow reads groups from the detail response, makes one chapter-list request per group with offset pagination, and constructs a composite `comic/group/uuid` chapter identity. The reader then splits that identity back into the API route. Generic has one configured chapters endpoint and maps each response row directly to a `Chapter`; it has no response-driven fan-out or bounded field concatenation. CopyManga also reorders `contents` using the API's `words` permutation; Generic emits mapped page rows in response order. The current saved parser test explicitly exercises that permutation.
  - **Sources/date:** [`CopyMangaEngine.kt#L99-L127`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L99-L127), [`CopyMangaEngine.kt#L161-L166`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L161-L166), [`CopyMangaEngine.kt#L393-L409`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/CopyMangaEngine.kt#L393-L409), [`GenericSourceEngine.kt#L121-L153`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/GenericSourceEngine.kt#L121-L153), and [`CopyMangaParsingTest.kt#L49-L61`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/java/com/lume/app/data/source/CopyMangaParsingTest.kt#L49-L61), inspected 2026-12-17.
- **WNACG:** the observed gallery shape stores `imglist` as a JavaScript literal in a script, with optional `fast_img_host` concatenation. The native parser scans/decodes that literal without executing JavaScript and falls back to known DOM image selectors. Generic HTML mode only selects server-returned DOM fields; its documented contract explicitly says JavaScript is not executed. Therefore Generic cannot enumerate the current WNACG gallery payload.
  - **Sources/date:** [`WnacgEngine.kt#L103-L108`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L103-L108), [`WnacgEngine.kt#L173-L199`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/WnacgEngine.kt#L173-L199), [`gallery.html`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/resources/fixtures/wnacg/gallery.html), and [`docs/packs/README.md#L94-L105,L117-L124`](file:///home/hatch/workspace/lume-zh/lume-ci/docs/packs/README.md#L94-L105), inspected 2026-12-17.

## What is verified and what remains unverified

- **Static registration is present:** `SourceEngines` declares CopyManga/WNACG, `ComicsModule` has factories for both, and `ComicsModuleSourceRegistrationTest` asserts that both IDs are known and wired. The Android test constructs every bundled manifest/engine, but it does not execute a real source flow.
  - **Sources/date:** [`SourceEngines.kt#L19-L66`](file:///home/hatch/workspace/lume-zh/lume-ci/core/data/src/main/java/com/lume/app/data/source/SourceEngines.kt#L19-L66), [`ComicsModule.kt#L30-L34`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/main/java/com/lume/app/data/source/ComicsModule.kt#L30-L34), [`ComicsModuleSourceRegistrationTest.kt#L6-L17`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/test/java/com/lume/app/data/source/ComicsModuleSourceRegistrationTest.kt#L6-L17), and [`ComicsEnginesAndroidTest.kt#L24-L33`](file:///home/hatch/workspace/lume-zh/lume-ci/feature/comics/src/androidTest/java/com/lume/app/data/source/ComicsEnginesAndroidTest.kt#L24-L33), inspected 2026-12-17.
- **The parser is no-JS:** the WNACG implementation uses regex/string scanning, balanced-array parsing, and Jsoup; there is no JavaScript evaluator in the inspected path. The saved escaped-script fixture and promotion test cover the intended parser behavior, but not every future live markup variant.
- **Promotion behavior checked:** the known bookmark promotion is removed before indexes are assigned; the test verifies the remaining page starts at index 0. This is fixture-level verification, not proof for alternate live URL spellings.
- **Raw probe facts are not app acceptance:** the sanitized probe summary was captured at **2026-12-17T15:04:01Z**. It records unauthenticated public HTTP success for CopyManga (search API code 200, 1 result/total 4203; detail 1 group; chapters 8/8; 31 reader images and 31 ordering entries; first image 231,346 bytes with a recognized image signature) and WNACG (40 listing links; successful detail/gallery; 173 `imglist` entries including the known promotion; first image 1,216,888 bytes with a recognized image signature). The same summary explicitly says these are raw endpoint/HTML/image probes, not a Lume APK reader-flow test.
  - **Source/date:** [`probe-summary.json#L1-L75`](file:///home/hatch/workspace/lume-zh/work/phase3-live-probes/probe-summary.json#L1-L75), captured 2026-12-17T15:04:01Z.
- **Not run:** Gradle, JVM parser tests, Android tests, opt-in `LiveSourcesTest`, APK installation, or reader UI flow. Build status and app-level image display therefore remain unverified in this audit.

## Follow-up after this audit

The shared worktree subsequently addressed several concrete findings, but they still require the current fork CI to prove compilation and runtime behavior:

- `CopyMangaEngine` now validates settings by constructing the replacement engine before persisting them; large listing offsets use `Long`; chapter pagination detects early termination, repeated pages, and an exhausted safety cap. `CopyMangaParsingTest` covers the large-offset case.
- `WnacgEngine` now uses the documented weekly favorite-ranking route for Popular and the index route for Latest; `WnacgParsingTest` covers the two URL shapes. A public read-only fetch confirmed the ranking route has gallery pagination, but this is not App acceptance.
- `LiveSourcesTest` now records fallback page failures as a warning and re-records details plus chapters when it selects a later readable title, preventing mixed-title fixtures. It still needs the opt-in live run.
- Generic endpoint requests now keep dynamic `{id}`, `{chapterId}`, and `{url}` values on the base or explicitly fixed endpoint origin, reject traversal/control/script values, and retain the no-JS boundary. Its origin-guard unit test is authored but awaits CI.

No entry in this follow-up is a claim of real-site App success; CI, emulator evidence, and source reader screenshots remain the acceptance gates.
