package com.arkarizdev.offline_hls.engine

import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Serves encrypted assets to a local HLS player over `http://127.0.0.1`. It
 * hands out the playlist, the stored encrypted segments, and the content key
 * (unwrapped in memory for each request).
 *
 * Every URL carries a random 128-bit token that lives as long as the server
 * does: `/<token>/<assetKey>/index.m3u8`, `.../seg-<n>.ts`, `.../key`, where
 * `<assetKey>` is the SHA-256 of the asset id in hex (see [urlFor]). Anything
 * else is a 404. An expired asset answers 410; its files are deleted and a
 * marker stays, so it keeps answering 410 until the app removes the asset.
 *
 * It listens on the loopback interface only, answers GET only, and does not
 * decode percent-escapes, so `..` and `%2e%2e` never match a route.
 */
class LoopbackServer(
    private val store: AssetStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newFixedThreadPool(WORKERS) { r -> Thread(r, "offline-hls-loopback").apply { isDaemon = true } }
    private val token: String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private val tokenBytes = token.toByteArray(Charsets.US_ASCII)

    val port: Int get() = socket.localPort
    val address: InetAddress get() = socket.inetAddress
    val isRunning: Boolean get() = !socket.isClosed

    init {
        Thread({
            while (!socket.isClosed) {
                val s = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                try {
                    pool.execute { handle(s) }
                } catch (e: RejectedExecutionException) {
                    s.close()
                }
            }
        }, "offline-hls-loopback-accept").apply { isDaemon = true }.start()
    }

    /** The playlist URL of asset [id] for this server session. */
    fun urlFor(id: String): String = "http://127.0.0.1:$port/$token/${JobStore.keyOf(id)}/index.m3u8"

    fun stop() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 10_000
            val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val line = input.readLine() ?: return
            var headers = 0
            while (headers++ < 100) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
            }
            respond(s.getOutputStream(), line)
        } catch (_: Exception) {
        } finally {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun respond(out: OutputStream, requestLine: String) {
        val parts = requestLine.split(' ')
        if (requestLine.length > 1024 || parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return plain(out, 400, "Bad Request")
        if (parts[0] != "GET") return plain(out, 405, "Method Not Allowed", "Allow: GET\r\n")
        val m = ROUTE.matchEntire(parts[1].substringBefore('?')) ?: return plain(out, 404, "Not Found")
        val (givenToken, key, name) = m.destructured
        if (!MessageDigest.isEqual(givenToken.toByteArray(Charsets.US_ASCII), tokenBytes)) return plain(out, 404, "Not Found")
        val dir = store.dirByKey(key) ?: return plain(out, 404, "Not Found")
        // Checked again after each lookup: another request may expire the asset meanwhile.
        fun missing() = if (store.isTombstone(dir)) plain(out, 410, "Gone") else plain(out, 404, "Not Found")
        if (store.isTombstone(dir)) return plain(out, 410, "Gone")
        val asset = store.read(dir) ?: return missing()
        if (asset.isExpired(clock())) {
            store.expireDir(dir)
            return plain(out, 410, "Gone")
        }
        when {
            name == "index.m3u8" -> body(out, "application/vnd.apple.mpegurl", playlist(asset).toByteArray(Charsets.US_ASCII))
            name == "key" -> {
                val k = try {
                    store.contentKey(asset)
                } catch (e: Exception) {
                    return plain(out, 500, "Internal Server Error")
                }
                body(out, "application/octet-stream", k, "Cache-Control: no-store\r\n")
            }
            else -> {
                val n = name.removePrefix("seg-").removeSuffix(".ts").toIntOrNull()
                val f = if (n != null && n in asset.sizes.indices) AssetStore.segmentFile(dir, n) else null
                if (f == null || !f.isFile) return missing()
                file(out, f)
            }
        }
    }

    private fun playlist(a: Asset): String = buildString {
        val target = kotlin.math.ceil(a.durations.max()).toInt()
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:").append(target).append('\n')
        append("#EXT-X-MEDIA-SEQUENCE:").append(a.mediaSequence).append('\n')
        append("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n")
        for (i in a.durations.indices) {
            append("#EXTINF:").append(String.format(Locale.ROOT, "%.5f", a.durations[i])).append(",\nseg-").append(i).append(".ts\n")
        }
        append("#EXT-X-ENDLIST\n")
    }

    private fun head(out: OutputStream, code: Int, text: String, type: String?, length: Long, extra: String) {
        val sb = StringBuilder("HTTP/1.1 $code $text\r\n")
        if (type != null) sb.append("Content-Type: $type\r\n")
        sb.append(extra).append("Content-Length: $length\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun plain(out: OutputStream, code: Int, text: String, extra: String = "") {
        head(out, code, text, null, 0, extra)
        out.flush()
    }

    private fun body(out: OutputStream, type: String, bytes: ByteArray, extra: String = "") {
        head(out, 200, "OK", type, bytes.size.toLong(), "Cache-Control: no-store\r\n".takeIf { extra.isEmpty() }.orEmpty() + extra)
        out.write(bytes)
        out.flush()
    }

    private fun file(out: OutputStream, f: File) {
        head(out, 200, "OK", "video/mp2t", f.length(), "")
        FileInputStream(f).use { it.copyTo(out, 64 * 1024) }
        out.flush()
    }

    private companion object {
        const val WORKERS = 4
        val ROUTE = Regex("/([0-9a-f]{32})/([0-9a-f]{64})/(index\\.m3u8|key|seg-\\d{1,9}\\.ts)")
    }
}
