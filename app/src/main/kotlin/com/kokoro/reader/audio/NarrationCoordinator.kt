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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private sealed class PlaybackCommand {
    data class PrepareDocument(
        val documentId: String,
        val title: String,
        val documentSegments: List<TextSegment>,
        val startIndex: Int,
        val voice: KokoroVoice,
        val speed: Float,
        val coverImagePath: String?,
        val preserveIfActive: Boolean
    ) : PlaybackCommand()

    data class Play(val startIndex: Int?, val wordIndex: Int) : PlaybackCommand()
    data object Pause : PlaybackCommand()
    data object Resume : PlaybackCommand()
    data object TogglePlayPause : PlaybackCommand()
    data object Stop : PlaybackCommand()
    data class SeekToSegment(val index: Int) : PlaybackCommand()
    data class SeekRelativeMs(val deltaMs: Long) : PlaybackCommand()
    data class SetSpeed(val speed: Float) : PlaybackCommand()
    data class SetPitch(val semitones: Float) : PlaybackCommand()
    data class SetVoice(val voice: KokoroVoice, val pitchSemitones: Float) : PlaybackCommand()
    data object StartPreview : PlaybackCommand()
    data object StopPreview : PlaybackCommand()
    data object ForceStartNow : PlaybackCommand()
}

/**
 * Authoritative central narration engine with:
 * - Single-owner serialized command actor (deterministic ordering; latest user intent wins)
 * - Encapsulated [PlaybackSession] ownership (stale workers can never mutate a new session)
 * - Session-scoped [AudioOutputPort] ownership (stale workers can never stop/write a new AudioTrack)
 * - WakeLock session ownership
 * - Per-document [ResumeAnchor] persistence using immutable document snapshots
 * - Controlled single-retry AudioTrack recovery without reloading Phonon
 */
