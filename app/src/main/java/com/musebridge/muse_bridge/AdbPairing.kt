package com.musebridge.muse_bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import io.github.muntashirakon.adb.android.AdbMdns
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Shizuku-style ADB pairing: a notification stays up while the user
 *  opens Wireless debugging → Pair device with pairing code; the
 *  6-digit code is typed into the notification reply, the pairing
 *  port is found by mDNS, then pairing + connect happen in-app. */
object AdbPairing {
    const val ACTION_CODE = "com.musebridge.muse_bridge.ADB_CODE"
    private const val CHANNEL = "adb_pairing"
    private const val NOTIF_ID = 4244
    private const val KEY_CODE = "pairing_code"

    fun start(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "ADB pairing", NotificationManager.IMPORTANCE_HIGH))
        val remoteInput = RemoteInput.Builder(KEY_CODE)
            .setLabel("6-digit pairing code").build()
        val replyIntent = PendingIntent.getBroadcast(ctx, 0,
            Intent(ACTION_CODE).setPackage(ctx.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        val action = Notification.Action.Builder(
            android.R.drawable.ic_dialog_info, "Enter pairing code", replyIntent)
            .addRemoteInput(remoteInput).build()
        val notif = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setColor(android.graphics.Color.rgb(45, 212, 191))
            .setContentTitle("ADB pairing — code dao")
            .setContentText("Wireless debugging → Pair device with pairing " +
                "open it and enter the 6-digit code here")
            .setOngoing(true)
            .addAction(action)
            .build()
        nm.notify(NOTIF_ID, notif)
        try {
            ctx.startActivity(Intent(
                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { /* user opens manually */ }
    }

    private fun discover(ctx: Context, type: String): Pair<String, Int>? {
        val host = AtomicReference<String>(null)
        val port = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        val mdns = AdbMdns(ctx, type) { addr, p ->
            if (addr != null) { host.set(addr.hostAddress); port.set(p) }
            latch.countDown()
        }
        mdns.start()
        latch.await(20, TimeUnit.SECONDS)
        mdns.stop()
        return if (port.get() > 0) (host.get() ?: "127.0.0.1") to port.get()
        else null
    }

    fun onCode(ctx: Context, code: String) {
        thread {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            fun update(text: String) {
                nm.notify(NOTIF_ID, Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_bridge_notif)
                    .setColor(android.graphics.Color.rgb(45, 212, 191))
                    .setContentTitle("ADB pairing")
                    .setContentText(text).build())
            }
            update("Pairing port khujchi…")
            val pairEp = discover(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING)
            if (pairEp == null) {
                update("Pairing port not found — is the Wireless debugging " +
                    "pairing dialog open?")
                return@thread
            }
            val paired = try {
                AdbClient.get(ctx).pair(pairEp.first, pairEp.second, code)
            } catch (e: Exception) { false }
            if (!paired) {
                update("Pairing failed — check the code/port and try again")
                return@thread
            }
            Store.put(ctx, Store.K_ADB_STATE, "paired")
            update("Paired ✓ ekhon connect korchi…")
            val connEp = discover(ctx, AdbMdns.SERVICE_TYPE_TLS_CONNECT)
            val connected = connEp != null && try {
                AdbClient.get(ctx).connect(connEp.first, connEp.second)
            } catch (e: Exception) { false }
            if (connected) {
                Store.put(ctx, Store.K_ADB_STATE, "connected")
                BridgeLog.add(ctx, "ADB paired+connected via notification")
                update("ADB connected ✓ shell ready")
            } else {
                update("Paired ✓ but connect failed — keep Wireless debugging " +
                    "on and try again")
            }
        }
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val code = RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_CODE)?.toString()?.trim() ?: return
            if (code.length == 6) onCode(ctx, code)
        }
    }
}
