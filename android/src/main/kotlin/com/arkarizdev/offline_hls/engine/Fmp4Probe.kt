package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * Presentation time of the first sample of each track in a range of a
 * fragmented MP4. Older versions of MediaExtractor ignore the start time of a
 * fragment (`tfdt`) and count every track from zero (seen on Android 10),
 * which moves the audio against the video.
 */
internal object Fmp4Probe {
    /** [videoUs] and [audioUs] are null when there is no such track or its fragment gives no time. */
    class Head(val videoUs: Long?, val audioUs: Long?)

    private class TrackInfo(var id: Int = 0, var handler: Int = 0, var timescale: Long = 0, var emptyUnits: Long = 0, var mediaStart: Long = 0)

    private const val MAX_BOX = 16L * 1024 * 1024
    private val CONTAINERS = setOf("trak", "mdia", "edts").map { type(it) }.toSet()

    private fun type(s: String): Int = s.fold(0) { a, c -> (a shl 8) or c.code }

    /** Bytes of a box, read big-endian. */
    private class Box(val b: ByteArray, val from: Int, val to: Int) {
        fun u32(o: Int): Long = (0..3).fold(0L) { a, i -> (a shl 8) or (b[from + o + i].toLong() and 0xff) }
        fun i32(o: Int): Int = u32(o).toInt()
        fun u64(o: Int): Long = (u32(o) shl 32) or u32(o + 4)
        val version get() = b[from].toInt()
        val flags get() = i32(0) and 0xffffff

        fun children(): List<Pair<Int, Box>> {
            val out = ArrayList<Pair<Int, Box>>()
            var p = from
            while (p + 8 <= to) {
                val head = Box(b, p, to)
                val size = head.u32(0)
                if (size < 8 || p + size > to) break
                out += head.i32(4) to Box(b, p + 8, p + size.toInt())
                p += size.toInt()
            }
            return out
        }
    }

    /** The first box of [type] at the top level between [from] and [to]. */
    private fun find(raf: RandomAccessFile, type: Int, from: Long, to: Long): Box? {
        var pos = from
        while (pos + 8 <= to) {
            raf.seek(pos)
            var size = raf.readInt().toLong() and 0xffffffffL
            val t = raf.readInt()
            var header = 8
            if (size == 1L) {
                size = raf.readLong()
                header = 16
            }
            if (size < header || pos + size > to) return null
            if (t == type) {
                if (size > MAX_BOX) return null
                val b = ByteArray((size - header).toInt())
                raf.readFully(b)
                return Box(b, 0, b.size)
            }
            pos += size
        }
        return null
    }

    fun head(file: File, start: Long, end: Long): Head? = try {
        RandomAccessFile(file, "r").use { raf ->
            val moov = find(raf, type("moov"), 0, raf.length()) ?: return null
            val moof = find(raf, type("moof"), start, end) ?: return null
            val movieScale = moov.children().firstOrNull { it.first == type("mvhd") }?.second
                ?.let { it.u32(if (it.version == 1) 20 else 12) } ?: 0L
            val tracks = moov.children().filter { it.first == type("trak") }.map { (_, trak) -> TrackInfo().also { describe(trak, it) } }
            fun first(handler: String): Long? {
                val t = tracks.firstOrNull { it.handler == type(handler) && it.timescale > 0 } ?: return null
                for ((bt, traf) in moof.children()) {
                    if (bt != type("traf")) continue
                    val parts = traf.children()
                    val tfhd = parts.firstOrNull { it.first == type("tfhd") }?.second ?: continue
                    if (tfhd.i32(4) != t.id) continue
                    val tfdt = parts.firstOrNull { it.first == type("tfdt") }?.second ?: return null
                    val trun = parts.firstOrNull { it.first == type("trun") }?.second ?: return null
                    val decode = if (tfdt.version == 1) tfdt.u64(4) else tfdt.u32(4)
                    val media = decode + firstOffset(trun) - t.mediaStart
                    val empty = if (movieScale > 0) t.emptyUnits * 1_000_000 / movieScale else 0L
                    return Math.floorDiv(media * 1_000_000, t.timescale) + empty
                }
                return null
            }
            Head(first("vide"), first("soun"))
        }
    } catch (e: RuntimeException) {
        // A damaged box; the times of the extractor have to do.
        null
    }

    private fun describe(box: Box, t: TrackInfo) {
        for ((bt, c) in box.children()) {
            when (bt) {
                in CONTAINERS -> describe(c, t)
                type("tkhd") -> t.id = c.i32(if (c.version == 1) 20 else 12)
                type("mdhd") -> t.timescale = c.u32(if (c.version == 1) 20 else 12)
                type("hdlr") -> t.handler = c.i32(8)
                type("elst") -> {
                    val wide = c.version == 1
                    var o = 8
                    for (i in 0 until c.i32(4)) {
                        val duration = if (wide) c.u64(o) else c.u32(o)
                        val media = if (wide) c.u64(o + 8) else c.i32(o + 4).toLong()
                        if (media >= 0) {
                            t.mediaStart = media
                            break
                        }
                        t.emptyUnits += duration
                        o += if (wide) 20 else 12
                    }
                }
            }
        }
    }

    /** Composition offset of the first sample, 0 when the run has none. */
    private fun firstOffset(trun: Box): Int {
        val f = trun.flags
        if (f and 0x800 == 0) return 0
        var o = 8
        if (f and 0x1 != 0) o += 4
        if (f and 0x4 != 0) o += 4
        for (bit in intArrayOf(0x100, 0x200, 0x400)) if (f and bit != 0) o += 4
        return trun.i32(o)
    }
}
