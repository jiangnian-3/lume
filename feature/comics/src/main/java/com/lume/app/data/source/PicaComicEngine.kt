package com.lume.app.data.source

import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.data.server.ServerCredentials
import com.lume.app.domain.BrowseSection
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFilter
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceLoginRequiredException
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import io.github.jukomu.picacomic.api.client.IPicaClient
import io.github.jukomu.picacomic.api.enums.OrderBy
import io.github.jukomu.picacomic.api.enums.TimeOption
import io.github.jukomu.picacomic.api.exception.PicaApiException
import io.github.jukomu.picacomic.api.model.PicaAlbum
import io.github.jukomu.picacomic.api.model.PicaContentPage
import io.github.jukomu.picacomic.api.model.PicaImage
import io.github.jukomu.picacomic.api.model.PicaPhoto
import io.github.jukomu.picacomic.api.model.SearchQuery
import io.github.jukomu.picacomic.core.PicaComic
import io.github.jukomu.picacomic.core.config.PicaConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.LinkedHashMap

/**
 * Native PicaComic adapter. Account credentials are passed from the encrypted server-credential
 * store; they are never copied into the ordinary source manifest/settings or native image URLs.
 */
class PicaComicEngine(
    override val manifest: SourceManifest,
    private val credentials: ServerCredentials?,
) : ComicSource, SourceImageBytes, AutoCloseable {
    private val authLock = Any()
    @Volatile
    private var client: IPicaClient? = null
    @Volatile
    private var authenticated = false

    private val imageLock = Any()
    private val chapterImages = object : LinkedHashMap<String, List<PicaImage>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<PicaImage>>?): Boolean = size > MAX_CACHED_CHAPTERS
    }
    private val knownImages = LinkedHashMap<String, PicaImage>(16, 0.75f, true)

    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> = catalogPage(
        page = page,
        keyword = null,
        order = OrderBy.LATEST,
    ) { pica, query -> pica.getCategories(query) }

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> = catalogPage(
        page = page,
        keyword = null,
        order = OrderBy.MOST_LIKED,
    ) { pica, query -> pica.getCategories(query) }

    override suspend fun search(query: String, page: Int, filters: FilterList): PagedResult<TitleSummary> {
        val keyword = query.trim().takeIf(String::isNotEmpty)
        if (keyword == null) {
            when (val operation = PicaComicBrowseMapping.operationFor(filters)) {
                is PicaBrowseOperation.Leaderboard -> {
                    requirePage(page)
                    return browsePage("leaderboard", page) { it.getLeaderboard(operation.timeOption) }
                }
                PicaBrowseOperation.RandomAlbums -> {
                    requirePage(page)
                    return browsePage("random recommendations", page) { it.getRandomAlbums() }
                }
                null -> Unit
            }
        }
        return catalogPage(
            page = page,
            keyword = keyword,
            order = OrderBy.LATEST,
        ) { pica, search ->
            if (search.keyword.isNullOrBlank()) pica.getCategories(search) else pica.search(search)
        }
    }

    override fun browseSections(): List<BrowseSection> = PicaComicBrowseMapping.sections()

    private suspend fun browsePage(
        operation: String,
        requestedPage: Int,
        fetch: (IPicaClient) -> PicaContentPage,
    ): PagedResult<TitleSummary> = withContext(Dispatchers.IO) {
        if (requestedPage > 1) return@withContext PagedResult(emptyList(), requestedPage, hasNext = false)
        val result = request(operation, fetch)
        val albums = result.docs.orEmpty()
        rememberCovers(albums)
        PicaComicMapping.singlePage(requestedPage, result, albums.map(::summary))
    }

    private suspend fun catalogPage(
        page: Int,
        keyword: String?,
        order: OrderBy,
        fetch: (IPicaClient, SearchQuery) -> io.github.jukomu.picacomic.api.model.PicaContentPage,
    ): PagedResult<TitleSummary> = withContext(Dispatchers.IO) {
        requirePage(page)
        val query = SearchQuery.Builder()
            .keyword(keyword)
            .page(page)
            .orderBy(order)
            .build()
        val result = request("catalogue list") { pica -> fetch(pica, query) }
        val albums = result.docs.orEmpty()
        rememberCovers(albums)
        PagedResult(
            items = albums.map(::summary),
            page = page,
            hasNext = result.pages > page && albums.isNotEmpty(),
        )
    }

    override suspend fun getTitle(id: String): TitleDetails = withContext(Dispatchers.IO) {
        val albumId = checkedId(id)
        val album = request("title details") { it.getAlbum(albumId) }
        rememberCover(album.thumb)
        TitleDetails(
            id = album.id,
            title = album.title.orEmpty().ifBlank { album.id },
            coverUrl = readerImageUrl(album.thumb),
            description = album.description?.takeIf(String::isNotBlank),
            authors = splitNames(album.author),
            artists = splitNames(album.chineseTeam),
            genres = (album.categories.orEmpty() + album.tags.orEmpty()).filter(String::isNotBlank).distinct(),
            status = if (album.finished) appString(R.string.filter_status_completed) else null,
            typeLabel = album.categories.orEmpty().filter(String::isNotBlank).distinct().joinToString("、").ifBlank { null },
        )
    }

    override suspend fun getChapters(titleId: String): List<Chapter> = withContext(Dispatchers.IO) {
        val albumId = checkedId(titleId)
        val album = request("chapter list") { it.getAlbum(albumId) }
        PicaComicMapping.chapters(manifest.engine, album.id, album.photos.orEmpty())
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> = withContext(Dispatchers.IO) {
        val ref = NativeSourceImageUrls.parseChapter(chapter.url)
            ?.takeIf { it.engine == manifest.engine }
            ?: throw SourceFetchException("${manifest.name}: invalid chapter reference")
        val photo = request("chapter pages") { it.getPhoto(checkedId(ref.titleId), checkedId(ref.chapterId)) }
        if (photo.albumId != ref.titleId) throw SourceFetchException("${manifest.name}: chapter does not belong to this title")
        val images = photo.images.orEmpty()
        if (images.isEmpty()) throw SourceFetchException("${manifest.name}: no chapter images were returned")
        rememberImages(ref.titleId, ref.chapterId, images)
        PicaComicMapping.pages(manifest.id, ref.titleId, ref.chapterId, images)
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
                val imageUrl = request.imageUrl
                synchronized(imageLock) { knownImages[imageUrl] }
                    ?: throw SourceFetchException("${manifest.name}: unknown image")
            }
        }
        request("image fetch") { it.fetchImageBytes(image) }
    }

    override fun webUrl(titleId: String): String = "${manifest.baseUrl.trimEnd('/')}/comic/${checkedId(titleId)}"

    override fun titleIdFromUrl(url: String): String? {
        val parts = com.lume.app.domain.SourceLinks.segments(url, manifest.baseUrl) ?: return null
        val comicIndex = parts.indexOfFirst { it.equals("comic", true) || it.equals("comics", true) }
        return parts.getOrNull(comicIndex + 1)?.takeIf { comicIndex >= 0 && ID.matches(it) }
    }

    override fun close() {
        synchronized(authLock) {
            client?.let { pica -> runCatching { pica.logout() }; runCatching { pica.close() } }
            client = null
            authenticated = false
        }
        synchronized(imageLock) {
            chapterImages.clear()
            knownImages.clear()
        }
    }

    private fun authenticatedClient(): IPicaClient {
        if (credentials == null || credentials.username.isBlank() || credentials.password.isBlank()) {
            throw loginRequired()
        }
        return synchronized(authLock) {
            val pica = client ?: PicaComic.newApiClient(
                PicaConfiguration.Builder()
                    .domains(PicaComicLineMapping.apiDomains(manifest))
                    .retryTimes(2)
                    .domainProbeIntervalMs(0)
                    .domainProbeTimeoutMs(2_000)
                    .build(),
            ).also { client = it }
            if (!authenticated) signIn(pica)
            pica
        }
    }

    private fun signIn(pica: IPicaClient) {
        val account = credentials
        if (account == null || account.username.isBlank() || account.password.isBlank()) throw loginRequired()
        try {
            pica.login(account.username, account.password)
            authenticated = true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            authenticated = false
            runCatching { pica.logout() }
            throw SourceLoginRequiredException("${manifest.name}: sign-in failed; check the account in source settings and try again")
        }
    }

    private inline fun <T> request(operation: String, crossinline action: (IPicaClient) -> T): T {
        val pica = authenticatedClient()
        try {
            return action(pica)
        } catch (error: CancellationException) {
            throw error
        } catch (error: PicaApiException) {
            if (error.httpStatus != 401) throw sanitizedFailure(operation, error)
            try {
                synchronized(authLock) {
                    if (client === pica) {
                        authenticated = false
                        signIn(pica)
                    }
                }
                return action(pica)
            } catch (retryError: CancellationException) {
                throw retryError
            } catch (retryError: SourceLoginRequiredException) {
                throw retryError
            } catch (retryError: Throwable) {
                throw SourceLoginRequiredException("${manifest.name}: sign-in expired or was rejected; check the account in source settings")
            }
        } catch (error: Throwable) {
            throw sanitizedFailure(operation, error)
        }
    }

    private fun loadImages(titleId: String, chapterId: String): List<PicaImage> {
        val photo = request("chapter pages") { it.getPhoto(checkedId(titleId), checkedId(chapterId)) }
        if (photo.albumId != titleId) throw SourceFetchException("${manifest.name}: chapter does not belong to this title")
        val images = photo.images.orEmpty()
        if (images.isEmpty()) throw SourceFetchException("${manifest.name}: no chapter images were returned")
        rememberImages(titleId, chapterId, images)
        return images
    }

    private fun rememberImages(titleId: String, chapterId: String, images: List<PicaImage>) {
        synchronized(imageLock) {
            chapterImages[imageKey(titleId, chapterId)] = images.toList()
            images.forEach(::rememberImageLocked)
        }
    }

    private fun rememberedImages(titleId: String, chapterId: String): List<PicaImage>? =
        synchronized(imageLock) { chapterImages[imageKey(titleId, chapterId)] }

    private fun rememberCovers(albums: List<PicaAlbum>) = albums.forEach { rememberCover(it.thumb) }

    private fun rememberCover(image: PicaImage?) {
        if (image == null) return
        synchronized(imageLock) { rememberImageLocked(image) }
    }

    private fun rememberImageLocked(image: PicaImage) {
        val url = safeImageUrl(image) ?: return
        knownImages[url] = image
        while (knownImages.size > MAX_CACHED_IMAGES) knownImages.remove(knownImages.keys.first())
    }

    private fun readerImageUrl(image: PicaImage?): String? = safeImageUrl(image)
        ?.let { NativeSourceImageUrls.remote(manifest.id, it) }

    private fun safeImageUrl(image: PicaImage?): String? = try {
        image?.getImageUrl()?.takeIf { it.startsWith("https://", ignoreCase = true) }
    } catch (_: Exception) {
        null
    }

    private fun summary(album: PicaAlbum) = TitleSummary(
        id = album.id,
        title = album.title.orEmpty().ifBlank { album.id },
        coverUrl = readerImageUrl(album.thumb),
        subtitle = splitNames(album.author).joinToString("、").ifBlank { null },
        latestChapter = album.epsCount.takeIf { it > 0 }?.let { "$it 话" },
        typeLabel = album.categories.orEmpty().filter(String::isNotBlank).distinct().joinToString("、").ifBlank { null },
    )

    private fun splitNames(value: String?): List<String> = value.orEmpty()
        .split(',', '，', '/', '、')
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()

    private fun checkedId(value: String): String = value.trim().substringAfterLast('/').substringBefore('?')
        .takeIf { ID.matches(it) }
        ?: throw SourceFetchException("${manifest.name}: invalid title or chapter id")

    private fun requirePage(page: Int) {
        if (page < 1) throw SourceFetchException("${manifest.name}: page number must be positive")
    }

    private fun loginRequired() = SourceLoginRequiredException(
        appString(R.string.error_source_login_required, manifest.name),
    )

    private fun sanitizedFailure(operation: String, error: Throwable): SourceFetchException {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        val reason = (error as? PicaApiException)?.reason?.name ?: error.javaClass.simpleName
        val status = (error as? PicaApiException)?.httpStatus?.let { " HTTP $it" }.orEmpty()
        return SourceFetchException("${manifest.name}: $operation failed ($reason$status)")
    }

    private fun imageKey(titleId: String, chapterId: String) = "$titleId\u0000$chapterId"

    private companion object {
        const val MAX_CACHED_CHAPTERS = 48
        const val MAX_CACHED_IMAGES = 512
        val ID = Regex("[A-Za-z0-9_-]{1,80}")
    }
}

