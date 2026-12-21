package com.kokoro.reader.audio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.tts.KokoroEngine
import com.kokoro.reader.tts.TimingExtractor
import com.kokoro.reader.tts.TtsDiagnosticsTracker
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Buffered PCM chunk produced by Phonon streaming inference and consumed by AudioTrack.
 */
private data class BufferedPcmChunk(
    val segmentIndex: Int,
    val samples: FloatArray,
    val isPause: Boolean = false
)

/**
 * Maps a played hardware audio frame range [startFrame, endFrame) to a DocumentSegment.
 * Separates [spokenEndFrame] (actual speech) from trailing pause frames so word timing
 * never races ahead or stretches across silence.
 */
private data class SegmentTimelineEntry(
    val segmentIndex: Int,
    val startFrame: Long,
    val spokenEndFrame: Long,
    val endFrame: Long,
    val spokenDurationMs: Long,
    val isSpokenComplete: Boolean
)

/**
 * NarrationCoordinator is the authoritative central engine managing Phonon 31M streaming
 * text-to-speech, bounded adaptive PCM buffering (high/low watermarks), continuous MODE_STREAM
 * AudioTrack playback, sample-accurate timeline highlighting, 15-second seeking, and Media3 sync.
 */
class NarrationCoordinator(
    private val context: Context,
    private val ttsEngine: KokoroEngine,
    private val cacheManager: AudioCacheManager,
    private val playerEngine: AudioPlayerEngine,
    private val documentRepository: DocumentRepository,
    private val preferences: ReaderPreferences
) {
    companion object {
        private const val TAG = "NarrationCoordinator"
        const val SAMPLE_RATE = 24000
        const val SEEK_DELTA_MS = 15000L

        // Bounded adaptive buffer watermarks (at 24 kHz mono)
        const val INITIAL_STARTUP_SAMPLES = SAMPLE_RATE            // 1.0s audio for fast warm start
        const val LOW_WATERMARK_SAMPLES = SAMPLE_RATE * 3          // 3s low watermark
        const val HIGH_WATERMARK_SAMPLES = SAMPLE_RATE * 30        // 30s high watermark
        const val HIGH_SPEED_PREFILL_SAMPLES = SAMPLE_RATE * 12    // 12s prefill at >= 1.25x or after starvation

        // Natural punctuation & paragraph pauses (audio timeline frames, overridden not stacked)
        private const val SENTENCE_PAUSE_SAMPLES = (SAMPLE_RATE * 0.28).toInt()  // ~280ms
        private const val PARAGRAPH_PAUSE_SAMPLES = (SAMPLE_RATE * 0.62).toInt() // ~620ms
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val singleFlight = SingleFlightExecutor()

    // Monotonic session ID to invalidate obsolete streaming requests immediately
    private val sessionGenId = AtomicLong(0L)

    // Authoritative document state
    private var currentDocumentId: String = ""
    private var currentTitle: String = ""
    private var segments: List<TextSegment> = emptyList()

    @Volatile
    var activeSegmentIndex: Int = 0
        private set

    @Volatile
    var activeWordIndex: Int = 0
        private set

    @Volatile
    var currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        private set

    @Volatile
    var currentSpeed: Float = 1.0f
        private set

    // Streaming PCM queue & watermarks
    private val pcmQueue = ConcurrentLinkedDeque<BufferedPcmChunk>()
    private val bufferedSamples = AtomicLong(0L)
    private val producerFinished = AtomicBoolean(false)
    private val isPlaybackPaused = AtomicBoolean(false)

    // Sample-accurate playback timeline
    private val timeline = CopyOnWriteArrayList<SegmentTimelineEntry>()
    private val writtenFramesTotal = AtomicLong(0L)

    // Active coroutine jobs
    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    private var trackerJob: Job? = null
    private var seekDebounceJob: Job? = null

    // Prefill & rapid seek state
    private val skipPrefillRequested = AtomicBoolean(false)
    @Volatile private var pendingSeekSegment: Int? = null
    @Volatile private var pendingStartWordOffsetChar: Int = 0

    // Debug-only session summary metrics
    private var sessionGeneratedSamples = 0L
    private var sessionSynthWallMs = 0L
    private var sessionMinLeadSec = Float.MAX_VALUE
    private var sessionUnderruns = 0
    private var sessionSeeks = 0
    private val sessionBufferingReasons = mutableListOf<String>()

    private val wakeLock: PowerManager.WakeLock? by lazy {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AttentionReader::NarrationWakeLock")?.apply {
            setReferenceCounted(false)
        }
    }

    fun acquireNarrationWakeLock() {
        try {
            wakeLock?.let { if (!it.isHeld) it.acquire(30 * 60 * 1000L) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire narration wake lock: ${e.message}")
        }
    }

    fun releaseNarrationWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release narration wake lock: ${e.message}")
        }
    }

    // StateFlows for UI & Media3
    private val _playbackState = MutableStateFlow<AudioPlaybackState>(AudioPlaybackState.Idle)
    val playbackState: StateFlow<AudioPlaybackState> = _playbackState.asStateFlow()

    private val _currentActiveSegment = MutableStateFlow<TextSegment?>(null)
    val currentActiveSegment: StateFlow<TextSegment?> = _currentActiveSegment.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _bufferedDurationSec = MutableStateFlow(0f)
    val bufferedDurationSec: StateFlow<Float> = _bufferedDurationSec.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _documentTitle = MutableStateFlow("")
    val documentTitle: StateFlow<String> = _documentTitle.asStateFlow()

    private val _activeDocumentId = MutableStateFlow("")
    val activeDocumentId: StateFlow<String> = _activeDocumentId.asStateFlow()

    private val _progressFraction = MutableStateFlow(0f)
    val progressFraction: StateFlow<Float> = _progressFraction.asStateFlow()

    fun isDocumentActive(documentId: String): Boolean {
        val state = _playbackState.value
        return currentDocumentId == documentId &&
            (state is AudioPlaybackState.Playing ||
                state is AudioPlaybackState.Paused ||
                state is AudioPlaybackState.Buffering ||
                state is AudioPlaybackState.Preparing ||
                state is AudioPlaybackState.LoadingModel)
    }

    var onSegmentChanged: ((Int) -> Unit)? = null

    init {
        playerEngine.onAudioFocusPaused = {
            if (_playbackState.value is AudioPlaybackState.Playing) {
                pause()
            }
        }
    }

    /**
     * Prepares a document for narration without blocking the UI thread.
     */
    fun prepareDocument(
        documentId: String,
        title: String,
        documentSegments: List<TextSegment>,
        startIndex: Int = 0,
        voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
        speed: Float = 1.0f
    ) {
        if (currentDocumentId == documentId && segments == documentSegments) {
            activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
            return
        }

        stop()
        currentDocumentId = documentId
        _activeDocumentId.value = documentId
        currentTitle = title
        _documentTitle.value = title
        segments = documentSegments
        activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
        activeWordIndex = 0
        _progressFraction.value = if (segments.isNotEmpty()) activeSegmentIndex.toFloat() / segments.size else 0f
        currentVoice = voice
        currentSpeed = speed
        playerEngine.setStreamSpeed(speed)
        _playbackState.value = AudioPlaybackState.Idle

        if (segments.isNotEmpty()) {
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        }
    }

    /**
     * Starts streaming narration from [startIndex] using single-flight protection so rapid
     * button presses never spawn duplicate inference or playback sessions.
     */
    fun play(startIndex: Int = activeSegmentIndex, wordIndex: Int = 0) {
        if (segments.isEmpty()) return

        val targetIndex = startIndex.coerceIn(0, segments.lastIndex)
        val seg = segments[targetIndex]
        val startChar = if (wordIndex > 0 && wordIndex in seg.wordTokens.indices) {
            (seg.wordTokens[wordIndex].startChar - seg.startCharOffset).coerceIn(0, seg.text.length)
        } else 0
        pendingStartWordOffsetChar = startChar
        scope.launch {
            singleFlight.executeGuarded("play_${currentDocumentId}_${targetIndex}_$wordIndex") {
                startStreamingFrom(targetIndex, startChar)
            }
        }
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        if (segments.isEmpty()) return
        val targetIndex = segmentIndex.coerceIn(0, segments.lastIndex)
        activeSegmentIndex = targetIndex
        activeWordIndex = wordIndex.coerceAtLeast(0)
        _currentActiveSegment.value = segments.getOrNull(targetIndex)
        onSegmentChanged?.invoke(targetIndex)
        play(targetIndex, wordIndex)
    }

    fun forceStartNow() {
        skipPrefillRequested.set(true)
    }

    fun cancelPrefill() {
        sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()
        _isBuffering.value = false
        _playbackState.value = AudioPlaybackState.Paused(activeSegmentIndex, 0L, 0L)
    }

    private suspend fun startStreamingFrom(startIndex: Int, startCharOffset: Int = 0) {
        val myGen = sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()
        acquireNarrationWakeLock()

        activeSegmentIndex = startIndex
        activeWordIndex = 0
        skipPrefillRequested.set(false)
        _currentActiveSegment.value = segments.getOrNull(startIndex)
        _progressFraction.value = if (segments.isNotEmpty()) activeSegmentIndex.toFloat() / segments.size else 0f
        onSegmentChanged?.invoke(startIndex)

        isPlaybackPaused.set(false)
        producerFinished.set(false)
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
        _currentPositionMs.value = 0L
        _bufferedDurationSec.value = 0f

        sessionGeneratedSamples = 0L
        sessionSynthWallMs = 0L
        sessionMinLeadSec = Float.MAX_VALUE
        sessionBufferingReasons.clear()

        val playPressTimeMs = SystemClock.elapsedRealtime()

        // 1. Ensure Phonon 13.3M engine is initialized
        if (!ttsEngine.isInitialized()) {
            _playbackState.value = AudioPlaybackState.LoadingModel("Loading voice engine…")
            _isBuffering.value = true
            val app = context.applicationContext as? KokoroReaderApp
            val ok = app?.ensureTtsInitialized() ?: false
            if (!ok || sessionGenId.get() != myGen) {
                if (sessionGenId.get() == myGen) {
                    _isBuffering.value = false
                    _playbackState.value = AudioPlaybackState.Error("Voice engine failed to initialize.")
                }
                return
            }
        }
        if (isPlaybackPaused.get() || sessionGenId.get() != myGen) return

        // 2. Start Media3 foreground service for reliable background & lock-screen playback
        ensureMediaServiceRunning()

        // 3. Enter Preparing state & start producer
        _playbackState.value = AudioPlaybackState.Preparing(
            readyChunks = 0,
            targetChunks = 1,
            progressPercent = 10,
            message = "Preparing audio…"
        )
        _isBuffering.value = true

        val targetPrefillSamples = if (currentSpeed >= 1.25f || sessionUnderruns > 0) {
            HIGH_SPEED_PREFILL_SAMPLES
        } else {
            INITIAL_STARTUP_SAMPLES
        }

        producerJob = scope.launch(Dispatchers.Default) {
            runStreamingProducer(startIndex, startCharOffset, myGen)
        }

        // 4. Wait until adaptive startup buffer is ready, Play Now is tapped, or producer finishes
        while (sessionGenId.get() == myGen &&
            !isPlaybackPaused.get() &&
            !skipPrefillRequested.get() &&
            bufferedSamples.get() < targetPrefillSamples &&
            !producerFinished.get()
        ) {
            val readySec = (bufferedSamples.get().toFloat() / SAMPLE_RATE)
            if (targetPrefillSamples > INITIAL_STARTUP_SAMPLES) {
                val targetSec = targetPrefillSamples / SAMPLE_RATE
                _playbackState.value = AudioPlaybackState.Preparing(
                    readyChunks = readySec.toInt(),
                    targetChunks = targetSec,
                    progressPercent = ((readySec / targetSec) * 100f).toInt().coerceIn(5, 99),
                    message = String.format("Preparing audio — %.1fs / %ds ready", readySec, targetSec)
                )
            }
            delay(30)
        }

        if (sessionGenId.get() != myGen || isPlaybackPaused.get()) return

        if (pcmQueue.isEmpty() && producerFinished.get()) {
            _isBuffering.value = false
            _playbackState.value = AudioPlaybackState.Error("Failed to generate speech audio.")
            return
        }

        // 5. Start continuous MODE_STREAM AudioTrack
        val started = playerEngine.startStreamingSession(currentSpeed)
        if (!started) {
            _isBuffering.value = false
            _playbackState.value = AudioPlaybackState.Error("Failed to initialize audio output.")
            return
        }

        val firstAudibleLatencyMs = SystemClock.elapsedRealtime() - playPressTimeMs
        TtsDiagnosticsTracker.recordTimeToFirstAudible(firstAudibleLatencyMs)
        Log.i(TAG, "Playback started in ${firstAudibleLatencyMs}ms (buffered=${bufferedSamples.get()} samples)")

        _isBuffering.value = false
        _playbackState.value = AudioPlaybackState.Playing(
            segmentIndex = activeSegmentIndex,
            positionMs = 0L,
            totalDurationMs = 0L
        )

        // 6. Launch consumer & hardware-clock highlight tracker
        consumerJob = scope.launch(Dispatchers.IO) {
            runStreamingConsumer(myGen)
        }
        trackerJob = scope.launch(Dispatchers.Default) {
            runPlaybackTracker(myGen)
        }
    }

    private suspend fun runStreamingProducer(startIndex: Int, startCharOffset: Int, myGen: Long) {
        try {
            var segIdx = startIndex
            while (segIdx < segments.size && sessionGenId.get() == myGen) {
                // Respect bounded high watermark
                while (sessionGenId.get() == myGen && bufferedSamples.get() >= HIGH_WATERMARK_SAMPLES) {
                    delay(80)
                }
                if (sessionGenId.get() != myGen) break

                val segment = segments[segIdx]
                val rawSpeechText = if (segIdx == startIndex && startCharOffset > 0 && startCharOffset < segment.text.length) {
                    segment.text.substring(startCharOffset).trim()
                } else {
                    segment.normalizedText.ifBlank { segment.text }
                }
                if (rawSpeechText.isNotBlank()) {
                    var trailingSilenceSamples = 0
                    var producedSamples = 0
                    val synthStartMs = SystemClock.elapsedRealtime()
                    var result = ttsEngine.streamGenerate(
                        text = rawSpeechText,
                        voice = currentVoice,
                        speed = 1.0f
                    ) { pcmFloat ->
                        if (sessionGenId.get() != myGen) {
                            return@streamGenerate false
                        }
                        if (pcmFloat.isNotEmpty()) {
                            producedSamples += pcmFloat.size
                            sessionGeneratedSamples += pcmFloat.size
                            var chunkSilence = 0
                            for (k in pcmFloat.size - 1 downTo 0) {
                                if (kotlin.math.abs(pcmFloat[k]) < 0.008f) chunkSilence++ else break
                            }
                            trailingSilenceSamples = if (chunkSilence == pcmFloat.size) {
                                trailingSilenceSamples + chunkSilence
                            } else {
                                chunkSilence
                            }
                            pcmQueue.addLast(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                            val totalBuffered = bufferedSamples.addAndGet(pcmFloat.size.toLong())
                            _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                        }
                        true
                    }
                    // Bounded single retry on transient failure or unexpected empty output
                    if ((result.isFailure || producedSamples == 0) && sessionGenId.get() == myGen) {
                        delay(120)
                        if (sessionGenId.get() == myGen) {
                            trailingSilenceSamples = 0
                            producedSamples = 0
                            result = ttsEngine.streamGenerate(
                                text = rawSpeechText,
                                voice = currentVoice,
                                speed = 1.0f
                            ) { pcmFloat ->
                                if (sessionGenId.get() != myGen) return@streamGenerate false
                                if (pcmFloat.isNotEmpty()) {
                                    producedSamples += pcmFloat.size
                                    sessionGeneratedSamples += pcmFloat.size
                                    pcmQueue.addLast(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                                    val totalBuffered = bufferedSamples.addAndGet(pcmFloat.size.toLong())
                                    _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                                }
                                true
                            }
                        }
                    }
                    sessionSynthWallMs += (SystemClock.elapsedRealtime() - synthStartMs)

                    if ((result.isFailure || producedSamples == 0) && sessionGenId.get() == myGen) {
                        val msg = result.exceptionOrNull()?.message ?: "Empty speech output"
                        Log.e(TAG, "Phonon synthesis failed on segment $segIdx: $msg")
                        _isBuffering.value = false
                        isPlaybackPaused.set(true)
                        activeSegmentIndex = segIdx
                        _playbackState.value = AudioPlaybackState.Error("Speech generation failed on passage ${segIdx + 1}. Tap Play to retry.")
                        break
                    }

                    // Top up natural punctuation/paragraph pause without stacking on Phonon's trailing silence
                    if (sessionGenId.get() == myGen && segIdx + 1 < segments.size) {
                        val nextSeg = segments[segIdx + 1]
                        val targetPauseMs = com.kokoro.reader.document.ProsodyController.targetTrailingPauseMs(
                            text = segment.text,
                            isParagraphEnd = nextSeg.paragraphIndex > segment.paragraphIndex
                        )
                        val targetPause = ((SAMPLE_RATE * targetPauseMs) / 1000L).toInt()
                        val topUp = (targetPause - trailingSilenceSamples).coerceAtLeast(0)
                        if (topUp > 0) {
                            pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(topUp), isPause = true))
                            val totalBuffered = bufferedSamples.addAndGet(topUp.toLong())
                            _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                        } else {
                            pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                        }
                    } else if (sessionGenId.get() == myGen) {
                        pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                    }
                } else if (sessionGenId.get() == myGen) {
                    pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                }

                segIdx++
            }
        } catch (_: CancellationException) {
            // Expected on seek/stop
        } finally {
            if (sessionGenId.get() == myGen) {
                producerFinished.set(true)
            }
        }
    }

    private suspend fun runStreamingConsumer(myGen: Long) {
        var currentTrackingSeg = -1
        var currentSegStartFrame = 0L

        try {
            while (sessionGenId.get() == myGen) {
                if (isPlaybackPaused.get()) {
                    delay(50)
                    continue
                }

                val chunk = pcmQueue.pollFirst()
                if (chunk == null) {
                    if (producerFinished.get()) {
                        // All audio written; wait for AudioTrack hardware head to finish playing.
                        // Never mark Completed if paused while draining!
                        val totalFrames = writtenFramesTotal.get()
                        while (sessionGenId.get() == myGen &&
                            playerEngine.getStreamPlaybackHeadFrames() < totalFrames - 240
                        ) {
                            if (isPlaybackPaused.get()) {
                                delay(50)
                                continue
                            }
                            delay(50)
                        }
                        if (sessionGenId.get() == myGen && !isPlaybackPaused.get()) {
                            Log.i(TAG, "Document narration completed ($totalFrames frames played).")
                            logSessionSummary("completed")
                            playerEngine.stopStream()
                            releaseNarrationWakeLock()
                            _isBuffering.value = false
                            _playbackState.value = AudioPlaybackState.Completed
                            persistReadingProgress(segments.lastIndex, 0)
                        }
                        break
                    } else {
                        val hwBufferedFrames = (writtenFramesTotal.get() - playerEngine.getStreamPlaybackHeadFrames()).coerceAtLeast(0L)
                        if (hwBufferedFrames > 960L) {
                            // AudioTrack hardware ring buffer still has >40ms of audio playing smoothly;
                            // wait briefly for producer without falsely triggering Buffering state.
                            delay(25)
                            continue
                        }
                        // True underrun: both pcmQueue and AudioTrack hardware buffer are exhausted
                        val underruns = playerEngine.getStreamUnderrunCount()
                        if (!_isBuffering.value) {
                            sessionUnderruns++
                            sessionBufferingReasons.add("underrun@${currentSpeed}x_seg$activeSegmentIndex")
                            Log.w(TAG, "True buffer underrun at segment $activeSegmentIndex (hwFrames=$hwBufferedFrames, audioTrackUnderruns=$underruns) — buffering narration…")
                            _isBuffering.value = true
                            _playbackState.value = AudioPlaybackState.Buffering("Buffering narration…")
                        }
                        while (sessionGenId.get() == myGen &&
                            !isPlaybackPaused.get() &&
                            !producerFinished.get() &&
                            bufferedSamples.get() < minOf(LOW_WATERMARK_SAMPLES, INITIAL_STARTUP_SAMPLES)
                        ) {
                            delay(30)
                        }
                        if (sessionGenId.get() == myGen && !isPlaybackPaused.get()) {
                            _isBuffering.value = false
                            _playbackState.value = AudioPlaybackState.Playing(
                                segmentIndex = activeSegmentIndex,
                                positionMs = _currentPositionMs.value,
                                totalDurationMs = 0L
                            )
                        }
                        continue
                    }
                }

                val remaining = bufferedSamples.addAndGet(-chunk.samples.size.toLong()).coerceAtLeast(0L)
                _bufferedDurationSec.value = remaining.toFloat() / SAMPLE_RATE

                // Write all samples to AudioTrack, retrying short/zero writes before advancing frame accounting
                var writtenTotal = 0
                if (chunk.samples.isNotEmpty()) {
                    var offset = 0
                    while (offset < chunk.samples.size && sessionGenId.get() == myGen) {
                        if (isPlaybackPaused.get()) {
                            delay(40)
                            continue
                        }
                        val slice = if (offset == 0) chunk.samples else chunk.samples.copyOfRange(offset, chunk.samples.size)
                        val writeStartMs = SystemClock.elapsedRealtime()
                        val written = playerEngine.writeStreamFloatPcm(slice)
                        val writeLatencyMs = SystemClock.elapsedRealtime() - writeStartMs
                        if (written > 0) {
                            offset += written
                            writtenTotal += written
                            if (written < slice.size) {
                                Log.w(TAG, "Partial write: $written / ${slice.size} samples (latency=${writeLatencyMs}ms) — retrying remainder")
                            }
                        } else if (written == 0) {
                            delay(10)
                        } else {
                            Log.e(TAG, "AudioTrack write error: $written")
                            break
                        }
                    }
                }
                if (sessionGenId.get() != myGen) break

                // Update segment frame timeline strictly with actually accepted frames
                val startFrame = writtenFramesTotal.get()
                val endFrame = startFrame + writtenTotal
                if (chunk.segmentIndex != currentTrackingSeg) {
                    if (currentTrackingSeg != -1) {
                        val prevIdx = timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                        if (prevIdx >= 0) {
                            val prev = timeline[prevIdx]
                            timeline[prevIdx] = prev.copy(isSpokenComplete = true)
                        }
                    }
                    currentTrackingSeg = chunk.segmentIndex
                    currentSegStartFrame = startFrame
                }
                val lastIdx = timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                val existing = if (lastIdx >= 0) timeline[lastIdx] else null
                val spokenEnd = if (!chunk.isPause) endFrame else (existing?.spokenEndFrame ?: startFrame)
                val spokenDurMs = ((spokenEnd - currentSegStartFrame).coerceAtLeast(0L) * 1000L) / SAMPLE_RATE
                val isComplete = chunk.isPause || (existing?.isSpokenComplete == true)
                val entry = SegmentTimelineEntry(
                    segmentIndex = currentTrackingSeg,
                    startFrame = currentSegStartFrame,
                    spokenEndFrame = spokenEnd,
                    endFrame = endFrame,
                    spokenDurationMs = spokenDurMs,
                    isSpokenComplete = isComplete
                )
                if (lastIdx >= 0) {
                    timeline[lastIdx] = entry
                } else {
                    timeline.add(entry)
                }
                writtenFramesTotal.set(endFrame)
            }
        } catch (_: CancellationException) {
            // Expected on stop/seek
        }
    }

    private suspend fun runPlaybackTracker(myGen: Long) {
        try {
            while (sessionGenId.get() == myGen) {
                if (!isPlaybackPaused.get() && !_isBuffering.value) {
                    val leadSec = bufferedSamples.get().toFloat() / SAMPLE_RATE / currentSpeed.coerceAtLeast(0.5f)
                    if (leadSec < sessionMinLeadSec) sessionMinLeadSec = leadSec

                    val headFrame = playerEngine.getStreamPlaybackHeadFrames()
                    val entry = timeline.lastOrNull { headFrame >= it.startFrame && headFrame < it.endFrame }
                        ?: timeline.lastOrNull { headFrame >= it.startFrame }

                    if (entry != null) {
                        if (entry.segmentIndex != activeSegmentIndex) {
                            activeSegmentIndex = entry.segmentIndex
                            activeWordIndex = -1
                            _progressFraction.value = if (segments.isNotEmpty()) activeSegmentIndex.toFloat() / segments.size else 0f
                            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
                            onSegmentChanged?.invoke(activeSegmentIndex)
                            persistReadingProgress(activeSegmentIndex, 0)
                        }

                        val rawSegPosMs = (((headFrame - entry.startFrame).coerceAtLeast(0L)) * 1000L) / SAMPLE_RATE
                        val boundedSpokenPosMs = rawSegPosMs.coerceAtMost(entry.spokenDurationMs)
                        _currentPositionMs.value = boundedSpokenPosMs
                        _playbackState.value = AudioPlaybackState.Playing(
                            segmentIndex = entry.segmentIndex,
                            positionMs = boundedSpokenPosMs,
                            totalDurationMs = entry.spokenDurationMs
                        )

                        val seg = _currentActiveSegment.value
                        if (seg != null && entry.isSpokenComplete && seg.wordTokens.isNotEmpty() && entry.spokenDurationMs > 0) {
                            val timings = TimingExtractor.computeWordTimings(seg.wordTokens, entry.spokenDurationMs)
                            activeWordIndex = TimingExtractor.findActiveWordIndex(timings, boundedSpokenPosMs)
                        } else {
                            // Reliable sentence fallback while segment is still streaming
                            activeWordIndex = -1
                        }
                    }
                }
                delay(30) // ~33Hz smooth UI highlight sync locked to presented audio clock
            }
        } catch (_: CancellationException) {
            // Expected
        }
    }

    fun pause() {
        val state = _playbackState.value
        if (state !is AudioPlaybackState.Playing && state !is AudioPlaybackState.Buffering && state !is AudioPlaybackState.Preparing) {
            return
        }
        isPlaybackPaused.set(true)
        playerEngine.pauseStream()
        releaseNarrationWakeLock()
        _isBuffering.value = false
        val currentEntry = timeline.lastOrNull { it.segmentIndex == activeSegmentIndex }
        _playbackState.value = AudioPlaybackState.Paused(
            segmentIndex = activeSegmentIndex,
            positionMs = _currentPositionMs.value,
            totalDurationMs = currentEntry?.spokenDurationMs ?: 0L
        )
        persistReadingProgress(activeSegmentIndex, activeWordIndex)
        logSessionSummary("pause")
        Log.i(TAG, "Paused at segment $activeSegmentIndex (buffered audio preserved)")
    }

    fun resume() {
        val state = _playbackState.value
        if (state is AudioPlaybackState.Paused) {
            isPlaybackPaused.set(false)
            acquireNarrationWakeLock()
            val consumerAlive = consumerJob?.isActive == true
            val trackerAlive = trackerJob?.isActive == true
            if (consumerAlive && trackerAlive && playerEngine.resumeStream()) {
                val currentEntry = timeline.lastOrNull { it.segmentIndex == activeSegmentIndex }
                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = activeSegmentIndex,
                    positionMs = _currentPositionMs.value,
                    totalDurationMs = currentEntry?.spokenDurationMs ?: 0L
                )
                Log.i(TAG, "Resumed at segment $activeSegmentIndex without regeneration")
            } else {
                Log.i(TAG, "Reconstructing queue on resume at segment $activeSegmentIndex (consumerAlive=$consumerAlive)")
                play(activeSegmentIndex)
            }
        } else {
            play(activeSegmentIndex)
        }
    }

    fun togglePlayPause() {
        when (_playbackState.value) {
            is AudioPlaybackState.LoadingModel,
            is AudioPlaybackState.Preparing -> pause()
            is AudioPlaybackState.Playing,
            is AudioPlaybackState.Buffering -> pause()
            is AudioPlaybackState.Paused -> resume()
            else -> play(activeSegmentIndex)
        }
    }

    fun stop() {
        logSessionSummary("stop")
        sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()
        playerEngine.stopStream()
        playerEngine.stop()
        releaseNarrationWakeLock()
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
        _isBuffering.value = false
        _bufferedDurationSec.value = 0f
        _currentPositionMs.value = 0L
        _playbackState.value = AudioPlaybackState.Stopped
        cacheManager.setCurrentlyPlayingKey(null)
    }

    fun seekToSegment(index: Int) {
        if (segments.isEmpty()) return
        val targetIndex = index.coerceIn(0, segments.lastIndex)
        sessionSeeks++
        val shouldResume = _playbackState.value is AudioPlaybackState.Playing ||
            _playbackState.value is AudioPlaybackState.Buffering ||
            _playbackState.value is AudioPlaybackState.Preparing
        pendingSeekSegment = null
        seekDebounceJob?.cancel()
        Log.i(TAG, "Seeking to segment $targetIndex (resume=$shouldResume)")
        if (shouldResume) {
            play(targetIndex)
        } else {
            sessionGenId.incrementAndGet()
            cancelActiveStreamWorkers()
            playerEngine.stopStream()
            pcmQueue.clear()
            bufferedSamples.set(0L)
            timeline.clear()
            writtenFramesTotal.set(0L)
            activeSegmentIndex = targetIndex
            activeWordIndex = 0
            _currentPositionMs.value = 0L
            _progressFraction.value = targetIndex.toFloat() / segments.size
            _currentActiveSegment.value = segments.getOrNull(targetIndex)
            onSegmentChanged?.invoke(targetIndex)
            persistReadingProgress(targetIndex, 0)
            _playbackState.value = AudioPlaybackState.Paused(targetIndex, 0L, 0L)
        }
    }

    fun seekRelativeMs(deltaMs: Long) {
        if (segments.isEmpty()) return
        sessionSeeks++
        val baseIndex = pendingSeekSegment ?: activeSegmentIndex
        val currentEntry = timeline.lastOrNull { it.segmentIndex == baseIndex }
        val currentSegDur = currentEntry?.spokenDurationMs
            ?: ((segments[baseIndex].wordCount.coerceAtLeast(1)) * 360L)
        val curPos = if (pendingSeekSegment != null) 0L else _currentPositionMs.value
        val remainingInSeg = (currentSegDur - curPos).coerceAtLeast(0L)

        val targetIndex = if (deltaMs < 0) {
            var backBudget = -deltaMs
            if (curPos > 2500L && backBudget <= curPos) {
                baseIndex
            } else {
                backBudget -= curPos
                var idx = baseIndex - 1
                while (idx > 0 && backBudget > 0L) {
                    val segDur = timeline.lastOrNull { it.segmentIndex == idx }?.spokenDurationMs
                        ?: ((segments[idx].wordCount.coerceAtLeast(1)) * 360L)
                    if (backBudget <= segDur) break
                    backBudget -= segDur
                    idx--
                }
                idx.coerceAtLeast(0)
            }
        } else {
            var fwdBudget = deltaMs - remainingInSeg
            var idx = (baseIndex + 1).coerceAtMost(segments.lastIndex)
            while (idx < segments.lastIndex && fwdBudget > 0L) {
                val segDur = timeline.lastOrNull { it.segmentIndex == idx }?.spokenDurationMs
                    ?: ((segments[idx].wordCount.coerceAtLeast(1)) * 360L)
                if (fwdBudget <= segDur) break
                fwdBudget -= segDur
                idx++
            }
            idx.coerceAtMost(segments.lastIndex)
        }

        // Accumulate rapid taps from pending target and execute only the latest target
        pendingSeekSegment = targetIndex
        activeSegmentIndex = targetIndex
        _currentActiveSegment.value = segments.getOrNull(targetIndex)
        _progressFraction.value = targetIndex.toFloat() / segments.size
        onSegmentChanged?.invoke(targetIndex)

        val shouldResume = _playbackState.value is AudioPlaybackState.Playing ||
            _playbackState.value is AudioPlaybackState.Buffering ||
            _playbackState.value is AudioPlaybackState.Preparing
        seekDebounceJob?.cancel()
        seekDebounceJob = scope.launch {
            delay(160)
            val finalTarget = pendingSeekSegment ?: return@launch
            pendingSeekSegment = null
            if (shouldResume) {
                play(finalTarget)
            } else {
                seekToSegment(finalTarget)
            }
        }
    }

    fun skipNextSegment() {
        if (segments.isEmpty()) return
        seekToSegment((activeSegmentIndex + 1).coerceAtMost(segments.lastIndex))
    }

    fun skipPreviousSegment() {
        if (segments.isEmpty()) return
        seekToSegment((activeSegmentIndex - 1).coerceAtLeast(0))
    }

    fun skipNextParagraph() {
        if (segments.isEmpty()) return
        val currentParagraph = segments.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val target = segments.firstOrNull { it.paragraphIndex > currentParagraph }
        seekToSegment(target?.index ?: segments.lastIndex)
    }

    fun skipPreviousParagraph() {
        if (segments.isEmpty()) return
        val currentParagraph = segments.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val currentSeg = segments.getOrNull(activeSegmentIndex)
        val firstInCurrent = segments.firstOrNull { it.paragraphIndex == currentParagraph }?.index ?: 0

        if (currentSeg != null && currentSeg.index > firstInCurrent) {
            seekToSegment(firstInCurrent)
        } else {
            val prevParagraph = currentParagraph - 1
            val target = segments.firstOrNull { it.paragraphIndex == prevParagraph }
            seekToSegment(target?.index ?: 0)
        }
    }

    @Volatile
    var currentPitchSemitones: Float = 0f
        private set

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setStreamSpeed(speed)
    }

    fun setPitchSemitones(semitones: Float) {
        currentPitchSemitones = semitones.coerceIn(-3f, 2f)
        playerEngine.setStreamPitchSemitones(currentPitchSemitones)
    }

    fun setVoice(voice: KokoroVoice, pitchSemitones: Float = currentPitchSemitones) {
        val voiceChanged = currentVoice.id != voice.id
        currentVoice = voice
        setPitchSemitones(pitchSemitones)
        if (!voiceChanged) return
        val wasPlaying = _playbackState.value is AudioPlaybackState.Playing ||
            _playbackState.value is AudioPlaybackState.Buffering ||
            _playbackState.value is AudioPlaybackState.Preparing
        if (wasPlaying) {
            play(activeSegmentIndex)
        } else {
            sessionGenId.incrementAndGet()
            cancelActiveStreamWorkers()
            playerEngine.stopStream()
            pcmQueue.clear()
            bufferedSamples.set(0L)
            timeline.clear()
            writtenFramesTotal.set(0L)
        }
    }

    private fun logSessionSummary(reason: String) {
        if (!com.kokoro.reader.BuildConfig.DEBUG) return
        val audioSec = sessionGeneratedSamples.toFloat() / SAMPLE_RATE
        val minLead = if (sessionMinLeadSec == Float.MAX_VALUE) 0f else sessionMinLeadSec
        Log.d(
            TAG,
            "SessionSummary($reason): audio=${String.format("%.1f", audioSec)}s, synthWall=${sessionSynthWallMs}ms, minLead=${String.format("%.2f", minLead)}s, underruns=$sessionUnderruns, seeks=$sessionSeeks, reasons=${sessionBufferingReasons.distinct()}"
        )
    }

    private fun cancelActiveStreamWorkers() {
        producerJob?.cancel()
        consumerJob?.cancel()
        trackerJob?.cancel()
        producerJob = null
        consumerJob = null
        trackerJob = null
    }

    private var mediaControllerFuture: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController>? = null

    private fun ensureMediaServiceRunning() {
        scope.launch(Dispatchers.Main) {
            try {
                if (mediaControllerFuture == null) {
                    val sessionToken = androidx.media3.session.SessionToken(
                        context,
                        android.content.ComponentName(context, KokoroPlaybackService::class.java)
                    )
                    mediaControllerFuture = androidx.media3.session.MediaController.Builder(context, sessionToken).buildAsync()
                    Log.i(TAG, "Connected Media3 MediaController to KokoroPlaybackService")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not connect MediaController to KokoroPlaybackService: ${e.message}")
            }
        }
    }

    private fun persistReadingProgress(segmentIndex: Int, wordIndex: Int) {
        val docId = currentDocumentId
        if (docId.isNotBlank()) {
            scope.launch {
                documentRepository.updateReadingProgress(
                    documentId = docId,
                    segmentIndex = segmentIndex,
                    wordIndex = wordIndex,
                    totalSegments = segments.size
                )
            }
        }
    }
}
