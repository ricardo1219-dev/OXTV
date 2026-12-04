package com.znyh.muti.ox.tv.desktop

import android.app.ActivityThread
import android.app.Application
import android.content.Context
import com.github.catvod.crawler.Spider
import com.github.catvod.net.Net
import com.github.catvod.utils.Local
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SpiderArchive
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.Request
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URI
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipFile
import kotlin.concurrent.write

internal fun Site.isWexConfig(): Boolean = api == "csp_PanConfigGuard"

internal class DesktopSpiderRuntime(
    private val root: File,
    private val network: DesktopNetwork,
    private val proxyEndpoint: String? = null,
    private val legacyProxyUrl: (String?) -> String? = { null },
    private val archiveProxyUrl: (String) -> String? = { null },
) : SpiderRuntime, AutoCloseable {
    private val lifecycle = ReentrantReadWriteLock()
    private val loaders = ConcurrentHashMap<SpiderArchive, LoadedArchive>()
    private val archiveRoutes = ConcurrentHashMap<String, LoadedArchive>()
    private val spiders = ConcurrentHashMap<Site, LoadedSite>()
    private class LoadedSite(val spider: Spider, val application: Application) {
        val calls = ReentrantLock()
    }
    private var closed = false

    override suspend fun call(site: Site, operation: SpiderCall): String = runInterruptible(Dispatchers.IO) {
        withSpider(site) { spider, _ ->
            when (operation) {
                SpiderCall.Home -> DesktopNativeBridge.traceLegacyHome(site.api) { spider.homeContent(true) }.also { response ->
                    if (response.isNullOrBlank()) {
                        when (site.api) {
                            "csp_NewCz" -> error("厂长蜘蛛未返回首页数据，请检查源站是否可访问")
                            "csp_NanGua" -> error("南瓜蜘蛛未返回首页数据，请检查订阅中的南瓜接口是否可用")
                            else -> Unit
                        }
                    }
                }
                SpiderCall.Recommendations -> spider.homeVideoContent()
                is SpiderCall.Category -> spider.categoryContent(operation.id, operation.page.toString(),
                    true, HashMap(operation.filters))
                is SpiderCall.Detail -> spider.detailContent(operation.ids)
                is SpiderCall.Search -> if (operation.page == 1) spider.searchContent(operation.keyword, operation.quick)
                    else spider.searchContent(operation.keyword, operation.quick, operation.page.toString())
                is SpiderCall.Play -> spider.playerContent(operation.flag, operation.id, operation.flags)
                is SpiderCall.Live -> spider.liveContent(operation.url)
            }.orEmpty()
        }
    }

    fun proxy(site: Site, params: Map<String, String>): Array<Any>? {
        if (params["do"] != "jar") {
            val reply = withArchive(site) { archive -> archive.proxy(params) }
            if (reply != null || params["do"] == "pan" && site.isWexConfig()) return reply
        }
        return proxySite(site, params)
    }

    fun proxySite(site: Site, params: Map<String, String>): Array<Any>? =
        withSpider(site) { spider, _ -> spider.proxy(params) }

    fun proxyArchive(key: String, params: Map<String, String>): Array<Any>? = withRuntime {
        archiveRoutes[key]?.let { archive ->
            archive.run { archive.proxy(params) }
        }
    }

    private fun <T> withSpider(site: Site, call: (Spider, LoadedArchive) -> T): T = withArchive(site) { archive ->
        val instance = spiders.computeIfAbsent(site) { createSpider(it, archive) }
        instance.calls.interruptibly {
            withApplication(instance.application) { call(instance.spider, archive) }
        }
    }

    private fun <T> withArchive(site: Site, call: (LoadedArchive) -> T): T = withRuntime {
        val input = requireNotNull(site.jar) { "站点没有蜘蛛包" }
        val archive = loaders.computeIfAbsent(input, ::loadArchive)
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        archive.run { call(archive) }
    }

    private fun <T> withRuntime(call: () -> T): T = lifecycle.readLock().interruptibly {
        check(!closed) { "蜘蛛运行环境已关闭" }
        try {
            call()
        } catch (failure: LinkageError) {
            throw IllegalStateException("蜘蛛依赖 Desktop 暂未兼容的 API：${failure.message}", failure)
        } catch (failure: InvocationTargetException) {
            val cause = generateSequence(failure as Throwable) { it.cause }.last()
            throw IllegalStateException(cause.message ?: "蜘蛛初始化失败", failure)
        }
    }

    private class LoadedArchive(
        val loader: URLClassLoader,
        val application: Application,
        val original: File,
        val bridge: DesktopNativeBridge?,
    ) : AutoCloseable {
        var entryPoint: Method? = null

        fun proxy(params: Map<String, String>): Array<Any>? {
            @Suppress("UNCHECKED_CAST")
            return bridge?.legacyProxy(params) ?: entryPoint?.invoke(null, params) as? Array<Any>
        }

        fun <T> run(action: () -> T): T {
            fun inArchive(): T {
                val thread = Thread.currentThread()
                val previous = thread.contextClassLoader
                thread.contextClassLoader = loader
                try {
                    return withApplication(application, action)
                } finally {
                    thread.contextClassLoader = previous
                }
            }
            return if (bridge == null) inArchive() else bridge.run(::inArchive)
        }

        override fun close() {
            try {
                application.spiderNet?.close()
            } finally {
                try {
                    bridge?.close()
                } finally {
                    loader.close()
                }
            }
        }
    }

    private fun createSpider(site: Site, archive: LoadedArchive): LoadedSite {
        val name = site.api.removePrefix("csp_")
        require(name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) { "蜘蛛类名无效" }
        val className = "com.github.catvod.spider.$name"
        val siteDirectory = root.resolve("sites").resolve(sha256(site.key.encodeToByteArray()))
        val context = Application(siteDirectory, archive.original, legacyProxyUrl(site.key)).apply {
            setClassLoader(archive.loader)
            spiderNet = Net(network, site)
            spiderLocalRoot = this@DesktopSpiderRuntime.root
        }
        try {
            return withApplication(context) {
                val type = Class.forName(className, true, archive.loader).asSubclass(Spider::class.java)
                val spider = type.getDeclaredConstructor().newInstance()
                try {
                    spider.siteKey = site.key
                    spider.net = context.spiderNet
                    spider.local = Local(site.key)
                    spider.proxyEndpoint = proxyEndpoint
                    spider.init(context, site.extension)
                    LoadedSite(spider, context)
                } catch (failure: Throwable) {
                    runCatching { spider.destroy() }
                    runCatching { spider.close() }
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            context.spiderNet?.close()
            throw failure
        }
    }

    private fun loadArchive(archive: SpiderArchive): LoadedArchive {
        val bytes = readArchive(archive.url, 64 * 1024 * 1024)
        archive.checksum?.let { value ->
            val expected = if (value.startsWith("http")) readArchive(value, 4096).decodeToString().trim()
                .substringBefore(' ') else value
            val actual = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes))
            require(expected.equals(actual, ignoreCase = true)) { "蜘蛛包 MD5 校验失败" }
        }
        val hash = sha256(bytes)
        val cache = root.resolve("archives").apply { mkdirs() }
        val rawDex = bytes.size >= 8 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(100, 101, 120, 10))
        val original = cache.resolve(if (rawDex) "$hash.dex" else "$hash.jar")
        if (!original.isFile) storeSpiderFile(original) { it.writeBytes(bytes) }
        val native = !rawDex && containsAndroidNativeLibrary(original)
        val parent = Spider::class.java.classLoader
        val work = root.resolve("android-jni").resolve(hash)
        val bridge = if (native) DesktopNativeBridge(work, parent, network) else null
        val loader = try {
            val loadedFile = if (hasDex(original)) {
                val suffix = if (native) "android-jvm" else "frames"
                cache.resolve("$hash.$suffix.v$DEX_CONVERSION_VERSION.converted.jar").apply {
                    if (!isFile) {
                        if (bridge == null) convertDex(original, this)
                        else bridge.run { bridge.convert(original, this) }
                    }
                }
            } else original
            val files = if (rawDex || original == loadedFile) listOf(loadedFile) else listOf(loadedFile, original)
            bridge?.run { bridge.open(files, loadedFile) }
                ?: URLClassLoader(files.map { it.toURI().toURL() }.toTypedArray(), parent)
        } catch (failure: Throwable) {
            runCatching { bridge?.close() }
            throw failure
        }
        val route = UUID.randomUUID().toString()
        val application = Application(root.resolve("application").resolve(hash), original,
            archiveProxyUrl(route) ?: legacyProxyUrl(null)).apply {
            setClassLoader(loader)
            spiderNet = Net(network, null)
            spiderLocalRoot = this@DesktopSpiderRuntime.root
        }
        val loaded = LoadedArchive(loader, application, original, bridge)
        try {
            loaded.run {
                val entry = "com.github.catvod.spider.Init"
                if (loader.findResource(entry.replace('.', '/') + ".class") != null) {
                    Class.forName(entry, true, loader).getMethod("init", Context::class.java).invoke(null, application)
                }
                val proxy = "com.github.catvod.spider.Proxy"
                if (loader.findResource(proxy.replace('.', '/') + ".class") != null) {
                    try {
                        loaded.entryPoint = Class.forName(proxy, false, loader).getMethod("proxy", Map::class.java)
                            .takeIf { Modifier.isStatic(it.modifiers) }
                    } catch (_: NoSuchMethodException) {
                        // A package can omit the static proxy.
                    } catch (_: LinkageError) {
                        // Keep site loading available when the optional proxy has an unavailable dependency.
                    }
                }
            }
            archiveRoutes[route] = loaded
            return loaded
        } catch (failure: Throwable) {
            runCatching { loaded.close() }
            throw failure
        }
    }

    private fun containsAndroidNativeLibrary(archive: File): Boolean = ZipFile(archive).use { zip ->
        zip.entries().asSequence().filter { it.name.endsWith(".so") && !it.isDirectory }.any { entry ->
            val elf = zip.getInputStream(entry).use { it.readNBytes(20) }
            elf.size == 20 && elf[0] == 0x7f.toByte() && elf[1] == 'E'.code.toByte() &&
                elf[2] == 'L'.code.toByte() && elf[3] == 'F'.code.toByte() && elf[5] == 1.toByte() &&
                elf[19] == 0.toByte() && (elf[18].toInt() and 0xff) in setOf(40, 183)
        }
    }

    private fun readArchive(url: String, limit: Int): ByteArray {
        if (url.startsWith("file:")) return File(URI(url)).inputStream().use { it.readLimited(limit) }
        return network.execute(Request.Builder().url(url).build()).use {
            check(it.isSuccessful) { "蜘蛛包下载失败（HTTP ${it.code}）" }
            checkNotNull(it.body).byteStream().readLimited(limit)
        }
    }

    override fun close() = lifecycle.write {
        if (closed) return@write
        closed = true
        spiders.forEach { (site, instance) ->
            try {
                loaders[site.jar]?.run {
                    withApplication(instance.application) {
                        runCatching { instance.spider.destroy() }
                        runCatching { instance.spider.close() }
                    }
                }
            } catch (_: Exception) {
                // Release the remaining archives even if a spider fails to shut down.
            } finally {
                instance.application.spiderNet?.close()
            }
        }
        spiders.clear()
        archiveRoutes.clear()
        loaders.values.forEach { runCatching { it.close() } }
        loaders.clear()
    }

}

private inline fun <T> Lock.interruptibly(action: () -> T): T {
    lockInterruptibly()
    try {
        return action()
    } finally {
        unlock()
    }
}

private inline fun <T> withApplication(application: Application, action: () -> T): T {
    val previous = ActivityThread.currentApplication()
    ActivityThread.setCurrentApplication(application)
    return try {
        action()
    } finally {
        ActivityThread.setCurrentApplication(previous)
    }
}
