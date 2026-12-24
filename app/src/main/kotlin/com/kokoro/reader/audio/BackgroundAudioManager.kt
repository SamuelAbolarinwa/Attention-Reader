package com.kokoro.reader.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

enum class BackgroundSoundMode(val id: String, val label: String) {
    OFF("OFF", "Off"),
    RAIN("RAIN", "Rain"),
    OCEAN_WAVES("OCEAN_WAVES", "Ocean waves"),
    FOREST("FOREST", "Forest ambience"),
    FIREPLACE("FIREPLACE", "Fireplace"),
    BROWN_NOISE("BROWN_NOISE", "Brown noise"),
    SOFT_PIANO("SOFT_PIANO", "Soft instrumental piano"),
    LOCAL_FILE("LOCAL_FILE", "Choose local audio…");

    companion object {
        fun fromId(id: String?): BackgroundSoundMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: OFF
    }
}

interface BackgroundAudioPort {
    fun setMode(mode: BackgroundSoundMode, localUriString: String? = null)
    fun setUserVolume(volume: Float)
    fun setFadeMultiplier(multiplier: Float)
    fun onNarrationPlaying()
    fun onNarrationPaused()
    fun onNarrationStopped()
    fun onPreviewStarted()
    fun onPreviewEnded(resumeIfNarrationPlaying: Boolean)
    fun release()
}

/**
 * Pure-JVM testable controller holding ambience state and gain math without touching Android APIs.
 */
class BackgroundAudioStateController {
    var mode: BackgroundSoundMode = BackgroundSoundMode.OFF
        private set
    var userVolume: Float = 0.15f
        private set
    var fadeMultiplier: Float = 1.0f
        private set
    var isNarrationActive: Boolean = false
        private set
    var isPreviewSuspended: Boolean = false
        private set

    fun updateMode(newMode: BackgroundSoundMode) {
        mode = newMode
    }

    fun updateUserVolume(vol: Float) {
        userVolume = vol.coerceIn(0f, 1f)
    }

    fun updateFadeMultiplier(mult: Float) {
        fadeMultiplier = mult.coerceIn(0f, 1f)
    }

    fun effectiveGain(): Float = (userVolume * fadeMultiplier).coerceIn(0f, 1f)

    fun setNarrationActive(active: Boolean) {
        isNarrationActive = active
    }

    fun setPreviewSuspended(suspended: Boolean) {
        isPreviewSuspended = suspended
    }

    fun shouldPlayNow(): Boolean =
        mode != BackgroundSoundMode.OFF && isNarrationActive && !isPreviewSuspended
}

/**
 * Lightweight, independent background ambience player coordinated by NarrationCoordinator.
 * - Uses 0 KB of bundled audio files: Rain, Ocean waves, Forest, Fireplace, Brown noise,
 *   and Soft piano pad are procedurally synthesized in real time at 22.05 kHz only when enabled.
 * - LOCAL_FILE uses a looping MediaPlayer with zero competing MediaSession or audio focus.
 * - OFF mode spawns zero threads and consumes zero CPU/RAM.
 */
class BackgroundAudioManager(private val context: Context) : BackgroundAudioPort {

    companion object {
        private const val TAG = "BackgroundAudio"
        private const val SAMPLE_RATE = 22050
        private const val CHUNK_SAMPLES = 2205 // 100 ms
    }

    private val controller = BackgroundAudioStateController()
    private val lock = Any()

    @Volatile private var localUriString: String? = null
    @Volatile private var synthThread: Thread? = null
    @Volatile private var synthRunning: Boolean = false
    @Volatile private var currentGain: Float = 0f

    private var localPlayer: MediaPlayer? = null
    private var preparedLocalUri: String? = null

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    override fun setMode(mode: BackgroundSoundMode, localUriString: String?) {
        synchronized(lock) {
            val changed = controller.mode != mode || this.localUriString != localUriString
            controller.updateMode(mode)
            if (mode == BackgroundSoundMode.LOCAL_FILE) {
                this.localUriString = localUriString
            }
            if (changed) {
                stopAllEnginesLocked()
                _errorMessage.value = null
            }
            reconcileLocked()
        }
    }

