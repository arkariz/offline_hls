package com.arkarizdev.offline_hls.engine

import android.media.MediaDataSource
import java.io.File
import java.io.RandomAccessFile

/** One period of a fragmented MP4: the init segment followed by the fragments of the period. */
internal class PeriodDataSource(file: File, private val initEnd: Long, private val start: Long, private val end: Long) : MediaDataSource() {
    private val raf = RandomAccessFile(file, "r")

    override fun getSize(): Long = initEnd + (end - start)

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (position >= getSize()) return -1
        val inInit = position < initEnd
        val left = if (inInit) initEnd - position else getSize() - position
        raf.seek(if (inInit) position else start + position - initEnd)
        return raf.read(buffer, offset, minOf(size.toLong(), left).toInt())
    }

    override fun close() = raf.close()

    companion object {
        /** End of the `moov` box, which closes the init segment; null when there is none. */
        fun initEnd(file: File): Long? = RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            while (pos + 8 <= raf.length()) {
                raf.seek(pos)
                var size = raf.readInt().toLong() and 0xffffffffL
                val type = raf.readInt()
                if (size == 1L) size = raf.readLong()
                if (size < 8) return null
                pos += size
                if (type == 0x6d6f6f76) return pos
            }
            null
        }
    }
}
