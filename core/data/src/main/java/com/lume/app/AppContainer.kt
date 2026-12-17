package com.lume.app

import android.app.Application
import androidx.room.Room
import coil3.ImageLoader
import coil3.imageLoader
import com.lume.app.data.backup.BackupRepository
import com.lume.app.data.db.LibraryDao
import com.lume.app.data.db.LumeDatabase
import com.lume.app.data.downloads.DownloadQueue
import com.lume.app.data.downloads.DownloadStore
import com.lume.app.data.library.LibraryChapters
import com.lume.app.data.library.LibraryRepository
import com.lume.app.data.library.LibraryUpdateWorker
import com.lume.app.data.network.AppHttp
import com.lume.app.data.network.ImageReferers
import com.lume.app.data.network.NetworkMonitor
import com.lume.app.data.offline.OfflineTitleCache
import com.lume.app.data.prefs.AppPreferences
import com.lume.app.data.source.LibAuthStore
import com.lume.app.data.source.SourceRegistry
import com.lume.app.data.title.TitleRepository
import com.lume.app.data.tracker.TrackerRegistry
import com.lume.app.data.tracker.TrackerSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Everything the app shares, built once per process. Screens get it through [LocalAppContainer],
 * ViewModels through their constructor, workers and activities through [ContainerOwner.container].
 */
