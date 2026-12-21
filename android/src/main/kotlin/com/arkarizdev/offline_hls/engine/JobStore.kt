package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.HlsJobStatus
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** What a job produces. */
enum class JobKind {
    /** One MP4 file at [JobSpec.outputPath]. */
    MP4,

    /** An encrypted local HLS asset in the directory [JobSpec.outputPath]. */
    ENCRYPTED_HLS,
}

/** What a job was asked to do. Persisted, so a new process can pick it up. */
data class JobSpec(
    val id: String,
    val url: String,
    val headers: Map<String, String>,
    val outputPath: String,
    val kind: JobKind = JobKind.MP4,
    /** Lifetime of an encrypted asset, counted from completion; null for no expiry. */
    val expiresInMs: Long? = null,
    /** Keep only the audio track. */
    val audioOnly: Boolean = false,
    /** Media playlist of a separate audio track. */
    val audioUrl: String? = null,
    val audioHeaders: Map<String, String> = emptyMap(),
    /** Save to the gallery instead of [outputPath], which is empty then. */
    val gallery: GalleryTarget? = null,
    /** Shown in notifications; null for the file name. */
    val title: String? = null,
)

/**
 * Job storage under [root]/<sha256(id)>/. All mutations are serialized by one
 * lock. Every owner (worker) carries a generation token; pause, remove, begin,
 * resume and claim bump the generation, so a late write from an old worker is
 * rejected.
 *
 * A job directory holds `spec.json`, `status.json`, the downloaded stream and
 * the downloader's own resume state. It doubles as the work directory of the
 * download.
 */
class JobStore(val root: File, private val sink: (HlsJobStatus) -> Unit = {}) {
    private val lock = Any()
    private val gens = ConcurrentHashMap<String, Long>()
    private val latest = HashMap<String, HlsJobStatus>()

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    fun dir(id: String): File = File(root, keyOf(id))

    /** The downloaded, decrypted stream while the job runs. */
    fun streamFile(id: String): File = File(dir(id), STREAM_FILE)
    private fun journalFile(id: String) = File(dir(id), GalleryJournal.FILE)

    /** Notes about gallery items whose job is gone. */
    val orphans: File = File(root.absoluteFile.parentFile, root.name + "_orphans")
    private fun specFile(id: String) = File(dir(id), "spec.json")
    private fun statusFile(id: String) = File(dir(id), "status.json")

    private fun bump(id: String): Long = gens.merge(id, 1L) { a, b -> a + b }!!

    fun isCurrent(id: String, token: Long): Boolean = gens[id] == token

    // --- reads ---

    fun statusOf(id: String): HlsJobStatus? = synchronized(lock) { latest[id] ?: readStatus(statusFile(id)) }

    fun listStatuses(): List<HlsJobStatus> = synchronized(lock) {
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        dirs.mapNotNull { d ->
            readStatus(File(d, "status.json"))?.also { st ->
                // The process can die between `done` and finish(): do not leave the URL and segments behind.
                if (st.phase == HlsJobPhase.DONE) d.listFiles { f -> f.name != "status.json" }?.forEach { it.deleteRecursively() }
            }
        }
            .map { latest[it.id] ?: it }
    }

    fun readSpec(id: String): JobSpec? = synchronized(lock) {
        try {
            val f = specFile(id)
            if (f.isFile) specFromJson(JSONObject(f.readText())) else null
        } catch (e: Exception) {
            null
        }
    }

    // --- mutations from the API (no token) ---

    /**
     * Replaces the spec and sets the status to [phase] (queued or waitingNetwork).
     * Segments of an earlier run stay; the downloader decides whether they are
     * still valid for the new URL.
     */
    fun begin(spec: JobSpec, phase: HlsJobPhase = HlsJobPhase.QUEUED): HlsJobStatus = synchronized(lock) {
        val id = spec.id
        dir(id).mkdirs()
        bump(id)
        if (spec.gallery == null || GalleryJournal(journalFile(id)).read()?.target != spec.gallery) disown(id)
        if (spec.audioUrl == null) audioDir(dir(id)).deleteRecursively()
        writeAtomic(specFile(id), specToJson(spec).toString())
        val st = fresh(id, phase)
        put(id, st, persist = true)
        st
    }

