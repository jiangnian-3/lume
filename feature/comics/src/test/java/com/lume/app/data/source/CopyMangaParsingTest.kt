package com.lume.app.data.source

import com.lume.app.data.network.AppHttp
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.TitleSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.CookieJar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CopyMangaParsingTest {
    @Test
    fun catalogueSectionsMapToThePublicRecommendationAndCompletedRoutes() {
        val sections = engine().browseSections()
        assertEquals(10, sections.size)
        assertEquals("recommendations", sections.first().id)
        assertEquals(
            CopyMangaParsing.CatalogueRoute("/api/v3/recs", listOf("pos" to "3200102")),
            CopyMangaParsing.catalogueRoute(sections.first { it.id == "recommendations" }.filters),
        )
        assertEquals(
            CopyMangaParsing.CatalogueRoute(
                "/api/v3/comics",
                listOf("ordering" to "-popular", "top" to "finish"),
            ),
            CopyMangaParsing.catalogueRoute(sections.first { it.id == "completed" }.filters),
        )
        assertEquals(
            CopyMangaParsing.CatalogueRoute(
                "/api/v3/ranks",
                listOf("_update" to "true", "type" to "1", "audience_type" to "male", "date_type" to "day"),
            ),
            CopyMangaParsing.catalogueRoute(sections.first { it.id == "ranking-male-day" }.filters),
        )
    }

    @Test
    fun recommendationRowsMayWrapTheirComicAndStillUseTheNormalCoverParser() {
        val results = Json.parseToJsonElement(
            """{"list":[{"comic":{"path_word":"recommended-one","name":"推荐作品","cover":"https://images.example.test/recommended.webp"}}],"total":"1"}""",
        )
        val page = CopyMangaParsing.listing(results, page = 1, limit = 20, baseUrl = "https://www.mangacopy.com")

        assertEquals(listOf("recommended-one"), page.items.map(TitleSummary::id))
        assertEquals("https://images.example.test/recommended.webp", page.items.single().coverUrl)
        assertEquals(false, page.hasNext)
    }

    @Test
    fun largePageOffsetsDoNotOverflowInt() {
        assertEquals(42_949_672_920L, CopyMangaParsing.offsetForPage(Int.MAX_VALUE, 20))
    }

    @Test
    fun searchUsesPathWordAndReportsOffsetPagination() {
        val results = CopyMangaParsing.results(fixture("search.json"), "/api/v3/search/comic")
        val page = CopyMangaParsing.listing(results, page = 1, limit = 20, baseUrl = "https://www.mangacopy.com")

        assertEquals(listOf("haizeiwang", "haizeiwang-waichuan"), page.items.map(TitleSummary::id))
        assertEquals("海贼王", page.items.first().title)
        assertEquals("https://images.example.test/haizeiwang-waichuan/cover.webp", page.items[1].coverUrl)
        assertTrue(page.hasNext)
    }

    @Test
    fun detailReadsComicMetadataAndGroupPathWords() {
        val results = CopyMangaParsing.results(fixture("details.json"), "/api/v3/comic2/haizeiwang")
        val detail = CopyMangaParsing.details(results, "haizeiwang", "https://api.copy202601.com")
        val groups = CopyMangaParsing.groups(results)

        assertEquals("海贼王", detail.title)
        assertEquals("航海王,ONE PIECE", detail.altTitle)
        assertEquals("少年路飞出海。", detail.description)
        assertEquals(listOf("尾田栄一郎"), detail.authors)
        assertEquals(listOf("冒险", "热血"), detail.genres)
        assertEquals(listOf("default", "group-a"), groups.map(CopyMangaParsing.Group::pathWord))
        assertEquals("汉化组甲", groups[1].name)
    }

    @Test
    fun chapterRowsKeepGroupAndUuidTogetherForTheReaderRoute() {
        val results = Json.parseToJsonElement(fixture("chapters.json"))
        val group = CopyMangaParsing.Group("default", "默认")
        val chapters = CopyMangaParsing.chapters(results, "haizeiwang", group)

        assertEquals(2, chapters.size)
        assertEquals("haizeiwang/default/chapter-uuid-1", chapters[0].id)
        assertEquals("第1话", chapters[0].title)
        assertEquals("default", chapters[0].branchId)
        assertEquals("默认", chapters[0].branchName)
        assertEquals("2025-01-02", chapters[0].dateLabel)
    }

    @Test
    fun chapterImagesArePlacedByWordsPermutation() {
        val results = Json.parseToJsonElement(fixture("pages.json"))
        val pages = CopyMangaParsing.pages(results, "https://api.copy202601.com")

        assertEquals(3, pages.size)
        assertEquals("https://images.example.test/chapter/page-b.webp", pages[0].imageUrl)
        assertEquals("https://images.example.test/chapter/page-c.webp", pages[1].imageUrl)
        assertEquals("https://images.example.test/chapter/page-a.webp", pages[2].imageUrl)
        assertEquals(listOf(0, 1, 2), pages.map { it.index })
    }

    @Test
    fun unsafeImageSchemesAndCredentialUrlsAreNotExposedAsPages() {
        val pages = CopyMangaParsing.pages(
            Json.parseToJsonElement(fixture("unsafe-pages.json")),
            "https://api.copy202601.com",
        )

        assertEquals(1, pages.size)
        assertEquals("https://images.example.test/chapter/safe.webp", pages.single().imageUrl)
        assertEquals(0, pages.single().index)
        val listing = CopyMangaParsing.listing(
            Json.parseToJsonElement("""{"list":[{"path_word":"safe-test","name":"安全测试","cover":"javascript:alert(1)"}],"total":1}"""),
            page = 1,
            limit = 20,
            baseUrl = "https://www.mangacopy.com",
        )
        assertNull(listing.items.single().coverUrl)
        val detail = CopyMangaParsing.details(
            Json.parseToJsonElement("""{"comic":{"name":"安全测试","cover":"javascript:alert(1)"}}"""),
            "safe-test",
            "https://api.copy202601.com",
        )
        assertNull(detail.coverUrl)
    }

    @Test
    fun invalidWordsPermutationFallsBackToOriginalContentOrder() {
        val results = Json.parseToJsonElement(
            """{"chapter":{"contents":[{"url":"https://images.example.test/a.webp"},{"url":"https://images.example.test/b.webp"}],"words":[1,1]}}""",
        )

        assertEquals(
            listOf("https://images.example.test/a.webp", "https://images.example.test/b.webp"),
            CopyMangaParsing.pages(results, "https://api.copy202601.com").map { it.imageUrl },
        )
    }

    @Test
    fun apiCode210IsClassifiedAsThrottleForSerializedBackoff() {
        val failure = runCatching {
            CopyMangaParsing.results("""{"code":210,"message":"Expected available in 42 seconds"}""", "search")
        }.exceptionOrNull()

        assertTrue(failure is CopyMangaThrottleException)
        assertTrue(failure?.message.orEmpty().contains("42 seconds"))
    }

    @Test
    fun apiEnvelopeRejectsNonSuccessAndAcceptsResultsObject() {
        val success = CopyMangaParsing.results("""{"code":200,"results":{"value":1}}""", "test")
        assertEquals("1", success.obj()?.get("value")?.str())
        val failure = runCatching {
            CopyMangaParsing.results("""{"code":403,"message":"blocked"}""", "test")
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure?.message.orEmpty().contains("403"))
    }

    private fun engine(): CopyMangaEngine = CopyMangaEngine(
        manifest = SourceManifest(
            id = "copymanga-test",
            name = "CopyManga test",
            engine = "copymanga",
            baseUrl = "https://www.mangacopy.com",
            engineConfig = JsonObject(emptyMap()),
        ),
        http = AppHttp(CookieJar.NO_COOKIES),
    )

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/copymanga/$name")!!.readText()
}
