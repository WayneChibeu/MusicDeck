package com.wayne.musicdeck

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import com.wayne.musicdeck.data.EQPreset
import com.wayne.musicdeck.data.Playlist
import com.wayne.musicdeck.data.PlaylistSong
import com.wayne.musicdeck.data.SongPlayCount
import java.io.File

object BackupHelper {

    data class BackupData(
        val version: Int,
        val playlists: List<PlaylistBackup>,
        val playCounts: List<PlayCountBackup> = emptyList(),
        val eqPresets: List<EQPreset> = emptyList()
    )

    data class SongRef(
        val songId: Long,
        val songPath: String? = null,
        val title: String? = null,
        val artist: String? = null
    )

    data class PlaylistBackup(
        val name: String,
        val songs: List<SongRef>
    )

    data class PlayCountBackup(
        val filePath: String,
        val songId: Long,
        val playCount: Int,
        val lastPlayed: Long,
        val title: String? = null,
        val artist: String? = null
    )

    fun exportToJson(
        playlists: List<Pair<Playlist, List<PlaylistSong>>>,
        songLookupByPath: Map<String, Song> = emptyMap(),
        playCounts: List<SongPlayCount> = emptyList(),
        eqPresets: List<EQPreset> = emptyList()
    ): String {
        val playlistsArray = JSONArray()
        for ((playlist, songs) in playlists) {
            val songsArray = JSONArray()
            for (ps in songs) {
                val meta = songLookupByPath[ps.songPath]
                songsArray.put(JSONObject().apply {
                    put("songId", ps.songId)
                    put("songPath", ps.songPath)
                    if (meta != null) {
                        put("title", meta.title)
                        put("artist", meta.artist)
                    }
                })
            }
            playlistsArray.put(JSONObject().apply {
                put("name", playlist.name)
                put("songs", songsArray)
            })
        }

        val playCountsArray = JSONArray()
        for (pc in playCounts) {
            val meta = songLookupByPath[pc.filePath]
            playCountsArray.put(JSONObject().apply {
                put("filePath", pc.filePath)
                put("songId", pc.songId)
                put("playCount", pc.playCount)
                put("lastPlayed", pc.lastPlayed)
                if (meta != null) {
                    put("title", meta.title)
                    put("artist", meta.artist)
                }
            })
        }

        val eqArray = JSONArray()
        for (preset in eqPresets) {
            eqArray.put(JSONObject(preset.toJson()))
        }

        val root = JSONObject().apply {
            put("format", "MusicDeck.Backup")
            put("version", 2)
            put("app", "MusicDeck")
            put("exportDate", System.currentTimeMillis())
            put("playlists", playlistsArray)
            put("playCounts", playCountsArray)
            put("eqPresets", eqArray)
        }

        return root.toString(2)
    }

    fun parseFromJson(json: String): BackupData? {
        return try {
            val root = JSONObject(json)
            val version = root.optInt("version", 1)
            val playlistsArray = root.optJSONArray("playlists") ?: JSONArray()

            val playlists = mutableListOf<PlaylistBackup>()
            for (i in 0 until playlistsArray.length()) {
                val playlistJson = playlistsArray.getJSONObject(i)
                val name = playlistJson.getString("name")
                val songsArray = playlistJson.optJSONArray("songs") ?: JSONArray()

                val songRefs = mutableListOf<SongRef>()
                for (j in 0 until songsArray.length()) {
                    val item = songsArray.get(j)
                    if (item is JSONObject) {
                        songRefs.add(
                            SongRef(
                                songId = item.optLong("songId", -1L),
                                songPath = item.optString("songPath").takeIf { it.isNotBlank() },
                                title = item.optString("title").takeIf { it.isNotBlank() },
                                artist = item.optString("artist").takeIf { it.isNotBlank() }
                            )
                        )
                    } else if (item is Number) {
                        songRefs.add(SongRef(songId = item.toLong()))
                    }
                }

                playlists.add(PlaylistBackup(name, songRefs))
            }

            val playCounts = mutableListOf<PlayCountBackup>()
            val pcArray = root.optJSONArray("playCounts")
            if (pcArray != null) {
                for (i in 0 until pcArray.length()) {
                    val obj = pcArray.getJSONObject(i)
                    val path = obj.optString("filePath")
                    if (path.isBlank()) continue
                    playCounts.add(
                        PlayCountBackup(
                            filePath = path,
                            songId = obj.optLong("songId", -1L),
                            playCount = obj.optInt("playCount", 0),
                            lastPlayed = obj.optLong("lastPlayed", System.currentTimeMillis()),
                            title = obj.optString("title").takeIf { it.isNotBlank() },
                            artist = obj.optString("artist").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }

            val eqPresets = mutableListOf<EQPreset>()
            val eqArray = root.optJSONArray("eqPresets")
            if (eqArray != null) {
                for (i in 0 until eqArray.length()) {
                    val obj = eqArray.optJSONObject(i) ?: continue
                    EQPreset.fromJson(obj.toString())?.let { eqPresets.add(it) }
                }
            }

            BackupData(version, playlists, playCounts, eqPresets)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Resolves a backed-up song reference against the current library:
     * 1. Exact file path
     * 2. Filename match
     * 3. Case-insensitive title + artist match
     * 4. Legacy MediaStore songId fallback
     */
    fun matchSong(ref: SongRef, allSongs: List<Song>): Song? {
        if (!ref.songPath.isNullOrBlank()) {
            allSongs.find { it.data == ref.songPath }?.let { return it }
            val fileName = File(ref.songPath).name
            if (fileName.isNotBlank()) {
                allSongs.find { File(it.data).name.equals(fileName, ignoreCase = true) }?.let { return it }
            }
        }
        if (!ref.title.isNullOrBlank()) {
            val match = if (!ref.artist.isNullOrBlank()) {
                allSongs.find {
                    it.title.equals(ref.title, ignoreCase = true) &&
                        it.artist.equals(ref.artist, ignoreCase = true)
                }
            } else {
                allSongs.find { it.title.equals(ref.title, ignoreCase = true) }
            }
            if (match != null) return match
        }
        if (ref.songId >= 0L) {
            allSongs.find { it.id == ref.songId }?.let { return it }
        }
        return null
    }

    fun getBackupFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, "musicdeck_backup.deckbackup")
    }

    fun saveBackup(context: Context, json: String): Boolean {
        return try {
            getBackupFile(context).writeText(json)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    fun loadBackup(context: Context): String? {
        return try {
            val file = getBackupFile(context)
            if (file.exists()) {
                file.readText()
            } else {
                val legacy = File(file.parentFile, "musicdeck_backup.json")
                if (legacy.exists()) legacy.readText() else null
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
