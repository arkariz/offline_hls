package com.arkarizdev.offline_hls

import android.content.Context
import com.arkarizdev.offline_hls.engine.AssetState
import com.arkarizdev.offline_hls.engine.AssetStore
import com.arkarizdev.offline_hls.engine.EnginePrefs
import com.arkarizdev.offline_hls.engine.EngineRuntime
import com.arkarizdev.offline_hls.engine.GalleryJournal
import com.arkarizdev.offline_hls.engine.GalleryTarget
import com.arkarizdev.offline_hls.engine.JobEvents
import com.arkarizdev.offline_hls.engine.NetworkWatcher
import com.arkarizdev.offline_hls.engine.JobKind
import com.arkarizdev.offline_hls.engine.JobSpec
import com.arkarizdev.offline_hls.engine.JobStore
import com.arkarizdev.offline_hls.engine.LoopbackProxySelector
import com.arkarizdev.offline_hls.engine.LoopbackServer
import com.arkarizdev.offline_hls.engine.MediaStoreGallery
import com.arkarizdev.offline_hls.engine.NetworkProbe
import com.arkarizdev.offline_hls.engine.WorkScheduler
import io.flutter.embedding.engine.plugins.FlutterPlugin
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.Flow

/** Flutter entry point: implements the Pigeon host API on top of WorkManager and the [JobStore]. */
class OfflineHlsPlugin : FlutterPlugin, OfflineHlsHostApi {
    private var app: Context? = null
    private var watcher: NetworkWatcher? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        app = binding.applicationContext
        OfflineHlsHostApi.setUp(binding.binaryMessenger, this)
        // While the app runs, waiting jobs show queued or waitingNetwork as the network changes.
        watcher = NetworkWatcher(binding.applicationContext) { store.refreshIdle(it) }.also { it.start() }
        val ctx = binding.applicationContext
        background.execute { WorkScheduler(ctx).reconcile(EngineRuntime.store(ctx)) }
        sweepGallery()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        OfflineHlsHostApi.setUp(binding.binaryMessenger, null)
        watcher?.stop()
        watcher = null
        stopPlayback()
        app = null
    }

    private val context: Context get() = checkNotNull(app) { "plugin is not attached to an engine" }
    private val store: JobStore get() = EngineRuntime.store(context)
    private val assetStore: AssetStore get() = EngineRuntime.assets(context)
    private var server: LoopbackServer? = null
    private val work: WorkScheduler get() = WorkScheduler(context)

    private fun isLive(id: String) = work.isLive(id)
    private fun enqueue(id: String) = work.enqueue(id)

    /** Deletes gallery items left half-written by jobs that are gone. MediaStore can be slow, so not on the main thread. */
    private fun sweepGallery() {
        val ctx = context
        background.execute { GalleryJournal.sweep(EngineRuntime.store(ctx).orphans, MediaStoreGallery(ctx)) }
    }

    override fun exportMp4(id: String, url: String, headers: Map<String, String>, outputPath: String) = store.withLock {
        val st = store.statusOf(id)
        if (st != null && st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        store.begin(JobSpec(id, url, headers, outputPath), NetworkProbe.idlePhase(context))
        enqueue(id)
    }

    override fun export(request: HlsExportRequest) = store.withLock {
        val id = request.id
        val st = store.statusOf(id)
        if (st != null && st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        val path = request.galleryPath
        val name = request.galleryName
        val spec = JobSpec(
            id, request.url, request.headers, request.outputPath.orEmpty(),
            audioOnly = request.audioOnly,
            audioUrl = request.audioUrl,
            audioHeaders = request.audioHeaders.orEmpty(),
            gallery = if (path != null && name != null) GalleryTarget(path, name) else null,
            title = request.notificationTitle,
        )
        store.begin(spec, NetworkProbe.idlePhase(context))
        enqueue(id)
        sweepGallery()
    }

    override fun saveEncrypted(id: String, url: String, headers: Map<String, String>, expiresInMs: Long?) = store.withLock {
        val st = store.statusOf(id)
        if (st != null && st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        // A job that is not running and is started again starts over: a new content key, no old segments.
        // (A paused or failed job continues through resume() instead.)
        if (st == null || st.phase == HlsJobPhase.DONE) assetStore.remove(id)
        val spec = JobSpec(id, url, headers, assetStore.dir(id).path, JobKind.ENCRYPTED_HLS, expiresInMs)
        store.begin(spec, NetworkProbe.idlePhase(context))
        enqueue(id)
    }

    override fun pause(id: String) = store.withLock {
        // Bump the generation first, then cancel the work: late writes are rejected.
        store.pause(id)
        work.cancel(id)
        Unit
    }

    override fun resume(id: String, newUrl: String?) = resumeExport(id, newUrl, null)

    override fun resumeExport(id: String, newUrl: String?, newAudioUrl: String?) = store.withLock {
        val st = store.statusOf(id) ?: return@withLock
        // A job that is already running keeps its URL; the new one applies on the next run.
        if (st.phase in JobStore.ACTIVE && isLive(id)) return@withLock
        if (store.resume(id, NetworkProbe.idlePhase(context), newUrl, newAudioUrl) != null) enqueue(id)
    }

    override fun remove(id: String) = store.withLock {
        val kind = store.readSpec(id)?.kind
        store.remove(id)
        work.cancel(id)
        // A finished asset stays (use removeAsset); a half-downloaded one has no use without its job.
        if (kind == JobKind.ENCRYPTED_HLS && assetStore.state(id) == AssetState.INCOMPLETE) assetStore.remove(id)
        sweepGallery()
    }

    @Synchronized
    override fun playbackUrl(id: String): String {
        when (assetStore.state(id)) {
            AssetState.MISSING -> throw FlutterError("asset_not_found", "No asset with id '$id'.", null)
            AssetState.INCOMPLETE -> throw FlutterError("asset_incomplete", "Asset '$id' is still downloading or failed.", null)
            AssetState.EXPIRED -> {
                assetStore.expire(id)
                throw FlutterError("asset_expired", "Asset '$id' has expired and was deleted.", null)
            }
            AssetState.READY -> Unit
        }
        LoopbackProxySelector.install()
        val s = server?.takeIf { it.isRunning } ?: LoopbackServer(assetStore).also { server = it }
        return s.urlFor(id)
    }

    @Synchronized
    override fun stopPlayback() {
        server?.stop()
        server = null
    }

    override fun assets(): List<OfflineAssetInfo> = assetStore.list().map {
        OfflineAssetInfo(id = it.id, createdAt = it.createdAt, sizeBytes = it.sizeBytes, isExpired = assetStore.isExpired(it), expiresAt = it.expiresAt)
    }

    override fun removeAsset(id: String) = store.withLock {
        store.remove(id)
        work.cancel(id)
        assetStore.remove(id)
        sweepGallery()
    }

    override fun jobs(): List<HlsJobStatus> {
        val all = store.listStatuses()
        if (all.none { it.phase in JobStore.ACTIVE }) return all
        val live = work.liveTags()
        if (live == null) return all
        // A job that claims to be running without any WorkManager work behind it is dead.
        return all.map {
            if (it.phase in JobStore.ACTIVE && work.tagOf(it.id) !in live) it.copy(phase = HlsJobPhase.FAILED, errorCode = "internal") else it
        }
    }

    override fun statusStream(): Flow<HlsJobStatus> = JobEvents.updates

    override fun setUnmeteredOnly(enabled: Boolean) = store.withLock {
        if (EnginePrefs.isUnmeteredOnly(context) == enabled) return@withLock
        EnginePrefs.setUnmeteredOnly(context, enabled)
        work.applyConstraint(store)
    }

    override fun isUnmeteredOnly(): Boolean = EnginePrefs.isUnmeteredOnly(context)

    private companion object {
        val background: ExecutorService = Executors.newSingleThreadExecutor()
    }
}
