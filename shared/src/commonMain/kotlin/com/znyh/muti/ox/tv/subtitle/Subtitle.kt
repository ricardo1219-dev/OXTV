package com.znyh.muti.ox.tv.subtitle

data class Subtitle(
    val url: String,
    val name: String = "",
    val language: String = "",
    val format: String = "",
    val flag: Int = 0,
)

private val subtitleExtensions = setOf("srt", "ass", "ssa", "vtt")

fun isSubtitleFile(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in subtitleExtensions

fun matchingSubtitleNames(videoName: String, names: Collection<String>): List<String> {
    val video = videoName.substringBeforeLast('.').lowercase()
    val subtitles = names.filter(::isSubtitleFile)
    val matches = subtitles.filter {
        val subtitle = it.substringBeforeLast('.').lowercase()
        subtitle == video || subtitle.startsWith("$video.")
    }
    return matches.ifEmpty { subtitles }.sortedWith(
        compareBy<String> { !it.substringBeforeLast('.').equals(video, ignoreCase = true) }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it },
    )
}

fun preferredSubtitleIndex(subtitles: List<Subtitle>, languageTag: String): Int? {
    if (subtitles.any { it.flag != 0 }) {
        // FongMi follows Media3's DEFAULT (1) and FORCED (2) selection flags.
        return subtitles.indexOfFirst { it.flag and 3 != 0 }.takeIf { it >= 0 }
    }
    val language = languageTag.normalizedLanguage()
    return subtitles.indices.maxByOrNull { index ->
        val track = subtitles[index].language.normalizedLanguage()
        val primary = language.substringBefore('-')
        when {
            track.isEmpty() || track.substringBefore('-') != primary -> 0
            track == language -> 4
            primary == "zh" && track != "zh" && track.isTraditionalChinese() == language.isTraditionalChinese() -> 3
            primary != "zh" && (track.startsWith("$language-") || language.startsWith("$track-")) -> 3
            primary == "zh" && track != "zh" -> 1
            else -> 2
        }
    }
}

private fun String.normalizedLanguage() = trim().replace('_', '-').lowercase()

private fun String.isTraditionalChinese(): Boolean {
    val subtags = split('-')
    return "hant" in subtags || "hans" !in subtags && subtags.any { it in setOf("tw", "hk", "mo") }
}
