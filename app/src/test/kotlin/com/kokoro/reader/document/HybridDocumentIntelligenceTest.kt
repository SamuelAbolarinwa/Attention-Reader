package com.kokoro.reader.document

import com.kokoro.reader.data.model.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridDocumentIntelligenceTest {

    @Test
    fun routerSelectsOcrAndXyCutAppropriately() {
        val emptyPage = PageQualityMetrics(0, 0, 0, 0, 0, 0f)
        assertEquals(PageRouteDecision.FULL_PAGE_OCR, DocumentRouter.routePage(emptyPage).decision)

        val twoColPage = PageQualityMetrics(1, 2400, 48, 0, 0, 0.5f)
        assertEquals(PageRouteDecision.GEOMETRIC_XY_CUT, DocumentRouter.routePage(twoColPage).decision)

        val cleanPage = PageQualityMetrics(2, 1800, 36, 0, 0, 0f)
        assertEquals(PageRouteDecision.ACCEPT_NATIVE, DocumentRouter.routePage(cleanPage).decision)
    }

    @Test
    fun xyCutOrdersFullWidthHeaderBeforeLeftColumnBeforeRightColumn() {
        data class Line(val label: String, val rect: NormalizedRect)
        val lines = listOf(
            Line("right1", NormalizedRect(0.55f, 0.20f, 0.92f, 0.25f)),
            Line("left1", NormalizedRect(0.08f, 0.20f, 0.45f, 0.25f)),
            Line("title", NormalizedRect(0.10f, 0.05f, 0.90f, 0.12f)),
            Line("left2", NormalizedRect(0.08f, 0.30f, 0.45f, 0.35f))
        )
        val ordered = GeometricReadingOrder.orderLines(lines) { it.rect }.map { it.label }
        assertEquals(listOf("title", "left1", "left2", "right1"), ordered)
    }

    @Test
    fun overlapDeduplicationPreventsDuplicateOcr() {
        val nativeRects = listOf(NormalizedRect(0.1f, 0.2f, 0.8f, 0.26f))
        assertTrue(DocumentRouter.overlapsNative(NormalizedRect(0.12f, 0.205f, 0.78f, 0.255f), nativeRects))
        assertFalse(DocumentRouter.overlapsNative(NormalizedRect(0.1f, 0.6f, 0.8f, 0.66f), nativeRects))
    }

    @Test
    fun contextAwareGroupingCombinesRelatedSentencesWithoutSplittingMidSentence() {
        val para = "First short sentence. Second short sentence. Third short sentence. Fourth short sentence."
        val segs = TextSegmenter.segmentDocument("doc_ctx", para)
        // First chunk is fast (~14-22 words), remaining sentences group together into one natural utterance
        assertTrue(segs.size <= 3)
        assertTrue(segs.all { it.text.endsWith(".") })
    }
}
