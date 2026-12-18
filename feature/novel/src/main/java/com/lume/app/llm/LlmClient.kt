package com.lume.app.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A service that speaks the OpenAI chat-completions API with the user's own key. [baseUrl] is null
 * for [Custom], where the user types it (a local Ollama or LM Studio, another provider).
 */
enum class LlmPreset(
    val id: String,
    val label: String,
    val baseUrl: String?,
    /** Fallback translation model used only before the service's live model list is fetched. */
    val defaultModel: String?,
    /** Fallback indexing/recap model used only before the service's live model list is fetched. */
    val defaultUtilityModel: String?,
    /** Where the user gets a key. */
    val keyUrl: String?,
) {
    OpenRouter(
        "openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
        "google/gemini-2.5-flash",
        "google/gemini-2.5-flash-lite",
        "https://openrouter.ai/keys",
    ),
    OpenAI(
        "openai", "OpenAI", "https://api.openai.com/v1",
        "gpt-4.1-mini",
        "gpt-4.1-nano",
        "https://platform.openai.com/api-keys",
    ),
    DeepSeek(
        "deepseek", "DeepSeek", "https://api.deepseek.com/v1",
        "deepseek-chat",
        "deepseek-chat",
        "https://platform.deepseek.com/api_keys",
    ),
    Gemini(
        "gemini", "Gemini", "https://generativelanguage.googleapis.com/v1beta/openai",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "https://aistudio.google.com/apikey",
    ),
    Custom("custom", "", null, null, null, null),
    ;

    /** A local server usually has no key (though an optional key can still be sent). */
    val needsKey: Boolean get() = this != Custom

    /**
     * The model "Automatic" uses given the service's [available] model ids (null: not checked yet).
     * Picks dynamically from [available] so retired models are never locked in.
     */
    fun autoModel(available: List<String>?): String? = pickModel(available, utility = false)

    /** The fast/low-cost automatic model for chapter indexing and recaps. */
    fun autoUtilityModel(available: List<String>?): String? = pickModel(available, utility = true)

    private fun pickModel(available: List<String>?, utility: Boolean): String? {
        val fallbackDefault = if (utility) defaultUtilityModel ?: defaultModel else defaultModel
        if (available.isNullOrEmpty()) return fallbackDefault
        val ids = available.map { it.trim().removePrefix("models/") }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return fallbackDefault
        val chatIds = ids.filter(::isChatModel).ifEmpty { ids }
        return when (this) {
            Gemini -> pickGeminiModel(chatIds, utility)
            OpenAI -> pickOpenAiModel(chatIds, utility)
            OpenRouter -> pickOpenRouterModel(chatIds, utility)
            DeepSeek -> pickDeepSeekModel(chatIds)
            Custom -> chatIds.first()
        } ?: chatIds.first()
    }

    companion object {
        val DEFAULT = OpenRouter

        fun fromId(id: String?): LlmPreset = entries.firstOrNull { it.id == id } ?: DEFAULT

        /** Parts of model ids that aren't text chat models. */
        private val NOT_CHAT = listOf(
            "audio", "realtime", "transcribe", "tts", "search", "image", "imagen", "veo",
            "embed", "moderation", "whisper", "dall-e", "robotics", "computer-use", "aqa",
            "lyria", "sora", "codex", "babbage", "davinci", "instruct",
        )

        internal fun isChatModel(id: String): Boolean {
            val lower = id.lowercase()
            return NOT_CHAT.none { lower.contains(it) }
        }

        private val GEMINI_VER = Regex("""gemini-(\d+)(?:\.(\d+))?""")
        private val OPENAI_VER = Regex("""gpt-(\d+)(?:\.(\d+))?""")
        private val DEEPSEEK_VER = Regex("""deepseek-(?:chat-)?v(\d+)(?:\.(\d+))?""")
        private val DATED_SUFFIX = Regex("""-\d{4}-\d{2}-\d{2}$|-\d{4}$|-\d{3}$""")

        private fun versionKey(id: String, regex: Regex): Int {
            val m = regex.find(id.lowercase()) ?: return 0
            val major = m.groupValues[1].toIntOrNull() ?: 0
            val minor = m.groupValues[2].toIntOrNull() ?: 0
            return major * 100 + minor
        }

        private fun isStable(id: String): Boolean {
            val lower = id.lowercase()
            return !lower.contains("preview") && !lower.contains("exp") && !lower.contains("thinking") && !DATED_SUFFIX.containsMatchIn(lower)
        }

        private fun pickGeminiModel(chatIds: List<String>, utility: Boolean): String? {
            val gemini = chatIds.filter { it.lowercase().startsWith("gemini-") }.ifEmpty { chatIds }
            return gemini.maxWithOrNull(
                compareBy<String>(
                    { id ->
                        val lower = id.lowercase()
                        val isLite = lower.contains("flash-lite")
                        val isFlash = lower.contains("flash") && !isLite
                        val stable = isStable(lower)
                        if (utility) {
                            when {
                                isLite && stable -> 5
                                isLite -> 4
                                isFlash && stable -> 3
                                isFlash -> 2
                                else -> 1
                            }
                        } else {
                            when {
                                isFlash && stable -> 5
                                isFlash -> 4
                                isLite && stable -> 3
                                isLite -> 2
                                else -> 1
                            }
                        }
                    },
                    { id ->
                        val ver = versionKey(id, GEMINI_VER)
                        // Treat unversioned aliases like "gemini-flash-latest" as current, slightly below explicit higher versions.
                        if (ver == 0 && id.lowercase().contains("latest")) 250 else ver
                    },
                    { id -> if (isStable(id)) 1 else 0 },
                    { id -> -id.length },
                ),
            )
        }

        private fun pickOpenAiModel(chatIds: List<String>, utility: Boolean): String? {
            val gpt = chatIds.filter { it.lowercase().startsWith("gpt-") }.ifEmpty { chatIds }
            return gpt.maxWithOrNull(
                compareBy<String>(
                    { id ->
                        val lower = id.lowercase()
                        val isNano = lower.contains("nano")
                        val isMini = lower.contains("mini") && !isNano
                        val isPro = lower.contains("pro")
                        if (utility) {
                            when {
                                isNano -> 4
                                isMini -> 3
                                !isPro -> 2
                                else -> 1
                            }
                        } else {
                            when {
                                isMini -> 4
                                isNano -> 3
                                !isPro -> 2
                                else -> 1
                            }
                        }
                    },
                    { id -> versionKey(id, OPENAI_VER) },
                    { id -> if (isStable(id)) 1 else 0 },
                    { id -> -id.length },
                ),
            )
        }

        private fun pickOpenRouterModel(chatIds: List<String>, utility: Boolean): String? {
            val paid = chatIds.filter { !it.contains(":free", ignoreCase = true) }.ifEmpty { chatIds }
            fun best(prefix: String, filter: (String) -> Boolean, verRegex: Regex): String? =
                paid.filter { it.startsWith(prefix, ignoreCase = true) && filter(it.lowercase()) }
                    .maxWithOrNull(
                        compareBy<String>(
                            { versionKey(it, verRegex) },
                            { if (isStable(it)) 1 else 0 },
                            { -it.length },
                        ),
                    )
            val deepseek = best("deepseek/", { it.contains("deepseek-v") || it.contains("deepseek-chat") }, DEEPSEEK_VER)
            val geminiFlash = best("google/", { it.contains("gemini-") && it.contains("flash") && !it.contains("lite") }, GEMINI_VER)
            val geminiLite = best("google/", { it.contains("gemini-") && it.contains("flash-lite") }, GEMINI_VER)
            val gptMini = best("openai/", { it.contains("gpt-") && it.contains("mini") }, OPENAI_VER)
            val gptNano = best("openai/", { it.contains("gpt-") && it.contains("nano") }, OPENAI_VER)
            val routerAuto = chatIds.firstOrNull { it == "openrouter/auto" }
            val candidates = if (utility) {
                listOfNotNull(geminiLite, gptNano, deepseek, geminiFlash, gptMini, routerAuto)
            } else {
                listOfNotNull(deepseek, geminiFlash, gptMini, geminiLite, routerAuto)
            }
            return candidates.firstOrNull() ?: chatIds.firstOrNull()
        }

        private fun pickDeepSeekModel(chatIds: List<String>): String? =
            chatIds.firstOrNull { it == "deepseek-chat" }
                ?: chatIds.firstOrNull { it.startsWith("deepseek-", ignoreCase = true) && !it.contains("reasoner", ignoreCase = true) }
                ?: chatIds.firstOrNull()
    }
}

