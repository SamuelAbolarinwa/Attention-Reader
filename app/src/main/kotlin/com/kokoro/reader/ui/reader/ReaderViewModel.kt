package com.kokoro.reader.ui.reader

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.NarrationCoordinator
import com.kokoro.reader.audio.PreparationWorker
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.preferences.ReaderSettings
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.document.ChapterEntry
import com.kokoro.reader.document.ChapterExtractor
import com.kokoro.reader.document.DocumentSearchEngine
import com.kokoro.reader.document.SearchMatch
import com.kokoro.reader.tts.TimingExtractor
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ReaderUiState(
    val document: DocumentItem? = null,
    val blocks: List<DocumentBlock> = emptyList(),
    val segments: List<TextSegment> = emptyList(),
    val activeSegmentIndex: Int = 0,
    val activeWordIndex: Int = 0,
    val currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
    val currentSpeed: Float = 1.0f,
    val isAutoScrollSuspended: Boolean = false,
    val bookmarks: List<Bookmark> = emptyList(),
    val previewingVoiceId: String? = null,
    val errorMessage: String? = null,
    val chapters: List<ChapterEntry> = emptyList(),
    val pageCount: Int = 0,
    val searchQuery: String = "",
    val searchMatches: List<SearchMatch> = emptyList(),
    val activeMatchIdx: Int = -1,
    val prepStatus: String? = null,
    val prepProgress: Int = 0
)

