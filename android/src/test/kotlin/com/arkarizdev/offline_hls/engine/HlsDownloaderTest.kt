package com.arkarizdev.offline_hls.engine

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class HlsDownloaderTest {
    private lateinit var server: MiniServer
    private lateinit var dir: File
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private val reqPaths = CopyOnWriteArrayList<String>()
    private val active = AtomicInteger()
    private val maxActive = AtomicInteger()

    private val n = 12
    private fun segBytes(tag: Int, i: Int) = ByteArray(150 + i * 13) { (tag * 31 + i * 7 + it).toByte() }
    private var tag = 1
    private val segs get() = List(n) { segBytes(tag, it) }
    private fun expected(parts: List<ByteArray>) = parts.fold(ByteArray(0)) { a, b -> a + b }

    private var playlist: () -> String = { pl(n) }
    private var onSegment: (Ex, Int) -> Unit = { ex, i -> serve(ex, segs[i]) }
    private var custom: (Ex, String) -> Boolean = { _, _ -> false }

    private val url get() = "http://127.0.0.1:${server.port}/pl.m3u8"
    private val part get() = File(dir, "stream.bin")

    @Before
    fun setUp() {
        dir = kotlin.io.path.createTempDirectory("hls").toFile()
        server = MiniServer { ex ->
            val path = ex.path.substringBefore('?')
            hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            reqPaths += path
            val a = active.incrementAndGet()
            maxActive.updateAndGet { maxOf(it, a) }
            try {
                when {
                    custom(ex, path) -> {}
                    path == "/pl.m3u8" -> serve(ex, playlist().toByteArray(), "text/plain")
                    path.startsWith("/s") && path.endsWith(".ts") ->
                        onSegment(ex, path.removePrefix("/s").removeSuffix(".ts").toInt())
                    else -> {
                        ex.sendResponseHeaders(404, -1)
                    }
                }
            } finally {
                active.decrementAndGet()
            }
        }
    }

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    private fun dl(look: Int = 4, local: Boolean = true) = HlsDownloader(
        allowLocalHttp = local, backoffMs = longArrayOf(0, 0, 0), sleep = { }, lookAhead = look,
    )

    private fun pl(count: Int, head: String = "", name: (Int) -> String = { "s$it.ts" }) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n").append(head)
        for (i in 0 until count) append("#EXTINF:2.000,\n").append(name(i)).append('\n')
        append("#EXT-X-ENDLIST\n")
    }

    private fun serve(ex: Ex, body: ByteArray, type: String = "video/mp2t") {
        ex.addHeader("Content-Type", type)
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.write(body)
    }

    private fun hit(p: String) = hits[p]?.get() ?: 0
    private fun temps() = dir.listFiles { f -> f.name.endsWith(".tmp") }!!.toList()

    private suspend fun run(u: String = url, d: HlsDownloader = dl(), onProgress: (HlsDownloader.Progress) -> Unit = {}) =
        d.download(u, emptyMap(), dir, ConcatFileSink(part), onProgress = onProgress)

    @Test
    fun assemblesInOrderWhenCompletionIsOutOfOrder() = runTest {
        onSegment = { ex, i ->
            Thread.sleep(((n - i) * 15).toLong())
            serve(ex, segs[i])
        }
        val seen = CopyOnWriteArrayList<Long>()
        val len = run(onProgress = { seen += it.bytes })
        val all = expected(segs)
        assertEquals(all.size.toLong(), len)
        assertArrayEquals(all, part.readBytes())
        assertEquals(n, seen.size)
        assertEquals(seen.sorted(), seen.toList())
        assertTrue(temps().isEmpty())
    }

    @Test
    fun lookAheadNeverExceedsFour() = runTest {
        onSegment = { ex, i ->
            Thread.sleep(40)
            serve(ex, segs[i])
        }
        run()
        assertTrue("max ${maxActive.get()}", maxActive.get() <= 4)
        assertTrue("max ${maxActive.get()}", maxActive.get() >= 2)
        assertArrayEquals(expected(segs), part.readBytes())
    }

    @Test
    fun initSegmentComesFirstAndRelativeUrisFollowRedirect() = runTest {
        custom = { ex, p ->
            when (p) {
                "/pl.m3u8" -> {
                    ex.addHeader("Location", "/dir/real.m3u8")
                    ex.sendResponseHeaders(302, -1)
                    true
                }
                "/dir/real.m3u8" -> {
                    serve(ex, pl(3, "#EXT-X-MAP:URI=\"init.bin\"\n") { "seg$it.bin" }.toByteArray(), "application/vnd.apple.mpegurl")
                    true
                }
                "/dir/init.bin" -> {
                    serve(ex, byteArrayOf(9, 9, 9), "video/mp4")
                    true
                }
                else -> if (p.startsWith("/dir/seg")) {
                    serve(ex, byteArrayOf(p[8].code.toByte()), "video/mp4")
                    true
                } else {
                    false
                }
            }
        }
        run()
        assertArrayEquals(byteArrayOf(9, 9, 9, '0'.code.toByte(), '1'.code.toByte(), '2'.code.toByte()), part.readBytes())
    }

    @Test
    fun masterPlaylistUsesHighestBandwidthOnly() = runTest {
        custom = { ex, p ->
            when (p) {
                "/pl.m3u8" -> {
                    serve(
                        ex,
                        ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900\nhigh.m3u8\n").toByteArray(),
                        "text/plain",
                    )
                    true
                }
                "/high.m3u8" -> {
                    serve(ex, pl(2).toByteArray(), "text/plain")
                    true
                }
                else -> false
            }
        }
        run()
        assertEquals(0, hit("/low.m3u8"))
        assertEquals(1, hit("/high.m3u8"))
        assertArrayEquals(expected(segs.take(2)), part.readBytes())
    }

    @Test
    fun byteRangeSegmentsAreRequestedWithRange() = runTest {
        val blob = ByteArray(600) { it.toByte() }
        custom = { ex, p ->
            when (p) {
                "/pl.m3u8" -> {
                    serve(
                        ex,
                        ("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\n#EXT-X-BYTERANGE:200@100\nb.bin\n" +
                            "#EXTINF:2,\n#EXT-X-BYTERANGE:150\nb.bin\n#EXT-X-ENDLIST\n").toByteArray(),
                        "text/plain",
                    )
                    true
                }
                "/b.bin" -> {
                    val m = Regex("bytes=(\\d+)-(\\d+)").matchEntire(ex.header("range")!!)!!
                    val a = m.groupValues[1].toInt()
                    val b = m.groupValues[2].toInt()
                    ex.addHeader("Content-Type", "video/mp4")
                    ex.addHeader("Content-Range", "bytes $a-$b/600")
                    ex.sendResponseHeaders(206, (b - a + 1).toLong())
                    ex.responseBody.write(blob, a, b - a + 1)
                    true
                }
                else -> false
            }
        }
        run()
        assertArrayEquals(blob.copyOfRange(100, 450), part.readBytes())
    }

    @Test
    fun resumeAfterCancelContinuesWithoutRefetching() = runBlocking {
        val stallFrom = AtomicInteger(6)
        onSegment = { ex, i ->
            if (i >= stallFrom.get()) Thread.sleep(5000)
            serve(ex, segs[i])
        }
        val done = AtomicInteger()
        val job = launch(Dispatchers.Default) { run(onProgress = { done.set(it.segmentsDone) }) }
        while (done.get() < 4) Thread.sleep(5)
        val t0 = System.nanoTime()
        job.cancel()
        job.join()
        assertTrue("cancel took ${(System.nanoTime() - t0) / 1_000_000}ms", (System.nanoTime() - t0) / 1_000_000 < 2000)
        assertTrue(temps().isEmpty())
        assertTrue(part.length() > 0)
        val firstRunHits = hit("/s0.ts")

        stallFrom.set(Int.MAX_VALUE)
        val len = run()
        assertEquals(expected(segs).size.toLong(), len)
        assertArrayEquals(expected(segs), part.readBytes())
        assertEquals(firstRunHits, hit("/s0.ts"))
        assertEquals(1, hit("/s1.ts"))
    }

    private suspend fun partialRun(u: String): Long {
        // Runs until a few segments are done, then cancels.
        val done = AtomicInteger()
        val stallFrom = AtomicInteger(6)
        val prev = onSegment
        onSegment = { ex, i ->
            if (i >= stallFrom.get()) Thread.sleep(5000)
            prev(ex, i)
        }
        kotlinx.coroutines.coroutineScope {
            val job = launch(Dispatchers.Default) { run(u, onProgress = { done.set(it.segmentsDone) }) }
            while (done.get() < 4) Thread.sleep(5)
            job.cancel()
            job.join()
        }
        onSegment = prev
        return part.length()
    }

    @Test
    fun changedUrlWithSameContentResumes() = runBlocking {
        val kept = partialRun("$url?sig=1")
        assertTrue(kept > 0)
        val s0 = hit("/s0.ts")
        val len = run("$url?sig=2")
        assertArrayEquals(expected(segs), part.readBytes())
        assertEquals(expected(segs).size.toLong(), len)
        // Only the first segment is fetched again, to compare it.
        assertEquals(s0 + 1, hit("/s0.ts"))
        assertEquals(1, hit("/s1.ts"))
    }

    @Test
    fun changedUrlWithDifferentContentRestartsFromZero() = runBlocking {
        partialRun("$url?sig=1")
        tag = 2
        val len = run("$url?sig=2")
        assertArrayEquals(expected(segs), part.readBytes())
        assertEquals(expected(segs).size.toLong(), len)
        assertTrue(hit("/s1.ts") >= 2)
    }

    @Test
    fun changedSegmentCountRestarts() = runBlocking {
        partialRun(url)
        playlist = { pl(n - 2) }
        run()
        assertArrayEquals(expected(segs.take(n - 2)), part.readBytes())
    }

    @Test
    fun finishedPartWithSameUrlNeedsNoNetwork() = runTest {
        run()
        val before = reqPaths.size
        run()
        assertEquals(before, reqPaths.size)
    }

    @Test
    fun truncatesPartBeyondRecordedBytesOnResume() = runBlocking {
        partialRun(url)
        part.appendBytes(ByteArray(77) { 1 })
        run()
        assertArrayEquals(expected(segs), part.readBytes())
    }

    private fun aes(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").also {
            it.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(data)

    @Test
    fun aes128WithExplicitIv() = runTest {
        val key = ByteArray(16) { (it + 1).toByte() }
        val iv = ByteArray(16) { (200 + it).toByte() }
        val plain = segs
        playlist = {
            pl(
                6,
                "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",IV=0x" + iv.joinToString("") { "%02x".format(it) } + "\n",
            )
        }
        custom = { ex, p ->
            if (p == "/key.bin") {
                serve(ex, key, "application/octet-stream")
                true
            } else {
                false
            }
        }
        onSegment = { ex, i -> serve(ex, aes(plain[i], key, iv)) }
        run()
        assertArrayEquals(expected(plain.take(6)), part.readBytes())
        assertEquals(1, hit("/key.bin"))
    }

    @Test
    fun aes128WithSequenceNumberIv() = runTest {
        val key = ByteArray(16) { (it * 3).toByte() }
        val plain = segs
        playlist = { pl(5, "#EXT-X-MEDIA-SEQUENCE:300\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n") }
        custom = { ex, p ->
            if (p == "/key.bin") {
                serve(ex, key, "application/octet-stream")
                true
            } else {
                false
            }
        }
        onSegment = { ex, i ->
            val iv = ByteArray(16)
            iv[14] = 1
            iv[15] = (44 + i).toByte() // 300 + i
            serve(ex, aes(plain[i], key, iv))
        }
        run()
        assertArrayEquals(expected(plain.take(5)), part.readBytes())
        assertEquals(1, hit("/key.bin"))
    }

    @Test
    fun emptyAndShortBodiesAreRetried() = runTest {
        val tries = AtomicInteger()
        onSegment = { ex, i ->
            if (i == 2) {
                when (tries.getAndIncrement()) {
                    0 -> {
                        ex.addHeader("Content-Type", "video/mp2t")
                        ex.sendResponseHeaders(200, 0)
                    }
                    1 -> {
                        ex.addHeader("Content-Type", "video/mp2t")
                        ex.sendResponseHeaders(200, 500)
                        ex.responseBody.write(ByteArray(50))
                    }
                    else -> serve(ex, segs[i])
                }
            } else {
                serve(ex, segs[i])
            }
        }
        run()
        assertEquals(3, hit("/s2.ts"))
        assertArrayEquals(expected(segs), part.readBytes())
    }

    @Test
    fun retriesExhaustedAfterThreeRetries() = runTest {
        onSegment = { ex, i ->
            if (i == 1) {
                ex.sendResponseHeaders(200, 500)
                ex.responseBody.write(ByteArray(10))
            } else {
                serve(ex, segs[i])
            }
        }
        try {
            run()
            fail()
        } catch (e: RetriesExhaustedException) {
            assertEquals(4, hit("/s1.ts"))
        }
        assertTrue(temps().isEmpty())
    }

    @Test
    fun forbiddenSegmentIsUrlExpired() = runTest {
        onSegment = { ex, i -> if (i == 3) ex.sendResponseHeaders(403, -1) else serve(ex, segs[i]) }
        try {
            run()
            fail()
        } catch (e: DownloadException) {
            assertEquals("url_expired", e.code)
        }
        assertEquals(1, hit("/s3.ts"))
        assertTrue(temps().isEmpty())
    }

    @Test
    fun forbiddenPlaylistIsUrlExpired() = runTest {
        custom = { ex, p ->
            if (p == "/pl.m3u8") {
                ex.sendResponseHeaders(410, -1)
                true
            } else {
                false
            }
        }
        try {
            run()
            fail()
        } catch (e: DownloadException) {
            assertEquals("url_expired", e.code)
        }
    }

    @Test
    fun htmlSegmentIsUnexpectedContent() = runTest {
        onSegment = { ex, i -> if (i == 1) serve(ex, "<html>login</html>".toByteArray(), "text/html; charset=utf-8") else serve(ex, segs[i]) }
        try {
            run()
            fail()
        } catch (e: DownloadException) {
            assertEquals("unexpected_content", e.code)
        }
    }

    @Test
    fun playlistThatIsNotAPlaylistIsUnexpectedContent() = runTest {
        playlist = { "<html>nope</html>" }
        try {
            run()
            fail()
        } catch (e: DownloadException) {
            assertEquals("unexpected_content", e.code)
        }
    }

    @Test
    fun livePlaylistIsUnsupported() = runTest {
        playlist = { pl(3).removeSuffix("#EXT-X-ENDLIST\n") }
        try {
            run()
            fail()
        } catch (e: DownloadException) {
            assertEquals("unsupported_protocol", e.code)
        }
    }

    @Test
    fun httpIsRefusedWithoutLocalAllowance() = runTest {
        try {
            run(d = dl(local = false))
            fail()
        } catch (e: DownloadException) {
            assertEquals("unsupported_protocol", e.code)
        }
        assertTrue(reqPaths.isEmpty())
    }

    @Test
    fun checkSpaceSeesAppendedBytesAndCanAbort() = runTest {
        val seen = CopyOnWriteArrayList<Long>()
        try {
            dl().download(url, emptyMap(), dir, ConcatFileSink(part), checkSpace = {
                seen += it
                if (seen.size == 4) throw DownloadException("no_space")
            })
            fail()
        } catch (e: DownloadException) {
            assertEquals("no_space", e.code)
        }
        assertEquals(0L, seen[0])
        assertEquals(segs[0].size.toLong(), seen[1])
        assertTrue(temps().isEmpty())
    }

    @Test
    fun cancellationStopsAllRequestsPromptly() = runBlocking {
        onSegment = { _, _ -> Thread.sleep(5000) }
        val job = launch(Dispatchers.Default) { run() }
        while (hit("/s0.ts") + hit("/s1.ts") + hit("/s2.ts") + hit("/s3.ts") < 4) Thread.sleep(5)
        val t0 = System.nanoTime()
        job.cancel()
        job.join()
        assertTrue("cancel took ${(System.nanoTime() - t0) / 1_000_000}ms", (System.nanoTime() - t0) / 1_000_000 < 2000)
        val total = reqPaths.size
        Thread.sleep(300)
        assertEquals(total, reqPaths.size)
        assertNull(reqPaths.firstOrNull { it == "/s4.ts" })
        assertTrue(temps().isEmpty())
    }

    @Test
    fun progressEstimateAppearsAfterThreeSegments() {
        fun p(done: Int, bytes: Long) = HlsDownloader.Progress(bytes, done, 10, done * 2.0, 20.0)
        assertNull(p(2, 1000).estimate())
        assertEquals(3333L, p(3, 1000).estimate())
        assertEquals(5000L, p(10, 5000).estimate())
    }
}
