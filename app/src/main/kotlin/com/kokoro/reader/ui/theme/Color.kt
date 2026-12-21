package com.kokoro.reader.ui.theme

import androidx.compose.ui.graphics.Color

// Central Monochromatic Design System
val SplashBlack = Color(0xFF000000)

// Dark Theme Tokens
val DarkBackground = Color(0xFF000000)
val DarkSecondarySurface = Color(0xFF121212)
val DarkElevatedSurface = Color(0xFF202020)
val DarkInteractiveSurface = Color(0xFF303030)
val DarkBorder = Color(0xFF303030)
val DarkPrimaryText = Color(0xFFFFFFFF)
val DarkSecondaryText = Color(0xFFA6A6A6)

// Light Theme Tokens
val LightBackground = Color(0xFFFFFFFF)
val LightSecondarySurface = Color(0xFFF5F5F5)
val LightElevatedSurface = Color(0xFFEBEBEB)
val LightInteractiveSurface = Color(0xFFE0E0E0)
val LightBorder = Color(0xFFDDDDDD)
val LightPrimaryText = Color(0xFF111111)
val LightSecondaryText = Color(0xFF595959)

// Functional Semantic Colours
val SemanticSuccessDark = Color(0xFF22C55E)
val SemanticSuccessLight = Color(0xFF15803D)
val SemanticInfo = Color(0xFF3B82F6)
val SemanticWarning = Color(0xFFF59E0B)
val SemanticError = Color(0xFFEF4444)

// Reading Background Colours
val SepiaBackground = Color(0xFFFBF0D9)
val SepiaSurface = Color(0xFFF4E4C1)
val SepiaText = Color(0xFF5F4B32)

val OledBlack = Color(0xFF000000)
val OledSurface = Color(0xFF121212)
val OledText = Color(0xFFE8E8E8)

// Highlight Colours: subtle passage tint + stronger active word tint
fun getHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> Color(0xFF22C55E).copy(alpha = 0.20f)
        "BLUE" -> Color(0xFF3B82F6).copy(alpha = 0.20f)
        "ORANGE", "AMBER" -> Color(0xFFF97316).copy(alpha = 0.22f)
        "PURPLE" -> Color(0xFF9333EA).copy(alpha = 0.20f)
        "YELLOW" -> Color(0xFFFACC15).copy(alpha = 0.24f)
        else -> Color(0xFF3B82F6).copy(alpha = 0.20f)
    }
}

fun getWordHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> Color(0xFF22C55E).copy(alpha = 0.48f)
        "BLUE" -> Color(0xFF3B82F6).copy(alpha = 0.48f)
        "ORANGE", "AMBER" -> Color(0xFFF97316).copy(alpha = 0.50f)
        "PURPLE" -> Color(0xFF9333EA).copy(alpha = 0.48f)
        "YELLOW" -> Color(0xFFFACC15).copy(alpha = 0.55f)
        else -> Color(0xFF3B82F6).copy(alpha = 0.48f)
    }
}
