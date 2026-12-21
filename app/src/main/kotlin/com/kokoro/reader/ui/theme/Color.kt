package com.kokoro.reader.ui.theme

import androidx.compose.ui.graphics.Color

// Central Attention Reader Design Tokens
val SplashBlack = Color(0xFF000000)

// Dark Theme Tokens
val InkBackground = Color(0xFF101010)
val InkSecondaryBackground = Color(0xFF191919)
val InkSurface = Color(0xFF222222)
val InkSurfaceVariant = Color(0xFF303030)
val InkBorder = Color(0xFF383838)
val WarmPaperText = Color(0xFFF5F5F5)
val WarmPaperMuted = Color(0xFFA3A3A3)
val MintAccent = Color(0xFF86D9B5)
val MintDarkAccent = Color(0xFF267355)

// Light Theme Tokens
val LightPaperBackground = Color(0xFFFAFAFA)
val LightPaperSurface = Color(0xFFF2F2F0)
val LightPaperSurfaceVariant = Color(0xFFE6E6E3)
val LightBorder = Color(0xFFDCDCD8)
val InkText = Color(0xFF141414)
val InkMuted = Color(0xFF5E5E5E)

// Reading Background Colors
val SepiaBackground = Color(0xFFFBF0D9)
val SepiaSurface = Color(0xFFF4E4C1)
val SepiaText = Color(0xFF5F4B32)

val OledBlack = Color(0xFF000000)
val OledSurface = Color(0xFF121212)
val OledText = Color(0xFFE8E8E8)

// Highlight Colors: subtle passage tint + stronger active word tint
fun getHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> MintAccent.copy(alpha = 0.16f)
        "BLUE" -> Color(0xFF64B5F6).copy(alpha = 0.18f)
        "ORANGE", "AMBER" -> Color(0xFFE09F5A).copy(alpha = 0.18f)
        "YELLOW" -> Color(0xFFE5C85C).copy(alpha = 0.18f)
        else -> MintAccent.copy(alpha = 0.16f)
    }
}

fun getWordHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> MintAccent.copy(alpha = 0.42f)
        "BLUE" -> Color(0xFF64B5F6).copy(alpha = 0.42f)
        "ORANGE", "AMBER" -> Color(0xFFE09F5A).copy(alpha = 0.45f)
        "YELLOW" -> Color(0xFFE5C85C).copy(alpha = 0.45f)
        else -> MintAccent.copy(alpha = 0.42f)
    }
}
