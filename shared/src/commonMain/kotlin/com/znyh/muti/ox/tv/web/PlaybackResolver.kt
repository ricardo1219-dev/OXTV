package com.znyh.muti.ox.tv.web

import com.znyh.muti.ox.tv.config.ParseService
import com.znyh.muti.ox.tv.config.headerMap
import com.znyh.muti.ox.tv.config.isHttpUrl
import com.znyh.muti.ox.tv.config.jsonObject
import com.znyh.muti.ox.tv.config.resolveUrl
import com.znyh.muti.ox.tv.config.text
import com.znyh.muti.ox.tv.site.MediaRequest
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

data class WebDocument(val url: String, val contentType: String, val body: String)

data class WebPageRequest(val url: String, val headers: Map<String, String>, val useSite: Boolean, val script: String)
data class SniffedMedia(val url: String, val contentType: String, val headers: Map<String, String>)

class PlaybackResolver(
    private val sniff: suspend (WebPageRequest) -> SniffedMedia? = { null },
    private val get: suspend (String, Map<String, String>, Boolean) -> WebDocument,
) {
    suspend fun resolve(request: MediaRequest, parsers: List<ParseService>): MediaRequest {
        if (!request.needsParsing) return request
        val candidates = when {
            request.parserHint.startsWith("parse:") -> {
                val name = request.parserHint.removePrefix("parse:")
                listOfNotNull(parsers.firstOrNull { it.name == name })
            }
            request.parserHint.startsWith("json:") ->
                listOf(ParseService("", 1, request.parserHint.removePrefix("json:"), emptyMap()))
            request.useParseService -> parsers
            else -> emptyList()
        }
        for (parser in candidates) {
            if (!isHttpUrl(parser.url)) continue
            try {
                val url = parser.url + request.url
                val headers = parser.headers.ifEmpty { request.headers.forOrigin(request.url, url) }
                if (parser.type == 0) return fromPage(request, WebPageRequest(url, headers, false,
                    request.clickScript.ifBlank { parser.clickScript }))
                val page = get(url, headers, false)
                val root = jsonObject(page.body)
                val nested = root["data"] as? JsonObject
                val address = root.text("url").ifBlank { nested?.text("url").orEmpty() }
                if (address.isBlank()) continue
                val target = resolveUrl(address, page.url)
                if (!isHttpUrl(target)) continue
                val parsedHeaders = (root["header"] ?: nested?.get("header")).headerMap().ifEmpty {
                    listOf("User-Agent", "Referer", "Cookie").mapNotNull { name ->
                        val value = root.keys.firstOrNull { it.equals(name, true) || name == "User-Agent" && it.equals("ua", true) }
                            ?.let(root::text)
                        value?.takeIf(String::isNotBlank)?.let { name to it }
                    }.toMap()
                }
                return request.copy(url = target, needsParsing = false,
                    headers = parsedHeaders.ifEmpty { headers.forOrigin(page.url, target) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                continue
            }
        }
        return fromPage(request, WebPageRequest(request.url, request.headers, true, request.clickScript))
    }

    private suspend fun fromPage(request: MediaRequest, input: WebPageRequest): MediaRequest {
        val page = get(input.url, input.headers, input.useSite)
        val headers = input.headers.forOrigin(input.url, page.url)
        if (isMediaResponse(page.url, page.contentType)) {
            return request.copy(url = page.url, headers = headers, needsParsing = false,
                format = page.contentType.ifBlank { request.format })
        }
        val html = page.body.replace("\\/", "/").replace("&amp;", "&")
        val static = StaticMedia.findAll(html).map { resolveUrl(it.groupValues[1], page.url) }.firstOrNull(::isHttpUrl)
        if (static == null || input.script.isNotBlank()) {
            val found = sniff(input.copy(url = page.url, headers = headers, useSite = input.useSite && sameOrigin(input.url, page.url)))
            if (found != null && isHttpUrl(found.url)) {
                return request.copy(url = found.url, headers = found.headers, needsParsing = false,
                    format = found.contentType.ifBlank { request.format })
            }
        }
        checkNotNull(static) { "网页解析未找到可播放的媒体" }
        val mediaHeaders = headers.forOrigin(page.url, static).filterKeys { !it.equals("Referer", true) }
        return request.copy(url = static, needsParsing = false, headers = mediaHeaders + ("Referer" to page.url))
    }
}

private const val MediaExtensions = "m3u8|mpd|mp4|mkv|webm|flv|mp3|m4a|aac"
private val StaticMedia = Regex("""(?i)["']([^"'<>\s]+\.(?:$MediaExtensions)(?:[?#][^"'<>\s]*)?)["']""")
private val MediaSuffix = Regex("""(?i)\.(?:$MediaExtensions)$""")

fun isMediaResponse(url: String, contentType: String): Boolean {
    if (!isHttpUrl(url)) return false
    val path = url.substringBefore('#').substringBefore('?')
    val mime = contentType.substringBefore(';').trim().lowercase()
    if (mime == "text/html" || mime.endsWith("json") || mime.contains("javascript") || mime.startsWith("image/") ||
        path.endsWith(".ts", true) || path.endsWith(".m4s", true)) return false
    return mime.contains("mpegurl") || mime == "application/dash+xml" || mime.startsWith("video/") ||
        mime.startsWith("audio/") || MediaSuffix.containsMatchIn(path) || path.contains("/video/tos/")
}

private fun Map<String, String>.forOrigin(source: String, target: String): Map<String, String> =
    if (sameOrigin(source, target)) this else filterKeys { it.equals("User-Agent", true) }

private fun sameOrigin(source: String, target: String): Boolean {
    val (a, b) = Url(source) to Url(target)
    return a.protocol == b.protocol && a.host.equals(b.host, true) && a.port == b.port
}
