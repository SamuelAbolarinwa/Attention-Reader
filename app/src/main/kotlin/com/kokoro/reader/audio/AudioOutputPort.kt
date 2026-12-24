package com.kokoro.reader.audio

enum class PauseReason {
    EXPLICIT_USER,
    FOCUS_LOSS_TRANSIENT,
    FOCUS_LOSS_PERMANENT,
    BECOMING_NOISY,
    SLEEP_TIMER
}

/**
 * Injectable, session-scoped audio output abstraction supporting warm pause/resume
 * (retaining AudioTrack and buffered PCM without flush/release) and strict ownership checks.
 */
interface AudioOutputPort {
    companion object {
        const val ERR_STALE_SESSION = -100
        const val ERR_OUTPUT_DEAD = -101
        const val ERR_PAUSED = -102
    }

    var onAudioFocusPaused: ((PauseReason) -> Unit)?

    fun startStreamingSession(sessionId: Long, speed: Float, pitchSemitones: Float = 0f): Boolean
    fun pauseStream(sessionId: Long): Boolean
    fun resumeStream(sessionId: Long): Boolean
    fun isSessionTrackValid(sessionId: Long): Boolean
    fun writeStreamFloatPcm(sessionId: Long, samples: FloatArray): Int
    fun getStreamPlaybackHeadFrames(sessionId: Long): Long
    fun getStreamUnderrunCount(sessionId: Long): Int
    fun setStreamSpeed(sessionId: Long, speed: Float)
    fun setStreamPitchSemitones(sessionId: Long, semitones: Float)
    fun setStreamVolume(sessionId: Long, volume: Float) {}
    fun stopStream(sessionId: Long? = null)
    fun stopAll()
}
