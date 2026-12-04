package com.znyh.muti.ox.tv.playback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedPlaybackPanel(
    settings: AdvancedPlaybackSettings,
    devices: List<PlaybackAudioDevice>,
    audioDelayMs: Int,
    decoderStatus: String?,
    audioFormat: String?,
    nativeHdrSupported: Boolean,
    error: String?,
    change: (AdvancedPlaybackSettings) -> Unit,
    changeAudioDelay: (Int) -> Unit,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(0) }
    Surface(modifier, shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("高级音画", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(close) { Text("完成") }
            }
            PrimaryTabRow(tab) {
                listOf("画面", "声音", "输出与缓冲").forEachIndexed { index, title ->
                    Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
                }
            }
            error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
            val scroll = key(tab) { rememberScrollState() }
            Column(
                Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (tab) {
                    0 -> PictureControls(settings, change)
                    1 -> AudioControls(settings, audioDelayMs, change, changeAudioDelay)
                    else -> OutputControls(settings, devices, decoderStatus, audioFormat, nativeHdrSupported, change)
                }
            }
        }
    }
}

@Composable
private fun PictureControls(settings: AdvancedPlaybackSettings, change: (AdvancedPlaybackSettings) -> Unit) {
    val video = settings.video
    Choice("画面比例", settings.pictureSize.label, PictureSize.entries.map { it to it.label }) { change(settings.copy(pictureSize = it)) }
    val preset = VideoPreset.entries.firstOrNull { it.tuning == video }
    Choice("画质预设", preset?.label ?: "自定义", VideoPreset.entries.map { it to it.label }) { change(settings.copy(video = it.tuning)) }
    TuningSlider("亮度", video.brightness, -100..100) { change(settings.copy(video = video.copy(brightness = it))) }
    TuningSlider("对比度", video.contrast, -100..100) { change(settings.copy(video = video.copy(contrast = it))) }
    TuningSlider("饱和度", video.saturation, -100..100) { change(settings.copy(video = video.copy(saturation = it))) }
    TuningSlider("伽马", video.gamma, -100..100) { change(settings.copy(video = video.copy(gamma = it))) }
    TuningSlider("色相", video.hue, -100..100) { change(settings.copy(video = video.copy(hue = it))) }
    TuningSlider("锐度", (video.sharpness * 100).roundToInt(), 0..100) { change(settings.copy(video = video.copy(sharpness = it / 100f))) }
}

@Composable
private fun AudioControls(
    settings: AdvancedPlaybackSettings,
    delay: Int,
    change: (AdvancedPlaybackSettings) -> Unit,
    changeDelay: (Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("音轨偏移  ${delay / 1000.0} 秒", Modifier.weight(1f))
        TextButton({ changeDelay((delay - AudioDelayStepMs).coerceAtLeast(-MaxAudioDelayMs)) },
            Modifier.semantics { contentDescription = "声音提前 0.1 秒" }, enabled = delay > -MaxAudioDelayMs) { Text("−") }
        TextButton({ changeDelay((delay + AudioDelayStepMs).coerceAtMost(MaxAudioDelayMs)) },
            Modifier.semantics { contentDescription = "声音延后 0.1 秒" }, enabled = delay < MaxAudioDelayMs) { Text("+") }
        TextButton({ changeDelay(0) }, enabled = delay != 0) { Text("重置") }
    }
    TuningSlider("偏移", delay / AudioDelayStepMs, -100..100, display = { "${it / 10.0} 秒" }) { changeDelay(it * AudioDelayStepMs) }
    if (settings.passthrough) {
        Text("请求音频直通时暂停均衡器", style = MaterialTheme.typography.bodySmall)
        return
    }
    val preset = AudioPreset.entries.firstOrNull { it.gains == settings.audioGains }
    Choice("均衡器预设", preset?.label ?: "自定义", AudioPreset.entries.map { it to it.label }) { change(settings.copy(audioGains = it.gains)) }
    audioBandFrequencies.forEachIndexed { index, hz ->
        val label = if (hz >= 1000) "${hz / 1000} kHz" else "$hz Hz"
        TuningSlider(label, settings.audioGains[index], -1200..1200, step = 20, display = { "${it / 100.0} dB" }) { gain ->
            val gains = settings.audioGains.toMutableList().apply { this[index] = gain }
            change(settings.copy(audioGains = gains))
        }
    }
}

@Composable
private fun OutputControls(
    settings: AdvancedPlaybackSettings,
    devices: List<PlaybackAudioDevice>,
    decoderStatus: String?,
    audioFormat: String?,
    nativeHdrSupported: Boolean,
    change: (AdvancedPlaybackSettings) -> Unit,
) {
    Choice("解码模式", settings.decoder.label, VideoDecoder.entries.map { it to it.label }) { change(settings.copy(decoder = it)) }
    decoderStatus?.let { Text("当前解码 · $it", style = MaterialTheme.typography.bodySmall) }
    val videoOutputs = VideoOutput.entries.filter { it != VideoOutput.NativeHdr || nativeHdrSupported }
    Choice("HDR 色彩输出", settings.videoOutput.label, videoOutputs.map { it to it.label }) { change(settings.copy(videoOutput = it)) }
    Choice("音频设备", devices.firstOrNull { it.id == settings.audioDevice }?.name ?: "设备不可用",
        devices.map { it.id to it.name }) { change(settings.copy(audioDevice = it)) }
    Choice("声道", settings.audioLayout.label, AudioLayout.entries.map { it to it.label }) { change(settings.copy(audioLayout = it)) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("音频直通（设备支持时）", Modifier.weight(1f))
        Switch(settings.passthrough, { change(settings.copy(passthrough = it)) },
            Modifier.semantics { contentDescription = "音频直通" })
    }
    audioFormat?.let { Text("当前音频输出 · $it", style = MaterialTheme.typography.bodySmall) }
    Choice("读取缓冲", settings.buffer.label, PlaybackBuffer.entries.map { it to it.label }) { change(settings.copy(buffer = it)) }
}

@Composable
private fun <T> Choice(label: String, current: String, values: List<Pair<T, String>>, change: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Box(Modifier.weight(1.4f), contentAlignment = Alignment.CenterEnd) {
            TextButton({ open = true }, Modifier.semantics { contentDescription = "$label $current" }) {
                Text(current, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(open, { open = false }, Modifier.heightIn(max = 280.dp)) {
                for ((value, name) in values) DropdownMenuItem(
                    text = { Text(if (name == current) "✓ $name" else name) },
                    onClick = { open = false; change(value) },
                )
            }
        }
    }
}

@Composable
private fun TuningSlider(
    label: String, value: Int, range: IntRange, step: Int = 1, display: (Int) -> String = Int::toString,
    change: (Int) -> Unit,
) {
    var draft by remember(value) { mutableStateOf(value) }
    Column {
        Text("$label  ${display(draft)}")
        Slider(
            value = draft.toFloat(),
            onValueChange = { draft = (it / step).roundToInt() * step },
            onValueChangeFinished = {
                val requested = draft
                draft = value
                change(requested)
            },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}
