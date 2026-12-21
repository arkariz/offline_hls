package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads a few facts from a range of an MPEG-TS file that MediaExtractor hides:
 * the real start times (it reports times relative to the first one it parsed
 * and clamps earlier ones to zero, which moves the audio against the video)
 * and the last video frame (it drops the frame that ends the stream).
 */
internal object TsProbe {
    private const val PACKET = 188
    private const val SYNC = 0x47
    private const val HEAD_LIMIT = 8L * 1024 * 1024
    private const val MAX_VIDEO_PTS = 64

    /** Presentation times in microseconds, video in file (decode) order. */
    class Head(val videoUs: List<Long>, val audioUs: Long?)

    /** One access unit, Annex B. */
    class Frame(val timeUs: Long, val data: ByteArray, val key: Boolean)

    fun isTs(file: File, start: Long, end: Long): Boolean = RandomAccessFile(file, "r").use { raf ->
        if (end - start < 2 * PACKET) return false
        fun sync(at: Long): Boolean {
            raf.seek(at)
            return raf.read() == SYNC
        }
        sync(start) && sync(start + PACKET)
    }

    fun head(file: File, start: Long, end: Long): Head = RandomAccessFile(file, "r").use { raf ->
        val video = ArrayList<Long>()
        var videoPid = -1
        var audio: Long? = null
        val stop = minOf(end, start + HEAD_LIMIT)
        val buf = ByteArray(PACKET * 1024)
        var pos = start
        while (pos + PACKET <= stop && (video.size < MAX_VIDEO_PTS || audio == null)) {
            raf.seek(pos)
            val want = minOf(buf.size.toLong(), (stop - pos) / PACKET * PACKET).toInt()
            raf.readFully(buf, 0, want)
            for (o in 0 until want step PACKET) {
                if (buf[o].toInt() and 0xff != SYNC) return Head(video, audio)
                val pes = pesHeader(buf, o) ?: continue
                if (pes.isVideo && (videoPid < 0 || videoPid == pes.pid) && video.size < MAX_VIDEO_PTS) {
                    videoPid = pes.pid
                    pes.ptsUs?.let { video += it }
                } else if (pes.isAudio && audio == null) {
                    audio = pes.ptsUs
                }
            }
            pos += want
        }
        Head(video, audio)
    }

    /**
     * The H.264 access unit in the last video PES of the range, or null when
     * the stream is something else or the PES is not exactly one access unit.
     */
    fun lastAvcFrame(file: File, start: Long, end: Long): Frame? = RandomAccessFile(file, "r").use { raf ->
        val packets = (end - start) / PACKET
        val p = ByteArray(PACKET)
        fun load(i: Long) {
            raf.seek(start + i * PACKET)
            raf.readFully(p)
        }
        var i = packets - 1
        // A frame larger than this is not worth hunting for.
        val lowest = maxOf(0L, packets - HEAD_LIMIT / PACKET)
        var first: Pes? = null
        while (i >= lowest) {
            load(i)
            if (p[0].toInt() and 0xff != SYNC) return null
            first = pesHeader(p, 0)?.takeIf { it.isVideo }
            if (first != null) break
            i--
        }
        val pes = first ?: return null
        val pts = pes.ptsUs ?: return null
        val out = java.io.ByteArrayOutputStream()
        out.write(p, pes.payload, PACKET - pes.payload)
        for (n in i + 1 until packets) {
            load(n)
            if (pidOf(p, 0) != pes.pid) continue
            val from = payloadStart(p, 0) ?: continue
            out.write(p, from, PACKET - from)
        }
        val nals = nals(out.toByteArray())
        val type = { n: ByteArray -> n[0].toInt() and 0x1f }
        // An access unit delimiter (type 9) must open it, once: then this is H.264 and one frame.
        if (nals.isEmpty() || type(nals[0]) != 9 || nals.count { type(it) == 9 } != 1) return null
        if (nals.none { type(it) == 1 || type(it) == 5 }) return null
        val data = java.io.ByteArrayOutputStream()
        for (n in nals.drop(1)) {
            data.write(byteArrayOf(0, 0, 0, 1))
            data.write(n)
        }
        Frame(pts, data.toByteArray(), nals.any { type(it) == 5 })
    }

    /** NAL units of an Annex B buffer without start codes and trailing zeros. */
    internal fun nals(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                starts += i
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexedNotNull { k, s ->
            var to = if (k + 1 < starts.size) starts[k + 1] else b.size
            while (to > s + 3 && b[to - 1].toInt() == 0) to--
            if (to > s + 3) b.copyOfRange(s + 3, to) else null
        }
    }

    /** [payload] is the offset of the elementary stream data in the packet. */
    private class Pes(val pid: Int, val streamId: Int, val ptsUs: Long?, val payload: Int) {
        val isVideo get() = streamId in 0xe0..0xef
        val isAudio get() = streamId in 0xc0..0xdf
    }

    private fun pidOf(b: ByteArray, o: Int) = ((b[o + 1].toInt() and 0x1f) shl 8) or (b[o + 2].toInt() and 0xff)

    private fun payloadStart(b: ByteArray, o: Int): Int? {
        val control = (b[o + 3].toInt() shr 4) and 3
        if (control and 1 == 0) return null
        val at = if (control == 3) o + 5 + (b[o + 4].toInt() and 0xff) else o + 4
        return at.takeIf { it < o + PACKET }
    }

    private fun pesHeader(b: ByteArray, o: Int): Pes? {
        if (b[o + 1].toInt() and 0x40 == 0) return null
        val s = payloadStart(b, o) ?: return null
        fun u(i: Int) = b[s + i].toInt() and 0xff
        if (s + 9 > o + PACKET || u(0) != 0 || u(1) != 0 || u(2) != 1) return null
        val id = u(3)
        if (id !in 0xc0..0xef) return null
        val payload = s + 9 + u(8)
        if (payload > o + PACKET) return null
        val pts = if (u(7) and 0x80 == 0 || u(8) < 5) {
            null
        } else {
            val v = ((u(9) shr 1) and 7).toLong().shl(30) or
                (u(10).toLong() shl 22) or ((u(11) shr 1).toLong() shl 15) or
                (u(12).toLong() shl 7) or (u(13) shr 1).toLong()
            v * 100 / 9
        }
        return Pes(pidOf(b, o), id, pts, payload)
    }
}
