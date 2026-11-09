package com.kokoro.reader.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface BookmarkDao {
    @Query("SELECT * FROM bookmarks WHERE documentId = :documentId ORDER BY segmentIndex ASC")
    List<BookmarkEntity> getBookmarksForDocument(String documentId);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insertBookmark(BookmarkEntity bookmark);

    @Query("DELETE FROM bookmarks WHERE id = :id")
    void deleteBookmarkById(String id);

    @Query("DELETE FROM bookmarks WHERE documentId = :documentId")
    void deleteAllBookmarksForDocument(String documentId);
}

