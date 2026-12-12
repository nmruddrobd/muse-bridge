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
        "automatically before touching the phone."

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
                val uri = ctx.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("no Downloads entry")
                ctx.contentResolver.openOutputStream(uri)?.use {
                    it.write(bytes)
                } ?: throw IllegalStateException("cannot write zip")
                Toast.makeText(ctx,
                    "Saved to Downloads: $ASSET_NAME — give it to " +
                    "Muse with the pair message.",
                    Toast.LENGTH_LONG).show()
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
