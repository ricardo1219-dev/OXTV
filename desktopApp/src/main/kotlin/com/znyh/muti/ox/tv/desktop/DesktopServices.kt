package com.znyh.muti.ox.tv.desktop

import androidx.compose.ui.graphics.ImageBitmap
import com.google.gson.Gson
import com.znyh.muti.ox.tv.config.NodeConfig
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SiteProtocol
import com.znyh.muti.ox.tv.config.Subscription
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.desktop.nodejs.DesktopNodeRuntime
import com.znyh.muti.ox.tv.desktop.python.DesktopPythonRuntime
import com.znyh.muti.ox.tv.desktop.quickjs.DesktopQuickJsRuntime
import com.znyh.muti.ox.tv.playback.AdvancedPlaybackSettings
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.Playback
import com.znyh.muti.ox.tv.search.SavedSubscription
import com.znyh.muti.ox.tv.search.SearchSession
import com.znyh.muti.ox.tv.search.SearchSettings
import com.znyh.muti.ox.tv.search.SubscriptionLibrary
import com.znyh.muti.ox.tv.search.SubscriptionLoadFailure
import com.znyh.muti.ox.tv.site.CmsXml
import com.znyh.muti.ox.tv.site.HttpSiteClient
import com.znyh.muti.ox.tv.site.SiteHttpResponse
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import com.znyh.muti.ox.tv.subtitle.Subtitle
import com.znyh.muti.ox.tv.subtitle.SubtitleAppearance
import com.znyh.muti.ox.tv.subtitle.matchingSubtitleNames
import com.znyh.muti.ox.tv.web.PlaybackResolver
import com.znyh.muti.ox.tv.web.WebDocument
import com.znyh.muti.ox.tv.web.isMediaResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences

internal data class DesktopMedia(val url: String, val subtitles: List<Subtitle>)

