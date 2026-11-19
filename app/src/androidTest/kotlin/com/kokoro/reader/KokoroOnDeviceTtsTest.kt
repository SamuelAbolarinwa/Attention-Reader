package com.kokoro.reader

import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kokoro.reader.audio.AudioPlayerEngine
import com.kokoro.reader.data.model.KokoroVoice
import com.kokoro.reader.tts.KokoroModelManager
import com.kokoro.reader.tts.KokoroSherpaBackend
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KokoroOnDeviceTtsTest {

    companion object {
        private const val TAG = "KokoroTTS"
    }

    @Test
    fun testOnDeviceSynthesisAndAudioPlayback() {
        val context = ApplicationProvider.getApplicationContext<KokoroReaderApp>()
        val modelManager = KokoroModelManager(context)
        val installed = modelManager.getInstalledModels()
        assertTrue("At least one Kokoro model must be installed", installed.isNotEmpty())

        val model = installed.first()
        val modelDir = modelManager.getModelDir(model.id)
        Log.i(TAG, "Testing Kokoro model: ${model.name} at ${modelDir.absolutePath}")

        val tts = KokoroSherpaBackend(context)
        val initResult = tts.initialize(modelDir, numThreads = 2)
        assertTrue("TTS Engine initialization must succeed", initResult.isSuccess)
        assertTrue("TTS Engine must report isInitialized()", tts.isInitialized())

        val voice = KokoroVoice.findById("af_heart")
        assertNotNull("Voice Heart must exist", voice)

        val testText = "Hello! Kokoro neural text to speech is running completely offline on your TECNO Spark 40 Pro."
        Log.i(TAG, "Beginning synthesis for test sentence: \"$testText\"")

        val startTime = System.currentTimeMillis()
        val genResult = tts.generate(
            text = testText,
            voice = voice,
            speed = 1.0f,
            wordTokens = emptyList()
        )

        assertTrue("Speech generation must succeed: ${genResult.exceptionOrNull()?.message}", genResult.isSuccess)
        val audio = genResult.getOrThrow()

        val synthTime = System.currentTimeMillis() - startTime
        Log.i(TAG, "SUCCESS! Generated ${audio.samples.size} samples (${audio.durationMs}ms audio) in ${synthTime}ms (RTF: ${String.format("%.3f", audio.rtf)})")

        assertTrue("Samples must not be empty", audio.samples.isNotEmpty())
        assertTrue("Duration must be > 1000ms", audio.durationMs > 1000L)

        // Test Audio Player playback
        val player = AudioPlayerEngine(context)
        player.playPcmChunk(
            pcm16Bytes = audio.pcm16Bytes,
            segmentIndex = 0,
            durationMs = audio.durationMs
        )

        Log.i(TAG, "AudioTrack playback started. Playing audio for ${audio.durationMs}ms...")
        Thread.sleep(audio.durationMs + 500L)
        player.release()
        tts.release()
        Log.i(TAG, "Playback finished successfully!")
    }
}

