package com.kokoro.reader.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed class SleepTimerMode {
    data object Off : SleepTimerMode()
    data class Duration(val targetElapsedMs: Long, val totalDurationMs: Long) : SleepTimerMode()
    data class EndOfChapter(val chapterEndSegmentIndex: Int, val chapterTitle: String) : SleepTimerMode()
    data object EndOfDocument : SleepTimerMode()
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.Off,
    val remainingMs: Long = 0L,
    val isFadingOut: Boolean = false,
    val fadeMultiplier: Float = 1.0f,
    val allowScreenSleepOverride: Boolean = false,
    val lastExpiredAtMs: Long = 0L
) {
    val isActive: Boolean get() = mode !is SleepTimerMode.Off

    fun formattedRemaining(): String = when (val m = mode) {
        is SleepTimerMode.Off -> ""
        is SleepTimerMode.EndOfChapter -> "Ch. end"
        is SleepTimerMode.EndOfDocument -> "Doc end"
        is SleepTimerMode.Duration -> {
            val totalSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            if (mins >= 60L) {
                val hrs = mins / 60L
                val remM = mins % 60L
                "%d:%02d:%02d".format(hrs, remM, secs)
            } else {
                "%d:%02d".format(mins, secs)
            }
        }
    }
}

/**
 * Service/coordinator-owned sleep timer driven by a monotonic clock so it survives
 * UI destruction, rotation, minimizing, Bluetooth sessions, and speed changes.
 */
