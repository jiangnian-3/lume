package com.lume.app

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.lume.app.data.network.HostScopedHeaders
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

class LumeApp : Application(), SingletonImageLoader.Factory, ContainerOwner {
    override lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        AppContextHolder.context = this
        // First, so a crash while the container is built is saved too.
        val crashLog = com.lume.app.data.CrashLog.forApp(this).also { it.install() }
        container = AppContainer(this, crashLog, InstalledModules.modules, InstalledModules.FLAVOR)
        // Per-app language: empty list = follow system (see AppLanguage.SYSTEM).
        runCatching {
            com.lume.app.data.locale.AppLocaleController.applyStoredTag(container.prefs.appLanguage.value)
        }
        container.start()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val http = container.http
        val imageReferers = container.imageReferers
        val client: OkHttpClient = http.okHttp.newBuilder()
            .addInterceptor { chain ->
                val original = chain.request()
                // Same UA as catalogue requests and the challenge WebView (cf_clearance is UA-bound).
                val builder = original.newBuilder()
                    .header("User-Agent", http.userAgent)
                    .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                if (original.url.isHttps) {
                    val scopedHeaders = imageReferers.headersFor(original.url.host)
                    val imageHeaders = imageReferers.requestHeadersForImage(
                        original.url.toString(),
                        "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
                        original.header("Referer"),
                    )
                    imageHeaders.forEach { (name, value) ->
                        if (original.header(name).isNullOrBlank()) builder.header(name, value)
                    }
                    builder.tag(
                        HostScopedHeaders::class.java,
                        HostScopedHeaders(
                            setOf(original.url.host.lowercase()),
                            (scopedHeaders.keys + "Referer").map { it.lowercase() }.toSet(),
                        ),
                    )
                }
                chain.proceed(builder.build())
            }
            .build()
        val app: Context = this
        return ImageLoader.Builder(app)
            .components {
                InstalledModules.addImageComponents(this)
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
            }
            .crossfade(true)
            .memoryCache { MemoryCache.Builder().maxSizePercent(app, 0.25).build() }
            .diskCache {
                // Coil 3 writes its entries differently: start a new folder and drop Coil 2's.
                cacheDir.resolve(LEGACY_IMAGE_CACHE).takeIf { it.exists() }?.deleteRecursively()
                DiskCache.Builder()
                    .directory(cacheDir.resolve(IMAGE_CACHE).toOkioPath())
                    .maxSizeBytes(150L * 1024 * 1024)
                    .build()
            }
            .build()
    }

    companion object {
        private const val IMAGE_CACHE = "image_cache_v3"
        private const val LEGACY_IMAGE_CACHE = "image_cache"
    }
}