    override fun setUserVolume(volume: Float) {
        synchronized(lock) {
            controller.updateUserVolume(volume)
            applyLocalPlayerVolumeLocked()
        }
    }

    override fun setFadeMultiplier(multiplier: Float) {
        synchronized(lock) {
            controller.updateFadeMultiplier(multiplier)
            applyLocalPlayerVolumeLocked()
        }
    }

    override fun onNarrationPlaying() {
        synchronized(lock) {
            controller.setNarrationActive(true)
            reconcileLocked()
        }
    }

    override fun onNarrationPaused() {
        synchronized(lock) {
            controller.setNarrationActive(false)
            pauseEnginesLocked()
        }
    }

    override fun onNarrationStopped() {
        synchronized(lock) {
            controller.setNarrationActive(false)
            stopAllEnginesLocked()
        }
    }

    override fun onPreviewStarted() {
        synchronized(lock) {
            controller.setPreviewSuspended(true)
            pauseEnginesLocked()
        }
    }

    override fun onPreviewEnded(resumeIfNarrationPlaying: Boolean) {
        synchronized(lock) {
            controller.setPreviewSuspended(false)
            if (resumeIfNarrationPlaying) {
                reconcileLocked()
            }
        }
    }

    override fun release() {
        synchronized(lock) {
            controller.setNarrationActive(false)
            stopAllEnginesLocked()
        }
    }

    private fun reconcileLocked() {
        if (!controller.shouldPlayNow()) {
            pauseEnginesLocked()
            return
        }
        if (controller.mode == BackgroundSoundMode.LOCAL_FILE) {
            stopSynthLocked()
            startOrResumeLocalLocked()
        } else {
            stopLocalLocked()
            startSynthIfNeededLocked(controller.mode)
        }
    }

    private fun pauseEnginesLocked() {
        stopSynthLocked()
        try {
            localPlayer?.let { if (it.isPlaying) it.pause() }
        } catch (_: Throwable) {}
    }

    private fun stopAllEnginesLocked() {
        stopSynthLocked()
        stopLocalLocked()
    }

    private fun applyLocalPlayerVolumeLocked() {
        val g = controller.effectiveGain()
        try {
            localPlayer?.setVolume(g, g)
        } catch (_: Throwable) {}
    }

