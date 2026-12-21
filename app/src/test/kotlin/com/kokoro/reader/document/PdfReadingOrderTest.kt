package com.kokoro.reader.document

import com.kokoro.reader.data.model.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Test

class PdfReadingOrderTest {

    private data class MockLine(val text: String, val rect: NormalizedRect)

    @Test
    fun doesNotSplitCvOrPublicationTitleWithRightAlignedDateAsFakeColumn() {
        val lines = listOf(
            MockLine("Deep Learning for Traffic Flow Prediction on the", NormalizedRect(0.08f, 0.12f, 0.68f, 0.14f)),
            MockLine("2024 – 2025", NormalizedRect(0.76f, 0.12f, 0.92f, 0.14f)),
            MockLine("Road Network", NormalizedRect(0.08f, 0.15f, 0.28f, 0.17f)),
            MockLine("Published in IEEE Transactions on Intelligent Transport", NormalizedRect(0.08f, 0.18f, 0.72f, 0.20f))
        )

        val ordered = GeometricReadingOrder.orderLines(lines) { it.rect }.map { it.text }
        // "Road Network" must stay immediately after its title line, NOT pushed behind publication details
        val titleIdx = ordered.indexOf("Deep Learning for Traffic Flow Prediction on the")
        val contIdx = ordered.indexOf("Road Network")
        assertTrue(contIdx > titleIdx)
        assertTrue(ordered.indexOf("Published in IEEE Transactions on Intelligent Transport") > contIdx)
    }

    @Test
    fun preservesGenuineTwoColumnAcademicOrdering() {
        val lines = listOf(
            MockLine("L1", NormalizedRect(0.05f, 0.10f, 0.45f, 0.13f)),
            MockLine("L2", NormalizedRect(0.05f, 0.15f, 0.45f, 0.18f)),
            MockLine("L3", NormalizedRect(0.05f, 0.20f, 0.45f, 0.23f)),
            MockLine("L4", NormalizedRect(0.05f, 0.25f, 0.45f, 0.28f)),
            MockLine("R1", NormalizedRect(0.55f, 0.10f, 0.95f, 0.13f)),
            MockLine("R2", NormalizedRect(0.55f, 0.15f, 0.95f, 0.18f)),
            MockLine("R3", NormalizedRect(0.55f, 0.20f, 0.95f, 0.23f)),
            MockLine("R4", NormalizedRect(0.55f, 0.25f, 0.95f, 0.28f))
        )

        val ordered = GeometricReadingOrder.orderLines(lines) { it.rect }.map { it.text }
        assertEquals(listOf("L1", "L2", "L3", "L4", "R1", "R2", "R3", "R4"), ordered)
    }

    private fun assertTrue(condition: Boolean) = org.junit.Assert.assertTrue(condition)
}
