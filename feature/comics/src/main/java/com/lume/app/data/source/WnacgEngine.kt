package com.lume.app.data.source

import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.data.network.AppHttp
import com.lume.app.domain.BrowseSection
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.HomeFeed
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceLinks
import com.lume.app.domain.SourceFilter
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import com.lume.app.domain.choose
import com.lume.app.util.urlEncode
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI

/** WNACG galleries are mapped to one synthetic chapter whose pages are the gallery's images. */
class WnacgEngine(
    override val manifest: SourceManifest,
    private val http: AppHttp,
) : ComicSource {
    private val base get() = manifest.baseUrl.trimEnd('/')

    init {
        // The page/gallery flow is intentionally sequential and gentle.
        val host = runCatching { URI(base).host }.getOrNull()
        if (host != null) http.setRateLimit(host, REQUESTS_PER_SECOND)
    }

    override suspend fun getHome(): HomeFeed {
        val popular = getPopular(1)
        val latest = getLatest(1)
        return HomeFeed(spotlight = popular.items.take(12), latest = latest.items)
    }

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> = listPage(page, popular = true)
    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> = listPage(page)

    override suspend fun search(query: String, page: Int, filters: FilterList): PagedResult<TitleSummary> =
        listPage(page, query.trim(), filters = filters)

    override fun getFilters(): FilterList = FilterList(
        listOf(
            SourceFilter.Select(
                id = "sort",
                name = appString(R.string.filter_sort),
                options = listOf("create_time_DESC", "heat_day_DESC", "heat_week_DESC", "heat_month_DESC", "heat_year_DESC"),
                labels = listOf(
                    appString(R.string.filter_sort_latest),
                    "${appString(R.string.filter_sort_popular)} · day",
                    "${appString(R.string.filter_sort_popular)} · week",
                    "${appString(R.string.filter_sort_popular)} · month",
                    "${appString(R.string.filter_sort_popular)} · year",
                ),
            ),
            SourceFilter.Select(
                id = "ranking",
                name = appString(R.string.section_trending),
                options = listOf("", "week", "day", "month", "year"),
                labels = listOf(appString(R.string.category_all), "本周", "今日", "本月", "今年"),
            ),
            SourceFilter.Select(
                id = "category",
                name = appString(R.string.filter_genres),
                options = listOf("", "5", "1", "12", "16", "2", "3", "6", "9", "13", "17", "7", "10", "14", "18", "22", "23", "24", "37", "0"),
                labels = listOf(
                    appString(R.string.category_all), "同人志", "同人志 · 汉化", "同人志 · 日语", "同人志 · English",
                    "CG书籍", "写真与Cosplay", "单行本", "单行本 · 汉化", "单行本 · 日语", "单行本 · English",
                    "杂志与短篇", "杂志与短篇 · 汉语", "杂志与短篇 · 日语", "杂志与短篇 · English",
                    "3D与漫画", "3D与漫画 · 汉语", "3D与漫画 · 其他", "AI图集", "未分类相册",
                ),
            ),
        ),
    )

    override fun browseSections(): List<BrowseSection> {
        val filters = getFilters()
        val rankings = listOf(
            BrowseSection("ranking-day", "今日排行", filters.choose("ranking", "day")),
            BrowseSection("ranking-month", "本月排行", filters.choose("ranking", "month")),
            BrowseSection("ranking-year", "年度排行", filters.choose("ranking", "year")),
        )
        val categories = listOf(
            "5" to "同人志",
            "3" to "写真与Cosplay",
            "6" to "单行本",
            "7" to "杂志与短篇",
            "22" to "3D与漫画",
            "37" to "AI图集",
        ).map { (id, name) -> BrowseSection("category-$id", name, filters.choose("category", id)) }
        return rankings + categories
    }

    private suspend fun listPage(
        page: Int,
        query: String = "",
        popular: Boolean = false,
        filters: FilterList = getFilters(),
    ): PagedResult<TitleSummary> {
        val safePage = page.coerceAtLeast(1)
        val url = if (query.isNotBlank()) {
            WnacgParsing.searchUrl(base, safePage, query, filters.selected("sort") ?: "create_time_DESC")
        } else {
            WnacgParsing.catalogueUrl(
                base,
                safePage,
                popular = popular,
                category = filters.selected("category"),
                ranking = filters.selected("ranking"),
            ).toString()
        }
        val response = http.get(URI(url), source = manifest, headers = mapOf("Referer" to "$base/"))
        return WnacgParsing.listing(response.body, response.finalUrl, safePage)
    }

    override suspend fun getTitle(id: String): TitleDetails {
        val url = WnacgParsing.detailUrl(base, id)
            ?: throw SourceFetchException("WNACG: invalid gallery id")
        val response = withTimeoutOrNull(DETAIL_REQUEST_TIMEOUT_MS) {
            http.get(
                url,
                source = manifest,
                headers = mapOf("Referer" to "$base/"),
                scopeHeadersToHost = true,
                retryTransient = false,
            )
        } ?: throw SourceFetchException("WNACG: detail request timed out after ${DETAIL_REQUEST_TIMEOUT_MS / 1_000L}s")
        if (!WnacgParsing.sameSiteOrigin(url.toString(), response.finalUrl)) {
            throw SourceFetchException("WNACG: detail request redirected outside the configured origin")
        }
        val aid = WnacgParsing.galleryId(id) ?: throw SourceFetchException("WNACG: invalid gallery id")
        return WnacgParsing.details(response.body, aid, response.finalUrl)
    }

    override suspend fun getChapters(titleId: String): List<Chapter> {
        val aid = galleryId(titleId) ?: throw SourceFetchException("WNACG: invalid gallery id")
        val galleryUrl = "/photos-gallery-aid-$aid.html"
        return listOf(
            Chapter(
                id = "gallery/$aid",
                title = "全本",
                url = galleryUrl,
            ),
        )
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> {
        val aid = galleryId(chapter.url).orElse { galleryId(chapter.id) }
            ?: throw SourceFetchException("WNACG: gallery page is missing its id")
        val galleryUrl = resolveUrl(base, "/photos-gallery-aid-$aid.html")
        val response = http.get(galleryUrl, source = manifest, headers = mapOf("Referer" to "$base/"))
        return WnacgParsing.pages(response.body, response.finalUrl)
            .ifEmpty { throw SourceFetchException("WNACG: no images found in gallery $aid") }
    }

    override fun webUrl(titleId: String): String {
        val aid = galleryId(titleId) ?: titleId.trim('/')
        return resolveUrl(base, "/photos-index-aid-$aid.html").toString()
    }

    override fun titleIdFromUrl(url: String): String? {
        val path = SourceLinks.pathOnHost(url, manifest.baseUrl) ?: return null
        return galleryId(path)
    }

    private fun galleryId(value: String): String? = WnacgParsing.galleryId(value)

    private inline fun <T> T?.orElse(fallback: () -> T?): T? = this ?: fallback()

    private companion object {
        const val REQUESTS_PER_SECOND = 0.5
        const val DETAIL_REQUEST_TIMEOUT_MS = 20_000L
    }
}

/** Pure parsing functions backed by saved pages; no site scripts are evaluated. */
internal object WnacgParsing {
    fun listingUrl(baseUrl: String, page: Int, popular: Boolean): String =
        catalogueUrl(baseUrl, page, popular = popular, category = null, ranking = null).toString()

    fun catalogueUrl(
        baseUrl: String,
        page: Int,
        popular: Boolean = false,
        category: String? = null,
        ranking: String? = null,
    ): URI {
        val safePage = page.coerceAtLeast(1)
        val safeCategory = category?.takeIf { it.matches(Regex("\\d+")) }
        val safeRanking = ranking?.takeIf { it in RANKING_PERIODS }
        val path = when {
            safeCategory != null -> "/albums-index-page-$safePage-cate-$safeCategory.html"
            safeRanking != null -> "/albums-favorite_ranking-page-$safePage-type-$safeRanking.html"
            popular -> "/albums-favorite_ranking-page-$safePage-type-week.html"
            else -> "/albums-index-page-$safePage.html"
        }
        return resolveUrl(baseUrl, path)
    }

    fun searchUrl(baseUrl: String, page: Int, query: String, sort: String): String {
        val safePage = page.coerceAtLeast(1)
        val safeSort = sort.takeIf { it in SEARCH_SORTS } ?: SEARCH_SORTS.first()
        return "${baseUrl.trimEnd('/')}/search/index.php?s=${urlEncode(safeSort)}&q=${urlEncode(query.trim())}&p=$safePage"
    }

    fun detailUrl(baseUrl: String, idOrUrl: String): URI? {
        val aid = galleryId(idOrUrl) ?: return null
        return resolveUrl(baseUrl, "/photos-index-aid-$aid.html")
    }

    fun sameSiteOrigin(expectedUrl: String, actualUrl: String): Boolean {
        val expected = runCatching { URI(expectedUrl) }.getOrNull() ?: return false
        val actual = runCatching { URI(actualUrl) }.getOrNull() ?: return false
        val expectedHost = expected.host?.lowercase() ?: return false
        val actualHost = actual.host?.lowercase() ?: return false
        fun port(uri: URI) = uri.port.takeIf { it >= 0 } ?: if (uri.scheme.equals("https", true)) 443 else 80
        val canonicalWnacgPair = setOf("wnacg.com", "www.wnacg.com")
        val hostsMatch = expectedHost == actualHost || (expectedHost in canonicalWnacgPair && actualHost in canonicalWnacgPair)
        return expected.scheme.equals(actual.scheme, ignoreCase = true) && hostsMatch && port(expected) == port(actual)
    }

    private val aidPattern = Regex("""photos-(?:index|slide|list|gallery)(?:-page-\d+)?-aid-(\d+)(?:-sid-\d+)?(?:-page-\d+)?\.html|(?:^|/)gallery/(\d+)(?:$|/)""", RegexOption.IGNORE_CASE)
    private val imgListMarker = Regex("""(?i)\bvar\s+imglist\s*=""")
    private val fastHostPattern = Regex("""(?is)\bvar\s+fast_img_host\s*=\s*(['"])(.*?)\1""")
    private val urlFieldPattern = Regex("""(?is)(?:\burl\b|["']url["'])\s*:\s*(fast_img_host\s*\+\s*)?(["'])(.*?)\2""")

    fun galleryId(value: String): String? = value.trim().takeIf { it.matches(Regex("\\d+")) }
        ?: aidPattern.find(value)?.let { match ->
            match.groupValues.getOrNull(1)?.takeIf(String::isNotBlank)
                ?: match.groupValues.getOrNull(2)?.takeIf(String::isNotBlank)
        }

    fun listing(html: String, pageUrl: String, page: Int): PagedResult<TitleSummary> {
        val doc = Jsoup.parse(html, pageUrl)
        val seen = linkedSetOf<String>()
        // WNACG uses `.itemBox` cards on the ranking page, but latest/search use
        // `#classify_container > li` with an `.ImgA` cover link and a sibling `.txtA` title.
        val cards = doc.select(
            ".gallary_item, .itemBox, #classify_container > li, li.cate-1, " +
                "div.grid div.gallary_wrap > ul.cc > li, div.gallary_wrap > ul.cc > li",
        )
        val items = cards.mapNotNull { card ->
            val link = card.selectFirst("a[href*='photos-index-aid-']") ?: return@mapNotNull null
            val href = link.attr("abs:href").ifBlank { link.attr("href") }
            val safeHref = safeHttpUrl(pageUrl, href) ?: return@mapNotNull null
            if (SourceLinks.pathOnHost(safeHref, pageUrl) == null) return@mapNotNull null
            val id = galleryId(safeHref) ?: return@mapNotNull null
            if (!seen.add(id)) return@mapNotNull null
            val title = link.attr("title").trim().ifBlank {
                card.selectFirst(".txtA, .title, h2, h3")?.text()?.trim().orEmpty().ifBlank { link.text().trim() }
            }
            if (title.isBlank()) return@mapNotNull null
            val image = card.selectFirst(".pic_box img, .ImgA img, img")?.let(::imageValue)
            TitleSummary(
                id = id,
                title = title,
                coverUrl = image?.let { safeHttpUrl(pageUrl, it) },
                updatedLabel = card.selectFirst(".info_col")?.text()?.trim()?.takeIf(String::isNotBlank),
            )
        }
        val hasNext = doc.selectFirst("span.thispage + a, .paginator a.next, a.next") != null ||
            doc.select("div.f_left.paginator > a").any { it.text().trim().toIntOrNull()?.let { number -> number > page } == true } ||
            doc.selectFirst("a[href*='page-${page + 1}']") != null || items.size >= PAGE_SIZE
        return PagedResult(items, page, hasNext)
    }

    fun details(html: String, aid: String, baseUrl: String): TitleDetails {
        val doc = Jsoup.parse(html, baseUrl)
        val title = doc.selectFirst(".userwrap > h2, .userwrap h2, #bodywrap > h2, #bodywrap h2, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: doc.title().trim()
        if (title.isBlank()) throw SourceFetchException("WNACG: detail title missing for gallery $aid")
        val cover = doc.selectFirst(".asTBcell.uwthumb > img, .uwthumb img, meta[property=og:image]")
            ?.let { element ->
                if (element.tagName() == "meta") element.attr("content") else imageValue(element)
            }
            ?.let { safeHttpUrl(baseUrl, it) }
        val description = doc.selectFirst(".asTBcell.uwconn > p, .uwconn p")?.html()?.let(::htmlToText)
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.takeIf(String::isNotBlank)
        val labels = doc.select(".asTBcell.uwconn > label").map { it.text().trim() }.filter(String::isNotBlank)
        val genres = doc.select(".tagshow").map { it.text().trim() }.filter(String::isNotBlank).distinct()
        val authors = doc.select(".uwuinfo a, .uwconn a[href*='author']").map { it.text().trim() }
            .filter(String::isNotBlank).distinct()
        return TitleDetails(
            id = aid,
            title = title,
            coverUrl = cover,
            description = description,
            typeLabel = labels.firstOrNull(),
            authors = authors,
            genres = genres,
        )
    }

    fun pages(html: String, galleryUrl: String): List<ComicPage> {
        val source = decodeNestedMarkup(html)
        val marker = imgListMarker.find(source)
        val imageList = marker?.let { match ->
            val open = source.indexOf('[', match.range.last + 1)
            if (open < 0) null else balancedArray(source, open)
        }
        val fastHost = fastHostPattern.find(source)?.groupValues?.getOrNull(2)?.let(::decodeJsValue).orEmpty()
        val fromScript = imageList?.let { array ->
            urlFieldPattern.findAll(array).mapNotNull { match ->
                val relative = decodeJsValue(match.groupValues[3]).trim()
                if (relative.isBlank() || isPromotionalImagePath(relative)) null else {
                    val resolved = if (match.groupValues[1].isNotBlank() && fastHost.isNotBlank()) {
                        combineImageHost(galleryUrl, fastHost, relative)
                    } else relative
                    safeHttpUrl(galleryUrl, resolved)
                }
            }.toList()
        }.orEmpty()
        val urls = if (fromScript.isNotEmpty()) fromScript else {
            val doc = Jsoup.parse(html, galleryUrl)
            doc.select("#imgarea img[src], #imgarea img[data-src], #imgarea img[data-original], #pic[src], #pic[data-src], .gallery-content img[src], .gallery-content img[data-src], .gallery-content img[data-original]")
                .mapNotNull { imageValue(it)?.let { raw -> safeHttpUrl(galleryUrl, raw) } }
        }
        return urls.distinct()
            .filterNot(::isPromotionalImage)
            .mapIndexed { index, url -> ComicPage(index, url) }
    }

    private fun isPromotionalImage(url: String): Boolean {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return isPromotionalImagePath(path)
    }

    private fun isPromotionalImagePath(value: String): Boolean =
        value.trim().substringBefore('?').substringBefore('#').replace('\\', '/')
            .equals(PROMOTIONAL_IMAGE_PATH, ignoreCase = true)

    private fun balancedArray(source: String, start: Int): String? {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (index in start until source.length) {
            val char = source[index]
            if (quote != null) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == quote) quote = null
            } else when (char) {
                '\'', '"' -> quote = char
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
        }
        return null
    }

    private fun decodeNestedMarkup(input: String): String {
        var value = input
        repeat(2) {
            value = value.replace("\\\"", "\"")
                .replace("\\'", "'")
                .replace("\\/", "/")
                .replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", "\t")
                .replace("\\\\", "\\")
        }
        return value
    }

    private fun decodeJsValue(value: String): String = value
        .replace("\\/", "/")
        .replace("\\\"", "\"")
        .replace("\\'", "'")
        .replace("\\\\", "\\")
        .trim()

    private fun combineImageHost(pageUrl: String, host: String, path: String): String {
        if (path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true) || path.startsWith("//")) {
            return path
        }
        val resolvedHost = safeHttpUrl(pageUrl, host)?.trimEnd('/') ?: return ""
        return if (path.startsWith('/')) resolvedHost + path else "$resolvedHost/$path"
    }

    private fun safeHttpUrl(baseUrl: String, value: String): String? {
        val candidate = value.trim()
        if (candidate.isEmpty() || candidate.length > MAX_URL_LENGTH || candidate.any { Character.isISOControl(it) }) return null
        val uri = runCatching { resolveUrl(baseUrl, candidate).normalize() }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        return uri.toASCIIString()
    }

    private fun imageValue(element: Element): String? = listOf("data-src", "src", "data-original")
        .firstNotNullOfOrNull { key -> element.attr(key).trim().takeIf { it.isNotBlank() && !it.startsWith("data:image") } }

    private const val PAGE_SIZE = 20
    private const val MAX_URL_LENGTH = 8_192
    private const val PROMOTIONAL_IMAGE_PATH = "/themes/weitu/images/bg/shoucang.jpg"
    private val RANKING_PERIODS = setOf("week", "day", "month", "year")
    private val SEARCH_SORTS = setOf("create_time_DESC", "heat_day_DESC", "heat_week_DESC", "heat_month_DESC", "heat_year_DESC")
}
