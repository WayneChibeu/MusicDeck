package com.wayne.musicdeck

data class Artist(
    val name: String,
    val songCount: Int,
    val album_artId: Long, // First album art for display
    val volumeName: String? = null
)
