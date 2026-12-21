package com.arkarizdev.offline_hls.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** A downloaded stream; [periods] holds the byte offset where each period starts, the first being 0. */
internal class RemuxInput(val file: File, val periods: List<Long> = listOf(0L))

/** What goes into the output: the tracks of [main], or its video with the audio of [audio]. */
internal class RemuxPlan(val main: RemuxInput, val audio: RemuxInput? = null, val audioOnly: Boolean = false)

/** Where the MP4 is written. */
internal sealed interface MuxTarget {
    class Path(val path: String) : MuxTarget
    class Descriptor(val fd: FileDescriptor) : MuxTarget
}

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

    private class Wanted(val input: RemuxInput, val prefix: String, val optional: Boolean = false)

    /**
     * Remuxes downloaded HLS streams (TS or fMP4) into an MP4 or M4A. Nothing
     * is re-encoded. Each period is read on its own, because its timestamps
     * start anew, and is placed on the output by [Timeline].
     */
    fun remux(plan: RemuxPlan, out: MuxTarget, job: Job) {
        val wanted = when {
            plan.audioOnly -> listOf(Wanted(plan.main, "audio/"))
            plan.audio != null -> listOf(Wanted(plan.main, "video/"), Wanted(plan.audio, "audio/"))
            else -> listOf(Wanted(plan.main, "video/"), Wanted(plan.main, "audio/", optional = true))
        }
        val inputs = wanted.map { it.input }.distinct()
        val periods = plan.main.periods.size
        if (inputs.any { it.periods.size != periods }) {
            throw DownloadException("unsupported_protocol", "audio and video have different discontinuities")
        }
        var muxer: MediaMuxer? = null
        var started = false
        var open: Period? = null
        try {
            inputs.forEach { i -> TsContinuity.repair(i.file) { job.ensureActive() } }
            muxer = when (out) {
                is MuxTarget.Path -> MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                is MuxTarget.Descriptor -> MediaMuxer(out.fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            // The muxer takes all formats before the first sample, so look at every period first.
            val formats = arrayOfNulls<MediaFormat>(wanted.size)
            for (p in 0 until periods) {
                job.ensureActive()
                val period = Period(wanted, p).also { open = it }
                for ((i, t) in period.tracks.withIndex()) {
                    if (t == null) {
                        if (wanted[i].optional) continue
                        if (periods == 1) throw MuxException("no ${wanted[i].prefix} track")
                        throw DownloadException("unsupported_protocol", "a period has no ${wanted[i].prefix} track")
                    }
                    val known = formats[i]
                    if (known == null) formats[i] = t.format else requireSame(known, t)
                }
                if (periods > 1) {
                    period.release()
                    open = null
                }
            }
            val muxTracks = formats.map { f -> f?.let { muxer.addTrack(it) } }
            if (!plan.audioOnly) {
                val rotation = rotationOf(plan.main.file)
                if (rotation != 0) {
                    try {
                        muxer.setOrientationHint(rotation)
                    } catch (_: Exception) {
                    }
                }
            }
            muxer.start()
            started = true
            val timeline = Timeline(wanted.size)
            for (p in 0 until periods) {
                val period = open ?: Period(wanted, p).also { open = it }
                copy(period, timeline, muxer, muxTracks, job)
                period.release()
                open = null
            }
            started = false
            muxer.stop()
        } catch (e: MuxException) {
            throw e
        } catch (e: DownloadException) {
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
            open?.release()
        }
    }

    /** One track holds one format: a period that changes it cannot be appended without re-encoding. */
    private fun requireSame(a: MediaFormat, t: Track) {
        val b = t.format
        fun int(f: MediaFormat, k: String) = if (f.containsKey(k)) f.getInteger(k) else -1
        val keys = listOf(MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT)
        val same = a.getString(MediaFormat.KEY_MIME) == b.getString(MediaFormat.KEY_MIME) && keys.all { int(a, it) == int(b, it) }
        // Codec parameters that differ are fine only when the samples carry their own (H.264 in TS).
        val sameCsd = listOf("csd-0", "csd-1").all { a.getByteBuffer(it) == b.getByteBuffer(it) }
        if (!same || !(sameCsd || t.carriesParameterSets())) {
            throw DownloadException("unsupported_protocol", "the format changes at a discontinuity")
        }
    }

    /** One selected track of one period; times are those of the source stream. */
    private class Track(val ex: MediaExtractor, val format: MediaFormat, val video: Boolean, private val clock: TsClock?, private var tail: TsProbe.Frame?, startUs: Long?) {
        private val maxIn = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        private val aac = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
        val frameUs: Double? =
            if (aac && format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) AudioTiming.aacFrameUs(format.getInteger(MediaFormat.KEY_SAMPLE_RATE)) else null
        private val timing = if (video) null else AudioTiming(frameUs ?: 1.0)
        private var buf = ByteBuffer.allocate(maxOf(DEFAULT_BUF, maxIn))
        private var index = 0
        private var lastReported = Long.MIN_VALUE
        private var lastTime: Long? = null

        /** Added to every time: the extractor's zero is not the stream's ([Fmp4Probe]), or not the video's. */
        private var skewUs = if (startUs != null && ex.sampleTime >= 0) startUs - ex.sampleTime else 0L

        /** Time of the next sample; null at the end. */
        var next: Long? = read()
            private set

        private fun read(): Long? {
            val t = ex.sampleTime
            if (t < 0) {
                // The extractor drops the frame that ends a TS stream.
                val f = tail ?: return null
                val last = lastTime
                if (last == null || Math.abs(last - f.timeUs) <= TsClock.TOLERANCE_US || Math.abs(last - f.timeUs) > Timeline.MAX_REORDER_US) {
                    tail = null
                    return null
                }
                return f.timeUs + skewUs
            }
            if (!video && lastReported != Long.MIN_VALUE && t < lastReported - Timeline.MAX_REORDER_US) {
                throw MuxException("time runs backwards without a discontinuity")
            }
            lastReported = t
            return skewUs + when {
                clock == null -> t
                video -> clock.video(index, t)
                else -> clock.audio(t, timing?.expectedUs?.minus(skewUs))
            }
        }

        fun shift(by: Long) {
            skewUs += by
            next = next?.plus(by)
        }

        private fun load(): Int {
            while (true) {
                try {
                    return ex.readSampleData(buf, 0)
                } catch (e: IllegalArgumentException) {
                    // The sample is larger than the buffer: grow it and read again.
                    buf = ByteBuffer.allocate(buf.capacity() * 2)
                }
            }
        }

        fun carriesParameterSets(): Boolean {
            if (format.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_VIDEO_AVC) return false
            val size = load()
            if (size <= 0) return false
            val b = ByteArray(size).also { buf.duplicate().get(it, 0, size) }
            return TsProbe.nals(b).any { it[0].toInt() and 0x1f == 7 }
        }

        /** Hands the next sample (or each frame glued into it) to [write], then moves on. */
        fun take(write: (ByteBuffer, Int, Int, Long, Int) -> Unit) {
            val time = checkNotNull(next)
            if (ex.sampleTime < 0) {
                val f = checkNotNull(tail)
                tail = null
                write(ByteBuffer.wrap(f.data), 0, f.data.size, time, if (f.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                next = null
                return
            }
            val size = load()
            if (size < 0) {
                next = null
                return
            }
            val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            val frames = if (aac) Adts.split(buf, size) else null
            if (frames == null) {
                write(buf, 0, size, timing?.next(time) ?: time, flags)
            } else {
                for (f in frames) write(buf, f.offset, f.size, timing?.next(time + f.timeUs) ?: (time + f.timeUs), flags)
            }
            lastTime = time - skewUs
            index++
            ex.advance()
            next = read()
        }
    }

    /** The wanted tracks of period [p], positioned at their first samples. */
    private class Period(wanted: List<Wanted>, p: Int) {
        private val extractors = ArrayList<MediaExtractor>()
        private val sources = ArrayList<PeriodDataSource>()
        val tracks: List<Track?>

        init {
            try {
                val clocks = HashMap<RemuxInput, TsClock?>()
                val fragments = HashMap<RemuxInput, Fmp4Probe.Head?>()
                tracks = wanted.map { w ->
                    val start = w.input.periods[p]
                    val end = w.input.periods.getOrNull(p + 1) ?: w.input.file.length()
                    val ts = TsProbe.isTs(w.input.file, start, end)
                    val clock = if (!ts) null else clocks.getOrPut(w.input) {
                        TsClock(TsProbe.head(w.input.file, start, end), reportedVideo(w.input.file, start, end))
                    }
                    val ex = extractor(w.input, start, end, ts)
                    val i = trackOf(ex, w.prefix) ?: return@map null
                    val format = ex.getTrackFormat(i)
                    splitCombinedAvcCsd(format)
                    ex.selectTrack(i)
                    val video = w.prefix == "video/"
                    val avc = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                    val tail = if (clock?.exact == true && avc) TsProbe.lastAvcFrame(w.input.file, start, end) else null
                    val head = if (ts) null else fragments.getOrPut(w.input) { Fmp4Probe.head(w.input.file, start, end) }
                    Track(ex, format, video, clock, tail, if (video) head?.videoUs else head?.audioUs)
                }
                // Playlists whose clocks have nothing in common: start them together.
                val (a, b) = tracks.first() to tracks.getOrNull(1)
                val (ta, tb) = a?.next to b?.next
                if (ta != null && tb != null && wanted[0].input !== wanted[1].input && Math.abs(ta - tb) > MAX_START_GAP_US) b?.shift(ta - tb)
            } catch (t: Throwable) {
                release()
                throw t
            }
        }

        private fun trackOf(ex: MediaExtractor, prefix: String): Int? = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
        }

        private fun extractor(input: RemuxInput, start: Long, end: Long, ts: Boolean): MediaExtractor {
            val ex = MediaExtractor().also { extractors += it }
            val initEnd = if (ts || input.periods.size == 1) null else PeriodDataSource.initEnd(input.file)
            if (initEnd == null) {
                FileInputStream(input.file).use { ex.setDataSource(it.fd, start, end - start) }
            } else {
                // Later periods need the init segment, which lies at the start of the file.
                ex.setDataSource(PeriodDataSource(input.file, initEnd, maxOf(start, initEnd), end).also { sources += it })
            }
            return ex
        }

        /** Times of the first video frames as the extractor gives them. */
        private fun reportedVideo(file: File, start: Long, end: Long): List<Long> {
            val ex = MediaExtractor()
            try {
                FileInputStream(file).use { ex.setDataSource(it.fd, start, end - start) }
                ex.selectTrack(trackOf(ex, "video/") ?: return emptyList())
                val out = ArrayList<Long>()
                while (out.size < 32 && ex.sampleTime >= 0) {
                    out += ex.sampleTime
                    ex.advance()
                }
                return out
            } finally {
                ex.release()
            }
        }

        fun release() {
            extractors.forEach { it.release() }
            sources.forEach { it.close() }
        }
    }

    private const val MAX_START_GAP_US = 5_000_000L

    private fun copy(period: Period, timeline: Timeline, muxer: MediaMuxer, muxTracks: List<Int?>, job: Job) {
        val start = period.tracks.mapNotNull { it?.next }.minOrNull() ?: throw MuxException("a period has no samples")
        timeline.begin(start, period.tracks.map { it?.frameUs })
        val info = MediaCodec.BufferInfo()
        var n = 0
        while (true) {
            if (++n % 64 == 0) job.ensureActive()
            val i = period.tracks.indices.filter { period.tracks[it]?.next != null }.minByOrNull { period.tracks[it]!!.next!! } ?: break
            val muxTrack = checkNotNull(muxTracks[i])
            period.tracks[i]!!.take { buf, offset, size, time, flags ->
                info.set(offset, size, timeline.map(i, time), flags)
                muxer.writeSampleData(muxTrack, buf, info)
            }
        }
    }
}
