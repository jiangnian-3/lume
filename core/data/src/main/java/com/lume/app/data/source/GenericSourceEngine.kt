package com.lume.app.data.source

import com.google.re2j.Pattern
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI

/**
 * Data-driven source for user-imported `generic` packs. No code, scripts, reflection, or runtime
 * plugins are loaded from a pack. API paths use a deliberately small JSONPath subset; HTML fields
 * use Jsoup selectors with an optional `@attribute` suffix.
 */
class GenericSourceEngine private constructor(
    override val manifest: SourceManifest,
    private val http: AppHttp,
    private val allowLoopbackHttpForTesting: Boolean,
    @Suppress("UNUSED_PARAMETER") constructionMarker: Unit,
) : ComicSource {
    constructor(manifest: SourceManifest, http: AppHttp) : this(manifest, http, false, Unit)

    internal constructor(manifest: SourceManifest, http: AppHttp, allowLoopbackHttpForTesting: Boolean) :
        this(manifest, http, allowLoopbackHttpForTesting, Unit)

    private val spec: GenericPackSpec = GenericPackSpec.parse(
        manifest.engineConfig["generic"], manifest.baseUrl, manifest.headers, allowLoopbackHttpForTesting,
    )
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
                val id = jsonValue(row, spec.map.getValue("id")) ?: return@mapNotNull null
                if (isUnresolvedTemplate(id)) return@mapNotNull null
                val title = jsonValue(row, spec.map.getValue("title")) ?: return@mapNotNull null
                if (isUnresolvedTemplate(title)) return@mapNotNull null
                TitleSummary(
                    id = id,
                    title = title,
                    coverUrl = jsonValue(row, spec.map.getValue("cover"))?.let(::safeImageUrl),
                    latestChapter = jsonValue(row, spec.map["latestChapter"]),
                )
            }
        } else {
            val doc = Jsoup.parse(body, base)
            doc.select(spec.map.getValue("listItems")).mapNotNull { row ->
                val id = htmlValue(row, spec.map.getValue("id")) ?: return@mapNotNull null
                if (isUnresolvedTemplate(id)) return@mapNotNull null
                val title = htmlValue(row, spec.map.getValue("title")) ?: return@mapNotNull null
                if (isUnresolvedTemplate(title)) return@mapNotNull null
                TitleSummary(
                    id = id,
                    title = title,
                    coverUrl = htmlValue(row, spec.map.getValue("cover"))?.let(::safeImageUrl),
                    latestChapter = htmlValue(row, spec.map["latestChapter"]),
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
                coverUrl = jsonValue(root, spec.map["detailCover"] ?: spec.map["cover"])?.let(::safeImageUrl),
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
                coverUrl = htmlValue(doc, spec.map["detailCover"] ?: spec.map["cover"])?.let(::safeImageUrl),
                description = htmlValue(doc, spec.map["description"] ?: ""),
                authors = htmlValue(doc, spec.map["author"] ?: "")?.split(',')?.map { it.trim() }.orEmpty(),
                genres = htmlValues(doc, spec.map["genres"] ?: ""),
            )
        }
    }

    override fun webUrl(titleId: String): String = absolute(titleId)

    override suspend fun getChapters(titleId: String): List<Chapter> {
        val body = fetch("chapters", mapOf("id" to titleId))
        val chapters = if (spec.mode == "api") {
            val root = parseJson(body, "chapters")
            jsonPath(root, spec.map.getValue("chaptersPath")).mapNotNull { row ->
                val chapterId = jsonValue(row, spec.map.getValue("chapterId")) ?: return@mapNotNull null
                val title = jsonValue(row, spec.map.getValue("chapterTitle")) ?: chapterId
                val url = jsonValue(row, spec.map["chapterUrl"]) ?: chapterId
                Chapter(chapterId, title, absolute(url), number = jsonValue(row, spec.map["chapterNumber"]))
            }
        } else {
            val doc = Jsoup.parse(body, base)
            doc.select(spec.map.getValue("chapterItems")).mapNotNull { row ->
                val chapterId = htmlValue(row, spec.map.getValue("chapterId")) ?: return@mapNotNull null
                val title = htmlValue(row, spec.map.getValue("chapterTitle")) ?: row.text().trim().ifBlank { chapterId }
                val url = htmlValue(row, spec.map["chapterUrl"]) ?: chapterId
                Chapter(chapterId, title, absolute(url), number = htmlValue(row, spec.map["chapterNumber"]))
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
        val pages = urls.asSequence()
            .filter(String::isNotBlank)
            .mapNotNull(::safeImageUrl)
            .distinct()
            .mapIndexed { index, url -> ComicPage(index, url) }
            .toList()
        if (pages.isEmpty()) throw SourceFetchException("${manifest.name}: no page images; check generic.mapping.pagesPath/pageItems and imageUrl")
        return pages
    }

    private suspend fun fetch(operation: String, values: Map<String, String>): String {
        val endpoint = spec.endpoints[operation]
            ?: (if (operation == "chapters") spec.endpoints["details"] else null)
            ?: throw SourceFetchException("${manifest.name}: generic.endpoints.$operation is missing")
        val url = substitute(endpoint.url, values, encodeQuery = true)
        val uri = safeHttpUri(resolveUrl(base, url))
        if (!allowedEndpointOrigins(endpoint.url).any { sameOrigin(uri, it) }) {
            throw SourceFetchException("${manifest.name}: generic endpoint URL left its allowed HTTPS origin")
        }
        val headers = spec.requestHeadersFor(uri, base, manifest.headers)

        // Generic pack headers are passed only to their explicit HTTPS host allowlist. Do not let
        // AppHttp reapply top-level source headers to absolute URLs returned by another host.
        val requestManifest = manifest.copy(headers = emptyMap())
        return when (endpoint.method) {
            "GET" -> http.get(uri, source = requestManifest, headers = headers, scopeHeadersToHost = headers.isNotEmpty()).body
            "POST" -> {
                val body = endpoint.body.mapValues { (_, value) -> substitute(value, values, encodeQuery = false) }
                when (endpoint.bodyType) {
                    "form" -> http.postForm(uri, source = requestManifest, headers = headers, form = body, scopeHeadersToHost = headers.isNotEmpty()).body
                    "json" -> {
                        val jsonBody = buildJsonObject { body.forEach { (key, value) -> put(key, value) } }.toString()
                        http.sendJson("POST", uri, jsonBody, source = requestManifest, headers = headers, scopeHeadersToHost = headers.isNotEmpty()).body
                    }
                    else -> throw SourceFetchException("${manifest.name}: generic.endpoints.$operation has an invalid POST body type")
                }
            }
            else -> throw SourceFetchException("${manifest.name}: unsupported request method for $operation")
        }
    }

    private fun allowedEndpointOrigins(template: String): Set<URI> = buildSet {
        add(URI(base))
        // A pack may declare a fixed API origin different from its page base. Dynamic values
        // never add an origin: `{id}`, `{chapterId}`, and `{url}` cannot redirect credentials or
        // cookies to a host supplied by a source response.
        val normalized = Regex("\\{[A-Za-z]+\\}").replace(template, "placeholder")
        runCatching { URI(normalized) }.getOrNull()?.takeIf { it.host != null }?.let(::add)
    }

    private fun sameOrigin(left: URI, right: URI): Boolean =
        left.scheme.equals(right.scheme, ignoreCase = true) &&
            left.host.equals(right.host, ignoreCase = true) &&
            effectivePort(left) == effectivePort(right)

    private fun effectivePort(uri: URI): Int = when {
        uri.port >= 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun absolute(value: String): String = safeHttpUri(resolveUrl(base, value)).toString()

    private fun imageUrl(value: String): String {
        val resolved = absolute(value)
        val rewritten = spec.rewriteImageUrl(resolved)
        return safeHttpUri(runCatching { URI(rewritten) }.getOrNull()
            ?: throw SourceFetchException("${manifest.name}: image URL rewrite produced an invalid HTTP(S) URL")).toString()
    }

    private fun safeImageUrl(value: String): String? {
        if (isUnresolvedTemplate(value)) return null
        return try {
            imageUrl(value)
        } catch (_: Exception) {
            // Bad or template-backed optional image fields must not abort an otherwise readable list.
            null
        }
    }

    private fun isUnresolvedTemplate(value: String): Boolean = "{{" in value || "}}" in value

    private fun safeHttpUri(uri: URI): URI {
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        if (host.isNullOrBlank() || uri.rawUserInfo != null ||
            !(scheme == "https" || (allowLoopbackHttpForTesting && scheme == "http" && loopback))
        ) throw SourceFetchException("${manifest.name}: generic source URLs must use HTTPS")
        return uri
    }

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

    private fun substitute(template: String, values: Map<String, String>, encodeQuery: Boolean): String =
        Regex("\\{([A-Za-z]+)\\}").replace(template) { match ->
            val key = match.groupValues[1]
            val value = values[key] ?: throw SourceFetchException("${manifest.name}: unknown URL placeholder {$key}")
            if (value.any { Character.isISOControl(it) } || value.split('/', '\\').any { it == ".." }) {
                throw SourceFetchException("${manifest.name}: unsafe value for URL placeholder {$key}")
            }
            if (key == "page" && !value.matches(Regex("[1-9][0-9]{0,8}"))) {
                throw SourceFetchException("${manifest.name}: page placeholder must be a positive integer")
            }
            if (key != "query" && value.startsWith("javascript:", ignoreCase = true)) {
                throw SourceFetchException("${manifest.name}: script URL is not allowed")
            }
            if (key == "id" || key == "chapterId") {
                if (value.contains('?') || value.contains('#')) {
                    throw SourceFetchException("${manifest.name}: query/fragment is not allowed in {$key}")
                }
            }
            if (encodeQuery && key == "query") java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20") else value
        }

    private companion object { const val PAGE_SIZE = 30 }
}

/** Validated, intentionally small source-pack schema. */
data class GenericPackSpec(
    val mode: String,
    val endpoints: Map<String, GenericEndpointSpec>,
    val map: Map<String, String>,
    val headers: Map<String, String>,
    val headerHosts: Set<String>,
    val imageHeaders: Map<String, String>,
    val imageHeaderHosts: Set<String>,
    val fixedToken: GenericFixedToken?,
    val imageReplacements: List<GenericImageReplacement>,
) {
    fun rewriteImageUrl(url: String): String = imageReplacements.fold(url) { current, rule ->
        rule.pattern.matcher(current).replaceAll(rule.replacement)
    }

    companion object {
        private val commonEndpoints = setOf("popular", "latest", "search", "details", "chapters", "pages")
        private val apiRequired = setOf("listPath", "id", "title", "cover", "detailTitle", "chaptersPath", "chapterId", "chapterTitle", "pagesPath", "imageUrl")
        private val htmlRequired = setOf("listItems", "id", "title", "cover", "detailTitle", "chapterItems", "chapterId", "chapterTitle", "pageItems", "imageUrl")
        private val optionalMapping = setOf("latestChapter", "detailCover", "description", "author", "genres", "chapterUrl", "chapterNumber")
        private val allowedPlaceholders = setOf("query", "page", "id", "chapterId", "url")
        private val safeHeaderName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")
        private val forbiddenHeaders = setOf("host", "content-length", "connection", "transfer-encoding", "cookie", "set-cookie", "proxy-authorization")

        fun validate(raw: String, allowLoopbackHttpForTesting: Boolean = false): GenericPackSpec {
            val element = try { Json.parseToJsonElement(raw) } catch (e: Exception) {
                throw IllegalArgumentException("Invalid JSON: ${e.message ?: "parse error"}")
            }
            val root = element as? JsonObject ?: throw IllegalArgumentException("$: must be a JSON object")
            val engine = root["engine"]?.primitiveString()
            if (engine != "generic") return empty()
            if (root["id"]?.primitiveString().isNullOrBlank()) throw IllegalArgumentException("id: required non-empty source id")
            if (root["name"]?.primitiveString().isNullOrBlank()) throw IllegalArgumentException("name: required non-empty source name")
            val config = root["engineConfig"] as? JsonObject ?: throw IllegalArgumentException("engineConfig: required object for generic source")
            val generic = config["generic"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic: required object")
            val mode = generic["mode"]?.primitiveString()
                ?: throw IllegalArgumentException("engineConfig.generic.mode: required string ('api' or 'html')")
            if (mode !in setOf("api", "html")) throw IllegalArgumentException("engineConfig.generic.mode: expected 'api' or 'html', got '$mode'")
            val endpointsObject = generic["endpoints"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic.endpoints: required object")
            val mapObject = generic["mapping"] as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic.mapping: required object")
            val endpoints = endpointsObject.mapValues { (key, value) -> parseEndpoint(key, value) }
            val mapping = mapObject.mapValues { (key, value) ->
                val text = value.primitiveString() ?: throw IllegalArgumentException("engineConfig.generic.mapping.$key: expected a string path/selector")
                text
            }
            for (key in endpoints.keys - commonEndpoints) throw IllegalArgumentException("engineConfig.generic.endpoints.$key: unknown endpoint (use ${commonEndpoints.sorted().joinToString()})")
            val validMapKeys = (if (mode == "api") apiRequired else htmlRequired) + optionalMapping
            for (key in mapping.keys - validMapKeys) throw IllegalArgumentException("engineConfig.generic.mapping.$key: unknown mapping field for mode '$mode'")
            for ((key, endpoint) in endpoints) validatePlaceholders(endpoint, "engineConfig.generic.endpoints.$key")
            for (key in listOf("popular", "latest", "search", "details", "pages")) {
                if (endpoints[key]?.url.isNullOrBlank()) throw IllegalArgumentException("engineConfig.generic.endpoints.$key: required URL template")
            }
            val required = if (mode == "api") apiRequired else htmlRequired
            for (key in required) if (mapping[key].isNullOrBlank()) {
                throw IllegalArgumentException("engineConfig.generic.mapping.$key: required for mode '$mode'")
            }
            if (mode == "api") {
                mapping.forEach { (key, path) -> if (path.isNotBlank()) validatePath(path, "engineConfig.generic.mapping.$key") }
            } else {
                mapping.forEach { (key, rule) -> validateHtmlRule(key, rule) }
            }
            val base = root["baseUrl"]?.primitiveString().orEmpty()
            val baseUri = runCatching { URI(base) }.getOrNull()
            val loopbackBase = baseUri?.host?.lowercase() in setOf("localhost", "127.0.0.1", "::1")
            if (baseUri == null || baseUri.host.isNullOrBlank() || baseUri.rawUserInfo != null ||
                !(baseUri.scheme.equals("https", ignoreCase = true) ||
                    (allowLoopbackHttpForTesting && baseUri.scheme.equals("http", ignoreCase = true) && loopbackBase))
            ) {
                throw IllegalArgumentException("baseUrl: expected an HTTPS URL with a host")
            }
            val headers = parseHeaderBlock(generic["headers"], "engineConfig.generic.headers")
            validateLegacyHeaders(root["headers"])
            val imageHeaders = parseHeaderBlock(generic["imageHeaders"], "engineConfig.generic.imageHeaders")
            val token = parseFixedToken(generic["fixedToken"])
            if (token != null && token.hosts.any { !baseUri.scheme.equals("https", ignoreCase = true) }) {
                throw IllegalArgumentException("engineConfig.generic.fixedToken: token hosts require an HTTPS baseUrl")
            }
            val replacements = parseImageReplacements(generic["imageDomainReplacements"])
            return GenericPackSpec(mode, endpoints, mapping, headers.values, headers.hosts, imageHeaders.values, imageHeaders.hosts, token, replacements)
        }

        fun parse(
            value: JsonElement?,
            baseUrl: String = "https://source.invalid",
            legacyHeaders: Map<String, String> = emptyMap(),
            allowLoopbackHttpForTesting: Boolean = false,
        ): GenericPackSpec {
            val obj = value as? JsonObject ?: throw IllegalArgumentException("engineConfig.generic: required object")
            // Reuse full import validation for stored packs too, including the real base URL and legacy headers.
            val wrapper = JsonObject(buildMap {
                put("id", JsonPrimitive("generic-validation"))
                put("name", JsonPrimitive("Generic source"))
                put("engine", JsonPrimitive("generic"))
                put("baseUrl", JsonPrimitive(baseUrl))
                if (legacyHeaders.isNotEmpty()) {
                    put("headers", JsonObject(legacyHeaders.mapValues { JsonPrimitive(it.value) }))
                }
                put("engineConfig", JsonObject(mapOf("generic" to obj)))
            })
            return validate(wrapper.toString(), allowLoopbackHttpForTesting)
        }

        private fun empty() = GenericPackSpec("", emptyMap(), emptyMap(), emptyMap(), emptySet(), emptyMap(), emptySet(), null, emptyList())

        private fun parseEndpoint(name: String, element: JsonElement): GenericEndpointSpec {
            val path = "engineConfig.generic.endpoints.$name"
            if (element is JsonPrimitive) {
                val url = element.contentOrNull ?: throw IllegalArgumentException("$path: expected a string URL template or request object")
                return GenericEndpointSpec(url)
            }
            val obj = element as? JsonObject ?: throw IllegalArgumentException("$path: expected a string URL template or request object")
            val unknown = obj.keys - setOf("url", "method", "bodyType", "body")
            if (unknown.isNotEmpty()) throw IllegalArgumentException("$path.${unknown.first()}: unknown request field")
            val url = obj["url"]?.primitiveString()?.takeIf(String::isNotBlank)
                ?: throw IllegalArgumentException("$path.url: required non-empty URL template")
            val method = obj["method"]?.primitiveString()?.uppercase() ?: "GET"
            if (method !in setOf("GET", "POST")) throw IllegalArgumentException("$path.method: only GET and POST are supported")
            val bodyType = obj["bodyType"]?.primitiveString()?.lowercase()
            val bodyObject = obj["body"] as? JsonObject
            val body = bodyObject?.mapValues { (key, value) ->
                value.primitiveString() ?: throw IllegalArgumentException("$path.body.$key: expected a string or placeholder template")
            }.orEmpty()
            if (method == "GET" && (bodyType != null || body.isNotEmpty())) throw IllegalArgumentException("$path: GET cannot have a request body")
            if (method == "POST" && bodyType !in setOf("form", "json")) throw IllegalArgumentException("$path.bodyType: POST needs 'form' or 'json'")
            if (method == "POST" && obj["body"] != null && bodyObject == null) throw IllegalArgumentException("$path.body: expected an object")
            return GenericEndpointSpec(url, method, bodyType, body)
        }

        private fun validatePlaceholders(endpoint: GenericEndpointSpec, field: String) {
            fun validate(text: String) {
                Regex("\\{([^{}]+)\\}").findAll(text).forEach { match ->
                    val placeholder = match.groupValues[1]
                    if (placeholder !in allowedPlaceholders) throw IllegalArgumentException("$field: unknown URL/body placeholder {$placeholder}")
                }
                if (Regex("\\{[^{}]*$|^[^{}]*\\}").containsMatchIn(text)) throw IllegalArgumentException("$field: unmatched placeholder brace")
            }
            validate(endpoint.url)
            endpoint.body.forEach { (key, value) -> validate(value) }
        }

        private fun validateHtmlRule(key: String, rule: String) {
            val split = rule.lastIndexOf('@')
            val selector = if (split < 0) rule else rule.substring(0, split)
            val attributes = if (split < 0) emptyList() else rule.substring(split + 1).split('|')
            if (attributes.any { it.isBlank() || (it != "text" && !Regex("[A-Za-z_:][-A-Za-z0-9_:.]*").matches(it)) }) {
                throw IllegalArgumentException("engineConfig.generic.mapping.$key: invalid attribute in '$rule' (use selector@text or selector@href)")
            }
            if (selector.isNotBlank()) try {
                Jsoup.parse("").select(selector)
            } catch (e: Exception) {
                throw IllegalArgumentException("engineConfig.generic.mapping.$key: invalid CSS selector '$selector' (${e.message ?: "selector parse error"})")
            }
        }

        private fun parseHeaderBlock(value: JsonElement?, field: String): HeaderBlock {
            if (value == null) return HeaderBlock(emptyMap(), emptySet())
            val obj = value as? JsonObject ?: throw IllegalArgumentException("$field: expected an object with hosts and values")
            val unknown = obj.keys - setOf("hosts", "values")
            if (unknown.isNotEmpty()) throw IllegalArgumentException("$field.${unknown.first()}: unknown field")
            val hosts = (obj["hosts"] as? JsonArray)?.mapIndexed { index, item ->
                val host = item.primitiveString()?.lowercase() ?: throw IllegalArgumentException("$field.hosts[$index]: expected a hostname")
                if (!isSafeHost(host)) throw IllegalArgumentException("$field.hosts[$index]: expected an exact hostname, not a wildcard or URL")
                host
            }?.toSet().orEmpty()
            val valuesObject = obj["values"] as? JsonObject ?: if (obj["values"] == null) JsonObject(emptyMap()) else throw IllegalArgumentException("$field.values: expected an object")
            val values = valuesObject.mapValues { (name, element) ->
                val headerValue = element.primitiveString() ?: throw IllegalArgumentException("$field.values.$name: expected a string")
                validateHeader(name, headerValue, "$field.values.$name")
                headerValue
            }
            if (values.isNotEmpty() && hosts.isEmpty()) throw IllegalArgumentException("$field.hosts: list the exact HTTPS hosts that may receive these headers")
            return HeaderBlock(values, hosts)
        }

        private fun parseFixedToken(value: JsonElement?): GenericFixedToken? {
            if (value == null) return null
            val field = "engineConfig.generic.fixedToken"
            val obj = value as? JsonObject ?: throw IllegalArgumentException("$field: expected an object")
            val unknown = obj.keys - setOf("header", "value", "hosts")
            if (unknown.isNotEmpty()) throw IllegalArgumentException("$field.${unknown.first()}: unknown field")
            val header = obj["header"]?.primitiveString()?.trim().orEmpty()
            val token = obj["value"]?.primitiveString().orEmpty()
            val hosts = (obj["hosts"] as? JsonArray)?.mapIndexed { index, item ->
                val host = item.primitiveString()?.lowercase() ?: throw IllegalArgumentException("$field.hosts[$index]: expected a hostname")
                if (!isSafeHost(host)) throw IllegalArgumentException("$field.hosts[$index]: expected an exact hostname")
                host
            }?.toSet().orEmpty()
            validateHeader(header, token, "$field.value")
            if (token.isBlank()) throw IllegalArgumentException("$field.value: fixed token cannot be blank")
            if (hosts.isEmpty()) throw IllegalArgumentException("$field.hosts: list each exact HTTPS host allowed to receive the token")
            return GenericFixedToken(header, token, hosts)
        }

        private fun validateLegacyHeaders(value: JsonElement?) {
            if (value == null) return
            val obj = value as? JsonObject ?: throw IllegalArgumentException("headers: expected an object")
            obj.forEach { (name, element) ->
                val text = element.primitiveString() ?: throw IllegalArgumentException("headers.$name: expected a string")
                validateHeader(name, text, "headers.$name")
            }
        }

        private fun isSafeHost(host: String): Boolean =
            host.length in 4..253 && host == host.lowercase() && host.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 && label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
                    label.all { it.isLetterOrDigit() || it == '-' }
            }

        private fun validateHeader(name: String, value: String, field: String) {
            if (!safeHeaderName.matches(name) || name.lowercase() in forbiddenHeaders) {
                throw IllegalArgumentException("$field: invalid or forbidden HTTP header name")
            }
            if (value.length > MAX_HEADER_VALUE || value.any { it == '\r' || it == '\n' || it.code < 0x20 && it != '\t' }) {
                throw IllegalArgumentException("$field: header value is too long or contains control characters")
            }
        }

        private fun parseImageReplacements(value: JsonElement?): List<GenericImageReplacement> {
            if (value == null) return emptyList()
            val array = value as? JsonArray ?: throw IllegalArgumentException("engineConfig.generic.imageDomainReplacements: expected an array")
            if (array.size > MAX_IMAGE_REPLACEMENTS) throw IllegalArgumentException("engineConfig.generic.imageDomainReplacements: at most $MAX_IMAGE_REPLACEMENTS rules are allowed")
            return array.mapIndexed { index, element ->
                val path = "engineConfig.generic.imageDomainReplacements[$index]"
                val obj = element as? JsonObject ?: throw IllegalArgumentException("$path: expected an object")
                val unknown = obj.keys - setOf("pattern", "replacement")
                if (unknown.isNotEmpty()) throw IllegalArgumentException("$path.${unknown.first()}: unknown field")
                val patternText = obj["pattern"]?.primitiveString().orEmpty()
                val replacement = obj["replacement"]?.primitiveString().orEmpty()
                if (patternText.isBlank() || patternText.length > MAX_REGEX_LENGTH) throw IllegalArgumentException("$path.pattern: expected a non-empty regular expression up to $MAX_REGEX_LENGTH characters")
                if (replacement.length > MAX_REPLACEMENT_LENGTH || replacement.any { it == '\r' || it == '\n' }) throw IllegalArgumentException("$path.replacement: replacement is too long or contains a line break")
                val pattern = try { Pattern.compile(patternText) } catch (e: Exception) {
                    throw IllegalArgumentException("$path.pattern: invalid RE2 regular expression (${e.message ?: "compile error"})")
                }
                GenericImageReplacement(patternText, replacement, pattern)
            }
        }

        private fun validatePath(path: String, field: String) {
            if (!path.startsWith("$") || path.contains("..")) throw IllegalArgumentException("$field: expected a simple JSONPath beginning with '$' (for example $.data.items[*])")
            if (!Regex("^\\$(?:\\.[A-Za-z_][A-Za-z0-9_-]*|\\[(?:\\*|[0-9]+)])*$").matches(path)) {
                throw IllegalArgumentException("$field: unsupported JSONPath '$path'; use $.field, [index], or [*]")
            }
        }

        private const val MAX_HEADER_VALUE = 4096
        private const val MAX_IMAGE_REPLACEMENTS = 8
        private const val MAX_REGEX_LENGTH = 256
        private const val MAX_REPLACEMENT_LENGTH = 512
    }
}

data class GenericEndpointSpec(
    val url: String,
    val method: String = "GET",
    val bodyType: String? = null,
    val body: Map<String, String> = emptyMap(),
)

data class GenericFixedToken(val header: String, val value: String, val hosts: Set<String>)

data class GenericImageReplacement internal constructor(
    val patternText: String,
    val replacement: String,
    internal val pattern: Pattern,
)

/** Custom credentials/configured headers stay on explicit HTTPS hosts, never a returned CDN URL. */
internal fun GenericPackSpec.requestHeadersFor(uri: URI, baseUrl: String, legacyHeaders: Map<String, String> = emptyMap()): Map<String, String> {
    if (!uri.scheme.equals("https", ignoreCase = true)) return emptyMap()
    val host = uri.host?.lowercase() ?: return emptyMap()
    val configured = if (host in headerHosts) headers else emptyMap()
    val token = fixedToken?.takeIf { host in it.hosts }?.let { mapOf(it.header to it.value) }.orEmpty()
    val baseHost = runCatching { URI(baseUrl).host?.lowercase() }.getOrNull()
    val legacy = if (host == baseHost) legacyHeaders else emptyMap()
    return legacy + configured + token
}

private data class HeaderBlock(val values: Map<String, String>, val hosts: Set<String>)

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
