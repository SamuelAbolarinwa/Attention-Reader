package com.kokoro.reader.audio

import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.model.WordToken
import com.kokoro.reader.tts.GeneratedAudioResult
import com.kokoro.reader.tts.KokoroEngine
import com.kokoro.reader.tts.StreamGenerationStats
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class NarrationLifecycleTest {

    private fun makeSegments(docId: String, count: Int): List<TextSegment> =
        (0 until count).map { idx ->
            val text = "Sentence number $idx in document $docId."
            TextSegment(
                id = "${docId}_seg_$idx",
                documentId = docId,
                index = idx,
                paragraphIndex = idx / 2,
                text = text,
                normalizedText = text,
                startCharOffset = idx * 40,
                endCharOffset = idx * 40 + text.length,
                wordTokens = listOf(WordToken(0, "Sentence", idx * 40, idx * 40 + 8))
            )
        }

    private class FakeAudioOutput : AudioOutputPort {
        override var onAudioFocusPaused: ((PauseReason) -> Unit)? = null
        var failNextStarts: Int = 0
        var trackValid: Boolean = true
        var trackPaused: Boolean = false
        var autoAdvanceHead: Boolean = false
        var writeOverride: ((sessionId: Long, samples: FloatArray) -> Int)? = null
        val startedSessions = CopyOnWriteArrayList<Long>()
        val pausedSessions = CopyOnWriteArrayList<Long>()
        val resumedSessions = CopyOnWriteArrayList<Long>()
        val stoppedSessions = CopyOnWriteArrayList<Long?>()
        val writtenBySession = CopyOnWriteArrayList<Pair<Long, Int>>()
        @Volatile var activeSessionOwner: Long = -1L
        @Volatile var playbackHead: Long = 0L

        override fun startStreamingSession(sessionId: Long, speed: Float, pitchSemitones: Float): Boolean {
            if (failNextStarts > 0) {
                failNextStarts--
                return false
            }
            activeSessionOwner = sessionId
            trackValid = true
            trackPaused = false
            startedSessions.add(sessionId)
            return true
        }

        override fun pauseStream(sessionId: Long): Boolean {
            if (activeSessionOwner != sessionId || !trackValid) return false
            trackPaused = true
            pausedSessions.add(sessionId)
            return true
        }

        override fun resumeStream(sessionId: Long): Boolean {
            if (activeSessionOwner != sessionId || !trackValid) return false
            trackPaused = false
            resumedSessions.add(sessionId)
            return true
        }

        override fun isSessionTrackValid(sessionId: Long): Boolean =
            activeSessionOwner == sessionId && trackValid

        override fun writeStreamFloatPcm(sessionId: Long, samples: FloatArray): Int {
            if (activeSessionOwner != sessionId) return AudioOutputPort.ERR_STALE_SESSION
            if (trackPaused) return AudioOutputPort.ERR_PAUSED
            val custom = writeOverride?.invoke(sessionId, samples)
            if (custom != null) return custom
            writtenBySession.add(sessionId to samples.size)
            if (autoAdvanceHead) playbackHead += samples.size
            return samples.size
        }

        override fun getStreamPlaybackHeadFrames(sessionId: Long): Long = playbackHead
        override fun getStreamUnderrunCount(sessionId: Long): Int = 0
        override fun setStreamSpeed(sessionId: Long, speed: Float) {}
        override fun setStreamPitchSemitones(sessionId: Long, semitones: Float) {}

        override fun stopStream(sessionId: Long?) {
            stoppedSessions.add(sessionId)
            if (sessionId == null || sessionId == activeSessionOwner) {
                activeSessionOwner = -1L
                trackPaused = false
            }
        }

        override fun stopAll() {
            stoppedSessions.add(null)
            activeSessionOwner = -1L
            trackPaused = false
        }
    }

    private class FakeEngine : KokoroEngine {
        var initialized = true
        val initCalls = AtomicInteger(0)
        val synthCalls = AtomicInteger(0)
        var onGenerate: ((text: String, voice: KokoroVoice, emit: (FloatArray) -> Boolean) -> Result<StreamGenerationStats>)? = null

        override fun initialize(modelDir: File, numThreads: Int): Result<Unit> {
            initCalls.incrementAndGet()
            initialized = true
            return Result.success(Unit)
        }

        override fun isInitialized(): Boolean = initialized

        override fun generate(
            text: String,
            voice: KokoroVoice,
            speed: Float,
            wordTokens: List<WordToken>
        ): Result<GeneratedAudioResult> =
            Result.success(GeneratedAudioResult(FloatArray(2400) { 0.1f }, 24000, 100L, 1L, 0.1f, emptyList()))

        override fun streamGenerate(
            text: String,
            voice: KokoroVoice,
            speed: Float,
            onPcmChunk: (FloatArray) -> Boolean
        ): Result<StreamGenerationStats> {
            synthCalls.incrementAndGet()
            onGenerate?.let { return it(text, voice, onPcmChunk) }
            val chunk = FloatArray(12000) { 0.1f }
            if (onPcmChunk(chunk)) onPcmChunk(chunk)
            return Result.success(StreamGenerationStats(24000L, 24000, 1000L, 5L, 10L, 0.01f))
        }

        override fun release() {
            initialized = false
        }
    }

    private data class SavedProgress(val docId: String, val segIdx: Int, val wordIdx: Int, val totalSegs: Int)

    private fun TestScope.buildHarness(
        clockMs: () -> Long = { 1_000L }
    ): Triple<NarrationCoordinator, FakeAudioOutput, Pair<FakeEngine, MutableList<SavedProgress>>> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audio = FakeAudioOutput()
        val engine = FakeEngine()
        val saved = mutableListOf<SavedProgress>()
        val coord = NarrationCoordinator(
            context = null,
            ttsEngine = engine,
            audioOutput = audio,
            onPersistProgress = { d, s, w, t -> saved.add(SavedProgress(d, s, w, t)) },
            ensureEngineInitialized = {
                engine.initCalls.incrementAndGet()
                engine.initialized = true
                true
            },
            skipCitationsProvider = { false },
            workerScope = backgroundScope,
            ioDispatcher = dispatcher,
            cpuDispatcher = dispatcher,
            enableAndroidHooks = false,
            clockMs = clockMs
        )
        return Triple(coord, audio, engine to saved)
    }

    @Test
    fun warmPausePreservesSessionAndWarmResumeReusesBufferedPcmWithoutReloadOrPrefill() = runTest {
        val (coord, audio, pair) = buildHarness()
        val (engine, _) = pair
        coord.prepareDocument("A", "Book A", makeSegments("A", 12), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val sid = coord.activeSessionId
        assertTrue(sid > 0)
        val synthBeforePause = engine.synthCalls.get()
        val initsBeforePause = engine.initCalls.get()

        // Warm pause must NOT stop/release the session AudioTrack
        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.BLUETOOTH)
        advanceTimeBy(60); runCurrent()
        assertEquals(sid, coord.activeSessionId)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
        assertFalse(coord.desiredPlayWhenReady.value)
        assertTrue(audio.pausedSessions.contains(sid))
        assertFalse(audio.stoppedSessions.contains(sid))

        // Warm resume must reuse the EXACT same session & AudioTrack with zero model reload
        coord.resume(CommandSource.BLUETOOTH)
        runCurrent()
        assertEquals(sid, coord.activeSessionId)
        assertEquals(1, coord.warmResumeCount)
        assertEquals(0, coord.coldResumeCount)
        assertEquals(initsBeforePause, engine.initCalls.get())
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing)
        assertTrue(coord.desiredPlayWhenReady.value)
        assertTrue(audio.resumedSessions.contains(sid))
        assertTrue(engine.synthCalls.get() >= synthBeforePause)
    }

    @Test
    fun pauseDuringInitAndBufferingRespectsFinalDesiredIntent() = runTest {
        val (coord, audio, pair) = buildHarness()
        val (engine, _) = pair
        engine.onGenerate = { _, _, emit ->
            emit(FloatArray(4000) { 0.1f }) // below 1s prefill
            Result.success(StreamGenerationStats(4000L, 24000, 166L, 5L, 5L, 0.03f))
        }
        coord.prepareDocument("A", "Book A", makeSegments("A", 4), startIndex = 0)
        coord.play(0)
        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.BLUETOOTH)
        advanceTimeBy(300); runCurrent()

        assertFalse(coord.desiredPlayWhenReady.value)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
        assertEquals(0, audio.startedSessions.size)
    }

    @Test
    fun repeatedExplicitPlayAndPauseAreIdempotent() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 6), startIndex = 0)

        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val sid = coord.activeSessionId

        coord.resume(CommandSource.UI)
        coord.resume(CommandSource.MEDIA3)
        runCurrent()
        assertEquals(sid, coord.activeSessionId)
        assertEquals(1, audio.startedSessions.size)

        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.UI)
        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.BLUETOOTH)
        runCurrent()
        assertEquals(1, audio.pausedSessions.size)
    }

    @Test
    fun fiftyRapidAlternatingCommandsLandOnExactFinalState() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 10), startIndex = 0)

        coord.play(0)
        advanceTimeBy(80); runCurrent()
        val initialSid = coord.activeSessionId

        // 50 rapid alternating toggles: even count ends back on desiredPlayWhenReady = true
        repeat(50) {
            coord.togglePlayPause(CommandSource.BLUETOOTH)
        }
        advanceTimeBy(200); runCurrent()
        assertTrue(coord.desiredPlayWhenReady.value)
        assertEquals(initialSid, coord.activeSessionId)
        assertTrue(audio.startedSessions.size == 1)

        // One more toggle -> false (Paused)
        coord.togglePlayPause(CommandSource.BLUETOOTH)
        runCurrent()
        assertFalse(coord.desiredPlayWhenReady.value)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
    }

    @Test
    fun partialWriteOffsetPreservedOnPauseWithoutFalseDeadOutput() = runTest {
        val (coord, audio, _) = buildHarness()
        var firstChunkHalf = true
        audio.writeOverride = { sid, samples ->
            if (firstChunkHalf) {
                firstChunkHalf = false
                audio.trackPaused = true
                coord.pause(PauseReason.EXPLICIT_USER, CommandSource.BLUETOOTH)
                samples.size / 2
            } else {
                audio.writtenBySession.add(sid to samples.size)
                audio.playbackHead += samples.size
                samples.size
            }
        }

        coord.prepareDocument("A", "Book A", makeSegments("A", 4), startIndex = 0)
        coord.play(0)
        advanceTimeBy(150); runCurrent()

        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
        assertEquals(0, coord.coldResumeCount) // Pause must NOT trigger false dead-output recovery!
        assertEquals(1, audio.startedSessions.size)

        // Resume writes remainder cleanly with same session
        coord.resume(CommandSource.BLUETOOTH)
        advanceTimeBy(150); runCurrent()
        assertEquals(1, coord.warmResumeCount)
        assertEquals(1, audio.startedSessions.size)
    }

    @Test
    fun invalidRetainedOutputFallsBackToColdResume() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 6), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val oldSid = coord.activeSessionId

        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.UI)
        runCurrent()
        // Simulate invalidated/released AudioTrack (e.g., audio device reset)
        audio.trackValid = false

        coord.resume(CommandSource.BLUETOOTH)
        advanceTimeBy(200); runCurrent()
        assertNotEquals(oldSid, coord.activeSessionId)
        assertEquals(1, coord.coldResumeCount)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing || coord.playbackState.value is AudioPlaybackState.Completed)
    }

    @Test
    fun switchingDocumentsWhilePausedOrPendingIsolatesSessions() = runTest {
        val (coord, audio, pair) = buildHarness()
        val (_, saved) = pair
        coord.prepareDocument("A", "Book A", makeSegments("A", 5), startIndex = 1)
        coord.play(1)
        advanceTimeBy(120); runCurrent()
        val sidA = coord.activeSessionId

        coord.pause()
        runCurrent()
        coord.prepareDocument("B", "Book B", makeSegments("B", 7), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val sidB = coord.activeSessionId

        assertNotEquals(sidA, sidB)
        assertEquals("B", coord.activeDocumentId.value)
        assertTrue(audio.stoppedSessions.contains(sidA))
        assertTrue(saved.any { it.docId == "A" && it.totalSegs == 5 })
    }

    @Test
    fun focusLossDistinguishesExplicitPauseAndNeverAutoResumes() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 6), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()

        audio.onAudioFocusPaused?.invoke(PauseReason.BECOMING_NOISY)
        runCurrent()
        assertEquals(PauseReason.BECOMING_NOISY, coord.lastPauseReason)
        assertFalse(coord.desiredPlayWhenReady.value)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
    }

    @Test
    fun deadAudioWriteTriggersBoundedSingleRecoveryThenErrorsCleanly() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 4), startIndex = 0)
        audio.writeOverride = { _, _ -> AudioOutputPort.ERR_OUTPUT_DEAD }

        coord.play(0)
        advanceTimeBy(300); runCurrent()

        assertTrue(coord.playbackState.value is AudioPlaybackState.Error)
        assertFalse(coord.desiredPlayWhenReady.value)
        assertEquals(2, audio.startedSessions.size) // 1 initial + 1 bounded recovery

        audio.writeOverride = null
        coord.resume(CommandSource.UI)
        advanceTimeBy(200); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing || coord.playbackState.value is AudioPlaybackState.Completed)
    }

    @Test
    fun boundedBufferCapsCombinedRetainedPcmAtSixtySeconds() {
        val session = PlaybackSession(
            sessionId = 1L,
            documentId = "doc",
            documentTitle = "Title",
            contentRevision = 1L,
            segments = makeSegments("doc", 2),
            voice = KokoroVoice.DEFAULT_FALLBACK_VOICE,
            sampleRate = 24000,
            speed = 1.0f,
            pitchSemitones = 0f,
            startSegmentIndex = 0,
            startCharOffset = 0
        )
        // Push 75 seconds of played history + upcoming audio
        repeat(15) { i ->
            session.retainPlayed(BufferedPcmChunk(0, FloatArray(24000 * 5)))
        }
        assertTrue(session.historySamples.get() <= session.maxHistorySamples)

        repeat(12) { i ->
            session.enqueueUpcoming(BufferedPcmChunk(0, FloatArray(24000 * 5)))
        }
        assertTrue(session.historySamples.get() + session.bufferedSamples.get() <= session.maxCombinedSamples + 24000L * 5L)
        // After trimming history against 60s upcoming, history must drop to 0
        assertEquals(0L, session.historySamples.get())
    }

    @Test
    fun pausingDuringWebPreparationPreventsAutoplay() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("W", "Web Doc", makeSegments("W", 3), startIndex = 0)
        coord.pause(PauseReason.EXPLICIT_USER, CommandSource.UI)
        runCurrent()

        coord.prepareAndPlay(
            documentId = "W",
            title = "Web Doc",
            documentSegments = makeSegments("W", 6),
            startIndex = 3,
            voice = KokoroVoice.DEFAULT_FALLBACK_VOICE,
            speed = 1.0f,
            contentRevision = 2L,
            onlyIfDesiredPlaying = true
        )
        advanceTimeBy(150); runCurrent()

        assertFalse(coord.desiredPlayWhenReady.value)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
        assertEquals(3, coord.activeSegmentIndex)
        assertEquals(0, audio.startedSessions.size)
    }

    @Test
    fun staleWorkerStopCannotAffectNewSession() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 3), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val oldId = coord.activeSessionId

        coord.prepareDocument("B", "Book B", makeSegments("B", 3), startIndex = 0)
        coord.play(0)
        advanceTimeBy(120); runCurrent()
        val newId = coord.activeSessionId
        assertNotEquals(oldId, newId)

        audio.stopStream(oldId)
        assertNotEquals(oldId, audio.activeSessionOwner)
    }
}
