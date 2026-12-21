package com.arkarizdev.offline_hls.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** `EXT-X-DISCONTINUITY`: where periods start, and how they are placed on the output. */
class PeriodsTest {
    private val dir = kotlin.io.path.createTempDirectory("periods").toFile()
    private val sizes = listOf(100, 200, 300, 400, 500)
    private val hits = HashMap<String, Int>()
    private var playlist = playlist(setOf(2, 4))
    private var body: (Int) -> ByteArray = { i -> ByteArray(sizes[i]) { i.toByte() } }
    private var failAt = -1
    private val server = MiniServer { ex ->
        val path = ex.path
        synchronized(hits) { hits.merge(path, 1, Int::plus) }
        val i = Regex("""s(\d)\.ts""").find(path)?.groupValues?.get(1)?.toInt()
        val out = if (i == null) playlist.toByteArray() else body(i)
        if (i == failAt && i != -1) {
            ex.sendResponseHeaders(403, -1)
        } else {
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.write(out)
        }
    }
    private val url = "http://127.0.0.1:${server.port}/p.m3u8"
    private val state = File(dir, "hls-state.json")

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    private fun playlist(breaks: Set<Int>) = buildString {
        append("#EXTM3U\n#EXT-X-TARGETDURATION:2\n")
        for (i in sizes.indices) {
            if (i in breaks) append("#EXT-X-DISCONTINUITY\n")
            append("#EXTINF:2.0,\ns$i.ts\n")
        }
        append("#EXT-X-ENDLIST\n")
    }

    private fun download(refusePackedAudio: Boolean = false) = runBlocking {
        HlsDownloader(allowLocalHttp = true, backoffMs = longArrayOf(), sleep = { }, lookAhead = 1)
            .download(url, emptyMap(), dir, ConcatFileSink(File(dir, "stream.bin"), refusePackedAudio))
    }

    @Test
    fun parsesTheTag() {
        val m = HlsPlaylist.parse(playlist(setOf(0, 2, 4)), url) as HlsParsed.Media
        assertEquals(listOf(true, false, true, false, true), m.segments.map { it.discontinuity })
    }

    @Test
    fun recordsWherePeriodsStart() {
        download()
        assertEquals(listOf(0L, 300L, 1000L), HlsDownloader.periods(dir))
        // Once more, already complete: the same answer without the network.
        val before = hits.toMap()
        download()
        assertEquals(before, hits)
        assertEquals(listOf(0L, 300L, 1000L), HlsDownloader.periods(dir))
    }

    @Test
    fun aTagBeforeTheFirstSegmentIsNoBreak() {
        playlist = playlist(setOf(0))
        download()
        assertEquals(listOf(0L), HlsDownloader.periods(dir))
    }

    @Test
    fun periodsSurviveAnInterruption() {
        failAt = 3
        try {
            download()
            fail()
        } catch (e: DownloadException) {
        }
        failAt = -1
        download()
        assertEquals(listOf(0L, 300L, 1000L), HlsDownloader.periods(dir))
        assertEquals(1, hits["/s2.ts"])
    }

    private fun forgetPeriods() = state.writeText(JSONObject(state.readText()).also { it.remove("periods") }.toString())

    /** A state written by 0.2.0 has no periods. */
    @Test
    fun oldStateContinuesWhenNoBreakWasPassed() {
        failAt = 2
        try {
            download()
        } catch (e: DownloadException) {
        }
        forgetPeriods()
        failAt = -1
        download()
        assertEquals(1, hits["/s1.ts"])
        assertEquals(listOf(0L, 300L, 1000L), HlsDownloader.periods(dir))
    }

    @Test
    fun oldStateStartsOverWhenABreakWasPassed() {
        download()
        forgetPeriods()
        download()
        assertEquals(2, hits["/s0.ts"])
        assertEquals(listOf(0L, 300L, 1000L), HlsDownloader.periods(dir))
        assertEquals(1500L, File(dir, "stream.bin").length())
    }

    @Test
    fun oldCompleteStateWithoutBreaksIsKept() {
        playlist = playlist(emptySet())
        download()
        forgetPeriods()
        download()
        assertEquals(1, hits["/s0.ts"])
        assertEquals(listOf(0L), HlsDownloader.periods(dir))
    }

