package com.kokoro.reader.tts

import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.WordToken
import java.io.File

data class WordTiming(
    val word: String,
    val startMs: Long,
    val endMs: Long
)

data class GeneratedAudioResult(
    val samples: FloatArray,
    val sampleRate: Int = 24000,
    val durationMs: Long,
    val generationTimeMs: Long,
    val rtf: Float,
    val wordTimings: List<WordTiming>,
    val isExactTiming: Boolean = false
) {
    val pcm16Bytes: ByteArray by lazy {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1.0f, 1.0f)
            val pcm16 = (clamped * 32767.0f).toInt().toShort()
            bytes[i * 2] = (pcm16.toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = ((pcm16.toInt() shr 8) and 0xFF).toByte()
        }
        bytes
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as GeneratedAudioResult
        return samples.contentEquals(other.samples) &&
                durationMs == other.durationMs &&
                generationTimeMs == other.generationTimeMs
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + generationTimeMs.hashCode()
        return result
    }
}

data class StreamGenerationStats(
    val samplesCount: Long,
    val sampleRate: Int = 24000,
    val audioDurationMs: Long,
    val ttfaMs: Long,
    val totalGenTimeMs: Long,
    val rtf: Float
)

interface KokoroEngine {
    fun initialize(modelDir: File, numThreads: Int = 2): Result<Unit>
    fun isInitialized(): Boolean
    fun generate(text: String, voice: KokoroVoice, speed: Float = 1.0f, wordTokens: List<WordToken> = emptyList()): Result<GeneratedAudioResult>
    fun streamGenerate(
        text: String,
        voice: KokoroVoice,
        speed: Float = 1.0f,
        onPcmChunk: (FloatArray) -> Boolean
    ): Result<StreamGenerationStats> {
        return generate(text, voice, speed).map { res ->
            if (res.samples.isNotEmpty()) {
                onPcmChunk(res.samples)
            }
            StreamGenerationStats(
                samplesCount = res.samples.size.toLong(),
                sampleRate = res.sampleRate,
                audioDurationMs = res.durationMs,
                ttfaMs = res.generationTimeMs,
                totalGenTimeMs = res.generationTimeMs,
                rtf = res.rtf
            )
        }
    }
    fun availableVoices(): List<String> = emptyList()
    fun release()
}

