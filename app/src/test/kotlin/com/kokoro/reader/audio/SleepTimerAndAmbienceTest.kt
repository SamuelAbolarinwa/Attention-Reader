package com.kokoro.reader.audio

import com.kokoro.reader.ui.components.READING_FONT_OPTIONS
import com.kokoro.reader.ui.components.normalizeFontId
import com.kokoro.reader.ui.components.resolveFontLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerAndAmbienceTest {

    @Test
    fun durationTimerFadesAndExpiresDeterministically() {
        var nowMs = 1_000L
        var expiredCount = 0
        var lastAllowSleep = false
        val gains = mutableListOf<Float>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())

        val timer = SleepTimerManager(
            scope = scope,
            clockMs = { nowMs },
            fadeDurationMs = 15_000L,
            onFadeChanged = { gains.add(it) },
            onTimerExpired = { allowSleep ->
                expiredCount++
                lastAllowSleep = allowSleep
            }
        )
        timer.fadeOutEnabled = true
        timer.allowScreenSleepOnExpire = true

        timer.startDurationMs(60_000L)
        assertTrue(timer.state.value.isActive)

        // Halfway through: no fade yet
        nowMs += 30_000L
        assertTrue(timer.tick(nowMs))
        assertFalse(timer.state.value.isFadingOut)
        assertEquals(1.0f, timer.state.value.fadeMultiplier, 0.001f)

        // Inside final 15s window: fade active (halfway -> ~0.5)
        nowMs += 22_500L
        assertTrue(timer.tick(nowMs))
        assertTrue(timer.state.value.isFadingOut)
        assertEquals(0.5f, timer.state.value.fadeMultiplier, 0.02f)

        // At expiration: timer stops, allowScreenSleepOverride set, gain restored to 1.0 for next play
        nowMs += 7_500L
        assertFalse(timer.tick(nowMs))
        assertFalse(timer.state.value.isActive)
        assertEquals(1, expiredCount)
        assertTrue(lastAllowSleep)
        assertTrue(timer.state.value.allowScreenSleepOverride)
        assertEquals(1.0f, gains.last(), 0.001f)

        // Next intentional reading session clears override
        timer.clearScreenSleepOverride()
        assertFalse(timer.state.value.allowScreenSleepOverride)
    }

    @Test
    fun extendAndCancelWorkProperly() {
        var nowMs = 0L
        var expired = false
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val timer = SleepTimerManager(
            scope = scope,
            clockMs = { nowMs },
            fadeDurationMs = 15_000L,
            onTimerExpired = { expired = true }
        )

        timer.startDurationMinutes(1)
        timer.extendByMinutes(5)
        assertEquals(6 * 60_000L, timer.state.value.remainingMs)

        nowMs += 60_000L
        assertTrue(timer.tick(nowMs))
        assertFalse(expired)

        timer.cancel()
        assertFalse(timer.state.value.isActive)
        assertFalse(timer.tick(nowMs + 10 * 60_000L))
        assertFalse(expired)
    }

    @Test
    fun endOfChapterBlocksNextChapterAndExpiresAtAudibleBoundary() {
        var expired = false
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val timer = SleepTimerManager(
            scope = scope,
            clockMs = { 0L },
            onTimerExpired = { expired = true }
        )

        timer.startEndOfChapter(chapterEndSegmentIndex = 12, chapterTitle = "Chapter 1")
        assertFalse(timer.shouldBlockSegmentForChapterEnd(12))
        assertTrue(timer.shouldBlockSegmentForChapterEnd(13))

        assertFalse(timer.onAudibleSegmentBoundary(completedSegmentIndex = 10, nextSegmentIndex = 11))
        assertFalse(expired)

        assertTrue(timer.onAudibleSegmentBoundary(completedSegmentIndex = 12, nextSegmentIndex = 13))
        assertTrue(expired)
        assertFalse(timer.state.value.isActive)
    }

    @Test
    fun endOfDocumentExpiresOnlyOnCompletion() {
        var expired = false
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val timer = SleepTimerManager(
            scope = scope,
            clockMs = { 0L },
            onTimerExpired = { expired = true }
        )

        timer.startEndOfDocument()
        assertFalse(timer.onAudibleSegmentBoundary(10, 11))
        assertFalse(expired)
        assertTrue(timer.onDocumentCompleted())
        assertTrue(expired)
    }

    @Test
    fun backgroundAudioControllerFollowsNarrationPreviewAndIndependentFade() {
        val bg = BackgroundAudioStateController()
        // Disabled by default
        assertEquals(BackgroundSoundMode.OFF, bg.mode)
        assertEquals(0.15f, bg.userVolume, 0.001f)
        assertFalse(bg.shouldPlayNow())

        bg.setNarrationActive(true)
        assertFalse(bg.shouldPlayNow()) // Still OFF

        bg.updateMode(BackgroundSoundMode.RAIN)
        assertTrue(bg.shouldPlayNow())

        // Preview suspends ambience without changing user mode/volume
        bg.setPreviewSuspended(true)
        assertFalse(bg.shouldPlayNow())
        bg.setPreviewSuspended(false)
        assertTrue(bg.shouldPlayNow())

        // Repeated pause/resume
        bg.setNarrationActive(false)
        assertFalse(bg.shouldPlayNow())
        bg.setNarrationActive(true)
        assertTrue(bg.shouldPlayNow())

        // Sleep fade multiplies user volume without mutating it
        bg.updateUserVolume(0.40f)
        bg.updateFadeMultiplier(0.25f)
        assertEquals(0.10f, bg.effectiveGain(), 0.001f)
        assertEquals(0.40f, bg.userVolume, 0.001f)
        bg.updateFadeMultiplier(1.0f)
        assertEquals(0.40f, bg.effectiveGain(), 0.001f)
    }

    @Test
    fun fontIdsNormalizeAndResolveLabelsAccurately() {
        assertEquals(6, READING_FONT_OPTIONS.size)
        assertEquals("SOURCE_SERIF", normalizeFontId("SERIF"))
        assertEquals("SOURCE_SERIF", normalizeFontId("SOURCE_SERIF_4"))
        assertEquals("JETBRAINS_MONO", normalizeFontId("MONO"))
        assertEquals("LITERATA", normalizeFontId("LITERATA"))
        assertEquals("ATKINSON", normalizeFontId("ATKINSON_HYPERLEGIBLE"))
        assertEquals("ROBOTO", normalizeFontId("ROBOTO"))
        assertEquals("SANS", normalizeFontId("UNKNOWN"))
        assertEquals("Source Serif 4", resolveFontLabel("SERIF"))
        assertEquals("JetBrains Mono", resolveFontLabel("MONO"))
    }
}