/** Normalizes a user-entered OpenAI-compatible base URL, stripping trailing slashes and endpoint paths. */
internal fun normalizeBaseUrl(raw: String?): String? {
    var url = raw?.trim()?.trimEnd('/') ?: return null
    if (!url.startsWith("http://") && !url.startsWith("https://")) return null
    for (suffix in listOf("/chat/completions", "/models")) {
        if (url.endsWith(suffix, ignoreCase = true)) {
            url = url.dropLast(suffix.length).trimEnd('/')
        }
    }
    return url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
}

/** Everything a request needs; [key] may be blank for a local server. */
data class LlmConfig(val preset: LlmPreset, val baseUrl: String, val model: String, val key: String?) {
    /** Part of cache keys: answers of different services and models aren't mixed. */
    val cacheId: String get() = "${preset.id}:$model"

    companion object {
        /** The config from the saved settings, or null when something needed is missing. */
        fun from(presetId: String?, customUrl: String?, model: String?, keys: Map<String, String>): LlmConfig? {
            val preset = LlmPreset.fromId(presetId)
            val url = normalizeBaseUrl(preset.baseUrl ?: customUrl) ?: return null
            val m = model?.trim()?.removePrefix("models/")?.takeIf { it.isNotEmpty() } ?: preset.defaultModel ?: return null
            val key = keys[preset.id]?.takeIf { it.isNotBlank() }
            if (preset.needsKey && key == null) return null
            return LlmConfig(preset, url, m, key)
        }
    }
}

