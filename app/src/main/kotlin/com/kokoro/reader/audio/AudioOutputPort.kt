package com.kokoro.reader.audio

/**
 * Injectable, session-scoped audio output abstraction separating AudioTrack ownership
 * from [NarrationCoordinator] so lifecycle concurrency can be unit-tested deterministically.
 */
interface AudioOutputPort {
    companion object {
        const val ERR_STALE_SESSION = -100
        const val ERR_OUTPUT_DEAD = -101
    }

    var onAudioFocusPaused: (() -> Unit)?

    fun startStreamingSession(sessionId: Long, speed: Float, pitchSemitones: Float = 0f): Boolean
    fun writeStreamFloatPcm(sessionId: Long, samples: FloatArray): Int
    fun getStreamPlaybackHeadFrames(sessionId: Long): Long
    fun getStreamUnderrunCount(sessionId: Long): Int
    fun setStreamSpeed(sessionId: Long, speed: Float)
    fun setStreamPitchSemitones(sessionId: Long, semitones: Float)
    fun stopStream(sessionId: Long? = null)
    fun stopAll()
}
