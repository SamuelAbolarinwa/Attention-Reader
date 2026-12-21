package com.kokoro.reader.audio

import com.kokoro.reader.data.model.TextSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NarrationReliabilityTest {

    private fun seg(idx: Int, para: Int, text: String) = TextSegment(
        id = "doc_seg_$idx",
        documentId = "doc",
        index = idx,
        paragraphIndex = para,
        text = text,
        normalizedText = text,
        startCharOffset = idx * 20,
        endCharOffset = idx * 20 + text.length,
        wordTokens = emptyList()
    )

    @Test
    fun resolveResumeIndexPrefersExactSentenceThenParagraphThenNearest() {
        val segments = listOf(
            seg(0, 0, "First sentence."),
            seg(1, 0, "Second sentence."),
            seg(2, 1, "Next paragraph start."),
            seg(3, 1, "Next paragraph detail.")
        )

        val exactAnchor = ResumeAnchor("doc", 2, 1, 3, 40, "v1", 1.0f, 0f)
        assertEquals(2, NarrationResumeResolver.resolveResumeIndex(exactAnchor, fallbackIndex = 0, segments = segments))

        val outOfRangeWithValidPara = ResumeAnchor("doc", 9, 1, 0, 180, "v1", 1.0f, 0f)
        assertEquals(2, NarrationResumeResolver.resolveResumeIndex(outOfRangeWithValidPara, fallbackIndex = 0, segments = segments))

        val missingPara = ResumeAnchor("doc", 99, 42, 0, 0, "v1", 1.0f, 0f)
        assertEquals(3, NarrationResumeResolver.resolveResumeIndex(missingPara, fallbackIndex = 10, segments = segments))
        assertEquals(0, NarrationResumeResolver.resolveResumeIndex(missingPara, fallbackIndex = -5, segments = segments))
    }

    @Test
    fun skipsConsecutiveEmptyAndDecorativeSegmentsWithoutStalling() {
        val segments = listOf(
            seg(0, 0, "...."),
            seg(1, 1, "• ◦ ▪"),
            seg(2, 2, "   \uFFFE\u00AD   "),
            seg(3, 3, "______"),
            seg(4, 4, "Real spoken sentence.")
        )
        assertEquals(4, NarrationResumeResolver.findNextSpeakableIndex(segments, startIndex = 0))

        val onlyDecorative = segments.take(4)
        assertNull(NarrationResumeResolver.findNextSpeakableIndex(onlyDecorative, startIndex = 0))
    }

    @Test
    fun skipsNumericCitationOnlySegmentWhenPreferenceEnabled() {
        val segments = listOf(
            seg(0, 0, "[1, 2, 3]"),
            seg(1, 1, "Results remain strong.")
        )
        assertEquals(0, NarrationResumeResolver.findNextSpeakableIndex(segments, 0, skipNumericCitations = false))
        assertEquals(1, NarrationResumeResolver.findNextSpeakableIndex(segments, 0, skipNumericCitations = true))
    }

    @Test
    fun detectsStaleGenerationTokens() {
        assertTrue(NarrationResumeResolver.isCurrentGeneration(workerGen = 5L, activeGen = 5L))
        assertFalse(NarrationResumeResolver.isCurrentGeneration(workerGen = 4L, activeGen = 5L))
    }
}