/** A model the service offers; [promptPrice] and [completionPrice] are dollars per million tokens, when known. */
data class LlmModel(val id: String, val name: String, val promptPrice: Double?, val completionPrice: Double?)

/** What a request is for; usage is totalled per feature. */
enum class AiFeature(val id: String) {
    Translation("translation"),
    Notes("notes"),
    Recap("recap"),
    Summary("summary"),
    Other("other"),
}

/** Tokens a request used, and its cost in dollars when the service reports it (OpenRouter). */
data class LlmUsage(val promptTokens: Long, val completionTokens: Long, val cost: Double?)

/** One chat answer: the text, whether it was cut off by the length limit, and what it used. */
data class LlmAnswer(val content: String, val truncated: Boolean, val usage: LlmUsage? = null)

/**
 * Calls an OpenAI-compatible service. One instance per config; safe to share between coroutines.
 * [onUsage] gets each answer's token use, for the usage totals.
 */
class LlmClient(
    http: OkHttpClient,
    val config: LlmConfig,
    private val onUsage: (suspend (AiFeature, LlmUsage) -> Unit)? = null,
) {
    // Models can take a while to write a long chapter part.
    private val http = http.newBuilder().readTimeout(3, TimeUnit.MINUTES).callTimeout(5, TimeUnit.MINUTES).build()

    /**
     * Sends [system] and [user] and returns the answer, asking for a JSON object when [json] is set.
     * [maxTokens] caps the answer. A busy service (429, 502–504) is asked again up to [retries]
     * times after its `Retry-After`. An optional parameter the service or model refuses (the
     * answer format, a token cap, temperature, reasoning effort) is left out from then on.
     */
    suspend fun chat(
        system: String,
        user: String,
        json: Boolean = true,
        temperature: Double = 0.3,
        maxTokens: Int? = null,
        feature: AiFeature = AiFeature.Other,
        retries: Int = 2,
    ): LlmAnswer = withContext(Dispatchers.IO) {
        val options = ChatOptions(json, temperature, maxTokens)
        val refusedKey = "${config.baseUrl}|${config.model}"
        var httpAttempts = 0
        var ioRetried = false
        var answer: LlmAnswer? = null
        while (answer == null) {
            val dropped = refused[refusedKey].orEmpty()
            val body = chatBody(config.preset, config.model, system, user, options, dropped)
            try {
                answer = post(body)
            } catch (e: ParamsRefused) {
                // Each round drops at least one parameter that was sent, so this ends.
                refused[refusedKey] = dropped + e.params
            } catch (e: ServiceHttpException) {
                if (e.code !in RETRY_CODES || httpAttempts >= retries) throw e
                val backoff = (2_000L * (1 shl httpAttempts)).coerceAtMost(MAX_RETRY_MS)
                httpAttempts++
                delay((e.retryAfterMs ?: backoff).coerceIn(0, MAX_RETRY_MS))
            } catch (e: IOException) {
                if (!isTransientNetworkError(e) || ioRetried) throw e
                ioRetried = true
                delay(2_000L)
            }
        }
        answer.usage?.let { u -> onUsage?.let { runCatching { it(feature, u) } } }
        answer
    }

    /** The service's models, for the picker and the key check; a short wait, as nothing is generated. */
    suspend fun models(): List<LlmModel> = withContext(Dispatchers.IO) {
        val quick = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS).build()
        val request = Request.Builder().url("${config.baseUrl}/models").get().auth().build()
        val primaryError: ServiceHttpException? = try {
            quick.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val parsed = parseModels(body)
                    if (parsed.isNotEmpty() || config.preset != LlmPreset.Gemini) return@withContext parsed
                    null
                } else {
                    val err = llmError(response.code, body)
                    if (err.code in setOf(401, 403)) throw err
                    err
                }
            }
        } catch (e: ServiceHttpException) {
            if (e.code in setOf(401, 403)) throw e
            e
        }
        // Fallback for Google's native models endpoint when the OpenAI-compat /models endpoint fails or is empty.
        if (config.preset == LlmPreset.Gemini && config.key != null) {
            val nativeReq = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
                .get()
                .header("x-goog-api-key", config.key)
                .build()
            val fallback = runCatching {
                quick.newCall(nativeReq).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw llmError(response.code, body)
                    parseModels(body)
                }
            }.getOrNull()
            if (fallback != null) return@withContext fallback
        }
        // Fallback for Ollama servers when /models returns 404.
        if (config.preset == LlmPreset.Custom && primaryError?.code == 404) {
            val tagsUrl = config.baseUrl.removeSuffix("/v1").trimEnd('/') + "/api/tags"
            val tagsReq = Request.Builder().url(tagsUrl).get().auth().build()
            val fallback = runCatching {
                quick.newCall(tagsReq).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) return@runCatching null
                    parseModels(body)
                }
            }.getOrNull()
            if (!fallback.isNullOrEmpty()) return@withContext fallback
        }
        if (primaryError != null) throw primaryError
        emptyList()
    }

    /** OpenRouter only: checks the key (its model list is public) and returns the dollars left, null without a limit. */
    suspend fun openRouterCreditsLeft(): Double? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${config.baseUrl}/key").get().auth().build()
        val quick = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(45, TimeUnit.SECONDS).build()
        quick.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw llmError(response.code, body)
            parseOpenRouterKey(body)
        }
    }

    private fun post(body: String): LlmAnswer {
        val request = Request.Builder()
            .url("${config.baseUrl}/chat/completions")
            .post(body.toRequestBody("application/json".toMediaType()))
            .auth()
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (response.code == 400 || response.code == 422) {
                refusedParams(body, text).takeIf { it.isNotEmpty() }?.let { throw ParamsRefused(it) }
            }
            if (!response.isSuccessful) {
                throw llmError(response.code, text, response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000))
            }
            return parseChat(text)
        }
    }

    private fun Request.Builder.auth(): Request.Builder = apply {
        config.key?.let { header("Authorization", "Bearer $it") }
        if (config.preset == LlmPreset.OpenRouter) {
            // OpenRouter's app attribution headers; they name the app, nothing about the user.
            header("HTTP-Referer", "https://github.com/TheMiracleOfKein/lume")
            header("X-Title", "Lume")
        }
    }

    private fun isTransientNetworkError(e: IOException): Boolean =
        e is java.net.SocketTimeoutException || e is java.net.ConnectException || e is java.io.EOFException

    private class ParamsRefused(val params: Set<String>) : IOException()

    private companion object {
        val RETRY_CODES = setOf(429, 502, 503, 504)
        const val MAX_RETRY_MS = 20_000L

        /** Optional parameters a service or model refused, per base URL and model, for this run of the app. */
        val refused = ConcurrentHashMap<String, Set<String>>()
    }
}

