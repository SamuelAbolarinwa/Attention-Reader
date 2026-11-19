package com.kokoro.reader.tts

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.data.model.WordToken
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class KokoroSherpaBackend(private val context: Context) : KokoroEngine {

    companion object {
        private const val TAG = "KokoroSherpaBackend"
        private const val LOGCAT_TAG = "KokoroTTS"
        const val SAMPLE_RATE = 24000
    }

    private var offlineTts: OfflineTts? = null
    @Volatile
    private var isEngineReady = false
    private var modelDirRef: File? = null
    private var currentThreads: Int = 2
    private val synthesisLock = ReentrantLock()

    override fun initialize(modelDir: File, numThreads: Int): Result<Unit> {
        return try {
            // Check if already initialized with the same model directory and thread count
            if (isEngineReady && offlineTts != null && modelDirRef?.absolutePath == modelDir.absolutePath && currentThreads == numThreads) {
                Log.i(LOGCAT_TAG, "Kokoro engine is already warm and initialized with ${modelDir.name} ($numThreads threads). Reusing instance.")
                return Result.success(Unit)
            }

            val startTime = System.currentTimeMillis()
            modelDirRef = modelDir
            currentThreads = numThreads

            // Pick INT8 quantized model if available for ~3x faster inference, else fallback to FP32
            val modelFile = when {
                File(modelDir, "model.int8.onnx").exists() -> File(modelDir, "model.int8.onnx")
                File(modelDir, "model.onnx").exists() -> File(modelDir, "model.onnx")
                else -> File(modelDir, "model.onnx")
            }
            val voicesFile = File(modelDir, "voices.bin")
            val tokensFile = File(modelDir, "tokens.txt")
            val dataDir = File(modelDir, "espeak-ng-data")
            val lexiconUsFile = File(modelDir, "lexicon-us-en.txt")
            val lexiconGbFile = File(modelDir, "lexicon-gb-en.txt")

            if (!modelFile.exists() || !voicesFile.exists() || !tokensFile.exists()) {
                val err = "Missing required model files in ${modelDir.absolutePath}"
                Log.e(TAG, err)
                Log.e(LOGCAT_TAG, err)
                return Result.failure(IllegalStateException(err))
            }

            val lexiconPath = when {
                lexiconUsFile.exists() && lexiconGbFile.exists() ->
                    "${lexiconUsFile.absolutePath},${lexiconGbFile.absolutePath}"
                lexiconUsFile.exists() -> lexiconUsFile.absolutePath
                lexiconGbFile.exists() -> lexiconGbFile.absolutePath
                else -> ""
            }

            val precision = if (modelFile.name.contains("int8")) "INT8" else "FP32"
            Log.i(TAG, "Initializing Sherpa-ONNX Kokoro-82M engine ($precision)...")
            Log.i(LOGCAT_TAG, "Initializing Sherpa-ONNX Kokoro-82M engine ($precision)...")
            Log.i(LOGCAT_TAG, "Model: ${modelFile.name} (${modelFile.length() / (1024 * 1024)}MB)")
            Log.i(LOGCAT_TAG, "Voices: ${voicesFile.name} (${voicesFile.length() / (1024 * 1024)}MB)")
            Log.i(LOGCAT_TAG, "Tokens: ${tokensFile.name}")
            Log.i(LOGCAT_TAG, "Lexicon: $lexiconPath")
            Log.i(LOGCAT_TAG, "Threads: $numThreads")

            // Release any existing instance safely
            release()

            try {
                val kokoroConfig = OfflineTtsKokoroModelConfig().apply {
                    this.model = modelFile.absolutePath
                    this.voices = voicesFile.absolutePath
                    this.tokens = tokensFile.absolutePath
                    if (dataDir.exists()) {
                        this.dataDir = dataDir.absolutePath
                    }
                    this.lexicon = lexiconPath
                    this.dictDir = ""
                    this.lengthScale = 1.0f
                }

                val modelConfig = OfflineTtsModelConfig().apply {
                    this.kokoro = kokoroConfig
                    this.numThreads = numThreads.coerceIn(1, 4)
                    this.debug = false
                    this.provider = "cpu"
                }

                val ttsConfig = OfflineTtsConfig().apply {
                    this.model = modelConfig
                    this.maxNumSentences = 1
                }

                // Construct Sherpa-ONNX OfflineTts from local files (assetManager = null)
                val tts = OfflineTts(null, ttsConfig)
                offlineTts = tts
                isEngineReady = true

                val loadDuration = System.currentTimeMillis() - startTime
                TtsDiagnosticsTracker.recordModelLoad(
                    modelName = "Kokoro-82M ($precision)",
                    precision = precision,
                    loadTimeMs = loadDuration,
                    threads = numThreads
                )
                val msg = "Sherpa-ONNX Kokoro-82M ($precision) initialized successfully in ${loadDuration}ms (sampleRate=${tts.sampleRate()})"
                Log.i(TAG, msg)
                Log.i(LOGCAT_TAG, msg)
                Result.success(Unit)
            } catch (t: Throwable) {
                Log.e(TAG, "Native Sherpa-ONNX initialization failed: ${t.message}", t)
                Log.e(LOGCAT_TAG, "Native Sherpa-ONNX initialization failed: ${t.message}", t)
                isEngineReady = false
                Result.failure(t)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing Kokoro engine", e)
            Log.e(LOGCAT_TAG, "Error initializing Kokoro engine: ${e.message}", e)
            isEngineReady = false
            Result.failure(e)
        }
    }

    override fun isInitialized(): Boolean = isEngineReady && offlineTts != null

    override fun generate(
        text: String,
        voice: KokoroVoice,
        speed: Float,
        wordTokens: List<WordToken>
    ): Result<GeneratedAudioResult> {
        if (!isEngineReady) {
            val err = "Kokoro engine is not initialized"
            Log.e(TAG, err)
            Log.e(LOGCAT_TAG, err)
            return Result.failure(IllegalStateException(err))
        }

        return try {
            val tts = offlineTts
                ?: return Result.failure(IllegalStateException("offlineTts is null"))

            val clampedSpeed = speed.coerceIn(0.5f, 2.5f)
            Log.d(TAG, "Synthesizing text with voice ${voice.name} (sid=${voice.sid}, speed=$clampedSpeed): \"$text\"")
            Log.d(LOGCAT_TAG, "Synthesizing text with voice ${voice.name} (sid=${voice.sid}, speed=$clampedSpeed): \"$text\"")

            val audio: GeneratedAudio
            val genDurationMs: Long
            // Sherpa-ONNX C++ instance must be synchronized against concurrent calls
            synthesisLock.withLock {
                val synthStart = System.currentTimeMillis()
                audio = tts.generate(
                    text = text,
                    sid = voice.sid,
                    speed = clampedSpeed
                )
                genDurationMs = System.currentTimeMillis() - synthStart
            }

            val audioSamples = audio.samples
            val sampleRate = if (audio.sampleRate > 0) audio.sampleRate else SAMPLE_RATE

            if (audioSamples.isEmpty()) {
                val err = "Kokoro generated 0 samples for text: \"$text\""
                Log.w(TAG, err)
                Log.w(LOGCAT_TAG, err)
                return Result.failure(IllegalStateException(err))
            }
            val audioDurationMs = (audioSamples.size.toDouble() / sampleRate * 1000).toLong()
            val rtf = if (audioDurationMs > 0) genDurationMs.toFloat() / audioDurationMs else 0f

            val wordTimings = TimingExtractor.computeWordTimings(
                words = wordTokens,
                totalDurationMs = audioDurationMs,
                isExactFromModel = false
            )

            TtsDiagnosticsTracker.recordGeneration(
                genDurationMs = genDurationMs,
                audioDurationMs = audioDurationMs,
                isCacheHit = false
            )

            val logMsg = "TTS synthesis complete: ${audioSamples.size} samples ($audioDurationMs ms) generated in ${genDurationMs}ms (RTF: ${String.format("%.3f", rtf)})"
            Log.i(TAG, logMsg)
            Log.i(LOGCAT_TAG, logMsg)

            Result.success(
                GeneratedAudioResult(
                    samples = audioSamples,
                    sampleRate = sampleRate,
                    durationMs = audioDurationMs,
                    generationTimeMs = genDurationMs,
                    rtf = rtf,
                    wordTimings = wordTimings
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Speech generation failed for text: $text", e)
            Log.e(LOGCAT_TAG, "Speech generation failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    override fun release() {
        synthesisLock.withLock {
            try {
                offlineTts?.free()
                offlineTts = null
            } catch (e: Exception) {
                Log.w(TAG, "Error releasing OfflineTts: ${e.message}")
            } finally {
                isEngineReady = false
            }
        }
    }
}
