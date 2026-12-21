package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.HlsJobStatus
import com.arkarizdev.offline_hls.engine.FaultInjectingServer.Fault
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Exports end to end up to the remux: two playlists, the gallery, and the network restriction. */
class ExportTest {
    /** The process is gone: nothing after this point runs, cleanup included. */
    private class ProcessDied : Error()

    private class Item(val token: String, val name: String, var published: Boolean = false)

    private class FakeGallery : Gallery {
        val items = LinkedHashMap<String, Item>()
        private var next = 1

        /** Dies in the named step: "insert" and "publish" after it took effect, "write" before. */
        var dieAt: String? = null
        var dead = false
        var insertError: Exception? = null
        var onWrite: () -> Unit = {}
        val pending get() = items.values.count { !it.published }
        val published get() = items.values.count { it.published }

        private fun step(name: String) {
            if (dead) throw ProcessDied()
            if (dieAt == name) {
                dead = true
                throw ProcessDied()
            }
        }

        override fun insertPending(audio: Boolean, token: String, displayName: String, relativePath: String): String {
            insertError?.let { throw it }
            val uri = "content://media/${next++}"
            items[uri] = Item(token, "$relativePath/$displayName")
            step("insert")
            return uri
        }

        override fun find(audio: Boolean, token: String): List<String> {
            step("find")
            return items.filterValues { it.token == token && !it.published }.keys.toList()
        }

        override fun state(uri: String): Gallery.State {
            step("state")
            val i = items[uri] ?: return Gallery.State.MISSING
            return if (i.published) Gallery.State.PUBLISHED else Gallery.State.PENDING
        }

        override fun write(uri: String, block: (FileDescriptor) -> Unit) {
            step("write")
            onWrite()
            block(FileDescriptor())
        }

        override fun publish(uri: String) {
            items.getValue(uri).published = true
            step("publish")
        }

        override fun delete(uri: String) {
            step("delete")
            items.remove(uri)
        }
    }

    private fun media(seed: Long, count: Int) = List(count) { i -> Random(seed + i).let { r -> ByteArray(20_000 + i * 7).also(r::nextBytes).also { it[0] = 0x47 } } }
    private val videoSegments = media(1000, 8)
    private val audioSegments = media(5000, 6)
    private lateinit var video: FaultInjectingServer
    private lateinit var audio: FaultInjectingServer
    private lateinit var base: File
    private lateinit var root: File
    private val gallery = FakeGallery()
    private val target = GalleryTarget("Movies/Test", "clip")
    private var allowed = true
    private val remuxed = CopyOnWriteArrayList<RemuxPlan>()
    private var remuxedVideo: ByteArray? = null
    private var remuxedAudio: ByteArray? = null

    @Before
    fun setUp() {
        video = FaultInjectingServer(videoSegments)
        audio = FaultInjectingServer(audioSegments)
        base = kotlin.io.path.createTempDirectory("export").toFile()
        root = File(base, "jobs")
    }

    @After
    fun tearDown() {
        video.stop()
        audio.stop()
        base.deleteRecursively()
    }

    private fun joined(s: List<ByteArray>) = s.fold(ByteArray(0)) { a, b -> a + b }

    private fun runner(store: JobStore, onProgress: (HlsJobStatus) -> Unit = {}) = JobRunner(
        store,
        HlsDownloader(allowLocalHttp = true, backoffMs = longArrayOf(0, 0, 0), sleep = { }, lookAhead = 1, requestAllowed = { allowed }),
        outputFor = { spec ->
            GalleryOutput(spec.gallery!!, MediaSource(spec), gallery, remux = { plan, _, _ ->
                remuxed += plan
                remuxedVideo = plan.main.file.readBytes()
                remuxedAudio = plan.audio?.file?.readBytes()
            })
        },
        idlePhase = { if (allowed) HlsJobPhase.QUEUED else HlsJobPhase.WAITING_NETWORK },
        clockMs = { System.nanoTime() / 1000 }, // no throttling
        onProgress = onProgress,
    )

    private fun spec(withAudio: Boolean = false, videoSig: Int? = null, audioSig: Int? = null) = JobSpec(
        "job", videoSig?.let { video.playlistUrl(it) } ?: video.playlistUrl(), emptyMap(), "",
        audioUrl = if (!withAudio) null else audioSig?.let { audio.playlistUrl(it) } ?: audio.playlistUrl(),
        gallery = target, title = "A private title",
    )

    private fun run(store: JobStore) = runBlocking(Dispatchers.Default) { runner(store).run("job") }

    private fun assertNoRefetch(s: FaultInjectingServer, count: Int, extraFirst: Int = 0) {
        for (i in 0 until count) {
            val p = s.segmentPath(i)
            assertEquals("requests for $p", 1 + s.injectedCount(p) + if (i == 0) extraFirst else 0, s.requestCount(p))
        }
    }

