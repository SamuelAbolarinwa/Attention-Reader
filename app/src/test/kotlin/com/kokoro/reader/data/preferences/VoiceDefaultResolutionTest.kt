package com.kokoro.reader.data.preferences

import com.kokoro.reader.data.model.KokoroVoice
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceDefaultResolutionTest {

    @Test
    fun documentWithoutExplicitVoiceInheritsGlobalDefault() {
        val resolved = ReaderPreferences.resolveInitialVoiceId(
            documentId = "doc_new",
            docLastVoiceId = KokoroVoice.DEFAULT_VOICE_ID,
            globalDefaultVoiceId = "am_michael",
            explicitDocIds = emptySet()
        )
        assertEquals("am_michael", resolved)
    }

    @Test
    fun legacyNonDefaultDocumentVoiceIsPreserved() {
        val resolved = ReaderPreferences.resolveInitialVoiceId(
            documentId = "doc_legacy",
            docLastVoiceId = "bf_emma",
            globalDefaultVoiceId = "am_michael",
            explicitDocIds = emptySet()
        )
        assertEquals("bf_emma", resolved)
    }

    @Test
    fun explicitSystemDefaultChoiceIsNotOverriddenByGlobalDefault() {
        val resolved = ReaderPreferences.resolveInitialVoiceId(
            documentId = "doc_explicit_default",
            docLastVoiceId = KokoroVoice.DEFAULT_VOICE_ID,
            globalDefaultVoiceId = "am_michael",
            explicitDocIds = setOf("doc_explicit_default")
        )
        assertEquals(KokoroVoice.DEFAULT_VOICE_ID, resolved)
    }

    @Test
    fun blankGlobalDefaultFallsBackToSystemDefault() {
        val resolved = ReaderPreferences.resolveInitialVoiceId(
            documentId = "doc_blank",
            docLastVoiceId = "",
            globalDefaultVoiceId = "",
            explicitDocIds = emptySet()
        )
        assertEquals(KokoroVoice.DEFAULT_VOICE_ID, resolved)
    }
}
