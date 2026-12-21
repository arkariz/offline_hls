package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.HlsJobStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Runs one job from the [JobStore] to its end. Everything the WorkManager
 * worker does that is not Android-specific lives here, so it can be tested on
 * the JVM, including the process-death path: a fresh runner over a fresh
 * [JobStore] on the same directory continues where the old one stopped.
 */
class JobRunner(
    private val store: JobStore,
    private val downloader: HlsDownloader,
    private val outputFor: (JobSpec) -> JobOutput,
    /** The phase an idle job shows (queued, or waitingNetwork without a network). */
    private val idlePhase: () -> HlsJobPhase = { HlsJobPhase.QUEUED },
    private val usableSpace: (File) -> Long = { it.usableSpace },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onProgress: (HlsJobStatus) -> Unit = {},
) {
    sealed interface Result {
        /** Finished, or nothing to do. */
        data object Done : Result

        /** Superseded by pause, remove, or a newer run. */
        data object Superseded : Result

        /** Retry budget spent but the job may still be rescheduled. */
        data object Retry : Result

        /** Stopped because the network in use is not allowed; run again when another one is there. */
        data object NetworkNotAllowed : Result
        data class Failed(val code: String) : Result
    }

    /**
     * Runs job [id] if it is active. [mayRetry]: whether a network failure may
     * return [Result.Retry] instead of failing the job.
     */
    suspend fun run(id: String, mayRetry: Boolean = false): Result {
        val token = store.claim(id) ?: return Result.Done
        val spec = store.readSpec(id) ?: return Result.Done
        val run = Run(id, token, spec)
        return try {
            run.execute()
            Result.Done
        } catch (e: SupersededException) {
            Result.Superseded
        } catch (e: CancellationException) {
            // Paused or removed: the generation is already bumped, so requeue() writes nothing.
            // Stopped by the system: back to the queue (or waiting for a network).
            run.requeue()
            throw e
        } catch (e: NetworkNotAllowedException) {
            if (run.requeue()) Result.NetworkNotAllowed else Result.Superseded
        } catch (e: RetriesExhaustedException) {
            if (mayRetry) {
                run.requeue()
                Result.Retry
            } else {
                run.fail("network")
            }
        } catch (e: DownloadException) {
            run.fail(e.code)
        } catch (e: MuxException) {
            run.fail("mux_failed")
        } catch (e: Exception) {
            run.fail(if (e is IOException && isNoSpace(e)) "no_space" else "internal")
        }
    }

    private inner class Run(val id: String, val token: Long, val spec: JobSpec) {
        private val workDir = store.dir(id)
        private val output = outputFor(spec)
        private val audioDir = JobStore.audioDir(workDir)

        // Per playlist: the main one, then the separate audio. Both report from their own thread.
        private val bytes = LongArray(if (spec.audioUrl == null) 1 else 2)
        private val estimates = arrayOfNulls<Long>(bytes.size)
        private var lastEmit = 0L
        private var lastPersist = 0L

        private fun status(phase: HlsJobPhase, error: String? = null, outputPath: String? = null) =
            HlsJobStatus(
                id, phase, bytes.sum(), total(), total() != null && phase == HlsJobPhase.DOWNLOADING, error,
                outputPath = outputPath.takeIf { spec.gallery == null },
                outputUri = outputPath.takeIf { spec.gallery != null },
            )

        /** Known once every playlist has an estimate. */
        private fun total(): Long? = if (estimates.any { it == null }) null else estimates.sumOf { it ?: 0L }

        /** False when another run owns the job. */
        fun requeue(): Boolean {
            if (!store.isCurrent(id, token)) return false
            return try {
                store.write(id, token, status(idlePhase()), persist = true)
            } catch (_: Exception) {
                true
            }
        }

        fun fail(code: String): Result {
            if (!store.write(id, token, status(HlsJobPhase.FAILED, code), persist = true)) return Result.Superseded
            return Result.Failed(code)
        }

        private fun write(st: HlsJobStatus, persist: Boolean) {
            if (!store.write(id, token, st, persist)) throw SupersededException()
        }

        private fun phase(p: HlsJobPhase) {
            val now = clockMs()
            lastEmit = now
            lastPersist = now
            write(status(p), persist = true)
        }

        private fun progress() {
            val now = clockMs()
            if (now - lastEmit < 500) return
            lastEmit = now
            val persist = now - lastPersist >= 5_000
            if (persist) lastPersist = now
            val st = status(HlsJobPhase.DOWNLOADING)
            write(st, persist)
            onProgress(st)
        }

        suspend fun execute() {
            val sinks = listOfNotNull(
                output.sink(workDir),
                spec.audioUrl?.let { ConcatFileSink(File(audioDir, JobStore.STREAM_FILE), refusePackedAudio = true) },
            )
            sinks.forEachIndexed { i, s -> bytes[i] = s.length() }
            phase(HlsJobPhase.DOWNLOADING)
            val audioUrl = spec.audioUrl
            if (audioUrl == null) {
                fetch(0, spec.url, spec.headers, workDir, sinks[0], null)
            } else {
                // Together, so that neither URL expires while waiting for the other playlist.
                coroutineScope {
                    launch { fetch(0, spec.url, spec.headers, workDir, sinks[0], VIDEO_CONNECTIONS) }
                    launch { fetch(1, audioUrl, spec.audioHeaders, audioDir, sinks[1], AUDIO_CONNECTIONS) }
                }
            }
            phase(HlsJobPhase.MUXING)
            val job = currentCoroutineContext().job
            val path = if (output is GalleryOutput) {
                if (usableSpace(workDir) < bytes.sum() + RESERVE_BYTES) throw DownloadException("no_space")
                output.finish(workDir, job) { store.whileCurrent(id, token, it) }
            } else {
                output.finish(workDir, job)
            }
            write(status(HlsJobPhase.DONE, outputPath = path), persist = true)
            store.finish(id, token)
        }

        private suspend fun fetch(i: Int, url: String, headers: Map<String, String>, dir: File, sink: SegmentSink, connections: Int?) {
            val checkSpace = { _: Long ->
                // The remux needs about as much room again as the stream.
                if (usableSpace(workDir) < synchronized(bytes) { bytes.sum() } + RESERVE_BYTES) throw DownloadException("no_space")
            }
            val onProgress = { p: HlsDownloader.Progress ->
                synchronized(bytes) {
                    bytes[i] = p.bytes
                    estimates[i] = p.estimate()
                    if (!store.isCurrent(id, token)) throw SupersededException()
                    progress()
                }
            }
            val len = if (connections == null) {
                downloader.download(url, headers, dir, sink, checkSpace = checkSpace, onProgress = onProgress)
            } else {
                downloader.download(url, headers, dir, sink, connections, checkSpace, onProgress)
            }
            synchronized(bytes) {
                bytes[i] = len
                estimates[i] = len
            }
        }
    }

    private companion object {
        // Together as many as a job with one playlist uses.
        const val VIDEO_CONNECTIONS = 3
        const val AUDIO_CONNECTIONS = 1
    }
}
