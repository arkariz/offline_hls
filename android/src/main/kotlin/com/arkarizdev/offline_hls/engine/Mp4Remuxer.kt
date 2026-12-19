package com.arkarizdev.offline_hls.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** Moves tracks into a new container without re-encoding. */
internal object Mp4Remuxer {
    private const val DEFAULT_BUF = 4 * 1024 * 1024

    private fun rotationOf(video: File): Int = try {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.path)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } finally {
            r.release()
        }
    } catch (e: Exception) {
        0
    }

    /**
     * Remuxes a downloaded HLS stream (TS or fMP4) into an MP4 at [out]: the
     * video track plus the audio track when there is one. Nothing is re-encoded.
     */
    fun remux(src: File, out: String, job: Job) {
        val inputs = listOf(Input(src, "video/"), Input(src, "audio/", optional = true))
        copyTracks(inputs, out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, rotationOf(src), job)
    }

    /** See [AvcCsd]: give MediaMuxer SPS in csd-0 and PPS in csd-1. */
    private fun splitCombinedAvcCsd(tf: MediaFormat) {
        if (tf.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_VIDEO_AVC) return
        if (tf.containsKey("csd-1") || !tf.containsKey("csd-0")) return
        val csd0 = tf.getByteBuffer("csd-0") ?: return
        val bytes = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
        val (sps, pps) = AvcCsd.split(bytes) ?: return
        tf.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        tf.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
    }

    /** [optional]: a missing track is skipped, not an error. */
    private class Input(val file: File, val prefix: String, val optional: Boolean = false)

    /** [timing]: null for video, whose timestamps (B-frames) are legitimately non-monotonic. */
    private class Src(val ex: MediaExtractor, val muxTrack: Int, var buf: ByteBuffer, val timing: AudioTiming?, val aac: Boolean)

    private fun write(muxer: MediaMuxer, s: Src, info: MediaCodec.BufferInfo, offset: Int, size: Int, time: Long, flags: Int) {
        val ts = s.timing?.next(time) ?: time
        info.set(offset, size, ts, flags)
        muxer.writeSampleData(s.muxTrack, s.buf, info)
    }

    private fun copyTracks(inputs: List<Input>, out: String, format: Int, rotation: Int, job: Job) {
        val extractors = ArrayList<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            inputs.map { it.file }.distinct().forEach { TsContinuity.repair(it) { job.ensureActive() } }
            muxer = MediaMuxer(out, format)
            val srcs = ArrayList<Src>()
            for (inp in inputs) {
                val (file, prefix) = inp.file to inp.prefix
                val ex = MediaExtractor()
                extractors += ex
                ex.setDataSource(file.path)
                val idx = (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
                } ?: if (inp.optional) continue else throw MuxException("no $prefix track")
                val tf = ex.getTrackFormat(idx)
                splitCombinedAvcCsd(tf)
                val maxIn = if (tf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) tf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
                ex.selectTrack(idx)
                val aac = tf.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                val timing = if (prefix != "audio/") null else AudioTiming(
                    if (aac && tf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) AudioTiming.aacFrameUs(tf.getInteger(MediaFormat.KEY_SAMPLE_RATE)) else 1.0,
                )
                srcs += Src(ex, muxer.addTrack(tf), ByteBuffer.allocate(maxOf(DEFAULT_BUF, maxIn)), timing, aac)
            }
            if (rotation != 0) {
                try {
                    muxer.setOrientationHint(rotation)
                } catch (_: Exception) {
                }
            }
            muxer.start()
            started = true

            // A shared zero point keeps the start offset between audio and video.
            val base = srcs.map { it.ex.sampleTime }.filter { it >= 0 }.minOrNull() ?: 0L
            val info = MediaCodec.BufferInfo()
            var n = 0
            while (true) {
                if (++n % 64 == 0) job.ensureActive()
                var pick: Src? = null
                var pickTime = Long.MAX_VALUE
                for (s in srcs) {
                    val t = s.ex.sampleTime
                    if (t >= 0 && t < pickTime) {
                        pick = s
                        pickTime = t
                    }
                }
                val s = pick ?: break
                var size: Int
                while (true) {
                    try {
                        size = s.ex.readSampleData(s.buf, 0)
                        break
                    } catch (e: IllegalArgumentException) {
                        // The sample is larger than the buffer: grow it and read again.
                        s.buf = ByteBuffer.allocate(s.buf.capacity() * 2)
                    }
                }
                if (size < 0) break
                val start = maxOf(0L, pickTime - base)
                val flags = if (s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                val frames = if (s.aac) Adts.split(s.buf, size) else null
                if (frames == null) {
                    write(muxer, s, info, 0, size, start, flags)
                } else {
                    for (f in frames) write(muxer, s, info, f.offset, f.size, start + f.timeUs, flags)
                }
                s.ex.advance()
            }
            started = false
            muxer.stop()
        } catch (e: MuxException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw MuxException("mux failed", e)
        } finally {
            try {
                if (started) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            extractors.forEach { it.release() }
        }
    }
}
