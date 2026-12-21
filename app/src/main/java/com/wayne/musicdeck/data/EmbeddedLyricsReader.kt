package com.wayne.musicdeck.data

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin reader for embedded lyrics across common audio formats:
 * - MP3 ID3v2.3 / ID3v2.4: SYLT (synced) and USLT (unsynced, may contain LRC timestamps)
 * - FLAC: Vorbis Comment block (LYRICS / UNSYNCEDLYRICS)
 * - OGG / Opus: Vorbis Comment packet (LYRICS / UNSYNCEDLYRICS)
 * - M4A / MP4: ©lyr atom
 */
object EmbeddedLyricsReader {

    private const val MAX_TAG_BYTES = 4 * 1024 * 1024 // 4 MB safety cap

    fun read(filePath: String): String? {
        return try {
            val file = File(filePath)
            if (!file.exists() || !file.isFile || file.length() < 16) return null

            when (file.extension.lowercase()) {
                "mp3" -> readId3v2Lyrics(file)
                "flac" -> readFlacLyrics(file)
                "ogg", "opus", "oga" -> readOggLyrics(file)
                "m4a", "mp4", "m4b", "aac" -> readMp4Lyrics(file)
                else -> readByMagic(file)
            }?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun readByMagic(file: File): String? {
        val magic = ByteArray(4)
        RandomAccessFile(file, "r").use { raf ->
            if (raf.read(magic) < 4) return null
        }
        return when {
            magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() && magic[2] == '3'.code.toByte() ->
                readId3v2Lyrics(file)
            magic[0] == 'f'.code.toByte() && magic[1] == 'L'.code.toByte() && magic[2] == 'a'.code.toByte() && magic[3] == 'C'.code.toByte() ->
                readFlacLyrics(file)
            magic[0] == 'O'.code.toByte() && magic[1] == 'g'.code.toByte() && magic[2] == 'g'.code.toByte() && magic[3] == 'S'.code.toByte() ->
                readOggLyrics(file)
            else -> null
        }
    }

    // --- MP3 ID3v2.3 / ID3v2.4 ---

    private fun readId3v2Lyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 10) return null
            val header = ByteArray(10)
            raf.readFully(header)
            if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) {
                return null
            }

            val majorVersion = header[3].toInt() and 0xFF
            if (majorVersion != 3 && majorVersion != 4) return null
            val flags = header[5].toInt() and 0xFF
            val tagUnsync = (flags and 0x80) != 0
            val hasExtHeader = (flags and 0x40) != 0

            val tagSize = readSynchsafeInt(header, 6)
            if (tagSize <= 0 || tagSize > MAX_TAG_BYTES) return null
            val available = (raf.length() - 10).coerceAtMost(tagSize.toLong()).toInt()
            var data = ByteArray(available)
            raf.readFully(data)

            if (tagUnsync && majorVersion == 3) {
                data = deunsync(data)
            }

            var pos = 0
            if (hasExtHeader && data.size >= 4) {
                val extSize = if (majorVersion == 4) {
                    readSynchsafeInt(data, 0)
                } else {
                    readBigEndianInt(data, 0) + 4
                }
                if (extSize in 4..(data.size - pos)) {
                    pos += extSize
                }
            }

            var syltLyrics: String? = null
            var usltLyrics: String? = null

            while (pos + 10 <= data.size) {
                // Padding reached
                if (data[pos] == 0.toByte() && data[pos + 1] == 0.toByte()) break

                val frameId = String(data, pos, 4, StandardCharsets.ISO_8859_1)
                val frameSize = if (majorVersion == 4) {
                    readSynchsafeInt(data, pos + 4)
                } else {
                    readBigEndianInt(data, pos + 4)
                }
                val frameFlags2 = data[pos + 9].toInt() and 0xFF
                pos += 10

                if (frameSize <= 0 || pos + frameSize > data.size) break

                if (frameId == "SYLT" || frameId == "USLT") {
                    var frameData = data.copyOfRange(pos, pos + frameSize)
                    val frameUnsync = majorVersion == 4 && (frameFlags2 and 0x02) != 0
                    val hasDataLengthIndicator = majorVersion == 4 && (frameFlags2 and 0x01) != 0
                    if (hasDataLengthIndicator && frameData.size >= 4) {
                        frameData = frameData.copyOfRange(4, frameData.size)
                    }
                    if (frameUnsync) {
                        frameData = deunsync(frameData)
                    }

                    if (frameId == "SYLT" && syltLyrics == null) {
                        syltLyrics = parseSylt(frameData)
                    } else if (frameId == "USLT" && usltLyrics == null) {
                        usltLyrics = parseUslt(frameData)
                    }
                }

                pos += frameSize
                if (syltLyrics != null) break
            }

