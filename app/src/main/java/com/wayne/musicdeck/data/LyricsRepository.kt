package com.wayne.musicdeck.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class LyricsRepository(private val context: Context) {
    private val prefs: SharedPreferences = 
        context.getSharedPreferences("lyrics", Context.MODE_PRIVATE)
    
    private val lyricsApiService = LyricsApiService()
    
    companion object {
        private const val TAG = "LyricsRepository"
    }
    
    /**
     * Save lyric file path for a specific song
     */
    fun saveLyricPath(filePath: String, lyricPath: String) {
        prefs.edit().putString(filePath, lyricPath).apply()
    }
    
    /**
     * Get lyric file path for a song
     */
    fun getLyricPath(filePath: String): String? {
        return prefs.getString(filePath, null)
    }
    
    /**
     * Remove lyric file for a song
     */
    fun removeLyricPath(filePath: String) {
        prefs.edit().remove(filePath).apply()
    }
    
    /**
     * Check if a song has lyrics (checks internal cache AND local storage side-by-side)
     */
    suspend fun hasLyrics(filePath: String): Boolean = withContext(Dispatchers.IO) {
        if (prefs.contains(filePath)) return@withContext true
        findLocalLrcFile(filePath) != null
    }

    /**
     * Look for a .lrc file in the same directory as the song file.
     */
    fun findLocalLrcFile(songPath: String): String? {
        return try {
            val songFile = File(songPath)
            if (!songFile.exists()) return null
            
            val parent = songFile.parentFile ?: return null
            val songName = songFile.nameWithoutExtension
            
            // Check for EXACT name match (e.g., song.mp3 -> song.lrc)
            val lrcFile = File(parent, "$songName.lrc")
            if (lrcFile.exists()) return lrcFile.absolutePath
            
            // Case-insensitive check if exact fails
            val sibs = parent.listFiles() ?: return null
            sibs.find { 
                it.extension.equals("lrc", ignoreCase = true) && 
                it.nameWithoutExtension.equals(songName, ignoreCase = true) 
            }?.absolutePath
            
        } catch (e: Exception) {
            null
        }
    }
    
    /**
     * Fetch lyrics from LRCLIB API and save locally
     * @return FetchResult indicating success/failure
     */
    suspend fun fetchAndSaveLyrics(
        songId: Long,
        trackName: String,
        artistName: String,
        filePath: String, // Use path for stabilization
        albumName: String? = null,
        durationMs: Long? = null
    ): FetchResult {
        Log.d(TAG, "Fetching lyrics for: $trackName by $artistName")
        
        val durationSeconds = durationMs?.let { (it / 1000).toInt() }
        
        return when (val result = lyricsApiService.fetchSyncedLyrics(
            trackName = trackName,
            artistName = artistName,
            albumName = albumName,
            durationSeconds = durationSeconds
        )) {
            is LyricsResult.Success -> {
                try {
                    withContext(Dispatchers.IO) {
                        // Save lyrics to internal storage
                        val fileName = "lyrics_${songId}.lrc"
                        val file = File(context.filesDir, fileName)
                        
                        if (result.isSynced) {
                            // Already in LRC format, save directly
                            file.writeText(result.lyrics)
                        } else {
                            // Convert plain text to simple display format
                            // Plain lyrics don't have timestamps, but we can still display them
                            val formattedLyrics = result.lyrics.lines()
                                .filter { it.isNotBlank() }
                                .joinToString("\n") { "[00:00.00]$it" }
                            file.writeText(formattedLyrics)
                        }
                        
                        // Save path to prefs
                        saveLyricPath(filePath, file.absolutePath)
                    }
                    
                    Log.d(TAG, "Lyrics saved successfully (synced: ${result.isSynced})")
                    FetchResult.Success(isSynced = result.isSynced)
                    
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save lyrics file", e)
                    FetchResult.Error("Failed to save: ${e.message}")
                }
            }
            is LyricsResult.NotFound -> {
                Log.d(TAG, "Lyrics not found")
                FetchResult.NotFound
            }
            is LyricsResult.Error -> {
                Log.e(TAG, "API error: ${result.message}")
                FetchResult.Error(result.message)
            }
        }
    }
    
    /**
     * Read embedded lyrics directly from audio file metadata tags (ID3v2 SYLT/USLT, FLAC/OGG Vorbis comments, MP4 ©lyr).
     */
    fun readEmbeddedLyrics(songPath: String): List<LyricLine> {
        val raw = EmbeddedLyricsReader.read(songPath) ?: return emptyList()
        return parseLrcLines(raw.lines())
    }

    /**
     * Parse .lrc file and return list of lyric lines with timestamps
     */
    suspend fun parseLrcFile(filePath: String): List<LyricLine> = withContext(Dispatchers.IO) {
        val file = File(filePath)
        if (!file.exists()) return@withContext emptyList()

        try {
            parseLrcLines(file.readLines())
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /**
     * Parse raw LRC or plain-text lines into sorted LyricLine entries.
     */
    fun parseLrcLines(rawLines: List<String>): List<LyricLine> {
        val lyrics = mutableListOf<LyricLine>()
        val timeTagRegex = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]")
        val offsetRegex = Regex("\\[offset\\s*:\\s*([+-]?\\d+)\\]", RegexOption.IGNORE_CASE)

        try {
            // [offset:±ms] adjusts every timestamp in the file
            var offsetMs = 0L
            rawLines.forEach { line ->
                offsetRegex.find(line)?.let { match ->
                    offsetMs = match.groupValues[1].toLongOrNull() ?: 0L
                }
            }

            rawLines.forEach { line ->
                var rest = line.trimStart()
                val timestamps = mutableListOf<Long>()

                // Support multiple leading timestamps, e.g. [00:10.00][01:20.00]Chorus
                while (true) {
                    val match = timeTagRegex.find(rest) ?: break
                    if (match.range.first != 0) break

                    val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                    val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                    val fraction = match.groupValues[3]
                    val fractionMs = when (fraction.length) {
                        1 -> (fraction.toLongOrNull() ?: 0L) * 100
                        2 -> (fraction.toLongOrNull() ?: 0L) * 10
                        3 -> fraction.toLongOrNull() ?: 0L
                        else -> 0L
                    }

                    timestamps.add((minutes * 60 + seconds) * 1000 + fractionMs)
                    rest = rest.substring(match.range.last + 1)
                }

                if (timestamps.isNotEmpty()) {
                    val text = rest.trim()
                    timestamps.forEach { baseTime ->
                        val timeMs = (baseTime + offsetMs).coerceAtLeast(0L)
                        lyrics.add(LyricLine(timeMs, text))
                    }
                }
            }

            // If no timed lyrics found, keep plain text unsynced (timeMs = 0)
            if (lyrics.isEmpty()) {
                rawLines.filter { it.isNotBlank() && !it.trimStart().startsWith("[") }.forEach { text ->
                    lyrics.add(LyricLine(0L, text.trim()))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return lyrics.sortedBy { it.timeMs }
    }
}

/**
 * Represents a single line of lyrics with its timestamp
 */
data class LyricLine(
    val timeMs: Long,
    val text: String
)

/**
 * Result of fetching lyrics from API
 */
sealed class FetchResult {
    data class Success(val isSynced: Boolean) : FetchResult()
    object NotFound : FetchResult()
    data class Error(val message: String) : FetchResult()
}
