package com.lume.app.data.source

import com.lume.app.data.network.AntiBot
import com.lume.app.data.network.AppHttp
import com.lume.app.data.network.ImageReferers
import com.lume.app.data.network.SourceHttpException
import com.lume.app.domain.ImageBytes
import com.lume.app.domain.CatalogSource
import com.lume.app.domain.CloudflareException
import com.lume.app.domain.PackIndex
import com.lume.app.domain.SourceFilter
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceLoginRequiredException
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.include
import com.lume.app.domain.requireComic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import org.junit.Assert.fail

/**
 * Exercises every bundled source and every pack in `docs/packs/index.json` against the real
 * site, the way the app does:
 * popular → page 2 → latest → search → details → chapters → pages → first image.
 *
 * Opt-in (hits the network):  ./gradlew :feature:comics:testDebugUnitTest -Plume.live
 * Subset:                     -Plume.live.sources=asura,mangadex  (also runs docs/packs/site samples, e.g. weebcentral,demonic)
 * Save the responses:        -Plume.live.record  (writes src/test/resources/fixtures/<source id>/)
 *
 * Sources that are unreachable from the test machine (region blocks, anti-bot challenges that
 * need a WebView) are reported as SKIP rather than failures.
 */
class LiveSourcesTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun bundledSourcesWork() {
        assumeTrue("Live source checks disabled (pass -Plume.live)", System.getProperty("lume.live") == "true")
        val only = System.getProperty("lume.live.sources")?.split(',')?.map { it.trim() }?.toSet()
        val bundled = File("src/main/assets/sources").listFiles { f -> f.extension == "json" }.orEmpty().toList()
        // The importable packs from the catalogue (docs/packs/index.json) are checked too.
        val packDir = File("../../docs/packs")
        val packs = runCatching {
            json.decodeFromString(PackIndex.serializer(), File(packDir, "index.json").readText()).packs
                .map { File(packDir, it.url) }
        }.getOrDefault(emptyList())
        // The one-site samples (docs/packs/site) are not in the catalogue; they run when named in -Plume.live.sources.
        val samples = if (only == null) emptyList() else File(packDir, "site").listFiles { f -> f.extension == "json" }.orEmpty().toList()
        val manifests = (bundled + packs + samples)
            .map { json.decodeFromString(SourceManifest.serializer(), it.readText()) }
            .filter { only == null || it.id in only }
            .sortedBy { it.id }
        val record = System.getProperty("lume.live.record") == "true"
        val fixtureRoot = File("src/test/resources/fixtures")
        val http = AppHttp(CookieJar.NO_COOKIES)
        val referers = ImageReferers()
        val reports = manifests.map { manifest ->
            referers.register(manifest)
            manifest.configString("rateLimit")?.toDoubleOrNull()?.let { rate ->
                java.net.URI(manifest.configString("apiBase") ?: manifest.baseUrl).host?.let { http.setRateLimit(it, rate) }
            }
            val recorder = if (record) Recorder(File(fixtureRoot, manifest.id)) else null
            http.responseTap = recorder?.let { r -> { _, body -> r.save(body) } }
            check(SourceEngines.create(manifest, http, modules = listOf(ComicsModule)), http, referers, recorder)
        }
        println("\n=== Live source report ===")
        reports.forEach { println(it) }
        // For CI summaries (live-sources.yml).
        runCatching { File("build/live-sources-report.txt").writeText(reports.joinToString("\n", postfix = "\n")) }
        val failed = reports.filter { it.status == Status.FAIL }
        if (failed.isNotEmpty()) fail("Sources failing: ${failed.joinToString { it.id }}")
    }

    private enum class Status { OK, WARN, SKIP, FAIL }

    private data class Report(val id: String, val status: Status, val notes: List<String>) {
        override fun toString() = "%-12s %-4s %s".format(id, status, notes.joinToString("; "))
    }

    private fun check(source: CatalogSource, http: AppHttp, referers: ImageReferers, recorder: Recorder?): Report = runBlocking {
        val id = source.manifest.id
        val notes = mutableListOf<String>()
        var warn = false
        try {
            recorder?.phase("popular")
            val popular = source.getPopular(1)
            recorder?.stop()
            if (popular.items.isEmpty()) return@runBlocking Report(id, Status.FAIL, listOf("popular page 1 empty"))
            notes += "popular=${popular.items.size}"
            if (popular.hasNext) {
                val page2 = source.getPopular(2)
                val overlap = page2.items.map { it.id }.intersect(popular.items.map { it.id }.toSet()).size
                if (page2.items.isEmpty() || overlap == page2.items.size) {
                    return@runBlocking Report(id, Status.FAIL, notes + "page 2 repeats page 1 (pagination ignored)")
                }
                notes += "page2 ok"
            }
            val latest = source.getLatest(1)
            if (latest.items.map { it.id } == popular.items.map { it.id }) {
                warn = true
                notes += "latest == popular (sort ignored?)"
            }
            // The site's own filter lists, a search with one genre, and every browse section.
            val static = source.getFilters().flat().size
            val loaded = source.loadFilters()
            if (loaded.flat().size > static) {
                notes += "site filters=${loaded.flat().size - static}"
                // The last genre of the alphabet: the first ("Action") is on most popular titles.
                val genre = loaded.filters.filterIsInstance<SourceFilter.Group>()
                    .firstOrNull { g -> g.id.startsWith("genre") }
                    ?.filters?.last()
                if (genre != null) {
                    val withGenre = source.search("", 1, loaded.include(genre.id)).items
                    if (withGenre.isEmpty()) {
                        warn = true
                        notes += "filter '${genre.name}' found nothing"
                    } else if (withGenre.map { it.id } == popular.items.map { it.id }) {
                        warn = true
                        notes += "filter '${genre.name}' ignored?"
                    }
                }
            }
            for (section in source.browseSections()) {
                val items = try {
                    source.search("", 1, section.filters).items
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    return@runBlocking Report(
                        id,
                        Status.FAIL,
                        notes + "section ${section.id} failed (${error::class.simpleName})",
                    )
                }
                if (items.isEmpty()) {
                    warn = true
                    notes += "section ${section.id} empty"
                }
            }
            if (source.browseSections().isNotEmpty()) notes += "sections=${source.browseSections().size}"
            val sample = popular.items.first()
            recorder?.phase("search")
            val hits = source.search(sample.title.take(40), 1).items
            recorder?.stop()
            if (hits.none { it.id == sample.id }) {
                warn = true
                notes += "search miss for '${sample.title.take(30)}' (${hits.size} hits)"
            }
            recorder?.phase("details")
            val details = source.getTitle(sample.id)
            recorder?.stop()
            notes += "title='${details.title.take(24)}' desc=${details.description?.length ?: 0} genres=${details.genres.size}"
            if (details.title.isBlank()) return@runBlocking Report(id, Status.FAIL, notes + "blank title")
            // Prefer a title with chapters: walk the popular list until one has some.
            var chapterTitle = sample.id
            recorder?.phase("chapters")
            var chapters = source.getChapters(sample.id)
            if (chapters.isEmpty()) {
                for (other in popular.items.drop(1).take(4)) {
                    recorder?.phase("chapters")
                    chapters = source.getChapters(other.id)
                    chapterTitle = other.id
                    if (chapters.isNotEmpty()) break
                }
            }
            recorder?.stop()
            if (chapters.isEmpty()) return@runBlocking Report(id, Status.FAIL, notes + "no chapters")
            if (recorder != null && chapterTitle != sample.id) {
                // Keep details and chapters of the same title together in the fixtures.
                recorder.phase("details")
                source.getTitle(chapterTitle)
                recorder.stop()
            }
            notes += "chapters=${chapters.size}"
            val candidates = mutableListOf(chapterTitle to chapters)
            for (other in popular.items.map { it.id }.distinct().filterNot { it == chapterTitle }.take(4)) {
                val otherChapters = source.getChapters(other)
                if (otherChapters.isNotEmpty()) candidates += other to otherChapters
            }
            var pages: List<com.lume.app.domain.ComicPage>? = null
            var pageTitleId = chapterTitle
            var failedPageCandidates = 0
            for ((candidateTitle, candidateChapters) in candidates) {
                recorder?.phase("pages")
                val result = try {
                    source.requireComic().getPages(candidateChapters.last())
                } catch (e: SourceFetchException) {
                    failedPageCandidates++
                    emptyList()
                } finally {
                    recorder?.stop()
                }
                if (result.isNotEmpty()) {
                    pages = result
                    pageTitleId = candidateTitle
                    break
                }
            }
            if (pages.isNullOrEmpty()) {
                return@runBlocking Report(id, Status.FAIL, notes + "no readable pages in first ${candidates.size} titles")
            }
            notes += "pages=${pages.size}"
            if (failedPageCandidates > 0) {
                warn = true
                notes += "pages failed for $failedPageCandidates earlier title candidate(s)"
            }
            if (pageTitleId != chapterTitle) notes += "reader sample from another title"
            if (recorder != null && pageTitleId != chapterTitle) {
                // Keep the final details, chapters, and pages fixtures from one readable title.
                recorder.phase("details")
                source.getTitle(pageTitleId)
                recorder.stop()
                recorder.phase("chapters")
                source.getChapters(pageTitleId)
                recorder.stop()
            }
            referers.learn(pages.first().imageUrl, source.manifest)
            val imageUrl = pages.first().imageUrl
            if (imageUrl.startsWith("lume-source-image:", ignoreCase = true)) {
                val nativeRequest = NativeSourceImageUrls.parseImage(imageUrl)
                    ?: return@runBlocking Report(id, Status.FAIL, notes + "native image URL is malformed")
                if (nativeRequest.sourceId != source.manifest.id) {
                    return@runBlocking Report(id, Status.FAIL, notes + "native image URL source mismatch")
                }
                val provider = source as? SourceImageBytes
                    ?: return@runBlocking Report(id, Status.FAIL, notes + "native image provider unavailable")
                if (source.manifest.engine == "jmcomic" && !isAndroidRuntime()) {
                    // The live workflow runs as a JVM unit test. JMComic's pinned core falls back
                    // to its AWT/ImageIO processor without the Android SPI provider; ImageIO does
                    // not decode the site's WebP pages. Do not misreport this host-side mismatch as
                    // a broken app source. The Android provider is covered by its instrumented test;
                    // real image restoration still needs a working device/emulator run.
                    warn = true
                    notes += "native JM image restore skipped: JVM lacks Android WebP processor; device validation required"
                } else {
                    val bytes = provider.fetchImageBytes(nativeRequest)
                    val extension = ImageBytes.extension(bytes)
                        ?: return@runBlocking Report(id, Status.FAIL, notes + "native restored bytes are not a recognized image (${bytes.size} bytes)")
                    notes += "native image restored ($extension, ${bytes.size} bytes)"
                }
            } else {
                referers.learn(imageUrl, source.manifest)
                val request = Request.Builder().url(imageUrl)
                    .header("User-Agent", http.userAgent)
                    .apply {
                        referers.headersFor(hostOf(imageUrl)).forEach { (name, value) -> header(name, value) }
                        referers.refererFor(hostOf(imageUrl))?.let { header("Referer", it) }
                    }
                    .build()
                // No cookies: the Android OkHttp artifact can't parse a `Domain=` cookie off-device (CDNs set them).
                http.okHttp.newBuilder().cookieJar(CookieJar.NO_COOKIES).build().newCall(request).execute().use { response ->
                    val type = response.header("Content-Type").orEmpty()
                    if (!response.isSuccessful &&
                        AntiBot.isGeoBlocked(response.header("Server"), response.peekBody(16_384).string())
                    ) {
                        return@runBlocking Report(id, Status.SKIP, notes + "image CDN geo-blocked (${hostOf(imageUrl)})")
                    }
                    if (!response.isSuccessful || !(type.startsWith("image/") || type.contains("octet-stream"))) {
                        return@runBlocking Report(id, Status.FAIL, notes + "image HTTP ${response.code} $type from ${hostOf(imageUrl)}")
                    }
                    notes += "image ok ($type)"
                }
            }
            Report(id, if (warn) Status.WARN else Status.OK, notes)
        } catch (e: CloudflareException) {
            Report(id, Status.SKIP, notes + "anti-bot challenge at ${e.uri.host} (needs WebView)")
        } catch (e: SourceLoginRequiredException) {
            Report(id, Status.SKIP, notes + "pages need a signed-in account")
        } catch (e: SourceHttpException) {
            val status = if (e.geoBlocked || e.code == 403) Status.SKIP else Status.FAIL
            Report(id, status, notes + "HTTP ${e.code} ${java.net.URI(e.url).host}${if (e.geoBlocked) " (geo-blocked)" else ""}")
        } catch (e: Exception) {
            Report(id, Status.FAIL, notes + "${e::class.simpleName}: ${e.message}")
        }
    }

    /**
     * With `-Plume.live.record` the raw response bodies of each phase (popular, search, details,
     * chapters, pages) are saved as `src/test/resources/fixtures/<source id>/<case>.{json,html}`
     * for the offline parser tests. A second body in the same phase becomes `<case>-2`.
     */
    private class Recorder(private val dir: File) {
        private var case: String? = null
        private var count = 0

        @Synchronized
        fun phase(name: String) {
            case = name
            count = 0
            dir.listFiles { f -> f.nameWithoutExtension.let { it == name || it.startsWith("$name-") } }
                ?.forEach { it.delete() }
        }

        @Synchronized
        fun stop() {
            case = null
        }

        @Synchronized
        fun save(body: String) {
            val name = case ?: return
            count++
            val ext = if (body.trimStart().let { it.startsWith("{") || it.startsWith("[") }) "json" else "html"
            dir.mkdirs()
            File(dir, (if (count == 1) name else "$name-$count") + ".$ext").writeText(body)
        }
    }


    private fun isAndroidRuntime(): Boolean {
        val vm = System.getProperty("java.vm.name").orEmpty()
        return vm.contains("Dalvik", ignoreCase = true) || vm.contains("ART", ignoreCase = true)
    }

    private fun hostOf(url: String) = java.net.URI(url).host.orEmpty()
}
