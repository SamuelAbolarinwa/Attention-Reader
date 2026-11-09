package com.kokoro.reader.ui.theme

import androidx.compose.ui.graphics.Color

val Purple80 = Color(0xFFD0BCFF)
val PurpleGrey80 = Color(0xFFCCC2DC)
val Pink80 = Color(0xFFEFB8C8)

val Purple40 = Color(0xFF6650a4)
val PurpleGrey40 = Color(0xFF625b71)
val Pink40 = Color(0xFF7D5260)

// Reading Background Colors
val SepiaBackground = Color(0xFFFBF0D9)
val SepiaSurface = Color(0xFFF4E4C1)
val SepiaText = Color(0xFF5F4B32)

val WarmBackground = Color(0xFFFAF7F0)
val WarmSurface = Color(0xFFF0EBE1)
val WarmText = Color(0xFF2C2A29)

val OledBlack = Color(0xFF000000)
val OledSurface = Color(0xFF121212)
val OledText = Color(0xFFE0E0E0)

// Highlight Colors
val HighlightYellow = Color(0xFFFFEB3B).copy(alpha = 0.38f)
val HighlightGreen = Color(0xFF4CAF50).copy(alpha = 0.35f)
val HighlightBlue = Color(0xFF2196F3).copy(alpha = 0.32f)
val HighlightOrange = Color(0xFFFF9800).copy(alpha = 0.35f)
val HighlightPurple = Color(0xFF9C27B0).copy(alpha = 0.30f)

val WordHighlightYellow = Color(0xFFFFD54F)
val WordHighlightGreen = Color(0xFF81C784)
val WordHighlightBlue = Color(0xFF64B5F6)
val WordHighlightOrange = Color(0xFFFFB74D)
val WordHighlightPurple = Color(0xFFBA68C8)

fun getHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN" -> HighlightGreen
        "BLUE" -> HighlightBlue
        "ORANGE" -> HighlightOrange
        "PURPLE" -> HighlightPurple
        else -> HighlightYellow
    }
}

fun getWordHighlightColor(colorName: String): Color {
    return when (colorName.uppercase()) {
        "GREEN" -> WordHighlightGreen
        "BLUE" -> WordHighlightBlue
        "ORANGE" -> WordHighlightOrange
        "PURPLE" -> WordHighlightPurple
        else -> WordHighlightYellow
    }
}

