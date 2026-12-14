package com.kokoro.reader.audio

import android.content.Context
import android.content.Intent
import android.os.Build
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
    val samples: FloatArray
)

/**
 * Maps a played hardware audio frame range [startFrame, endFrame) to a DocumentSegment.
 */
private data class SegmentTimelineEntry(
    val segmentIndex: Int,
    val startFrame: Long,
    val endFrame: Long,
    val durationMs: Long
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
        const val INITIAL_STARTUP_SAMPLES = SAMPLE_RATE / 2        // 0.5s audio for rapid 1-3s warm start
        const val LOW_WATERMARK_SAMPLES = SAMPLE_RATE * 3          // 3s low watermark
        const val HIGH_WATERMARK_SAMPLES = SAMPLE_RATE * 20        // 20s high watermark

        // Natural punctuation & paragraph pauses
        private const val SENTENCE_PAUSE_SAMPLES = (SAMPLE_RATE * 0.16).toInt()
        private const val PARAGRAPH_PAUSE_SAMPLES = (SAMPLE_RATE * 0.42).toInt()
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
        currentTitle = title
        _documentTitle.value = title
        segments = documentSegments
        activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
        activeWordIndex = 0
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
    fun play(startIndex: Int = activeSegmentIndex) {
        if (segments.isEmpty()) return

        val targetIndex = startIndex.coerceIn(0, segments.lastIndex)
        scope.launch {
            singleFlight.executeGuarded("play_${currentDocumentId}_$targetIndex") {
                startStreamingFrom(targetIndex)
            }
        }
    }

    private suspend fun startStreamingFrom(startIndex: Int) {
        val myGen = sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()

        activeSegmentIndex = startIndex
        activeWordIndex = 0
        _currentActiveSegment.value = segments.getOrNull(startIndex)
        onSegmentChanged?.invoke(startIndex)

        isPlaybackPaused.set(false)
        producerFinished.set(false)
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
        _currentPositionMs.value = 0L
        _bufferedDurationSec.value = 0f

        val playPressTimeMs = SystemClock.elapsedRealtime()

        // 1. Ensure Phonon 31M engine is initialized
        if (!ttsEngine.isInitialized()) {
            _playbackState.value = AudioPlaybackState.LoadingModel("Loading voice engine…")
            _isBuffering.value = true
            val app = context.applicationContext as? KokoroReaderApp
            val ok = app?.ensureTtsInitialized() ?: false
            if (!ok || sessionGenId.get() != myGen) {
                if (sessionGenId.get() == myGen) {
                    _isBuffering.value = false
                    _playbackState.value = AudioPlaybackState.Error("Voice engine not initialized. Please download Phonon 31M in Model Manager.")
                }
                return
            }
        }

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

        producerJob = scope.launch(Dispatchers.Default) {
            runStreamingProducer(startIndex, myGen)
        }

        // 4. Wait until initial startup buffer (0.5s) is ready or producer finishes first segment
        while (sessionGenId.get() == myGen &&
            bufferedSamples.get() < INITIAL_STARTUP_SAMPLES &&
            !producerFinished.get()
        ) {
            delay(20)
        }

        if (sessionGenId.get() != myGen) return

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

    private suspend fun runStreamingProducer(startIndex: Int, myGen: Long) {
        try {
            var segIdx = startIndex
            while (segIdx < segments.size && sessionGenId.get() == myGen) {
                // Respect bounded high watermark
                while (sessionGenId.get() == myGen && bufferedSamples.get() >= HIGH_WATERMARK_SAMPLES) {
                    delay(80)
                }
                if (sessionGenId.get() != myGen) break

                val segment = segments[segIdx]
                val speechText = segment.normalizedText.ifBlank { segment.text }
                if (speechText.isNotBlank()) {
                    val result = ttsEngine.streamGenerate(
                        text = speechText,
                        voice = currentVoice,
                        speed = 1.0f // Speed is handled pitch-preserving by AudioTrack PlaybackParams
                    ) { pcmFloat ->
                        if (sessionGenId.get() != myGen) {
                            return@streamGenerate false // Abort native Phonon generation immediately!
                        }
                        if (pcmFloat.isNotEmpty()) {
                            pcmQueue.addLast(BufferedPcmChunk(segIdx, pcmFloat))
                            val totalBuffered = bufferedSamples.addAndGet(pcmFloat.size.toLong())
                            _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                        }
                        true
                    }

                    if (result.isFailure && sessionGenId.get() == myGen) {
                        Log.e(TAG, "Phonon synthesis failed on segment $segIdx: ${result.exceptionOrNull()?.message}")
                    }
                }

                // Inject natural sentence/paragraph pause if not the last segment
                if (sessionGenId.get() == myGen && segIdx + 1 < segments.size) {
                    val nextSeg = segments[segIdx + 1]
                    val pauseCount = if (nextSeg.paragraphIndex > segment.paragraphIndex) {
                        PARAGRAPH_PAUSE_SAMPLES
                    } else {
                        SENTENCE_PAUSE_SAMPLES
                    }
                    pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(pauseCount)))
                    val totalBuffered = bufferedSamples.addAndGet(pauseCount.toLong())
                    _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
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
                        // All audio written; wait for AudioTrack hardware head to finish playing
                        val totalFrames = writtenFramesTotal.get()
                        while (sessionGenId.get() == myGen &&
                            !isPlaybackPaused.get() &&
                            playerEngine.getStreamPlaybackHeadFrames() < totalFrames - 240
                        ) {
                            delay(50)
                        }
                        if (sessionGenId.get() == myGen) {
                            Log.i(TAG, "Document narration completed ($totalFrames frames played).")
                            playerEngine.stopStream()
                            _isBuffering.value = false
                            _playbackState.value = AudioPlaybackState.Completed
                            persistReadingProgress(segments.lastIndex, 0)
                        }
                        break
                    } else {
                        // Underrun: wait for buffer to recover to low watermark (or producer finish)
                        if (!_isBuffering.value) {
                            Log.w(TAG, "Buffer underrun at segment $activeSegmentIndex — buffering narration…")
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

                // Track segment frame ranges for hardware-clock highlighting
                val startFrame = writtenFramesTotal.get()
                val endFrame = startFrame + chunk.samples.size
                if (chunk.segmentIndex != currentTrackingSeg) {
                    if (currentTrackingSeg != -1) {
                        val durMs = ((startFrame - currentSegStartFrame) * 1000L) / SAMPLE_RATE
                        timeline.add(SegmentTimelineEntry(currentTrackingSeg, currentSegStartFrame, startFrame, durMs))
                    }
                    currentTrackingSeg = chunk.segmentIndex
                    currentSegStartFrame = startFrame
                }
                // Update/append active segment range so tracker sees it immediately
                val lastIdx = timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                val durMs = ((endFrame - currentSegStartFrame) * 1000L) / SAMPLE_RATE
                val entry = SegmentTimelineEntry(currentTrackingSeg, currentSegStartFrame, endFrame, durMs)
                if (lastIdx >= 0) {
                    timeline[lastIdx] = entry
                } else {
                    timeline.add(entry)
                }

                writtenFramesTotal.set(endFrame)
                playerEngine.writeStreamFloatPcm(chunk.samples)
            }
        } catch (_: CancellationException) {
            // Expected on stop/seek
        }
    }

    private suspend fun runPlaybackTracker(myGen: Long) {
        try {
            while (sessionGenId.get() == myGen) {
                if (!isPlaybackPaused.get() && !_isBuffering.value) {
                    val headFrame = playerEngine.getStreamPlaybackHeadFrames()
                    val entry = timeline.lastOrNull { headFrame >= it.startFrame && headFrame < it.endFrame }
                        ?: timeline.lastOrNull { headFrame >= it.startFrame }

                    if (entry != null) {
                        if (entry.segmentIndex != activeSegmentIndex) {
                            activeSegmentIndex = entry.segmentIndex
                            activeWordIndex = 0
                            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
                            onSegmentChanged?.invoke(activeSegmentIndex)
                            persistReadingProgress(activeSegmentIndex, 0)
                        }

                        val segPosMs = (((headFrame - entry.startFrame).coerceAtLeast(0L)) * 1000L) / SAMPLE_RATE
                        _currentPositionMs.value = segPosMs
                        _playbackState.value = AudioPlaybackState.Playing(
                            segmentIndex = entry.segmentIndex,
                            positionMs = segPosMs,
                            totalDurationMs = entry.durationMs
                        )

                        val seg = _currentActiveSegment.value
                        if (seg != null && seg.wordTokens.isNotEmpty() && entry.durationMs > 0) {
                            val timings = TimingExtractor.computeWordTimings(seg.wordTokens, entry.durationMs)
                            activeWordIndex = TimingExtractor.findActiveWordIndex(timings, segPosMs)
                        }
                    }
                }
                delay(30) // ~33Hz smooth UI highlight sync locked to hardware audio clock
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
        _isBuffering.value = false
        val currentEntry = timeline.lastOrNull { it.segmentIndex == activeSegmentIndex }
        _playbackState.value = AudioPlaybackState.Paused(
            segmentIndex = activeSegmentIndex,
            positionMs = _currentPositionMs.value,
            totalDurationMs = currentEntry?.durationMs ?: 0L
        )
        persistReadingProgress(activeSegmentIndex, activeWordIndex)
        Log.i(TAG, "Paused at segment $activeSegmentIndex (buffered audio preserved)")
    }

    fun resume() {
        val state = _playbackState.value
        if (state is AudioPlaybackState.Paused) {
            isPlaybackPaused.set(false)
            if (playerEngine.resumeStream()) {
                val currentEntry = timeline.lastOrNull { it.segmentIndex == activeSegmentIndex }
                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = activeSegmentIndex,
                    positionMs = _currentPositionMs.value,
                    totalDurationMs = currentEntry?.durationMs ?: 0L
                )
                Log.i(TAG, "Resumed at segment $activeSegmentIndex without regeneration")
            } else {
                play(activeSegmentIndex)
            }
        } else {
            play(activeSegmentIndex)
        }
    }

    fun togglePlayPause() {
        when (_playbackState.value) {
            is AudioPlaybackState.Playing,
            is AudioPlaybackState.Buffering,
            is AudioPlaybackState.Preparing -> pause()
            is AudioPlaybackState.Paused -> resume()
            else -> play(activeSegmentIndex)
        }
    }

    fun stop() {
        sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()
        playerEngine.stopStream()
        playerEngine.stop()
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
        Log.i(TAG, "Seeking to segment $targetIndex")
        play(targetIndex)
    }

    fun seekRelativeMs(deltaMs: Long) {
        if (segments.isEmpty()) return
        if (deltaMs < 0) {
            // If we are >3 seconds into the current sentence, restart current sentence; otherwise go to previous
            if (_currentPositionMs.value > 3000L) {
                seekToSegment(activeSegmentIndex)
            } else {
                seekToSegment((activeSegmentIndex - 1).coerceAtLeast(0))
            }
        } else {
            seekToSegment((activeSegmentIndex + 1).coerceAtMost(segments.lastIndex))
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

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setStreamSpeed(speed)
    }

    fun setVoice(voice: KokoroVoice) {
        if (currentVoice.id == voice.id) return
        currentVoice = voice
        val wasPlaying = _playbackState.value is AudioPlaybackState.Playing ||
            _playbackState.value is AudioPlaybackState.Buffering ||
            _playbackState.value is AudioPlaybackState.Preparing
        if (wasPlaying) {
            play(activeSegmentIndex)
        }
    }

    private fun cancelActiveStreamWorkers() {
        producerJob?.cancel()
        consumerJob?.cancel()
        trackerJob?.cancel()
        producerJob = null
        consumerJob = null
        trackerJob = null
    }

    private fun ensureMediaServiceRunning() {
        try {
            val intent = Intent(context, KokoroPlaybackService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start KokoroPlaybackService: ${e.message}")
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
