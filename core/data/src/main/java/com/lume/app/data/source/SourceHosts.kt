package com.lume.app.data.source

import android.content.Context
import com.lume.app.data.backup.readCapped
import com.lume.app.data.network.AppHttp
import com.lume.app.data.prefs.AppPreferences
import com.lume.app.data.update.SignedMetadataVerifier
import com.lume.app.domain.HostOverrides
import com.lume.app.domain.HostsFile
import com.lume.app.domain.resolvePackUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/**
 * Signed address-only overrides. The exact UTF-8 bytes of `hosts.json` are verified against the
 * pinned offline Ed25519 metadata key before parsing, applying, or caching. A strict JSON
 * key-id/signature envelope accompanies each mirror; the cache keeps both pieces together and
 * replaces them atomically.
 */
class SourceHosts(
    context: Context,
    private val http: AppHttp,
    private val prefs: AppPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cacheFile = File(context.filesDir, "hosts.signed-cache.json")
    private val json = Json { ignoreUnknownKeys = false; isLenient = false; encodeDefaults = true }
    private val cacheJson = Json { ignoreUnknownKeys = false; isLenient = false }
    private val lock = Mutex()
    private val _file = MutableStateFlow(HostsFile())

    /** The last signed and fresh file, before source-specific URL allowlists are applied. */
    val file: StateFlow<HostsFile> = _file.asStateFlow()

    /** A signed override stops applying at expiry even if the app process remains alive. */
    fun currentFile(): HostsFile =
        if (prefs.remoteHosts.value) freshHostsOrEmpty(_file.value, clock() / 1000) else HostsFile()

    /** Clears an expired cache only if it is still the same document whose timer fired. */
    suspend fun expireIfCurrent(configVersion: Long, expiresAt: Long): Boolean = lock.withLock {
        val current = _file.value
        if (current.configVersion != configVersion || current.expiresAt != expiresAt || current.expiresAt > clock() / 1000) {
            return@withLock false
        }
        withContext(Dispatchers.IO) {
            runCatching { cacheFile.delete() }
            _file.value = HostsFile()
        }
        true
    }

    @Volatile
    private var lastAttempt = 0L

    /** Reads the last-known-good signed cache. Invalid, expired or rolled-back caches are ignored. */
    suspend fun loadCached() = withContext(Dispatchers.IO) {
        if (!prefs.remoteHosts.value || !cacheFile.isFile) return@withContext
        runCatching {
            val cacheBytes = cacheFile.inputStream().use { it.readCapped(MAX_CACHE_BYTES.toLong()) }
            val cached = cacheJson.decodeFromString(CachedSignedHosts.serializer(), cacheBytes.decodeToString(throwOnInvalidSequence = true))
            val bytes = Base64.getDecoder().decode(cached.payloadBase64)
            val parsed = verifyAndParse(bytes, cached.signature, clock()) ?: return@runCatching
            val digest = sha256(bytes)
            if (!isHostsVersionAcceptable(parsed.configVersion, digest, prefs.hostsConfigVersion.value, prefs.hostsConfigSha256.value)) return@runCatching
            _file.value = parsed
            rememberVersion(parsed.configVersion, digest)
        }
    }

    /**
     * Downloads and validates a signed document if the last attempt is older than [minAgeMillis].
     * Returns true only after the cache has been atomically replaced and the new document applied.
     */
    suspend fun refresh(minAgeMillis: Long = REFRESH_EVERY): Boolean = lock.withLock {
        if (!prefs.remoteHosts.value) return false
        val now = clock()
        if (now - maxOf(lastAttempt, prefs.hostsFetchedAt.value) < minAgeMillis) return false
        lastAttempt = now
        withContext(Dispatchers.IO) {
            for (url in urls()) {
                val pair = runCatching {
                    val payload = http.getBytes(URI(url), maxBytes = MAX_DOCUMENT_BYTES.toLong(), checkCloudflare = false)
                    val signature = http.getBytes(URI("$url.sig"), maxBytes = MAX_SIGNATURE_BYTES.toLong(), checkCloudflare = false)
                        .decodeToString(throwOnInvalidSequence = true).trim()
                    payload to signature
                }.getOrNull() ?: continue
                val parsed = verifyAndParse(pair.first, pair.second, now) ?: continue
                val digest = sha256(pair.first)
                if (!isHostsVersionAcceptable(parsed.configVersion, digest, prefs.hostsConfigVersion.value, prefs.hostsConfigSha256.value)) continue
                if (!writeCache(pair.first, pair.second)) continue
                rememberVersion(parsed.configVersion, digest)
                prefs.setHostsFetchedAt(now)
                val changed = parsed != _file.value
                _file.value = parsed
                return@withContext changed
            }
            false
        }
    }

    /** Forgets cached content when the user turns the feature off; the monotonic version remains. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        runCatching { cacheFile.delete() }
        _file.value = HostsFile()
    }

    private fun verifyAndParse(payload: ByteArray, signature: String, nowMillis: Long): HostsFile? =
        verifyHostsPayload(payload, signature, nowMillis / 1000)


    private suspend fun rememberVersion(version: Long, digest: String) {
        if (version >= prefs.hostsConfigVersion.value) prefs.setHostsConfig(version, digest)
    }

    private fun writeCache(payload: ByteArray, signature: String): Boolean = runCatching {
        val encoded = cacheJson.encodeToString(
            CachedSignedHosts.serializer(),
            CachedSignedHosts(Base64.getEncoder().encodeToString(payload), signature),
        )
        atomicReplaceFile(cacheFile, encoded.toByteArray(Charsets.UTF_8))
    }.getOrDefault(false)

    private fun urls(): List<String> = listOf(
        HOSTS_DOCUMENT,
        MIRROR,
        resolvePackUrl(prefs.packIndexUrl.value, "hosts.json"),
    ).distinct()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    @Serializable
    private data class CachedSignedHosts(val payloadBase64: String, val signature: String)

    companion object {
        const val REFRESH_EVERY = 6L * 60 * 60 * 1000
        private const val MAX_DOCUMENT_BYTES = 256 * 1024
        private const val MAX_SIGNATURE_BYTES = 2 * 1024
        private const val MAX_CACHE_BYTES = MAX_DOCUMENT_BYTES * 2

        private const val HOSTS_DOCUMENT = "https://raw.githubusercontent.com/jiangnian-3/lume/zh-cn/docs/packs/hosts.json"
        /** GitHub-backed CDN copy of the same signed document; a distribution fallback, not an independent publisher. */
        const val MIRROR = "https://cdn.jsdelivr.net/gh/jiangnian-3/lume@zh-cn/docs/packs/hosts.json"
    }
}