    /** Pauses; true when the status changed. */
    fun pause(id: String): Boolean = synchronized(lock) {
        bump(id)
        val st = statusOf(id) ?: return false
        if (st.phase !in ACTIVE) return false
        // Progress numbers are throttled; when pausing use the real size.
        put(id, st.copy(phase = HlsJobPhase.PAUSED, receivedBytes = existingBytes(id), errorCode = null), persist = true)
        true
    }

    /**
     * Sets [phase] with the stored spec, optionally with a new URL; null when
     * there is no spec. Also used to enqueue again.
     */
    fun resume(id: String, phase: HlsJobPhase = HlsJobPhase.QUEUED, newUrl: String? = null, newAudioUrl: String? = null): HlsJobStatus? = synchronized(lock) {
        val spec = readSpec(id) ?: return null
        bump(id)
        val renewed = spec.copy(url = newUrl ?: spec.url, audioUrl = spec.audioUrl?.let { newAudioUrl ?: it })
        if (renewed != spec) writeAtomic(specFile(id), specToJson(renewed).toString())
        val st = fresh(id, phase)
        put(id, st, persist = true)
        st
    }

    /**
     * Sets every waiting job (queued or waitingNetwork) to [phase], the idle
     * phase for the current network. Does not bump the generation: a worker
     * that has just claimed the job keeps it. Returns how many changed.
     */
    fun refreshIdle(phase: HlsJobPhase): Int = synchronized(lock) {
        require(phase in IDLE) { "not an idle phase: $phase" }
        var changed = 0
        for (st in listStatuses()) {
            if (st.phase in IDLE && st.phase != phase) {
                put(st.id, st.copy(phase = phase), persist = true)
                changed++
            }
        }
        changed
    }

    /**
     * Takes every waiting or downloading job from its worker, for a new run
     * under other conditions, and returns the ids. Paused jobs stay paused and
     * a job that is already muxing keeps running.
     */
    fun restartDownloads(phase: HlsJobPhase): List<String> = synchronized(lock) {
        listStatuses().filter { it.phase in ACTIVE && it.phase != HlsJobPhase.MUXING }
            .mapNotNull { st -> st.id.takeIf { resume(it, phase) != null } }
    }

    /** Deletes everything without emitting. */
    fun remove(id: String) = synchronized(lock) {
        bump(id)
        latest.remove(id)
        disown(id)
        dir(id).deleteRecursively()
        Unit
    }