class ReaderViewModel(
    private val documentRepository: DocumentRepository,
    private val narrationCoordinator: NarrationCoordinator,
    private val playerEngine: AudioPlayerEngine,
    private val preferences: ReaderPreferences,
    private val app: KokoroReaderApp
) : ViewModel() {

    private val singleFlight = SingleFlightExecutor()

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    val settings: StateFlow<ReaderSettings> = preferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    val playbackState: StateFlow<AudioPlaybackState> = narrationCoordinator.playbackState
    val currentPositionMs: StateFlow<Long> = narrationCoordinator.currentPositionMs
    val isBuffering: StateFlow<Boolean> = narrationCoordinator.isBuffering
    val bufferedDurationSec: StateFlow<Float> = narrationCoordinator.bufferedDurationSec

    init {
        narrationCoordinator.onSegmentChanged = { newIndex ->
            _uiState.value = _uiState.value.copy(
                activeSegmentIndex = newIndex,
                activeWordIndex = 0
            )
        }

        // Synchronize word-level highlighting from hardware AudioTrack playback clock
        viewModelScope.launch {
            currentPositionMs.collect { posMs ->
                val state = _uiState.value
                val segment = state.segments.getOrNull(state.activeSegmentIndex)
                if (segment != null && segment.wordTokens.isNotEmpty()) {
                    val pState = playbackState.value
                    val measuredDur = if (pState is AudioPlaybackState.Playing && pState.totalDurationMs > 0L) {
                        pState.totalDurationMs
                    } else {
                        segment.wordTokens.size * 350L
                    }
                    val timings = TimingExtractor.computeWordTimings(segment.wordTokens, measuredDur)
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

            val blocks = documentRepository.loadDocumentBlocks(documentId)
            val segments = documentRepository.loadDocumentSegments(documentId)
            val chapters = ChapterExtractor.extractChapters(blocks, segments)
            val pageCount = ((blocks.mapNotNull { it.anchor.pageIndex }.maxOrNull() ?: -1) + 1).coerceAtLeast(0)
            val isAlreadyActive = narrationCoordinator.isDocumentActive(documentId)
            val voice = if (isAlreadyActive) narrationCoordinator.currentVoice else KokoroVoice.findById(doc.lastVoiceId)
            val speed = if (isAlreadyActive) narrationCoordinator.currentSpeed else doc.lastPlaybackSpeed
            val initialIndex = if (isAlreadyActive) {
                narrationCoordinator.activeSegmentIndex.coerceIn(0, maxOf(0, segments.size - 1))
            } else {
                doc.currentSegmentIndex.coerceIn(0, maxOf(0, segments.size - 1))
            }

            _uiState.value = _uiState.value.copy(
                document = doc,
                blocks = blocks,
                segments = segments,
                chapters = chapters,
                pageCount = pageCount,
                activeSegmentIndex = initialIndex,
                currentVoice = voice,
                currentSpeed = speed
            )

            viewModelScope.launch {
                PreparationWorker.observeWork(app, documentId).collect { infos ->
                    val info = infos.firstOrNull()
                    if (info != null && !info.state.isFinished) {
                        val status = info.progress.getString(PreparationWorker.KEY_STATUS) ?: "Preparing…"
                        val pct = info.progress.getInt(PreparationWorker.KEY_PROGRESS_PCT, 0)
                        _uiState.value = _uiState.value.copy(prepStatus = status, prepProgress = pct)
                    } else if (_uiState.value.prepStatus != null) {
                        _uiState.value = _uiState.value.copy(prepStatus = null, prepProgress = 0)
                    }
                }
            }

            narrationCoordinator.prepareDocument(
                documentId = documentId,
                title = doc.title,
                documentSegments = segments,
                startIndex = initialIndex,
                voice = voice,
                speed = speed,
                coverImagePath = doc.coverImagePath
            )

            documentRepository.getBookmarksForDocumentFlow(documentId).collect { marks ->
                _uiState.value = _uiState.value.copy(bookmarks = marks)
            }
        }
    }

    fun togglePlayPause() {
        narrationCoordinator.togglePlayPause()
    }

    fun seekToSegment(index: Int) {
        _uiState.value = _uiState.value.copy(
            activeSegmentIndex = index,
            activeWordIndex = 0,
            isAutoScrollSuspended = false
        )
        narrationCoordinator.seekToSegment(index)
    }

    fun seekToFraction(fraction: Float) {
        val segs = _uiState.value.segments
        if (segs.isEmpty()) return
        val target = (fraction.coerceIn(0f, 1f) * segs.lastIndex).toInt().coerceIn(0, segs.lastIndex)
        seekToSegment(target)
    }

    fun seekRelativeMs(offsetMs: Long) {
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.seekRelativeMs(offsetMs)
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        _uiState.value = _uiState.value.copy(
            activeSegmentIndex = segmentIndex,
            activeWordIndex = wordIndex.coerceAtLeast(0),
            isAutoScrollSuspended = false
        )
        narrationCoordinator.playFromWord(segmentIndex, wordIndex)
    }

    fun forceStartNow() = narrationCoordinator.forceStartNow()

    fun cancelPrefill() = narrationCoordinator.cancelPrefill()

    fun skipNext() {
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.skipNextSegment()
    }

    fun skipPrevious() {
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.skipPreviousSegment()
    }

    fun setSpeed(speed: Float) {
        _uiState.value = _uiState.value.copy(currentSpeed = speed)
        narrationCoordinator.setSpeed(speed)
    }

    fun toggleViewMode() {
        viewModelScope.launch {
            val next = if (settings.value.readerViewMode == "ORIGINAL") "CLEAN" else "ORIGINAL"
            preferences.updateReaderViewMode(next)
        }
    }

    fun setVoice(voice: KokoroVoice) {
        val pitch = settings.value.pitchForVoice(voice.id)
        _uiState.value = _uiState.value.copy(currentVoice = voice)
        narrationCoordinator.setVoice(voice, pitch)
        viewModelScope.launch {
            preferences.updateDefaultVoice(voice.id)
            preferences.recordRecentVoice(voice.id)
        }
    }

    fun setVoicePitch(voiceId: String, semitones: Float) {
        val snapped = ((semitones.coerceIn(-3f, 2f) * 2f).toInt() / 2f)
        if (voiceId == _uiState.value.currentVoice.id) {
            narrationCoordinator.setPitchSemitones(snapped)
        }
        playerEngine.setPitchSemitones(snapped)
        viewModelScope.launch {
            preferences.updateVoicePitch(voiceId, snapped)
        }
    }

    fun toggleFavouriteVoice(voiceId: String) {
        viewModelScope.launch {
            preferences.toggleFavouriteVoice(voiceId)
        }
    }

    private var previewJob: kotlinx.coroutines.Job? = null
    private var pausedDocForPreview = false

    fun stopVoicePreview() {
        previewJob?.cancel()
        previewJob = null
        playerEngine.stop()
        _uiState.value = _uiState.value.copy(previewingVoiceId = null)
        if (pausedDocForPreview) {
            pausedDocForPreview = false
            narrationCoordinator.resume()
        }
    }

    fun previewVoice(voice: KokoroVoice) {
        if (_uiState.value.previewingVoiceId == voice.id) {
            stopVoicePreview()
            return
        }
        previewJob?.cancel()
        playerEngine.stop()

        previewJob = viewModelScope.launch(Dispatchers.Default) {
            singleFlight.executeGuarded("preview_voice_${voice.id}") {
                try {
                    _uiState.value = _uiState.value.copy(previewingVoiceId = voice.id)
                    if (narrationCoordinator.playbackState.value is AudioPlaybackState.Playing) {
                        pausedDocForPreview = true
                        narrationCoordinator.pause()
                    }

                    val voicePitch = settings.value.pitchForVoice(voice.id)
                    playerEngine.setPitchSemitones(voicePitch)

                    val cachedPcm = app.cacheManager.getCachedVoicePreview(voice.id)
                    if (cachedPcm != null) {
                        playerEngine.playPcmChunk(
                            pcm16Bytes = cachedPcm,
                            segmentIndex = -1,
                            durationMs = (cachedPcm.size / 2 / 24).toLong()
                        )
                        return@executeGuarded
                    }

                    if (!app.ensureTtsInitialized()) {
                        _uiState.value = _uiState.value.copy(
                            errorMessage = "Voice engine is initializing. Please try again in a moment."
                        )
                        return@executeGuarded
                    }

                    val sampleText = KokoroVoice.PREVIEW_SAMPLE_TEXT
                    val genResult = app.ttsEngine.generate(
                        text = sampleText,
                        voice = voice,
                        speed = 1.0f,
                        wordTokens = emptyList()
                    ).getOrThrow()

                    app.cacheManager.putCachedVoicePreview(voice.id, genResult.pcm16Bytes)
                    playerEngine.playPcmChunk(
                        pcm16Bytes = genResult.pcm16Bytes,
                        segmentIndex = -1,
                        durationMs = genResult.durationMs
                    )
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Cancelled by user or replaced by another preview
                } catch (e: Exception) {
                    Log.e("PhononTTS", "Failed to play voice preview", e)
                    _uiState.value = _uiState.value.copy(errorMessage = "Voice preview failed: ${e.message}")
                } finally {
                    if (_uiState.value.previewingVoiceId == voice.id) {
                        _uiState.value = _uiState.value.copy(previewingVoiceId = null)
                    }
                    if (pausedDocForPreview) {
                        pausedDocForPreview = false
                        narrationCoordinator.resume()
                    }
                }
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

    private var searchJob: Job? = null

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchJob?.cancel()
        if (query.trim().length < 2) {
            _uiState.value = _uiState.value.copy(searchMatches = emptyList(), activeMatchIdx = -1)
            return
        }
        val segs = _uiState.value.segments
        searchJob = viewModelScope.launch(Dispatchers.Default) {
            delay(180)
            val matches = DocumentSearchEngine.search(segs, query)
            _uiState.value = _uiState.value.copy(
                searchMatches = matches,
                activeMatchIdx = if (matches.isNotEmpty()) 0 else -1,
                isAutoScrollSuspended = if (matches.isNotEmpty()) true else _uiState.value.isAutoScrollSuspended
            )
        }
    }

    fun nextSearchMatch() {
        val matches = _uiState.value.searchMatches
        if (matches.isEmpty()) return
        val next = (_uiState.value.activeMatchIdx + 1) % matches.size
        _uiState.value = _uiState.value.copy(activeMatchIdx = next, isAutoScrollSuspended = true)
    }

    fun prevSearchMatch() {
        val matches = _uiState.value.searchMatches
        if (matches.isEmpty()) return
        val prev = if (_uiState.value.activeMatchIdx <= 0) matches.lastIndex else _uiState.value.activeMatchIdx - 1
        _uiState.value = _uiState.value.copy(activeMatchIdx = prev, isAutoScrollSuspended = true)
    }

    fun closeSearch() {
        searchJob?.cancel()
        _uiState.value = _uiState.value.copy(searchQuery = "", searchMatches = emptyList(), activeMatchIdx = -1)
    }

    fun readFromSearchMatch(match: SearchMatch) {
        closeSearch()
        seekToSegment(match.segmentIndex)
        if (playbackState.value !is AudioPlaybackState.Playing) {
            narrationCoordinator.play(match.segmentIndex)
        }
    }

    fun goToPage(pageOneBased: Int): Boolean {
        val pageIdx = pageOneBased - 1
        val segIdx = ChapterExtractor.firstSegmentForPage(_uiState.value.segments, pageIdx) ?: return false
        seekToSegment(segIdx)
        return true
    }

    fun prepareNarration(minutes: Int) {
        val doc = _uiState.value.document ?: return
        PreparationWorker.enqueueNarrationPrep(
            context = app,
            documentId = doc.id,
            voiceId = _uiState.value.currentVoice.id,
            startSegment = _uiState.value.activeSegmentIndex,
            minutes = minutes
        )
    }

    fun cancelPreparation() {
        val doc = _uiState.value.document ?: return
        PreparationWorker.cancel(app, doc.id)
        _uiState.value = _uiState.value.copy(prepStatus = null, prepProgress = 0)
    }

    override fun onCleared() {
        super.onCleared()
        // NarrationCoordinator is owned by Application / MediaSessionService and keeps playing in background.
    }
}
