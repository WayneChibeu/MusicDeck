package com.wayne.musicdeck.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "hidden_songs")
data class HiddenSong(
    @PrimaryKey val songPath: String,
    val hiddenAt: Long = System.currentTimeMillis()
)
