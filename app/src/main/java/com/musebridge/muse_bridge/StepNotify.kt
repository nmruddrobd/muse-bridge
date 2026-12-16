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
             autoCancel: Boolean = false,
             fullScreen: Boolean = false,
             gotoStep: Int = -1,
             secret: Boolean = false,
             timeoutMs: Long = 0) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (nm.getNotificationChannel("steps") == null) {
            nm.createNotificationChannel(NotificationChannel(
                "steps", "Setup steps",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Setup progress that needs your tap"
            })
        }
        val open = PendingIntent.getActivity(ctx,
            700 + gotoStep.coerceAtLeast(0),
            Intent(ctx, target).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                data = android.net.Uri.parse(
                    "musebridge://step/" + gotoStep)
                if (gotoStep >= 0) putExtra("goto_step", gotoStep)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(ctx, "steps")
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setColor(Color.rgb(45, 212, 191))
            .setColorized(true)
            // Owner's rule: step-done/OK stays until tapped,
            // never vanishes by itself (it disappeared before
            // he could tap, 2026-12-13). Persistent + not
            // auto-cancel; SetupActivity clears it on arrival.
            .setOngoing(!autoCancel || fullScreen)
            .setAutoCancel(autoCancel && !fullScreen)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "OK", open).build())
        if (secret) b.setVisibility(Notification.VISIBILITY_SECRET)
        if (timeoutMs > 0) b.setTimeoutAfter(timeoutMs)
        // Step done while the user is in the browser: bring the
        // wizard back ourselves. A plain startActivity from the
        // background is blocked (live, 2026-12-13); a full-screen
        // intent is the sanctioned way. If the user has not
        // granted it, this degrades to a heads-up notification.
        if (fullScreen) {
            b.setCategory(Notification.CATEGORY_CALL)
            b.setFullScreenIntent(open, true)
        }
        nm.notify(7001, b.build())
    }

    fun canFullScreen(ctx: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < 34 ||
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager).canUseFullScreenIntent()

    /** Health transition: one notification per broken item,
     *  naming the step to redo; tap opens its fix screen. */
    fun showHealth(ctx: Context, item: HealthCheck.Item) {
        val target = when (item.fix) {
            HealthCheck.Fix.SETUP, HealthCheck.Fix.SETUP_STEP2,
            HealthCheck.Fix.SETUP_STEP6 -> SetupActivity::class.java
            HealthCheck.Fix.CONNECT -> TokensActivity::class.java
            HealthCheck.Fix.TERMUX -> GuideActivity::class.java
            HealthCheck.Fix.POWER_ADB, HealthCheck.Fix.POWER_SHIZUKU,
            HealthCheck.Fix.AUTOSTART -> WizardActivity::class.java
            else -> MainActivity::class.java
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (nm.getNotificationChannel("steps") == null) {
            nm.createNotificationChannel(NotificationChannel(
                "steps", "Setup steps",
                NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(ctx,
            7100 + item.id.hashCode() % 500,
            Intent(ctx, target).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                when (item.fix) {
                    HealthCheck.Fix.POWER_ADB -> {
                        putExtra("section", 2); putExtra("power", 1) }
                    HealthCheck.Fix.POWER_SHIZUKU -> {
                        putExtra("section", 2); putExtra("power", 0) }
                    HealthCheck.Fix.SETUP_STEP2 ->
                        putExtra("goto_step", 1)
                    HealthCheck.Fix.SETUP_STEP6 ->
                        putExtra("goto_step", 5)
                    else -> {}
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val text = "${item.title}: ${item.reason}. " +
            "Tap to redo that step."
        val n = Notification.Builder(ctx, "steps")
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setContentTitle("⚠ ${item.title} needs attention")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setColor(Color.rgb(239, 68, 68))
            .setColorized(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Fix", open)
                .build())
            .build()
        nm.notify(7100 + item.id.hashCode() % 500, n)
    }

    fun clearHealth(ctx: Context, item: HealthCheck.Item) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager)
            .cancel(7100 + item.id.hashCode() % 500)
    }

    fun clear(ctx: Context) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager).cancel(7001)
    }
}
