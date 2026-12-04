package com.znyh.muti.ox.tv.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.znyh.muti.ox.tv.search.ImageCacheState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Image
import org.jetbrains.skia.SamplingMode
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal class DesktopPosters(private val directory: File) {
    private val requests = Semaphore(4)
    private val cache = LinkedHashMap<String, ImageBitmap>(64, 0.75f, true)
    private val generation = AtomicLong()
    private val mutableCacheState = MutableStateFlow(ImageCacheState())
    val cacheState = mutableCacheState.asStateFlow()

    private data class DownloadedPoster(val bytes: ByteArray, val cacheable: Boolean)

    suspend fun load(url: String, network: DesktopNetwork, baseUrl: String? = null, scope: String? = baseUrl): ImageBitmap? {
        val started = generation.get()
        return withContext(Dispatchers.IO) {
            val source = url.trim()
            val key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("${scope.orEmpty()}\u0000$source".encodeToByteArray()))
            val inline = source.startsWith("data:", ignoreCase = true)
            val file = directory.resolve("$key.img")
            val cached = synchronized(cache) {
                cache[key]?.let { return@withContext it }
                if (inline) null else runCatching { readCached(file) }.getOrNull()
            }
            val cachedImage = cached?.let { runCatching { Image.makeFromEncoded(it).use(::resize) }.getOrNull() }
            if (cachedImage != null) {
                synchronized(cache) {
                    if (generation.get() == started) rememberImage(key, cachedImage)
                }
                return@withContext cachedImage
            }
            if (cached != null) synchronized(cache) {
                if (generation.get() == started) runCatching {
                    Files.deleteIfExists(file.toPath())
                    updateDiskSize()
                }
            }
            val downloaded = if (inline) decodeInlineImage(source)?.let { DownloadedPoster(it, true) } else requests.withPermit {
                synchronized(cache) { cache[key] }?.let { return@withContext it }
                runInterruptible { download(source, network, baseUrl) }
            }
            if (downloaded == null) return@withContext null
            val bitmap = Image.makeFromEncoded(downloaded.bytes).use(::resize) ?: return@withContext null
            if (downloaded.cacheable) synchronized(cache) {
                // Requests started before a clear may finish for their card without filling the cache again.
                if (generation.get() == started) {
                    rememberImage(key, bitmap)
                    if (!inline) runCatching { storeCached(file, downloaded.bytes) }
                }
            }
            bitmap
        }
    }

    suspend fun refreshCacheSize(): Unit = runInterruptible(Dispatchers.IO) {
        synchronized(cache) {
            try {
                updateDiskSize()
            } catch (_: IOException) {
                mutableCacheState.value = ImageCacheState(error = "无法读取图片缓存大小")
            }
        }
    }

    suspend fun clearCache(): Unit = runInterruptible(Dispatchers.IO) {
        synchronized(cache) {
            generation.incrementAndGet()
            cache.clear()
            mutableCacheState.value = ImageCacheState(sizeBytes = mutableCacheState.value.sizeBytes, clearing = true)
            try {
                for (file in cachedFiles()) Files.deleteIfExists(file.toPath())
                mutableCacheState.value = ImageCacheState(sizeBytes = 0)
            } catch (_: IOException) {
                val remaining = runCatching { cachedFiles().sumOf(File::length) }.getOrNull()
                mutableCacheState.value = ImageCacheState(sizeBytes = remaining, error = "无法清除全部图片缓存")
            }
        }
    }

    private fun rememberImage(key: String, image: ImageBitmap) {
        cache[key] = image
        if (cache.size > 64) cache.remove(cache.keys.first())
    }

    private fun readCached(file: File): ByteArray? {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return null
        val bytes = file.inputStream().use { it.readLimited(posterLimit) }
        file.setLastModified(System.currentTimeMillis())
        return bytes
    }

    private fun storeCached(file: File, bytes: ByteArray) {
        Files.createDirectories(directory.toPath())
        val before = mutableCacheState.value.sizeBytes ?: cachedFiles().sumOf(File::length)
        val replaced = if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) file.length() else 0
        val temporary = Files.createTempFile(directory.toPath(), "poster-", ".tmp")
        try {
            Files.write(temporary, bytes)
            Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        var size = (before - replaced).coerceAtLeast(0) + bytes.size
        if (size > diskLimit) {
            val entries = cachedFiles().sortedBy(File::lastModified)
            size = entries.sumOf(File::length)
            for (entry in entries) {
                if (size <= diskLimit) break
                val length = entry.length()
                if (Files.deleteIfExists(entry.toPath())) size -= length
            }
        }
        mutableCacheState.value = ImageCacheState(sizeBytes = size)
    }

    private fun updateDiskSize() {
        mutableCacheState.value = ImageCacheState(sizeBytes = cachedFiles().sumOf(File::length))
    }

    private fun cachedFiles(): List<File> {
        if (!directory.exists()) return emptyList()
        return (directory.listFiles() ?: throw IOException("无法读取图片缓存目录")).filter {
            cachedFileName.matches(it.name) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
        }
    }

    private fun download(source: String, network: DesktopNetwork, baseUrl: String?): DownloadedPoster? {
        val parts = posterHeader.findAll(source).toList()
        val base = baseUrl?.toHttpUrlOrNull()
        val address = source.substring(0, parts.firstOrNull()?.range?.first ?: source.length).trim()
        if (address.isEmpty()) return null
        val url = when {
            address.startsWith("//") -> "${base?.scheme ?: "https"}:$address".toHttpUrlOrNull()
            else -> address.toHttpUrlOrNull() ?: base?.resolve(address)
        } ?: return null
        val request = Request.Builder().url(url).header("Accept", "image/*")

        fun addHeader(name: String, value: String) {
            val header = when (name.lowercase()) {
                "referer", "referrer" -> "Referer"
                "user-agent", "ua" -> "User-Agent"
                "cookie" -> "Cookie"
                else -> return
            }
            val text = value.trim()
            if (text.isEmpty() || text.any { it !in ' '..'~' && it != '\t' }) return
            if (header != "Referer" || text.toHttpUrlOrNull() != null) request.header(header, text)
        }

        for ((index, part) in parts.withIndex()) {
            val value = source.substring(part.range.last + 1, parts.getOrNull(index + 1)?.range?.first ?: source.length)
            val name = part.groupValues[1]
            if (name.equals("Headers", ignoreCase = true)) {
                val fields = parseHeaders(value) ?: parseHeaders(decodeSuffix(value))
                fields?.forEach { (key, field) -> (field as? JsonPrimitive)?.contentOrNull?.let { addHeader(key, it) } }
            } else {
                addHeader(name, decodeSuffix(value))
            }
        }
        val referer = "https://movie.douban.com/".takeIf {
            doubanHosts.any { host -> url.host == host || url.host.endsWith(".$host") }
        }
        return network.execute(request.build(), timeoutMs = 10_000, defaultReferer = referer).use { response ->
            if (!response.isSuccessful) return@use null
            val requestOnWire = response.networkResponse?.request ?: response.request
            val cacheable = !response.cacheControl.noStore && !response.cacheControl.noCache && !requestOnWire.cacheControl.noStore &&
                response.cacheControl.maxAgeSeconds != 0 &&
                requestOnWire.header("Cookie") == null && requestOnWire.header("Authorization") == null
            DownloadedPoster(response.body.byteStream().readLimited(posterLimit), cacheable)
        }
    }

    private fun decodeInlineImage(source: String): ByteArray? {
        val separator = source.indexOf(',')
        if (separator < 0 || !source.startsWith("data:image/", ignoreCase = true) ||
            !source.substring(0, separator).endsWith(";base64", ignoreCase = true) ||
            source.length - separator - 1 > (posterLimit * 4 / 3) + 4
        ) return null
        return try {
            Base64.getDecoder().decode(source.substring(separator + 1)).takeIf { it.size <= posterLimit }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun resize(image: Image): ImageBitmap? {
        if (image.width <= 0 || image.height <= 0 || image.width.toLong() * image.height > 16_000_000) return null
        val scale = minOf(1f, 480f / maxOf(image.width, image.height))
        val bitmap = Bitmap()
        val width = (image.width * scale).roundToInt().coerceAtLeast(1)
        val height = (image.height * scale).roundToInt().coerceAtLeast(1)
        if (bitmap.allocN32Pixels(width, height) &&
            bitmap.peekPixels()?.use { image.scalePixels(it, SamplingMode.LINEAR, false) } == true
        ) return bitmap.asComposeImageBitmap()
        bitmap.close()
        return null
    }

    private companion object {
        const val posterLimit = 3 * 1024 * 1024
        const val diskLimit = 128L * 1024 * 1024
        val cachedFileName = Regex("[a-f0-9]{64}\\.img|poster-[0-9]+\\.tmp")
        val posterHeader = Regex("@(Headers|Referer|Referrer|User-Agent|UA|Cookie)=", RegexOption.IGNORE_CASE)
        val doubanHosts = listOf("douban.com", "doubanio.com", "doubanio.com.cn")

        fun parseHeaders(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

        fun decodeSuffix(value: String): String = runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8)
        }.getOrDefault(value)
    }
}
