package com.znyh.muti.ox.tv.desktop.quickjs

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.SpiderNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URI
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64

internal class QuickJsHost(
    private val site: Site,
    private val storage: File,
    desktopNetwork: DesktopNetwork,
    private val proxy: String,
) : AutoCloseable {
    val network = SpiderNetwork(desktopNetwork, site)

    fun bind(js: QuickJs) {
        js.function("__oxtvHost") { raw ->
            sync(raw[0] as String, arguments(raw)).toString()
        }
        js.asyncFunction("__oxtvHostAsync") { raw ->
            invoke(raw[0] as String, arguments(raw)).toString()
        }
    }

    private fun arguments(raw: Array<Any?>): JsonArray =
        Json.parseToJsonElement(raw[1] as String).jsonArray

    private fun sync(method: String, args: JsonArray): JsonElement = when (method) {
        "siteKey" -> JsonPrimitive(site.key)
        "getUserAgent" -> JsonPrimitive(site.headers.entries
            .firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty())
        "getCookie", "setCookie" -> network.call(method, JsonArray(args.dropLast(1)),
            args.lastOrNull()?.jsonPrimitive?.intOrNull)
        "session", "closeStream" -> network.call(method, args, null)
        "closeSession" -> network.call(method, args, args[0].jsonPrimitive.int)
        "proxyUrl" -> JsonPrimitive(proxy.toHttpUrl().newBuilder().apply {
            addQueryParameter("do", "js")
            addQueryParameter("siteKey", site.key)
            for ((key, value) in args[0].jsonObject) {
                require(key != "siteKey" && key != "do") { "QuickJS 代理参数不能覆盖站点路由" }
                addQueryParameter(key, value.jsonPrimitive.content)
            }
        }.build().toString())
        "local" -> local(args.text(0), args.text(1), args.getOrNull(2))
        "clearPersistentCache" -> JsonPrimitive(storage.resolve("cache").deleteRecursively())
        "joinUrl" -> JsonPrimitive(args.text(0).toHttpUrlOrNull()?.resolve(args.text(1))?.toString()
            ?: URI(args.text(0)).resolve(args.text(1)).normalize().toASCIIString())
        "htmlQuery" -> Json.parseToJsonElement(HtmlQuery.query(args.text(0), args[1].toString()))
        "md5X" -> JsonPrimitive(Crypto.md5(args.text(0)))
        "sha256X" -> JsonPrimitive(Crypto.sha256(args.text(0)))
        "randomX" -> JsonPrimitive(Crypto.randomUrlSafe(args[0].jsonPrimitive.int))
        "aesX" -> JsonPrimitive(Crypto.aes(args.text(0), args.flag(1), args.text(2), args.flag(3),
            args.text(4), args.text(5), args.flag(6)))
        "desX" -> JsonPrimitive(Crypto.des(args.text(0), args.flag(1), args.text(2), args.flag(3),
            args.text(4), args.text(5), args.flag(6)))
        "rsaX" -> JsonPrimitive(Crypto.rsa(args.text(0), args.flag(1), args.flag(2), args.text(3),
            args.flag(4), args.text(5), args.flag(6)))
        "atob" -> JsonPrimitive(decodeBase64(args.text(0)).toString(Charsets.ISO_8859_1))
        "btoa" -> JsonPrimitive(Base64.getEncoder().encodeToString(args.text(0).toByteArray(Charsets.ISO_8859_1)))
        "encodeUtf8" -> JsonPrimitive(Base64.getEncoder().encodeToString(args.text(0).encodeToByteArray()))
        "decodeText" -> JsonPrimitive(decodeBase64(args.text(0)).toString(Charset.forName(args.text(1))))
        else -> error("不支持的 QuickJS 宿主调用")
    }

    private suspend fun invoke(method: String, args: JsonArray): JsonElement = when (method) {
        "request", "stream" -> runInterruptible(Dispatchers.IO) {
            network.call(method, JsonArray(args.take(2)), args.getOrNull(2)?.jsonPrimitive?.intOrNull)
        }
        "read" -> runInterruptible(Dispatchers.IO) { network.call(method, args, null) }
        "sleep" -> {
            delay(args[0].jsonPrimitive.long)
            JsonNull
        }
        "eval" -> withTimeout(10_000) {
            val runtime = QuickJs.create(Dispatchers.IO)
            try {
                runtime.evaluationTimeoutMillis = 10_000
                runtime.memoryLimit = 64L * 1024 * 1024
                var result: String? = null
                runtime.function("__oxtvResult") { values -> result = values[0] as? String }
                runtime.evaluate<Any?>(
                    "__oxtvResult(JSON.stringify(await (0, eval)(${args[0]})))", asModule = true,
                )
                result?.let(Json::parseToJsonElement) ?: JsonNull
            } finally {
                runtime.close()
            }
        }
        else -> error("不支持的 QuickJS 异步宿主调用")
    }

    private fun local(operation: String, key: String, value: JsonElement?): JsonElement {
        val folder = storage.resolve(if (key.startsWith("__quickjs_cache__")) "cache" else "local")
        val file = folder.resolve(Crypto.sha256(key))
        return when (operation) {
            "get" -> {
                val content = if (file.isFile) file.inputStream().use { it.readLimited(1_048_576).decodeToString() }
                    else null
                buildJsonObject {
                    put("found", content != null)
                    content?.let { put("value", Json.parseToJsonElement(it)) }
                }
            }
            "set" -> {
                val content = (value ?: JsonNull).jsonPrimitive.content
                require(content.encodeToByteArray().size <= 1_048_576) { "QuickJS 本地数据过大" }
                folder.mkdirs()
                val temporary = Files.createTempFile(folder.toPath(), "pending-", ".json")
                try {
                    Files.writeString(temporary, content)
                    Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temporary)
                }
                JsonObject(emptyMap())
            }
            "delete" -> {
                Files.deleteIfExists(file.toPath())
                JsonObject(emptyMap())
            }
            else -> error("不支持的 QuickJS 本地存储操作")
        }
    }

    override fun close() = network.close()

    private fun JsonArray.text(index: Int): String = get(index).jsonPrimitive.content
    private fun JsonArray.flag(index: Int): Boolean = get(index).jsonPrimitive.boolean
    private fun decodeBase64(value: String): ByteArray = Base64.getMimeDecoder().decode(value)
}
