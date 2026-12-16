package com.musebridge.muse_bridge

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** Discovers installed terminal apps without hardcoding a single
 *  package name or data path. */
object TerminalApps {

    private val KNOWN_PACKAGES = listOf(
        "com.termux",
        "ai.antigem",
        "com.termux.nix",
        "com.termux.fdroid",
        "com.termux.nightly"
    )

    data class TerminalApp(
        val packageName: String,
        val label: String,
        val launchIntent: Intent
    )

    fun installed(ctx: Context): List<TerminalApp> {
        val pm = ctx.packageManager
        val out = mutableListOf<TerminalApp>()
        for (pkg in KNOWN_PACKAGES) {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: continue
            val label = try {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString().ifEmpty { pkg }
            } catch (_: Exception) {
                pkg
            }
            out.add(TerminalApp(pkg, label, intent))
        }
        return out
    }

    fun isAnyInstalled(ctx: Context): Boolean = installed(ctx).isNotEmpty()

    fun primaryLabel(ctx: Context): String {
        val list = installed(ctx)
        return when (list.size) {
            1 -> list[0].label
            else -> "your terminal"
        }
    }

    fun open(activity: Activity) {
        val list = installed(activity)
        when (list.size) {
            0 -> Toast.makeText(
                activity,
                "Open your terminal app",
                Toast.LENGTH_SHORT
            ).show()
            1 -> activity.startActivity(list[0].launchIntent)
            else -> {
                val names = list.map { it.label }.toTypedArray()
                AlertDialog.Builder(activity)
                    .setTitle("Open terminal")
                    .setItems(names) { _, which ->
                        activity.startActivity(list[which].launchIntent)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    fun showPasteCommandDialog(
        activity: Activity,
        command: String,
        tip: String? = null
    ) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("terminal command", command))
        val apps = installed(activity)
        val appName = if (apps.size == 1) apps[0].label else "your terminal app"
        val msg = buildString {
            append("Command copied!\n\n")
            append("1. Open ").append(appName).append("\n")
            append("2. Paste and press Enter\n")
            append("3. Come back here — done!")
            if (!tip.isNullOrEmpty()) {
                append("\n\n").append(tip)
            }
        }
        val title = if (apps.size == 1) "Paste command in ${apps[0].label}"
        else "Paste command in terminal"
        if (apps.isNotEmpty()) {
            val openLabel = if (apps.size == 1) "Open ${apps[0].label}" else "Open terminal"
            Ui.dialog(
                activity, title, msg,
                openLabel, { open(activity) },
                "Close", null
            )
        } else {
            Ui.dialog(activity, title, msg, "OK", null)
        }
    }
}
