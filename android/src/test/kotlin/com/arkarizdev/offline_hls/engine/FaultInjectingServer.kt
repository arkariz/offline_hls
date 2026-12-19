package com.arkarizdev.offline_hls.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * A local HLS origin that misbehaves on demand, for the chaos tests. It serves
 * `/stream.m3u8` and `/s<i>.ts`, signs every URL with `?sig=N`, counts requests
 * per path, and can drop, truncate, reject or slow down what it sends.
 *
 * A request is rejected with 403 when its `sig` is not [validSig]; that is how
 * an expired URL looks to the client.
 */
class FaultInjectingServer(
    private val segments: List<ByteArray>,
    private val mediaSequence: Int = 0,
) {
    sealed interface Fault {
        /** Sends the headers and [fraction] of the body, then resets the TCP connection. */
        data class DropMidBody(val fraction: Double = 0.5) : Fault

        /** Declares the full Content-Length but sends only [fraction] of it, then closes cleanly. */
        data class ShortBody(val fraction: Double = 0.5) : Fault

        /** Answers with [code] and no body. */
        data class Status(val code: Int) : Fault

        /** Invalidates the current signature (all older URLs now get 403) and answers 403. */
        data object ExpireSignature : Fault
    }

    @Volatile
    var validSig = 1
        private set

    /** When set, bodies are sent at about this many bytes per second per connection. */
    @Volatile
    var bytesPerSecond: Long? = null

    private val planned = ConcurrentHashMap<String, ConcurrentLinkedQueue<Fault>>()
    private val requests = ConcurrentHashMap<String, AtomicInteger>()
    private val injected = ConcurrentHashMap<String, AtomicInteger>()

    private val server = MiniServer { ex -> handle(ex) }
    val port: Int get() = server.port

    fun playlistUrl(sig: Int = validSig) = "http://127.0.0.1:$port/stream.m3u8?sig=$sig"

    fun stop() = server.stop()

    /** The next requests for segment [index] meet [faults], one per request, in order. */
    fun plan(index: Int, vararg faults: Fault) {
        planned.getOrPut(segmentPath(index)) { ConcurrentLinkedQueue() }.addAll(faults)
    }

    fun segmentPath(index: Int) = "/s$index.ts"

    /** Requests seen for [path] (query ignored), faulted or not. */
    fun requestCount(path: String) = requests[path]?.get() ?: 0

    /** How many requests for [path] were answered with an injected fault. */
    fun injectedCount(path: String) = injected[path]?.get() ?: 0

    fun totalInjected() = injected.values.sumOf { it.get() }

    private fun handle(ex: Ex) {
        val path = ex.path.substringBefore('?')
        val sig = ex.path.substringAfter("sig=", "").substringBefore('&').toIntOrNull()
        requests.getOrPut(path) { AtomicInteger() }.incrementAndGet()
        if (sig != validSig) return status(ex, 403)
        if (path == "/stream.m3u8") return playlist(ex)
        val index = Regex("/s(\\d+)\\.ts").matchEntire(path)?.groupValues?.get(1)?.toInt()
        if (index == null || index !in segments.indices) return status(ex, 404)
        val fault = planned[path]?.poll()
        if (fault != null) injected.getOrPut(path) { AtomicInteger() }.incrementAndGet()
        val body = segments[index]
        when (fault) {
            null -> send(ex, body, body.size)
            is Fault.DropMidBody -> {
                send(ex, body, (body.size * fault.fraction).toInt(), declared = body.size)
                ex.abort()
            }
            is Fault.ShortBody -> send(ex, body, (body.size * fault.fraction).toInt(), declared = body.size)
            is Fault.Status -> status(ex, fault.code)
            Fault.ExpireSignature -> {
                validSig++
                status(ex, 403)
            }
        }
    }

    private fun playlist(ex: Ex) {
        val text = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$mediaSequence\n")
            for (i in segments.indices) append("#EXTINF:2.000,\ns$i.ts?sig=$validSig\n")
            append("#EXT-X-ENDLIST\n")
        }.toByteArray()
        ex.addHeader("Content-Type", "application/vnd.apple.mpegurl")
        send(ex, text, text.size)
    }

    private fun status(ex: Ex, code: Int) = ex.sendResponseHeaders(code, -1)

    /** Sends [count] bytes of [body] while declaring [declared] as the length. */
    private fun send(ex: Ex, body: ByteArray, count: Int, declared: Int = count) {
        ex.addHeader("Content-Type", "video/mp2t")
        ex.sendResponseHeaders(200, declared.toLong())
        val rate = bytesPerSecond
        var sent = 0
        while (sent < count) {
            val n = minOf(CHUNK, count - sent)
            ex.responseBody.write(body, sent, n)
            ex.responseBody.flush()
            sent += n
            if (rate != null) Thread.sleep(n * 1000L / rate)
        }
    }

    private companion object {
        const val CHUNK = 8 * 1024
    }
}
