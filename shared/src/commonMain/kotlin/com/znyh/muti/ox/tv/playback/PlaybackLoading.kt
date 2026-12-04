package com.znyh.muti.ox.tv.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
fun PlaybackLoading(bytesPerSecond: Long? = null) {
    val speed = bytesPerSecond?.takeIf { it >= 0 }
    val label = when {
        speed == null -> "加载中"
        speed < 1_000_000 -> "${speed / 1_000} KB/s"
        else -> "${speed / 1_000_000}.${speed / 100_000 % 10} MB/s"
    }
    Box(
        Modifier.size(100.dp).background(Color.Black.copy(alpha = 0.72f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 3.dp)
        Text(label, color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}