/** Replaces a cache file only after a complete, fsynced sibling file is ready. */
internal fun atomicReplaceFile(target: File, bytes: ByteArray): Boolean = runCatching {
    val parent = target.parentFile ?: return@runCatching false
    if (!parent.exists() && !parent.mkdirs()) return@runCatching false
    val temporary = File(parent, target.name + ".part")
    temporary.outputStream().use { output ->
        output.write(bytes)
        output.fd.sync()
    }
    Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    true
}.getOrDefault(false)

internal fun verifyHostsPayload(
    payload: ByteArray,
    signature: String,
    nowSeconds: Long,
    verifier: (ByteArray, String) -> Boolean = SignedMetadataVerifier::verify,
): HostsFile? {
    if (payload.isEmpty() || payload.size > 256 * 1024 || signature.length > 4096 || !verifier(payload, signature)) return null
    val parsed = runCatching {
        Json { ignoreUnknownKeys = false; isLenient = false }.decodeFromString(
            HostsFile.serializer(), payload.decodeToString(throwOnInvalidSequence = true),
        )
    }.getOrNull() ?: return null
    if (parsed.schemaVersion != HostOverrides.SCHEMA || parsed.configVersion <= 0 ||
        parsed.issuedAt <= 0 || parsed.expiresAt <= parsed.issuedAt ||
        parsed.issuedAt > nowSeconds + 5 * 60 || parsed.expiresAt <= nowSeconds ||
        parsed.sources.size > 256 || parsed.fallbacks.size > 256
    ) return null
    return parsed
}

internal fun freshHostsOrEmpty(file: HostsFile, nowSeconds: Long): HostsFile =
    if (file.configVersion > 0 && file.expiresAt > nowSeconds) file else HostsFile()

/** Test seam for rollback and same-version-content checks. */
internal fun isHostsVersionAcceptable(candidateVersion: Long, candidateSha256: String, highestVersion: Long, highestSha256: String): Boolean =
    candidateVersion > highestVersion ||
        (candidateVersion == highestVersion && (highestSha256.isBlank() || candidateSha256.equals(highestSha256, ignoreCase = true)))
