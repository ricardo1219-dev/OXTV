package com.github.catvod.utils

import android.app.ActivityThread
import com.github.catvod.Runtime
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

class Local(siteKey: String, namespace: String) {
    constructor(siteKey: String) : this(siteKey, ActivityThread.currentApplication()?.spiderLocalRoot?.path
        ?: Runtime.context().getFilesDir().path)

    private val directory = File(namespace).resolve("local").resolve(identifier(siteKey.also {
        require(it.isNotEmpty()) { "Local 需要站点键" }
    }))

    fun get(key: String): String? = entry(key).takeIf(File::isFile)?.readText()

    fun set(key: String, value: String) {
        val target = entry(key).toPath()
        val path = Files.createDirectories(directory.toPath())
        val temporary = Files.createTempFile(path, "value-", ".tmp")
        try {
            Files.writeString(temporary, value)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    fun delete(key: String) {
        Files.deleteIfExists(entry(key).toPath())
    }

    fun clear() {
        directory.listFiles()?.filter { !it.name.endsWith(".tmp") }?.forEach { Files.deleteIfExists(it.toPath()) }
    }

    private fun entry(key: String): File {
        require(key.isNotEmpty()) { "Local 需要存储键" }
        return directory.resolve(identifier(key))
    }

    private fun identifier(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()))
}
