package com.lume.app.data.source

import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.data.network.AppHttp
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.FilterList
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.SourceSetting
import com.lume.app.domain.SourceFilter
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI

/** Baozi comic adapter. MangaDock's current app extension is an HTML parser, not a JSON API client. */
class BaoziEngine(
    override val manifest: SourceManifest,
    private val http: AppHttp,
) : ComicSource {
    private val base get() = manifest.baseUrl.trimEnd('/')

    override fun settings(): List<SourceSetting> = listOf(
        SourceSetting.Text("baseUrl", appString(R.string.generic_setting_base_url), manifest.baseUrl),
    )

    override fun getFilters(): FilterList = FilterList(
        listOf(
            SourceFilter.Select("region", appString(R.string.baozi_region), listOf("all", "cn", "jp", "kr", "en"), labels = listOf("全部", "国漫", "日本", "韩国", "欧美")),
            SourceFilter.Select("state", appString(R.string.filter_status), listOf("all", "serial", "pub"), labels = listOf("全部", "连载中", "已完结")),
            SourceFilter.Select("type", appString(R.string.filter_genres), listOf("all", "rexie", "lianai", "xuanhuan", "dushi", "mouxian", "chuanyue", "wuxia", "kehuan"), labels = listOf("全部", "热血", "恋爱", "玄幻", "都市", "冒险", "穿越", "武侠", "科幻")),
        ),
    )

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> = listPage("", page, getFilters(), latest = false)
    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> = listPage("", page, getFilters(), latest = true)
    override suspend fun search(query: String, page: Int, filters: FilterList): PagedResult<TitleSummary> = listPage(query.trim(), page, filters)

    private suspend fun listPage(query: String, page: Int, filters: FilterList, latest: Boolean = false): PagedResult<TitleSummary> {
        val path = when {
            query.isNotBlank() -> "/search?q=${java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")}" + filterQuery(filters, page)
            latest -> "/list/new?page=$page" + filterQuery(filters, page = null)
            else -> "/classify?page=$page" + filterQuery(filters, page = null)
        }
        val response = http.get(resolveUrl(base, path), source = manifest)
        val items = BaoziParsing.list(Jsoup.parse(response.body, response.finalUrl), base)
        if (items.isEmpty()) throw SourceFetchException("${manifest.name}: no comics found (HTTP ${response.code}); try another mirror in source settings")
        return PagedResult(items, page, hasNext = items.size >= BaoziParsing.PAGE_SIZE)
    }

    private fun filterQuery(filters: FilterList, page: Int?): String = buildList {
        filters.selected("region")?.takeIf { it != "all" }?.let { add("region=$it") }
        filters.selected("state")?.takeIf { it != "all" }?.let { add("state=$it") }
        filters.selected("type")?.takeIf { it != "all" }?.let { add("type=$it") }
        page?.let { add("page=$it") }
    }.joinToString("&").let { if (it.isBlank()) "" else "&$it" }

    override suspend fun getTitle(id: String): TitleDetails {
        val path = normalizeTitleId(id)
        val response = http.get(resolveUrl(base, path), source = manifest)
        return BaoziParsing.details(Jsoup.parse(response.body, response.finalUrl), path, base)
            ?: throw SourceFetchException("${manifest.name}: title not found on detail page (HTTP ${response.code})")
    }

    override suspend fun getChapters(titleId: String): List<Chapter> {
        val path = normalizeTitleId(titleId)
        val response = http.get(resolveUrl(base, path), source = manifest)
        return BaoziParsing.chapters(Jsoup.parse(response.body, response.finalUrl), path, response.finalUrl)
            .ifEmpty { throw SourceFetchException("${manifest.name}: chapter list missing on ${response.finalUrl}") }
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> {
        val url = resolveUrl(base, chapter.url.ifBlank { chapter.id }).toString()
        val response = http.get(URI(url), source = manifest)
        return BaoziParsing.pages(Jsoup.parse(response.body, response.finalUrl), base)
            .ifEmpty { throw SourceFetchException("${manifest.name}: no chapter images returned (HTTP ${response.code})") }
    }

    override fun webUrl(titleId: String): String = resolveUrl(base, normalizeTitleId(titleId)).toString()

    private fun normalizeTitleId(id: String): String = when {
        id.startsWith("http://") || id.startsWith("https://") -> URI(id).rawPath.orEmpty()
        id.startsWith("/") -> id
        else -> "/comic/$id"
    }
}

/** Pure parsers are kept separate so saved HTML fixtures cover the same path as live requests. */
internal object BaoziParsing {
    const val PAGE_SIZE = 24

