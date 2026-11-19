package com.kokoro.reader.audio

import android.content.Context
import android.util.Log
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.tts.KokoroEngine
import com.kokoro.reader.tts.TimingExtractor
import com.kokoro.reader.tts.TtsDiagnosticsTracker
import com.kokoro.reader.tts.WordTiming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class ReadyAudioChunk(
    val segmentIndex: Int,
    val pcmBytes: ByteArray,
    val durationMs: Long,
    val wordTimings: List<WordTiming>,
    val isFromCache: Boolean
)

class AudioProgressiveQueue(
    private val context: Context,
    private val ttsEngine: KokoroEngine,
    private val cacheManager: AudioCacheManager,
    private val playerEngine: AudioPlayerEngine
) {
    companion object {
        private const val TAG = "AudioProgressiveQueue"
        private const val DEFAULT_TARGET_BUFFER_SEC = 25f
    }

    private val scope = CoroutineScope(Dispatchers.Default + Job())
    private val queueMutex = Mutex()

    private var currentDocumentId: String = ""
    private var segments: List<TextSegment> = emptyList()

    @Volatile
    private var activeSegmentIndex: Int = 0
    @Volatile
    private var currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
    @Volatile
    private var currentSpeed: Float = 1.0f

    // Prefetched ready chunks in memory: segmentIndex -> ReadyAudioChunk
    private val readyChunks = ConcurrentHashMap<Int, ReadyAudioChunk>()

    // In-flight deduplication: segmentIndex -> Deferred
    private val inFlightJobs = ConcurrentHashMap<Int, Deferred<ReadyAudioChunk?>>()

    private var playbackJob: Job? = null
    private var prefetchJob: Job? = null
    private var prewarmJob: Job? = null

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _currentActiveSegment = MutableStateFlow<TextSegment?>(null)
    val currentActiveSegment: StateFlow<TextSegment?> = _currentActiveSegment.asStateFlow()

    var onSegmentChanged: ((Int) -> Unit)? = null

    init {
        playerEngine.onSegmentCompleted = {
            scope.launch {
                advanceToNextSegment()
            }
        }
    }

    fun prepareDocument(
        documentId: String,
        documentSegments: List<TextSegment>,
        startIndex: Int = 0,
        voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
        speed: Float = 1.0f
    ) {
        if (currentDocumentId == documentId && segments == documentSegments) {
            activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
            return
        }

        stop()
        currentDocumentId = documentId
        segments = documentSegments
        activeSegmentIndex = startIndex.coerceIn(0, maxOf(0, segments.size - 1))
        currentVoice = voice
        currentSpeed = speed

        if (segments.isNotEmpty()) {
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)

            // PRE-WARM: Pre-synthesize initial segment in background so tapping Play has 0ms delay!
            prewarmJob?.cancel()
            prewarmJob = scope.launch {
                Log.i(TAG, "Prewarming segment $activeSegmentIndex on document load...")
                val firstChunk = getOrSynthesizeSegment(activeSegmentIndex)
                if (firstChunk != null && activeSegmentIndex + 1 < segments.size) {
                    val nextChunk = getOrSynthesizeSegment(activeSegmentIndex + 1)
                    if (nextChunk != null) {
                        playerEngine.prepareNextChunk(nextChunk.pcmBytes, activeSegmentIndex + 1, nextChunk.durationMs)
                    }
                }
            }
        }
    }

    fun play(startIndex: Int = activeSegmentIndex) {
        if (segments.isEmpty()) return

        activeSegmentIndex = startIndex.coerceIn(0, segments.lastIndex)
        _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        onSegmentChanged?.invoke(activeSegmentIndex)

        playbackJob?.cancel()
        playbackJob = scope.launch {
            val playStartTime = System.currentTimeMillis()

            var chunk = readyChunks[activeSegmentIndex]
            if (chunk == null) {
                _isBuffering.value = true
                chunk = getOrSynthesizeSegment(activeSegmentIndex)
                _isBuffering.value = false
            }

            if (chunk != null) {
                val latency = System.currentTimeMillis() - playStartTime
                TtsDiagnosticsTracker.recordTimeToFirstAudible(latency)

                cacheManager.setCurrentlyPlayingKey(
                    cacheManager.generateCacheKey(currentDocumentId, activeSegmentIndex, segments[activeSegmentIndex].text, currentVoice.id)
                )

                playerEngine.playPcmChunk(
                    pcm16Bytes = chunk.pcmBytes,
                    segmentIndex = chunk.segmentIndex,
                    durationMs = chunk.durationMs
                )

                // Prime next segment if already present
                readyChunks[activeSegmentIndex + 1]?.let { next ->
                    playerEngine.prepareNextChunk(next.pcmBytes, activeSegmentIndex + 1, next.durationMs)
                }

                // Start prefetching upcoming segments in background
                startPrefetchPipeline()
            } else {
                Log.e(TAG, "Failed to produce audio for segment $activeSegmentIndex")
            }
        }
    }

    fun pause() {
        playerEngine.pause()
        // Stop background prefetching to save CPU and battery while paused
        prefetchJob?.cancel()
        playbackJob?.cancel()
    }

    fun resume() {
        playerEngine.resume()
        startPrefetchPipeline()
    }

    fun stop() {
        playbackJob?.cancel()
        prefetchJob?.cancel()
        prewarmJob?.cancel()
        playerEngine.stop()
        playerEngine.clearPreparedTrack()
        readyChunks.clear()
        inFlightJobs.clear()
        _isBuffering.value = false
        cacheManager.setCurrentlyPlayingKey(null)
    }

    fun seekToSegment(index: Int) {
        if (segments.isEmpty()) return
        val targetIndex = index.coerceIn(0, segments.lastIndex)
        if (targetIndex == activeSegmentIndex && playerEngine.playbackState.value is AudioPlaybackState.Playing) {
            return
        }

        activeSegmentIndex = targetIndex
        _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        onSegmentChanged?.invoke(activeSegmentIndex)

        playerEngine.clearPreparedTrack()
        prefetchJob?.cancel()
        playbackJob?.cancel()
        play(targetIndex)
    }

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setSpeed(speed)
    }

    fun setVoice(voice: KokoroVoice) {
        if (currentVoice.id == voice.id) return
        currentVoice = voice
        readyChunks.clear()
        inFlightJobs.clear()
        playerEngine.clearPreparedTrack()

        if (playerEngine.playbackState.value is AudioPlaybackState.Playing) {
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
            _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
            onSegmentChanged?.invoke(activeSegmentIndex)

            var nextChunk = readyChunks[nextIndex]
            if (nextChunk == null) {
                _isBuffering.value = true
                nextChunk = getOrSynthesizeSegment(nextIndex)
                _isBuffering.value = false
            }

            if (nextChunk != null) {
                cacheManager.setCurrentlyPlayingKey(
                    cacheManager.generateCacheKey(currentDocumentId, nextIndex, segments[nextIndex].text, currentVoice.id)
                )

                playerEngine.playPcmChunk(
                    pcm16Bytes = nextChunk.pcmBytes,
                    segmentIndex = nextChunk.segmentIndex,
                    durationMs = nextChunk.durationMs
                )

                // Evict older finished chunks from memory cache (keep max 3 past chunks)
                readyChunks.keys.filter { it < nextIndex - 3 }.forEach { readyChunks.remove(it) }

                // Prime the chunk after next into playerEngine ahead of time
                readyChunks[nextIndex + 1]?.let { afterNext ->
                    playerEngine.prepareNextChunk(afterNext.pcmBytes, nextIndex + 1, afterNext.durationMs)
                }

                startPrefetchPipeline()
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
                val bufferedMs = readyChunks.entries
                    .filter { it.key > activeSegmentIndex }
                    .sumOf { it.value.durationMs }
                val bufferedSec = bufferedMs / 1000f
                TtsDiagnosticsTracker.updateBufferDuration(bufferedSec)

                if (bufferedSec >= DEFAULT_TARGET_BUFFER_SEC) {
                    delay(1000)
                    continue
                }

                if (!readyChunks.containsKey(lookaheadIndex)) {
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
    private suspend fun getOrSynthesizeSegment(index: Int): ReadyAudioChunk? {
        if (index !in segments.indices) return null
        readyChunks[index]?.let { return it }

        val deferred = queueMutex.withLock {
            readyChunks[index]?.let { return it }
            inFlightJobs.getOrPut(index) {
                scope.async(Dispatchers.Default) {
                    try {
                        loadOrSynthesizeSegment(index)
                    } finally {
                        queueMutex.withLock { inFlightJobs.remove(index) }
                    }
                }
            }
        }

        return deferred.await()
    }

    private suspend fun loadOrSynthesizeSegment(index: Int): ReadyAudioChunk? = withContext(Dispatchers.Default) {
        if (index !in segments.indices) return@withContext null
        val segment = segments[index]

        // Ensure TTS engine is initialized
        if (!ttsEngine.isInitialized()) {
            val app = context.applicationContext as? com.kokoro.reader.KokoroReaderApp
            val initialized = app?.ensureTtsInitialized() ?: false
            if (!initialized) {
                val err = "Kokoro TTS engine is not initialized. Ensure a model is downloaded in Model Manager."
                Log.e(TAG, err)
                Log.e("ProgressiveQueue", err)
                Log.e("KokoroTTS", err)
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
                val chunk = ReadyAudioChunk(
                    segmentIndex = index,
                    pcmBytes = pcm,
                    durationMs = cached.durationMs,
                    wordTimings = timings,
                    isFromCache = true
                )
                readyChunks[index] = chunk
                Log.i("ProgressiveQueue", "Segment $index loaded from cache (${cached.durationMs}ms)")
                return@withContext chunk
            }
        }

        // 2. Synthesize using Kokoro TTS
        val speechText = segment.normalizedText.ifBlank { segment.text }
        Log.i("ProgressiveQueue", "Synthesizing segment $index with voice ${currentVoice.name}: \"$speechText\"")
        val genResult = ttsEngine.generate(
            text = speechText,
            voice = currentVoice,
            speed = currentSpeed,
            wordTokens = segment.wordTokens
        ).fold(
            onSuccess = { it },
            onFailure = { err ->
                Log.e(TAG, "TTS synthesis failed for segment $index: ${err.message}", err)
                Log.e("ProgressiveQueue", "TTS synthesis failed for segment $index: ${err.message}")
                Log.e("KokoroTTS", "TTS synthesis failed for segment $index: ${err.message}")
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

            val chunk = ReadyAudioChunk(
                segmentIndex = index,
                pcmBytes = pcmBytes,
                durationMs = genResult.durationMs,
                wordTimings = genResult.wordTimings,
                isFromCache = false
            )
            readyChunks[index] = chunk
            Log.i("ProgressiveQueue", "Segment $index synthesized and ready (${genResult.durationMs}ms, RTF=${String.format("%.3f", genResult.rtf)})")
            return@withContext chunk
        }

        null
    }
}
