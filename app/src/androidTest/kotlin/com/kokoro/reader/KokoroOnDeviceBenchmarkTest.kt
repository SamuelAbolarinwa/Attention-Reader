package com.kokoro.reader

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.PhononBackend
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KokoroOnDeviceBenchmarkTest {

    companion object {
        private const val TAG = "PhononBenchmark"
        private const val SHORT_CHUNK_TEXT = "Personal Reader is an advanced on-device neural reader for Android."
    }

    @Test
    fun benchmarkPhononThreads() {
        val context = ApplicationProvider.getApplicationContext<KokoroReaderApp>()
        val modelManager = KokoroModelManager(context)
        val installed = modelManager.getInstalledModels()
        assertTrue("Phonon model must be installed for benchmark", installed.isNotEmpty())
        val modelDir = modelManager.getModelDir(installed.first().id)
        val voice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)

        for (threads in listOf(2, 1)) {
            val tts = PhononBackend(context)
            val loadStart = System.currentTimeMillis()
            val init = tts.initialize(modelDir, numThreads = threads)
            assertTrue("Init failed: ${init.exceptionOrNull()?.message}", init.isSuccess)
            val loadMs = System.currentTimeMillis() - loadStart

            val stats = tts.streamGenerate(SHORT_CHUNK_TEXT, voice, 1.0f) { true }.getOrThrow()

            val line = "PHONON_BENCH_RESULT: Model=${installed.first().id} | Threads=$threads | Load=${loadMs}ms | TTFA=${stats.ttfaMs}ms | Synth=${stats.totalGenTimeMs}ms | Audio=${stats.audioDurationMs}ms | RTF=${String.format("%.3f", stats.rtf)}"
            System.out.println(line)
            Log.e(TAG, line)

            tts.release()
        }
    }
}
