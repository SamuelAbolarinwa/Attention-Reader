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
import com.kokoro.reader.web.ContinuationDecision
import com.kokoro.reader.web.ExtractedWebArticle
import com.kokoro.reader.web.ExtractionQuality
import com.kokoro.reader.web.WebArticleExtractor
import com.kokoro.reader.web.WebImportResult
import com.kokoro.reader.web.WebReadingSessionManager
import com.kokoro.reader.web.WebSessionGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

sealed class WebReadAloudPrompt {
    data object None : WebReadAloudPrompt()
    data class Loading(val url: String, val stage: String = "Reading webpage…") : WebReadAloudPrompt()
    data class AmbiguousContinuation(val article: ExtractedWebArticle) : WebReadAloudPrompt()
    data class Error(val message: String) : WebReadAloudPrompt()
}

data class ReaderUiState(
    val document: DocumentItem? = null,
    val isLoadingDocument: Boolean = false,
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
    val prepProgress: Int = 0,
    val webReadAloudPrompt: WebReadAloudPrompt = WebReadAloudPrompt.None,
    val isWebReadAloudBusy: Boolean = false,
    val webPrepStage: String? = null
)

class ReaderViewModel(
    private val documentRepository: DocumentRepository,
    private val narrationCoordinator: NarrationCoordinator,
    private val playerEngine: AudioPlayerEngine,
    private val preferences: ReaderPreferences,
    private val app: KokoroReaderApp
) : ViewModel() {

    private val singleFlight = SingleFlightExecutor()
    private val loadGenId = AtomicLong(0L)
    private var loadDocJob: Job? = null
    private var bookmarkJob: Job? = null
    private var prepObserveJob: Job? = null
    private var webExtractJob: Job? = null
    private val webSessionGuard = WebSessionGuard()
    private val webContentRevision = AtomicLong(1L)
    @Volatile private var activeWebRequestKey: String? = null
    @Volatile private var webAutoPlayPermitted: Boolean = true

    @Volatile private var loadedDocumentId: String? = null
    @Volatile private var pendingPlayForDocumentId: String? = null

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
    val activeCoordinatorDocId: StateFlow<String> = narrationCoordinator.activeDocumentId
    val activeCoordinatorTitle: StateFlow<String> = narrationCoordinator.documentTitle

    init {
        // Observe coordinator segment strictly scoped to the document THIS ViewModel displays
        // (eliminates the old global onSegmentChanged callback overwrite between Book A & Book B)
        viewModelScope.launch {
            combine(
                narrationCoordinator.activeDocumentId,
                narrationCoordinator.currentActiveSegment
            ) { coordDocId, seg -> coordDocId to seg }.collect { (coordDocId, seg) ->
                val state = _uiState.value
                val myDocId = state.document?.id ?: return@collect
                if (coordDocId == myDocId && seg != null && seg.index != state.activeSegmentIndex) {
                    _uiState.value = state.copy(
                        activeSegmentIndex = seg.index.coerceIn(0, maxOf(0, state.segments.lastIndex)),
                        activeWordIndex = 0
                    )
                }
            }
        }

        // Hardware-clock word-level highlight sync strictly scoped to the active document
        viewModelScope.launch {
            currentPositionMs.collect { posMs ->
                val state = _uiState.value
                val myDocId = state.document?.id ?: return@collect
                if (narrationCoordinator.activeDocumentId.value != myDocId) return@collect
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
        val myGen = loadGenId.incrementAndGet()
        loadDocJob?.cancel()
        bookmarkJob?.cancel()
        prepObserveJob?.cancel()
        loadedDocumentId = null
        _uiState.value = _uiState.value.copy(isLoadingDocument = true, errorMessage = null)

        loadDocJob = viewModelScope.launch {
            val doc = documentRepository.getDocumentById(documentId)
            if (loadGenId.get() != myGen) return@launch
            if (doc == null) {
                _uiState.value = _uiState.value.copy(isLoadingDocument = false, errorMessage = "Document not found")
                return@launch
            }

            val blocks = documentRepository.loadDocumentBlocks(documentId)
            if (loadGenId.get() != myGen) return@launch
            val segments = documentRepository.loadDocumentSegments(documentId)
            if (loadGenId.get() != myGen) return@launch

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

            loadedDocumentId = documentId
            _uiState.value = _uiState.value.copy(
                document = doc,
                isLoadingDocument = false,
                blocks = blocks,
                segments = segments,
                chapters = chapters,
                pageCount = pageCount,
                activeSegmentIndex = initialIndex,
                currentVoice = voice,
                currentSpeed = speed
            )

            narrationCoordinator.prepareDocument(
                documentId = documentId,
                title = doc.title,
                documentSegments = segments,
                startIndex = initialIndex,
                voice = voice,
                speed = speed,
                coverImagePath = doc.coverImagePath,
                preserveIfActive = true
            )

            // Execute deferred Play request if user tapped Play before document finished loading
            if (pendingPlayForDocumentId == documentId) {
                pendingPlayForDocumentId = null
                narrationCoordinator.play(initialIndex, 0)
            }

            prepObserveJob = viewModelScope.launch {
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

            bookmarkJob = viewModelScope.launch {
                documentRepository.getBookmarksForDocumentFlow(documentId).collect { marks ->
                    _uiState.value = _uiState.value.copy(bookmarks = marks)
                }
            }
        }
    }

    private fun ensureDocumentBoundToCoordinator(playIfUnbound: Boolean = false): Boolean {
        val doc = _uiState.value.document
        if (doc == null || loadedDocumentId != doc.id) {
            if (playIfUnbound && doc != null) {
                pendingPlayForDocumentId = doc.id
            }
            return false
        }
        if (narrationCoordinator.activeDocumentId.value != doc.id) {
            narrationCoordinator.prepareDocument(
                documentId = doc.id,
                title = doc.title,
                documentSegments = _uiState.value.segments,
                startIndex = _uiState.value.activeSegmentIndex,
                voice = _uiState.value.currentVoice,
                speed = _uiState.value.currentSpeed,
                coverImagePath = doc.coverImagePath,
                preserveIfActive = false
            )
        }
        return true
    }

    fun togglePlayPause() {
        val doc = _uiState.value.document
        if (doc == null || loadedDocumentId != doc.id) {
            if (_uiState.value.isLoadingDocument && doc != null) {
                pendingPlayForDocumentId = doc.id
            }
            return
        }
        // If user pauses during webpage preparation, suppress autoplay once extraction completes
        if (_uiState.value.isWebReadAloudBusy && webAutoPlayPermitted) {
            webAutoPlayPermitted = false
        }
        ensureDocumentBoundToCoordinator()
        narrationCoordinator.togglePlayPause()
    }

    fun seekToSegment(index: Int) {
        if (!ensureDocumentBoundToCoordinator()) return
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
        if (!ensureDocumentBoundToCoordinator()) return
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.seekRelativeMs(offsetMs)
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        if (!ensureDocumentBoundToCoordinator(playIfUnbound = true)) return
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
        if (!ensureDocumentBoundToCoordinator()) return
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.skipNextSegment()
    }

    fun skipPrevious() {
        if (!ensureDocumentBoundToCoordinator()) return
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

    private var previewJob: Job? = null

    fun stopVoicePreview() {
        previewJob?.cancel()
        previewJob = null
        playerEngine.stop()
        _uiState.value = _uiState.value.copy(previewingVoiceId = null)
        narrationCoordinator.endPreview()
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
                    narrationCoordinator.beginPreview()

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
                    // Expected
                } catch (e: Exception) {
                    Log.e("PhononTTS", "Failed to play voice preview", e)
                    _uiState.value = _uiState.value.copy(errorMessage = "Voice preview failed: ${e.message}")
                } finally {
                    if (_uiState.value.previewingVoiceId == voice.id) {
                        _uiState.value = _uiState.value.copy(previewingVoiceId = null)
                    }
                    narrationCoordinator.endPreview()
                }
            }
        }
    }

    // --- In-App Web Mode: Read Aloud from Current Webpage + Multi-Page Continuation ---

    fun onWebPageNavigated(newUrl: String) {
        webSessionGuard.onNavigate(newUrl)
    }

    /** Called synchronously BEFORE WebView evaluateJavascript so rapid taps cannot duplicate requests. */
    fun markWebReadAloudAccepted(targetUrl: String) {
        val docId = _uiState.value.document?.id ?: return
        val normUrl = com.kokoro.reader.web.WebUrlSafety.stripTrackingParameters(targetUrl)
        val reqKey = "${docId}|$normUrl|${webSessionGuard.beginExtraction(targetUrl).generationId}"
        if (activeWebRequestKey == reqKey && _uiState.value.isWebReadAloudBusy) return
        activeWebRequestKey = reqKey
        webAutoPlayPermitted = true
        _uiState.value = _uiState.value.copy(
            isWebReadAloudBusy = true,
            webPrepStage = "Reading webpage…",
            webReadAloudPrompt = WebReadAloudPrompt.Loading(targetUrl, "Reading webpage…")
        )
    }

    fun dismissWebReadAloudPrompt() {
        activeWebRequestKey = null
        _uiState.value = _uiState.value.copy(
            isWebReadAloudBusy = false,
            webPrepStage = null,
            webReadAloudPrompt = WebReadAloudPrompt.None
        )
    }

    fun readAloudFromWebPage(
        currentUrl: String,
        renderedHtmlSnapshot: String?,
        relNextHint: String? = null,
        relPrevHint: String? = null,
        onOpenNewDocument: (String) -> Unit
    ) {
        val currentDoc = _uiState.value.document ?: return
        val normUrl = com.kokoro.reader.web.WebUrlSafety.stripTrackingParameters(currentUrl)
        val request = webSessionGuard.beginExtraction(currentUrl)
        val reqKey = "${currentDoc.id}|$normUrl|${request.generationId}"

        // Reuse/ignore duplicate in-flight request for the exact same page identity instead of restarting
        if (webExtractJob?.isActive == true && activeWebRequestKey == reqKey) {
            return
        }
        activeWebRequestKey = reqKey
        webExtractJob?.cancel()
        _uiState.value = _uiState.value.copy(
            isWebReadAloudBusy = true,
            webPrepStage = "Extracting text…",
            webReadAloudPrompt = WebReadAloudPrompt.Loading(currentUrl, "Extracting text…")
        )

        webExtractJob = viewModelScope.launch {
            try {
                val extracted: ExtractedWebArticle? = withContext(Dispatchers.IO) {
                    val fromDom = renderedHtmlSnapshot?.takeIf { it.length >= 200 }?.let { html ->
                        runCatching { WebArticleExtractor.extract(html, currentUrl, currentDoc.id) }.getOrNull()
                    }
                    if (fromDom != null && fromDom.quality == ExtractionQuality.GOOD) {
                        fromDom
                    } else {
                        when (val res = documentRepository.importWebUrl(currentUrl)) {
                            is WebImportResult.Success -> res.article
                            is WebImportResult.LowQuality -> fromDom ?: res.article
                            else -> fromDom
                        }
                    }
                }

                if (!webSessionGuard.isStillCurrent(request) || activeWebRequestKey != reqKey) {
                    return@launch
                }

                if (extracted == null || extracted.blocks.isEmpty() || extracted.plainText.isBlank()) {
                    _uiState.value = _uiState.value.copy(
                        isWebReadAloudBusy = false,
                        webPrepStage = null,
                        webReadAloudPrompt = WebReadAloudPrompt.Error("Could not extract a readable article from this page. Your current narration is unchanged.")
                    )
                    return@launch
                }

                _uiState.value = _uiState.value.copy(
                    webPrepStage = "Preparing article…",
                    webReadAloudPrompt = WebReadAloudPrompt.Loading(currentUrl, "Preparing article…")
                )

                val existingSections = withContext(Dispatchers.IO) {
                    documentRepository.loadWebSections(currentDoc.id, currentDoc.sourceUrl, currentDoc.title)
                }
                val decision = WebReadingSessionManager.classifyRelation(
                    existingSections = existingSections,
                    candidate = extracted,
                    hasRelNextOrPrev = !relNextHint.isNullOrBlank() || !relPrevHint.isNullOrBlank()
                )

                when (decision) {
                    is ContinuationDecision.Duplicate -> {
                        val targetSeg = _uiState.value.segments.firstOrNull { seg ->
                            seg.blockId?.startsWith(decision.existingSection.sectionId) == true
                        }?.index
                        _uiState.value = _uiState.value.copy(
                            isWebReadAloudBusy = false,
                            webPrepStage = null,
                            webReadAloudPrompt = WebReadAloudPrompt.None
                        )
                        if (targetSeg != null) {
                            _uiState.value = _uiState.value.copy(activeSegmentIndex = targetSeg, activeWordIndex = 0, isAutoScrollSuspended = false)
                            if (webAutoPlayPermitted) {
                                narrationCoordinator.play(targetSeg, 0)
                            }
                        } else {
                            _uiState.value = _uiState.value.copy(
                                webReadAloudPrompt = WebReadAloudPrompt.Error("This page is already saved, but its section position could not be resolved.")
                            )
                        }
                    }
                    is ContinuationDecision.Continuation -> {
                        continueCurrentWebDocument(currentDoc, extracted, onOpenNewDocument)
                    }
                    is ContinuationDecision.Ambiguous,
                    is ContinuationDecision.Unrelated -> {
                        _uiState.value = _uiState.value.copy(
                            isWebReadAloudBusy = false,
                            webPrepStage = null,
                            webReadAloudPrompt = WebReadAloudPrompt.AmbiguousContinuation(extracted)
                        )
                    }
                }
            } finally {
                if (activeWebRequestKey == reqKey && _uiState.value.webReadAloudPrompt !is WebReadAloudPrompt.Loading) {
                    activeWebRequestKey = null
                }
            }
        }
    }

    fun confirmContinueCurrentArticle(article: ExtractedWebArticle, onDone: () -> Unit = {}) {
        val doc = _uiState.value.document ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isWebReadAloudBusy = true,
                webPrepStage = "Preparing article…",
                webReadAloudPrompt = WebReadAloudPrompt.Loading(article.sourceUrl, "Preparing article…")
            )
            continueCurrentWebDocument(doc, article) {}
            onDone()
        }
    }

    fun confirmSaveAsNewWebDocument(article: ExtractedWebArticle, onOpenNewDocument: (String) -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isWebReadAloudBusy = true,
                webPrepStage = "Preparing article…",
                webReadAloudPrompt = WebReadAloudPrompt.Loading(article.sourceUrl, "Preparing article…")
            )
            val saved = documentRepository.saveExtractedWebArticle(article)
            activeWebRequestKey = null
            _uiState.value = _uiState.value.copy(
                isWebReadAloudBusy = false,
                webPrepStage = null,
                webReadAloudPrompt = WebReadAloudPrompt.None
            )
            onOpenNewDocument(saved.id)
        }
    }

    private suspend fun continueCurrentWebDocument(
        doc: DocumentItem,
        article: ExtractedWebArticle,
        onOpenNewDocument: (String) -> Unit
    ) {
        val appended = documentRepository.appendWebContinuation(doc, article)
        val newBlocks = appended.allBlocks
        val newSegments = appended.allSegments
        val startSeg = appended.newSectionStartSegmentIndex
        val chapters = ChapterExtractor.extractChapters(newBlocks, newSegments)
        val shouldPlay = webAutoPlayPermitted
        val newRev = webContentRevision.incrementAndGet()

        activeWebRequestKey = null
        _uiState.value = _uiState.value.copy(
            document = appended.updatedDocument,
            blocks = newBlocks,
            segments = newSegments,
            chapters = chapters,
            activeSegmentIndex = startSeg,
            activeWordIndex = 0,
            isAutoScrollSuspended = false,
            isWebReadAloudBusy = false,
            webPrepStage = null,
            webReadAloudPrompt = WebReadAloudPrompt.None
        )

        // Atomic coordinator command: cannot interleave prepare & play or autoplay after user Pause!
        narrationCoordinator.prepareAndPlay(
            documentId = doc.id,
            title = doc.title,
            documentSegments = newSegments,
            startIndex = startSeg,
            voice = _uiState.value.currentVoice,
            speed = _uiState.value.currentSpeed,
            coverImagePath = doc.coverImagePath,
            contentRevision = newRev,
            onlyIfDesiredPlaying = !shouldPlay
        )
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
        loadDocJob?.cancel()
        bookmarkJob?.cancel()
        prepObserveJob?.cancel()
        webExtractJob?.cancel()
        super.onCleared()
    }
}
