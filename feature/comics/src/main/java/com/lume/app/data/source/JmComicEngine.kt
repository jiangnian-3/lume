package com.lume.app.data.source

import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import io.github.jukomu.jmcomic.api.client.JmClient
import io.github.jukomu.jmcomic.api.enums.OrderBy
import io.github.jukomu.jmcomic.api.model.JmAlbumMeta
import io.github.jukomu.jmcomic.api.model.JmImage
import io.github.jukomu.jmcomic.api.model.JmPhotoMeta
import io.github.jukomu.jmcomic.api.model.SearchQuery
import io.github.jukomu.jmcomic.core.JmComic
import io.github.jukomu.jmcomic.core.config.JmConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.util.LinkedHashMap
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Native JUKOMU JMComic adapter. Page bytes are fetched and restored by JMComic's own client;
 * no scrambled image URL or decryption metadata is exposed to Coil or saved in the library.
 */
class JmComicEngine(
    override val manifest: SourceManifest,
) : ComicSource, SourceImageBytes, AutoCloseable {
    @Volatile
    private var client: JmClient? = null

    private val imageLock = Any()
    private val chapterImages = object : LinkedHashMap<String, List<JmImage>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<JmImage>>?): Boolean = size > MAX_CACHED_CHAPTERS
    }
    private val knownCoverUrls = LinkedHashSet<String>()

    private val siteBase: String get() = manifest.baseUrl.trimEnd('/')

    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> = withContext(Dispatchers.IO) {
        requirePage(page)
        val result = safe("latest list") { api().getLatest(page) }
        rememberCovers(result.content)
        PagedResult(
            items = result.content.orEmpty().map(::summary),
            page = page,
            hasNext = result.totalPages > page && result.content.orEmpty().isNotEmpty(),
        )
    }

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> = catalogPage(
        page = page,
        query = SearchQuery.Builder()
            .text("")
            .page(page)
            .orderBy(OrderBy.MOST_VIEWED)
            .build(),
    ) { client, query -> client.getCategories(query) }

    override suspend fun search(query: String, page: Int, filters: FilterList): PagedResult<TitleSummary> {
        requirePage(page)
        val sort = filters.selected("sort")?.let(::sortOrder) ?: OrderBy.LATEST
        return catalogPage(
            page = page,
            query = SearchQuery.Builder()
                .text(query.trim())
                .page(page)
                .orderBy(sort)
                .build(),
        ) { client, query -> client.search(query) }
    }

    private suspend fun catalogPage(
        page: Int,
        query: SearchQuery,
        fetch: (JmClient, SearchQuery) -> io.github.jukomu.jmcomic.api.model.JmSearchPage,
    ): PagedResult<TitleSummary> = withContext(Dispatchers.IO) {
        requirePage(page)
        val result = safe("catalogue list") { fetch(api(), query) }
        val items = result.content.orEmpty()
        rememberCovers(items)
        PagedResult(
            items = items.map(::summary),
            page = page,
            hasNext = result.totalPages > page && items.isNotEmpty(),
        )
    }

    override suspend fun getTitle(id: String): TitleDetails = withContext(Dispatchers.IO) {
        val albumId = checkedId(id)
        val album = safe("title details") { api().getAlbum(albumId) }
        rememberCover(album.image)
        TitleDetails(
            id = album.id,
            title = album.title.orEmpty().ifBlank { album.id },
            coverUrl = album.image?.takeIf(String::isNotBlank)?.let { NativeSourceImageUrls.remote(manifest.id, it) },
            description = album.description?.takeIf(String::isNotBlank),
            authors = album.authors.orEmpty().filter(String::isNotBlank).distinct(),
            artists = album.actors.orEmpty().filter(String::isNotBlank).distinct(),
            genres = album.tags.orEmpty().filter(String::isNotBlank).distinct(),
            typeLabel = album.category?.title?.takeIf(String::isNotBlank),
        )
    }

    override suspend fun getChapters(titleId: String): List<Chapter> = withContext(Dispatchers.IO) {
        val albumId = checkedId(titleId)
        val album = safe("chapter list") { api().getAlbum(albumId) }
        JmComicMapping.chapters(manifest.engine, album.id, album.photoMetas.orEmpty())
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> = withContext(Dispatchers.IO) {
        val ref = NativeSourceImageUrls.parseChapter(chapter.url)
            ?.takeIf { it.engine == manifest.engine }
            ?: throw SourceFetchException("${manifest.name}: invalid chapter reference")
        val photo = safe("chapter pages") { api().getPhoto(checkedId(ref.chapterId)) }
        if (photo.albumId != ref.titleId) throw SourceFetchException("${manifest.name}: chapter does not belong to this title")
        val images = photo.images.orEmpty().sortedBy(JmImage::getSortOrder)
        if (images.isEmpty()) throw SourceFetchException("${manifest.name}: no chapter images were returned")
        rememberImages(ref.titleId, ref.chapterId, images)
        JmComicMapping.pages(manifest.id, ref.titleId, ref.chapterId, images.size)
    }

    override suspend fun fetchImageBytes(request: NativeSourceImageRequest): ByteArray = withContext(Dispatchers.IO) {
        if (request.sourceId != manifest.id) throw SourceFetchException("${manifest.name}: image source mismatch")
        val image = when (request) {
            is NativeSourceImageRequest.ChapterPage -> {
                val images = rememberedImages(request.titleId, request.chapterId)
                    ?: loadImages(request.titleId, request.chapterId)
                images.getOrNull(request.index)
                    ?: throw SourceFetchException("${manifest.name}: page index is out of range")
            }
            is NativeSourceImageRequest.RemoteImage -> {
                val url = request.imageUrl
                val trusted = synchronized(imageLock) { url in knownCoverUrls }
                if (!trusted || !url.startsWith("https://", ignoreCase = true)) {
                    throw SourceFetchException("${manifest.name}: unknown cover image")
                }
                coverImage(url)
            }
        }
        safe("image restore") { api().fetchImageBytes(image) }
    }

    override fun webUrl(titleId: String): String = "$siteBase/album/${checkedId(titleId)}"

    override fun titleIdFromUrl(url: String): String? {
        val parts = com.lume.app.domain.SourceLinks.segments(url, manifest.baseUrl) ?: return null
        val typeIndex = parts.indexOfFirst { it.equals("album", true) || it.equals("albums", true) }
        return parts.getOrNull(typeIndex + 1)?.takeIf { typeIndex >= 0 && ID.matches(it) }
    }

    override fun close() {
        synchronized(this) {
            (client as? AutoCloseable)?.let { runCatching { it.close() } }
            client = null
        }
        synchronized(imageLock) {
            chapterImages.clear()
            knownCoverUrls.clear()
        }
    }

    private fun api(): JmClient {
        client?.let { return it }
        return synchronized(this) {
            client ?: try {
                // The SDK performs a domain-directory refresh before probing its API hosts.
                // On mobile/VPN networks those directory endpoints can be slow or unavailable;
                // keep the documented API hosts as a usable fallback, use the API's mobile
                // headers, and bound each bootstrap request so the source does not fail during a
                // short mobile wait while the SDK refreshes its domain directory.
                val configuration = JmConfiguration.Builder()
                    .apiDomains(STATIC_API_DOMAINS)
                    .headers(API_HEADERS)
                    .retryTimes(3)
                    .timeout(Duration.ofSeconds(12))
                    .imageTimeout(Duration.ofSeconds(90))
                    .domainProbeTimeoutMs(5_000)
                    .build()
                val future = JmComic.newApiClientAsync(configuration)
                try {
                    future.get(CLIENT_INIT_TIMEOUT_SECONDS, TimeUnit.SECONDS).also { client = it }
                } catch (error: Throwable) {
                    // A timed-out future otherwise keeps the SDK's executor and probe work alive;
                    // JmComic closes the client when its returned future is cancelled.
                    future.cancel(true)
                    throw error
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                throw safeFailure("client initialization", error)
            }
        }
    }

    private fun loadImages(titleId: String, chapterId: String): List<JmImage> {
        val photo = safe("chapter pages") { api().getPhoto(checkedId(chapterId)) }
        if (photo.albumId != titleId) throw SourceFetchException("${manifest.name}: chapter does not belong to this title")
        val images = photo.images.orEmpty().sortedBy(JmImage::getSortOrder)
        if (images.isEmpty()) throw SourceFetchException("${manifest.name}: no chapter images were returned")
        rememberImages(titleId, chapterId, images)
        return images
    }

    private fun rememberImages(titleId: String, chapterId: String, images: List<JmImage>) {
        synchronized(imageLock) { chapterImages[imageKey(titleId, chapterId)] = images.toList() }
    }

    private fun rememberedImages(titleId: String, chapterId: String): List<JmImage>? =
        synchronized(imageLock) { chapterImages[imageKey(titleId, chapterId)] }

    private fun rememberCovers(items: List<JmAlbumMeta>) = items.forEach { rememberCover(it.image) }

    private fun rememberCover(url: String?) {
        if (url.isNullOrBlank() || !url.startsWith("https://", ignoreCase = true)) return
        synchronized(imageLock) {
            knownCoverUrls += url
            while (knownCoverUrls.size > MAX_CACHED_COVERS) knownCoverUrls.remove(knownCoverUrls.first())
        }
    }

    private fun coverImage(url: String): JmImage {
        val uri = java.net.URI(url)
        val name = uri.path?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "cover.jpg"
        return JmImage(
            "0",
            "1", // photoId < scrambleId makes JM's decoder leave ordinary covers unchanged.
            name,
            url.substringBefore('?'),
            uri.rawQuery.orEmpty(),
            0,
        )
    }

    private fun summary(item: JmAlbumMeta) = TitleSummary(
        id = item.id,
        title = item.title.orEmpty().ifBlank { item.id },
        coverUrl = item.image?.takeIf(String::isNotBlank)?.let { NativeSourceImageUrls.remote(manifest.id, it) },
        subtitle = item.authors.orEmpty().filter(String::isNotBlank).distinct().joinToString("、").ifBlank { null },
        typeLabel = item.category?.title?.takeIf(String::isNotBlank),
    )

    private fun sortOrder(value: String): OrderBy = when (value.lowercase()) {
        "views", "most_viewed", "popular" -> OrderBy.MOST_VIEWED
        "images", "most_images" -> OrderBy.MOST_IMAGES
        "likes", "most_liked" -> OrderBy.MOST_LIKED
        else -> OrderBy.LATEST
    }

    private fun checkedId(value: String): String = value.trim().substringAfterLast('/').substringBefore('?')
        .takeIf { ID.matches(it) }
        ?: throw SourceFetchException("${manifest.name}: invalid title or chapter id")

    private fun requirePage(page: Int) {
        if (page < 1) throw SourceFetchException("${manifest.name}: page number must be positive")
    }

    private inline fun <T> safe(operation: String, block: () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: SourceFetchException) {
        throw error
    } catch (error: Throwable) {
        throw safeFailure(operation, error)
    }

    private fun safeFailure(operation: String, error: Throwable): SourceFetchException {
        val failure = unwrapJmClientFailure(error)
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        val detail = safeJmFailureDetails(failure)?.let { ": $it" }.orEmpty()
        return SourceFetchException("${manifest.name}: $operation failed (${failure.javaClass.simpleName})$detail")
    }

    private fun imageKey(titleId: String, chapterId: String) = "$titleId\u0000$chapterId"

    private companion object {
        const val CLIENT_INIT_TIMEOUT_SECONDS = 90L
        const val MAX_CACHED_CHAPTERS = 48
        const val MAX_CACHED_COVERS = 256
        val ID = Regex("[A-Za-z0-9_-]{1,80}")
        val STATIC_API_DOMAINS = listOf(
            "www.cdnutc.club",
            "www.cdnutc.cc",
            "www.cdngwc.net",
            "www.cdngwc.club",
            "www.cdnutc.me",
            "www.cdnbtd.me",
        )
        val API_HEADERS = mapOf(
            "Accept-Language" to "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7",
            "X-Requested-With" to "com.JMComic3.app",
        )
    }
}

internal fun unwrapJmClientFailure(error: Throwable): Throwable = when (error) {
    is ExecutionException -> error.cause?.let(::unwrapJmClientFailure) ?: error
    is CompletionException -> error.cause?.let(::unwrapJmClientFailure) ?: error
    else -> error
}

/** Keep useful upstream diagnostics while dropping query strings and credential-like values. */
internal fun safeJmErrorDetails(message: String?): String? {
    if (message.isNullOrBlank()) return null
    val withoutUrlQueries = message.replace(URL_WITH_QUERY) { match -> "${match.groupValues[1]}?[redacted]" }
    val withoutSecrets = withoutUrlQueries.replace(SECRET_ASSIGNMENT) { match -> "${match.groupValues[1]}=[redacted]" }
    return withoutSecrets.replace(WHITESPACE, " ").trim().take(MAX_ERROR_DETAIL_LENGTH).takeIf(String::isNotBlank)
}

internal fun safeJmFailureDetails(error: Throwable?): String? {
    if (error == null) return null
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    val details = mutableListOf<String>()
    var current: Throwable? = error
    while (current != null && seen.add(current) && details.size < MAX_CAUSE_DETAILS) {
        safeJmErrorDetails(current.message)?.let { detail ->
            if (detail !in details) details += detail
        }
        current = current.cause
    }
    return details.joinToString(" <- ").take(MAX_ERROR_DETAIL_LENGTH).takeIf(String::isNotBlank)
}

private val URL_WITH_QUERY = Regex("""(?i)(https?://[^\s?#]+)[?#][^\s]*""")
private val SECRET_ASSIGNMENT = Regex("""(?i)\b(token|password|authorization|cookie|api[_-]?key)\s*[:=]\s*[^,\s;]+""")
private val WHITESPACE = Regex("\\s+")
private const val MAX_CAUSE_DETAILS = 4
private const val MAX_ERROR_DETAIL_LENGTH = 180

internal object JmComicMapping {
    fun chapters(engine: String, albumId: String, metas: List<JmPhotoMeta>): List<Chapter> =
        metas.sortedBy(JmPhotoMeta::getSortOrder).map { meta ->
            val chapterId = meta.id
            Chapter(
                id = chapterId,
                title = meta.title.orEmpty().ifBlank { "第${meta.sortOrder}话" },
                url = NativeSourceImageUrls.chapter(engine, albumId, chapterId),
                number = meta.sortOrder.takeIf { it > 0 }?.toString(),
            )
        }

    fun pages(sourceId: String, albumId: String, chapterId: String, imageCount: Int): List<ComicPage> =
        (0 until imageCount).map { index ->
            ComicPage(index, NativeSourceImageUrls.page(sourceId, albumId, chapterId, index))
        }
}
