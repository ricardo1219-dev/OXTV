package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.subtitle.SecondarySubtitle
import com.znyh.muti.ox.tv.subtitle.SubtitleAppearance
import com.znyh.muti.ox.tv.subtitle.SubtitleBackground
import com.znyh.muti.ox.tv.subtitle.SubtitleColor
import com.znyh.muti.ox.tv.subtitle.SubtitleOffsets
import com.znyh.muti.ox.tv.subtitle.SubtitleTrack
import com.znyh.muti.ox.tv.subtitle.SubtitleTrackState
import org.openani.mediamp.mpv.MPVHandle
import java.util.prefs.Preferences

internal fun MPVHandle.applySubtitleAppearance(appearance: SubtitleAppearance, previous: SubtitleAppearance? = null) {
    val previousOptions = previous?.mpvOptions().orEmpty()
    for ((name, value) in appearance.mpvOptions()) {
        if (previousOptions[name] != value) setPropertyString(name, value)
    }
}

private fun SubtitleAppearance.mpvOptions(): Map<String, String> {
    val background = if (customStyle) background else SubtitleBackground.Clear
    return mapOf(
        "sub-ass-override" to if (customStyle) "force" else "scale",
        "secondary-sub-ass-override" to if (customStyle) "force" else "strip",
        "sub-font" to fontFamily.ifBlank { "sans-serif" },
        "sub-scale" to scale.toString(),
        "sub-pos" to primaryPosition.toString(),
        "secondary-sub-pos" to secondaryPosition.toString(),
        "sub-color" to (if (customStyle) color else SubtitleColor.White).argb.mpvColor(),
        "sub-back-color" to background.argb.mpvColor(),
        "sub-border-style" to if (background == SubtitleBackground.Clear) "outline-and-shadow" else "background-box",
        "sub-outline-size" to (if (customStyle) outline else SubtitleAppearance().outline).toString(),
    )
}

private fun Long.mpvColor(): String = "#" + toString(16).padStart(8, '0')

internal fun MPVHandle.applySubtitleOffsets(offsets: SubtitleOffsets) {
    setPropertyDouble("sub-delay", offsets.primaryMs / 1000.0)
    setPropertyDouble("secondary-sub-delay", offsets.secondaryMs / 1000.0)
}

internal fun MPVHandle.subtitleTrackState(): SubtitleTrackState {
    val tracks = (0 until getPropertyInt("track-list/count")).mapNotNull { index ->
        val path = "track-list/$index"
        if (getPropertyString("$path/type") != "sub") return@mapNotNull null
        val id = getPropertyInt("$path/id")
        val title = getPropertyString("$path/title").orEmpty().ifBlank {
            getPropertyString("$path/lang").orEmpty().ifBlank { "轨道 $id" }
        }
        SubtitleTrack(id, title)
    }
    val selected = when (val mode = getPropertyString("options/secondary-sid")) {
        "auto" -> SecondarySubtitle.Automatic
        else -> mode?.toIntOrNull()?.takeIf { it > 0 }?.let(SecondarySubtitle::Track) ?: SecondarySubtitle.Off
    }
    return SubtitleTrackState(
        tracks = tracks,
        primaryId = getPropertyInt("sid").takeIf { it > 0 },
        secondaryId = getPropertyInt("secondary-sid").takeIf { it > 0 },
        secondary = selected,
    )
}

internal fun MPVHandle.selectSecondarySubtitle(selection: SecondarySubtitle): SubtitleTrackState {
    when (selection) {
        SecondarySubtitle.Off -> setPropertyString("secondary-sid", "no")
        SecondarySubtitle.Automatic -> {
            setPropertyString("secondary-sid", "auto")
            val state = subtitleTrackState()
            if (state.secondaryId == null) {
                // Tracks without a language or default flag may not be picked by libmpv.
                state.tracks.firstOrNull { it.id != state.primaryId }?.let { setPropertyInt("secondary-sid", it.id) }
            }
            return subtitleTrackState().copy(secondary = SecondarySubtitle.Automatic)
        }
        is SecondarySubtitle.Track -> {
            if (getPropertyInt("sid") != selection.id) setPropertyInt("secondary-sid", selection.id)
        }
    }
    return subtitleTrackState()
}

internal fun Preferences.readSubtitleAppearance(): SubtitleAppearance {
    val defaults = SubtitleAppearance()
    return SubtitleAppearance(
        customStyle = getBoolean("customStyle", defaults.customStyle),
        fontFamily = get("fontFamily", defaults.fontFamily),
        scale = getFloat("scale", defaults.scale).takeIf { it in 0.5f..4f } ?: defaults.scale,
        primaryPosition = getInt("primaryPosition", defaults.primaryPosition).coerceIn(0, 100),
        secondaryPosition = getInt("secondaryPosition", defaults.secondaryPosition).coerceIn(0, 100),
        color = SubtitleColor.entries.firstOrNull { it.name == get("color", "") } ?: defaults.color,
        background = SubtitleBackground.entries.firstOrNull { it.name == get("background", "") } ?: defaults.background,
        outline = getFloat("outline", defaults.outline).takeIf { it in 0f..6f } ?: defaults.outline,
    )
}

internal fun Preferences.writeSubtitleAppearance(appearance: SubtitleAppearance, previous: SubtitleAppearance) {
    if (appearance.customStyle != previous.customStyle) putBoolean("customStyle", appearance.customStyle)
    if (appearance.fontFamily != previous.fontFamily) put("fontFamily", appearance.fontFamily)
    if (appearance.scale != previous.scale) putFloat("scale", appearance.scale)
    if (appearance.primaryPosition != previous.primaryPosition) putInt("primaryPosition", appearance.primaryPosition)
    if (appearance.secondaryPosition != previous.secondaryPosition) putInt("secondaryPosition", appearance.secondaryPosition)
    if (appearance.color != previous.color) put("color", appearance.color.name)
    if (appearance.background != previous.background) put("background", appearance.background.name)
    if (appearance.outline != previous.outline) putFloat("outline", appearance.outline)
}
