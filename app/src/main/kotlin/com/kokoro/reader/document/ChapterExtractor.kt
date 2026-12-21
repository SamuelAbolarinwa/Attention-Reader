package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.TextSegment

data class ChapterEntry(
    val title: String,
    val level: Int,
    val segmentIndex: Int,
    val pageIndex: Int?
)

/**
 * Conservative chapter & page-index extractor.
 * Never invents arbitrary chapters for ordinary short documents.
 */
object ChapterExtractor {

    private val EXPLICIT_CHAPTER_REGEX = Regex(
        """^(?:chapter\s+(?:\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten)\b.*|part\s+(?:\d+|[ivxlcdm]+)\b.*|section\s+\d+(?:\.\d+)*\b.*|introduction|conclusion|preface|epilogue|appendix(?:\s+[a-z0-9]+)?)$""",
        RegexOption.IGNORE_CASE
    )

    fun extractChapters(
        blocks: List<DocumentBlock>,
        segments: List<TextSegment>,
        minChapters: Int = 2
    ): List<ChapterEntry> {
        if (blocks.isEmpty() || segments.isEmpty()) return emptyList()

        val firstSegByBlockId = mutableMapOf<String, Int>()
        for (seg in segments) {
            val bid = seg.blockId ?: continue
            if (!firstSegByBlockId.containsKey(bid)) {
                firstSegByBlockId[bid] = seg.index
            }
        }

        val candidates = mutableListOf<ChapterEntry>()
        for (block in blocks) {
            val text = block.displayText.trim()
            if (text.length !in 3..110) continue
            val isReliableHeading = block.type == BlockType.HEADING || EXPLICIT_CHAPTER_REGEX.matches(text)
            if (!isReliableHeading) continue

            val segIdx = firstSegByBlockId[block.id] ?: continue
            candidates.add(
                ChapterEntry(
                    title = text,
                    level = block.headingLevel.coerceIn(1, 3),
                    segmentIndex = segIdx,
                    pageIndex = block.anchor.pageIndex
                )
            )
        }

        // Only expose Contents when at least [minChapters] distinct chapters/headings exist
        return if (candidates.size >= minChapters) candidates else emptyList()
    }

    fun firstSegmentForPage(segments: List<TextSegment>, pageIndex: Int): Int? {
        val exact = segments.indexOfFirst { it.pageIndex == pageIndex }
        return if (exact >= 0) exact else null
    }
}