class NarrationCoordinator internal constructor(
    private val context: Context?,
    private val ttsEngine: KokoroEngine,
    private val audioOutput: AudioOutputPort,
    private val onPersistProgress: (documentId: String, segmentIndex: Int, wordIndex: Int, totalSegments: Int) -> Unit,
    private val ensureEngineInitialized: suspend () -> Boolean,
    private val skipCitationsProvider: suspend () -> Boolean,
    private val onClearCacheKey: () -> Unit = {},
    private val workerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cpuDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val enableAndroidHooks: Boolean = true,
    private val onStartMediaService: (() -> Unit)? = null
) {
    /** Production constructor matching existing KokoroReaderApp wiring. */
    constructor(
        context: Context,
        ttsEngine: KokoroEngine,
        cacheManager: AudioCacheManager,
        playerEngine: AudioPlayerEngine,
        documentRepository: DocumentRepository,
        preferences: ReaderPreferences
    ) : this(
        context = context,
        ttsEngine = ttsEngine,
        audioOutput = playerEngine,
        onPersistProgress = { docId, segIdx, wordIdx, totalSegs ->
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                documentRepository.updateReadingProgress(docId, segIdx, wordIdx, totalSegs)
            }
        },
        ensureEngineInitialized = {
            (context.applicationContext as? KokoroReaderApp)?.ensureTtsInitialized() ?: false
        },
        skipCitationsProvider = {
            try {
                preferences.settingsFlow.first().skipCitationsAndRefs
            } catch (_: Exception) {
                false
            }
        },
        onClearCacheKey = { cacheManager.setCurrentlyPlayingKey(null) },
        workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ioDispatcher = Dispatchers.IO,
        cpuDispatcher = Dispatchers.Default,
        enableAndroidHooks = true,
        onStartMediaService = null
    )

    companion object {
        private const val TAG = "NarrationCoordinator"
        const val SAMPLE_RATE = 24000
        const val SEEK_DELTA_MS = 15000L

        const val INITIAL_STARTUP_SAMPLES = SAMPLE_RATE           // 1.0s warm startup
        const val LOW_WATERMARK_SAMPLES = SAMPLE_RATE * 3         // 3s low watermark
        const val HIGH_WATERMARK_SAMPLES = SAMPLE_RATE * 30       // 30s high watermark
        const val HIGH_SPEED_PREFILL_SAMPLES = SAMPLE_RATE * 12   // 12s prefill at >= 1.25x or after underrun
        private const val MAX_CONSECUTIVE_ZERO_WRITES = 25
    }

    private val nextSessionId = AtomicLong(1L)
    private val commandChannel = Channel<PlaybackCommand>(Channel.UNLIMITED)

    // Owned exclusively by the command actor coroutine (except volatile read snapshots)
    @Volatile private var activeSession: PlaybackSession? = null
    @Volatile private var currentDocumentId: String = ""
    @Volatile private var currentTitle: String = ""
    @Volatile private var segments: List<TextSegment> = emptyList()
    @Volatile var currentCoverImagePath: String? = null
        private set
    @Volatile var currentVoice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        private set
    @Volatile var currentSpeed: Float = 1.0f
        private set
    @Volatile var currentPitchSemitones: Float = 0f
        private set

    @Volatile var activeSegmentIndex: Int = 0
        private set
    @Volatile var activeWordIndex: Int = 0
        private set

    val activeSessionId: Long
        get() = activeSession?.sessionId ?: -1L

    private val resumeAnchors = ConcurrentHashMap<String, ResumeAnchor>()
    val resumeAnchor: ResumeAnchor?
        get() = resumeAnchors[currentDocumentId]

    private var pendingSeekSegment: Int? = null
    private var pendingSeekShouldResume: Boolean = false
    private var seekDebounceJob: Job? = null
    private var resumeDocAfterPreview: Boolean = false
    private var isPreviewActive: Boolean = false

    // Session-scoped WakeLock ownership
    private val wakeLockLock = Any()
    private var wakeLockOwnerSessionId: Long = -1L
    private val wakeLock: PowerManager.WakeLock? by lazy {
        if (!enableAndroidHooks || context == null) return@lazy null
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AttentionReader::NarrationWakeLock")?.apply {
            setReferenceCounted(false)
        }
    }

    // Authoritative StateFlows shared by Reader, Library Mini-Player, Notification, Media3 & Bluetooth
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

    private var mediaControllerFuture: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController>? = null

    init {
        audioOutput.onAudioFocusPaused = {
            if (isActivelyPlayingOrBuffering()) {
                pause()
            }
        }
        workerScope.launch(cpuDispatcher) {
            for (cmd in commandChannel) {
                try {
                    handleCommand(cmd)
                } catch (_: CancellationException) {
                    // Normal coroutine cancellation
                } catch (t: Throwable) {
                    Log.e(TAG, "Unhandled error in command actor ($cmd): ${t.message}", t)
                }
            }
        }
    }

    fun isDocumentActive(documentId: String): Boolean {
        val state = _playbackState.value
        return currentDocumentId == documentId &&
            (state is AudioPlaybackState.Playing ||
                state is AudioPlaybackState.Paused ||
                state is AudioPlaybackState.Buffering ||
                state is AudioPlaybackState.Preparing ||
                state is AudioPlaybackState.LoadingModel)
    }

    fun isActivelyPlayingOrBuffering(): Boolean {
        val s = _playbackState.value
        return s is AudioPlaybackState.Playing ||
            s is AudioPlaybackState.Buffering ||
            s is AudioPlaybackState.Preparing ||
            s is AudioPlaybackState.LoadingModel
    }

    private fun isOwner(session: PlaybackSession): Boolean =
        activeSession?.sessionId == session.sessionId && session.isActive()

    private fun isCurrentSession(session: PlaybackSession): Boolean =
        activeSession?.sessionId == session.sessionId && !session.cancelled.get()

    private fun acquireWakeLockFor(sessionId: Long) {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            wakeLockOwnerSessionId = sessionId
            try {
                wakeLock?.let { if (!it.isHeld) it.acquire(30 * 60 * 1000L) }
            } catch (e: Exception) {
                Log.w(TAG, "Could not acquire narration wake lock: ${e.message}")
            }
        }
    }

    private fun releaseWakeLockFor(sessionId: Long) {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            if (wakeLockOwnerSessionId != sessionId) return
            wakeLockOwnerSessionId = -1L
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                Log.w(TAG, "Could not release narration wake lock: ${e.message}")
            }
        }
    }

    fun releaseNarrationWakeLock() {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            wakeLockOwnerSessionId = -1L
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                Log.w(TAG, "Could not release narration wake lock: ${e.message}")
            }
        }
    }

    // --- Public non-blocking command API (all serialized through commandChannel) ---

    fun prepareDocument(
        documentId: String,
        title: String,
        documentSegments: List<TextSegment>,
        startIndex: Int = 0,
        voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
        speed: Float = 1.0f,
        coverImagePath: String? = null,
        preserveIfActive: Boolean = true
    ) {
        commandChannel.trySend(
            PlaybackCommand.PrepareDocument(
                documentId = documentId,
                title = title,
                documentSegments = documentSegments.toList(), // immutable snapshot
                startIndex = startIndex,
                voice = voice,
                speed = speed,
                coverImagePath = coverImagePath,
                preserveIfActive = preserveIfActive
            )
        )
    }

    fun play(startIndex: Int = activeSegmentIndex, wordIndex: Int = 0) {
        commandChannel.trySend(PlaybackCommand.Play(startIndex = startIndex, wordIndex = wordIndex))
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        commandChannel.trySend(PlaybackCommand.Play(startIndex = segmentIndex, wordIndex = wordIndex))
    }

    fun pause() {
        commandChannel.trySend(PlaybackCommand.Pause)
    }

    fun resume() {
        commandChannel.trySend(PlaybackCommand.Resume)
    }

    fun togglePlayPause() {
        commandChannel.trySend(PlaybackCommand.TogglePlayPause)
    }

    fun stop() {
        commandChannel.trySend(PlaybackCommand.Stop)
    }

    fun seekToSegment(index: Int) {
        commandChannel.trySend(PlaybackCommand.SeekToSegment(index))
    }

    fun seekRelativeMs(deltaMs: Long) {
        commandChannel.trySend(PlaybackCommand.SeekRelativeMs(deltaMs))
    }

    fun setSpeed(speed: Float) {
        commandChannel.trySend(PlaybackCommand.SetSpeed(speed))
    }

    fun setPitchSemitones(semitones: Float) {
        commandChannel.trySend(PlaybackCommand.SetPitch(semitones))
    }

    fun setVoice(voice: KokoroVoice, pitchSemitones: Float = currentPitchSemitones) {
        commandChannel.trySend(PlaybackCommand.SetVoice(voice, pitchSemitones))
    }

    fun forceStartNow() {
        commandChannel.trySend(PlaybackCommand.ForceStartNow)
    }

    fun cancelPrefill() {
        commandChannel.trySend(PlaybackCommand.Pause)
    }

    fun beginPreview() {
        commandChannel.trySend(PlaybackCommand.StartPreview)
    }

    fun endPreview() {
        commandChannel.trySend(PlaybackCommand.StopPreview)
    }

    fun skipNextSegment() = seekToSegment(activeSegmentIndex + 1)
    fun skipPreviousSegment() = seekToSegment(activeSegmentIndex - 1)

    fun skipNextParagraph() {
        val snap = segments
        if (snap.isEmpty()) return
        val curPara = snap.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val target = snap.firstOrNull { it.paragraphIndex > curPara }
        seekToSegment(target?.index ?: snap.lastIndex)
    }

    fun skipPreviousParagraph() {
        val snap = segments
        if (snap.isEmpty()) return
        val curSeg = snap.getOrNull(activeSegmentIndex)
        val curPara = curSeg?.paragraphIndex ?: 0
        val firstInCur = snap.firstOrNull { it.paragraphIndex == curPara }?.index ?: 0
        if (curSeg != null && curSeg.index > firstInCur) {
            seekToSegment(firstInCur)
        } else {
            val target = snap.firstOrNull { it.paragraphIndex == curPara - 1 }
            seekToSegment(target?.index ?: 0)
        }
    }

    // --- Single-owner command actor implementation ---

    private fun handleCommand(cmd: PlaybackCommand) {
        when (cmd) {
            is PlaybackCommand.PrepareDocument -> handlePrepareDocument(cmd)
            is PlaybackCommand.Play -> handlePlay(cmd.startIndex ?: activeSegmentIndex, cmd.wordIndex)
            is PlaybackCommand.Pause -> handlePause()
            is PlaybackCommand.Resume -> handleResume()
            is PlaybackCommand.TogglePlayPause -> handleTogglePlayPause()
            is PlaybackCommand.Stop -> handleStop()
            is PlaybackCommand.SeekToSegment -> handleSeekToSegment(cmd.index)
            is PlaybackCommand.SeekRelativeMs -> handleSeekRelativeMs(cmd.deltaMs)
            is PlaybackCommand.SetSpeed -> handleSetSpeed(cmd.speed)
            is PlaybackCommand.SetPitch -> handleSetPitch(cmd.semitones)
            is PlaybackCommand.SetVoice -> handleSetVoice(cmd.voice, cmd.pitchSemitones)
            is PlaybackCommand.StartPreview -> handleStartPreview()
            is PlaybackCommand.StopPreview -> handleStopPreview()
            is PlaybackCommand.ForceStartNow -> activeSession?.skipPrefillRequested?.set(true)
        }
    }

    private fun handlePrepareDocument(cmd: PlaybackCommand.PrepareDocument) {
        // Reopening the exact same document with identical segments preserves position/session
        if (cmd.preserveIfActive && currentDocumentId == cmd.documentId && segments == cmd.documentSegments) {
            if (cmd.coverImagePath != null) {
                currentCoverImagePath = cmd.coverImagePath
                _coverImagePath.value = cmd.coverImagePath
            }
            return
        }

        // Persist outgoing document's position using its own immutable snapshot BEFORE switching
        val prevDocId = currentDocumentId
        val prevSegments = segments
        if (prevDocId.isNotBlank() && prevDocId != cmd.documentId && prevSegments.isNotEmpty()) {
            val outgoingSeg = (activeSession?.activeSegmentIndex?.get() ?: activeSegmentIndex)
                .coerceIn(0, prevSegments.lastIndex)
            saveAnchorFor(prevDocId, prevSegments, outgoingSeg, 0)
            onPersistProgress(prevDocId, outgoingSeg, 0, prevSegments.size)
        }

        // Tear down any previous session cleanly before switching document state
        teardownActiveSession()
        seekDebounceJob?.cancel()
        pendingSeekSegment = null

        currentDocumentId = cmd.documentId
        _activeDocumentId.value = cmd.documentId
        currentTitle = cmd.title
        _documentTitle.value = cmd.title
        currentCoverImagePath = cmd.coverImagePath
        _coverImagePath.value = cmd.coverImagePath
        segments = cmd.documentSegments
        currentVoice = cmd.voice
        currentSpeed = cmd.speed

        val safeIdx = cmd.startIndex.coerceIn(0, maxOf(0, cmd.documentSegments.lastIndex))
        activeSegmentIndex = safeIdx
        activeWordIndex = 0
        _currentPositionMs.value = 0L
        _bufferedDurationSec.value = 0f
        _isBuffering.value = false
        _progressFraction.value = if (cmd.documentSegments.isNotEmpty()) safeIdx.toFloat() / cmd.documentSegments.size else 0f
        _currentActiveSegment.value = cmd.documentSegments.getOrNull(safeIdx)
        _playbackState.value = AudioPlaybackState.Idle

        if (cmd.documentSegments.isNotEmpty()) {
            saveAnchorFor(cmd.documentId, cmd.documentSegments, safeIdx, 0)
        }
    }

    private fun handlePlay(requestedIndex: Int, wordIndex: Int) {
        val snap = segments
        val docId = currentDocumentId
        if (snap.isEmpty() || docId.isBlank()) return

        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        isPreviewActive = false
        resumeDocAfterPreview = false

        val targetIndex = requestedIndex.coerceIn(0, snap.lastIndex)
        val seg = snap[targetIndex]
        val startChar = if (wordIndex > 0 && wordIndex in seg.wordTokens.indices) {
            (seg.wordTokens[wordIndex].startChar - seg.startCharOffset).coerceIn(0, seg.text.length)
        } else 0

        saveAnchorFor(docId, snap, targetIndex, wordIndex)

        // Deterministically tear down prior session BEFORE creating the new session
        teardownActiveSession()

        val session = PlaybackSession(
            sessionId = nextSessionId.getAndIncrement(),
            documentId = docId,
            documentTitle = currentTitle,
            segments = snap,
            voice = currentVoice,
            speed = currentSpeed,
            pitchSemitones = currentPitchSemitones,
            skipCitations = false, // refreshed inside producer launch
            startSegmentIndex = targetIndex,
            startCharOffset = startChar
        )
        activeSession = session
        activeSegmentIndex = targetIndex
        activeWordIndex = wordIndex.coerceAtLeast(0)
        _currentActiveSegment.value = snap.getOrNull(targetIndex)
        _progressFraction.value = targetIndex.toFloat() / snap.size
        _currentPositionMs.value = 0L
        _bufferedDurationSec.value = 0f

        session.producerJob = workerScope.launch(cpuDispatcher) {
            launchSessionPipeline(session)
        }
    }

    private fun handlePause() {
        val session = activeSession
        val state = _playbackState.value
        val wasRunning = state is AudioPlaybackState.Playing ||
            state is AudioPlaybackState.Buffering ||
            state is AudioPlaybackState.Preparing ||
            state is AudioPlaybackState.LoadingModel

        if (!wasRunning && session == null) return

        val snap = session?.segments ?: segments
        val docId = session?.documentId ?: currentDocumentId
        val savedSegment = (session?.activeSegmentIndex?.get() ?: activeSegmentIndex)
            .coerceIn(0, maxOf(0, snap.lastIndex))

        if (docId.isNotBlank() && snap.isNotEmpty()) {
            saveAnchorFor(docId, snap, savedSegment, 0)
            onPersistProgress(docId, savedSegment, 0, snap.size)
        }

        teardownActiveSession()

        activeSegmentIndex = savedSegment
        activeWordIndex = 0
        _isBuffering.value = false
        _bufferedDurationSec.value = 0f
        _currentPositionMs.value = 0L
        _currentActiveSegment.value = snap.getOrNull(savedSegment)
        _playbackState.value = AudioPlaybackState.Paused(
            segmentIndex = savedSegment,
            positionMs = 0L,
            totalDurationMs = 0L
        )
        Log.i(TAG, "Paused deterministically doc=$docId seg=$savedSegment")
    }

    private fun handleResume() {
        val snap = segments
        if (snap.isEmpty()) return
        val resolvedIndex = if (_playbackState.value is AudioPlaybackState.Completed) {
            0
        } else {
            NarrationResumeResolver.resolveResumeIndex(
                anchor = resumeAnchors[currentDocumentId],
                fallbackIndex = activeSegmentIndex,
                segments = snap
            )
        }
        Log.i(TAG, "Resuming deterministically doc=$currentDocumentId seg=$resolvedIndex")
        handlePlay(resolvedIndex, wordIndex = 0)
    }

    private fun handleTogglePlayPause() {
        when (_playbackState.value) {
            is AudioPlaybackState.LoadingModel,
            is AudioPlaybackState.Preparing,
            is AudioPlaybackState.Playing,
            is AudioPlaybackState.Buffering -> handlePause()
            is AudioPlaybackState.Paused,
            is AudioPlaybackState.Error,
            is AudioPlaybackState.Stopped,
            is AudioPlaybackState.Idle,
            is AudioPlaybackState.Completed -> handleResume()
        }
    }

    private fun handleStop() {
        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        val prevDocId = currentDocumentId
        val prevSegs = segments
        if (prevDocId.isNotBlank() && prevSegs.isNotEmpty()) {
            val savedSeg = (activeSession?.activeSegmentIndex?.get() ?: activeSegmentIndex)
                .coerceIn(0, prevSegs.lastIndex)
            saveAnchorFor(prevDocId, prevSegs, savedSeg, 0)
        }
        teardownActiveSession()
        audioOutput.stopAll()
        _isBuffering.value = false
        _bufferedDurationSec.value = 0f
        _currentPositionMs.value = 0L
        _playbackState.value = AudioPlaybackState.Stopped
        onClearCacheKey()
    }

    private fun handleSeekToSegment(index: Int) {
        val snap = segments
        if (snap.isEmpty()) return
        val targetIndex = index.coerceIn(0, snap.lastIndex)
        val shouldResume = isActivelyPlayingOrBuffering() || pendingSeekShouldResume
        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        pendingSeekShouldResume = false

        if (shouldResume) {
            handlePlay(targetIndex, 0)
        } else {
            teardownActiveSession()
            activeSegmentIndex = targetIndex
            activeWordIndex = 0
            saveAnchorFor(currentDocumentId, snap, targetIndex, 0)
            _currentPositionMs.value = 0L
            _progressFraction.value = targetIndex.toFloat() / snap.size
            _currentActiveSegment.value = snap.getOrNull(targetIndex)
            onPersistProgress(currentDocumentId, targetIndex, 0, snap.size)
            _playbackState.value = AudioPlaybackState.Paused(targetIndex, 0L, 0L)
        }
    }

    private fun handleSeekRelativeMs(deltaMs: Long) {
        val snap = segments
        if (snap.isEmpty()) return
        val session = activeSession
        val baseIndex = pendingSeekSegment ?: (session?.activeSegmentIndex?.get() ?: activeSegmentIndex)
        val currentEntry = session?.timeline?.lastOrNull { it.segmentIndex == baseIndex }
        val currentSegDur = currentEntry?.spokenDurationMs
            ?: ((snap[baseIndex].wordCount.coerceAtLeast(1)) * 360L)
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
                    val segDur = session?.timeline?.lastOrNull { it.segmentIndex == idx }?.spokenDurationMs
                        ?: ((snap[idx].wordCount.coerceAtLeast(1)) * 360L)
                    if (backBudget <= segDur) break
                    backBudget -= segDur
                    idx--
                }
                idx.coerceAtLeast(0)
            }
        } else {
            var fwdBudget = deltaMs - remainingInSeg
            var idx = (baseIndex + 1).coerceAtMost(snap.lastIndex)
            while (idx < snap.lastIndex && fwdBudget > 0L) {
                val segDur = session?.timeline?.lastOrNull { it.segmentIndex == idx }?.spokenDurationMs
                    ?: ((snap[idx].wordCount.coerceAtLeast(1)) * 360L)
                if (fwdBudget <= segDur) break
                fwdBudget -= segDur
                idx++
            }
            idx.coerceAtMost(snap.lastIndex)
        }

        if (pendingSeekSegment == null) {
            pendingSeekShouldResume = isActivelyPlayingOrBuffering()
        }
        pendingSeekSegment = targetIndex
        activeSegmentIndex = targetIndex
        saveAnchorFor(currentDocumentId, snap, targetIndex, 0)
        _currentActiveSegment.value = snap.getOrNull(targetIndex)
        _progressFraction.value = targetIndex.toFloat() / snap.size

        seekDebounceJob?.cancel()
        seekDebounceJob = workerScope.launch(cpuDispatcher) {
            delay(160)
            commandChannel.trySend(PlaybackCommand.SeekToSegment(targetIndex))
        }
    }

    private fun handleSetSpeed(speed: Float) {
        currentSpeed = speed
        activeSession?.let { s ->
            s.speed = speed
            audioOutput.setStreamSpeed(s.sessionId, speed)
        }
        if (currentDocumentId.isNotBlank() && segments.isNotEmpty()) {
            saveAnchorFor(currentDocumentId, segments, activeSegmentIndex, activeWordIndex)
        }
    }

    private fun handleSetPitch(semitones: Float) {
        currentPitchSemitones = semitones.coerceIn(-3f, 2f)
        activeSession?.let { s ->
            s.pitchSemitones = currentPitchSemitones
            audioOutput.setStreamPitchSemitones(s.sessionId, currentPitchSemitones)
        }
        if (currentDocumentId.isNotBlank() && segments.isNotEmpty()) {
            saveAnchorFor(currentDocumentId, segments, activeSegmentIndex, activeWordIndex)
        }
    }

    private fun handleSetVoice(voice: KokoroVoice, pitchSemitones: Float) {
        val voiceChanged = currentVoice.id != voice.id
        currentVoice = voice
        handleSetPitch(pitchSemitones)
        if (!voiceChanged) return
        if (isActivelyPlayingOrBuffering()) {
            handlePlay(activeSegmentIndex, 0)
        } else {
            teardownActiveSession()
            if (currentDocumentId.isNotBlank() && segments.isNotEmpty()) {
                saveAnchorFor(currentDocumentId, segments, activeSegmentIndex, 0)
            }
        }
    }

    private fun handleStartPreview() {
        if (!isPreviewActive) {
            resumeDocAfterPreview = isActivelyPlayingOrBuffering()
            isPreviewActive = true
            if (resumeDocAfterPreview) {
                handlePause()
            }
        }
    }

    private fun handleStopPreview() {
        if (isPreviewActive) {
            isPreviewActive = false
            val shouldResume = resumeDocAfterPreview
            resumeDocAfterPreview = false
            if (shouldResume && segments.isNotEmpty()) {
                handleResume()
            }
        }
    }

    private fun teardownActiveSession() {
        val old = activeSession
        activeSession = null
        if (old != null) {
            old.shutdown()
            audioOutput.stopStream(old.sessionId)
            releaseWakeLockFor(old.sessionId)
        }
    }

    private fun saveAnchorFor(docId: String, docSegments: List<TextSegment>, segIdx: Int, wordIdx: Int) {
        if (docId.isBlank() || docSegments.isEmpty()) return
        val safeIdx = segIdx.coerceIn(0, docSegments.lastIndex)
        val seg = docSegments[safeIdx]
        resumeAnchors[docId] = ResumeAnchor(
            documentId = docId,
            segmentIndex = safeIdx,
            paragraphIndex = seg.paragraphIndex,
            wordIndex = wordIdx.coerceAtLeast(0),
            startCharOffset = seg.startCharOffset,
            voiceId = currentVoice.id,
            speed = currentSpeed,
            pitchSemitones = currentPitchSemitones
        )
    }

    // --- Session-isolated streaming pipeline ---

    private suspend fun launchSessionPipeline(session: PlaybackSession) {
        val skipCitations = runCatching { skipCitationsProvider() }.getOrDefault(false)
        if (!isOwner(session)) return

        val speakableStart = NarrationResumeResolver.findNextSpeakableIndex(
            segments = session.segments,
            startIndex = session.startSegmentIndex,
            skipNumericCitations = skipCitations
        )
        if (speakableStart == null) {
            if (isCurrentSession(session)) {
                _isBuffering.value = false
                releaseWakeLockFor(session.sessionId)
                _playbackState.value = AudioPlaybackState.Completed
                onPersistProgress(session.documentId, session.segments.lastIndex, 0, session.segments.size)
            }
            return
        }
        val effectiveCharOffset = if (speakableStart == session.startSegmentIndex) session.startCharOffset else 0

        session.activeSegmentIndex.set(speakableStart)
        session.activeWordIndex.set(0)
        if (isOwner(session)) {
            activeSegmentIndex = speakableStart
            activeWordIndex = 0
            saveAnchorFor(session.documentId, session.segments, speakableStart, 0)
            _currentActiveSegment.value = session.segments.getOrNull(speakableStart)
            _progressFraction.value = speakableStart.toFloat() / session.segments.size
        }

        acquireWakeLockFor(session.sessionId)
        val playPressTimeMs = if (enableAndroidHooks) SystemClock.elapsedRealtime() else 0L

        // 1. Initialize engine once (never reloaded on audio track recovery)
        if (!ttsEngine.isInitialized()) {
            if (!isOwner(session)) {
                releaseWakeLockFor(session.sessionId)
                return
            }
            _playbackState.value = AudioPlaybackState.LoadingModel("Loading voice engine…")
            _isBuffering.value = true
            val ok = ensureEngineInitialized()
            if (!ok || !isOwner(session)) {
                if (isOwner(session)) {
                    _isBuffering.value = false
                    releaseWakeLockFor(session.sessionId)
                    _playbackState.value = AudioPlaybackState.Error("Voice engine failed to initialize. Tap Play to retry.")
                } else {
                    releaseWakeLockFor(session.sessionId)
                }
                return
            }
        }

        if (!isOwner(session)) {
            releaseWakeLockFor(session.sessionId)
            return
        }

        // 2. Ensure Media3 foreground service
        if (enableAndroidHooks) {
            onStartMediaService?.invoke() ?: ensureMediaServiceRunning()
        }

        // 3. Preparing state + launch isolated producer worker
        _playbackState.value = AudioPlaybackState.Preparing(0, 1, 10, "Preparing audio…")
        _isBuffering.value = true

        val targetPrefillSamples = if (session.speed >= 1.25f) HIGH_SPEED_PREFILL_SAMPLES else INITIAL_STARTUP_SAMPLES
        val producer = workerScope.launch(cpuDispatcher) {
            runStreamingProducer(session, speakableStart, effectiveCharOffset, skipCitations)
        }
        session.producerJob = producer

        while (isOwner(session) &&
            !session.skipPrefillRequested.get() &&
            session.bufferedSamples.get() < targetPrefillSamples &&
            !session.producerFinished.get()
        ) {
            delay(25)
        }

        if (!isOwner(session)) {
            releaseWakeLockFor(session.sessionId)
            return
        }

        if (session.pcmQueue.isEmpty() && session.producerFinished.get()) {
            _isBuffering.value = false
            releaseWakeLockFor(session.sessionId)
            if (_playbackState.value !is AudioPlaybackState.Error) {
                _playbackState.value = AudioPlaybackState.Completed
            }
            return
        }

        // 4. Acquire session-owned AudioTrack (single retry on transient init failure)
        var started = audioOutput.startStreamingSession(session.sessionId, session.speed, session.pitchSemitones)
        if (!started && isOwner(session)) {
            delay(80)
            if (isOwner(session)) {
                started = audioOutput.startStreamingSession(session.sessionId, session.speed, session.pitchSemitones)
            }
        }
        if (!started) {
            if (isOwner(session)) {
                _isBuffering.value = false
                releaseWakeLockFor(session.sessionId)
                _playbackState.value = AudioPlaybackState.Error("Failed to initialize audio output. Tap Play to retry.")
            } else {
                releaseWakeLockFor(session.sessionId)
            }
            return
        }

        if (!isOwner(session)) {
            audioOutput.stopStream(session.sessionId)
            releaseWakeLockFor(session.sessionId)
            return
        }

        if (enableAndroidHooks) {
            val latencyMs = SystemClock.elapsedRealtime() - playPressTimeMs
            TtsDiagnosticsTracker.recordTimeToFirstAudible(latencyMs)
            Log.i(TAG, "Session ${session.sessionId} started in ${latencyMs}ms (doc=${session.documentId}, seg=$speakableStart)")
        }

        _isBuffering.value = false
        _playbackState.value = AudioPlaybackState.Playing(
            segmentIndex = session.activeSegmentIndex.get(),
            positionMs = 0L,
            totalDurationMs = 0L
        )

        // 5. Launch session-owned consumer and hardware-clock tracker
        session.consumerJob = workerScope.launch(ioDispatcher) {
            runStreamingConsumer(session)
        }
        session.trackerJob = workerScope.launch(cpuDispatcher) {
            runPlaybackTracker(session)
        }
    }

    private suspend fun runStreamingProducer(
        session: PlaybackSession,
        startIndex: Int,
        startCharOffset: Int,
        skipCitations: Boolean
    ) {
        try {
            var segIdx = startIndex
            while (segIdx < session.segments.size && isOwner(session)) {
                while (isOwner(session) && session.bufferedSamples.get() >= HIGH_WATERMARK_SAMPLES) {
                    delay(60)
                }
                if (!isOwner(session)) break

                val segment = session.segments[segIdx]
                val sourceText = if (segIdx == startIndex && startCharOffset > 0 && startCharOffset < segment.text.length) {
                    segment.text.substring(startCharOffset).trim()
                } else {
                    segment.text
                }
                val preparedText = TextNormalizer.normalize(sourceText, skipNumericCitations = skipCitations)
                if (!TextNormalizer.isSpeakable(preparedText)) {
                    session.pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                    segIdx++
                    continue
                }

                var trailingSilenceSamples = 0
                var producedSamples = 0
                var result = ttsEngine.streamGenerate(
                    text = preparedText,
                    voice = session.voice,
                    speed = 1.0f
                ) { pcmFloat ->
                    if (!isOwner(session)) return@streamGenerate false
                    if (pcmFloat.isNotEmpty()) {
                        producedSamples += pcmFloat.size
                        session.sessionGeneratedSamples += pcmFloat.size
                        var chunkSilence = 0
                        for (k in pcmFloat.size - 1 downTo 0) {
                            if (kotlin.math.abs(pcmFloat[k]) < 0.008f) chunkSilence++ else break
                        }
                        trailingSilenceSamples = if (chunkSilence == pcmFloat.size) {
                            trailingSilenceSamples + chunkSilence
                        } else chunkSilence
                        session.pcmQueue.addLast(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                        val totalBuffered = session.bufferedSamples.addAndGet(pcmFloat.size.toLong())
                        if (isOwner(session)) {
                            _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                        }
                    }
                    true
                }

                if ((result.isFailure || producedSamples == 0) && isOwner(session)) {
                    delay(100)
                    if (isOwner(session)) {
                        trailingSilenceSamples = 0
                        producedSamples = 0
                        result = ttsEngine.streamGenerate(
                            text = preparedText,
                            voice = session.voice,
                            speed = 1.0f
                        ) { pcmFloat ->
                            if (!isOwner(session)) return@streamGenerate false
                            if (pcmFloat.isNotEmpty()) {
                                producedSamples += pcmFloat.size
                                session.sessionGeneratedSamples += pcmFloat.size
                                session.pcmQueue.addLast(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                                val totalBuffered = session.bufferedSamples.addAndGet(pcmFloat.size.toLong())
                                if (isOwner(session)) {
                                    _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                                }
                            }
                            true
                        }
                    }
                }

                if (!isOwner(session)) break

                if (result.isFailure || producedSamples == 0) {
                    val alphaCount = preparedText.count { it.isLetterOrDigit() }
                    if (alphaCount < 3) {
                        session.pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                        segIdx++
                        continue
                    }
                    session.paused.set(true)
                    session.activeSegmentIndex.set(segIdx)
                    activeSegmentIndex = segIdx
                    saveAnchorFor(session.documentId, session.segments, segIdx, 0)
                    _isBuffering.value = false
                    audioOutput.stopStream(session.sessionId)
                    releaseWakeLockFor(session.sessionId)
                    _playbackState.value = AudioPlaybackState.Error(
                        "Speech generation failed on passage ${segIdx + 1}. Tap Play to retry."
                    )
                    break
                }

                if (segIdx + 1 < session.segments.size) {
                    val nextSeg = session.segments[segIdx + 1]
                    val targetPauseMs = ProsodyController.targetTrailingPauseMs(
                        text = segment.text,
                        isParagraphEnd = nextSeg.paragraphIndex > segment.paragraphIndex,
                        isHeading = segment.isHeading,
                        isListItem = segment.isListItem
                    )
                    val targetPause = ((SAMPLE_RATE * targetPauseMs) / 1000L).toInt()
                    val topUp = (targetPause - trailingSilenceSamples).coerceAtLeast(0)
                    if (topUp > 0) {
                        session.pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(topUp), isPause = true))
                        val totalBuffered = session.bufferedSamples.addAndGet(topUp.toLong())
                        if (isOwner(session)) {
                            _bufferedDurationSec.value = totalBuffered.toFloat() / SAMPLE_RATE
                        }
                    } else {
                        session.pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                    }
                } else {
                    session.pcmQueue.addLast(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                }
                segIdx++
            }
        } catch (_: CancellationException) {
            // Expected on session invalidation
        } finally {
            session.producerFinished.set(true)
        }
    }

    private suspend fun runStreamingConsumer(session: PlaybackSession) {
        var currentTrackingSeg = -1
        var currentSegStartFrame = 0L
        var outputRecoveredOnce = false
        var consecutiveZeros = 0

        try {
            while (isOwner(session)) {
                val chunk = session.pcmQueue.pollFirst()
                if (chunk == null) {
                    if (session.producerFinished.get()) {
                        val totalFrames = session.writtenFramesTotal.get()
                        while (isOwner(session) &&
                            audioOutput.getStreamPlaybackHeadFrames(session.sessionId) < totalFrames - 240
                        ) {
                            delay(40)
                        }
                        if (isOwner(session) && _playbackState.value !is AudioPlaybackState.Error) {
                            audioOutput.stopStream(session.sessionId)
                            releaseWakeLockFor(session.sessionId)
                            _isBuffering.value = false
                            _playbackState.value = AudioPlaybackState.Completed
                            onPersistProgress(
                                session.documentId,
                                session.segments.lastIndex,
                                0,
                                session.segments.size
                            )
                        }
                        break
                    } else {
                        val hwFrames = (session.writtenFramesTotal.get() - audioOutput.getStreamPlaybackHeadFrames(session.sessionId)).coerceAtLeast(0L)
                        if (hwFrames > 960L) {
                            delay(25)
                            continue
                        }
                        if (isOwner(session) && !_isBuffering.value) {
                            session.sessionUnderruns++
                            _isBuffering.value = true
                            _playbackState.value = AudioPlaybackState.Buffering("Buffering narration…")
                        }
                        while (isOwner(session) &&
                            !session.producerFinished.get() &&
                            session.bufferedSamples.get() < minOf(LOW_WATERMARK_SAMPLES, INITIAL_STARTUP_SAMPLES)
                        ) {
                            delay(25)
                        }
                        if (isOwner(session)) {
                            _isBuffering.value = false
                            _playbackState.value = AudioPlaybackState.Playing(
                                segmentIndex = session.activeSegmentIndex.get(),
                                positionMs = _currentPositionMs.value,
                                totalDurationMs = 0L
                            )
                        }
                        continue
                    }
                }

                val remaining = session.bufferedSamples.addAndGet(-chunk.samples.size.toLong()).coerceAtLeast(0L)
                if (isOwner(session)) {
                    _bufferedDurationSec.value = remaining.toFloat() / SAMPLE_RATE
                }

                var writtenTotal = 0
                if (chunk.samples.isNotEmpty()) {
                    var offset = 0
                    while (offset < chunk.samples.size && isOwner(session)) {
                        val slice = if (offset == 0) chunk.samples else chunk.samples.copyOfRange(offset, chunk.samples.size)
                        val written = audioOutput.writeStreamFloatPcm(session.sessionId, slice)
                        when {
                            written == AudioOutputPort.ERR_STALE_SESSION -> return
                            written > 0 -> {
                                consecutiveZeros = 0
                                offset += written
                                writtenTotal += written
                            }
                            written == 0 && consecutiveZeros < MAX_CONSECUTIVE_ZERO_WRITES -> {
                                consecutiveZeros++
                                delay(10)
                            }
                            else -> {
                                // Dead audio output or persistently stalled zero writes
                                if (!outputRecoveredOnce && isOwner(session)) {
                                    outputRecoveredOnce = true
                                    consecutiveZeros = 0
                                    Log.w(TAG, "Audio output error ($written) on session ${session.sessionId} — attempting single track reinit")
                                    audioOutput.stopStream(session.sessionId)
                                    val ok = audioOutput.startStreamingSession(session.sessionId, session.speed, session.pitchSemitones)
                                    if (ok) continue
                                }
                                if (isOwner(session)) {
                                    session.paused.set(true)
                                    audioOutput.stopStream(session.sessionId)
                                    releaseWakeLockFor(session.sessionId)
                                    _isBuffering.value = false
                                    val segIdx = session.activeSegmentIndex.get()
                                    saveAnchorFor(session.documentId, session.segments, segIdx, 0)
                                    _playbackState.value = AudioPlaybackState.Error("Audio output error. Tap Play to retry.")
                                }
                                return
                            }
                        }
                    }
                }
                if (!isOwner(session)) return

                val startFrame = session.writtenFramesTotal.get()
                val endFrame = startFrame + writtenTotal
                if (chunk.segmentIndex != currentTrackingSeg) {
                    if (currentTrackingSeg != -1) {
                        val prevIdx = session.timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                        if (prevIdx >= 0) {
                            session.timeline[prevIdx] = session.timeline[prevIdx].copy(isSpokenComplete = true)
                        }
                    }
                    currentTrackingSeg = chunk.segmentIndex
                    currentSegStartFrame = startFrame
                }
                val lastIdx = session.timeline.indexOfLast { it.segmentIndex == currentTrackingSeg }
                val existing = if (lastIdx >= 0) session.timeline[lastIdx] else null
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
                    session.timeline[lastIdx] = entry
                } else {
                    session.timeline.add(entry)
                }
                session.writtenFramesTotal.set(endFrame)
            }
        } catch (_: CancellationException) {
            // Expected on invalidation
        }
    }

    private suspend fun runPlaybackTracker(session: PlaybackSession) {
        try {
            while (isOwner(session)) {
                if (!_isBuffering.value) {
                    val headFrame = audioOutput.getStreamPlaybackHeadFrames(session.sessionId)
                    val entry = session.timeline.lastOrNull { headFrame >= it.startFrame && headFrame < it.endFrame }
                        ?: session.timeline.lastOrNull { headFrame >= it.startFrame }

                    if (entry != null && isOwner(session)) {
                        val prevSeg = session.activeSegmentIndex.get()
                        if (entry.segmentIndex != prevSeg) {
                            session.activeSegmentIndex.set(entry.segmentIndex)
                            session.activeWordIndex.set(-1)
                            activeSegmentIndex = entry.segmentIndex
                            activeWordIndex = -1
                            saveAnchorFor(session.documentId, session.segments, entry.segmentIndex, 0)
                            _progressFraction.value = entry.segmentIndex.toFloat() / session.segments.size
                            _currentActiveSegment.value = session.segments.getOrNull(entry.segmentIndex)
                            onPersistProgress(session.documentId, entry.segmentIndex, 0, session.segments.size)
                        }

                        val rawSegPosMs = (((headFrame - entry.startFrame).coerceAtLeast(0L)) * 1000L) / SAMPLE_RATE
                        val boundedPosMs = rawSegPosMs.coerceAtMost(entry.spokenDurationMs)
                        _currentPositionMs.value = boundedPosMs
                        _playbackState.value = AudioPlaybackState.Playing(
                            segmentIndex = entry.segmentIndex,
                            positionMs = boundedPosMs,
                            totalDurationMs = entry.spokenDurationMs
                        )

                        val seg = session.segments.getOrNull(entry.segmentIndex)
                        if (seg != null && entry.isSpokenComplete && seg.wordTokens.isNotEmpty() && entry.spokenDurationMs > 0) {
                            val timings = TimingExtractor.computeWordTimings(seg.wordTokens, entry.spokenDurationMs)
                            val wi = TimingExtractor.findActiveWordIndex(timings, boundedPosMs)
                            session.activeWordIndex.set(wi)
                            activeWordIndex = wi
                        } else {
                            session.activeWordIndex.set(-1)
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

    private fun ensureMediaServiceRunning() {
        val ctx = context ?: return
        workerScope.launch(Dispatchers.Main) {
            try {
                if (mediaControllerFuture == null) {
                    val sessionToken = androidx.media3.session.SessionToken(
                        ctx,
                        android.content.ComponentName(ctx, KokoroPlaybackService::class.java)
                    )
                    mediaControllerFuture = androidx.media3.session.MediaController.Builder(ctx, sessionToken).buildAsync()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not connect MediaController: ${e.message}")
            }
        }
    }
}
