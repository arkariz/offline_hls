package com.arkarizdev.offline_hls.engine

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** A finished encrypted asset, as recorded in `asset.json`. */
class Asset(
    val id: String,
    val wrappedKey: ByteArray,
    val createdAt: Long,
    val expiresAt: Long?,
    val mediaSequence: Long,
    val durations: List<Double>,
    /** Size of each stored (encrypted) segment in bytes. */
    val sizes: List<Long>,
) {
    val sizeBytes: Long get() = sizes.sum()

    fun isExpired(now: Long): Boolean = expiresAt != null && now >= expiresAt

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("id", id)
        .put("wrappedKey", java.util.Base64.getEncoder().encodeToString(wrappedKey))
        .put("createdAt", createdAt)
        .put("expiresAt", expiresAt ?: JSONObject.NULL)
        .put("mediaSequence", mediaSequence)
        .put(
            "segments",
            JSONArray(durations.indices.map { JSONObject().put("duration", durations[it]).put("size", sizes[it]) }),
        )

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromJson(j: JSONObject): Asset {
            require(j.getInt("schemaVersion") == SCHEMA_VERSION) { "unsupported asset schema" }
            val segs = j.getJSONArray("segments")
            return Asset(
                id = j.getString("id"),
                wrappedKey = java.util.Base64.getDecoder().decode(j.getString("wrappedKey")),
                createdAt = j.getLong("createdAt"),
                expiresAt = if (j.isNull("expiresAt")) null else j.getLong("expiresAt"),
                mediaSequence = j.getLong("mediaSequence"),
                durations = (0 until segs.length()).map { segs.getJSONObject(it).getDouble("duration") },
                sizes = (0 until segs.length()).map { segs.getJSONObject(it).getLong("size") },
            )
        }
    }
}

/** State of an asset id, as seen by playback. */
enum class AssetState { MISSING, INCOMPLETE, EXPIRED, READY }

/**
 * Encrypted assets under [root]/<sha256(id)>/. A directory is an asset only
 * once it holds `asset.json`; before that it is a download in progress.
 */
class AssetStore(
    val root: File,
    val wrapper: KeyWrapper,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun dir(id: String): File = File(root, JobStore.keyOf(id))

    /** Directory for a [key] as it appears in playback URLs (the hash of the id). */
    fun dirByKey(key: String): File? = if (KEY_PATTERN.matches(key)) File(root, key) else null

    fun read(dir: File): Asset? = try {
        val f = File(dir, ASSET_FILE)
        if (f.isFile) Asset.fromJson(JSONObject(f.readText())) else null
    } catch (e: Exception) {
        null
    }

    fun state(id: String): AssetState {
        val dir = dir(id)
        if (!dir.isDirectory) return AssetState.MISSING
        if (isTombstone(dir)) return AssetState.EXPIRED
        val asset = read(dir) ?: return AssetState.INCOMPLETE
        return if (asset.isExpired(clock())) AssetState.EXPIRED else AssetState.READY
    }

    fun get(id: String): Asset? = read(dir(id))

    fun list(): List<Asset> = (root.listFiles { f -> f.isDirectory } ?: emptyArray()).mapNotNull { read(it) }

    /** Deletes the asset and every trace of it. */
    fun remove(id: String) {
        dir(id).deleteRecursively()
    }

    /**
     * Deletes an expired asset's files but leaves a marker, so later requests
     * still see it as expired (410, `asset_expired`) rather than missing.
     * [remove] clears the marker.
     */
    fun expire(id: String) = expireDir(dir(id))

    fun expireDir(dir: File) {
        // Marker first: a request that arrives while the files are going sees 410, never 404.
        dir.mkdirs()
        File(dir, EXPIRED_FILE).writeBytes(ByteArray(0))
        dir.listFiles { f -> f.name != EXPIRED_FILE }?.forEach { it.deleteRecursively() }
    }

    fun isTombstone(dir: File): Boolean = File(dir, EXPIRED_FILE).isFile

    /** The plaintext content key. Kept in memory only for as long as the caller holds it. */
    fun contentKey(asset: Asset): ByteArray = wrapper.unwrap(asset.wrappedKey)

    fun isExpired(asset: Asset): Boolean = asset.isExpired(clock())

    companion object {
        const val ASSET_FILE = "asset.json"
        /** Marker left by [expire]: the asset existed and expired. */
        const val EXPIRED_FILE = "expired"
        private val KEY_PATTERN = Regex("[0-9a-f]{64}")

        fun segmentFile(dir: File, index: Int) = File(dir, "seg-$index.ts.enc")
    }
}
