package com.arkarizdev.offline_hls.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.ForegroundInfo
import com.arkarizdev.offline_hls.R

/**
 * The progress notification required for a long-running background download.
 * It shows only if the app holds the notification permission; the download
 * runs either way.
 */
internal class Notifier(context: Context) {
    private val ctx = context.applicationContext
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, ctx.getString(R.string.offline_hls_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun tapIntent(): PendingIntent? {
        val intent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
        return PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun builder(title: String) = Notification.Builder(ctx, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(title)
        .setContentIntent(tapIntent())

    private fun progress(title: String, received: Long, total: Long?): Notification {
        val b = builder(title).setOngoing(true).setOnlyAlertOnce(true)
        if (total != null && total > 0) {
            b.setProgress(1000, (received * 1000 / total).coerceIn(0, 1000).toInt(), false)
        } else {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    fun foregroundInfo(id: String, title: String, received: Long, total: Long?): ForegroundInfo =
        ForegroundInfo(notifId(id), progress(title, received, total), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    fun update(id: String, title: String, received: Long, total: Long?) {
        nm.notify(notifId(id), progress(title, received, total))
    }

    /** Without a foreground service the progress notification would not go away by itself. */
    fun clearProgress(id: String) = nm.cancel(notifId(id))

    fun done(id: String, title: String) {
        nm.notify(finalId(id), builder(ctx.getString(R.string.offline_hls_notif_done)).setContentText(title).setAutoCancel(true).build())
    }

    fun failed(id: String, title: String) {
        nm.notify(finalId(id), builder(ctx.getString(R.string.offline_hls_notif_failed)).setContentText(title).setAutoCancel(true).build())
    }

    private fun notifId(id: String) = (id.hashCode() and 0x3fffffff) + 1000
    private fun finalId(id: String) = notifId(id) or 0x40000000

    companion object {
        const val CHANNEL = "offline_hls_downloads"
    }
}