internal object PicaComicLineMapping {
    fun apiDomains(manifest: SourceManifest): List<String> {
        val domains = manifest.configString("lineHosts").orEmpty().split(',')
            .map(String::trim)
            .map(String::lowercase)
            .filter { it.matches(HOST) }
            .distinct()
        val selected = manifest.configString("lineHost")?.lowercase()?.takeIf { it in domains }
        return if (selected == null) domains else listOf(selected) + domains.filterNot { it == selected }
    }

    private val HOST = Regex("[a-z0-9](?:[a-z0-9.-]{1,251}[a-z0-9])?")
}

internal sealed class PicaBrowseOperation {
    data class Leaderboard(val timeOption: TimeOption) : PicaBrowseOperation()
    object RandomAlbums : PicaBrowseOperation()
}

/** Maps section-chip filters to the pageless browse operations in PicaComic-Api-Java. */
internal object PicaComicBrowseMapping {
    const val FILTER_ID = "pica-browse-section"
    const val LEADERBOARD_DAY1_ID = "leaderboard-day1"
    const val LEADERBOARD_DAY7_ID = "leaderboard-day7"
    const val LEADERBOARD_DAY30_ID = "leaderboard-day30"
    const val RANDOM_ALBUMS_ID = "random-albums"

    private data class Definition(
        val id: String,
        val titleRes: Int,
        val operation: PicaBrowseOperation,
    )