private val json = Json { ignoreUnknownKeys = true }

/** What a request asks for besides the messages. */
internal data class ChatOptions(val json: Boolean, val temperature: Double, val maxTokens: Int?)

/** The optional parameters, most specific names first (a refusal is matched by name in the error text). */
internal val OPTIONAL_PARAMS = listOf(
    "response_format", "max_completion_tokens", "max_tokens", "temperature", "reasoning_effort", "reasoning", "usage",
)

/**
 * The request body. Leaves out the parameters in [dropped], and those the model is known not to
 * take: OpenAI's reasoning models only allow the default temperature and name the cap
 * `max_completion_tokens`. Reasoning effort is set as low as the service allows, since a
 * translation or summary gains little from thinking and pays for every thinking token.
 */
internal fun chatBody(
    preset: LlmPreset,
    model: String,
    system: String,
    user: String,
    options: ChatOptions,
    dropped: Set<String> = emptySet(),
): String = buildJsonObject {
    fun allowed(name: String) = name !in dropped
    put("model", model)
    putJsonArray("messages") {
        addJsonObject { put("role", "system"); put("content", system) }
        addJsonObject { put("role", "user"); put("content", user) }
    }
    val openAiReasoning = preset == LlmPreset.OpenAI && isOpenAiReasoningModel(model)
    if (!openAiReasoning && allowed("temperature")) put("temperature", options.temperature)
    options.maxTokens?.let { cap ->
        val name = if (preset == LlmPreset.OpenAI) "max_completion_tokens" else "max_tokens"
        if (allowed(name)) put(name, cap)
    }
    if (options.json && allowed("response_format")) putJsonObject("response_format") { put("type", "json_object") }
    when (preset) {
        LlmPreset.OpenAI -> if (openAiReasoning && allowed("reasoning_effort")) {
            put("reasoning_effort", if (model.startsWith("gpt-5")) "minimal" else "low")
        }
        LlmPreset.Gemini -> if (isGeminiThinkingModel(model) && allowed("reasoning_effort")) {
            // Flash/Flash-Lite can disable thinking; Pro lowers it.
            put("reasoning_effort", if (model.contains("flash")) "none" else "low")
        }
        LlmPreset.OpenRouter -> {
            // Disable thinking tokens by default so hybrid models don't waste tokens on translation/indexing.
            if (allowed("reasoning")) putJsonObject("reasoning") { put("effort", "none") }
            if (allowed("usage")) putJsonObject("usage") { put("include", true) }
        }
        LlmPreset.DeepSeek, LlmPreset.Custom -> Unit
    }
}.toString()

