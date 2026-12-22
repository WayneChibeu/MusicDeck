package com.wayne.musicdeck

import android.net.Uri

data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val uri: Uri,
    val duration: Long,
    val data: String, // File path
    val dateAdded: Long = 0L
)

/** Storage volume of the song, for example "external_primary" or "1234-5678". */
val Song.volumeName: String?
    get() = volumeNameFromContentUri(uri)

/** Volume plus album ID. MediaStore album IDs are only unique inside one storage volume. */
val Song.albumKey: Pair<String?, Long>
    get() = volumeName to albumId
