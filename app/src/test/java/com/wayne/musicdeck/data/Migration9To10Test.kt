package com.wayne.musicdeck.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Runs the real v9 -> v10 Room migration against a real SQLite v9 database.
 * Protects playlists, playlist songs, play counts, tag edits and cue markers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class Migration9To10Test {

    @Test
    fun migrate9To10_keepsPlaylistsPlayCountsAndRebuildsHistoryAndHidden() {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "migration-9-10-test.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Build a real version 9 database with the pre-3.4.0 schema.
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                "CREATE TABLE `custom_metadata` (`filePath` TEXT NOT NULL, `songId` INTEGER NOT NULL, " +
                    "`customTitle` TEXT, `customArtist` TEXT, `customAlbum` TEXT, `notes` TEXT, " +
                    "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`filePath`))"
            )
            db.execSQL(
                "CREATE TABLE `song_play_counts` (`filePath` TEXT NOT NULL, `songId` INTEGER NOT NULL, " +
                    "`playCount` INTEGER NOT NULL, `lastPlayed` INTEGER NOT NULL, PRIMARY KEY(`filePath`))"
            )
            // v9 hidden songs were keyed by song ID.
            db.execSQL(
                "CREATE TABLE `hidden_songs` (`songId` INTEGER NOT NULL, `hiddenAt` INTEGER NOT NULL, PRIMARY KEY(`songId`))"
            )
            db.execSQL(
                "CREATE TABLE `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `imagePath` TEXT, `createdAt` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE `playlist_songs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`playlistId` INTEGER NOT NULL, `songId` INTEGER NOT NULL, `songPath` TEXT NOT NULL, " +
                    "`orderIndex` INTEGER NOT NULL, FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE )"
            )
            db.execSQL(
                "CREATE INDEX `index_playlist_songs_playlistId` ON `playlist_songs` (`playlistId`)"
            )
            db.execSQL(
                "CREATE TABLE `play_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`songId` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE `track_cue_markers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`songPath` TEXT NOT NULL, `label` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL)"
            )

            db.execSQL("INSERT INTO playlists (id, name, imagePath, createdAt) VALUES (1, 'Road Trip', NULL, 100)")
            db.execSQL("INSERT INTO playlist_songs (playlistId, songId, songPath, orderIndex) VALUES (1, 7, '/music/a.flac', 0)")
            db.execSQL("INSERT INTO song_play_counts (filePath, songId, playCount, lastPlayed) VALUES ('/music/a.flac', 7, 42, 500)")
            db.execSQL("INSERT INTO play_history (songId, timestamp) VALUES (7, 500)")
            db.execSQL("INSERT INTO hidden_songs (songId, hiddenAt) VALUES (7, 450)")
            db.execSQL("INSERT INTO custom_metadata (filePath, songId, customTitle, updatedAt) VALUES ('/music/a.flac', 7, 'My Title', 600)")
            db.execSQL("INSERT INTO track_cue_markers (songPath, label, positionMs, createdAt) VALUES ('/music/a.flac', 'Drop', 1000, 700)")
            db.version = 9
        }

        val roomDb = Room.databaseBuilder(context, MusicDatabase::class.java, dbName)
            .addMigrations(
                MusicDatabase.MIGRATION_7_8,
                MusicDatabase.MIGRATION_8_9,
                MusicDatabase.MIGRATION_9_10
            )
            .allowMainThreadQueries()
            .build()
        try {
            // Opening runs MIGRATION_9_10, then Room validates the schema against the v10 entities.
            val db = roomDb.openHelper.writableDatabase
            assertEquals(10, db.version)

            db.query("SELECT name FROM playlists WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Road Trip", c.getString(0))
            }
            db.query("SELECT songPath, orderIndex FROM playlist_songs WHERE playlistId = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("/music/a.flac", c.getString(0))
                assertEquals(0, c.getInt(1))
            }
            db.query("SELECT playCount FROM song_play_counts WHERE filePath = '/music/a.flac'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(42, c.getInt(0))
            }
            db.query("SELECT customTitle FROM custom_metadata WHERE filePath = '/music/a.flac'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("My Title", c.getString(0))
            }
            db.query("SELECT label, positionMs FROM track_cue_markers WHERE songPath = '/music/a.flac'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Drop", c.getString(0))
                assertEquals(1000L, c.getLong(1))
            }
            db.query("SELECT songId, songPath, timestamp FROM play_history").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(7L, c.getLong(0))
                assertEquals("", c.getString(1))
                assertEquals(500L, c.getLong(2))
            }
            db.query("SELECT COUNT(*) FROM hidden_songs").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
            db.query("PRAGMA table_info(`hidden_songs`)").use { c ->
                val cols = mutableListOf<String>()
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) cols.add(c.getString(nameIdx))
                assertTrue(cols.contains("songPath"))
                assertTrue(cols.contains("hiddenAt"))
            }
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