private fun isOpenAiReasoningModel(model: String): Boolean =
    Regex("""gpt-[5-9].*""").matches(model) || Regex("""o\d.*""").matches(model)

private fun isGeminiThinkingModel(model: String): Boolean {
    val lower = model.lowercase().removePrefix("models/")
    if (!lower.startsWith("gemini-")) return false
    return !lower.startsWith("gemini-1.") && !lower.startsWith("gemini-2.0") && !lower.startsWith("gemini-pro")
}

/** The optional parameters of [body] that the error [text] names, so the request can go again without them. */
internal fun refusedParams(body: String, text: String): Set<String> {
    val sent = runCatching { json.parseToJsonElement(body).jsonObject.keys }.getOrNull() ?: return emptySet()
    val out = LinkedHashSet<String>()
    var rest = text
    for (name in OPTIONAL_PARAMS) {
        if (name !in sent || !rest.contains(name, ignoreCase = true)) continue
        out += name
        // "reasoning_effort" also contains "reasoning": count each mention once.
        rest = rest.replace(name, "", ignoreCase = true)
    }
    return out
}

/** The first choice's text; an answer without one is an error. */
internal fun parseChat(body: String): LlmAnswer {
    val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        ?: throw IOException("The AI service sent an unexpected answer")
    root["error"]?.let { err ->
        val msg = when (err) {
            is JsonObject -> errorMessage(err)
            is JsonPrimitive -> err.contentOrNull?.take(200)
            else -> null
        }
        throw IOException("AI service: ${msg ?: "error"}")
    }
    val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        ?: throw IOException("The AI service sent no answer")
    val content = ((choice["message"] as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val finish = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
    if (content.isBlank() && finish != "length") throw IOException("The AI service sent an empty answer")
    return LlmAnswer(content, truncated = finish == "length", usage = parseUsage(root["usage"] as? JsonObject))
}

private fun parseUsage(usage: JsonObject?): LlmUsage? {
    usage ?: return null
    fun number(key: String) = (usage[key] as? JsonPrimitive)?.let { it.contentOrNull?.toDoubleOrNull() }
    val prompt = number("prompt_tokens")?.toLong() ?: return null
    val completion = number("completion_tokens")?.toLong() ?: 0L
    return LlmUsage(prompt, completion, number("cost")?.takeIf { it >= 0 })
}

internal fun parseModels(body: String): List<LlmModel> {
    val element = runCatching { json.parseToJsonElement(body) }.getOrNull()
        ?: throw IOException("The AI service sent an unexpected model list")
    val items = when (element) {
        is JsonArray -> element
        is JsonObject -> (element["data"] as? JsonArray) ?: (element["models"] as? JsonArray) ?: return emptyList()
        else -> throw IOException("The AI service sent an unexpected model list")
    }
    return items.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        // Native Google /v1beta/models includes embedding/AQA models; keep only ones supporting generateContent.
        val methods = (o["supportedGenerationMethods"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        if (methods != null && "generateContent" !in methods) return@mapNotNull null
        val rawId = (o["id"] as? JsonPrimitive)?.contentOrNull
            ?: (o["model"] as? JsonPrimitive)?.contentOrNull
            ?: (o["name"] as? JsonPrimitive)?.contentOrNull
            ?: return@mapNotNull null
        val id = rawId.trim().removePrefix("models/")
        if (id.isEmpty()) return@mapNotNull null
        val displayName = (o["displayName"] as? JsonPrimitive)?.contentOrNull
            ?: (o["name"] as? JsonPrimitive)?.contentOrNull?.removePrefix("models/")
            ?: id
        val pricing = o["pricing"] as? JsonObject
        // OpenRouter gives dollars per token as strings.
        fun price(key: String) = (pricing?.get(key) as? JsonPrimitive)?.let { it.contentOrNull?.toDoubleOrNull() ?: it.doubleOrNull }
            ?.takeIf { it >= 0 }?.let { it * 1_000_000 }
        LlmModel(id, displayName.trim().ifEmpty { id }, price("prompt"), price("completion"))
    }.distinctBy { it.id }.sortedBy { it.id }
}

private fun errorMessage(error: JsonObject): String? = (error["message"] as? JsonPrimitive)?.contentOrNull?.take(200)

private fun extractErrorDetail(body: String): String? = runCatching {
    val el = json.parseToJsonElement(body)
    val obj = when (el) {
        is JsonObject -> el
        is JsonArray -> el.firstOrNull() as? JsonObject
        else -> null
    } ?: return@runCatching null
    when (val err = obj["error"]) {
        is JsonObject -> errorMessage(err)
        is JsonPrimitive -> err.contentOrNull?.take(200)
        else -> (obj["message"] as? JsonPrimitive)?.contentOrNull?.take(200)
            ?: (obj["detail"] as? JsonPrimitive)?.contentOrNull?.take(200)
    }
}.getOrNull()

/** An error answer of an online service, with its HTTP [code], so callers can tell a refused key from a busy service. */
class ServiceHttpException(val code: Int, message: String, val retryAfterMs: Long? = null) : IOException(message) {
    /** The user can fix it in the settings: the key, the account or the model. */
    val needsSettings: Boolean get() = code in setOf(401, 402, 403, 404, 456)
}

internal fun llmError(code: Int, body: String, retryAfterMs: Long? = null): ServiceHttpException {
    val detail = extractErrorDetail(body)
    val text = when (code) {
        401, 403 -> "The AI service refused the key; check it in Settings → AI and translation"
        402 -> "The AI service account has no credits left"
        404 -> "The AI service doesn't know this model; pick another one"
        408, 504 -> "The AI service took too long; try again"
        429 -> "The AI service is limiting requests right now; try again later"
        else -> "AI service: HTTP $code"
    }
    return ServiceHttpException(code, if (detail != null && code !in setOf(401, 403)) "$text ($detail)" else text, retryAfterMs)
}

/**
 * The JSON object in a model's [text]: as is, inside a ``` fence, or the outermost `{…}` in other
 * text. Throws when there is none.
 */
internal fun extractJsonObject(text: String): JsonObject {
    val trimmed = text.trim()
    runCatching { return json.parseToJsonElement(trimmed).jsonObject }
    val fenced = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(trimmed)?.groupValues?.get(1)
    if (fenced != null) runCatching { return json.parseToJsonElement(fenced.trim()).jsonObject }
    val start = trimmed.indexOf('{')
    val end = trimmed.lastIndexOf('}')
    if (start >= 0 && end > start) runCatching { return json.parseToJsonElement(trimmed.substring(start, end + 1)).jsonObject }
    throw IOException("The AI answer wasn't the expected JSON")
}
