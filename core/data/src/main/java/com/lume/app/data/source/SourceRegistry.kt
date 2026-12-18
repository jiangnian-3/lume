package com.lume.app.data.source

import android.content.Context
import com.lume.app.R
import com.lume.app.data.db.LibraryDao
import com.lume.app.data.db.SourcePackEntity
import com.lume.app.data.network.AppHttp
import com.lume.app.data.network.ImageReferers
import com.lume.app.data.network.LineProbeResult
import com.lume.app.data.prefs.AppPreferences
import com.lume.app.data.server.ServerAuth
import com.lume.app.data.server.ServerCredentialStore
import com.lume.app.data.server.ServerCredentials
import com.lume.app.domain.CatalogSource
import com.lume.app.domain.MediaKind
import com.lume.app.domain.ComicSource
import com.lume.app.domain.NovelChapter
import com.lume.app.domain.NovelSource
import com.lume.app.domain.requireComic
import com.lume.app.domain.requireNovel
import com.lume.app.domain.Chapter
import com.lume.app.domain.ComicPage
import com.lume.app.domain.FilterList
import com.lume.app.domain.HomeFeed
import com.lume.app.domain.PackEntry
import com.lume.app.domain.HostOverrides
import com.lume.app.domain.HostsFile
import com.lume.app.domain.PackIndex
import com.lume.app.domain.resolvePackUrl
import com.lume.app.domain.withHosts
import com.lume.app.domain.withSettings
import com.lume.app.domain.PagedResult
import com.lume.app.domain.TitleDetails
import com.lume.app.domain.TitleSummary
import com.lume.app.domain.SourceManifest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class SourceRegistry(
    private val context: Context,
    private val http: AppHttp,
    private val prefs: AppPreferences,
    private val dao: LibraryDao,
    private val libAuth: LibAuthStore? = null,
    private val referers: ImageReferers? = null,
    private val credentials: ServerCredentialStore? = null,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    scope: kotlinx.coroutines.CoroutineScope? = null,
    errorLog: com.lume.app.data.ErrorLog? = null,
    private val modules: List<ContentModule>,
    private val hosts: SourceHosts? = null,
) {
    private val bundledIds = mutableSetOf<String>()

    /** Manifests as installed, before per-source settings are merged in. */
    private val baseManifests = java.util.concurrent.ConcurrentHashMap<String, SourceManifest>()
    private val _sources = MutableStateFlow<List<CatalogSource>>(emptyList())
    val sources: StateFlow<List<CatalogSource>> = _sources.asStateFlow()

    val activeSourceId: StateFlow<String?> = prefs.activeSourceId

    /** The last failure of each source, kept across restarts (Sources screen, global search). */
    val health = SourceHealth(
        store = PrefsSourceHealthStore(prefs),
        scope = scope,
        onFailure = errorLog?.let { log ->
            { sourceId, error -> log.record(baseManifests[sourceId]?.name ?: sourceId, error) }
        },
    )

    private val loadedOnce = CompletableDeferred<Unit>()

    /**
     * Suspends until [load] has run once. Background work (library checks, the download queue)
     * can start before `LumeApp` finishes loading sources and would otherwise find none.
     */
    suspend fun awaitLoaded() = loadedOnce.await()

    fun isBundled(id: String): Boolean = id in bundledIds || id == SourceEngines.LOCAL || id == SourceEngines.LOCAL_NOVEL

    /** The hosts file with only what is safe for these sources (see [HostOverrides.sanitize]). */
    private fun activeHosts(): HostsFile {
        val file = hosts?.currentFile() ?: return HostsFile()
        // A Lib sign-in goes to the API host, so a Lib source (or the Lib engines) is held to the
        // trusted domains. An entry is only used for a source already in baseManifests, so its key is known.
        return HostOverrides.sanitize(file) { key ->
            SourceEngines.isLib(baseManifests[key]?.engine ?: key)
        }
    }

    /** Sources with an address of their own (servers, local files) never take one from the hosts file. */
    private fun hostEntry(base: SourceManifest): com.lume.app.domain.HostEntry? {
        if (hosts == null || SourceEngines.isServer(base.engine) || SourceEngines.isLocal(base.engine)) return null
        return HostOverrides.entryFor(activeHosts(), base)
    }

    /**
     * Takes the addresses of the current hosts file: rebuilds the engines whose address changed
     * and tells the HTTP client where to go when a host does not answer.
     */
    suspend fun applyHosts() {
        val active = activeHosts()
        http.hostFallback.set(active.fallbacks)
        val next = _sources.value.toMutableList()
        for (base in baseManifests.values.toList()) {
            if (SourceEngines.isServer(base.engine) || SourceEngines.isLocal(base.engine)) continue
            upsert(next, createEngine(base))
        }
        _sources.value = next
    }

    suspend fun load() {
        hosts?.loadCached()
        http.hostFallback.set(activeHosts().fallbacks)
        runCatching { credentials?.load() }
        try {
            bundledIds.clear()
            baseManifests.clear()
            val loaded = mutableListOf<CatalogSource>()
            val assetNames = context.assets.list("sources").orEmpty().filter { it.endsWith(".json") }
            for (name in assetNames) {
                val raw = context.assets.open("sources/$name").bufferedReader().use { it.readText() }
                val manifest = json.decodeFromString(SourceManifest.serializer(), raw)
                bundledIds += manifest.id
                upsert(loaded, createEngine(manifest))
            }
            bundledIds += SourceEngines.LOCAL
            bundledIds += SourceEngines.LOCAL_NOVEL
            for (pack in dao.allSourcePacks()) {
                runCatching {
                    val manifest = json.decodeFromString(SourceManifest.serializer(), pack.json)
                    // A pack may never replace a built-in source (it would get that source's sign-in).
                    if (manifest.id in bundledIds || !isValidPackId(manifest.id)) return@runCatching
                    // Legacy packs for non-family engines still load if already installed.
                    upsert(loaded, createEngine(manifest))
                }
            }
            for (manifest in listOf(SourceEngines.localManifest, SourceEngines.localNovelManifest)) {
                if (modules.any { manifest.engine in it.engines }) {
                    upsert(loaded, DispatchingSource(buildEngine(manifest, null), health))
                }
            }
            _sources.value = loaded
        } finally {
            // Even a broken bundled manifest must not leave background work waiting forever.
            loadedOnce.complete(Unit)
        }
        val loaded = _sources.value
        for (kind in loaded.map { it.manifest.kind }.distinct()) {
            if (prefs.activeSourceIdOf(kind) == null) {
                resolveActiveSource(loaded, null, kind)?.let { setActive(it.manifest.id) }
            }
        }
    }

    /** Makes [id] the active source of its own reading mode. */
    suspend fun setActive(id: String) {
        prefs.setActiveSourceId(id, sourceById(id)?.manifest?.kind ?: MediaKind.Comics)
    }

    fun sourceById(id: String): CatalogSource? =
        _sources.value.firstOrNull { it.manifest.id == id }

    /**
     * Probe every bundled/installed source line without source credentials or site headers, then
     * persist the fastest responding signed line for each source. Only the configured host and
     * its signed fallback hosts are candidates; arbitrary domains are never tried.
     */
    suspend fun probeAllSourceLines(): Map<String, List<LineProbeResult>> = coroutineScope {
        val linesBySource = _sources.value.mapNotNull { source ->
            val base = baseManifests[source.manifest.id] ?: source.manifest
            val effective = base.withSettings(prefs.sourceSettings.value[base.id]).withHosts(hostEntry(base))
            val candidates = candidateLineHosts(effective)
            if (candidates.isEmpty()) null else source.manifest.id to candidates
        }.toMap()
        val hosts = linesBySource.values.flatten().distinct()
        val gate = Semaphore(MAX_PARALLEL_LINE_PROBES)
        val probes = hosts.map { host ->
            async(Dispatchers.IO) { gate.withPermit { host to http.probeHttpsLine(host, LINE_PROBE_TIMEOUT_MS) } }
        }.awaitAll().toMap()
        val results = linesBySource.mapValues { (_, hostsForSource) -> hostsForSource.mapNotNull(probes::get) }
        for ((sourceId, sourceProbes) in results) {
            val candidates = linesBySource[sourceId].orEmpty()
            val saved = prefs.sourceLine(sourceId)?.lowercase()
            // Keep a still-responsive user's explicit choice; otherwise choose the fastest
            // reachable line. This recovers from a saved route that has stopped responding.
            if (saved != null && sourceProbes.any { it.host == saved && it.reachable }) continue
            val best = sourceProbes.filter(LineProbeResult::reachable)
                .minWithOrNull(compareBy<LineProbeResult> { it.elapsedMillis ?: Long.MAX_VALUE }.thenBy { it.host })
                ?: continue
            selectSourceLine(sourceId, best.host)
        }
        results
    }

    /** Choose a tested line for one source; the selected host is only accepted from its signed list. */
    suspend fun selectSourceLine(sourceId: String, host: String) {
        val base = baseManifests[sourceId] ?: error("Unknown source")
        val effective = base.withSettings(prefs.sourceSettings.value[sourceId]).withHosts(hostEntry(base))
        val candidates = candidateLineHosts(effective)
        val normalized = host.lowercase()
        require(normalized in candidates) { "That line is not configured for this source" }
        if (prefs.sourceLine(sourceId) == normalized) return
        prefs.setSourceLine(sourceId, normalized)
        rebuildSource(base)
    }

    /** Fetches an image through its native source client when a platform does not expose a plain image URL. */
    suspend fun fetchSourceImage(request: NativeSourceImageRequest): ByteArray {
        val source = sourceById(request.sourceId)
            ?: throw com.lume.app.domain.SourceFetchException("Source ${request.sourceId} is no longer available")
        val provider = source as? SourceImageBytes
            ?: throw com.lume.app.domain.SourceFetchException("${source.manifest.name}: source image provider is unavailable")
        return provider.fetchImageBytes(request)
    }

    /**
     * The engine behind a source, without the registry's wrappers. Use it only for
     * engine-specific calls (such as Lib bookmarks); everything else goes through [sourceById].
     */
    fun engineById(id: String): CatalogSource? = sourceById(id)?.unwrapped()

    /** The active source of the current reading mode. */
    suspend fun activeSource(): CatalogSource? {
        val mode = prefs.activeMode.value
        return resolveActiveSource(_sources.value, prefs.activeSourceIdOf(mode), mode)
    }

    /**
     * Install a JSON source pack. Family packs target madara / libsocial / hivetoons; generic
     * packs use validated, declarative API/HTML mappings instead of executable plugins.
     */
    suspend fun importJson(raw: String): SourceManifest {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrElse {
            throw IllegalArgumentException("Invalid JSON: ${it.message ?: "parse error"}")
        } as? kotlinx.serialization.json.JsonObject ?: throw IllegalArgumentException("$: expected a JSON object")
        val engineId = (root["engine"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (engineId == SourceEngines.GENERIC) GenericPackSpec.validate(raw)
        val manifest = try {
            json.decodeFromString(SourceManifest.serializer(), raw)
        } catch (e: Exception) {
            throw IllegalArgumentException("Source pack manifest: ${e.message ?: "missing or invalid field"}")
        }
        if (!SourceEngines.isPackImportable(manifest.engine)) {
            error(SourceEngines.importRejectedMessage(context, manifest.engine))
        }
        if (SourceEngines.isLocal(manifest.id)) {
            error(context.getString(R.string.import_reject_local))
        }
        if (isBundled(manifest.id) || !isValidPackId(manifest.id)) {
            error(context.getString(R.string.import_reject_bundled, manifest.id))
        }
        createEngine(manifest) // validate engine wiring
        dao.upsertSourcePack(
            SourcePackEntity(
                id = manifest.id,
                json = json.encodeToString(SourceManifest.serializer(), manifest),
            ),
        )
        val next = _sources.value.toMutableList()
        upsert(next, createEngine(manifest))
        _sources.value = next
        val kind = sourceById(manifest.id)?.manifest?.kind ?: MediaKind.Comics
        if (prefs.activeSourceIdOf(kind) == null) setActive(manifest.id)
        return manifest
    }

    /**
     * Adds a self-hosted server as a source `server-<uuid>`. It is stored like a pack, with its
     * sign-in in the credential store, never in the manifest.
     */
    suspend fun addServer(engine: String, name: String, url: String, sign: ServerCredentials): SourceManifest {
        require(SourceEngines.isServer(engine)) { "Not a server engine: $engine" }
        val baseUrl = ServerAuth.normalizeUrl(url) ?: error(context.getString(R.string.server_error_url))
        val manifest = ServerAuth.manifest(ServerAuth.newId(), engine, name, baseUrl)
        credentials?.put(manifest.id, sign)
        saveServerManifest(manifest)
        val next = _sources.value.toMutableList()
        upsert(next, createEngine(manifest))
        _sources.value = next
        return manifest
    }

    /** Changes the name, address or sign-in of a server. A blank sign-in keeps the stored one. */
    suspend fun updateServer(id: String, name: String, url: String, sign: ServerCredentials?) {
        val old = baseManifests[id]?.takeIf { ServerAuth.isServerId(id) && SourceEngines.isServer(it.engine) }
            ?: error("Unknown server: $id")
        val baseUrl = ServerAuth.normalizeUrl(url) ?: error(context.getString(R.string.server_error_url))
        val sameOrigin = ServerAuth.sameOrigin(old.baseUrl, baseUrl)
        val stored = credentials?.get(id)
        if (ServerAuth.needsReentry(sign, stored, sameOrigin)) error(context.getString(R.string.server_error_reenter))
        if (baseUrl != old.baseUrl) http.servers.unregister(old.baseUrl)
        // A session cookie from the old sign-in or address must not outlive the edit.
        http.forgetCookies(old.baseUrl)
        http.forgetCookies(baseUrl)
        val manifest = ServerAuth.manifest(id, old.engine, name, baseUrl).copy(engineConfig = old.engineConfig)
        // Typing only the user name keeps the saved password; the sign-in follows the new address.
        ServerAuth.mergeCredentials(sign, stored, sameOrigin)?.let { credentials?.put(id, it) }
        saveServerManifest(manifest)
        val next = _sources.value.toMutableList()
        upsert(next, createEngine(manifest))
        _sources.value = next
    }

    /** The stored sign-in of a server (for the edit dialog), or null. */
    fun serverCredentials(id: String): ServerCredentials? = credentials?.get(id)

    /** The base manifest of a user-added server, or null for any other source. */
    fun serverManifest(id: String): SourceManifest? =
        baseManifests[id]?.takeIf { ServerAuth.isServerId(id) && SourceEngines.isServer(it.engine) }

    private suspend fun saveServerManifest(manifest: SourceManifest) {
        dao.upsertSourcePack(
            SourcePackEntity(id = manifest.id, json = json.encodeToString(SourceManifest.serializer(), manifest)),
        )
    }

    suspend fun importUrl(url: String): SourceManifest {
        val response = http.get(URI(url), checkCloudflare = false)
        return importJson(response.body)
    }

    /** The version of an installed pack, or null when [id] is not installed. */
    fun installedVersion(id: String): String? = baseManifests[id]?.version

    /** Reads the pack catalogue at [url] (defaults to the one in the preferences). */
    suspend fun fetchPackIndex(url: String = prefs.packIndexUrl.value): PackIndex = withContext(Dispatchers.IO) {
        val response = http.get(URI(url), checkCloudflare = false)
        json.decodeFromString(PackIndex.serializer(), response.body)
    }

    suspend fun installPack(indexUrl: String, entry: PackEntry): SourceManifest =
        importUrl(resolvePackUrl(indexUrl, entry.url))

    /** Whether a Pica account is configured in the encrypted credential store. */
    fun hasPicaCredentials(id: String): Boolean =
        credentials?.get(id)?.let { it.username.isNotBlank() && it.password.isNotBlank() } == true

    /** The user name shown in Pica's credential editor; the password is never returned to UI. */
    fun picaUsername(id: String): String = credentials?.get(id)?.username.orEmpty()

    /** Save Pica credentials only in the encrypted credential store, never in source settings. */
    suspend fun setPicaCredentials(id: String, username: String, password: String) {
        val base = baseManifests[id]?.takeIf { it.engine == SourceEngines.PICACOMIC }
            ?: error("Not a PicaComic source")
        val store = credentials ?: error("Secure credential storage is unavailable")
        val cleanUsername = username.trim()
        require(cleanUsername.isNotBlank()) { context.getString(R.string.pica_credentials_required) }
        val existing = store.get(id)
        val cleanPassword = password.takeIf(String::isNotBlank)
            ?: existing?.takeIf { it.username == cleanUsername }?.password.orEmpty()
        require(cleanPassword.isNotBlank()) { context.getString(R.string.pica_credentials_required) }
        store.put(id, ServerCredentials(username = cleanUsername, password = cleanPassword))
        rebuildSource(base)
    }

    /** Forget Pica credentials and close the current in-memory library session. */
    suspend fun clearPicaCredentials(id: String) {
        val base = baseManifests[id]?.takeIf { it.engine == SourceEngines.PICACOMIC }
            ?: error("Not a PicaComic source")
        val store = credentials ?: error("Secure credential storage is unavailable")
        store.remove(id)
        rebuildSource(base)
    }

    private fun candidateLineHosts(manifest: SourceManifest): List<String> {
        val configured = if (manifest.id in bundledIds) {
            manifest.configString("lineHosts").orEmpty().split(',')
                .map(String::trim)
                .filter(::isPublicLineHost)
                .distinct()
        } else {
            emptyList()
        }
        if (configured.isNotEmpty()) return configured.take(MAX_LINE_CANDIDATES)
        val target = manifest.configString("apiBase") ?: manifest.baseUrl
        val primary = runCatching { URI(target).host?.lowercase() }.getOrNull()
            ?.takeIf(::isPublicLineHost) ?: return emptyList()
        return (listOf(primary) + http.hostFallback.alternativesFor(primary))
            .filter(::isPublicLineHost)
            .distinct()
            .take(MAX_LINE_CANDIDATES)
    }

    private fun isPublicLineHost(host: String): Boolean {
        val normalized = host.lowercase()
        return com.lume.app.domain.HostOverrides.acceptableHost(normalized) &&
            normalized != "localhost" && !normalized.endsWith(".localhost") &&
            !normalized.endsWith(".local") && !normalized.endsWith(".internal") &&
            normalized.split('.').any { it.toIntOrNull() == null }
    }

    private fun applySelectedLine(manifest: SourceManifest): SourceManifest {
        val selected = prefs.sourceLine(manifest.id)?.lowercase() ?: return manifest
        val candidates = candidateLineHosts(manifest)
        if (selected !in candidates) return manifest

        // JM and Pica clients manage API domains separately from their public site URL. Pass the
        // selected signed host through engineConfig; other sources need their actual request URL
        // rewritten rather than a decorative lineHost field.
        if (manifest.engine == SourceEngines.JMCOMIC || manifest.engine == SourceEngines.PICACOMIC) {
            val config = manifest.engineConfig.toMutableMap()
            config["lineHost"] = kotlinx.serialization.json.JsonPrimitive(selected)
            return manifest.copy(engineConfig = kotlinx.serialization.json.JsonObject(config))
        }

        val apiBase = manifest.configString("apiBase")
        val target = apiBase ?: manifest.baseUrl
        val targetUrl = target.toHttpUrlOrNull() ?: return manifest
        val currentHost = targetUrl.host.lowercase()
        if (selected == currentHost) return manifest
        val replaced = targetUrl.newBuilder().host(selected).build().toString()
        return if (apiBase != null) {
            val config = manifest.engineConfig.toMutableMap()
            config["apiBase"] = kotlinx.serialization.json.JsonPrimitive(replaced)
            manifest.copy(engineConfig = kotlinx.serialization.json.JsonObject(config))
        } else {
            manifest.copy(baseUrl = replaced)
        }
    }

    private fun rebuildSource(base: SourceManifest) {
        val next = _sources.value.toMutableList()
        upsert(next, createEngine(base))
        _sources.value = next
    }

    /** Rebuilds [id]'s engine after its settings changed. */
    suspend fun saveSettings(id: String, values: Map<String, String>) {
        val base = baseManifests[id]
        // Build first: source-specific settings (for example CopyManga's apiBase) may be invalid.
        // Never persist values that cannot produce a usable replacement engine.
        val replacement = base?.let { createEngine(it, values) }
        try {
            prefs.setSourceSettings(id, values)
        } catch (error: Throwable) {
            replacement?.let(::closeSourceIfPresent)
            throw error
        }
        if (base != null && replacement != null) {
            val next = _sources.value.toMutableList()
            upsert(next, replacement)
            _sources.value = next
        }
    }

    /** Current setting values of [id] (only the ones changed from the defaults are stored). */
    fun settingsOf(id: String): Map<String, String> = prefs.sourceSettings.value[id].orEmpty()

    /**
     * Finds the source and title behind a website link. Bundled sources are asked first, so an
     * imported pack for the same site never wins over the app's own engine.
     */
    fun resolveLink(url: String): Pair<String, String>? {
        val ordered = _sources.value.sortedBy { !isBundled(it.manifest.id) }
        for (source in ordered) {
            if (SourceEngines.isLocal(source.manifest.engine)) continue
            val titleId = runCatching { source.titleIdFromUrl(url) }.getOrNull() ?: continue
            return source.manifest.id to titleId
        }
        return null
    }

    suspend fun remove(id: String) {
        if (id in bundledIds) return
        val oldSource = sourceById(id)
        val removedKind = oldSource?.manifest?.kind
        dao.deleteSourcePack(id)
        closeSourceIfPresent(oldSource)
        baseManifests.remove(id)?.takeIf { SourceEngines.isServer(it.engine) }?.let { server ->
            http.servers.unregister(server.baseUrl)
            http.forgetCookies(server.baseUrl)
            credentials?.remove(id)
        }
        _sources.value = _sources.value.filterNot { it.manifest.id == id }
        val kind = removedKind ?: MediaKind.Comics
        if (prefs.activeSourceIdOf(kind) == id) {
            resolveActiveSource(_sources.value, null, kind)?.let { setActive(it.manifest.id) }
        }
    }

    private fun closeSourceIfPresent(source: CatalogSource?) {
        source ?: return
        runCatching { source.unwrapped() as? AutoCloseable }.getOrNull()?.let { runCatching { it.close() } }
    }

    private fun upsert(list: MutableList<CatalogSource>, source: CatalogSource) {
        list.filter { it.manifest.id == source.manifest.id }.forEach(::closeSourceIfPresent)
        list.removeAll { it.manifest.id == source.manifest.id }
        list += source
    }

    private fun createEngine(
        base: SourceManifest,
        settings: Map<String, String>? = prefs.sourceSettings.value[base.id],
    ): CatalogSource {
        baseManifests[base.id] = base
        val manifest = applySelectedLine(base.withSettings(settings).withHosts(hostEntry(base)))
        referers?.register(manifest)
        // engineConfig.rateLimit = requests/second for the API host (or the site when no apiBase).
        // The Lib sites share one API that refuses bursts, so they get a limit even without one.
        val rateLimit = manifest.configString("rateLimit")?.toDoubleOrNull()
            ?: LIB_API_RATE_LIMIT.takeIf { SourceEngines.isLib(manifest.engine) }
        rateLimit?.let { perSecond ->
            val host = runCatching { URI(manifest.configString("apiBase") ?: manifest.baseUrl).host }.getOrNull()
            if (host != null) http.setRateLimit(host, perSecond)
        }
        val sign = when {
            SourceEngines.isServer(manifest.engine) || manifest.engine == SourceEngines.PICACOMIC -> credentials?.get(manifest.id)
            else -> null
        }
        if (SourceEngines.isServer(manifest.engine)) {
            // The host may now be reached over http and gets the sign-in headers.
            http.servers.register(manifest.baseUrl, ServerAuth.access(manifest.engine, sign))
        }
        val engine = buildEngine(manifest, sign)
        val tracked = if (referers != null) ImageHostTrackingSource(engine, referers) else engine
        return DispatchingSource(tracked, health)
    }

    private fun buildEngine(manifest: SourceManifest, sign: ServerCredentials?): CatalogSource =
        SourceEngines.create(manifest, http, libAuth, sign, context.cacheDir, context, modules)
}

/**
 * Wraps an engine and records which hosts its covers and pages come from, so the shared image
 * loader can attach the right `Referer` (see [ImageReferers]).
 */
internal class ImageHostTrackingSource(
    private val delegate: CatalogSource,
    private val referers: ImageReferers,
) : CatalogSource by delegate, ComicSource, NovelSource, SourceImageBytes, WrappingSource {
    override val inner: CatalogSource get() = delegate

    private fun learn(url: String?) = referers.learn(url, delegate.manifest)

    private fun PagedResult<TitleSummary>.learned() = also { result -> result.items.forEach { learn(it.coverUrl) } }

    override suspend fun getHome(): HomeFeed = delegate.getHome().also { feed ->
        (feed.spotlight + feed.latest).forEach { learn(it.coverUrl) }
    }

    override suspend fun getLatest(page: Int) = delegate.getLatest(page).learned()
    override suspend fun getPopular(page: Int) = delegate.getPopular(page).learned()

    override suspend fun search(query: String, page: Int, filters: FilterList) =
        delegate.search(query, page, filters).learned()

    override suspend fun getTitle(id: String): TitleDetails = delegate.getTitle(id).also { learn(it.coverUrl) }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> =
        delegate.requireComic().getPages(chapter).also { pages -> pages.firstOrNull()?.let { learn(it.imageUrl) } }

    override suspend fun fetchImageBytes(request: NativeSourceImageRequest): ByteArray {
        if (request is NativeSourceImageRequest.RemoteImage) learn(request.imageUrl)
        return (delegate as? SourceImageBytes)?.fetchImageBytes(request)
            ?: throw com.lume.app.domain.SourceFetchException("${delegate.manifest.name}: source image provider is unavailable")
    }

    override suspend fun getChapterText(chapter: Chapter): NovelChapter = delegate.requireNovel().getChapterText(chapter)
}

/**
 * Runs every network/parse call of a source on [Dispatchers.IO]. Engines call `AppHttp.execute`
 * and then parse JSON / HTML in the caller's context, which for screens was the main thread —
 * right in the middle of screen transitions. One wrapper covers every engine.
 */
internal class DispatchingSource(
    private val delegate: CatalogSource,
    private val health: SourceHealth,
) : CatalogSource by delegate, ComicSource, NovelSource, SourceImageBytes, WrappingSource {
    override val inner: CatalogSource get() = delegate

    /** On [Dispatchers.IO], with the outcome recorded for the Sources screen. */
    private suspend fun <T> io(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { health.track(delegate.manifest.id, block) }

    override suspend fun getHome(): HomeFeed = io { delegate.getHome() }
    override suspend fun getLatest(page: Int) = io { delegate.getLatest(page) }
    override suspend fun getPopular(page: Int) = io { delegate.getPopular(page) }

    override suspend fun search(query: String, page: Int, filters: FilterList) =
        io { delegate.search(query, page, filters) }

    override suspend fun loadFilters(): FilterList = withContext(Dispatchers.IO) { delegate.loadFilters() }

    override suspend fun getTitle(id: String): TitleDetails = io { delegate.getTitle(id) }
    override suspend fun getChapters(titleId: String): List<Chapter> =
        io {
            // Russian-only labels in the app language (Settings → General).
            localizedChapters(delegate.manifest.kind, delegate.getChapters(titleId))
        }

    override suspend fun getPages(chapter: Chapter): List<ComicPage> = io { delegate.requireComic().getPages(chapter) }

    override suspend fun fetchImageBytes(request: NativeSourceImageRequest): ByteArray = io {
        (delegate as? SourceImageBytes)?.fetchImageBytes(request)
            ?: throw com.lume.app.domain.SourceFetchException("${delegate.manifest.name}: source image provider is unavailable")
    }

    override suspend fun getChapterText(chapter: Chapter): NovelChapter = io { delegate.requireNovel().getChapterText(chapter) }
}

/** A registry wrapper around an engine; [unwrapped] peels them off to reach the engine itself. */
internal interface WrappingSource {
    val inner: CatalogSource
}

internal fun CatalogSource.unwrapped(): CatalogSource {
    var current = this
    while (current is WrappingSource) current = current.inner
    return current
}

/**
 * Ids an imported pack may use: letters, digits, `-` and `_`, up to 64 characters. The id names
 * the source's download folder and its stored settings, so dots and slashes are not allowed.
 */
internal fun isValidPackId(id: String): Boolean = id.length in 1..64 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

/** Requests per second to the shared MangaLib-family API: one every half second. */
internal const val LIB_API_RATE_LIMIT = 2.0
private const val MAX_LINE_CANDIDATES = 6
private const val MAX_PARALLEL_LINE_PROBES = 3
private const val LINE_PROBE_TIMEOUT_MS = 3_000L

/**
 * Comics chapters get the app language's "Ch. N" for Russian labels. A book's own headings
 * ("Глава 1", "Part 3") are shown as written, so novels are left alone.
 */
internal fun localizedChapters(kind: MediaKind, chapters: List<Chapter>): List<Chapter> {
    if (kind != MediaKind.Comics) return chapters
    return chapters.map { ch ->
        val label = com.lume.app.domain.ChapterLabels.localize(ch.title)
        if (label == ch.title) ch else ch.copy(title = label)
    }
}
