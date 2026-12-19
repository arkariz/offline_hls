package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * The MPEG-TS continuity counter restarts in every HLS segment. MediaExtractor
 * reads that as lost packets and drops the last frame of each segment. Here the
 * counters are made continuous, in place in the file. Safe to repeat: a file
 * that is already continuous is left unchanged.
 */
internal object TsContinuity {
    private const val PACKET = 188
    private const val SYNC = 0x47

    fun repair(file: File, checkActive: () -> Unit = {}) {
        if (file.length() < 2 * PACKET) return
        RandomAccessFile(file, "rw").use { raf ->
            val buf = ByteArray(PACKET * 4096)
            val source = IntArray(0x2000) { -1 } // last original counter per PID
            val written = IntArray(0x2000) { -1 } // last rewritten counter per PID
            var pos = 0L
            while (true) {
                checkActive()
                raf.seek(pos)
                var n = 0
                while (n < buf.size) {
                    val r = raf.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                val packets = n / PACKET
                if (packets == 0) return
                var changed = false
                for (p in 0 until packets) {
                    val o = p * PACKET
                    // Not TS (e.g. fMP4) or sync lost: leave the rest untouched.
                    if (buf[o].toInt() and 0xff != SYNC) {
                        if (changed) save(raf, pos, buf, p * PACKET)
                        return
                    }
                    val pid = ((buf[o + 1].toInt() and 0x1f) shl 8) or (buf[o + 2].toInt() and 0xff)
                    val b3 = buf[o + 3].toInt() and 0xff
                    // The counter only advances for packets with a payload; null packets (0x1fff) are ignored.
                    if (b3 and 0x10 == 0 || pid == 0x1fff) continue
                    val cc = b3 and 0x0f
                    val next = when {
                        written[pid] < 0 -> cc
                        cc == source[pid] && isCopy(buf, o, pid) -> written[pid]
                        else -> (written[pid] + 1) and 0x0f
                    }
                    source[pid] = cc
                    written[pid] = next
                    if (next != cc) {
                        buf[o + 3] = ((b3 and 0xf0) or next).toByte()
                        changed = true
                    }
                }
                if (changed) save(raf, pos, buf, packets * PACKET)
                pos += packets.toLong() * PACKET
            }
        }
    }

    /** A legitimate duplicate repeats the previous packet of the same PID exactly. */
    private fun isCopy(buf: ByteArray, o: Int, pid: Int): Boolean {
        var q = o - PACKET
        while (q >= 0) {
            val other = ((buf[q + 1].toInt() and 0x1f) shl 8) or (buf[q + 2].toInt() and 0xff)
            if (other == pid) return (4 until PACKET).all { buf[q + it] == buf[o + it] }
            q -= PACKET
        }
        return false
    }

    private fun save(raf: RandomAccessFile, pos: Long, buf: ByteArray, size: Int) {
        raf.seek(pos)
        raf.write(buf, 0, size)
    }
}
