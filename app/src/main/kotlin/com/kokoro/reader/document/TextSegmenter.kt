package com.kokoro.reader.document

import com.kokoro.reader.data.model.TextSegment
import com.kokoro.reader.data.model.WordToken
import java.util.UUID
import java.util.regex.Pattern

object TextSegmenter {

    private val ABBREVIATION_SUFFIX_REGEX = Regex("""\b(?:Mr|Mrs|Ms|Dr|Prof|Sr|Jr|vs|etc|al|St|Ave|Rd|e\.g|i\.e)\.$""", RegexOption.IGNORE_CASE)
    private val CITATION_END_REGEX = Regex("""\[\d+(?:,\s*\d+)*\]$""")

    fun segmentDocument(documentId: String, rawText: String): List<TextSegment> {
        if (rawText.isBlank()) return emptyList()

        val segments = mutableListOf<TextSegment>()
        val paragraphs = rawText.split(Regex("""\r?\n\s*\r?\n"""))

        var globalCharOffset = 0
        var segmentIndex = 0

        for ((pIndex, paragraph) in paragraphs.withIndex()) {
            val trimmedParagraph = paragraph.trim()
            if (trimmedParagraph.isEmpty()) {
                globalCharOffset += paragraph.length + 2
                continue
            }

            val pStartInRaw = rawText.indexOf(paragraph, globalCharOffset).let {
                if (it != -1) it else globalCharOffset
            }

            val sentences = splitIntoSentences(trimmedParagraph)
            val chunkedSentences = createAdaptiveChunks(sentences, isFirstChunk = segments.isEmpty())

            for (chunk in chunkedSentences) {
                val chunkText = chunk.joinToString(" ")
                val chunkStartInRaw = rawText.indexOf(chunkText, pStartInRaw).let {
                    if (it != -1) it else pStartInRaw
                }
                val chunkEndInRaw = chunkStartInRaw + chunkText.length

                val wordTokens = extractWordTokens(chunkText, chunkStartInRaw)
                val normalized = TextNormalizer.normalize(chunkText)

                segments.add(
                    TextSegment(
                        id = "${documentId}_seg_$segmentIndex",
                        documentId = documentId,
                        index = segmentIndex,
                        paragraphIndex = pIndex,
                        text = chunkText,
                        normalizedText = normalized,
                        startCharOffset = chunkStartInRaw,
                        endCharOffset = chunkEndInRaw,
                        wordTokens = wordTokens
                    )
                )
                segmentIndex++
            }

            globalCharOffset = pStartInRaw + paragraph.length
        }

        return segments
    }

    private fun splitIntoSentences(paragraph: String): List<String> {
        val sentences = mutableListOf<String>()
        val sb = StringBuilder()
        var i = 0

        while (i < paragraph.length) {
            val c = paragraph[i]
            sb.append(c)

            if (c == '.' || c == '?' || c == '!' || c == ';') {
                val currentText = sb.toString().trimEnd()

                // Check if this period is part of a decimal number (e.g. "3.14")
                val isDecimal = (c == '.' && i > 0 && i < paragraph.length - 1 &&
                        paragraph[i - 1].isDigit() && paragraph[i + 1].isDigit())

                // Check if this period is part of a known abbreviation
                val isAbbrev = (c == '.' && ABBREVIATION_SUFFIX_REGEX.containsMatchIn(currentText))

                // Check if period is inside quotes or parentheses
                val openParens = currentText.count { it == '(' } - currentText.count { it == ')' }
                val openBrackets = currentText.count { it == '[' } - currentText.count { it == ']' }

                val atSentenceEnd = !isDecimal && !isAbbrev && openParens <= 0 && openBrackets <= 0

                if (atSentenceEnd) {
                    // Check if next char is whitespace or end of string
                    val isNextWhitespace = (i == paragraph.length - 1 || paragraph[i + 1].isWhitespace())
                    if (isNextWhitespace) {
                        sentences.add(sb.toString().trim())
                        sb.clear()
                    }
                }
            }
            i++
        }

        if (sb.isNotBlank()) {
            sentences.add(sb.toString().trim())
        }

        return sentences.filter { it.isNotBlank() }
    }

