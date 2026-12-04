package com.znyh.muti.ox.tv.desktop.nodejs

import com.znyh.muti.ox.tv.config.NodeConfig
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class DesktopNodeRuntime private constructor(private val bundle: NodeBundle) : SpiderRuntime, AutoCloseable {
    private val network = DesktopNetwork()
    private var current: Running? = null
    private var closed = false

    private data class Running(val process: Process, val bridge: NodeBridge, val address: HttpUrl) : AutoCloseable {
        val initialized = ConcurrentHashMap<String, Boolean>()

        override fun close() {
            try {
                if (process.isAlive) runCatching {
                    process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                }
                process.destroyForcibly()
            } finally {
                bridge.close()
            }
        }
    }

    fun loadConfig(): String {
        val running = service()
        val config = checkNotNull(response(running, "/config", limit = 4 * 1024 * 1024))
        return NodeConfig.decode(config)
    }

    fun acceptConfig() = bundle.accept()

    override suspend fun call(site: Site, operation: SpiderCall): String = runInterruptible(Dispatchers.IO) {
        val running = initialized(site)
        fun post(endpoint: String, body: JsonObject, optional: Boolean = false): String =
            response(running, route(site.api, endpoint), body, optional).orEmpty()
        when (operation) {
            SpiderCall.Home -> post("/home", buildJsonObject { put("filter", true) })
            SpiderCall.Recommendations -> post("/homeVod", Empty, optional = true)
                .ifBlank { post("/homeVideo", Empty, optional = true) }
            is SpiderCall.Category -> post("/category", buildJsonObject {
                put("id", operation.id)
                put("page", operation.page.toString())
                put("filter", true)
                put("filters", JsonObject(operation.filters.mapValues { JsonPrimitive(it.value) }))
            })
            is SpiderCall.Detail -> {
                val results = operation.ids.map { id ->
                    post("/detail", buildJsonObject { put("id", id) })
                }
                when (results.size) {
                    0 -> """{"list":[]}"""
                    1 -> results.single()
                    else -> {
                        val catalogs = results.map { Json.parseToJsonElement(it).jsonObject }
                        val items = catalogs.flatMap { (it["list"] as? JsonArray).orEmpty() }
                        JsonObject(catalogs.first() + ("list" to JsonArray(items))).toString()
                    }
                }
            }
            is SpiderCall.Search -> post("/search", buildJsonObject {
                put("wd", operation.keyword)
                put("quick", operation.quick)
                put("page", operation.page.toString())
            })
            is SpiderCall.Play -> {
                running.bridge.setPlayInfo(operation.flag, operation.id)
                post("/play", buildJsonObject {
                    put("flag", operation.flag)
                    put("id", operation.id)
                    put("flags", JsonArray(operation.flags.map(::JsonPrimitive)))
                })
            }
            is SpiderCall.Live -> post("/live", buildJsonObject { put("url", operation.url) }, optional = true)
        }
    }

    fun proxy(site: Site, params: Map<String, String>): Array<Any> {
        val running = initialized(site)
        val path = params["path"].orEmpty()
        val target = if (path.startsWith('/')) path.substringBefore('#')
            else route(site.api, path.ifBlank { "/proxy" })
        val url = address(running, target).newBuilder().apply {
            params.filterKeys { it.lowercase() !in ProxyControls }.forEach { (key, value) ->
                addQueryParameter(key, value)
            }
        }.build()
        val request = Request.Builder().url(url).apply {
            params.forEach { (key, value) -> if (key.lowercase() in ProxyHeaders) header(key, value) }
        }.build()
        val reply = network.execute(request, streaming = true)
        val body = object : FilterInputStream(reply.body.byteStream()) {
            override fun close() = reply.close()
        }
        val headers = reply.headers.names().associateWith { reply.header(it).orEmpty() }
        return arrayOf(reply.code, reply.header("Content-Type") ?: "application/octet-stream", body, headers)
    }

    private fun initialized(site: Site): Running = service().also { running ->
        running.initialized.computeIfAbsent(site.api) {
            response(running, route(site.api, "/init"), buildJsonObject {
                put("ext", site.extension)
                put("extend", site.extension)
            }, timeout = 15_000)
            true
        }
    }

    @Synchronized
    private fun service(): Running {
        check(!closed) { "Node.js 运行时已关闭" }
        current?.takeIf { it.process.isAlive }?.let { return it }
        current?.close()
        current = null
        val bridge = NodeBridge(bundle.storage, network)
        var process: Process? = null
        try {
            val executable = executable()
            val data = bundle.storage.resolve("data").apply { mkdirs() }
            val bootstrap = bundle.directory.resolve("bootstrap.cjs")
            checkNotNull(javaClass.getResourceAsStream("/nodejs/bootstrap.js")).use { input ->
                bootstrap.outputStream().use { input.copyTo(it) }
            }
            val child = ProcessBuilder(executable, bootstrap.absolutePath,
                bundle.directory.resolve("index.js").absolutePath,
                bundle.directory.resolve("index.config.js").absolutePath, data.absolutePath,
                bridge.port.toString(), bridge.token, executable)
                .directory(data).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .apply { environment().remove("NODE_OPTIONS") }
                .start()
            process = child
            child.onExit().thenRun {
                bridge.ready.completeExceptionally(IllegalStateException("Node.js 配置进程提前退出"))
            }
            val started = try {
                bridge.ready.get(15, TimeUnit.SECONDS)
            } catch (failure: ExecutionException) {
                throw failure.cause ?: failure
            } catch (_: TimeoutException) {
                error("Node.js 配置进程启动超时")
            }
            require(started.pid == child.pid() && child.isAlive) { "无法确认 Node.js 配置进程" }
            val running = Running(child, bridge, started.address)
            verifyHealth(running)
            current = running
            return running
        } catch (error: Throwable) {
            try {
                process?.destroyForcibly()
            } finally {
                bridge.close()
            }
            if (error is IOException && process == null) {
                throw IllegalStateException("无法启动 Node.js。开发环境可用 OXTV_NODE 指定解释器。", error)
            }
            throw error
        }
    }

    private fun verifyHealth(running: Running) {
        val request = Request.Builder().url(address(running, "/__catvod_health"))
            .header(NodeBridge.TokenHeader, running.bridge.token).build()
        network.execute(request, timeoutMs = 5_000, followRedirects = false).use {
            check(it.isSuccessful) { "Node.js 健康检查失败（HTTP ${it.code}）" }
            val body = Json.parseToJsonElement(it.body.byteStream().readLimited(4096).decodeToString()).jsonObject
            check(body["value"]?.jsonPrimitive?.intOrNull == 42 &&
                body["pid"]?.jsonPrimitive?.longOrNull == running.process.pid()) { "Node.js 健康检查响应无效" }
        }
    }

    private fun response(
        running: Running, target: String, body: JsonObject? = null, optional: Boolean = false,
        timeout: Int = if (target.substringBefore('?').endsWith("/play")) 60_000 else 45_000,
        limit: Int = 8 * 1024 * 1024,
    ): String? {
        val request = Request.Builder().url(address(running, target)).apply {
            if (body != null) post(body.toString().toRequestBody(JsonType))
        }.build()
        return network.execute(request, timeoutMs = timeout, followRedirects = false).use {
            if (optional && it.code == 404) return@use null
            check(it.isSuccessful) { "Node.js 站点请求失败（HTTP ${it.code}）" }
            val result = it.body.byteStream().readLimited(limit).decodeToString()
            LegacyAddress.replace(result) { running.address.toString().trimEnd('/') }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            current?.close()
        } finally {
            current = null
            bundle.close()
        }
    }

    companion object {
        private val Empty = JsonObject(emptyMap())
        private val JsonType = "application/json; charset=utf-8".toMediaType()
        private val ProxyHeaders = setOf("range", "if-range", "user-agent", "referer", "origin")
        private val ProxyControls = ProxyHeaders + setOf("sitekey", "path", "remote-addr", "do")
        private val LegacyAddress = Regex("""http://(?:127\.0\.0\.1|localhost):9978(?=[/?#|$\s"']|$)""")

        fun prepare(root: File, source: String, network: DesktopNetwork): DesktopNodeRuntime =
            DesktopNodeRuntime(NodeBundle.prepare(root, source, network))

        private fun address(running: Running, route: String): HttpUrl =
            running.address.newBuilder().apply {
                encodedPath(route.substringBefore('?'))
                if ('?' in route) encodedQuery(route.substringAfter('?'))
            }.build()

        private fun route(api: String, endpoint: String): String {
            require(api.startsWith("node:")) { "Node.js 站点地址无效" }
            val value = api.removePrefix("node:").substringBefore('#')
            val root = value.substringBefore('?').trim('/')
            val path = if (root.isEmpty()) "/" + endpoint.trimStart('/') else "/$root/" + endpoint.trimStart('/')
            return if ('?' in value) "$path?${value.substringAfter('?')}" else path
        }

        private fun executable(): String {
            val javaHome = File(System.getProperty("java.home"))
            val bundled = javaHome.resolve("oxtv-node/bin/node")
            if (bundled.canExecute()) return bundled.absolutePath
            if (System.getProperty("os.name").startsWith("Mac") &&
                javaHome.parentFile?.parentFile?.name == "runtime"
            ) error("macOS 应用包缺少内置 Node.js")
            return System.getenv("OXTV_NODE")?.takeIf(String::isNotBlank)
                ?: listOf("/opt/homebrew/bin/node", "/usr/local/bin/node").firstOrNull { File(it).canExecute() }
                ?: "node"
        }
    }
}
