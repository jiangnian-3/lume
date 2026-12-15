package com.lume.app.data.source

import com.lume.app.data.network.AppHttp
import com.lume.app.domain.SourceManifest
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenericSourceEngineTest {
    @Test
    fun schemaAcceptsApiJsonPathPackAndValidatesMappings() {
        val spec = GenericPackSpec.validate(apiPack())
        assertEquals("api", spec.mode)
        assertEquals("$.data.items[*]", spec.map["listPath"])
        assertEquals("/api/search?q={query}&page={page}", spec.endpoints["search"])
    }

    @Test
    fun schemaReportsExactMissingFieldAndUnsupportedMode() {
        val missing = apiPack().replace("\"title\": \"$.name\",", "")
        val missingError = runCatching { GenericPackSpec.validate(missing) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(missingError, missingError.contains("engineConfig.generic.mapping.title"))

        val badMode = apiPack().replace("\"mode\": \"api\"", "\"mode\": \"javascript\"")
        val modeError = runCatching { GenericPackSpec.validate(badMode) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(modeError, modeError.contains("engineConfig.generic.mode"))
    }

    @Test
    fun schemaReportsBadJsonPathAndUnknownKeys() {
        val badPath = apiPack().replace("$.data.items[*]", "data.items[*]")
        val pathError = runCatching { GenericPackSpec.validate(badPath) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(pathError, pathError.contains("mapping.listPath"))

        val unknown = apiPack().replace("\"popular\": \"/api/popular?page={page}\",", "\"populer\": \"/api/popular?page={page}\",\n        \"popular\": \"/api/popular?page={page}\",")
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

    private fun apiPack() = """{
      "id":"api-test","name":"API test","engine":"generic","baseUrl":"https://source.example",
      "engineConfig":{"generic":{"mode":"api",
        "endpoints":{"popular":"/api/popular?page={page}","latest":"/api/latest?page={page}","search":"/api/search?q={query}&page={page}","details":"/api/title/{id}","chapters":"/api/title/{id}/chapters","pages":"/api/chapter/{id}/pages"},
        "mapping":{"listPath":"$.data.items[*]","id":"$.slug","title":"$.name","cover":"$.cover","detailTitle":"$.data.title","chaptersPath":"$.data.chapters[*]","chapterId":"$.id","chapterTitle":"$.name","chapterUrl":"$.url","pagesPath":"$.data.pages[*]","imageUrl":"$.url"}}}
    }"""
}
