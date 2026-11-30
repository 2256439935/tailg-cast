package com.tailg.cast.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

private val TailgBlue = Color(0xFF1D4ED8)
private val TailgBlueDark = Color(0xFF8AB4FF)

@Immutable
data class TailgSemanticColors(
    val ok: Color,
    val okText: Color,
    val okContainer: Color,
    val warn: Color,
    val warnText: Color,
    val warnContainer: Color,
    val bad: Color,
    val badText: Color,
    val badContainer: Color,
    val mutedDot: Color,
    val isDark: Boolean,
)

private val LightSemanticColors = TailgSemanticColors(
    ok = Color(0xFF16A34A),
    okText = Color(0xFF15803D),
    okContainer = Color(0xFF16A34A).copy(alpha = 0.13f),
    warn = Color(0xFFD97706),
    warnText = Color(0xFFB45309),
    warnContainer = Color(0xFFD97706).copy(alpha = 0.14f),
    bad = Color(0xFFDC2626),
    badText = Color(0xFFB91C1C),
    badContainer = Color(0xFFDC2626).copy(alpha = 0.13f),
    mutedDot = Color(0xFF94A3B8),
    isDark = false,
)

private val DarkSemanticColors = TailgSemanticColors(
    ok = Color(0xFF4ADE80),
    okText = Color(0xFF4ADE80),
    okContainer = Color(0xFF22C55E).copy(alpha = 0.18f),
    warn = Color(0xFFFBBF24),
    warnText = Color(0xFFFBBF24),
    warnContainer = Color(0xFFF59E0B).copy(alpha = 0.18f),
    bad = Color(0xFFF87171),
    badText = Color(0xFFF87171),
    badContainer = Color(0xFFEF4444).copy(alpha = 0.18f),
    mutedDot = Color(0xFF475569),
    isDark = true,
)

val LocalTailgColors = staticCompositionLocalOf { LightSemanticColors }

object TailgTheme {
    val colors: TailgSemanticColors
        @Composable get() = LocalTailgColors.current
}

private val LightColors = lightColorScheme(
    primary = TailgBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBE6FF),
    onPrimaryContainer = Color(0xFF0A1D4A),
    secondary = Color(0xFF475569),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE6FA),
    onSecondaryContainer = Color(0xFF0F172A),
    tertiary = Color(0xFF0F766E),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFD1FAE5),
    onTertiaryContainer = Color(0xFF064E3B),
    background = Color(0xFFF3F5FA),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFECEFF6),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F9FC),
    surfaceContainer = Color(0xFFEEF2F8),
    surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE2E8F0),
    outline = Color(0xFF94A3B8),
    outlineVariant = Color(0xFFD6DCE8),
)

private val DarkColors = darkColorScheme(
    primary = TailgBlueDark,
    onPrimary = Color(0xFF08214F),
    primaryContainer = Color(0xFF163268),
    onPrimaryContainer = Color(0xFFDBE6FF),
    secondary = Color(0xFFB6C2D9),
    onSecondary = Color(0xFF172033),
    secondaryContainer = Color(0xFF21314F),
    onSecondaryContainer = Color(0xFFDCE6FF),
    tertiary = Color(0xFF34D399),
    onTertiary = Color(0xFF022C22),
    tertiaryContainer = Color(0xFF0F3D34),
    onTertiaryContainer = Color(0xFFD1FAE5),
    background = Color(0xFF0A0E17),
    onBackground = Color(0xFFE8EDF5),
    surface = Color(0xFF121826),
    onSurface = Color(0xFFE8EDF5),
    surfaceVariant = Color(0xFF1B2436),
    onSurfaceVariant = Color(0xFFA9B6CC),
    surfaceContainerLowest = Color(0xFF080C14),
    surfaceContainerLow = Color(0xFF111725),
    surfaceContainer = Color(0xFF151D2E),
    surfaceContainerHigh = Color(0xFF182234),
    surfaceContainerHighest = Color(0xFF243047),
    outline = Color(0xFF64748B),
    outlineVariant = Color(0xFF26334A),
)

@Composable
fun TailgCastTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors
    CompositionLocalProvider(LocalTailgColors provides semanticColors) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            content = content,
        )
    }
}
