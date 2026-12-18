package com.lume.app.data.source

import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.data.network.AntiBot
import com.lume.app.data.network.AppHttp
import com.lume.app.domain.BrowseSection
import com.lume.app.domain.CloudflareException
import com.lume.app.data.network.RetryInterceptor
import com.lume.app.data.network.SourceHttpException
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.HomeFeed
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceFilter
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.SourceSetting
import com.lume.app.domain.SourceLinks
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import com.lume.app.domain.choose
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.LinkedHashMap
import kotlin.coroutines.resumeWithException

/** CopyManga's public v3 JSON API. One API request at a time; chapter image URLs stay remote. */
class CopyMangaEngine(
    override val manifest: SourceManifest,
    private val http: AppHttp,
) : ComicSource {
    private val apiBase = normalizeApiBase(manifest.configString("apiBase") ?: DEFAULT_API_BASE)
    private val apiHost = URI(apiBase).host ?: error("CopyManga apiBase must include a host")
    private val apiMutex = Mutex()
    private val bodyCache = LinkedHashMap<String, CachedBody>(CACHE_ENTRIES, 0.75f, true)
    /** AppHttp retries 429 inside a single interceptor call; remove that retry here so each retry
     * re-enters the host limiter and this engine can honor the whole Retry-After value. */
    private val apiClient: OkHttpClient = http.okHttp.newBuilder().apply {
        interceptors().removeAll { it is RetryInterceptor }
    }.build()

    init {
        // 15 calls/minute = one start every four seconds, including cache misses and retries.
        http.setRateLimit(apiHost, REQUESTS_PER_SECOND)
    }

    override fun settings(): List<SourceSetting> = listOf(
        SourceSetting.Text("apiBase", "API host", apiBase),
    )

    override fun getFilters(): FilterList = FilterList(
        listOf(
            SourceFilter.Select(
                id = "ordering",
                name = appString(R.string.filter_sort),
                options = listOf("-popular", "-datetime_updated"),
                labels = listOf(appString(R.string.filter_sort_popular), appString(R.string.filter_sort_latest)),
            ),
            SourceFilter.Select(
                id = "top",
                name = appString(R.string.filter_status),
                options = listOf("", "finish"),
                labels = listOf(appString(R.string.category_all), appString(R.string.filter_status_completed)),
            ),
            SourceFilter.Select(
                id = "feed",
                name = appString(R.string.section_trending),
                options = listOf("catalogue", "recommendations", "ranking"),
                labels = listOf(appString(R.string.category_all), appString(R.string.source_section_recommendations), appString(R.string.source_section_ranking)),
            ),
            SourceFilter.Select(
                id = "audience_type",
                name = appString(R.string.source_ranking_audience),
                options = listOf("male", "female"),
                labels = listOf(appString(R.string.source_audience_male), appString(R.string.source_audience_female)),
            ),
            SourceFilter.Select(
                id = "date_type",
                name = appString(R.string.source_ranking_period),
                options = listOf("day", "week", "month", "total"),
                labels = listOf(
                    appString(R.string.source_ranking_day),
                    appString(R.string.source_ranking_week),
                    appString(R.string.source_ranking_month),
                    appString(R.string.source_ranking_total),
                ),
            ),
        ),
    )

    override fun browseSections(): List<BrowseSection> {
        val filters = getFilters()
        val sections = mutableListOf(
            BrowseSection("recommendations", appString(R.string.source_section_recommendations), filters.choose("feed", "recommendations")),
            BrowseSection("completed", appString(R.string.section_completed), filters.choose("top", "finish")),
        )
        for (audience in listOf("male", "female")) {
            for (period in listOf("day", "week", "month", "total")) {
                val periodName = when (period) {
                    "day" -> appString(R.string.source_ranking_day)
                    "week" -> appString(R.string.source_ranking_week)
                    "month" -> appString(R.string.source_ranking_month)
                    else -> appString(R.string.source_ranking_total)
                }
                val audienceName = if (audience == "male") appString(R.string.source_audience_male) else appString(R.string.source_audience_female)
                val filtersForRank = filters.choose("feed", "ranking")
                    .choose("audience_type", audience)
                    .choose("date_type", period)
                sections += BrowseSection("ranking-$audience-$period", "$audienceName · $periodName", filtersForRank)
            }
        }
        return sections
    }

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> =
        listing("/api/v3/comics", page, listOf("ordering" to "-popular"))

    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> =
        listing("/api/v3/comics", page, listOf("ordering" to "-datetime_updated"))

    override suspend fun search(query: String, page: Int, filters: FilterList): PagedResult<TitleSummary> {
        if (query.isBlank()) {
            val route = CopyMangaParsing.catalogueRoute(filters)
            return listing(route.path, page, route.query)
        }
        return listing(
            "/api/v3/search/comic",
            page,
            listOf("q" to query.trim(), "q_type" to ""),
        )
    }

    private suspend fun listing(path: String, page: Int, extra: List<Pair<String, String>>): PagedResult<TitleSummary> {
        val safePage = page.coerceAtLeast(1)
        val offset = CopyMangaParsing.offsetForPage(safePage, LIST_LIMIT)
        val results = apiGet(
            path,
            listOf("limit" to LIST_LIMIT.toString(), "offset" to offset.toString()) + extra + ("platform" to PLATFORM),
            LIST_TTL_MS,
        )
        return CopyMangaParsing.listing(results, safePage, LIST_LIMIT, manifest.baseUrl)
    }

    override suspend fun getTitle(id: String): TitleDetails {
        val comicPath = comicPath(id)
        val results = apiGet(
            "/api/v3/comic2/${pathSegment(comicPath)}",
            listOf("platform" to PLATFORM),
            DETAIL_TTL_MS,
        )
        return CopyMangaParsing.details(results, comicPath, apiBase)
    }

    override suspend fun getChapters(titleId: String): List<Chapter> {
        val comicPath = comicPath(titleId)
        val detail = apiGet(
            "/api/v3/comic2/${pathSegment(comicPath)}",
            listOf("platform" to PLATFORM),
            DETAIL_TTL_MS,
        )
        val groups = CopyMangaParsing.groups(detail)
        if (groups.isEmpty()) throw SourceFetchException("CopyManga: no chapter groups for $comicPath")

        val chapters = ArrayList<Chapter>()
        for (group in groups) {
            var offset = 0
            var pagesFetched = 0
            var complete = false
            val seenBatches = HashSet<List<String>>()
            while (pagesFetched < MAX_CHAPTER_PAGES) {
                val results = apiGet(
                    "/api/v3/comic/${pathSegment(comicPath)}/group/${pathSegment(group.pathWord)}/chapters",
                    listOf("limit" to CHAPTER_LIMIT.toString(), "offset" to offset.toString()),
                    CHAPTERS_TTL_MS,
                )
                val batch = CopyMangaParsing.chapters(results, comicPath, group)
                chapters += batch
                val total = results.obj()?.str("total")?.toLongOrNull()?.takeIf { it >= 0L }
                if (batch.isEmpty()) {
                    if (total != null && offset.toLong() < total) {
                        throw SourceFetchException("CopyManga: chapter pagination ended early for ${group.name}")
                    }
                    complete = true
                    break
                }
                val nextOffset = offset.toLong() + batch.size
                val hasMore = total?.let { nextOffset < it } ?: (batch.size >= CHAPTER_LIMIT)
                if (!hasMore) {
                    complete = true
                    break
                }
                if (!seenBatches.add(batch.map(Chapter::id))) {
                    throw SourceFetchException("CopyManga: chapter pagination repeated a page for ${group.name}")
                }
                offset += batch.size
                pagesFetched++
            }
            if (!complete) {
                throw SourceFetchException("CopyManga: chapter list exceeded the $MAX_CHAPTER_PAGES-page safety limit for ${group.name}")
            }
        }
        return chapters.distinctBy(Chapter::id)
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> {
        val (comicPath, _, uuid) = chapterParts(chapter)
        val results = apiGet(
            "/api/v3/comic/${pathSegment(comicPath)}/chapter2/${pathSegment(uuid)}",
            listOf("platform" to PLATFORM),
            PAGES_TTL_MS,
        )
        return CopyMangaParsing.pages(results, apiBase)
            .ifEmpty { throw SourceFetchException("CopyManga: no page images for ${chapter.title}") }
    }

    override fun webUrl(titleId: String): String =
        resolveUrl(manifest.baseUrl, "/comic/${pathSegment(comicPath(titleId))}").toString()

    override fun titleIdFromUrl(url: String): String? {
        val path = SourceLinks.pathOnHost(url, manifest.baseUrl) ?: return null
        val match = Regex("""^/comic/([^/]+)(?:/.*)?$""").matchEntire(path) ?: return null
        return runCatching { java.net.URLDecoder.decode(match.groupValues[1], "UTF-8") }.getOrNull()
    }

    private fun comicPath(id: String): String {
        val raw = if (id.startsWith("http://") || id.startsWith("https://")) {
            SourceLinks.pathOnHost(id, manifest.baseUrl) ?: URI(id).rawPath.orEmpty()
        } else id
        val path = raw.trim().trim('/')
        val slug = if (path.startsWith("comic/")) path.removePrefix("comic/").substringBefore('/') else path.substringBefore('/')
        return runCatching { java.net.URLDecoder.decode(slug, "UTF-8") }.getOrDefault(slug).ifBlank {
            throw SourceFetchException("CopyManga: empty comic path")
        }
    }

    private fun chapterParts(chapter: Chapter): Triple<String, String, String> {
        val raw = chapter.id.ifBlank { chapter.url }.trim('/')
        val parts = raw.split('/')
        if (parts.size >= 3) return Triple(parts[0], parts[1], parts[2])
        throw SourceFetchException("CopyManga: chapter id is missing comic, group or UUID")
    }

    private suspend fun apiGet(
        path: String,
        query: List<Pair<String, String>>,
        ttlMs: Long,
    ): JsonElement = apiMutex.withLock {
        val uri = buildUri(path, query)
        val cacheKey = uri.toString()
        val now = System.currentTimeMillis()
        bodyCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { cached ->
            return@withLock CopyMangaParsing.results(cached.body, path)
        }
        bodyCache.remove(cacheKey)

        var retry = 0
        while (true) {
            val response = request(uri)
            if (response.status == 429) {
                if (retry >= MAX_THROTTLE_RETRIES) {
                    throw SourceHttpException(429, uri.toString())
                }
                delay(retryDelay(response.retryAfter, response.body, retry))
                retry++
                continue
            }
            if (response.status !in 200..299) {
                throw SourceHttpException(
                    response.status,
                    uri.toString(),
                    geoBlocked = AntiBot.isGeoBlocked(response.server, response.body),
                )
            }
            try {
                val results = CopyMangaParsing.results(response.body, path)
                bodyCache[cacheKey] = CachedBody(response.body, System.currentTimeMillis() + ttlMs)
                while (bodyCache.size > CACHE_ENTRIES) bodyCache.remove(bodyCache.entries.first().key)
                return@withLock results
            } catch (e: CopyMangaThrottleException) {
                if (retry >= MAX_THROTTLE_RETRIES) {
                    throw SourceFetchException("CopyManga is throttling requests; wait before trying again (${e.message})")
                }
                delay(retryDelay(null, e.message.orEmpty(), retry))
                retry++
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw SourceFetchException("CopyManga request did not complete")
    }

    private suspend fun request(uri: URI): ApiResponse {
        val request = Request.Builder().url(uri.toString()).apply {
            (API_HEADERS + manifest.headers).forEach { (key, value) -> header(key, value) }
        }.build()
        val call = apiClient.newCall(request)
        return call.awaitResponse().use { response ->
            val body = response.body?.string().orEmpty()
            if (AntiBot.isChallenge(response.code, response.header("Server"), response.header("cf-mitigated"), body, uri.toString())) {
                throw CloudflareException(uri)
            }
            if (response.code in 200..299) http.responseTap?.invoke(uri, body)
            ApiResponse(
                status = response.code,
                body = body,
                retryAfter = response.header("Retry-After"),
                server = response.header("Server"),
            )
        }
    }

    private fun buildUri(path: String, query: List<Pair<String, String>>): URI {
        val pathPart = path.trimStart('/').split('/').joinToString("/") { pathSegment(it) }
        val queryPart = query.joinToString("&") { (key, value) ->
            "${java.net.URLEncoder.encode(key, "UTF-8") }=${java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20") }"
        }
        return URI("$apiBase/$pathPart?$queryPart")
    }

    private fun retryDelay(retryAfter: String?, body: String, attempt: Int): Long {
        val numeric = retryAfter?.trim()?.toLongOrNull()?.let { (it.coerceAtLeast(0) * 1_000L) }
        val dated = retryAfter?.let { raw ->
            runCatching {
                ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis()
            }.getOrNull()
        }
        val apiWait = Regex("""(?i)expected available in\s+(\d+)\s+seconds?""")
            .find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()?.times(1_000L)
        val backoff = (MIN_REQUEST_INTERVAL_MS shl attempt).coerceAtMost(MAX_BACKOFF_MS)
        return maxOf(MIN_REQUEST_INTERVAL_MS, numeric ?: dated ?: apiWait ?: backoff)
    }

    private data class ApiResponse(val status: Int, val body: String, val retryAfter: String?, val server: String?)
    private data class CachedBody(val body: String, val expiresAt: Long)

    private companion object {
        const val DEFAULT_API_BASE = "https://api.copy202601.com"
        const val PLATFORM = "1"
        const val LIST_LIMIT = 20
        const val CHAPTER_LIMIT = 100
        const val MAX_CHAPTER_PAGES = 100
        const val CACHE_ENTRIES = 128
        const val MAX_THROTTLE_RETRIES = 2
        const val MIN_REQUEST_INTERVAL_MS = 4_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val REQUESTS_PER_SECOND = 0.25
        const val LIST_TTL_MS = 60_000L
        const val DETAIL_TTL_MS = 30 * 60_000L
        const val CHAPTERS_TTL_MS = 5 * 60_000L
        const val PAGES_TTL_MS = 12 * 60 * 60_000L
        val API_HEADERS = mapOf(
            "User-Agent" to "COPY/3.0.0",
            "Accept" to "application/json",
            "version" to "2025.08.15",
            "platform" to PLATFORM,
            "webp" to "1",
            "region" to "1",
        )

        private fun normalizeApiBase(value: String): String {
            val raw = value.trim().let { if (it.startsWith("https://") || it.startsWith("http://")) it else "https://$it" }
            val uri = runCatching { URI(raw) }.getOrNull()
            require(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank()) {
                "CopyManga apiBase must be an HTTPS origin"
            }
            require(uri.rawPath.isNullOrBlank() || uri.rawPath == "/") {
                "CopyManga apiBase must be an origin, not a path"
            }
            return "https://${uri.host}${if (uri.port >= 0) ":${uri.port}" else ""}"
        }
    }
}

private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, _, _ -> response.close() }
            }

            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isCancelled) continuation.resumeWithException(error)
            }
        },
    )
    continuation.invokeOnCancellation { cancel() }
}

