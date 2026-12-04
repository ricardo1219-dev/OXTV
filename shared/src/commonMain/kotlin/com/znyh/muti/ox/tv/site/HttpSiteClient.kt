package com.znyh.muti.ox.tv.site

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SiteProtocol
import com.znyh.muti.ox.tv.config.isHttpUrl
import com.znyh.muti.ox.tv.config.resolveUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

data class SiteHttpResponse(val url: String, val body: String)

class HttpSiteClient(
    private val request: suspend (site: Site?, url: String, parameters: Map<String, String>, formPost: Boolean) -> SiteHttpResponse,
    private val parseXml: (String) -> Catalog,
) {
    private val extensions = mutableMapOf<String, String>()
    private val extensionLock = Mutex()

    suspend fun home(site: Site, fallbackToCategory: Boolean = true): Catalog {
        val home = if (site.protocol == SiteProtocol.EXTENDED_HTTP) {
            catalog(site, call(site, mapOf("filter" to "true")))
        } else {
            hydratePosters(site, catalog(site, request(site, site.api, emptyMap(), false)))
        }
        val byName = home.categories.associateBy(Category::name)
        val categories = site.categories.mapNotNull(byName::get).ifEmpty { home.categories }
        val visible = if (fallbackToCategory && home.items.isEmpty() && categories.isNotEmpty()) {
            category(site, categories.first().id, 1, emptyMap())
        } else {
            home
        }
        return visible.copy(items = visible.items.distinctBy(Title::id), categories = categories)
    }

    suspend fun category(site: Site, id: String, page: Int, filters: Map<String, String>): Catalog {
        val parameters = mutableMapOf("ac" to site.action, "t" to id, "pg" to page.toString())
        val filterJson = JsonObject(filters.mapValues { JsonPrimitive(it.value) }).toString()
        when (site.protocol) {
            SiteProtocol.CMS_JSON -> if (filters.isNotEmpty()) parameters["f"] = filterJson
            SiteProtocol.EXTENDED_HTTP -> parameters["ext"] = Base64.UrlSafe.encode(filterJson.encodeToByteArray())
            else -> Unit
        }
        return catalog(site, call(site, parameters))
    }

    suspend fun search(site: Site, keyword: String, quick: Boolean, page: Int): Catalog {
        val parameters = mutableMapOf("wd" to keyword, "quick" to quick.toString(), "extend" to "")
        if (page != 1) parameters["pg"] = page.toString()
        return hydratePosters(site, catalog(site, call(site, parameters)))
    }

    suspend fun detail(site: Site, id: String): Title =
        catalog(site, call(site, mapOf("ac" to site.action, "ids" to id))).items.firstOrNull()
            ?: error("站点没有返回详情")

    suspend fun playback(site: Site, flag: String, id: String, flags: List<String>): MediaRequest {
        if (site.protocol == SiteProtocol.EXTENDED_HTTP) {
            val response = call(site, mapOf("play" to id, "flag" to flag))
            return withContext(Dispatchers.Default) {
                val media = SiteResponse.playback(response.body, flag, flags)
                media.copy(
                    url = resolveUrl(media.url, response.url),
                    headers = media.headers.ifEmpty { site.headers },
                    qualities = media.qualities.map { it.copy(url = resolveUrl(it.url, response.url)) },
                    subtitles = media.subtitles.mapNotNull { subtitle ->
                        runCatching { subtitle.copy(url = resolveUrl(subtitle.url, response.url)) }.getOrNull()
                    },
                )
            }
        }
        val address = resolveUrl(site.playUrl + id.trim(), site.api)
        val parse = site.playUrl.isNotEmpty() || !isMediaUrl(address)
        return MediaRequest(
            url = address,
            headers = site.headers,
            needsParsing = parse,
            useParseService = parse && site.playUrl.isEmpty() && flag in flags,
        )
    }

    private suspend fun call(site: Site, parameters: Map<String, String>): SiteHttpResponse {
        val extension = extension(site)
        val values = if (extension.isEmpty()) parameters else parameters + ("extend" to extension)
        return request(site, site.api, values, extension.length > 1000)
    }

    private suspend fun extension(site: Site): String {
        val configured = site.extension
        if (site.protocol != SiteProtocol.EXTENDED_HTTP || !isHttpUrl(configured)) return configured
        extensionLock.withLock { extensions[site.key] }?.let { return it }
        // 搜索可以先于首页发起，首次访问该站点时也要取扩展配置。
        val loaded = optional { request(null, configured, emptyMap(), false).body.trim() }
            ?.takeIf(String::isNotEmpty) ?: return configured
        return extensionLock.withLock { extensions.getOrPut(site.key) { loaded } }
    }

    private suspend fun catalog(site: Site, response: SiteHttpResponse): Catalog = withContext(Dispatchers.Default) {
        val cms = site.protocol != SiteProtocol.EXTENDED_HTTP
        val catalog = if (site.protocol == SiteProtocol.CMS_XML) parseXml(response.body)
            else SiteResponse.catalog(response.body, cms = cms)
        catalog.copy(items = catalog.items.map { title ->
            val poster = title.posterUrl
            val suffix = posterHeader.find(poster)?.range?.first ?: poster.length
            title.copy(
                posterUrl = if (poster.isEmpty()) poster
                    else resolveUrl(poster.take(suffix), response.url) + poster.drop(suffix),
                lines = if (!cms || site.playUrl.isNotEmpty()) title.lines else title.lines.map { line ->
                    line.copy(episodes = line.episodes.map { it.copy(id = resolveUrl(it.id.trim(), response.url)) })
                },
            )
        })
    }

    private suspend fun hydratePosters(site: Site, catalog: Catalog): Catalog {
        if (site.protocol == SiteProtocol.EXTENDED_HTTP ||
            catalog.items.firstOrNull()?.posterUrl != ""
        ) return catalog
        val items = catalog.items.filter { site.categories.isEmpty() || it.type in site.categories }
        if (items.isEmpty()) return catalog.copy(items = emptyList())
        val ids = items.joinToString(",", transform = Title::id)
        val detail = optional { catalog(site, request(site, site.api, mapOf("ac" to site.action, "ids" to ids), false)) }
        val byId = detail?.items.orEmpty().associateBy(Title::id)
        return catalog.copy(items = items.map { byId[it.id] ?: it })
    }

    private val Site.action: String get() = if (protocol == SiteProtocol.CMS_XML) "videolist" else "detail"

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        val posterHeader = Regex("@(?:Headers|Referer|Referrer|User-Agent|UA|Cookie)=", RegexOption.IGNORE_CASE)
        val mediaExtensions = setOf("m3u8", "mpd", "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv",
            "ts", "m2ts", "mpeg", "mpg", "wmv", "rmvb", "3gp", "mp3", "m4a", "aac", "flac", "ogg", "wav")

        fun isMediaUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#')
            if (url.contains("url=http", true) || url.contains("v=http", true)) return false
            return path.substringAfterLast('.').lowercase() in mediaExtensions
        }
    }
}
