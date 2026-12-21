package com.kokoro.reader.audio

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.document.ProsodyController
import com.kokoro.reader.document.TextNormalizer
import com.kokoro.reader.tts.KokoroEngine
import com.kokoro.reader.tts.TimingExtractor
import com.kokoro.reader.tts.TtsDiagnosticsTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private data class BufferedPcmChunk(
    val segmentIndex: Int,
    val samples: FloatArray,
    val isPause: Boolean = false
)

private data class SegmentTimelineEntry(
    val segmentIndex: Int,
    val startFrame: Long,
    val spokenEndFrame: Long,
    val endFrame: Long,
    val spokenDurationMs: Long,
    val isSpokenComplete: Boolean
)

/**
 * Authoritative central narration engine managing Phonon streaming TTS, deterministic
 * sentence-level pause/resume via [ResumeAnchor], non-blocking skipping of decorative/empty
 * segments, last-intent-wins cancellation (never dropping intentional resumes), bounded PCM
 * buffering, hardware-clock highlighting, 15-second seeking, and Media3 sync.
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

        const val INITIAL_STARTUP_SAMPLES = SAMPLE_RATE           // 1.0s warm startup
        const val LOW_WATERMARK_SAMPLES = SAMPLE_RATE * 3         // 3s low watermark
        const val HIGH_WATERMARK_SAMPLES = SAMPLE_RATE * 30       // 30s high watermark
        const val HIGH_SPEED_PREFILL_SAMPLES = SAMPLE_RATE * 12   // 12s prefill at >= 1.25x or after underrun
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Monotonic session ID: every play/pause/stop/seek immediately invalidates older workers
    private val sessionGenId = AtomicLong(0L)

    // Authoritative document & artwork state
    private var currentDocumentId: String = ""
    private var currentTitle: String = ""
    private var segments: List<TextSegment> = emptyList()

    @Volatile
    var currentCoverImagePath: String? = null
        private set

    @Volatile
    var activeSegmentIndex: Int = 0
        private set

    @Volatile
    var activeWordIndex: Int = 0
        private set

    @Volatile
    var resumeAnchor: ResumeAnchor? = null
        private set

    @Volatile
    var currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        private set

    @Volatile
    var currentSpeed: Float = 1.0f
        private set

    @Volatile
    var currentPitchSemitones: Float = 0f
        private set

    @Volatile
    private var skipCitationsAndRefs: Boolean = false

    // Streaming PCM queue & watermarks
    private val pcmQueue = ConcurrentLinkedDeque<BufferedPcmChunk>()
    private val bufferedSamples = AtomicLong(0L)
    private val producerFinished = AtomicBoolean(false)
    private val isPlaybackPaused = AtomicBoolean(false)

    // Sample-accurate playback timeline
    private val timeline = CopyOnWriteArrayList<SegmentTimelineEntry>()
    private val writtenFramesTotal = AtomicLong(0L)

    // Active coroutine jobs
    private var launchJob: Job? = null
    private var producerJob: Job? = null
    private var consumerJob: Job? = null
    private var trackerJob: Job? = null
    private var seekDebounceJob: Job? = null

    private val skipPrefillRequested = AtomicBoolean(false)
    @Volatile private var pendingSeekSegment: Int? = null
    @Volatile private var pendingStartWordOffsetChar: Int = 0

    // Debug-only session metrics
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

    private val _coverImagePath = MutableStateFlow<String?>(null)
    val coverImagePath: StateFlow<String?> = _coverImagePath.asStateFlow()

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
            val s = _playbackState.value
            if (s is AudioPlaybackState.Playing || s is AudioPlaybackState.Buffering || s is AudioPlaybackState.Preparing) {
                pause()
            }
        }
        scope.launch {
            preferences.settingsFlow.collect { s ->
                skipCitationsAndRefs = s.skipCitationsAndRefs
            }
        }
    }

    private fun captureResumeAnchor(segmentIndex: Int, wordIndex: Int = 0) {
        val seg = segments.getOrNull(segmentIndex)
        resumeAnchor = ResumeAnchor(
            documentId = currentDocumentId,
            segmentIndex = segmentIndex.coerceIn(0, maxOf(0, segments.lastIndex)),
            paragraphIndex = seg?.paragraphIndex ?: 0,
            wordIndex = wordIndex.coerceAtLeast(0),
            startCharOffset = seg?.startCharOffset ?: 0,
            voiceId = currentVoice.id,
            speed = currentSpeed,
            pitchSemitones = currentPitchSemitones
        )
    }

    fun prepareDocument(
        documentId: String,
        title: String,
        documentSegments: List<TextSegment>,
        startIndex: Int = 0,
        voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
        speed: Float = 1.0f,
        coverImagePath: String? = null
    ) {
        if (currentDocumentId == documentId && segments == documentSegments) {
            if (coverImagePath != null) {
                currentCoverImagePath = coverImagePath
                _coverImagePath.value = coverImagePath
            }
            activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
            captureResumeAnchor(activeSegmentIndex, 0)
            return
        }

        stop()
        currentDocumentId = documentId
        _activeDocumentId.value = documentId
        currentTitle = title
        _documentTitle.value = title
        currentCoverImagePath = coverImagePath
        _coverImagePath.value = coverImagePath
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
            captureResumeAnchor(activeSegmentIndex, 0)
        } else {
            resumeAnchor = null
        }
    }

    /**
     * Starts streaming narration from [startIndex] using last-intent-wins generation ownership.
     * Unlike a guarded single-flight drop, an intentional Play/Resume immediately supersedes
     * any winding-down session and is NEVER silently discarded.
     */
    fun play(startIndex: Int = activeSegmentIndex, wordIndex: Int = 0) {
        if (segments.isEmpty()) return

        val targetIndex = startIndex.coerceIn(0, segments.lastIndex)
        val seg = segments[targetIndex]
        val startChar = if (wordIndex > 0 && wordIndex in seg.wordTokens.indices) {
            (seg.wordTokens[wordIndex].startChar - seg.startCharOffset).coerceIn(0, seg.text.length)
        } else 0
        pendingStartWordOffsetChar = startChar
        captureResumeAnchor(targetIndex, wordIndex)

        val myGen = sessionGenId.incrementAndGet()
        isPlaybackPaused.set(false)
        cancelActiveStreamWorkers()
        playerEngine.stopStream()
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)

        launchJob = scope.launch {
            startStreamingFrom(targetIndex, startChar, myGen)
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
        pause()
    }

    private suspend fun startStreamingFrom(startIndex: Int, startCharOffset: Int, myGen: Long) {
        if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) return

        // Skip leading unspeakable/decorative segments immediately
        val speakableStart = NarrationResumeResolver.findNextSpeakableIndex(
            segments = segments,
            startIndex = startIndex,
            skipNumericCitations = skipCitationsAndRefs
        )
        if (speakableStart == null) {
            Log.i(TAG, "No speakable content remaining from segment $startIndex — marking completed.")
            _isBuffering.value = false
            releaseNarrationWakeLock()
            _playbackState.value = AudioPlaybackState.Completed
            return
        }
        val effectiveCharOffset = if (speakableStart == startIndex) startCharOffset else 0

        acquireNarrationWakeLock()

        activeSegmentIndex = speakableStart
        activeWordIndex = 0
        captureResumeAnchor(speakableStart, 0)
        skipPrefillRequested.set(false)
        _currentActiveSegment.value = segments.getOrNull(speakableStart)
        _progressFraction.value = if (segments.isNotEmpty()) activeSegmentIndex.toFloat() / segments.size else 0f
        onSegmentChanged?.invoke(speakableStart)

        isPlaybackPaused.set(false)
        producerFinished.set(false)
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
            if (!ok || !NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) && !isPlaybackPaused.get()) {
                    _isBuffering.value = false
                    releaseNarrationWakeLock()
                    _playbackState.value = AudioPlaybackState.Error("Voice engine failed to initialize. Tap Play to retry.")
                }
                return
            }
        }
        if (isPlaybackPaused.get() || !NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) return

        // Refresh preference once before synthesis starts
        skipCitationsAndRefs = runCatching { preferences.settingsFlow.first().skipCitationsAndRefs }.getOrDefault(skipCitationsAndRefs)

        // 2. Start Media3 foreground service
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
            runStreamingProducer(speakableStart, effectiveCharOffset, myGen)
        }

        // 4. Wait until adaptive startup buffer is ready, Play Now is tapped, or producer finishes
        while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) &&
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

        if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) || isPlaybackPaused.get()) return

        if (pcmQueue.isEmpty() && producerFinished.get()) {
            _isBuffering.value = false
            releaseNarrationWakeLock()
            if (_playbackState.value !is AudioPlaybackState.Error) {
                _playbackState.value = AudioPlaybackState.Completed
            }
            return
        }

        // 5. Start fresh continuous MODE_STREAM AudioTrack
        val started = playerEngine.startStreamingSession(currentSpeed)
        if (!started) {
            _isBuffering.value = false
            releaseNarrationWakeLock()
            if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                _playbackState.value = AudioPlaybackState.Error("Failed to initialize audio output. Tap Play to retry.")
            }
            return
        }

        val firstAudibleLatencyMs = SystemClock.elapsedRealtime() - playPressTimeMs
        TtsDiagnosticsTracker.recordTimeToFirstAudible(firstAudibleLatencyMs)
        Log.i(TAG, "Playback started in ${firstAudibleLatencyMs}ms (seg=$speakableStart, buffered=${bufferedSamples.get()} samples)")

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
            while (segIdx < segments.size && NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) &&
                    bufferedSamples.get() >= HIGH_WATERMARK_SAMPLES
                ) {
                    delay(80)
                }
                if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) break

                val segment = segments[segIdx]
                val sourceText = if (segIdx == startIndex && startCharOffset > 0 && startCharOffset < segment.text.length) {
                    segment.text.substring(startCharOffset).trim()
                } else {
                    segment.text
                }

                // Always run speech normalizer (display text remains untouched)
                val preparedText = TextNormalizer.normalize(sourceText, skipNumericCitations = skipCitationsAndRefs)
                if (!TextNormalizer.isSpeakable(preparedText)) {
                    // Purely decorative, bullet-only, four dots, or empty segment: advance cleanly
                    pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                    segIdx++
                    continue
                }

                var trailingSilenceSamples = 0
                var producedSamples = 0
                val synthStartMs = SystemClock.elapsedRealtime()
                var result = ttsEngine.streamGenerate(
                    text = preparedText,
                    voice = currentVoice,
                    speed = 1.0f
                ) { pcmFloat ->
                    if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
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

                // Single bounded retry for meaningful content that returned failure or zero samples
                if ((result.isFailure || producedSamples == 0) &&
                    NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())
                ) {
                    delay(120)
                    if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                        trailingSilenceSamples = 0
                        producedSamples = 0
                        result = ttsEngine.streamGenerate(
                            text = preparedText,
                            voice = currentVoice,
                            speed = 1.0f
                        ) { pcmFloat ->
                            if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                                return@streamGenerate false
                            }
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

                if ((result.isFailure || producedSamples == 0) &&
                    NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())
                ) {
                    val msg = result.exceptionOrNull()?.message ?: "Empty speech output"
                    Log.e(TAG, "Phonon synthesis failed on segment $segIdx: $msg")
                    // Only treat as hard error if the text contains meaningful multi-char words
                    val alphaCount = preparedText.count { it.isLetterOrDigit() }
                    if (alphaCount < 3) {
                        Log.w(TAG, "Skipping short unsupported token segment $segIdx")
                        pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                        segIdx++
                        continue
                    }
                    _isBuffering.value = false
                    isPlaybackPaused.set(true)
                    captureResumeAnchor(segIdx, 0)
                    activeSegmentIndex = segIdx
                    releaseNarrationWakeLock()
                    _playbackState.value = AudioPlaybackState.Error("Speech generation failed on passage ${segIdx + 1}. Tap Play to retry.")
                    break
                }

                // Structural & punctuation-aware pause top-up without stacking model silence
                if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) && segIdx + 1 < segments.size) {
                    val nextSeg = segments[segIdx + 1]
                    val targetPauseMs = ProsodyController.targetTrailingPauseMs(
                        text = segment.text,
                        isParagraphEnd = nextSeg.paragraphIndex > segment.paragraphIndex,
                        isHeading = segment.isHeading,
                        isListItem = segment.isListItem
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
                } else if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                    pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                }

                segIdx++
            }
        } catch (_: CancellationException) {
            // Expected on pause/seek/stop — never report as error
        } finally {
            if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                producerFinished.set(true)
            }
        }
    }

    private suspend fun runStreamingConsumer(myGen: Long) {
        var currentTrackingSeg = -1
        var currentSegStartFrame = 0L

        try {
            while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
                if (isPlaybackPaused.get()) {
                    delay(40)
                    continue
                }

                val chunk = pcmQueue.pollFirst()
                if (chunk == null) {
                    if (producerFinished.get()) {
                        val totalFrames = writtenFramesTotal.get()
                        while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) &&
                            !isPlaybackPaused.get() &&
                            playerEngine.getStreamPlaybackHeadFrames() < totalFrames - 240
                        ) {
                            delay(50)
                        }
                        if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) && !isPlaybackPaused.get()) {
                            if (_playbackState.value !is AudioPlaybackState.Error) {
                                Log.i(TAG, "Document narration completed ($totalFrames frames played).")
                                logSessionSummary("completed")
                                playerEngine.stopStream()
                                releaseNarrationWakeLock()
                                _isBuffering.value = false
                                _playbackState.value = AudioPlaybackState.Completed
                                persistReadingProgress(segments.lastIndex, 0)
                            }
                        }
                        break
                    } else {
                        val hwBufferedFrames = (writtenFramesTotal.get() - playerEngine.getStreamPlaybackHeadFrames()).coerceAtLeast(0L)
                        if (hwBufferedFrames > 960L) {
                            delay(25)
                            continue
                        }
                        val underruns = playerEngine.getStreamUnderrunCount()
                        if (!_isBuffering.value) {
                            sessionUnderruns++
                            sessionBufferingReasons.add("underrun@${currentSpeed}x_seg$activeSegmentIndex")
                            Log.w(TAG, "True buffer underrun at segment $activeSegmentIndex (hwFrames=$hwBufferedFrames, underruns=$underruns)")
                            _isBuffering.value = true
                            _playbackState.value = AudioPlaybackState.Buffering("Buffering narration…")
                        }
                        while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) &&
                            !isPlaybackPaused.get() &&
                            !producerFinished.get() &&
                            bufferedSamples.get() < minOf(LOW_WATERMARK_SAMPLES, INITIAL_STARTUP_SAMPLES)
                        ) {
                            delay(30)
                        }
                        if (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) && !isPlaybackPaused.get()) {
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

                var writtenTotal = 0
                if (chunk.samples.isNotEmpty()) {
                    var offset = 0
                    while (offset < chunk.samples.size &&
                        NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) &&
                        !isPlaybackPaused.get()
                    ) {
                        val slice = if (offset == 0) chunk.samples else chunk.samples.copyOfRange(offset, chunk.samples.size)
                        val written = playerEngine.writeStreamFloatPcm(slice)
                        if (written > 0) {
                            offset += written
                            writtenTotal += written
                        } else if (written == 0) {
                            delay(10)
                        } else {
                            Log.e(TAG, "AudioTrack write error: $written")
                            break
                        }
                    }
                }
                if (!NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get()) || isPlaybackPaused.get()) break

                val startFrame = writtenFramesTotal.get()
                val endFrame = startFrame + writtenTotal
                if (chunk.segmentIndex != currentTrackingSeg) {
                    if (currentTrackingSeg != -1) {
                        val prevIdx = timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                        if (prevIdx >= 0) {
                            timeline[prevIdx] = timeline[prevIdx].copy(isSpokenComplete = true)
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
            // Expected on pause/seek/stop
        }
    }

    private suspend fun runPlaybackTracker(myGen: Long) {
        try {
            while (NarrationResumeResolver.isCurrentGeneration(myGen, sessionGenId.get())) {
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
                            captureResumeAnchor(activeSegmentIndex, 0)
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
                            activeWordIndex = -1
                        }
                    }
                }
                delay(30)
            }
        } catch (_: CancellationException) {
            // Expected
        }
    }

    /**
     * Deterministic pause: captures the audible playback position into [resumeAnchor],
     * invalidates in-flight workers, stops AudioTrack cleanly, and transitions immediately
     * to [AudioPlaybackState.Paused] without losing reading position.
     */
    fun pause() {
        val state = _playbackState.value
        if (state !is AudioPlaybackState.Playing &&
            state !is AudioPlaybackState.Buffering &&
            state !is AudioPlaybackState.Preparing &&
            state !is AudioPlaybackState.LoadingModel
        ) {
            return
        }

        // Capture audible head position before tearing down the stream
        val savedSegment = activeSegmentIndex.coerceIn(0, maxOf(0, segments.lastIndex))
        captureResumeAnchor(savedSegment, 0)

        isPlaybackPaused.set(true)
        sessionGenId.incrementAndGet()
        cancelActiveStreamWorkers()
        playerEngine.stopStream()
        pcmQueue.clear()
        bufferedSamples.set(0L)
        timeline.clear()
        writtenFramesTotal.set(0L)
        releaseNarrationWakeLock()

        _isBuffering.value = false
        _bufferedDurationSec.value = 0f
        _currentPositionMs.value = 0L
        _playbackState.value = AudioPlaybackState.Paused(
            segmentIndex = savedSegment,
            positionMs = 0L,
            totalDurationMs = 0L
        )
        persistReadingProgress(savedSegment, 0)
        logSessionSummary("pause")
        Log.i(TAG, "Paused deterministically at segment $savedSegment (ResumeAnchor saved)")
    }

    /**
     * Deterministic sentence-level resume: resolves [resumeAnchor] and restarts through
     * the exact same proven [play] mechanism used by long-press — never relying on a paused
     * AudioTrack or stale coroutine worker remaining recoverable.
     */
    fun resume() {
        if (segments.isEmpty()) return
        val resolvedIndex = if (_playbackState.value is AudioPlaybackState.Completed) {
            0
        } else {
            NarrationResumeResolver.resolveResumeIndex(
                anchor = resumeAnchor,
                fallbackIndex = activeSegmentIndex,
                segments = segments
            )
        }
        Log.i(TAG, "Resuming deterministically from sentence segment $resolvedIndex")
        play(resolvedIndex, wordIndex = 0)
    }

    fun togglePlayPause() {
        when (_playbackState.value) {
            is AudioPlaybackState.LoadingModel,
            is AudioPlaybackState.Preparing,
            is AudioPlaybackState.Playing,
            is AudioPlaybackState.Buffering -> pause()
            is AudioPlaybackState.Paused,
            is AudioPlaybackState.Error,
            is AudioPlaybackState.Stopped,
            is AudioPlaybackState.Idle,
            is AudioPlaybackState.Completed -> resume()
        }
    }

    fun stop() {
        logSessionSummary("stop")
        sessionGenId.incrementAndGet()
        isPlaybackPaused.set(true)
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
            _playbackState.value is AudioPlaybackState.Preparing ||
            _playbackState.value is AudioPlaybackState.LoadingModel
        pendingSeekSegment = null
        seekDebounceJob?.cancel()
        Log.i(TAG, "Seeking to segment $targetIndex (resume=$shouldResume)")
        if (shouldResume) {
            play(targetIndex)
        } else {
            sessionGenId.incrementAndGet()
            isPlaybackPaused.set(true)
            cancelActiveStreamWorkers()
            playerEngine.stopStream()
            pcmQueue.clear()
            bufferedSamples.set(0L)
            timeline.clear()
            writtenFramesTotal.set(0L)
            activeSegmentIndex = targetIndex
            activeWordIndex = 0
            captureResumeAnchor(targetIndex, 0)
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

        pendingSeekSegment = targetIndex
        activeSegmentIndex = targetIndex
        captureResumeAnchor(targetIndex, 0)
        _currentActiveSegment.value = segments.getOrNull(targetIndex)
        _progressFraction.value = targetIndex.toFloat() / segments.size
        onSegmentChanged?.invoke(targetIndex)

        val shouldResume = _playbackState.value is AudioPlaybackState.Playing ||
            _playbackState.value is AudioPlaybackState.Buffering ||
            _playbackState.value is AudioPlaybackState.Preparing ||
            _playbackState.value is AudioPlaybackState.LoadingModel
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

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setStreamSpeed(speed)
        captureResumeAnchor(activeSegmentIndex, activeWordIndex)
    }

    fun setPitchSemitones(semitones: Float) {
        currentPitchSemitones = semitones.coerceIn(-3f, 2f)
        playerEngine.setStreamPitchSemitones(currentPitchSemitones)
        captureResumeAnchor(activeSegmentIndex, activeWordIndex)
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
            captureResumeAnchor(activeSegmentIndex, 0)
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
        launchJob?.cancel()
        producerJob?.cancel()
        consumerJob?.cancel()
        trackerJob?.cancel()
        launchJob = null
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
