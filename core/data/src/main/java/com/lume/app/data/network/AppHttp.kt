package com.lume.app.data.network

import com.lume.app.data.backup.readCapped
import com.lume.app.R
import com.lume.app.data.locale.appString
import com.lume.app.domain.CloudflareException
import com.lume.app.domain.SourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

data class HttpResult(
    val code: Int,
    val body: String,
    val finalUrl: String,
)

/** Headers supplied for one exact HTTPS origin; a redirect to any other origin loses them. */
data class HostScopedHeaders(val hosts: Set<String>, val names: Set<String>)

internal class HostScopedHeadersInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(restrict(chain.request()))

    internal fun restrict(request: Request): Request {
        val scope = request.tag(HostScopedHeaders::class.java) ?: return request
        val allowed = request.url.isHttps && request.url.host.lowercase() in scope.hosts
        if (allowed) return request
        return request.newBuilder().apply { scope.names.forEach { removeHeader(it) } }.build()
    }
}

/**
 * @param cookieJar defaults to the WebView-shared jar; JVM tests pass [CookieJar.NO_COOKIES]
 *   (OkHttp's Android artifact cannot parse domain cookies off-device).
 */
class AppHttp(private val cookieJar: CookieJar = WebViewCookieJar()) {
    /** Performs an unauthenticated, redirect-free HTTPS probe for a source line. */
    suspend fun probeHttpsLine(host: String, timeoutMillis: Long = 3_000): LineProbeResult {
        val normalized = host.trim().lowercase()
        if (!com.lume.app.domain.HostOverrides.acceptableHost(normalized) || timeoutMillis !in 250..10_000) {
            return LineProbeResult(normalized, reachable = false, statusCode = null, elapsedMillis = null, failure = "invalid line")
        }
        val started = System.nanoTime()
        return try {
            lineProbeClient.newBuilder()
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .build()
                .newCall(Request.Builder().url("https://$normalized/").get().build())
                .await().use { response ->
                val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
                LineProbeResult(
                    host = normalized,
                    reachable = response.code in 200..499 && response.code != 429,
                    statusCode = response.code,
                    elapsedMillis = elapsed,
                    failure = null,
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            LineProbeResult(
                host = normalized,
                reachable = false,
                statusCode = null,
                elapsedMillis = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L),
                failure = failure.javaClass.simpleName,
            )
        }
    }

    private val rateLimiter = HostRateLimitInterceptor()


    /** System DNS or DNS over HTTPS (Settings → Network). */
    val dns = SwitchableDns()

    /** Other addresses to try when a source's host does not answer. */
    val hostFallback = HostFallback()

    @Volatile
    var userAgent: String = DEFAULT_UA
        private set

    /** Servers the user added; they get their sign-in headers and may use plain HTTP. */
    val servers = ServerEndpoints()

    private val serverCookies = ServerCookieJar(cookieJar, servers)

    /** Drops cookies kept for a server's address (it was edited or removed). */
    fun forgetCookies(baseUrl: String) {
        baseUrl.toHttpUrlOrNull()?.let(serverCookies::forget)
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(serverCookies)
        .dns(dns)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(HostFallbackInterceptor(hostFallback))
        .addInterceptor(ImageDecryptInterceptor())
        .addInterceptor(rateLimiter)
        .addInterceptor(RetryInterceptor())
        // Per hop (redirects included): the guard blocks unknown http hosts, the sign-in goes
        // only to the server's own origin. Coil's client is derived from this one.
        .addNetworkInterceptor(CleartextGuardInterceptor(servers))
        .addNetworkInterceptor(ServerAuthInterceptor(servers))
        .addNetworkInterceptor(AppUserAgentInterceptor(APP_UA))
        .addNetworkInterceptor(HostScopedHeadersInterceptor())
        .build()

    val okHttp: OkHttpClient get() = client

    /** Receives every text response body; the live recorder (`-Plume.live.record`) uses it to save fixtures. */
    @Volatile
    var responseTap: ((uri: URI, body: String) -> Unit)? = null

    private val _challengeRequests = MutableSharedFlow<URI>(extraBufferCapacity = 1)
    val challengeRequests: SharedFlow<URI> = _challengeRequests.asSharedFlow()

    private val _networkEpoch = MutableStateFlow(0)
    val networkEpoch: StateFlow<Int> = _networkEpoch.asStateFlow()

    /**
     * Cloudflare binds `cf_clearance` to the User-Agent that solved the challenge, so the
     * challenge WebView, catalogue requests and image loading must all send this same value.
     */
    fun setUserAgent(ua: String) {
        if (ua.isNotBlank()) userAgent = ua
    }

    fun setRateLimit(host: String, permitsPerSecond: Double) = rateLimiter.setLimit(host, permitsPerSecond)

    fun bumpNetworkEpoch() {
        _networkEpoch.value = _networkEpoch.value + 1
    }

    suspend fun requestChallenge(uri: URI) {
        _challengeRequests.emit(uri)
    }

    /** Cookies already live in the WebView store; persist them and retry screens. */
    fun syncWebViewCookies(@Suppress("UNUSED_PARAMETER") url: String) {
        (cookieJar as? WebViewCookieJar)?.flush()
        bumpNetworkEpoch()
    }

    /**
     * Set [followRedirects] to false when the request must remain on its configured origin;
     * redirect responses are then returned to normal HTTP validation instead of followed.
     * Set [retryTransient] to false for a single network attempt.
     */
    suspend fun get(
        uri: URI,
        source: SourceManifest? = null,
        headers: Map<String, String> = emptyMap(),
        checkCloudflare: Boolean = true,
        scopeHeadersToHost: Boolean = false,
        followRedirects: Boolean = true,
        retryTransient: Boolean = true,
    ): HttpResult = execute("GET", uri, source, headers, null, checkCloudflare, scopeHeadersToHost, followRedirects, retryTransient)

    suspend fun postForm(
        uri: URI,
        source: SourceManifest? = null,
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>,
        checkCloudflare: Boolean = true,
        scopeHeadersToHost: Boolean = false,
    ): HttpResult {
        val body = FormBody.Builder().apply {
            form.forEach { (k, v) -> add(k, v) }
        }.build()
        return execute("POST", uri, source, headers, body, checkCloudflare, scopeHeadersToHost)
    }

    /** POST, PUT or PATCH with a JSON [body]; the answer is read as text (it may be empty). */
    suspend fun sendJson(
        method: String,
        uri: URI,
        body: String,
        source: SourceManifest? = null,
        headers: Map<String, String> = emptyMap(),
        scopeHeadersToHost: Boolean = false,
    ): HttpResult {
        require(method == "POST" || method == "PUT" || method == "PATCH") { "Unsupported method: $method" }
        val requestBody = body.toRequestBody("application/json; charset=utf-8".toMediaType())
        return execute(method, uri, source, mapOf("Accept" to "application/json") + headers, requestBody, checkCloudflare = false, scopeHeadersToHost = scopeHeadersToHost)
    }

    suspend fun getBytes(
        uri: URI,
        source: SourceManifest? = null,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = MAX_IMAGE_BYTES,
        checkCloudflare: Boolean = true,
        scopeHeadersToHost: Boolean = false,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(maxBytes > 0)
        val request = buildRequest("GET", uri, source, headers, null, scopeHeadersToHost)
        awaitResponse(request).use { response ->
            if (!response.isSuccessful) {
                val text = runCatching { response.peekBody(16_384).string() }.getOrDefault("")
                validate(response, text, uri, checkCloudflare)
            }
            val body = response.body ?: throw IOException("Response body is missing")
            if (body.contentLength() > maxBytes) throw IOException("Response exceeds $maxBytes bytes")
            body.byteStream().use { it.readCapped(maxBytes) }
        }
    }

    private suspend fun execute(
        method: String,
        uri: URI,
        source: SourceManifest?,
        headers: Map<String, String>,
        body: RequestBody?,
        checkCloudflare: Boolean,
        scopeHeadersToHost: Boolean,
        followRedirects: Boolean = true,
        retryTransient: Boolean = true,
    ): HttpResult = withContext(Dispatchers.IO) {
        val request = buildRequest(method, uri, source, headers, body, scopeHeadersToHost)
        awaitResponse(request, followRedirects, retryTransient).use { response ->
            val text = response.body?.string().orEmpty()
            validate(response, text, uri, checkCloudflare)
            responseTap?.invoke(uri, text)
            HttpResult(response.code, text, response.request.url.toString())
        }
    }

    /** Runs [request]; a network failure of a server the user added gets a message in the app's language. */
    private suspend fun awaitResponse(
        request: Request,
        followRedirects: Boolean = true,
        retryTransient: Boolean = true,
    ): Response =
        try {
            val requestClient = if (followRedirects && retryTransient) client else client.newBuilder().apply {
                this.followRedirects(followRedirects)
                this.followSslRedirects(followRedirects)
                if (!retryTransient) interceptors().removeAll { it is RetryInterceptor }
            }.build()
            requestClient.newCall(request).await()
        } catch (e: IOException) {
            throw serverFailure(request.url, e) ?: e
        }

    private fun serverFailure(url: okhttp3.HttpUrl, e: IOException): IOException? {
        if (e is CleartextBlockedException || !servers.isRegistered(url)) return null
        val host = url.host
        val message = when (e) {
            is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> appString(R.string.server_error_timeout, host)
            is java.net.UnknownHostException -> appString(R.string.server_error_unknown_host, host)
            is java.net.ConnectException, is java.net.NoRouteToHostException -> appString(R.string.server_error_unreachable, host)
            is javax.net.ssl.SSLException -> appString(R.string.server_error_tls, host)
            else -> appString(R.string.server_error_connection, host)
        }
        return ServerConnectionException(message.ifBlank { "Cannot connect to $host" }, e)
    }

    private fun buildRequest(
        method: String,
        uri: URI,
        source: SourceManifest?,
        headers: Map<String, String>,
        body: RequestBody?,
        scopeHeadersToHost: Boolean = false,
    ): Request {
        val builder = Request.Builder().url(uri.toString()).method(
            method,
            if (method == "GET" || method == "HEAD") null else body
                ?: "".toRequestBody("application/x-www-form-urlencoded".toMediaType()),
        )
        builder.header("User-Agent", userAgent)
        builder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        builder.header("Accept-Language", "en-US,en;q=0.9,ru;q=0.8")
        source?.headers?.forEach { (k, v) -> builder.header(k, v) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (scopeHeadersToHost && headers.isNotEmpty() && uri.scheme.equals("https", ignoreCase = true)) {
            val host = uri.host?.lowercase()
            if (!host.isNullOrBlank()) {
                builder.tag(
                    HostScopedHeaders::class.java,
                    HostScopedHeaders(setOf(host), headers.keys.map { it.lowercase() }.toSet()),
                )
            }
        }
        return builder.build()
    }

    /**
     * Only real interactive challenges become [CloudflareException] (→ WebView prompt).
     * Region blocks and auth failures are reported as [SourceHttpException] so the user sees
     * the actual reason instead of a challenge page that can never be solved.
     */
    private fun validate(response: Response, body: String, uri: URI, checkCloudflare: Boolean) {
        val status = response.code
        val server = response.header("Server")
        val mitigated = response.header("cf-mitigated")
        val finalUrl = response.request.url.toString()
        if (mitigated.equals("challenge", ignoreCase = true) ||
            (checkCloudflare && AntiBot.isChallenge(status, server, mitigated, body, finalUrl))
        ) {
            throw CloudflareException(uri)
        }
        if (status !in 200..299) {
            val own = uri.toString().toHttpUrlOrNull()?.let(servers::isRegistered) == true
            throw SourceHttpException(status, uri.toString(), geoBlocked = !own && AntiBot.isGeoBlocked(server, body), ownServer = own)
        }
    }

    companion object {
        const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"

        /** For APIs that challenge browser User-Agents (see [AppUserAgentInterceptor]). */
        val APP_UA = "Lume/${com.lume.app.BuildConfig.VERSION_NAME}"

        /** Kept separate from the app's authenticated client: no cookies, headers or redirects. */
        private val lineProbeClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }
}

/** Suspends on OkHttp's async API so coroutine cancellation cancels the network call. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(
        object : Callback {
            override fun onResponse(call: Call, response: Response) {
                cont.resume(response) { _, _, _ -> response.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }
        },
    )
    cont.invokeOnCancellation { runCatching { cancel() } }
}

class SourceHttpException(
    val code: Int,
    val url: String,
    val geoBlocked: Boolean = false,
    /** The address is a server the user added, so 401 and 403 mean its sign-in was refused. */
    val ownServer: Boolean = false,
) : Exception("HTTP $code: $url") {
    private val host: String get() = runCatching { URI(url).host }.getOrNull() ?: url

    override val message: String
        get() = when {
            geoBlocked -> appString(R.string.error_http_geoblocked, host)
            ownServer && (code == 401 || code == 403) -> appString(R.string.server_error_signin_rejected, host)
            code == 401 || code == 403 -> appString(R.string.error_http_forbidden, host, code)
            code == 404 -> appString(R.string.error_http_not_found, host)
            code == 429 -> appString(R.string.error_http_rate_limited, host)
            code >= 500 -> appString(R.string.error_http_server, host, code)
            else -> appString(R.string.error_http_generic, code, host)
        }.ifBlank { "HTTP $code: $url" }
}

/** Largest image [AppHttp.getBytes] accepts. Long webtoon strips stay well below this. */
internal const val MAX_IMAGE_BYTES = 48L * 1024 * 1024

/** A request to one of the user's servers failed to connect; [message] says why in the app's language. */
class ServerConnectionException(message: String, cause: Throwable) : IOException(message, cause)
