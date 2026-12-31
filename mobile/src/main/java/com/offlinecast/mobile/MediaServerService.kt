package com.offlinecast.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class MediaServerService : Service() {
    inner class LocalBinder : Binder() { fun getService(): MediaServerService = this@MediaServerService }
    private val binder = LocalBinder()
    lateinit var mediaServer: MediaHttpServer
        private set
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel("offline_cast_server", "OfflineCast Streaming Server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, 101, buildNotification(), fgsType)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OfflineCast:ServerWakeLock")
            .apply { setReferenceCounted(false); acquire() }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OfflineCast:WifiHighPerfLock")
            .apply { setReferenceCounted(false); acquire() }
        mediaServer = MediaHttpServer(contentResolver, 8088)
        mediaServer.start(120_000, false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        try { mediaServer.stop() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, "offline_cast_server")
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setContentTitle("OfflineCast Universal Server Active")
        .setContentText("Wi-Fi / Hotspot casting & TV Web Receiver running")
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
