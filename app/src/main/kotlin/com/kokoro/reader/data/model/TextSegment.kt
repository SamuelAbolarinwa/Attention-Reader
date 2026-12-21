package com.kokoro.reader.data.model

data class WordToken(
    val index: Int,
    val word: String,
    val startChar: Int,
    val endChar: Int,
    var startMs: Long = 0L,
    var endMs: Long = 0L
)

data class TextSegment(
    val id: String,
    val documentId: String,
    val index: Int,
    val paragraphIndex: Int,
    val text: String,
    val normalizedText: String,
    val startCharOffset: Int,
    val endCharOffset: Int,
    val wordTokens: List<WordToken>,
    val blockId: String? = null,
    val pageIndex: Int = 0,
    val rects: List<NormalizedRect> = emptyList(),
    val blockType: BlockType = BlockType.PARAGRAPH,
    val isHeading: Boolean = false,
    val isListItem: Boolean = false
) {
    val wordCount: Int get() = wordTokens.size

    val previewText: String
        get() = if (text.length > 80) text.take(77) + "..." else text
}

