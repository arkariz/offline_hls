package com.arkarizdev.offline_hls.engine

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoopbackProxySelectorTest {
    private var saved: ProxySelector? = null

    private class FakeSelector(val proxies: List<Proxy>) : ProxySelector() {
        var failed = 0
        override fun select(uri: URI?): List<Proxy> = proxies
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) { failed++ }
    }

    private val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 8080))

    @Before fun save() { saved = ProxySelector.getDefault() }
    @After fun restore() { ProxySelector.setDefault(saved) }

    @Test fun loopbackHostsBypassProxy() {
        val sel = LoopbackProxySelector(FakeSelector(listOf(httpProxy)))
        for (h in listOf("http://127.0.0.1:1/", "http://127.5.6.7/", "http://localhost/", "http://LOCALHOST/", "http://[::1]:80/")) {
            assertEquals(h, listOf(Proxy.NO_PROXY), sel.select(URI(h)))
        }
    }

    @Test fun otherHostsAreDelegated() {
        val sel = LoopbackProxySelector(FakeSelector(listOf(httpProxy)))
        assertEquals(listOf(httpProxy), sel.select(URI("http://example.com/")))
        // A hostname that only starts with "127." is not a loopback address.
        assertEquals(listOf(httpProxy), sel.select(URI("http://127.example.com/")))
    }

    @Test fun nullDelegateMeansDirect() {
        assertEquals(listOf(Proxy.NO_PROXY), LoopbackProxySelector(null).select(URI("http://example.com/")))
    }

    @Test(expected = IllegalArgumentException::class) fun nullUriThrows() {
        LoopbackProxySelector(null).select(null)
    }

    @Test fun connectFailedForwardedOnlyForNonLoopback() {
        val d = FakeSelector(listOf(httpProxy))
        val sel = LoopbackProxySelector(d)
        val sa = InetSocketAddress.createUnresolved("x", 1)
        sel.connectFailed(URI("http://127.0.0.1/"), sa, IOException())
        assertEquals(0, d.failed)
        sel.connectFailed(URI("http://example.com/"), sa, IOException())
        assertEquals(1, d.failed)
    }

    @Test fun installWrapsOnlyOnce() {
        val original = FakeSelector(listOf(httpProxy))
        ProxySelector.setDefault(original)
        LoopbackProxySelector.install()
        val first = ProxySelector.getDefault()
        LoopbackProxySelector.install()
        assertSame(first, ProxySelector.getDefault())
        assertTrue(first is LoopbackProxySelector)
        assertEquals(listOf(httpProxy), first!!.select(URI("http://example.com/")))
        assertEquals(1, run { first.connectFailed(URI("http://example.com/"), null, null); original.failed })
    }

    @Test fun httpUrlConnectionBypassesProxyForLoopback() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            server.accept().use { s ->
                val r = s.getInputStream().bufferedReader()
                while (r.readLine().let { it != null && it.isNotEmpty() }) { /* skip headers */ }
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            val deadPort = ServerSocket(0).use { it.localPort }
            ProxySelector.setDefault(FakeSelector(listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", deadPort)))))
            LoopbackProxySelector.install()
            val c = URL("http://127.0.0.1:${server.localPort}/").openConnection() as HttpURLConnection
            c.connectTimeout = 3000; c.readTimeout = 3000
            assertEquals(200, c.responseCode)
        } finally {
            server.close(); t.join(2000)
        }
    }
}