    private val definitions = listOf(
        Definition(LEADERBOARD_DAY1_ID, R.string.source_ranking_day, PicaBrowseOperation.Leaderboard(TimeOption.DAY1)),
        Definition(LEADERBOARD_DAY7_ID, R.string.source_ranking_week, PicaBrowseOperation.Leaderboard(TimeOption.DAY7)),
        Definition(LEADERBOARD_DAY30_ID, R.string.source_ranking_month, PicaBrowseOperation.Leaderboard(TimeOption.DAY30)),
        Definition(RANDOM_ALBUMS_ID, R.string.source_section_recommendations, PicaBrowseOperation.RandomAlbums),
    )

    fun sections(): List<BrowseSection> = definitions.map { definition ->
        BrowseSection(
            id = definition.id,
            name = when (definition.operation) {
                is PicaBrowseOperation.Leaderboard ->
                    "${appString(R.string.source_section_ranking)} · ${appString(definition.titleRes)}"
                PicaBrowseOperation.RandomAlbums -> appString(definition.titleRes)
            },
            filters = FilterList(listOf(SourceFilter.Text(FILTER_ID, "", definition.id))),
        )
    }

    fun operationFor(sectionId: String): PicaBrowseOperation? =
        definitions.firstOrNull { it.id == sectionId }?.operation

