package com.arkarizdev.offline_hls.engine

/**
 * Places the periods of a stream (the parts between `EXT-X-DISCONTINUITY`
 * tags) one after the other. Every track of a period moves by the same amount,
 * so audio and video keep their distance; a period starts where the longest
 * track of the one before it ended.
 */
internal class Timeline(private val tracks: Int) {
    private class Track(val frameUs: Double?) {
        var first = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        var count = 0
    }

    private var offset = 0L
    private var base = 0L
    private var started = false
    private var current = arrayOfNulls<Track>(tracks)

    /**
     * Begins a period whose earliest sample has time [startUs].
     * [frameUs]: per track the length of one frame, null to measure it.
     */
    fun begin(startUs: Long, frameUs: List<Double?>) {
        if (started) offset = end()
        started = true
        base = startUs
        current = Array(tracks) { Track(frameUs[it]) }
    }

    /** The time in the output for a sample of [track] stamped [timeUs]. */
    fun map(track: Int, timeUs: Long): Long {
        val t = checkNotNull(current[track])
        // Frames may be out of order (B-frames), but only slightly. A real step
        // back would overwrite what is already there.
        if (t.count > 0 && timeUs < t.max - MAX_REORDER_US) {
            throw MuxException("time runs backwards without a discontinuity")
        }
        t.count++
        if (timeUs < t.first) t.first = timeUs
        if (timeUs > t.max) t.max = timeUs
        return offset + maxOf(0L, timeUs - base)
    }

    private fun end(): Long = current.filterNotNull().filter { it.count > 0 }.maxOfOrNull { t ->
        val frame = t.frameUs ?: if (t.count > 1) (t.max - t.first).toDouble() / (t.count - 1) else DEFAULT_FRAME_US
        offset + maxOf(0L, t.max - base) + Math.round(frame)
    } ?: offset

    companion object {
        const val MAX_REORDER_US = 1_000_000L
        private const val DEFAULT_FRAME_US = 33_333.0
    }
}

/**
 * Turns the times MediaExtractor reports for one MPEG-TS period back into the
 * times in the stream, see [TsProbe].
 */
internal class TsClock(private val head: TsProbe.Head, reportedVideoUs: List<Long>) {
    /** Stream time that the extractor reports as zero. */
    val zeroUs: Long

    /** The shift was measured on real frames, so times can be compared with the stream's. */
    val exact: Boolean

    init {
        // The first frames can be clamped to zero; one with a later time shows the shift.
        val shifts = reportedVideoUs.zip(head.videoUs).filter { it.first > 0 }.map { (r, v) -> v - r }
        val consistent = shifts.isNotEmpty() && shifts.all { Math.abs(it - shifts[0]) <= TOLERANCE_US }
        exact = consistent
        zeroUs = when {
            consistent -> shifts[0]
            head.videoUs.isNotEmpty() -> head.videoUs[0]
            else -> head.audioUs ?: 0L
        }
    }

    /** [index]: position of the frame in the period. */
    fun video(index: Int, reportedUs: Long): Long =
        if (reportedUs == 0L && index < head.videoUs.size && head.videoUs[index] < zeroUs) head.videoUs[index] else zeroUs + reportedUs

    /** [expectedUs]: where the frame belongs after the one before it, null for the first. */
    fun audio(reportedUs: Long, expectedUs: Long?): Long {
        val first = head.audioUs
        if (reportedUs != 0L || first == null || first >= zeroUs || zeroUs - first > MAX_CLAMP_US) return zeroUs + reportedUs
        return expectedUs ?: first
    }

    companion object {
        const val TOLERANCE_US = 1_000L
        private const val MAX_CLAMP_US = 10_000_000L
    }
}
