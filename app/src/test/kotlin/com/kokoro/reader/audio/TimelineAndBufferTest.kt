package com.kokoro.reader.audio

import com.kokoro.reader.data.model.WordToken
import com.kokoro.reader.tts.TimingExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineAndBufferTest {

    @Test
    fun wordTimingClampsDuringTrailingPause() {
        val tokens = listOf(
            WordToken(0, "Hello", 0, 5),
            WordToken(1, "world", 6, 11)
        )
        val timings = TimingExtractor.computeWordTimings(tokens, totalDurationMs = 1000L)
        // Clamped at spokenDurationMs even when trailing pause extends frame range
        assertEquals(1, TimingExtractor.findActiveWordIndex(timings, 1000L))
        assertEquals(0, TimingExtractor.findActiveWordIndex(timings, 0L))
    }

    @Test
    fun bufferWatermarksAreOrderedAndBounded() {
        assertTrue(NarrationCoordinator.INITIAL_STARTUP_SAMPLES < NarrationCoordinator.LOW_WATERMARK_SAMPLES)
        assertTrue(NarrationCoordinator.LOW_WATERMARK_SAMPLES < NarrationCoordinator.HIGH_SPEED_PREFILL_SAMPLES)
        assertTrue(NarrationCoordinator.HIGH_SPEED_PREFILL_SAMPLES <= NarrationCoordinator.HIGH_WATERMARK_SAMPLES)
        assertEquals(30 * NarrationCoordinator.SAMPLE_RATE, NarrationCoordinator.HIGH_WATERMARK_SAMPLES)
    }
}
