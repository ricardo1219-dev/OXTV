package com.znyh.muti.ox.tv.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val colors = darkColorScheme(
    primary = Color(0xFF94C395),
    onPrimary = Color(0xFF102817),
    primaryContainer = Color(0xFF273D2A),
    onPrimaryContainer = Color(0xFFD1E9CC),
    secondary = Color(0xFFB4C8AA),
    secondaryContainer = Color(0xFF2B3828),
    onSecondaryContainer = Color(0xFFD4E5CC),
    background = Color(0xFF10150E),
    onBackground = Color(0xFFE5EBE0),
    surface = Color(0xFF151B13),
    onSurface = Color(0xFFE5EBE0),
    onSurfaceVariant = Color(0xFFB0BBAB),
    surfaceVariant = Color(0xFF273026),
    surfaceContainerLow = Color(0xFF1A2118),
    surfaceContainer = Color(0xFF1E261C),
    surfaceContainerHigh = Color(0xFF263024),
    outline = Color(0xFF707E6D),
    outlineVariant = Color(0xFF354233),
)

private val base = Typography()
private val typography = base.copy(
    headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold),
    headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.Bold),
    headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold),
    titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
)

@Composable
fun OxTheme(content: @Composable () -> Unit) {
    MaterialTheme(colors, shapes = Shapes(
        small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(18.dp), extraLarge = RoundedCornerShape(24.dp),
    ), typography = typography, content = content)
}
