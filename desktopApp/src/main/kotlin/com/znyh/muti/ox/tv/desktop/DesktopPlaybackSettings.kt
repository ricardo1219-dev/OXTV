package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.playback.AdvancedPlaybackSettings
import com.znyh.muti.ox.tv.playback.AudioLayout
import com.znyh.muti.ox.tv.playback.AudioPreset
import com.znyh.muti.ox.tv.playback.PictureSize
import com.znyh.muti.ox.tv.playback.PlaybackAudioDevice
import com.znyh.muti.ox.tv.playback.PlaybackBuffer
import com.znyh.muti.ox.tv.playback.VideoDecoder
import com.znyh.muti.ox.tv.playback.VideoOutput
import com.znyh.muti.ox.tv.playback.VideoTuning
import com.znyh.muti.ox.tv.playback.audioBandFrequencies
import org.openani.mediamp.mpv.MPVHandle
import java.util.prefs.Preferences

internal fun AdvancedPlaybackSettings.mpvOptions(): Map<String, String> = mapOf(
    "hwdec" to if (decoder == VideoDecoder.Software) "no" else "auto",
    "keepaspect" to if (pictureSize == PictureSize.Fill) "no" else "yes",
    "panscan" to if (pictureSize == PictureSize.Crop) "1" else "0",
    "video-aspect-override" to when (pictureSize) {
        PictureSize.Wide -> "16:9"
        PictureSize.Standard -> "4:3"
        else -> "no"
    },
    "target-trc" to if (videoOutput == VideoOutput.Auto) "auto" else "srgb",
    "target-prim" to if (videoOutput == VideoOutput.Auto) "auto" else "bt.709",
    "tone-mapping" to if (videoOutput == VideoOutput.Auto) "auto" else "hable",
    "brightness" to video.brightness.toString(),
    "contrast" to video.contrast.toString(),
    "saturation" to video.saturation.toString(),
    "gamma" to video.gamma.toString(),
    "hue" to video.hue.toString(),
    "sharpen" to video.sharpness.toString(),
    "audio-device" to audioDevice,
    "audio-channels" to when (audioLayout) {
        AudioLayout.Auto -> "auto-safe"
        AudioLayout.Stereo -> "stereo"
        AudioLayout.Mono -> "mono"
    },
    "audio-spdif" to if (passthrough) "ac3,eac3,dts,dts-hd,truehd" else "",
    "af" to if (passthrough) "" else equalizerFilter(audioGains),
    "cache-secs" to buffer.seconds.toString(),
    "demuxer-max-bytes" to "${buffer.memoryMiB}MiB",
)

private fun equalizerFilter(gains: List<Int>): String {
    if (gains.none { it != 0 }) return ""
    val filters = buildList {
        // Keep the high bands usable on low sample rate tracks and reserve FongMi's EQ headroom.
        add("aresample=sample_rate=48000")
        val peak = gains.max().coerceAtLeast(0)
        if (peak > 0) add("volume=volume=${-peak / 100.0}dB")
        for ((frequency, gain) in audioBandFrequencies.zip(gains)) {
            if (gain != 0) add("equalizer=f=$frequency:t=o:w=1:g=${gain / 100.0}")
        }
        add("alimiter=limit=0.98:level=false:latency=true")
    }
    return filters.joinToString(",", prefix = "lavfi=[", postfix = "]")
}

internal fun MPVHandle.applyPlaybackSettings(next: AdvancedPlaybackSettings, previous: AdvancedPlaybackSettings): Boolean {
    val previousOptions = previous.mpvOptions()
    val changed = next.mpvOptions().filter { (name, value) -> previousOptions[name] != value }
    // Rebuild the current audio decoder when changing between PCM and bitstream.
    val audioTrack = if (next.passthrough != previous.passthrough) getPropertyInt("aid").takeIf { it > 0 } else null
    if (audioTrack != null && !setPropertyString("aid", "no")) return false
    fun set(name: String, value: String): Boolean =
        if (name == "af") command("af", "set", value) else setPropertyString(name, value)
    try {
        val applied = mutableListOf<String>()
        for ((name, value) in changed) {
            if (!set(name, value)) {
                applied.asReversed().forEach { set(it, previousOptions.getValue(it)) }
                return false
            }
            applied.add(name)
        }
        return true
    } finally {
        if (audioTrack != null) setPropertyInt("aid", audioTrack)
    }
}

internal fun MPVHandle.playbackAudioDevices(): List<PlaybackAudioDevice> =
    listOf(PlaybackAudioDevice("auto", "系统默认")) + (0 until getPropertyInt("audio-device-list/count")).mapNotNull { index ->
        val path = "audio-device-list/$index"
        val id = getPropertyString("$path/name")?.takeUnless { it.isBlank() || it == "auto" } ?: return@mapNotNull null
        PlaybackAudioDevice(id, getPropertyString("$path/description").orEmpty().ifBlank { id })
    }

internal fun Preferences.readAdvancedPlaybackSettings(): AdvancedPlaybackSettings {
    val defaults = AdvancedPlaybackSettings()
    val gains = get("audioGains", "").split(',').mapNotNull { it.toIntOrNull()?.coerceIn(-1200, 1200) }
    return AdvancedPlaybackSettings(
        decoder = setting("decoder", defaults.decoder),
        pictureSize = setting("pictureSize", defaults.pictureSize),
        videoOutput = setting("videoOutput", defaults.videoOutput),
        audioDevice = get("audioDevice", defaults.audioDevice),
        audioLayout = setting("audioLayout", defaults.audioLayout),
        passthrough = getBoolean("passthrough", defaults.passthrough),
        buffer = setting("buffer", defaults.buffer),
        audioGains = gains.takeIf { it.size == audioBandFrequencies.size } ?: AudioPreset.Flat.gains,
        video = VideoTuning(
            brightness = getInt("brightness", 0).coerceIn(-100, 100),
            contrast = getInt("contrast", 0).coerceIn(-100, 100),
            saturation = getInt("saturation", 0).coerceIn(-100, 100),
            gamma = getInt("gamma", 0).coerceIn(-100, 100),
            hue = getInt("hue", 0).coerceIn(-100, 100),
            sharpness = getFloat("sharpness", 0f).takeIf { it in 0f..1f } ?: 0f,
        ),
    )
}

private inline fun <reified T : Enum<T>> Preferences.setting(key: String, default: T): T {
    val name = get(key, default.name)
    return enumValues<T>().firstOrNull { it.name == name } ?: default
}

internal fun Preferences.writeAdvancedPlaybackSettings(settings: AdvancedPlaybackSettings) {
    put("decoder", settings.decoder.name)
    put("pictureSize", settings.pictureSize.name)
    put("videoOutput", settings.videoOutput.name)
    put("audioDevice", settings.audioDevice)
    put("audioLayout", settings.audioLayout.name)
    putBoolean("passthrough", settings.passthrough)
    put("buffer", settings.buffer.name)
    put("audioGains", settings.audioGains.joinToString(","))
    putInt("brightness", settings.video.brightness)
    putInt("contrast", settings.video.contrast)
    putInt("saturation", settings.video.saturation)
    putInt("gamma", settings.video.gamma)
    putInt("hue", settings.video.hue)
    putFloat("sharpness", settings.video.sharpness)
}
