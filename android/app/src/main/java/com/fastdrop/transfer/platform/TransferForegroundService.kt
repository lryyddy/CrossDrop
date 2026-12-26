package com.fastdrop.transfer.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.fastdrop.transfer.FastDropApp
import com.fastdrop.transfer.MainActivity
import com.fastdrop.transfer.R

/** Keep discovery visible during standby. Hold performance locks only during transfers. */
class TransferForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val app get() = application as FastDropApp
    private val main = Handler(Looper.getMainLooper())
    private val listener: (String?) -> Unit = ::update
    private val idleStop = Runnable {
        if (app.foregroundRequests.message == null) finishService()
    }
    private var shown: String? = null

    override fun onCreate() {
        super.onCreate()
        // Promote first, even if the transfer ended while our start was pending.
        val text = app.foregroundRequests.message ?: "极速互传任务运行中"
        try {
            ensureChannel()
            startForeground(NOTIFICATION_ID, buildNotification(text))
            shown = text
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to promote transfer service", e)
            app.foregroundRequests.failed()
            app.foregroundUnavailable()
            stopSelf()
            return
        }
        app.crashLogs?.mark(CrashEvent.SERVICE_PROMOTED)
        app.foregroundRequests.promoted(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!app.initialized || intent?.action == ACTION_STOP_USER) {
            if (app.initialized) app.stopAllActiveForegroundModes()
            finishService()
        }
        return START_NOT_STICKY
    }

    private fun update(text: String?) {
        main.removeCallbacks(idleStop)
        if (text == null) {
            // Bridge the gaps between verifying, accepting the first upload and subsequent files.
            main.postDelayed(idleStop, IDLE_GRACE_MS)
            return
        }
        if (app.initialized && app.engine.isBusyTransferring.value) {
            if (wakeLock?.isHeld != true) { releaseLocks(); acquireLocks() }
        } else releaseLocks()
        if (shown == text) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
            shown = text
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to refresh transfer notification", e)
        }
    }

    private fun finishService() {
        main.removeCallbacks(idleStop)
        if (!app.foregroundRequests.detach(listener)) return
        app.crashLogs?.mark(CrashEvent.SERVICE_STOP)
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.stopAllActiveForegroundModes()
        if (app.initialized) app.engine.setBanner("系统后台时限已到，已停止，可返回应用续传")
        finishService()
    }

    override fun onDestroy() {
        main.removeCallbacks(idleStop)
        if (app.foregroundRequests.detach(listener)) app.foregroundUnavailable()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CrossDrop::TransferWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "CrossDrop::TransferWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "极速互传任务状态",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "待命接收、文件传输、热点或网页共享状态"
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TransferForegroundService::class.java).apply {
            action = ACTION_STOP_USER
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("极速互传")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "停止任务和待命", stopPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "fastdrop_transfer_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP_USER = "com.fastdrop.STOP_USER"
        private const val TAG = "TransferService"
        private const val IDLE_GRACE_MS = 1000L

        internal fun launch(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, TransferForegroundService::class.java)) != null
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to start transfer service", e)
            false
        }
    }
}
