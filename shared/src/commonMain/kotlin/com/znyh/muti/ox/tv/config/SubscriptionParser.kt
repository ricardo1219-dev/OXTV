package com.znyh.muti.ox.tv.config

import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.encodedPath
import io.ktor.http.takeFrom
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.io.encoding.Base64

data class SpiderArchive(val url: String, val checksum: String?)

enum class SiteProtocol(val type: Int) {
    CMS_XML(0), CMS_JSON(1), LEGACY_JSON(2), CATVOD(3), EXTENDED_HTTP(4)
}

data class Site(
    val key: String,
    val name: String,
    val api: String,
    val jar: SpiderArchive?,
    val extension: String,
    val headers: Map<String, String>,
    val searchable: Boolean,
    val quickSearch: Boolean,
    val language: String,
    val protocol: SiteProtocol = SiteProtocol.CATVOD,
    val categories: List<String> = emptyList(),
    val playUrl: String = "",
    val clickScript: String = "",
    val hidden: Boolean = false,
) {
    val isNode: Boolean get() = protocol == SiteProtocol.CATVOD && api.startsWith("node:")
    val isPython: Boolean get() = protocol == SiteProtocol.CATVOD && !isNode && !api.startsWith("csp_") && api.isPythonSource()
    val isQuickJs: Boolean get() = protocol == SiteProtocol.CATVOD && !isNode && !api.startsWith("csp_") && api.isQuickJsSource()
}

data class HostHeaders(val hosts: List<String>, val headers: Map<String, String>)

data class Subscription(
    val sites: List<Site>,
    val flags: List<String>,
    val headers: List<HostHeaders>,
    val baseUrl: String?,
    val hosts: List<String> = emptyList(),
    val dnsEndpoints: List<String> = emptyList(),
    val proxies: List<HostProxies> = emptyList(),
    val parsers: List<ParseService> = emptyList(),
)

data class HostProxies(val hosts: List<String>, val urls: List<String>)
data class SubscriptionLink(val name: String, val address: String)
data class ParseService(
    val name: String,
    val type: Int,
    val url: String,
    val headers: Map<String, String>,
    val clickScript: String = "",
)

object SubscriptionParser {
    @OptIn(ExperimentalSerializationApi::class)
    private val subscriptionJson = Json { allowComments = true }
    private val base64Prefix = Regex("[A-Za-z0-9]{8}\\*\\*")

