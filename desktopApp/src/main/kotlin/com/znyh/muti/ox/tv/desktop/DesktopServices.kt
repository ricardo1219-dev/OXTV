package com.znyh.muti.ox.tv.desktop

import androidx.compose.ui.graphics.ImageBitmap
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.Subscription
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.Playback
import com.znyh.muti.ox.tv.search.SearchSession
import com.znyh.muti.ox.tv.search.SearchSettings
import com.znyh.muti.ox.tv.site.CmsXml
import com.znyh.muti.ox.tv.site.HttpSiteClient
import com.znyh.muti.ox.tv.site.SiteHttpResponse
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import com.znyh.muti.ox.tv.web.PlaybackResolver
import com.znyh.muti.ox.tv.web.WebDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Executors
import java.util.prefs.Preferences

internal class DesktopServices(
    private val root: File,
    private val preferences: Preferences = Preferences.userRoot().node("/com/znyh/muti/ox/tv/desktop"),
) : AutoCloseable {
    private class Session(root: File, val subscription: Subscription?, val posterScope: String) : AutoCloseable {
        val network = DesktopNetwork(subscription)
        val relay = MediaRelay(network)
        val runtime = DesktopSpiderRuntime(root, network, relay.proxyEndpoint, relay::legacyProxyUrl)
        val client = SpiderSourceClient(runtime, HttpSiteClient(::requestSite, CmsXml::parse))

        init {
            relay.proxy = { siteKey, parameters ->
                subscription?.sites?.firstOrNull { it.key == siteKey }?.let { runtime.proxy(it, parameters) }
            }
        }

        private suspend fun requestSite(
            site: Site?,
            url: String,
            parameters: Map<String, String>,
            formPost: Boolean,
        ): SiteHttpResponse = runInterruptible(Dispatchers.IO) {
            val endpoint = requireNotNull(url.toHttpUrlOrNull()) { "站点地址需要 HTTP(S) URL" }
            val request = Request.Builder().apply {
                if (formPost) {
                    url(endpoint)
                    post(FormBody.Builder().apply { parameters.forEach { (key, value) -> add(key, value) } }.build())
                } else {
                    url(endpoint.newBuilder().apply {
                        parameters.forEach { (key, value) -> addQueryParameter(key, value) }
                    }.build())
                }
            }.build()
            network.execute(request, site).use { response ->
                check(response.isSuccessful) { "站点请求失败（HTTP ${response.code}）" }
                val body = checkNotNull(response.body)
                val bytes = body.byteStream().readLimited(SiteResponseLimit)
                val charset = body.contentType()?.charset() ?: Charsets.UTF_8
                SiteHttpResponse(response.request.url.toString(), bytes.toString(charset))
            }
        }

        override fun close() {
            relay.close()
            runtime.close()
        }
    }

    private val retire = Executors.newSingleThreadExecutor { Thread(it, "oxtv-cleanup").apply { isDaemon = true } }
    @Volatile private var current = Session(root.resolve("direct"), null, "direct")
    private val posters = DesktopPosters(root.resolve("image-cache"))
    val playbackHistory = DesktopPlaybackHistory(root)
    val imageCacheState = posters.cacheState

    suspend fun refreshImageCacheSize() = posters.refreshCacheSize()

    suspend fun clearImageCache() = posters.clearCache()

    suspend fun poster(url: String): ImageBitmap? {
        val session = current
        return posters.load(url, session.network, session.subscription?.baseUrl, session.posterScope)
    }

    suspend fun import(source: ImportInput): SearchSession = runInterruptible(Dispatchers.IO) {
        val (text, base) = when (source) {
            is ImportInput.Text -> source.text to null
            is ImportInput.Url -> current.network.execute(Request.Builder().url(source.url).build()).use {
                check(it.isSuccessful) { "订阅请求失败（HTTP ${it.code}）" }
                (checkNotNull(it.body).byteStream().readLimited(ConfigLimit).decodeToString()) to it.request.url.toString()
            }
            is ImportInput.File -> File(URI(source.uri)).inputStream().use {
                it.readLimited(ConfigLimit).decodeToString() to source.uri
            }
        }
        require(text.encodeToByteArray().size <= ConfigLimit) { "订阅配置超过 4 MiB" }
        val subscription = SubscriptionParser.parse(text, base)
        val runtimeKey = hash(base ?: text)
        val next = Session(root.resolve(runtimeKey), subscription, hash("${base.orEmpty()}\u0000$text"))
        val old = current
        current = next
        retire.execute(old::close)
        runCatching {
            val url = (source as? ImportInput.Url)?.url
            if (url != null && url.length <= Preferences.MAX_VALUE_LENGTH) {
                preferences.put(SubscriptionUrlKey, url)
            } else {
                preferences.remove(SubscriptionUrlKey)
            }
            preferences.flush()
        }
        val configUrls = subscription.sites.filter { it.isWexConfig() }
            .associate { it.key to next.relay.spiderConfigUrl(it.key) }
        val historyScope = (source as? ImportInput.Url)?.url?.let(::hash) ?: runtimeKey
        SearchSession(subscription, next.client, configUrls, historyScope)
    }

    suspend fun mediaUrl(playback: Playback): String {
        if (playback.localFile) {
            val file = File(URI(playback.request.url))
            require(file.isFile && file.canRead()) { "无法读取媒体文件" }
            return file.absolutePath
        }
        require(playback.request.url.toHttpUrlOrNull() != null) { "播放地址需要 HTTP(S) URL" }
        val session = current
        val resolver = PlaybackResolver { url, headers, useSite ->
            runInterruptible(Dispatchers.IO) {
                val request = Request.Builder().url(url).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
                session.network.execute(request, playback.site.takeIf { useSite }).use {
                    check(it.isSuccessful) { "解析服务返回 HTTP ${it.code} " }
                    val contentType = it.header("Content-Type").orEmpty()
                    val text = if (contentType.startsWith("video/") || contentType.startsWith("audio/")) ""
                        else checkNotNull(it.body).byteStream().readLimited(2 * 1024 * 1024).decodeToString()
                    WebDocument(it.request.url.toString(), contentType, text)
                }
            }
        }
        val request = resolver.resolve(playback.request, session.subscription?.parsers.orEmpty())
        val target = checkNotNull(request.url.toHttpUrlOrNull()) { "解析结果需要 HTTP(S) URL" }
        val getFromSite = playback.site?.takeIf {
            playback.request.url.toHttpUrlOrNull()?.sameOrigin(target) == true
        }
        // libmpv resolves MPEG-DASH segment templates relative to the original MPD.
        if (playback.site == null && request.headers.isEmpty() && target.encodedPath.endsWith(".mpd", true)) {
            return request.url
        }
        return session.relay.open(request, getFromSite)
    }

    fun savedSubscriptionUrl(): String? = preferences.get(SubscriptionUrlKey, null)

    fun history(): List<String> = preferences.get("searchHistory", "").lineSequence().filter(String::isNotBlank).toList()

    fun saveHistory(entries: List<String>) {
        preferences.put("searchHistory", entries.joinToString("\n").take(8000))
    }

    fun searchSettings(): SearchSettings {
        val defaults = SearchSettings()
        val values = preferences.get(SearchSettingsKey, "").split(',', limit = 2)
        return SearchSettings(
            siteTimeoutSeconds = values[0].toIntOrNull()?.takeIf { it > 0 } ?: defaults.siteTimeoutSeconds,
            concurrency = values.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: defaults.concurrency,
        )
    }

    suspend fun saveSearchSettings(settings: SearchSettings): Unit = withContext(Dispatchers.IO) {
        val previous = preferences.get(SearchSettingsKey, null)
        preferences.put(SearchSettingsKey, "${settings.siteTimeoutSeconds},${settings.concurrency}")
        try {
            preferences.flush()
        } catch (failure: Exception) {
            if (previous == null) preferences.remove(SearchSettingsKey) else preferences.put(SearchSettingsKey, previous)
            throw failure
        }
    }

    fun privatePlayback(): Boolean = preferences.getBoolean("privatePlayback", false)

    fun savePrivatePlayback(enabled: Boolean) {
        preferences.putBoolean("privatePlayback", enabled)
    }

    override fun close() {
        retire.execute(current::close)
        retire.shutdown()
        playbackHistory.close()
    }

    private companion object {
        const val ConfigLimit = 4 * 1024 * 1024
        const val SiteResponseLimit = 8 * 1024 * 1024
        const val SubscriptionUrlKey = "subscriptionUrl"
        const val SearchSettingsKey = "searchSettings"

        fun hash(value: String): String = HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
    }
}
