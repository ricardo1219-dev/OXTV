package com.znyh.muti.ox.tv.desktop.nodejs

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import com.znyh.muti.ox.tv.desktop.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal class NodeBridge(
    private val storage: File,
    private val network: DesktopNetwork,
) : AutoCloseable {
    data class Started(val address: HttpUrl, val pid: Long)

    val token: String = UUID.randomUUID().toString()
    val ready = CompletableFuture<Started>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val port: Int get() = server.address.port
    private val profile = storage.resolve("profile.json")
    @Volatile private var playback = JsonObject(emptyMap())

    init {
        server.createContext("/msg", ::receive)
        server.start()
    }

    fun setPlayInfo(flag: String, id: String) {
        playback = buildJsonObject {
            put("title", "")
            put("episodeName", "")
            put("fileName", id.substringBefore('?').substringAfterLast('/'))
            put("flag", flag)
            put("id", id)
            put("url", "")
            put("key", "")
            put("position", 0)
            put("duration", 0)
        }
    }

    private fun receive(exchange: HttpExchange) = exchange.use {
        when {
            it.requestMethod != "POST" || it.requestURI.path != "/msg" -> reply(it, 404, Failure)
            !authorized(it.requestHeaders.getFirst(TokenHeader)) -> reply(it, 403, Failure)
            else -> {
                val response = try {
                    val request = Json.parseToJsonElement(it.requestBody.readLimited(MessageLimit).decodeToString()).jsonObject
                    dispatch(request.text("action"), request["opt"] as? JsonObject ?: JsonObject(emptyMap()))
                } catch (_: Exception) {
                    reply(it, 400, Failure)
                    return@use
                }
                reply(it, 200, response)
            }
        }
    }

    private fun dispatch(action: String, options: JsonObject): JsonObject = when (action) {
        "serverStarted" -> {
            val address = options.text("address").toHttpUrlOrNull()
            val pid = options["pid"]?.jsonPrimitive?.longOrNull
            if (authorized(options.text("token")) && address?.scheme == "http" &&
                address.host in setOf("127.0.0.1", "localhost") && address.encodedPath == "/" &&
                address.query == null && address.username.isEmpty() && address.password.isEmpty() && pid != null
            ) {
                ready.complete(Started(address.newBuilder().host("127.0.0.1").build(), pid))
                Success
            } else Failure
        }
        "nodeError" -> {
            if (authorized(options.text("token"))) ready.completeExceptionally(IllegalStateException("Node 配置脚本启动失败"))
            Success
        }
        "queryProfile" -> runCatching {
            profile.inputStream().use { Json.parseToJsonElement(it.readLimited(MessageLimit).decodeToString()).jsonObject }
        }.getOrElse { JsonObject(emptyMap()) }
        "saveProfile" -> {
            writeNodeFile(profile, options.toString())
            Success
        }
        "getPlayInfo" -> playback
        "getCookie" -> JsonObject(Success + ("cookie" to JsonPrimitive(network.cookie(null, options.text("url")))))
        "setCookie" -> if (network.setCookie(null, options.text("url"), options.text("cookie"))) Success else Failure
        "getUserAgent" -> JsonObject(Success + ("ua" to JsonPrimitive("Mozilla/5.0 OXTV Desktop")))
        else -> Failure
    }

    private fun authorized(value: String?): Boolean =
        value != null && MessageDigest.isEqual(token.encodeToByteArray(), value.encodeToByteArray())

    private fun reply(exchange: HttpExchange, status: Int, value: JsonObject) {
        val body = value.toString().encodeToByteArray()
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.write(body)
    }

    override fun close() = server.stop(0)

    companion object {
        const val TokenHeader = "X-CatVod-Token"
        private const val MessageLimit = 4 * 1024 * 1024
        private val Success = buildJsonObject { put("success", true); put("code", 0) }
        private val Failure = buildJsonObject { put("success", false); put("code", -1) }
    }
}
