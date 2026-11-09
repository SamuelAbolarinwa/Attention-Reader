package com.kokoro.reader.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val DarkColorScheme = darkColorScheme(
    primary = Purple80,
    secondary = PurpleGrey80,
    tertiary = Pink80,
    background = Color(0xFF141218),
    surface = Color(0xFF141218)
)

private val LightColorScheme = lightColorScheme(
    primary = Purple40,
    secondary = PurpleGrey40,
    tertiary = Pink40,
    background = Color(0xFFFEF7FF),
    surface = Color(0xFFFEF7FF)
)

private val SepiaColorScheme = lightColorScheme(
    primary = Color(0xFF8B5A2B),
    secondary = Color(0xFF705D49),
    tertiary = Color(0xFF7B5340),
    background = SepiaBackground,
    surface = SepiaSurface,
    onBackground = SepiaText,
    onSurface = SepiaText
)

private val OledColorScheme = darkColorScheme(
    primary = Purple80,
    secondary = PurpleGrey80,
    tertiary = Pink80,
    background = OledBlack,
    surface = OledSurface,
    onBackground = OledText,
    onSurface = OledText
)

@Composable
fun KokoroReaderTheme(
    themeMode: String = "SYSTEM",
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when (themeMode.uppercase()) {
        "WARM_SEPIA", "SEPIA" -> SepiaColorScheme
        "OLED_BLACK", "OLED" -> OledColorScheme
        "DARK" -> DarkColorScheme
        "LIGHT" -> LightColorScheme
        else -> {
            val context = LocalContext.current
            if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (darkTheme) DarkColorScheme else LightColorScheme
            }
        }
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

