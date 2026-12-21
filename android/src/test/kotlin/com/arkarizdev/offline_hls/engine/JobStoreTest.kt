package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.HlsJobStatus
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class JobStoreTest {
    private lateinit var root: File
    private val events = ArrayList<HlsJobStatus>()
    private lateinit var store: JobStore

    @Before
    fun setUp() {
        root = kotlin.io.path.createTempDirectory("jobs").toFile()
        events.clear()
        store = JobStore(root) { events += it }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun spec(id: String = "job-1", url: String = "https://example.test/x.m3u8?sig=abc") =
        JobSpec(id, url, mapOf("Cookie" to "a=b"), "/data/out/video.mp4")

    private fun status(phase: HlsJobPhase, received: Long = 0, error: String? = null, output: String? = null) =
        HlsJobStatus("job-1", phase, received, null, false, error, output)

    @Test
    fun beginQueuesEmitsAndKeepsRawIdOutOfPaths() {
        val st = store.begin(spec("../../etc/passwd"))
        assertEquals(HlsJobPhase.QUEUED, st.phase)
        assertEquals(listOf(st), events)
        val d = store.dir("../../etc/passwd")
        assertEquals(root, d.parentFile)
        assertEquals(64, d.name.length)
        assertTrue(File(d, "spec.json").isFile)
        assertTrue(File(d, "status.json").isFile)
    }

    @Test
    fun statusAndSpecSurviveRestart() {
        store.begin(spec())
        val again = JobStore(root)
        assertEquals(HlsJobPhase.QUEUED, again.statusOf("job-1")?.phase)
        assertEquals(spec(), again.readSpec("job-1"))
        assertEquals(1, again.listStatuses().size)
    }

    @Test
    fun claimOnlyForActiveJobs() {
        assertNull(store.claim("nope"))
        store.begin(spec())
        assertNotNull(store.claim("job-1"))
        store.pause("job-1")
        assertNull(store.claim("job-1"))
    }

    @Test
    fun lateWriteFromCancelledWorkerCannotOverwritePaused() {
        store.begin(spec())
        val token = store.claim("job-1")!!
        assertTrue(store.write("job-1", token, status(HlsJobPhase.DOWNLOADING, 10), true))
        assertTrue(store.pause("job-1"))
        events.clear()
        assertFalse(store.write("job-1", token, status(HlsJobPhase.DOWNLOADING, 20), true))
        assertTrue(events.isEmpty())
        assertEquals(HlsJobPhase.PAUSED, store.statusOf("job-1")?.phase)
        assertEquals(HlsJobPhase.PAUSED, JobStore(root).statusOf("job-1")?.phase)
    }

    @Test
    fun removedJobIsNotResurrected() {
        store.begin(spec())
        val token = store.claim("job-1")!!
        events.clear()
        store.remove("job-1")
        assertFalse(store.write("job-1", token, status(HlsJobPhase.DONE, 1, output = "/x.mp4"), true))
        assertFalse(store.dir("job-1").exists())
        assertTrue(store.listStatuses().isEmpty())
        assertNull(store.statusOf("job-1"))
        assertTrue(events.isEmpty())
    }

    @Test
    fun resumeIssuesNewGenerationAndRejectsOldToken() {
        store.begin(spec())
        val old = store.claim("job-1")!!
        store.pause("job-1")
        assertEquals(HlsJobPhase.QUEUED, store.resume("job-1")?.phase)
        val fresh = store.claim("job-1")!!
        assertNotEquals(old, fresh)
        assertFalse(store.isCurrent("job-1", old))
        assertTrue(store.isCurrent("job-1", fresh))
        assertNull(store.resume("unknown"))
    }

    @Test
    fun resumeWithNewUrlReplacesOnlyTheUrl() {
        store.begin(spec(url = "https://example.test/a.m3u8?sig=1"))
        store.resume("job-1", newUrl = "https://example.test/a.m3u8?sig=2")
        val s = JobStore(root).readSpec("job-1")!!
        assertEquals("https://example.test/a.m3u8?sig=2", s.url)
        assertEquals(spec().headers, s.headers)
        assertEquals(spec().outputPath, s.outputPath)
    }

    @Test
    fun startingAgainInvalidatesRunningWorker() {
        store.begin(spec())
        val old = store.claim("job-1")!!
        store.begin(spec())
        assertFalse(store.write("job-1", old, status(HlsJobPhase.FAILED, error = "network"), true))
        assertEquals(HlsJobPhase.QUEUED, store.statusOf("job-1")?.phase)
    }

    @Test
    fun finishLeavesOnlyStatusJson() {
        store.begin(spec())
        val token = store.claim("job-1")!!
        store.streamFile("job-1").writeText("data")
        File(store.dir("job-1"), "hls-state.json").writeText("{}")
        store.write("job-1", token, status(HlsJobPhase.DONE, 4, output = "/data/out/video.mp4"), true)
        assertTrue(store.finish("job-1", token))
        assertEquals(listOf("status.json"), store.dir("job-1").list()!!.toList())
        val st = JobStore(root).statusOf("job-1")!!
        assertEquals(HlsJobPhase.DONE, st.phase)
        assertEquals("/data/out/video.mp4", st.outputPath)
        assertNull(JobStore(root).readSpec("job-1"))
    }

    @Test
    fun listingCleansUpAfterDeathBetweenDoneAndFinish() {
        store.begin(spec())
        val token = store.claim("job-1")!!
        store.streamFile("job-1").writeText("data")
        store.write("job-1", token, status(HlsJobPhase.DONE, 4, output = "/data/out/video.mp4"), true)
        // The process dies here, before finish().
        val after = JobStore(root)
        assertEquals(HlsJobPhase.DONE, after.listStatuses().single().phase)
        assertEquals(listOf("status.json"), after.dir("job-1").list()!!.toList())
    }

    @Test
    fun waitingNetworkIsActiveAndPausable() {
        store.begin(spec(), HlsJobPhase.WAITING_NETWORK)
        assertNotNull(store.claim("job-1"))
        assertTrue(store.pause("job-1"))
        assertEquals(HlsJobPhase.PAUSED, store.statusOf("job-1")?.phase)
    }

    @Test
    fun pauseReportsTheRealStreamSize() {
        store.begin(spec())
        store.streamFile("job-1").writeBytes(ByteArray(123))
        store.pause("job-1")
        assertEquals(123L, store.statusOf("job-1")?.receivedBytes)
    }

    @Test
    fun statusRoundTripsThroughJson() {
        val s = HlsJobStatus("a", HlsJobPhase.DOWNLOADING, 5, 50, true, null, null)
        assertEquals(s, JobStore.statusFromJson(JobStore.statusToJson(s)))
        val f = HlsJobStatus("a", HlsJobPhase.FAILED, 5, null, false, "url_expired", null)
        assertEquals(f, JobStore.statusFromJson(JobStore.statusToJson(f)))
    }

    @Test
    fun refreshIdleMovesOnlyWaitingJobs() {
        store.begin(JobSpec("q", "http://x/q.m3u8", emptyMap(), "/tmp/q.mp4"), HlsJobPhase.QUEUED)
        store.begin(JobSpec("p", "http://x/p.m3u8", emptyMap(), "/tmp/p.mp4"))
        store.pause("p")
        store.begin(JobSpec("d", "http://x/d.m3u8", emptyMap(), "/tmp/d.mp4"))
        val t = store.claim("d")!!
        store.write("d", t, store.statusOf("d")!!.copy(phase = HlsJobPhase.DOWNLOADING), persist = true)
        events.clear()

        assertEquals(1, store.refreshIdle(HlsJobPhase.WAITING_NETWORK))
        assertEquals(HlsJobPhase.WAITING_NETWORK, store.statusOf("q")!!.phase)
        assertEquals(HlsJobPhase.PAUSED, store.statusOf("p")!!.phase)
        assertEquals(HlsJobPhase.DOWNLOADING, store.statusOf("d")!!.phase)
        assertEquals(listOf("q" to HlsJobPhase.WAITING_NETWORK), events.map { it.id to it.phase })
        // Persisted: a new store (a new process) reads the same phase.
        assertEquals(HlsJobPhase.WAITING_NETWORK, JobStore(root).statusOf("q")!!.phase)

        assertEquals(0, store.refreshIdle(HlsJobPhase.WAITING_NETWORK))
        assertEquals(1, store.refreshIdle(HlsJobPhase.QUEUED))
        assertEquals(HlsJobPhase.QUEUED, store.statusOf("q")!!.phase)
    }

    @Test
    fun refreshIdleKeepsAClaimingWorker() {
        store.begin(JobSpec("q", "http://x/q.m3u8", emptyMap(), "/tmp/q.mp4"))
        val t = store.claim("q")!!
        store.refreshIdle(HlsJobPhase.WAITING_NETWORK)
        assertTrue(store.isCurrent("q", t))
        assertTrue(store.write("q", t, store.statusOf("q")!!.copy(phase = HlsJobPhase.DOWNLOADING), persist = true))
    }

    /** Files exactly as 0.2.0 wrote them. */
    @Test
    fun readsJobsStoredBy020() {
        val d = JobStore(root).dir("old").also { it.mkdirs() }
        File(d, "spec.json").writeText(
            """{"id":"old","url":"https://x/v.m3u8","headers":{"Cookie":"a=b"},"outputPath":"/data/out/v.mp4","kind":"MP4","expiresInMs":null}""",
        )
        File(d, "status.json").writeText(
            """{"id":"old","phase":"DOWNLOADING","received":5,"total":null,"estimate":false,"error":null,"output":null}""",
        )
        val store = JobStore(root)
        assertEquals(JobSpec("old", "https://x/v.m3u8", mapOf("Cookie" to "a=b"), "/data/out/v.mp4"), store.readSpec("old"))
        assertEquals(HlsJobPhase.DOWNLOADING, store.statusOf("old")!!.phase)
        assertEquals(null, store.statusOf("old")!!.outputUri)
        assertTrue(store.claim("old") != null)
    }

    @Test
    fun newSpecFieldsSurviveARoundTrip() {
        val spec = JobSpec(
            "n", "https://x/v.m3u8", emptyMap(), "", audioOnly = false, audioUrl = "https://y/a.m3u8",
            audioHeaders = mapOf("Referer" to "r"), gallery = GalleryTarget("Movies/X", "n"), title = "T",
        )
        JobStore(root).begin(spec)
        assertEquals(spec, JobStore(root).readSpec("n"))
    }
}
