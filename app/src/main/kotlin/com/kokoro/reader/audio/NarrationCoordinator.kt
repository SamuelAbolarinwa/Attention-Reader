package com.kokoro.reader.audio

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.kokoro.reader.KokoroReaderApp
import com.kokoro.reader.data.cache.AudioCacheManager
import com.kokoro.reader.data.cache.ChunkBackedSegmentList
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
import kotlinx.coroutines.CompletableDeferred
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

enum class CommandSource { UI, MINI_PLAYER, MEDIA3, BLUETOOTH, AUDIO_FOCUS, SYSTEM }

private sealed class PlaybackCommand {
    abstract val source: CommandSource
    abstract val ack: CompletableDeferred<Unit>?

    data class PrepareDocument(
        val documentId: String,
        val title: String,
        val documentSegments: List<TextSegment>,
        val startIndex: Int,
        val voice: KokoroVoice,
        val speed: Float,
        val coverImagePath: String?,
        val preserveIfActive: Boolean,
        val contentRevision: Long,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class PrepareAndPlay(
        val documentId: String,
        val title: String,
        val documentSegments: List<TextSegment>,
        val startIndex: Int,
        val voice: KokoroVoice,
        val speed: Float,
        val coverImagePath: String?,
        val contentRevision: Long,
        val onlyIfDesiredPlaying: Boolean,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class Play(
        val startIndex: Int?,
        val wordIndex: Int,
        val isExplicitSeekOrPosition: Boolean,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class Pause(
        val reason: PauseReason = PauseReason.EXPLICIT_USER,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class Resume(
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class TogglePlayPause(
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class Stop(
        override val source: CommandSource = CommandSource.SYSTEM,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class SeekToSegment(
        val index: Int,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class SeekRelativeMs(
        val deltaMs: Long,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class SetSpeed(
        val speed: Float,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class SetPitch(
        val semitones: Float,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class SetVoice(
        val voice: KokoroVoice,
        val pitchSemitones: Float,
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class StartPreview(
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class StopPreview(
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class ForceStartNow(
        override val source: CommandSource = CommandSource.UI,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()

    data class RecoverDeadOutput(
        val failedSessionId: Long,
        val resumeSegmentIndex: Int,
        override val source: CommandSource = CommandSource.SYSTEM,
        override val ack: CompletableDeferred<Unit>? = null
    ) : PlaybackCommand()
}

/**
 * Authoritative central narration engine featuring:
 * - Persistent warm pause/resume (retains PlaybackSession, AudioTrack, PCM buffer & timeline)
 * - Authoritative [desiredPlayWhenReady] independent of observed hardware/engine state
 * - Single-owner FIFO command actor with async command acknowledgement for Media3/Bluetooth
 * - Bounded duration-based look-ahead (30s normal / 45s high-speed / 15s history / 60s max cap)
 * - Preserved partial-write PCM offsets across pause/resume
 * - Reliable sentence-level cold-resume fallback when output is invalid, evicted, or errored
 * - Atomic [prepareAndPlay] preventing interleaving during webpage continuation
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
    private val onStartMediaService: (() -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxPausedRetainMs: Long = 10 * 60 * 1000L,
    val backgroundAudio: BackgroundAudioPort? = null,
    private val sleepClockMs: () -> Long = { if (enableAndroidHooks) SystemClock.elapsedRealtime() else clockMs() },
    private val sleepFadeDurationMs: Long = SleepTimerManager.DEFAULT_FADE_DURATION_MS
) {
    constructor(
        context: Context,
        ttsEngine: KokoroEngine,
        cacheManager: AudioCacheManager,
        playerEngine: AudioPlayerEngine,
        documentRepository: DocumentRepository,
        preferences: ReaderPreferences,
        backgroundAudio: BackgroundAudioPort? = null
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
        onStartMediaService = null,
        backgroundAudio = backgroundAudio
    )

    companion object {
        private const val TAG = "PlaybackDiag"
        const val SAMPLE_RATE = 24000
        const val SEEK_DELTA_MS = 15000L

        const val INITIAL_STARTUP_SAMPLES = SAMPLE_RATE           // 1.0s cold startup
        const val LOW_WATERMARK_SAMPLES = SAMPLE_RATE * 8         // 8s low watermark
        const val HIGH_WATERMARK_SAMPLES = SAMPLE_RATE * 30       // 30s normal upcoming target
        const val HIGH_SPEED_PREFILL_SAMPLES = SAMPLE_RATE * 12   // 12s cold-start prefill at >= 1.25x (never applied to warm resume)
        private const val MAX_CONSECUTIVE_ZERO_WRITES = 25
    }

    private val nextSessionId = AtomicLong(1L)
    private val commandChannel = Channel<PlaybackCommand>(Channel.UNLIMITED)

    // Owned exclusively by the command actor (volatile for safe UI snapshot reads)
    @Volatile private var activeSession: PlaybackSession? = null
    @Volatile private var currentDocumentId: String = ""
    @Volatile private var currentTitle: String = ""
    @Volatile private var currentContentRevision: Long = 0L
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
    @Volatile var lastPauseReason: PauseReason = PauseReason.EXPLICIT_USER
        private set
    @Volatile var narrationVolume: Float = 1.0f
        private set
    @Volatile private var sleepFadeMultiplier: Float = 1.0f

    val sleepTimer: SleepTimerManager = SleepTimerManager(
        scope = workerScope,
        clockMs = sleepClockMs,
        fadeDurationMs = sleepFadeDurationMs,
        onFadeChanged = { gain ->
            sleepFadeMultiplier = gain.coerceIn(0f, 1f)
            applyEffectiveVolumes()
        },
        onTimerExpired = { _ ->
            workerScope.launch(cpuDispatcher) {
                handleSleepTimerExpired()
            }
        }
    )

    private fun applyEffectiveVolumes() {
        val effSpeech = (narrationVolume * sleepFadeMultiplier).coerceIn(0f, 1f)
        audioOutput.setStreamVolume(activeSession?.sessionId ?: -1L, effSpeech)
        backgroundAudio?.setFadeMultiplier(sleepFadeMultiplier)
    }

    fun setNarrationVolume(volume: Float) {
        narrationVolume = volume.coerceIn(0.1f, 1.0f)
        applyEffectiveVolumes()
    }

    fun setBackgroundSound(mode: BackgroundSoundMode, localUri: String? = null) {
        backgroundAudio?.setMode(mode, localUri)
    }

    fun setBackgroundVolume(volume: Float) {
        backgroundAudio?.setUserVolume(volume.coerceIn(0f, 1f))
    }

    private fun handleSleepTimerExpired() {
        commandChannel.trySend(PlaybackCommand.Pause(PauseReason.SLEEP_TIMER, CommandSource.SYSTEM))
    }

    // Diagnostics counters for testing & adb logcat verification
    val activeSessionId: Long get() = activeSession?.sessionId ?: -1L
    @Volatile var warmResumeCount: Int = 0
        private set
    @Volatile var coldResumeCount: Int = 0
        private set
    @Volatile var lastResumeLatencyMs: Long = 0L
        private set

    private val resumeAnchors = ConcurrentHashMap<String, ResumeAnchor>()
    val resumeAnchor: ResumeAnchor? get() = resumeAnchors[currentDocumentId]

    private var pendingSeekSegment: Int? = null
    private var pendingSeekShouldResume: Boolean = false
    private var seekDebounceJob: Job? = null
    private var resumeDocAfterPreview: Boolean = false
    private var isPreviewActive: Boolean = false

    // Session-scoped WakeLock ownership (never retained indefinitely while paused)
    private val wakeLockLock = Any()
    private var wakeLockOwnerSessionId: Long = -1L
    private val wakeLock: PowerManager.WakeLock? by lazy {
        if (!enableAndroidHooks || context == null) return@lazy null
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AttentionReader::NarrationWakeLock")?.apply {
            setReferenceCounted(false)
        }
    }

    // Authoritative desired intent & observed playback state flows
    private val _desiredPlayWhenReady = MutableStateFlow(false)
    val desiredPlayWhenReady: StateFlow<Boolean> = _desiredPlayWhenReady.asStateFlow()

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
        audioOutput.onAudioFocusPaused = { reason ->
            pause(reason = reason, source = CommandSource.AUDIO_FOCUS)
        }
        workerScope.launch(cpuDispatcher) {
            for (cmd in commandChannel) {
                try {
                    handleCommand(cmd)
                } catch (_: CancellationException) {
                    // Normal actor cancellation
                } catch (t: Throwable) {
                    diagLog("actor_error cmd=${cmd::class.simpleName} err=${t.javaClass.simpleName}")
                } finally {
                    cmd.ack?.complete(Unit)
                }
            }
        }
    }

    private fun diagLog(msg: String) {
        if (enableAndroidHooks && com.kokoro.reader.BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "$msg | sid=${activeSession?.sessionId ?: -1} desired=${_desiredPlayWhenReady.value} state=${_playbackState.value::class.simpleName} bufSec=${String.format("%.1f", _bufferedDurationSec.value)}"
            )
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
        if (!_desiredPlayWhenReady.value) return false
        val s = _playbackState.value
        return s is AudioPlaybackState.Playing ||
            s is AudioPlaybackState.Buffering ||
            s is AudioPlaybackState.Preparing ||
            s is AudioPlaybackState.LoadingModel
    }

    private fun isCurrentOwner(session: PlaybackSession): Boolean =
        activeSession?.sessionId == session.sessionId && session.isOwned()

    private fun acquireWakeLockFor(sessionId: Long) {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            wakeLockOwnerSessionId = sessionId
            try {
                wakeLock?.let { if (!it.isHeld) it.acquire(30 * 60 * 1000L) }
            } catch (_: Exception) {}
        }
    }

    private fun releaseWakeLockFor(sessionId: Long) {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            if (wakeLockOwnerSessionId != sessionId) return
            wakeLockOwnerSessionId = -1L
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {}
        }
    }

    fun releaseNarrationWakeLock() {
        if (!enableAndroidHooks) return
        synchronized(wakeLockLock) {
            wakeLockOwnerSessionId = -1L
            try {
                wakeLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {}
        }
    }

    // --- Public non-blocking command API ---

    fun prepareDocument(
        documentId: String,
        title: String,
        documentSegments: List<TextSegment>,
        startIndex: Int = 0,
        voice: KokoroVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID),
        speed: Float = 1.0f,
        coverImagePath: String? = null,
        preserveIfActive: Boolean = true,
        contentRevision: Long = 0L
    ) {
        commandChannel.trySend(
            PlaybackCommand.PrepareDocument(
                documentId = documentId,
                title = title,
                documentSegments = if (documentSegments is ChunkBackedSegmentList) documentSegments else documentSegments.toList(),
                startIndex = startIndex,
                voice = voice,
                speed = speed,
                coverImagePath = coverImagePath,
                preserveIfActive = preserveIfActive,
                contentRevision = contentRevision
            )
        )
    }

    /** Atomically switches/updates document & starts playback unless user paused during preparation. */
    fun prepareAndPlay(
        documentId: String,
        title: String,
        documentSegments: List<TextSegment>,
        startIndex: Int,
        voice: KokoroVoice,
        speed: Float,
        coverImagePath: String? = null,
        contentRevision: Long = System.currentTimeMillis(),
        onlyIfDesiredPlaying: Boolean = true
    ) {
        commandChannel.trySend(
            PlaybackCommand.PrepareAndPlay(
                documentId = documentId,
                title = title,
                documentSegments = if (documentSegments is ChunkBackedSegmentList) documentSegments else documentSegments.toList(),
                startIndex = startIndex,
                voice = voice,
                speed = speed,
                coverImagePath = coverImagePath,
                contentRevision = contentRevision,
                onlyIfDesiredPlaying = onlyIfDesiredPlaying
            )
        )
    }

    fun play(
        startIndex: Int? = null,
        wordIndex: Int = 0,
        source: CommandSource = CommandSource.UI
    ) {
        commandChannel.trySend(
            PlaybackCommand.Play(
                startIndex = startIndex,
                wordIndex = wordIndex,
                isExplicitSeekOrPosition = startIndex != null || wordIndex > 0,
                source = source
            )
        )
    }

    fun playFromWord(segmentIndex: Int, wordIndex: Int) {
        commandChannel.trySend(
            PlaybackCommand.Play(
                startIndex = segmentIndex,
                wordIndex = wordIndex,
                isExplicitSeekOrPosition = true,
                source = CommandSource.UI
            )
        )
    }

    fun pause(
        reason: PauseReason = PauseReason.EXPLICIT_USER,
        source: CommandSource = CommandSource.UI
    ) {
        commandChannel.trySend(PlaybackCommand.Pause(reason = reason, source = source))
    }

    fun pauseAsync(
        reason: PauseReason = PauseReason.EXPLICIT_USER,
        source: CommandSource = CommandSource.MEDIA3
    ): CompletableDeferred<Unit> {
        val ack = CompletableDeferred<Unit>()
        commandChannel.trySend(PlaybackCommand.Pause(reason = reason, source = source, ack = ack))
        return ack
    }

    fun resume(source: CommandSource = CommandSource.UI) {
        commandChannel.trySend(PlaybackCommand.Resume(source = source))
    }

    fun resumeAsync(source: CommandSource = CommandSource.MEDIA3): CompletableDeferred<Unit> {
        val ack = CompletableDeferred<Unit>()
        commandChannel.trySend(PlaybackCommand.Resume(source = source, ack = ack))
        return ack
    }

    fun togglePlayPause(source: CommandSource = CommandSource.UI) {
        commandChannel.trySend(PlaybackCommand.TogglePlayPause(source = source))
    }

    fun stop(source: CommandSource = CommandSource.SYSTEM) {
        commandChannel.trySend(PlaybackCommand.Stop(source = source))
    }

    fun seekToSegment(index: Int, source: CommandSource = CommandSource.UI) {
        commandChannel.trySend(PlaybackCommand.SeekToSegment(index, source = source))
    }

    fun seekRelativeMs(deltaMs: Long, source: CommandSource = CommandSource.UI) {
        commandChannel.trySend(PlaybackCommand.SeekRelativeMs(deltaMs, source = source))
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
        commandChannel.trySend(PlaybackCommand.ForceStartNow())
    }

    fun cancelPrefill() {
        commandChannel.trySend(PlaybackCommand.Pause(PauseReason.EXPLICIT_USER, CommandSource.UI))
    }

    fun beginPreview() {
        commandChannel.trySend(PlaybackCommand.StartPreview())
    }

    fun endPreview() {
        commandChannel.trySend(PlaybackCommand.StopPreview())
    }

    fun skipNextSegment() = seekToSegment(activeSegmentIndex + 1)
    fun skipPreviousSegment() = seekToSegment(activeSegmentIndex - 1)

    fun skipNextParagraph() {
        val snap = segments
        if (snap.isEmpty()) return
        val curPara = snap.getOrNull(activeSegmentIndex)?.paragraphIndex ?: 0
        val limit = minOf(snap.size, activeSegmentIndex + 128)
        for (i in (activeSegmentIndex + 1) until limit) {
            if (snap[i].paragraphIndex > curPara) {
                seekToSegment(snap[i].index)
                return
            }
        }
        seekToSegment(minOf(snap.lastIndex, activeSegmentIndex + 1))
    }

    fun skipPreviousParagraph() {
        val snap = segments
        if (snap.isEmpty()) return
        val curSeg = snap.getOrNull(activeSegmentIndex)
        val curPara = curSeg?.paragraphIndex ?: 0
        val floor = maxOf(0, activeSegmentIndex - 128)
        var firstInCur = activeSegmentIndex
        for (i in activeSegmentIndex downTo floor) {
            if (snap[i].paragraphIndex == curPara) firstInCur = i else break
        }
        if (curSeg != null && curSeg.index > firstInCur) {
            seekToSegment(firstInCur)
            return
        }
        val prevParaEnd = firstInCur - 1
        if (prevParaEnd < 0) {
            seekToSegment(0)
            return
        }
        val prevPara = snap[prevParaEnd].paragraphIndex
        var firstInPrev = prevParaEnd
        for (i in prevParaEnd downTo maxOf(0, prevParaEnd - 128)) {
            if (snap[i].paragraphIndex == prevPara) firstInPrev = i else break
        }
        seekToSegment(firstInPrev)
    }

    // --- Serialized command actor handlers ---

    private fun handleCommand(cmd: PlaybackCommand) {
        when (cmd) {
            is PlaybackCommand.PrepareDocument -> handlePrepareDocument(cmd)
            is PlaybackCommand.PrepareAndPlay -> handlePrepareAndPlay(cmd)
            is PlaybackCommand.Play -> handlePlay(cmd)
            is PlaybackCommand.Pause -> handlePause(cmd.reason, cmd.source)
            is PlaybackCommand.Resume -> handleResume(cmd.source)
            is PlaybackCommand.TogglePlayPause -> handleTogglePlayPause(cmd.source)
            is PlaybackCommand.Stop -> handleStop(cmd.source)
            is PlaybackCommand.SeekToSegment -> handleSeekToSegment(cmd.index)
            is PlaybackCommand.SeekRelativeMs -> handleSeekRelativeMs(cmd.deltaMs)
            is PlaybackCommand.SetSpeed -> handleSetSpeed(cmd.speed)
            is PlaybackCommand.SetPitch -> handleSetPitch(cmd.semitones)
            is PlaybackCommand.SetVoice -> handleSetVoice(cmd.voice, cmd.pitchSemitones)
            is PlaybackCommand.StartPreview -> handleStartPreview()
            is PlaybackCommand.StopPreview -> handleStopPreview()
            is PlaybackCommand.ForceStartNow -> activeSession?.skipPrefillRequested?.set(true)
            is PlaybackCommand.RecoverDeadOutput -> handleRecoverDeadOutput(cmd.failedSessionId, cmd.resumeSegmentIndex)
        }
    }

    private fun handlePrepareDocument(cmd: PlaybackCommand.PrepareDocument) {
        if (cmd.preserveIfActive &&
            currentDocumentId == cmd.documentId &&
            segments == cmd.documentSegments &&
            currentContentRevision == cmd.contentRevision
        ) {
            if (cmd.coverImagePath != null) {
                currentCoverImagePath = cmd.coverImagePath
                _coverImagePath.value = cmd.coverImagePath
            }
            return
        }

        val prevDocId = currentDocumentId
        val prevSegments = segments
        if (prevDocId.isNotBlank() && prevDocId != cmd.documentId && prevSegments.isNotEmpty()) {
            val outgoingSeg = (activeSession?.activeSegmentIndex?.get() ?: activeSegmentIndex)
                .coerceIn(0, prevSegments.lastIndex)
            saveAnchorFor(prevDocId, prevSegments, outgoingSeg, 0)
            onPersistProgress(prevDocId, outgoingSeg, 0, prevSegments.size)
        }

        teardownActiveSession("prepare_new_document")
        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        _desiredPlayWhenReady.value = false

        currentDocumentId = cmd.documentId
        _activeDocumentId.value = cmd.documentId
        currentTitle = cmd.title
        _documentTitle.value = cmd.title
        currentCoverImagePath = cmd.coverImagePath
        _coverImagePath.value = cmd.coverImagePath
        currentContentRevision = cmd.contentRevision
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
        diagLog("prepare_doc id=${cmd.documentId} rev=${cmd.contentRevision} src=${cmd.source}")
    }

    private fun handlePrepareAndPlay(cmd: PlaybackCommand.PrepareAndPlay) {
        val shouldPlay = !cmd.onlyIfDesiredPlaying || _desiredPlayWhenReady.value
        handlePrepareDocument(
            PlaybackCommand.PrepareDocument(
                documentId = cmd.documentId,
                title = cmd.title,
                documentSegments = cmd.documentSegments,
                startIndex = cmd.startIndex,
                voice = cmd.voice,
                speed = cmd.speed,
                coverImagePath = cmd.coverImagePath,
                preserveIfActive = false,
                contentRevision = cmd.contentRevision,
                source = cmd.source
            )
        )
        if (shouldPlay && cmd.documentSegments.isNotEmpty()) {
            startFreshSession(cmd.startIndex, 0, cmd.source, reason = "prepare_and_play")
        } else {
            _desiredPlayWhenReady.value = false
            _playbackState.value = AudioPlaybackState.Paused(cmd.startIndex.coerceIn(0, maxOf(0, cmd.documentSegments.lastIndex)), 0L, 0L)
            diagLog("prepare_only_user_paused id=${cmd.documentId}")
        }
    }

    private fun handlePlay(cmd: PlaybackCommand.Play) {
        val snap = segments
        if (snap.isEmpty() || currentDocumentId.isBlank()) return

        // Idempotent explicit Play when NOT seeking and already playing/preparing this doc
        if (!cmd.isExplicitSeekOrPosition) {
            handleResume(cmd.source)
            return
        }

        val targetIndex = (cmd.startIndex ?: activeSegmentIndex).coerceIn(0, snap.lastIndex)
        startFreshSession(targetIndex, cmd.wordIndex, cmd.source, reason = "explicit_play_position")
    }

    private fun handlePause(reason: PauseReason, source: CommandSource) {
        lastPauseReason = reason
        val isSleepExpiry = reason == PauseReason.SLEEP_TIMER
        val alreadyNotPlaying = !isSleepExpiry && !_desiredPlayWhenReady.value &&
            (_playbackState.value is AudioPlaybackState.Paused ||
                _playbackState.value is AudioPlaybackState.Idle ||
                _playbackState.value is AudioPlaybackState.Stopped)

        _desiredPlayWhenReady.value = false
        if (isSleepExpiry) {
            seekDebounceJob?.cancel()
            pendingSeekSegment = null
            backgroundAudio?.onNarrationStopped()
            val session = activeSession
            val savedSeg = (session?.activeSegmentIndex?.get() ?: activeSegmentIndex)
                .coerceIn(0, maxOf(0, segments.lastIndex))
            activeSegmentIndex = savedSeg
            if (currentDocumentId.isNotBlank() && segments.isNotEmpty()) {
                saveAnchorFor(currentDocumentId, segments, savedSeg, session?.activeWordIndex?.get() ?: 0)
                onPersistProgress(currentDocumentId, savedSeg, session?.activeWordIndex?.get() ?: 0, segments.size)
            }
            teardownActiveSession("sleep_timer_expired")
            audioOutput.stopAll()
            _isBuffering.value = false
            _playbackState.value = AudioPlaybackState.Paused(savedSeg, _currentPositionMs.value, 0L)
            diagLog("sleep_timer_expired seg=$savedSeg")
            return
        }
        backgroundAudio?.onNarrationPaused()
        if (alreadyNotPlaying) {
            diagLog("pause_idempotent src=$source reason=$reason")
            return
        }

        val session = activeSession
        if (session != null && session.isOwned()) {
            val pausedAt = clockMs()
            session.setPaused(true, pausedAt)
            if (session.outputStarted.get()) {
                audioOutput.pauseStream(session.sessionId)
            }
            releaseWakeLockFor(session.sessionId)

            val savedSeg = session.activeSegmentIndex.get().coerceIn(0, maxOf(0, session.segments.lastIndex))
            activeSegmentIndex = savedSeg
            saveAnchorFor(session.documentId, session.segments, savedSeg, session.activeWordIndex.get())
            onPersistProgress(session.documentId, savedSeg, session.activeWordIndex.get(), session.segments.size)

            _isBuffering.value = false
            val curEntry = session.timeline.lastOrNull { it.segmentIndex == savedSeg }
            _playbackState.value = AudioPlaybackState.Paused(
                segmentIndex = savedSeg,
                positionMs = _currentPositionMs.value,
                totalDurationMs = curEntry?.spokenDurationMs ?: 0L
            )
            diagLog("warm_pause src=$source reason=$reason seg=$savedSeg outputStarted=${session.outputStarted.get()}")
        } else {
            val savedSeg = activeSegmentIndex.coerceIn(0, maxOf(0, segments.lastIndex))
            _isBuffering.value = false
            _playbackState.value = AudioPlaybackState.Paused(savedSeg, _currentPositionMs.value, 0L)
            diagLog("pause_no_session src=$source reason=$reason seg=$savedSeg")
        }
    }

    private fun handleResume(source: CommandSource) {
        val snap = segments
        if (snap.isEmpty() || currentDocumentId.isBlank()) return
        val startNs = if (enableAndroidHooks) SystemClock.elapsedRealtimeNanos() else 0L

        val session = activeSession
        // Check idempotent Play when already actively running/preparing the same session
        if (_desiredPlayWhenReady.value &&
            session != null &&
            session.isOwned() &&
            !session.paused.get() &&
            session.documentId == currentDocumentId &&
            session.contentRevision == currentContentRevision &&
            _playbackState.value !is AudioPlaybackState.Error &&
            _playbackState.value !is AudioPlaybackState.Completed
        ) {
            diagLog("play_idempotent src=$source")
            return
        }

        _desiredPlayWhenReady.value = true
        sleepTimer.clearScreenSleepOverride()
        applyEffectiveVolumes()
        backgroundAudio?.onNarrationPlaying()

        // Attempt WARM RESUME if retained session matches doc, revision, isn't evicted, and isn't errored/completed
        val now = clockMs()
        val withinRetainWindow = session != null && (session.pausedAtMs == 0L || (now - session.pausedAtMs) <= maxPausedRetainMs)
        val sameContent = session != null &&
            session.isOwned() &&
            session.documentId == currentDocumentId &&
            session.contentRevision == currentContentRevision &&
            _playbackState.value !is AudioPlaybackState.Error &&
            _playbackState.value !is AudioPlaybackState.Completed

        if (sameContent && withinRetainWindow && session != null) {
            // Case 1: Session paused while still initializing/preparing (before AudioTrack started)
            if (!session.outputStarted.get()) {
                acquireWakeLockFor(session.sessionId)
                session.setPaused(false)
                _isBuffering.value = true
                _playbackState.value = AudioPlaybackState.Preparing(message = "Preparing audio…")
                warmResumeCount++
                diagLog("warm_resume_pending_init src=$source")
                return
            }

            // Case 2: Session has live retained AudioTrack -> instant warm resume without prefill!
            if (audioOutput.isSessionTrackValid(session.sessionId) && audioOutput.resumeStream(session.sessionId)) {
                acquireWakeLockFor(session.sessionId)
                session.setPaused(false)
                val segIdx = session.activeSegmentIndex.get()
                val curEntry = session.timeline.lastOrNull { it.segmentIndex == segIdx }
                _isBuffering.value = false
                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = segIdx,
                    positionMs = _currentPositionMs.value,
                    totalDurationMs = curEntry?.spokenDurationMs ?: 0L
                )
                warmResumeCount++
                if (enableAndroidHooks) {
                    lastResumeLatencyMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L
                }
                diagLog("warm_resume src=$source latencyMs=$lastResumeLatencyMs seg=$segIdx")
                return
            }
        }

        // COLD RESUME FALLBACK (evicted, released track, new content revision, error, or completed)
        coldResumeCount++
        val resolvedIndex = if (_playbackState.value is AudioPlaybackState.Completed) {
            0
        } else {
            NarrationResumeResolver.resolveResumeIndex(
                anchor = resumeAnchors[currentDocumentId],
                fallbackIndex = activeSegmentIndex,
                segments = snap
            )
        }
        diagLog("cold_resume src=$source reason=session_unavailable_or_invalid seg=$resolvedIndex")
        startFreshSession(resolvedIndex, 0, source, reason = "cold_resume")
    }

    private fun handleTogglePlayPause(source: CommandSource) {
        // Toggle strictly against authoritative desired intent, not stale hardware state
        if (_desiredPlayWhenReady.value) {
            handlePause(PauseReason.EXPLICIT_USER, source)
        } else {
            handleResume(source)
        }
    }

    private fun handleStop(source: CommandSource) {
        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        _desiredPlayWhenReady.value = false
        val prevDocId = currentDocumentId
        val prevSegs = segments
        if (prevDocId.isNotBlank() && prevSegs.isNotEmpty()) {
            val savedSeg = (activeSession?.activeSegmentIndex?.get() ?: activeSegmentIndex)
                .coerceIn(0, prevSegs.lastIndex)
            saveAnchorFor(prevDocId, prevSegs, savedSeg, 0)
        }
        teardownActiveSession("explicit_stop_$source")
        audioOutput.stopAll()
        backgroundAudio?.onNarrationStopped()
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
        val shouldResume = _desiredPlayWhenReady.value || pendingSeekShouldResume
        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        pendingSeekShouldResume = false

        if (shouldResume) {
            startFreshSession(targetIndex, 0, CommandSource.UI, reason = "seek_play")
        } else {
            teardownActiveSession("seek_while_paused")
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
            pendingSeekShouldResume = _desiredPlayWhenReady.value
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
            s.notifyBufferConsumed()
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
        if (_desiredPlayWhenReady.value) {
            startFreshSession(activeSegmentIndex, 0, CommandSource.UI, reason = "voice_change_playing")
        } else {
            teardownActiveSession("voice_change_paused")
            if (currentDocumentId.isNotBlank() && segments.isNotEmpty()) {
                saveAnchorFor(currentDocumentId, segments, activeSegmentIndex, 0)
            }
        }
    }

    private fun handleStartPreview() {
        if (!isPreviewActive) {
            resumeDocAfterPreview = _desiredPlayWhenReady.value
            isPreviewActive = true
            backgroundAudio?.onPreviewStarted()
            if (resumeDocAfterPreview) {
                handlePause(PauseReason.EXPLICIT_USER, CommandSource.UI)
            }
        }
    }

    private fun handleStopPreview() {
        if (isPreviewActive) {
            isPreviewActive = false
            val shouldResume = resumeDocAfterPreview
            resumeDocAfterPreview = false
            backgroundAudio?.onPreviewEnded(shouldResume && segments.isNotEmpty())
            if (shouldResume && segments.isNotEmpty()) {
                handleResume(CommandSource.UI)
            }
        }
    }

    private fun handleRecoverDeadOutput(failedSessionId: Long, resumeSegmentIndex: Int) {
        val session = activeSession ?: return
        if (session.sessionId != failedSessionId || !session.isOwned()) return
        if (!_desiredPlayWhenReady.value || session.paused.get()) return

        if (!session.autoRecoveryAttempted) {
            diagLog("dead_output_auto_recovery seg=$resumeSegmentIndex")
            coldResumeCount++
            val newSession = startFreshSession(
                resumeSegmentIndex,
                0,
                CommandSource.SYSTEM,
                reason = "output_dead_recovery"
            )
            newSession?.autoRecoveryAttempted = true
        } else {
            _desiredPlayWhenReady.value = false
            teardownActiveSession("output_dead_terminal")
            _isBuffering.value = false
            _playbackState.value = AudioPlaybackState.Error("Audio output error. Tap Play to retry.")
        }
    }

    private fun startFreshSession(
        requestedIndex: Int,
        wordIndex: Int,
        source: CommandSource,
        reason: String
    ): PlaybackSession? {
        val snap = segments
        val docId = currentDocumentId
        if (snap.isEmpty() || docId.isBlank()) return null

        seekDebounceJob?.cancel()
        pendingSeekSegment = null
        isPreviewActive = false
        resumeDocAfterPreview = false
        _desiredPlayWhenReady.value = true
        sleepTimer.clearScreenSleepOverride()
        applyEffectiveVolumes()
        backgroundAudio?.onNarrationPlaying()

        val targetIndex = requestedIndex.coerceIn(0, snap.lastIndex)
        val seg = snap[targetIndex]
        val startChar = if (wordIndex > 0 && wordIndex in seg.wordTokens.indices) {
            (seg.wordTokens[wordIndex].startChar - seg.startCharOffset).coerceIn(0, seg.text.length)
        } else 0

        saveAnchorFor(docId, snap, targetIndex, wordIndex)
        teardownActiveSession(reason)

        val session = PlaybackSession(
            sessionId = nextSessionId.getAndIncrement(),
            documentId = docId,
            documentTitle = currentTitle,
            contentRevision = currentContentRevision,
            segments = snap,
            voice = currentVoice,
            sampleRate = SAMPLE_RATE,
            speed = currentSpeed,
            pitchSemitones = currentPitchSemitones,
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

        diagLog("session_start reason=$reason src=$source seg=$targetIndex")

        // Distinct initJob reference — NEVER overwritten by producerJob!
        session.initJob = workerScope.launch(cpuDispatcher) {
            launchSessionPipeline(session)
        }
        return session
    }

    private fun teardownActiveSession(reason: String) {
        val old = activeSession
        activeSession = null
        if (old != null) {
            old.shutdown()
            audioOutput.stopStream(old.sessionId)
            releaseWakeLockFor(old.sessionId)
            if (enableAndroidHooks && com.kokoro.reader.BuildConfig.DEBUG) {
                Log.d(TAG, "session_teardown sid=${old.sessionId} reason=$reason")
            }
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

    // --- Session-isolated pipeline ---

    private suspend fun launchSessionPipeline(session: PlaybackSession) {
        val skipCitations = try { skipCitationsProvider() } catch (_: Exception) { false }
        if (!isCurrentOwner(session)) return

        val speakableStart = NarrationResumeResolver.findNextSpeakableIndex(
            segments = session.segments,
            startIndex = session.startSegmentIndex,
            skipNumericCitations = skipCitations
        )
        if (speakableStart == null) {
            if (isCurrentOwner(session)) {
                _desiredPlayWhenReady.value = false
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
        if (isCurrentOwner(session)) {
            activeSegmentIndex = speakableStart
            activeWordIndex = 0
            saveAnchorFor(session.documentId, session.segments, speakableStart, 0)
            _currentActiveSegment.value = session.segments.getOrNull(speakableStart)
            _progressFraction.value = speakableStart.toFloat() / session.segments.size
        }

        if (!session.paused.get()) acquireWakeLockFor(session.sessionId)
        val playPressTimeMs = if (enableAndroidHooks) SystemClock.elapsedRealtime() else 0L

        // 1. Ensure Phonon is initialized once
        if (!ttsEngine.isInitialized()) {
            if (!isCurrentOwner(session)) {
                releaseWakeLockFor(session.sessionId)
                return
            }
            if (!session.paused.get()) {
                _playbackState.value = AudioPlaybackState.LoadingModel("Loading voice engine…")
                _isBuffering.value = true
            }
            val ok = ensureEngineInitialized()
            if (!ok || !isCurrentOwner(session)) {
                if (isCurrentOwner(session)) {
                    _desiredPlayWhenReady.value = false
                    _isBuffering.value = false
                    releaseWakeLockFor(session.sessionId)
                    _playbackState.value = AudioPlaybackState.Error("Voice engine failed to initialize. Tap Play to retry.")
                } else {
                    releaseWakeLockFor(session.sessionId)
                }
                return
            }
        }

        if (!isCurrentOwner(session)) {
            releaseWakeLockFor(session.sessionId)
            return
        }

        if (enableAndroidHooks) {
            onStartMediaService?.invoke() ?: ensureMediaServiceRunning()
        }

        if (!session.paused.get()) {
            _playbackState.value = AudioPlaybackState.Preparing(0, 1, 10, "Preparing audio…")
            _isBuffering.value = true
        }

        val targetPrefillSamples = if (session.speed >= 1.25f) HIGH_SPEED_PREFILL_SAMPLES else INITIAL_STARTUP_SAMPLES

        // Launch synthesis producer (separate job ref from initJob!)
        session.producerJob = workerScope.launch(cpuDispatcher) {
            runStreamingProducer(session, speakableStart, effectiveCharOffset, skipCitations)
        }

        // Wait for startup prefill (or Play Now), suspending immediately if user paused
        while (isCurrentOwner(session) &&
            !session.skipPrefillRequested.get() &&
            session.bufferedSamples.get() < targetPrefillSamples &&
            !session.producerFinished.get()
        ) {
            if (!session.awaitUnpausedOrCancelled()) {
                releaseWakeLockFor(session.sessionId)
                return
            }
            if (session.bufferedSamples.get() >= targetPrefillSamples || session.producerFinished.get()) break
            delay(25)
        }

        if (!isCurrentOwner(session)) {
            releaseWakeLockFor(session.sessionId)
            return
        }

        // Crucial: if user paused during initialization/preparation, wait cleanly until resumed!
        if (!session.awaitUnpausedOrCancelled() || !isCurrentOwner(session)) {
            releaseWakeLockFor(session.sessionId)
            return
        }

        if (!session.hasBufferedAudio() && session.producerFinished.get()) {
            _desiredPlayWhenReady.value = false
            _isBuffering.value = false
            releaseWakeLockFor(session.sessionId)
            if (_playbackState.value !is AudioPlaybackState.Error) {
                _playbackState.value = AudioPlaybackState.Completed
            }
            return
        }

        // Acquire session-owned AudioTrack (single retry on transient init failure)
        var started = audioOutput.startStreamingSession(session.sessionId, session.speed, session.pitchSemitones)
        if (!started && isCurrentOwner(session)) {
            delay(60)
            if (isCurrentOwner(session) && session.awaitUnpausedOrCancelled()) {
                started = audioOutput.startStreamingSession(session.sessionId, session.speed, session.pitchSemitones)
            }
        }
        if (!started) {
            if (isCurrentOwner(session)) {
                _desiredPlayWhenReady.value = false
                _isBuffering.value = false
                releaseWakeLockFor(session.sessionId)
                _playbackState.value = AudioPlaybackState.Error("Failed to initialize audio output. Tap Play to retry.")
            } else {
                releaseWakeLockFor(session.sessionId)
            }
            return
        }

        session.outputStarted.set(true)

        // Check if user paused while AudioTrack was being constructed
        if (session.paused.get() || !_desiredPlayWhenReady.value) {
            audioOutput.pauseStream(session.sessionId)
            releaseWakeLockFor(session.sessionId)
            // Keep session alive so subsequent Resume is an instant warm resume!
            session.consumerJob = workerScope.launch(ioDispatcher) { runStreamingConsumer(session) }
            session.trackerJob = workerScope.launch(cpuDispatcher) { runPlaybackTracker(session) }
            return
        }

        if (enableAndroidHooks) {
            val latencyMs = SystemClock.elapsedRealtime() - playPressTimeMs
            TtsDiagnosticsTracker.recordTimeToFirstAudible(latencyMs)
        }

        acquireWakeLockFor(session.sessionId)
        _isBuffering.value = false
        _playbackState.value = AudioPlaybackState.Playing(
            segmentIndex = session.activeSegmentIndex.get(),
            positionMs = 0L,
            totalDurationMs = 0L
        )

        session.consumerJob = workerScope.launch(ioDispatcher) { runStreamingConsumer(session) }
        session.trackerJob = workerScope.launch(cpuDispatcher) { runPlaybackTracker(session) }
    }

    private suspend fun runStreamingProducer(
        session: PlaybackSession,
        startIndex: Int,
        startCharOffset: Int,
        skipCitations: Boolean
    ) {
        try {
            var segIdx = startIndex
            while (segIdx < session.segments.size && isCurrentOwner(session)) {
                // Never synthesize past an active End-of-Chapter sleep timer boundary
                if (sleepTimer.shouldBlockSegmentForChapterEnd(segIdx)) break
                // Suspend cleanly (zero busy-waiting) when bounded look-ahead cap is full
                if (!session.awaitBufferRoom()) break
                if (!isCurrentOwner(session)) break

                val segment = session.segments[segIdx]
                val sourceText = if (segIdx == startIndex && startCharOffset > 0 && startCharOffset < segment.text.length) {
                    segment.text.substring(startCharOffset).trim()
                } else {
                    segment.text
                }
                val preparedText = TextNormalizer.normalize(sourceText, skipNumericCitations = skipCitations)
                if (!TextNormalizer.isSpeakable(preparedText)) {
                    session.enqueueUpcoming(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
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
                    if (!isCurrentOwner(session)) return@streamGenerate false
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
                        val totalBuffered = session.enqueueUpcoming(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                        if (isCurrentOwner(session)) {
                            _bufferedDurationSec.value = totalBuffered.toFloat() / session.sampleRate
                        }
                    }
                    true
                }

                if ((result.isFailure || producedSamples == 0) && isCurrentOwner(session)) {
                    delay(80)
                    if (isCurrentOwner(session)) {
                        trailingSilenceSamples = 0
                        producedSamples = 0
                        result = ttsEngine.streamGenerate(
                            text = preparedText,
                            voice = session.voice,
                            speed = 1.0f
                        ) { pcmFloat ->
                            if (!isCurrentOwner(session)) return@streamGenerate false
                            if (pcmFloat.isNotEmpty()) {
                                producedSamples += pcmFloat.size
                                session.sessionGeneratedSamples += pcmFloat.size
                                val totalBuffered = session.enqueueUpcoming(BufferedPcmChunk(segIdx, pcmFloat, isPause = false))
                                if (isCurrentOwner(session)) {
                                    _bufferedDurationSec.value = totalBuffered.toFloat() / session.sampleRate
                                }
                            }
                            true
                        }
                    }
                }

                if (!isCurrentOwner(session)) break

                if (result.isFailure || producedSamples == 0) {
                    val alphaCount = preparedText.count { it.isLetterOrDigit() }
                    if (alphaCount < 3) {
                        session.enqueueUpcoming(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                        segIdx++
                        continue
                    }
                    if (isCurrentOwner(session)) {
                        _desiredPlayWhenReady.value = false
                        session.setPaused(true, clockMs())
                        session.activeSegmentIndex.set(segIdx)
                        activeSegmentIndex = segIdx
                        saveAnchorFor(session.documentId, session.segments, segIdx, 0)
                        _isBuffering.value = false
                        releaseWakeLockFor(session.sessionId)
                        _playbackState.value = AudioPlaybackState.Error(
                            "Speech generation failed on passage ${segIdx + 1}. Tap Play to retry."
                        )
                    }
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
                    val targetPause = ((session.sampleRate * targetPauseMs) / 1000L).toInt()
                    val topUp = (targetPause - trailingSilenceSamples).coerceAtLeast(0)
                    val totalBuffered = session.enqueueUpcoming(
                        BufferedPcmChunk(segIdx, if (topUp > 0) FloatArray(topUp) else FloatArray(0), isPause = true)
                    )
                    if (isCurrentOwner(session)) {
                        _bufferedDurationSec.value = totalBuffered.toFloat() / session.sampleRate
                    }
                } else {
                    session.enqueueUpcoming(BufferedPcmChunk(segIdx, FloatArray(0), isPause = true))
                }
                segIdx++
            }
        } catch (_: CancellationException) {
            // Expected on permanent session shutdown
        } finally {
            session.producerFinished.set(true)
        }
    }

    private suspend fun runStreamingConsumer(session: PlaybackSession) {
        var currentTrackingSeg = -1
        var currentSegStartFrame = 0L
        var consecutiveZeros = 0

        try {
            while (isCurrentOwner(session)) {
                // Suspend cleanly with zero CPU usage while paused
                if (!session.awaitUnpausedOrCancelled()) return
                if (!isCurrentOwner(session)) return

                val resumedChunk = session.pendingChunk
                val chunk: BufferedPcmChunk
                var offset: Int
                if (resumedChunk != null) {
                    chunk = resumedChunk
                    offset = session.pendingChunkOffset
                    session.pendingChunk = null
                    session.pendingChunkOffset = 0
                } else {
                    val polled = session.pcmQueue.pollFirst()
                    if (polled == null) {
                        if (session.producerFinished.get()) {
                            val totalFrames = session.writtenFramesTotal.get()
                            while (isCurrentOwner(session) &&
                                audioOutput.getStreamPlaybackHeadFrames(session.sessionId) < totalFrames - 240
                            ) {
                                if (!session.awaitUnpausedOrCancelled()) return
                                delay(40)
                            }
                            if (isCurrentOwner(session) && session.isPlayingPermitted() &&
                                _playbackState.value !is AudioPlaybackState.Error
                            ) {
                                _desiredPlayWhenReady.value = false
                                audioOutput.stopStream(session.sessionId)
                                releaseWakeLockFor(session.sessionId)
                                _isBuffering.value = false
                                backgroundAudio?.onNarrationStopped()
                                sleepTimer.onDocumentCompleted()
                                _playbackState.value = AudioPlaybackState.Completed
                                onPersistProgress(
                                    session.documentId,
                                    session.segments.lastIndex,
                                    0,
                                    session.segments.size
                                )
                            }
                            return
                        } else {
                            val hwFrames = (session.writtenFramesTotal.get() - audioOutput.getStreamPlaybackHeadFrames(session.sessionId)).coerceAtLeast(0L)
                            if (hwFrames > 960L) {
                                delay(25)
                                continue
                            }
                            if (isCurrentOwner(session) && session.isPlayingPermitted() && !_isBuffering.value) {
                                session.sessionUnderruns++
                                _isBuffering.value = true
                                _playbackState.value = AudioPlaybackState.Buffering("Buffering narration…")
                            }
                            while (isCurrentOwner(session) &&
                                session.isPlayingPermitted() &&
                                !session.producerFinished.get() &&
                                session.bufferedSamples.get() < minOf(session.lowWatermarkSamples, INITIAL_STARTUP_SAMPLES.toLong())
                            ) {
                                delay(25)
                            }
                            if (isCurrentOwner(session) && session.isPlayingPermitted()) {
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
                    chunk = polled
                    offset = 0
                }

                // Write chunk (or remaining partial slice) while preserving unwritten tail on pause!
                var writtenTotal = 0
                if (chunk.samples.isNotEmpty()) {
                    while (offset < chunk.samples.size && isCurrentOwner(session)) {
                        if (session.paused.get()) {
                            // Preserve exact unwritten remainder for seamless warm resume
                            session.pendingChunk = chunk
                            session.pendingChunkOffset = offset
                            break
                        }
                        val slice = if (offset == 0) chunk.samples else chunk.samples.copyOfRange(offset, chunk.samples.size)
                        val written = audioOutput.writeStreamFloatPcm(session.sessionId, slice)
                        when {
                            written == AudioOutputPort.ERR_STALE_SESSION -> return
                            written == AudioOutputPort.ERR_PAUSED -> {
                                // Expected during warm pause — NEVER treat as dead output!
                                session.pendingChunk = chunk
                                session.pendingChunkOffset = offset
                                break
                            }
                            written > 0 -> {
                                consecutiveZeros = 0
                                offset += written
                                writtenTotal += written
                            }
                            written == 0 && session.paused.get() -> {
                                session.pendingChunk = chunk
                                session.pendingChunkOffset = offset
                                break
                            }
                            written == 0 && consecutiveZeros < MAX_CONSECUTIVE_ZERO_WRITES -> {
                                consecutiveZeros++
                                delay(10)
                            }
                            else -> {
                                if (session.paused.get()) {
                                    session.pendingChunk = chunk
                                    session.pendingChunkOffset = offset
                                    break
                                }
                                // True dead output -> ask actor for clean cold-resume (rebuilds timeline + track together)
                                commandChannel.trySend(
                                    PlaybackCommand.RecoverDeadOutput(
                                        failedSessionId = session.sessionId,
                                        resumeSegmentIndex = session.activeSegmentIndex.get()
                                    )
                                )
                                return
                            }
                        }
                    }
                }

                // Account only for actually written samples; keep unread remainder inside bufferedSamples
                if (writtenTotal > 0) {
                    val remaining = session.bufferedSamples.addAndGet(-writtenTotal.toLong()).coerceAtLeast(0L)
                    if (isCurrentOwner(session)) {
                        _bufferedDurationSec.value = remaining.toFloat() / session.sampleRate
                    }
                    session.notifyBufferConsumed()
                }

                // If paused mid-chunk, yield if actor hasn't flipped session.paused yet (prevents ERR_PAUSED spin!)
                if (session.pendingChunk != null) {
                    if (!session.paused.get()) {
                        delay(15)
                    }
                    if (!session.awaitUnpausedOrCancelled()) return
                    continue
                }

                if (!isCurrentOwner(session)) return

                session.retainPlayed(chunk)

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
                val spokenDurMs = ((spokenEnd - currentSegStartFrame).coerceAtLeast(0L) * 1000L) / session.sampleRate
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
            // Expected on permanent shutdown
        }
    }

    private suspend fun runPlaybackTracker(session: PlaybackSession) {
        try {
            while (isCurrentOwner(session)) {
                // Suspend cleanly with zero polling while paused!
                if (!session.awaitUnpausedOrCancelled()) return
                if (!_isBuffering.value && session.isPlayingPermitted()) {
                    val headFrame = audioOutput.getStreamPlaybackHeadFrames(session.sessionId)
                    val entry = session.timeline.lastOrNull { headFrame >= it.startFrame && headFrame < it.endFrame }
                        ?: session.timeline.lastOrNull { headFrame >= it.startFrame }

                    if (entry != null && isCurrentOwner(session) && session.isPlayingPermitted()) {
                        val prevSeg = session.activeSegmentIndex.get()
                        if (entry.segmentIndex != prevSeg) {
                            if (sleepTimer.onAudibleSegmentBoundary(prevSeg, entry.segmentIndex)) {
                                return
                            }
                            session.activeSegmentIndex.set(entry.segmentIndex)
                            session.activeWordIndex.set(-1)
                            activeSegmentIndex = entry.segmentIndex
                            activeWordIndex = -1
                            saveAnchorFor(session.documentId, session.segments, entry.segmentIndex, 0)
                            _progressFraction.value = entry.segmentIndex.toFloat() / session.segments.size
                            _currentActiveSegment.value = session.segments.getOrNull(entry.segmentIndex)
                            onPersistProgress(session.documentId, entry.segmentIndex, 0, session.segments.size)
                        }

                        val rawSegPosMs = (((headFrame - entry.startFrame).coerceAtLeast(0L)) * 1000L) / session.sampleRate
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
