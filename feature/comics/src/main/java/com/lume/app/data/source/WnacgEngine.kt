package com.lume.app.data.source

import com.lume.app.data.network.AppHttp
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.HomeFeed
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceLinks
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import com.lume.app.util.urlEncode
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
        listPage(page, query.trim())

    private suspend fun listPage(page: Int, query: String = "", popular: Boolean = false): PagedResult<TitleSummary> {
        val safePage = page.coerceAtLeast(1)
        val url = when {
            query.isNotBlank() -> "$base/search/index.php?q=${urlEncode(query)}&syn=yes&f=_all&s=create_time_DESC&p=$safePage"
            else -> WnacgParsing.listingUrl(base, safePage, popular)
        }
        val referer = "$base/"
        val response = http.get(URI(url), source = manifest, headers = mapOf("Referer" to referer))
        return WnacgParsing.listing(response.body, response.finalUrl, safePage)
    }

    override suspend fun getTitle(id: String): TitleDetails {
        val aid = galleryId(id) ?: throw SourceFetchException("WNACG: invalid gallery id")
        val url = resolveUrl(base, "/photos-index-aid-$aid.html")
        val response = http.get(url, source = manifest, headers = mapOf("Referer" to "$base/"))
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
    }
}

/** Pure parsing functions backed by saved pages; no site scripts are evaluated. */
internal object WnacgParsing {
    fun listingUrl(baseUrl: String, page: Int, popular: Boolean): String {
        val safePage = page.coerceAtLeast(1)
        val suffix = if (popular) "albums-favorite_ranking-page-$safePage-type-week.html" else "albums-index-page-$safePage.html"
        return "${baseUrl.trimEnd('/')}/$suffix"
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
}
