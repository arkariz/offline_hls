package com.arkarizdev.offline_hls.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.arkarizdev.offline_hls.HlsJobPhase

object NetworkProbe {
    fun caps(ctx: Context): NetCaps? {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        return try {
            val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return null) ?: return null
            NetCaps(
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            )
        } catch (e: SecurityException) {
            null
        }
    }

    fun idlePhase(ctx: Context): HlsJobPhase = NetworkPolicy.idlePhase(caps(ctx))
}
