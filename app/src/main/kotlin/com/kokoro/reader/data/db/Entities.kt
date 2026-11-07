package com.kokoro.reader.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType

@Entity(tableName = "documents")
data class DocumentEntity(
    @PrimaryKey val id: String,
    val title: String,
    val type: String,
    val filePath: String,
    val uriString: String?,
    val totalSegments: Int,
    val currentSegmentIndex: Int,
    val currentWordIndex: Int,
    val progress: Float,
    val lastVoiceId: String,
    val lastPlaybackSpeed: Float,
    val createdAt: Long,
    val lastOpenedAt: Long,
    val fileSizeBytes: Long
) {
    fun toDomain(): DocumentItem {
        return DocumentItem(
            id = id,
            title = title,
            type = runCatching { DocumentType.valueOf(type) }.getOrDefault(DocumentType.TEXT),
            filePath = filePath,
            uriString = uriString,
            totalSegments = totalSegments,
            currentSegmentIndex = currentSegmentIndex,
            currentWordIndex = currentWordIndex,
            progress = progress,
            lastVoiceId = lastVoiceId,
            lastPlaybackSpeed = lastPlaybackSpeed,
            createdAt = createdAt,
            lastOpenedAt = lastOpenedAt,
            fileSizeBytes = fileSizeBytes
        )
    }

    companion object {
        fun fromDomain(item: DocumentItem): DocumentEntity {
            return DocumentEntity(
                id = item.id,
                title = item.title,
                type = item.type.name,
                filePath = item.filePath,
                uriString = item.uriString,
                totalSegments = item.totalSegments,
                currentSegmentIndex = item.currentSegmentIndex,
                currentWordIndex = item.currentWordIndex,
                progress = item.progress,
                lastVoiceId = item.lastVoiceId,
                lastPlaybackSpeed = item.lastPlaybackSpeed,
                createdAt = item.createdAt,
                lastOpenedAt = item.lastOpenedAt,
                fileSizeBytes = item.fileSizeBytes
            )
        }
    }
}

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey val id: String,
    val documentId: String,
    val segmentIndex: Int,
    val previewText: String,
    val createdAt: Long
)

@Entity(tableName = "cached_audio")
data class CachedAudioEntity(
    @PrimaryKey val cacheKey: String, // format: "${docId}_${segmentIndex}_${textHash}_${voiceId}"
    val documentId: String,
    val segmentIndex: Int,
    val textHash: String,
    val voiceId: String,
    val audioFilePath: String,
    val durationMs: Long,
    val timingsJson: String?,
    val fileSizeBytes: Long,
    val lastAccessedAt: Long,
    val createdAt: Long
)
