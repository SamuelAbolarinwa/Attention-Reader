package com.kokoro.reader.document

import android.util.Log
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
 * Occurrence-aware, Unicode-aware content accounting so repeated words,
 * sentences, or passages cannot vanish silently behind a Set-based check.
 */
object ContentIntegrity {
    private const val TAG = "ContentIntegrity"
    private val UNICODE_TOKEN_REGEX = Regex("""[\p{L}\p{N}]+""")

    fun tokenizeNormalized(text: String): List<String> =
        UNICODE_TOKEN_REGEX.findAll(ProsodyController.cleanExtractionArtefacts(text).lowercase())
            .map { it.value }
            .toList()

    fun verifyPageIntegrity(
        pageIndex: Int,
        sourceTexts: List<String>,
        outputBlocks: List<DocumentBlock>,
        minCoverageRatio: Float = 0.96f
    ): IntegrityReport {
        val sourceTokens = sourceTexts.flatMap { tokenizeNormalized(it) }
        if (sourceTokens.isEmpty()) {
            return IntegrityReport(pageIndex, 0, 0, 1.0f, false, "empty_source")
        }

        val outputCounts = HashMap<String, Int>(sourceTokens.size)
        for (block in outputBlocks) {
            for (tok in tokenizeNormalized(block.displayText)) {
                outputCounts[tok] = (outputCounts[tok] ?: 0) + 1
            }
        }

        var matchedOccurrences = 0
        for (tok in sourceTokens) {
            val remaining = outputCounts[tok] ?: 0
            if (remaining > 0) {
                matchedOccurrences++
                outputCounts[tok] = remaining - 1
            }
        }

        val coverage = matchedOccurrences.toFloat() / sourceTokens.size.toFloat()
        val fallback = coverage < minCoverageRatio
        val reason = if (fallback) "occurrence_loss_detected_fallback" else "ok"
        if (com.kokoro.reader.BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "Page $pageIndex integrity: srcOcc=${sourceTokens.size}, matchedOcc=$matchedOccurrences, cov=${String.format("%.3f", coverage)}, fallback=$fallback"
            )
        }
        return IntegrityReport(
            pageIndex = pageIndex,
            sourceTokens = sourceTokens.size,
            retainedTokens = matchedOccurrences,
            coverageRatio = coverage,
            fallbackTriggered = fallback,
            reason = reason
        )
    }
}
