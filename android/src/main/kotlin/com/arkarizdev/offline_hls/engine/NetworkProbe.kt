package com.arkarizdev.offline_hls.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.arkarizdev.offline_hls.HlsJobPhase

/** Engine settings, kept across restarts. */
internal object EnginePrefs {
    private const val FILE = "offline_hls_engine"
    private const val UNMETERED = "unmetered_only"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isUnmeteredOnly(ctx: Context): Boolean = prefs(ctx).getBoolean(UNMETERED, false)

    /** Written to disk before it returns, so a job queued afterwards never outlives an older value. */
    fun setUnmeteredOnly(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(UNMETERED, enabled).commit()
    }
}

object NetworkProbe {
    fun caps(ctx: Context): NetCaps? {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        return try {
            val c = cm.getNetworkCapabilities(cm.activeNetwork ?: return null) ?: return null
            capsOf(c)
        } catch (e: SecurityException) {
            null
        }
    }

    fun capsOf(c: NetworkCapabilities) = NetCaps(
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )

    fun idlePhase(ctx: Context): HlsJobPhase = NetworkPolicy.idlePhase(caps(ctx), EnginePrefs.isUnmeteredOnly(ctx))

    fun requestAllowed(ctx: Context): Boolean =
        !EnginePrefs.isUnmeteredOnly(ctx) || NetworkPolicy.requestAllowed(caps(ctx), true)
}
