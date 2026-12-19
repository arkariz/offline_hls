package com.arkarizdev.offline_hls.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTimingTest {
    private val frame = AudioTiming.aacFrameUs(22050) // 46439.9 us

    @Test fun keepsCorrectTimestamps() {
        val t = AudioTiming(frame)
        val src = (0 until 10).map { Math.round(it * frame) }
        assertEquals(src, src.map { t.next(it) })
    }

    @Test fun spreadsFramesThatShareATimestampAndRemovesTheLaterOffset() {
        // As seen on API 29: frames 3..5 share frame 3's time, and every later
        // frame arrives two frames early.
        val truth = (0 until 40).map { Math.round(it * frame) }
        val ext = truth.indices.map { i ->
            when {
                i < 3 -> truth[i]
                i <= 5 -> truth[3]
                else -> truth[i - 2]
            }
        }
        val t = AudioTiming(frame)
        ext.map { t.next(it) }.zip(truth).forEach { (got, want) -> assertEquals(want.toDouble(), got.toDouble(), 1.0) }
    }

    @Test fun keepsARealGap() {
        val t = AudioTiming(frame)
        t.next(0)
        t.next(Math.round(frame))
        assertEquals(5_000_000L, t.next(5_000_000L))
        assertEquals(Math.round(5_000_000 + frame), t.next(4_000_000L))
    }

    @Test fun noDriftOverAHalfHourOfFrames() {
        val t = AudioTiming(frame)
        var out = 0L
        for (i in 0 until 38760) out = t.next(0)
        assertEquals(Math.round(38759 * frame), out)
    }

    @Test fun nonAacStillOnlyStrictlyIncreases() {
        val t = AudioTiming(1.0)
        assertEquals(listOf(100L, 101L, 102L, 500L), listOf(100L, 100L, 50L, 500L).map { t.next(it) })
    }
}
