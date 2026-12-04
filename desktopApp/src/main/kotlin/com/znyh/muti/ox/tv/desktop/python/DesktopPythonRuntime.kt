package com.znyh.muti.ox.tv.desktop.python

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.SpiderNetwork
import com.znyh.muti.ox.tv.desktop.text
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

internal class DesktopPythonRuntime(
    private val root: File,
    private val network: DesktopNetwork,
    private val proxyUrl: (String) -> String,
) : SpiderRuntime, AutoCloseable {
    private val workers = mutableMapOf<String, Worker>()
    private val io = Executors.newCachedThreadPool { Thread(it, "oxtv-python-io").apply { isDaemon = true } }
    private var workDirectory: File? = null
    private var closed = false

    override suspend fun call(site: Site, operation: SpiderCall): String = runInterruptible(Dispatchers.IO) {
        val worker = worker(site)
        val result = when (operation) {
            SpiderCall.Home -> worker.call("homeContent", JsonPrimitive(true))
            SpiderCall.Recommendations -> worker.call("homeVideoContent")
            is SpiderCall.Category -> worker.call("categoryContent", JsonPrimitive(operation.id),
                JsonPrimitive(operation.page.toString()), JsonPrimitive(true), stringMap(operation.filters))
            is SpiderCall.Detail -> worker.call("detailContent", JsonArray(operation.ids.map(::JsonPrimitive)))
            is SpiderCall.Search -> worker.call("searchContent", JsonPrimitive(operation.keyword),
                JsonPrimitive(operation.quick), JsonPrimitive(operation.page.toString()))
            is SpiderCall.Play -> worker.call("playerContent", JsonPrimitive(operation.flag), JsonPrimitive(operation.id),
                JsonArray(operation.flags.map(::JsonPrimitive)))
            is SpiderCall.Live -> worker.call("liveContent", JsonPrimitive(operation.url))
        }
        if (operation is SpiderCall.Live && result is JsonPrimitive && result.isString) result.content
        else result.toString()
    }

    fun proxy(site: Site, parameters: Map<String, String>): Array<Any> {
        val worker = worker(site)
        val result = worker.call("proxy", stringMap(parameters)).jsonObject
        val status = result.getValue("status").jsonPrimitive.int
        require(status in 200..599) { "Python 代理返回了无效的 HTTP 状态码" }
        val mime = result.text("mime").ifBlank { "application/octet-stream" }
        val headers = (result["headers"] as? JsonObject).orEmpty().mapNotNull { (key, value) ->
            val content = if (value is JsonArray) value.lastOrNull() else value
            (content as? JsonPrimitive)?.contentOrNull?.let { key to it }
        }.toMap()
        val body = when {
            "stream" in result -> worker.network.takeStream(result.getValue("stream").jsonPrimitive.int)
            "data" in result -> Base64.getDecoder().decode(result.text("data")).inputStream()
            else -> result.text("text").byteInputStream()
        }
        return arrayOf(status, mime, body, headers)
    }

    private fun worker(site: Site): Worker = synchronized(workers) {
        check(!closed) { "Python 运行时已关闭" }
        workers[site.key]?.takeIf { it.available }?.let { return it }
        workers.remove(site.key)?.stop()
        val directory = workDirectory ?: installWorker().also { workDirectory = it }
        val siteHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(site.key.encodeToByteArray()))
        val storage = root.resolve("storage").resolve(siteHash).apply { mkdirs() }
        val cache = directory.resolve("modules").absolutePath
        val options = buildJsonObject {
            put("api", site.api)
            put("site", site.key)
            put("extend", site.extension)
            put("proxy", proxyUrl(site.key))
            put("storage", storage.absolutePath)
            put("cache", cache)
            put("userAgent", site.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty())
        }
        val process = try {
            ProcessBuilder(pythonExecutable(), "-u", "-B", "-E", directory.resolve("worker.py").absolutePath)
                .directory(storage)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (error: IOException) {
            throw IllegalStateException("无法启动 Python。请安装 Python 3.9+，或用 OXTV_PYTHON 指定解释器。", error)
        }
        Worker(process, SpiderNetwork(network, site), options).also { workers[site.key] = it }
    }

    private fun installWorker(): File {
        root.mkdirs()
        val directory = Files.createTempDirectory(root.toPath(), "worker-").toFile()
        try {
            for (name in listOf("worker.py", "base/spider.py", "runtime/loader.py")) {
                val file = directory.resolve(name)
                file.parentFile.mkdirs()
                checkNotNull(javaClass.getResourceAsStream("/python/$name")).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
            }
            return directory
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
    }

    private inner class Worker(
        private val process: Process,
        val network: SpiderNetwork,
        private val options: JsonObject,
    ) {
        private val lock = ReentrantLock()
        private val input = DataInputStream(process.inputStream.buffered())
        private val output = DataOutputStream(process.outputStream.buffered())
        private var initialized = false
        @Volatile private var stopped = false
        val available: Boolean get() = !stopped && process.isAlive

        fun call(method: String, vararg args: JsonElement): JsonElement {
            lock.lockInterruptibly()
            try {
                check(available) { "Python 蜘蛛进程已退出" }
                if (!initialized) {
                    try {
                        exchange("init", listOf(options))
                    } catch (error: Exception) {
                        stop()
                        throw error
                    }
                    initialized = true
                }
                return exchange(method, args.toList())
            } finally {
                lock.unlock()
            }
        }

        private fun exchange(method: String, args: List<JsonElement>, timeoutMs: Long = 30_000): JsonElement {
            val task = io.submit<JsonElement> {
                send(buildJsonObject {
                    put("method", method)
                    put("args", JsonArray(args))
                })
                readResult()
            }
            try {
                return task.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (interrupted: InterruptedException) {
                task.cancel(true)
                stop()
                throw interrupted
            } catch (_: TimeoutException) {
                task.cancel(true)
                stop()
                error("Python 蜘蛛调用超时")
            } catch (failure: ExecutionException) {
                val cause = failure.cause ?: failure
                if (cause is SpiderFailure) throw cause
                stop()
                throw IllegalStateException("Python 蜘蛛进程通信失败", cause)
            }
        }

        private fun readResult(): JsonElement {
            while (true) {
                val size = input.readInt()
                require(size in 1..MessageLimit) { "无效的 Python 蜘蛛消息" }
                val bytes = ByteArray(size)
                input.readFully(bytes)
                val message = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                val host = message.text("host")
                if (host.isEmpty()) {
                    if ("error" in message) throw SpiderFailure(message.text("error"))
                    return message.getValue("value")
                }
                val reply = try {
                    val result = network.call(host, message.getValue("args").jsonArray,
                        message["session"]?.jsonPrimitive?.intOrNull)
                    buildJsonObject { put("value", result) }
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (error: Exception) {
                    buildJsonObject { put("error", error.message ?: "Python 网络调用失败") }
                }
                send(reply)
            }
        }

        private fun send(message: JsonObject) {
            val bytes = message.toString().encodeToByteArray()
            require(bytes.size <= MessageLimit) { "Python 蜘蛛消息过大" }
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }

        fun close() {
            if (lock.tryLock()) {
                try {
                    if (initialized && available) runCatching { exchange("destroy", emptyList(), 750) }
                } finally {
                    lock.unlock()
                }
            }
            stop()
        }

        fun stop() {
            stopped = true
            try {
                if (process.isAlive) runCatching {
                    process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                }
                process.destroyForcibly()
            } finally {
                network.close()
            }
        }
    }

    override fun close() {
        val active = synchronized(workers) {
            closed = true
            workers.values.toList().also { workers.clear() }
        }
        try {
            active.forEach(Worker::close)
        } finally {
            io.shutdownNow()
            workDirectory?.deleteRecursively()
        }
    }

    private class SpiderFailure(message: String) : IllegalStateException(message)

    private companion object {
        const val MessageLimit = 24 * 1024 * 1024

        fun stringMap(values: Map<String, String>): JsonObject = JsonObject(values.mapValues { JsonPrimitive(it.value) })

        fun pythonExecutable(): String {
            val javaHome = File(System.getProperty("java.home"))
            val bundled = javaHome.resolve("oxtv-python/bin/python3")
            if (bundled.canExecute()) return bundled.absolutePath
            if (System.getProperty("os.name").startsWith("Mac") &&
                javaHome.parentFile?.parentFile?.name == "runtime"
            ) error("macOS 应用包缺少可用的内置 CPython")

            System.getenv("OXTV_PYTHON")?.takeIf(String::isNotBlank)?.let { return it }
            for (bin in listOf(File("/opt/homebrew/bin"), File("/usr/local/bin"))) {
                val generic = bin.resolve("python3")
                if (generic.canExecute()) return generic.path
                bin.listFiles().orEmpty().filter { it.canExecute() && it.name.matches(Regex("python3\\.\\d+")) }
                    .maxByOrNull { it.name.substringAfterLast('.').toInt() }?.let { return it.path }
            }
            return "python3"
        }
    }
}