    /** One finished item, nothing half-written, and only the status left on disk. */
    private fun assertSavedOnce(store: JobStore) {
        val st = store.statusOf("job")!!
        assertEquals(HlsJobPhase.DONE, st.phase)
        assertEquals(1, gallery.published)
        assertEquals(0, gallery.pending)
        assertEquals(gallery.items.keys.single(), st.outputUri)
        assertNull(st.outputPath)
        assertEquals(listOf("status.json"), store.dir("job").list()!!.toList())
        assertFalse(File(store.dir("job"), "status.json").readText().contains("private title"))
    }

    // --- gallery ---

    @Test(timeout = 30_000)
    fun savesToTheGallery() {
        val store = JobStore(root)
        store.begin(spec())
        assertEquals(JobRunner.Result.Done, run(store))
        assertSavedOnce(store)
        assertEquals("Movies/Test/clip.mp4", gallery.items.values.single().name)
        assertArrayEquals(joined(videoSegments), remuxedVideo)
    }

    @Test(timeout = 30_000)
    fun audioOnlyGetsAnM4aName() {
        val store = JobStore(root)
        store.begin(spec().copy(audioOnly = true, gallery = GalleryTarget("Music/Test", "song.v2")))
        run(store)
        assertSavedOnce(store)
        assertEquals("Music/Test/song.v2.m4a", gallery.items.values.single().name)
        assertTrue(remuxed.single().audioOnly)
    }

    private fun diesAt(step: String, remuxes: Int) {
        val store = JobStore(root)
        store.begin(spec())
        gallery.dieAt = step
        try {
            run(store)
            fail("expected the process to die")
        } catch (e: ProcessDied) {
        }
        assertEquals("the item is there, unsettled", 1, gallery.items.size)

        gallery.dieAt = null
        gallery.dead = false
        val revived = JobStore(root)
        assertEquals(HlsJobPhase.MUXING, revived.statusOf("job")!!.phase)
        assertEquals(JobRunner.Result.Done, run(revived))
        assertSavedOnce(revived)
        assertEquals(remuxes, remuxed.size)
        assertNoRefetch(video, videoSegments.size)
    }

    @Test(timeout = 30_000)
    fun processDiesBeforeTheItemIsRecorded() = diesAt("insert", remuxes = 1)

    @Test(timeout = 30_000)
    fun processDiesWhileWritingTheItem() = diesAt("write", remuxes = 1)

    /** The finished item is recognized, not made a second time. */
    @Test(timeout = 30_000)
    fun processDiesRightAfterPublishing() = diesAt("publish", remuxes = 1)

    @Test(timeout = 30_000)
    fun jobRemovedAfterAProcessDeathLeavesNoPendingItem() {
        val store = JobStore(root)
        store.begin(spec())
        gallery.dieAt = "write"
        try {
            run(store)
        } catch (e: ProcessDied) {
        }
        gallery.dieAt = null
        gallery.dead = false
        val revived = JobStore(root)
        revived.remove("job")
        assertFalse(revived.dir("job").exists())
        // The process may die here too: the note is still on disk.
        GalleryJournal.sweep(JobStore(root).orphans, gallery)
        assertEquals(0, gallery.items.size)
        assertEquals(0, revived.orphans.list()!!.size)
    }

    @Test(timeout = 30_000)
    fun sweepKeepsAPublishedItem() {
        val store = JobStore(root)
        store.begin(spec())
        gallery.dieAt = "publish"
        try {
            run(store)
        } catch (e: ProcessDied) {
        }
        gallery.dieAt = null
        gallery.dead = false
        store.remove("job")
        GalleryJournal.sweep(store.orphans, gallery)
        assertEquals(1, gallery.published)
        assertEquals(0, store.orphans.list()!!.size)
    }

    @Test(timeout = 30_000)
    fun anotherTargetDoesNotReuseTheOldItem() {
        val store = JobStore(root)
        store.begin(spec())
        gallery.dieAt = "write"
        try {
            run(store)
        } catch (e: ProcessDied) {
        }
        gallery.dieAt = null
        gallery.dead = false
        store.begin(spec().copy(gallery = GalleryTarget("Movies/Other", "clip")))
        GalleryJournal.sweep(store.orphans, gallery)
        run(store)
        assertSavedOnce(store)
        assertEquals("Movies/Other/clip.mp4", gallery.items.values.single().name)
        assertNoRefetch(video, videoSegments.size)
    }

