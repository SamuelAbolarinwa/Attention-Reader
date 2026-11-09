package com.kokoro.reader.data.db;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "cached_audio")
public class CachedAudioEntity {
    @PrimaryKey
    @NonNull
    public String cacheKey;
    public String documentId;
    public int segmentIndex;
    public String textHash;
    public String voiceId;
    public String audioFilePath;
    public long durationMs;
    @Nullable
    public String timingsJson;
    public long fileSizeBytes;
    public long lastAccessedAt;
    public long createdAt;

    public CachedAudioEntity() {
        this.cacheKey = "";
        this.documentId = "";
        this.textHash = "";
        this.voiceId = "";
        this.audioFilePath = "";
    }

    public CachedAudioEntity(
            @NonNull String cacheKey,
            String documentId,
            int segmentIndex,
            String textHash,
            String voiceId,
            String audioFilePath,
            long durationMs,
            @Nullable String timingsJson,
            long fileSizeBytes,
            long lastAccessedAt,
            long createdAt
    ) {
        this.cacheKey = cacheKey;
        this.documentId = documentId;
        this.segmentIndex = segmentIndex;
        this.textHash = textHash;
        this.voiceId = voiceId;
        this.audioFilePath = audioFilePath;
        this.durationMs = durationMs;
        this.timingsJson = timingsJson;
        this.fileSizeBytes = fileSizeBytes;
        this.lastAccessedAt = lastAccessedAt;
        this.createdAt = createdAt;
    }
}

