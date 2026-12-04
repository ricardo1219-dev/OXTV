package com.znyh.muti.ox.tv.subtitle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun SubtitleAdjustmentPanel(
    appearance: SubtitleAppearance,
    fonts: List<String>,
    tracks: SubtitleTrackState,
    offsets: SubtitleOffsets,
    linked: Boolean,
    timingError: Boolean,
    changeAppearance: (SubtitleAppearance) -> Unit,
    changeSecondary: (SecondarySubtitle) -> Unit,
    changeOffset: (valueMs: Int, secondary: Boolean) -> Unit,
    changeLinked: (Boolean) -> Unit,
    resetOffsets: () -> Unit,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier, shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 8.dp) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("字幕调整", style = MaterialTheme.typography.titleMedium)
                TextButton(close) { Text("完成") }
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val autoTitle = tracks.tracks.firstOrNull { it.id == tracks.secondaryId }
                    ?.takeIf { tracks.secondary == SecondarySubtitle.Automatic }?.let { "自动 · ${it.title}" } ?: "自动"
                val secondaryOptions = listOf(
                    SecondarySubtitle.Off to "关闭",
                    SecondarySubtitle.Automatic to autoTitle,
                ) + tracks.tracks.filterNot { it.id == tracks.primaryId }
                    .map { SecondarySubtitle.Track(it.id) to it.title }
                SubtitleChoice("第二字幕", tracks.secondary, secondaryOptions, changeSecondary)
                if (tracks.secondaryId != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("联动偏移")
                        Switch(linked, changeLinked, Modifier.semantics { contentDescription = "联动主字幕和第二字幕偏移" })
                    }
                }
                SubtitleOffsetField("主字幕偏移", offsets.primaryMs) { changeOffset(it, false) }
                if (tracks.secondaryId != null) {
                    SubtitleOffsetField("第二字幕偏移", offsets.secondaryMs) { changeOffset(it, true) }
                }
                if (timingError) Text("字幕偏移须在 ±300 秒内", color = MaterialTheme.colorScheme.error)
                TextButton(resetOffsets) { Text("重置时间偏移") }

                HorizontalDivider()
                SubtitleChoice("样式", appearance.customStyle, listOf(false to "原始", true to "自定义"),
                    { changeAppearance(appearance.copy(customStyle = it)) })
                val fontOptions = remember(fonts) { listOf("" to "系统默认") + fonts.map { it to it } }
                SubtitleChoice("字体", appearance.fontFamily, fontOptions,
                    { changeAppearance(appearance.copy(fontFamily = it)) })
                SubtitleSlider("字号", appearance.scale, 0.5f..4f, "${(appearance.scale * 100).roundToInt()}%") {
                    changeAppearance(appearance.copy(scale = (it * 10).roundToInt() / 10f))
                }
                SubtitleSlider("主字幕位置", appearance.primaryPosition.toFloat(), 0f..100f, "${appearance.primaryPosition}%") {
                    changeAppearance(appearance.copy(primaryPosition = it.roundToInt()))
                }
                SubtitleSlider("第二字幕位置", appearance.secondaryPosition.toFloat(), 0f..100f, "${appearance.secondaryPosition}%") {
                    changeAppearance(appearance.copy(secondaryPosition = it.roundToInt()))
                }
                if (appearance.customStyle) {
                    SubtitleChoice("文字颜色", appearance.color, SubtitleColor.entries.map { it to it.label },
                        { changeAppearance(appearance.copy(color = it)) })
                    SubtitleChoice("背景", appearance.background, SubtitleBackground.entries.map { it to it.label },
                        { changeAppearance(appearance.copy(background = it)) })
                    SubtitleSlider("描边", appearance.outline, 0f..6f, appearance.outline.toString()) {
                        changeAppearance(appearance.copy(outline = (it * 10).roundToInt() / 10f))
                    }
                }
                TextButton({ changeAppearance(SubtitleAppearance()) }) { Text("恢复默认外观") }
            }
        }
    }
}

@Composable
private fun <T> SubtitleChoice(label: String, selected: T, options: List<Pair<T, String>>, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, Modifier.weight(1f))
        Box {
            val current = options.firstOrNull { it.first == selected }?.second ?: selected.toString()
            TextButton({ expanded = true }, Modifier.semantics { contentDescription = "$label $current" }) { Text(current) }
            DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = 280.dp)) {
                options.forEach { (value, title) ->
                    DropdownMenuItem({ Text(if (value == selected) "✓ $title" else title) }, {
                        expanded = false
                        choose(value)
                    })
                }
            }
        }
    }
}

@Composable
private fun SubtitleSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, display: String, change: (Float) -> Unit) {
    Column {
        Text("$label $display")
        Slider(value, change, Modifier.semantics { contentDescription = label }, valueRange = range)
    }
}

@Composable
private fun SubtitleOffsetField(label: String, value: Int, change: (Int) -> Unit) {
    var input by remember(value) { mutableStateOf((value / 1000.0).toString()) }
    val milliseconds = input.trim().replace(',', '.').toDoubleOrNull()
        ?.takeIf { it in -300.0..300.0 }?.let { (it * 1000).roundToInt() }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton({ change(value - SubtitleOffsets.StepMs) }, Modifier.semantics { contentDescription = "$label 提前 0.1 秒" }) {
            Text("−")
        }
        OutlinedTextField(input, { input = it }, Modifier.weight(1f), label = { Text("$label（秒）") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        TextButton({ change(value + SubtitleOffsets.StepMs) }, Modifier.semantics { contentDescription = "$label 延后 0.1 秒" }) {
            Text("+")
        }
        TextButton({ milliseconds?.let(change) }, enabled = milliseconds != null && milliseconds != value) { Text("应用") }
    }
}
