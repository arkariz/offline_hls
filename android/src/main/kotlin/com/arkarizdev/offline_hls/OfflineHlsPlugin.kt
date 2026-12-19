package com.arkarizdev.offline_hls

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.arkarizdev.offline_hls.engine.DownloadWorker
import com.arkarizdev.offline_hls.engine.EngineRuntime
import com.arkarizdev.offline_hls.engine.JobEvents
import com.arkarizdev.offline_hls.engine.JobSpec
import com.arkarizdev.offline_hls.engine.JobStore
import com.arkarizdev.offline_hls.engine.NetworkProbe
import io.flutter.embedding.engine.plugins.FlutterPlugin
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow

/** Flutter entry point: implements the Pigeon host API on top of WorkManager and the [JobStore]. */
class OfflineHlsPlugin : FlutterPlugin, OfflineHlsHostApi {
    private var app: Context? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        app = binding.applicationContext
        OfflineHlsHostApi.setUp(binding.binaryMessenger, this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        OfflineHlsHostApi.setUp(binding.binaryMessenger, null)
        app = null
    }

    private val context: Context get() = checkNotNull(app) { "plugin is not attached to an engine" }
    private val store: JobStore get() = EngineRuntime.store(context)
    private val wm: WorkManager get() = WorkManager.getInstance(context)

    private fun workName(id: String) = "offline-hls-" + JobStore.keyOf(id)
    private fun tagOf(id: String) = "job-" + JobStore.keyOf(id)

    /** Some unfinished WorkManager work exists for [id]. A failed query counts as "exists". */
    private fun isLive(id: String): Boolean = try {
        wm.getWorkInfosForUniqueWork(workName(id)).get(2, TimeUnit.SECONDS).any { !it.state.isFinished }
    } catch (e: Exception) {
        true
    }

    private fun enqueue(id: String) {
        val req = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag(tagOf(id))
            .build()
        wm.enqueueUniqueWork(workName(id), ExistingWorkPolicy.REPLACE, req)
    }

    override fun exportMp4(id: String, url: String, headers: Map<String, String>, outputPath: String) = store.withLock {
        val st = store.statusOf(id)
        if (st != null && st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        store.begin(JobSpec(id, url, headers, outputPath), NetworkProbe.idlePhase(context))
        enqueue(id)
    }

    override fun pause(id: String) = store.withLock {
        // Bump the generation first, then cancel the work: late writes are rejected.
        store.pause(id)
        wm.cancelUniqueWork(workName(id))
        Unit
    }

    override fun resume(id: String, newUrl: String?) = store.withLock {
        val st = store.statusOf(id) ?: return@withLock
        // A job that is already running keeps its URL; the new one applies on the next run.
        if (st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        if (store.resume(id, NetworkProbe.idlePhase(context), newUrl) != null) enqueue(id)
    }

    override fun remove(id: String) = store.withLock {
        store.remove(id)
        wm.cancelUniqueWork(workName(id))
        Unit
    }

    override fun jobs(): List<HlsJobStatus> {
        val all = store.listStatuses()
        if (all.none { it.phase in JobStore.ACTIVE }) return all
        val live: Set<String>? = try {
            wm.getWorkInfosByTag(TAG).get(2, TimeUnit.SECONDS)
                .filter { !it.state.isFinished }
                .flatMap { it.tags }
                .toSet()
        } catch (e: Exception) {
            null
        }
        if (live == null) return all
        // A job that claims to be running without any WorkManager work behind it is dead.
        return all.map {
            if (it.phase in JobStore.ACTIVE && tagOf(it.id) !in live) it.copy(phase = HlsJobPhase.FAILED, errorCode = "internal") else it
        }
    }

    override fun statusStream(): Flow<HlsJobStatus> = JobEvents.updates

    private companion object {
        const val TAG = "offline-hls"
    }
}
