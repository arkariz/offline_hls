package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The encrypted local HLS form: at-rest encryption, resume, and the loopback server. */
class EncryptedHlsTest {
    private val segmentCount = 10
    private val mediaSequence = 300
    private val segments = List(segmentCount) { i ->
        Random(2000L + i).let { r -> ByteArray(188 * 260 + i * 188).also(r::nextBytes) }
    }
    private val reference = segments.fold(ByteArray(0)) { a, b -> a + b }

    /** Reversible, and the wrapped form does not contain the key. */
    private class FakeWrapper : KeyWrapper {
        override fun wrap(key: ByteArray) = byteArrayOf(0x7f) + ByteArray(key.size) { (key[it].toInt() xor 0xa5).toByte() }
        override fun unwrap(wrapped: ByteArray) = ByteArray(wrapped.size - 1) { (wrapped[it + 1].toInt() xor 0xa5).toByte() }
    }

    private lateinit var origin: FaultInjectingServer
    private lateinit var root: File
    private lateinit var assets: AssetStore
    private var now = 1_000_000L
    private val wrapper = FakeWrapper()
    private val servers = ArrayList<LoopbackServer>()

    @Before
    fun setUp() {
        origin = FaultInjectingServer(segments, mediaSequence)
        root = kotlin.io.path.createTempDirectory("enc").toFile()
        assets = AssetStore(File(root, "assets"), wrapper) { now }
    }

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
        origin.stop()
        root.deleteRecursively()
    }

    private fun downloader(lookAhead: Int = 4) =
        HlsDownloader(allowLocalHttp = true, backoffMs = longArrayOf(0, 0, 0), sleep = { }, lookAhead = lookAhead)

    private fun newStore() = JobStore(File(root, "jobs"))

    private fun runner(store: JobStore) = JobRunner(store, downloader(), outputFor = { outputFor(it, wrapper) { now } })

    private fun begin(store: JobStore, url: String = origin.playlistUrl(), expiresInMs: Long? = null) =
        store.begin(JobSpec("a1", url, emptyMap(), assets.dir("a1").path, JobKind.ENCRYPTED_HLS, expiresInMs))

    private fun save(expiresInMs: Long? = null): JobStore {
        val store = newStore()
        begin(store, expiresInMs = expiresInMs)
        assertEquals(JobRunner.Result.Done, runBlocking { runner(store).run("a1") })
        assertEquals(HlsJobPhase.DONE, store.statusOf("a1")?.phase)
        return store
    }

    private fun decrypt(data: ByteArray, key: ByteArray, sequence: Long): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").also {
            it.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(EncryptedHlsOutput.ivFor(sequence)))
        }.doFinal(data)

    private fun allFiles(dir: File) = dir.walkTopDown().filter { it.isFile }.toList()

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun get(url: String): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            val code = c.responseCode
            code to (if (code == 200) c.inputStream.readBytes() else ByteArray(0))
        } finally {
            c.disconnect()
        }
    }

    /** Raw request line, so nothing normalizes the path on the way. Returns the status code. */
    private fun raw(port: Int, requestLine: String): Int = Socket("127.0.0.1", port).use { s ->
        s.getOutputStream().write("$requestLine\r\nHost: x\r\n\r\n".toByteArray())
        s.getOutputStream().flush()
        s.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
    }

    private fun serve(): LoopbackServer = LoopbackServer(assets) { now }.also { servers += it }

    // 1
    @Test(timeout = 60_000)
    fun everyStoredSegmentDecryptsToTheSourceSegment() {
        save()
        val asset = assets.get("a1")!!
        val key = assets.contentKey(asset)
        assertEquals(16, key.size)
        assertEquals(segmentCount, asset.sizes.size)
        for (i in 0 until segmentCount) {
            val stored = AssetStore.segmentFile(assets.dir("a1"), i).readBytes()
            assertEquals(asset.sizes[i], stored.size.toLong())
            assertArrayEquals("segment $i", segments[i], decrypt(stored, key, mediaSequence + i.toLong()))
        }
    }

    // 2
    @Test(timeout = 60_000)
    fun servedPlaylistParsesWithKeySegmentsDurationsAndSequence() {
        save()
        val url = serve().urlFor("a1")
        val (code, body) = get(url)
        assertEquals(200, code)
        val text = String(body)
        assertTrue(text, text.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n"))
        assertFalse("no IV attribute", text.contains("IV="))
        assertTrue(text.contains("#EXT-X-VERSION:3") && text.contains("#EXT-X-ENDLIST"))
        val media = HlsPlaylist.parse(text, url) as HlsParsed.Media
        assertEquals(segmentCount, media.segments.size)
        assertEquals(mediaSequence.toLong(), media.segments.first().sequence)
        media.segments.forEachIndexed { i, s ->
            assertEquals(2.0, s.duration, 1e-6)
            assertEquals(url.substringBeforeLast('/') + "/key", s.key!!.uri)
            assertEquals(url.substringBeforeLast('/') + "/seg-$i.ts", s.uri)
            assertNull(s.key.iv)
        }
    }

    // 3
    @Test(timeout = 60_000)
    fun nothingOnDiskHoldsPlaintextOrTheRawKey() {
        val store = save()
        val key = assets.contentKey(assets.get("a1")!!)
        val files = allFiles(root)
        assertTrue(files.any { it.name == "seg-0.ts.enc" })
        for (f in files) {
            val bytes = f.readBytes()
            segments.forEachIndexed { i, seg ->
                assertEquals("${f.name} holds the start of segment $i", -1, indexOf(bytes, seg.copyOf(188)))
            }
            assertEquals("${f.name} holds the content key", -1, indexOf(bytes, key))
        }
        assertEquals(listOf("status.json"), store.dir("a1").list()!!.toList())
        assertTrue(files.none { it.name.endsWith(".tmp") })
    }

    // 4
    @Test(timeout = 60_000)
    fun sourceToLoopbackToDecryptedBytesEqualsReference() {
        origin.plan(4, FaultInjectingServer.Fault.DropMidBody(0.5))
        save()
        val url = serve().urlFor("a1")
        val base = url.substringBeforeLast('/')
        val media = HlsPlaylist.parse(String(get(url).second), url) as HlsParsed.Media
        val (keyCode, key) = get(media.segments[0].key!!.uri)
        assertEquals(200, keyCode)
        val out = media.segments.fold(ByteArray(0)) { acc, s ->
            val (c, enc) = get(s.uri)
            assertEquals(200, c)
            acc + decrypt(enc, key, s.sequence)
        }
        assertArrayEquals(reference, out)
        assertTrue(base.startsWith("http://127.0.0.1:"))
    }

    // 5
    @Test(timeout = 60_000)
    fun serverRefusesWrongTokenTraversalAndOtherMethods() {
        save()
        val srv = serve()
        val url = srv.urlFor("a1")
        assertTrue(srv.address.isLoopbackAddress)
        assertEquals(200, get(url).first)

        val port = srv.port
        val token = url.removePrefix("http://127.0.0.1:$port/").substringBefore('/')
        val key = JobStore.keyOf("a1")
        val wrong = "0".repeat(32).takeIf { it != token } ?: "1".repeat(32)
        assertEquals(404, get(url.replace(token, wrong)).first)
        assertEquals(404, get("http://127.0.0.1:$port/$token/${JobStore.keyOf("nope")}/index.m3u8").first)

        for (path in listOf(
            "/$token/../x",
            "/$token/$key/../index.m3u8",
            "/$token/$key/seg-0.ts/../../..",
            "/$token/%2e%2e/$key/index.m3u8",
            "/$token/$key/%2e%2e/index.m3u8",
            "/$token/$key%2fseg-0.ts",
            "/$token/$key/seg-0%2fts",
            "/$token/$key/..%2f$key/key",
            "/$token/$key/seg-0.ts.enc",
            "/$token/$key/asset.json",
            "/$token/$key/progress.json",
            "/",
        )) {
            assertEquals(path, 404, raw(port, "GET $path HTTP/1.1"))
        }
        for (method in listOf("POST", "PUT", "DELETE", "HEAD")) {
            assertEquals(method, 405, raw(port, "$method /$token/$key/index.m3u8 HTTP/1.1"))
        }
        // The key is not cacheable.
        val c = URL("http://127.0.0.1:$port/$token/$key/key").openConnection() as HttpURLConnection
        assertEquals("no-store", c.getHeaderField("Cache-Control"))
        assertEquals("application/octet-stream", c.contentType)
        c.disconnect()

        srv.stop()
        assertFalse(srv.isRunning)
        // Not a bare connect: on Linux CI the freed ephemeral port can be taken by
        // another socket (or self-connect), so a connection alone proves nothing.
        // What matters is that the stopped server no longer serves the asset.
        val served = try {
            get(url).first == 200
        } catch (e: IOException) {
            false
        }
        assertFalse("a stopped server must not serve the asset", served)
    }

    @Test(timeout = 60_000)
    fun tokenDiffersBetweenServerSessions() {
        save()
        val a = serve()
        val b = serve()
        assertNotEquals(a.urlFor("a1").substringAfter("${a.port}/").substringBefore('/'), b.urlFor("a1").substringAfter("${b.port}/").substringBefore('/'))
    }

    @Test(timeout = 60_000)
    fun expiredAssetAnswers410AndIsDeleted() {
        save(expiresInMs = 5_000)
        val srv = serve()
        val url = srv.urlFor("a1")
        assertEquals(AssetState.READY, assets.state("a1"))
        assertEquals(200, get(url).first)
        assertEquals(now + 5_000, assets.get("a1")!!.expiresAt)
        now += 5_000
        assertEquals(AssetState.EXPIRED, assets.state("a1"))
        assertEquals(410, get(url).first)
        // Only the marker is left: no segments, no wrapped key.
        assertEquals(listOf(AssetStore.EXPIRED_FILE), assets.dir("a1").list()!!.toList())
        assertEquals(AssetState.EXPIRED, assets.state("a1"))
        assertTrue(assets.list().none { it.id == "a1" })
        // A player that retries (ExoPlayer does) still gets 410, not 404.
        assertEquals(410, get(url).first)
        assertEquals(410, get(url.replace("index.m3u8", "seg-0.ts")).first)
        // removeAsset clears the marker; then the id is unknown.
        assets.remove("a1")
        assertEquals(AssetState.MISSING, assets.state("a1"))
        assertEquals(404, get(url).first)
    }

    @Test(timeout = 60_000)
    fun expiringFromPlaybackUrlLeavesTheSameMarker() {
        save(expiresInMs = 5_000)
        now += 5_000
        assertEquals(AssetState.EXPIRED, assets.state("a1"))
        assets.expire("a1")
        assets.expire("a1") // idempotent: playbackUrl may be called again
        assertEquals(AssetState.EXPIRED, assets.state("a1"))
        assertEquals(410, get(serve().urlFor("a1")).first)
    }

    @Test(timeout = 60_000)
    fun savingAgainReplacesTheMarker() {
        save(expiresInMs = 5_000)
        now += 5_000
        assets.expire("a1")
        assets.remove("a1") // what saveEncrypted does for a finished or unknown job
        save()
        assertEquals(AssetState.READY, assets.state("a1"))
        assertEquals(200, get(serve().urlFor("a1")).first)
    }

    @Test(timeout = 60_000)
    fun incompleteAssetIsNotServedOrListed() {
        val store = newStore()
        begin(store)
        // A failed job leaves a directory without asset.json.
        origin.plan(3, FaultInjectingServer.Fault.ExpireSignature)
        val r = runBlocking { runner(store).run("a1") }
        assertEquals(JobRunner.Result.Failed("url_expired"), r)
        assertEquals(AssetState.INCOMPLETE, assets.state("a1"))
        assertTrue(assets.list().isEmpty())
        assertEquals(404, get(serve().urlFor("a1")).first)
    }

    // 6
    @Test(timeout = 60_000)
    fun killedMidDownloadResumesWithoutRefetchOrPlaintext() {
        origin.bytesPerSecond = 250_000
        val store1 = newStore()
        begin(store1)
        runBlocking {
            val run = launch(Dispatchers.Default) { runner(store1).run("a1") }
            while (File(assets.dir("a1"), "progress.json").let { !it.isFile || it.readText().count { c -> c == '[' } < 4 }) Thread.sleep(5)
            run.cancel()
            run.join()
        }
        val committed = (org.json.JSONObject(File(assets.dir("a1"), "progress.json").readText()).getJSONArray("segments")).length()
        assertTrue("committed $committed", committed in 3 until segmentCount)
        // No plaintext in the asset directory at the kill, and no complete asset.
        for (f in allFiles(assets.dir("a1"))) {
            segments.forEach { assertEquals(f.name, -1, indexOf(f.readBytes(), it.copyOf(188))) }
        }
        assertFalse(File(assets.dir("a1"), "asset.json").exists())

        // What a killed process leaves: status still "downloading", a torn commit, an orphaned temp.
        File(store1.dir("a1"), "status.json").writeText(
            JobStore.statusToJson(store1.statusOf("a1")!!.copy(phase = HlsJobPhase.DOWNLOADING)).toString(),
        )
        File(assets.dir("a1"), "seg-$committed.ts.enc").writeBytes(ByteArray(33) { 9 })
        File(assets.dir("a1"), "seg-${committed + 1}.ts.enc.tmp").writeBytes(ByteArray(10))

        origin.bytesPerSecond = null
        val store2 = newStore()
        assertEquals(HlsJobPhase.DOWNLOADING, store2.statusOf("a1")?.phase)
        assertEquals(JobRunner.Result.Done, runBlocking { runner(store2).run("a1") })

        val asset = assets.get("a1")!!
        val key = assets.contentKey(asset)
        val out = (0 until segmentCount).fold(ByteArray(0)) { acc, i ->
            acc + decrypt(AssetStore.segmentFile(assets.dir("a1"), i).readBytes(), key, mediaSequence + i.toLong())
        }
        assertArrayEquals(reference, out)
        for (i in 0 until committed) assertEquals("segment $i", 1, origin.requestCount(origin.segmentPath(i)))
        for (f in allFiles(root)) {
            segments.forEach { assertEquals(f.name, -1, indexOf(f.readBytes(), it.copyOf(188))) }
        }
    }

    // 7
    @Test(timeout = 60_000)
    fun fmp4PlaylistIsUnsupportedInEncryptedMode() {
        val fmp4 = MiniServer { ex ->
            val body = ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"init.mp4\"\n" +
                "#EXTINF:2.0,\ns0.m4s\n#EXT-X-ENDLIST\n").toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
        }
        try {
            val store = newStore()
            begin(store, url = "http://127.0.0.1:${fmp4.port}/p.m3u8")
            val r = runBlocking { runner(store).run("a1") }
            assertEquals(JobRunner.Result.Failed("unsupported_protocol"), r)
            assertEquals(AssetState.INCOMPLETE, assets.state("a1"))
        } finally {
            fmp4.stop()
        }
    }
}
