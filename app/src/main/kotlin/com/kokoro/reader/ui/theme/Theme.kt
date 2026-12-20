package com.kokoro.reader.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val AttentionDarkColorScheme = darkColorScheme(
    primary = MintAccent,
    onPrimary = InkBackground,
    primaryContainer = Color(0xFF1E332A),
    onPrimaryContainer = WarmPaperText,
    secondary = WarmPaperMuted,
    onSecondary = InkBackground,
    background = InkBackground,
    onBackground = WarmPaperText,
    surface = InkSurface,
    onSurface = WarmPaperText,
    surfaceVariant = InkSurfaceVariant,
    onSurfaceVariant = WarmPaperMuted,
    outline = Color(0xFF31363B)
)

private val AttentionLightColorScheme = lightColorScheme(
    primary = MintDarkAccent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD6ECE1),
    onPrimaryContainer = InkText,
    secondary = InkMuted,
    onSecondary = Color.White,
    background = LightPaperBackground,
    onBackground = InkText,
    surface = LightPaperSurface,
    onSurface = InkText,
    surfaceVariant = LightPaperSurfaceVariant,
    onSurfaceVariant = InkMuted,
    outline = Color(0xFFCFD3CC)
)

private val SepiaColorScheme = lightColorScheme(
    primary = Color(0xFF2B7A5B),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6DEC8),
    onPrimaryContainer = SepiaText,
    secondary = Color(0xFF705D49),
    background = SepiaBackground,
    surface = SepiaSurface,
    surfaceVariant = Color(0xFFEBD7B0),
    onBackground = SepiaText,
    onSurface = SepiaText,
    onSurfaceVariant = Color(0xFF705D49)
)

private val OledColorScheme = darkColorScheme(
    primary = MintAccent,
    onPrimary = OledBlack,
    primaryContainer = Color(0xFF1E332A),
    onPrimaryContainer = OledText,
    background = OledBlack,
    surface = OledSurface,
    surfaceVariant = Color(0xFF1A1A1A),
    onBackground = OledText,
    onSurface = OledText,
    onSurfaceVariant = Color(0xFF9A9FA5)
)

@Composable
fun KokoroReaderTheme(
    themeMode: String = "SYSTEM",
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when (themeMode.uppercase()) {
        "WARM_SEPIA", "SEPIA" -> SepiaColorScheme
        "OLED_BLACK", "OLED" -> OledColorScheme
        "DARK" -> AttentionDarkColorScheme
        "LIGHT" -> AttentionLightColorScheme
        else -> if (darkTheme) AttentionDarkColorScheme else AttentionLightColorScheme
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            window.statusBarColor = colorScheme.background.toArgb()
            val isDark = when (themeMode.uppercase()) {
                "WARM_SEPIA", "SEPIA", "LIGHT" -> false
                "OLED_BLACK", "OLED", "DARK" -> true
                else -> darkTheme
            }
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !isDark
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
