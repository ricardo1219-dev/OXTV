package com.znyh.muti.ox.tv.desktop

import android.app.Application
import com.github.catvod.net.Net
import com.github.catvod.crawler.Spider
import com.znyh.muti.ox.tv.config.SpiderArchive
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.site.SiteResponse
import com.znyh.muti.ox.tv.spider.SpiderCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
    fun catVodChildSessionKeepsItsOwnCookiesAndClosesWithItsOwner() {
        val site = SubscriptionParser.parse(
            """{"sites":[{"type":3,"key":"test","api":"csp_Test"}]}""",
        ).sites.single()
        val network = DesktopNetwork()
        val target = "https://example.test/"
        Net(network, site).use { parent ->
            assertTrue(parent.setCookie(target, "login=parent"))
            val child = parent.session()
            assertEquals("", child.getCookie(target))
            assertTrue(child.setCookie(target, "login=child"))
            assertEquals("login=parent", parent.getCookie(target))
            assertEquals("login=child", child.getCookie(target))
            parent.close()
            assertFailsWith<IllegalStateException> { child.getCookie(target) }
        }
    }

    @Test
    fun callsStaticCatVodProxyWithoutInitializingTheSite() {
        val directory = Files.createTempDirectory("catvod-proxy-test").toFile()
        try {
            val source = directory.resolve("Proxy.java").apply {
                writeText("""
                    package com.github.catvod.spider;
                    import android.app.ActivityThread;
                    import java.io.ByteArrayInputStream;
                    import java.io.InputStream;
                    import java.nio.charset.StandardCharsets;
                    import java.util.Map;
                    public class Proxy {
                        static String endpoint;
                        public static Object[] proxy(Map<String,String> arguments) {
                            if (ActivityThread.currentApplication() == null) throw new IllegalStateException("missing context");
                            InputStream body = arguments.containsKey("endpoint")
                                ? new ByteArrayInputStream(endpoint.getBytes(StandardCharsets.UTF_8))
                                : Proxy.class.getClassLoader().getResourceAsStream("marker.txt");
                            return new Object[]{ 206, "text/plain", body };
                        }
                    }
                """.trimIndent())
            }
            val init = directory.resolve("Init.java").apply {
                writeText("""
                    package com.github.catvod.spider;
                    import android.content.Context;
                    public class Init {
                        public static void init(Context context) {
                            if (Proxy.endpoint != null) throw new IllegalStateException("init ran twice");
                            Proxy.endpoint = com.github.catvod.Proxy.getUrl(true);
                        }
                    }
                """.trimIndent())
            }
            val classpath = Spider::class.java.protectionDomain.codeSource.location.toURI().path
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "8", "-classpath", classpath, "-d", directory.path, source.path, init.path))
            val jars = listOf("first", "second").map { marker ->
                directory.resolve("$marker.jar").apply {
                    JarOutputStream(outputStream()).use { jar ->
                        for (name in listOf("Proxy", "Init")) {
                            val entry = "com/github/catvod/spider/$name.class"
                            jar.putNextEntry(JarEntry(entry))
                            directory.resolve(entry).inputStream().use { it.copyTo(jar) }
                        }
                        jar.putNextEntry(JarEntry("marker.txt"))
                        jar.write(marker.encodeToByteArray())
                    }
                }
            }
            val network = DesktopNetwork()
            MediaRelay(network).use { relay ->
                DesktopSpiderRuntime(directory.resolve("runtime"), network, relay.proxyEndpoint, relay::legacyProxyUrl,
                    relay::archiveProxyUrl).use { runtime ->
                    relay.archiveProxy = runtime::proxyArchive
                    val endpoints = jars.map { jar ->
                        val site = SubscriptionParser.parse(
                            """{"spider":"${jar.toURI()}","sites":[{"type":3,"key":"proxy","api":"csp_NotInArchive"}]}""",
                            directory.resolve("config.json").toURI().toString(),
                        ).sites.single()
                        val response = runtime.proxy(site, mapOf("do" to "media", "endpoint" to "1"))
                        assertEquals(206, response?.get(0))
                        (response?.get(2) as java.io.InputStream).bufferedReader().use { it.readText() }
                    }
                    assertTrue(endpoints[0] != endpoints[1])
                    for ((endpoint, name) in endpoints.zip(listOf("first", "second")).reversed()) {
                        network.execute(Request.Builder().url("$endpoint?do=media").build()).use { response ->
                            assertEquals(206, response.code)
                            assertEquals(name, response.body.string())
                        }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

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
                import com.github.catvod.Runtime;
                import com.github.catvod.crawler.Spider;
                import com.github.catvod.utils.Local;
                public class Fixture extends Spider {
                    final java.io.File constructorRoot = Runtime.context().getFilesDir();
                    int calls;
                    String extension;
                    public void init(Context context, String extension) {
                        this.extension = extension;
                        if (!context.getFilesDir().equals(constructorRoot)) throw new IllegalStateException("wrong site context");
                        if (local.get("saved") == null) local.set("saved", siteKey);
                        if (!siteKey.equals(new Local(siteKey).get("saved"))) throw new IllegalStateException("wrong Local scope");
                    }
                    public String searchContent(String key, boolean quick) throws Exception {
                        if ("hold".equals(key)) {
                            new java.io.File(constructorRoot, "waiting").createNewFile();
                            while (!new java.io.File(constructorRoot, "release").isFile()) Thread.sleep(10);
                        }
                        return siteKey + ":" + extension + ":" + key + ":" + quick + ":" + (++calls);
                    }
                    public String searchContent(String key, boolean quick, String page) throws Exception {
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
                    val files = root.resolve("sites/${sha256(site.key.encodeToByteArray())}/files")
                    files.resolve("waiting").delete()
                    files.resolve("release").delete()
                    val holding = async { it.call(site, SpiderCall.Search("hold", false, 1)) }
                    try {
                        withTimeout(4_000) {
                            while (!files.resolve("waiting").isFile) delay(10)
                        }
                        val queued = async { it.call(site, SpiderCall.Search("queued", false, 1)) }
                        withTimeout(4_000) {
                            assertEquals("other:auth:hello:false:1",
                                it.call(site.copy(key = "other"), SpiderCall.Search("hello", false, 1)))
                            queued.cancelAndJoin()
                        }
                    } finally {
                        files.resolve("release").createNewFile()
                    }
                    assertEquals("test:auth:hold:false:3", holding.await())
                    assertEquals("test:auth:again:false:4", it.call(site, SpiderCall.Search("again", false, 1)))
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
