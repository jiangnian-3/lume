package com.lume.app.data.bridge

import com.lume.app.R
import com.lume.app.data.db.BookmarkEntity
import com.lume.app.data.db.CrossModeLinkEntity
import com.lume.app.data.db.LibraryDao
import com.lume.app.data.locale.appString
import com.lume.app.data.network.AppHttp
import com.lume.app.data.prefs.AppPreferences
import com.lume.app.data.source.ContentModule
import com.lume.app.data.source.SourceEngines
import com.lume.app.data.source.SourceRegistry
import com.lume.app.data.title.TitleLoad
import com.lume.app.data.title.TitleRepository
import com.lume.app.data.tracker.AniListTracker
import com.lume.app.data.tracker.ShikimoriTracker
import com.lume.app.domain.BridgeAnchor
import com.lume.app.domain.CatalogSource
import com.lume.app.domain.Chapter
import com.lume.app.domain.CloudflareException
import com.lume.app.domain.MediaKind
import com.lume.app.domain.NovelPosition
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import com.lume.app.domain.allNames
import com.lume.app.domain.bestNameMatchRank
import com.lume.app.domain.bestNameSimilarity
import com.lume.app.domain.encodeBridgeAnchors
import com.lume.app.domain.findMangaChapter
import com.lume.app.domain.findNovelChapter
import com.lume.app.domain.nameMatchRank
import com.lume.app.domain.rankSearchResults
import com.lume.app.domain.searchNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI

/** One source's search state when looking for the counterpart title in the other mode. */
sealed interface BridgeSearchRow {
    val sourceId: String
    val sourceName: String

    data class Searching(override val sourceId: String, override val sourceName: String) : BridgeSearchRow
    data class Found(override val sourceId: String, override val sourceName: String, val items: List<TitleSummary>) : BridgeSearchRow
    data class Failed(override val sourceId: String, override val sourceName: String, val message: String) : BridgeSearchRow
}

/** True when this build ships both Manga and Ranobe modes (the `full` flavor). */
fun hasCrossModeBridge(modules: List<ContentModule>): Boolean {
    val kinds = modules.mapTo(HashSet()) { it.kind }
    return MediaKind.Comics in kinds && MediaKind.Novel in kinds
}

/** The opposite mode for bridging (`Comics ↔ Novel`), or null for other kinds. */
fun oppositeBridgeKind(kind: MediaKind): MediaKind? = when (kind) {
    MediaKind.Comics -> MediaKind.Novel
    MediaKind.Novel -> MediaKind.Comics
    else -> null
}

/**
 * Manga ↔ novel bridge: stores links & chapter anchors, discovers related titles on AniList and
 * Shikimori, searches the other mode's library and sources using global search ranking, and
 * resolves target chapters for one-tap mode switching.
 */
