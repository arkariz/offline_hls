package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.engine.FaultInjectingServer.Fault
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Failure-model tests against a fault-injecting local origin. Every case ends
 * with the same two checks:
 *
 * 1. the downloaded media bytes (what the MP4 step would be given) equal the
 *    reference stream byte for byte;
 * 2. no segment that was already committed was requested again.
 *
 * MediaMuxer does not run on the JVM, so the assertions are on the output of
 * the engine before the remux.
 */
class ChaosTest {
    private val segmentCount = 12
    private val segments = List(segmentCount) { i -> Random(1000L + i).let { r -> ByteArray(48 * 1024 + i * 7).also(r::nextBytes) } }
    private val reference = segments.fold(ByteArray(0)) { a, b -> a + b }

    private lateinit var server: FaultInjectingServer
    private lateinit var root: File

    @Before
    fun setUp() {
        server = FaultInjectingServer(segments)
        root = kotlin.io.path.createTempDirectory("chaos").toFile()
    }

    @After
    fun tearDown() {
        server.stop()
        root.deleteRecursively()
    }

    private fun downloader(lookAhead: Int = 4) = HlsDownloader(
        allowLocalHttp = true,
        backoffMs = longArrayOf(0, 0, 0),
        sleep = { },
        lookAhead = lookAhead,
    )

    /** A sink that remembers what was committed, in order. */
    private class RecordingSink(val inner: ConcatFileSink) : SegmentSink by inner {
        val committed = CopyOnWriteArrayList<Int>()

        override fun commit(index: Int, segment: File, size: Long, cancelled: () -> Unit) {
            inner.commit(index, segment, size, cancelled)
            committed += index
        }
    }

    /** Stands in for the MP4 step: captures the pre-mux stream instead of remuxing it. */
    private class CapturingOutput : JobOutput {
        @Volatile
        var sink: RecordingSink? = null

        @Volatile
        var captured: ByteArray? = null

        override fun sink(workDir: File): SegmentSink =
            RecordingSink(ConcatFileSink(File(workDir, JobStore.STREAM_FILE))).also { sink = it }

        override suspend fun finish(workDir: File, job: Job): String {
            captured = File(workDir, JobStore.STREAM_FILE).readBytes()
            return "captured://stream"
        }
    }

    private fun runner(store: JobStore, out: CapturingOutput, lookAhead: Int = 4) =
        JobRunner(store, downloader(lookAhead), outputFor = { out })

    private fun spec(url: String) = JobSpec("job", url, emptyMap(), "/unused/out.mp4")

    /** Without interruptions every segment costs exactly one request, plus one per injected fault. */
    private fun assertNothingFetchedTwice(expectedExtra: Map<Int, Int> = emptyMap()) {
        for (i in 0 until segmentCount) {
            val path = server.segmentPath(i)
            val expected = 1 + server.injectedCount(path) + (expectedExtra[i] ?: 0)
            assertEquals("requests for $path", expected, server.requestCount(path))
        }
    }

    private fun download(url: String, lookAhead: Int = 4): ByteArray {
        val stream = File(root, "stream.bin")
        runBlocking { downloader(lookAhead).download(url, emptyMap(), root, ConcatFileSink(stream)) }
        return stream.readBytes()
    }

    // (a)
    @Test(timeout = 60_000)
    fun connectionDroppedMidSegmentIsRetriedAndNothingIsFetchedTwice() {
        server.plan(3, Fault.DropMidBody(0.5), Fault.DropMidBody(0.2))
        server.plan(7, Fault.DropMidBody(0.9))
        val bytes = download(server.playlistUrl())
        assertEquals(3, server.totalInjected())
        assertArrayEquals(reference, bytes)
        assertNothingFetchedTwice()
    }