    private fun failsWith(e: Exception, code: String) {
        val store = JobStore(root)
        store.begin(spec())
        gallery.insertError = e
        assertEquals(JobRunner.Result.Failed(code), run(store))
        assertEquals(0, gallery.items.size)
        assertFalse(File(store.dir("job"), GalleryJournal.FILE).exists())
        // The segments are kept: trying again only saves.
        gallery.insertError = null
        store.resume("job")
        run(store)
        assertSavedOnce(store)
        assertNoRefetch(video, videoSegments.size)
    }

    @Test(timeout = 30_000)
    fun galleryFailureIsSaveFailed() = failsWith(IOException("insert failed"), "save_failed")

    @Test(timeout = 30_000)
    fun refusedFolderIsSaveFailed() = failsWith(IllegalArgumentException("Primary directory X not allowed"), "save_failed")

    @Test(timeout = 30_000)
    fun fullDiskIsNoSpace() = failsWith(IOException("write failed: ENOSPC (No space left on device)"), "no_space")

    /** [action] comes from the user while the item is being written. */
    private fun interruptedWhileSaving(action: (JobStore) -> Unit): JobStore {
        val store = JobStore(root)
        store.begin(spec())
        gallery.onWrite = { action(store) }
        assertEquals(JobRunner.Result.Superseded, run(store))
        gallery.onWrite = {}
        GalleryJournal.sweep(store.orphans, gallery)
        assertEquals("no item may be left or published", 0, gallery.items.size)
        return store
    }

    @Test(timeout = 30_000)
    fun pausedWhileSavingLeavesNoItem() {
        val store = interruptedWhileSaving { it.pause("job") }
        assertEquals(HlsJobPhase.PAUSED, store.statusOf("job")!!.phase)
        store.resume("job")
        run(store)
        assertSavedOnce(store)
        assertNoRefetch(video, videoSegments.size)
    }

    @Test(timeout = 30_000)
    fun removedWhileSavingLeavesNothing() {
        val store = interruptedWhileSaving { it.remove("job") }
        assertNull(store.statusOf("job"))
        assertFalse(store.dir("job").exists())
    }

    // --- separate audio ---

    @Test(timeout = 30_000)
    fun downloadsBothPlaylistsAsOneJob() {
        val store = JobStore(root)
        store.begin(spec(withAudio = true))
        val seen = CopyOnWriteArrayList<HlsJobStatus>()
        runBlocking(Dispatchers.Default) { runner(store) { seen += it }.run("job") }
        assertSavedOnce(store)
        assertArrayEquals(joined(videoSegments), remuxedVideo)
        assertArrayEquals(joined(audioSegments), remuxedAudio)
        val size = (joined(videoSegments).size + joined(audioSegments).size).toLong()
        val st = store.statusOf("job")!!
        assertEquals(size, st.receivedBytes)
        assertEquals(size, st.totalBytes)
        assertFalse(st.totalIsEstimate)
        assertEquals("progress never goes back", seen.map { it.receivedBytes }.sorted(), seen.map { it.receivedBytes })
        assertTrue(seen.filter { it.totalBytes != null }.all { it.totalIsEstimate })
    }

    @Test(timeout = 30_000)
    fun bothUrlsExpireAndAreRenewed() {
        video.plan(5, Fault.ExpireSignature)
        audio.plan(3, Fault.ExpireSignature)
        val store = JobStore(root)
        store.begin(spec(withAudio = true, videoSig = 1, audioSig = 1))
        assertEquals(JobRunner.Result.Failed("url_expired"), run(store))
        // Whichever failed first stopped the other; renew until both are through.
        var rounds = 0
        while (store.statusOf("job")!!.phase == HlsJobPhase.FAILED && rounds++ < 3) {
            store.resume("job", newUrl = video.playlistUrl(), newAudioUrl = audio.playlistUrl())
            run(store)
        }
        assertSavedOnce(store)
        assertArrayEquals(joined(videoSegments), remuxedVideo)
        assertArrayEquals(joined(audioSegments), remuxedAudio)
        // The probe of a new URL reads the first segment again; nothing else is fetched twice.
        for (i in 1 until 5) assertTrue(video.requestCount(video.segmentPath(i)) <= 2)
    }

    @Test(timeout = 30_000)
    fun resumeKeepsTheAudioUrlUnlessGiven() {
        val store = JobStore(root)
        store.begin(spec(withAudio = true).copy(url = "https://a/v1", audioUrl = "https://b/a1"))
        store.resume("job", newUrl = "https://a/v2")
        assertEquals("https://a/v2" to "https://b/a1", store.readSpec("job")!!.let { it.url to it.audioUrl })
        store.resume("job", newAudioUrl = "https://b/a2")
        assertEquals("https://a/v2" to "https://b/a2", store.readSpec("job")!!.let { it.url to it.audioUrl })
        store.begin(spec().copy(url = "https://a/v3", audioUrl = null))
        store.resume("job", newAudioUrl = "https://b/a3")
        assertNull(store.readSpec("job")!!.audioUrl)
    }

