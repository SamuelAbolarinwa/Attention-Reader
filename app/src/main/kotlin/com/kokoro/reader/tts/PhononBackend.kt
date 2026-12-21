package com.kokoro.reader.tts

import ai.gradium.phonon.PhononTTS
import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.WordToken
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Native Phonon 31M TTS backend using gradium-ai/xn-ptts (libptts_ffi.so via JNA).
 * Supports genuine frame-by-frame streaming PCM output on ARM64 CPU (Q4_K / Q8_0 / F32).
 */
class PhononBackend(private val context: Context) : KokoroEngine {

    companion object {
        private const val TAG = "PhononTTS"
        const val SAMPLE_RATE = 24000
    }

    private var tts: PhononTTS? = null
    private var loadedModelDir: String? = null
    private var loadedPrecision: String = "Q4_K"
    private var currentVoiceName: String? = null
    private val lazilyLoadedVoices = HashSet<String>()

    // PhononTTS requires calls from one thread at a time
    private val engineLock = ReentrantLock()

    override fun initialize(modelDir: File, numThreads: Int): Result<Unit> = engineLock.withLock {
        if (tts != null && loadedModelDir == modelDir.absolutePath) {
            return Result.success(Unit)
        }

        val startMs = SystemClock.elapsedRealtime()
        return try {
            releaseInternal()

            val configFile = File(modelDir, "config.json")
            val tokenizerFile = File(modelDir, "tokenizer.json")
            if (!configFile.exists() || !tokenizerFile.exists()) {
                return Result.failure(IllegalStateException("Missing config.json or tokenizer.json in ${modelDir.absolutePath}"))
            }

            val q4kFile = File(modelDir, "model.q4k.gguf")
            val q8File = File(modelDir, "model.q8.gguf")
            val f32File = File(modelDir, "model.safetensors")

            val precisionLabel = when {
                q4kFile.exists() -> "Q4_K"
                q8File.exists() -> "Q8_0"
                f32File.exists() -> "FP32"
                else -> return Result.failure(IllegalStateException("No Phonon weight file found in ${modelDir.absolutePath}"))
            }

            // Pin Rayon thread count before first ptts_new (2 threads for Helio G100 2x Cortex-A76)
            val threads = numThreads.coerceIn(1, 4)
            try {
                Os.setenv("RAYON_NUM_THREADS", threads.toString(), true)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set RAYON_NUM_THREADS=$threads: ${e.message}")
            }

            Log.i(TAG, "Initializing Phonon 13.3M ($precisionLabel) from ${modelDir.absolutePath} with RAYON_NUM_THREADS=$threads...")
            val instance = PhononTTS(modelDir.absolutePath, "en")
            lazilyLoadedVoices.clear()
            lazilyLoadedVoices.addAll(instance.voices)

            val available = instance.voices
            Log.i(TAG, "Phonon initialized lazily with base voices: $available; languages: ${instance.languages}")
            val defaultVoice = available.firstOrNull { it == "default" } ?: available.firstOrNull()
            if (defaultVoice != null) {
                instance.setVoice(defaultVoice)
                currentVoiceName = defaultVoice
            }

            tts = instance
            loadedModelDir = modelDir.absolutePath
            loadedPrecision = precisionLabel

            val loadTimeMs = SystemClock.elapsedRealtime() - startMs
            Log.i(TAG, "Phonon 13.3M ($precisionLabel) initialized in ${loadTimeMs}ms (sampleRate=${instance.sampleRate})")

            TtsDiagnosticsTracker.recordModelLoad(
                modelName = "Phonon-13.3M-EN ($precisionLabel)",
                precision = precisionLabel,
                loadTimeMs = loadTimeMs,
                threads = threads
            )

            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize Phonon 31M: ${t.message}", t)
            releaseInternal()
            Result.failure(if (t is Exception) t else RuntimeException(t))
        }
    }

    override fun isInitialized(): Boolean = tts != null

    override fun availableVoices(): List<String> = engineLock.withLock {
        tts?.voices ?: emptyList()
    }