    fun depot(text: String, baseUrl: String? = null): List<SubscriptionLink>? {
        val root = subscriptionObject(text)
        root.text("msg").takeIf(String::isNotBlank)?.let { throw IllegalArgumentException(it) }
        if ("urls" !in root) return null
        val links = root.array("urls").mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val address = value.text("url").trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val resolved = runCatching { resolveUrl(address, baseUrl) }.getOrNull() ?: return@mapNotNull null
            val local = resolved.startsWith("file:", ignoreCase = true) &&
                (baseUrl == null || baseUrl.startsWith("file:", ignoreCase = true))
            if (!isHttpUrl(resolved) && !local) return@mapNotNull null
            SubscriptionLink(value.text("name").trim().ifBlank { address }, resolved)
        }.distinctBy(SubscriptionLink::address)
        require(links.isNotEmpty()) { "订阅仓库没有可用地址" }
        return links
    }

    fun parse(text: String, baseUrl: String? = null): Subscription {
        val root = subscriptionObject(text)
        val globalArchive = root.text("spider")
        val sites = root.array("sites").mapNotNull { item ->
            val value = item as? JsonObject ?: return@mapNotNull null
            val key = value.text("key")
            val type = value.text("type").ifBlank { "0" }.toIntOrNull()
            val protocol = SiteProtocol.entries.firstOrNull { it.type == type } ?: return@mapNotNull null
            val rawApi = value.text("api").trim()
            if (key.isBlank() || rawApi.isBlank()) return@mapNotNull null
            val api = when {
                protocol != SiteProtocol.CATVOD ->
                    runCatching { resolveUrl(rawApi, baseUrl) }.getOrNull()?.takeIf(::isHttpUrl)
                rawApi.startsWith("csp_") || rawApi.startsWith("node:") -> rawApi
                rawApi.isQuickJsSource() || rawApi.isPythonSource() ->
                    runCatching { resolveUrl(rawApi, baseUrl) }.getOrNull()?.takeIf {
                        isHttpUrl(it) || it.startsWith("file:") && baseUrl?.startsWith("file:") == true
                    }
                else -> null
            } ?: return@mapNotNull null
            val jar = value.text("jar").ifBlank { globalArchive }
            val extension = when (val raw = value["ext"]) {
                is JsonObject, is JsonArray -> raw.toString()
                is JsonPrimitive -> raw.contentOrNull.orEmpty().let {
                    when {
                        api == "csp_NewCz" && it == "https://www.czzyvideo.com/" -> "https://www.4kcz.com/"
                        it.startsWith("./") || it.startsWith("../") ||
                            protocol == SiteProtocol.EXTENDED_HTTP && it.startsWith("//") -> resolveUrl(it, baseUrl)
                        else -> it
                    }
                }
                else -> ""
            }
            Site(
                key, value.text("name").ifBlank { key }, api,
                jar.takeIf { protocol == SiteProtocol.CATVOD && api.startsWith("csp_") && it.isNotBlank() }
                    ?.let { archive(it, baseUrl) },
                extension, value["header"].headerMap(), value.flag("searchable"),
                value.flag("quickSearch"), value.text("lang"),
                protocol, value.strings("categories"), value.text("playUrl").trim(), value.text("click"),
                hidden = value.text("hide") in setOf("1", "true"),
            )
        }.distinctBy(Site::key)
        require(sites.isNotEmpty()) { "订阅没有可识别的站点" }

        return Subscription(
            sites,
            root.strings("flags"),
            root.array("headers").mapNotNull { item ->
                val value = item as? JsonObject ?: return@mapNotNull null
                HostHeaders(value.strings("host"), value["header"].headerMap())
            },
            baseUrl,
            root.strings("hosts"),
            root.array("doh").mapNotNull { (it as? JsonObject)?.text("url")?.takeIf(String::isNotBlank) },
            root.array("proxy").mapNotNull { item ->
                val value = item as? JsonObject ?: return@mapNotNull null
                HostProxies(value.strings("hosts"), value.strings("urls"))
            },
            root.array("parses").mapNotNull { item ->
                val value = item as? JsonObject ?: return@mapNotNull null
                val url = value.text("url")
                val type = value.text("type").toIntOrNull() ?: 0
                if (type !in 0..1 || url.isBlank()) return@mapNotNull null
                val headers = value["header"] ?: (value["ext"] as? JsonObject)?.get("header")
                ParseService(value.text("name"), type, resolveUrl(url, baseUrl), headers.headerMap(), value.text("click"))
            },
        )
    }

    private fun subscriptionObject(text: String): JsonObject {
        val input = text.trim().removePrefix("\uFEFF").trimStart()
        require(!input.startsWith('<')) { "订阅地址返回了网页，请使用配置接口地址" }
        // FongMi-compatible subscriptions may append a marked Base64 payload to an image.
        val source = if (input.startsWith('{') || input.startsWith("//") || input.startsWith("/*")) {
            input
        } else {
            val prefix = base64Prefix.find(input)
            if (prefix == null) input else {
                val encoded = input.substring(prefix.range.last + 1).filterNot(Char::isWhitespace)
                try {
                    Base64.decode(encoded).decodeToString().trimStart('\uFEFF')
                } catch (failure: IllegalArgumentException) {
                    throw IllegalArgumentException("订阅配置的 Base64 数据无效", failure)
                }
            }
        }
        return subscriptionJson.parseToJsonElement(source) as? JsonObject
            ?: throw IllegalArgumentException("订阅配置需要 JSON 对象")
    }

    private fun archive(value: String, baseUrl: String?): SpiderArchive {
        val url = resolveUrl(value.substringBefore(";md5;").trim(), baseUrl)
        require(url.startsWith("http://") || url.startsWith("https://") ||
            url.startsWith("file:") && baseUrl?.startsWith("file:") == true
        ) { "蜘蛛包需要 HTTP(S) 地址，或来自本地订阅" }
        val checksum = value.substringAfter(";md5;", "").trim().ifEmpty { null }?.let {
            if (it.startsWith("http://") || it.startsWith("https://")) it else it.lowercase().also { hash ->
                require(hash.matches(Regex("[0-9a-f]{32}"))) { "蜘蛛包 MD5 格式有误" }
            }
        }
        // OKTV published this archive alongside oktv.json, but kept the old mirror and checksum.
        if (baseUrl == "https://cdn.jsdelivr.net/gh/2hacc/TVBox@main/oktv.json" &&
            url == "https://raw.kkgithub.com/2hacc/TVBox/main/jar/tvbox.txt" &&
            checksum == "265301f463ec681dcbba91897f20f08b"
        ) {
            return SpiderArchive(
                "https://cdn.jsdelivr.net/gh/2hacc/TVBox@404e001bb06605a5e35ef8feed4d5db0b0d6bc96/jar/tvbox.txt",
                "f98827d83bb8ca104b0b1ead61a98c5b",
            )
        }
        return SpiderArchive(url, checksum)
    }
}

