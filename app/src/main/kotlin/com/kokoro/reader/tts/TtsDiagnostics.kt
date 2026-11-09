package com.kokoro.reader.tts

import android.os.Debug
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiagnosticSnapshot(
    val selectedModel: String = "Kokoro-82M Multi-Lang",
    val modelPrecision: String = "INT8 / FP32",
    val modelLoadTimeMs: Long = 0L,
    val timeToFirstAudioMs: Long = 0L,
    val timeToFirstAudibleMs: Long = 0L,
    val lastGenDurationMs: Long = 0L,
    val lastAudioDurationMs: Long = 0L,
    val realTimeFactor: Float = 0f,
    val averageRtf: Float = 0f,
    val queueBufferDurationSec: Float = 0f,
    val totalCacheHits: Int = 0,
    val totalCacheMisses: Int = 0,
    val cacheHitRate: Float = 0f,
    val inferenceMemoryMb: Float = 0f,
    val threadCount: Int = 2,
    val totalChunksSynthesized: Int = 0,
    val lastUpdated: Long = System.currentTimeMillis()
)

object TtsDiagnosticsTracker {

    private val _snapshot = MutableStateFlow(DiagnosticSnapshot())
    val snapshot: StateFlow<DiagnosticSnapshot> = _snapshot.asStateFlow()

    private val rtfHistory = mutableListOf<Float>()
    private val eventLogs = mutableListOf<String>()

    fun recordModelLoad(modelName: String, precision: String, loadTimeMs: Long, threads: Int) {
        val memMb = getUsedMemoryMb()
        _snapshot.value = _snapshot.value.copy(
            selectedModel = modelName,
            modelPrecision = precision,
            modelLoadTimeMs = loadTimeMs,
            threadCount = threads,
            inferenceMemoryMb = memMb,
            lastUpdated = System.currentTimeMillis()
        )
        logEvent("Model Loaded: $modelName in ${loadTimeMs}ms with $threads threads. Mem: ${memMb}MB")
    }

    fun recordTimeToFirstAudio(latencyMs: Long) {
        _snapshot.value = _snapshot.value.copy(
            timeToFirstAudioMs = latencyMs,
            lastUpdated = System.currentTimeMillis()
        )
        logEvent("Time to First Audio: ${latencyMs}ms")
    }

    fun recordTimeToFirstAudible(playbackLatencyMs: Long) {
        _snapshot.value = _snapshot.value.copy(
            timeToFirstAudibleMs = playbackLatencyMs,
            lastUpdated = System.currentTimeMillis()
        )
        logEvent("Time to Audible Playback: ${playbackLatencyMs}ms")
    }

    fun recordGeneration(genDurationMs: Long, audioDurationMs: Long, isCacheHit: Boolean) {
        val current = _snapshot.value
        val newHits = if (isCacheHit) current.totalCacheHits + 1 else current.totalCacheHits
        val newMisses = if (!isCacheHit) current.totalCacheMisses + 1 else current.totalCacheMisses
        val totalRequests = newHits + newMisses
        val hitRate = if (totalRequests > 0) newHits.toFloat() / totalRequests else 0f

        val rtf = if (!isCacheHit && audioDurationMs > 0) {
            genDurationMs.toFloat() / audioDurationMs
        } else {
            0f
        }

        if (!isCacheHit && rtf > 0f) {
            rtfHistory.add(rtf)
            if (rtfHistory.size > 50) rtfHistory.removeAt(0)
        }

        val avgRtf = if (rtfHistory.isNotEmpty()) rtfHistory.average().toFloat() else 0f
        val memMb = getUsedMemoryMb()

        _snapshot.value = current.copy(
            lastGenDurationMs = genDurationMs,
            lastAudioDurationMs = audioDurationMs,
            realTimeFactor = rtf,
            averageRtf = avgRtf,
            totalCacheHits = newHits,
            totalCacheMisses = newMisses,
            cacheHitRate = hitRate,
            inferenceMemoryMb = memMb,
            totalChunksSynthesized = current.totalChunksSynthesized + 1,
            lastUpdated = System.currentTimeMillis()
        )

        val logMsg = if (isCacheHit) {
            "Audio served from Cache in ${genDurationMs}ms (audio: ${audioDurationMs}ms)"
        } else {
            "Synthesized in ${genDurationMs}ms (audio: ${audioDurationMs}ms, RTF: ${"%.2f".format(rtf)})"
        }
        logEvent(logMsg)
    }

    fun updateBufferDuration(bufferSec: Float) {
        _snapshot.value = _snapshot.value.copy(queueBufferDurationSec = bufferSec)
    }

    private fun getUsedMemoryMb(): Float {
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        return usedBytes.toFloat() / (1024 * 1024)
    }

    private fun logEvent(msg: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(eventLogs) {
            eventLogs.add("[$timestamp] $msg")
            if (eventLogs.size > 200) eventLogs.removeAt(0)
        }
    }

    fun exportDiagnosticsToCsv(outputFile: File): Result<File> {
        return try {
            val current = _snapshot.value
            val sb = StringBuilder()
            sb.append("Metric,Value\n")
            sb.append("Model,${current.selectedModel}\n")
            sb.append("Precision,${current.modelPrecision}\n")
            sb.append("Threads,${current.threadCount}\n")
            sb.append("Model Load Time (ms),${current.modelLoadTimeMs}\n")
            sb.append("Time to First Audio (ms),${current.timeToFirstAudioMs}\n")
            sb.append("Time to First Audible (ms),${current.timeToFirstAudibleMs}\n")
            sb.append("Last Generation Time (ms),${current.lastGenDurationMs}\n")
            sb.append("Last Audio Duration (ms),${current.lastAudioDurationMs}\n")
            sb.append("Last RTF,${"%.3f".format(current.realTimeFactor)}\n")
            sb.append("Average RTF,${"%.3f".format(current.averageRtf)}\n")
            sb.append("Queue Buffer Duration (s),${"%.1f".format(current.queueBufferDurationSec)}\n")
            sb.append("Cache Hit Rate,${"%.1f".format(current.cacheHitRate * 100)}%\n")
            sb.append("Cache Hits,${current.totalCacheHits}\n")
            sb.append("Cache Misses,${current.totalCacheMisses}\n")
            sb.append("Heap Memory (MB),${"%.1f".format(current.inferenceMemoryMb)}\n\n")

            sb.append("Event Logs:\n")
            synchronized(eventLogs) {
                eventLogs.forEach { sb.append(it).append("\n") }
            }

            outputFile.writeText(sb.toString(), Charsets.UTF_8)
            Result.success(outputFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

