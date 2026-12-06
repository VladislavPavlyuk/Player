package app.vibe.player.ui

import app.vibe.player.extOf
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

object DurationRead {
    fun fromBytes(name: String, bytes: ByteArray): Long {
        if (bytes.size < 32) return 0L
        val ext = extOf(name)
        val ms = when (ext) {
            "mp4", "m4v", "mov", "f4v" -> mp4(bytes)
            "mkv", "webm" -> mkv(bytes)
            "avi" -> avi(bytes)
            else -> 0L
        }
        return ms.takeIf { it in 1_000L..(36 * 60 * 60 * 1_000L) } ?: 0L
    }

    fun wantsTail(name: String): Boolean = extOf(name) in setOf("mp4", "m4v", "mov", "f4v")

    private fun mp4(bytes: ByteArray): Long {
        var at = 0
        while (at + 24 <= bytes.size) {
            val hit = indexOf(bytes, at, byteArrayOf('m'.code.toByte(), 'v'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte()))
            if (hit < 0 || hit + 24 >= bytes.size) return 0L
            val version = bytes[hit + 4].toInt() and 0xff
            val timescale: Long
            val units: Long
            if (version == 0 && hit + 20 <= bytes.size) {
                timescale = u32(bytes, hit + 16)
                units = u32(bytes, hit + 20)
            } else if (version == 1 && hit + 32 <= bytes.size) {
                timescale = u32(bytes, hit + 24)
                units = u64(bytes, hit + 28)
            } else {
                at = hit + 4
                continue
            }
            if (timescale in 1..1_000_000_000 && units > 0) {
                return units * 1000L / timescale
            }
            at = hit + 4
        }
        return 0L
    }

    private fun mkv(bytes: ByteArray): Long {
        var scale = 1_000_000L
        val scaleAt = indexOf(bytes, 0, byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte()))
        if (scaleAt >= 0) {
            val vint = readVint(bytes, scaleAt + 3)
            if (vint != null) {
                val start = scaleAt + 3 + vint.second
                val width = vint.first.toInt()
                if (width in 1..8 && start + width <= bytes.size) {
                    var value = 0L
                    for (i in 0 until width) value = (value shl 8) or (bytes[start + i].toInt() and 0xff).toLong()
                    if (value in 1..1_000_000_000) scale = value
                }
            }
        }
        var at = 0
        while (at + 6 < bytes.size) {
            val hit = indexOf(bytes, at, byteArrayOf(0x44, 0x89.toByte()))
            if (hit < 0) return 0L
            val vint = readVint(bytes, hit + 2) ?: return 0L
            val start = hit + 2 + vint.second
            val width = vint.first.toInt()
            if (width == 8 && start + 8 <= bytes.size) {
                val raw = Double.fromBits(u64(bytes, start))
                if (raw.isFinite() && raw > 0) return (raw * scale / 1_000_000.0).toLong()
            } else if (width == 4 && start + 4 <= bytes.size) {
                val raw = Float.fromBits(u32(bytes, start).toInt()).toDouble()
                if (raw.isFinite() && raw > 0) return (raw * scale / 1_000_000.0).toLong()
            }
            at = hit + 2
        }
        return 0L
    }

    private fun avi(bytes: ByteArray): Long {
        val hit = indexOf(bytes, 0, byteArrayOf('a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'h'.code.toByte()))
        if (hit < 0 || hit + 28 > bytes.size) return 0L
        val micros = u32le(bytes, hit + 8)
        val frames = u32le(bytes, hit + 24)
        if (micros <= 0 || frames <= 0) return 0L
        return micros * frames / 1000L
    }

    private fun readVint(bytes: ByteArray, at: Int): Pair<Long, Int>? {
        if (at >= bytes.size) return null
        val first = bytes[at].toInt() and 0xff
        if (first == 0) return null
        var mask = 0x80
        var len = 1
        while (len <= 8 && first and mask == 0) {
            mask = mask shr 1
            len++
        }
        if (len > 8 || at + len > bytes.size) return null
        var value = (first and (mask - 1)).toLong()
        for (i in 1 until len) value = (value shl 8) or (bytes[at + i].toInt() and 0xff).toLong()
        return value to len
    }

    private fun indexOf(bytes: ByteArray, start: Int, needle: ByteArray): Int {
        val last = bytes.size - needle.size
        var i = start
        while (i <= last) {
            var matched = true
            for (n in needle.indices) {
                if (bytes[i + n] != needle[n]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun u32(bytes: ByteArray, at: Int): Long {
        if (at + 4 > bytes.size) return 0L
        return ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
    }

    private fun u32le(bytes: ByteArray, at: Int): Long {
        if (at + 4 > bytes.size) return 0L
        return ByteBuffer.wrap(bytes, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
    }

    private fun u64(bytes: ByteArray, at: Int): Long {
        if (at + 8 > bytes.size) return 0L
        return ByteBuffer.wrap(bytes, at, 8).order(ByteOrder.BIG_ENDIAN).long
    }

    fun headSize(fileSize: Long): Int = min(fileSize, 768L * 1024L).toInt().coerceAtLeast(0)

    fun tailSize(fileSize: Long): Int = min(fileSize, 2L * 1024L * 1024L).toInt().coerceAtLeast(0)
}
