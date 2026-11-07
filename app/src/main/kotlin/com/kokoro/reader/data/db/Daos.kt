package com.kokoro.reader.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentDao {
    @Query("SELECT * FROM documents ORDER BY lastOpenedAt DESC")
    fun getAllDocumentsFlow(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getDocumentById(id: String): DocumentEntity?

    @Query("SELECT * FROM documents WHERE title LIKE '%' || :query || '%' ORDER BY lastOpenedAt DESC")
    fun searchDocumentsFlow(query: String): Flow<List<DocumentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDocument(document: DocumentEntity)

    @Update
    suspend fun updateDocument(document: DocumentEntity)

    @Query("UPDATE documents SET currentSegmentIndex = :segmentIndex, currentWordIndex = :wordIndex, progress = :progress, lastOpenedAt = :timestamp WHERE id = :id")
    suspend fun updateReadingProgress(id: String, segmentIndex: Int, wordIndex: Int, progress: Float, timestamp: Long)

    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun deleteDocumentById(id: String)

    @Delete
    suspend fun deleteDocument(document: DocumentEntity)
}

@Dao
interface BookmarkDao {
    @Query("SELECT * FROM bookmarks WHERE documentId = :documentId ORDER BY segmentIndex ASC")
    fun getBookmarksForDocumentFlow(documentId: String): Flow<List<BookmarkEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmarkById(id: String)

    @Query("DELETE FROM bookmarks WHERE documentId = :documentId")
    suspend fun deleteAllBookmarksForDocument(documentId: String)
}

@Dao
interface CachedAudioDao {
    @Query("SELECT * FROM cached_audio WHERE cacheKey = :cacheKey")
    suspend fun getCachedAudio(cacheKey: String): CachedAudioEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCachedAudio(entity: CachedAudioEntity)

    @Query("UPDATE cached_audio SET lastAccessedAt = :timestamp WHERE cacheKey = :cacheKey")
    suspend fun touchCachedAudio(cacheKey: String, timestamp: Long)

    @Query("SELECT SUM(fileSizeBytes) FROM cached_audio")
    suspend fun getTotalCacheSizeBytes(): Long?

    @Query("SELECT * FROM cached_audio ORDER BY lastAccessedAt ASC")
    suspend fun getAllLruOrdered(): List<CachedAudioEntity>

    @Query("DELETE FROM cached_audio WHERE cacheKey = :cacheKey")
    suspend fun deleteByKey(cacheKey: String)

    @Query("DELETE FROM cached_audio WHERE documentId = :documentId")
    suspend fun deleteByDocumentId(documentId: String)

    @Query("DELETE FROM cached_audio")
    suspend fun clearAll()
}