    private fun startOrResumeLocalLocked() {
        val uriStr = localUriString ?: return
        try {
            val existing = localPlayer
            if (existing != null && preparedLocalUri == uriStr) {
                applyLocalPlayerVolumeLocked()
                if (!existing.isPlaying) existing.start()
                return
            }
            stopLocalLocked()
            val uri = Uri.parse(uriStr)
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(context, uri)
                isLooping = true
                prepare()
                val g = controller.effectiveGain()
                setVolume(g, g)
                start()
            }
            localPlayer = player
            preparedLocalUri = uriStr
            _errorMessage.value = null
        } catch (e: Throwable) {
            Log.w(TAG, "Local background audio unavailable: ${e.message}")
            stopLocalLocked()
            controller.updateMode(BackgroundSoundMode.OFF)
            _errorMessage.value = "Selected audio file is unavailable. Background sound turned off."
        }
    }

    private fun stopLocalLocked() {
        val p = localPlayer
        localPlayer = null
        preparedLocalUri = null
        if (p != null) {
            try { p.stop() } catch (_: Throwable) {}
            try { p.release() } catch (_: Throwable) {}
        }
    }

    private fun startSynthIfNeededLocked(mode: BackgroundSoundMode) {
        if (synthRunning && synthThread?.isAlive == true) return
        synthRunning = true
        val t = Thread({ runSynthLoop(mode) }, "BgAmbience-$mode").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
            start()
        }
        synthThread = t
    }

    private fun stopSynthLocked() {
        synthRunning = false
        val t = synthThread
        synthThread = null
        t?.interrupt()
    }

    private fun runSynthLoop(mode: BackgroundSoundMode) {
        var track: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = maxOf(minBuf, CHUNK_SAMPLES * 2 * 4)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            track.play()

            val pcm = ShortArray(CHUNK_SAMPLES)
            val rng = Random(4242)
            var brown = 0.0
            var lp1 = 0.0
            var lp2 = 0.0
            var sampleCounter = 0L
            // Soft ambient chord tones (Cmaj7 -> Am7 -> Fmaj7 -> G6)
            val chords = arrayOf(
                doubleArrayOf(261.63, 329.63, 392.00, 493.88),
                doubleArrayOf(220.00, 261.63, 329.63, 392.00),
                doubleArrayOf(174.61, 220.00, 261.63, 329.63),
                doubleArrayOf(196.00, 246.94, 293.66, 329.63)
            )

            while (synthRunning && !Thread.currentThread().isInterrupted) {
                val targetGain = controller.effectiveGain()
                for (i in 0 until CHUNK_SAMPLES) {
                    // Smooth volume ramp avoids clicks on start, pause, slider drag, and sleep fade
                    currentGain += (targetGain - currentGain) * 0.0025f
                    val tSec = sampleCounter.toDouble() / SAMPLE_RATE
                    val raw: Double = when (mode) {
                        BackgroundSoundMode.BROWN_NOISE -> {
                            brown = (brown + (rng.nextDouble() * 2.0 - 1.0) * 0.025).coerceIn(-1.0, 1.0)
                            brown *= 0.997
                            brown * 1.4
                        }
                        BackgroundSoundMode.RAIN -> {
                            val w = rng.nextDouble() * 2.0 - 1.0
                            lp1 += 0.20 * (w - lp1)
                            lp2 += 0.06 * (lp1 - lp2)
                            val patter = 0.85 + 0.15 * sin(tSec * 2.1)
                            val droplet = if (rng.nextInt(4500) == 0) (rng.nextDouble() * 0.35) else 0.0
                            (lp1 * 0.65 - lp2 * 0.25) * patter + droplet
                        }
                        BackgroundSoundMode.OCEAN_WAVES -> {
                            val w = rng.nextDouble() * 2.0 - 1.0
                            brown = (brown + w * 0.02).coerceIn(-1.0, 1.0) * 0.995
                            lp1 += 0.08 * (w - lp1)
                            val swell = 0.35 + 0.65 * ((sin(tSec * 2.0 * PI * 0.11 - PI / 2.0) + 1.0) * 0.5)
                            (brown * 0.7 + lp1 * 0.35) * swell
                        }
                        BackgroundSoundMode.FOREST -> {
                            val w = rng.nextDouble() * 2.0 - 1.0
                            lp1 += 0.12 * (w - lp1)
                            lp2 += 0.015 * (lp1 - lp2)
                            val breeze = 0.45 + 0.55 * ((sin(tSec * 0.35) + sin(tSec * 0.19) + 2.0) * 0.25)
                            (lp1 - lp2) * 0.8 * breeze
                        }
                        BackgroundSoundMode.FIREPLACE -> {
                            val w = rng.nextDouble() * 2.0 - 1.0
                            brown = (brown + w * 0.022).coerceIn(-1.0, 1.0) * 0.994
                            val crackle = if (rng.nextInt(6000) == 0) (rng.nextDouble() * 0.75) else 0.0
                            brown * 0.75 + crackle * 0.35
                        }
                        BackgroundSoundMode.SOFT_PIANO -> {
                            val chordIdx = ((tSec / 6.0).toInt()) % chords.size
                            val posInChord = tSec % 6.0
                            val env = sin((posInChord / 6.0) * PI).coerceIn(0.0, 1.0)
                            val freqs = chords[chordIdx]
                            var sum = 0.0
                            for (f in freqs) {
                                sum += sin(2.0 * PI * f * tSec) * 0.20 + sin(4.0 * PI * f * tSec) * 0.03
                            }
                            sum * env * 0.65
                        }
                        else -> 0.0
                    }
                    val scaled = (raw * currentGain * 14000.0).toInt().coerceIn(-32767, 32767)
                    pcm[i] = scaled.toShort()
                    sampleCounter++
                }
                track.write(pcm, 0, pcm.size)
            }
        } catch (_: Throwable) {
            // Normal interruption / shutdown
        } finally {
            try { track?.pause() } catch (_: Throwable) {}
            try { track?.flush() } catch (_: Throwable) {}
            try { track?.stop() } catch (_: Throwable) {}
            try { track?.release() } catch (_: Throwable) {}
        }
    }
}
