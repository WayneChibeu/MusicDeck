package com.wayne.musicdeck.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Rules for a user-made smart playlist. A rule set to 0 or false is ignored. */
data class SmartPlaylistRules(
    val unplayedOnly: Boolean = false,
    val minPlayCount: Int = 0,
    val addedWithinDays: Int = 0,
    val losslessOnly: Boolean = false,
    val minDurationMinutes: Int = 0,
    val maxDurationMinutes: Int = 0,
    val minBpm: Int = 0,
    val maxBpm: Int = 0,
    val limit: Int = 50
)

data class CustomSmartPlaylist(
    val id: Long,
    val name: String,
    val rules: SmartPlaylistRules
)

/**
 * Stores user-created rule-based smart playlists as JSON in SharedPreferences.
 * IDs start at -200 and go down, so they never collide with real playlist IDs
 * and are recognised by SmartPlaylistManager.isSmartPlaylist().
 */
object SmartPlaylistStore {
    const val CUSTOM_ID_START = -200L
    private const val PREFS = "smart_playlist_prefs"
    private const val KEY_LISTS = "custom_lists"

    fun isCustomSmartPlaylist(id: Long): Boolean = id <= CUSTOM_ID_START

    fun getAll(context: Context): List<CustomSmartPlaylist> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LISTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<CustomSmartPlaylist>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val r = o.optJSONObject("rules") ?: JSONObject()
                out.add(
                    CustomSmartPlaylist(
                        id = o.optLong("id", CUSTOM_ID_START - i),
                        name = o.optString("name", "Smart Playlist"),
                        rules = SmartPlaylistRules(
                            unplayedOnly = r.optBoolean("unplayedOnly", false),
                            minPlayCount = r.optInt("minPlayCount", 0),
                            addedWithinDays = r.optInt("addedWithinDays", 0),
                            losslessOnly = r.optBoolean("losslessOnly", false),
                            minDurationMinutes = r.optInt("minDurationMinutes", 0),
                            maxDurationMinutes = r.optInt("maxDurationMinutes", 0),
                            minBpm = r.optInt("minBpm", 0),
                            maxBpm = r.optInt("maxBpm", 0),
                            limit = r.optInt("limit", 50)
                        )
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, name: String, rules: SmartPlaylistRules): CustomSmartPlaylist {
        val existing = getAll(context)
        val nextId = (existing.minOfOrNull { it.id } ?: (CUSTOM_ID_START + 1)) - 1L
        val item = CustomSmartPlaylist(nextId, name.trim().ifEmpty { "Smart Playlist" }, rules)
        saveAll(context, existing + item)
        return item
    }

    fun rename(context: Context, id: Long, newName: String) {
        val list = getAll(context).map {
            if (it.id == id) it.copy(name = newName.trim().ifEmpty { it.name }) else it
        }
        saveAll(context, list)
    }

    fun delete(context: Context, id: Long) {
        saveAll(context, getAll(context).filterNot { it.id == id })
    }

    private fun saveAll(context: Context, lists: List<CustomSmartPlaylist>) {
        val arr = JSONArray()
        for (item in lists) {
            val r = item.rules
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("name", item.name)
                put("rules", JSONObject().apply {
                    put("unplayedOnly", r.unplayedOnly)
                    put("minPlayCount", r.minPlayCount)
                    put("addedWithinDays", r.addedWithinDays)
                    put("losslessOnly", r.losslessOnly)
                    put("minDurationMinutes", r.minDurationMinutes)
                    put("maxDurationMinutes", r.maxDurationMinutes)
                    put("minBpm", r.minBpm)
                    put("maxBpm", r.maxBpm)
                    put("limit", r.limit)
                })
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LISTS, arr.toString()).apply()
    }

    /** Short human-readable summary of a rule set, for list rows. */
    fun describeRules(rules: SmartPlaylistRules): String {
        val parts = mutableListOf<String>()
        if (rules.unplayedOnly) parts.add("Never played")
        if (rules.minPlayCount > 0) parts.add("Played ${rules.minPlayCount}+ times")
        if (rules.addedWithinDays > 0) parts.add("Added in last ${rules.addedWithinDays} days")
        if (rules.losslessOnly) parts.add("Lossless only")
        if (rules.minDurationMinutes > 0) parts.add("Longer than ${rules.minDurationMinutes} min")
        if (rules.maxDurationMinutes > 0) parts.add("Shorter than ${rules.maxDurationMinutes} min")
        if (rules.minBpm > 0) parts.add("BPM ${rules.minBpm}+")
        if (rules.maxBpm > 0) parts.add("BPM up to ${rules.maxBpm}")
        return if (parts.isEmpty()) "All songs" else parts.joinToString(" · ")
    }
}
