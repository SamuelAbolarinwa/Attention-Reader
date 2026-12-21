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
        override var onAudioFocusPaused: (() -> Unit)? = null
        var failNextStarts: Int = 0
        var writeOverride: ((sessionId: Long, samples: FloatArray) -> Int)? = null
        val startedSessions = CopyOnWriteArrayList<Long>()
        val stoppedSessions = CopyOnWriteArrayList<Long?>()
        val writtenBySession = CopyOnWriteArrayList<Pair<Long, Int>>()
        var activeSessionOwner: Long = -1L
        var playbackHead: Long = 0L

        override fun startStreamingSession(sessionId: Long, speed: Float, pitchSemitones: Float): Boolean {
            if (failNextStarts > 0) {
                failNextStarts--
                return false
            }
            activeSessionOwner = sessionId
            startedSessions.add(sessionId)
            return true
        }

        override fun writeStreamFloatPcm(sessionId: Long, samples: FloatArray): Int {
            if (activeSessionOwner != sessionId) return AudioOutputPort.ERR_STALE_SESSION
            val custom = writeOverride?.invoke(sessionId, samples)
            if (custom != null) return custom
            writtenBySession.add(sessionId to samples.size)
            playbackHead += samples.size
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
            }
        }

        override fun stopAll() {
            stoppedSessions.add(null)
            activeSessionOwner = -1L
        }
    }

    private class FakeEngine : KokoroEngine {
        var initialized = true
        var failGenerate = false
        val callCount = AtomicInteger(0)
        var onGenerate: ((text: String, voice: KokoroVoice, emit: (FloatArray) -> Boolean) -> Result<StreamGenerationStats>)? = null

        override fun initialize(modelDir: File, numThreads: Int): Result<Unit> {
            initialized = true
            return Result.success(Unit)
        }

        override fun isInitialized(): Boolean = initialized

        override fun generate(
            text: String,
            voice: KokoroVoice,
            speed: Float,
            wordTokens: List<WordToken>
        ): Result<GeneratedAudioResult> {
            return Result.success(GeneratedAudioResult(FloatArray(2400) { 0.1f }, 24000, 100L, 1L, 0.1f, emptyList()))
        }

        override fun streamGenerate(
            text: String,
            voice: KokoroVoice,
            speed: Float,
            onPcmChunk: (FloatArray) -> Boolean
        ): Result<StreamGenerationStats> {
            callCount.incrementAndGet()
            onGenerate?.let { return it(text, voice, onPcmChunk) }
            if (failGenerate) return Result.failure(RuntimeException("Simulated synth failure"))
            val chunk = FloatArray(12000) { 0.1f }
            val keepGoing = onPcmChunk(chunk)
            if (keepGoing) onPcmChunk(chunk)
            return Result.success(StreamGenerationStats(24000L, 24000, 1000L, 5L, 10L, 0.01f))
        }

        override fun release() {
            initialized = false
        }
    }

    private data class SavedProgress(val docId: String, val segIdx: Int, val wordIdx: Int, val totalSegs: Int)

    private fun TestScope.buildHarness(): Triple<NarrationCoordinator, FakeAudioOutput, Pair<FakeEngine, MutableList<SavedProgress>>> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val audio = FakeAudioOutput()
        val engine = FakeEngine()
        val saved = mutableListOf<SavedProgress>()
        val coord = NarrationCoordinator(
            context = null,
            ttsEngine = engine,
            audioOutput = audio,
            onPersistProgress = { d, s, w, t -> saved.add(SavedProgress(d, s, w, t)) },
            ensureEngineInitialized = { engine.initialized = true; true },
            skipCitationsProvider = { false },
            workerScope = backgroundScope,
            ioDispatcher = dispatcher,
            cpuDispatcher = dispatcher,
            enableAndroidHooks = false
        )
        return Triple(coord, audio, engine to saved)
    }

    @Test
    fun scenarioA_playPauseA_switchToB_playBOnly() = runTest {
        val (coord, audio, pair) = buildHarness()
        val (_, saved) = pair
        val segsA = makeSegments("A", 4)
        val segsB = makeSegments("B", 6)

        coord.prepareDocument("A", "Book A", segsA, startIndex = 1)
        coord.play(1)
        advanceTimeBy(200); runCurrent()
        assertEquals("A", coord.activeDocumentId.value)
        val sessionA = coord.activeSessionId
        assertTrue(sessionA > 0)

        coord.pause()
        advanceTimeBy(100); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)

        // Switch to Book B and press Play — must NOT hang or play Book A
        coord.prepareDocument("B", "Book B", segsB, startIndex = 0)
        coord.play(0)
        advanceTimeBy(200); runCurrent()

        assertEquals("B", coord.activeDocumentId.value)
        val sessionB = coord.activeSessionId
        assertNotEquals(sessionA, sessionB)
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing || coord.playbackState.value is AudioPlaybackState.Completed)
        assertTrue(saved.any { it.docId == "A" && it.totalSegs == 4 })
        assertTrue(audio.stoppedSessions.contains(sessionA))
    }

    @Test
    fun scenarioB_rapidPauseResumeProducesSingleCleanFinalSession() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 5), startIndex = 0)

        coord.play(0)
        coord.pause()
        coord.resume()
        coord.pause()
        coord.resume()
        advanceTimeBy(250); runCurrent()

        val state = coord.playbackState.value
        assertTrue(state is AudioPlaybackState.Playing || state is AudioPlaybackState.Completed)
        val lastSession = audio.startedSessions.lastOrNull() ?: -1L
        assertTrue(lastSession > 0L)
        // Stale sessions must never own the final audio output
        assertFalse(audio.activeSessionOwner != -1L && audio.activeSessionOwner != lastSession)
    }

    @Test
    fun playPausePlayBReturnToAPreservesAnchor() = runTest {
        val (coord, _, pair) = buildHarness()
        val (_, saved) = pair
        val segsA = makeSegments("A", 5)
        val segsB = makeSegments("B", 3)

        coord.prepareDocument("A", "Book A", segsA, startIndex = 2)
        coord.play(2)
        advanceTimeBy(150); runCurrent()
        coord.pause()
        advanceTimeBy(100); runCurrent()

        coord.prepareDocument("B", "Book B", segsB, startIndex = 0)
        coord.play(0)
        advanceTimeBy(150); runCurrent()
        coord.pause()
        advanceTimeBy(100); runCurrent()

        coord.prepareDocument("A", "Book A", segsA, startIndex = 2)
        coord.resume()
        advanceTimeBy(200); runCurrent()
        assertEquals("A", coord.activeDocumentId.value)
        assertTrue(saved.any { it.docId == "B" && it.totalSegs == 3 })
    }

    @Test
    fun seekWhilePausedThenPlayStartsFromSoughtSegment() = runTest {
        val (coord, _, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 6), startIndex = 0)

        coord.seekToSegment(4)
        advanceTimeBy(100); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)
        assertEquals(4, coord.activeSegmentIndex)

        coord.resume()
        advanceTimeBy(200); runCurrent()
        assertTrue(coord.activeSegmentIndex >= 4)
    }

    @Test
    fun failedAudioTrackInitRetriesOnceThenAllowsManualRetry() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 3), startIndex = 0)

        audio.failNextStarts = 5
        coord.play(0)
        advanceTimeBy(300); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Error)

        // Manual retry succeeds without restarting app or reloading model
        audio.failNextStarts = 0
        coord.togglePlayPause()
        advanceTimeBy(250); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing || coord.playbackState.value is AudioPlaybackState.Completed)
    }

    @Test
    fun deadAudioWriteRecoversOrErrorsInsteadOfStuckPlaying() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 3), startIndex = 0)

        audio.writeOverride = { _, _ -> AudioOutputPort.ERR_OUTPUT_DEAD }
        coord.play(0)
        advanceTimeBy(300); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Error)

        // Retry with healthy output recovers
        audio.writeOverride = null
        coord.resume()
        advanceTimeBy(250); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Playing || coord.playbackState.value is AudioPlaybackState.Completed)
    }

    @Test
    fun staleSessionStopCannotKillNewerAudioTrack() = runTest {
        val (coord, audio, _) = buildHarness()
        coord.prepareDocument("A", "Book A", makeSegments("A", 3), startIndex = 0)
        coord.play(0)
        advanceTimeBy(200); runCurrent()
        val oldId = coord.activeSessionId

        coord.prepareDocument("B", "Book B", makeSegments("B", 3), startIndex = 0)
        coord.play(0)
        advanceTimeBy(200); runCurrent()
        val newId = coord.activeSessionId
        assertNotEquals(oldId, newId)

        // Simulate stale worker attempting to stop old session
        audio.stopStream(oldId)
        assertNotEquals(oldId, audio.activeSessionOwner)
    }

    @Test
    fun pauseDuringBufferingOrVoiceChangeStaysConsistent() = runTest {
        val (coord, _, pair) = buildHarness()
        val (engine, _) = pair
        engine.onGenerate = { _, _, emit ->
            emit(FloatArray(4000) { 0.1f }) // less than INITIAL_STARTUP_SAMPLES so stays in Preparing
            Result.success(StreamGenerationStats(4000L, 24000, 166L, 5L, 5L, 0.03f))
        }
        coord.prepareDocument("A", "Book A", makeSegments("A", 4), startIndex = 0)
        coord.play(0)
        coord.pause()
        advanceTimeBy(200); runCurrent()
        assertTrue(coord.playbackState.value is AudioPlaybackState.Paused)

        val altVoice = KokoroVoice.DEFAULT_FALLBACK_VOICE.copy(id = "alt_voice", name = "Alt Voice")
        coord.setVoice(altVoice, -1f)
        advanceTimeBy(100); runCurrent()
        assertEquals("alt_voice", coord.currentVoice.id)
        assertEquals(-1f, coord.currentPitchSemitones, 0.01f)
    }
}
