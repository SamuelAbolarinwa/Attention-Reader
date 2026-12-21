package com.kokoro.reader.document

import com.kokoro.reader.data.model.NormalizedRect

enum class PageRouteDecision {
    ACCEPT_NATIVE,
    GEOMETRIC_XY_CUT,
    PP_DOCLAYOUT_S,
    TARGETED_OCR,
    FULL_PAGE_OCR
}

data class PageQualityMetrics(
    val pageIndex: Int,
    val nativeCharCount: Int,
    val lineCount: Int,
    val replacementCharCount: Int,
    val overlappingLineCount: Int,
    val columnGapScore: Float,
    val hasEmbeddedImages: Boolean = false
) {
    val replacementRatio: Float
        get() = if (nativeCharCount > 0) replacementCharCount.toFloat() / nativeCharCount else 0f
}

data class PageRoutingResult(
    val decision: PageRouteDecision,
    val confidence: Float,
    val reason: String
)

/**
 * Confidence-based per-page router using measurable geometric and text signals
 * (never arbitrary char-count thresholds alone, and never logs private document text).
 */
object DocumentRouter {

    fun routePage(metrics: PageQualityMetrics): PageRoutingResult {
        if (metrics.nativeCharCount == 0 || metrics.lineCount == 0) {
            return PageRoutingResult(
                decision = PageRouteDecision.FULL_PAGE_OCR,
                confidence = 0.2f,
                reason = "no_native_text_p${metrics.pageIndex}"
            )
        }

        if (metrics.replacementRatio > 0.12f || (metrics.nativeCharCount < 45 && metrics.hasEmbeddedImages)) {
            return PageRoutingResult(
                decision = PageRouteDecision.TARGETED_OCR,
                confidence = 0.45f,
                reason = "corrupted_or_sparse_native_p${metrics.pageIndex}"
            )
        }

        if (metrics.columnGapScore >= 0.35f || metrics.overlappingLineCount > 2 || metrics.hasEmbeddedImages) {
            val decision = if (metrics.hasEmbeddedImages || metrics.overlappingLineCount > 2) {
                PageRouteDecision.PP_DOCLAYOUT_S
            } else {
                PageRouteDecision.GEOMETRIC_XY_CUT
            }
            return PageRoutingResult(
                decision = decision,
                confidence = 0.82f,
                reason = "complex_or_multicolumn_p${metrics.pageIndex}"
            )
        }

        return PageRoutingResult(
            decision = PageRouteDecision.ACCEPT_NATIVE,
            confidence = 0.95f,
            reason = "clean_native_p${metrics.pageIndex}"
        )
    }

    /**
     * Checks whether an OCR line overlaps significantly with an already extracted native line
     * so selective OCR never duplicates native text.
     */
    fun overlapsNative(ocrRect: NormalizedRect, nativeRects: List<NormalizedRect>, iouThreshold: Float = 0.35f): Boolean {
        for (nr in nativeRects) {
            val interLeft = maxOf(ocrRect.left, nr.left)
            val interTop = maxOf(ocrRect.top, nr.top)
            val interRight = minOf(ocrRect.right, nr.right)
            val interBottom = minOf(ocrRect.bottom, nr.bottom)
            if (interRight <= interLeft || interBottom <= interTop) continue
            val interArea = (interRight - interLeft) * (interBottom - interTop)
            val ocrArea = ((ocrRect.right - ocrRect.left) * (ocrRect.bottom - ocrRect.top)).coerceAtLeast(1e-6f)
            if (interArea / ocrArea >= iouThreshold) return true
        }
        return false
    }
}
