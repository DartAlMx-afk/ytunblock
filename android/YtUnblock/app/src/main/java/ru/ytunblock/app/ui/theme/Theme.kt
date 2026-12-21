package ru.ytunblock.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Accent = Color(0xFFFF3D3D)
val Background = Color(0xFF0B0D10)
val SurfaceDark = Color(0xFF15181D)
val SurfaceElevated = Color(0xFF232323)
val TextPrimary = Color(0xFFF1F1F1)
val TextSecondary = Color(0xFFA8A8A8)
val Ok = Color(0xFF34D399)
val Warn = Color(0xFFF59E0B)

private val YtColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF5C1414),
    onPrimaryContainer = Color(0xFFFFD9D6),
    secondary = Color(0xFFB9B9B9),
    onSecondary = Color(0xFF101010),
    secondaryContainer = Color(0xFF2A2A2A),
    onSecondaryContainer = Color(0xFFEDEDED),
    tertiary = Color(0xFF7FB4FF),
    background = Background,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary,
    surfaceContainer = Color(0xFF1A1D22),
    surfaceContainerHigh = SurfaceElevated,
    outline = Color(0xFF3C4048),
    outlineVariant = Color(0xFF2A2E36),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF1A0000),
)

@Composable
fun YtTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = YtColors,
        typography = MaterialTheme.typography,
        content = content,
    )
}