    fun list(doc: Document, base: String): List<TitleSummary> {
        val seen = linkedSetOf<String>()
        return doc.select("a[href^='/comic/']").mapNotNull { anchor ->
            val href = anchor.attr("href").substringBefore('?').trim()
            // Some Baozi pages include an AMP-Mustache card template before the populated list.
            // Its {{comic_id}} href and {{name}} title are client-side placeholders, not a comic.
            if (isUnresolvedTemplate(href) || href.startsWith("/comic/chapter/") || !seen.add(href)) return@mapNotNull null
            val title = anchor.attr("title").ifBlank { anchor.selectFirst("h3, h4, .comics-card__title")?.text().orEmpty() }
                .ifBlank { anchor.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            val cover = firstImageUrl(anchor, base)
            TitleSummary(
                id = href,
                title = title,
                coverUrl = cover,
                latestChapter = anchor.selectFirst(".comics-card__chapter, .comics-card__badge")?.text()?.trim(),
            )
        }
    }

    fun details(doc: Document, id: String, base: String): TitleDetails? {
        val title = doc.selectFirst("h1.comics-detail__title, .comics-detail__title, h1")?.text()?.trim()
            ?: meta(doc, "og:novel:book_name") ?: return null
        val cover = meta(doc, "og:image")?.let { normalizeImageUrl(it, base) }
            ?: doc.selectFirst(".comics-detail__poster, .comics-detail__cover")?.let { firstImageUrl(it, base) }
        val description = doc.selectFirst(".comics-detail__desc")?.text()?.trim() ?: meta(doc, "description")
        val author = doc.selectFirst(".comics-detail__author")?.text()?.trim().orEmpty()
        val genres = doc.select(".comics-detail .tag-list .tag, .comics-detail .tag-list span")
            .map { it.text().trim() }.filter(String::isNotBlank).distinct()
        return TitleDetails(
            id = id,
            title = title,
            coverUrl = cover,
            description = description,
            authors = author.split(',', '，').map { it.trim() }.filter(String::isNotBlank),
            genres = genres,
        )
    }

    fun chapters(doc: Document, titleUrl: String, pageUrl: String): List<Chapter> {
        val slug = titleUrl.trimEnd('/').substringAfterLast('/')
        return doc.select("a.comics-chapters__item[href], a[href*='comic_id='][href*='chapter_slot=']")
            .mapNotNull { anchor ->
                val href = anchor.attr("href")
                val query = URI(resolveUrl(pageUrl, href).toString()).rawQuery.orEmpty()
                    .split('&').mapNotNull { part ->
                        val pair = part.split('=', limit = 2)
                        if (pair.size == 2) pair[0] to java.net.URLDecoder.decode(pair[1], "UTF-8") else null
                    }.toMap()
                val comic = query["comic_id"] ?: slug
                val section = query["section_slot"] ?: return@mapNotNull null
                val slot = query["chapter_slot"] ?: return@mapNotNull null
                val name = anchor.text().trim().ifBlank { "第${slot.toIntOrNull()?.plus(1) ?: slot}话" }
                val chapterUrl = "/comic/chapter/$comic/${section}_$slot.html"
                Chapter(
                    id = chapterUrl,
                    title = name,
                    url = chapterUrl,
                    number = Regex("\\d+(?:\\.\\d+)?").find(name)?.value,
                )
            }.distinctBy(Chapter::id)
            .sortedByDescending { it.number?.toDoubleOrNull() ?: -1.0 }
    }

    fun pages(doc: Document, base: String): List<ComicPage> =
        doc.select("img.comic-contain__item, amp-img.comic-contain__item, .comic-contain img, img[src*='/scomic/'], img[data-src*='/scomic/']")
            .mapNotNull { imageUrl(it, base) }
            .distinct()
            .mapIndexed(::ComicPage)

    private fun firstImageUrl(root: Element, base: String): String? {
        val candidates = buildList {
            if (root.tagName() == "amp-img" || root.tagName() == "img") add(root)
            addAll(root.select("amp-img[src], amp-img[data-src], img[data-src], img[src], img[srcset]"))
        }
        return candidates.firstNotNullOfOrNull { imageUrl(it, base) }
    }

    private fun imageUrl(element: Element, base: String): String? {
        val raw = listOf("data-src", "src", "srcset").firstNotNullOfOrNull { key ->
            element.attr(key).substringBefore(',').substringBefore(' ').trim().takeIf(String::isNotBlank)
        } ?: return null
        return normalizeImageUrl(raw, base)
    }

    private fun normalizeImageUrl(raw: String, base: String): String? {
        if (isUnresolvedTemplate(raw) || raw.contains("default_cover") || raw.contains("apple-icon")) return null
        val resolved = resolveUrl(base, raw)
        // The live reader pages advertise the same /scomic path on a blocked bzcdn host. The
        // source's static image mirror serves that path directly; both hosts share the same keys.
        val uri = URI(resolved.toString())
        return if (uri.host.endsWith(".bzcdn.net", ignoreCase = true)) {
            URI(uri.scheme, uri.userInfo, "static-tw.baozimh.com", uri.port, uri.path, uri.query, uri.fragment).toString()
        } else resolved.toString()
    }

    private fun isUnresolvedTemplate(value: String): Boolean = "{{" in value || "}}" in value

    private fun meta(doc: Document, key: String): String? =
        doc.selectFirst("meta[property='$key'], meta[name='$key']")?.attr("content")?.takeIf(String::isNotBlank)
}