class SleepTimerManager(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val fadeDurationMs: Long = DEFAULT_FADE_DURATION_MS,
    private val onFadeChanged: (Float) -> Unit = {},
    private val onTimerExpired: (allowScreenSleep: Boolean) -> Unit = {}
) {
    companion object {
        const val DEFAULT_FADE_DURATION_MS = 15_000L
        val PRESET_MINUTES = listOf(5, 10, 15, 20, 30, 45, 60, 90)
    }

    private val _state = MutableStateFlow(SleepTimerState())
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    @Volatile var fadeOutEnabled: Boolean = true
    @Volatile var allowScreenSleepOnExpire: Boolean = true

    private var tickerJob: Job? = null

    fun startDurationMinutes(minutes: Int) {
        val safeMinutes = minutes.coerceIn(1, 720)
        startDurationMs(safeMinutes * 60_000L)
    }

    fun startDurationMs(durationMs: Long) {
        if (durationMs <= 0L) return
        tickerJob?.cancel()
        val now = clockMs()
        val target = now + durationMs
        onFadeChanged(1.0f)
        _state.value = SleepTimerState(
            mode = SleepTimerMode.Duration(targetElapsedMs = target, totalDurationMs = durationMs),
            remainingMs = durationMs,
            isFadingOut = false,
            fadeMultiplier = 1.0f,
            allowScreenSleepOverride = false
        )
        tickerJob = scope.launch {
            while (true) {
                if (!tick(clockMs())) break
                delay(250L)
            }
        }
    }

    fun startEndOfChapter(chapterEndSegmentIndex: Int, chapterTitle: String = "") {
        tickerJob?.cancel()
        onFadeChanged(1.0f)
        _state.value = SleepTimerState(
            mode = SleepTimerMode.EndOfChapter(chapterEndSegmentIndex, chapterTitle),
            remainingMs = 0L,
            isFadingOut = false,
            fadeMultiplier = 1.0f,
            allowScreenSleepOverride = false
        )
    }

    fun startEndOfDocument() {
        tickerJob?.cancel()
        onFadeChanged(1.0f)
        _state.value = SleepTimerState(
            mode = SleepTimerMode.EndOfDocument,
            remainingMs = 0L,
            isFadingOut = false,
            fadeMultiplier = 1.0f,
            allowScreenSleepOverride = false
        )
    }

    fun extendByMinutes(extraMinutes: Int = 5) {
        val cur = _state.value
        val extraMs = extraMinutes.coerceAtLeast(1) * 60_000L
        val mode = cur.mode
        if (mode is SleepTimerMode.Duration) {
            val now = clockMs()
            val newTarget = maxOf(now, mode.targetElapsedMs) + extraMs
            onFadeChanged(1.0f)
            _state.value = cur.copy(
                mode = mode.copy(targetElapsedMs = newTarget, totalDurationMs = mode.totalDurationMs + extraMs),
                remainingMs = (newTarget - now).coerceAtLeast(0L),
                isFadingOut = false,
                fadeMultiplier = 1.0f
            )
            if (tickerJob?.isActive != true) {
                tickerJob = scope.launch {
                    while (true) {
                        if (!tick(clockMs())) break
                        delay(250L)
                    }
                }
            }
        } else {
            startDurationMs(extraMs)
        }
    }

    fun cancel() {
        tickerJob?.cancel()
        tickerJob = null
        onFadeChanged(1.0f)
        _state.value = _state.value.copy(
            mode = SleepTimerMode.Off,
            remainingMs = 0L,
            isFadingOut = false,
            fadeMultiplier = 1.0f
        )
    }

    /** Clears the screen-sleep override when the user starts a fresh intentional reading session. */
    fun clearScreenSleepOverride() {
        if (_state.value.allowScreenSleepOverride) {
            _state.value = _state.value.copy(allowScreenSleepOverride = false)
        }
    }

    /**
     * Evaluates a duration tick deterministically using [nowElapsedMs].
     * Returns true while the timer remains active, false once expired/off.
     */
    fun tick(nowElapsedMs: Long): Boolean {
        val cur = _state.value
        val mode = cur.mode as? SleepTimerMode.Duration ?: return false
        val remaining = (mode.targetElapsedMs - nowElapsedMs).coerceAtLeast(0L)
        if (remaining <= 0L) {
            expireNow(nowElapsedMs)
            return false
        }
        val shouldFade = fadeOutEnabled && fadeDurationMs > 0L && remaining <= fadeDurationMs
        val gain = if (shouldFade) (remaining.toFloat() / fadeDurationMs.toFloat()).coerceIn(0.05f, 1.0f) else 1.0f
        onFadeChanged(gain)
        _state.value = cur.copy(
            remainingMs = remaining,
            isFadingOut = shouldFade,
            fadeMultiplier = gain
        )
        return true
    }

    /**
     * Called strictly from the AUDIBLE playback segment boundary tracker (never producer look-ahead).
     * Returns true if the end-of-chapter timer triggered and narration must stop immediately.
     */
    fun onAudibleSegmentBoundary(completedSegmentIndex: Int, nextSegmentIndex: Int): Boolean {
        val mode = _state.value.mode as? SleepTimerMode.EndOfChapter ?: return false
        if (completedSegmentIndex >= mode.chapterEndSegmentIndex || nextSegmentIndex > mode.chapterEndSegmentIndex) {
            expireNow(clockMs())
            return true
        }
        return false
    }

    /** Returns true if an EndOfChapter timer prohibits playing [segmentIndex]. */
    fun shouldBlockSegmentForChapterEnd(segmentIndex: Int): Boolean {
        val mode = _state.value.mode as? SleepTimerMode.EndOfChapter ?: return false
        return segmentIndex > mode.chapterEndSegmentIndex
    }

    fun onDocumentCompleted(): Boolean {
        if (_state.value.mode is SleepTimerMode.EndOfDocument) {
            expireNow(clockMs())
            return true
        }
        return false
    }

    private fun expireNow(nowElapsedMs: Long) {
        tickerJob?.cancel()
        tickerJob = null
        val allowSleep = allowScreenSleepOnExpire
        onFadeChanged(0f)
        _state.value = SleepTimerState(
            mode = SleepTimerMode.Off,
            remainingMs = 0L,
            isFadingOut = false,
            fadeMultiplier = 1.0f,
            allowScreenSleepOverride = allowSleep,
            lastExpiredAtMs = nowElapsedMs
        )
        onTimerExpired(allowSleep)
        // Restore gain multiplier to 1.0 for the next manual Play session
        onFadeChanged(1.0f)
    }
}
