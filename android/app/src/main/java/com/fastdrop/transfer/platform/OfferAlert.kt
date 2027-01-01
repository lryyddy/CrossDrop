package com.fastdrop.transfer.platform

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.fastdrop.transfer.MainActivity
import com.fastdrop.transfer.R

/** Only the application reconciliation worker posts these. No foreground service is started. */
internal class OfferAlert(private val app: Context) {
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private var shown: String? = null

    fun clearStale() { runCatching { manager.cancel(ID) } }

    fun update(id: String?) {
        if (id == shown) return
        if (id == null) {
            shown = null
            clearStale()
            return
        }
        shown = id
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "接收请求",
                NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(app, ID, Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(ID, NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("极速互传 · 确认接收")
                .setContentText("有设备请求发送内容，点此查看并确认")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
                .setTimeoutAfter(120_000L).build())
        } catch (_: RuntimeException) {
            // Revoked notification permission must never interrupt a transfer.
        }
    }

    private companion object {
        const val CHANNEL = "crossdrop_receive_request"
        const val ID = 1002
    }
}
