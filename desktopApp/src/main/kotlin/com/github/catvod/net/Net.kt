package com.github.catvod.net

import android.app.ActivityThread
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.Base64
import java.util.UUID

class Net private constructor(
    private val network: DesktopNetwork, private val site: Site?,
    private val scope: UUID?, private val parent: Net?,
) : AutoCloseable {
    internal constructor(network: DesktopNetwork, site: Site?) : this(network, site, null, null)
    private constructor(host: Net?) : this(host?.network ?: DesktopNetwork(), host?.site,
        host?.let { UUID.randomUUID() }, host)
    constructor() : this(ActivityThread.currentApplication()?.spiderNet)

    private val lock = Any()
    private val children = mutableSetOf<Net>()
    private val calls = mutableSetOf<Call>()
    @Volatile private var closed = false
    internal val dns get() = network.dns

    init {
        parent?.let {
            synchronized(it.lock) {
                it.checkOpen()
                it.children.add(this)
            }
        }
    }

    fun session(): Net = Net(network, site, UUID.randomUUID(), this)

    fun getCookie(url: String): String = synchronized(lock) {
        checkOpen()
        network.cookie(site, url, scope)
    }

    fun setCookie(url: String, value: String): Boolean = synchronized(lock) {
        checkOpen()
        network.setCookie(site, url, value, scope)
    }

    @Throws(java.io.InterruptedIOException::class)
    fun sleep(milliseconds: Long) {
        checkOpen()
        try {
            Thread.sleep(milliseconds)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("蜘蛛等待已取消").apply { initCause(error) }
        }
    }

    fun get(url: String): String = get(url, null)
    fun get(url: String, headers: Map<String, String>?): String = text(request(url, headers.orEmpty()))
    fun get(url: String, timeout: Int): String = text(request(url, emptyMap()), timeout)
    fun post(url: String, json: String?): String = post(url, json, null)
    fun post(url: String, json: String?, headers: Map<String, String>?): String =
        text(request(url, headers.orEmpty()).newBuilder().post(json.orEmpty()
            .toRequestBody("application/json; charset=utf-8".toMediaType())).build())

    fun json(url: String, options: String?): String = jsonText(url, options).also { Json.parseToJsonElement(it) }

    fun jsonText(url: String, options: String?): String {
        val result = exchange(url, options)
        check(result.code in 200..299) { "HTTP ${result.code}" }
        require(result.content is String) { "JSON 请求需要文本响应" }
        return result.content
    }

    fun req(url: String, options: String?): String {
        val (metadata, content) = reqParts(url, options)
        val fields = Json.parseToJsonElement(metadata as String) as JsonObject
        val value = when (content) {
            is ByteArray -> JsonArray(content.map { JsonPrimitive(it.toInt()) })
            else -> JsonPrimitive(content.toString())
        }
        return JsonObject(fields + ("content" to value)).toString()
    }

    fun reqParts(url: String, options: String?): Array<Any> {
        return try {
            val response = exchange(url, options)
            arrayOf(buildJsonObject {
                put("code", response.code)
                put("headers", response.headers)
            }.toString(), response.content)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: Exception) {
            arrayOf(buildJsonObject {
                put("code", -1)
                put("headers", JsonObject(emptyMap()))
                put("error", failure.message.orEmpty())
            }.toString(), "")
        }
    }

    private data class Result(val code: Int, val headers: JsonObject, val content: Any)

    private fun exchange(url: String, options: String?): Result {
        val config = options?.takeIf(String::isNotBlank)?.let { Json.parseToJsonElement(it) as JsonObject }.orEmpty()
        val headers = config["headers"].stringMap()
        val source = url.toHttpUrl().newBuilder().apply {
            config["params"].stringMap().forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val method = (config["method"].text() ?: "GET").uppercase()
        val builder = request(source.toString(), headers).newBuilder()
        val body = when {
            method == "HEAD" || method == "GET" -> null
            config["postType"].text().equals("form", true) -> FormBody.Builder().apply {
                config["data"].stringMap().forEach { (key, value) -> add(key, value) }
            }.build()
            else -> (config["body"].text() ?: config["data"].text() ?: config["data"]?.toString()).orEmpty()
                .toRequestBody(headers.entries.firstOrNull { it.key.equals("Content-Type", true) }
                    ?.value.orEmpty().ifBlank { "application/json; charset=utf-8" }.toMediaType())
        }
        val limit = config["maxBytes"].text()?.toIntOrNull()?.coerceIn(1, BodyLimit) ?: BodyLimit
        return execute(builder.method(method, body).build(), config["timeout"].text()?.toIntOrNull(),
            config["redirect"].text() != "0") { response ->
            val metadata = JsonObject(response.headers.toMultimap().mapValues { (_, values) ->
                if (values.size == 1) JsonPrimitive(values.first()) else JsonArray(values.map(::JsonPrimitive))
            })
            val bytes = response.body.byteStream().readLimited(limit)
            val content = when (config["buffer"].text()) {
                "1", "3" -> bytes
                "2" -> Base64.getEncoder().encodeToString(bytes)
                else -> bytes.toString(response.charset())
            }
            Result(response.code, metadata, content)
        }
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.stringMap(): Map<String, String> {
        val objectValue = when (this) {
            is JsonObject -> this
            is JsonPrimitive -> contentOrNull?.let { Json.parseToJsonElement(it) as? JsonObject }
            else -> null
        }
        return objectValue.orEmpty().mapNotNull { (key, value) -> value.text()?.let { key to it } }.toMap()
    }

    private fun request(url: String, headers: Map<String, String>): Request =
        Request.Builder().url(url).apply { headers.forEach { (key, value) -> header(key, value) } }.build()

    private fun Response.charset() = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8

    private fun text(request: Request, timeout: Int? = null): String = execute(request, timeout) {
        it.body.byteStream().readLimited(BodyLimit).toString(it.charset())
    }

    private fun checkOpen() = check(!closed) { "蜘蛛网络会话已关闭" }

    private fun <T> execute(
        request: Request, timeout: Int?, redirect: Boolean = true, read: (Response) -> T,
    ): T {
        checkOpen()
        var current: Call? = null
        try {
            return network.execute(request, site, timeout, redirect, cookieScope = scope, onCall = { next ->
                synchronized(lock) {
                    checkOpen()
                    current?.let(calls::remove)
                    current = next
                    calls.add(next)
                }
            }).use(read)
        } finally {
            synchronized(lock) { current?.let(calls::remove) }
            if (closed) scope?.let(network::forgetCookies)
        }
    }

    override fun close() {
        val owned = synchronized(lock) {
            if (closed) return
            closed = true
            calls.forEach(Call::cancel)
            calls.clear()
            children.toList().also { children.clear() }
        }
        owned.forEach(Net::close)
        parent?.let {
            scope?.let(network::forgetCookies)
            synchronized(it.lock) { it.children.remove(this) }
        }
    }

    private companion object {
        const val BodyLimit = 8 * 1024 * 1024
    }
}
