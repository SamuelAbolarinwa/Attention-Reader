package com.kokoro.reader.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.ui.theme.getHighlightColor
import com.kokoro.reader.ui.theme.getWordHighlightColor

fun resolveFontFamily(name: String): FontFamily = when (name.uppercase()) {
    "SERIF" -> FontFamily.Serif
    "MONO" -> FontFamily.Monospace
    else -> FontFamily.SansSerif
}

@Composable
fun HighlightedSegment(
    segment: TextSegment,
    isActive: Boolean,
    isParagraphActive: Boolean = isActive,
    activeWordIndex: Int,
    highlightMode: String, // SENTENCE, PARAGRAPH, SENTENCE_AND_WORD, PARAGRAPH_AND_WORD, WORD, NONE
    highlightColorName: String,
    fontSizeSp: Float,
    fontFamilyName: String = "SANS",
    lineSpacingMultiplier: Float,
    blockType: BlockType = BlockType.PARAGRAPH,
    headingLevel: Int = 0,
    onSurfaceTap: () -> Unit,
    onWordLongPress: (wordIndex: Int) -> Unit,
    onActiveLineBounds: ((topPx: Float, bottomPx: Float) -> Unit)? = null,
    searchQuery: String = "",
    isActiveSearchMatch: Boolean = false,
    modifier: Modifier = Modifier
) {
    val mode = highlightMode.uppercase()
    val showSentenceBg = isActive && (mode == "SENTENCE" || mode == "SENTENCE_AND_WORD")
    val showParagraphBg = isParagraphActive && (mode == "PARAGRAPH" || mode == "PARAGRAPH_AND_WORD")
    val showWordHighlight = isActive && (mode == "WORD" || mode == "SENTENCE_AND_WORD" || mode == "PARAGRAPH_AND_WORD")

    val bgHighlightColor = getHighlightColor(highlightColorName)
    val wordHighlightColor = getWordHighlightColor(highlightColorName)
    val fontFamily = resolveFontFamily(fontFamilyName)
    val onBgColor = MaterialTheme.colorScheme.onBackground
    val haptics = LocalHapticFeedback.current
    var textLayoutResult by remember(segment.id) { mutableStateOf<TextLayoutResult?>(null) }

    val annotatedString = remember(segment.id, isActive, activeWordIndex, showWordHighlight, wordHighlightColor, onBgColor, searchQuery, isActiveSearchMatch) {
        buildAnnotatedString {
            append(segment.text)
            if (showWordHighlight && segment.wordTokens.isNotEmpty() && activeWordIndex in segment.wordTokens.indices) {
                val activeToken = segment.wordTokens[activeWordIndex]
                val relStart = (activeToken.startChar - segment.startCharOffset).coerceIn(0, segment.text.length)
                val relEnd = (activeToken.endChar - segment.startCharOffset).coerceIn(relStart, segment.text.length)
                if (relEnd > relStart && relStart < segment.text.length) {
                    addStyle(
                        style = SpanStyle(background = wordHighlightColor, color = onBgColor),
                        start = relStart,
                        end = relEnd
                    )
                }
            }
            if (searchQuery.trim().length >= 2) {
                val q = searchQuery.trim()
                val lowerText = segment.text.lowercase()
                val qLower = q.lowercase()
                val matchBg = if (isActiveSearchMatch) Color(0xFFFFD54F).copy(alpha = 0.55f) else Color(0xFFFFD54F).copy(alpha = 0.25f)
                var pos = 0
                while (pos < lowerText.length) {
                    val found = lowerText.indexOf(qLower, pos)
                    if (found < 0) break
                    val end = (found + qLower.length).coerceAtMost(segment.text.length)
                    addStyle(SpanStyle(background = matchBg), start = found, end = end)
                    pos = end.coerceAtLeast(found + 1)
                }
            }
        }
    }

    val effectiveSize = when (blockType) {
        BlockType.HEADING -> when (headingLevel) {
            1 -> fontSizeSp * 1.45f
            2 -> fontSizeSp * 1.28f
            else -> fontSizeSp * 1.15f
        }
        BlockType.CAPTION, BlockType.FOOTNOTE -> fontSizeSp * 0.88f
        else -> fontSizeSp
    }

    val effectiveWeight = when (blockType) {
        BlockType.HEADING -> FontWeight.Bold
        else -> FontWeight.Normal
    }

    val effectiveStyle = when (blockType) {
        BlockType.CAPTION -> FontStyle.Italic
        else -> FontStyle.Normal
    }

    val effectiveFamily = if (blockType == BlockType.EQUATION) FontFamily.Monospace else fontFamily

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(if (showSentenceBg || showParagraphBg) bgHighlightColor else Color.Transparent)
            .pointerInput(segment.id, segment.wordTokens) {
                detectTapGestures(
                    onTap = { onSurfaceTap() },
                    onLongPress = { offset ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val layout = textLayoutResult
                        val wordIdx = if (layout != null && segment.wordTokens.isNotEmpty()) {
                            val relChar = layout.getOffsetForPosition(offset)
                            val absChar = segment.startCharOffset + relChar
                            val exact = segment.wordTokens.indexOfFirst { absChar in it.startChar..it.endChar }
                            if (exact >= 0) exact else {
                                segment.wordTokens.indexOfFirst { it.startChar >= absChar }
                                    .takeIf { it >= 0 } ?: 0
                            }
                        } else 0
                        onWordLongPress(wordIdx)
                    }
                )
            }
            .padding(
                horizontal = 6.dp,
                vertical = if (blockType == BlockType.HEADING) 6.dp else 3.dp
            )
    ) {
        Text(
            text = annotatedString,
            fontSize = effectiveSize.sp,
            fontFamily = effectiveFamily,
            fontWeight = effectiveWeight,
            fontStyle = effectiveStyle,
            lineHeight = (effectiveSize * lineSpacingMultiplier).sp,
            color = onBgColor,
            onTextLayout = { layout ->
                textLayoutResult = layout
                if (isActive && onActiveLineBounds != null && layout.lineCount > 0) {
                    val relChar = if (activeWordIndex in segment.wordTokens.indices) {
                        (segment.wordTokens[activeWordIndex].startChar - segment.startCharOffset)
                            .coerceIn(0, (segment.text.length - 1).coerceAtLeast(0))
                    } else 0
                    val line = layout.getLineForOffset(relChar).coerceIn(0, layout.lineCount - 1)
                    onActiveLineBounds(layout.getLineTop(line), layout.getLineBottom(line))
                }
            }
        )
    }
}

@Composable
fun InlineDocumentImageBlock(
    block: DocumentBlock,
    modifier: Modifier = Modifier
) {
    val path = block.imagePath ?: return
    val bitmap = remember(path) {
        try {
            BitmapFactory.decodeFile(path)?.asImageBitmap()
        } catch (_: Exception) {
            null
        }
    } ?: return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = block.captionText ?: block.displayText,
            contentScale = ContentScale.FillWidth,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .clip(RoundedCornerShape(10.dp))
        )
        if (!block.captionText.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = block.captionText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
