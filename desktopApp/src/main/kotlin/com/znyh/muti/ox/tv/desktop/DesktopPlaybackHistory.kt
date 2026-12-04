package com.znyh.muti.ox.tv.desktop

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.znyh.muti.ox.tv.playback.PlaybackHistoryEntry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

internal class DesktopPlaybackHistory(root: File) : AutoCloseable {
    private val file = root.resolve("playback-history.json")
    private val gson = Gson()
    private val type = object : TypeToken<List<PlaybackHistoryEntry>>() {}.type
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "oxtv-playback-history") }

    fun load(): List<PlaybackHistoryEntry> = runCatching {
        if (!file.isFile) emptyList()
        else file.bufferedReader().use { gson.fromJson<List<PlaybackHistoryEntry>>(it, type).orEmpty() }
    }.getOrDefault(emptyList())

    fun save(entries: List<PlaybackHistoryEntry>) {
        writer.execute {
            try {
                val directory = Files.createDirectories(file.parentFile.toPath())
                val temporary = Files.createTempFile(directory, "playback-history-", ".json")
                try {
                    Files.newBufferedWriter(temporary).use { gson.toJson(entries, type, it) }
                    Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            } catch (_: IOException) {
                System.getLogger(javaClass.name).log(System.Logger.Level.WARNING, "无法保存播放记录")
            }
        }
    }

    override fun close() = writer.close()
}