    // (b)
    @Test(timeout = 60_000)
    fun expiredUrlFailsThenResumesWithRefreshedUrl() {
        // One segment in flight at a time, so which segments were committed when the URL
        // expires is exact. The request counts below depend on it.
        server.plan(5, Fault.ExpireSignature)
        val store = JobStore(root)
        val out = CapturingOutput()
        store.begin(spec(server.playlistUrl(1)))

        val first = runBlocking { runner(store, out, lookAhead = 1).run("job") }
        assertEquals(JobRunner.Result.Failed("url_expired"), first)
        assertEquals(HlsJobPhase.FAILED, store.statusOf("job")?.phase)
        assertEquals("url_expired", store.statusOf("job")?.errorCode)
        assertEquals(listOf(0, 1, 2, 3, 4), out.sink!!.committed.toList())

        // The app asks its backend for a fresh URL and resumes.
        store.resume("job", newUrl = server.playlistUrl(2))
        val second = runBlocking { runner(store, out, lookAhead = 1).run("job") }
        assertEquals(JobRunner.Result.Done, second)
        assertEquals(HlsJobPhase.DONE, store.statusOf("job")?.phase)
        assertArrayEquals(reference, out.captured)
        // Segment 5 failed once and succeeded once. Segment 0 is fetched a second time on
        // purpose: its bytes are compared with the stored ones to prove the new URL is the
        // same rendition. Nothing else is requested again.
        assertNothingFetchedTwice(expectedExtra = mapOf(0 to 1))
    }

    // (c)
    @Test(timeout = 60_000)
    fun truncatedSegmentsAreRejectedAndRefetched() {
        server.plan(2, Fault.ShortBody(0.5))
        server.plan(4, Fault.ShortBody(0.0))
        server.plan(9, Fault.ShortBody(0.99))
        val bytes = download(server.playlistUrl())
        assertEquals(3, server.totalInjected())
        assertArrayEquals(reference, bytes)
        assertNothingFetchedTwice()
    }

    // (d)
    @Test(timeout = 60_000)
    fun throttledBandwidthStillCompletes() {
        server.bytesPerSecond = 600_000
        val t0 = System.nanoTime()
        val bytes = download(server.playlistUrl())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        // 12 segments of ~48 KB, four at a time, ~80 ms each: at least three rounds.
        assertTrue("finished in ${elapsedMs}ms, the throttle did not apply", elapsedMs >= 200)
        assertArrayEquals(reference, bytes)
        assertNothingFetchedTwice()
    }

    // (e)
    @Test(timeout = 60_000)
    fun killedMidDownloadResumesFromJobStoreInFreshEngine() {
        server.bytesPerSecond = 400_000
        val store1 = JobStore(root)
        val out1 = CapturingOutput()
        store1.begin(spec(server.playlistUrl()))
        runBlocking {
            val run = launch(Dispatchers.Default) { runner(store1, out1).run("job") }
            while ((out1.sink?.committed?.size ?: 0) < 4) Thread.sleep(5)
            run.cancel()
            run.join()
        }
        val committedBeforeKill = out1.sink!!.committed.size
        assertTrue("committed $committedBeforeKill", committedBeforeKill in 4 until segmentCount)

        // What a killed process leaves behind: no cleanup ran, so the status still says
        // "downloading", a torn append sits at the end of the stream, and a temp file is orphaned.
        val jobDir = store1.dir("job")
        File(jobDir, "status.json").writeText(
            JobStore.statusToJson(store1.statusOf("job")!!.copy(phase = HlsJobPhase.DOWNLOADING)).toString(),
        )
        File(jobDir, JobStore.STREAM_FILE).appendBytes(ByteArray(777) { 0x55 })
        File(jobDir, "hls-seg-9.tmp").writeBytes(ByteArray(10))

        // A new process: new JobStore, new downloader, new runner. Only the disk is shared.
        server.bytesPerSecond = null
        val store2 = JobStore(root)
        assertEquals(HlsJobPhase.DOWNLOADING, store2.statusOf("job")?.phase)
        val out2 = CapturingOutput()
        val result = runBlocking { runner(store2, out2).run("job") }

        assertEquals(JobRunner.Result.Done, result)
        assertEquals(HlsJobPhase.DONE, store2.statusOf("job")?.phase)
        assertArrayEquals(reference, out2.captured)
        // Nothing committed before the kill was requested again. Segments that were still
        // in flight at the kill never reached the stream, so they are fetched again.
        for (i in 0 until committedBeforeKill) {
            assertEquals("requests for committed segment $i", 1, server.requestCount(server.segmentPath(i)))
        }
        for (i in 0 until segmentCount) {
            assertTrue("segment $i fetched ${server.requestCount(server.segmentPath(i))} times", server.requestCount(server.segmentPath(i)) <= 2)
        }
        // And the second engine really did less than a full download.
        assertEquals(segmentCount - committedBeforeKill, out2.sink!!.committed.size)
    }
}
