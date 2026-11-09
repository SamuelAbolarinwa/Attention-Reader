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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    private var synthesisJob: Job? = null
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
            // Already prepared, just update position if needed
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
        }
    }

    fun play(startIndex: Int = activeSegmentIndex) {
        if (segments.isEmpty()) return

        activeSegmentIndex = startIndex.coerceIn(0, segments.lastIndex)
        _currentActiveSegment.value = segments.getOrNull(activeSegmentIndex)
        onSegmentChanged?.invoke(activeSegmentIndex)

        synthesisJob?.cancel()
        synthesisJob = scope.launch {
            val playStartTime = System.currentTimeMillis()

            // Check if chunk is ready in memory
            var chunk = readyChunks[activeSegmentIndex]
            if (chunk == null) {
                _isBuffering.value = true
                chunk = loadOrSynthesizeSegment(activeSegmentIndex)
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

                // Start prefetching upcoming segments in background
                startPrefetchPipeline()
            } else {
                Log.e(TAG, "Failed to produce audio for segment $activeSegmentIndex")
            }
        }
    }

    fun pause() {
        playerEngine.pause()
        // Stop background prefetching to save battery while paused
        synthesisJob?.cancel()
    }

    fun resume() {
        playerEngine.resume()
        startPrefetchPipeline()
    }

    fun stop() {
        synthesisJob?.cancel()
        playerEngine.stop()
        readyChunks.clear()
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

        // Cancel outdated in-flight jobs and start playback for new target
        synthesisJob?.cancel()
        play(targetIndex)
    }

    fun setSpeed(speed: Float) {
        currentSpeed = speed
        playerEngine.setSpeed(speed)
    }

    fun setVoice(voice: KokoroVoice) {
        if (currentVoice.id == voice.id) return
        currentVoice = voice
        // Discard precomputed in-memory chunks of old voice
        readyChunks.clear()
        // If playing, restart current segment with new voice
        if (playerEngine.playbackState.value is AudioPlaybackState.Playing) {
            play(activeSegmentIndex)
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
                nextChunk = loadOrSynthesizeSegment(nextIndex)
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

                startPrefetchPipeline()
            }
        } else {
            // Reached end of document
            stop()
        }
    }

    private fun startPrefetchPipeline() {
        synthesisJob?.cancel()
        synthesisJob = scope.launch {
            var lookaheadIndex = activeSegmentIndex + 1
            while (isActive && lookaheadIndex < segments.size) {
                // Compute current total buffered duration in seconds ahead of active segment
                val bufferedMs = readyChunks.entries
                    .filter { it.key > activeSegmentIndex }
                    .sumOf { it.value.durationMs }
                val bufferedSec = bufferedMs / 1000f
                TtsDiagnosticsTracker.updateBufferDuration(bufferedSec)

                if (bufferedSec >= DEFAULT_TARGET_BUFFER_SEC) {
                    // Buffer target met (e.g. 25-30s buffered), sleep and check periodically
                    delay(1500)
                    continue
                }

                if (!readyChunks.containsKey(lookaheadIndex)) {
                    val chunk = loadOrSynthesizeSegment(lookaheadIndex)
                    if (chunk != null) {
                        readyChunks[lookaheadIndex] = chunk
                    }
                }
                lookaheadIndex++
            }
        }
    }

    private suspend fun loadOrSynthesizeSegment(index: Int): ReadyAudioChunk? = withContext(Dispatchers.Default) {
        if (index !in segments.indices) return@withContext null
        val segment = segments[index]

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
                return@withContext chunk
            }
        }

        // 2. Synthesize using Kokoro TTS
        val genResult = ttsEngine.generate(
            text = segment.normalizedText.ifBlank { segment.text },
            voice = currentVoice,
            speed = currentSpeed,
            wordTokens = segment.wordTokens
        ).getOrNull()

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
            return@withContext chunk
        }

        null
    }
}

