package com.arkarizdev.offline_hls.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.arkarizdev.offline_hls.HlsJobPhase

/**
 * Follows the default network and reports the idle phase for it
 * ([NetworkPolicy.idlePhase]) whenever it changes. The phase of a waiting job
 * is otherwise decided once, when the job is queued or its worker is stopped,
 * and can be wrong for as long as the outage lasts.
 */
internal class NetworkWatcher(context: Context, private val onIdlePhase: (HlsJobPhase) -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val ctx = context.applicationContext

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = report(
            NetCaps(
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            ),
        )

        override fun onLost(network: Network) = report(null)
    }

    private fun report(caps: NetCaps?) {
        try {
            onIdlePhase(NetworkPolicy.idlePhase(caps))
        } catch (e: Exception) {
            // A status write failed; the next change or the next worker run sets it again.
        }
    }

    fun start() {
        // Without a network no callback fires, so set the phase once now.
        report(NetworkProbe.caps(ctx))
        try {
            cm?.registerDefaultNetworkCallback(callback)
        } catch (e: RuntimeException) {
            // Too many callbacks registered, or no permission: keep the phase decided at queue time.
        }
    }

    fun stop() {
        try {
            cm?.unregisterNetworkCallback(callback)
        } catch (e: IllegalArgumentException) {
            // Never registered.
        }
    }
}
