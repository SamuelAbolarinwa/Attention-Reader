package com.kokoro.reader.tts

import com.kokoro.reader.data.preferences.ReaderPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class VoiceCatalogAndPitchTest {

    @Test
    fun bundledManifestHas42ValidEnglishVoicesAndNoOggSamples() {
        val assetsRoot = File("src/main/assets/phonon_31m_en").let {
            if (it.exists()) it else File("app/src/main/assets/phonon_31m_en")
        }
        val manifestFile = File(assetsRoot, "voices_manifest.json")
        assertTrue("voices_manifest.json must exist", manifestFile.exists())

        val json = manifestFile.readText(Charsets.UTF_8)
        val ids = Regex(""""voice_id":\s*"([^"]+)"""").findAll(json).map { it.groupValues[1] }.toList()
        val categories = Regex(""""category":\s*"([^"]+)"""").findAll(json).map { it.groupValues[1] }.toList()
        val assetFiles = Regex(""""asset_file":\s*"([^"]+)"""").findAll(json).map { it.groupValues[1] }.toList()

        assertEquals(42, ids.size)
        assertEquals(42, ids.toSet().size)
        assertEquals(16, categories.count { it == "female" })
        assertEquals(14, categories.count { it == "male" })
        assertEquals(12, categories.count { it == "character" })

        for (rel in assetFiles) {
            val f = File(assetsRoot, rel)
            assertTrue("Missing embedding $rel", f.exists() && f.length() > 100_000L)
        }
        val oggFiles = assetsRoot.walkTopDown().filter { it.extension.equals("ogg", ignoreCase = true) }.toList()
        assertTrue("No OGG demo samples should be bundled", oggFiles.isEmpty())
    }

    @Test
    fun pitchSemitoneConversionIsAccurateAndBounded() {
        assertEquals(1.0f, ReaderPreferences.semitonesToPitchRatio(0f), 1e-5f)
        assertTrue(abs(ReaderPreferences.semitonesToPitchRatio(-3f) - 0.8408964f) < 1e-4f)
        assertTrue(abs(ReaderPreferences.semitonesToPitchRatio(2f) - 1.122462f) < 1e-4f)
        assertEquals(ReaderPreferences.semitonesToPitchRatio(-3f), ReaderPreferences.semitonesToPitchRatio(-6f), 1e-5f)
        assertEquals(ReaderPreferences.semitonesToPitchRatio(2f), ReaderPreferences.semitonesToPitchRatio(5f), 1e-5f)
    }
}
