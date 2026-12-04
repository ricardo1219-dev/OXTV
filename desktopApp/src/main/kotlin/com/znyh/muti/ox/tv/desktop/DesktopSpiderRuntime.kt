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
import java.net.URI
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.ZipFile
import kotlin.concurrent.read
import kotlin.concurrent.write

internal fun Site.isWexConfig(): Boolean = api == "csp_PanConfigGuard"

internal class DesktopSpiderRuntime(
    private val root: File,
    private val network: DesktopNetwork,
    private val proxyEndpoint: String? = null,
    private val legacyProxyUrl: (String?) -> String? = { null },
) : SpiderRuntime, AutoCloseable {
    private val lifecycle = ReentrantReadWriteLock()
    private val loaders = ConcurrentHashMap<SpiderArchive, LoadedArchive>()
    private val spiders = ConcurrentHashMap<Site, LoadedSite>()
    private data class LoadedSite(val spider: Spider, val application: Application)
    private var closed = false

    override suspend fun call(site: Site, operation: SpiderCall): String = runInterruptible(Dispatchers.IO) {
        withSpider(site) { spider, _ ->
            when (operation) {
                SpiderCall.Home -> spider.homeContent(true)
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
        if (params["do"] == "pan" && site.isWexConfig()) {
            // The web route is owned by the archive. The Android-only configuration Spider builds native views.
            return withArchive(site) { archive ->
                val context = Application(archive.application.root, archive.original, legacyProxyUrl(site.key))
                withApplication(context) { archive.bridge?.legacyProxy(params) }
            }
        }
        return withSpider(site) { spider, archive ->
            val legacy = if (params["do"] != "jar") archive.bridge?.legacyProxy(params) else null
            legacy ?: spider.proxy(params)
        }
    }

    private fun <T> withSpider(site: Site, call: (Spider, LoadedArchive) -> T): T = withArchive(site) { archive ->
        val instance = spiders.computeIfAbsent(site) { createSpider(it, archive) }
        withApplication(instance.application) {
            synchronized(instance.spider) { call(instance.spider, archive) }
        }
    }

    private fun <T> withArchive(site: Site, call: (LoadedArchive) -> T): T = lifecycle.read {
        check(!closed) { "蜘蛛运行环境已关闭" }
        try {
            val input = requireNotNull(site.jar) { "站点没有蜘蛛包" }
            val archive = loaders.computeIfAbsent(input, ::loadArchive)
            archive.run { call(archive) }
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
                bridge?.close()
            } finally {
                loader.close()
            }
        }
    }

    private fun createSpider(site: Site, archive: LoadedArchive): LoadedSite {
        val name = site.api.removePrefix("csp_")
        require(name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) { "蜘蛛类名无效" }
        val className = "com.github.catvod.spider.$name"
        val type = Class.forName(className, true, archive.loader).asSubclass(Spider::class.java)
        val spider = type.getDeclaredConstructor().newInstance()
        try {
            val siteDirectory = root.resolve("sites").resolve(sha256(site.key.encodeToByteArray()))
            spider.siteKey = site.key
            spider.net = Net(network, site)
            spider.local = Local(site.key, root.path)
            spider.proxyEndpoint = proxyEndpoint
            val context = Application(siteDirectory, archive.original, legacyProxyUrl(site.key))
                .apply { setClassLoader(archive.loader) }
            withApplication(context) { spider.init(context, site.extension) }
            return LoadedSite(spider, context)
        } catch (failure: Throwable) {
            runCatching { spider.close() }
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
                cache.resolve("$hash.$suffix.converted.jar").apply {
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
        val application = Application(root.resolve("application").resolve(hash), original, legacyProxyUrl(null))
            .apply { setClassLoader(loader) }
        val loaded = LoadedArchive(loader, application, original, bridge)
        try {
            loaded.run {
                val entry = "com.github.catvod.spider.Init"
                if (loader.findResource(entry.replace('.', '/') + ".class") != null) {
                    Class.forName(entry, true, loader).getMethod("init", Context::class.java).invoke(null, application)
                }
            }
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
            }
        }
        spiders.clear()
        loaders.values.forEach { runCatching { it.close() } }
        loaders.clear()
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
