package com.znyh.muti.ox.tv.site

import com.znyh.muti.ox.tv.config.array
import com.znyh.muti.ox.tv.config.headerMap
import com.znyh.muti.ox.tv.config.jsonObject
import com.znyh.muti.ox.tv.config.text
import com.znyh.muti.ox.tv.subtitle.Subtitle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class Episode(val name: String, val id: String)
data class PlayLine(val flag: String, val episodes: List<Episode>)
data class Title(
    val id: String,
    val name: String,
    val description: String,
    val year: String,
    val lines: List<PlayLine>,
    val posterUrl: String = "",
    val remarks: String = "",
    val type: String = "",
    val isFolder: Boolean = false,
) {
    internal val catalogKey: String get() = if (id.isBlank()) "name:$name" else "id:$id"
}
data class Category(
    val id: String,
    val name: String,
    val filters: List<Filter> = emptyList(),
)
data class Filter(val key: String, val name: String, val values: Map<String, String>)
data class Catalog(val items: List<Title>, val pages: Int?, val categories: List<Category> = emptyList())
data class Quality(val name: String, val url: String)
data class MediaRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val needsParsing: Boolean = false,
    val qualities: List<Quality> = emptyList(),
    val useParseService: Boolean = false,
    val format: String = "",
    val subtitles: List<Subtitle> = emptyList(),
    val parserHint: String = "",
    val clickScript: String = "",
)

object SiteResponse {
    fun catalog(payload: String, cms: Boolean = false, allowTitlesWithoutId: Boolean = false): Catalog =
        catalog(catalogObject(payload), cms, allowTitlesWithoutId)

    internal fun catalogObject(payload: String): JsonObject? =
        if (payload.isBlank() || payload.trim() == "null") null else jsonObject(payload)

    internal fun catalog(root: JsonObject?, cms: Boolean = false, allowTitlesWithoutId: Boolean = false): Catalog {
        if (root == null) return Catalog(emptyList(), null)
        root.checkError(cms)
        val filters = root["filters"] as? JsonObject
        return Catalog(
            root.array("list").filterIsInstance<JsonObject>().mapNotNull { title(it, allowTitlesWithoutId) },
            root.text("pagecount").toIntOrNull(),
            root.array("class").mapNotNull { value ->
                val category = value as? JsonObject ?: return@mapNotNull null
                val id = category.text("type_id").ifBlank { category.text("id") }
                val name = category.text("type_name").ifBlank { category.text("name") }
                Category(id, name, categoryFilters(filters?.get(id)).ifEmpty { categoryFilters(category["filters"]) })
            },
        )
    }

    private fun categoryFilters(value: JsonElement?): List<Filter> {
        val choices = when (value) {
            is JsonArray -> value.filterIsInstance<JsonObject>()
            is JsonObject -> listOf(value)
            else -> emptyList()
        }
        return choices.map { filter ->
            Filter(filter.text("key"), filter.text("name"), filter.array("value")
                .filterIsInstance<JsonObject>().associate { it.text("n") to it.text("v") })
        }
    }

