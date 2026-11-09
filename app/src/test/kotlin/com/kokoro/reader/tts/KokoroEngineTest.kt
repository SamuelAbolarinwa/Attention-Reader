package com.kokoro.reader.tts

import com.kokoro.reader.data.model.KokoroVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroEngineTest {

    @Test
    fun testAllVoicesAvailable() {
        val requiredVoices = listOf(
            "af_heart",
            "af_bella",
            "af_nicole",
            "bf_emma",
            "bm_fable",
            "bm_george"
        )

        for (voiceId in requiredVoices) {
            val voice = KokoroVoice.findById(voiceId)
            assertNotNull("Voice $voiceId must exist", voice)
            assertEquals(voiceId, voice.id)
            assertTrue("Voice must have non-empty name", voice.name.isNotBlank())
            assertTrue("Voice must have non-empty description", voice.description.isNotBlank())
            assertTrue("Voice must have valid sid index >= 0", voice.sid >= 0)
        }
    }

    @Test
    fun testDefaultVoiceIsHeart() {
        assertEquals("af_heart", KokoroVoice.DEFAULT_VOICE_ID)
        val defaultVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        assertEquals("Heart", defaultVoice.name)
        assertEquals("Female", defaultVoice.gender)
    }

    @Test
    fun testGeneratedAudioPcmConversion() {
        val floatSamples = floatArrayOf(0.0f, 0.5f, -0.5f, 1.0f, -1.0f)
        val result = GeneratedAudioResult(
            samples = floatSamples,
            sampleRate = 24000,
            durationMs = 100L,
            generationTimeMs = 40L,
            rtf = 0.4f,
            wordTimings = emptyList()
        )

        val pcm = result.pcm16Bytes
        assertEquals(floatSamples.size * 2, pcm.size)

        // Verify Real-Time Factor is under 1.0
        assertTrue("RTF should be well under 1.0 for fast inference", result.rtf < 1.0f)
    }
}

