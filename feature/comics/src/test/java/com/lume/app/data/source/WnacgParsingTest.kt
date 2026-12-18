package com.lume.app.data.source

import com.lume.app.data.network.AppHttp
import com.lume.app.domain.SourceManifest
import okhttp3.CookieJar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

class WnacgParsingTest {
    @Test
    fun popularAndLatestUseDistinctCatalogueRoutes() {
        assertEquals(
            "https://wnacg.com/albums-favorite_ranking-page-2-type-week.html",
            WnacgParsing.listingUrl("https://wnacg.com/", page = 2, popular = true),
        )
        assertEquals(
            "https://wnacg.com/albums-index-page-2.html",
            WnacgParsing.listingUrl("https://wnacg.com", page = 2, popular = false),
        )
    }

    @Test
    fun mobileGalleryIdsUseTheConfiguredDetailRouteAndHost() {
        assertEquals(
            "https://www.wnacg.com/photos-index-aid-24680.html",
            WnacgParsing.detailUrl("https://www.wnacg.com", "24680").toString(),
        )
        assertNull(WnacgParsing.detailUrl("https://www.wnacg.com", "https://elsewhere.example/24680"))
        assertTrue(WnacgParsing.sameSiteOrigin("https://www.wnacg.com/a", "https://www.wnacg.com/b"))
        assertTrue(WnacgParsing.sameSiteOrigin("https://www.wnacg.com/a", "https://wnacg.com/b"))
        assertTrue(!WnacgParsing.sameSiteOrigin("https://www.wnacg.com/a", "https://elsewhere.example/b"))
    }

    @Test
    fun blankSearchRoutesExposeKnownRankingAndCategoryFeeds() {
        val manifest = SourceManifest(
            id = "wnacg-test",
            name = "WNACG test",
            engine = "wnacg",
            baseUrl = "https://www.wnacg.com",
            engineConfig = JsonObject(emptyMap()),
        )
        val sections = WnacgEngine(manifest, AppHttp(CookieJar.NO_COOKIES)).browseSections()

        assertEquals(9, sections.size)
        assertEquals("day", sections.first { it.id == "ranking-day" }.filters.selected("ranking"))
        assertEquals("3", sections.first { it.id == "category-3" }.filters.selected("category"))
        assertEquals(
            "https://www.wnacg.com/albums-index-page-2-cate-3.html",
            WnacgParsing.catalogueUrl("https://www.wnacg.com", 2, category = "3").toString(),
        )
    }

    @Test
    fun gallerySearchParsesIdsTitlesCoversAndNextPage() {
        val result = WnacgParsing.listing(fixture("list.html"), "https://wnacg.com/search/index.php?p=1", 1)

        assertEquals(listOf("12345", "67890"), result.items.map { it.id })
        assertEquals(listOf("测试画廊", "第二本"), result.items.map { it.title })
        assertEquals("https://img.example.test/covers/12345.jpg", result.items[0].coverUrl)
        assertEquals("https://wnacg.com/covers/67890.jpg", result.items[1].coverUrl)
        assertTrue(result.hasNext)
    }

    @Test
    fun currentMobileCatalogueMarkupParsesResultsAndNextPage() {
        val result = WnacgParsing.listing(
            fixture("list-mobile.html"),
            "https://www.wnacg.com/albums-favorite_ranking-page-1-type-week.html",
            1,
        )

        assertEquals(listOf("24680", "13579"), result.items.map { it.id })
        assertEquals(listOf("移动端测试画廊", "第二本"), result.items.map { it.title })
        assertEquals("https://img.example.test/covers/24680.webp", result.items[0].coverUrl)
        assertEquals(
            "https://www.wnacg.com/photos-index-aid-24680.html",
            WnacgParsing.detailUrl("https://www.wnacg.com", result.items[0].id).toString(),
        )
        assertEquals("https://img.example.test/covers/13579.jpg", result.items[1].coverUrl)
        assertTrue(result.hasNext)
    }

    @Test
    fun currentLatestAndSearchMobileMarkupParsesResultsAndNextPage() {
        val result = WnacgParsing.listing(
            fixture("list-mobile-catalog.html"),
            "https://www.wnacg.com/albums-index-page-1.html",
            1,
        )

        assertEquals(listOf("24680", "13579"), result.items.map { it.id })
        assertEquals(listOf("最新合集", "最新单篇"), result.items.map { it.title })
        assertEquals("https://img.example.test/covers/24680.webp", result.items[0].coverUrl)
        assertEquals("https://img.example.test/covers/13579.jpg", result.items[1].coverUrl)
        assertTrue(result.hasNext)
    }

