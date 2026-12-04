package com.znyh.muti.ox.tv.desktop.python

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class PythonNetwork(private val network: DesktopNetwork, private val site: Site) : AutoCloseable {
    private val streams = ConcurrentHashMap<Int, Response>()
    private val streamIds = AtomicInteger()
    private val sessions = ConcurrentHashMap<Int, Site>()
    private val sessionIds = AtomicInteger()
    @Volatile private var closed = false

    fun call(method: String, args: JsonArray, session: Int?): JsonElement = when (method) {
        "request", "stream" -> load(args[0].jsonPrimitive.content, args[1].jsonObject, method == "stream", session)
        "read" -> {
            val stream = streams[args[0].jsonPrimitive.int] ?: error("Python 网络流已关闭")
            val size = args[1].jsonPrimitive.int
            require(size in 1..1024 * 1024) { "无效的 Python 网络流读取大小" }
            val bytes = stream.body.byteStream().readNBytes(size)
            if (bytes.isEmpty()) JsonNull else JsonPrimitive(encode(bytes))
        }
        "closeStream" -> {
            streams.remove(args[0].jsonPrimitive.int)?.close()
            JsonNull
        }
        "getCookie" -> JsonPrimitive(network.cookie(siteFor(session), args[0].jsonPrimitive.content))
        "setCookie" -> JsonPrimitive(network.setCookie(siteFor(session), args[0].jsonPrimitive.content, args[1].jsonPrimitive.content))
        "session" -> {
            val id = sessionIds.incrementAndGet()
            sessions[id] = site.copy(key = "python-session:${UUID.randomUUID()}")
            if (closed) {
                sessions.remove(id)?.let(network::forgetCookies)
                error("Python 网络会话已关闭")
            }
            JsonPrimitive(id)
        }
        "closeSession" -> {
            if (session != null) sessions.remove(session)?.let(network::forgetCookies)
            JsonNull
        }
        else -> error("不支持的 Python 网络操作")
    }

    fun takeStream(id: Int): InputStream {
        val response = requireNotNull(streams.remove(id)) { "Python 网络流已关闭" }
        return object : FilterInputStream(response.body.byteStream()) {
            override fun close() = response.close()
        }
    }

    private fun siteFor(session: Int?): Site =
        if (session == null) site else requireNotNull(sessions[session]) { "Python 网络会话已关闭" }

    private fun load(url: String, options: JsonObject, streaming: Boolean, session: Int?): JsonObject {
        val buffer = options["buffer"]?.jsonPrimitive?.int ?: 0
        require(buffer in 0..3) { "Python net 的 buffer 需要是 0 至 3" }
        val request = request(url, options)
        val response = try {
            network.execute(
                request, siteFor(session),
                timeoutMs = options["callTimeout"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                    ?: options["timeout"]?.jsonPrimitive?.intOrNull ?: 10_000,
                followRedirects = (options["redirect"]?.jsonPrimitive?.intOrNull ?: 1) == 1,
                streaming = streaming,
                cookiesEnabled = session != null || options["cookie"]?.jsonPrimitive?.booleanOrNull == true,
            )
        } catch (_: IOException) {
            if (streaming) throw IOException("Python 网络流请求失败")
            return buildJsonObject {
                put("code", 0)
                put("headers", JsonObject(emptyMap()))
                put("content", "")
                put("error", "Python 网络请求失败")
            }
        }
        val metadata = buildJsonObject {
            put("code", response.code)
            put("contentType", response.header("Content-Type").orEmpty())
            put("headers", buildJsonObject {
                for (name in response.headers.names()) {
                    val values = response.headers.values(name)
                    put(name, if (values.size == 1) JsonPrimitive(values.single()) else JsonArray(values.map(::JsonPrimitive)))
                }
            })
        }
        if (streaming) {
            val id = streamIds.incrementAndGet()
            streams[id] = response
            if (closed) {
                streams.remove(id)?.close()
                error("Python 网络会话已关闭")
            }
            return JsonObject(metadata + ("stream" to JsonPrimitive(id)))
        }
        return response.use {
            val bytes = it.body.byteStream().readLimited(16 * 1024 * 1024)
            val body = if (buffer == 0) {
                bytes.toString(it.body.contentType()?.charset() ?: Charsets.UTF_8).removePrefix("\uFEFF")
            } else encode(bytes)
            JsonObject(metadata + ("content" to JsonPrimitive(body)))
        }
    }

    private fun request(url: String, options: JsonObject): Request {
        val endpoint = url.toHttpUrl().newBuilder().apply {
            for ((name, value) in (options["params"] as? JsonObject).orEmpty()) {
                val values = value as? JsonArray ?: listOf(value)
                for (entry in values) entry.jsonPrimitive.contentOrNull?.let { addQueryParameter(name, it) }
            }
        }.build()
        val headers = when (val value = options["headers"]) {
            is JsonObject -> value
            is JsonPrimitive -> value.contentOrNull?.let { Json.parseToJsonElement(it).jsonObject }
            else -> null
        } ?: JsonObject(emptyMap())
        val method = options.text("method").ifBlank { "GET" }.uppercase(Locale.ROOT).let {
            if (it == "HEADER") "HEAD" else it
        }
        require(method in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) { "不支持的 Python HTTP 方法" }
        val data = options["data"]?.takeUnless { it is JsonNull }
        val raw = options["body"]?.takeUnless { it is JsonNull }
        require(data == null || raw == null) { "Python HTTP 请求不能同时提供 body 和 data" }
        val body = when {
            raw != null -> {
                val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }
                    ?.value?.jsonPrimitive?.contentOrNull?.toMediaTypeOrNull()
                requireNotNull(contentType) { "Python HTTP 原始请求体需要 Content-Type" }
                when (raw) {
                    is JsonArray -> raw.map { it.jsonPrimitive.int.also { value -> require(value in 0..255) }.toByte() }
                        .toByteArray().toRequestBody(contentType)
                    else -> raw.jsonPrimitive.content.toRequestBody(contentType)
                }
            }
            data != null -> encodeData(data, options.text("postType"))
            method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody()
            else -> null
        }
        return Request.Builder().url(endpoint).method(method, body).apply {
            for ((name, value) in headers) header(name, value.jsonPrimitive.content)
        }.build()
    }

    private fun encodeData(data: JsonElement, type: String): RequestBody = when (type) {
        "", "json" -> data.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())
        "form" -> FormBody.Builder().apply {
            data.jsonObject.forEach { (name, value) -> add(name, value.jsonPrimitive.content) }
        }.build()
        "form-data" -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            data.jsonObject.forEach { (name, value) -> addFormDataPart(name, value.jsonPrimitive.content) }
        }.build()
        else -> error("不支持的 Python HTTP postType")
    }

    override fun close() {
        closed = true
        streams.keys.forEach { streams.remove(it)?.close() }
        sessions.keys.forEach { sessions.remove(it)?.let(network::forgetCookies) }
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}

internal fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
