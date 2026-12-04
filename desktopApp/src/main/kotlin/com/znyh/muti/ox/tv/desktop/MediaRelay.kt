package com.znyh.muti.ox.tv.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.site.MediaRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal class MediaRelay(private val network: DesktopNetwork) : AutoCloseable {
    private enum class Manifest(val mime: String) {
        HLS("application/vnd.apple.mpegurl"), DASH("application/dash+xml");

        companion object {
            fun fromFormat(format: String): Manifest? = when {
                format.contains("mpegurl", true) || format.equals("hls", true) || format.equals("m3u8", true) -> HLS
                format.contains("dash+xml", true) || format.equals("dash", true) || format.equals("mpd", true) -> DASH
                else -> null
            }

            fun fromUrl(url: HttpUrl): Manifest? = when {
                url.encodedPath.endsWith(".m3u8", true) -> HLS
                url.encodedPath.endsWith(".mpd", true) || url.encodedPath.contains("/proxy/mpd/") -> DASH
                else -> null
            }
        }
    }

    private data class Target(
        val url: HttpUrl,
        val headers: Map<String, String>,
        val site: Site?,
        val manifest: Manifest? = null,
        val dashOrigin: Boolean = false,
    ) {
        fun child(destination: HttpUrl): Target {
            val sameOrigin = destination.sameOrigin(url)
            return Target(destination, headers.takeIf { sameOrigin }.orEmpty(), site.takeIf { sameOrigin })
        }
    }
    private val executor = Executors.newFixedThreadPool(8) { Thread(it, "oxtv-media").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val secret = UUID.randomUUID().toString()
    private val targets = ConcurrentHashMap<String, Target>()
    private val handles = ConcurrentHashMap<Target, String>()
    private val base = "http://127.0.0.1:${server.address.port}"
    val proxyEndpoint = "$base/proxy?token=$secret"

    fun legacyProxyUrl(siteKey: String?): String = "$base/proxy/legacy/$secret".toHttpUrl().newBuilder()
        .apply { if (siteKey != null) addPathSegment(siteKey) }.build().toString()

    fun archiveProxyUrl(archive: String): String = "$base/proxy/archive/$secret".toHttpUrl().newBuilder()
        .addPathSegment(archive).build().toString()

    fun catVodProxyUrl(siteKey: String, query: String): String {
        val legacy = legacyProxyUrl(siteKey).toHttpUrl().newBuilder().encodedQuery(query).build()
        if (legacy.queryParameter("siteKey").isNullOrBlank()) return legacy.toString()
        return proxyEndpoint.toHttpUrl().newBuilder().encodedQuery(query)
            .setQueryParameter("token", secret).build().toString()
    }

    fun spiderConfigUrl(siteKey: String): String = "${legacyProxyUrl(siteKey)}?do=pan&action=config"

    private fun hasLegacyToken(url: HttpUrl): Boolean =
        url.pathSegments.take(3) == listOf("proxy", "legacy", secret)

    private fun hasArchiveToken(url: HttpUrl): Boolean =
        url.pathSegments.take(3) == listOf("proxy", "archive", secret)

    @Volatile var proxy: ((String, Map<String, String>) -> Array<Any>?)? = null
    @Volatile var siteProxy: ((String, Map<String, String>) -> Array<Any>?)? = null
    @Volatile var archiveProxy: ((String, Map<String, String>) -> Array<Any>?)? = null

    init {
        server.executor = executor
        server.createContext("/media/") { serve(it, ::media) }
        server.createContext("/dash/") { serve(it, ::dash) }
        server.createContext("/proxy") { serve(it, ::spiderProxy) }
        server.start()
    }

    fun open(request: MediaRequest, site: Site?): String {
        val remote = request.url.toHttpUrl()
        // The local spider proxy has its own access token and upstream request handling.
        if (remote.port == server.address.port && remote.host == "127.0.0.1" &&
            (hasLegacyToken(remote) || hasArchiveToken(remote) ||
                remote.encodedPath == "/proxy" && remote.queryParameter("token") == secret)
        ) {
            if (request.headers.isEmpty()) return request.url
            val url = remote.newBuilder().removeAllQueryParameters(ProxyHeadersToken).build()
            val headerToken = tokenFor(Target(url, request.headers, site))
            return url.newBuilder().addQueryParameter(ProxyHeadersToken, headerToken).build().toString()
        }
        val manifest = Manifest.fromFormat(request.format) ?: Manifest.fromUrl(remote)
        return register(Target(remote, request.headers, site, manifest))
    }

    private fun tokenFor(target: Target): String =
        handles.computeIfAbsent(target) {
            UUID.randomUUID().toString().also { id -> targets[id] = target }
        }

    private fun register(target: Target): String {
        val extension = when (target.manifest) {
            Manifest.HLS -> ".m3u8"
            Manifest.DASH -> ".mpd"
            null -> ""
        }
        val name = target.url.encodedPath.substringAfterLast('/').ifBlank { "stream" }
        val fileName = if (name.endsWith(extension, true)) name else name + extension
        return "$base/media/${tokenFor(target)}/$fileName"
    }

    private fun dashUrl(parent: Target, remote: HttpUrl): String {
        if (remote.host == "127.0.0.1" && remote.port == server.address.port) return remote.toString()
        val origin = remote.newBuilder().encodedPath("/").query(null).fragment(null).build()
        val token = tokenFor(parent.child(origin).copy(dashOrigin = true))
        val query = remote.encodedQuery?.let { "?$it" }.orEmpty()
        return "$base/dash/$token${remote.encodedPath}$query"
    }

    private fun dash(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath.removePrefix("/dash/")
        val origin = targets[path.substringBefore('/')]?.takeIf(Target::dashOrigin)
            ?: return exchange.sendResponseHeaders(404, -1)
        val remote = origin.url.newBuilder().encodedPath("/" + path.substringAfter('/', ""))
            .encodedQuery(exchange.requestURI.rawQuery).build()
        relay(exchange, origin.copy(url = remote))
    }

    private fun serve(exchange: HttpExchange, handler: (HttpExchange) -> Unit) {
        try {
            if (exchange.requestMethod !in setOf("GET", "HEAD")) exchange.sendResponseHeaders(405, -1)
            else handler(exchange)
        } catch (_: Exception) {
            if (exchange.responseCode == -1) runCatching { exchange.sendResponseHeaders(502, -1) }
        } finally {
            exchange.close()
        }
    }

    private fun media(exchange: HttpExchange) {
        val token = exchange.requestURI.path.removePrefix("/media/").substringBefore('/')
        val target = targets[token]?.takeUnless(Target::dashOrigin)
            ?: return exchange.sendResponseHeaders(404, -1)
        relay(exchange, target)
    }

    private fun relay(exchange: HttpExchange, target: Target) {
        val head = exchange.requestMethod == "HEAD"
        val range = exchange.requestHeaders.getFirst("Range")
        val hint = target.manifest ?: Manifest.fromUrl(target.url)
        val request = Request.Builder().url(target.url).apply {
            for ((name, value) in target.headers) {
                if (name.lowercase() !in setOf("range", "if-range", "accept-encoding", "host", "connection", "content-length")) {
                    header(name, value)
                }
            }
            if (head) head()
            if (range != null && (head || hint == null)) {
                header("Range", range)
                exchange.requestHeaders.getFirst("If-Range")?.let { header("If-Range", it) }
            }
        }.build()
        network.execute(request, target.site, streaming = true).use { response ->
            val manifest = if (!head) response.detectManifest(hint) else null
            if (manifest != null && response.code == 206 && request.header("Range") != null) {
                response.close()
                val full = request.newBuilder().removeHeader("Range").removeHeader("If-Range").build()
                network.execute(full, target.site, streaming = true).use {
                    relayResponse(exchange, target, it, it.detectManifest(manifest))
                }
            } else relayResponse(exchange, target, response, manifest)
        }
    }

    private fun relayResponse(exchange: HttpExchange, target: Target, response: Response, manifest: Manifest?) {
        if (manifest != null && (response.code == 200 || response.hasFullContentRange())) {
            val source = response.body.byteStream().readLimited(2 * 1024 * 1024)
            val effective = response.request.url
            val updated = when (manifest) {
                Manifest.DASH -> DashManifest.rewrite(source, effective) { dashUrl(target, it) }
                Manifest.HLS -> {
                    fun local(path: String): String = effective.resolve(path)?.let { register(target.child(it)) } ?: path
                    source.decodeToString().removePrefix("\uFEFF").lineSequence().joinToString("\n") { line ->
                        when {
                            line.isBlank() -> line
                            line.startsWith('#') -> HlsUriAttribute.replace(line) { "URI=\"${local(it.groupValues[1])}\"" }
                            else -> local(line.trim())
                        }
                    }.encodeToByteArray()
                }
            }
            exchange.responseHeaders.set("Content-Type", manifest.mime)
            send(exchange, 200, updated.size.toLong(), ByteArrayInputStream(updated))
        } else {
            for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Encoding", "ETag", "Last-Modified")) {
                response.header(name)?.let { exchange.responseHeaders.set(name, it) }
            }
            val size = response.header("Content-Length")?.toLongOrNull()
            send(exchange, response.code, size, response.body.byteStream())
        }
    }

    private fun Response.detectManifest(hint: Manifest?): Manifest? {
        if (code != 200 && code != 206) return null
        val contentType = header("Content-Type").orEmpty()
        (Manifest.fromFormat(contentType) ?: hint ?: Manifest.fromUrl(request.url))?.let { return it }
        if (contentType.startsWith("video/", true) || contentType.startsWith("audio/", true)) return null
        if (code == 206 && header("Content-Range")?.startsWith("bytes 0-") != true) return null
        val source = body.source()
        val offset = if (source.rangeEquals(0, Utf8Bom)) 3L else 0L
        if (source.rangeEquals(offset, HlsSignature)) return Manifest.HLS
        if (!source.request(offset + 1) || source.buffer[offset].toInt().toChar() !in "< \t\r\n") return null
        val peek = source.peek()
        peek.request(4096)
        val prefix = peek.readUtf8(minOf(4096L, peek.buffer.size)).removePrefix("\uFEFF")
        return Manifest.DASH.takeIf { DashSignature.containsMatchIn(prefix) }
    }

    private fun Response.hasFullContentRange(): Boolean {
        if (code != 206) return false
        val range = header("Content-Range")?.removePrefix("bytes 0-") ?: return false
        val end = range.substringBefore('/').toLongOrNull() ?: return false
        val total = range.substringAfter('/', "").toLongOrNull() ?: return false
        return total > 0 && end == total - 1
    }

    private fun spiderProxy(exchange: HttpExchange) {
        val request = "$base${exchange.requestURI}".toHttpUrl()
        val legacy = hasLegacyToken(request)
        val archive = hasArchiveToken(request)
        val scoped = legacy || archive
        if (!scoped && (request.encodedPath != "/proxy" || request.queryParameter("token") != secret)) {
            return exchange.sendResponseHeaders(404, -1)
        }
        if (request.queryParameter("do") == "pan") {
            val fetchSite = exchange.requestHeaders.getFirst("Sec-Fetch-Site")
            val origin = exchange.requestHeaders.getFirst("Origin")
            if (exchange.requestHeaders.getFirst("Host") != "127.0.0.1:${server.address.port}" ||
                fetchSite != null && fetchSite !in setOf("none", "same-origin") ||
                origin != null && origin != base
            ) return exchange.sendResponseHeaders(403, -1)
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
        }
        if (scoped && request.queryParameter("do") == "ck") {
            exchange.responseHeaders.set("Content-Type", "text/plain")
            return send(exchange, 200, 2, "ok".encodeToByteArray().inputStream())
        }
        val route = (if (scoped) request.pathSegments.getOrNull(3) else request.queryParameter("siteKey"))
            ?: return exchange.sendResponseHeaders(404, -1)
        val parameters = request.queryParameterNames.minus(setOf("token", "siteKey", ProxyHeadersToken))
            .associateWith { request.queryParameter(it).orEmpty() }.toMutableMap()
        if (!archive) parameters["siteKey"] = route
        val playbackHeaders = request.queryParameter(ProxyHeadersToken)?.let(targets::get)?.takeIf {
            it.url == request.newBuilder().removeAllQueryParameters(ProxyHeadersToken).build()
        }?.headers.orEmpty()
        for ((name, value) in playbackHeaders) {
            val key = name.lowercase()
            if (key !in ExcludedProxyHeaders) parameters[key] = value
        }
        for (name in listOf("Range", "If-Range", "User-Agent", "Referer", "Origin")) {
            val value = exchange.requestHeaders.getFirst(name) ?: continue
            val key = name.lowercase()
            if (key == "range" || key == "if-range" || playbackHeaders.keys.none { it.equals(name, true) }) {
                parameters[key] = value
            }
        }
        val handler = when {
            archive -> archiveProxy
            legacy -> proxy
            else -> siteProxy ?: proxy
        }
        val response = handler?.invoke(route, parameters) ?: return exchange.sendResponseHeaders(404, -1)
        val status = response.getOrNull(0) as? Int ?: 502
        (response.getOrNull(1) as? String)?.let { exchange.responseHeaders.set("Content-Type", it) }
        val headers = response.getOrNull(3) as? Map<*, *>
        val allowed = setOf("content-type", "content-length", "content-range", "accept-ranges", "content-encoding")
        headers?.forEach { (name, value) ->
            if (name is String && value is String && name.lowercase() in allowed) exchange.responseHeaders.set(name, value)
        }
        val size = exchange.responseHeaders.getFirst("Content-Length")?.toLongOrNull()
        (response.getOrNull(2) as? InputStream).use { send(exchange, status, size, it) }
    }

    private fun send(exchange: HttpExchange, status: Int, size: Long?, body: InputStream?) {
        if (exchange.requestMethod == "HEAD" || body == null || status in setOf(204, 304)) {
            size?.let { exchange.responseHeaders.set("Content-Length", it.toString()) }
            exchange.sendResponseHeaders(status, -1)
        } else {
            exchange.sendResponseHeaders(status, if (size == 0L) -1 else size ?: 0)
            if (size != 0L) exchange.responseBody.use { body.copyTo(it) }
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        targets.clear()
        handles.clear()
    }

    private companion object {
        const val ProxyHeadersToken = "__oxtv_proxy_headers"
        val ExcludedProxyHeaders = setOf("do", "sitekey", "token", ProxyHeadersToken, "host", "connection",
            "content-length", "transfer-encoding", "range", "if-range")
        val HlsSignature = "#EXTM3U".encodeUtf8()
        val HlsUriAttribute = Regex("URI=\"([^\"]+)\"")
        val Utf8Bom = "\uFEFF".encodeUtf8()
        val DashSignature = Regex("""\A\s*(?:<\?.*?\?>\s*|<!--.*?-->\s*)*<(?:[\w.-]+:)?MPD(?=[\s/>])""", RegexOption.DOT_MATCHES_ALL)
    }
}
