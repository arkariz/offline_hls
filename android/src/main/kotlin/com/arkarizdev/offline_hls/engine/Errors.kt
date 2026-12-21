package com.arkarizdev.offline_hls.engine

import java.io.IOException

/** A failure with a stable error code (`url_expired`, `no_space`, ...). */
class DownloadException(val code: String, message: String? = null) : IOException(message ?: code)

/** The small retry budget is spent; the caller may reschedule the whole job. */
class RetriesExhaustedException(cause: Throwable?) : IOException("retries exhausted", cause)

/** The network in use is not one the app allows; the job waits for another. */
class NetworkNotAllowedException : IOException("network not allowed")

/** Pause, remove, or a newer run took the job over. */
internal class SupersededException : RuntimeException()

/** Remuxing into the final container failed. Mapped to `mux_failed`. */
class MuxException(message: String, cause: Throwable? = null) : Exception(message, cause)

fun isNoSpace(e: Throwable): Boolean {
    var t: Throwable? = e
    while (t != null) {
        val m = t.message
        if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) return true
        t = t.cause
    }
    return false
}
