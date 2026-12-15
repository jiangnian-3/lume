package com.lume.app.data.source

import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.data.network.AppHttp
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.ComicSource
import com.lume.app.domain.PagedResult
import com.lume.app.domain.SourceFetchException
import com.lume.app.domain.SourceManifest
import com.lume.app.domain.SourceSetting
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI

/**
 * Data-driven source for user-imported `generic` packs. No code, scripts, reflection, or runtime
 * plugins are loaded from a pack. API paths use a deliberately small JSONPath subset; HTML fields
 * use Jsoup selectors with an optional `@attribute` suffix.
 */
class GenericSourceEngine(
    override val manifest: SourceManifest,
    private val http: AppHttp,
) : ComicSource {
    private val spec: GenericPackSpec = GenericPackSpec.parse(manifest.engineConfig["generic"])
    private val base get() = manifest.baseUrl.trimEnd('/')

    override fun settings(): List<SourceSetting> = listOf(
        SourceSetting.Text("baseUrl", appString(R.string.generic_setting_base_url), manifest.baseUrl),
    )

    override suspend fun getPopular(page: Int): PagedResult<TitleSummary> = listing("popular", "", page)
    override suspend fun getLatest(page: Int): PagedResult<TitleSummary> = listing("latest", "", page)
    override suspend fun search(query: String, page: Int, filters: com.lume.app.domain.FilterList): PagedResult<TitleSummary> =
        listing("search", query, page)

    private suspend fun listing(operation: String, query: String, page: Int): PagedResult<TitleSummary> {
        val body = fetch(operation, mapOf("query" to query, "page" to page.toString()))
        val rows = if (spec.mode == "api") {
            val root = parseJson(body, operation)
            jsonPath(root, spec.map.getValue("listPath")).mapNotNull { row ->
                val id = jsonValue(row, "id") ?: return@mapNotNull null
                val title = jsonValue(row, "title") ?: return@mapNotNull null
                TitleSummary(
                    id = id,
                    title = title,
                    coverUrl = jsonValue(row, "cover")?.let(::absolute),
                    latestChapter = jsonValue(row, "latestChapter"),
                )
            }
        } else {
            val doc = Jsoup.parse(body, base)
            doc.select(spec.map.getValue("listItems")).mapNotNull { row ->
                val id = htmlValue(row, "id") ?: return@mapNotNull null
                val title = htmlValue(row, "title") ?: return@mapNotNull null
                TitleSummary(
                    id = id,
                    title = title,
                    coverUrl = htmlValue(row, "cover")?.let(::absolute),
                    latestChapter = htmlValue(row, "latestChapter"),
                )
            }
        }
        if (rows.isEmpty()) throw SourceFetchException("${manifest.name}: no titles found; check generic.mapping.listPath/listItems and title selectors")
        return PagedResult(rows, page, rows.size >= PAGE_SIZE)
    }

    override suspend fun getTitle(id: String): TitleDetails {
        val body = fetch("details", mapOf("id" to id))
        return if (spec.mode == "api") {
            val root = parseJson(body, "details")
            TitleDetails(
                id = id,
                title = jsonValue(root, spec.map.getValue("detailTitle"))
                    ?: jsonValue(root, spec.map.getValue("title"))
                    ?: throw SourceFetchException("${manifest.name}: detail title missing at ${spec.map["detailTitle"]}"),
                coverUrl = jsonValue(root, spec.map["detailCover"] ?: spec.map["cover"])?.let(::absolute),
                description = jsonValue(root, spec.map["description"] ?: ""),
                authors = jsonValue(root, spec.map["author"] ?: "")?.split(',')?.map { it.trim() }.orEmpty(),
                genres = jsonList(root, spec.map["genres"]),
            )
        } else {
            val doc = Jsoup.parse(body, base)
            TitleDetails(
                id = id,
                title = htmlValue(doc, spec.map.getValue("detailTitle"))
                    ?: htmlValue(doc, spec.map.getValue("title"))
                    ?: throw SourceFetchException("${manifest.name}: detail title missing; selector ${spec.map["detailTitle"]}"),
                coverUrl = htmlValue(doc, spec.map["detailCover"] ?: spec.map["cover"])?.let(::absolute),
                description = htmlValue(doc, spec.map["description"] ?: ""),
                authors = htmlValue(doc, spec.map["author"] ?: "")?.split(',')?.map { it.trim() }.orEmpty(),
                genres = htmlValues(doc, spec.map["genres"] ?: ""),
            )
        }
    }

    override suspend fun getChapters(titleId: String): List<Chapter> {
        val body = fetch("chapters", mapOf("id" to titleId))
        val chapters = if (spec.mode == "api") {
            val root = parseJson(body, "chapters")
            jsonPath(root, spec.map.getValue("chaptersPath")).mapNotNull { row ->
                val chapterId = jsonValue(row, "chapterId") ?: return@mapNotNull null
                val title = jsonValue(row, "chapterTitle") ?: chapterId
                val url = jsonValue(row, "chapterUrl") ?: chapterId
                Chapter(chapterId, title, absolute(url), number = jsonValue(row, "chapterNumber"))
            }
        } else {
            val doc = Jsoup.parse(body, base)
            doc.select(spec.map.getValue("chapterItems")).mapNotNull { row ->
                val chapterId = htmlValue(row, "chapterId") ?: return@mapNotNull null
                val title = htmlValue(row, "chapterTitle") ?: row.text().trim().ifBlank { chapterId }
                val url = htmlValue(row, "chapterUrl") ?: chapterId
                Chapter(chapterId, title, absolute(url), number = htmlValue(row, "chapterNumber"))
            }
        }
        if (chapters.isEmpty()) throw SourceFetchException("${manifest.name}: no chapters found; check generic.mapping.chaptersPath/chapterItems")
        return chapters
    }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> {
        val body = fetch("pages", mapOf("id" to chapter.id, "chapterId" to chapter.id, "url" to chapter.url))
        val urls = if (spec.mode == "api") {
            val root = parseJson(body, "pages")
            jsonPath(root, spec.map.getValue("pagesPath")).mapNotNull { jsonValue(it, spec.map.getValue("imageUrl")) }
        } else {
            val doc = Jsoup.parse(body, chapter.url.ifBlank { base })
            doc.select(spec.map.getValue("pageItems")).mapNotNull { htmlValue(it, spec.map.getValue("imageUrl")) }
        }
        val pages = urls.filter(String::isNotBlank).distinct().mapIndexed { index, url -> ComicPage(index, absolute(url)) }
        if (pages.isEmpty()) throw SourceFetchException("${manifest.name}: no page images; check generic.mapping.pagesPath/pageItems and imageUrl")
        return pages
    }

    override fun webUrl(titleId: String): String = absolute(titleId)

    private suspend fun fetch(operation: String, values: Map<String, String>): String {
        val template = spec.endpoints[operation]
            ?: (if (operation == "chapters") spec.endpoints["details"] else null)
            ?: throw SourceFetchException("${manifest.name}: generic.endpoints.$operation is missing")
        val url = substitute(template, values)
        return http.get(resolveUrl(base, url), source = manifest).body
    }

    private fun absolute(value: String): String = resolveUrl(base, value).toString()

    private fun jsonValue(root: JsonElement, key: String?): String? {
        if (key.isNullOrBlank()) return null
        return jsonPath(root, key).firstOrNull()?.let(::scalar)
    }

    private fun jsonList(root: JsonElement, key: String?): List<String> =
        if (key.isNullOrBlank()) emptyList() else jsonPath(root, key).mapNotNull(::scalar)

    internal fun htmlValue(root: Element, rule: String?): String? {
        if (rule.isNullOrBlank()) return null
        val split = rule.lastIndexOf('@')
        val selector = if (split < 0) rule else rule.substring(0, split)
        val attributes = if (split < 0) listOf("text") else rule.substring(split + 1).split('|')
        val element = if (selector.isBlank()) root else root.selectFirst(selector) ?: return null
        for (attribute in attributes) {
            val value = if (attribute == "text") element.text().trim() else element.attr(attribute).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    internal fun htmlValues(root: Element, rule: String): List<String> {
        if (rule.isBlank()) return emptyList()
        val split = rule.lastIndexOf('@')
        val selector = if (split < 0) rule else rule.substring(0, split)
        val attributes = if (split < 0) listOf("text") else rule.substring(split + 1).split('|')
        return root.select(selector).mapNotNull { element ->
            attributes.firstNotNullOfOrNull { attribute ->
                (if (attribute == "text") element.text() else element.attr(attribute)).trim().takeIf(String::isNotEmpty)
            }
        }
    }

    private fun parseJson(body: String, operation: String): JsonElement = try {
        Json.parseToJsonElement(body)
    } catch (e: Exception) {
        throw SourceFetchException("${manifest.name}: $operation endpoint did not return valid JSON (${e.message ?: "parse error"})")
    }

    private fun substitute(template: String, values: Map<String, String>): String =
        Regex("\\{([A-Za-z]+)}").replace(template) { match ->
            val key = match.groupValues[1]
            val value = values[key] ?: throw SourceFetchException("${manifest.name}: unknown URL placeholder {${key}}")
            when (key) {
                "query" -> java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
                "id", "chapterId" -> value
                else -> value
            }
        }

    private companion object { const val PAGE_SIZE = 30 }
}

/** Validated, intentionally small source-pack schema. */
data class GenericPackSpec(
    val mode: String,
    val endpoints: Map<String, String>,
    val map: Map<String, String>,
) {
    companion object {
        private val commonEndpoints = setOf("popular", "latest", "search", "details", "chapters", "pages")
        private val apiRequired = setOf("listPath", "id", "title", "cover", "detailTitle", "chaptersPath", "chapterId", "chapterTitle", "pagesPath", "imageUrl")
        private val htmlRequired = setOf("listItems", "id", "title", "cover", "detailTitle", "chapterItems", "chapterId", "chapterTitle", "pageItems", "imageUrl")
        private val apiMappingKeys = apiRequired + setOf("latestChapter", "detailCover", "description", "author", "genres", "chapterUrl", "chapterNumber")
        private val htmlMappingKeys = htmlRequired + setOf("latestChapter", "detailCover", "description", "author", "genres", "chapterUrl", "chapterNumber")

        fun validate(raw: String): GenericPackSpec {
            val element = try { Json.parseToJsonElement(raw) } catch (e: Exception) {
                throw IllegalArgumentException("Invalid JSON: ${e.message ?: "parse error"}")
            }
            val root = element as? JsonObject ?: throw IllegalArgumentException("$ must be a JSON object")
            val engine = root["engine"]?.primitiveString()
            if (engine != "generic") return GenericPackSpec("", emptyMap(), emptyMap())
            if (root["id"]?.primitiveString().isNullOrBlank()) throw IllegalArgumentException("id: required non-empty source id")
            if (root["name"]?.primitiveString().isNullOrBlank()) throw IllegalArgumentException("name: required non-empty source name")
            val config = root["engineConfig"] as? JsonObject ?: throw IllegalArgumentException("engineConfig: required object for generic source")
            val generic = config["generic"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic: required object")
            val mode = generic["mode"]?.primitiveString()
                ?: throw IllegalArgumentException("engineConfig.generic.mode: required string ('api' or 'html')")
            if (mode !in setOf("api", "html")) throw IllegalArgumentException("engineConfig.generic.mode: expected 'api' or 'html', got '$mode'")
            val endpointsObject = generic["endpoints"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic.endpoints: required object")
            val mapObject = generic["mapping"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic.mapping: required object")
            val endpoints = endpointsObject.mapValues { (key, value) ->
                val text = value.primitiveString() ?: throw IllegalArgumentException("engineConfig.generic.endpoints.$key: expected a string URL template")
                text
            }
            val mapping = mapObject.mapValues { (key, value) ->
                val text = value.primitiveString() ?: throw IllegalArgumentException("engineConfig.generic.mapping.$key: expected a string path/selector")
                text
            }
            for (key in endpoints.keys - commonEndpoints) throw IllegalArgumentException("engineConfig.generic.endpoints.$key: unknown endpoint (use ${commonEndpoints.sorted().joinToString()})")
            val validMapKeys = if (mode == "api") apiMappingKeys else htmlMappingKeys
            for (key in mapping.keys - validMapKeys) throw IllegalArgumentException("engineConfig.generic.mapping.$key: unknown mapping field for mode '$mode'")
            for ((key, template) in endpoints) {
                Regex("\\{([^{}]+)}").findAll(template).forEach { match ->
                    val placeholder = match.groupValues[1]
                    if (placeholder !in setOf("query", "page", "id", "chapterId", "url")) {
                        throw IllegalArgumentException("engineConfig.generic.endpoints.$key: unknown URL placeholder {${placeholder}}")
                    }
                }
            }
            for (key in listOf("popular", "latest", "search", "details", "pages")) {
                if (endpoints[key].isNullOrBlank()) throw IllegalArgumentException("engineConfig.generic.endpoints.$key: required URL template")
            }
            val required = if (mode == "api") apiRequired else htmlRequired
            for (key in required) if (mapping[key].isNullOrBlank()) {
                throw IllegalArgumentException("engineConfig.generic.mapping.$key: required for mode '$mode'")
            }
            if (mode == "api") {
                mapping.forEach { (key, path) -> if (path.isNotBlank()) validatePath(path, "engineConfig.generic.mapping.$key") }
            } else {
                mapping.forEach { (key, rule) ->
                    val split = rule.lastIndexOf('@')
                    val selector = if (split < 0) rule else rule.substring(0, split)
                    val attributes = if (split < 0) emptyList() else rule.substring(split + 1).split('|')
                    if (attributes.any { it.isBlank() || (it != "text" && !Regex("[A-Za-z_:][-A-Za-z0-9_:.]*").matches(it)) }) {
                        throw IllegalArgumentException("engineConfig.generic.mapping.$key: invalid attribute in '$rule' (use selector@text or selector@href)")
                    }
                    if (selector.isNotBlank()) try {
                        org.jsoup.Jsoup.parse("").select(selector)
                    } catch (e: Exception) {
                        throw IllegalArgumentException("engineConfig.generic.mapping.$key: invalid CSS selector '$selector' (${e.message ?: "selector parse error"})")
                    }
                }
            }
            val base = root["baseUrl"]?.primitiveString().orEmpty()
            val uri = runCatching { URI(base) }.getOrNull()
            if (uri == null || uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) throw IllegalArgumentException("baseUrl: expected an http(s) URL with a host")
            return GenericPackSpec(mode, endpoints, mapping)
        }

        fun parse(value: JsonElement?): GenericPackSpec {
            val obj = value as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic: required object")
            // Reuse exactly the same diagnostics for stored and freshly imported packs.
            val wrapper = JsonObject(mapOf(
                "id" to JsonPrimitive("generic-validation"),
                "name" to JsonPrimitive("Generic source"),
                "engine" to JsonPrimitive("generic"),
                "baseUrl" to JsonPrimitive("https://source.invalid"),
                "engineConfig" to JsonObject(mapOf("generic" to obj)),
            ))
            return validate(wrapper.toString())
        }

        private fun validatePath(path: String, field: String) {
            if (!path.startsWith("$") || path.contains("..")) throw IllegalArgumentException("$field: expected a simple JSONPath beginning with '$' (for example $.data.items[*])")
            if (!Regex("^\\$(?:\\.[A-Za-z_][A-Za-z0-9_-]*|\\[(?:\\*|[0-9]+)])*$").matches(path)) {
                throw IllegalArgumentException("$field: unsupported JSONPath '$path'; use $.field, [index], or [*]")
            }
        }
    }
}

/** Evaluate `$`, `.field`, `[index]`, and `[*]` without reflection or arbitrary expressions. */
internal fun jsonPath(root: JsonElement, path: String): List<JsonElement> {
    if (!path.startsWith("$")) return emptyList()
    val token = Regex("\\.([A-Za-z_][A-Za-z0-9_-]*)|\\[(\\*|[0-9]+)]")
    var current = listOf(root)
    for (match in token.findAll(path.drop(1))) {
        val property = match.groupValues[1]
        val index = match.groupValues[2]
        current = current.flatMap { value ->
            when {
                property.isNotEmpty() -> (value as? JsonObject)?.get(property)?.let(::listOf).orEmpty()
                index == "*" -> (value as? JsonArray)?.toList().orEmpty()
                else -> (value as? JsonArray)?.getOrNull(index.toIntOrNull() ?: -1)?.let(::listOf).orEmpty()
            }
        }
    }
    return current
}

private fun scalar(value: JsonElement): String? = when (value) {
    JsonNull -> null
    is JsonPrimitive -> value.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    else -> null
}

private fun JsonElement?.primitiveString(): String? = (this as? JsonPrimitive)?.contentOrNull