internal object CopyMangaParsing {
    data class Group(val pathWord: String, val name: String)
    data class CatalogueRoute(val path: String, val query: List<Pair<String, String>>)

    fun catalogueRoute(filters: FilterList): CatalogueRoute {
        if (filters.selected("feed") == "recommendations") {
            return CatalogueRoute("/api/v3/recs", listOf("pos" to "3200102"))
        }
        if (filters.selected("feed") == "ranking") {
            val audience = filters.selected("audience_type")?.takeIf { it in setOf("male", "female") } ?: "male"
            val period = filters.selected("date_type")?.takeIf { it in setOf("day", "week", "month", "total") } ?: "day"
            return CatalogueRoute(
                "/api/v3/ranks",
                listOf("_update" to "true", "type" to "1", "audience_type" to audience, "date_type" to period),
            )
        }
        val ordering = filters.selected("ordering")
            ?.takeIf { it in setOf("-popular", "-datetime_updated") }
            ?: "-popular"
        val top = filters.selected("top")?.takeIf { it == "finish" }
        return CatalogueRoute(
            path = "/api/v3/comics",
            query = listOf("ordering" to ordering) + listOfNotNull(top?.let { "top" to it }),
        )
    }

    fun results(body: String, operation: String): JsonElement {
        val root = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (e: Exception) {
            throw SourceFetchException("CopyManga $operation returned invalid JSON (${e.message ?: "parse error"})")
        } ?: throw SourceFetchException("CopyManga $operation returned a non-object response")
        val code = root.str("code")?.toIntOrNull()
        if (code == 210) throw CopyMangaThrottleException(root.str("message") ?: "API code 210")
        if (code != 200) throw SourceFetchException("CopyManga $operation failed (API code ${code ?: "missing"}): ${root.str("message") ?: "unknown error"}")
        return root["results"] ?: throw SourceFetchException("CopyManga $operation response is missing results")
    }

