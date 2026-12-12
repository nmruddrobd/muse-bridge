package com.musebridge.muse_bridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.app.Notification

/** Colourful, persistent step notification in the app's own palette.
 *  Tap OK (or the body) to return to the app; it never times out. */
object StepNotify {
    fun show(ctx: Context, title: String, text: String,
             target: Class<*> = MainActivity::class.java,
             autoCancel: Boolean = false) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (nm.getNotificationChannel("steps") == null) {
            nm.createNotificationChannel(NotificationChannel(
                "steps", "Setup steps",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Setup progress that needs your tap"
            })
        }
        val open = PendingIntent.getActivity(ctx, 7,
            Intent(ctx, target).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(ctx, "steps")
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setColor(Color.rgb(45, 212, 191))
            .setColorized(true)
            .setOngoing(!autoCancel)
            .setAutoCancel(autoCancel)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "OK", open).build())
            .build()
        nm.notify(7001, n)
    }

    fun clear(ctx: Context) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager).cancel(7001)
    }
}
