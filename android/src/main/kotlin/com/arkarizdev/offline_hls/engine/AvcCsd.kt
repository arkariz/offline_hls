package com.arkarizdev.offline_hls.engine

import java.io.ByteArrayOutputStream

/**
 * Some devices' MPEG-TS extractors (seen on a Qualcomm Xiaomi, Android 14) return
 * an H.264 track whose `csd-0` holds both SPS and PPS and that has no `csd-1`.
 * `MediaMuxer` builds the MP4 `avcC` box only from `csd-0` (SPS) plus `csd-1`
 * (PPS), so such a track fails in `stop()` with "Missing codec specific data".
 * [split] turns that combined `csd-0` back into the two buffers.
 */
internal object AvcCsd {
    private val START = byteArrayOf(0, 0, 0, 1)

    /**
     * Splits Annex-B [csd0] into (SPS NAL units, PPS NAL units), each NAL unit
     * prefixed with a 4-byte start code. Returns null when [csd0] does not
     * contain at least one SPS (type 7) and one PPS (type 8).
     */
    fun split(csd0: ByteArray): Pair<ByteArray, ByteArray>? {
        val sps = ByteArrayOutputStream()
        val pps = ByteArrayOutputStream()
        for (nal in nalUnits(csd0)) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                7 -> { sps.write(START); sps.write(nal) }
                8 -> { pps.write(START); pps.write(nal) }
            }
        }
        if (sps.size() == 0 || pps.size() == 0) return null
        return sps.toByteArray() to pps.toByteArray()
    }

    /** NAL unit payloads between 3- or 4-byte start codes. */
    private fun nalUnits(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (start-code offset, payload offset)
        var i = 0
        while (i + 2 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                val codeAt = if (i > 0 && b[i - 1].toInt() == 0) i - 1 else i
                starts += codeAt to i + 3
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexed { k, (_, payload) ->
            val end = if (k + 1 < starts.size) starts[k + 1].first else b.size
            b.copyOfRange(payload, end)
        }
    }
}
