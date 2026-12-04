package com.github.catvod.utils

import com.github.catvod.Runtime
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

class Local(siteKey: String, namespace: String) {
    constructor(siteKey: String) : this(siteKey, Runtime.context().getFilesDir().path)

    private val directory = File(namespace).resolve("local").resolve(identifier(siteKey))

    fun get(key: String): String = directory.resolve(identifier(key)).takeIf(File::isFile)?.readText().orEmpty()
    fun set(key: String, value: String) {
        check(directory.isDirectory || directory.mkdirs()) { "无法创建站点存储目录" }
        val temporary = Files.createTempFile(directory.toPath(), "value-", ".tmp")
        try {
            Files.writeString(temporary, value)
            Files.move(temporary, directory.resolve(identifier(key)).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun delete(key: String) {
        Files.deleteIfExists(directory.resolve(identifier(key)).toPath())
    }

    fun clear() {
        directory.listFiles()?.filter { !it.name.endsWith(".tmp") }?.forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun identifier(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
}
