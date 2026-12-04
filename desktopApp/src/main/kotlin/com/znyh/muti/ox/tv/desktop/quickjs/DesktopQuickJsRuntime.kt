package com.znyh.muti.ox.tv.desktop.quickjs

import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.ModuleImportType
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.moduleLoader
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import com.znyh.muti.ox.tv.desktop.text
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.net.URI
import java.util.Base64

internal class DesktopQuickJsRuntime(
    private val root: File,
    private val network: DesktopNetwork,
    private val proxyUrl: (String) -> String,
) : SpiderRuntime, AutoCloseable {
    private val sites = mutableMapOf<Site, Instance>()
    private var closed = false

    override suspend fun call(site: Site, operation: SpiderCall): String = evaluate(site) {
        when (operation) {
            SpiderCall.Home -> invoke("homeContent", JsonPrimitive(true))
            SpiderCall.Recommendations -> invoke("homeVideoContent")
            is SpiderCall.Category -> invoke("categoryContent", JsonPrimitive(operation.id),
                JsonPrimitive(operation.page.toString()), JsonPrimitive(true), strings(operation.filters))
            is SpiderCall.Detail -> invoke("detailContent", JsonArray(operation.ids.map(::JsonPrimitive)))
            is SpiderCall.Search -> invoke("searchContent", JsonPrimitive(operation.keyword),
                JsonPrimitive(operation.quick), JsonPrimitive(operation.page.toString()))
            is SpiderCall.Play -> invoke("playerContent", JsonPrimitive(operation.flag), JsonPrimitive(operation.id),
                JsonArray(operation.flags.map(::JsonPrimitive)))
            is SpiderCall.Live -> invoke("liveContent", JsonPrimitive(operation.url))
        }
    }

    fun proxy(site: Site, params: Map<String, String>): Array<Any> = runBlocking {
        evaluate(site) {
            val result = Json.parseToJsonElement(invoke("proxy", strings(params))).jsonObject
            val headers = (result["headers"] as? JsonObject).orEmpty().mapNotNull { (key, value) ->
                val text = when (value) {
                    is JsonArray -> value.joinToString(", ") { it.jsonPrimitive.content }
                    is JsonPrimitive -> value.contentOrNull
                    else -> null
                }
                text?.let { key to it }
            }.toMap()
            val body = when {
                "stream" in result -> host.network.takeStream(result.getValue("stream").jsonPrimitive.int)
                "data" in result -> Base64.getDecoder().decode(result.text("data")).inputStream()
                else -> result.text("text").byteInputStream()
            }
            arrayOf(result.getValue("status").jsonPrimitive.int, result.text("mime"), body, headers)
        }
    }

    private suspend fun <T> evaluate(site: Site, call: suspend Engine.() -> T): T = withContext(Dispatchers.IO) {
        val instance = synchronized(sites) {
            check(!closed) { "QuickJS 运行时已关闭" }
            sites.getOrPut(site) { Instance(site) }
        }
        instance.lock.withLock {
            check(!instance.stopped) { "QuickJS 站点已关闭" }
            try {
                withTimeout(30_000) {
                    val engine = instance.engine()
                    try {
                        engine.call()
                    } finally {
                        engine.host.network.closeStreams()
                    }
                }
            } catch (cancelled: CancellationException) {
                instance.release()
                throw cancelled
            }
        }
    }

    private inner class Instance(private val site: Site) {
        val lock = Mutex()
        @Volatile var stopped = false
        @Volatile private var active: Engine? = null

        suspend fun engine(): Engine {
            active?.let { return it }
            val directory = root.resolve(Crypto.sha256(site.key))
            val host = QuickJsHost(site, directory, network, proxyUrl(site.key))
            val js = try {
                QuickJs.create(Dispatchers.IO, moduleLoader {
                    normalize { base, name ->
                        when (name) {
                            "catvod" -> "assets://js/lib/catvod.js"
                            "catvod:host" -> "assets://js/lib/desktop-host.js"
                            else -> URI(name).takeIf(URI::isAbsolute)?.normalize()?.toASCIIString()
                                ?: URI(base).resolve(name).normalize().toASCIIString()
                        }
                    }
                    load { name, type ->
                        val bytes = readModule(site, name)
                        when (type) {
                            ModuleImportType.Js -> ModuleContent.Source(bytes.decodeToString().removePrefix("\uFEFF"))
                            ModuleImportType.Json -> ModuleContent.Json(bytes.decodeToString().removePrefix("\uFEFF"))
                            ModuleImportType.Text -> ModuleContent.Text(bytes.decodeToString())
                            ModuleImportType.Bytes -> ModuleContent.Bytes(bytes)
                        }
                    }
                })
            } catch (error: LinkageError) {
                throw IllegalStateException("当前平台无法加载 QuickJS 原生运行库", error)
            }
            val engine = Engine(js, host)
            active = engine
            try {
                js.evaluationTimeoutMillis = 30_000
                js.memoryLimit = 128L * 1024 * 1024
                js.maxStackSize = 2L * 1024 * 1024
                host.bind(js)
                val bootstrap = asset("assets://js/lib/spider.js").decodeToString()
                js.evaluate<Any?>(bootstrap.replace("%s", JsonPrimitive(site.api).toString()), site.api + "#spider", true)
                engine.invoke("init", JsonPrimitive(site.extension))
                return engine
            } catch (error: Throwable) {
                release()
                throw error
            }
        }

        fun release() {
            val engine = active ?: return
            active = null
            try {
                engine.js.close()
            } finally {
                engine.host.close()
            }
        }

        fun close() {
            stopped = true
            active?.js?.interruptEvaluation()
            runBlocking {
                lock.withLock {
                    try {
                        active?.let { engine -> runCatching { withTimeout(750) { engine.invoke("destroy") } } }
                    } finally {
                        release()
                    }
                }
            }
        }
    }

    private class Engine(val js: QuickJs, val host: QuickJsHost) {
        private var result: String? = null

        init {
            js.function("__oxtvResult") { args ->
                result = args[0] as String
            }
        }

        suspend fun invoke(method: String, vararg args: JsonElement): String {
            result = null
            js.evaluate<Any?>(
                "__oxtvResult(await __oxtvInvoke(${JsonPrimitive(method)}, ${JsonArray(args.toList())}))",
                asModule = true,
            )
            return checkNotNull(result) { "QuickJS 蜘蛛没有完成调用 $method" }
        }
    }

    private fun readModule(site: Site, name: String): ByteArray {
        val uri = URI(name)
        return when (uri.scheme?.lowercase()) {
            "assets" -> asset(name)
            "http", "https" -> network.execute(Request.Builder().url(requireNotNull(name.toHttpUrlOrNull())).build(),
                site, timeoutMs = 10_000).use { response ->
                check(response.isSuccessful) { "QuickJS 模块请求失败（HTTP ${response.code}）" }
                response.body.byteStream().readLimited(ModuleLimit)
            }
            "file" -> {
                require(URI(site.api).scheme == "file") { "远程 QuickJS 站点无法加载本地模块" }
                File(URI(uri.scheme, uri.authority, uri.path, null, null))
                    .inputStream().use { it.readLimited(ModuleLimit) }
            }
            else -> error("不支持的 QuickJS 模块地址 $name")
        }
    }

    private fun asset(name: String): ByteArray {
        require(name in Assets) { "找不到 QuickJS 内置模块 $name" }
        return checkNotNull(javaClass.getResourceAsStream("/quickjs/" + name.removePrefix("assets://")))
            .use { it.readLimited(ModuleLimit) }
    }

    override fun close() {
        val instances = synchronized(sites) {
            closed = true
            sites.values.toList().also { sites.clear() }
        }
        instances.forEach { runCatching(it::close) }
    }

    private companion object {
        const val ModuleLimit = 4 * 1024 * 1024
        val Assets = setOf("lib/spider.js", "lib/catvod.js", "lib/net.js", "lib/dialog.js", "lib/desktop-host.js",
            "vendor/cheerio.min.js", "vendor/crypto-js.js", "vendor/gbk.js").map { "assets://js/$it" }.toSet()

        fun strings(values: Map<String, String>) = JsonObject(values.mapValues { JsonPrimitive(it.value) })
    }
}
