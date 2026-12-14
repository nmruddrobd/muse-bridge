package com.musebridge.muse_bridge

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** On-phone activity log: what the bridge did, kept in the app's own
 *  storage (last 200 lines), readable without internet. */
object BridgeLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "bridge.log")

    fun add(ctx: Context, event: String) {
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val f = file(ctx)
            val lines = if (f.exists()) f.readLines() else emptyList()
            val clean = event.map { ch ->
                if (ch == '\uFFFD' || (ch < ' ' && ch != '\t'))
                    '·' else ch
            }.joinToString("")
            val kept = (lines + "$stamp  $clean").takeLast(200)
            f.writeText(kept.joinToString("\n") + "\n")
        } catch (e: Exception) { /* logging must never break the bridge */ }
    }

    fun read(ctx: Context): List<String> = try {
        val f = file(ctx)
        if (f.exists()) f.readLines().filter { it.isNotBlank() }.reversed()
        else emptyList()
    } catch (e: Exception) {
        emptyList()
    }
}
