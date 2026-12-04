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
    private data class Target(val url: HttpUrl, val headers: Map<String, String>, val site: Site?)
    private val executor = Executors.newFixedThreadPool(8) { Thread(it, "oxtv-media").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val secret = UUID.randomUUID().toString()
    private val targets = ConcurrentHashMap<String, Target>()
    private val handles = ConcurrentHashMap<Target, String>()
    private val base = "http://127.0.0.1:${server.address.port}"
    val proxyEndpoint = "$base/proxy?token=$secret"

    fun legacyProxyUrl(siteKey: String?): String = "$base/proxy/legacy/$secret".toHttpUrl().newBuilder()
        .apply { if (siteKey != null) addPathSegment(siteKey) }.build().toString()

    fun spiderConfigUrl(siteKey: String): String = "${legacyProxyUrl(siteKey)}?do=pan&action=config"

    private fun hasLegacyToken(url: HttpUrl): Boolean =
        url.pathSegments.take(3) == listOf("proxy", "legacy", secret)

    @Volatile var proxy: ((String, Map<String, String>) -> Array<Any>?)? = null

    init {
        server.executor = executor
        server.createContext("/media/") { serve(it, ::media) }
        server.createContext("/proxy") { serve(it, ::spiderProxy) }
        server.start()
    }

    fun open(request: MediaRequest, site: Site?): String {
        val remote = request.url.toHttpUrl()
        // The local spider proxy has its own access token and upstream request handling.
        if (remote.port == server.address.port && remote.host == "127.0.0.1" &&
            (hasLegacyToken(remote) || remote.encodedPath == "/proxy" && remote.queryParameter("token") == secret)
        ) return request.url
        return register(Target(remote, request.headers, site))
    }

    private fun register(target: Target): String {
        val token = handles.computeIfAbsent(target) {
            UUID.randomUUID().toString().also { id -> targets[id] = target }
        }
        val name = target.url.encodedPath.substringAfterLast('/').ifBlank { "stream" }
        return "$base/media/$token/$name"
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
        val target = targets[token] ?: return exchange.sendResponseHeaders(404, -1)
        val head = exchange.requestMethod == "HEAD"
        val range = exchange.requestHeaders.getFirst("Range")
        val request = Request.Builder().url(target.url).apply {
            for ((name, value) in target.headers) {
                if (name.lowercase() !in setOf("range", "accept-encoding", "host", "connection", "content-length")) {
                    header(name, value)
                }
            }
            if (head) head()
            // A rewritten playlist has different bytes and must be served as a complete response.
            if (range != null && (head || !target.url.hasHlsExtension())) header("Range", range)
        }.build()
        network.execute(request, target.site, streaming = true).use { response ->
            if (!head && response.code == 206 && response.isPlaylist()) {
                response.close()
                val full = request.newBuilder().removeHeader("Range").build()
                network.execute(full, target.site, streaming = true).use { relayResponse(exchange, target, it) }
            } else relayResponse(exchange, target, response)
        }
    }

    private fun relayResponse(exchange: HttpExchange, target: Target, response: Response) {
        if (exchange.requestMethod != "HEAD" && response.code == 200 && response.isPlaylist()) {
            val source = response.body.byteStream().readLimited(2 * 1024 * 1024).decodeToString()
            val effective = response.request.url
            fun local(path: String): String {
                val remote = effective.resolve(path) ?: return path
                val sameOrigin = remote.sameOrigin(target.url)
                return register(Target(remote, target.headers.takeIf { sameOrigin }.orEmpty(),
                    target.site.takeIf { sameOrigin }))
            }
            val attribute = Regex("URI=\"([^\"]+)\"")
            val updated = source.lineSequence().joinToString("\n") { line ->
                when {
                    line.isBlank() -> line
                    line.startsWith('#') -> attribute.replace(line) { "URI=\"${local(it.groupValues[1])}\"" }
                    else -> local(line.trim())
                }
            }.encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl")
            send(exchange, response.code, updated.size.toLong(), ByteArrayInputStream(updated))
        } else {
            for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Encoding", "ETag")) {
                response.header(name)?.let { exchange.responseHeaders.set(name, it) }
            }
            val size = response.header("Content-Length")?.toLongOrNull()
            send(exchange, response.code, size, response.body.byteStream())
        }
    }

    private fun HttpUrl.hasHlsExtension(): Boolean =
        encodedPath.endsWith(".m3u8", ignoreCase = true)

    private fun Response.isPlaylist(): Boolean =
        header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true) ||
            request.url.hasHlsExtension() ||
            (code == 200 || header("Content-Range")?.startsWith("bytes 0-") == true) &&
            body.source().rangeEquals(0, HlsSignature)

    private fun spiderProxy(exchange: HttpExchange) {
        val request = "$base${exchange.requestURI}".toHttpUrl()
        val legacy = hasLegacyToken(request)
        if (!legacy && (request.queryParameter("token") != secret || request.queryParameter("do") != "jar")) {
            return exchange.sendResponseHeaders(404, -1)
        }
        if (legacy && request.queryParameter("do") == "pan") {
            val fetchSite = exchange.requestHeaders.getFirst("Sec-Fetch-Site")
            val origin = exchange.requestHeaders.getFirst("Origin")
            if (exchange.requestHeaders.getFirst("Host") != "127.0.0.1:${server.address.port}" ||
                fetchSite != null && fetchSite !in setOf("none", "same-origin") ||
                origin != null && origin != base
            ) return exchange.sendResponseHeaders(403, -1)
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("Referrer-Policy", "no-referrer")
        }
        if (legacy && request.queryParameter("do") == "ck") {
            exchange.responseHeaders.set("Content-Type", "text/plain")
            return send(exchange, 200, 2, "ok".encodeToByteArray().inputStream())
        }
        val siteKey = (if (legacy) request.pathSegments.getOrNull(3) else request.queryParameter("siteKey"))
            ?: return exchange.sendResponseHeaders(404, -1)
        val parameters = request.queryParameterNames.minus(setOf("token", "siteKey"))
            .associateWith { request.queryParameter(it).orEmpty() }.toMutableMap()
        parameters["siteKey"] = siteKey
        for (name in listOf("Range", "If-Range", "User-Agent", "Referer")) {
            exchange.requestHeaders.getFirst(name)?.let { parameters[name.lowercase()] = it }
        }
        val response = proxy?.invoke(siteKey, parameters) ?: return exchange.sendResponseHeaders(404, -1)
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
        val HlsSignature = "#EXTM3U".encodeUtf8()
    }
}
