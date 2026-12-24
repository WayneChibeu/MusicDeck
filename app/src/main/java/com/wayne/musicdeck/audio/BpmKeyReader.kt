package com.wayne.musicdeck.audio

import com.tencent.mmkv.MMKV
import java.io.File

/**
 * Reads tempo (BPM) and musical key from common audio tags without extra libraries:
 *  - ID3v2: TBPM / TKEY frames (MP3)
 *  - Vorbis comments: BPM= / INITIALKEY= / KEY= (FLAC, OGG, Opus)
 *
 * Results are cached in MMKV so smart-playlist rules do not re-read files.
 */
object BpmKeyReader {
    private const val HEAD_BYTES = 256 * 1024
    private val mmkv by lazy { MMKV.mmkvWithID("audio_bpm_key") }
    private val bpmRegex = Regex("""(?:BPM\s*=\s*|TBPM.{0,16}?)(\d{2,3})""", RegexOption.IGNORE_CASE)
    private val keyRegex = Regex("""(?:INITIALKEY\s*=\s*|KEY\s*=\s*|TKEY.{0,16}?)([A-G][#b]?m?)""", RegexOption.IGNORE_CASE)
    private val plainKeyRegex = Regex("""^([A-G][#b]?m?)$""")

    fun readBpm(filePath: String): Int? {
        if (filePath.isBlank()) return null
        val cacheKey = "bpm_${filePath.length}_${filePath.hashCode()}"
        try {
            val cached = mmkv.decodeString(cacheKey, null)
            if (cached != null) {
                val value = cached.toIntOrNull() ?: return null
                return if (value in 30..300) value else null
            }
        } catch (_: Exception) {}
        val text = readHead(filePath) ?: return null
        var bpm: Int? = null
        for (match in bpmRegex.findAll(text)) {
            val value = match.groupValues[1].toIntOrNull()
            if (value != null && value in 30..300) {
                bpm = value
                break
            }
        }
        try { mmkv.encode(cacheKey, (bpm ?: 0).toString()) } catch (_: Exception) {}
        return bpm
    }

    fun readKey(filePath: String): String? {
        if (filePath.isBlank()) return null
        val cacheKey = "key_${filePath.length}_${filePath.hashCode()}"
        try {
            val cached = mmkv.decodeString(cacheKey, null)
            if (cached != null) return cached.ifEmpty { null }
        } catch (_: Exception) {}
        val text = readHead(filePath) ?: return null
        var key: String? = null
        for (match in keyRegex.findAll(text)) {
            val candidate = match.groupValues[1]
            if (plainKeyRegex.matches(candidate)) {
                key = candidate
                break
            }
        }
        try { mmkv.encode(cacheKey, key ?: "") } catch (_: Exception) {}
        return key
    }

    fun invalidate(filePath: String) {
        try {
            mmkv.removeValueForKey("bpm_${filePath.length}_${filePath.hashCode()}")
            mmkv.removeValueForKey("key_${filePath.length}_${filePath.hashCode()}")
        } catch (_: Exception) {}
    }

    private fun readHead(filePath: String): String? {
        return try {
            val file = File(filePath)
            if (!file.exists() || file.length() < 32) return null
            val len = minOf(file.length(), HEAD_BYTES.toLong()).toInt()
            val bytes = ByteArray(len)
            file.inputStream().use { input ->
                var read = 0
                while (read < len) {
                    val n = input.read(bytes, read, len - read)
                    if (n <= 0) break
                    read += n
                }
            }
            String(bytes, Charsets.ISO_8859_1)
        } catch (_: Exception) {
            null
        }
    }
}
