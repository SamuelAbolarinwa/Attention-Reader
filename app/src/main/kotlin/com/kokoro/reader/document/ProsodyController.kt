package com.kokoro.reader.document

/**
 * Lightweight prosody & punctuation-pause controller for natural Phonon speech.
 * Protects technical punctuation (10:30, 3:2, URLs, decimals, abbreviations) while
 * tuning trailing pause targets without double-stacking model-generated silence.
 */
object ProsodyController {

    private val TIME_OR_RATIO_TAIL = Regex("""\b\d+:\d+\s*$""")
    private val URL_TAIL = Regex("""(?:https?://|www\.)\S+$""", RegexOption.IGNORE_CASE)

    fun targetTrailingPauseMs(
        text: String,
        isParagraphEnd: Boolean = false,
        isHeading: Boolean = false
    ): Long {
        if (isHeading) return 720L
        if (isParagraphEnd) return 620L

        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return 280L

        // Protect times (10:30), ratios (3:2), and URLs from artificial colon pauses
        if (TIME_OR_RATIO_TAIL.containsMatchIn(trimmed) || URL_TAIL.containsMatchIn(trimmed)) {
            return 280L
        }

        val lastSignificant = trimmed.lastOrNull { it !in "\"'”’)]" } ?: return 280L
        return when (lastSignificant) {
            '?' -> 400L
            '!' -> 360L
            ':' -> 300L
            ';', '—', '–' -> 240L
            '.' -> 320L
            ',' -> 120L
            else -> 280L
        }
    }

    /**
     * Strips invalid PDF extraction control artefacts (U+FFFE, U+FFFF, U+FEFF, soft hyphens)
     * inside words without altering legitimate mathematical or Unicode symbols.
     */
    fun cleanExtractionArtefacts(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace("\uFFFE", "")
            .replace("\uFFFF", "")
            .replace("\uFEFF", "")
            .replace("\u00AD", "")
    }
}
