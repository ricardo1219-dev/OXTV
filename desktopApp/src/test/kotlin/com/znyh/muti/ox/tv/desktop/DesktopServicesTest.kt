package com.znyh.muti.ox.tv.desktop

import com.sun.net.httpserver.HttpServer
import com.znyh.muti.ox.tv.playback.PlaybackHistoryEntry
import com.znyh.muti.ox.tv.playback.PlaybackHistoryKey
import com.znyh.muti.ox.tv.playback.PlaybackProgress
import com.znyh.muti.ox.tv.playback.PlaybackTracks
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.Playback
import com.znyh.muti.ox.tv.search.SearchSettings
import com.znyh.muti.ox.tv.search.SubscriptionLoadFailure
import com.znyh.muti.ox.tv.site.CmsXml
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xml.sax.SAXParseException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class DesktopServicesTest {
    @Test
    fun importsImageWrappedSubscriptionWithComments() = runBlocking {
        val root = Files.createTempDirectory("oxtv-wrapped-subscription").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        val config = """
            {
              // Compatibility with published subscription files
              "sites": [{"key":"local","name":"样本","type":1,"api":"./api?data=//keep"}]
            }
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(config.encodeToByteArray())
        val imagePrefix = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x7b, 0xff.toByte(), 0xd9.toByte())
        val body = imagePrefix + ("1234aBCD**\r\n" + encoded.chunked(64).joinToString("\r\n")).encodeToByteArray()
        upstream.createContext("/tv") { exchange ->
            exchange.use {
                it.responseHeaders.set("Content-Type", "image/x-ms-bmp")
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        upstream.start()
        try {
            val source = ImportInput.Url("$base/tv")
            DesktopServices(root, settings).use { services ->
                val imported = services.import(source).subscription
                assertEquals("$base/tv", imported.baseUrl)
                assertEquals("$base/api?data=//keep", imported.sites.single().api)
                assertEquals(source, services.savedSubscriptions().active?.input)
            }
        } finally {
            upstream.stop(0)
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun restoresPastedAndLocalSubscriptionsAndReloadsTheOriginalFile() = runBlocking {
        val root = Files.createTempDirectory("oxtv-subscriptions").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val pasted = ImportInput.Text("""{"sites":[{"key":"paste","api":"https://example.test/api"}]}""")
        val file = root.resolve("repo/site config.json").apply {
            parentFile.mkdirs()
            writeText("""{"sites":[{"key":"local","type":3,"api":"./scripts/lookup.js?key=a%2Bb"}]}""")
        }
        val local = ImportInput.File(file.toURI().toASCIIString())
        try {
            DesktopServices(root, settings).use { it.import(pasted) }
            DesktopServices(root, settings).use { services ->
                assertEquals(pasted, services.savedSubscriptions().active?.input)
                services.import(local)
            }
            file.writeText("""{"sites":[{"key":"changed","type":3,"api":"../modules/lookup.js?key=a%2Bb"}]}""")
            DesktopServices(root, settings).use { services ->
                val saved = services.savedSubscriptions()
                assertEquals(local, saved.active?.input)
                assertEquals(setOf(pasted, local), saved.entries.map { it.input }.toSet())
                val site = services.import(checkNotNull(saved.active).input).subscription.sites.single()
                assertEquals("changed", site.key)
                assertEquals(root.resolve("modules/lookup.js").toURI().toASCIIString().replace("file:/", "file:///") +
                    "?key=a%2Bb", site.api)
                file.delete()
                assertFailsWith<java.io.FileNotFoundException> { services.import(local) }
                assertEquals(local, services.savedSubscriptions().active?.input)
            }
        } finally {
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun opensFirstDepotEntryAndRemembersTheSelectedSubscription() = runBlocking {
        val root = Files.createTempDirectory("oxtv-depot").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        fun file(name: String, contents: String) = root.resolve(name).apply { writeText(contents) }
        file("a.json", """{"sites":[{"key":"same","name":"A","api":"https://a.example.test/api"}]}""")
        file("b.json", """{"sites":[{"key":"same","name":"B","api":"https://b.example.test/api"}]}""")
        val depot = file("depot.json", """{"urls":[{"name":"订阅 A","url":"./a.json"},
            {"name":"订阅 B","url":"./b.json"},{"url":"./a.json"},{"url":""}]}""")
        try {
            DesktopServices(root, settings).use { services ->
                val session = services.import(ImportInput.File(depot.toURI().toASCIIString()))
                assertEquals("A", session.subscription.sites.single().name)
                val saved = services.savedSubscriptions()
                assertEquals(listOf("订阅 A", "订阅 B"), saved.entries.map { it.name })
                assertEquals(saved.entries.first(), saved.active)
                assertEquals("B", services.import(saved.entries.last().input).subscription.sites.single().name)
                val loop = file("loop.json", """{"urls":[{"url":"./loop.json"}]}""")
                assertFailsWith<IllegalArgumentException> {
                    services.import(ImportInput.File(loop.toURI().toASCIIString()))
                }
            }
            DesktopServices(root, settings).use { services ->
                assertEquals("订阅 B", services.savedSubscriptions().active?.name)
            }
        } finally {
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun keepsOtherDepotChoicesWhenTheFirstAddressFailsAndResolvesRedirectedPaths() = runBlocking {
        val root = Files.createTempDirectory("oxtv-remote-depot").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        val legacySource = ImportInput.Url("$base/repo/config.json")
        settings.put("subscriptionUrl", legacySource.url)
        upstream.createContext("/redirect") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "/repo/index.json?catalog=live")
                it.sendResponseHeaders(302, -1)
            }
        }
        upstream.createContext("/repo/index.json") { exchange ->
            exchange.use {
                val json = """{"urls":[{"url":"./missing.json"},{"name":"可用订阅","url":"./config.json?token=a%2Bb"},
                    {"name":"本地路径","url":"file:///tmp/ox-test.json"}]}""".encodeToByteArray()
                it.sendResponseHeaders(200, json.size.toLong())
                it.responseBody.write(json)
            }
        }
        upstream.createContext("/repo/config.json") { exchange ->
            exchange.use {
                val json = """{"sites":[{"key":"test","api":"../api"}]}""".encodeToByteArray()
                it.sendResponseHeaders(200, json.size.toLong())
                it.responseBody.write(json)
            }
        }
        upstream.start()
        try {
            DesktopServices(root, settings).use { services ->
                assertEquals(legacySource, services.savedSubscriptions().active?.input)
                services.import(legacySource)
                val failure = assertFailsWith<SubscriptionLoadFailure> {
                    services.import(ImportInput.Url("$base/redirect"))
                }
                assertEquals(legacySource, failure.library.active?.input)
                assertEquals(3, failure.library.entries.size)
                val discovered = failure.library.entries.single { it.name == "可用订阅" }
                assertEquals(ImportInput.Url("$base/repo/config.json?token=a%2Bb"), discovered.input)
                assertEquals("$base/api", services.import(discovered.input).subscription.sites.single().api)
            }
        } finally {
            upstream.stop(0)
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun loadsQuickJsModulesAndStreamsThroughTheSpiderProxy(): Unit = runBlocking {
        val root = Files.createTempDirectory("oxtv-quickjs-test").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${upstream.address.port}"
        upstream.createContext("/subscription.json") { exchange ->
            exchange.use {
                val text = """{"sites":[{"key":"js","type":3,"api":"./scripts/spider.js?sig=a%2Bb","ext":"$base",
                    "header":{"X-Spider":"quickjs"}}]}"""
                val bytes = text.encodeToByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        upstream.createContext("/scripts/") { exchange ->
            exchange.use {
                val name = it.requestURI.path.substringAfterLast('/')
                val signed = name != "spider.js" || it.requestURI.rawQuery == "sig=a%2Bb"
                if (!signed || it.requestHeaders.getFirst("X-Spider") != "quickjs" ||
                    name !in setOf("spider.js", "helper.mjs", "dynamic.mjs")
                ) return@use it.sendResponseHeaders(403, -1)
                val bytes = root.resolve(name).readBytes()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        upstream.createContext("/search") { exchange ->
            exchange.use {
                val request = (base + it.requestURI).toHttpUrl()
                val authorized = it.requestHeaders.getFirst("X-Spider") == "quickjs" &&
                    request.queryParameter("wd") == "仙逆"
                val data = """{"name":"视频"}""".encodeToByteArray()
                it.sendResponseHeaders(if (authorized) 200 else 403, data.size.toLong())
                it.responseBody.write(data)
            }
        }
        upstream.createContext("/media") { exchange ->
            exchange.use {
                val range = it.requestHeaders.getFirst("Range")
                val authorized = it.requestHeaders.getFirst("X-Spider") == "quickjs" && range == "bytes=1-2"
                it.responseHeaders.set("Content-Type", "video/mp4")
                it.responseHeaders.set("Content-Range", "bytes 1-2/4")
                it.sendResponseHeaders(if (authorized) 206 else 403, 2)
                it.responseBody.write(byteArrayOf(0xff.toByte(), 0x01))
            }
        }
        upstream.start()
        try {
            root.resolve("spider.js").writeText("""
                import {Spider, htmlQuery} from 'catvod';
                import {title} from './helper.mjs';

                export default class extends Spider {
                    init(ext) { this.endpoint = ext; this.local.set('title', title); }
                    homeContent() { return {class: [{id:'fixture', name: title}]}; }
                    homeVideoContent() { return {list:[{vod_id:'7', vod_name:title}]}; }
                    async searchContent(key, quick, page) {
                        if (key === 'slow') while (true) {}
                        const {suffix} = await import('./dynamic.mjs');
                        const data = await this.net.json(this.endpoint + '/search', {params:{wd:key}});
                        const html = htmlQuery('<b>影片</b>', {queries:{a:{selector:'b',fields:{text:{}}}}});
                        return {list:[{vod_id:'7',vod_name:this.local.get('title') +
                            suffix + data.name + html.a[0].text + page + quick}]};
                    }
                    detailContent(ids) { return {list:[{vod_id:ids[0],vod_name:title,
                        vod_play_from:'line',vod_play_url:'正片${'$'}opaque'}]}; }
                    playerContent(flag, id) {
                        return {url:this.proxyUrl({id}), subs:[{url:this.proxyUrl({id:'subtitle'}), name:'试读', lang:'zh'}]};
                    }
                    async proxy(params) {
                        if (params.id === 'subtitle') return [200, 'text/vtt', 'WEBVTT\n\n00:00.000 --> 00:02.000\n试读\n'];
                        if (params.id !== 'opaque') return [404, 'text/plain', ''];
                        const {code, contentType, stream, headers} = await this.net.stream(
                            this.endpoint + '/media', {headers: {Range:params.range}});
                        return [code, contentType, stream, headers];
                    }
                }
            """.trimIndent())
            root.resolve("helper.mjs").writeText("export const title = 'QuickJS';")
            root.resolve("dynamic.mjs").writeText("export const suffix = '已加载';")
            val config = root.resolve("subscription.json")
            config.writeText("""{"sites":[{"key":"js","type":3,"api":"./spider.js","ext":"$base",
                "header":{"X-Spider":"quickjs"}}]}""")
            DesktopServices(root.resolve("cache"), settings).use { services ->
                val session = services.import(ImportInput.File(config.toURI().toASCIIString()))
                val site = session.subscription.sites.single()
                assertEquals("QuickJS", session.client.home(site).items.single().name)
                assertEquals("QuickJS已加载视频影片2true", session.client.search(site, "仙逆", true, 2).items.single().name)
                val line = session.client.detail(site, "7").lines.single()
                val media = session.client.playback(site, line.flag, line.episodes.single().id, emptyList())
                val source = services.prepareMedia(Playback(media, site))
                OkHttpClient().newCall(Request.Builder().url(source.url).header("Range", "bytes=1-2").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals(listOf(0xff.toByte(), 0x01.toByte()), it.body.bytes().toList())
                }
                val subtitle = source.subtitles.single()
                assertEquals("试读", subtitle.name)
                OkHttpClient().newCall(Request.Builder().url(subtitle.url).build()).execute().use {
                    assertEquals(200, it.code)
                    assertEquals("text/vtt", it.header("Content-Type"))
                    assertEquals("WEBVTT\n\n00:00.000 --> 00:02.000\n试读\n", it.body.string())
                }
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { session.client.search(site, "slow", false, 1) }
                }
                assertEquals("QuickJS", session.client.home(site).items.single().name)

                val remote = services.import(ImportInput.Url("$base/subscription.json"))
                val remoteSite = remote.subscription.sites.single()
                assertEquals("$base/scripts/spider.js?sig=a%2Bb", remoteSite.api)
                assertEquals("QuickJS已加载视频影片3false", remote.client.search(remoteSite, "仙逆", false, 3).items.single().name)
            }
        } finally {
            upstream.stop(0)
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun loadsPythonSubscriptionAndPlaysThroughItsSiteProxy(): Unit = runBlocking {
        val root = Files.createTempDirectory("oxtv-python-test").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        try {
            val source = root.resolve("spider.py")
            source.writeText("""
                from base.spider import Spider as Base
                from time import sleep

                class Spider(Base):
                    def getDependence(self):
                        return ["helper"]

                    def init(self, extend):
                        print("fixture stdout")
                        self.label = self.loadModule("helper").LABEL + extend
                        self.count = 0

                    def searchContent(self, key, quick, pg="1"):
                        if key == "slow":
                            sleep(30)
                        self.count += 1
                        return {"list": [{"vod_id": "id", "vod_name": f"{self.label}:{key}:{pg}:{self.count}"}]}

                    def detailContent(self, ids):
                        return {"list": [{"vod_id": ids[0], "vod_name": self.label,
                            "vod_play_from": "line", "vod_play_url": "正片${'$'}opaque"}]}

                    def playerContent(self, flag, id, flags):
                        return {"url": self.proxyUrl({"id": id})}

                    def proxy(self, params):
                        return [206, "video/mp4", b"12", {"Content-Range": "bytes 1-2/4"}] if params["range"] == "bytes=1-2" and params["id"] == "opaque" else [400, "text/plain", ""]
            """.trimIndent())
            root.resolve("helper.py").writeText("LABEL = 'Python'")
            val subscription = root.resolve("subscription.json")
            subscription.writeText("""{"sites":[{"key":"py","type":3,"api":"./spider.py","ext":"!","name":"Python"}]}""")
            DesktopServices(root.resolve("cache"), settings).use { services ->
                val session = services.import(ImportInput.File(subscription.toURI().toASCIIString()))
                val site = session.subscription.sites.single()
                assertEquals("Python!:影片:1:1", session.client.search(site, "影片", false, 1).items.single().name)
                assertEquals("Python!:影片:2:2", session.client.search(site, "影片", false, 2).items.single().name)
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(600) { session.client.search(site, "slow", false, 1) }
                }
                assertEquals("Python!:影片:1:1", session.client.search(site, "影片", false, 1).items.single().name)
                val title = session.client.detail(site, "id")
                val line = title.lines.single()
                val media = session.client.playback(site, line.flag, line.episodes.single().id, emptyList())
                val url = services.prepareMedia(Playback(media, site)).url
                OkHttpClient().newCall(Request.Builder().url(url).header("Range", "bytes=1-2").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 1-2/4", it.header("Content-Range"))
                    assertEquals("12", it.body.string())
                }
            }
        } finally {
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun loadsSearchesAndResolvesCmsXmlEpisodes(): Unit = runBlocking {
        val root = Files.createTempDirectory("oxtv-cms-xml-test").toFile()
        val settings = Preferences.userRoot().node("/oxtv-test/${UUID.randomUUID()}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val config = """{"sites":[{"type":0,"api":"$base/api/vod?token=fixture","key":"xml",
            "header":{"Referer":"https://media.example/"}}]}"""
        server.createContext("/api/vod") { exchange ->
            exchange.use {
                val url = (base + it.requestURI).toHttpUrl()
                if (url.queryParameter("token") != "fixture" ||
                    it.requestHeaders.getFirst("Referer") != "https://media.example/" ||
                    (url.queryParameter("ids") != null && url.queryParameter("ac") != "videolist")
                ) {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                val response = when {
                    url.queryParameter("ids") == "7" -> """<rss><list><video><id>7</id><name>仙逆</name>
                        <pic>covers/7.jpg</pic><dl><dd flag="直连"><![CDATA[正片${'$'}../media/7.mp4?sig=a&b=2]]></dd></dl>
                        </video></list></rss>"""
                    url.queryParameter("wd") == "仙逆" && url.queryParameter("pg") == "2" &&
                        url.queryParameter("quick") == "false" && url.queryParameter("extend") == "" ->
                        "<rss><list pagecount=\"3\"><video><id>7</id><name>仙逆</name></video></list></rss>"
                    url.queryParameterNames == setOf("token") ->
                        "<rss><class><ty id=\"2\">剧集</ty></class><list><video><id>7</id><name>仙逆</name></video></list></rss>"
                    else -> "<rss><list/></rss>"
                }.encodeToByteArray()
                it.responseHeaders.set("Content-Type", "text/xml; charset=utf-8")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.start()
        try {
            DesktopServices(root, settings).use { services ->
                val session = services.import(ImportInput.Text(config))
                val site = session.subscription.sites.single()
                val home = session.client.home(site)
                assertEquals("剧集", home.categories.single().name)
                assertEquals("$base/api/covers/7.jpg", home.items.single().posterUrl)
                val search = session.client.search(site, "仙逆", quick = false, page = 2)
                assertEquals(3, search.pages)
                val title = session.client.detail(site, search.items.single().id)
                val line = title.lines.single()
                assertEquals("正片", line.episodes.single().name)
                val media = session.client.playback(site, line.flag, line.episodes.single().id, emptyList())
                assertEquals("$base/media/7.mp4?sig=a&b=2", media.url)
                assertFalse(media.needsParsing)
                assertEquals(site.headers, media.headers)
            }
        } finally {
            server.stop(0)
            settings.removeNode()
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsDocumentTypesInCmsXml() {
        assertFailsWith<SAXParseException> {
            CmsXml.parse("""<!DOCTYPE rss [<!ENTITY replacement "blocked">]><rss>&replacement;</rss>""")
        }
    }

    @Test
    fun loadsAndCachesScaledPosters(): Unit = runBlocking {
        val cache = Files.createTempDirectory("oxtv-posters-test").toFile()
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bytes = ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB), "png", it)
            it.toByteArray()
        }
        server.createContext("/poster.png") { exchange ->
            exchange.use {
                if (it.requestHeaders.getFirst("Referer") != "https://example.org/" ||
                    it.requestHeaders.getFirst("User-Agent") != "OXTV poster test"
                ) {
                    it.sendResponseHeaders(403, -1)
                    return@use
                }
                requests.incrementAndGet()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/config.json"
            val url = """/poster.png@Headers={"Referer":"https://example.org/"}@User-Agent=OXTV%20poster%20test"""
            val loader = DesktopPosters(cache)
            val network = DesktopNetwork()
            val image = checkNotNull(loader.load(url, network, base))
            assertEquals(320, image.width)
            assertEquals(480, image.height)
            assertSame(image, loader.load(url, network, base))
            assertEquals(1, requests.get())
            val embedded = "data:image/png;base64,${Base64.getEncoder().encodeToString(bytes)}"
            assertEquals(image.width, loader.load(embedded, network)?.width)

            val reopened = DesktopPosters(cache)
            reopened.refreshCacheSize()
            assertEquals(bytes.size.toLong(), reopened.cacheState.value.sizeBytes)
            assertEquals(image.width, reopened.load(url, network, base)?.width)
            assertEquals(1, requests.get())

            reopened.clearCache()
            assertEquals(0L, reopened.cacheState.value.sizeBytes)
            assertEquals(0, cache.listFiles()?.size)
            assertEquals(image.width, reopened.load(url, network, base)?.width)
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
            cache.deleteRecursively()
        }
    }

    @Test
    fun reopensPlaybackHistoryAndPersistsClearing() {
        val root = Files.createTempDirectory("oxtv-history-test").toFile()
        val key = PlaybackHistoryKey("subscription", "site", "film", "quark", 0, "第 1 集")
        val progress = PlaybackProgress(45_000, 120_000, PlaybackTracks(audioId = 2, videoId = 1))
        val entry = PlaybackHistoryEntry(key, "电影", "站点", progress, "https://example.org/poster.jpg")
        try {
            DesktopPlaybackHistory(root).use {
                it.save(listOf(entry.copy(progress = progress.copy(positionMillis = 10_000))))
                it.save(listOf(entry))
            }
            DesktopPlaybackHistory(root).use {
                assertEquals(listOf(entry), it.load())
                it.save(emptyList())
            }
            DesktopPlaybackHistory(root).use { assertEquals(emptyList(), it.load()) }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun restoresLastSuccessfullyImportedUrl(): Unit = runBlocking {
        val root = Files.createTempDirectory("oxtv-subscription-test").toFile()
        val userPreferences = Preferences.userRoot()
        val settings = userPreferences.node("/oxtv-test/${UUID.randomUUID()}")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val config = """{"sites":[{"type":3,"key":"test","api":"csp_Test"}]}""".encodeToByteArray()
        server.createContext("/redirect") { exchange ->
            exchange.use {
                it.responseHeaders.set("Location", "/config.json")
                it.sendResponseHeaders(302, -1)
            }
        }
        server.createContext("/config.json") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, config.size.toLong())
                it.responseBody.write(config)
            }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val url = "$base/redirect"
        val searchSettings = SearchSettings(15, 3)
        try {
            DesktopServices(root, settings).use {
                assertEquals(SearchSettings(10, 6), it.searchSettings())
                it.saveSearchSettings(searchSettings)
                assertEquals("$base/config.json", it.import(ImportInput.Url(url)).subscription.baseUrl)
                assertFailsWith<IllegalStateException> { it.import(ImportInput.Url("$base/missing")) }
            }
            settings.sync()
            DesktopServices(root, settings).use {
                assertEquals(searchSettings, it.searchSettings())
                val saved = checkNotNull(it.savedSubscriptions().active)
                assertEquals(ImportInput.Url(url), saved.input)
                val restored = it.import(saved.input)
                assertEquals("test", restored.subscription.sites.single().key)
            }
        } finally {
            server.stop(0)
            settings.removeNode()
            userPreferences.flush()
            root.deleteRecursively()
        }
    }
}
