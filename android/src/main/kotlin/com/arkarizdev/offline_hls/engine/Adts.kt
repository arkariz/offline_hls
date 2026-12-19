package com.arkarizdev.offline_hls.engine

import java.nio.ByteBuffer

/**
 * MediaExtractor hands over AAC from MPEG-TS as several frames glued together,
 * each still carrying an ADTS header. MP4 wants one raw frame per sample;
 * without splitting them the audio is corrupt even though the file looks fine.
 */
internal object Adts {
    /** A raw frame inside a sample; [timeUs] is relative to the start of the sample. */
    class Frame(val offset: Int, val size: Int, val timeUs: Long)

    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** null when the sample is not an ADTS sequence (it is already raw). */
    fun split(buf: ByteBuffer, size: Int): List<Frame>? {
        val out = ArrayList<Frame>()
        var pos = 0
        var samples = 0L
        while (pos < size) {
            if (size - pos < 7) return null
            fun u(i: Int) = buf.get(pos + i).toInt() and 0xff
            if (u(0) != 0xff || (u(1) and 0xf6) != 0xf0) return null
            val rate = RATES.getOrNull((u(2) shr 2) and 0x0f) ?: return null
            val header = if (u(1) and 1 == 1) 7 else 9
            val length = ((u(3) and 0x03) shl 11) or (u(4) shl 3) or (u(5) shr 5)
            if (length <= header || pos + length > size) return null
            // Several blocks per header cannot be split without decoding the bitstream.
            if (u(6) and 0x03 != 0) throw MuxException("adts multi block")
            out += Frame(pos + header, length - header, samples * 1_000_000L / rate)
            samples += 1024
            pos += length
        }
        return out.ifEmpty { null }
    }
}
