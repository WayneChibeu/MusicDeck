package com.wayne.musicdeck.utils

import android.content.Context
import android.net.Uri
import com.wayne.musicdeck.audio.NativeAudioEngine
import org.json.JSONArray
import org.json.JSONObject

/**
 * Imports AutoEQ / parametric EQ text profiles (ParametricEQ.txt) and applies them
 * as native biquad filters on top of the 5-band graphic EQ.
 *
 * File format example:
 *   Preamp: -6.3 dB
 *   Filter 1: ON PK Fc 800 Hz Gain 2.5 dB Q 1.41
 *   Filter 2: ON LS Fc 105 Hz Gain 3.0 dB Q 0.70
 *   Filter 3: ON HP Fc 20 Hz
 */
object AutoEqManager {
    private const val PREFS = "autoeq_prefs"
    private const val KEY_PROFILE = "profile"

    // Native filter type ids: 0 PK, 1 LS, 2 HS, 3 LP, 4 HP
    data class Band(val type: Int, val freqHz: Float, val gainDb: Float, val q: Float)
    data class Profile(val name: String, val preampDb: Float, val bands: List<Band>)

    private val preampRegex = Regex("""Preamp\s*:\s*([-+]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
    private val filterRegex = Regex(
        """Filter\s+\d+\s*:\s+ON\s+(\w+)\s+Fc\s+([\d.]+)\s*Hz(?:\s+Gain\s+([-+]?[\d.]+)\s*dB)?(?:\s+Q\s+([\d.]+))?""",
        RegexOption.IGNORE_CASE
    )

    fun parse(text: String, fallbackName: String = "AutoEQ Profile"): Profile? {
        if (text.isBlank()) return null
        val preamp = preampRegex.find(text)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
        val bands = mutableListOf<Band>()
        for (line in text.lines()) {
            val match = filterRegex.find(line.trim()) ?: continue
            val type = when (match.groupValues[1].uppercase()) {
                "PK" -> 0
                "LS", "LSC" -> 1
                "HS", "HSC" -> 2
                "LP", "LPC" -> 3
                "HP", "HPC" -> 4
                else -> continue
            }
            val freq = match.groupValues[2].toFloatOrNull() ?: continue
            val gain = match.groupValues[3].toFloatOrNull() ?: 0f
            val q = match.groupValues[4].toFloatOrNull() ?: 0.707f
            bands.add(Band(type, freq.coerceIn(10f, 22000f), gain.coerceIn(-24f, 24f), q.coerceIn(0.05f, 20f)))
            if (bands.size >= 10) break
        }
        if (bands.isEmpty()) return null
        return Profile(fallbackName.take(64), preamp.coerceIn(-30f, 12f), bands)
    }

    fun parseUri(context: Context, uri: Uri): Profile? {
        val text = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                // Profiles are short text files. Read at most 64 KB so a wrong pick cannot exhaust memory.
                val sb = StringBuilder()
                val chunk = CharArray(4096)
                while (sb.length < 64 * 1024) {
                    val n = reader.read(chunk)
                    if (n <= 0) break
                    sb.append(chunk, 0, minOf(n, 64 * 1024 - sb.length))
                }
                sb.toString()
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val rawName = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "AutoEQ Profile"
        val cleanName = rawName.removeSuffix(".txt")
            .replace("ParametricEQ", "")
            .replace(Regex("""[_\s]+"""), " ")
            .trim()
            .ifEmpty { "AutoEQ Profile" }
        return parse(text, cleanName)
    }

    fun save(context: Context, profile: Profile) {
        val bands = JSONArray()
        profile.bands.forEach { b ->
            bands.put(JSONObject().apply {
                put("type", b.type)
                put("freq", b.freqHz.toDouble())
                put("gain", b.gainDb.toDouble())
                put("q", b.q.toDouble())
            })
        }
        val root = JSONObject().apply {
            put("name", profile.name)
            put("preamp", profile.preampDb.toDouble())
            put("bands", bands)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PROFILE, root.toString()).apply()
    }

    fun load(context: Context): Profile? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROFILE, null) ?: return null
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("bands") ?: return null
            val bands = mutableListOf<Band>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                bands.add(Band(o.optInt("type", 0), o.optDouble("freq", 1000.0).toFloat(),
                    o.optDouble("gain", 0.0).toFloat(), o.optDouble("q", 1.0).toFloat()))
            }
            if (bands.isEmpty()) null
            else Profile(root.optString("name", "AutoEQ Profile"),
                root.optDouble("preamp", 0.0).toFloat(), bands)
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PROFILE).apply()
        NativeAudioEngine.setAutoEq(IntArray(0), FloatArray(0), FloatArray(0), FloatArray(0), 0f, false)
    }

    /** Saves the profile and pushes it to both native engines. */
    fun apply(context: Context, profile: Profile?) {
        if (profile == null) {
            clear(context)
            return
        }
        save(context, profile)
        pushToNative(profile)
    }

    fun applySaved(context: Context) {
        val profile = load(context)
        if (profile == null) {
            NativeAudioEngine.setAutoEq(IntArray(0), FloatArray(0), FloatArray(0), FloatArray(0), 0f, false)
        } else {
            pushToNative(profile)
        }
    }

    private fun pushToNative(profile: Profile) {
        val count = profile.bands.size.coerceAtMost(10)
        val types = IntArray(count) { profile.bands[it].type }
        val freqs = FloatArray(count) { profile.bands[it].freqHz }
        val gains = FloatArray(count) { profile.bands[it].gainDb }
        val qs = FloatArray(count) { profile.bands[it].q }
        NativeAudioEngine.setAutoEq(types, freqs, gains, qs, profile.preampDb, true)
    }
}
