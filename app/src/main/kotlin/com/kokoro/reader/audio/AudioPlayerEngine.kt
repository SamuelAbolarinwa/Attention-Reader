package com.kokoro.reader.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AudioPlayerEngine(private val context: Context) : AudioOutputPort {

    companion object {
        private const val TAG = "AudioPlayerEngine"
        const val SAMPLE_RATE = 24000
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioTrack: AudioTrack? = null
    private var nextAudioTrack: AudioTrack? = null
    private var nextSegmentIndex: Int = -1
    private var nextSegmentDurationMs: Long = 0L
    private var nextPcmFrames: Int = 0

    private var audioFocusRequest: AudioFocusRequest? = null

    private val _playbackState = MutableStateFlow<AudioPlaybackState>(AudioPlaybackState.Idle)
    val playbackState: StateFlow<AudioPlaybackState> = _playbackState.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    @Volatile
    private var playbackSpeed: Float = 1.0f
    @Volatile
    private var currentSegmentIndex: Int = -1
    @Volatile
    private var currentSegmentDurationMs: Long = 0L

    private var positionTrackingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    var onSegmentCompleted: (() -> Unit)? = null
    override var onAudioFocusPaused: ((PauseReason) -> Unit)? = null

    @Volatile
    private var streamTrack: AudioTrack? = null
    @Volatile
    private var streamSessionId: Long = -1L
    @Volatile
    private var streamPaused: Boolean = false
    @Volatile private var streamVolume: Float = 1.0f
    @Volatile private var isDucked: Boolean = false
    private val streamLock = Any()

    private var isNoisyReceiverRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                Log.i(TAG, "ACTION_AUDIO_BECOMING_NOISY received — pausing playback")
                pause()
                onAudioFocusPaused?.invoke(PauseReason.BECOMING_NOISY)
            }
        }
    }

    init {
        registerNoisyReceiver()
    }

    private fun registerNoisyReceiver() {
        if (!isNoisyReceiverRegistered) {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            context.registerReceiver(noisyReceiver, filter)
            isNoisyReceiverRegistered = true
        }
    }

    fun unregisterNoisyReceiver() {
        if (isNoisyReceiverRegistered) {
            try {
                context.unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {}
            isNoisyReceiverRegistered = false
        }
    }

    fun prepareNextChunk(
        pcm16Bytes: ByteArray,
        segmentIndex: Int,
        durationMs: Long
    ) {
        try {
            // Release any previously prepared track if it was for a different segment
            if (nextAudioTrack != null && nextSegmentIndex == segmentIndex) {
                return // Already primed for this segment
            }
            clearPreparedTrack()

            val minBufferSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBufferSize, pcm16Bytes.size)

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val audioFormat = android.media.AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.setVolume(1.0f)
            val writeResult = track.write(pcm16Bytes, 0, pcm16Bytes.size)
            if (writeResult >= 0) {
                nextAudioTrack = track
                nextSegmentIndex = segmentIndex
                nextSegmentDurationMs = durationMs
                nextPcmFrames = pcm16Bytes.size / 2
                Log.d(TAG, "Pre-warmed next AudioTrack for segment $segmentIndex ($durationMs ms)")
            } else {
                track.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not pre-warm next AudioTrack: ${e.message}")
        }
    }

    fun clearPreparedTrack() {
        try {
            nextAudioTrack?.stop()
            nextAudioTrack?.release()
        } catch (_: Exception) {}
        nextAudioTrack = null
        nextSegmentIndex = -1
        nextSegmentDurationMs = 0L
        nextPcmFrames = 0
    }

    fun playPcmChunk(
        pcm16Bytes: ByteArray,
        segmentIndex: Int,
        durationMs: Long,
        startOffsetMs: Long = 0L
    ) {
        if (!requestAudioFocus()) {
            _playbackState.value = AudioPlaybackState.Error("Could not gain audio focus.")
            return
        }

        // Check if this exact chunk was already pre-buffered and primed
        val preparedTrack = nextAudioTrack
        val isPreparedMatch = preparedTrack != null && nextSegmentIndex == segmentIndex && startOffsetMs == 0L

        if (isPreparedMatch) {
            nextAudioTrack = null
            stopCurrentTrack()

            currentSegmentIndex = segmentIndex
            currentSegmentDurationMs = durationMs
            audioTrack = preparedTrack

            try {
                audioTrack!!.play()
                if (playbackSpeed != 1.0f) {
                    setSpeedInternal(playbackSpeed)
                }
                Log.i(TAG, "AudioTrack playing (zero-latency pre-warmed): segment $segmentIndex (${durationMs}ms)")
                Log.i("KokoroTTS", "AudioTrack playing (zero-latency pre-warmed): segment $segmentIndex (${durationMs}ms)")
                _playbackState.value = AudioPlaybackState.Playing(segmentIndex, 0L, durationMs)
                startPositionTracking(nextPcmFrames)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start pre-warmed track, falling back to fresh creation: ${e.message}")
            }
        }

        stopCurrentTrack()

        currentSegmentIndex = segmentIndex
        currentSegmentDurationMs = durationMs

        try {
            val minBufferSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                android.media.AudioFormat.CHANNEL_OUT_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBufferSize, pcm16Bytes.size)

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val audioFormat = android.media.AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .build()

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            audioTrack!!.setVolume(1.0f)

            // Write PCM audio data into buffer
            val writeResult = audioTrack!!.write(pcm16Bytes, 0, pcm16Bytes.size)
            if (writeResult < 0) {
                val err = "AudioTrack write error: $writeResult"
                Log.e(TAG, err)
                Log.e("KokoroTTS", err)
                _playbackState.value = AudioPlaybackState.Error(err)
                return
            }

            // Seek within chunk if offset requested
            if (startOffsetMs > 0) {
                val startFrame = ((startOffsetMs / 1000.0) * SAMPLE_RATE).toInt()
                audioTrack!!.playbackHeadPosition = startFrame.coerceIn(0, pcm16Bytes.size / 2)
            }

            audioTrack!!.play()

            // Apply pitch-preserving speed after track starts playing
            if (playbackSpeed != 1.0f) {
                setSpeedInternal(playbackSpeed)
            }

            Log.i(TAG, "AudioTrack playing: segment $segmentIndex, ${pcm16Bytes.size} bytes (${durationMs}ms)")
            Log.i("KokoroTTS", "AudioTrack playing: segment $segmentIndex, ${pcm16Bytes.size} bytes (${durationMs}ms)")
            _playbackState.value = AudioPlaybackState.Playing(segmentIndex, startOffsetMs, durationMs)

            startPositionTracking(pcm16Bytes.size / 2)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start AudioTrack playback", e)
            Log.e("KokoroTTS", "Failed to start AudioTrack playback: ${e.message}", e)
            _playbackState.value = AudioPlaybackState.Error("Audio playback error: ${e.message}")
        }
    }

    private fun startPositionTracking(totalFrames: Int) {
        positionTrackingJob?.cancel()
        positionTrackingJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                val track = audioTrack ?: break
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    val framePos = track.playbackHeadPosition
                    val posMs = ((framePos.toDouble() / SAMPLE_RATE) * 1000).toLong()
                    _currentPositionMs.value = posMs
                    _playbackState.value = AudioPlaybackState.Playing(
                        segmentIndex = currentSegmentIndex,
                        positionMs = posMs,
                        totalDurationMs = currentSegmentDurationMs
                    )

                    if (framePos >= totalFrames) {
                        withContext(Dispatchers.Main) {
                            onSegmentCompleted?.invoke()
                        }
                        break
                    }
                }
                delay(30) // ~33fps position updates for silky smooth highlighting
            }
        }
    }

    fun pause() {
        val track = audioTrack
        if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
            track.pause()
            positionTrackingJob?.cancel()
            _playbackState.value = AudioPlaybackState.Paused(
                segmentIndex = currentSegmentIndex,
                positionMs = _currentPositionMs.value,
                totalDurationMs = currentSegmentDurationMs
            )
        }
    }

    fun resume() {
        val track = audioTrack
        if (track != null && track.playState == AudioTrack.PLAYSTATE_PAUSED) {
            if (requestAudioFocus()) {
                track.play()
                val totalFrames = track.bufferSizeInFrames
                startPositionTracking(totalFrames)
                _playbackState.value = AudioPlaybackState.Playing(
                    segmentIndex = currentSegmentIndex,
                    positionMs = _currentPositionMs.value,
                    totalDurationMs = currentSegmentDurationMs
                )
            }
        }
    }

    fun stop() {
        clearPreparedTrack()
        stopCurrentTrack()
        abandonAudioFocus()
        _playbackState.value = AudioPlaybackState.Stopped
        _currentPositionMs.value = 0L
    }

    @Volatile
    private var playbackPitchRatio = 1.0f

    fun setSpeed(speed: Float) {
        playbackSpeed = speed.coerceIn(0.5f, 2.5f)
        setSpeedInternal(playbackSpeed)
    }

    fun setPitchSemitones(semitones: Float) {
        playbackPitchRatio = com.kokoro.reader.data.preferences.ReaderPreferences.semitonesToPitchRatio(semitones)
        setSpeedInternal(playbackSpeed)
    }

    private fun setSpeedInternal(speed: Float) {
        val track = audioTrack ?: return
        try {
            val params = PlaybackParams()
            params.speed = speed
            params.pitch = playbackPitchRatio
            track.playbackParams = params
        } catch (e: Exception) {
            Log.w(TAG, "Could not set playback speed/pitch: ${e.message}")
        }
    }

    fun seekTo(positionMs: Long) {
        clearPreparedTrack()
        val track = audioTrack ?: return
        val targetFrame = ((positionMs / 1000.0) * SAMPLE_RATE).toInt()
        val totalFrames = track.bufferSizeInFrames
        val clampedFrame = targetFrame.coerceIn(0, totalFrames)
        try {
            track.playbackHeadPosition = clampedFrame
            _currentPositionMs.value = positionMs
        } catch (e: Exception) {
            Log.w(TAG, "Seek error: ${e.message}")
        }
    }

    private fun stopCurrentTrack() {
        positionTrackingJob?.cancel()
        positionTrackingJob = null
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }

    private val focusLock = Any()
    @Volatile private var hasAudioFocus = false
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        handleAudioFocusChange(focusChange)
    }
    private val legacyFocusRequest: AudioFocusRequest? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
        } else null
    }

    private fun requestAudioFocus(): Boolean = synchronized(focusLock) {
        if (hasAudioFocus) return@synchronized true
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = legacyFocusRequest ?: return@synchronized false
            audioFocusRequest = req
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasAudioFocus = granted
        granted
    }

    private fun abandonAudioFocus() = synchronized(focusLock) {
        hasAudioFocus = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            legacyFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                synchronized(focusLock) { hasAudioFocus = false }
                pause()
                onAudioFocusPaused?.invoke(PauseReason.FOCUS_LOSS_PERMANENT)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                synchronized(focusLock) { hasAudioFocus = false }
                pause()
                onAudioFocusPaused?.invoke(PauseReason.FOCUS_LOSS_TRANSIENT)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                isDucked = true
                runCatching { audioTrack?.setVolume(0.3f * streamVolume) }
                synchronized(streamLock) {
                    runCatching { streamTrack?.setVolume(0.3f * streamVolume) }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                synchronized(focusLock) { hasAudioFocus = true }
                isDucked = false
                runCatching { audioTrack?.setVolume(streamVolume) }
                synchronized(streamLock) {
                    runCatching { streamTrack?.setVolume(streamVolume) }
                }
                // Never auto-resume after an explicit user pause or headphone disconnect
            }
        }
    }

    /**
     * Safely tears down a single AudioTrack instance so release() ALWAYS runs even
     * if pause(), flush(), or stop() throws IllegalStateException or DeadObjectException.
     */
    private fun safeReleaseTrack(track: AudioTrack?) {
        if (track == null) return
        try { track.pause() } catch (_: Throwable) {}
        try { track.flush() } catch (_: Throwable) {}
        try { track.stop() } catch (_: Throwable) {}
        try { track.release() } catch (_: Throwable) {}
    }

    override fun startStreamingSession(sessionId: Long, speed: Float, pitchSemitones: Float): Boolean {
        if (!requestAudioFocus()) {
            _playbackState.value = AudioPlaybackState.Error("Could not gain audio focus.")
            return false
        }

        stopCurrentTrack()
        clearPreparedTrack()

        playbackSpeed = speed.coerceIn(0.5f, 2.5f)
        playbackPitchRatio = com.kokoro.reader.data.preferences.ReaderPreferences.semitonesToPitchRatio(pitchSemitones)

        val oldTrack: AudioTrack?
        synchronized(streamLock) {
            oldTrack = streamTrack
            streamTrack = null
            streamSessionId = -1L
        }
        safeReleaseTrack(oldTrack)
        resetStreamClock()

        return synchronized(streamLock) {
            var created: AudioTrack? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    android.media.AudioFormat.CHANNEL_OUT_MONO,
                    android.media.AudioFormat.ENCODING_PCM_FLOAT
                )
                val bufferSize = maxOf(minBuf, SAMPLE_RATE * 4 * 3 / 2)

                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()

                val audioFormat = android.media.AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT)
                    .build()

                created = AudioTrack.Builder()
                    .setAudioAttributes(audioAttributes)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (created.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioTrack failed to initialize (state=${created.state})")
                    safeReleaseTrack(created)
                    return@synchronized false
                }

                created.setVolume(if (isDucked) 0.3f * streamVolume else streamVolume)
                created.play()
                if (playbackSpeed != 1.0f || playbackPitchRatio != 1.0f) {
                    applySpeedToTrack(created, playbackSpeed)
                }
                streamTrack = created
                streamSessionId = sessionId
                streamPaused = false
                Log.i(TAG, "Started MODE_STREAM AudioTrack for session=$sessionId (24kHz float mono, buffer=$bufferSize, speed=${playbackSpeed}x)")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to start streaming AudioTrack for session=$sessionId: ${e.message}", e)
                safeReleaseTrack(created)
                streamTrack = null
                streamSessionId = -1L
                false
            }
        }
    }

    /** Backwards-compatible overload for callers without explicit session token. */
    fun startStreamingSession(speed: Float = playbackSpeed): Boolean =
        startStreamingSession(sessionId = 0L, speed = speed, pitchSemitones = 0f)

    override fun writeStreamFloatPcm(sessionId: Long, samples: FloatArray): Int {
        if (samples.isEmpty()) return 0
        val track = synchronized(streamLock) {
            if (streamSessionId != sessionId) return AudioOutputPort.ERR_STALE_SESSION
            if (streamPaused) return AudioOutputPort.ERR_PAUSED
            streamTrack ?: return AudioOutputPort.ERR_OUTPUT_DEAD
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            return AudioOutputPort.ERR_OUTPUT_DEAD
        }
        if (track.playState == AudioTrack.PLAYSTATE_PAUSED) {
            return AudioOutputPort.ERR_PAUSED
        }
        return try {
            val res = track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
            when {
                streamPaused || streamSessionId != sessionId -> {
                    if (streamSessionId != sessionId) AudioOutputPort.ERR_STALE_SESSION
                    else AudioOutputPort.ERR_PAUSED
                }
                res == AudioTrack.ERROR_DEAD_OBJECT || res == AudioTrack.ERROR_INVALID_OPERATION -> AudioOutputPort.ERR_OUTPUT_DEAD
                else -> res
            }
        } catch (e: IllegalStateException) {
            if (streamPaused) AudioOutputPort.ERR_PAUSED else AudioOutputPort.ERR_OUTPUT_DEAD
        } catch (e: Exception) {
            Log.w(TAG, "writeStreamFloatPcm error for session=$sessionId: ${e.message}")
            if (streamPaused) AudioOutputPort.ERR_PAUSED else AudioOutputPort.ERR_OUTPUT_DEAD
        }
    }

    fun writeStreamFloatPcm(samples: FloatArray): Int {
        val sid = synchronized(streamLock) { streamSessionId }
        return writeStreamFloatPcm(sid, samples)
    }

    override fun getStreamUnderrunCount(sessionId: Long): Int {
        val track = synchronized(streamLock) {
            if (streamSessionId != sessionId) return 0
            streamTrack ?: return 0
        }
        return try {
            track.underrunCount
        } catch (_: Exception) {
            0
        }
    }

    fun getStreamUnderrunCount(): Int = getStreamUnderrunCount(synchronized(streamLock) { streamSessionId })

    private val streamTimestamp = android.media.AudioTimestamp()
    @Volatile
    private var lastPresentedStreamFrame = 0L

    fun resetStreamClock() {
        lastPresentedStreamFrame = 0L
    }

    override fun getStreamPlaybackHeadFrames(sessionId: Long): Long {
        val track = synchronized(streamLock) {
            if (streamSessionId != sessionId) return lastPresentedStreamFrame
            streamTrack ?: return lastPresentedStreamFrame
        }
        return try {
            if (track.state != AudioTrack.STATE_INITIALIZED) return lastPresentedStreamFrame
            val rawHead = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (track.getTimestamp(streamTimestamp) && streamTimestamp.framePosition >= 0L) {
                val presented = streamTimestamp.framePosition
                if (presented > lastPresentedStreamFrame) {
                    lastPresentedStreamFrame = presented
                }
            } else if (rawHead > lastPresentedStreamFrame) {
                lastPresentedStreamFrame = rawHead
            }
            lastPresentedStreamFrame
        } catch (_: Exception) {
            lastPresentedStreamFrame
        }
    }

    fun getStreamPlaybackHeadFrames(): Long = getStreamPlaybackHeadFrames(synchronized(streamLock) { streamSessionId })

    override fun pauseStream(sessionId: Long): Boolean {
        return synchronized(streamLock) {
            if (streamSessionId != sessionId) return@synchronized false
            val track = streamTrack ?: return@synchronized false
            if (track.state != AudioTrack.STATE_INITIALIZED) return@synchronized false
            streamPaused = true
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "pauseStream error for session=$sessionId: ${e.message}")
                false
            }
        }
    }

    override fun resumeStream(sessionId: Long): Boolean {
        if (!requestAudioFocus()) return false
        return synchronized(streamLock) {
            if (streamSessionId != sessionId) return@synchronized false
            val track = streamTrack ?: return@synchronized false
            if (track.state != AudioTrack.STATE_INITIALIZED) return@synchronized false
            try {
                track.setVolume(if (isDucked) 0.3f * streamVolume else streamVolume)
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                streamPaused = false
                true
            } catch (e: Exception) {
                Log.w(TAG, "resumeStream error for session=$sessionId: ${e.message}")
                false
            }
        }
    }

    override fun isSessionTrackValid(sessionId: Long): Boolean {
        return synchronized(streamLock) {
            streamSessionId == sessionId &&
                streamTrack?.state == AudioTrack.STATE_INITIALIZED
        }
    }

    fun pauseStream() {
        pauseStream(synchronized(streamLock) { streamSessionId })
    }

    fun resumeStream(): Boolean = resumeStream(synchronized(streamLock) { streamSessionId })

    override fun setStreamVolume(sessionId: Long, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        streamVolume = clamped
        val effective = if (isDucked) 0.3f * clamped else clamped
        synchronized(streamLock) {
            if (sessionId == streamSessionId || sessionId == -1L) {
                runCatching { streamTrack?.setVolume(effective) }
            }
        }
        runCatching { audioTrack?.setVolume(effective) }
    }

    override fun setStreamSpeed(sessionId: Long, speed: Float) {
        playbackSpeed = speed.coerceIn(0.5f, 2.5f)
        setSpeedInternal(playbackSpeed)
        synchronized(streamLock) {
            if (sessionId == streamSessionId) {
                streamTrack?.let { applySpeedToTrack(it, playbackSpeed) }
            }
        }
    }

    fun setStreamSpeed(speed: Float) {
        setStreamSpeed(synchronized(streamLock) { streamSessionId }, speed)
    }

    override fun setStreamPitchSemitones(sessionId: Long, semitones: Float) {
        playbackPitchRatio = com.kokoro.reader.data.preferences.ReaderPreferences.semitonesToPitchRatio(semitones)
        setSpeedInternal(playbackSpeed)
        synchronized(streamLock) {
            if (sessionId == streamSessionId) {
                streamTrack?.let { applySpeedToTrack(it, playbackSpeed) }
            }
        }
    }

    fun setStreamPitchSemitones(semitones: Float) {
        setStreamPitchSemitones(synchronized(streamLock) { streamSessionId }, semitones)
    }

    private fun applySpeedToTrack(track: AudioTrack, speed: Float) {
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            val params = PlaybackParams()
            params.speed = speed
            params.pitch = playbackPitchRatio
            track.playbackParams = params
        } catch (e: Exception) {
            Log.w(TAG, "Could not set playback speed/pitch: ${e.message}")
        }
    }

    override fun stopStream(sessionId: Long?) {
        val toRelease: AudioTrack?
        synchronized(streamLock) {
            if (sessionId != null && streamSessionId != sessionId) {
                // Stale session attempted to stop a newer session's AudioTrack -> ignore safely
                return
            }
            toRelease = streamTrack
            streamTrack = null
            streamSessionId = -1L
            streamPaused = false
        }
        safeReleaseTrack(toRelease)
    }

    fun stopStream() = stopStream(null)

    override fun stopAll() {
        stop()
        stopStream(null)
    }

    fun release() {
        stop()
        stopStream()
        resetStreamClock()
        unregisterNoisyReceiver()
    }
}

