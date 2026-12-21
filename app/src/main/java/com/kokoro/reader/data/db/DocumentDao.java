package com.kokoro.reader.data.db;

import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Update;

import java.util.List;

@Dao
public interface DocumentDao {
    @Query("SELECT * FROM documents ORDER BY lastOpenedAt DESC")
    List<DocumentEntity> getAllDocuments();

    @Query("SELECT * FROM documents WHERE id = :id")
    DocumentEntity getDocumentById(String id);

    @Query("SELECT * FROM documents WHERE contentHash = :hash LIMIT 1")
    DocumentEntity getDocumentByContentHash(String hash);

    @Query("SELECT * FROM documents WHERE sourceUrl = :url OR canonicalUrl = :url LIMIT 1")
    DocumentEntity getDocumentBySourceUrl(String url);

    @Query("UPDATE documents SET coverImagePath = :coverPath WHERE id = :id")
    void updateCoverImagePath(String id, String coverPath);

    @Query("UPDATE documents SET lastVoiceId = :voiceId WHERE id = :id")
    void updateLastVoice(String id, String voiceId);

    @Query("SELECT * FROM documents WHERE title LIKE '%' || :query || '%' ORDER BY lastOpenedAt DESC")
    List<DocumentEntity> searchDocuments(String query);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertDocument(DocumentEntity document);

    @Update
    void updateDocument(DocumentEntity document);

    @Query("UPDATE documents SET currentSegmentIndex = :segmentIndex, currentWordIndex = :wordIndex, progress = :progress, lastOpenedAt = :timestamp WHERE id = :id")
    void updateReadingProgress(String id, int segmentIndex, int wordIndex, float progress, long timestamp);

    @Query("UPDATE documents SET isArchived = :archived WHERE id = :id")
    void setArchived(String id, boolean archived);

    @Query("UPDATE documents SET collectionName = :collectionName WHERE id = :id")
    void setCollection(String id, String collectionName);

    @Query("DELETE FROM documents WHERE id = :id")
    void deleteDocumentById(String id);

    @Delete
    void deleteDocument(DocumentEntity document);
}
