package com.wayne.musicdeck.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CueMarkerDao {
    @Query("SELECT * FROM track_cue_markers WHERE songPath = :songPath ORDER BY positionMs ASC")
    fun observeMarkersForTrack(songPath: String): Flow<List<TrackCueMarker>>

    @Query("SELECT * FROM track_cue_markers WHERE songPath = :songPath ORDER BY positionMs ASC")
    suspend fun getMarkersForTrack(songPath: String): List<TrackCueMarker>

    @Query("SELECT * FROM track_cue_markers")
    suspend fun getAllMarkers(): List<TrackCueMarker>

    @Insert
    suspend fun insertMarker(marker: TrackCueMarker): Long

    @Query("DELETE FROM track_cue_markers WHERE id = :id")
    suspend fun deleteMarker(id: Long)

    @Query("DELETE FROM track_cue_markers WHERE songPath = :songPath")
    suspend fun deleteAllForTrack(songPath: String)
}
