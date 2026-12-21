package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechNormalizationTest {

    @Test
    fun decorativeBulletsFourDotsAndSeparatorsAreNeverSpokenOrEmptyStalled() {
        assertEquals("", TextNormalizer.normalize("...."))
        assertFalse(TextNormalizer.isSpeakable(TextNormalizer.normalize("....")))

        assertEquals("", TextNormalizer.normalize("• ◦ ▪ ▫ ● ○ ◆ ◇ ► ‣ ⁃ ✓ ✔"))
        assertEquals("", TextNormalizer.normalize("------"))
        assertEquals("", TextNormalizer.normalize("\uE001\uFFFE\u200B\u00AD"))

        val listNormalized = TextNormalizer.normalize("• Robot learning • Computer vision • Intelligent control")
        assertFalse(listNormalized.contains("•"))
        assertEquals("Robot learning. Computer vision. Intelligent control", listNormalized)
    }

    @Test
    fun preservesAcademicAndMathNotationWhileNormalizingOperators() {
        val sample = "Complexity is O(n²) with error ±15 mm, 10⁻⁴ tolerance, 4.63/5.00 score, 95%, 3 × 3 kernel, 1.7× speedup, mAP@0.5, VLA-7B, LoRA, ROS 2."
        val norm = TextNormalizer.normalize(sample)
        assertTrue(norm.contains("O(n²)"))
        assertTrue(norm.contains("plus or minus 15 mm"))
        assertTrue(norm.contains("10⁻⁴"))
        assertTrue(norm.contains("4.63/5.00"))
        assertTrue(norm.contains("95 percent"))
        assertTrue(norm.contains("3 by 3"))
        assertTrue(norm.contains("1.7 times"))
        assertTrue(norm.contains("mAP@0.5"))
        assertTrue(norm.contains("VLA-7B"))
        assertTrue(norm.contains("LoRA"))
        assertTrue(norm.contains("ROS 2"))
    }

    @Test
    fun skipsOnlyDenseNumericCitationsAndKeepsDisplayTextIntact() {
        val raw = "Transformers outperform RNNs [1, 2, 3] in this benchmark [sic]."
        val block = DocumentBlock(
            id = "b0",
            documentId = "doc",
            orderIndex = 0,
            type = BlockType.PARAGRAPH,
            displayText = raw,
            speakableText = raw,
            anchor = SourceAnchor()
        )
        val segments = TextSegmenter.segmentBlocks("doc", listOf(block))
        assertEquals(raw, segments[0].text)

        val skipped = TextNormalizer.normalize(raw, skipNumericCitations = true)
        assertFalse(skipped.contains("[1, 2, 3]"))
        assertTrue(skipped.contains("[sic]"))
    }

    @Test
    fun prosodyAssignsStructuralPausesAndProtectsTechnicalColons() {
        assertEquals(720L, ProsodyController.targetTrailingPauseMs("Research Interests", isHeading = true))
        assertEquals(600L, ProsodyController.targetTrailingPauseMs("End of paragraph.", isParagraphEnd = true))
        assertEquals(360L, ProsodyController.targetTrailingPauseMs("Computer vision", isListItem = true))
        assertEquals(240L, ProsodyController.targetTrailingPauseMs("The objectives are:"))
        assertEquals(220L, ProsodyController.targetTrailingPauseMs("First part;"))
        assertEquals(120L, ProsodyController.targetTrailingPauseMs("Perception,"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("Meeting at 12:30"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("Ratio is 1:5"))
        assertEquals(280L, ProsodyController.targetTrailingPauseMs("See https://example.com"))
    }

    @Test
    fun headingAndListFlagsPropagateToSegments() {
        val blocks = listOf(
            DocumentBlock("h0", "doc", 0, BlockType.HEADING, headingLevel = 2, displayText = "Education", speakableText = "Education"),
            DocumentBlock("l1", "doc", 1, BlockType.LIST_ITEM, displayText = "• Robot learning", speakableText = "• Robot learning"),
            DocumentBlock("p2", "doc", 2, BlockType.PARAGRAPH, displayText = "Federal University details follow here.", speakableText = "Federal University details follow here.")
        )
        val segs = TextSegmenter.segmentBlocks("doc", blocks)
        assertEquals(3, segs.size)
        assertTrue(segs[0].isHeading)
        assertTrue(segs[1].isListItem)
        assertFalse(segs[2].isHeading)
        assertFalse(segs[2].isListItem)
    }
}