    fun playback(payload: String, flag: String = "", parseFlags: List<String> = emptyList()): MediaRequest {
        val raw = payload.trim()
        fun isAddress(url: String) = url.isHttpUrl() || url.startsWith("proxy://")
        if (isAddress(raw)) return MediaRequest(raw)
        val root = jsonObject(raw)
        root.checkError()
        val prefix = root.text("playUrl")
        fun mediaUrl(url: String) =
            if (prefix.startsWith("http") && !url.startsWith(prefix) && !url.startsWith("proxy://")) prefix + url else url
        fun qualities(items: List<JsonElement>): List<Quality> = items
            .mapNotNull { it as? JsonObject }.mapNotNull { item ->
                item.text("v").takeIf(String::isNotBlank)?.let { Quality(item.text("n"), mediaUrl(it)) }
            }
        val address = root["url"]
        val options = when (address) {
            is JsonObject -> qualities(address.array("values"))
            is JsonArray -> qualities(address).ifEmpty {
                val entries = address.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }
                entries.mapIndexedNotNull { index, value ->
                    val name = entries.getOrNull(index - 1)?.takeUnless(::isAddress)
                    val relative = index % 2 == 1 && name != null && value.isNotBlank() && prefix.isHttpUrl()
                    if (isAddress(value) || relative) Quality(name.orEmpty(), mediaUrl(value)) else null
                }
            }
            else -> emptyList()
        }
        val url = when (address) {
            is JsonPrimitive -> address.contentOrNull?.let(::mediaUrl)
            is JsonObject -> options.getOrNull(address.text("position").toIntOrNull() ?: 0)?.url
            else -> options.firstOrNull()?.url
        } ?: options.firstOrNull()?.url
        require(!url.isNullOrBlank()) { root.text("msg").ifBlank { "站点没有返回播放地址" } }
        val explicitParser = root.text("jx") == "1"
        val needsParsing = root.text("parse") == "1" || explicitParser
        return MediaRequest(
            url,
            (root["header"] ?: root["headers"]).headerMap(),
            needsParsing,
            options,
            explicitParser || needsParsing && prefix.isEmpty() && root.text("flag").ifBlank { flag } in parseFlags,
            format = root.text("format"),
            subtitles = root.array("subs").filterIsInstance<JsonObject>().mapNotNull { sub ->
                val address = sub.text("url").trim().takeIf(String::isNotEmpty) ?: return@mapNotNull null
                Subtitle(address, sub.text("name"), sub.text("lang"), sub.text("format"),
                    sub.text("flag").toIntOrNull() ?: 0)
            }.distinctBy(Subtitle::url),
            parserHint = prefix.takeIf { it.startsWith("json:") || it.startsWith("parse:") }.orEmpty(),
            clickScript = root.text("click"),
        )
    }

    private fun title(item: JsonObject, allowWithoutId: Boolean): Title? {
        val id = item.text("vod_id")
        val name = item.text("vod_name")
        val isFolder = item.text("vod_tag") == "folder" || item["cate"] is JsonObject
        if (id.isBlank() && (isFolder || !allowWithoutId || name.isBlank())) return null
        val lines = item.array("vodFlags").mapNotNull { value ->
            val flag = value as? JsonObject ?: return@mapNotNull null
            val structuredEpisodes = flag.array("episodes").mapIndexedNotNull { index, value ->
                val episode = value as? JsonObject ?: return@mapIndexedNotNull null
                val target = episode.text("url").takeIf(String::isNotBlank) ?: return@mapIndexedNotNull null
                Episode(episode.text("name").ifBlank { "第${index + 1} 集" }, target)
            }
            playLine(flag.text("flag"), structuredEpisodes.ifEmpty { episodes(flag.text("urls")) })
        }.ifEmpty {
            val flags = item.text("vod_play_from").split("$$$")
            item.text("vod_play_url").split("$$$").mapIndexedNotNull { index, stream ->
                playLine(flags.getOrNull(index).orEmpty(), episodes(stream))
            }
        }
        val poster = item.text("vod_pic").trim().ifEmpty { item.text("pic").trim() }
        return Title(id, name, item.text("vod_content"), item.text("vod_year"), lines,
            posterUrl = poster, remarks = item.text("vod_remarks"), type = item.text("type_name"), isFolder = isFolder)
    }

    internal fun episodes(stream: String): List<Episode> = stream.split('#').filter(String::isNotBlank)
        .mapIndexedNotNull { index, entry ->
            val id = entry.substringAfter('$', entry).takeIf(String::isNotBlank) ?: return@mapIndexedNotNull null
            val fallback = "第${index + 1} 集"
            Episode(entry.substringBefore('$', fallback).ifBlank { fallback }, id)
        }

    private fun playLine(flag: String, episodes: List<Episode>): PlayLine? =
        episodes.takeIf(List<Episode>::isNotEmpty)?.let { PlayLine(flag, it) }

    private fun String.isHttpUrl(): Boolean = startsWith("https://") || startsWith("http://")

    private fun JsonObject.checkError(cms: Boolean = false) {
        val code = text("code")
        if (code.isNotEmpty() && code !in setOf("0", "200") && !(cms && code == "1")) {
            throw IllegalArgumentException(text("msg").ifBlank { "站点返回错误 $code" })
        }
    }
}