            return syltLyrics ?: usltLyrics
        }
    }

    private fun parseUslt(data: ByteArray): String? {
        // Format: [encoding:1][language:3][content descriptor:null-term][lyrics text]
        if (data.size < 5) return null
        val encodingByte = data[0].toInt() and 0xFF
        val charset = id3Charset(encodingByte)
        val isTwoByte = encodingByte == 1 || encodingByte == 2

        val descEnd = findTerminator(data, 4, isTwoByte)
        val textStart = if (descEnd >= 0) descEnd + (if (isTwoByte) 2 else 1) else 4
        if (textStart >= data.size) return null

        val raw = String(data, textStart, data.size - textStart, charset)
            .trim('\u0000', '\uFEFF', ' ', '\r', '\n')
        return raw.takeIf { it.isNotBlank() }
    }

    private fun parseSylt(data: ByteArray): String? {
        // Format: [encoding:1][language:3][timestamp format:1][content type:1][descriptor:null-term][entries...]
        // Each entry: [text:null-term][timestamp:4-byte BE uint32]
        if (data.size < 7) return null
        val encodingByte = data[0].toInt() and 0xFF
        val timeStampFormat = data[4].toInt() and 0xFF
        // 2 = milliseconds; 1 = MPEG frames (cannot convert reliably here)
        if (timeStampFormat != 2) return null

        val charset = id3Charset(encodingByte)
        val isTwoByte = encodingByte == 1 || encodingByte == 2

        val descEnd = findTerminator(data, 6, isTwoByte)
        if (descEnd < 0) return null
        var pos = descEnd + (if (isTwoByte) 2 else 1)

        val entries = mutableListOf<Pair<Long, String>>()
        while (pos < data.size) {
            val textEnd = findTerminator(data, pos, isTwoByte)
            if (textEnd < 0) break
            val timePos = textEnd + (if (isTwoByte) 2 else 1)
            if (timePos + 4 > data.size) break

            val lineText = String(data, pos, textEnd - pos, charset)
                .replace("\uFEFF", "")
                .replace("\r", "")
                .replace("\n", " ")
                .trim()
            val timeMs = readBigEndianUInt32(data, timePos)
            if (lineText.isNotEmpty() || entries.isNotEmpty()) {
                entries.add(timeMs to lineText)
            }
            pos = timePos + 4
        }

        if (entries.isEmpty()) return null
        return entries.sortedBy { it.first }.joinToString("\n") { (ms, text) ->
            formatLrcLine(ms, text)
        }
    }

    // --- FLAC Vorbis Comments ---

    private fun readFlacLyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 8) return null
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (String(magic, StandardCharsets.ISO_8859_1) != "fLaC") return null

            var isLast = false
            val blockHeader = ByteArray(4)
            while (!isLast && raf.filePointer + 4 <= raf.length()) {
                raf.readFully(blockHeader)
                isLast = (blockHeader[0].toInt() and 0x80) != 0
                val blockType = blockHeader[0].toInt() and 0x7F
                val blockLen = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                    ((blockHeader[2].toInt() and 0xFF) shl 8) or
                    (blockHeader[3].toInt() and 0xFF)

                if (blockLen < 0 || blockLen > MAX_TAG_BYTES || raf.filePointer + blockLen > raf.length()) {
                    return null
                }

                if (blockType == 4) { // VORBIS_COMMENT
                    val block = ByteArray(blockLen)
                    raf.readFully(block)
                    return parseVorbisComments(block, 0)
                } else {
                    raf.seek(raf.filePointer + blockLen)
                }
            }
            return null
        }
    }

    // --- OGG / Opus Vorbis Comments ---

    private fun readOggLyrics(file: File): String? {
        val maxRead = file.length().coerceAtMost(256 * 1024L).toInt()
        val buf = ByteArray(maxRead)
        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(buf)
        }
        val opusIdx = indexOfBytes(buf, "OpusTags".toByteArray(StandardCharsets.ISO_8859_1))
        if (opusIdx >= 0) {
            return parseVorbisComments(buf, opusIdx + 8)
        }
        val vorbisMarker = byteArrayOf(0x03, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte())
        val vorbisIdx = indexOfBytes(buf, vorbisMarker)
        if (vorbisIdx >= 0) {
            return parseVorbisComments(buf, vorbisIdx + vorbisMarker.size)
        }
        return null
    }

    private fun parseVorbisComments(data: ByteArray, startOffset: Int): String? {
        var pos = startOffset
        if (pos + 4 > data.size) return null
        val vendorLen = readLittleEndianInt(data, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen + 4 > data.size) return null
        pos += vendorLen

        val commentCount = readLittleEndianInt(data, pos)
        pos += 4
        if (commentCount < 0 || commentCount > 2000) return null

        var synced: String? = null
        var unsynced: String? = null
        val lrcTimestampRegex = "\\[\\d{1,2}:\\d{2}[.:]\\d{2,3}\\]".toRegex()

        for (i in 0 until commentCount) {
            if (pos + 4 > data.size) break
            val len = readLittleEndianInt(data, pos)
            pos += 4
            if (len < 0 || pos + len > data.size) break

            val entry = String(data, pos, len, StandardCharsets.UTF_8)
            pos += len

            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val key = entry.substring(0, eq).uppercase()
            if (key == "LYRICS" || key == "UNSYNCEDLYRICS" || key == "SYNCEDLYRICS") {
                val value = entry.substring(eq + 1).trim()
                if (value.isNotEmpty()) {
                    if (lrcTimestampRegex.containsMatchIn(value)) {
                        synced = value
                        break
                    } else if (unsynced == null) {
                        unsynced = value
                    }
                }
            }
        }
        return synced ?: unsynced
    }

    // --- MP4 / M4A ©lyr atom ---

    private fun readMp4Lyrics(file: File): String? {
        val marker = byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte())
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 32) return null
            // Read up to 2MB from head or tail (moov can be at end)
            val headSize = len.coerceAtMost(2L * 1024 * 1024).toInt()
            val headBuf = ByteArray(headSize)
            raf.readFully(headBuf)
            extractMp4LyricAtom(headBuf, marker)?.let { return it }

            if (len > headSize) {
                val tailStart = (len - 2L * 1024 * 1024).coerceAtLeast(headSize.toLong())
                val tailSize = (len - tailStart).toInt()
                val tailBuf = ByteArray(tailSize)
                raf.seek(tailStart)
                raf.readFully(tailBuf)
                return extractMp4LyricAtom(tailBuf, marker)
            }
            return null
        }
    }

    private fun extractMp4LyricAtom(buf: ByteArray, marker: ByteArray): String? {
        var idx = indexOfBytes(buf, marker)
        while (idx >= 4) {
            val atomSize = readBigEndianInt(buf, idx - 4)
            if (atomSize in 24..MAX_TAG_BYTES && idx - 4 + atomSize <= buf.size) {
                val dataHeaderPos = idx + 4
                if (dataHeaderPos + 16 <= buf.size) {
                    val dataSize = readBigEndianInt(buf, dataHeaderPos)
                    val dataTag = String(buf, dataHeaderPos + 4, 4, StandardCharsets.ISO_8859_1)
                    if (dataTag == "data" && dataSize in 17..atomSize) {
                        val textStart = dataHeaderPos + 16
                        val textLen = dataSize - 16
                        if (textStart + textLen <= buf.size) {
                            val text = String(buf, textStart, textLen, StandardCharsets.UTF_8).trim()
                            if (text.isNotEmpty()) return text
                        }
                    }
                }
            }
            idx = indexOfBytes(buf, marker, idx + 4)
        }
        return null
    }

    // --- Binary Helpers ---

    private fun id3Charset(encoding: Int): Charset = when (encoding) {
        0 -> StandardCharsets.ISO_8859_1
        1 -> StandardCharsets.UTF_16
        2 -> StandardCharsets.UTF_16BE
        3 -> StandardCharsets.UTF_8
        else -> StandardCharsets.ISO_8859_1
    }

    private fun findTerminator(data: ByteArray, start: Int, isTwoByte: Boolean): Int {
        var i = start
        if (isTwoByte) {
            while (i + 1 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) return i
                i += 2
            }
        } else {
            while (i < data.size) {
                if (data[i] == 0.toByte()) return i
                i++
            }
        }
        return -1
    }

    private fun deunsync(input: ByteArray): ByteArray {
        val out = ByteArray(input.size)
        var j = 0
        var i = 0
        while (i < input.size) {
            out[j++] = input[i]
            if (input[i] == 0xFF.toByte() && i + 1 < input.size && input[i + 1] == 0x00.toByte()) {
                i += 2
            } else {
                i++
            }
        }
        return out.copyOf(j)
    }

    private fun formatLrcLine(timeMs: Long, text: String): String {
        val totalSec = timeMs / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        val cs = (timeMs % 1000) / 10
        return String.format("[%02d:%02d.%02d]%s", min, sec, cs, text)
    }

    private fun readSynchsafeInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)
    }

    private fun readBigEndianInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readBigEndianUInt32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun readLittleEndianInt(data: ByteArray, offset: Int): Int {
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int = 0): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        outer@ for (i in fromIndex..limit) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