internal fun jsonObject(text: String): JsonObject =
    Json.parseToJsonElement(text.trim().removePrefix("\uFEFF")) as? JsonObject
        ?: throw IllegalArgumentException("响应应为 JSON 对象")

internal fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.array(key: String): List<JsonElement> = get(key) as? JsonArray ?: emptyList()
private fun String.isPythonSource(): Boolean = substringBefore('#').contains(".py", true)
private fun String.isQuickJsSource(): Boolean =
    substringBefore('#').substringBefore('?').let { it.endsWith(".js", true) || it.endsWith(".mjs", true) }
private fun JsonObject.strings(key: String): List<String> = when (val value = get(key)) {
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> listOfNotNull(value.contentOrNull)
    else -> emptyList()
}
private fun JsonObject.flag(key: String): Boolean = text(key) in setOf("", "1", "true")

internal fun JsonElement?.headerMap(): Map<String, String> {
    val value = when (this) {
        is JsonObject -> this
        is JsonPrimitive -> contentOrNull?.takeIf { it.startsWith("{") }?.let(::jsonObject)
        else -> null
    } ?: return emptyMap()
    return value.mapNotNull { (name, data) ->
        (data as? JsonPrimitive)?.contentOrNull?.let { name to it }
    }.toMap()
}

internal fun resolveUrl(value: String, baseUrl: String?): String {
    val scheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    if (scheme.containsMatchIn(value)) return value
    require(!baseUrl.isNullOrBlank()) { "相对路径需要订阅地址" }
    if (value.startsWith("//") && !baseUrl.startsWith("file:")) {
        return baseUrl.substringBefore(':') + ":" + value
    }
    if (baseUrl.startsWith("file:")) {
        val filePath = "/" + baseUrl.removePrefix("file:").trimStart('/')
        val relative = value.replace(" ", "%20")
        val path = if (relative.startsWith('/')) relative else filePath.substringBeforeLast('/') + "/" + relative
        return "file://" + normalizePath(path)
    }
    val builder = URLBuilder(baseUrl)
    builder.parameters.clear()
    builder.fragment = ""
    builder.takeFrom(value)
    builder.encodedPath = normalizePath(builder.encodedPath)
    return builder.buildString()
}

internal fun isHttpUrl(value: String): Boolean {
    if (!value.startsWith("http://", true) && !value.startsWith("https://", true)) return false
    return runCatching {
        val url = URLBuilder(value)
        url.protocol in setOf(URLProtocol.HTTP, URLProtocol.HTTPS) && url.host.isNotBlank()
    }.getOrDefault(false)
}

private fun normalizePath(path: String): String {
    val segments = mutableListOf<String>()
    for (part in path.split('/')) {
        when (part) {
            "." -> Unit
            ".." -> if (segments.size > 1) segments.removeAt(segments.lastIndex)
            else -> segments.add(part)
        }
    }
    return segments.joinToString("/")
}
