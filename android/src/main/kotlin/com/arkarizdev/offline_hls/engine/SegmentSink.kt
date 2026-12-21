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

    /** Whether the output needs [HlsDownloader.periods]; if so, a download that did not record them is not continued blindly. */
    val needsPeriods: Boolean get() = false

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

/**
 * Appends every segment to one file: the input of the MP4 remux.
 * [refusePackedAudio]: fail on plain `.aac` segments, which the remux cannot
 * read, with the first segment instead of after the whole download.
 */
class ConcatFileSink(val file: File, private val refusePackedAudio: Boolean = false) : SegmentSink {
    override val needsPeriods: Boolean get() = true

    override fun length(): Long = if (file.isFile) file.length() else 0L

    override fun rollbackTo(bytes: Long) {
        if (!file.isFile && bytes == 0L) return
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
    }

    override fun commit(index: Int, segment: File, size: Long, cancelled: () -> Unit) {
        if (refusePackedAudio && index == 0 && length() == 0L && isPackedAudio(segment)) {
            throw DownloadException("unsupported_protocol", "packed audio segments")
        }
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

    /** An ID3 tag (where HLS puts the timestamp of packed audio) or an ADTS header. */
    private fun isPackedAudio(f: File): Boolean = FileInputStream(f).use { ins ->
        val b = ByteArray(3)
        if (ins.read(b) < 3) return false
        val id3 = b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()
        id3 || (b[0].toInt() and 0xff == 0xff && b[1].toInt() and 0xf6 == 0xf0)
    }
}
