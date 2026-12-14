package com.kokoro.reader.audio

sealed class AudioPlaybackState {
    object Idle : AudioPlaybackState()
    data class LoadingModel(val message: String = "Loading voice engine…") : AudioPlaybackState()
    data class Preparing(
        val readyChunks: Int = 0,
        val targetChunks: Int = 1,
        val progressPercent: Int = 0,
        val message: String = "Preparing audio…"
    ) : AudioPlaybackState()
    data class Buffering(val message: String = "Buffering narration…") : AudioPlaybackState()
    data class Playing(val segmentIndex: Int, val positionMs: Long, val totalDurationMs: Long) : AudioPlaybackState()
    data class Paused(val segmentIndex: Int, val positionMs: Long, val totalDurationMs: Long) : AudioPlaybackState()
    object Completed : AudioPlaybackState()
    object Stopped : AudioPlaybackState()
    data class Error(val message: String) : AudioPlaybackState()
}
