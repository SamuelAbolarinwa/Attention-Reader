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

    private const val BULLET_CHARS = "\u2022\u25E6\u25AA\u25AB\u25CF\u25CB\u25C6\u25C7\u25BA\u25B8\u2023\u2043\u2713\u2714\u27A2\u27A4"
    private val BULLET_CLASS_REGEX = Regex("[$BULLET_CHARS]")
    private val LEADING_LIST_DASH_REGEX = Regex("""(?m)^\s*[-–—*+]\s+""")
    private val DOT_LEADER_REGEX = Regex("""(?:\.\s*){4,}""")
    private val REPEATED_SEPARATOR_REGEX = Regex("""[_\-=~*·•]{3,}""")
    private val ZERO_WIDTH_AND_PUA_REGEX = Regex("""[\u200B-\u200D\u2060\uFEFF\uFFFD\uFFFE\uFFFF\u00AD\uE000-\uF8FF]""")
    private val NUMERIC_CITATION_REGEX = Regex("""\s*\[\s*\d+(?:\s*[,–\-]\s*\d+)*\s*]""")
    private val SPEAKABLE_CONTENT_REGEX = Regex("""[\p{L}\p{N}]""")
    private val CONTROL_CHAR_REGEX = Regex("""[\p{Cc}&&[^\n\t ]]""")

    fun isSpeakable(text: String): Boolean =
        text.isNotBlank() && SPEAKABLE_CONTENT_REGEX.containsMatchIn(text)

    fun normalize(text: String, skipNumericCitations: Boolean = false): String {
        if (text.isBlank()) return ""

        var result = text

        // 1. Strip non-printing control chars, zero-width chars, broken glyphs & Private Use icon-font glyphs
        result = result
            .replace("\uFB01", "fi")
            .replace("\uFB02", "fl")
            .replace("\uFB00", "ff")
            .replace("\uFB03", "ffi")
            .replace("\uFB04", "ffl")
            .replace("\u201C", "\"")
            .replace("\u201D", "\"")
            .replace("\u2018", "'")
            .replace("\u2019", "'")
            .replace(ZERO_WIDTH_AND_PUA_REGEX, "")
            .replace(CONTROL_CHAR_REGEX, "")

        // 2. Replace bullet/decorative list markers with clean pauses (never spoken literally)
        if (BULLET_CLASS_REGEX.containsMatchIn(result)) {
            val parts = result.split(BULLET_CLASS_REGEX)
                .map { it.trim() }
                .filter { isSpeakable(it) }
            result = if (parts.isEmpty()) {
                ""
            } else {
                buildString {
                    parts.forEachIndexed { idx, part ->
                        val cleaned = part.trim()
                        if (idx > 0) {
                            val prev = parts[idx - 1].trimEnd()
                            if (!prev.endsWith(".") && !prev.endsWith("?") && !prev.endsWith("!")) {
                                append(". ")
                            } else {
                                append(' ')
                            }
                        }
                        append(cleaned)
                    }
                }
            }
        }
        result = result.replace(LEADING_LIST_DASH_REGEX, "")

        // 3. Remove dot leaders (e.g., "....", ". . . .") & decorative horizontal separators
        //    while preserving standard 3-dot ellipses and decimal points.
        result = result
            .replace(DOT_LEADER_REGEX, " ")
            .replace(REPEATED_SEPARATOR_REGEX, " ")

        // 4. Optional dense numeric citation skipping (preserves substantive bracketed prose like [sic])
        if (skipNumericCitations) {
            result = result.replace(NUMERIC_CITATION_REGEX, "")
        }

        // 5. Return empty string if no speakable letter/digit survives normalization
        if (!isSpeakable(result)) {
            return ""
        }

        // 6. Em/en dashes to brief pause only when used as punctuation (not negative numbers)
        result = result
            .replace(Regex("""(?<!\d)\s+[\u2014\u2013]\s+(?!\d)"""), " — ")
            .replace(Regex("""(?<=\S)\u2014(?=\S)"""), ", ")

        // 6b. Standalone decimals: 3.14 -> 3 point 1 4 (keep ratios 4.63/5.00, mAP@0.5, 1.7× intact)
        result = result.replace(Regex("""(?<![/@\w])(\d+)\.(\d+)(?![/\w×])""")) { match ->
            val whole = match.groupValues[1]
            val frac = match.groupValues[2].toCharArray().joinToString(" ")
            "$whole point $frac"
        }

        // 7. Preserve meaningful math & academic operators without breaking tokens
        result = result
            .replace(Regex("""(\d+(?:\.\d+)?)\s*×\s*(\d+(?:\.\d+)?)""")) { m ->
                "${m.groupValues[1]} by ${m.groupValues[2]}"
            }
            .replace(Regex("""(\d+(?:\.\d+)?)\s*×(?![a-zA-Z0-9])""")) { m ->
                "${m.groupValues[1]} times"
            }
            .replace(Regex("""±\s*(\d)""")) { m ->
                "plus or minus ${m.groupValues[1]}"
            }

        // 8. Currency: $100 -> 100 dollars
        result = result.replace(Regex("""\$(\d+(?:\.\d+)?)""")) { match ->
            "${match.groupValues[1]} dollars"
        }

        // 9. Percentage: 95% -> 95 percent
        result = result.replace(Regex("""(\d+(?:\.\d+)?)%""")) { match ->
            "${match.groupValues[1]} percent"
        }

        // 10. Years / 4-digit calendar years (avoid altering decimals like 2024.5 or ratios 2024/2025, allow sentence-end "1999.")
        result = result.replace(Regex("""(?<![.\d/])\b(19\d\d|20\d\d)\b(?![\d/])(?!\.\d)""")) { match ->
            val num = match.value.toInt()
            convertYearToWords(num)
        }

        // 11. Abbreviations
        for ((pattern, replacement) in ABBREVIATIONS) {
            result = pattern.matcher(result).replaceAll(replacement)
        }

        // 12. Collapse multiple spaces and clean isolated leading/trailing orphan separators
        result = result
            .replace(Regex("""\s+"""), " ")
            .replace(Regex("""^[\s.,;:|/\\]+$"""), "")
            .trim()

        return if (isSpeakable(result)) result else ""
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
