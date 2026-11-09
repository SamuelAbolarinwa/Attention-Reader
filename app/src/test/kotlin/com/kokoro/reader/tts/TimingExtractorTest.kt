package com.kokoro.reader.tts

import com.kokoro.reader.data.model.WordToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimingExtractorTest {

    @Test
    fun testWordTimingsComputation() {
        val tokens = listOf(
            WordToken(0, "Kokoro", 0, 6),
            WordToken(1, "offline", 7, 14),
            WordToken(2, "reader", 15, 21)
        )

        val totalMs = 1500L
        val timings = TimingExtractor.computeWordTimings(tokens, totalMs)

        assertEquals(3, timings.size)
        assertEquals("Kokoro", timings[0].word)
        assertEquals(0L, timings[0].startMs)
        assertTrue(timings[0].endMs > 0L)

        // Monotonic timestamps
        assertEquals(timings[0].endMs, timings[1].startMs)
        assertEquals(timings[1].endMs, timings[2].startMs)
        assertEquals(totalMs, timings[2].endMs)
    }

    @Test
    fun testFindActiveWordIndex() {
        val tokens = listOf(
            WordToken(0, "First", 0, 5),
            WordToken(1, "Second", 6, 12),
            WordToken(2, "Third", 13, 18)
        )
        val timings = TimingExtractor.computeWordTimings(tokens, 3000L)

        // Test beginning of audio
        val idx0 = TimingExtractor.findActiveWordIndex(timings, 50L)
        assertEquals(0, idx0)

        // Test middle
        val midMs = timings[1].startMs + 50L
        val idx1 = TimingExtractor.findActiveWordIndex(timings, midMs)
        assertEquals(1, idx1)

        // Test end
        val idxEnd = TimingExtractor.findActiveWordIndex(timings, 2999L)
        assertEquals(2, idxEnd)
    }

    @Test
    fun testEmptyWordTokens() {
        val timings = TimingExtractor.computeWordTimings(emptyList(), 1000L)
        assertTrue(timings.isEmpty())

        val idx = TimingExtractor.findActiveWordIndex(emptyList(), 500L)
        assertEquals(-1, idx)
    }
}

