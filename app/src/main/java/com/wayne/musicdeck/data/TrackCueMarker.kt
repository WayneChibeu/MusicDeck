package com.wayne.musicdeck.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "track_cue_markers")
data class TrackCueMarker(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val songPath: String,
    val label: String,
    val positionMs: Long,
    val createdAt: Long = System.currentTimeMillis()
)
