package com.arkarizdev.offline_hls.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opens connections for [HlsDownloader]: scheme rules, redirects, headers, and
 * dropping the socket on cancellation. [allowLocalHttp] is for debug builds and
 * tests only.
 */
internal class HttpSupport(
    private val allowLocalHttp: Boolean,
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
) {
    /**
     * Opens a connection and follows redirects (at most 5). [range] null means no
     * Range header. Cookie and Authorization headers are only sent to [originHost]
     * (default: the host of [startUrl]).
     */
    fun open(
        startUrl: String,
        headers: Map<String, String>,
        range: String?,
        holder: AtomicReference<HttpURLConnection?>,
        job: Job,
        originHost: String? = null,
    ): HttpURLConnection {
        var current = parse(startUrl)
        val origin = originHost ?: current.host
        var hop = 0
        while (true) {
            checkScheme(current)
            job.ensureActive()
            val conn = current.openConnection() as HttpURLConnection
            holder.getAndSet(conn)?.disconnect()
            job.ensureActive()
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.useCaches = false
            val sameHost = current.host.equals(origin, ignoreCase = true)
            for ((k, v) in headers) {
                if (k.isEmpty() || k.any { it == '\r' || it == '\n' } || v.any { it == '\r' || it == '\n' }) continue
                // Credentials never follow a redirect to another host.
                if (!sameHost && (k.equals("cookie", true) || k.equals("authorization", true))) continue
                conn.setRequestProperty(k, v)
            }
            if (range != null) conn.setRequestProperty("Range", range)
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location") ?: throw IOException("redirect without location")
                if (++hop > MAX_REDIRECTS) throw DownloadException("network", "too many redirects")
                current = try {
                    URL(current, loc)
                } catch (e: MalformedURLException) {
                    throw DownloadException("network", "bad redirect")
                }
                conn.disconnect()
                continue
            }
            return conn
        }
    }

    /**
     * Runs the blocking [block]; on cancellation the socket is closed so a
     * hanging read stops. With [keepAlive] the connection is left open on
     * success so it can be reused.
     */
    suspend fun <T> guarded(keepAlive: Boolean, block: (AtomicReference<HttpURLConnection?>, Job) -> T): T =
        coroutineScope {
            val job = coroutineContext.job
            val holder = AtomicReference<HttpURLConnection?>()
            val finished = AtomicBoolean(false)
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (job.isCancelled) {
                        // disconnect() has no effect on a connection that is still being
                        // opened, so repeat until the blocking call has really stopped.
                        withContext(NonCancellable) {
                            while (!finished.get()) {
                                holder.get()?.disconnect()
                                delay(50)
                            }
                        }
                    }
                }
            }
            try {
                block(holder, job)
            } catch (t: Throwable) {
                holder.get()?.disconnect()
                throw t
            } finally {
                finished.set(true)
                if (!keepAlive) holder.get()?.disconnect()
                watcher.cancel()
            }
        }

    private fun parse(u: String): URL = try {
        URL(u)
    } catch (e: MalformedURLException) {
        throw DownloadException("unsupported_protocol", "bad url")
    }

    private fun checkScheme(u: URL) {
        if (u.protocol == "https") return
        val local = u.host == "10.0.2.2" || u.host == "localhost" || u.host == "127.0.0.1"
        if (u.protocol == "http" && allowLocalHttp && local) return
        throw DownloadException("unsupported_protocol", "scheme not allowed")
    }

    companion object {
        private const val MAX_REDIRECTS = 5
    }
}
