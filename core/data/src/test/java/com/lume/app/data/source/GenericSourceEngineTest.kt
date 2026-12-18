package com.lume.app.data.source

import com.lume.app.data.network.AppHttp
import com.lume.app.domain.SourceManifest
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CookieJar
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class GenericSourceEngineTest {
    @Test
    fun dynamicEndpointValuesCannotChangeOrigin() = runBlocking {
        val raw = apiPack().replace("\"details\":\"/api/title/{id}\"", "\"details\":\"{id}\"")
        val manifest = SourceManifest(
            id = "generic-origin-test", name = "Origin test", engine = "generic", baseUrl = "https://source.example",
            engineConfig = Json.parseToJsonElement(raw).jsonObject["engineConfig"]!!.jsonObject,
        )
        val engine = GenericSourceEngine(manifest, AppHttp(CookieJar.NO_COOKIES))
        val error = runCatching { engine.getTitle("https://evil.example/title") }.exceptionOrNull()
        assertTrue(error is com.lume.app.domain.SourceFetchException)
        assertTrue(error?.message.orEmpty().contains("allowed HTTPS origin"))
    }

    @Test
    fun schemaAcceptsApiJsonPathPackAndValidatesMappings() {
        val spec = GenericPackSpec.validate(apiPack())
        assertEquals("api", spec.mode)
        assertEquals("$.data.items[*]", spec.map["listPath"])
        assertEquals("/api/search?q={query}&page={page}", spec.endpoints["search"]?.url)
        assertEquals("GET", spec.endpoints["search"]?.method)
    }

    @Test
    fun schemaAcceptsSafeHeadersPostTokenAndImageRewrite() {
        val raw = apiPack().replace(
            "\"pages\":\"/api/chapter/{id}/pages\"",
            "\"pages\":{\"url\":\"/api/chapter/{id}/pages\",\"method\":\"POST\",\"bodyType\":\"form\",\"body\":{\"chapter\":\"{id}\"}}",
        ).replace(
            "\"engineConfig\":{\"generic\":{",
            "\"engineConfig\":{\"generic\":{\"headers\":{\"hosts\":[\"source.example\"],\"values\":{\"X-Client\":\"lume\"}},\"fixedToken\":{\"header\":\"X-Source-Token\",\"value\":\"public-demo-token\",\"hosts\":[\"source.example\"]},\"imageHeaders\":{\"hosts\":[\"img.source.example\"],\"values\":{\"Referer\":\"https://source.example/\"}},\"imageDomainReplacements\":[{\"pattern\":\"^https://img[.]old[.]example/\",\"replacement\":\"https://img.source.example/\"}],",
        )
        val spec = GenericPackSpec.validate(raw)
        assertEquals("POST", spec.endpoints.getValue("pages").method)
        assertEquals(mapOf("chapter" to "{id}"), spec.endpoints.getValue("pages").body)
        assertEquals(mapOf("X-Client" to "lume"), spec.headers)
        assertEquals("https://img.source.example/page/1.jpg", spec.rewriteImageUrl("https://img.old.example/page/1.jpg"))
        assertEquals(
            mapOf("X-Client" to "lume", "X-Source-Token" to "public-demo-token"),
            spec.requestHeadersFor(java.net.URI("https://source.example/api"), "https://source.example", emptyMap()),
        )
        assertTrue(spec.requestHeadersFor(java.net.URI("https://other.example/api"), "https://source.example", emptyMap()).isEmpty())
        assertTrue(spec.requestHeadersFor(java.net.URI("http://source.example/api"), "http://source.example", emptyMap()).isEmpty())
    }

    @Test
    fun schemaRejectsUnscopedSecretHeadersAndUnsafeRegex() {
        val unscoped = apiPack().replace(
            "\"engineConfig\":{\"generic\":{",
            "\"engineConfig\":{\"generic\":{\"headers\":{\"values\":{\"X-Key\":\"secret\"}},",
        )
        val headerError = runCatching { GenericPackSpec.validate(unscoped) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(headerError, headerError.contains("headers.hosts"))

        val unsafe = apiPack().replace(
            "\"engineConfig\":{\"generic\":{",
            "\"engineConfig\":{\"generic\":{\"imageDomainReplacements\":[{\"pattern\":\"(?<=https://)img\",\"replacement\":\"x\"}],",
        )
        val regexError = runCatching { GenericPackSpec.validate(unsafe) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(regexError, regexError.contains("imageDomainReplacements[0].pattern"))
    }

    @Test
    fun rejectsCleartextGenericBaseExceptTestOnlyLoopback() {
        val insecure = apiPack().replace("https://source.example", "http://source.example")
        val error = runCatching { GenericPackSpec.validate(insecure) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(error, error.contains("baseUrl"))

        val loopback = apiPack().replace("https://source.example", "http://127.0.0.1:8123")
        assertTrue(runCatching { GenericPackSpec.validate(loopback, allowLoopbackHttpForTesting = true) }.isSuccess)
        assertTrue(runCatching { GenericPackSpec.validate(loopback) }.isFailure)

        val generic = Json.parseToJsonElement(apiPack()).jsonObject["engineConfig"]!!.jsonObject["generic"]
        val badStoredHeader = runCatching {
            GenericPackSpec.parse(generic, "https://source.example", mapOf("X-Test\rInjected" to "bad"))
        }
        assertTrue(badStoredHeader.isFailure)
    }

    @Test
    fun schemaReportsExactMissingFieldAndUnsupportedMode() {
        val missing = apiPack().replace("\"title\":\"$.name\",", "")
        val missingError = runCatching { GenericPackSpec.validate(missing) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(missingError, missingError.contains("engineConfig.generic.mapping.title"))

        val badMode = apiPack().replace("\"mode\":\"api\"", "\"mode\":\"javascript\"")
        val modeError = runCatching { GenericPackSpec.validate(badMode) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(modeError, modeError.contains("engineConfig.generic.mode"))
    }

    @Test
    fun schemaReportsBadJsonPathAndUnknownKeys() {
        val badPath = apiPack().replace("$.data.items[*]", "data.items[*]")
        val pathError = runCatching { GenericPackSpec.validate(badPath) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(pathError, pathError.contains("mapping.listPath"))

        val unknown = apiPack().replace("\"popular\":\"/api/popular?page={page}\",", "\"populer\":\"/api/popular?page={page}\",\n        \"popular\":\"/api/popular?page={page}\",")
        val keyError = runCatching { GenericPackSpec.validate(unknown) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(keyError, keyError.contains("endpoints.populer"))
    }

    @Test
    fun jsonPathMapsNestedArraysAndScalarFields() {
        val root = Json.parseToJsonElement("""{"data":{"items":[{"slug":"a","title":"甲"},{"slug":"b","title":"乙"}]}}""")
        val rows = jsonPath(root, "$.data.items[*]")
        assertEquals(2, rows.size)
        assertEquals("b", jsonPath(rows[1], "$.slug").single().toString().trim('"'))
        assertEquals("乙", jsonPath(rows[1], "$.title").single().toString().trim('"'))
    }

    @Test
    fun cssFieldMappingReadsRelativeTextAndFallbackAttributes() {
        val manifest = SourceManifest(
            id = "generic-test", name = "Test", engine = "generic", baseUrl = "https://source.example",
            engineConfig = Json.parseToJsonElement("""{"generic":{"mode":"html","endpoints":{"popular":"/","latest":"/","search":"/s?q={query}","details":"{id}","pages":"{id}"},"mapping":{"listItems":"article.card","id":"a@href","title":"h3@text","cover":"img@data-src|src","detailTitle":"h1","chapterItems":"a.chapter","chapterId":"@href","chapterTitle":"@text","pageItems":"img.page","imageUrl":"@src"}}}""").let { it as kotlinx.serialization.json.JsonObject },
        )
        val engine = GenericSourceEngine(manifest, AppHttp(CookieJar.NO_COOKIES))
        val doc = Jsoup.parse("""<article class="card"><a href="/m/one"><h3>作品名</h3></a><img src="/cover.jpg"></article>""")
        val item = doc.selectFirst("article.card")!!
        assertEquals("/m/one", engine.htmlValue(item, "a@href"))
        assertEquals("作品名", engine.htmlValue(item, "h3@text"))
        assertEquals("/cover.jpg", engine.htmlValue(item, "img@data-src|src"))
        assertFalse(engine.htmlValues(doc, "article.card h3@text").isEmpty())
    }

    @Test
    fun htmlSchemaRejectsInvalidSelectorWithFieldName() {
        val raw = """{
          "id":"bad-selector","name":"Bad","engine":"generic","baseUrl":"https://source.example",
          "engineConfig":{"generic":{"mode":"html","endpoints":{"popular":"/","latest":"/","search":"/s?q={query}","details":"{id}","pages":"{id}"},
          "mapping":{"listItems":"[","id":"a@href","title":"h3@text","cover":"img@src","detailTitle":"h1","chapterItems":"a","chapterId":"@href","chapterTitle":"@text","pageItems":"img","imageUrl":"@src"}}}
        }"""
        val error = runCatching { GenericPackSpec.validate(raw) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(error, error.contains("engineConfig.generic.mapping.listItems"))
    }

    @Test
    fun genericHtmlFlowUsesConfiguredRulesForListingDetailsChaptersAndPages() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val response = when (exchange.requestURI.path) {
                "/catalog" -> """<div class="comics-card"><a class="comics-card__poster" href="/comic/one" title="作品一"><amp-img src="/cover.jpg"></amp-img></a><a class="comics-card__info"><small>更新到第一章</small></a></div><div class="comics-card"><a class="comics-card__poster" href="/comic/{{comic_id}}" title="{{name}}"><amp-img src="https://static-tw.baozimh.com/cover/{{comic_id}}.jpg?w=285&amp;h=375&amp;q=100"></amp-img></a></div><div class="comics-card"><a class="comics-card__poster" href="/comic/no-cover" title="无封面漫画"><amp-img src="https://static-tw.baozimh.com/cover/{comic_id}.jpg?w=285&amp;h=375&amp;q=100"></amp-img></a></div>"""
                "/comic/one" -> """<h1 class="detail-title">作品一</h1><p class="description">简介</p><a class="chapter" href="/chapter/one">第一章</a>"""
                "/chapter/one" -> """<amp-img class="page" data-src="/images/one.jpg" src="/placeholder.jpg"></amp-img>"""
                else -> "not found"
            }.toByteArray()
            exchange.sendResponseHeaders(if (exchange.requestURI.path in setOf("/catalog", "/comic/one", "/chapter/one")) 200 else 404, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val manifest = SourceManifest(
                id = "generic-html-test", name = "HTML test", engine = "generic", baseUrl = base,
                engineConfig = Json.parseToJsonElement(
                    """{"generic":{"mode":"html","endpoints":{"popular":"/catalog?page={page}","latest":"/catalog?page={page}","search":"/catalog?q={query}","details":"{id}","chapters":"{id}","pages":"{url}"},"mapping":{"listItems":"div.comics-card","id":"a.comics-card__poster@href","title":"a.comics-card__poster@title","cover":"a.comics-card__poster amp-img@src","latestChapter":"a.comics-card__info@text","detailTitle":"h1.detail-title@text","description":"p.description@text","chapterItems":"a.chapter[href]","chapterId":"@href","chapterTitle":"@text","chapterUrl":"@href","pageItems":"amp-img.page","imageUrl":"@data-src|src"}}}""",
                ).jsonObject,
            )
            val http = AppHttp(CookieJar.NO_COOKIES)
            assertTrue(http.servers.register(base))
            val engine = GenericSourceEngine(manifest, http, allowLoopbackHttpForTesting = true)
            val listing = engine.getPopular(1).items
            assertEquals(2, listing.size)
            assertEquals("/comic/one", listing[0].id)
            assertEquals("作品一", listing[0].title)
            assertEquals("$base/cover.jpg", listing[0].coverUrl)
            assertEquals("/comic/no-cover", listing[1].id)
            assertNull(listing[1].coverUrl)
            assertTrue(listing[0].latestChapter.orEmpty().contains("更新到第一章"))

            val title = engine.getTitle(listing[0].id)
            assertEquals("作品一", title.title)
            assertEquals("简介", title.description)
            val chapter = engine.getChapters(listing[0].id).single()
            assertEquals("第一章", chapter.title)
            assertEquals("$base/chapter/one", chapter.url)
            assertEquals("$base/images/one.jpg", engine.getPages(chapter).single().imageUrl)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun genericApiSupportsPostFormAndJsonBodiesWhileKeepingGetEndpoints() = runBlocking {
        val observed = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val requestBody = exchange.requestBody.use { it.readBytes().decodeToString() }
            observed += exchange.requestMethod to "${exchange.requestURI.rawPath}?${exchange.requestURI.rawQuery.orEmpty()}|$requestBody"
            val response = when (exchange.requestURI.path) {
                "/search" -> """{"items":[{"id":"one","title":"雪月漫画","cover":"/cover.jpg"}]}"""
                "/title/one" -> """{"title":"雪月漫画"}"""
                "/title/one/chapters" -> """{"chapters":[{"id":"chapter-1","title":"第一章","url":"/chapter/1"}]}"""
                "/pages" -> """{"pages":[{"url":"/images/1.jpg"}]}"""
                else -> "{}"
            }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val manifest = SourceManifest(
                id = "generic-api-test", name = "API test", engine = "generic", baseUrl = base,
                engineConfig = Json.parseToJsonElement(
                    """{"generic":{"mode":"api","endpoints":{"popular":"/search?page={page}","latest":"/search?page={page}","search":{"url":"/search","method":"POST","bodyType":"form","body":{"q":"{query}","page":"{page}"}},"details":"/title/{id}","chapters":"/title/{id}/chapters","pages":{"url":"/pages","method":"POST","bodyType":"json","body":{"chapter":"{id}","sourceUrl":"{url}"}}},"mapping":{"listPath":"$.items[*]","id":"$.id","title":"$.title","cover":"$.cover","detailTitle":"$.title","chaptersPath":"$.chapters[*]","chapterId":"$.id","chapterTitle":"$.title","chapterUrl":"$.url","pagesPath":"$.pages[*]","imageUrl":"$.url"}}}""",
                ).jsonObject,
            )
            val http = AppHttp(CookieJar.NO_COOKIES)
            assertTrue(http.servers.register(base))
            val engine = GenericSourceEngine(manifest, http, allowLoopbackHttpForTesting = true)
            val title = engine.search("雪 & 月", 1, com.lume.app.domain.FilterList()).items.single()
            assertEquals("雪月漫画", title.title)
            assertEquals("$base/cover.jpg", title.coverUrl)
            assertEquals("雪月漫画", engine.getTitle(title.id).title)
            val chapter = engine.getChapters(title.id).single()
            assertEquals("$base/chapter/1", chapter.url)
            assertEquals("$base/images/1.jpg", engine.getPages(chapter).single().imageUrl)
            val formRequest = observed.firstOrNull { (method, line) -> method == "POST" && line.startsWith("/search?") }
            assertTrue("observed=$observed", formRequest != null)
            assertTrue(
                "form=$formRequest",
                formRequest?.second?.substringAfter('|')?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                    ?.contains("q=雪 & 月&page=1") == true,
            )
            val jsonRequest = observed.firstOrNull { (method, line) -> method == "POST" && line.startsWith("/pages?") }
            assertTrue("observed=$observed", jsonRequest != null)
            val jsonBody = jsonRequest?.second?.substringAfter('|')?.let { Json.parseToJsonElement(it).jsonObject }
            assertEquals("chapter-1", jsonBody?.get("chapter")?.jsonPrimitive?.content)
            assertEquals("$base/chapter/1", jsonBody?.get("sourceUrl")?.jsonPrimitive?.content)
            assertTrue("observed=$observed", observed.any { (method, line) -> method == "GET" && line.startsWith("/title/one/chapters?") })
        } finally {
            server.stop(0)
        }
    }

    private fun apiPack() = """{
      "id":"api-test","name":"API test","engine":"generic","baseUrl":"https://source.example",
      "engineConfig":{"generic":{"mode":"api",
        "endpoints":{"popular":"/api/popular?page={page}","latest":"/api/latest?page={page}","search":"/api/search?q={query}&page={page}","details":"/api/title/{id}","chapters":"/api/title/{id}/chapters","pages":"/api/chapter/{id}/pages"},
        "mapping":{"listPath":"$.data.items[*]","id":"$.slug","title":"$.name","cover":"$.cover","detailTitle":"$.data.title","chaptersPath":"$.data.chapters[*]","chapterId":"$.id","chapterTitle":"$.name","chapterUrl":"$.url","pagesPath":"$.data.pages[*]","imageUrl":"$.url"}}}
    }"""
}