    fun offsetForPage(page: Int, limit: Int): Long {
        require(page >= 1) { "page must be positive" }
        require(limit > 0) { "limit must be positive" }
        return (page.toLong() - 1L) * limit.toLong()
    }

    fun listing(results: JsonElement, page: Int, limit: Int, baseUrl: String): PagedResult<TitleSummary> {
        val obj = results as? JsonObject
        val rows = obj?.get("list").asArray().takeIf { it.isNotEmpty() }
            ?: obj?.get("comics").asArray().takeIf { it.isNotEmpty() }
            ?: (results as? JsonArray)
            ?: JsonArray(emptyList())
        val items = rows.mapNotNull { row ->
            val envelope = row as? JsonObject ?: return@mapNotNull null
            val comic = envelope["comic"].objOrNull() ?: envelope
            val id = comic.str("path_word") ?: return@mapNotNull null
            val title = comic.str("name") ?: return@mapNotNull null
            TitleSummary(
                id = id,
                title = title,
                coverUrl = comic.str("cover")?.let { safeHttpUrl(baseUrl, it) },
                latestChapter = comic["last_chapter"].objOrNull()?.str("name"),
            )
        }
        val offset = obj.str("offset")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: offsetForPage(page.coerceAtLeast(1), limit)
        val total = obj.str("total")?.toLongOrNull()?.takeIf { it >= 0L }
        val hasNext = total?.let { offset < it && items.size.toLong() < it - offset } ?: (items.size >= limit)
        return PagedResult(items = items, page = page, hasNext = hasNext)
    }

