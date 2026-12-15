package com.lume.app.domain

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI

@Serializable
data class SourceManifest(
    val schemaVersion: Int = 1,
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val engine: String,
    val baseUrl: String,
    val mediaKind: String = "comics",
    val language: String? = null,
    val icon: String? = null,
    val nsfw: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val engineConfig: JsonObject = JsonObject(emptyMap()),
) {
    val kind: MediaKind get() = MediaKind.fromId(mediaKind)

    val baseUri: URI get() = URI(baseUrl.trimEnd('/') + "/")

    fun configString(key: String): String? {
        val el = engineConfig[key] ?: return null
        return (el as? JsonPrimitive)?.contentOrNull
    }

    fun configBool(key: String, fallback: Boolean = false): Boolean {
        val el = engineConfig[key] ?: return fallback
        val prim = el as? JsonPrimitive ?: return fallback
        return prim.booleanOrNull ?: prim.contentOrNull?.toBooleanStrictOrNull() ?: fallback
    }
}

/**
 * CatalogueSource — Mihon-inspired contract, native to Lume.
 * Platform engines are first-party Kotlin; family packs configure existing engines and generic
 * packs describe JSON API/HTML selectors as data. No DEX / ExtensionLoader plugins.
 */
interface CatalogSource {
    val manifest: SourceManifest

    val supportsLatest: Boolean get() = true
    val supportsPopular: Boolean get() = true

    /** Popular + latest, fetched concurrently. Override for sources with a dedicated home feed. */
    suspend fun getHome(): HomeFeed = coroutineScope {
        val popular = async { getPopular() }
        val latest = async { getLatest() }
        HomeFeed(spotlight = popular.await().items.take(12), latest = latest.await().items)
    }

    suspend fun getLatest(page: Int = 1): PagedResult<TitleSummary>
    suspend fun getPopular(page: Int = 1): PagedResult<TitleSummary>

    /** Default filters for this source (may be empty). */
    fun getFilters(): FilterList = FilterList()

    /**
     * Filters with the lists only the site knows (its genres and tags). Engines that fetch them
     * keep them for the session; on failure they fall back to [getFilters]. Default: [getFilters].
     */
    suspend fun loadFilters(): FilterList = getFilters()

    /** False when the site filters only its catalogue: a search with text then ignores the filters. */
    val filtersWithQuery: Boolean get() = true

    /** Feeds shown next to popular and latest in the catalogue; each runs [search] without text. */
    fun browseSections(): List<BrowseSection> = emptyList()

    suspend fun search(
        query: String,
        page: Int = 1,
        filters: FilterList = FilterList(),
    ): PagedResult<TitleSummary>

    suspend fun getTitle(id: String): TitleDetails
    suspend fun getChapters(titleId: String): List<Chapter>

    /**
     * Public website URL of a title (for "Open in browser" and solving site checks in a WebView).
     * Default: ids that are paths resolve against [SourceManifest.baseUrl]; opaque ids return null.
     */
    fun webUrl(titleId: String): String? {
        if (titleId.startsWith("http://") || titleId.startsWith("https://")) return titleId
        if (!titleId.startsWith("/")) return null
        return manifest.baseUrl.trimEnd('/') + titleId
    }

    /**
     * The title id behind a link to this source's website (a link shared from the browser, or a
     * Mihon backup entry), or null when the link is not a title page of this source.
     * Default: ids are paths, so any path on the source's host is taken as it is.
     */
    fun titleIdFromUrl(url: String): String? {
        val path = SourceLinks.pathOnHost(url, manifest.baseUrl) ?: return null
        return path.takeIf { it.length > 1 }
    }

    /** Settings this source offers (Sources → ⋮ → Settings). Values land in [SourceManifest.engineConfig]. */
    fun settings(): List<SourceSetting> = emptyList()
}

/** A source whose chapters are image pages (manga, comics, local archives). */
interface ComicSource : CatalogSource {
    suspend fun getPages(chapter: Chapter): List<ComicPage>
}

/** A source whose chapters are text (light novels). */
interface NovelSource : CatalogSource {
    suspend fun getChapterText(chapter: Chapter): NovelChapter
}

/** The source as a [ComicSource], or an error when it serves another kind of content. */
fun CatalogSource.requireComic(): ComicSource =
    this as? ComicSource ?: throw SourceFetchException("Source ${manifest.id} has no image pages")

/** The source as a [NovelSource], or an error when it serves another kind of content. */
fun CatalogSource.requireNovel(): NovelSource =
    this as? NovelSource ?: throw SourceFetchException("Source ${manifest.id} has no text chapters")

/**
 * An engine whose server remembers reading progress (Komga, Kavita). The reader calls it,
 * debounced and without waiting, whenever it saves the position.
 * [page] is the 0-based index of the page the reader is on.
 */
interface ReadProgressSink {
    suspend fun reportProgress(chapter: Chapter, page: Int, finished: Boolean)
}

/**
 * One per-source setting. The chosen value is stored per source and merged into the manifest's
 * `engineConfig[key]` before the engine is built, so engines read it like any other config value.
 * Multi-choice values are stored comma-separated.
 */
sealed class SourceSetting {
    abstract val key: String
    abstract val title: String

    data class Toggle(
        override val key: String,
        override val title: String,
        val default: Boolean = false,
    ) : SourceSetting()

    data class Choice(
        override val key: String,
        override val title: String,
        /** value → label */
        val options: List<Pair<String, String>>,
        val default: String,
    ) : SourceSetting()

    /**
     * Free text. [secret] only masks the field; the value is stored like the others, so real
     * sign-ins belong in the server credential store, not here.
     */
    data class Text(
        override val key: String,
        override val title: String,
        val default: String = "",
        val secret: Boolean = false,
    ) : SourceSetting()

    data class MultiChoice(
        override val key: String,
        override val title: String,
        val options: List<Pair<String, String>>,
        val default: Set<String>,
    ) : SourceSetting()
}

class CloudflareException(val uri: URI) : Exception("Cloudflare challenge: $uri")
open class SourceFetchException(message: String) : Exception(message)

/** The source shows this content only to signed-in users (see `pagesNeedLogin`). */
class SourceLoginRequiredException(message: String) : SourceFetchException(message)
