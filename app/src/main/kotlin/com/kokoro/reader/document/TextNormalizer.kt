package com.kokoro.reader.document

import java.util.regex.Pattern

object TextNormalizer {

    private val ABBREVIATIONS = mapOf(
        Pattern.compile("(?i)\\bDr\\.") to "Doctor",
        Pattern.compile("(?i)\\bMr\\.") to "Mister",
        Pattern.compile("(?i)\\bMrs\\.") to "Missus",
        Pattern.compile("(?i)\\bMs\\.") to "Miz",
        Pattern.compile("(?i)\\bProf\\.") to "Professor",
        Pattern.compile("(?i)\\bSr\\.") to "Senior",
        Pattern.compile("(?i)\\bJr\\.") to "Junior",
        Pattern.compile("(?i)\\bvs\\.") to "versus",
        Pattern.compile("(?i)\\betc\\.") to "et cetera",
        Pattern.compile("(?i)\\be\\.g\\.") to "for example",
        Pattern.compile("(?i)\\bi\\.e\\.") to "that is",
        Pattern.compile("(?i)\\bal\\.") to "al",
        Pattern.compile("(?i)\\bSt\\.") to "Saint",
        Pattern.compile("(?i)\\bAve\\.") to "Avenue",
        Pattern.compile("(?i)\\bRd\\.") to "Road",
        Pattern.compile("(?i)\\bFig\\.") to "Figure",
        Pattern.compile("(?i)\\bEq\\.") to "Equation",
        Pattern.compile("(?i)\\bVol\\.") to "Volume",
        Pattern.compile("(?i)\\bCh\\.") to "Chapter"
    )

    private val ONES = arrayOf(
        "", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen"
    )

    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
    )

    fun normalize(text: String): String {
        if (text.isBlank()) return ""

        var result = text

        // Replace unicode ligatures and special quotes
        result = result
            .replace("\uFB01", "fi")
            .replace("\uFB02", "fl")
            .replace("\u201C", "\"")
            .replace("\u201D", "\"")
            .replace("\u2018", "'")
            .replace("\u2019", "'")
            .replace("\u2014", " - ")
            .replace("\u2013", " - ")
            .replace("\u00AD", "") // soft hyphen

        // Currency: $100 -> 100 dollars
        result = result.replace(Regex("""\$(\d+(\.\d+)?)""")) { match ->
            "${match.groupValues[1]} dollars"
        }

        // Percentage: 50% -> 50 percent
        result = result.replace(Regex("""(\d+)%""")) { match ->
            "${match.groupValues[1]} percent"
        }

        // Decimals: 3.14 -> 3 point 1 4
        result = result.replace(Regex("""(\d+)\.(\d+)""")) { match ->
            val whole = match.groupValues[1]
            val frac = match.groupValues[2].toCharArray().joinToString(" ")
            "$whole point $frac"
        }

        // Years / 4-digit numbers: 2026 -> twenty twenty-six, 1999 -> nineteen ninety-nine
        result = result.replace(Regex("""\b(19\d\d|20\d\d)\b""")) { match ->
            val num = match.value.toInt()
            convertYearToWords(num)
        }

        // Abbreviations
        for ((pattern, replacement) in ABBREVIATIONS) {
            result = pattern.matcher(result).replaceAll(replacement)
        }

        // Collapse multiple spaces
        result = result.replace(Regex("""\s+"""), " ").trim()

        return result
    }

    private fun convertYearToWords(year: Int): String {
        val century = year / 100
        val remainder = year % 100
        val centuryWord = numberToWords(century)
        return when {
            remainder == 0 -> "$centuryWord hundred"
            remainder < 10 -> "$centuryWord oh ${numberToWords(remainder)}"
            else -> "$centuryWord ${numberToWords(remainder)}"
        }
    }

    private fun numberToWords(number: Int): String {
        return when {
            number == 0 -> "zero"
            number < 20 -> ONES[number]
            number < 100 -> TENS[number / 10] + (if (number % 10 != 0) "-" + ONES[number % 10] else "")
            number < 1000 -> ONES[number / 100] + " hundred" + (if (number % 100 != 0) " " + numberToWords(number % 100) else "")
            else -> number.toString()
        }
    }
}

