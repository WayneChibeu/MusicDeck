package com.wayne.musicdeck.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "play_history")
data class PlayHistoryEntry(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val songId: Long,
    @ColumnInfo(defaultValue = "''")
    val songPath: String = "",
    val timestamp: Long = System.currentTimeMillis()
)
