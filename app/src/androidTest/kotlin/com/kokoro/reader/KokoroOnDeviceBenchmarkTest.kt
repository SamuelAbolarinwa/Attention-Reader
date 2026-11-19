package com.kokoro.reader

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.tts.KokoroModelManager
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class KokoroOnDeviceBenchmarkTest {

    companion object {
        private const val TAG = "KokoroBenchmark"
        private const val SHORT_CHUNK_TEXT = "Kokoro Reader is an advanced on-device neural reader for Android." // 10 words
    }

    @Test
    fun benchmarkInt8TwoThreads() {
        val context = ApplicationProvider.getApplicationContext<KokoroReaderApp>()
        val modelManager = KokoroModelManager(context)
        val modelDir = modelManager.getModelDir("kokoro_int8_multi_lang_v1_0")

        val modelFile = File(modelDir, "model.int8.onnx")
        val voicesFile = File(modelDir, "voices.bin")
        val tokensFile = File(modelDir, "tokens.txt")
        val lexiconUs = File(modelDir, "lexicon-us-en.txt")
        val lexiconGb = File(modelDir, "lexicon-gb-en.txt")
        val lexiconPath = "${lexiconUs.absolutePath},${lexiconGb.absolutePath}"

        val voice = KokoroVoice.findById("af_heart")
        val sid = voice.sid

        for (threads in listOf(2, 1)) {
            val loadStart = System.currentTimeMillis()
            val kokoroConfig = OfflineTtsKokoroModelConfig().apply {
                this.model = modelFile.absolutePath
                this.voices = voicesFile.absolutePath
                this.tokens = tokensFile.absolutePath
                this.lexicon = lexiconPath
                this.lengthScale = 1.0f
            }
            val modelConfig = OfflineTtsModelConfig().apply {
                this.kokoro = kokoroConfig
                this.numThreads = threads
                this.debug = false
                this.provider = "cpu"
            }
            val ttsConfig = OfflineTtsConfig().apply {
                this.model = modelConfig
                this.maxNumSentences = 1
            }

            val tts = OfflineTts(null, ttsConfig)
            val loadMs = System.currentTimeMillis() - loadStart

            // Run Short Chunk Benchmark (10 words)
            val shortStart = System.currentTimeMillis()
            val shortAudio = tts.generate(SHORT_CHUNK_TEXT, sid, 1.0f)
            val shortSynthMs = System.currentTimeMillis() - shortStart
            val shortAudioMs = (shortAudio.samples.size.toDouble() / shortAudio.sampleRate * 1000).toLong()
            val shortRtf = if (shortAudioMs > 0) shortSynthMs.toFloat() / shortAudioMs else 0f

            System.out.println("KOKORO_BENCH_RESULT: Threads=$threads | Load=${loadMs}ms | Synth=${shortSynthMs}ms | Audio=${shortAudioMs}ms | RTF=${String.format("%.3f", shortRtf)}")
            Log.e(TAG, "KOKORO_BENCH_RESULT: Threads=$threads | Load=${loadMs}ms | Synth=${shortSynthMs}ms | Audio=${shortAudioMs}ms | RTF=${String.format("%.3f", shortRtf)}")

            tts.free()
        }
    }
}
