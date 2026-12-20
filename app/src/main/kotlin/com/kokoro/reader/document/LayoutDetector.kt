package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.NormalizedRect

/**
 * PP-DocLayout-S 18-class taxonomy and 480x480 RGB preprocessing specification.
 */
object PPDocLayoutS {
    const val INPUT_SIZE = 480
    val LABELS = listOf(
        "paragraph_title", "image", "text", "number", "abstract", "content",
        "figure_title", "formula", "table", "table_title", "reference",
        "doc_title", "footnote", "header", "algorithm", "footer", "seal", "chart_title"
    )

    fun toBlockType(label: String): BlockType = when (label) {
        "doc_title", "paragraph_title", "abstract", "table_title", "chart_title" -> BlockType.HEADING
        "image", "seal" -> BlockType.IMAGE
        "figure_title" -> BlockType.CAPTION
        "formula" -> BlockType.EQUATION
        "table" -> BlockType.TABLE
        "footnote" -> BlockType.FOOTNOTE
        "header", "footer", "number" -> BlockType.PAGE_FURNITURE
        else -> BlockType.PARAGRAPH
    }
}

data class LayoutRegion<T>(
    val items: List<T>,
    val bounds: NormalizedRect,
    val isFullWidth: Boolean
)

/**
 * Recursive XY-Cut geometric reading-order reconstructor for single, two-column,
 * and mixed-width academic pages.
 */
object GeometricReadingOrder {

    fun <T> orderLines(
        lines: List<T>,
        rectOf: (T) -> NormalizedRect
    ): List<T> {
        if (lines.size <= 1) return lines
        return xyCut(lines, rectOf, depth = 0)
    }

    private fun <T> xyCut(
        items: List<T>,
        rectOf: (T) -> NormalizedRect,
        depth: Int
    ): List<T> {
        if (items.size <= 1 || depth > 8) {
            return items.sortedWith(compareBy({ rectOf(it).top }, { rectOf(it).left }))
        }

        // 1. Try vertical X-cut (2-column / multi-column split) first when a clean gutter exists
        val xSorted = items.sortedBy { rectOf(it).left }
        var maxXRight = rectOf(xSorted[0]).right
        for (i in 1 until xSorted.size) {
            val r = rectOf(xSorted[i])
            if (r.left - maxXRight > 0.032f) {
                val leftCol = xSorted.subList(0, i)
                val rightCol = xSorted.subList(i, xSorted.size)
                return xyCut(leftCol, rectOf, depth + 1) + xyCut(rightCol, rectOf, depth + 1)
            }
            if (r.right > maxXRight) maxXRight = r.right
        }

        // 2. Otherwise try horizontal Y-cut to separate full-width headers/titles/abstracts from column bands
        val ySorted = items.sortedBy { rectOf(it).top }
        var maxYBottom = rectOf(ySorted[0]).bottom
        for (i in 1 until ySorted.size) {
            val r = rectOf(ySorted[i])
            if (r.top - maxYBottom > 0.028f) {
                val topGroup = ySorted.subList(0, i)
                val bottomGroup = ySorted.subList(i, ySorted.size)
                return xyCut(topGroup, rectOf, depth + 1) + xyCut(bottomGroup, rectOf, depth + 1)
            }
            if (r.bottom > maxYBottom) maxYBottom = r.bottom
        }

        // Fallback: top-to-bottom, left-to-right within leaf region
        return items.sortedWith(compareBy({ rectOf(it).top }, { rectOf(it).left }))
    }
}