    fun operationFor(filters: FilterList): PicaBrowseOperation? =
        filters.text(FILTER_ID)?.let(::operationFor)
}

internal object PicaComicMapping {
    /** Pica's leaderboard/random methods do not accept a page; never advertise an unrequestable next page. */
    fun <T> singlePage(requestedPage: Int, result: PicaContentPage, items: List<T>): PagedResult<T> =
        if (requestedPage > 1) {
            PagedResult(items = emptyList(), page = requestedPage, hasNext = false)
        } else {
            PagedResult(items = items, page = result.page, hasNext = false)
        }

    fun chapters(engine: String, albumId: String, photos: List<PicaPhoto>): List<Chapter> =
        photos.sortedBy(PicaPhoto::getOrder).map { photo ->
            Chapter(
                id = photo.id,
                title = photo.title.orEmpty().ifBlank { "第${photo.order}话" },
                url = NativeSourceImageUrls.chapter(engine, albumId, photo.id),
                number = photo.order.takeIf { it > 0 }?.toString(),
                dateLabel = photo.updatedAt?.take(10)?.takeIf(String::isNotBlank),
            )
        }

    fun pages(sourceId: String, albumId: String, chapterId: String, images: List<PicaImage>): List<ComicPage> =
        images.mapIndexed { index, _ ->
            ComicPage(index, NativeSourceImageUrls.page(sourceId, albumId, chapterId, index))
        }
}