    @Test
    fun galleryDetailMapsOneTitleAndItsTextMetadata() {
        val detail = WnacgParsing.details(fixture("details.html"), "12345", "https://wnacg.com")

        assertEquals("测试画廊", detail.title)
        assertEquals("https://img.example.test/covers/12345.jpg", detail.coverUrl)
        assertTrue(detail.description.orEmpty().contains("作者甲绘制的简介。"))
        assertEquals("分类：同人", detail.typeLabel)
        assertEquals(listOf("原创", "短篇"), detail.genres)
        assertEquals(listOf("作者甲"), detail.authors)
    }

    @Test
    fun galleryUsesOneSyntheticChapterAndPreservesImageOrder() = runBlocking {
        val manifest = SourceManifest(
            id = "wnacg-test",
            name = "WNACG test",
            engine = "wnacg",
            baseUrl = "https://wnacg.com",
            engineConfig = JsonObject(emptyMap()),
        )
        val chapters = WnacgEngine(manifest, AppHttp(CookieJar.NO_COOKIES)).getChapters("12345")
        val pages = WnacgParsing.pages(fixture("gallery.html"), "https://wnacg.com/photos-gallery-aid-12345.html")

        assertEquals(1, chapters.size)
        assertEquals("gallery/12345", chapters.single().id)
        assertEquals("全本", chapters.single().title)
        assertEquals("/photos-gallery-aid-12345.html", chapters.single().url)
        assertEquals(
            listOf(
                "https://img.example.test/gallery/12345/0001.jpg",
                "https://cdn.example.test/gallery/12345/0002.webp",
            ),
            pages.map { it.imageUrl },
        )
        assertEquals(listOf(0, 1), pages.map { it.index })
    }

    @Test
    fun galleryDropsTheSiteBookmarkPromotionAfterRealPages() {
        val html = """
            <script>
              var fast_img_host = "";
              var imglist = [
                {url: fast_img_host + "//img5.qy0.ru/data/2776/43/001.jpg?verify=sample", caption: "[001]"},
                {url: fast_img_host + "/themes/weitu/images/bg/shoucang.jpg", caption: "收藏"}
              ];
            </script>
        """.trimIndent()
        val pages = WnacgParsing.pages(html, "https://wnacg.com/photos-gallery-aid-277643.html")

        assertEquals(1, pages.size)
        assertEquals("https://img5.qy0.ru/data/2776/43/001.jpg?verify=sample", pages.single().imageUrl)
        assertEquals(0, pages.single().index)
    }

    @Test
    fun galleryCanReadEscapedDocumentWritelnPayloadWithoutExecutingIt() {
        val pages = WnacgParsing.pages(fixture("gallery-escaped.html"), "https://wnacg.com/photos-gallery-aid-12345.html")

        assertEquals(1, pages.size)
        assertEquals("https://img.example.test/gallery/12345/0001.jpg", pages.single().imageUrl)
    }

    @Test
    fun parserRejectsActiveUrlsCredentialUrlsAndForeignGalleryLinks() {
        val listing = WnacgParsing.listing(
            fixture("unsafe-urls.html"),
            "https://wnacg.com/search/index.php?p=1",
            1,
        )
        val pages = WnacgParsing.pages(
            fixture("unsafe-urls.html"),
            "https://wnacg.com/photos-gallery-aid-12345.html",
        )

        assertEquals(listOf("12345"), listing.items.map { it.id })
        assertNull(listing.items.single().coverUrl)
        assertEquals(
            listOf(
                "https://img.example.test/gallery/12345/0001.jpg",
                "https://cdn.example.test/gallery/12345/0002.webp",
            ),
            pages.map { it.imageUrl },
        )
    }

    @Test
    fun galleryIdAcceptsIndexGalleryAndSyntheticReaderUrls() {
        assertEquals("12345", WnacgParsing.galleryId("https://wnacg.com/photos-index-aid-12345.html"))
        assertEquals("12345", WnacgParsing.galleryId("/photos-gallery-aid-12345.html"))
        assertEquals("12345", WnacgParsing.galleryId("gallery/12345"))
        assertEquals(null, WnacgParsing.galleryId("/albums.html"))
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/wnacg/$name")!!.readText()
}
