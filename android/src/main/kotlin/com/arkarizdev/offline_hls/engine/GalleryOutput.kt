package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Where in the shared media collection a job is saved. */
data class GalleryTarget(val relativePath: String, val displayName: String)

/** The media collection; MediaStore on a device ([MediaStoreGallery]), a fake in tests. */
interface Gallery {
    enum class State { MISSING, PENDING, PUBLISHED }

    /**
     * Creates a pending item and returns its URI. The collection may change
     * [displayName] when it is taken. [token] marks the item for [find].
     */
    fun insertPending(audio: Boolean, token: String, displayName: String, relativePath: String): String

    /** The app's own pending items marked with [token]. */
    fun find(audio: Boolean, token: String): List<String>
    fun state(uri: String): State
    fun write(uri: String, block: (FileDescriptor) -> Unit)

    /** Makes the item visible. */
    fun publish(uri: String)

    /** Safe for an item that is already gone. */
    fun delete(uri: String)
}

/**
 * The note a job keeps about its gallery item, written before the item exists.
 * With it a later process can always tell a finished item (use it) from a
 * half-written one (delete it).
 */
internal class GalleryJournal(private val file: File) {
    class Entry(val audio: Boolean, val token: String, val uri: String?, val target: GalleryTarget)

    fun read(): Entry? = try {
        if (!file.isFile) {
            null
        } else {
            val j = JSONObject(file.readText())
            Entry(
                j.getBoolean("audio"), j.getString("token"), if (j.isNull("uri")) null else j.getString("uri"),
                GalleryTarget(j.getString("path"), j.getString("name")),
            )
        }
    } catch (e: Exception) {
        null
    }

    fun write(e: Entry) = JobStore.writeAtomic(
        file,
        JSONObject().put("audio", e.audio).put("token", e.token).put("uri", e.uri ?: JSONObject.NULL)
            .put("path", e.target.relativePath).put("name", e.target.displayName).toString(),
    )

    fun clear() {
        file.delete()
    }

    /** Settles what an earlier run left: returns the URI of a published item, or null after deleting a pending one. */
    fun settle(gallery: Gallery): String? {
        val e = read() ?: return null.also { clear() }
        val uris = e.uri?.let { listOf(it) } ?: gallery.find(e.audio, e.token)
        for (u in uris) {
            when (gallery.state(u)) {
                Gallery.State.PUBLISHED -> return u
                Gallery.State.PENDING -> gallery.delete(u)
                Gallery.State.MISSING -> Unit
            }
        }
        clear()
        return null
    }

    companion object {
        const val FILE = "gallery.json"

        /** Deletes the unfinished items of jobs that were removed or replaced; finished items stay. */
        fun sweep(orphans: File, gallery: Gallery) {
            orphans.listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
                try {
                    val j = GalleryJournal(f)
                    if (j.settle(gallery) != null) j.clear()
                } catch (e: Exception) {
                    // Kept for the next sweep.
                }
            }
        }
    }
}

/** Remuxes straight into a pending gallery item and publishes it. */
internal class GalleryOutput(
    private val target: GalleryTarget,
    private val media: MediaSource,
    private val gallery: Gallery,
    private val remux: (RemuxPlan, MuxTarget, Job) -> Unit = Mp4Remuxer::remux,
) : JobOutput {
    override fun sink(workDir: File): SegmentSink = media.sink(workDir)

    override suspend fun finish(workDir: File, job: Job): String = finish(workDir, job) {
        it()
        true
    }

    /**
     * [whileCurrent] runs its block only while this run owns the job, and lets
     * no pause or remove in between; it returns false when the run was
     * superseded.
     */
    suspend fun finish(workDir: File, job: Job, whileCurrent: (() -> Unit) -> Boolean): String = withContext(Dispatchers.IO) {
        val journal = GalleryJournal(File(workDir, GalleryJournal.FILE))
        val old = journal.read()
        val sameTarget = old?.target == target && old.audio == media.audioOnly
        saving { journal.settle(gallery) }?.let {
            if (sameTarget) return@withContext it
            journal.clear()
        }
        val plan = media.plan(workDir)
        val ext = if (plan.audioOnly) ".m4a" else ".mp4"
        val name = if (target.displayName.endsWith(ext, ignoreCase = true)) target.displayName else target.displayName + ext
        // Finds the item again if the process dies before its URI is recorded.
        val token = "offline_hls-" + UUID.randomUUID()
        val entry = { uri: String? -> GalleryJournal.Entry(plan.audioOnly, token, uri, target) }
        var uri: String? = null
        try {
            val mine = saving {
                whileCurrent {
                    journal.write(entry(null))
                    uri = gallery.insertPending(plan.audioOnly, token, name, target.relativePath)
                    journal.write(entry(uri))
                }
            }
            if (!mine) throw SupersededException()
            val item = checkNotNull(uri)
            saving { gallery.write(item) { fd -> remux(plan, MuxTarget.Descriptor(fd), job) } }
            if (!saving { whileCurrent { publish(item) } }) throw SupersededException()
            item
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                try {
                    // Without a URI this looks the item up by its token. A failure keeps the note for later.
                    uri?.let { gallery.delete(it) }
                    if (workDir.isDirectory) journal.settle(gallery)
                } catch (_: Exception) {
                }
            }
            throw t
        }
    }

    private fun publish(item: String) {
        try {
            gallery.publish(item)
        } catch (e: Exception) {
            // The change may have been made even though the call failed.
            if (gallery.state(item) != Gallery.State.PUBLISHED) throw e
        }
    }

    /** Everything the media collection throws becomes `no_space` or `save_failed`. */
    private inline fun <T> saving(block: () -> T): T = try {
        block()
    } catch (e: DownloadException) {
        throw e
    } catch (e: MuxException) {
        throw if (isNoSpace(e)) DownloadException("no_space") else e
    } catch (e: IOException) {
        throw DownloadException(if (isNoSpace(e)) "no_space" else "save_failed")
    } catch (e: SecurityException) {
        throw DownloadException("save_failed")
    } catch (e: IllegalArgumentException) {
        throw DownloadException("save_failed")
    }
}
