package com.kokoro.reader.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextNormalizerTest {

    @Test
    fun testNormalizeAbbreviations() {
        val input = "Dr. Smith met with Mr. Johnson and Prof. Davis at St. Jude."
        val normalized = TextNormalizer.normalize(input)
        assertTrue(normalized.contains("Doctor Smith"))
        assertTrue(normalized.contains("Mister Johnson"))
        assertTrue(normalized.contains("Professor Davis"))
        assertTrue(normalized.contains("Saint Jude"))
    }

    @Test
    fun testNormalizeDecimals() {
        val input = "The constant pi is approximately 3.14."
        val normalized = TextNormalizer.normalize(input)
        assertTrue(normalized.contains("3 point 1 4"))
    }

    @Test
    fun testNormalizeYears() {
        val input = "In 2026, Kokoro Reader was developed."
        val normalized = TextNormalizer.normalize(input)
        assertTrue(normalized.contains("twenty twenty-six"))

        val pastYear = "The event happened in 1999."
        val normPast = TextNormalizer.normalize(pastYear)
        assertTrue(normPast.contains("nineteen ninety-nine"))
    }

    @Test
    fun testNormalizeCurrencyAndPercentage() {
        val input = "The subscription fee was $100 with a 20% discount."
        val normalized = TextNormalizer.normalize(input)
        assertTrue(normalized.contains("100 dollars"))
        assertTrue(normalized.contains("20 percent"))
    }

    @Test
    fun testNormalizeLigaturesAndQuotes() {
        val input = "\uFB01rst \uFB02ight with \u201Csmart quotes\u201D."
        val normalized = TextNormalizer.normalize(input)
        assertEquals("first flight with \"smart quotes\".", normalized)
    }

    @Test
    fun testEmptyAndBlankStrings() {
        assertEquals("", TextNormalizer.normalize(""))
        assertEquals("", TextNormalizer.normalize("   \n\t  "))
    }
}

