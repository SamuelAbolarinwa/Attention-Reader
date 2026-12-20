package com.kokoro.reader.data.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.room.Entity;
import androidx.room.Ignore;
import androidx.room.PrimaryKey;

import com.kokoro.reader.data.model.DocumentItem;
import com.kokoro.reader.data.model.DocumentType;

@Entity(tableName = "documents")
public class DocumentEntity {
    @PrimaryKey
    @NonNull
    public String id;
    public String title;
    public String type;
    public String filePath;
    @Nullable
    public String uriString;
    public int totalSegments;
    public int currentSegmentIndex;
    public int currentWordIndex;
    public float progress;
    public String lastVoiceId;
    public float lastPlaybackSpeed;
    public long createdAt;
    public long lastOpenedAt;
    public long fileSizeBytes;
    @Nullable
    public String author;
    @Nullable
    public String collectionName;
    public boolean isArchived;
    @Nullable
    public String contentHash;
    public int wordCount;

    public DocumentEntity() {
        this.id = "";
    }

    @Ignore
    public DocumentEntity(
            @NonNull String id,
            String title,
            String type,
            String filePath,
            @Nullable String uriString,
            int totalSegments,
            int currentSegmentIndex,
            int currentWordIndex,
            float progress,
            String lastVoiceId,
            float lastPlaybackSpeed,
            long createdAt,
            long lastOpenedAt,
            long fileSizeBytes,
            @Nullable String author,
            @Nullable String collectionName,
            boolean isArchived,
            @Nullable String contentHash,
            int wordCount
    ) {
        this.id = id;
        this.title = title;
        this.type = type;
        this.filePath = filePath;
        this.uriString = uriString;
        this.totalSegments = totalSegments;
        this.currentSegmentIndex = currentSegmentIndex;
        this.currentWordIndex = currentWordIndex;
        this.progress = progress;
        this.lastVoiceId = lastVoiceId;
        this.lastPlaybackSpeed = lastPlaybackSpeed;
        this.createdAt = createdAt;
        this.lastOpenedAt = lastOpenedAt;
        this.fileSizeBytes = fileSizeBytes;
        this.author = author;
        this.collectionName = collectionName;
        this.isArchived = isArchived;
        this.contentHash = contentHash;
        this.wordCount = wordCount;
    }

    public DocumentItem toDomain() {
        DocumentType docType;
        try {
            docType = DocumentType.valueOf(type);
        } catch (Exception e) {
            docType = DocumentType.TEXT;
        }
        return new DocumentItem(
                id,
                title,
                docType,
                filePath,
                uriString,
                totalSegments,
                currentSegmentIndex,
                currentWordIndex,
                progress,
                lastVoiceId,
                lastPlaybackSpeed,
                createdAt,
                lastOpenedAt,
                fileSizeBytes,
                author,
                collectionName,
                isArchived,
                contentHash,
                wordCount
        );
    }

    public static DocumentEntity fromDomain(DocumentItem item) {
        return new DocumentEntity(
                item.getId(),
                item.getTitle(),
                item.getType().name(),
                item.getFilePath(),
                item.getUriString(),
                item.getTotalSegments(),
                item.getCurrentSegmentIndex(),
                item.getCurrentWordIndex(),
                item.getProgress(),
                item.getLastVoiceId(),
                item.getLastPlaybackSpeed(),
                item.getCreatedAt(),
                item.getLastOpenedAt(),
                item.getFileSizeBytes(),
                item.getAuthor(),
                item.getCollectionName(),
                item.isArchived(),
                item.getContentHash(),
                item.getWordCount()
        );
    }
}
