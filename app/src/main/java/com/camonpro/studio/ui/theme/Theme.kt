package com.camonpro.studio.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Accent = Color(0xFFF5C518)

private val CamonProColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF141410),
    secondary = Color(0xFF8AB4F8),
    onSecondary = Color(0xFF0B0B0D),
    background = Color(0xFF0B0B0D),
    onBackground = Color(0xFFF2F2F5),
    surface = Color(0xFF141417),
    onSurface = Color(0xFFF2F2F5),
    surfaceVariant = Color(0xFF232327),
    onSurfaceVariant = Color(0xFFC9C9CE),
    error = Color(0xFFFF5A5F),
    onError = Color(0xFF1A0507)
)

@Composable
fun CamonProTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = CamonProColors, content = content)
}
