package com.arkarizdev.offline_hls.engine

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.arkarizdev.offline_hls.HlsJobPhase
import java.util.concurrent.TimeUnit

/** The WorkManager side of a job: one unique work per job, with the network constraint in force. */
internal class WorkScheduler(context: Context) {
    private val ctx = context.applicationContext
    private val wm: WorkManager get() = WorkManager.getInstance(ctx)

    private fun workName(id: String) = "offline-hls-" + JobStore.keyOf(id)
    fun tagOf(id: String) = "job-" + JobStore.keyOf(id)

    private fun request(id: String, change: OneTimeWorkRequest.Builder.() -> Unit = {}): OneTimeWorkRequest {
        val unmetered = EnginePrefs.isUnmeteredOnly(ctx)
        return OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_ID to id))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (unmetered) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag(tagOf(id))
            .apply { if (unmetered) addTag(TAG_UNMETERED) }
            .apply(change)
            .build()
    }

    fun enqueue(id: String) {
        wm.enqueueUniqueWork(workName(id), ExistingWorkPolicy.REPLACE, request(id))
    }

    /** For a worker that is about to end: its successor starts once the constraint is met. */
    fun enqueueAfterCurrent(id: String) {
        wm.enqueueUniqueWork(workName(id), ExistingWorkPolicy.APPEND_OR_REPLACE, request(id))
    }

    fun cancel(id: String) {
        wm.cancelUniqueWork(workName(id))
    }

    private fun live(id: String): List<WorkInfo> =
        wm.getWorkInfosForUniqueWork(workName(id)).get(2, TimeUnit.SECONDS).filter { !it.state.isFinished }

    /** Some unfinished work exists for [id]. A failed query counts as "exists". */
    fun isLive(id: String): Boolean = try {
        live(id).isNotEmpty()
    } catch (e: Exception) {
        true
    }

    /** Tags of all unfinished work, or null when WorkManager does not answer. */
    fun liveTags(): Set<String>? = try {
        wm.getWorkInfosByTag(TAG).get(2, TimeUnit.SECONDS).filter { !it.state.isFinished }.flatMap { it.tags }.toSet()
    } catch (e: Exception) {
        null
    }

    /**
     * Gives every unfinished job the constraint in force. A download starts a
     * new run, which continues from the stored segments; the old one can write
     * nothing more. A job that is already muxing needs no network and is left
     * running: only a later run of it gets the new constraint.
     */
    fun applyConstraint(store: JobStore) = store.withLock {
        store.restartDownloads(NetworkProbe.idlePhase(ctx)).forEach { enqueue(it) }
        for (st in store.listStatuses()) {
            if (st.phase != HlsJobPhase.MUXING) continue
            try {
                live(st.id).forEach { info -> wm.updateWork(request(st.id) { setId(info.id) }) }
            } catch (e: Exception) {
                // Checked again at the next start of the app.
            }
        }
    }

    /**
     * Repairs work left with another constraint than the one in force: the
     * process died between storing the setting and applying it.
     */
    fun reconcile(store: JobStore) = store.withLock {
        val unmetered = EnginePrefs.isUnmeteredOnly(ctx)
        val stale = store.listStatuses().filter { it.phase in JobStore.ACTIVE }.any { st ->
            try {
                live(st.id).any { (TAG_UNMETERED in it.tags) != unmetered }
            } catch (e: Exception) {
                false
            }
        }
        if (stale) applyConstraint(store)
    }

    companion object {
        const val TAG = "offline-hls"
        private const val TAG_UNMETERED = "offline-hls-unmetered"
    }
}
