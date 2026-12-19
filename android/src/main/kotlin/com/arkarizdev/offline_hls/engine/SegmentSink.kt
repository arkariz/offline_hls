package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Where [HlsDownloader] delivers the stream: the init segment (if any) first,
 * then every media segment in playlist order, already decrypted if the source
 * was AES-128. This is the seam between the download engine and what is done
 * with the result: the MP4 export concatenates ([ConcatFileSink]); another
 * consumer can keep the segments separate.
 *
 * Contract:
 * - [commit] is called in order, one segment at a time, and must be durable
 *   when it returns. [length] then includes it.
 * - A crash may leave a torn commit behind. The downloader calls [rollbackTo]
 *   with the last length it recorded before it continues, so a sink must be
 *   able to drop anything beyond that.
 * - [length] is the number of decrypted bytes committed. It is what the
 *   downloader reports as progress and records for resuming.
 */
interface SegmentSink {
    /** Whether the sink can take an init segment (`#EXT-X-MAP`, fMP4). If not, such a stream fails with `unsupported_protocol`. */
    val acceptsInitSegment: Boolean get() = true

    /**
     * Called with the parsed media playlist before anything is committed, on
     * every run (not when a finished download is simply confirmed again).
     */
    fun onPlaylist(media: HlsParsed.Media) {}

    /** Number of bytes committed so far. */
    fun length(): Long

    /** Drops everything beyond [bytes]; `rollbackTo(0)` starts from scratch. */
    fun rollbackTo(bytes: Long)

    /**
     * Commits one segment held in [segment] ([size] bytes). [index] is the
     * position in the playlist, or [INIT_INDEX] for the init segment. The file
     * is deleted by the caller afterwards.
     */
    fun commit(index: Int, segment: File, size: Long, cancelled: () -> Unit)

    companion object {
        const val INIT_INDEX = -1
    }
}

/** Appends every segment to one file: the input of the MP4 remux. */
class ConcatFileSink(val file: File) : SegmentSink {
    override fun length(): Long = if (file.isFile) file.length() else 0L

    override fun rollbackTo(bytes: Long) {
        if (!file.isFile && bytes == 0L) return
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
    }

    override fun commit(index: Int, segment: File, size: Long, cancelled: () -> Unit) {
        val before = length()
        try {
            FileOutputStream(file, true).use { out ->
                FileInputStream(segment).use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        cancelled()
                        val r = ins.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                    }
                }
            }
        } catch (e: IOException) {
            try {
                rollbackTo(before)
            } catch (_: IOException) {
            }
            if (isNoSpace(e)) throw DownloadException("no_space")
            throw e
        }
    }
}
