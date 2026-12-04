package com.znyh.muti.ox.tv.desktop

import com.sun.net.httpserver.HttpServer
import com.znyh.muti.ox.tv.site.MediaRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xml.sax.SAXParseException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaRelayTest {
    @Test
    fun preservesPlaybackHeadersAndParametersOnCatVodProxyUrls() {
        val client = OkHttpClient()
        MediaRelay(DesktopNetwork()).use { relay ->
            relay.siteProxy = { site, params ->
                val correct = site == "fixture" && params["do"] == "custom" &&
                    params["id"] == "a+b" && params["cookie"] == "auth=fixture" &&
                    params["referer"] == "https://fixture.test/page" && params["range"] == "bytes=1-2"
                if (correct) arrayOf(206, "video/mp4", byteArrayOf(7, 8).inputStream())
                else arrayOf(400, "text/plain", "unexpected proxy arguments".byteInputStream())
            }
            val alias = relay.catVodProxyUrl("origin", "do=custom&siteKey=fixture&id=a%2Bb")
            val url = relay.open(MediaRequest(alias, mapOf(
                "Cookie" to "auth=fixture", "Referer" to "https://fixture.test/page",
            )), null)
            assertFalse(url.contains("auth=fixture"))
            assertFalse(url.contains("fixture.test"))
            client.newCall(Request.Builder().url(url).header("Range", "bytes=1-2").build()).execute().use {
                assertEquals(206, it.code)
                assertEquals(listOf<Byte>(7, 8), it.body.bytes().toList())
            }
        }
    }

    @Test
    fun relaysDashTemplatesAndRangesWithSameOriginCredentials() {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${upstream.address.port}"
        val external = "http://localhost:${upstream.address.port}"
        val manifest = """
            <?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
              <BaseURL>assets/</BaseURL>
              <Period><AdaptationSet><Representation id="hd">
                <SegmentTemplate initialization="init.mp4"
                    media="/cdn/${'$'}RepresentationID${'$'}/${'$'}Number%05d${'$'}.m4s?sig=a%2Bb&amp;x=2"/>
                <SegmentList><SegmentURL media="$external/public.m4s"/></SegmentList>
              </Representation></AdaptationSet></Period>
            </MPD>
        """.trimIndent()
        upstream.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val auth = it.requestHeaders.getFirst("Authorization")
                val cookie = it.requestHeaders.getFirst("Cookie").orEmpty()
                val range = it.requestHeaders.getFirst("Range")
                val valid = when (path) {
                    "/redirect", "/vod/index" -> auth == "Bearer fixture"
                    "/vod/assets/init.mp4" -> auth == "Bearer fixture" && "stream=continued" in cookie
                    "/cdn/hd/00002.m4s" -> auth == "Bearer fixture" && range == "bytes=1-2" &&
                        it.requestHeaders.getFirst("If-Range") == "\"fixture\"" && it.requestURI.rawQuery == "sig=a%2Bb&x=2"
                    "/public.m4s" -> auth == null && "stream=" !in cookie
                    else -> false
                }
                if (!valid) return@use it.sendResponseHeaders(403, -1)
                if (path == "/redirect") {
                    it.responseHeaders.set("Location", "/vod/index")
                    return@use it.sendResponseHeaders(302, -1)
                }
                val bytes = if (path == "/vod/index") {
                    it.responseHeaders.set("Content-Type", "application/octet-stream")
                    it.responseHeaders.set("Set-Cookie", "stream=continued; Path=/")
                    manifest.encodeToByteArray()
                } else {
                    it.responseHeaders.set("Content-Type", "video/mp4")
                    "12".encodeToByteArray()
                }
                val ranged = range != null
                if (ranged) {
                    val contentRange = if (path == "/vod/index") "bytes 0-${bytes.size - 1}/${bytes.size}" else "bytes 1-2/4"
                    it.responseHeaders.set("Content-Range", contentRange)
                }
                it.sendResponseHeaders(if (ranged) 206 else 200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        upstream.start()
        try {
            val client = OkHttpClient()
            MediaRelay(DesktopNetwork()).use { relay ->
                val hinted = relay.open(MediaRequest("$origin/redirect", format = "application/dash+xml"), null)
                assertTrue(hinted.endsWith(".mpd"))
                val local = relay.open(MediaRequest("$origin/redirect", mapOf("Authorization" to "Bearer fixture")), null)
                val updated = client.newCall(Request.Builder().url(local).header("Range", "bytes=0-").build()).execute().use {
                    assertEquals(200, it.code)
                    assertEquals("application/dash+xml", it.header("Content-Type"))
                    it.body.string()
                }
                assertFalse(updated.contains("Bearer fixture"))
                val base = checkNotNull(Regex("<BaseURL>([^<]+)").find(updated)).groupValues[1].toHttpUrl()
                val init = checkNotNull(base.resolve("init.mp4"))
                client.newCall(Request.Builder().url(init).build()).execute().use { assertEquals(200, it.code) }

                val media = checkNotNull(Regex("media=\"([^\"]+/cdn/[^\"]+)\"").find(updated)).groupValues[1]
                    .replace("&amp;", "&").replace("${'$'}RepresentationID${'$'}", "hd")
                    .replace("${'$'}Number%05d${'$'}", "00002")
                client.newCall(Request.Builder().url(media).header("Range", "bytes=1-2")
                    .header("If-Range", "\"fixture\"").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals("12", it.body.string())
                }
                val public = checkNotNull(Regex("media=\"([^\"]+/public.m4s)\"").find(updated)).groupValues[1]
                client.newCall(Request.Builder().url(public).build()).execute().use { assertEquals(200, it.code) }
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun rejectsDoctypesInDashManifests() {
        val upstream = "https://example.org/manifest.mpd".toHttpUrl()
        assertFailsWith<SAXParseException> {
            DashManifest.rewrite("""<!DOCTYPE MPD [<!ENTITY secret "value">]><MPD>&secret;</MPD>"""
                .encodeToByteArray(), upstream, { it.toString() })
        }
    }

    @Test
    fun streamingRangeDoesNotExpireAfterResponseHeaders() {
        val releaseRest = CountDownLatch(1)
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/video") { exchange ->
            exchange.use {
                it.responseHeaders.set("Content-Range", "bytes 5-6/10")
                it.sendResponseHeaders(206, 2)
                it.responseBody.write(5)
                it.responseBody.flush()
                releaseRest.await(5, TimeUnit.SECONDS)
                it.responseBody.write(6)
            }
        }
        upstream.start()
        try {
            val request = Request.Builder().url("http://127.0.0.1:${upstream.address.port}/video")
                .header("Range", "bytes=5-6").build()
            DesktopNetwork().execute(request, timeoutMs = 600, streaming = true).use { response ->
                assertEquals(206, response.code)
                val body = response.body.byteStream()
                assertEquals(5, body.read())
                Thread.sleep(700)
                releaseRest.countDown()
                assertEquals(6, body.read())
            }
        } finally {
            releaseRest.countDown()
            upstream.stop(0)
        }
    }

    @Test
    fun servesSpiderConfigAndKeepsBrowserCallbacksOnTheSamePath() {
        val client = OkHttpClient()
        MediaRelay(DesktopNetwork()).use { relay ->
            relay.proxy = { site, params ->
                val action = params["action"]
                val type = if (action == "config") "text/html" else "application/json"
                arrayOf(200, type, "$site:${params["do"]}:$action".byteInputStream())
            }
            val page = relay.spiderConfigUrl("Wexconfig").toHttpUrl()
            client.newCall(Request.Builder().url(page).build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("Wexconfig:pan:config", it.body.string())
                assertEquals("no-referrer", it.header("Referrer-Policy"))
            }
            val callback = checkNotNull(page.resolve("?do=pan&action=status"))
            client.newCall(Request.Builder().url(callback).header("Sec-Fetch-Site", "same-origin").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("Wexconfig:pan:status", it.body.string())
            }
            client.newCall(Request.Builder().url(callback).header("Sec-Fetch-Site", "cross-site").build()).execute().use {
                assertEquals(403, it.code)
            }
        }
    }

    @Test
    fun goProxyForwardsSignedUrlsAndRange() {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/media") { exchange ->
            val valid = exchange.requestURI.rawQuery == "signature=a%2Bb&part=1" &&
                exchange.requestHeaders.getFirst("Range") == "bytes=1-2"
            exchange.responseHeaders.set("Content-Range", "bytes 1-2/4")
            exchange.sendResponseHeaders(if (valid) 206 else 400, 2)
            exchange.responseBody.use { it.write("12".encodeToByteArray()) }
        }
        upstream.start()
        try {
            val port = ServerSocket(0).use { it.localPort }
            val client = OkHttpClient()
            val base = "http://127.0.0.1:$port"
            DesktopGoProxy(DesktopNetwork()).use { relay ->
                relay.start(port.toString())
                relay.start(port.toString())
                val local = "$base/kaiser".toHttpUrl().newBuilder().addQueryParameter(
                    "url", "http://127.0.0.1:${upstream.address.port}/media?signature=a%2Bb&part=1",
                ).build()
                client.newCall(Request.Builder().url(local).header("Range", "bytes=1-2").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals("12", it.body.string())
                }
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun acceptsLegacyProxyUrlWithSiteScopedToken() {
        val client = OkHttpClient()
        MediaRelay(DesktopNetwork()).use { relay ->
            relay.proxy = { site, params ->
                val body = "$site:${params["do"]}:${params["range"]}".encodeToByteArray()
                arrayOf(200, "text/plain", body.inputStream())
            }
            val url = relay.legacyProxyUrl("花卷")
            client.newCall(Request.Builder().url("$url?do=hxq").header("Range", "bytes=0-4").build())
                .execute().use {
                    assertEquals(200, it.code)
                    assertEquals("花卷:hxq:bytes=0-4", it.body.string())
                }
            val unscoped = url.substringBefore("/legacy/") + "?do=hxq&siteKey=花卷"
            client.newCall(Request.Builder().url(unscoped).build()).execute().use {
                assertEquals(404, it.code)
            }
        }
    }

    @Test
    fun rewritesPlaylistAndForwardsCredentialsAndRange() {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { exchange ->
            val playlist = exchange.requestURI.path.endsWith(".m3u8")
            val cookies = exchange.requestHeaders.getFirst("Cookie").orEmpty().split(';').map(String::trim)
            val authorized = "stream=ok" in cookies && (playlist || "session=continued" in cookies)
            val range = exchange.requestHeaders.getFirst("Range")
            val valid = authorized && (playlist || range == "bytes=1-2")
            val body = (if (playlist) "#EXTM3U\n#EXTINF:1,\npart.ts\n" else "12").encodeToByteArray()
            if (playlist) {
                exchange.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl")
                exchange.responseHeaders.set("Set-Cookie", "session=continued; Path=/")
                if (range != null) exchange.responseHeaders.set("Content-Range", "bytes 0-${body.size - 1}/${body.size}")
            }
            else exchange.responseHeaders.set("Content-Range", "bytes 1-2/4")
            exchange.sendResponseHeaders(if (!valid) 403 else if (playlist && range == null) 200 else 206, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        upstream.start()
        try {
            val client = OkHttpClient()
            MediaRelay(DesktopNetwork()).use { relay ->
                val url = "http://127.0.0.1:${upstream.address.port}/main.m3u8"
                val local = relay.open(MediaRequest(url, mapOf("Cookie" to "stream=ok")), null)
                val child = client.newCall(Request.Builder().url(local).header("Range", "bytes=0-").build()).execute().use {
                    assertEquals(200, it.code)
                    it.body.string().lineSequence().first { line -> line.startsWith("http://") }
                }
                client.newCall(Request.Builder().url(child).header("Range", "bytes=1-2").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals("12", it.body.string())
                }
            }
        } finally {
            upstream.stop(0)
        }
    }

    @Test
    fun rewritesExtensionlessHlsServedAsOctetStream() {
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/vod/") { exchange ->
            val body = when (exchange.requestURI.path) {
                "/vod/index" -> "#EXTM3U\r\n#EXT-X-STREAM-INF:BANDWIDTH=1000\r\nquality\r\n"
                "/vod/quality" -> "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\npart.ts?signature=a%2Bb\n"
                else -> exchange.requestURI.rawQuery
            }.orEmpty().encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/octet-stream")
            val ranged = exchange.requestHeaders.getFirst("Range") != null
            if (ranged) exchange.responseHeaders.set("Content-Range", "bytes 0-${body.size - 1}/${body.size}")
            exchange.sendResponseHeaders(if (ranged) 206 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        upstream.start()
        try {
            val client = OkHttpClient()
            MediaRelay(DesktopNetwork()).use { relay ->
                val url = "http://127.0.0.1:${upstream.address.port}/vod/index"
                val master = relay.open(MediaRequest(url), null)
                fun child(playlist: String): String =
                    client.newCall(Request.Builder().url(playlist).header("Range", "bytes=0-").build()).execute().use {
                        assertEquals(200, it.code)
                        assertEquals("application/vnd.apple.mpegurl", it.header("Content-Type"))
                        it.body.string().lineSequence().first { row -> row.startsWith("http://127.0.0.1:") }
                    }
                val segment = child(child(master))
                client.newCall(Request.Builder().url(segment).build()).execute().use {
                    assertEquals(200, it.code)
                    assertEquals("signature=a%2Bb", it.body.string())
                }
            }
        } finally {
            upstream.stop(0)
        }
    }
}
