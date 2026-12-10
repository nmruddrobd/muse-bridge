package com.musebridge.muse_bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import kotlin.concurrent.thread

/** Keeps the app process alive while the user is in the browser
 *  approving Google sign-in, so the loopback listener that receives
 *  the redirect is still there when Google sends the browser back.
 *  (Without this, MIUI kills the backgrounded app — seen 2026-12-10.) */
class SignInService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "sign_in"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Sign-in", NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Muse Bridge")
            .setContentText("Waiting for Google sign-in to finish…")
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        // Explicit type: without it Android stops this FGS on a short
        // timeout ("Stop FGS timeout" in logcat, 2026-12-11), killing
        // the loopback listener before Google redirects back.
        startForeground(1, notification,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val redirectUri = "http://127.0.0.1:${Config.LOOPBACK_PORT}/oauth2redirect"
        thread(isDaemon = true) {
            Auth.runLoopbackServer(applicationContext, redirectUri)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
