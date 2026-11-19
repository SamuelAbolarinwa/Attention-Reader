package com.kokoro.reader.audio

import android.content.Context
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
import com.kokoro.reader.tts.WordTiming
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * PlaybackSegment represents synthesized or cached audio data ready for AudioTrack playback.
 */
data class PlaybackSegment(
    val segmentIndex: Int,
    val pcmBytes: ByteArray,
    val durationMs: Long,
    val wordTimings: List<WordTiming>,
    val isFromCache: Boolean
)

/**
 * NarrationCoordinator is the authoritative central engine managing document speech synthesis,
 * progressive pre-buffering, AudioTrack playback handover, 15-second seeking, sentence/paragraph
 * navigation, and persistent state synchronisation.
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
        const val DEFAULT_TARGET_BUFFER_SEC = 25f
        const val MIN_SMOOTH_READING_CHUNKS = 3
        const val SEEK_DELTA_MS = 15000L
    }

    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val singleFlight = SingleFlightExecutor()
    private val queueMutex = Mutex()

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

    // Ready playback segments in memory: segmentIndex -> PlaybackSegment
    private val readySegments = ConcurrentHashMap<Int, PlaybackSegment>()

    // In-flight synthesis deduplication
    private val inFlightSynthesis = ConcurrentHashMap<Int, Deferred<PlaybackSegment?>>()

    // Coroutine Jobs
    private var playbackJob: Job? = null
    private var prefetchJob: Job? = null
    private var prewarmJob: Job? = null
    private var positionTrackingJob: Job? = null

    // StateFlows for UI and Media3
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
        // Wire up seamless handover when AudioPlayerEngine finishes current track
        playerEngine.onSegmentCompleted = {
            scope.launch {
                advanceToNextSegment()
            }
        }

        // Bridge raw AudioPlayerEngine position into synchronized word timing
        scope.launch {
            playerEngine.currentPositionMs.collect { posMs ->
                _currentPositionMs.value = posMs
                val seg = _currentActiveSegment.value
                if (seg != null && seg.wordTokens.isNotEmpty()) {
                    val timings = readySegments[activeSegmentIndex]?.wordTimings
                        ?: TimingExtractor.computeWordTimings(seg.wordTokens, seg.wordTokens.size * 350L)
                    val wIdx = TimingExtractor.findActiveWordIndex(timings, posMs)
                    if (wIdx != activeWordIndex) {
                        activeWordIndex = wIdx
                    }
                }
            }
        }
    }

    /**
     * Prepares a document for narration, initializing segments and triggering background pre-warming.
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
        playerEngine.setSpeed(speed)

        if (segments.isNotEmpty()) {
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)

            // PRE-WARM: Pre-synthesize initial segment in background so tapping Play starts with 0 delay!
            prewarmJob?.cancel()
            prewarmJob = scope.launch {
                Log.i(TAG, "Prewarming segment $activeSegmentIndex for '$title'...")
                val first = getOrSynthesizeSegment(activeSegmentIndex)
                if (first != null && activeSegmentIndex + 1 < segments.size) {
                    val next = getOrSynthesizeSegment(activeSegmentIndex + 1)
                    if (next != null) {
                        playerEngine.prepareNextChunk(next.pcmBytes, activeSegmentIndex + 1, next.durationMs)
                    }
                }
            }
        }
    }

    /**
     * Starts or resumes narration.
     */
    fun play(startIndex: Int = activeSegmentIndex) {
        if (segments.isEmpty()) return

        val targetIndex = startIndex.coerceIn(0, segments.lastIndex)
        activeSegmentIndex = targetIndex
        _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        onSegmentChanged?.invoke(activeSegmentIndex)

        playbackJob?.cancel()
        playbackJob = scope.launch {
            val playStartTime = System.currentTimeMillis()

            val settings = preferences.settingsFlow.first()
            val isSmoothMode = settings.readingStartMode == "SMOOTH_READING"

            // Check if current chunk is already ready or cached
            var chunk = readySegments[activeSegmentIndex]
            if (chunk == null) {
                val targetCount = if (isSmoothMode) {
                    minOf(MIN_SMOOTH_READING_CHUNKS, segments.size - activeSegmentIndex)
                } else 1

                _playbackState.value = AudioPlaybackState.Preparing(
                    readyChunks = 0,
                    targetChunks = targetCount,
                    progressPercent = 0,
                    message = "Preparing audio — 0 of $targetCount sentences ready"
                )
                _isBuffering.value = true

                chunk = getOrSynthesizeSegment(activeSegmentIndex)

                if (isSmoothMode && chunk != null && targetCount > 1) {
                    _playbackState.value = AudioPlaybackState.Preparing(
                        readyChunks = 1,
                        targetChunks = targetCount,
                        progressPercent = (100 / targetCount),
                        message = "Preparing audio — 1 of $targetCount sentences ready"
                    )

                    // Buffer ahead before starting
                    for (i in 1 until targetCount) {
                        val aheadIdx = activeSegmentIndex + i
                        if (aheadIdx < segments.size && !readySegments.containsKey(aheadIdx)) {
                            getOrSynthesizeSegment(aheadIdx)
                            val readySoFar = i + 1
                            _playbackState.value = AudioPlaybackState.Preparing(
                                readyChunks = readySoFar,
                                targetChunks = targetCount,
                                progressPercent = (readySoFar * 100 / targetCount),
                                message = "Preparing audio — $readySoFar of $targetCount sentences ready"
                            )
                        }
                    }
                }
                _isBuffering.value = false
            }

            if (chunk != null) {
                val latency = System.currentTimeMillis() - playStartTime
                TtsDiagnosticsTracker.recordTimeToFirstAudible(latency)

                cacheManager.setCurrentlyPlayingKey(
                    cacheManager.generateCacheKey(currentDocumentId, activeSegmentIndex, segments[activeSegmentIndex].text, currentVoice.id)
                )

                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = chunk.segmentIndex,
                    positionMs = 0L,
                    totalDurationMs = chunk.durationMs
                )

                playerEngine.playPcmChunk(
                    pcm16Bytes = chunk.pcmBytes,
                    segmentIndex = chunk.segmentIndex,
                    durationMs = chunk.durationMs
                )

                // Prime next segment into AudioTrack double-buffer if available
                readySegments[activeSegmentIndex + 1]?.let { next ->
                    playerEngine.prepareNextChunk(next.pcmBytes, activeSegmentIndex + 1, next.durationMs)
                }

                // Start prefetching future audio
                startPrefetchPipeline()

                // Save reading progress in DB
                persistReadingProgress(activeSegmentIndex, activeWordIndex)
            } else {
                Log.e(TAG, "Failed to produce audio for segment $activeSegmentIndex")
                _playbackState.value = AudioPlaybackState.Error("Failed to synthesize audio for segment $activeSegmentIndex")
            }
        }
    }

    fun pause() {
        playbackJob?.cancel()
        prefetchJob?.cancel()
        playerEngine.pause()
        _isBuffering.value = false

        val seg = _currentActiveSegment.value
        val dur = readySegments[activeSegmentIndex]?.durationMs ?: 0L
        _playbackState.value = AudioPlaybackState.Paused(
            segmentIndex = activeSegmentIndex,
            positionMs = _currentPositionMs.value,
            totalDurationMs = dur
        )

        persistReadingProgress(activeSegmentIndex, activeWordIndex)
    }

    fun resume() {
        val state = _playbackState.value
        if (state is AudioPlaybackState.Paused) {
            playerEngine.resume()
            _playbackState.value = AudioPlaybackState.Playing(
                segmentIndex = activeSegmentIndex,
                positionMs = _currentPositionMs.value,
                totalDurationMs = readySegments[activeSegmentIndex]?.durationMs ?: 0L
            )
            startPrefetchPipeline()
        } else {
            play(activeSegmentIndex)
        }
    }

    fun togglePlayPause() {
        when (_playbackState.value) {
            is AudioPlaybackState.Playing -> pause()
            is AudioPlaybackState.Paused -> resume()
            else -> play(activeSegmentIndex)
        }
    }

    fun stop() {
        playbackJob?.cancel()
        prefetchJob?.cancel()
        prewarmJob?.cancel()
        playerEngine.stop()
        playerEngine.clearPreparedTrack()
        readySegments.clear()
        inFlightSynthesis.clear()
        _isBuffering.value = false
        _bufferedDurationSec.value = 0f
        _playbackState.value = AudioPlaybackState.Stopped
        _currentPositionMs.value = 0L
        cacheManager.setCurrentlyPlayingKey(null)
    }

    fun seekToSegment(index: Int) {
        if (segments.isEmpty()) return
        val targetIndex = index.coerceIn(0, segments.lastIndex)
        if (targetIndex == activeSegmentIndex && _playbackState.value is AudioPlaybackState.Playing) {
            return
        }

        activeSegmentIndex = targetIndex
        activeWordIndex = 0
        _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        onSegmentChanged?.invoke(activeSegmentIndex)

        playerEngine.clearPreparedTrack()
        prefetchJob?.cancel()
        playbackJob?.cancel()
        play(targetIndex)
    }

    /**
     * Seeks relatively in time (+15s or -15s).
     * If delta crosses sentence boundaries, automatically navigates sentences.
     */
    fun seekRelativeMs(deltaMs: Long) {
        if (segments.isEmpty()) return
        val currentChunk = readySegments[activeSegmentIndex]
        val currentDuration = currentChunk?.durationMs ?: 5000L
        val currentPos = _currentPositionMs.value
        val targetPos = currentPos + deltaMs

        if (targetPos in 0L until currentDuration) {
            // Seek within active segment
            playerEngine.seekTo(targetPos)
            _currentPositionMs.value = targetPos
        } else if (targetPos < 0L) {
            // Step back to previous segment
            val prevIndex = activeSegmentIndex - 1
            if (prevIndex >= 0) {
                seekToSegment(prevIndex)
            } else {
                playerEngine.seekTo(0L)
                _currentPositionMs.value = 0L
            }
        } else {
            // Step forward to next segment
            val nextIndex = activeSegmentIndex + 1
            if (nextIndex < segments.size) {
                seekToSegment(nextIndex)
            } else {
                playerEngine.seekTo(currentDuration)
            }
        }
    }

    fun skipNextSegment() {
        if (segments.isEmpty()) return
        val next = (activeSegmentIndex + 1).coerceAtMost(segments.lastIndex)
        seekToSegment(next)
    }

    fun skipPreviousSegment() {
        if (segments.isEmpty()) return
        val prev = (activeSegmentIndex - 1).coerceAtLeast(0)
        seekToSegment(prev)
    }

    fun skipNextParagraph() {
        if (segments.isEmpty()) return
        val currentParagraph = segments.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val target = segments.firstOrNull { it.paragraphIndex > currentParagraph }
        if (target != null) {
            seekToSegment(target.index)
        } else {
            seekToSegment(segments.lastIndex)
        }
    }

    fun skipPreviousParagraph() {
        if (segments.isEmpty()) return
        val currentParagraph = segments.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val currentSeg = segments.getOrNull(activeSegmentIndex)
        val firstInCurrent = segments.firstOrNull { it.paragraphIndex == currentParagraph }?.index ?: 0

        // If we are past the start of the current paragraph, jump to beginning of current paragraph first
        if (currentSeg != null && currentSeg.index > firstInCurrent) {
            seekToSegment(firstInCurrent)
        } else {
            // Jump to beginning of previous paragraph
            val prevParagraph = currentParagraph - 1
            val target = segments.firstOrNull { it.paragraphIndex == prevParagraph }
            if (target != null) {
                seekToSegment(target.index)
            } else {
                seekToSegment(0)
            }
        }
    }

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setSpeed(speed)
    }

    fun setVoice(voice: KokoroVoice) {
        if (currentVoice.id == voice.id) return
        currentVoice = voice
        readySegments.clear()
        inFlightSynthesis.clear()
        playerEngine.clearPreparedTrack()

        if (_playbackState.value is AudioPlaybackState.Playing) {
            play(activeSegmentIndex)
        } else if (segments.isNotEmpty()) {
            prewarmJob?.cancel()
            prewarmJob = scope.launch {
                getOrSynthesizeSegment(activeSegmentIndex)
            }
        }
    }

    private suspend fun advanceToNextSegment() {
        val nextIndex = activeSegmentIndex + 1
        if (nextIndex < segments.size) {
            activeSegmentIndex = nextIndex
            activeWordIndex = 0
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
            onSegmentChanged?.invoke(activeSegmentIndex)

            var nextChunk = readySegments[nextIndex]
            if (nextChunk == null) {
                _isBuffering.value = true
                nextChunk = getOrSynthesizeSegment(nextIndex)
                _isBuffering.value = false
            }

            if (nextChunk != null) {
                cacheManager.setCurrentlyPlayingKey(
                    cacheManager.generateCacheKey(currentDocumentId, nextIndex, segments[nextIndex].text, currentVoice.id)
                )

                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = nextChunk.segmentIndex,
                    positionMs = 0L,
                    totalDurationMs = nextChunk.durationMs
                )

                playerEngine.playPcmChunk(
                    pcm16Bytes = nextChunk.pcmBytes,
                    segmentIndex = nextChunk.segmentIndex,
                    durationMs = nextChunk.durationMs
                )

                // Evict older finished chunks from memory cache (keep max 3 past chunks)
                readySegments.keys.filter { it < nextIndex - 3 }.forEach { readySegments.remove(it) }

                // Prime chunk after next into playerEngine ahead of time
                readySegments[nextIndex + 1]?.let { afterNext ->
                    playerEngine.prepareNextChunk(afterNext.pcmBytes, nextIndex + 1, afterNext.durationMs)
                }

                startPrefetchPipeline()
                persistReadingProgress(activeSegmentIndex, 0)
            }
        } else {
            // Reached end of document
            stop()
        }
    }

    private fun startPrefetchPipeline() {
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            var lookaheadIndex = activeSegmentIndex + 1
            while (isActive && lookaheadIndex < segments.size) {
                val bufferedMs = readySegments.entries
                    .filter { it.key > activeSegmentIndex }
                    .sumOf { it.value.durationMs }
                val bufferedSec = bufferedMs / 1000f
                _bufferedDurationSec.value = bufferedSec
                TtsDiagnosticsTracker.updateBufferDuration(bufferedSec)

                if (bufferedSec >= DEFAULT_TARGET_BUFFER_SEC) {
                    delay(1000)
                    continue
                }

                if (!readySegments.containsKey(lookaheadIndex)) {
                    val chunk = getOrSynthesizeSegment(lookaheadIndex)
                    if (chunk != null && lookaheadIndex == activeSegmentIndex + 1) {
                        playerEngine.prepareNextChunk(chunk.pcmBytes, lookaheadIndex, chunk.durationMs)
                    }
                }
                lookaheadIndex++
            }
        }
    }

    /**
     * Deduplicates in-flight synthesis jobs so that prefetching and playback never compete
     * or double-synthesize the same segment.
     */
    private suspend fun getOrSynthesizeSegment(index: Int): PlaybackSegment? {
        if (index !in segments.indices) return null
        readySegments[index]?.let { return it }

        val deferred = queueMutex.withLock {
            readySegments[index]?.let { return it }
            inFlightSynthesis.getOrPut(index) {
                scope.async(Dispatchers.Default) {
                    try {
                        loadOrSynthesizeSegment(index)
                    } finally {
                        queueMutex.withLock { inFlightSynthesis.remove(index) }
                    }
                }
            }
        }

        return deferred.await()
    }

    private suspend fun loadOrSynthesizeSegment(index: Int): PlaybackSegment? = withContext(Dispatchers.Default) {
        if (index !in segments.indices) return@withContext null
        val segment = segments[index]

        // Ensure TTS engine is initialized
        if (!ttsEngine.isInitialized()) {
            val app = context.applicationContext as? KokoroReaderApp
            val initialized = app?.ensureTtsInitialized() ?: false
            if (!initialized) {
                val err = "Kokoro TTS engine is not initialized. Ensure a model is downloaded in Model Manager."
                Log.e(TAG, err)
                return@withContext null
            }
        }

        // 1. Check persistent disk cache first
        val cached = cacheManager.getCachedAudio(
            documentId = currentDocumentId,
            segmentIndex = index,
            text = segment.text,
            voiceId = currentVoice.id
        )

        if (cached != null) {
            val file = File(cached.audioFilePath)
            if (file.exists() && file.length() > 0) {
                val pcm = file.readBytes()
                val timings = TimingExtractor.computeWordTimings(segment.wordTokens, cached.durationMs)
                TtsDiagnosticsTracker.recordGeneration(
                    genDurationMs = 2,
                    audioDurationMs = cached.durationMs,
                    isCacheHit = true
                )
                val chunk = PlaybackSegment(
                    segmentIndex = index,
                    pcmBytes = pcm,
                    durationMs = cached.durationMs,
                    wordTimings = timings,
                    isFromCache = true
                )
                readySegments[index] = chunk
                Log.i(TAG, "Segment $index loaded from cache (${cached.durationMs}ms)")
                return@withContext chunk
            }
        }

        // 2. Synthesize using Kokoro TTS
        val speechText = segment.normalizedText.ifBlank { segment.text }
        Log.i(TAG, "Synthesizing segment $index with voice ${currentVoice.name}: \"$speechText\"")
        val genResult = ttsEngine.generate(
            text = speechText,
            voice = currentVoice,
            speed = currentSpeed,
            wordTokens = segment.wordTokens
        ).fold(
            onSuccess = { it },
            onFailure = { err ->
                Log.e(TAG, "TTS synthesis failed for segment $index: ${err.message}", err)
                null
            }
        )

        if (genResult != null) {
            val pcmBytes = genResult.pcm16Bytes

            // Save into persistent cache
            cacheManager.putCachedAudio(
                documentId = currentDocumentId,
                segmentIndex = index,
                text = segment.text,
                voiceId = currentVoice.id,
                pcmBytes = pcmBytes,
                durationMs = genResult.durationMs
            )

            val chunk = PlaybackSegment(
                segmentIndex = index,
                pcmBytes = pcmBytes,
                durationMs = genResult.durationMs,
                wordTimings = genResult.wordTimings,
                isFromCache = false
            )
            readySegments[index] = chunk
            Log.i(TAG, "Segment $index synthesized and ready (${genResult.durationMs}ms, RTF=${String.format("%.3f", genResult.rtf)})")
            return@withContext chunk
        }

        null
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
