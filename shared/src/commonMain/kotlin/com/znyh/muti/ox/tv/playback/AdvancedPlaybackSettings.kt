package com.znyh.muti.ox.tv.playback

enum class VideoDecoder(val label: String) {
    Auto("硬解优先"), Software("软件解码"),
}

enum class PictureSize(val label: String) {
    Original("原始"), Fill("填充"), Crop("裁剪"), Wide("16:9"), Standard("4:3"),
}

enum class VideoOutput(val label: String) {
    Auto("自动"), Sdr("映射到 SDR"), NativeHdr("原生 HDR"),
}

enum class AudioLayout(val label: String) {
    Auto("自动"), Stereo("立体声"), Mono("单声道"),
}

enum class PlaybackBuffer(val label: String, val memoryMiB: Int, val seconds: Int) {
    Default("默认 · 64 MiB", 64, 3_600_000),
    Small("低延迟 · 32 MiB / 15 秒", 32, 15),
    Large("更大缓冲 · 128 MiB / 60 秒", 128, 60),
    Largest("最大缓冲 · 256 MiB / 120 秒", 256, 120),
}

data class VideoTuning(
    val brightness: Int = 0,
    val contrast: Int = 0,
    val saturation: Int = 0,
    val gamma: Int = 0,
    val hue: Int = 0,
    val sharpness: Float = 0f,
)

// Values use the same libmpv units as FongMi's MpvVideoEffectController.
enum class VideoPreset(val label: String, val tuning: VideoTuning) {
    Original("原始", VideoTuning()),
    Natural("自然", VideoTuning(contrast = 2, saturation = 2, sharpness = 0.04f)),
    Vivid("鲜艳", VideoTuning(brightness = 1, contrast = 12, saturation = 26, sharpness = 0.14f)),
    Clear("清晰", VideoTuning(contrast = 12, saturation = 4, sharpness = 0.36f)),
    Bright("明亮", VideoTuning(brightness = 1, contrast = 5, saturation = 4, sharpness = 0.04f)),
    Cinema("影院", VideoTuning(brightness = -3, contrast = 14, saturation = 4, gamma = -1, sharpness = 0.03f)),
    Soft("柔和", VideoTuning(brightness = 1, contrast = -6, saturation = -5, gamma = 1)),
    Anime("动漫", VideoTuning(brightness = 2, contrast = 10, saturation = 24, sharpness = 0.28f)),
    Sport("体育", VideoTuning(brightness = 2, contrast = 14, saturation = 12, sharpness = 0.24f)),
    Game("游戏", VideoTuning(brightness = 2, contrast = 14, saturation = 8, sharpness = 0.30f)),
}

val audioBandFrequencies = listOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

// FongMi's standard ten bands, with gains in hundredths of a decibel.
enum class AudioPreset(val label: String, val gains: List<Int>) {
    Flat("平直", List(audioBandFrequencies.size) { 0 }),
    Natural("自然", listOf(80, 80, 80, 40, 0, 0, 80, 80, 60, 60)),
    Vocal("人声", listOf(-180, -180, -180, -80, -80, 140, 340, 340, 100, 100)),
    Cinema("影院", listOf(460, 460, 220, 220, -80, -80, -80, 180, 300, 300)),
    Bass("低音增强", listOf(600, 600, 460, 460, 180, -120, -120, -40, -40, -40)),
    Treble("高音增强", listOf(-180, -180, -180, -80, -80, 60, 60, 340, 520, 520)),
    Pop("流行", listOf(260, 260, 260, 100, 80, 80, 280, 280, 220, 220)),
    Rock("摇滚", listOf(380, 380, 380, 140, 140, 60, 60, 340, 260, 260)),
    Dance("舞曲", listOf(560, 560, 400, 400, -160, -160, 220, 220, 400, 400)),
    Electronic("电子", listOf(440, 440, 140, 140, -120, -120, -120, 280, 520, 520)),
    Hiphop("嘻哈", listOf(600, 600, 340, 340, -100, -100, 120, 120, 220, 220)),
    Jazz("爵士", listOf(140, 140, 160, 160, 120, 120, 260, 260, 140, 140)),
    Classical("古典", listOf(40, 40, 40, 100, 100, 140, 140, 220, 220, 100)),
}

data class AdvancedPlaybackSettings(
    val decoder: VideoDecoder = VideoDecoder.Auto,
    val pictureSize: PictureSize = PictureSize.Original,
    val videoOutput: VideoOutput = VideoOutput.Auto,
    val audioDevice: String = "auto",
    val audioLayout: AudioLayout = AudioLayout.Auto,
    val passthrough: Boolean = false,
    val buffer: PlaybackBuffer = PlaybackBuffer.Default,
    val audioGains: List<Int> = AudioPreset.Flat.gains,
    val video: VideoTuning = VideoTuning(),
)

data class PlaybackAudioDevice(val id: String, val name: String)

const val MaxAudioDelayMs = 10_000
const val AudioDelayStepMs = 100
