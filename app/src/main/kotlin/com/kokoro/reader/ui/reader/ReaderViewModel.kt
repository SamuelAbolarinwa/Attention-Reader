package com.kokoro.reader.ui.reader

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kokoro.reader.BuildConfig
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.audio.AudioPlaybackState
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.audio.BackgroundSoundMode
import com.kokoro.reader.audio.NarrationCoordinator
import com.kokoro.reader.audio.PreparationWorker
import com.kokoro.reader.audio.SleepTimerState
import com.kokoro.reader.data.cache.DocumentIndexManifest
import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.Bookmark
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import java.io.File
import com.kokoro.reader.data.preferences.ReaderPreferences
import com.kokoro.reader.data.preferences.ReaderSettings
import com.kokoro.reader.data.repository.DocumentRepository
import com.kokoro.reader.document.ChapterEntry
import com.kokoro.reader.document.ChapterExtractor
import com.kokoro.reader.document.DocumentSearchEngine
import com.kokoro.reader.document.SearchMatch
import com.kokoro.reader.tts.TimingExtractor
import com.kokoro.reader.ui.components.PreviewPhase
import com.kokoro.reader.util.SingleFlightExecutor
import kotlinx.coroutines.flow.first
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
    val previewPhase: PreviewPhase = PreviewPhase.IDLE,
    val errorMessage: String? = null,
    val userMessage: String? = null,
    val chapters: List<ChapterEntry> = emptyList(),
    val pageCount: Int = 0,
    val totalSegments: Int = 0,
    val totalWords: Int = 0,
    val windowStartIndex: Int = 0,
    val isFullDocumentLoaded: Boolean = false,
    val isPagedMode: Boolean = false,
    val initialOriginalPageIndex: Int = 0,
    val blockTypesById: Map<String, BlockType> = emptyMap(),
    val headingLevelsById: Map<String, Int> = emptyMap(),
    val imageBlocksAfterBlockId: Map<String, List<DocumentBlock>> = emptyMap(),
    val searchQuery: String = "",
    val searchMatches: List<SearchMatch> = emptyList(),
    val activeMatchIdx: Int = -1,
    val prepStatus: String? = null,
    val prepProgress: Int = 0,
    val webReadAloudPrompt: WebReadAloudPrompt = WebReadAloudPrompt.None,
    val isWebReadAloudBusy: Boolean = false,
    val webPrepStage: String? = null
) {
    fun segmentByGlobalIndex(globalIndex: Int): TextSegment? {
        if (segments.isEmpty()) return null
        val local = globalIndex - windowStartIndex
        if (local in segments.indices && segments[local].index == globalIndex) {
            return segments[local]
        }
        return segments.firstOrNull { it.index == globalIndex }
    }
}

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
    private var fullLoadJob: Job? = null
    private var windowExtendJob: Job? = null
    private var bookmarkJob: Job? = null
    private var prepObserveJob: Job? = null
    private var webExtractJob: Job? = null
    private val webSessionGuard = WebSessionGuard()
    private val webContentRevision = AtomicLong(1L)
    @Volatile private var activeWebRequestKey: String? = null
    @Volatile private var webAutoPlayPermitted: Boolean = true

    @Volatile private var loadedDocumentId: String? = null
    @Volatile private var pendingPlayForDocumentId: String? = null
    @Volatile private var pinnedDocumentId: String? = null
    @Volatile private var cachedManifest: DocumentIndexManifest? = null
    @Volatile private var pagedCoordinatorSegments: List<TextSegment>? = null

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    val settings: StateFlow<ReaderSettings> = preferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    val playbackState: StateFlow<AudioPlaybackState> = narrationCoordinator.playbackState
    val sleepTimerState: StateFlow<SleepTimerState> = narrationCoordinator.sleepTimer.state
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
                    val maxIdx = maxOf(0, (state.totalSegments.takeIf { it > 0 } ?: state.segments.size) - 1)
                    val nextIdx = seg.index.coerceIn(0, maxIdx)
                    _uiState.value = state.copy(
                        activeSegmentIndex = nextIdx,
                        activeWordIndex = 0
                    )
                    if (state.isPagedMode) {
                        val winEnd = state.windowStartIndex + state.segments.size - 1
                        if (nextIdx < state.windowStartIndex || nextIdx > winEnd - 6) {
                            ensureUiWindowContains(nextIdx)
                        }
                    }
                }
            }
        }

        // Hardware-clock word-level highlight sync strictly scoped to the active document
        viewModelScope.launch {
            currentPositionMs.collect { posMs ->
                val state = _uiState.value
                val myDocId = state.document?.id ?: return@collect
                if (narrationCoordinator.activeDocumentId.value != myDocId) return@collect
                val segment = state.segmentByGlobalIndex(state.activeSegmentIndex)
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
        val tOpen = SystemClock.elapsedRealtime()
        val myGen = loadGenId.incrementAndGet()
        loadDocJob?.cancel()
        fullLoadJob?.cancel()
        windowExtendJob?.cancel()
        bookmarkJob?.cancel()
        prepObserveJob?.cancel()
        loadedDocumentId = null
        cachedManifest = null
        pagedCoordinatorSegments = null
        pinnedDocumentId?.takeIf { it != documentId }?.let { documentRepository.unpinDocument(it) }
        pinnedDocumentId = documentId
        documentRepository.pinActiveDocument(documentId)
        _uiState.value = _uiState.value.copy(isLoadingDocument = true, errorMessage = null)

        loadDocJob = viewModelScope.launch {
            val doc = documentRepository.getDocumentById(documentId)
            if (loadGenId.get() != myGen) return@launch
            if (doc == null) {
                _uiState.value = _uiState.value.copy(isLoadingDocument = false, errorMessage = "Document not found")
                return@launch
            }

            val prefsSnapshot = preferences.settingsFlow.first()
            val isAlreadyActive = narrationCoordinator.isDocumentActive(documentId)
            val resolvedVoiceId = ReaderPreferences.resolveInitialVoiceId(
                documentId = documentId,
                docLastVoiceId = doc.lastVoiceId,
                globalDefaultVoiceId = prefsSnapshot.defaultVoiceId,
                explicitDocIds = prefsSnapshot.explicitVoiceDocumentIds
            )
            val voice = if (isAlreadyActive) narrationCoordinator.currentVoice else KokoroVoice.findById(resolvedVoiceId)
            val speed = if (isAlreadyActive) narrationCoordinator.currentSpeed else doc.lastPlaybackSpeed
            val anchorGuess = (if (isAlreadyActive) narrationCoordinator.activeSegmentIndex else doc.currentSegmentIndex).coerceAtLeast(0)

            // Stage 0 fast path: Original PDF renders saved page immediately without waiting for Clean text reconstruction
            val wantOriginalPdf = settings.value.readerViewMode == "ORIGINAL" &&
                doc.type == DocumentType.PDF &&
                doc.filePath.isNotBlank() &&
                File(doc.filePath).exists()
            if (wantOriginalPdf) {
                val quickManifest = documentRepository.readCachedManifest(doc)
                if (loadGenId.get() != myGen) return@launch
                cachedManifest = quickManifest
                val quickPage = quickManifest?.resolvePageForSegment(anchorGuess) ?: 0
                val quickTotalSegs = quickManifest?.totalSegments ?: doc.totalSegments
                val clampedAnchor = anchorGuess.coerceIn(0, maxOf(0, quickTotalSegs - 1))
                _uiState.value = _uiState.value.copy(
                    document = doc,
                    isLoadingDocument = false,
                    blocks = emptyList(),
                    segments = emptyList(),
                    chapters = quickManifest?.chapters ?: emptyList(),
                    pageCount = quickManifest?.pageCount ?: 0,
                    totalSegments = quickTotalSegs,
                    totalWords = quickManifest?.totalWords ?: doc.wordCount,
                    windowStartIndex = 0,
                    isFullDocumentLoaded = false,
                    initialOriginalPageIndex = quickPage,
                    blockTypesById = quickManifest?.blockTypesById ?: emptyMap(),
                    headingLevelsById = quickManifest?.headingLevelsById ?: emptyMap(),
                    imageBlocksAfterBlockId = emptyMap(),
                    activeSegmentIndex = clampedAnchor,
                    currentVoice = voice,
                    currentSpeed = speed
                )
                if (BuildConfig.DEBUG) {
                    Log.d("OpenDiag", "orig_pdf_ready id=${doc.id} page=$quickPage ms=${SystemClock.elapsedRealtime() - tOpen}")
                }
            }

            // Stage 1: Priority window load from binary chunk cache (or single rebuild on miss/version bump)
            val window = documentRepository.openDocumentPriorityWindow(doc, anchorGuess)
            if (loadGenId.get() != myGen) return@launch

            val manifest = window.manifest
            cachedManifest = manifest
            val initialIndex = anchorGuess.coerceIn(0, maxOf(0, manifest.totalSegments - 1))
            val initialPage = manifest.resolvePageForSegment(initialIndex)
            val usePagedMode = window.isWindowOnly && manifest.totalSegments > DocumentRepository.FULL_LOAD_SEGMENT_THRESHOLD
            val pagedList = if (usePagedMode) documentRepository.createPagedSegmentList(manifest) else null
            pagedCoordinatorSegments = pagedList

            loadedDocumentId = documentId
            _uiState.value = _uiState.value.copy(
                document = doc,
                isLoadingDocument = false,
                blocks = emptyList(),
                segments = window.segments,
                chapters = manifest.chapters,
                pageCount = manifest.pageCount,
                totalSegments = manifest.totalSegments,
                totalWords = manifest.totalWords,
                windowStartIndex = window.windowStartIndex,
                isFullDocumentLoaded = !window.isWindowOnly || usePagedMode,
                isPagedMode = usePagedMode,
                initialOriginalPageIndex = initialPage,
                blockTypesById = manifest.blockTypesById,
                headingLevelsById = manifest.headingLevelsById,
                imageBlocksAfterBlockId = window.imageBlocksAfterBlockId,
                activeSegmentIndex = initialIndex,
                currentVoice = voice,
                currentSpeed = speed
            )
            if (BuildConfig.DEBUG) {
                Log.d(
                    "OpenDiag",
                    "ui_first_ready id=${doc.id} win=${window.segments.size}/${manifest.totalSegments} " +
                        "full=${!window.isWindowOnly} paged=$usePagedMode ms=${SystemClock.elapsedRealtime() - tOpen}"
                )
            }

            if (usePagedMode && pagedList != null) {
                // Huge book mode: bind immutable chunk-backed list directly (O(1) RAM, zero 8s full_bin load, zero OOM!)
                narrationCoordinator.prepareDocument(
                    documentId = documentId,
                    title = doc.title,
                    documentSegments = pagedList,
                    startIndex = initialIndex,
                    voice = voice,
                    speed = speed,
                    coverImagePath = doc.coverImagePath,
                    preserveIfActive = true
                )
                if (pendingPlayForDocumentId == documentId) {
                    pendingPlayForDocumentId = null
                    narrationCoordinator.play(initialIndex, 0)
                }
            } else if (!window.isWindowOnly) {
                // Full document already available: safe to bind NarrationCoordinator immediately
                narrationCoordinator.prepareDocument(
                    documentId = documentId,
                    title = doc.title,
                    documentSegments = window.segments,
                    startIndex = initialIndex,
                    voice = voice,
                    speed = speed,
                    coverImagePath = doc.coverImagePath,
                    preserveIfActive = true
                )
                if (pendingPlayForDocumentId == documentId) {
                    pendingPlayForDocumentId = null
                    narrationCoordinator.play(initialIndex, 0)
                }
            } else {
                // Stage 2: Load remaining binary chunks in background for small/medium docs (<= 4000 segments)
                fullLoadJob = viewModelScope.launch {
                    if (narrationCoordinator.isActivelyPlayingOrBuffering() &&
                        narrationCoordinator.activeDocumentId.value != documentId
                    ) {
                        delay(150)
                    }
                    val full = documentRepository.loadFullProcessedDocument(doc, manifest)
                    if (loadGenId.get() != myGen) return@launch

                    val currentState = _uiState.value
                    _uiState.value = currentState.copy(
                        segments = full.segments,
                        windowStartIndex = 0,
                        isFullDocumentLoaded = true,
                        isPagedMode = false,
                        totalSegments = full.manifest.totalSegments,
                        totalWords = full.manifest.totalWords,
                        pageCount = full.manifest.pageCount,
                        chapters = full.manifest.chapters,
                        blockTypesById = full.manifest.blockTypesById,
                        headingLevelsById = full.manifest.headingLevelsById,
                        imageBlocksAfterBlockId = full.imageBlocksAfterBlockId
                    )
                    if (BuildConfig.DEBUG) {
                        Log.d(
                            "OpenDiag",
                            "ui_full_ready id=${doc.id} segs=${full.segments.size} ms=${SystemClock.elapsedRealtime() - tOpen}"
                        )
                    }

                    val bindStart = _uiState.value.activeSegmentIndex.coerceIn(0, maxOf(0, full.segments.size - 1))
                    narrationCoordinator.prepareDocument(
                        documentId = documentId,
                        title = doc.title,
                        documentSegments = full.segments,
                        startIndex = bindStart,
                        voice = voice,
                        speed = speed,
                        coverImagePath = doc.coverImagePath,
                        preserveIfActive = true
                    )
                    if (pendingPlayForDocumentId == documentId) {
                        pendingPlayForDocumentId = null
                        narrationCoordinator.play(bindStart, 0)
                    }
                }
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
        val state = _uiState.value
        val doc = state.document
        if (doc == null || loadedDocumentId != doc.id || !state.isFullDocumentLoaded) {
            if (playIfUnbound && doc != null) {
                pendingPlayForDocumentId = doc.id
            }
            return false
        }
        if (narrationCoordinator.activeDocumentId.value != doc.id) {
            val coordSegs = pagedCoordinatorSegments ?: state.segments
            narrationCoordinator.prepareDocument(
                documentId = doc.id,
                title = doc.title,
                documentSegments = coordSegs,
                startIndex = state.activeSegmentIndex,
                voice = state.currentVoice,
                speed = state.currentSpeed,
                coverImagePath = doc.coverImagePath,
                preserveIfActive = false
            )
        }
        return true
    }

    /** Centers the bounded UI window around [targetGlobalIdx] for paged huge books. */
    fun ensureUiWindowContains(targetGlobalIdx: Int) {
        val state = _uiState.value
        val manifest = cachedManifest ?: return
        if (!state.isPagedMode || manifest.totalSegments == 0) return
        val clamped = targetGlobalIdx.coerceIn(0, manifest.totalSegments - 1)
        val winEnd = state.windowStartIndex + state.segments.size - 1
        if (clamped in state.windowStartIndex..winEnd) return

        val myGen = loadGenId.get()
        windowExtendJob?.cancel()
        windowExtendJob = viewModelScope.launch {
            val start = (clamped - 25).coerceAtLeast(0)
            val end = (clamped + 95).coerceAtMost(manifest.totalSegments - 1)
            val segs = documentRepository.loadSegmentRange(manifest, start, end) ?: return@launch
            if (loadGenId.get() != myGen || segs.isEmpty()) return@launch
            _uiState.value = _uiState.value.copy(
                segments = segs,
                windowStartIndex = segs.first().index
            )
        }
    }

    /** Sliding window pagination while scrolling through a huge book (caps live Compose items at ~260). */
    fun maybeExtendUiWindow(firstVisibleListIdx: Int, lastVisibleListIdx: Int) {
        val state = _uiState.value
        val manifest = cachedManifest ?: return
        if (!state.isPagedMode || state.segments.isEmpty() || windowExtendJob?.isActive == true) return
        val curStart = state.segments.first().index
        val curEnd = state.segments.last().index
        val myGen = loadGenId.get()
        val maxWindow = 260
        val step = 64

        when {
            lastVisibleListIdx >= state.segments.size - 12 && curEnd < manifest.totalSegments - 1 -> {
                val addStart = curEnd + 1
                val addEnd = (addStart + step - 1).coerceAtMost(manifest.totalSegments - 1)
                windowExtendJob = viewModelScope.launch {
                    val more = documentRepository.loadSegmentRange(manifest, addStart, addEnd) ?: return@launch
                    if (loadGenId.get() != myGen || more.isEmpty()) return@launch
                    val cur = _uiState.value
                    val combined = cur.segments + more
                    val trimmed = if (combined.size > maxWindow) combined.subList(combined.size - maxWindow, combined.size).toList() else combined
                    _uiState.value = cur.copy(
                        segments = trimmed,
                        windowStartIndex = trimmed.first().index
                    )
                }
            }
            firstVisibleListIdx <= 10 && curStart > 0 -> {
                val addEnd = curStart - 1
                val addStart = (addEnd - step + 1).coerceAtLeast(0)
                windowExtendJob = viewModelScope.launch {
                    val more = documentRepository.loadSegmentRange(manifest, addStart, addEnd) ?: return@launch
                    if (loadGenId.get() != myGen || more.isEmpty()) return@launch
                    val cur = _uiState.value
                    val combined = more + cur.segments
                    val trimmed = if (combined.size > maxWindow) combined.subList(0, maxWindow).toList() else combined
                    _uiState.value = cur.copy(
                        segments = trimmed,
                        windowStartIndex = trimmed.first().index
                    )
                }
            }
        }
    }

    private fun runWhenFullDocumentLoaded(action: () -> Unit) {
        val state = _uiState.value
        if (state.isFullDocumentLoaded) {
            action()
            return
        }
        val doc = state.document ?: return
        val myGen = loadGenId.get()
        viewModelScope.launch {
            val full = documentRepository.loadFullProcessedDocument(doc, cachedManifest)
            if (loadGenId.get() != myGen) return@launch
            _uiState.value = _uiState.value.copy(
                segments = full.segments,
                windowStartIndex = 0,
                isFullDocumentLoaded = true,
                totalSegments = full.manifest.totalSegments,
                totalWords = full.manifest.totalWords,
                pageCount = full.manifest.pageCount,
                chapters = full.manifest.chapters,
                blockTypesById = full.manifest.blockTypesById,
                headingLevelsById = full.manifest.headingLevelsById,
                imageBlocksAfterBlockId = full.imageBlocksAfterBlockId
            )
            action()
        }
    }

    fun togglePlayPause() {
        val state = _uiState.value
        val doc = state.document
        if (doc == null || loadedDocumentId != doc.id || !state.isFullDocumentLoaded) {
            if (doc != null && (state.isLoadingDocument || !state.isFullDocumentLoaded)) {
                pendingPlayForDocumentId = doc.id
            }
            return
        }
        // If user pauses during webpage preparation, suppress autoplay once extraction completes
        if (state.isWebReadAloudBusy && webAutoPlayPermitted) {
            webAutoPlayPermitted = false
        }
        ensureDocumentBoundToCoordinator()
        narrationCoordinator.togglePlayPause()
    }

    fun seekToSegment(index: Int) {
        val state = _uiState.value
        val maxSeg = (state.totalSegments.takeIf { it > 0 } ?: state.segments.size) - 1
        val safeIdx = if (maxSeg >= 0) index.coerceIn(0, maxSeg) else return
        _uiState.value = state.copy(
            activeSegmentIndex = safeIdx,
            activeWordIndex = 0,
            isAutoScrollSuspended = false
        )
        if (!state.isFullDocumentLoaded) {
            runWhenFullDocumentLoaded {
                ensureDocumentBoundToCoordinator()
                narrationCoordinator.seekToSegment(safeIdx)
            }
            return
        }
        if (state.isPagedMode) {
            ensureUiWindowContains(safeIdx)
        }
        if (!ensureDocumentBoundToCoordinator()) return
        narrationCoordinator.seekToSegment(safeIdx)
    }

    fun seekToFraction(fraction: Float) {
        val total = _uiState.value.totalSegments.takeIf { it > 0 } ?: _uiState.value.segments.size
        if (total <= 0) return
        val target = (fraction.coerceIn(0f, 1f) * (total - 1)).toInt().coerceIn(0, total - 1)
        seekToSegment(target)
    }

    fun seekRelativeMs(offsetMs: Long) {
        if (!ensureDocumentBoundToCoordinator()) return
        _uiState.value = _uiState.value.copy(isAutoScrollSuspended = false)
        narrationCoordinator.seekRelativeMs(offsetMs)
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        _uiState.value = _uiState.value.copy(
            activeSegmentIndex = segmentIndex,
            activeWordIndex = wordIndex.coerceAtLeast(0),
            isAutoScrollSuspended = false
        )
        if (!ensureDocumentBoundToCoordinator(playIfUnbound = true)) return
        narrationCoordinator.playFromWord(segmentIndex, wordIndex)
    }

    fun forceStartNow() = narrationCoordinator.forceStartNow()
    fun cancelPrefill() = narrationCoordinator.cancelPrefill()

    // --- Sleep timer (owned by NarrationCoordinator so it survives UI/rotation/background) ---

    fun currentChapterEndSegment(): Pair<Int, String>? {
        val state = _uiState.value
        val chapters = state.chapters
        if (chapters.isEmpty()) return null
        val curSeg = state.activeSegmentIndex
        val currentIdx = chapters.indexOfLast { it.segmentIndex <= curSeg }.takeIf { it >= 0 } ?: 0
        val currentChapter = chapters[currentIdx]
        val nextChapter = chapters.getOrNull(currentIdx + 1)
        val total = state.totalSegments.takeIf { it > 0 } ?: state.segments.size
        val endSeg = if (nextChapter != null) (nextChapter.segmentIndex - 1).coerceAtLeast(curSeg) else (total - 1).coerceAtLeast(0)
        return endSeg to currentChapter.title
    }

    fun startSleepTimerMinutes(minutes: Int) {
        narrationCoordinator.sleepTimer.startDurationMinutes(minutes)
    }

    fun startSleepTimerEndOfChapter() {
        val target = currentChapterEndSegment() ?: return
        narrationCoordinator.sleepTimer.startEndOfChapter(target.first, target.second)
    }

    fun startSleepTimerEndOfDocument() {
        narrationCoordinator.sleepTimer.startEndOfDocument()
    }

    fun extendSleepTimer5Minutes() {
        narrationCoordinator.sleepTimer.extendByMinutes(5)
    }

    fun cancelSleepTimer() {
        narrationCoordinator.sleepTimer.cancel()
    }

    fun setSleepFadeOut(enabled: Boolean) {
        narrationCoordinator.sleepTimer.fadeOutEnabled = enabled
        viewModelScope.launch { preferences.updateSleepFadeOut(enabled) }
    }

    fun setSleepAllowScreenSleep(enabled: Boolean) {
        narrationCoordinator.sleepTimer.allowScreenSleepOnExpire = enabled
        viewModelScope.launch { preferences.updateSleepAllowScreenSleep(enabled) }
    }

    fun clearScreenSleepOverride() {
        narrationCoordinator.sleepTimer.clearScreenSleepOverride()
    }

    // --- Background sounds & independent volumes ---

    val backgroundAudioError: StateFlow<String?> = app.backgroundAudioManager.errorMessage

    fun setBackgroundSoundMode(mode: BackgroundSoundMode, localUri: String? = null) {
        narrationCoordinator.setBackgroundSound(mode, localUri)
        viewModelScope.launch { preferences.updateBackgroundSound(mode.id, localUri) }
    }

    fun setNarrationVolume(volume: Float) {
        narrationCoordinator.setNarrationVolume(volume)
        viewModelScope.launch { preferences.updateNarrationVolume(volume) }
    }

    fun setBackgroundVolume(volume: Float) {
        narrationCoordinator.setBackgroundVolume(volume)
        viewModelScope.launch { preferences.updateBackgroundVolume(volume) }
    }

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

    fun retryLoadDocument() {
        val docId = _uiState.value.document?.id ?: pinnedDocumentId ?: return
        loadDocument(docId)
    }

    fun consumeUserMessage() {
        _uiState.value = _uiState.value.copy(userMessage = null)
    }

    fun setVoice(voice: KokoroVoice) {
        val pitch = settings.value.pitchForVoice(voice.id)
        val docId = _uiState.value.document?.id
        _uiState.value = _uiState.value.copy(currentVoice = voice)
        narrationCoordinator.setVoice(voice, pitch)
        viewModelScope.launch {
            if (docId != null) {
                documentRepository.updateDocumentVoice(docId, voice.id)
                preferences.markDocumentVoiceExplicit(docId)
            }
            preferences.recordRecentVoice(voice.id)
        }
    }

    fun setDefaultVoice(voice: KokoroVoice) {
        viewModelScope.launch {
            preferences.updateDefaultVoice(voice.id)
            _uiState.value = _uiState.value.copy(userMessage = "Default voice updated.")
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
        val wasActive = _uiState.value.previewingVoiceId != null || _uiState.value.previewPhase != PreviewPhase.IDLE
        previewJob?.cancel()
        previewJob = null
        if (wasActive) {
            playerEngine.stop()
            _uiState.value = _uiState.value.copy(previewingVoiceId = null, previewPhase = PreviewPhase.IDLE)
            narrationCoordinator.endPreview()
        }
    }

    fun previewVoice(voice: KokoroVoice) {
        if (_uiState.value.previewingVoiceId == voice.id && _uiState.value.previewPhase != PreviewPhase.IDLE) {
            stopVoicePreview()
            return
        }
        previewJob?.cancel()
        playerEngine.stop()

        previewJob = viewModelScope.launch(Dispatchers.Default) {
            singleFlight.executeGuarded("preview_voice_${voice.id}") {
                try {
                    _uiState.value = _uiState.value.copy(
                        previewingVoiceId = voice.id,
                        previewPhase = PreviewPhase.LOADING
                    )
                    narrationCoordinator.beginPreview()

                    val voicePitch = settings.value.pitchForVoice(voice.id)
                    playerEngine.setPitchSemitones(voicePitch)

                    val cachedPcm = app.cacheManager.getCachedVoicePreview(voice.id)
                    if (cachedPcm != null) {
                        _uiState.value = _uiState.value.copy(previewPhase = PreviewPhase.PLAYING)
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
                    _uiState.value = _uiState.value.copy(previewPhase = PreviewPhase.PLAYING)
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
                        _uiState.value = _uiState.value.copy(
                            previewingVoiceId = null,
                            previewPhase = PreviewPhase.IDLE
                        )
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
        val processed = appended.processedDocument
        val manifest = processed.manifest
        cachedManifest = manifest
        val newSegments = appended.allSegments
        val startSeg = appended.newSectionStartSegmentIndex
        val shouldPlay = webAutoPlayPermitted
        val newRev = webContentRevision.incrementAndGet()

        activeWebRequestKey = null
        _uiState.value = _uiState.value.copy(
            document = appended.updatedDocument,
            blocks = emptyList(),
            segments = newSegments,
            chapters = manifest.chapters,
            pageCount = manifest.pageCount,
            totalSegments = manifest.totalSegments,
            totalWords = manifest.totalWords,
            windowStartIndex = 0,
            isFullDocumentLoaded = true,
            blockTypesById = manifest.blockTypesById,
            headingLevelsById = manifest.headingLevelsById,
            imageBlocksAfterBlockId = processed.imageBlocksAfterBlockId,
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
        val state = _uiState.value
        val doc = state.document ?: return
        val currentSeg = state.segmentByGlobalIndex(state.activeSegmentIndex)
            ?: pagedCoordinatorSegments?.getOrNull(state.activeSegmentIndex)
            ?: return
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
        val state = _uiState.value
        if (!state.isFullDocumentLoaded) {
            runWhenFullDocumentLoaded {
                updateSearchQuery(query)
            }
            return
        }
        val segs = state.segments
        val manifest = cachedManifest
        searchJob = viewModelScope.launch(Dispatchers.Default) {
            delay(180)
            val matches = if (state.isPagedMode && manifest != null) {
                documentRepository.searchIndexedDocument(manifest, query)
            } else {
                DocumentSearchEngine.search(segs, query)
            }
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
        val segIdx = if (!_uiState.value.isPagedMode && _uiState.value.isFullDocumentLoaded) {
            ChapterExtractor.firstSegmentForPage(_uiState.value.segments, pageIdx)
        } else {
            cachedManifest?.pageStartSegments?.firstOrNull { it.first == pageIdx }?.second
        } ?: return false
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
        fullLoadJob?.cancel()
        windowExtendJob?.cancel()
        bookmarkJob?.cancel()
        prepObserveJob?.cancel()
        webExtractJob?.cancel()
        pinnedDocumentId?.let { documentRepository.unpinDocument(it) }
        pinnedDocumentId = null
        pagedCoordinatorSegments = null
        super.onCleared()
    }
}
