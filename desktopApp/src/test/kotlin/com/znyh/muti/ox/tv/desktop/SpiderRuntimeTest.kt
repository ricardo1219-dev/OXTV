package com.znyh.muti.ox.tv.desktop

import android.app.Application
import com.github.catvod.crawler.Spider
import com.znyh.muti.ox.tv.config.SpiderArchive
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.site.SiteResponse
import com.znyh.muti.ox.tv.spider.SpiderCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import java.awt.Color
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

class SpiderRuntimeTest {
    @Test
    fun opensWexConfigAndPersistsSpiderCallback(): Unit = runBlocking {
        val archive = System.getenv("OXTV_TEST_SPIDER")?.let(::File)
        assumeTrue("真实包集成测试需要 OXTV_TEST_SPIDER 和 OXTV_TEST_SUBSCRIPTION", archive != null)
        val config = File(checkNotNull(System.getenv("OXTV_TEST_SUBSCRIPTION")))
        val subscription = SubscriptionParser.parse(config.readText(), "https://9280.kstore.vip/newwex.json")
        val site = subscription.sites.single { it.api == "csp_PanConfigGuard" }.let {
            it.copy(jar = SpiderArchive(checkNotNull(archive).toURI().toString(), it.jar?.checksum))
        }
        val root = Files.createTempDirectory("wex-web-config-test").toFile()
        try {
            val network = DesktopNetwork(subscription)
            MediaRelay(network).use { relay ->
                DesktopSpiderRuntime(root, network, relay.proxyEndpoint, relay::legacyProxyUrl).use { runtime ->
                    relay.proxy = { key, params -> if (key == site.key) runtime.proxy(site, params) else null }
                    val page = relay.spiderConfigUrl(site.key).toHttpUrl()
                    val client = okhttp3.OkHttpClient()
                    fun get(query: String) = client.newCall(
                        Request.Builder().url(checkNotNull(page.resolve(query))).build(),
                    ).execute()
                    get("").use {
                        assertEquals(200, it.code)
                        assertTrue(it.header("Content-Type").orEmpty().startsWith("text/html"))
                        val html = it.body.string()
                        assertTrue(html.contains("<title>配置中心</title>"))
                        assertTrue(html.contains("'夸克注册':20,'夸克网盘':10"), "夸克页应优先显示网盘登录卡片")
                    }
                    get("?do=pan&action=setThreadProxyMode&value=java").use {
                        assertEquals(200, it.code)
                        assertEquals("java", Json.parseToJsonElement(it.body.string()).jsonObject["threadProxyMode"]?.jsonPrimitive?.content)
                    }
                    get("?do=pan&action=status").use {
                        assertEquals(200, it.code)
                        val status = Json.parseToJsonElement(it.body.string()).jsonObject
                        assertEquals("java", status["threadProxyMode"]?.jsonPrimitive?.content)
                        assertEquals(page.toString(), status["configShortUrl"]?.jsonPrimitive?.content)
                        assertEquals("", status["backupUploadUrl"]?.jsonPrimitive?.content)
                    }
                    get("?do=pan&action=credentials").use {
                        assertEquals(200, it.code)
                        assertTrue(Json.parseToJsonElement(it.body.string()).jsonObject.containsKey("quarkCookie"))
                    }
                    get("?do=pan&action=qr&text=https%3A%2F%2Fexample.org").use {
                        assertEquals(200, it.code)
                        assertEquals("image/png", it.header("Content-Type"))
                        assertEquals(320, ImageIO.read(it.body.byteStream()).width)
                    }
                    val prefs = root.resolve("application/${sha256(checkNotNull(archive).readBytes())}/shared_prefs/NewWexFnw_preferences.xml")
                    val reopened = root.resolve("reopened")
                    prefs.copyTo(reopened.resolve("shared_prefs/${prefs.name}"))
                    assertEquals("java", Application(reopened).getSharedPreferences("NewWexFnw_preferences", 0)
                        .getString("pan.thread_proxy_mode", ""))
                    if (System.getenv("OXTV_TEST_EMBEDDED_BROWSER") == "1") verifyEmbeddedConfig(page.toString())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun verifyEmbeddedConfig(url: String) {
        val text = CompletableFuture<String>()
        val painted = CompletableFuture<Unit>()
        DesktopBrowser().use { runtime ->
            val window = JFrame("OXTV 内置浏览器测试")
            val client = runtime.createClient()
            try {
                SwingUtilities.invokeAndWait {
                    val surface = ConfigBrowserSurface(Color.BLACK, onStartError = {
                        painted.completeExceptionally(IllegalStateException(it))
                    }) { painted.complete(Unit) }
                    client.addLoadHandler(object : CefLoadHandlerAdapter() {
                        override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, status: Int) {
                            if (frame.isMain && frame.url == url && status == 200) {
                                browser.getText { text.complete(it) }
                                SwingUtilities.invokeLater(surface::showLoadedPage)
                            }
                        }
                    })
                    surface.bind(client.createBrowser(url, surface.rendering, true))
                    window.add(surface)
                    window.setSize(880, 600)
                    window.isVisible = true
                }
                assertTrue(text.get(20, TimeUnit.SECONDS).contains("网盘登录、播放选项和多线程状态"))
                painted.get(20, TimeUnit.SECONDS)
            } finally {
                SwingUtilities.invokeAndWait {
                    client.dispose()
                    window.dispose()
                }
            }
        }
    }

    @Test
    fun waitsForCompleteWexSiteConfig(): Unit = runBlocking {
        val file = Files.createTempFile("wex-site-config", ".json").toFile()
        try {
            file.writeText("{")
            val read = async(Dispatchers.IO) { DesktopNativeBridge.readWexSiteConfig(file).decodeToString() }
            assertNull(withTimeoutOrNull(150) { read.await() })
            val ready = """{"site":["https://example.org"]}"""
            file.writeText(ready)
            assertEquals(ready, withTimeout(2_000) { read.await() })
        } finally {
            file.delete()
        }
    }

    @Test
    fun initializesAndroidNativeSpiderInAppJvm(): Unit = runBlocking {
        val archive = System.getenv("OXTV_TEST_SPIDER")?.let(::File)
        assumeTrue("真实包集成测试需要 OXTV_TEST_SPIDER 和 OXTV_TEST_SUBSCRIPTION", archive != null)
        checkNotNull(archive)
        val config = File(checkNotNull(System.getenv("OXTV_TEST_SUBSCRIPTION")))
        val subscription = SubscriptionParser.parse(config.readText(), "https://9280.kstore.vip/newwex.json")
        val original = subscription.sites.single { it.key == "花卷" }
        val site = original.copy(jar = SpiderArchive(archive.toURI().toString(), original.jar?.checksum))
        val root = Files.createTempDirectory("android spider test").toFile()
        try {
            val appRoot = root.resolve("application/${sha256(archive.readBytes())}")
            val resources = System.getenv("OXTV_TEST_GO_RESOURCES")?.let(::File)
            if (resources != null) {
                val cache = appRoot.resolve("files/AiWex").apply { mkdirs() }
                for (name in listOf("libwexproxy.so", "libdecjni.so")) {
                    resources.resolve(name).copyTo(cache.resolve(name))
                }
            }
            val network = DesktopNetwork(subscription)
            MediaRelay(network).use { relay ->
                DesktopSpiderRuntime(root, network, relay.proxyEndpoint, relay::legacyProxyUrl).use {
                    val (cold, duration) = measureTimedValue { it.call(site, SpiderCall.Search("动画", false, 1)) }
                    println("Android JNI cold search: ${duration.inWholeMilliseconds} ms, ${SiteResponse.catalog(cold).items.size} items")
                    val (warm, repeat) = measureTimedValue { it.call(site, SpiderCall.Search("动画", false, 1)) }
                    println("Android JNI warm search: ${repeat.inWholeMilliseconds} ms, ${SiteResponse.catalog(warm).items.size} items")
                    if (resources != null) {
                        val prefs = Application(appRoot, archive)
                            .getSharedPreferences("NewWexFnw_preferences", 0)
                        withTimeout(5_000) {
                            while (prefs.getInt("WexGoSoPort", 0) <= 0) delay(50)
                        }
                        val port = prefs.getInt("WexGoSoPort", 0)
                        network.execute(Request.Builder().url("http://127.0.0.1:$port/health").build()).use { response ->
                            assertEquals(200, response.code)
                            assertTrue(response.body.string().contains("\"state\":\"ok\""))
                        }
                    }
                }
            }
            assertTrue(root.walkTopDown().any { it.extension == "jar" && it.parentFile.name == "runtime-dex" },
                "原生初始化应生成运行时 DEX 的转换产物")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun loadsJarAndReusesInitializedSite(): Unit = runBlocking {
        val directory = Files.createTempDirectory("spider-test").toFile()
        try {
            val source = directory.resolve("Fixture.java")
            source.writeText("""
                package com.github.catvod.spider;
                import android.content.Context;
                import com.github.catvod.crawler.Spider;
                public class Fixture extends Spider {
                    int calls;
                    String extension;
                    public void init(Context context, String extension) {
                        this.extension = extension;
                        if (!context.getFilesDir().isDirectory()) throw new IllegalStateException();
                    }
                    public String searchContent(String key, boolean quick) {
                        return siteKey + ":" + extension + ":" + key + ":" + quick + ":" + (++calls);
                    }
                    public String searchContent(String key, boolean quick, String page) {
                        return searchContent(key, quick) + ":" + page;
                    }
                }
            """.trimIndent())
            val classpath = Spider::class.java.protectionDomain.codeSource.location.toURI().path
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "8", "-classpath", classpath, "-d", directory.path, source.path))
            val jar = directory.resolve("fixture.jar")
            val entry = "com/github/catvod/spider/Fixture.class"
            JarOutputStream(jar.outputStream()).use {
                it.putNextEntry(JarEntry(entry))
                directory.resolve(entry).inputStream().use { source -> source.copyTo(it) }
                it.closeEntry()
            }
            val inputs = mutableListOf(jar)
            System.getenv("OXTV_TEST_D8")?.let { d8 ->
                val dexOutput = directory.resolve("dex").apply { mkdirs() }
                ProcessBuilder(d8, "--min-api", "26", "--output", dexOutput.path, jar.path)
                    .redirectErrorStream(true).start().run {
                        val output = inputStream.bufferedReader().use { it.readText() }
                        assertEquals(0, waitFor(), output)
                    }
                inputs += dexOutput.resolve("classes.dex")
            }
            for (archive in inputs) {
                val hash = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(archive.readBytes()))
                val subscription = SubscriptionParser.parse("""
                    {"spider":"${archive.toURI()};md5;$hash","sites":[{"type":3,"key":"test","api":"csp_Fixture","ext":"auth"}]}
                """, directory.resolve("config.json").toURI().toString())
                val site = subscription.sites.single()
                val root = directory.resolve("runtime")
                DesktopSpiderRuntime(root, DesktopNetwork(subscription)).use {
                    assertEquals("test:auth:hello:false:1", it.call(site, SpiderCall.Search("hello", false, 1)))
                    assertEquals("test:auth:hello:true:2:2", it.call(site, SpiderCall.Search("hello", true, 2)))
                    val damaged = site.copy(jar = site.jar?.copy(checksum = "0".repeat(32)))
                    assertFailsWith<IllegalArgumentException> { it.call(damaged, SpiderCall.Search("hello", false, 1)) }
                }
                if (archive.extension == "dex") {
                    val artifact = root.resolve("archives").listFiles().orEmpty().single { it.name.endsWith(".converted.jar") }
                    val before = artifact.lastModified()
                    DesktopSpiderRuntime(root, DesktopNetwork(subscription)).use {
                        assertEquals("test:auth:hello:false:1", it.call(site, SpiderCall.Search("hello", false, 1)))
                    }
                    assertEquals(before, artifact.lastModified())
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
