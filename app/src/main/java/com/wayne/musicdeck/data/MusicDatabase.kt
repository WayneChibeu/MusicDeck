package com.wayne.musicdeck.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [CustomMetadata::class, SongPlayCount::class, HiddenSong::class, Playlist::class, PlaylistSong::class, PlayHistoryEntry::class, TrackCueMarker::class], version = 10, exportSchema = false)
abstract class MusicDatabase : RoomDatabase() {
    abstract fun playlistDao(): PlaylistDao
    abstract fun playCountDao(): PlayCountDao
    abstract fun customMetadataDao(): CustomMetadataDao
    abstract fun hiddenSongDao(): HiddenSongDao
    abstract fun playHistoryDao(): PlayHistoryDao
    abstract fun cueMarkerDao(): CueMarkerDao

    companion object {
        @Volatile
        private var INSTANCE: MusicDatabase? = null

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE custom_metadata ADD COLUMN notes TEXT")
                db.execSQL("CREATE TABLE IF NOT EXISTS `play_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `songId` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `track_cue_markers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `songPath` TEXT NOT NULL, `label` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Store the file path with each play so two volumes with the same song ID cannot collide
                if (hasTable(db, "play_history") && !hasColumn(db, "play_history", "songPath")) {
                    db.execSQL("ALTER TABLE play_history ADD COLUMN songPath TEXT NOT NULL DEFAULT ''")
                }
                // Hidden songs move from song ID to file path. Old ID-only rows cannot be mapped to a volume, so they are dropped.
                // Only touch this table when it still has the old schema, so playlists, play counts and tag edits are never touched.
                if (hasTable(db, "hidden_songs") && !hasColumn(db, "hidden_songs", "songPath")) {
                    db.execSQL("DROP TABLE IF EXISTS `hidden_songs`")
                }
                db.execSQL("CREATE TABLE IF NOT EXISTS `hidden_songs` (`songPath` TEXT NOT NULL, `hiddenAt` INTEGER NOT NULL, PRIMARY KEY(`songPath`))")
            }
        }

        private fun hasTable(db: SupportSQLiteDatabase, table: String): Boolean {
            db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use { cursor ->
                return cursor.moveToFirst()
            }
        }

        private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean {
            db.query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIndex) == column) return true
                }
                return false
            }
        }

        fun getDatabase(context: Context): MusicDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MusicDatabase::class.java,
                    "music_database"
                )
                .addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                // No destructive fallback: if a migration cannot run, fail instead of wiping playlists, play counts and tag edits.
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
