package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock

/**
 * Repairs false paragraph breaks caused by hard-wrapped lines, page boundaries,
 * or intervening figures/captions without merging headings, lists, tables, or deliberate breaks.
 */
object ParagraphRepairer {

    private val TERMINAL_END_REGEX = Regex("""[.!?…:]["'”’)\]]*$""")
    private val HEADING_HINT_REGEX = Regex("""^(?:[A-Z][A-Za-z0-9'’\-/&]+(?:\s+[A-Za-z0-9'’\-/()&]+){0,10})$""")
    private val TRAILING_WORD_FRAGMENT_REGEX = Regex("""\b[a-z]{2,8}$""")

    fun repairBlocks(blocks: List<DocumentBlock>): List<DocumentBlock> {
        if (blocks.size <= 1) return blocks
        val result = ArrayList<DocumentBlock>(blocks.size)
        val deferredNonProse = mutableListOf<DocumentBlock>()

        for (raw in blocks) {
            val cleaned = raw.copy(
                displayText = ProsodyController.cleanExtractionArtefacts(raw.displayText),
                speakableText = ProsodyController.cleanExtractionArtefacts(raw.speakableText)
            )

            // Defer intervening figures/captions/furniture temporarily if an open sentence is mid-word or unclosed
            if (cleaned.type in setOf(BlockType.IMAGE, BlockType.FIGURE, BlockType.CAPTION) &&
                result.lastOrNull()?.let { it.type == BlockType.PARAGRAPH && !TERMINAL_END_REGEX.containsMatchIn(it.displayText.trim()) } == true
            ) {
                deferredNonProse.add(cleaned)
                continue
            }

            val block = promoteHeadingIfAppropriate(cleaned, result.lastOrNull())
            val prev = result.lastOrNull()
            if (prev != null && shouldJoin(prev, block)) {
                val joinedDisplay = joinText(prev.displayText, block.displayText, crossDeferred = deferredNonProse.isNotEmpty())
                val joinedSpeakable = joinText(prev.speakableText, block.speakableText, crossDeferred = deferredNonProse.isNotEmpty())
                val mergedRects = prev.anchor.rects + block.anchor.rects
                result[result.lastIndex] = prev.copy(
                    displayText = joinedDisplay,
                    speakableText = joinedSpeakable,
                    anchor = prev.anchor.copy(rects = mergedRects)
                )
                // Emit any deferred figure/caption right after the completed sentence/paragraph
                if (TERMINAL_END_REGEX.containsMatchIn(joinedDisplay.trim()) && deferredNonProse.isNotEmpty()) {
                    result.addAll(deferredNonProse)
                    deferredNonProse.clear()
                }
            } else {
                if (deferredNonProse.isNotEmpty()) {
                    result.addAll(deferredNonProse)
                    deferredNonProse.clear()
                }
                result.add(block)
            }
        }

        if (deferredNonProse.isNotEmpty()) {
            result.addAll(deferredNonProse)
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

        val words = text.split(Regex("""\s+"""))
        val startsUpper = text.firstOrNull()?.isUpperCase() == true
        val hasParenLimitOrTitleCase = words.size <= 12 && startsUpper && !text.endsWith(",") &&
            ((text.contains("(") && text.endsWith(")")) || HEADING_HINT_REGEX.matches(text))
        val looksLikeProseFragment = words.lastOrNull()?.lowercase() in setOf(
            "and", "or", "the", "a", "an", "of", "in", "to", "for", "with", "that", "which", "after", "before"
        )
        val capitalizedCount = words.count { it.firstOrNull()?.let { ch -> ch.isUpperCase() || ch.isDigit() } == true }
        val isSentenceCaseProse = words.size >= 4 && capitalizedCount <= 1 && !(text.contains("(") && text.endsWith(")"))
        return if (hasParenLimitOrTitleCase && !looksLikeProseFragment && !isSentenceCaseProse) {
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

        if (prev.anchor.pageIndex != null && next.anchor.pageIndex != null &&
            kotlin.math.abs(next.anchor.pageIndex - prev.anchor.pageIndex) > 1
        ) {
            return false
        }

        if (TERMINAL_END_REGEX.containsMatchIn(prevText)) return false

        val firstChar = nextText.firstOrNull { it.isLetterOrDigit() } ?: return false
        if (firstChar.isLowerCase()) return true

        val lastChar = prevText.last()
        return lastChar == ',' || lastChar == ';' || lastChar == '-' || lastChar == '–'
    }

    private fun joinText(a: String, b: String, crossDeferred: Boolean): String {
        val left = a.trimEnd()
        val right = b.trimStart()
        if (left.endsWith("-") && left.length >= 2 && left[left.length - 2].isLetter() &&
            right.firstOrNull()?.isLowerCase() == true
        ) {
            return left.dropLast(1) + right
        }
        // Rejoin split words interrupted across pages/figures (e.g., "...in which intel" + "ligent behavior...")
        if (crossDeferred && TRAILING_WORD_FRAGMENT_REGEX.containsMatchIn(left) &&
            right.firstOrNull()?.isLowerCase() == true
        ) {
            val leftLastWord = left.substringAfterLast(' ')
            val rightFirstWord = right.substringBefore(' ').trimEnd('.', ',', ';', ':')
            val commonJoinPrefixes = setOf("intel", "im", "con", "str", "ana", "col", "inter", "re", "un", "pro", "com")
            if (leftLastWord in commonJoinPrefixes || (leftLastWord.length in 3..7 && rightFirstWord.length in 4..9 &&
                    !leftLastWord.endsWith("e") && !leftLastWord.endsWith("s") &&
                    leftLastWord !in setOf("and", "the", "for", "with", "from", "that", "this", "which", "have", "will", "are"))
            ) {
                return left + right
            }
        }
        return "$left $right"
    }
}
