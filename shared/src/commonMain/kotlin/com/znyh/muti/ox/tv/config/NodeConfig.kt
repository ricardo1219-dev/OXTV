package com.znyh.muti.ox.tv.config

import io.ktor.http.decodeURLPart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object NodeConfig {
    fun isSource(url: String): Boolean = !url.startsWith("content://", ignoreCase = true) && runCatching {
        url.substringBefore('#').substringBefore('?').decodeURLPart()
            .substringAfterLast('/').equals("index.js.md5", ignoreCase = true)
    }.getOrDefault(false)

    fun decode(response: String): String {
        val root = jsonObject(response)
        val data = (root["data"] as? JsonObject) ?: root
        val video = requireNotNull(data["video"] as? JsonObject) { "Node /config 缺少 video 配置" }
        val sites = video.array("sites").mapNotNull { value ->
            val site = value as? JsonObject ?: return@mapNotNull null
            if (site.text("enable").lowercase() in setOf("false", "0")) return@mapNotNull null
            val api = site.text("api")
            val route = if (api.isNotBlank()) {
                val path = api.removePrefix("node:")
                if ("://" in path) path.substringAfter("://").substringAfter('/', "")
                else path
            } else {
                val key = site.text("key").removePrefix("nodejs_").takeIf(String::isNotBlank)
                    ?: return@mapNotNull null
                "/spider/$key/${site.text("type").ifBlank { "3" }}"
            }
            JsonObject(site + mapOf("type" to JsonPrimitive(3), "api" to JsonPrimitive("node:/" + route.trimStart('/'))))
        }
        return JsonObject(video + ("sites" to JsonArray(sites))).toString()
    }
}
