package com.cloudlite.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager

class CloudService : Service() {
    private var server: HttpServer? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, buildNotification())
        if (server == null && Store.hasPassword(this)) {
            try {
                val api = Api(applicationContext)
                val s = HttpServer(Store.PORT) { rq, rs -> api.handle(rq, rs) }
                s.start()
                server = s
                lock()
            } catch (e: Exception) {
                server = null
            }
        }
        return START_STICKY
    }

    @Suppress("DEPRECATION")
    private fun lock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cloudlite:srv").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cloudlite:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cl", "Cloud Lite", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val ip = localIp()
        return Notification.Builder(this, "cl")
            .setContentTitle("Cloud Lite is running")
            .setContentText(if (ip != null) "http://$ip:${Store.PORT}" else "Waiting for Wi-Fi")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        try { server?.stop() } catch (e: Exception) { }
        server = null
        try { wake?.release() } catch (e: Exception) { }
        try { wifi?.release() } catch (e: Exception) { }
        super.onDestroy()
    }
}
