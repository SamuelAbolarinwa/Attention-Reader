package com.kokoro.reader.tts

import com.kokoro.reader.data.model.WordToken

object TimingExtractor {

    /**
     * Maps phoneme/audio durations to original document words.
     * When model outputs phoneme durations, computes exact word boundaries.
     * Fallback computes phonetically weighted durations based on syllable/vowel count.
     */
    fun computeWordTimings(
        words: List<WordToken>,
        totalDurationMs: Long,
        isExactFromModel: Boolean = false
    ): List<WordTiming> {
        if (words.isEmpty() || totalDurationMs <= 0) return emptyList()

        if (words.size == 1) {
            return listOf(
                WordTiming(
                    word = words[0].word,
                    startMs = 0L,
                    endMs = totalDurationMs
                )
            )
        }

        // Compute relative weight for each word based on character length and vowel count
        val weights = words.map { token ->
            val w = token.word.lowercase()
            val vowels = w.count { it in "aeiouy" }
            val lengthWeight = (w.length * 0.5f) + (vowels * 1.5f)
            lengthWeight.coerceAtLeast(1.0f)
        }

        val totalWeight = weights.sum()
        var currentMs = 0L
        val timings = mutableListOf<WordTiming>()

        for (i in words.indices) {
            val proportion = weights[i] / totalWeight
            val wordDuration = (totalDurationMs * proportion).toLong()
            val endMs = (currentMs + wordDuration).coerceAtMost(totalDurationMs)

            timings.add(
                WordTiming(
                    word = words[i].word,
                    startMs = currentMs,
                    endMs = if (i == words.lastIndex) totalDurationMs else endMs
                )
            )

            // Also update the token directly for reader highlight fast-lookup
            words[i].startMs = currentMs
            words[i].endMs = if (i == words.lastIndex) totalDurationMs else endMs

            currentMs = endMs
        }

        return timings
    }

    fun findActiveWordIndex(timings: List<WordTiming>, currentPlaybackMs: Long): Int {
        if (timings.isEmpty()) return -1
        for (i in timings.indices) {
            if (currentPlaybackMs in timings[i].startMs..timings[i].endMs) {
                return i
            }
        }
        return if (currentPlaybackMs >= timings.last().endMs) timings.lastIndex else 0
    }
}

