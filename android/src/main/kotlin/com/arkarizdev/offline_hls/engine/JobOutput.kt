package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Job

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
internal fun outputFor(
    spec: JobSpec,
    wrapper: KeyWrapper,
    gallery: Gallery? = null,
    clock: () -> Long = System::currentTimeMillis,
): JobOutput = when {
    spec.kind == JobKind.ENCRYPTED_HLS -> EncryptedHlsOutput(File(spec.outputPath), spec.id, spec.expiresInMs, wrapper, clock)
    spec.gallery != null -> GalleryOutput(spec.gallery, MediaSource(spec), checkNotNull(gallery) { "no gallery" })
    else -> Mp4Output(spec.outputPath, MediaSource(spec))
}

/** The downloaded stream or streams of an export. */
internal class MediaSource(val audioOnly: Boolean, private val separateAudio: Boolean) {
    constructor(spec: JobSpec) : this(spec.audioOnly, spec.audioUrl != null)

    fun sink(workDir: File): SegmentSink = ConcatFileSink(File(workDir, JobStore.STREAM_FILE), refusePackedAudio = true)

    fun plan(workDir: File) = RemuxPlan(input(workDir), if (separateAudio) input(JobStore.audioDir(workDir)) else null, audioOnly)

    private fun input(dir: File) = RemuxInput(File(dir, JobStore.STREAM_FILE), HlsDownloader.periods(dir))
}

/** Remuxes the downloaded stream into one MP4 or M4A file at [outputPath]. */
internal class Mp4Output(
    private val outputPath: String,
    private val media: MediaSource = MediaSource(audioOnly = false, separateAudio = false),
    private val remux: (RemuxPlan, MuxTarget, Job) -> Unit = Mp4Remuxer::remux,
) : JobOutput {
    override fun sink(workDir: File): SegmentSink = media.sink(workDir)

    override suspend fun finish(workDir: File, job: Job): String {
        val plan = media.plan(workDir)
        val target = File(outputPath)
        val dir = target.absoluteFile.parentFile ?: throw DownloadException("internal", "no output directory")
        dir.mkdirs()
        val size = plan.main.file.length() + (plan.audio?.file?.length() ?: 0L)
        if (dir.usableSpace < size + RESERVE_BYTES) throw DownloadException("no_space")
        // Written beside the target and renamed, so the final path never holds a partial file.
        val part = File(dir, target.name + ".part")
        try {
            try {
                remux(plan, MuxTarget.Path(part.path), job)
            } catch (e: DownloadException) {
                throw e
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