    fun details(results: JsonElement, id: String, baseUrl: String): TitleDetails {
        val root = results as? JsonObject ?: throw SourceFetchException("CopyManga detail results are not an object")
        val comic = root["comic"].objOrNull() ?: root
        val title = comic.str("name") ?: throw SourceFetchException("CopyManga detail title missing for $id")
        val authors = comic["author"].asArray().mapNotNull { it.objOrNull()?.str("name") }
        val genres = comic["theme"].asArray().mapNotNull { it.objOrNull()?.str("name") }
        return TitleDetails(
            id = id,
            title = title,
            altTitle = comic.str("alias"),
            coverUrl = comic.str("cover")?.let { safeHttpUrl(baseUrl, it) },
            description = htmlToText(comic.str("brief")),
            status = comic["status"].objOrNull()?.str("display"),
            authors = authors,
            genres = genres,
            otherNames = comic.str("alias")?.split(',', '，')?.map { it.trim() }?.filter(String::isNotBlank).orEmpty(),
        )
    }

    fun groups(results: JsonElement): List<Group> {
        val groups = (results as? JsonObject)?.get("groups") as? JsonObject ?: return emptyList()
        return groups.mapNotNull { (key, value) ->
            val group = value as? JsonObject ?: return@mapNotNull null
            val pathWord = group.str("path_word") ?: key
            Group(pathWord, group.str("name") ?: pathWord)
        }
    }

