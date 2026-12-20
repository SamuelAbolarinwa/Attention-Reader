package com.kokoro.reader.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSegmenterTest {

    @Test
    fun testSentenceSplittingWithAbbreviationsAndDecimals() {
        val text = "Dr. Stone visited Paris. The price was $3.14 per liter! E.g. he loved it."
        val segments = TextSegmenter.segmentDocument("test_doc", text)

        assertTrue(segments.isNotEmpty())
        // Ensure "Dr." didn't cause an accidental split
        val firstSeg = segments[0]
        assertTrue(firstSeg.text.startsWith("Dr. Stone visited Paris."))
    }

    @Test
    fun testAdaptiveChunkingFirstChunkShort() {
        val longParagraph = """
            Artificial intelligence has transformed modern software engineering in unprecedented ways.
            With neural text to speech models like Kokoro, mobile devices can synthesize studio quality speech completely offline.
            This eliminates cloud latency, subscription fees, and privacy concerns for daily book reading.
            Offline neural execution on ARM64 processors requires careful memory management and progressive streaming pipelines.
            The user interface must remain silky smooth and responsive at all times during heavy neural tensor calculations.
        """.trimIndent()

        val segments = TextSegmenter.segmentDocument("doc_adaptive", longParagraph)
        assertTrue("Should produce multiple adaptive chunks", segments.size >= 2)

        // Verify first chunk is kept compact (~20-45 words) for 2-5s initial audio latency
        val firstChunkWords = segments[0].wordCount
        assertTrue("First chunk should be compact for fast start (was $firstChunkWords words)", firstChunkWords in 5..50)
    }

    @Test
    fun testWordTokensExtraction() {
        val text = "Kokoro Reader 2026."
        val segments = TextSegmenter.segmentDocument("doc_tokens", text)

        assertEquals(1, segments.size)
        val tokens = segments[0].wordTokens
        assertEquals(3, tokens.size)
        assertEquals("Kokoro", tokens[0].word)
        assertEquals("Reader", tokens[1].word)
        assertEquals("2026", tokens[2].word)
    }

    @Test
    fun testEmptyAndWhitespaceInput() {
        val emptySegments = TextSegmenter.segmentDocument("empty_doc", "")
        assertTrue(emptySegments.isEmpty())

        val whitespaceSegments = TextSegmenter.segmentDocument("ws_doc", "   \n\n\t  ")
        assertTrue(whitespaceSegments.isEmpty())
    }

    @Test
    fun testMultipleParagraphSeparation() {
        val text = "Paragraph one sentence one. Paragraph one sentence two.\n\nParagraph two sentence one."
        val segments = TextSegmenter.segmentDocument("p_doc", text)

        val paragraphs = segments.map { it.paragraphIndex }.distinct()
        assertEquals(2, paragraphs.size)
    }

    @Test
    fun testPunctuationRegressionExample() {
        val text = "Dr. Bello tested the motor at 3.14 volts. It stopped. Why?\n\nThe second trial succeeded. See Fig. 2 for the result."
        val segments = TextSegmenter.segmentDocument("reg_doc", text)

        val paragraphs = segments.map { it.paragraphIndex }.distinct()
        assertEquals(2, paragraphs.size)
        // Ensure Dr. and 3.14 stay intact in paragraph 0, and Fig. stays intact in paragraph 1
        assertTrue(segments.any { it.text.contains("Dr. Bello") && it.text.contains("3.14") })
        assertTrue(segments.any { it.text.contains("Fig. 2") && it.paragraphIndex == 1 })
    }
}

