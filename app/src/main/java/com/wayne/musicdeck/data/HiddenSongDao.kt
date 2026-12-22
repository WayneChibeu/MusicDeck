package com.wayne.musicdeck.data

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface HiddenSongDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun hide(hiddenSong: HiddenSong)

    @Query("DELETE FROM hidden_songs WHERE songPath = :songPath")
    suspend fun unhide(songPath: String)

    @Query("SELECT songPath FROM hidden_songs")
    suspend fun getHiddenSongPaths(): List<String>

    @Query("SELECT songPath FROM hidden_songs")
    fun getHiddenSongPathsLive(): LiveData<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM hidden_songs WHERE songPath = :songPath)")
    suspend fun isHidden(songPath: String): Boolean

    @Query("SELECT COUNT(*) FROM hidden_songs")
    suspend fun getHiddenCount(): Int
}
