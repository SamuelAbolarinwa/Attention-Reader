package com.kokoro.reader.ui.theme

import androidx.compose.ui.graphics.Color

// Attention Reader Editorial Palette (Near-black charcoal + Off-white + Restrained Mint)
val InkBackground = Color(0xFF121416)
val InkSurface = Color(0xFF1A1D20)
val InkSurfaceVariant = Color(0xFF23272B)
val WarmPaperText = Color(0xFFF2F2EE)
val WarmPaperMuted = Color(0xFF8E949A)
val MintAccent = Color(0xFF7ED4AD)
val MintDarkAccent = Color(0xFF2B7A5B)

// Matching Editorial Light Palette
val LightPaperBackground = Color(0xFFF8F9F7)
val LightPaperSurface = Color(0xFFEFEFEA)
val LightPaperSurfaceVariant = Color(0xFFE4E6E0)
val InkText = Color(0xFF14171A)
val InkMuted = Color(0xFF5E646B)

// Reading Background Colors
val SepiaBackground = Color(0xFFFBF0D9)
val SepiaSurface = Color(0xFFF4E4C1)
val SepiaText = Color(0xFF5F4B32)

val OledBlack = Color(0xFF000000)
val OledSurface = Color(0xFF121212)
val OledText = Color(0xFFE8E8E4)

// Highlight Colors: subtle sentence/paragraph tint + stronger active word tint
fun getHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> MintAccent.copy(alpha = 0.20f)
        "BLUE" -> Color(0xFF5BA4CF).copy(alpha = 0.22f)
        "ORANGE", "AMBER" -> Color(0xFFE09F5A).copy(alpha = 0.22f)
        "YELLOW" -> Color(0xFFE5C85C).copy(alpha = 0.22f)
        else -> MintAccent.copy(alpha = 0.20f)
    }
}

fun getWordHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN", "MINT" -> MintAccent.copy(alpha = 0.55f)
        "BLUE" -> Color(0xFF5BA4CF).copy(alpha = 0.55f)
        "ORANGE", "AMBER" -> Color(0xFFE09F5A).copy(alpha = 0.55f)
        "YELLOW" -> Color(0xFFE5C85C).copy(alpha = 0.58f)
        else -> MintAccent.copy(alpha = 0.55f)
    }
}
