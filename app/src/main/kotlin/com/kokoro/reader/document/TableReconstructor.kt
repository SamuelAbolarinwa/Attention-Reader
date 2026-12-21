package com.kokoro.reader.document

import com.kokoro.reader.data.model.NormalizedRect
import kotlin.math.abs

data class TableCellSpan(
    val text: String,
    val rect: NormalizedRect
)

data class ReconstructedTable(
    val headers: List<String>,
    val rows: List<List<String>>,
    val bounds: NormalizedRect
) {
    fun toDisplayText(): String {
        val sb = StringBuilder()
        if (headers.isNotEmpty()) {
            sb.append(headers.joinToString(" | ")).append("\n")
        }
        for (row in rows) {
            sb.append(row.joinToString(" | ")).append("\n")
        }
        return sb.toString().trim()
    }

    /**
     * Generates header-associated linear narration without inventing values.
     * Example: "Speech recognition. Recommended service: Groq Whisper. Availability: Free tier."
     */
    fun toSpeakableText(): String {
        if (rows.isEmpty()) return headers.joinToString(". ")
        val sb = StringBuilder()
        for (row in rows) {
            if (row.isEmpty()) continue
            val firstVal = row[0].trim()
            if (firstVal.isNotBlank()) sb.append(firstVal).append(". ")
            for (c in 1 until row.size) {
                val cellVal = row[c].trim()
                if (cellVal.isBlank()) continue
                val colHeader = headers.getOrNull(c)?.trim()
                if (!colHeader.isNullOrBlank()) {
                    sb.append(colHeader).append(": ").append(cellVal).append(". ")
                } else {
                    sb.append(cellVal).append(". ")
                }
            }
        }
        return sb.toString().trim()
    }
}

/**
 * Reconstructs structured rows, columns, and header associations from spatial PDF text spans
 * so table cells are never flattened into continuous prose.
 */
object TableReconstructor {

    fun reconstructFromSpans(spans: List<TableCellSpan>): ReconstructedTable? {
        if (spans.size < 4) return null

        // Group spans into visual rows by vertical overlap / baseline proximity
        val sortedByY = spans.sortedBy { it.rect.top }
        val rowGroups = mutableListOf<MutableList<TableCellSpan>>()
        for (span in sortedByY) {
            val yMid = (span.rect.top + span.rect.bottom) * 0.5f
            val targetRow = rowGroups.lastOrNull()?.takeIf { row ->
                val refMid = row.map { (it.rect.top + it.rect.bottom) * 0.5f }.average().toFloat()
                abs(yMid - refMid) < 0.014f
            }
            if (targetRow != null) {
                targetRow.add(span)
            } else {
                rowGroups.add(mutableListOf(span))
            }
        }

        if (rowGroups.size < 2) return null

        // Determine consistent column X-anchors from multi-cell rows
        val multiCellRows = rowGroups.filter { it.size >= 2 }
        if (multiCellRows.size < 2) return null

        val colAnchors = mutableListOf<Float>()
        for (row in multiCellRows) {
            for (cell in row.sortedBy { it.rect.left }) {
                val existing = colAnchors.indexOfFirst { abs(it - cell.rect.left) < 0.06f }
                if (existing < 0) colAnchors.add(cell.rect.left)
            }
        }
        colAnchors.sort()
        if (colAnchors.size < 2) return null

        val matrix = mutableListOf<List<String>>()
        for (row in rowGroups) {
            val cells = MutableList(colAnchors.size) { "" }
            for (span in row.sortedBy { it.rect.left }) {
                val colIdx = colAnchors.indices.minByOrNull { abs(colAnchors[it] - span.rect.left) } ?: 0
                cells[colIdx] = if (cells[colIdx].isBlank()) span.text.trim() else "${cells[colIdx]} ${span.text.trim()}"
            }
            if (cells.any { it.isNotBlank() }) {
                matrix.add(cells)
            }
        }

        if (matrix.size < 2) return null
        val headers = matrix.first()
        val dataRows = matrix.drop(1)
        val bounds = NormalizedRect(
            left = spans.minOf { it.rect.left },
            top = spans.minOf { it.rect.top },
            right = spans.maxOf { it.rect.right },
            bottom = spans.maxOf { it.rect.bottom }
        )
        return ReconstructedTable(headers = headers, rows = dataRows, bounds = bounds)
    }
}