    /**
     * Splits long sentences at natural clause boundaries (commas, colons, semicolons, dashes)
     * so that chunks stay within target word limits for fast initial synthesis and smooth streaming.
     */
    private fun splitLongSentence(sentence: String, maxWords: Int): List<String> {
        val words = sentence.trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (words.size <= maxWords) return listOf(sentence.trim())

        val result = mutableListOf<String>()
        var remaining = sentence.trim()

        while (remaining.isNotBlank()) {
            val remWords = remaining.split(Regex("""\s+""")).filter { it.isNotBlank() }
            if (remWords.size <= maxWords) {
                result.add(remaining.trim())
                break
            }

            val minWords = (maxWords / 2).coerceAtLeast(4)
            var currentWordCount = 0
            var charIdx = 0
            var bestPunctIdx = -1

            while (charIdx < remaining.length) {
                val c = remaining[charIdx]
                if (c.isWhitespace() && charIdx > 0 && !remaining[charIdx - 1].isWhitespace()) {
                    currentWordCount++
                    if (currentWordCount >= maxWords) {
                        break
                    }
                }
                if ((c == ',' || c == ';' || c == ':' || c == '—' || c == '-') && currentWordCount in minWords..maxWords) {
                    bestPunctIdx = charIdx + 1
                }
                charIdx++
            }

            val splitIndex = if (bestPunctIdx != -1) {
                bestPunctIdx
            } else {
                charIdx
            }

            val part = remaining.substring(0, splitIndex).trim()
            if (part.isNotBlank()) {
                result.add(part)
            }
            remaining = remaining.substring(splitIndex).trim()
        }

        return result.filter { it.isNotBlank() }
    }

    private fun createAdaptiveChunks(sentences: List<String>, isFirstChunk: Boolean): List<List<String>> {
        if (sentences.isEmpty()) return emptyList()

        val chunks = mutableListOf<List<String>>()
        var currentChunk = mutableListOf<String>()
        var currentWordCount = 0

        // Target word counts:
        // First chunk of document: 10 - 14 words for ultra-fast time-to-first-audio (2-4 seconds)
        // Subsequent chunks: 25 - 35 words for optimal sustained inference efficiency
        var isCurrentFirst = isFirstChunk
        var targetWordLimit = if (isCurrentFirst) 14 else 35

        for (sentence in sentences) {
            val clauses = splitLongSentence(sentence, targetWordLimit)
            for (clause in clauses) {
                val wordsInClause = clause.split(Regex("""\s+""")).count { it.isNotBlank() }

                if (currentChunk.isNotEmpty() && (currentWordCount + wordsInClause > targetWordLimit)) {
                    chunks.add(currentChunk.toList())
                    currentChunk = mutableListOf()
                    currentWordCount = 0
                    isCurrentFirst = false
                    targetWordLimit = 35
                }

                currentChunk.add(clause)
                currentWordCount += wordsInClause

                if (isCurrentFirst && currentWordCount >= 8) {
                    chunks.add(currentChunk.toList())
                    currentChunk = mutableListOf()
                    currentWordCount = 0
                    isCurrentFirst = false
                    targetWordLimit = 35
                }
            }
        }

        if (currentChunk.isNotEmpty()) {
            chunks.add(currentChunk.toList())
        }

        return chunks
    }

    private fun extractWordTokens(text: String, textStartInRaw: Int): List<WordToken> {
        val tokens = mutableListOf<WordToken>()
        val matcher = Pattern.compile("""\b[\w'-]+\b""").matcher(text)
        var index = 0

        while (matcher.find()) {
            val word = matcher.group()
            val start = textStartInRaw + matcher.start()
            val end = textStartInRaw + matcher.end()
            tokens.add(
                WordToken(
                    index = index++,
                    word = word,
                    startChar = start,
                    endChar = end
                )
            )
        }

        return tokens
    }
}

