package com.lume.app.data.network

import com.lume.app.domain.SourceManifest
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.CookieJar
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI

class NetworkSupportTest {
    @Test
    fun cloudflareChallengeIsDetected() {
        val body = "<html><head><title>Just a moment...</title></head><body>challenge-platform</body></html>"
        assertTrue(AntiBot.isChallenge(403, "cloudflare", null, body))
        assertTrue(AntiBot.isChallenge(200, "nginx", "challenge", ""))
    }

    @Test
    fun plainForbiddenIsNotAChallenge() {
        // e.g. api.cdnlibs.org region block: Google-style 403 page, no challenge markers.
        val body = "<title>Error 403</title> 403 - Forbidden. That’s an error."
        assertFalse(AntiBot.isChallenge(403, "Google Frontend", null, body))
        assertFalse(AntiBot.isChallenge(403, "cloudflare", null, """{"message":"Unauthenticated."}"""))
    }

    @Test
    fun ddosGuardGeoBlockIsNotSolvable() {
        val body = """<title>DDoS-Guard</title><link rel="stylesheet" href="/.well-known/ddos-guard/geoblocked.css">"""
        assertFalse(AntiBot.isChallenge(403, "ddos-guard", null, body))
        assertTrue(AntiBot.isGeoBlocked("ddos-guard", body))
        assertTrue(AntiBot.isChallenge(403, "ddos-guard", null, "<title>DDoS-Guard</title> checking browser"))
    }

    @Test
    fun customGateRedirectIsDetected() {
        val gateBody = """<!DOCTYPE html><html><head><title></title></head><body><script>var targetUrl = "/"; var w = navigator.webdriver===true;</script></body></html>"""
        assertTrue(AntiBot.isChallenge(404, "nginx", null, gateBody, "https://com-x.life/_c?t=abc&u=%2F"))
        assertFalse(AntiBot.isChallenge(404, "nginx", null, "<html><body>Not found</body></html>", "https://com-x.life/missing.html"))
        assertFalse(AntiBot.isChallenge(404, "nginx", null, "<html><body>Not found</body></html>", "https://com-x.life/_c?t=abc"))
        assertTrue(AntiBot.isChallengeUrl("https://com-x.life/_c?t=abc&u=%2F"))
        assertFalse(AntiBot.isChallengeUrl("https://com-x.life/"))
    }

    @Test
    fun refererComesFromSourceDomainsAndLearnedHosts() {
        val referers = ImageReferers()
        val asura = SourceManifest(
            id = "asura",
            name = "Asura",
            engine = "asura",
            baseUrl = "https://asurascans.com",
            headers = mapOf("Referer" to "https://asurascans.com/"),
        )
        referers.register(asura)
        assertEquals("https://asurascans.com/", referers.refererFor("cdn.asurascans.com"))
        assertNull(referers.refererFor("example.org"))
        referers.learn("https://img.unrelated-cdn.net/a.webp", asura)
        assertEquals("https://asurascans.com/", referers.refererFor("img.unrelated-cdn.net"))
        assertEquals("https://hentailib.me/", referers.refererFor("img2h.hentaicdn.org"))
    }

    @Test
    fun genericImageHeadersAreExactHostScopedAndBuiltForDownloads() {
        val referers = ImageReferers()
        val manifest = SourceManifest(
            id = "generic", name = "Generic", engine = "generic", baseUrl = "https://source.example",
            engineConfig = Json.parseToJsonElement("""{"generic":{"mode":"html","imageHeaders":{"hosts":["img.source.example"],"values":{"Referer":"https://images.source.example/","X-Image-Token":"demo"}},"fixedToken":{"header":"X-Fixed-Token","value":"fixed-demo","hosts":["img.source.example"]}}}""").jsonObject,
        )
        referers.register(manifest)
        assertEquals("demo", referers.headersFor("img.source.example")["X-Image-Token"])
        assertTrue(referers.headersFor("other.source.example").isEmpty())
        val downloadHeaders = referers.requestHeadersForImage(
            "https://img.source.example/chapter/1.jpg", "image/*,*/*;q=0.8", fallbackReferer = "https://source.example/",
        )
        assertEquals("https://images.source.example/", downloadHeaders["Referer"])
        assertEquals("fixed-demo", downloadHeaders["X-Fixed-Token"])
        assertEquals("image/*,*/*;q=0.8", downloadHeaders["Accept"])
        assertTrue(referers.requestHeadersForImage("http://img.source.example/chapter/1.jpg", "image/*").isEmpty())
        assertTrue(referers.requestHeadersForImage("https://other.source.example/1.jpg", "image/*").keys.none { it.startsWith("X-") })
    }

    @Test
    fun scopedHeadersAreRemovedWhenTheRequestLeavesItsExactHttpsHost() {
        val scope = HostScopedHeaders(setOf("api.example.org"), setOf("x-api-token", "referer"))
        val initial = Request.Builder()
            .url("https://api.example.org/start")
            .header("X-Api-Token", "secret")
            .header("Referer", "https://api.example.org/")
            .tag(HostScopedHeaders::class.java, scope)
            .build()
        val interceptor = HostScopedHeadersInterceptor()
        assertEquals("secret", interceptor.restrict(initial).header("X-Api-Token"))
        assertNull(interceptor.restrict(initial.newBuilder().url("https://cdn.example.org/file").build()).header("X-Api-Token"))
        assertNull(interceptor.restrict(initial.newBuilder().url("https://cdn.example.org/file").build()).header("Referer"))
        assertNull(interceptor.restrict(initial.newBuilder().url("http://api.example.org/cleartext").build()).header("X-Api-Token"))
        assertNull(interceptor.restrict(initial.newBuilder().url("http://api.example.org/cleartext").build()).header("Referer"))
    }

    @Test
    fun getBytesStopsAfterTheConfiguredMaximumForChunkedMetadata() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oversized") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(ByteArray(128) { 65 }) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val http = AppHttp(CookieJar.NO_COOKIES)
            assertTrue(http.servers.register(base))
            val failure = runCatching { http.getBytes(URI("$base/oversized"), maxBytes = 8) }.exceptionOrNull()
            assertTrue("expected bounded read to throw IOException, got $failure", failure is IOException)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rootDomainUsesTheLastTwoLabels() {
        assertEquals("mangadex.org", ImageReferers.rootDomain("uploads.mangadex.org"))
        assertEquals("example.com", ImageReferers.rootDomain("example.com"))
    }
}
