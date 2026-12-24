package com.wayne.musicdeck.utils

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * Native scrobbling to ListenBrainz (user token) and Last.fm (API key + secret + web auth).
 * The app also keeps sending the ASLFM play-state broadcast for apps like Pano Scrobbler.
 */
object ScrobbleManager {
    data class Track(
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Int,
        val startedAtSec: Long = System.currentTimeMillis() / 1000L
    )

    fun lastFmAuthUrl(apiKey: String): String =
        "https://www.last.fm/api/auth/?api_key=${Uri.encode(apiKey)}&cb=musicdeck://lastfm"

    fun isListenBrainzReady(settings: SettingsManager): Boolean =
        !settings.listenBrainzToken.isNullOrBlank()

    fun isLastFmReady(settings: SettingsManager): Boolean =
        !settings.lastFmApiKey.isNullOrBlank() &&
            !settings.lastFmApiSecret.isNullOrBlank() &&
            !settings.lastFmSessionKey.isNullOrBlank()

    suspend fun playingNow(context: Context, track: Track) {
        val settings = SettingsManager(context)
        val artist = track.artist.ifBlank { "Unknown Artist" }
        val title = track.title
        if (title.isBlank()) return

        if (isListenBrainzReady(settings)) {
            val payload = JSONObject().apply {
                put("listen_type", "playing_now")
                put("payload", JSONArray().put(JSONObject().apply {
                    put("track_metadata", JSONObject().apply {
                        put("artist_name", artist)
                        put("track_name", title)
                        if (track.album.isNotBlank()) put("release_name", track.album)
                    })
                }))
            }
            postJson(
                "https://api.listenbrainz.org/1/submit-listens",
                mapOf("Authorization" to "Token ${settings.listenBrainzToken?.trim()}"),
                payload.toString()
            )
        }

        if (isLastFmReady(settings)) {
            lastFmCall(context, linkedMapOf(
                "method" to "track.updateNowPlaying",
                "artist" to artist,
                "track" to title,
                "album" to track.album
            ))
        }
    }

    suspend fun scrobble(context: Context, track: Track) {
        val settings = SettingsManager(context)
        if (track.durationSec < 30) return // Last.fm / ListenBrainz minimum length
        val artist = track.artist.ifBlank { "Unknown Artist" }
        val title = track.title
        if (title.isBlank()) return

        if (isListenBrainzReady(settings)) {
            val payload = JSONObject().apply {
                put("listen_type", "single")
                put("payload", JSONArray().put(JSONObject().apply {
                    put("listened_at", track.startedAtSec)
                    put("track_metadata", JSONObject().apply {
                        put("artist_name", artist)
                        put("track_name", title)
                        if (track.album.isNotBlank()) put("release_name", track.album)
                    })
                }))
            }
            postJson(
                "https://api.listenbrainz.org/1/submit-listens",
                mapOf("Authorization" to "Token ${settings.listenBrainzToken?.trim()}"),
                payload.toString()
            )
        }

        if (isLastFmReady(settings)) {
            lastFmCall(context, linkedMapOf(
                "method" to "track.scrobble",
                "artist[0]" to artist,
                "track[0]" to title,
                "album[0]" to track.album,
                "timestamp[0]" to track.startedAtSec.toString()
            ))
        }
    }

    /** Exchanges the token from musicdeck://lastfm?token=... for a Last.fm session key. */
    suspend fun completeLastFmAuth(context: Context, token: String): String? {
        val settings = SettingsManager(context)
        val key = settings.lastFmApiKey?.trim().orEmpty()
        val secret = settings.lastFmApiSecret?.trim().orEmpty()
        if (key.isEmpty() || secret.isEmpty() || token.isBlank()) return null
        val response = lastFmRequest(linkedMapOf(
            "method" to "auth.getSession",
            "api_key" to key,
            "token" to token
        ), secret) ?: return null
        return try {
            val session = response.optJSONObject("session") ?: return null
            val sessionKey = session.optString("key")
            val name = session.optString("name")
            if (sessionKey.isBlank()) return null
            settings.lastFmSessionKey = sessionKey
            settings.lastFmUser = name
            name.ifBlank { "Last.fm" }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lastFmCall(context: Context, params: Map<String, String>) {
        val settings = SettingsManager(context)
        val key = settings.lastFmApiKey?.trim().orEmpty()
        val secret = settings.lastFmApiSecret?.trim().orEmpty()
        val sessionKey = settings.lastFmSessionKey?.trim().orEmpty()
        if (key.isEmpty() || secret.isEmpty() || sessionKey.isEmpty()) return
        val all = linkedMapOf<String, String>()
        all.putAll(params)
        all["api_key"] = key
        all["sk"] = sessionKey
        lastFmRequest(all, secret)
    }

    private suspend fun lastFmRequest(params: Map<String, String>, secret: String): JSONObject? {
        val sig = apiSignature(params, secret)
        val body = StringBuilder()
        for ((k, v) in params) {
            if (body.isNotEmpty()) body.append('&')
            body.append(URLEncoder.encode(k, "UTF-8")).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        body.append(if (body.isNotEmpty()) "&" else "").append("api_sig=").append(sig).append("&format=json")
        val raw = postForm("https://ws.audioscrobbler.com/2.0/", body.toString()) ?: return null
        return try {
            val obj = JSONObject(raw)
            if (obj.has("error")) null else obj
        } catch (_: Exception) {
            null
        }
    }

    private fun apiSignature(params: Map<String, String>, secret: String): String {
        val sb = StringBuilder()
        params.keys.sorted().forEach { key -> sb.append(key).append(params[key]) }
        sb.append(secret)
        return md5(sb.toString())
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private suspend fun postJson(url: String, headers: Map<String, String>, body: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("User-Agent", "MusicDeck/3.4.1")
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                try {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    stream?.bufferedReader()?.use { it.readText() }
                } catch (_: Exception) {}
                conn.disconnect()
                code in 200..299
            } catch (_: Exception) {
                false
            }
        }

    private suspend fun postForm(url: String, body: String): String? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                setRequestProperty("User-Agent", "MusicDeck/3.4.1")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }
            conn.disconnect()
            if (code in 200..299) text else null
        } catch (_: Exception) {
            null
        }
    }
}
