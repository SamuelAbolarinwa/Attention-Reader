package com.kokoro.reader.data.db;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

@Database(
        entities = {
                DocumentEntity.class,
                BookmarkEntity.class,
                CachedAudioEntity.class
        },
        version = 3,
        exportSchema = false
)
public abstract class AppDatabase extends RoomDatabase {
    public abstract DocumentDao documentDao();
    public abstract BookmarkDao bookmarkDao();
    public abstract CachedAudioDao cachedAudioDao();

    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE documents ADD COLUMN author TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN collectionName TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN isArchived INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE documents ADD COLUMN contentHash TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN wordCount INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE documents ADD COLUMN sourceUrl TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN canonicalUrl TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN websiteName TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN publicationDate TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN coverImagePath TEXT");
            db.execSQL("ALTER TABLE documents ADD COLUMN isAcademicPaper INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static volatile AppDatabase INSTANCE;

    public static AppDatabase getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(
                            context.getApplicationContext(),
                            AppDatabase.class,
                            "kokoro_reader.db"
                    ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build();
                }
            }
        }
        return INSTANCE;
    }
}