    fun chapters(results: JsonElement, comicPath: String, group: Group): List<Chapter> {
        val root = results as? JsonObject ?: return emptyList()
        return root["list"].asArray().mapNotNull { row ->
            val item = row as? JsonObject ?: return@mapNotNull null
            val uuid = item.str("uuid") ?: return@mapNotNull null
            val path = "$comicPath/${group.pathWord}/$uuid"
            val name = item.str("name") ?: uuid
            Chapter(
                id = path,
                title = name,
                url = path,
                number = item.str("ordered") ?: item.str("index"),
                branchId = item.str("group_path_word") ?: group.pathWord,
                branchName = group.name,
                dateLabel = item.str("datetime_created")?.take(10),
            )
        }
    }

    fun pages(results: JsonElement, baseUrl: String): List<ComicPage> {
        val chapter = (results as? JsonObject)?.get("chapter").objOrNull()
            ?: throw SourceFetchException("CopyManga chapter response is missing chapter data")
        val contents = chapter["contents"].asArray().mapNotNull { item ->
            item.objOrNull()?.str("url")?.takeIf(String::isNotBlank)
        }
        if (contents.isEmpty()) return emptyList()
        val words = chapter["words"].asArray().mapNotNull { value ->
            value.jsonPrimitive.intOrNull ?: value.str()?.toIntOrNull()
        }
        val ordered = if (words.size == contents.size && words.toSet().size == contents.size && words.all { it in contents.indices }) {
            val byWord = MutableList<String?>(contents.size) { null }
            contents.indices.forEach { sourceIndex -> byWord[words[sourceIndex]] = contents[sourceIndex] }
            byWord.takeIf { row -> row.all { it != null } }?.filterNotNull() ?: contents
        } else contents
        return ordered.mapNotNull { safeHttpUrl(baseUrl, it) }
            .mapIndexed { index, url -> ComicPage(index, url) }
    }

    private fun safeHttpUrl(baseUrl: String, value: String): String? {
        val candidate = value.trim()
        if (candidate.isEmpty() || candidate.length > MAX_URL_LENGTH || candidate.any { Character.isISOControl(it) }) return null
        val uri = runCatching { resolveUrl(baseUrl, candidate).normalize() }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        return uri.toASCIIString()
    }

    private const val MAX_URL_LENGTH = 8_192

    private fun JsonElement?.asArray(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())
    private fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject
}

internal class CopyMangaThrottleException(message: String) : Exception(message)
