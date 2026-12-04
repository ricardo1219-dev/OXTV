package com.znyh.muti.ox.tv.web

import com.znyh.muti.ox.tv.config.ParseService
import com.znyh.muti.ox.tv.config.headerMap
import com.znyh.muti.ox.tv.config.jsonObject
import com.znyh.muti.ox.tv.config.resolveUrl
import com.znyh.muti.ox.tv.config.text
import com.znyh.muti.ox.tv.site.MediaRequest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

data class WebDocument(val url: String, val contentType: String, val body: String)

class PlaybackResolver(private val get: suspend (String, Map<String, String>, Boolean) -> WebDocument) {
    suspend fun resolve(request: MediaRequest, parsers: List<ParseService>): MediaRequest {
        if (!request.needsParsing) return request
        if (request.useParseService) {
            for (parser in parsers) {
                if (!isWebUrl(parser.url)) continue
                try {
                    val page = get(parser.url + request.url, parser.headers, false)
                    if (parser.type == 0) return fromPage(request, page, parser.headers)
                    val root = jsonObject(page.body)
                    val nested = root["data"] as? JsonObject
                    val url = root.text("url").ifBlank { nested?.text("url").orEmpty() }
                    if (url.isBlank()) continue
                    val headers = (root["header"] ?: nested?.get("header")).headerMap()
                    val target = resolveUrl(url, page.url)
                    if (isWebUrl(target)) return request.copy(url = target, needsParsing = false, headers = headers)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
            }
        }
        return fromPage(request, get(request.url, request.headers, true), request.headers)
    }

    private fun fromPage(request: MediaRequest, page: WebDocument, headers: Map<String, String>): MediaRequest {
        if (page.contentType.startsWith("video/") || page.contentType.startsWith("audio/") ||
            page.contentType.contains("mpegurl", true) || page.contentType.contains("dash+xml", true)
        ) return request.copy(url = page.url, headers = headers, needsParsing = false)
        val html = page.body.replace("\\/", "/").replace("&amp;", "&")
        val match = Regex("""(?i)["']([^"'<>\s]+\.(?:m3u8|mpd|mp4|mkv|webm)(?:\?[^"'<>\s]*)?)["']""")
            .findAll(html).map { resolveUrl(it.groupValues[1], page.url) }.firstOrNull(::isWebUrl)
            ?: error("网页没有暴露直接媒体地址")
        val withoutSecrets = headers.filterKeys { name ->
            !name.equals("Cookie", true) && !name.equals("Authorization", true) && !name.equals("Referer", true)
        }
        return request.copy(url = match, needsParsing = false, headers = withoutSecrets + ("Referer" to page.url))
    }

    private fun isWebUrl(url: String) = url.startsWith("http://") || url.startsWith("https://")
}
