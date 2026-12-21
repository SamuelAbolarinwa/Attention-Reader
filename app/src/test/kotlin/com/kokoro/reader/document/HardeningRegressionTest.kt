package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.SourceAnchor
import com.kokoro.reader.tts.EngineMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardeningRegressionTest {

    @Test
    fun contentIntegrityDetectsOccurrenceLossOfRepeatedTokens() {
        val source = listOf("The robot moves forward. The robot moves forward.")
        // Only one occurrence retained -> old Set-based check passed at 100%, occurrence-aware must flag 50%
        val output = listOf(
            DocumentBlock(
                id = "b0",
                documentId = "doc1",
                type = BlockType.PARAGRAPH,
                displayText = "The robot moves forward.",
                speakableText = "The robot moves forward.",
                anchor = SourceAnchor(pageIndex = 0),
                orderIndex = 0
            )
        )
        val report = ContentIntegrity.verifyPageIntegrity(pageIndex = 0, sourceTexts = source, outputBlocks = output)
        assertTrue(report.fallbackTriggered)
        assertEquals(8, report.sourceTokens)
        assertEquals(4, report.retainedTokens)
        assertEquals(0.5f, report.coverageRatio, 1e-4f)
    }

    @Test
    fun paragraphRepairerCleansArtefactsAndRejoinsWordAcrossInterveningFigure() {
        val blocks = listOf(
            DocumentBlock(
                id = "p11",
                documentId = "doc1",
                type = BlockType.PARAGRAPH,
                displayText = "An im\uFFFEportant paradigm in which intel",
                speakableText = "An im\uFFFEportant paradigm in which intel",
                anchor = SourceAnchor(pageIndex = 10, rects = listOf(NormalizedRect(0.1f, 0.8f, 0.9f, 0.9f))),
                orderIndex = 0
            ),
            DocumentBlock(
                id = "fig12",
                documentId = "doc1",
                type = BlockType.CAPTION,
                displayText = "Figure 1.1: Perception-action loop.",
                speakableText = "Figure 1.1: Perception-action loop.",
                anchor = SourceAnchor(pageIndex = 11, rects = listOf(NormalizedRect(0.1f, 0.4f, 0.9f, 0.45f))),
                orderIndex = 1
            ),
            DocumentBlock(
                id = "p12",
                documentId = "doc1",
                type = BlockType.PARAGRAPH,
                displayText = "ligent behavior arises through direct perception-action coupling.",
                speakableText = "ligent behavior arises through direct perception-action coupling.",
                anchor = SourceAnchor(pageIndex = 11, rects = listOf(NormalizedRect(0.1f, 0.5f, 0.9f, 0.6f))),
                orderIndex = 2
            )
        )

        val repaired = ParagraphRepairer.repairBlocks(blocks)
        assertEquals(2, repaired.size)
        assertEquals(BlockType.PARAGRAPH, repaired[0].type)
        assertTrue(repaired[0].displayText.contains("important paradigm"))
        assertTrue(repaired[0].displayText.contains("intelligent behavior arises"))
        assertFalse(repaired[0].displayText.contains("\uFFFE"))
        assertEquals(BlockType.CAPTION, repaired[1].type)
        assertEquals("Figure 1.1: Perception-action loop.", repaired[1].displayText)
    }

    @Test
    fun prosodyControllerTunesPausesAndProtectsTechnicalColons() {
        assertEquals(720L, ProsodyController.targetTrailingPauseMs("Chapter 1", isHeading = true))
        assertEquals(600L, ProsodyController.targetTrailingPauseMs("End of paragraph.", isParagraphEnd = true))
        assertEquals(380L, ProsodyController.targetTrailingPauseMs("Is this ready?"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("Meet at 10:30"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("Aspect ratio 3:2"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("Visit https://example.com"))
        assertEquals("structure", ProsodyController.cleanExtractionArtefacts("struc\uFFFEture\u00AD"))
    }

    @Test
    fun engineMetadataIsSingleSourceOfTruth() {
        assertEquals("Phonon 13.3M EN", EngineMetadata.MODEL_NAME)
        assertEquals("Q8_0", EngineMetadata.MODEL_PRECISION)
        assertEquals("model.q8.gguf", EngineMetadata.MODEL_ASSET_FILE)
        assertEquals(23, EngineMetadata.LAYOUT_CLASS_COUNT)
        assertEquals(42, EngineMetadata.voiceCount)
    }
}
