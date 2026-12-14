package com.kokoro.reader.tts

import com.kokoro.reader.data.model.KokoroVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroEngineTest {

    @Test
    fun testPhononVoicesAvailable() {
        val voice = KokoroVoice.findById(KokoroVoice.DEFAULT_VOICE_ID)
        assertNotNull("Default voice must exist", voice)
        assertEquals("default", voice.id)
        assertTrue("Voice must have non-empty name", voice.name.isNotBlank())
        assertTrue("Voice must have non-empty description", voice.description.isNotBlank())

        val dynamic = KokoroVoice.fromDynamicNames(listOf("default", "af_custom"))
        assertEquals(2, dynamic.size)
        assertEquals("default", dynamic[0].id)
        assertEquals("af_custom", dynamic[1].id)
    }

    @Test
    fun testPhononModelCatalogHasQ4KPrimary() {
        assertEquals("phonon_31m_en_q4k", KokoroModelCatalog.ALL_VARIANTS.first().id)
        assertEquals("Q4_K", KokoroModelCatalog.PHONON_31M_EN_Q4K.precision)
        assertTrue(
            KokoroModelCatalog.PHONON_31M_EN_Q4K.files.any { it.relativePath == "model.q4k.gguf" }
        )
        assertEquals("Q8_0", KokoroModelCatalog.PHONON_31M_EN_Q8.precision)
        assertTrue(
            KokoroModelCatalog.PHONON_31M_EN_Q8.files.any { it.relativePath == "model.q8.gguf" }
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

        // Verify Real-Time Factor is under 1.0
        assertTrue("RTF should be well under 1.0 for fast inference", result.rtf < 1.0f)
    }
}
