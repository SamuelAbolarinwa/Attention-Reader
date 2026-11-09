package com.kokoro.reader.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface CachedAudioDao {
    @Query("SELECT * FROM cached_audio WHERE cacheKey = :cacheKey")
    CachedAudioEntity getCachedAudio(String cacheKey);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertCachedAudio(CachedAudioEntity entity);

    @Query("UPDATE cached_audio SET lastAccessedAt = :timestamp WHERE cacheKey = :cacheKey")
    void touchCachedAudio(String cacheKey, long timestamp);

    @Query("SELECT SUM(fileSizeBytes) FROM cached_audio")
    Long getTotalCacheSizeBytes();

    @Query("SELECT * FROM cached_audio ORDER BY lastAccessedAt ASC")
    List<CachedAudioEntity> getAllLruOrdered();

    @Query("DELETE FROM cached_audio WHERE cacheKey = :cacheKey")
    void deleteByKey(String cacheKey);

    @Query("DELETE FROM cached_audio WHERE documentId = :documentId")
    void deleteByDocumentId(String documentId);

    @Query("DELETE FROM cached_audio")
    void clearAll();
}

