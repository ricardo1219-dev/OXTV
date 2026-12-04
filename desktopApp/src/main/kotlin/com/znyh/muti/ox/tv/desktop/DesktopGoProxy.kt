package com.znyh.muti.ox.tv.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors

internal class DesktopGoProxy(private val network: DesktopNetwork) : AutoCloseable {
    private var server: HttpServer? = null
    private val executor = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "oxtv-go-proxy").apply { isDaemon = true }
    }
    private var closed = false

    @Synchronized
    fun start(port: String) {
        check(!closed) { "Desktop Go 代理已关闭" }
        val number = requireNotNull(port.toIntOrNull()?.takeIf { it in 1..65535 }) { "Go 代理端口无效" }
        if (server?.address?.port == number) return
        val replacement = HttpServer.create(InetSocketAddress("127.0.0.1", number), 0)
        val authority = "127.0.0.1:$number"
        replacement.executor = executor
        replacement.createContext("/") { exchange -> handle(exchange, authority) }
        replacement.start()
        server?.stop(0)
        server = replacement
    }

    private fun handle(exchange: HttpExchange, authority: String) {
        try {
            if (exchange.requestHeaders.getFirst("Host") != authority) return exchange.sendResponseHeaders(400, -1)
            if (exchange.requestMethod !in setOf("GET", "HEAD")) return exchange.sendResponseHeaders(405, -1)
            when (exchange.requestURI.path) {
                "/health" -> {
                    val body = """{"state":"ok","ok":true,"Code":0,"code":0,"port":${authority.substringAfter(':')}}"""
                        .encodeToByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                    send(exchange, 200, body.size.toLong()) { exchange.responseBody.write(body) }
                }
                "/kaiser" -> forward(exchange, authority)
                else -> exchange.sendResponseHeaders(404, -1)
            }
        } catch (_: IOException) {
            if (exchange.responseCode == -1) exchange.sendResponseHeaders(502, -1)
        } finally {
            exchange.close()
        }
    }

    private fun forward(exchange: HttpExchange, authority: String) {
        val local = "http://$authority${exchange.requestURI}".toHttpUrl()
        val target = local.queryParameter("url")?.toHttpUrlOrNull()
            ?.takeUnless { it.port == local.port && it.host in setOf(local.host, "localhost", "::1") }
            ?: return exchange.sendResponseHeaders(400, -1)
        // ponytail: Support ordinary HTTP streaming. Go-specific key/type and parallel chunks need real playback samples.
        val request = Request.Builder().url(target).method(exchange.requestMethod, null).apply {
            for (name in listOf("Range", "If-Range", "User-Agent", "Referer", "Cookie", "Authorization", "Accept", "Accept-Encoding")) {
                exchange.requestHeaders.getFirst(name)?.let { header(name, it) }
            }
        }.build()
        network.execute(request, streaming = true).use { response ->
            for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges", "Content-Encoding", "ETag", "Last-Modified")) {
                response.header(name)?.let { exchange.responseHeaders.set(name, it) }
            }
            send(exchange, response.code, response.header("Content-Length")?.toLongOrNull()) {
                response.body.byteStream().copyTo(exchange.responseBody)
            }
        }
    }

    private fun send(exchange: HttpExchange, code: Int, length: Long?, write: () -> Unit) {
        if (exchange.requestMethod == "HEAD" || code in setOf(204, 304) || length == 0L) {
            length?.let { exchange.responseHeaders.set("Content-Length", it.toString()) }
            exchange.sendResponseHeaders(code, -1)
        } else {
            exchange.sendResponseHeaders(code, length ?: 0)
            write()
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        server?.stop(0)
        server = null
        executor.shutdownNow()
    }
}
