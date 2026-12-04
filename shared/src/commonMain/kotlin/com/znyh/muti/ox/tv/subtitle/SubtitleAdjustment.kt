package com.znyh.muti.ox.tv.subtitle

enum class SubtitleColor(val label: String, val argb: Long) {
    White("白色", 0xFFFFFFFF), Yellow("黄色", 0xFFFFFF00), Cyan("青色", 0xFF00E5FF), Green("绿色", 0xFF76FF03),
}

enum class SubtitleBackground(val label: String, val argb: Long) {
    Clear("透明", 0), Dim("半透明黑", 0x66000000), Dark("深黑", 0xCC000000),
}

data class SubtitleAppearance(
    val customStyle: Boolean = false,
    val fontFamily: String = "",
    val scale: Float = 1f,
    val primaryPosition: Int = 100,
    val secondaryPosition: Int = 10,
    val color: SubtitleColor = SubtitleColor.White,
    val background: SubtitleBackground = SubtitleBackground.Clear,
    val outline: Float = 1.65f,
)

data class SubtitleOffsets(val primaryMs: Int = 0, val secondaryMs: Int = 0) {
    fun adjust(valueMs: Int, secondary: Boolean, linked: Boolean): SubtitleOffsets? {
        val delta = valueMs.toLong() - if (secondary) secondaryMs else primaryMs
        val primary = primaryMs + if (!secondary || linked) delta else 0L
        val other = secondaryMs + if (secondary || linked) delta else 0L
        if (primary !in -MaxOffsetMs..MaxOffsetMs || other !in -MaxOffsetMs..MaxOffsetMs) return null
        return SubtitleOffsets(primary.toInt(), other.toInt())
    }

    companion object {
        const val MaxOffsetMs = 300_000
        const val StepMs = 100
    }
}

data class SubtitleTrack(val id: Int, val title: String)

sealed interface SecondarySubtitle {
    data object Off : SecondarySubtitle
    data object Automatic : SecondarySubtitle
    data class Track(val id: Int) : SecondarySubtitle
}

data class SubtitleTrackState(
    val tracks: List<SubtitleTrack> = emptyList(),
    val primaryId: Int? = null,
    val secondaryId: Int? = null,
    val secondary: SecondarySubtitle = SecondarySubtitle.Off,
)
