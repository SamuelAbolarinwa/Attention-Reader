package com.kokoro.reader.ui.reader

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.AudioProgressiveQueue
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.preferences.ReaderSettings
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.tts.TimingExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ReaderUiState(
    val document: DocumentItem? = null,
    val segments: List<TextSegment> = emptyList(),
    val activeSegmentIndex: Int = 0,
    val activeWordIndex: Int = 0,
    val currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
    val currentSpeed: Float = 1.0f,
    val isAutoScrollSuspended: Boolean = false,
    val bookmarks: List<Bookmark> = emptyList(),
    val errorMessage: String? = null
)

class ReaderViewModel(
    private val documentRepository: DocumentRepository,
    private val progressiveQueue: AudioProgressiveQueue,
    private val playerEngine: AudioPlayerEngine,
    private val preferences: ReaderPreferences,
    private val app: KokoroReaderApp
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    val settings: StateFlow<ReaderSettings> = preferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    val playbackState: StateFlow<AudioPlaybackState> = playerEngine.playbackState
    val currentPositionMs: StateFlow<Long> = playerEngine.currentPositionMs
    val isBuffering: StateFlow<Boolean> = progressiveQueue.isBuffering

    init {
        // Observe segment changes from progressive queue
        progressiveQueue.onSegmentChanged = { newIndex ->
            _uiState.value = _uiState.value.copy(
                activeSegmentIndex = newIndex,
                activeWordIndex = 0
            )
            val doc = _uiState.value.document
            if (doc != null) {
                viewModelScope.launch {
                    documentRepository.updateReadingProgress(
                        documentId = doc.id,
                        segmentIndex = newIndex,
                        wordIndex = 0,
                        totalSegments = _uiState.value.segments.size
                    )
                }
            }
        }

        // Observe player position for word-level highlighting
        viewModelScope.launch {
            currentPositionMs.collect { posMs ->
                val state = _uiState.value
                val segment = state.segments.getOrNull(state.activeSegmentIndex)
                if (segment != null && segment.wordTokens.isNotEmpty()) {
                    val timings = TimingExtractor.computeWordTimings(segment.wordTokens, segment.wordTokens.size * 350L)
                    val wordIdx = TimingExtractor.findActiveWordIndex(timings, posMs)
                    if (wordIdx != state.activeWordIndex) {
                        _uiState.value = state.copy(activeWordIndex = wordIdx)
                    }
                }
            }
        }
    }

    fun loadDocument(documentId: String) {
        viewModelScope.launch {
            val doc = documentRepository.getDocumentById(documentId)
            if (doc == null) {
                _uiState.value = _uiState.value.copy(errorMessage = "Document not found")
                return@launch
            }

            val segments = documentRepository.loadDocumentSegments(documentId)
            val voice = KokoroVoice.findById(doc.lastVoiceId)
            val initialIndex = doc.currentSegmentIndex.coerceIn(0, maxOf(0, segments.size - 1))

            _uiState.value = _uiState.value.copy(
                document = doc,
                segments = segments,
                activeSegmentIndex = initialIndex,
                currentVoice = voice,
                currentSpeed = doc.lastPlaybackSpeed
            )

            progressiveQueue.prepareDocument(
                documentId = documentId,
                documentSegments = segments,
                startIndex = initialIndex,
                voice = voice,
                speed = doc.lastPlaybackSpeed
            )

            // Collect bookmarks
            documentRepository.getBookmarksForDocumentFlow(documentId).collect { marks ->
                _uiState.value = _uiState.value.copy(bookmarks = marks)
            }
        }
    }

    fun togglePlayPause() {
        when (playbackState.value) {
            is AudioPlaybackState.Playing -> progressiveQueue.pause()
            is AudioPlaybackState.Paused -> progressiveQueue.resume()
            else -> progressiveQueue.play(_uiState.value.activeSegmentIndex)
        }
    }

    fun seekToSegment(index: Int) {
        _uiState.value = _uiState.value.copy(
            activeSegmentIndex = index,
            activeWordIndex = 0,
            isAutoScrollSuspended = false
        )
        progressiveQueue.seekToSegment(index)
    }

    fun skipNext() {
        val next = (_uiState.value.activeSegmentIndex + 1).coerceAtMost(_uiState.value.segments.lastIndex)
        seekToSegment(next)
    }

    fun skipPrevious() {
        val prev = (_uiState.value.activeSegmentIndex - 1).coerceAtLeast(0)
        seekToSegment(prev)
    }

    fun setSpeed(speed: Float) {
        _uiState.value = _uiState.value.copy(currentSpeed = speed)
        progressiveQueue.setSpeed(speed)
    }

    fun setVoice(voice: KokoroVoice) {
        _uiState.value = _uiState.value.copy(currentVoice = voice)
        progressiveQueue.setVoice(voice)
    }

    fun previewVoice(voice: KokoroVoice) {
        viewModelScope.launch(Dispatchers.Default) {
            try {
                if (!app.ensureTtsInitialized()) {
                    _uiState.value = _uiState.value.copy(errorMessage = "Kokoro model not initialized yet. Please download a model.")
                    return@launch
                }
                Log.i("KokoroTTS", "Synthesizing test preview for voice ${voice.name} (${voice.id})...")
                val sampleText = "Hello! I am ${voice.name}. This is Kokoro offline neural speech on your device."
                val genResult = app.ttsEngine.generate(
                    text = sampleText,
                    voice = voice,
                    speed = 1.0f,
                    wordTokens = emptyList()
                ).getOrThrow()

                Log.i("KokoroTTS", "Playing test voice preview (${genResult.durationMs}ms)...")
                playerEngine.playPcmChunk(
                    pcm16Bytes = genResult.pcm16Bytes,
                    segmentIndex = -1,
                    durationMs = genResult.durationMs
                )
            } catch (e: Exception) {
                Log.e("KokoroTTS", "Failed to play voice preview", e)
                _uiState.value = _uiState.value.copy(errorMessage = "Voice preview failed: ${e.message}")
            }
        }
    }

    fun setAutoScrollSuspended(suspended: Boolean) {
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = suspended)
    }

    fun addBookmark() {
        val doc = _uiState.value.document ?: return
        val currentSeg = _uiState.value.segments.getOrNull(_uiState.value.activeSegmentIndex) ?: return
        viewModelScope.launch {
            documentRepository.addBookmark(
                documentId = doc.id,
                segmentIndex = currentSeg.index,
                previewText = currentSeg.previewText
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        progressiveQueue.pause()
    }
}

