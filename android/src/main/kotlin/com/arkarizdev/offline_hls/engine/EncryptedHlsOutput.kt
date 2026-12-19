package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the stream as HLS, re-encrypted at rest: a random content key per
 * asset, every segment AES-128-CBC encrypted with the HLS default IV (the
 * media sequence number), the key stored only wrapped by a [KeyWrapper].
 *
 * Files in [assetDir]:
 * - `seg-<n>.ts.enc`: the encrypted segments, the only copy of the media;
 * - `progress.json`: the wrapped key and the committed segments (the resume journal);
 * - `playlist.json`: durations and media sequence of the source playlist;
 * - `asset.json`: written last; its presence means the asset is complete.
 *
 * A plaintext segment exists only as the downloader's temporary file, which it
 * deletes as soon as the segment is committed.
 *
 * MPEG-TS segments only: a playlist with `#EXT-X-MAP` is refused.
 */
class EncryptedHlsOutput(
    private val assetDir: File,
    private val id: String,
    private val expiresInMs: Long?,
    private val wrapper: KeyWrapper,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) : JobOutput {
    private var sink: EncryptingSink? = null

    override fun sink(workDir: File): SegmentSink = EncryptingSink().also { sink = it }

    override suspend fun finish(workDir: File, job: Job): String {
        val s = checkNotNull(sink) { "sink() must be called first" }
        s.finish()
        return assetDir.path
    }

    private inner class EncryptingSink : SegmentSink {
        private val progressFile = File(assetDir, "progress.json")
        private val playlistFile = File(assetDir, "playlist.json")
        private lateinit var wrappedKey: ByteArray
        private lateinit var contentKey: ByteArray

        /** Plaintext size and stored size of every committed segment, in order. */
        private val plain = ArrayList<Long>()
        private val stored = ArrayList<Long>()

        private var mediaSequence = 0L
        private var durations: List<Double> = emptyList()

        init {
            assetDir.mkdirs()
            assetDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
            if (!load()) startFresh()
        }

        override val acceptsInitSegment: Boolean get() = false

        private fun load(): Boolean = try {
            val j = JSONObject(progressFile.readText())
            wrappedKey = Base64.getDecoder().decode(j.getString("wrappedKey"))
            contentKey = wrapper.unwrap(wrappedKey)
            val segs = j.getJSONArray("segments")
            for (i in 0 until segs.length()) {
                val e = segs.getJSONArray(i)
                // Only trust entries whose file is really there with the recorded size.
                if (AssetStore.segmentFile(assetDir, i).length() != e.getLong(1)) break
                plain += e.getLong(0)
                stored += e.getLong(1)
            }
            true
        } catch (e: Exception) {
            if (e is GeneralSecurityException || e is IllegalArgumentException || e is org.json.JSONException || e is java.io.IOException) false else throw e
        }

        private fun startFresh() {
            wipe()
            contentKey = ByteArray(16).also(random::nextBytes)
            wrappedKey = wrapper.wrap(contentKey)
            plain.clear()
            stored.clear()
            persist()
        }

        private fun wipe() {
            assetDir.listFiles()?.forEach { it.deleteRecursively() }
        }

        private fun persist() {
            val segs = JSONArray(plain.indices.map { JSONArray(listOf(plain[it], stored[it])) })
            JobStore.writeAtomic(
                progressFile,
                JSONObject().put("wrappedKey", Base64.getEncoder().encodeToString(wrappedKey)).put("segments", segs).toString(),
            )
        }

        override fun onPlaylist(media: HlsParsed.Media) {
            val seq = media.segments.first().sequence
            val d = media.segments.map { it.duration }
            val previous = try {
                JSONObject(playlistFile.readText()).let { it.getLong("mediaSequence") to it.getJSONArray("durations").length() }
            } catch (e: Exception) {
                null
            }
            // The IVs of committed segments derive from the sequence number: a different one makes them useless.
            if (previous != null && previous.first != seq && plain.isNotEmpty()) rollbackTo(0)
            mediaSequence = seq
            durations = d
            JobStore.writeAtomic(
                playlistFile,
                JSONObject().put("mediaSequence", seq).put("durations", JSONArray(d)).toString(),
            )
        }

        override fun length(): Long = plain.sum()

        override fun rollbackTo(bytes: Long) {
            while (plain.isNotEmpty() && plain.sum() > bytes) {
                val last = plain.size - 1
                plain.removeAt(last)
                stored.removeAt(last)
            }
            // Anything on disk beyond the journal (a torn commit, or dropped entries) goes.
            assetDir.listFiles { f -> Regex("seg-(\\d+)\\.ts\\.enc").matchEntire(f.name)?.groupValues?.get(1)?.toInt()?.let { it >= plain.size } == true }
                ?.forEach { it.delete() }
            persist()
        }

        override fun commit(index: Int, segment: File, size: Long, cancelled: () -> Unit) {
            check(index == plain.size) { "segment $index committed out of order (expected ${plain.size})" }
            val target = AssetStore.segmentFile(assetDir, index)
            val tmp = File(assetDir, target.name + ".tmp")
            try {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(contentKey, "AES"), IvParameterSpec(ivFor(mediaSequence + index)))
                FileOutputStream(tmp).use { fos ->
                    CipherOutputStream(fos, cipher).use { out ->
                        FileInputStream(segment).use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                cancelled()
                                val r = ins.read(buf)
                                if (r < 0) break
                                out.write(buf, 0, r)
                            }
                        }
                    }
                }
                // CipherOutputStream closed the file; reopen it to force the bytes to disk before the rename.
                FileOutputStream(tmp, true).use { it.fd.sync() }
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: java.io.IOException) {
                if (isNoSpace(e)) throw DownloadException("no_space")
                throw e
            } finally {
                tmp.delete()
            }
            plain += size
            stored += target.length()
            persist()
        }

        fun finish() {
            if (plain.size != durations.size) {
                // A finished download confirmed again without a playlist in this run: read the saved one.
                val j = JSONObject(playlistFile.readText())
                mediaSequence = j.getLong("mediaSequence")
                val a = j.getJSONArray("durations")
                durations = (0 until a.length()).map { a.getDouble(it) }
            }
            if (plain.size != durations.size || plain.isEmpty()) throw DownloadException("internal", "segment count mismatch")
            val now = clock()
            val asset = Asset(id, wrappedKey, now, expiresInMs?.let { now + it }, mediaSequence, durations, stored.toList())
            JobStore.writeAtomic(File(assetDir, AssetStore.ASSET_FILE), asset.toJson().toString())
        }
    }

    companion object {
        /** The HLS default IV: the media sequence number as a 16-byte big-endian integer. */
        fun ivFor(sequence: Long): ByteArray {
            val iv = ByteArray(16)
            var s = sequence
            for (i in 15 downTo 8) {
                iv[i] = (s and 0xff).toByte()
                s = s shr 8
            }
            return iv
        }
    }
}
