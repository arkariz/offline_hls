package com.arkarizdev.offline_hls.engine

import com.arkarizdev.offline_hls.HlsJobPhase
import com.arkarizdev.offline_hls.HlsJobStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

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
        data class Failed(val code: String) : Result
    }

    private class SupersededException : RuntimeException()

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
        private var received = 0L
        private var estimate: Long? = null
        private var lastEmit = 0L
        private var lastPersist = 0L

        private fun status(phase: HlsJobPhase, error: String? = null, outputPath: String? = null) =
            HlsJobStatus(id, phase, received, estimate, estimate != null && phase == HlsJobPhase.DOWNLOADING, error, outputPath)

        fun requeue() {
            if (!store.isCurrent(id, token)) return
            try {
                store.write(id, token, status(idlePhase()), persist = true)
            } catch (_: Exception) {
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
            val sink = output.sink(workDir)
            received = sink.length()
            phase(HlsJobPhase.DOWNLOADING)
            val len = downloader.download(
                spec.url, spec.headers, workDir, sink,
                checkSpace = { committed ->
                    // The remux needs about as much room again as the stream.
                    if (usableSpace(workDir) < committed + RESERVE_BYTES) throw DownloadException("no_space")
                },
                onProgress = { p ->
                    received = p.bytes
                    estimate = p.estimate()
                    if (!store.isCurrent(id, token)) throw SupersededException()
                    progress()
                },
            )
            received = len
            estimate = len
            phase(HlsJobPhase.MUXING)
            val path = output.finish(workDir, currentCoroutineContext().job)
            write(status(HlsJobPhase.DONE, outputPath = path), persist = true)
            store.finish(id, token)
        }
    }
}
