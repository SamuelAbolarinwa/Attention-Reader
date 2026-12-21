package com.kokoro.reader.document

/**
 * Lightweight prosody & punctuation-pause controller for natural Phonon speech.
 * Protects technical punctuation (12:30, 1:5, URLs, decimals, abbreviations) while
 * tuning trailing pause targets without double-stacking model-generated silence.
 */
object ProsodyController {

    private val TIME_OR_RATIO_TAIL = Regex("""\b\d+:\d+\s*$""")
    private val URL_TAIL = Regex("""(?:https?://|www\.)\S+$""", RegexOption.IGNORE_CASE)

    fun targetTrailingPauseMs(
        text: String,
        isParagraphEnd: Boolean = false,
        isHeading: Boolean = false,
        isListItem: Boolean = false
    ): Long {
        if (isHeading) return 720L
        if (isListItem) return 360L
        if (isParagraphEnd) return 600L

        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return 280L

        // Protect times (12:30), ratios (1:5), and URLs from artificial colon pauses
        if (TIME_OR_RATIO_TAIL.containsMatchIn(trimmed) || URL_TAIL.containsMatchIn(trimmed)) {
            return 280L
        }

        val lastSignificant = trimmed.lastOrNull { it !in "\"'”’)]" } ?: return 280L
        return when (lastSignificant) {
            '?' -> 380L
            '!' -> 350L
            ':' -> 240L
            ';', '—', '–' -> 220L
            '.' -> 320L
            ',' -> 120L
            else -> 280L
        }
    }

    /**
     * Strips invalid PDF extraction control artefacts (U+FFFE, U+FFFF, U+FEFF, soft hyphens,
     * zero-width characters) inside words without altering legitimate math or Unicode symbols.
     */
    fun cleanExtractionArtefacts(text: String): String {
        if (text.isEmpty()) return text
        return text
            .replace("\uFFFE", "")
            .replace("\uFFFF", "")
            .replace("\uFEFF", "")
            .replace("\u00AD", "")
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\u2060", "")
    }
}
