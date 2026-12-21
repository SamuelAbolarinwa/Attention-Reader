package com.kokoro.reader.document

import com.kokoro.reader.data.model.NormalizedRect
import com.kokoro.reader.data.model.TextSegment

data class SearchMatch(
    val segmentIndex: Int,
    val startChar: Int,
    val endChar: Int,
    val excerpt: String,
    val pageIndex: Int? = null,
    val rects: List<NormalizedRect> = emptyList()
)

/**
 * Fast, offline, whitespace-normalised in-document search across all reconstructed segments.
 */
object DocumentSearchEngine {

    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun search(segments: List<TextSegment>, rawQuery: String, maxMatches: Int = 250): List<SearchMatch> {
        val query = rawQuery.trim().replace(WHITESPACE_REGEX, " ")
        if (query.length < 2 || segments.isEmpty()) return emptyList()

        val qLower = query.lowercase()
        val matches = mutableListOf<SearchMatch>()

        for (seg in segments) {
            appendMatchesForSegment(seg, qLower, matches, maxMatches)
            if (matches.size >= maxMatches) break
        }
        return matches
    }

    fun appendMatchesForSegment(
        seg: TextSegment,
        qLower: String,
        matches: MutableList<SearchMatch>,
        maxMatches: Int = 250
    ) {
        if (matches.size >= maxMatches) return
        val normalizedText = seg.text.replace(WHITESPACE_REGEX, " ")
        val lower = normalizedText.lowercase()
        var searchFrom = 0
        while (searchFrom < lower.length && matches.size < maxMatches) {
            val found = lower.indexOf(qLower, searchFrom)
            if (found < 0) break

            val end = (found + qLower.length).coerceAtMost(normalizedText.length)
            val excerptStart = (found - 28).coerceAtLeast(0)
            val excerptEnd = (end + 36).coerceAtMost(normalizedText.length)
            val prefix = if (excerptStart > 0) "…" else ""
            val suffix = if (excerptEnd < normalizedText.length) "…" else ""
            val excerpt = prefix + normalizedText.substring(excerptStart, excerptEnd).trim() + suffix

            matches.add(
                SearchMatch(
                    segmentIndex = seg.index,
                    startChar = found,
                    endChar = end,
                    excerpt = excerpt,
                    pageIndex = seg.pageIndex,
                    rects = seg.rects
                )
            )
            searchFrom = end.coerceAtLeast(found + 1)
        }
    }

    fun normalizeQuery(rawQuery: String): String =
        rawQuery.trim().replace(WHITESPACE_REGEX, " ").lowercase()
}
