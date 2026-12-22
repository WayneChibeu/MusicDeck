package com.wayne.musicdeck

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.widget.ImageView
import coil.load
import coil.transform.RoundedCornersTransformation
import java.io.File

/**
 * Builds a volume-aware MediaStore album art URI:
 * content://media/<volumeName>/audio/albumart/<albumId>.
 * [volumeName] can be "external_primary" or a removable volume name (for example "1234-5678").
 * Falls back to the merged "external" volume when no volume name is known.
 */
fun buildAlbumArtUri(volumeName: String?, albumId: Long): Uri? {
    if (albumId <= 0L) return null
    val volume = volumeName?.takeIf { it.isNotBlank() } ?: "external"
    return ContentUris.withAppendedId(
        Uri.parse("content://media/$volume/audio/albumart"),
        albumId
    )
}

/** Reads the volume name from a content URI like content://media/<volume>/audio/media/<id>. */
fun volumeNameFromContentUri(uri: Uri?): String? {
    val segments = uri?.pathSegments ?: return null
    return if (segments.size >= 3 && segments[1] == "audio") segments[0] else null
}

/** Volume-aware album art URI for a song, using the volume of the song's content URI. */
fun Song.albumArtUri(): Uri? = buildAlbumArtUri(volumeName, albumId)

/** Loads album art with rounded corners and the default cover as fallback. */
fun ImageView.loadAlbumArt(uri: Uri?, cornerRadiusDp: Float = 8f) {
    if (uri == null) {
        setImageResource(R.drawable.default_album_art)
        return
    }
    this.load(uri) {
        crossfade(true)
        placeholder(R.drawable.default_album_art)
        error(R.drawable.default_album_art)
        transformations(RoundedCornersTransformation(cornerRadiusDp))
    }
}

/**
 * Extension to load song cover, prioritizing custom covers from repository.
 */
fun ImageView.loadSongCover(song: Song) {
    val context = this.context
    // Directly access SharedPreferences to avoid dependency injection complexity in Views
    val prefs = context.getSharedPreferences("custom_covers", Context.MODE_PRIVATE)
    val customPath = prefs.getString(song.data, null) // Use filePath for stability
    
    if (customPath != null) {
        val file = File(customPath)
        if (file.exists()) {
            this.load(file) {
                crossfade(150)
                placeholder(R.drawable.default_album_art)
                error(R.drawable.default_album_art)
                transformations(RoundedCornersTransformation(12f))
            }
            return
        }
    }
    
    // PRIORITY: Embedded Art from File
    // We use the file path directly (song.data) as Coil is extremely stable at extracting embedded art.
    // We avoid the system URI (MediaStore album_art) entirely because it can trigger IllegalStateException on some devices.
    val audioFile = File(song.data)
    val loadTarget: Any = if (audioFile.exists()) audioFile else song.uri
    this.load(loadTarget) {
        crossfade(150)
        placeholder(R.drawable.default_album_art)
        error(R.drawable.default_album_art) // Non-crashing default fallback
        transformations(RoundedCornersTransformation(12f))
    }
}