    // --- unmetered only ---

    @Test(timeout = 30_000)
    fun switchingToAnUnsuitableNetworkWaitsWithoutLosingSegments() {
        val store = JobStore(root)
        store.begin(spec(withAudio = true))
        val first = runBlocking(Dispatchers.Default) {
            runner(store) { if (it.receivedBytes > 100_000) allowed = false }.run("job")
        }
        assertEquals(JobRunner.Result.NetworkNotAllowed, first)
        val waiting = store.statusOf("job")!!
        assertEquals(HlsJobPhase.WAITING_NETWORK, waiting.phase)
        val stream = store.streamFile("job").length()
        val sound = File(JobStore.audioDir(store.dir("job")), JobStore.STREAM_FILE).length()
        assertEquals(stream + sound, waiting.receivedBytes)
        fun committed(s: List<ByteArray>, bytes: Long) = s.indices.count { n -> s.take(n + 1).sumOf { it.size.toLong() } <= bytes }
        val savedVideo = committed(videoSegments, stream)
        val savedAudio = committed(audioSegments, sound)
        assertTrue("some segments were saved", savedVideo + savedAudio >= 5)
        val before = videoSegments.indices.sumOf { video.requestCount(video.segmentPath(it)) }

        // Still not allowed: not one request leaves.
        assertEquals(JobRunner.Result.NetworkNotAllowed, run(store))
        assertEquals(before, videoSegments.indices.sumOf { video.requestCount(video.segmentPath(it)) })

        allowed = true
        assertEquals(JobRunner.Result.Done, run(store))
        assertSavedOnce(store)
        // Segments still in flight at the switch may repeat; committed ones never do.
        for (i in 0 until savedVideo) assertEquals(1, video.requestCount(video.segmentPath(i)))
        for (i in 0 until savedAudio) assertEquals(1, audio.requestCount(audio.segmentPath(i)))
    }

    @Test
    fun changingTheSettingRestartsOnlyDownloads() {
        val store = JobStore(root)
        fun add(id: String, phase: HlsJobPhase): Long {
            store.begin(spec().copy(id = id))
            val token = store.claim(id)!!
            store.write(id, token, HlsJobStatus(id, phase, 0, null, false), persist = true)
            return token
        }
        val downloading = add("downloading", HlsJobPhase.DOWNLOADING)
        val muxing = add("muxing", HlsJobPhase.MUXING)
        add("done", HlsJobPhase.DONE)
        add("failed", HlsJobPhase.FAILED)
        store.begin(spec().copy(id = "queued"))
        store.begin(spec().copy(id = "paused"))
        store.pause("paused")

        assertEquals(setOf("downloading", "queued"), store.restartDownloads(HlsJobPhase.WAITING_NETWORK).toSet())
        assertEquals(HlsJobPhase.PAUSED, store.statusOf("paused")!!.phase)
        assertEquals(HlsJobPhase.WAITING_NETWORK, store.statusOf("downloading")!!.phase)
        assertFalse("the old worker owns nothing", store.isCurrent("downloading", downloading))
        assertTrue("a muxing job goes on", store.isCurrent("muxing", muxing))
    }

    /** Pause and the setting change hit a running download from two threads. */
    @Test(timeout = 60_000)
    fun pauseRacingWithTheSettingEndsPausedOrRunnable() {
        repeat(25) { round ->
            val id = "job"
            val store = JobStore(File(base, "race$round"))
            store.begin(spec())
            runBlocking(Dispatchers.Default) {
                val worker = async {
                    try {
                        runner(store).run(id)
                    } catch (e: CancellationException) {
                        null
                    }
                }
                val toggle = launch { repeat(3) { store.restartDownloads(HlsJobPhase.QUEUED) } }
                val pause = launch { store.pause(id) }
                toggle.join()
                pause.join()
                // Whatever the order, once pause has returned nothing brings the job back.
                val phase = store.statusOf(id)!!.phase
                worker.cancelAndJoin()
                store.restartDownloads(HlsJobPhase.WAITING_NETWORK)
                if (phase != HlsJobPhase.DONE) {
                    assertEquals(HlsJobPhase.PAUSED, store.statusOf(id)!!.phase)
                    store.resume(id)
                    assertEquals(JobRunner.Result.Done, runner(store).run(id))
                }
                assertEquals(HlsJobPhase.DONE, store.statusOf(id)!!.phase)
            }
        }
        assertEquals("one item per job", 25, gallery.published)
        assertEquals(0, gallery.pending)
    }
}
