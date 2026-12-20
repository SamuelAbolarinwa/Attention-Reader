package com.kokoro.reader.document

import com.kokoro.reader.data.model.BlockType
import com.kokoro.reader.data.model.DocumentBlock
import com.kokoro.reader.data.model.SourceAnchor
import org.junit.Assert.assertEquals
import org.junit.Test

class ParagraphRepairerTest {

    private fun para(id: String, idx: Int, text: String) = DocumentBlock(
        id = id,
        documentId = "doc1",
        orderIndex = idx,
        type = BlockType.PARAGRAPH,
        displayText = text,
        speakableText = text,
        anchor = SourceAnchor()
    )

    @Test
    fun joinsWrappedProseAndPreservesHeading() {
        val blocks = listOf(
            para("b0", 0, "I hope to pursue a PhD in robot learning after"),
            para("b1", 1, "completing the MPhil. We build solutions of their own,"),
            para("b2", 2, "though I remain open to advancing"),
            para("b3", 3, "the field."),
            para("b4", 4, "Motivation for Applying (1500 characters)")
        )

        val repaired = ParagraphRepairer.repairBlocks(blocks)

        assertEquals(2, repaired.size)
        assertEquals(BlockType.PARAGRAPH, repaired[0].type)
        assertEquals(
            "I hope to pursue a PhD in robot learning after completing the MPhil. We build solutions of their own, though I remain open to advancing the field.",
            repaired[0].displayText
        )
        assertEquals(BlockType.HEADING, repaired[1].type)
        assertEquals("Motivation for Applying (1500 characters)", repaired[1].displayText)
    }

    @Test
    fun doesNotJoinAcrossListsOrTerminalPeriods() {
        val blocks = listOf(
            para("b0", 0, "First complete paragraph."),
            DocumentBlock("b1", "doc1", 1, BlockType.LIST_ITEM, displayText = "Item one", speakableText = "Item one", anchor = SourceAnchor()),
            para("b2", 2, "Second paragraph.")
        )

        val repaired = ParagraphRepairer.repairBlocks(blocks)
        assertEquals(3, repaired.size)
    }
}
