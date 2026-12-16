package com.musebridge.muse_bridge

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import java.io.File

/** Setup package for a new Muse: skill, guide, Shizuku command
 *  list, Termux/sshd setup notes and helper files, bundled in the
 *  app as an asset. Any user taps Download, gets the zip in the
 *  Downloads folder, and hands it to Muse together with the pair
 *  message — Muse reads it and sets itself up. No secrets inside:
 *  placeholders only. */
object SetupPackage {

    const val ASSET_NAME = "muse-bridge-setup.zip"

    /** One line for the Copy-for-Muse message. */
    const val MESSAGE_LINE =
        "I am also giving you the Muse Bridge setup package " +
        "(muse-bridge-setup.zip, downloaded from the app's " +
        "Connect Muse page): unzip it, read README-SETUP.md " +
        "first, install the skill, and set yourself up " +
        "automatically before touching the phone. " +
        "If muse-bridge-setup.zip is not attached yet, STOP and " +
        "ask me to send it — tell me to open Muse Bridge -> " +
        "Connect Muse (or Setup complete) -> tap \"Download setup " +
        "package\", then attach muse-bridge-setup.zip " +
        "from Downloads."

    /** Clear notification: download done, tap opens the
     *  Downloads folder in the file manager (owner 2026-12-14:
     *  a small toast is too easy to miss). */
    private fun notifyDownloaded(ctx: Context,
                                 uri: android.net.Uri) {
        try {
            val nm = ctx.getSystemService(
                Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            if (nm.getNotificationChannel("downloads") == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        "downloads", "Downloads",
                        android.app.NotificationManager
                            .IMPORTANCE_HIGH))
            }
            val view = android.content.Intent(
                android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/zip")
                addFlags(android.content.Intent
                    .FLAG_GRANT_READ_URI_PERMISSION)
            }
            val open = android.app.PendingIntent.getActivity(
                ctx, 7201, view,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE)
            val n = android.app.Notification.Builder(
                ctx, "downloads")
                .setSmallIcon(R.drawable.ic_bridge_notif)
                .setColor(android.graphics.Color.rgb(45, 212, 191))
                .setContentTitle("✅ Setup zip downloaded")
                .setContentText(
                    "$ASSET_NAME is in your Downloads folder. " +
                    "Tap to open it, then give it to Muse " +
                    "with the copied message.")
                .setStyle(android.app.Notification
                    .BigTextStyle().bigText(
                    "$ASSET_NAME is in your Downloads folder. " +
                    "Tap to open it in the file manager, then " +
                    "give it to Muse with the copied message."))
                .setColor(android.graphics.Color.rgb(45, 212, 191))
                .setColorized(true)
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(android.app.Notification.Action
                    .Builder(null, "Open", open).build())
                .build()
            nm.notify(7201, n)
        } catch (_: Exception) { }
    }

    fun download(ctx: Context) {
        try {
            val bytes = ctx.assets.open(ASSET_NAME).use { it.readBytes() }
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, ASSET_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS)
                }
                // Replace an older copy instead of failing
                // or silently keeping the stale zip.
                try {
                    ctx.contentResolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.DISPLAY_NAME + "=?",
                        arrayOf(ASSET_NAME))
                } catch (_: Exception) { }
                values.put(MediaStore.Downloads.IS_PENDING, 1)
                val uri = ctx.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("no Downloads entry")
                ctx.contentResolver.openOutputStream(uri)?.use {
                    it.write(bytes)
                } ?: throw IllegalStateException("cannot write zip")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                ctx.contentResolver.update(uri, values, null, null)
                Toast.makeText(ctx,
                    "Saved to Downloads: $ASSET_NAME — give it to " +
                    "Muse with the pair message.",
                    Toast.LENGTH_LONG).show()
                notifyDownloaded(ctx, uri)
            } else {
                val dir = ctx.getExternalFilesDir(
                    Environment.DIRECTORY_DOWNLOADS)
                val out = File(dir, ASSET_NAME)
                out.writeBytes(bytes)
                Toast.makeText(ctx,
                    "Saved: ${out.absolutePath} — give it to Muse " +
                    "with the pair message.",
                    Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(ctx,
                "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
