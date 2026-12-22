package com.wayne.musicdeck

data class Album(
    val id: Long,
    val name: String,
    val artist: String,
    val songCount: Int,
    val volumeName: String? = null
)
