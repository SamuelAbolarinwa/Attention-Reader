package com.kokoro.reader.data.model

enum class BlockType {
    HEADING,
    PARAGRAPH,
    LIST_ITEM,
    EQUATION,
    IMAGE,
    FIGURE,
    CAPTION,
    TABLE,
    FOOTNOTE,
    PAGE_FURNITURE
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class SourceAnchor(
    val pageIndex: Int = 0,
    val rects: List<NormalizedRect> = emptyList(),
    val resourceHref: String? = null,
    val charStart: Int = 0,
    val charEnd: Int = 0
)

/**
 * Unified, versioned, ordered representation of a document's structure.
 * Both Original View and Clean View bind to the same DocumentBlock IDs and SourceAnchors.
 */
data class DocumentBlock(
    val id: String,
    val documentId: String,
    val orderIndex: Int,
    val type: BlockType,
    val headingLevel: Int = 0,
    val displayText: String,
    val speakableText: String,
    val anchor: SourceAnchor = SourceAnchor(),
    val imagePath: String? = null,
    val captionText: String? = null,
    val confidence: Float = 1.0f,
    val includeInSpeech: Boolean = type != BlockType.PAGE_FURNITURE
)
