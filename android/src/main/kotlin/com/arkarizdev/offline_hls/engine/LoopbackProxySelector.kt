package com.arkarizdev.offline_hls.engine

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * Sends loopback requests direct, so offline playback keeps working when the device has an HTTP
 * proxy configured. Every other host is delegated to the previous default selector.
 */
class LoopbackProxySelector(private val delegate: ProxySelector?) : ProxySelector() {

    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) throw IllegalArgumentException("uri must not be null")
        if (isLoopback(uri.host)) return listOf(Proxy.NO_PROXY)
        return delegate?.select(uri) ?: listOf(Proxy.NO_PROXY)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        if (uri != null && !isLoopback(uri.host)) delegate?.connectFailed(uri, sa, ioe)
    }

    companion object {
        private val LOOPBACK_V4 = Regex("""127(\.\d{1,3}){3}""")

        private fun isLoopback(host: String?): Boolean {
            val h = host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
            return h == "localhost" || h == "::1" || LOOPBACK_V4.matches(h)
        }

        /** Wraps the process-wide default selector once; never uninstalled. */
        @Synchronized
        fun install() {
            val current = ProxySelector.getDefault()
            if (current is LoopbackProxySelector) return
            ProxySelector.setDefault(LoopbackProxySelector(current))
        }
    }
}
