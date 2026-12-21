package com.kokoro.reader.audio

import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import kotlinx.coroutines.Job
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class BufferedPcmChunk(
    val segmentIndex: Int,
    val samples: FloatArray,
    val isPause: Boolean = false
)

data class SegmentTimelineEntry(
    val segmentIndex: Int,
    val startFrame: Long,
    val spokenEndFrame: Long,
    val endFrame: Long,
    val spokenDurationMs: Long,
    val isSpokenComplete: Boolean
)

/**
 * Encapsulates all session-specific mutable resources so a cancelled or stale worker
 * can never clear, mutate, or interfere with a newly started playback session.
 */
class PlaybackSession(
    val sessionId: Long,
    val documentId: String,
    val documentTitle: String,
    val segments: List<TextSegment>,
    val voice: KokoroVoice,
    @Volatile var speed: Float,
    @Volatile var pitchSemitones: Float,
    val skipCitations: Boolean,
    val startSegmentIndex: Int,
    val startCharOffset: Int
) {
    val cancelled = AtomicBoolean(false)
    val paused = AtomicBoolean(false)
    val producerFinished = AtomicBoolean(false)
    val skipPrefillRequested = AtomicBoolean(false)

    val pcmQueue = ConcurrentLinkedDeque<BufferedPcmChunk>()
    val bufferedSamples = AtomicLong(0L)
    val timeline = CopyOnWriteArrayList<SegmentTimelineEntry>()
    val writtenFramesTotal = AtomicLong(0L)

    val activeSegmentIndex = AtomicInteger(startSegmentIndex.coerceIn(0, maxOf(0, segments.lastIndex)))
    val activeWordIndex = AtomicInteger(0)

    @Volatile var producerJob: Job? = null
    @Volatile var consumerJob: Job? = null
    @Volatile var trackerJob: Job? = null

    @Volatile var sessionGeneratedSamples: Long = 0L
    @Volatile var sessionSynthWallMs: Long = 0L
    @Volatile var sessionMinLeadSec: Float = Float.MAX_VALUE
    @Volatile var sessionUnderruns: Int = 0
    val sessionBufferingReasons = CopyOnWriteArrayList<String>()

    fun isActive(): Boolean = !cancelled.get() && !paused.get()

    /**
     * Deterministically invalidates this session's ownership, cancels its coroutine workers,
     * and clears ONLY this session's ephemeral buffers without blocking the caller or
     * touching any newer session.
     */
    fun shutdown() {
        cancelled.set(true)
        paused.set(true)
        producerJob?.cancel()
        consumerJob?.cancel()
        trackerJob?.cancel()
        producerJob = null
        consumerJob = null
        trackerJob = null
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
    }
}
