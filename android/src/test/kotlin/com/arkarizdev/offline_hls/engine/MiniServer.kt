package com.arkarizdev.offline_hls.engine

import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Stand-in for com.sun.net.httpserver (not visible to the Android unit-test compiler): minimal HTTP/1.1, one response per connection. */
class Ex(
    val method: String,
    val path: String,
    private val headers: Map<String, String>,
    private val out: OutputStream,
    private val socket: Socket? = null,
) {
    private val extra = ArrayList<Pair<String, String>>()
    val responseBody: OutputStream get() = out

    fun allHeaders(): Map<String, String> = headers
    fun header(name: String): String? = headers[name.lowercase()]
    fun addHeader(k: String, v: String) {
        extra += k to v
    }

    /** Drops the connection with a TCP reset instead of a clean close. */
    fun abort() {
        socket?.let {
            try {
                it.setSoLinger(true, 0)
                it.close()
            } catch (_: Exception) {
            }
        }
    }

    /** [length] -1 means no body. */
    fun sendResponseHeaders(code: Int, length: Long) {
        val sb = StringBuilder("HTTP/1.1 $code X\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("Content-Length: ${if (length < 0) 0 else length}\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
    }
}

class MiniServer(private val onRequest: (Ex) -> Unit) {
    private val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = ss.localPort

    init {
        Thread {
            while (!ss.isClosed) {
                val s = try {
                    ss.accept()
                } catch (e: Exception) {
                    break
                }
                Thread { handle(s) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(s: Socket) {
        try {
            val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val first = input.readLine() ?: return
            val parts = first.split(' ')
            val headers = HashMap<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                headers[line.substring(0, i).lowercase()] = line.substring(i + 1).trim()
            }
            onRequest(Ex(parts[0], parts[1], headers, s.getOutputStream(), s))
            s.getOutputStream().flush()
        } catch (_: Exception) {
        } finally {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        ss.close()
    }
}
