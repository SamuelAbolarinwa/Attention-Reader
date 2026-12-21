package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.data.model.TextSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductionRefinementTest {

    @Test
    fun ppDocLayoutSUses23ClassesAndScalesNormalizedCoords() {
        assertEquals(23, PPDocLayoutS.LABELS.size)
        assertEquals("table", PPDocLayoutS.labelForId(8))
        assertEquals("aside_text", PPDocLayoutS.labelForId(22))
        assertEquals(BlockType.TABLE, PPDocLayoutS.toBlockType("table"))
        assertEquals(BlockType.FOOTNOTE, PPDocLayoutS.toBlockType("formula_number"))

        val rows: Array<Any> = arrayOf(
            floatArrayOf(8f, 0.91f, 100f, 200f, 900f, 600f),
            floatArrayOf(2f, 0.20f, 10f, 10f, 50f, 50f) // below minScore=0.35
        )
        val dets = PPDocLayoutOnnxDetector.decodeDetections(rows, count = 2, origW = 1000, origH = 1000, minScore = 0.35f)
        assertEquals(1, dets.size)
        assertEquals(BlockType.TABLE, dets[0].blockType)
        assertEquals(0.1f, dets[0].rect.left, 1e-4f)
        assertEquals(0.6f, dets[0].rect.bottom, 1e-4f)
    }

    @Test
    fun tableReconstructorPreservesHeadersAndRows() {
        val spans = listOf(
            TableCellSpan("Layer", NormalizedRect(0.05f, 0.10f, 0.25f, 0.13f)),
            TableCellSpan("Service", NormalizedRect(0.35f, 0.10f, 0.60f, 0.13f)),
            TableCellSpan("Fallback", NormalizedRect(0.70f, 0.10f, 0.95f, 0.13f)),
            TableCellSpan("Speech Recognition", NormalizedRect(0.05f, 0.16f, 0.28f, 0.19f)),
            TableCellSpan("Groq Whisper", NormalizedRect(0.35f, 0.16f, 0.60f, 0.19f)),
            TableCellSpan("Free Tier", NormalizedRect(0.70f, 0.16f, 0.95f, 0.19f))
        )
        val table = TableReconstructor.reconstructFromSpans(spans)
        assertNotNull(table)
        val speakable = table!!.toSpeakableText()
        assertTrue(speakable.contains("Speech Recognition. Service: Groq Whisper. Fallback: Free Tier."))
    }

    @Test
    fun contentIntegrityDetectsLossAndTriggersFallback() {
        val src = listOf("Alpha beta gamma delta", "Epsilon zeta eta theta")
        val partialBlock = listOf(
            DocumentBlock("b0", "doc1", 0, BlockType.PARAGRAPH, displayText = "Alpha beta", speakableText = "Alpha beta", anchor = SourceAnchor())
        )
        val report = ContentIntegrity.verifyPageIntegrity(0, src, partialBlock)
        assertTrue(report.fallbackTriggered)
        assertTrue(report.coverageRatio < 0.5f)

        val fullBlock = listOf(
            DocumentBlock("b0", "doc1", 0, BlockType.PARAGRAPH, displayText = "Alpha beta gamma delta Epsilon zeta eta theta", speakableText = "Alpha beta gamma delta Epsilon zeta eta theta", anchor = SourceAnchor())
        )
        val okReport = ContentIntegrity.verifyPageIntegrity(0, src, fullBlock)
        assertFalse(okReport.fallbackTriggered)
    }

    @Test
    fun searchAndChapterExtractionWorkConservatively() {
        val blocks = listOf(
            DocumentBlock("b0", "d1", 0, BlockType.HEADING, headingLevel = 1, displayText = "Chapter 1: Foundations", speakableText = "Chapter 1: Foundations", anchor = SourceAnchor(pageIndex = 0)),
            DocumentBlock("b1", "d1", 1, BlockType.PARAGRAPH, displayText = "Neural audio synthesis runs offline.", speakableText = "Neural audio synthesis runs offline.", anchor = SourceAnchor(pageIndex = 0)),
            DocumentBlock("b2", "d1", 2, BlockType.HEADING, headingLevel = 1, displayText = "Chapter 2: Architecture", speakableText = "Chapter 2: Architecture", anchor = SourceAnchor(pageIndex = 1))
        )
        val segs = listOf(
            TextSegment("s0", "d1", 0, 0, "Chapter 1: Foundations", "Chapter 1: Foundations", 0, 22, emptyList(), blockId = "b0", pageIndex = 0),
            TextSegment("s1", "d1", 1, 1, "Neural audio synthesis runs offline.", "Neural audio synthesis runs offline.", 23, 59, emptyList(), blockId = "b1", pageIndex = 0),
            TextSegment("s2", "d1", 2, 2, "Chapter 2: Architecture", "Chapter 2: Architecture", 60, 83, emptyList(), blockId = "b2", pageIndex = 1)
        )

        val matches = DocumentSearchEngine.search(segs, "audio synthesis")
        assertEquals(1, matches.size)
        assertEquals(1, matches[0].segmentIndex)

        val chapters = ChapterExtractor.extractChapters(blocks, segs)
        assertEquals(2, chapters.size)
        assertEquals(2, ChapterExtractor.firstSegmentForPage(segs, 1))
    }
}
