package com.lume.app.data.update

import android.app.Application
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import com.lume.app.BuildConfig
import com.lume.app.data.backup.readCapped
import com.lume.app.data.network.AppHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException

/** A release on GitHub that is newer than the installed app. */
data class AppRelease(
    val version: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkSize: Long,
    /** The asset's SHA-256 in hex, signed by the release key in the update manifest. */
    val apkSha256: String? = null,
    val versionCode: Long = 0,
    val tag: String = "",
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    /** [manual]: the user asked, so a skipped version is shown too. */
    data class Available(val release: AppRelease, val manual: Boolean = true) : UpdateState

    /** [fraction] is null while the size is unknown. */
    data class Downloading(val release: AppRelease, val fraction: Float?) : UpdateState
    data class ReadyToInstall(val release: AppRelease, val apk: File) : UpdateState
    data class Failed(val message: String, val release: AppRelease? = null) : UpdateState
}

/**
 * Checks the GitHub releases of Lume for a newer version, downloads its APK and hands it to the
 * system installer. Android shows its own confirmation; nothing is installed silently.
 */
class AppUpdater(
    private val app: Application,
    private val http: AppHttp,
    private val scope: CoroutineScope,
    /** This build's flavor (`full`, `manga`, …): only that flavor's APK is offered. */
    private val flavor: String = "full",
    /**
     * The installed version to compare with, or null when the app isn't installed (then any
     * release is offered). Lume's own version by default; the translation add-on passes its own.
     */
    private val currentVersion: () -> String? = { BuildConfig.VERSION_NAME },
    prefsName: String = "app_updates",
    /** Folder under `cache/shared` for the downloaded APK; each updater has its own. */
    private val downloadDir: String = "update",
    /**
     * Null: Lume's own releases (`releases/latest`, tags `v1.2.3`). Set (like `translate-v`): the
     * newest release whose tag starts with it, published apart from Lume and never marked latest.
     */
    private val tagPrefix: String? = null,
    /** Android application id expected in the signed manifest (the optional add-on passes its own). */
    private val packageName: String = app.packageName,
    /** Installed package version code; the signed manifest version code is the rollback gate. */
    private val currentVersionCode: () -> Long = { BuildConfig.VERSION_CODE.toLong() },
) {
    private val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var job: Job? = null

    /** Whether Lume checks for a new version by itself (at most once every few hours). */
    private val _autoCheck = MutableStateFlow(prefs.getBoolean(KEY_AUTO, true))
    val autoCheck: StateFlow<Boolean> = _autoCheck.asStateFlow()

    fun setAutoCheck(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO, enabled) }
        _autoCheck.value = enabled
    }

    /** The version the user chose to skip; its prompt isn't shown again. */
    fun isSkipped(release: AppRelease): Boolean = prefs.getString(KEY_SKIPPED, null) == release.version

    fun skip(release: AppRelease) {
        prefs.edit { putString(KEY_SKIPPED, release.version) }
    }

    /** Called on start: checks when automatic checks are on and the last check is old enough. */
    fun checkOnStart() {
        if (!_autoCheck.value) return
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (System.currentTimeMillis() - last < AUTO_INTERVAL_MS) return
        check(manual = false)
    }

    fun check(manual: Boolean = true) {
        if (job?.isActive == true) return
        _state.value = UpdateState.Checking
        job = scope.launch {
            _state.value = try {
                val release = withContext(Dispatchers.IO) { fetchLatest() }
                prefs.edit { putLong(KEY_LAST_CHECK, System.currentTimeMillis()) }
                val current = currentVersion()
                val currentCode = currentVersionCode()
                if (release != null && (currentCode > 0L && release.versionCode > currentCode || currentCode <= 0L && (current == null || isNewer(release.version, current)))) {
                    UpdateState.Available(release, manual)
                } else UpdateState.UpToDate
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateState.Failed(e.message ?: e.toString())
            }
        }
    }

    fun download(release: AppRelease) {
        val url = release.apkUrl ?: return
        if (job?.isActive == true) return
        _state.value = UpdateState.Downloading(release, null)
        job = scope.launch {
            _state.value = try {
                val apk = withContext(Dispatchers.IO) { downloadApk(url, release) }
                UpdateState.ReadyToInstall(release, apk)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateState.Failed(e.message ?: e.toString(), release)
            }
        }
    }

    /** Back to the found release after a prompt was dismissed, or idle. */
    fun dismiss() {
        if (job?.isActive == true) return
        _state.value = UpdateState.Idle
    }

    /**
     * Opens the system installer for [apk]. When Lume may not install apps yet, opens the
     * setting that allows it instead and returns false; the user comes back and taps again.
     */
    fun install(context: Context, apk: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return true
    }

    private fun fetchLatest(): AppRelease? {
        val prefix = tagPrefix
        val release = if (prefix == null) {
            getJson(LATEST_URL)?.jsonObject
        } else {
            // The tags, not the release list: add-on releases aren't marked latest and can be paged out.
            val refs = getJson("$API_URL/git/matching-refs/tags/$prefix") as? JsonArray ?: return null
            val tag = newestTag(refs.mapNotNull { (it as? JsonObject)?.get("ref")?.let { r -> (r as? JsonPrimitive)?.contentOrNull } }, prefix)
                ?: return null
            getJson("$API_URL/releases/tags/$tag")?.jsonObject
        } ?: return null
        return fetchSignedManifestRelease(release, flavor, prefix, packageName)
    }

    private fun fetchSignedManifestRelease(
        release: JsonObject,
        flavor: String,
        prefix: String?,
        expectedPackage: String,
    ): AppRelease? {
        fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
        if (release["draft"]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true ||
            release["prerelease"]?.let { (it as? JsonPrimitive)?.booleanOrNull } == true
        ) return null
        val tag = release.string("tag_name") ?: return null
        if (prefix != null && !tag.startsWith(prefix)) return null
        val manifestName = if (prefix == null) "lume-updates.json" else "lume-translate-updates.json"
        val assets = (release["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val manifestAsset = assets.firstOrNull { it.string("name") == manifestName } ?: return null
        val signatureAsset = assets.firstOrNull { it.string("name") == "$manifestName.sig" } ?: return null
        val manifestUrl = manifestAsset.string("browser_download_url")?.takeIf(::isTrustedReleaseAssetUrl) ?: return null
        val signatureUrl = signatureAsset.string("browser_download_url")?.takeIf(::isTrustedReleaseAssetUrl) ?: return null
        val manifestBytes = downloadMetadata(manifestUrl, MAX_UPDATE_MANIFEST_BYTES) ?: return null
        val signatureEnvelope = downloadMetadata(signatureUrl, MAX_UPDATE_SIGNATURE_BYTES)?.toString(Charsets.UTF_8)?.trim() ?: return null
        return parseSignedUpdateManifest(
            bytes = manifestBytes,
            signatureEnvelope = signatureEnvelope,
            flavor = flavor,
            tagPrefix = prefix,
            expectedPackage = expectedPackage,
            expectedTag = tag,
            notes = release.string("body").orEmpty(),
            pageUrl = release.string("html_url").orEmpty(),
        )
    }

    private fun downloadMetadata(url: String, maxBytes: Int): ByteArray? {
        if (!isTrustedReleaseAssetUrl(url)) return null
        val request = Request.Builder().url(url).header("User-Agent", "Lume/${BuildConfig.VERSION_NAME}").build()
        return runCatching {
            http.okHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val responseBody = response.body ?: return null
                if (responseBody.contentLength() > maxBytes) return null
                responseBody.byteStream().use { it.readCapped(maxBytes.toLong()) }
            }
        }.getOrNull()
    }


    /** A GitHub API answer, or null for 404 (no release yet). */
    private fun getJson(url: String): JsonElement? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Lume/${BuildConfig.VERSION_NAME}")
            .build()
        http.okHttp.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("GitHub: HTTP ${response.code}")
            return json.parseToJsonElement(response.body?.string().orEmpty())
        }
    }

    private suspend fun downloadApk(url: String, release: AppRelease): File {
        if (!isTrustedApkUrl(url)) throw IOException("Unexpected download address")
        val dir = File(app.cacheDir, "shared/$downloadDir").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "lume-${release.version}-$flavor.apk")
        val part = File(dir, "${target.name}.part")
        val request = Request.Builder().url(url).header("User-Agent", "Lume/${BuildConfig.VERSION_NAME}").build()
        val ctx = kotlin.coroutines.coroutineContext
        http.okHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("Response body is missing")
            val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize.takeIf { it > 0 }
            var read = 0L
            var lastReported = -1
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ctx.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        read += n
                        if (total != null) {
                            val percent = (read * 100 / total).toInt()
                            if (percent != lastReported) {
                                lastReported = percent
                                _state.value = UpdateState.Downloading(release, (read.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }
            // A cut-off or altered file must never reach the installer. Signed manifests require
            // an exact byte count and SHA-256; a missing field is a hard failure, not a fallback.
            if (release.apkSize <= 0L || read != release.apkSize) {
                part.delete()
                throw IOException("The download is incomplete ($read of ${release.apkSize} bytes)")
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (release.apkSha256.isNullOrBlank() || !release.apkSha256.equals(sha, ignoreCase = true)) {
                part.delete()
                throw IOException("The download doesn't match the signed release checksum")
            }
        }
        if (!part.renameTo(target)) throw IOException("Can't save the update")
        return target
    }

    private companion object {
        const val API_URL = "https://api.github.com/repos/jiangnian-3/lume"
        const val LATEST_URL = "$API_URL/releases/latest"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val UPDATE_MANIFEST_SCHEMA = 1L
        const val MAX_UPDATE_MANIFEST_BYTES = 64 * 1024
        const val MAX_UPDATE_SIGNATURE_BYTES = 4096
        const val KEY_AUTO = "auto_check"
        const val KEY_LAST_CHECK = "last_check"
        const val KEY_SKIPPED = "skipped_version"
        const val AUTO_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }
}

internal fun parseSignedUpdateManifest(
    bytes: ByteArray,
    signatureEnvelope: String,
    flavor: String,
    tagPrefix: String?,
    expectedPackage: String,
    expectedTag: String,
    notes: String = "",
    pageUrl: String = "",
    verify: (ByteArray, String) -> Boolean = SignedMetadataVerifier::verify,
): AppRelease? {
    if (bytes.isEmpty() || bytes.size > 64 * 1024 || !verify(bytes, signatureEnvelope)) return null
    val manifest = runCatching {
        kotlinx.serialization.json.Json { ignoreUnknownKeys = false; isLenient = false }
            .parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
    }.getOrNull() ?: return null
    if (manifest.keys != setOf("schemaVersion", "packageName", "tag", "versionName", "versionCode", "assets")) return null
    fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
    if ((manifest["schemaVersion"] as? JsonPrimitive)?.longOrNull != 1L ||
        manifest.string("packageName") != expectedPackage || manifest.string("tag") != expectedTag
    ) return null
    if (tagPrefix != null && !expectedTag.startsWith(tagPrefix)) return null
    val version = manifest.string("versionName") ?: return null
    val expectedVersion = if (tagPrefix == null) expectedTag.removePrefix("v").removePrefix("V") else expectedTag.removePrefix(tagPrefix)
    if (version != expectedVersion) return null
    val versionCode = (manifest["versionCode"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: return null
    val assets = manifest["assets"] as? JsonObject ?: return null
    val allowedFlavors = if (tagPrefix == null) setOf("full", "manga", "ranobe") else setOf("translate")
    if (flavor !in allowedFlavors || assets.keys.any { it !in allowedFlavors } || flavor !in assets) return null
    val asset = assets[flavor] as? JsonObject ?: return null
    if (asset.keys != setOf("name", "url", "size", "sha256")) return null
    val expectedName = if (tagPrefix == null) "lume-$expectedTag-$flavor.apk" else "lume-$expectedTag.apk"
    if (asset.string("name") != expectedName) return null
    val url = asset.string("url")?.takeIf(::isTrustedApkUrl) ?: return null
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    val expectedPath = "/jiangnian-3/lume/releases/download/$expectedTag/$expectedName"
    if (uri.path != expectedPath) return null
    val size = (asset["size"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: return null
    val sha = asset.string("sha256")?.lowercase()?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return null
    return AppRelease(version, notes, pageUrl, url, size, sha, versionCode, expectedTag)
}

/**
 * Builds Lume is published as; each release asset is `lume-v<version>-<flavor>.apk`. `translate`
 * is the optional translation add-on: on Lume releases up to 1.10.0, then on its own
 * `translate-v*` releases as `lume-translate-v<version>.apk`. It stays here so a Lume build never
 * picks an add-on APK.
 */
internal val APP_FLAVORS = setOf("full", "manga", "ranobe", "translate")

/** The flavor an asset name is for, or null for a plain `lume-v<version>.apk` (releases before 1.0). */
internal fun apkFlavor(name: String): String? =
    name.substringBeforeLast('.').substringAfterLast('-').lowercase().takeIf { it in APP_FLAVORS }

/**
 * The APK for [flavor] among the asset [names]: the one named for that flavor. A release from
 * before the flavors (no flavored APK at all) offers its first APK. Never an APK of another
 * flavor, so a manga build can't update itself into a full one or the other way round.
 */
internal fun pickApk(names: List<String>, flavor: String): Int? {
    val apks = names.withIndex().filter { it.value.endsWith(".apk", ignoreCase = true) }
    apks.firstOrNull { apkFlavor(it.value) == flavor.lowercase() }?.let { return it.index }
    return apks.takeIf { list -> list.none { apkFlavor(it.value) != null } }?.firstOrNull()?.index
}

/**
 * The newest tag among GitHub [refs] (`refs/tags/translate-v2.0.0`) that starts with [prefix],
 * by version number; null when there is none.
 */
internal fun newestTag(refs: List<String>, prefix: String): String? =
    refs.map { it.removePrefix("refs/tags/") }
        .filter { it.startsWith(prefix) && it.length > prefix.length && it[prefix.length].isDigit() }
        .reduceOrNull { best, tag -> if (isNewer(tag.removePrefix(prefix), best.removePrefix(prefix))) tag else best }

/**
 * Reads a GitHub release answer for this build's [flavor]. Null for drafts and pre-releases.
 * [tagPrefix] is cut off the tag for the version (`translate-v2.0.0` → `2.0.0`); without it a
 * leading `v` is.
 */
internal fun parseRelease(obj: JsonObject, flavor: String = "full", tagPrefix: String? = null): AppRelease? {
    fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    if ((obj["draft"] as? JsonPrimitive)?.booleanOrNull == true) return null
    if ((obj["prerelease"] as? JsonPrimitive)?.booleanOrNull == true) return null
    val tag = obj.str("tag_name") ?: return null
    if (tagPrefix != null && !tag.startsWith(tagPrefix)) return null
    val assets = (obj["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    val apk = pickApk(assets.map { it.str("name").orEmpty() }, flavor)?.let(assets::get)
    return AppRelease(
        version = if (tagPrefix != null) tag.removePrefix(tagPrefix) else tag.removePrefix("v").removePrefix("V"),
        notes = obj.str("body").orEmpty(),
        pageUrl = obj.str("html_url").orEmpty(),
        apkUrl = apk?.str("browser_download_url"),
        apkSize = (apk?.get("size") as? JsonPrimitive)?.longOrNull ?: 0L,
        // GitHub reports "sha256:<hex>" for assets uploaded since mid-2025.
        apkSha256 = apk?.str("digest")?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
            ?.substringAfter(':')?.takeIf { it.length == 64 },
    )
}

/** Only release assets of Lume's own GitHub repository are downloaded, over HTTPS. */
internal fun isTrustedReleaseAssetUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.host == "github.com" && uri.userInfo == null && uri.port == -1 &&
        uri.query == null && uri.fragment == null &&
        uri.path.orEmpty().startsWith("/jiangnian-3/lume/releases/download/") &&
        uri.path.orEmpty().split('/').none { it == ".." }
}

/** Only an APK asset (not a metadata URL) is a valid install candidate. */
internal fun isTrustedApkUrl(url: String): Boolean =
    isTrustedReleaseAssetUrl(url) && runCatching { java.net.URI(url).path.orEmpty().endsWith(".apk", ignoreCase = true) }.getOrDefault(false)

/**
 * True when [candidate] (like "0.7.5") is a later version than [current]. With equal numbers a
 * final version is later than a pre-release of it ("1.0.0" after "1.0.0-rc1").
 */
internal fun isNewer(candidate: String, current: String): Boolean {
    fun clean(v: String) = v.trim().removePrefix("v")
    fun parts(v: String) = clean(v).substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val a = parts(candidate)
    val b = parts(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return !clean(candidate).contains('-') && clean(current).contains('-')
}
