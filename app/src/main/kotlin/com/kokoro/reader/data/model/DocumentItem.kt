package com.kokoro.reader.data.model

data class Bookmark(
    val id: String,
    val documentId: String,
    val segmentIndex: Int,
    val previewText: String,
    val createdAt: Long = System.currentTimeMillis()
)

data class ReadingPosition(
    val documentId: String,
    val segmentIndex: Int,
    val wordIndex: Int = 0,
    val playbackPositionMs: Long = 0L,
    val updatedAt: Long = System.currentTimeMillis()
)

data class DocumentItem(
    val id: String,
    val title: String,
    val type: DocumentType,
    val filePath: String,
    val uriString: String? = null,
    val totalSegments: Int = 0,
    val currentSegmentIndex: Int = 0,
    val currentWordIndex: Int = 0,
    val progress: Float = 0f,
    val lastVoiceId: String = KokoroVoice.DEFAULT_VOICE_ID,
    val lastPlaybackSpeed: Float = 1.0f,
    val createdAt: Long = System.currentTimeMillis(),
    val lastOpenedAt: Long = System.currentTimeMillis(),
    val fileSizeBytes: Long = 0L,
    val author: String? = null,
    val collectionName: String? = null,
    val isArchived: Boolean = false,
    val contentHash: String? = null,
    val wordCount: Int = 0,
    val sourceUrl: String? = null,
    val canonicalUrl: String? = null,
    val websiteName: String? = null,
    val publicationDate: String? = null,
    val coverImagePath: String? = null,
    val isAcademicPaper: Boolean = false
) {
    val formattedProgress: String
        get() = "${(progress * 100).toInt()}%"

    val estimatedRemainingMinutes: Int
        get() {
            val totalWords = if (wordCount > 0) wordCount else totalSegments * 22
            val remainingWords = (totalWords * (1f - progress.coerceIn(0f, 1f))).toInt()
            val wpm = (155f * lastPlaybackSpeed.coerceAtLeast(0.5f))
            return kotlin.math.ceil(remainingWords / wpm).toInt().coerceAtLeast(if (progress >= 0.99f) 0 else 1)
        }
}
