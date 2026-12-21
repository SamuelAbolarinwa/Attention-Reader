package com.kokoro.reader.audio

import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.document.TextNormalizer

/**
 * Durable, UI-independent anchor capturing the actual audible reading position at pause/seek time.
 */
data class ResumeAnchor(
    val documentId: String,
    val segmentIndex: Int,
    val paragraphIndex: Int,
    val wordIndex: Int,
    val startCharOffset: Int,
    val voiceId: String,
    val speed: Float,
    val pitchSemitones: Float
)

/**
 * Pure, deterministic helpers for sentence-level resume resolution and non-recursive
 * skipping of unspeakable/decorative segments.
 */
object NarrationResumeResolver {

    /**
     * Resolves the safest valid segment index to restart from:
     * 1. Exact active sentence segment if still valid.
     * 2. First segment of the saved paragraph if sentence index shifted out of range.
     * 3. Nearest valid segment clamped to [0, segments.lastIndex].
     */
    fun resolveResumeIndex(
        anchor: ResumeAnchor?,
        fallbackIndex: Int,
        segments: List<TextSegment>
    ): Int {
        if (segments.isEmpty()) return 0
        if (anchor != null) {
            if (anchor.segmentIndex in segments.indices) {
                return anchor.segmentIndex
            }
            val paraStart = segments.indexOfFirst { it.paragraphIndex == anchor.paragraphIndex }
            if (paraStart >= 0) {
                return paraStart
            }
        }
        return fallbackIndex.coerceIn(0, segments.lastIndex)
    }

    /**
     * Advances iteratively past any consecutive empty or decorative-only segments
     * without recursion or infinite loops. Returns null if no speakable segment remains.
     */
    fun findNextSpeakableIndex(
        segments: List<TextSegment>,
        startIndex: Int,
        skipNumericCitations: Boolean = false
    ): Int? {
        var idx = startIndex.coerceAtLeast(0)
        while (idx < segments.size) {
            val seg = segments[idx]
            val prepared = TextNormalizer.normalize(seg.text, skipNumericCitations = skipNumericCitations)
            if (TextNormalizer.isSpeakable(prepared)) {
                return idx
            }
            idx++
        }
        return null
    }

    /**
     * Verifies whether a worker generation token still owns the active narration session.
     */
    fun isCurrentGeneration(workerGen: Long, activeGen: Long): Boolean = workerGen == activeGen
}
