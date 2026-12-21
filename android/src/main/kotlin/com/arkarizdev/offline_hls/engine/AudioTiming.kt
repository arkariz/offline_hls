package com.arkarizdev.offline_hls.engine

/**
 * Audio timestamps for the MP4. They must strictly increase, and AAC frames
 * are one frame duration (1024 samples) apart.
 *
 * Some extractors give several AAC frames from one PES the same timestamp and
 * then continue that many frames early: on an Android 10 (API 29) emulator the
 * whole audio track of Apple's bipbop stream came out 87 ms ahead of the video.
 * A frame stamped more than half a frame earlier than the previous frame plus
 * [frameUs] is moved to that point, which restores the source timeline; other
 * timestamps, including a real gap in the source, are kept as they are.
 */
internal class AudioTiming(private val frameUs: Double) {
    private var last = Double.NaN

    /** Where the next frame belongs if nothing is missing; null before the first. */
    val expectedUs: Long? get() = if (last.isNaN()) null else Math.round(last + frameUs)

    /** Timestamp to write for a frame the extractor stamped [timeUs]. */
    fun next(timeUs: Long): Long {
        // Trust the extractor unless the frame is more than half a frame early.
        val t = if (last.isNaN() || timeUs >= last + frameUs / 2) timeUs.toDouble() else last + frameUs
        last = t
        return Math.round(t)
    }

    companion object {
        /** One AAC frame (1024 samples) at [sampleRate] Hz, in microseconds. */
        fun aacFrameUs(sampleRate: Int): Double = 1024 * 1_000_000.0 / sampleRate
    }
}
