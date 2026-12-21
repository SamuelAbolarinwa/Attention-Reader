package com.kokoro.reader.document

import android.util.Log
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock

enum class BlockAccountingOutcome {
    RETAINED,
    REORDERED,
    MERGED,
    SPLIT,
    NORMALISED,
    CONFIRMED_DUPLICATE,
    REPEATED_FURNITURE,
    VISUAL_PRESERVED,
    FALLBACK_RECOVERED
}

data class IntegrityReport(
    val pageIndex: Int,
    val sourceTokens: Int,
    val retainedTokens: Int,
    val coverageRatio: Float,
    val fallbackTriggered: Boolean,
    val reason: String
)

/**
 * Verifies that extracted source content is not silently dropped during grouping,
 * furniture filtering, OCR deduplication, or paragraph repair.
 */
object ContentIntegrity {
    private const val TAG = "ContentIntegrity"
    private val TOKEN_REGEX = Regex("""[A-Za-z0-9]+""")

    fun tokenizeNormalized(text: String): List<String> =
        TOKEN_REGEX.findAll(text.lowercase()).map { it.value }.toList()

    fun verifyPageIntegrity(
        pageIndex: Int,
        sourceTexts: List<String>,
        outputBlocks: List<DocumentBlock>,
        minCoverageRatio: Float = 0.92f
    ): IntegrityReport {
        val sourceTokens = sourceTexts.flatMap { tokenizeNormalized(it) }
        if (sourceTokens.isEmpty()) {
            return IntegrityReport(pageIndex, 0, 0, 1.0f, false, "empty_source")
        }

        val outputTokens = outputBlocks.flatMap { tokenizeNormalized(it.displayText) }.toSet()
        val matchedCount = sourceTokens.count { it in outputTokens }
        val coverage = matchedCount.toFloat() / sourceTokens.size.toFloat()

        val fallback = coverage < minCoverageRatio
        val reason = if (fallback) "loss_detected_fallback" else "ok"
        if (com.kokoro.reader.BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "Page $pageIndex integrity: srcTokens=${sourceTokens.size}, retained=$matchedCount, cov=${String.format("%.2f", coverage)}, fallback=$fallback"
            )
        }
        return IntegrityReport(
            pageIndex = pageIndex,
            sourceTokens = sourceTokens.size,
            retainedTokens = matchedCount,
            coverageRatio = coverage,
            fallbackTriggered = fallback,
            reason = reason
        )
    }
}
