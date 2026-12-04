package com.znyh.muti.ox.tv.playback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.znyh.muti.ox.tv.ui.OxGlyph
import com.znyh.muti.ox.tv.ui.OxIcon

@Composable
fun PlaybackHistoryScreen(
    entries: List<PlaybackHistoryEntry>,
    privatePlayback: Boolean,
    setPrivatePlayback: (Boolean) -> Unit,
    resume: (PlaybackHistoryEntry) -> Unit,
    clear: () -> Unit,
    poster: @Composable (String, Modifier) -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("播放记录", style = MaterialTheme.typography.headlineMedium)
            if (entries.isNotEmpty()) Text("${entries.size} 条记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("无痕播放", style = MaterialTheme.typography.labelLarge)
        Switch(privatePlayback, setPrivatePlayback, Modifier.semantics { contentDescription = "无痕播放" })
        TextButton({ confirmClear = true }, enabled = entries.isNotEmpty()) { Text("清空记录") }
    }
    if (entries.isEmpty()) {
        Text("当前订阅没有播放记录。", color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("搜索片名、剧集或站点") }, leadingIcon = { OxIcon(OxGlyph.Search) },
            shape = MaterialTheme.shapes.extraLarge)
        val matching = remember(entries, filter) {
            val keyword = filter.trim()
            entries.filter { listOf(it.title, it.episodeName, it.siteName).any { text -> text.contains(keyword, ignoreCase = true) } }
        }
        if (matching.isEmpty()) Text("没有匹配的播放记录。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(matching) { entry -> HistoryRow(entry, poster) { resume(entry) } }
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("清空播放记录？") },
        text = { Text("将清空当前订阅的播放记录和续播进度。") },
        confirmButton = { TextButton({ clear(); confirmClear = false }) { Text("清空") } },
        dismissButton = { TextButton({ confirmClear = false }) { Text("取消") } },
    )
}

@Composable
private fun HistoryRow(entry: PlaybackHistoryEntry, poster: @Composable (String, Modifier) -> Unit, resume: () -> Unit) {
    val position = entry.progress.positionMillis.coerceAtLeast(0) / 1000
    val progress = if (entry.progress.completed) "已播完"
        else "${position / 60}:${(position % 60).toString().padStart(2, '0')}"
    val fraction = if (entry.progress.completed) 1f else
        (entry.progress.positionMillis.toFloat() / entry.progress.durationMillis.coerceAtLeast(1)).coerceIn(0f, 1f)
    Surface(onClick = resume, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            val posterUrl = entry.posterUrl
            if (posterUrl.isNullOrBlank()) OxIcon(OxGlyph.Play, color = MaterialTheme.colorScheme.primary)
            else poster(posterUrl, Modifier.size(40.dp, 60.dp).clip(MaterialTheme.shapes.small))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${entry.title} · ${entry.episodeName}", style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOf(entry.siteName, entry.key.line).filter(String::isNotBlank).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            }
            Text(progress, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
    }
}