internal class DesktopServices(
    private val root: File,
    private val preferences: Preferences = Preferences.userRoot().node("/com/znyh/muti/ox/tv/desktop"),
    private val browser: DesktopBrowser? = null,
) : AutoCloseable {
    private class Session(
        root: File, val subscription: Subscription?, val posterScope: String,
        private val node: DesktopNodeRuntime? = null,
    ) : AutoCloseable {
        val network = DesktopNetwork(subscription)
        val relay = MediaRelay(network)
        val runtime = DesktopSpiderRuntime(root, network, relay.proxyEndpoint, relay::legacyProxyUrl, relay::archiveProxyUrl)
        private val python = DesktopPythonRuntime(root.resolve("python"), network, relay::legacyProxyUrl)
        private val quickJs = DesktopQuickJsRuntime(root.resolve("quickjs"), network, relay::legacyProxyUrl)
        val client = SpiderSourceClient(object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String = when {
                site.isNode -> requireNode().call(site, operation)
                site.isQuickJs -> quickJs.call(site, operation)
                site.isPython -> python.call(site, operation)
                else -> runtime.call(site, operation)
            }
        }, HttpSiteClient(::requestSite, CmsXml::parse))

        init {
            relay.archiveProxy = runtime::proxyArchive
            relay.proxy = { siteKey, parameters -> proxy(siteKey, parameters, false) }
            relay.siteProxy = { siteKey, parameters -> proxy(siteKey, parameters, true) }
        }

        private fun proxy(siteKey: String, parameters: Map<String, String>, siteScoped: Boolean): Array<Any>? {
            val site = subscription?.sites?.firstOrNull { it.key == siteKey } ?: return null
            return when {
                site.isNode -> if (parameters["do"] == "node") requireNode().proxy(site, parameters) else null
                site.isQuickJs -> if (parameters["do"] == "js") quickJs.proxy(site, parameters) else null
                site.isPython -> if (parameters["do"] == "py") python.proxy(site, parameters) else null
                siteScoped -> runtime.proxySite(site, parameters)
                else -> runtime.proxy(site, parameters)
            }
        }

        private fun requireNode(): DesktopNodeRuntime =
            checkNotNull(node) { "该站点需要先导入 Node.js 的 index.js.md5 订阅" }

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
            try {
                quickJs.close()
            } finally {
                try {
                    python.close()
                } finally {
                    try {
                        node?.close()
                    } finally {
                        runtime.close()
                    }
                }
            }
        }
    }

    private val retire = Executors.newSingleThreadExecutor { Thread(it, "oxtv-cleanup").apply { isDaemon = true } }
    @Volatile private var current = Session(root.resolve("direct"), null, "direct")
    private val posters = DesktopPosters(root.resolve("image-cache"))
    private val subscriptionFile = root.resolve("subscriptions.json")
    private val subscriptionLock = Mutex()
    private val subscriptionJson = Gson()
    val playbackHistory = DesktopPlaybackHistory(root)
    val imageCacheState = posters.cacheState

    suspend fun refreshImageCacheSize() = posters.refreshCacheSize()

    suspend fun clearImageCache() = posters.clearCache()

    suspend fun poster(url: String): ImageBitmap? {
        val session = current
        return posters.load(url, session.network, session.subscription?.baseUrl, session.posterScope)
    }

    suspend fun import(source: ImportInput): SearchSession = subscriptionLock.withLock {
        runInterruptible(Dispatchers.IO) { loadSubscription(source) }
    }

    private fun loadSubscription(source: ImportInput): SearchSession {
        val saved = savedSubscriptions()
        val entries = saved.entries.associateByTo(linkedMapOf(), SavedSubscription::id)
        val visited = mutableSetOf<String>()
        val expanded = mutableSetOf<String>()
        try {
            var pending = source
            while (true) {
                val entry = pending.savedEntry()
                pending = entry.input
                val inputAddress = entry.value.takeIf { entry.kind != SavedSubscription.Kind.Text }
                require(visited.size < 16 && visited.add(entry.id)) { "订阅仓库存在循环或嵌套过深" }
                val node = inputAddress?.takeIf(NodeConfig::isSource)?.let {
                    DesktopNodeRuntime.prepare(root.resolve(hash(it)).resolve("nodejs"), it, current.network)
                }
                var adopted = false
                try {
                    val (text, base) = if (node == null) readSubscription(pending) else node.loadConfig() to inputAddress
                    require(text.encodeToByteArray().size <= ConfigLimit) { "订阅配置超过 4 MiB" }
                    val links = SubscriptionParser.depot(text, base)
                    if (links != null) {
                        expanded += entry.id
                        entries.remove(entry.id)
                        val children = links.map { link ->
                            val child = if (link.address.startsWith("file:", ignoreCase = true)) ImportInput.File(link.address)
                                else ImportInput.Url(link.address)
                            child.savedEntry(link.name).also { item ->
                                val previous = entries[item.id]
                                entries[item.id] = previous?.copy(name = item.name) ?: item
                            }
                        }
                        pending = children.first().input
                        continue
                    }
                    val subscription = SubscriptionParser.parse(text, base)
                    val display = if (pending is ImportInput.Text) entry.copy(name = subscription.sites.first().name) else entry
                    entries.putIfAbsent(entry.id, display)
                    val nextLibrary = SubscriptionLibrary(entries.values.toList(), entry.id)
                    val session = activate(pending, text, base, subscription, nextLibrary, node)
                    adopted = true
                    return session
                } finally {
                    if (!adopted) node?.close()
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException ||
                Thread.currentThread().isInterrupted || expanded.isEmpty()
            ) throw failure
            // Keep the other depot choices available when its first subscription cannot load.
            val choices = (saved.entries + entries.values.filterNot { it.id in expanded })
                .associateBy(SavedSubscription::id).values.toList()
            val recovered = saved.copy(entries = choices)
            if (recovered == saved) throw failure
            writeSubscriptions(recovered)
            throw SubscriptionLoadFailure(recovered, failure)
        }
    }

    private fun ImportInput.savedEntry(name: String? = null): SavedSubscription {
        val kind: SavedSubscription.Kind
        val value: String
        val fallback: String
        when (this) {
            is ImportInput.Url -> {
                kind = SavedSubscription.Kind.Url
                value = url
                fallback = url.toHttpUrlOrNull()?.let { it.host + it.encodedPath } ?: url
            }
            is ImportInput.File -> {
                kind = SavedSubscription.Kind.File
                value = File(URI(uri)).toPath().normalize().toFile().toURI().toASCIIString()
                fallback = File(URI(value)).name
            }
            is ImportInput.Text -> {
                kind = SavedSubscription.Kind.Text
                value = text
                fallback = "粘贴的 JSON"
            }
        }
        return SavedSubscription(hash("${kind.name}\u0000$value"), name ?: fallback, kind, value)
    }

    private fun readSubscription(source: ImportInput): Pair<String, String?> =
        when (source) {
            is ImportInput.Text -> source.text to null
            is ImportInput.Url -> current.network.execute(Request.Builder().url(source.url).build()).use {
                check(it.isSuccessful) { "订阅请求失败（HTTP ${it.code}）" }
                (checkNotNull(it.body).byteStream().readLimited(ConfigLimit).decodeToString()) to it.request.url.toString()
            }
            is ImportInput.File -> File(URI(source.uri)).inputStream().use {
                it.readLimited(ConfigLimit).decodeToString() to source.uri
            }
        }

    private fun activate(
        source: ImportInput, text: String, base: String?, subscription: Subscription,
        library: SubscriptionLibrary, node: DesktopNodeRuntime?,
    ): SearchSession {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("订阅加载已取消")
        node?.acceptConfig()
        val runtimeKey = hash(base ?: text)
        val next = Session(root.resolve(runtimeKey), subscription, hash("${base.orEmpty()}\u0000$text"), node)
        val configUrls = try {
            val urls = subscription.sites.filter { it.isWexConfig() }
                .associate { it.key to next.relay.spiderConfigUrl(it.key) }
            writeSubscriptions(library)
            urls
        } catch (error: Throwable) {
            next.close()
            throw error
        }
        val old = current
        current = next
        retire.execute(old::close)
        val historyScope = (source as? ImportInput.Url)?.url?.let(::hash) ?: runtimeKey
        return SearchSession(subscription, next.client, configUrls, historyScope, library)
    }

    suspend fun prepareMedia(playback: Playback): DesktopMedia {
        if (playback.localFile) return withContext(Dispatchers.IO) {
            val file = File(URI(playback.request.url))
            require(file.isFile && file.canRead()) { "无法读取媒体文件" }
            val neighbors = file.absoluteFile.parentFile?.listFiles().orEmpty()
                .filter { it.isFile && it.canRead() }.associateBy(File::getName)
            val subtitles = matchingSubtitleNames(file.name, neighbors.keys).map { name ->
                Subtitle(neighbors.getValue(name).absolutePath, name.substringBeforeLast('.'))
            }
            DesktopMedia(file.absolutePath, subtitles)
        }
        val session = current
        val site = playback.site
        val proxyAction = when {
            site?.isNode == true -> "node"
            site?.isQuickJs == true -> "js"
            site?.isPython == true -> "py"
            else -> null
        }
        fun proxyUrl(value: String): String {
            if (site == null || !value.startsWith("proxy://")) return value
            val query = value.removePrefix("proxy://").removePrefix("?")
            if (proxyAction == null) {
                return if (site.protocol == SiteProtocol.CATVOD) session.relay.catVodProxyUrl(site.key, query) else value
            }
            return session.relay.legacyProxyUrl(site.key).toHttpUrl().newBuilder().encodedQuery(query)
                .setQueryParameter("do", proxyAction).build().toString()
        }
        val original = playback.request.copy(url = proxyUrl(playback.request.url),
            clickScript = site?.clickScript.orEmpty().ifBlank { playback.request.clickScript })
        val originalUrl = requireNotNull(original.url.toHttpUrlOrNull()) { "播放地址需要 HTTP(S) URL" }
        val resolver = PlaybackResolver(sniff = { web ->
            try {
                browser?.sniffPlayback(web) { url -> session.network.cookie(site.takeIf { web.useSite }, url) }
            } catch (failure: LinkageError) {
                throw IllegalStateException("当前 Desktop 运行时无法加载网页解析器", failure)
            }
        }) { url, headers, useSite ->
            runInterruptible(Dispatchers.IO) {
                val request = Request.Builder().url(url).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
                session.network.execute(request, playback.site.takeIf { useSite }).use {
                    check(it.isSuccessful) { "解析服务返回 HTTP ${it.code} " }
                    val contentType = it.header("Content-Type").orEmpty()
                    val effectiveUrl = it.request.url.toString()
                    val text = if (isMediaResponse(effectiveUrl, contentType)) "" else it.peekBody(2 * 1024 * 1024).string()
                    WebDocument(effectiveUrl, contentType, text)
                }
            }
        }
        val request = resolver.resolve(original, session.subscription?.parsers.orEmpty())
        val target = checkNotNull(request.url.toHttpUrlOrNull()) { "解析结果需要 HTTP(S) URL" }
        val getFromSite = site?.takeIf { originalUrl.sameOrigin(target) }
        val subtitles = request.subtitles.mapNotNull { subtitle ->
            val url = originalUrl.resolve(proxyUrl(subtitle.url)) ?: return@mapNotNull null
            val sameOrigin = originalUrl.sameOrigin(url)
            val headers = when {
                target.sameOrigin(url) -> request.headers
                sameOrigin -> original.headers
                else -> emptyMap()
            }
            val name = subtitle.name.ifBlank { url.pathSegments.lastOrNull().orEmpty().ifBlank { "外挂字幕" } }
            val address = session.relay.open(original.copy(url = url.toString(), headers = headers, format = ""),
                site.takeIf { sameOrigin })
            subtitle.copy(url = address, name = name)
        }.distinctBy(Subtitle::url)
        return DesktopMedia(session.relay.open(request, getFromSite), subtitles)
    }

    fun savedSubscriptions(): SubscriptionLibrary {
        if (subscriptionFile.isFile) {
            return subscriptionFile.bufferedReader().use { subscriptionJson.fromJson(it, SubscriptionLibrary::class.java) }
        }
        val legacy = preferences.get(SubscriptionUrlKey, null)?.let { ImportInput.Url(it).savedEntry() }
            ?: return SubscriptionLibrary()
        return SubscriptionLibrary(listOf(legacy), legacy.id)
    }

    suspend fun saveSubscriptions(library: SubscriptionLibrary) = subscriptionLock.withLock {
        runInterruptible(Dispatchers.IO) { writeSubscriptions(library) }
    }

    private fun writeSubscriptions(library: SubscriptionLibrary) {
        val directory = Files.createDirectories(subscriptionFile.parentFile.toPath())
        val temporary = Files.createTempFile(directory, "subscriptions-", ".json")
        try {
            Files.newBufferedWriter(temporary).use { subscriptionJson.toJson(library, it) }
            val target = subscriptionFile.toPath()
            try {
                Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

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

    fun subtitleAppearance(): SubtitleAppearance = preferences.node("subtitleAppearance").readSubtitleAppearance()

    fun advancedPlaybackSettings(): AdvancedPlaybackSettings =
        preferences.node("advancedPlayback").readAdvancedPlaybackSettings()

    fun saveAdvancedPlaybackSettings(settings: AdvancedPlaybackSettings) {
        preferences.node("advancedPlayback").writeAdvancedPlaybackSettings(settings)
    }

    fun saveSubtitleAppearance(appearance: SubtitleAppearance, previous: SubtitleAppearance) {
        preferences.node("subtitleAppearance").writeSubtitleAppearance(appearance, previous)
    }

    override fun close() {
        retire.execute(current::close)
        retire.shutdown()
        playbackHistory.close()
        // ponytail: bound the wait for third-party spider teardown. Isolate spiders that routinely stall.
        retire.awaitTermination(3, TimeUnit.SECONDS)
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
