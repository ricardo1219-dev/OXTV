package com.znyh.muti.ox.tv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp

enum class OxGlyph { Home, Search, History, Settings, Add, Back, Play, Pause, Previous, Next, Fullscreen, Film, Chevron }

@Composable
fun OxIcon(glyph: OxGlyph, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) {
    Canvas(modifier.size(20.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val outline = Stroke(1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
                drawLine(color, Offset(x1, y1), Offset(x2, y2), outline.width, StrokeCap.Round)
            fun play(x: Float, mirrored: Boolean = false) {
                val direction = if (mirrored) -1 else 1
                val path = Path().apply {
                    moveTo(x, 5f)
                    lineTo(x + direction * 11, 12f)
                    lineTo(x, 19f)
                    close()
                }
                drawPath(path, color)
            }
            when (glyph) {
                OxGlyph.Home -> drawPath(Path().apply {
                    moveTo(3f, 11f)
                    lineTo(12f, 3.5f)
                    lineTo(21f, 11f)
                    lineTo(19f, 11f)
                    lineTo(19f, 20f)
                    lineTo(14.5f, 20f)
                    lineTo(14.5f, 15f)
                    lineTo(9.5f, 15f)
                    lineTo(9.5f, 20f)
                    lineTo(5f, 20f)
                    lineTo(5f, 11f)
                    close()
                }, color, style = outline)
                OxGlyph.Search -> {
                    drawCircle(color, 6f, Offset(10f, 10f), style = outline)
                    line(14.5f, 14.5f, 20f, 20f)
                }
                OxGlyph.History -> {
                    drawArc(color, -169f, 305f, false, Offset(4f, 4f), Size(16f, 16f), style = outline)
                    line(4f, 6f, 4f, 11f)
                    line(4f, 11f, 9f, 11f)
                    line(12f, 8f, 12f, 12f)
                    line(12f, 12f, 15f, 14f)
                }
                OxGlyph.Settings -> for ((y, x) in listOf(6f to 8f, 12f to 16f, 18f to 10f)) {
                    line(4f, y, x - 2, y)
                    line(x + 2, y, 20f, y)
                    drawCircle(color, 2f, Offset(x, y), style = outline)
                }
                OxGlyph.Add -> {
                    line(5f, 12f, 19f, 12f)
                    line(12f, 5f, 12f, 19f)
                }
                OxGlyph.Back -> {
                    line(5f, 12f, 20f, 12f)
                    line(5f, 12f, 11f, 6f)
                    line(5f, 12f, 11f, 18f)
                }
                OxGlyph.Play -> play(8f)
                OxGlyph.Pause -> {
                    drawRoundRect(color, Offset(7f, 5f), Size(3.5f, 14f), CornerRadius(1f))
                    drawRoundRect(color, Offset(13.5f, 5f), Size(3.5f, 14f), CornerRadius(1f))
                }
                OxGlyph.Previous -> { play(18f, mirrored = true); line(5f, 5f, 5f, 19f) }
                OxGlyph.Next -> { play(6f); line(19f, 5f, 19f, 19f) }
                OxGlyph.Fullscreen -> for (x in listOf(4f, 20f)) for (y in listOf(4f, 20f)) {
                    line(x, y, if (x == 4f) 9f else 15f, y)
                    line(x, y, x, if (y == 4f) 9f else 15f)
                }
                OxGlyph.Film -> {
                    drawRoundRect(color, Offset(3.5f, 4.5f), Size(17f, 15f), CornerRadius(2f), style = outline)
                    line(7.5f, 4.5f, 7.5f, 19.5f)
                    line(16.5f, 4.5f, 16.5f, 19.5f)
                    line(3.5f, 12f, 7.5f, 12f)
                    line(16.5f, 12f, 20.5f, 12f)
                }
                OxGlyph.Chevron -> {
                    line(6f, 9f, 12f, 15f)
                    line(12f, 15f, 18f, 9f)
                }
            }
        }
    }
}
