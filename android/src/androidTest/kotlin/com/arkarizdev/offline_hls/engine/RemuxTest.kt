package com.arkarizdev.offline_hls.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The remux against the source: every frame is there, and each period keeps
 * the distance between its audio and video. The reference timestamps come from
 * ffprobe, see `tool/make_fixtures.sh`.
 */
@RunWith(AndroidJUnit4::class)
class RemuxTest {
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "remux")

    @Before
    fun clean() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    private fun bytes(name: String) = assets.open(name).use { it.readBytes() }
    private fun times(name: String) = String(bytes("$name.txt")).lines().filter { it.isNotBlank() }.map { it.trim().toLong() }

    /** Joins periods the way the download does; `init` goes first once. */
    private fun input(name: String, periods: List<String>, init: String? = null, tagged: Boolean = true): RemuxInput {
        val f = File(dir, name)
        val starts = ArrayList<Long>()
        f.outputStream().use { out ->
            init?.let { out.write(bytes(it)) }
            for (p in periods) {
                starts += if (starts.isEmpty()) 0L else out.channel.size()
                out.write(bytes(p))
            }
        }
        return RemuxInput(f, if (tagged) starts else listOf(0L))
    }

    private fun remux(plan: RemuxPlan): File = File(dir, "out.mp4").also { Mp4Remuxer.remux(plan, MuxTarget.Path(it.path), Job()) }

    private fun samples(f: File, prefix: String): List<Long> {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(f.path)
            val i = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(prefix) } ?: return emptyList()
            ex.selectTrack(i)
            return generateSequence { if (ex.sampleTime < 0) null else ex.sampleTime.also { ex.advance() } }.toList()
        } finally {
            ex.release()
        }
    }

    /** Frames that come out of the decoder. */
    private fun decoded(f: File): Int {
        val ex = MediaExtractor().apply { setDataSource(f.path) }
        val i = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        val format = ex.getTrackFormat(i)
        ex.selectTrack(i)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var n = 0
        var fed = false
        val info = MediaCodec.BufferInfo()
        val limit = System.nanoTime() + 30_000_000_000L
        try {
            while (System.nanoTime() < limit) {
                if (!fed) {
                    val b = codec.dequeueInputBuffer(5_000)
                    if (b >= 0) {
                        val size = ex.readSampleData(codec.getInputBuffer(b)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(b, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            fed = true
                        } else {
                            codec.queueInputBuffer(b, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    if (info.size > 0) n++
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return n
                }
            }
            return -1
        } finally {
            codec.release()
            ex.release()
        }
    }

    private fun near(what: String, expected: Long, actual: Long, tolerance: Long = 2_000) =
        assertTrue("$what: expected $expected, got $actual", abs(expected - actual) <= tolerance)

    /** Checks counts, order, the audio-video distance of every period, and that nothing overlaps. */
    private fun verify(out: File, periods: List<String>) {
        val video = samples(out, "video/").sorted()
        val audio = samples(out, "audio/")
        val sv = periods.map { times("$it-v").sorted() }
        val sa = periods.map { times("$it-a") }
        assertEquals("video frames", sv.sumOf { it.size }, video.size)
        assertEquals("audio frames", sa.sumOf { it.size }, audio.size)
        assertEquals("distinct video times", video.size, video.distinct().size)
        assertEquals("audio in order", audio, audio.sorted())
        var v = 0
        var a = 0
        var last = 0L
        for (p in periods.indices) {
            val pv = video.subList(v, v + sv[p].size)
            val pa = audio.subList(a, a + sa[p].size)
            near("period $p, audio start relative to video", sa[p][0] - sv[p][0], pa[0] - pv[0])
            near("period $p, audio end relative to video", sa[p].last() - sv[p].last(), pa.last() - pv.last())
            near("period $p, video length", sv[p].last() - sv[p][0], pv.last() - pv[0])
            val start = minOf(pv[0], pa[0])
            assertTrue("period $p starts at $start, before the end $last", start > last || p == 0)
            assertTrue("gap before period $p", start - last < 150_000)
            last = maxOf(pv.last(), pa.last())
            v += pv.size
            a += pa.size
        }
        assertEquals("decoded frames", video.size, decoded(out))
    }

    @Test
    fun ts() = verify(remux(RemuxPlan(input("s", listOf("b-av.ts")))), listOf("b"))

    @Test
    fun tsWithDiscontinuity() =
        verify(remux(RemuxPlan(input("s", listOf("a-av.ts", "b-av.ts", "a-av.ts")))), listOf("a", "b", "a"))

    @Test
    fun tsSeparateAudio() =
        verify(remux(RemuxPlan(input("v", listOf("b-v.ts")), input("a", listOf("b-a.ts")))), listOf("b"))

    @Test
    fun tsSeparateAudioWithDiscontinuity() =
        verify(remux(RemuxPlan(input("v", listOf("a-v.ts", "b-v.ts")), input("a", listOf("a-a.ts", "b-a.ts")))), listOf("a", "b"))

    @Test
    fun fmp4() = verify(remux(RemuxPlan(input("s", listOf("b-fav.m4s"), "b-fav.init"))), listOf("b"))

    @Test
    fun fmp4WithDiscontinuity() =
        verify(remux(RemuxPlan(input("s", listOf("a-fav.m4s", "b-fav.m4s"), "a-fav.init"))), listOf("a", "b"))

    @Test
    fun fmp4SeparateAudioWithDiscontinuity() = verify(
        remux(RemuxPlan(input("v", listOf("a-fv.m4s", "b-fv.m4s"), "a-fv.init"), input("a", listOf("a-fa.m4s", "b-fa.m4s"), "a-fa.init"))),
        listOf("a", "b"),
    )

    @Test
    fun tsVideoWithFmp4Audio() =
        verify(remux(RemuxPlan(input("v", listOf("b-v.ts")), input("a", listOf("b-fa.m4s"), "b-fa.init"))), listOf("b"))

    private fun verifyAudio(out: File, periods: List<String>) {
        assertEquals(emptyList<Long>(), samples(out, "video/"))
        val audio = samples(out, "audio/")
        val source = periods.map { times("$it-a") }
        assertEquals(source.sumOf { it.size }, audio.size)
        near("start", 0, audio[0])
        val frame = 1024 * 1_000_000L / 44_100
        near("length", (audio.size - 1) * frame, audio.last(), 5_000)
    }

    @Test
    fun audioOnlyFmp4() = verifyAudio(remux(RemuxPlan(input("s", listOf("b-fa.m4s"), "b-fa.init"), audioOnly = true)), listOf("b"))

    @Test
    fun audioOnlyWithDiscontinuity() =
        verifyAudio(remux(RemuxPlan(input("s", listOf("a-a.ts", "b-a.ts")), audioOnly = true)), listOf("a", "b"))

    @Test
    fun audioOfAStreamWithVideo() = verifyAudio(remux(RemuxPlan(input("s", listOf("b-av.ts")), audioOnly = true)), listOf("b"))

    /** 0.2.0 reported success here and lost a quarter of the video. */
    @Test
    fun untaggedTimeJumpFails() {
        try {
            remux(RemuxPlan(input("s", listOf("a-av.ts", "b-av.ts"), tagged = false)))
            fail("expected a failure")
        } catch (e: MuxException) {
        }
    }

    @Test
    fun differentPeriodCountsFail() {
        try {
            remux(RemuxPlan(input("v", listOf("a-v.ts", "b-v.ts")), input("a", listOf("a-a.ts"))))
            fail("expected a failure")
        } catch (e: DownloadException) {
            assertEquals("unsupported_protocol", e.code)
        }
    }

    @Test
    fun audioOnlyStreamAsVideoFails() {
        try {
            remux(RemuxPlan(input("s", listOf("b-a.ts"))))
            fail("expected a failure")
        } catch (e: MuxException) {
        }
    }
}