    @Test
    fun packedAudioFailsWithTheFirstSegment() {
        for (head in listOf("ID3".toByteArray(), byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50))) {
            dir.listFiles()!!.forEach { it.delete() }
            hits.clear()
            body = { i -> ByteArray(sizes[i]).also { head.copyInto(it) } }
            try {
                download(refusePackedAudio = true)
                fail()
            } catch (e: DownloadException) {
                assertEquals("unsupported_protocol", e.code)
            }
            assertNull(hits["/s3.ts"])
        }
    }

    // --- timeline ---

    /** 3.6 s, then the clock starts again near zero, with the audio 23 ms ahead of the video both times. */
    @Test
    fun periodsFollowEachOtherInSync() {
        val t = Timeline(2)
        val frame = 23_220.0
        t.begin(76_777, listOf(null, frame))
        val v1 = (0 until 108).map { t.map(0, 100_000L + it * 33_333L) }
        val a1 = (0 until 157).map { t.map(1, 76_777L + it * 23_220L) }
        t.begin(76_777, listOf(null, frame))
        val v2 = (0 until 150).map { t.map(0, 100_000L + it * 33_333L) }
        val a2 = (0 until 217).map { t.map(1, 76_777L + it * 23_220L) }

        assertEquals(0L, a1[0])
        assertEquals(23_223L, v1[0])
        assertTrue(v2[0] > v1.last() && a2[0] > a1.last())
        assertEquals("the same distance", v1[0] - a1[0], v2[0] - a2[0])
        assertEquals("no hole beyond the longer track", a1.last() + 23_220, a2[0])
        assertEquals(258, (v1 + v2).distinct().size)
    }

    @Test
    fun reorderedFramesAreFineButAStepBackIsNot() {
        val t = Timeline(1)
        t.begin(0, listOf(null))
        assertEquals(listOf(0L, 100_000L, 33_333L, 66_666L), listOf(0L, 100_000L, 33_333L, 66_666L).map { t.map(0, it) })
        t.map(0, 3_600_000)
        try {
            t.map(0, 100_000)
            fail()
        } catch (e: MuxException) {
        }
    }

    // --- clock of a TS period ---

    @Test
    fun clampedTimesAreRestored() {
        // The extractor took the first audio (77 ms) as zero.
        val clock = TsClock(TsProbe.Head(listOf(166_666, 266_666, 200_000), 76_777), listOf(89_889, 189_889, 123_223))
        assertTrue(clock.exact)
        assertEquals(166_666L, clock.video(0, 89_889))
        assertEquals(76_777L, clock.audio(0, null))

        // It took the first video as zero: two audio frames before it came out as zero.
        val other = TsClock(TsProbe.Head(listOf(166_666, 266_666, 200_000), 76_777), listOf(0, 100_000, 33_334))
        assertEquals(76_777L, other.audio(0, null))
        assertEquals(99_997L, other.audio(0, 99_997))
        assertEquals(176_666L, other.audio(10_000, 123_217))
    }

    // --- reading TS ---

    private fun packet(pid: Int, start: Boolean, cc: Int, payload: ByteArray): ByteArray {
        val p = ByteArray(188) { 0xff.toByte() }
        p[0] = 0x47
        p[1] = ((if (start) 0x40 else 0) or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        val stuffing = 184 - payload.size
        p[3] = ((if (stuffing > 0) 0x30 else 0x10) or cc).toByte()
        if (stuffing > 0) {
            p[4] = (stuffing - 1).toByte()
            if (stuffing > 1) p[5] = 0
        }
        payload.copyInto(p, 188 - payload.size)
        return p
    }

    private fun pes(id: Int, pts: Long, data: ByteArray) = byteArrayOf(
        0, 0, 1, id.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5,
        (0x21 or ((pts shr 29) and 0x0e).toInt()).toByte(), (pts shr 22).toByte(), (((pts shr 14) and 0xfe) or 1).toByte(),
        (pts shr 7).toByte(), (((pts shl 1) and 0xfe) or 1).toByte(),
    ) + data

    private val aud = byteArrayOf(0, 0, 0, 1, 9, 0xf0.toByte())
    private fun nal(type: Int, size: Int) = byteArrayOf(0, 0, 0, 1, type.toByte()) + ByteArray(size) { 7 }

    @Test
    fun findsTheLastFrameAndTheStartTimes() {
        val last = aud + nal(5, 250)
        val f = File(dir, "x.ts")
        f.writeBytes(
            packet(257, true, 0, pes(0xc0, 6_910, ByteArray(20))) +
                packet(256, true, 0, pes(0xe0, 9_000, aud + nal(5, 50))) +
                packet(256, true, 1, pes(0xe0, 12_000, last.copyOf(170))) +
                packet(257, true, 1, pes(0xc0, 9_000, ByteArray(20))) +
                packet(256, false, 2, last.copyOfRange(170, last.size)),
        )
        assertTrue(TsProbe.isTs(f, 0, f.length()))
        val h = TsProbe.head(f, 0, f.length())
        assertEquals(listOf(100_000L, 133_333L), h.videoUs)
        assertEquals(76_777L, h.audioUs)
        val frame = TsProbe.lastAvcFrame(f, 0, f.length())!!
        assertEquals(133_333L, frame.timeUs)
        assertTrue(frame.key)
        assertArrayEquals(nal(5, 250), frame.data)
        assertNull("no frame in the audio packets", TsProbe.lastAvcFrame(f, 3 * 188L, 4 * 188L))
    }

    @Test
    fun fmp4IsNotTs() {
        val f = File(dir, "x.mp4").also { it.writeBytes(ByteArray(1000)) }
        assertFalse(TsProbe.isTs(f, 0, f.length()))
    }
}
