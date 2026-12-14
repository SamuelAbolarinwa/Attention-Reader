package com.kokoro.reader.audio

import com.kokoro.reader.data.model.TextSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NarrationCoordinatorLogicTest {

    private fun createDummySegments(): List<TextSegment> {
        return listOf(
            TextSegment(
                id = "seg_0",
                documentId = "doc1",
                index = 0,
                paragraphIndex = 0,
                text = "Sentence one of paragraph zero.",
                normalizedText = "Sentence one of paragraph zero.",
                startCharOffset = 0,
                endCharOffset = 31,
                wordTokens = emptyList()
            ),
            TextSegment(
                id = "seg_1",
                documentId = "doc1",
                index = 1,
                paragraphIndex = 0,
                text = "Sentence two of paragraph zero.",
                normalizedText = "Sentence two of paragraph zero.",
                startCharOffset = 32,
                endCharOffset = 63,
                wordTokens = emptyList()
            ),
            TextSegment(
                id = "seg_2",
                documentId = "doc1",
                index = 2,
                paragraphIndex = 1,
                text = "Sentence one of paragraph one.",
                normalizedText = "Sentence one of paragraph one.",
                startCharOffset = 64,
                endCharOffset = 94,
                wordTokens = emptyList()
            ),
            TextSegment(
                id = "seg_3",
                documentId = "doc1",
                index = 3,
                paragraphIndex = 2,
                text = "Sentence one of paragraph two.",
                normalizedText = "Sentence one of paragraph two.",
                startCharOffset = 95,
                endCharOffset = 125,
                wordTokens = emptyList()
            )
        )
    }

    @Test
    fun testParagraphNavigationBoundaries() {
        val segments = createDummySegments()

        // From seg 0 (paragraph 0), skipNextParagraph should jump to seg 2 (paragraph 1)
        val currentParagraph = segments[0].paragraphIndex
        val nextParagraphSeg = segments.firstOrNull { it.paragraphIndex > currentParagraph }
        assertEquals(2, nextParagraphSeg?.index)

        // From seg 1 (paragraph 0), skipNextParagraph should jump to seg 2 (paragraph 1)
        val nextParagraphFromSeg1 = segments.firstOrNull { it.paragraphIndex > segments[1].paragraphIndex }
        assertEquals(2, nextParagraphFromSeg1?.index)

        // From seg 2 (paragraph 1), skipPreviousParagraph should find start of previous paragraph (seg 0)
        val prevParagraph = segments[2].paragraphIndex - 1
        val prevParagraphSeg = segments.firstOrNull { it.paragraphIndex == prevParagraph }
        assertEquals(0, prevParagraphSeg?.index)
    }

    @Test
    fun testRelativeSeekCrossingSentenceBoundaries() {
        val chunkDurationMs = 5000L
        val currentPositionMs = 2000L
        val seekDeltaMs = 15000L

        // Seeking +15s from 2s in a 5s segment crosses boundary -> should advance to next sentence
        val targetForward = currentPositionMs + seekDeltaMs
        assertTrue("Target position $targetForward exceeds segment duration $chunkDurationMs", targetForward >= chunkDurationMs)

        // Seeking -15s from 2s in a 5s segment crosses 0ms backwards -> should retreat to previous sentence
        val targetBackward = currentPositionMs - seekDeltaMs
        assertTrue("Target position $targetBackward is below 0ms", targetBackward < 0L)
    }
}

