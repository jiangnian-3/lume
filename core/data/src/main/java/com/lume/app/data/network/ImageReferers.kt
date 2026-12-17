package com.lume.app.data.network

import com.lume.app.domain.SourceManifest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Decides which `Referer` an image request needs (many manga CDNs answer 403 without one).
 *
 * Mappings come from three places, most specific first:
 * 1. hosts *learned* from URLs a source actually returned (covers, pages);
 * 2. the registrable domain of each source's `baseUrl`, `apiBase` and `engineConfig.imageHosts`;
 * 3. a few legacy hints for shared CDNs that are hit before any source has loaded.
 */
class ImageReferers {
    private val learned = ConcurrentHashMap<String, String>()
    private val byDomain = ConcurrentHashMap<String, String>()
    /** Explicit per-host headers for generic-pack images; never matched by suffix or root domain. */
    private val imageHeadersByHost = ConcurrentHashMap<String, Map<String, String>>()

    fun register(manifest: SourceManifest) {
        val referer = refererOf(manifest)
        hostOf(manifest.baseUrl)?.let { byDomain.putIfAbsent(rootDomain(it), referer) }
        manifest.configString("apiBase")?.let(::hostOf)?.let { byDomain.putIfAbsent(rootDomain(it), referer) }
        manifest.configString("imageHosts")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach {
            byDomain[rootDomain(it)] = referer
        }
        genericImageHeaders(manifest).orEmpty().forEach { (host, headers) -> imageHeadersByHost[host] = headers }
    }

    /** Remember the host of a URL a source returned, so the reader/cover loader can match it. */
    fun learn(url: String?, manifest: SourceManifest) {
        if (url.isNullOrBlank() || !url.startsWith("http")) return
        val host = hostOf(url) ?: return
        learned.putIfAbsent(host, refererOf(manifest))
    }

    fun refererFor(host: String): String? {
        val h = host.lowercase()
        return learned[h] ?: byDomain[rootDomain(h)] ?: legacyReferer(h)
    }

    /** Only exact HTTPS hosts explicitly named by a generic pack receive these image headers. */
    fun headersFor(host: String): Map<String, String> = imageHeadersByHost[host.lowercase()].orEmpty()

    /**
     * Build the headers for a remote image consistently in Coil and DownloadStore. Generic image
     * headers/fixed tokens are only added for an exact HTTPS host; the caller's referer takes
     * precedence over the learned/source fallback unless the pack explicitly configures one.
     */
    fun requestHeadersForImage(url: String, accept: String, fallbackReferer: String? = null): Map<String, String> {
        val uri = runCatching { URI(url) }.getOrNull() ?: return emptyMap()
        if (!uri.scheme.equals("https", ignoreCase = true)) return emptyMap()
        val host = uri.host?.lowercase() ?: return emptyMap()
        val configured = headersFor(host)
        val configuredReferer = configured.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        val configuredAccept = configured.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value
        val result = linkedMapOf<String, String>()
        (configuredReferer ?: fallbackReferer?.takeIf(String::isNotBlank) ?: refererFor(host))
            ?.takeIf(String::isNotBlank)?.let { result["Referer"] = it }
        (configuredAccept ?: accept.takeIf(String::isNotBlank))?.let { result["Accept"] = it }
        configured.forEach { (name, value) ->
            if (!name.equals("Referer", ignoreCase = true) && !name.equals("Accept", ignoreCase = true)) result[name] = value
        }
        return result
    }

    private fun genericImageHeaders(manifest: SourceManifest): Map<String, Map<String, String>> {
        if (manifest.engine != "generic") return emptyMap()
        val generic = manifest.engineConfig["generic"] as? JsonObject ?: return emptyMap()
        val block = generic["imageHeaders"] as? JsonObject
        val hosts = (block?.get("hosts") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
            ?.filter(::isSafeHost)?.toSet().orEmpty()
        val values = (block?.get("values") as? JsonObject)?.mapNotNull { (name, value) ->
            val text = (value as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if (isSafeHeader(name, text)) name to text else null
        }?.toMap().orEmpty()
        val perHost = hosts.associateWith { values.toMutableMap() }.toMutableMap()
        val token = generic["fixedToken"] as? JsonObject
        val tokenName = (token?.get("header") as? JsonPrimitive)?.contentOrNull
        val tokenValue = (token?.get("value") as? JsonPrimitive)?.contentOrNull
        val tokenHosts = (token?.get("hosts") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
            ?.filter(::isSafeHost)?.toSet().orEmpty()
        if (tokenName != null && tokenValue != null && isSafeHeader(tokenName, tokenValue)) {
            tokenHosts.forEach { host -> perHost.getOrPut(host) { mutableMapOf() }[tokenName] = tokenValue }
        }
        return perHost.mapValues { (_, headers) -> headers.toMap() }.filterValues { it.isNotEmpty() }
    }

    private fun isSafeHeader(name: String, value: String): Boolean =
        name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")) &&
            name.lowercase() !in setOf("host", "content-length", "connection", "transfer-encoding", "cookie", "set-cookie", "proxy-authorization") &&
            value.length <= 4096 && value.none { it == '\r' || it == '\n' || it.code < 0x20 && it != '\t' }

    private fun isSafeHost(host: String): Boolean = host.length in 4..253 && host == host.lowercase() &&
        host.split('.').all { label -> label.isNotEmpty() && label.length <= 63 && label.first().isLetterOrDigit() &&
            label.last().isLetterOrDigit() && label.all { it.isLetterOrDigit() || it == '-' } }

    private fun refererOf(manifest: SourceManifest): String =
        manifest.headers["Referer"] ?: "${manifest.baseUrl.trimEnd('/')}/"

    private fun legacyReferer(h: String): String? = when {
        h.contains("hentaicdn") -> "https://hentailib.me/"
        h.contains("cdnlibs") || h.contains("imglib") || h.contains("imgslib") -> "https://mangalib.me/"
        h.contains("reimg") -> "https://remanga.org/"
        h.contains("mangabuff") -> "https://mangabuff.ru/"
        else -> null
    }

    companion object {
        private fun hostOf(url: String): String? = runCatching { URI(url.trim()).host?.lowercase() }.getOrNull()

        /** `img2.cdn.example.co` → `example.co`; good enough for referer matching. */
        fun rootDomain(host: String): String {
            val parts = host.lowercase().trimEnd('.').split('.')
            return if (parts.size <= 2) parts.joinToString(".") else parts.takeLast(2).joinToString(".")
        }
    }
}
