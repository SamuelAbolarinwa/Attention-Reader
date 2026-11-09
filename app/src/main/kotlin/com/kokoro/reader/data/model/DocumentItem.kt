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
    val fileSizeBytes: Long = 0L
) {
    val formattedProgress: String
        get() = "${(progress * 100).toInt()}%"
}

