package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/**
 * What a job produces from the downloaded stream. [JobRunner] downloads into
 * [sink] and then calls [finish]; everything format-specific lives behind this
 * interface. [Mp4Output] is the MP4 export.
 */
interface JobOutput {
    /** Receives the ordered, decrypted segments. [workDir] belongs to the job. */
    fun sink(workDir: File): SegmentSink

    /**
     * Builds the final artifact from the committed segments and returns its
     * path. It may run again after a process death, so it must be repeatable
     * and must never leave a half-written artifact at the final location.
     */
    suspend fun finish(workDir: File, job: Job): String
}

/** The consumer a job of this kind needs. */
internal fun outputFor(spec: JobSpec, wrapper: KeyWrapper, clock: () -> Long = System::currentTimeMillis): JobOutput = when (spec.kind) {
    JobKind.MP4 -> Mp4Output(spec.outputPath)
    JobKind.ENCRYPTED_HLS -> EncryptedHlsOutput(File(spec.outputPath), spec.id, spec.expiresInMs, wrapper, clock)
}

/** Remuxes the concatenated stream into one MP4 file at [outputPath]. */
internal class Mp4Output(
    private val outputPath: String,
    private val remux: (src: File, out: String, job: Job) -> Unit = Mp4Remuxer::remux,
) : JobOutput {
    override fun sink(workDir: File): SegmentSink = ConcatFileSink(File(workDir, JobStore.STREAM_FILE))

    override suspend fun finish(workDir: File, job: Job): String {
        val stream = File(workDir, JobStore.STREAM_FILE)
        val target = File(outputPath)
        val dir = target.absoluteFile.parentFile ?: throw DownloadException("internal", "no output directory")
        dir.mkdirs()
        if (dir.usableSpace < stream.length() + RESERVE_BYTES) throw DownloadException("no_space")
        // Written beside the target and renamed, so the final path never holds a partial file.
        val part = File(dir, target.name + ".part")
        try {
            TsContinuity.repair(stream) { job.ensureActive() }
            try {
                remux(stream, part.path, job)
            } catch (e: IOException) {
                if (isNoSpace(e)) throw DownloadException("no_space")
                throw MuxException("remux failed", e)
            }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            part.delete()
        }
        return target.path
    }
}

/** Free space that must remain beyond the stream itself while the final artifact is written. */
internal const val RESERVE_BYTES = 50L * 1024 * 1024
