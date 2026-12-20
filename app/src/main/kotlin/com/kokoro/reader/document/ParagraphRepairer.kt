package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock

/**
 * Repairs false paragraph breaks caused by hard-wrapped lines in DOCX, PDF, OCR, or plain text
 * without merging headings, lists, tables, captions, equations, footnotes, or deliberate breaks.
 */
object ParagraphRepairer {

    private val TERMINAL_END_REGEX = Regex("""[.!?…:]["'”’)\]]*$""")
    private val HEADING_HINT_REGEX = Regex("""^(?:[A-Z][A-Za-z0-9'’\-/&]+(?:\s+[A-Za-z0-9'’\-/()&]+){0,10})$""")

    fun repairBlocks(blocks: List<DocumentBlock>): List<DocumentBlock> {
        if (blocks.size <= 1) return blocks
        val result = ArrayList<DocumentBlock>(blocks.size)

        for (raw in blocks) {
            val block = promoteHeadingIfAppropriate(raw, result.lastOrNull())
            val prev = result.lastOrNull()
            if (prev != null && shouldJoin(prev, block)) {
                val joinedDisplay = joinText(prev.displayText, block.displayText)
                val joinedSpeakable = joinText(prev.speakableText, block.speakableText)
                result[result.lastIndex] = prev.copy(
                    displayText = joinedDisplay,
                    speakableText = joinedSpeakable
                )
            } else {
                result.add(block.copy(orderIndex = result.size))
            }
        }
        return result.mapIndexed { idx, b -> b.copy(orderIndex = idx) }
    }

    private fun promoteHeadingIfAppropriate(block: DocumentBlock, prev: DocumentBlock?): DocumentBlock {
        if (block.type != BlockType.PARAGRAPH) return block
        val text = block.displayText.trim()
        if (text.length !in 3..90) return block
        if (TERMINAL_END_REGEX.containsMatchIn(text)) return block
        val prevEndedCleanly = prev == null ||
            prev.type == BlockType.HEADING ||
            TERMINAL_END_REGEX.containsMatchIn(prev.displayText.trim())
        if (!prevEndedCleanly) return block

        // e.g. "Motivation for Applying (1500 characters)" after "field."
        val words = text.split(Regex("""\s+"""))
        val startsUpper = text.firstOrNull()?.isUpperCase() == true
        val hasParenLimitOrTitleCase = words.size <= 12 && startsUpper && !text.endsWith(",") &&
            (text.contains("(") && text.endsWith(")") || HEADING_HINT_REGEX.matches(text))
        // Avoid promoting short lowercase or mid-sentence fragments
        val looksLikeProseFragment = words.lastOrNull()?.lowercase() in setOf(
            "and", "or", "the", "a", "an", "of", "in", "to", "for", "with", "that", "which", "after", "before"
        )
        return if (hasParenLimitOrTitleCase && !looksLikeProseFragment) {
            block.copy(type = BlockType.HEADING, headingLevel = 2)
        } else {
            block
        }
    }

    private fun shouldJoin(prev: DocumentBlock, next: DocumentBlock): Boolean {
        if (prev.type != BlockType.PARAGRAPH || next.type != BlockType.PARAGRAPH) return false
        val prevText = prev.displayText.trim()
        val nextText = next.displayText.trim()
        if (prevText.isEmpty() || nextText.isEmpty()) return false

        // Same-page or adjacent-page prose check if PDF/page anchors exist
        if (prev.anchor.pageIndex != null && next.anchor.pageIndex != null &&
            kotlin.math.abs(next.anchor.pageIndex - prev.anchor.pageIndex) > 1
        ) {
            return false
        }

        // Never join if previous block ended with terminal sentence punctuation
        if (TERMINAL_END_REGEX.containsMatchIn(prevText)) return false

        val firstChar = nextText.firstOrNull { it.isLetterOrDigit() } ?: return false
        if (firstChar.isLowerCase()) return true

        // Also join if previous line ended with a comma, semicolon, dash, or hyphenated word
        val lastChar = prevText.last()
        if (lastChar == ',' || lastChar == ';' || lastChar == '-' || lastChar == '–') {
            return true
        }
        return false
    }

    private fun joinText(a: String, b: String): String {
        val left = a.trimEnd()
        val right = b.trimStart()
        return if (left.endsWith("-") && left.length >= 2 && left[left.length - 2].isLetter() &&
            right.firstOrNull()?.isLowerCase() == true
        ) {
            left.dropLast(1) + right
        } else {
            "$left $right"
        }
    }
}
