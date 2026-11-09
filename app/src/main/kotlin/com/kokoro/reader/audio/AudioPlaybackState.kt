package com.kokoro.reader.audio

sealed class AudioPlaybackState {
    object Idle : AudioPlaybackState()
    object Buffering : AudioPlaybackState()
    data class Playing(val segmentIndex: Int, val positionMs: Long, val totalDurationMs: Long) : AudioPlaybackState()
    data class Paused(val segmentIndex: Int, val positionMs: Long, val totalDurationMs: Long) : AudioPlaybackState()
    object Stopped : AudioPlaybackState()
    data class Error(val message: String) : AudioPlaybackState()
}

