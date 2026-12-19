package com.arkarizdev.offline_hls.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.arkarizdev.offline_hls.HlsJobPhase
import java.io.File

/** WorkManager worker for one job; only the id travels through the input data. */
internal class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        return EngineRuntime.exclusively(id) { work(id) }
    }

    private suspend fun work(id: String): Result {
        val store = EngineRuntime.store(applicationContext)
        val spec = store.readSpec(id) ?: return Result.success()
        val title = File(spec.outputPath).let { if (spec.kind == JobKind.MP4) it.name else spec.id }
        val notifier = Notifier(applicationContext)
        val debuggable = (applicationContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val runner = JobRunner(
            store = store,
            downloader = HlsDownloader(allowLocalHttp = debuggable),
            outputFor = { outputFor(it, EngineRuntime.assets(applicationContext).wrapper) },
            idlePhase = { NetworkProbe.idlePhase(applicationContext) },
            onProgress = { notifier.update(id, title, it.receivedBytes, it.totalBytes) },
        )
        try {
            setForeground(notifier.foregroundInfo(id, title, 0, null))
        } catch (e: Exception) {
            // May not become a foreground service (e.g. started from the background): carry on as plain work.
        }
        return try {
            when (val r = runner.run(id, mayRetry = runAttemptCount < MAX_RUNS - 1)) {
                JobRunner.Result.Done -> {
                    if (store.statusOf(id)?.phase == HlsJobPhase.DONE) notifier.done(id, title)
                    Result.success()
                }
                JobRunner.Result.Superseded -> Result.success()
                JobRunner.Result.Retry -> Result.retry()
                is JobRunner.Result.Failed -> {
                    notifier.failed(id, title)
                    Result.failure()
                }
            }
        } finally {
            notifier.clearProgress(id)
        }
    }

    companion object {
        const val KEY_ID = "id"
        const val MAX_RUNS = 5
    }
}