    override fun streamGenerate(
        text: String,
        voice: KokoroVoice,
        speed: Float,
        onPcmChunk: (FloatArray) -> Boolean
    ): Result<StreamGenerationStats> = engineLock.withLock {
        val instance = tts ?: return Result.failure(IllegalStateException("Phonon TTS engine is not initialized"))
        if (text.isBlank()) {
            return Result.success(
                StreamGenerationStats(
                    samplesCount = 0L,
                    sampleRate = SAMPLE_RATE,
                    audioDurationMs = 0L,
                    ttfaMs = 0L,
                    totalGenTimeMs = 0L,
                    rtf = 0f
                )
            )
        }

        return try {
            val targetVoice = resolveAndLoadVoice(instance, voice)
            if (targetVoice != null && targetVoice != currentVoiceName) {
                instance.setVoice(targetVoice)
                currentVoiceName = targetVoice
            }

            val startNs = SystemClock.elapsedRealtimeNanos()
            val result = instance.speak(text) { pcm ->
                onPcmChunk(pcm)
            }
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L

            val audioDurationMs = if (result.samples > 0) {
                (result.samples * 1000L) / SAMPLE_RATE
            } else 0L

            val genMs = if (result.totalMs > 0) result.totalMs.toLong() else elapsedMs
            val ttfaMs = result.ttfaMs.toLong()
            val rtf = if (audioDurationMs > 0) genMs.toFloat() / audioDurationMs.toFloat() else 0f

            Log.i(
                TAG,
                "Phonon streamed ${result.samples} samples (${audioDurationMs}ms) in ${genMs}ms | TTFA=${ttfaMs}ms | RTF=${String.format("%.3f", rtf)}"
            )

            if (ttfaMs > 0) {
                TtsDiagnosticsTracker.recordTimeToFirstAudio(ttfaMs)
            }
            TtsDiagnosticsTracker.recordGeneration(
                genDurationMs = genMs,
                audioDurationMs = audioDurationMs,
                isCacheHit = false
            )

            Result.success(
                StreamGenerationStats(
                    samplesCount = result.samples,
                    sampleRate = SAMPLE_RATE,
                    audioDurationMs = audioDurationMs,
                    ttfaMs = ttfaMs,
                    totalGenTimeMs = genMs,
                    rtf = rtf
                )
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Phonon streaming synthesis error: ${t.message}", t)
            Result.failure(if (t is Exception) t else RuntimeException(t))
        }
    }

    private fun resolveAndLoadVoice(instance: PhononTTS, voice: KokoroVoice): String? {
        if (lazilyLoadedVoices.contains(voice.id)) return voice.id
        val modelDir = loadedModelDir ?: return "default"
        val bankFile = File(File(modelDir, "voice_bank"), voice.assetFileName)
        if (bankFile.exists() && bankFile.length() > 1000L) {
            return try {
                instance.addVoice(voice.id, bankFile.absolutePath)
                lazilyLoadedVoices.add(voice.id)
                Log.i(TAG, "Lazily loaded voice embedding: ${voice.name} (${voice.id})")
                voice.id
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load voice ${voice.id}, falling back to default: ${e.message}")
                if (lazilyLoadedVoices.contains("default")) "default" else lazilyLoadedVoices.firstOrNull()
            }
        }
        return if (lazilyLoadedVoices.contains("default")) "default" else lazilyLoadedVoices.firstOrNull()
    }

    override fun generate(
        text: String,
        voice: KokoroVoice,
        speed: Float,
        wordTokens: List<WordToken>
    ): Result<GeneratedAudioResult> {
        val chunks = mutableListOf<FloatArray>()
        var totalSamples = 0
        val streamResult = streamGenerate(text, voice, speed) { pcm ->
            chunks.add(pcm)
            totalSamples += pcm.size
            true
        }

        return streamResult.map { stats ->
            val combined = FloatArray(totalSamples)
            var offset = 0
            for (c in chunks) {
                System.arraycopy(c, 0, combined, offset, c.size)
                offset += c.size
            }
            val timings = TimingExtractor.computeWordTimings(wordTokens, stats.audioDurationMs)
            GeneratedAudioResult(
                samples = combined,
                sampleRate = SAMPLE_RATE,
                durationMs = stats.audioDurationMs,
                generationTimeMs = stats.totalGenTimeMs,
                rtf = stats.rtf,
                wordTimings = timings,
                isExactTiming = false
            )
        }
    }

    override fun release() {
        engineLock.withLock {
            releaseInternal()
        }
    }

    private fun releaseInternal() {
        try {
            tts?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing PhononTTS: ${e.message}")
        }
        tts = null
        loadedModelDir = null
        currentVoiceName = null
    }
}