    /**
     * Moves the note about a gallery item out of the job, so the item can be
     * settled later ([GalleryJournal.sweep]) even if the process dies now.
     */
    private fun disown(id: String) {
        val f = journalFile(id)
        if (!f.isFile) return
        orphans.mkdirs()
        Files.move(f.toPath(), File(orphans, "${keyOf(id)}-${System.nanoTime()}.json").toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    // --- mutations from the worker (with token) ---

    /** The worker takes ownership; null when it has nothing to run. */
    fun claim(id: String): Long? = synchronized(lock) {
        val st = statusOf(id) ?: return null
        if (st.phase !in ACTIVE || !specFile(id).isFile) return null
        bump(id)
    }

    fun write(id: String, token: Long, status: HlsJobStatus, persist: Boolean): Boolean =
        synchronized(lock) {
            if (!alive(id, token)) return false
            put(id, status, persist)
            true
        }

    /** Runs [block] only while [token] owns the job; nothing can take the job over in between. */
    fun whileCurrent(id: String, token: Long, block: () -> Unit): Boolean = synchronized(lock) {
        if (!alive(id, token)) return false
        block()
        true
    }

    /** After done: only status.json stays. */
    fun finish(id: String, token: Long): Boolean = synchronized(lock) {
        if (!alive(id, token)) return false
        dir(id).listFiles { f -> f.name != "status.json" }?.forEach { it.deleteRecursively() }
        true
    }

    // --- internal ---

    private fun alive(id: String, token: Long) = gens[id] == token && dir(id).isDirectory

    private fun fresh(id: String, phase: HlsJobPhase) =
        HlsJobStatus(id, phase, existingBytes(id), null, false, null, null)

    private fun put(id: String, st: HlsJobStatus, persist: Boolean) {
        latest[id] = st
        if (persist) writeAtomic(statusFile(id), statusToJson(st).toString())
        sink(st)
    }

    private fun existingBytes(id: String): Long = listOf(streamFile(id), File(audioDir(dir(id)), STREAM_FILE)).sumOf { if (it.isFile) it.length() else 0L }

    private fun readStatus(f: File): HlsJobStatus? = try {
        if (f.isFile) statusFromJson(JSONObject(f.readText())) else null
    } catch (e: Exception) {
        null
    }

    companion object {
        const val STREAM_FILE = "stream.bin"

        /** Work directory of the separate audio playlist. */
        fun audioDir(jobDir: File) = File(jobDir, "audio")

        /** Phases of a job that waits for a worker. */
        val IDLE = setOf(HlsJobPhase.QUEUED, HlsJobPhase.WAITING_NETWORK)
        val ACTIVE = setOf(HlsJobPhase.QUEUED, HlsJobPhase.WAITING_NETWORK, HlsJobPhase.DOWNLOADING, HlsJobPhase.MUXING)

        fun keyOf(id: String): String =
            MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        internal fun writeAtomic(target: File, text: String) {
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                tmp.delete()
                throw e
            }
        }

        fun statusToJson(s: HlsJobStatus): JSONObject = JSONObject()
            .put("id", s.id)
            .put("phase", s.phase.name)
            .put("received", s.receivedBytes)
            .put("total", s.totalBytes ?: JSONObject.NULL)
            .put("estimate", s.totalIsEstimate)
            .put("error", s.errorCode ?: JSONObject.NULL)
            .put("output", s.outputPath ?: JSONObject.NULL)
            .put("outputUri", s.outputUri ?: JSONObject.NULL)

        fun statusFromJson(j: JSONObject): HlsJobStatus = HlsJobStatus(
            id = j.getString("id"),
            phase = HlsJobPhase.valueOf(j.getString("phase")),
            receivedBytes = j.getLong("received"),
            totalBytes = if (j.isNull("total")) null else j.getLong("total"),
            totalIsEstimate = j.optBoolean("estimate", false),
            errorCode = if (j.isNull("error")) null else j.getString("error"),
            outputPath = if (j.isNull("output")) null else j.getString("output"),
            outputUri = if (j.isNull("outputUri")) null else j.getString("outputUri"),
        )

        fun specToJson(s: JobSpec): JSONObject = JSONObject()
            .put("id", s.id)
            .put("url", s.url)
            .put("headers", JSONObject(s.headers))
            .put("outputPath", s.outputPath)
            .put("kind", s.kind.name)
            .put("expiresInMs", s.expiresInMs ?: JSONObject.NULL)
            .put("media", if (s.audioOnly) "audio" else "video")
            .put("audioUrl", s.audioUrl ?: JSONObject.NULL)
            .put("audioHeaders", JSONObject(s.audioHeaders))
            .put("gallery", s.gallery?.let { JSONObject().put("path", it.relativePath).put("name", it.displayName) } ?: JSONObject.NULL)
            .put("title", s.title ?: JSONObject.NULL)

        /** Fields added after 0.2.0 may be missing: such a job is a plain video export. */
        fun specFromJson(j: JSONObject): JobSpec {
            fun headers(key: String) = j.optJSONObject(key)?.let { h -> h.keys().asSequence().associateWith { h.getString(it) } }.orEmpty()
            return JobSpec(
                id = j.getString("id"),
                url = j.getString("url"),
                headers = headers("headers"),
                outputPath = j.getString("outputPath"),
                kind = if (j.has("kind")) JobKind.valueOf(j.getString("kind")) else JobKind.MP4,
                expiresInMs = if (j.isNull("expiresInMs")) null else j.getLong("expiresInMs"),
                audioOnly = j.optString("media") == "audio",
                audioUrl = if (j.isNull("audioUrl")) null else j.getString("audioUrl"),
                audioHeaders = headers("audioHeaders"),
                gallery = j.optJSONObject("gallery")?.let { GalleryTarget(it.getString("path"), it.getString("name")) },
                title = if (j.isNull("title")) null else j.getString("title"),
            )
        }
    }
}