class CrossModeBridgeRepository(
    private val http: AppHttp,
    private val dao: LibraryDao,
    private val sources: SourceRegistry,
    private val titles: TitleRepository,
    private val prefs: AppPreferences,
    private val anilist: AniListTracker,
    private val shikimori: ShikimoriTracker,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val discoveryCache = object : LinkedHashMap<String, List<RelatedTitleCandidate>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<RelatedTitleCandidate>>?) = size > 64
    }

    fun observeLinks(sourceId: String, titleId: String, kind: MediaKind): Flow<List<CrossModeLinkEntity>> = when (kind) {
        MediaKind.Comics -> dao.observeCrossModeLinksForManga(sourceId, titleId)
        MediaKind.Novel -> dao.observeCrossModeLinksForNovel(sourceId, titleId)
        else -> flowOf(emptyList())
    }

    suspend fun saveLink(
        mangaSourceId: String,
        mangaTitleId: String,
        mangaTitleName: String,
        mangaCoverUrl: String?,
        novelSourceId: String,
        novelTitleId: String,
        novelTitleName: String,
        novelCoverUrl: String?,
        anchors: List<BridgeAnchor> = emptyList(),
    ) {
        val now = System.currentTimeMillis()
        val existing = dao.getCrossModeLink(mangaSourceId, mangaTitleId, novelSourceId, novelTitleId)
        val anchorsJson = if (anchors.isNotEmpty() || existing == null) encodeBridgeAnchors(anchors) else existing.anchorsJson
        dao.upsertCrossModeLink(
            CrossModeLinkEntity(
                mangaSourceId = mangaSourceId,
                mangaTitleId = mangaTitleId,
                mangaTitleName = mangaTitleName.ifBlank { mangaTitleId },
                mangaCoverUrl = mangaCoverUrl ?: existing?.mangaCoverUrl,
                novelSourceId = novelSourceId,
                novelTitleId = novelTitleId,
                novelTitleName = novelTitleName.ifBlank { novelTitleId },
                novelCoverUrl = novelCoverUrl ?: existing?.novelCoverUrl,
                anchorsJson = anchorsJson,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ),
        )
    }

    suspend fun updateAnchors(link: CrossModeLinkEntity, anchors: List<BridgeAnchor>) {
        dao.upsertCrossModeLink(
            link.copy(
                anchorsJson = encodeBridgeAnchors(anchors),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun unlink(link: CrossModeLinkEntity) {
        dao.deleteCrossModeLink(link.mangaSourceId, link.mangaTitleId, link.novelSourceId, link.novelTitleId)
    }

    // ---- Discovery (AniList + Shikimori) -------------------------------------------------------

    /**
     * Looks up ADAPTATION / SOURCE relations for this title on AniList (by tracker link, else by
     * title search), falling back to Shikimori's `/related` endpoint. Never throws on network
     * errors; returns an empty list when nothing is found.
     */
    suspend fun discoverRelated(
        sourceId: String,
        titleId: String,
        details: TitleDetails,
        currentKind: MediaKind,
    ): List<RelatedTitleCandidate> {
        val targetKind = oppositeBridgeKind(currentKind) ?: return emptyList()
        val allowAdult = prefs.globalSearchNsfw.value || sources.sourceById(sourceId)?.manifest?.nsfw == true
        val cacheKey = "$sourceId\u0000$titleId\u0000${targetKind.id}"
        synchronized(discoveryCache) { discoveryCache[cacheKey] }?.let { cached ->
            return cached.filter { allowAdult || !it.adult }
        }
        val found = try {
            val fromAniList = discoverFromAniList(sourceId, titleId, details, currentKind, targetKind)
            if (fromAniList.isNotEmpty()) {
                fromAniList
            } else {
                discoverFromShikimori(sourceId, titleId, details, currentKind, targetKind)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        synchronized(discoveryCache) { discoveryCache[cacheKey] = found }
        return found.filter { allowAdult || !it.adult }
    }

    private suspend fun discoverFromAniList(
        sourceId: String,
        titleId: String,
        details: TitleDetails,
        currentKind: MediaKind,
        targetKind: MediaKind,
    ): List<RelatedTitleCandidate> {
        val links = dao.getTrackerLinks(sourceId, titleId)
        val aniListId = links.firstOrNull { it.tracker == anilist.id }?.remoteId?.toLongOrNull()
        if (aniListId != null) {
            val hosts = queryAniList(aniListRelationsByIdBody(aniListId), targetKind)
            return hosts.firstOrNull()?.related.orEmpty()
        }
        val names = allNames(details)
        for (query in searchNames(details).take(2)) {
            val hosts = queryAniList(aniListRelationsSearchBody(json, query.take(80), currentKind), targetKind)
            val best = pickHost(names, hosts) ?: continue
            if (best.related.isNotEmpty()) return best.related
        }
        return emptyList()
    }

    private fun pickHost(names: List<String>, hosts: List<AniListRelationHost>): AniListRelationHost? {
        if (names.isEmpty() || hosts.isEmpty()) return null
        val scored = hosts.map { it to bestNameSimilarity(names, it.names) }
        scored.firstOrNull { it.second >= 1.0 }?.let { return it.first }
        return scored.filter { it.second >= 0.75 }.maxByOrNull { it.second }?.first
    }

    private suspend fun queryAniList(body: String, targetKind: MediaKind): List<AniListRelationHost> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("https://graphql.anilist.co")
                .post(body.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .build()
            http.okHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                parseAniListRelations(json, response.body?.string().orEmpty(), targetKind)
            }
        }

    private suspend fun discoverFromShikimori(
        sourceId: String,
        titleId: String,
        details: TitleDetails,
        currentKind: MediaKind,
        targetKind: MediaKind,
    ): List<RelatedTitleCandidate> {
        val links = dao.getTrackerLinks(sourceId, titleId)
        val shikiId = links.firstOrNull { it.tracker == shikimori.id }?.remoteId
            ?: run {
                val names = allNames(details)
                searchNames(details).take(2).firstNotNullOfOrNull { query ->
                    val hits = runCatching { shikimori.search(query.take(80), currentKind) }.getOrNull().orEmpty()
                    hits.maxByOrNull { bestNameSimilarity(names, listOf(it.title) + it.altTitles) }
                        ?.takeIf { bestNameSimilarity(names, listOf(it.title) + it.altTitles) >= 0.75 }
                        ?.remoteId
                }
            }
            ?: return emptyList()
        return withContext(Dispatchers.IO) {
            val url = shikimoriRelatedUrl(ShikimoriTracker.API_URL, currentKind, shikiId)
            val result = http.get(
                URI(url),
                checkCloudflare = false,
                headers = mapOf("User-Agent" to ShikimoriTracker.USER_AGENT, "Accept" to "application/json"),
            )
            parseShikimoriRelated(json, result.body, targetKind, ShikimoriTracker.BASE_URL)
        }
    }

    // ---- Library & cross-mode source search ----------------------------------------------------

    /**
     * Library titles in [targetKind], ranked so closest matches to [query] appear first.
     */
    suspend fun libraryTitlesFor(targetKind: MediaKind, query: String): List<BookmarkEntity> {
        val all = dao.allBookmarks().filter { it.mediaKind == targetKind.id }
        val q = query.trim()
        if (q.isEmpty()) return all.sortedBy { it.titleName.lowercase() }
        return all.sortedWith(
            compareBy<BookmarkEntity> { nameMatchRank(q, listOf(it.titleName)) }
                .thenBy { it.titleName.lowercase() },
        )
    }

    /** Enabled non-local sources of [targetKind] suitable for searching a counterpart title. */
    fun searchableSources(targetKind: MediaKind, currentSourceId: String): List<CatalogSource> {
        val disabled = prefs.disabledSources.value
        val currentNsfw = sources.sourceById(currentSourceId)?.manifest?.nsfw == true
        val includeNsfw = currentNsfw || prefs.globalSearchNsfw.value
        return sources.sources.value
            .filter { it.manifest.kind == targetKind }
            .filter { !SourceEngines.isLocal(it.manifest.engine) }
            .filter { it.manifest.id !in disabled }
            .filter { includeNsfw || !it.manifest.nsfw }
            .sortedBy { it.manifest.name.lowercase() }
    }

    /**
     * Searches every enabled source in [targetKind] for [query], ranking results with the global
     * search ranking (`rankSearchResults` / `bestNameMatchRank`). Reports streaming updates via
     * [onRows] as each source responds.
     */
    suspend fun searchOtherMode(
        query: String,
        targetKind: MediaKind,
        currentSourceId: String,
        onRows: (List<BridgeSearchRow>) -> Unit,
    ): List<BridgeSearchRow> = coroutineScope {
        val q = query.trim()
        if (q.isEmpty()) {
            onRows(emptyList())
            return@coroutineScope emptyList()
        }
        sources.awaitLoaded()
        val list = searchableSources(targetKind, currentSourceId)
        val rows = list.map { BridgeSearchRow.Searching(it.manifest.id, it.manifest.name) }.toMutableList<BridgeSearchRow>()
        val lock = Any()
        onRows(rows.toList())
        val permits = Semaphore(MAX_PARALLEL)
        list.forEach { source ->
            launch {
                val updated = permits.withPermit { searchOne(source, q) }
                val snapshot = synchronized(lock) {
                    val idx = rows.indexOfFirst { it.sourceId == source.manifest.id }
                    if (idx >= 0) rows[idx] = updated
                    rankBridgeRows(q, rows)
                }
                onRows(snapshot)
            }
        }
        synchronized(lock) { rankBridgeRows(q, rows) }
    }

    private suspend fun searchOne(source: CatalogSource, query: String): BridgeSearchRow {
        val id = source.manifest.id
        val name = source.manifest.name
        return try {
            withTimeout(SEARCH_TIMEOUT_MS) {
                val items = rankSearchResults(query, source.search(query, 1).items).take(RESULTS_PER_SOURCE)
                BridgeSearchRow.Found(id, name, items)
            }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) {
                BridgeSearchRow.Failed(id, name, appString(R.string.search_source_timeout))
            } else {
                throw e
            }
        } catch (_: CloudflareException) {
            BridgeSearchRow.Failed(id, name, appString(R.string.error_cloudflare_needed))
        } catch (e: Exception) {
            BridgeSearchRow.Failed(id, name, e.message ?: e::class.simpleName.orEmpty())
        }
    }

    private fun rankBridgeRows(query: String, rows: List<BridgeSearchRow>): List<BridgeSearchRow> =
        rows.sortedWith(
            compareBy<BridgeSearchRow> { row ->
                when (row) {
                    is BridgeSearchRow.Found -> if (row.items.isNotEmpty()) bestNameMatchRank(query, row.items) else 50
                    is BridgeSearchRow.Searching -> 40
                    is BridgeSearchRow.Failed -> 60
                }
            }.thenBy { it.sourceName.lowercase() },
        )

    // ---- Target chapter resolution for one-tap jump --------------------------------------------

    /**
     * Resolves the chapter on the linked title matching [targetNovel] or [targetManga], using the
     * cached chapter list first or fetching it briefly so one tap can jump straight into the reader.
     */
    suspend fun resolveTargetChapter(
        targetSourceId: String,
        targetTitleId: String,
        targetKind: MediaKind,
        targetNovel: NovelPosition? = null,
        targetManga: Double? = null,
    ): Chapter? {
        val cached = titles.cached(targetSourceId, targetTitleId)?.chapters
        val chapters = if (!cached.isNullOrEmpty()) {
            cached
        } else {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
                titles.stream(targetSourceId, targetTitleId, force = false)
                    .firstOrNull { it is TitleLoad.Ready && it.title.chapters.isNotEmpty() }
                    ?.let { (it as TitleLoad.Ready).title.chapters }
            }.orEmpty()
        }
        if (chapters.isEmpty()) return null
        return when (targetKind) {
            MediaKind.Novel -> targetNovel?.let { findNovelChapter(chapters, it) }
            MediaKind.Comics -> targetManga?.let { findMangaChapter(chapters, it) }
            else -> null
        }
    }

    private companion object {
        const val MAX_PARALLEL = 4
        const val SEARCH_TIMEOUT_MS = 15_000L
        const val RESOLVE_TIMEOUT_MS = 10_000L
        const val RESULTS_PER_SOURCE = 6
    }
}
