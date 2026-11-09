package com.kokoro.reader.data.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "bookmarks")
public class BookmarkEntity {
    @PrimaryKey
    @NonNull
    public String id;
    public String documentId;
    public int segmentIndex;
    public String previewText;
    public long createdAt;

    public BookmarkEntity() {
        this.id = "";
        this.documentId = "";
        this.previewText = "";
    }

    public BookmarkEntity(
            @NonNull String id,
            String documentId,
            int segmentIndex,
            String previewText,
            long createdAt
    ) {
        this.id = id;
        this.documentId = documentId;
        this.segmentIndex = segmentIndex;
        this.previewText = previewText;
        this.createdAt = createdAt;
    }
}

