package com.wayne.musicdeck.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.tencent.mmkv.MMKV
import java.io.File
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Finds a loudness gain for Sound Check, in this order:
 *  1. ReplayGain / R128 tags stored inside the audio file (instant, exact level from first note).
 *  2. A cached loudness scan made by this app for the track.
 *  3. A quick background PCM scan of the track, cached for next time.
 *
 * The target matches Sound Check's own target RMS (0.158), with a gain range of -24 dB to +9 dB.
 */
object LoudnessNormalizer {
    private const val TARGET_RMS = 0.158
    private const val MIN_GAIN_DB = -24f
    private const val MAX_GAIN_DB = 9f
    private const val TAG_HEAD_BYTES = 512 * 1024
    private const val MAX_SCAN_SAMPLES = 2_500_000L // ~25 s stereo at 48 kHz

    private val mmkv by lazy { MMKV.mmkvWithID("audio_loudness") }
    private val memoryCache = java.util.concurrent.ConcurrentHashMap<String, Float>()

    private val gainRegex = Regex("""([-+]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
    private val intRegex = Regex("""([-+]?\d+)""")

    /** Returns gain in dB for the given track path, or null when no safe level can be measured. */
    fun resolveGainDb(filePath: String): Float? {
        if (filePath.isBlank()) return null
        memoryCache[filePath]?.let { return it }

        val tagGain = readReplayGainTagDb(filePath)
        val gain = if (tagGain != null) {
            tagGain
        } else {
            val key = cacheKey(filePath)
            val cached = try { mmkv.decodeString(key, null)?.toFloatOrNull() } catch (_: Exception) { null }
            if (cached != null) {
                cached
            } else {
                val scanned = scanGainDb(filePath)
                if (scanned != null) {
                    try { mmkv.encode(key, scanned.toString()) } catch (_: Exception) {}
                }
                scanned
            }
        }
        if (gain != null) memoryCache[filePath] = gain
        return gain
    }

    /** Call when the file changed so the next play re-reads tags or rescans. */
    fun invalidate(filePath: String) {
        memoryCache.remove(filePath)
        try { mmkv.removeValueForKey(cacheKey(filePath)) } catch (_: Exception) {}
    }

    private fun cacheKey(path: String) = "lg_${path.length}_${path.hashCode()}"

    private fun clampGain(gainDb: Float): Float = gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)

    private fun readReplayGainTagDb(filePath: String): Float? {
        return try {
            val file = File(filePath)
            if (!file.exists() || file.length() < 64) return null
            val len = minOf(file.length(), TAG_HEAD_BYTES.toLong()).toInt()
            val bytes = ByteArray(len)
            file.inputStream().use { input ->
                var read = 0
                while (read < len) {
                    val n = input.read(bytes, read, len - read)
                    if (n <= 0) break
                    read += n
                }
            }
            val text = String(bytes, Charsets.ISO_8859_1)

            val rg = findGain(text, "REPLAYGAIN_TRACK_GAIN")
            if (rg != null) return clampGain(rg)

            val r128 = findInteger(text, "R128_TRACK_GAIN")
            if (r128 != null) return clampGain(r128 / 256f) // R128 tags use 1/256 LU units
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findGain(text: String, key: String): Float? {
        var from = 0
        while (true) {
            val idx = text.indexOf(key, from, ignoreCase = true)
            if (idx < 0) return null
            val start = idx + key.length
            val end = minOf(text.length, start + 160)
            if (start < end) {
                val window = text.substring(start, end)
                val match = gainRegex.find(window)
                if (match != null) {
                    val value = match.groupValues[1].toFloatOrNull()
                    if (value != null) return value
                }
            }
            from = start
        }
    }

    private fun findInteger(text: String, key: String): Float? {
        var from = 0
        while (true) {
            val idx = text.indexOf(key, from, ignoreCase = true)
            if (idx < 0) return null
            val start = idx + key.length
            val end = minOf(text.length, start + 80)
            if (start < end) {
                val window = text.substring(start, end)
                val match = intRegex.find(window)
                if (match != null) {
                    val value = match.groupValues[1].toFloatOrNull()
                    if (value != null) return value
                }
            }
            from = start
        }
    }

    private fun scanGainDb(filePath: String): Float? {
        val file = File(filePath)
        if (!file.exists() || file.length() < 1024) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(filePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex == -1 || format == null) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            } else {
                44100
            }
            val pcmFloat = android.os.Build.VERSION.SDK_INT >= 24 &&
                format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var isEos = false
            var sumSquares = 0.0
            var sampleCount = 0L
            val maxSamples = minOf(MAX_SCAN_SAMPLES, sampleRate.toLong() * 2L * 25L)
            // A broken decoder must never keep this background scan running forever.
            val deadlineMs = android.os.SystemClock.elapsedRealtime() + 8000L

            while (!isEos && sampleCount < maxSamples && android.os.SystemClock.elapsedRealtime() < deadlineMs) {
                val inputIndex = codec.dequeueInputBuffer(5000L)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    if (inputBuffer != null) {
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            isEos = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                var outputIndex = codec.dequeueOutputBuffer(bufferInfo, 5000L)
                while (outputIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIndex)
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        outputBuffer.order(ByteOrder.LITTLE_ENDIAN)
                        if (pcmFloat) {
                            val fb = outputBuffer.asFloatBuffer()
                            while (fb.hasRemaining()) {
                                val v = fb.get().toDouble()
                                sumSquares += v * v
                                sampleCount++
                            }
                        } else {
                            val sb = outputBuffer.asShortBuffer()
                            while (sb.hasRemaining()) {
                                val v = sb.get() / 32768.0
                                sumSquares += v * v
                                sampleCount++
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        isEos = true
                        break
                    }
                    outputIndex = codec.dequeueOutputBuffer(bufferInfo, 5000L)
                }
            }

            if (sampleCount < 8000) return null
            val rms = sqrt(sumSquares / sampleCount.toDouble())
            if (rms < 1e-4) return null
            val gainDb = 20.0 * log10(TARGET_RMS / rms)
            return clampGain(gainDb.toFloat())
        } catch (_: Exception) {
            return null
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {}
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }
}
