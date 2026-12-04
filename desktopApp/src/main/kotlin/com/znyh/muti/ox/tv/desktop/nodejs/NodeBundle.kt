package com.znyh.muti.ox.tv.desktop.nodejs

import com.znyh.muti.ox.tv.desktop.DesktopNetwork
import com.znyh.muti.ox.tv.desktop.readLimited
import com.znyh.muti.ox.tv.desktop.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat

internal class NodeBundle private constructor(
    val directory: File,
    val storage: File,
    private val fingerprint: String?,
) : AutoCloseable {
    fun accept() {
        synchronized(TrustLock) {
            val trusted = storage.resolve("trusted-key.sha256")
            val previous = trusted.takeIf(File::isFile)?.readText()?.trim()
            require(previous == null || previous == fingerprint) { "Node 订阅的签名密钥发生变化" }
            if (previous == null && fingerprint != null) writeNodeFile(trusted, fingerprint)
        }
    }

    override fun close() {
        val root = directory.toPath()
        if (!Files.exists(root, NOFOLLOW_LINKS)) return
        Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    companion object {
        private val TrustLock = Any()
        private val Md5 = Regex("""(?i)(?:^|\s)([a-f0-9]{32})(?:\s|$)""")
        private const val Index = "index.js"
        private const val Config = "index.config.js"

        fun prepare(root: File, source: String, network: DesktopNetwork): NodeBundle {
            root.mkdirs()
            val remote = source.toHttpUrlOrNull()
            val local = if (remote == null) File(URI(source)) else null
            val sidecar = remote?.pathSegments?.last() ?: requireNotNull(local).name

            fun fetch(name: String, limit: Int, optional: Boolean = false): ByteArray? {
                if (remote == null) {
                    val file = requireNotNull(local).resolveSibling(name)
                    if (optional && !file.exists()) return null
                    return file.inputStream().use { it.readLimited(limit) }
                }
                val url = remote.newBuilder().setPathSegment(remote.pathSegments.lastIndex, name).fragment(null).build()
                return network.execute(Request.Builder().url(url).build()).use { response ->
                    if (optional && response.code == 404) return@use null
                    check(response.isSuccessful) { "获取 Node 配置文件 $name 失败（HTTP ${response.code}）" }
                    response.body.byteStream().readLimited(limit)
                }
            }

            fun load(name: String, checksum: String, limit: Int): ByteArray {
                val digestText = checkNotNull(fetch(checksum, 1024)).decodeToString().removePrefix("\uFEFF")
                val expected = requireNotNull(Md5.find(digestText)?.groupValues?.get(1)) { "$checksum 格式无效" }
                val script = checkNotNull(fetch(name, limit))
                require(script.isNotEmpty() && digest(script, "MD5").equals(expected, true)) { "$name MD5 校验失败" }
                return script
            }

            val index = load(Index, sidecar, 32 * 1024 * 1024)
            val config = load(Config, "$Config.md5", 2 * 1024 * 1024)
            val manifest = fetch("index.manifest.json", 32 * 1024, optional = true)
            val fingerprint = manifest?.let { verifyManifest(it.decodeToString(), index, config) }
            val trusted = root.resolve("trusted-key.sha256").takeIf(File::isFile)?.readText()?.trim()
            require(trusted == null || fingerprint != null) { "已签名的 Node 订阅缺少签名清单" }
            require(trusted == null || trusted == fingerprint) { "Node 订阅的签名密钥发生变化" }

            val stage = Files.createTempDirectory(root.toPath(), "bundle-").toFile()
            try {
                stage.resolve(Index).writeBytes(index)
                stage.resolve(Config).writeBytes(config)
                return NodeBundle(stage, root, fingerprint)
            } catch (error: Exception) {
                stage.deleteRecursively()
                throw error
            }
        }

        private fun verifyManifest(raw: String, index: ByteArray, config: ByteArray): String {
            val manifest = Json.parseToJsonElement(raw.removePrefix("\uFEFF")).jsonObject
            require(manifest.text("version") == "1" && manifest.text("algorithm").equals("SHA256withRSA", true)) {
                "不支持的 Node 签名清单"
            }
            val indexHash = digest(index, "SHA-256")
            val configHash = digest(config, "SHA-256")
            require(indexHash.equals(manifest.text("indexSha256"), true) &&
                configHash.equals(manifest.text("configSha256"), true)) { "Node 签名清单 SHA-256 校验失败" }
            val key = Base64.getDecoder().decode(manifest.text("publicKey"))
            val signature = Base64.getDecoder().decode(manifest.text("signature"))
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(key))
            require(publicKey is RSAPublicKey && publicKey.modulus.bitLength() >= 2048) { "Node 签名 RSA 密钥无效" }
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(publicKey)
            verifier.update("catvod-node-bundle-v1\n$indexHash\n$configHash\n".encodeToByteArray())
            require(verifier.verify(signature)) { "Node 配置包签名校验失败" }
            return digest(key, "SHA-256")
        }

        private fun digest(bytes: ByteArray, algorithm: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes))
    }
}

internal fun writeNodeFile(file: File, value: String) {
    val pending = Files.createTempFile(file.parentFile.toPath(), "pending-", ".json")
    try {
        Files.writeString(pending, value)
        Files.move(pending, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(pending)
    }
}
