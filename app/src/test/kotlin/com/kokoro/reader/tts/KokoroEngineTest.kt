package com.kokoro.reader.tts

import com.kokoro.reader.data.model.KokoroVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroEngineTest {

    @Test
    fun testDefaultVoiceFallbackExists() {
        val defaultVoice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        assertNotNull("Default voice must exist", defaultVoice)
        assertEquals("default", defaultVoice.id)
        assertEquals("Male", defaultVoice.gender)
        assertEquals("NbpkqMVS3CJeq2j8", KokoroVoice.ZOEY_VOICE_ID)
    }

    @Test
    fun testPhononModelCatalogHasQ4KPrimary() {
        assertEquals("phonon_31m_en_q4k", KokoroModelCatalog.ALL_VARIANTS.first().id)
        assertEquals("Q4_K", KokoroModelCatalog.PHONON_31M_EN_Q4K.precision)
        assertTrue(
            KokoroModelCatalog.PHONON_31M_EN_Q4K.files.any { it.relativePath == "model.q4k.gguf" }
        )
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
        assertTrue("RTF should be well under 1.0 for fast inference", result.rtf < 1.0f)
    }
}
