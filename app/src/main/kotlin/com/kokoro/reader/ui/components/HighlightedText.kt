package com.kokoro.reader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.ui.theme.getHighlightColor
import com.kokoro.reader.ui.theme.getWordHighlightColor

@Composable
fun HighlightedSegment(
    segment: TextSegment,
    isActive: Boolean,
    activeWordIndex: Int,
    highlightMode: String, // SENTENCE, WORD
    highlightColorName: String,
    fontSizeSp: Float,
    lineSpacingMultiplier: Float,
    onSegmentClicked: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sentenceHighlightColor = getHighlightColor(highlightColorName)
    val wordHighlightColor = getWordHighlightColor(highlightColorName)

    val annotatedString = buildAnnotatedString {
        if (isActive && highlightMode.equals("WORD", ignoreCase = true) && segment.wordTokens.isNotEmpty() && activeWordIndex in segment.wordTokens.indices) {
            val activeToken = segment.wordTokens[activeWordIndex]

            // Find relative token span within the segment text
            val wordStartInSegment = segment.text.indexOf(activeToken.word)
            if (wordStartInSegment != -1) {
                val wordEndInSegment = wordStartInSegment + activeToken.word.length

                // Before word
                append(segment.text.substring(0, wordStartInSegment))

                // Highlighted Word
                withStyle(
                    style = SpanStyle(
                        background = wordHighlightColor,
                        fontWeight = FontWeight.Bold,
                        color = Color.Black
                    )
                ) {
                    append(segment.text.substring(wordStartInSegment, wordEndInSegment))
                }

                // After word
                append(segment.text.substring(wordEndInSegment))
            } else {
                append(segment.text)
            }
        } else {
            append(segment.text)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isActive) sentenceHighlightColor else Color.Transparent)
            .clickable { onSegmentClicked() }
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        Text(
            text = annotatedString,
            fontSize = fontSizeSp.sp,
            lineHeight = (fontSizeSp * lineSpacingMultiplier).sp,
            color = MaterialTheme.colorScheme.onBackground
        )
    }
}