class AppContainer(
    val app: Application,
    /** Crashes saved on the phone (About → "Share log"); built first by the Application so it sees start-up crashes. */
    val crashLog: com.lume.app.data.CrashLog,
    /** The kinds of content this build serves; their engines plug into [sources]. */
    val installedModules: List<com.lume.app.data.source.ContentModule>,
    /** The build flavor (`full`, `manga`, …); the updater offers only that flavor's APK. */
    val buildFlavor: String = "full",
) {
    /**
     * Lives as long as the process. Used for work that must finish even when the screen that
     * started it is gone (for example saving reading progress after Back).
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val http = AppHttp()
    val network = NetworkMonitor(app)
    val imageReferers = ImageReferers()

    val database: LumeDatabase = Room.databaseBuilder(app, LumeDatabase::class.java, "lume.db")
        // Prefer additive migrations; destructive wipes library/download metadata.
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .addMigrations(*LumeDatabase.MIGRATIONS)
        .build()
    val dao: LibraryDao = database.libraryDao()

    // Reads the preferences file once, so every screen's first frame has the stored values.
    // Tracker tokens, site sign-ins and the sync password are encrypted with a Keystore key.
    private val secrets = com.lume.app.data.security.SecretSealer()
    val prefs = AppPreferences(app, appScope, secrets)
    val libAuth = LibAuthStore(app, secrets)
    val serverCredentials = com.lume.app.data.server.ServerCredentialStore(app)
    /** Full text of recent errors (Sources → Error log), kept only on the phone. */
    val errorLog = com.lume.app.data.ErrorLog(app.filesDir.resolve("error_log.json"), appScope)

    val sourceHosts = com.lume.app.data.source.SourceHosts(app, http, prefs)
    val sources = SourceRegistry(app, http, prefs, dao, libAuth, imageReferers, serverCredentials, scope = appScope, errorLog = errorLog, modules = installedModules, hosts = sourceHosts)
    val safStorage = com.lume.app.data.downloads.SafStorage(app)
    val downloads = DownloadStore(app, dao, http, prefs, safStorage, imageReferers)
    val offlineCache = OfflineTitleCache(dao)
    val localImporter = com.lume.app.data.local.LocalImporter(app, installedModules.flatMapTo(mutableSetOf()) { it.localBookExtensions })
    val folderScanner = com.lume.app.data.local.FolderScanner(app, dao, localImporter)
    val libraryChapters =LibraryChapters(database, dao)
    val titles = TitleRepository(sources, offlineCache, libraryChapters, dao)
    val downloadQueue = DownloadQueue(app, dao, downloads, sources, titles, prefs, network)
    /** "Keep chapters ahead": the next unread chapters of recent titles stay downloaded. */
    val keepAhead = com.lume.app.data.downloads.KeepAhead(dao, titles, sources, prefs, network, downloadQueue)
    val backup = BackupRepository(app, dao, sources, prefs, titles, libraryChapters, database = database)
    val trackers = TrackerRegistry(http, dao, prefs)
    val trackerSync = TrackerSync(app, dao, trackers, prefs)
    val similarTitles = com.lume.app.data.similar.SimilarTitlesRepository(http, dao, trackers.anilist, trackers.myAnimeList)
    val crossModeBridge = com.lume.app.data.bridge.CrossModeBridgeRepository(http, dao, sources, titles, prefs, trackers.anilist, trackers.shikimori)
    val titleSources = com.lume.app.data.title.TitleSourceRepository(database, dao, sources, titles, libraryChapters, downloads, prefs)
    val library = LibraryRepository(database, dao, prefs, titles, libraryChapters, trackerSync, titleSources, appScope)
    val readingLists = com.lume.app.data.library.ReadingLists(app, dao, sources, library)
    val libBookmarkImport = com.lume.app.data.library.LibBookmarkImport(app, database, dao, sources, libraryChapters)
    val trackerListImport = com.lume.app.data.tracker.TrackerListImport(dao, sources, trackers, titleSources, titles, library, appScope)
    val updates = com.lume.app.data.update.AppUpdater(app, http, appScope, buildFlavor)
    val sync = com.lume.app.data.sync.SyncRepository(app, database, dao, prefs, library, sources, http)
    val nearby = com.lume.app.data.nearby.NearbyTransfer(app, dao, downloads, offlineCache, titles, library, sources)

    val imageLoader: ImageLoader get() = app.imageLoader

    /** Borders and panels of pages, for cropping, guided view and "Continue" crops. */
    val pageAnalyzer = com.lume.app.data.page.PageAnalyzer(app) { app.imageLoader }

    /** Launcher shortcuts and the home-screen widget for "Continue". */
    val continueReading = com.lume.app.data.continuity.ContinueReading(app, dao, prefs, { app.imageLoader }, appScope)

    /** Bulk AI translation and indexing for novels, registered by the novel module when present. */
    var novelAiBatch: com.lume.app.data.ai.NovelAiBatchController? = null

    /** Hybrid storage (Room metadata + gzipped files) for saved AI chapter translations. */
    val aiTranslations = com.lume.app.data.ai.AiTranslationStore(app, dao)

    /** Background start-up work: sources, download recovery, the library schedule. */
    /**
     * Source addresses from the hosts file: fetched at start (at most every 6 hours), again soon
     * after a host did not answer, and cleared when the setting is turned off.
     */
    private fun watchHosts() {
        http.hostFallback.onHostFailure = {
            appScope.launch(Dispatchers.IO) {
                if (sourceHosts.refresh(HOSTS_RETRY_AFTER)) sources.applyHosts()
            }
        }
        appScope.launch(Dispatchers.IO) {
            var expiryJob: Job? = null
            sourceHosts.file.collect { file ->
                expiryJob?.cancel()
                expiryJob = if (file.configVersion > 0) launch {
                    val expiresAtMillis = if (file.expiresAt > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else file.expiresAt * 1000L
                    delay((expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0L))
                    if (sourceHosts.file.value.configVersion == file.configVersion &&
                        sourceHosts.file.value.expiresAt == file.expiresAt &&
                        System.currentTimeMillis() >= expiresAtMillis
                    ) {
                        // currentFile() is already expired at this point, so this rebuild restores
                        // the bundled addresses before the signed cache is cleared.
                        sources.applyHosts()
                        sourceHosts.expireIfCurrent(file.configVersion, file.expiresAt)
                    }
                } else null
            }
        }
        appScope.launch(Dispatchers.IO) {
            var first = true
            prefs.remoteHosts.collect { on ->
                if (on) {
                    val age = if (first) com.lume.app.data.source.SourceHosts.REFRESH_EVERY else 0L
                    if (sourceHosts.refresh(age)) sources.applyHosts()
                } else if (!first) {
                    sourceHosts.clear()
                    sources.applyHosts()
                }
                first = false
            }
        }
    }

    fun start() {
        installedModules.forEach { it.onStart(this) }
        com.lume.app.domain.ChapterLabels.volume = { com.lume.app.data.locale.appString(com.lume.app.R.string.chapter_volume, it) }
        com.lume.app.domain.ChapterLabels.chapter = { com.lume.app.data.locale.appString(com.lume.app.R.string.chapter_number, it) }
        appScope.launch { prefs.translateChapterLabels.collect { com.lume.app.domain.ChapterLabels.enabled = it } }
        continueReading.start()
        // A mode whose module this build lacks (a backup or sync from a fuller build) falls
        // back to the first installed one; its rows stay in the database, only hidden.
        appScope.launch {
            val installed = installedModules.map { it.kind }
            val active = prefs.activeMode.value
            if (installed.isNotEmpty() && active !in installed) prefs.setActiveMode(installed.first())
        }
        updates.checkOnStart()
        appScope.launch(Dispatchers.IO) {
            prefs.dnsOverHttps.collect { id -> http.dns.use(com.lume.app.data.network.DohProvider.byId(id)) }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching { libAuth.sealStored() }
            sources.load()
            watchHosts()
            val recovered = downloads.recoverFromDisk()
            if (recovered > 0) {
                android.util.Log.i("LumeApp", "Recovered $recovered download(s) from disk")
            }
            runCatching {
                val enriched = downloads.enrichMetadata(sources, offlineCache)
                if (enriched > 0) {
                    android.util.Log.i("LumeApp", "Enriched $enriched download row(s)")
                }
            }
            // After the v8 upgrade: know the chapters of every library title, so the first check
            // reports only chapters that are really new.
            runCatching { libraryChapters.seedFromCache(offlineCache) }
            com.lume.app.data.backup.BackupWorker.schedule(app, prefs.autoBackupDays.value)
            com.lume.app.data.local.FolderScanWorker.schedule(app, prefs.folderScanHours.value)
            com.lume.app.data.sync.SyncWorker.schedule(app, prefs.syncSettings.value)
            com.lume.app.data.sync.SyncWorker.runSoon(app, prefs.syncSettings.value)
            LibraryUpdateWorker.schedule(
                app,
                enabled = prefs.libraryUpdatesEnabled.value,
                intervalHours = prefs.libraryUpdateIntervalHours.value,
                wifiOnly = prefs.libraryUpdateWifiOnly.value,
                chargingOnly = prefs.libraryUpdateRules.value.chargingOnly,
            )
        }
    }
}


/** After a host failed, the hosts file is looked at again, but not more often than this. */
private const val HOSTS_RETRY_AFTER = 15L * 60 * 1000
