package com.arkarizdev.offline_hls.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Downloads an HLS VOD stream and hands its init segment and media segments, in
 * order and decrypted, to a [SegmentSink]. Pure JVM.
 *
 * Up to [lookAhead] segments are fetched at once into temporary files in the
 * work directory and committed to the sink strictly in order. Progress is
 * recorded after every commit, so a new process continues at the next segment.
 */
class HlsDownloader(
    allowLocalHttp: Boolean = false,
    private val backoffMs: LongArray = longArrayOf(1_000, 3_000, 9_000),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    connectTimeoutMs: Int = 15_000,
    readTimeoutMs: Int = 30_000,
    private val lookAhead: Int = 4,
    /** Asked before every request; false makes the download stop with [NetworkNotAllowedException]. */
    private val requestAllowed: () -> Boolean = { true },
) {
    private val http = HttpSupport(allowLocalHttp, connectTimeoutMs, readTimeoutMs)

    class Progress(
        val bytes: Long,
        val segmentsDone: Int,
        val segmentCount: Int,
        val durationDone: Double,
        val totalDuration: Double,
    ) {
        /** Estimated final size; null until 3 segments are done. */
        fun estimate(): Long? {
            if (segmentsDone < MIN_SEGMENTS_FOR_ESTIMATE || durationDone <= 0.0) return null
            return maxOf(bytes, (bytes / durationDone * totalDuration).toLong())
        }
    }

    private class State(
        val segmentCount: Int,
        val totalDuration: Double,
        val nextIndex: Int,
        val bytes: Long,
        val urlHash: String,
        val firstSha: String?,
        /** Byte offsets where a period starts, except the first; null in a state written before 0.3.0. */
        val periods: List<Long>?,
    ) {
        fun toJson(): String = JSONObject()
            .put("segmentCount", segmentCount)
            .put("totalDuration", totalDuration)
            .put("nextIndex", nextIndex)
            .put("bytes", bytes)
            .put("playlistUrlHash", urlHash)
            .put("firstSegmentSha256", firstSha ?: JSONObject.NULL)
            .put("periods", periods?.let { JSONArray(it) } ?: JSONObject.NULL)
            .toString()

        companion object {
            fun read(f: File): State? = try {
                if (!f.isFile) {
                    null
                } else {
                    val j = JSONObject(f.readText())
                    State(
                        j.getInt("segmentCount"), j.getDouble("totalDuration"), j.getInt("nextIndex"),
                        j.getLong("bytes"), j.getString("playlistUrlHash"),
                        if (j.isNull("firstSegmentSha256")) null else j.getString("firstSegmentSha256"),
                        if (j.isNull("periods")) null else j.getJSONArray("periods").let { a -> List(a.length()) { a.getLong(it) } },
                    )
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    private class Fetched(val file: File, val size: Long, val sha: String)

    /**
     * Downloads into [sink], resuming from the state file in [workDir], and
     * returns the final length of the sink. [workDir] must belong to this
     * download alone. [checkSpace] receives the bytes committed so far and may
     * throw `no_space`; [onProgress] is called after every segment.
     * [connections]: how many segments to fetch at the same time.
     */
    suspend fun download(
        url: String,
        headers: Map<String, String>,
        workDir: File,
        sink: SegmentSink,
        connections: Int = lookAhead,
        checkSpace: (Long) -> Unit = {},
        onProgress: (Progress) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        val s = Session(url, headers, workDir, sink, connections, checkSpace, onProgress)
        try {
            s.run()
        } finally {
            // All children have stopped here (coroutineScope waits for them).
            s.cleanTemps()
        }
    }

    private inner class Session(
        val url: String,
        val headers: Map<String, String>,
        val workDir: File,
        val sink: SegmentSink,
        val connections: Int,
        val checkSpace: (Long) -> Unit,
        val onProgress: (Progress) -> Unit,
    ) {
        private val stateFile = File(workDir, STATE_FILE)
        private val urlHash = sha256Hex(url.toByteArray())
        private val originHost = java.net.URL(url).host
        private val keys = ConcurrentHashMap<String, ByteArray>()
        private val keyLock = Mutex()

        private fun tmp(name: String) = File(workDir, "hls-$name.tmp")

        fun cleanTemps() {
            workDir.listFiles { f -> f.name.startsWith("hls-") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
        }

        suspend fun run(): Long {
            cleanTemps()
            val saved = State.read(stateFile)
            // Already complete for the same URL: no network needed.
            if (saved != null && saved.urlHash == urlHash && saved.nextIndex == saved.segmentCount &&
                saved.segmentCount > 0 && sink.length() == saved.bytes &&
                (saved.periods != null || !sink.needsPeriods)
            ) {
                return saved.bytes
            }
            val media = loadMedia()
            if (media.map != null && !sink.acceptsInitSegment) {
                throw DownloadException("unsupported_protocol", "init segment (fMP4) not supported by this output")
            }
            sink.onPlaylist(media)
            var st = resumeState(saved, media)
            val n = media.segments.size
            val job = coroutineContext.job
            val prefix = DoubleArray(n + 1)
            for (i in 0 until n) prefix[i + 1] = prefix[i] + media.segments[i].duration

            if (st.nextIndex == 0 && st.bytes == 0L && media.map != null) {
                val m = media.map
                val f = fetchWithRetry(m.uri, m.offset, m.length, null, null, tmp("init"))
                checkSpace(0)
                st = commit(st, f, SegmentSink.INIT_INDEX, 0, job, first = false)
            }
            coroutineScope {
                val window = ArrayDeque<Pair<Int, Deferred<Fetched>>>()
                var next = st.nextIndex
                while (st.nextIndex < n) {
                    while (window.size < connections && next < n) {
                        val i = next++
                        window.addLast(i to async { fetchSegment(media.segments[i], tmp("seg-$i")) })
                    }
                    val (i, d) = window.removeFirst()
                    val f = d.await()
                    checkSpace(st.bytes)
                    st = commit(st, f, i, i + 1, job, first = i == 0, newPeriod = i > 0 && media.segments[i].discontinuity)
                    onProgress(
                        Progress(
                            st.bytes, i + 1, n,
                            prefix[i + 1], st.totalDuration,
                        ),
                    )
                }
            }
            return sink.length()
        }

        /** Commits [f] to the sink, then records the new state. */
        private fun commit(st: State, f: Fetched, index: Int, nextIndex: Int, job: Job, first: Boolean, newPeriod: Boolean = false): State {
            // A torn commit from a dead process: drop it before adding more.
            if (sink.length() != st.bytes) sink.rollbackTo(st.bytes)
            try {
                sink.commit(index, f.file, f.size) { job.ensureActive() }
            } finally {
                f.file.delete()
            }
            val ns = State(
                st.segmentCount, st.totalDuration, nextIndex, st.bytes + f.size, st.urlHash,
                if (first) f.sha else st.firstSha,
                if (newPeriod) st.periods.orEmpty() + st.bytes else st.periods,
            )
            writeState(ns)
            return ns
        }

        private fun writeState(st: State) {
            val t = File(stateFile.parentFile, stateFile.name + ".tmp")
            t.writeText(st.toJson())
            Files.move(t.toPath(), stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        /** Continues from the old state only when the content is certainly the same; otherwise starts from zero. */
        private suspend fun resumeState(saved: State?, media: HlsParsed.Media): State {
            val n = media.segments.size
            val dur = media.totalDuration
            val fresh = State(n, dur, 0, 0, urlHash, null, emptyList())
            fun restart(): State {
                sink.rollbackTo(0)
                stateFile.delete()
                return fresh
            }
            if (saved == null || saved.segmentCount != n || Math.abs(saved.totalDuration - dur) > 0.5 ||
                saved.nextIndex !in 0..n || saved.bytes < 0 || sink.length() < saved.bytes
            ) {
                return restart()
            }
            // Written before periods were recorded: where they start is unknown once one was passed.
            val passed = (1 until saved.nextIndex).any { media.segments[it].discontinuity }
            if (saved.periods == null && sink.needsPeriods && passed) return restart()
            if (saved.urlHash != urlHash) {
                // New URL (e.g. a fresh signature): make sure the first segment is
                // identical so two renditions are never mixed.
                if (saved.nextIndex == 0 || saved.firstSha == null) return restart()
                val probe = fetchSegment(media.segments[0], tmp("probe"))
                probe.file.delete()
                if (probe.sha != saved.firstSha) return restart()
            }
            if (sink.length() > saved.bytes) sink.rollbackTo(saved.bytes)
            val st = State(n, dur, saved.nextIndex, saved.bytes, urlHash, saved.firstSha, saved.periods.orEmpty())
            if (saved.urlHash != urlHash || saved.periods == null) writeState(st)
            return st
        }

        // --- network ---

        private suspend fun <T> retrying(block: suspend () -> T): T {
            var failures = 0
            while (true) {
                coroutineContext.ensureActive()
                if (!requestAllowed()) throw NetworkNotAllowedException()
                try {
                    return block()
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    if (e is DownloadException) throw e
                    if (e !is IOException) throw e
                    if (isNoSpace(e)) throw DownloadException("no_space")
                    failures++
                    if (failures > backoffMs.size) throw RetriesExhaustedException(e)
                    sleep(backoffMs[failures - 1])
                }
            }
        }

        private fun checkCode(code: Int) {
            when {
                code == 401 || code == 403 || code == 404 || code == 410 -> throw DownloadException("url_expired")
                code == 429 || code in 500..599 -> throw IOException("http $code")
            }
        }

        private suspend fun loadMedia(): HlsParsed.Media {
            var target = url
            for (level in 0..1) {
                val (text, finalUrl) = retrying { http.guarded(true) { holder, job -> readPlaylist(target, holder, job) } }
                when (val p = HlsPlaylist.parse(text, finalUrl)) {
                    is HlsParsed.Media -> return p
                    is HlsParsed.Master -> {
                        if (level == 1) throw DownloadException("unexpected_content", "nested master")
                        target = p.bestUri
                    }
                }
            }
            throw DownloadException("unexpected_content")
        }

        private fun readPlaylist(target: String, holder: AtomicReference<HttpURLConnection?>, job: Job): Pair<String, String> {
            val conn = http.open(target, headers, null, holder, job, originHost)
            val code = conn.responseCode
            checkCode(code)
            // The playlist content type is not judged: it is often text/plain.
            if (code != 200) throw DownloadException("network", "http $code")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { ins ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    job.ensureActive()
                    val r = ins.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    if (out.size() > MAX_PLAYLIST) throw DownloadException("unexpected_content", "playlist too large")
                }
            }
            return String(out.toByteArray(), Charsets.UTF_8) to conn.url.toString()
        }

        private suspend fun keyFor(uri: String): ByteArray {
            keys[uri]?.let { return it }
            return keyLock.withLock {
                keys[uri] ?: retrying {
                    http.guarded(true) { holder, job ->
                        val conn = http.open(uri, headers, null, holder, job, originHost)
                        val code = conn.responseCode
                        checkCode(code)
                        if (code != 200) throw DownloadException("network", "http $code")
                        val out = ByteArrayOutputStream()
                        conn.inputStream.use { ins ->
                            val buf = ByteArray(256)
                            while (true) {
                                val r = ins.read(buf)
                                if (r < 0) break
                                out.write(buf, 0, r)
                                if (out.size() > 1024) throw DownloadException("unexpected_content", "key too large")
                            }
                        }
                        if (out.size() != 16) throw DownloadException("unexpected_content", "key size")
                        out.toByteArray()
                    }
                }.also { keys[uri] = it }
            }
        }

        private suspend fun fetchSegment(seg: HlsSegment, dest: File): Fetched {
            val key = seg.key?.let { keyFor(it.uri) }
            return fetchWithRetry(seg.uri, seg.offset, seg.length, key, seg.iv(), dest)
        }

        private suspend fun fetchWithRetry(
            uri: String,
            offset: Long?,
            length: Long?,
            key: ByteArray?,
            iv: ByteArray?,
            dest: File,
        ): Fetched = retrying {
            http.guarded(true) { holder, job -> blockingFetch(uri, offset, length, key, iv, dest, holder, job) }
        }

        private fun blockingFetch(
            uri: String,
            offset: Long?,
            length: Long?,
            key: ByteArray?,
            iv: ByteArray?,
            dest: File,
            holder: AtomicReference<HttpURLConnection?>,
            job: Job,
        ): Fetched {
            val start = offset ?: 0L
            val range = length?.let { "bytes=$start-${start + it - 1}" }
            val conn = http.open(uri, headers, range, holder, job, originHost)
            val code = conn.responseCode
            checkCode(code)
            if (code != 200 && code != 206) throw DownloadException("network", "http $code")
            val ct = conn.contentType?.lowercase()?.trim()
            if (ct != null && ct.startsWith("text/html")) throw DownloadException("unexpected_content")
            val cl = conn.contentLengthLong
            // The server ignored Range: skip the leading bytes.
            var toSkip = if (range != null && code == 200) start else 0L
            val limit = length ?: Long.MAX_VALUE
            val cipher = key?.let {
                Cipher.getInstance("AES/CBC/PKCS5Padding")
                    .also { c -> c.init(Cipher.DECRYPT_MODE, SecretKeySpec(it, "AES"), IvParameterSpec(iv)) }
            }
            val md = MessageDigest.getInstance("SHA-256")
            var raw = 0L
            var written = 0L
            val buf = ByteArray(64 * 1024)
            FileOutputStream(dest, false).use { out ->
                fun emit(b: ByteArray?, n: Int) {
                    if (b == null || n <= 0) return
                    md.update(b, 0, n)
                    out.write(b, 0, n)
                    written += n
                }
                conn.inputStream.use { ins ->
                    while (toSkip > 0) {
                        val r = ins.read(buf, 0, minOf(buf.size.toLong(), toSkip).toInt())
                        if (r < 0) break
                        toSkip -= r
                    }
                    if (toSkip > 0) throw IOException("short body")
                    while (raw < limit) {
                        job.ensureActive()
                        val r = ins.read(buf, 0, minOf(buf.size.toLong(), limit - raw).toInt())
                        if (r < 0) break
                        raw += r
                        if (cipher == null) {
                            emit(buf, r)
                        } else {
                            val plain = cipher.update(buf, 0, r)
                            emit(plain, plain?.size ?: 0)
                        }
                    }
                }
                if (raw == 0L) throw IOException("empty segment")
                if (length != null && raw != length) throw IOException("short body")
                if (length == null && code == 200 && cl >= 0 && raw != cl) throw IOException("short body")
                if (cipher != null) {
                    if (raw % 16 != 0L) throw IOException("bad ciphertext length")
                    val tail = try {
                        cipher.doFinal()
                    } catch (e: GeneralSecurityException) {
                        throw IOException("decrypt failed")
                    }
                    emit(tail, tail?.size ?: 0)
                }
            }
            return Fetched(dest, written, md.digest().toHex())
        }
    }

    companion object {
        private const val STATE_FILE = "hls-state.json"

        /** Byte offsets in the stream downloaded into [workDir] where each period starts; the first is 0. */
        fun periods(workDir: File): List<Long> = listOf(0L) + State.read(File(workDir, STATE_FILE))?.periods.orEmpty()

        private const val MAX_PLAYLIST = 5 * 1024 * 1024
        const val MIN_SEGMENTS_FOR_ESTIMATE = 3

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
        private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()
    }
}
