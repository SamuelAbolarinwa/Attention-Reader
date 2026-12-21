package com.kokoro.reader.audio

import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
 * Encapsulates all session-specific mutable resources, separating:
 * - ownership / permanent cancellation ([cancelled])
 * - temporary pause ([paused] + suspending [playGate])
 * - distinct jobs ([initJob], [producerJob], [consumerJob], [trackerJob])
 * - bounded duration-based PCM buffers (upcoming look-ahead + retained history <= 60s)
 * - preserved partial-write chunk offset on pause so zero samples are lost or duplicated.
 */
class PlaybackSession(
    val sessionId: Long,
    val documentId: String,
    val documentTitle: String,
    val contentRevision: Long,
    val segments: List<TextSegment>,
    val voice: KokoroVoice,
    val sampleRate: Int = 24000,
    @Volatile var speed: Float,
    @Volatile var pitchSemitones: Float,
    val startSegmentIndex: Int,
    val startCharOffset: Int
) {
    // Bounded duration-based buffering targets (~5.76 MB max at 24 kHz mono Float32)
    val normalAheadTargetSamples: Long = sampleRate.toLong() * 30L      // 30s upcoming
    val highSpeedAheadTargetSamples: Long = sampleRate.toLong() * 45L   // 45s upcoming at >= 1.25x
    val maxHistorySamples: Long = sampleRate.toLong() * 15L             // 15s previous retained
    val maxCombinedSamples: Long = sampleRate.toLong() * 60L            // 60s combined cap
    val lowWatermarkSamples: Long = sampleRate.toLong() * 8L            // 8s low watermark

    val targetAheadSamples: Long
        get() = if (speed >= 1.25f) highSpeedAheadTargetSamples else normalAheadTargetSamples

    // Session lifecycle flags
    val cancelled = AtomicBoolean(false)
    val paused = AtomicBoolean(false)
    val producerFinished = AtomicBoolean(false)
    val skipPrefillRequested = AtomicBoolean(false)
    val outputStarted = AtomicBoolean(false)

    // Suspending gates (zero busy-waiting while paused or backpressured)
    private val playGate = MutableStateFlow(true)
    private val bufferSignal = MutableStateFlow(0L)

    // Ephemeral PCM buffers owned exclusively by this session
    val pcmQueue = ConcurrentLinkedDeque<BufferedPcmChunk>()
    val historyQueue = ConcurrentLinkedDeque<BufferedPcmChunk>()
    val bufferedSamples = AtomicLong(0L)      // upcoming unread samples in pcmQueue
    val historySamples = AtomicLong(0L)       // retained played samples in historyQueue
    val timeline = CopyOnWriteArrayList<SegmentTimelineEntry>()
    val writtenFramesTotal = AtomicLong(0L)

    // Preserved partial chunk across pause/interruptions so no unwritten PCM is ever dropped
    @Volatile var pendingChunk: BufferedPcmChunk? = null
    @Volatile var pendingChunkOffset: Int = 0

    // Session audible position & pause metadata
    val activeSegmentIndex = AtomicInteger(startSegmentIndex.coerceIn(0, maxOf(0, segments.lastIndex)))
    val activeWordIndex = AtomicInteger(0)
    @Volatile var pausedAtMs: Long = 0L

    // Distinct job references (initJob is NEVER overwritten by producerJob)
    @Volatile var initJob: Job? = null
    @Volatile var producerJob: Job? = null
    @Volatile var consumerJob: Job? = null
    @Volatile var trackerJob: Job? = null

    @Volatile var sessionGeneratedSamples: Long = 0L
    @Volatile var sessionUnderruns: Int = 0
    @Volatile var autoRecoveryAttempted: Boolean = false

    /** True while this session remains valid/owned (even if temporarily paused). */
    fun isOwned(): Boolean = !cancelled.get()

    /** True only when owned AND permitted to play/consume. */
    fun isPlayingPermitted(): Boolean = !cancelled.get() && !paused.get()

    fun setPaused(pause: Boolean, nowMs: Long = System.currentTimeMillis()) {
        paused.set(pause)
        pausedAtMs = if (pause) nowMs else 0L
        playGate.value = !pause
    }

    /** Suspends cleanly until resumed or permanently cancelled (zero polling while paused). */
    suspend fun awaitUnpausedOrCancelled(): Boolean {
        if (cancelled.get()) return false
        if (!paused.get()) return true
        playGate.first { !paused.get() || cancelled.get() }
        return !cancelled.get()
    }

    /** Notifies producer whenever consumer drains upcoming PCM below target. */
    fun notifyBufferConsumed() {
        bufferSignal.value = bufferSignal.value + 1L
    }

    /** Suspends producer while upcoming buffer is at/above bounded target (or paused once capped). */
    suspend fun awaitBufferRoom(): Boolean {
        while (!cancelled.get()) {
            val ahead = bufferedSamples.get()
            val combined = ahead + historySamples.get()
            val aheadLimit = if (paused.get()) minOf(targetAheadSamples, maxCombinedSamples - historySamples.get()) else targetAheadSamples
            if (ahead < aheadLimit && combined < maxCombinedSamples) {
                return true
            }
            val seen = bufferSignal.value
            bufferSignal.first { it != seen || cancelled.get() }
        }
        return false
    }

    /** Enqueues newly synthesized audio and enforces bounded combined PCM cap. */
    fun enqueueUpcoming(chunk: BufferedPcmChunk): Long {
        if (chunk.samples.isNotEmpty()) {
            // Trim oldest history first if combined budget would overflow
            while (bufferedSamples.get() + historySamples.get() + chunk.samples.size > maxCombinedSamples) {
                val dropped = historyQueue.pollFirst() ?: break
                historySamples.addAndGet(-dropped.samples.size.toLong()).coerceAtLeast(0L)
            }
        }
        pcmQueue.addLast(chunk)
        return bufferedSamples.addAndGet(chunk.samples.size.toLong())
    }

    /** Records played audio into bounded history (capped at 15s and combined 60s). */
    fun retainPlayed(chunk: BufferedPcmChunk) {
        if (chunk.samples.isEmpty()) return
        historyQueue.addLast(chunk)
        var totalHist = historySamples.addAndGet(chunk.samples.size.toLong())
        while (totalHist > maxHistorySamples || totalHist + bufferedSamples.get() > maxCombinedSamples) {
            val oldest = historyQueue.pollFirst() ?: break
            totalHist = historySamples.addAndGet(-oldest.samples.size.toLong()).coerceAtLeast(0L)
        }
    }

    fun hasBufferedAudio(): Boolean = pendingChunk != null || bufferedSamples.get() > 0L

    /** Permanently cancels this session and clears ONLY this session's buffers and jobs. */
    fun shutdown() {
        cancelled.set(true)
        paused.set(true)
        playGate.value = true
        bufferSignal.value = bufferSignal.value + 1L
        initJob?.cancel()
        producerJob?.cancel()
        consumerJob?.cancel()
        trackerJob?.cancel()
        initJob = null
        producerJob = null
        consumerJob = null
        trackerJob = null
        pendingChunk = null
        pendingChunkOffset = 0
        pcmQueue.clear()
        historyQueue.clear()
        bufferedSamples.set(0L)
        historySamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
    }
}
