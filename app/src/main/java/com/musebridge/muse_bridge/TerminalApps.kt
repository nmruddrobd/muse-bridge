package com.musebridge.muse_bridge

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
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
                val p = Ui.palette(activity)
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Ui.rounded(activity, p.surface, 22, p.surfaceStroke)
                    setPadding(
                        Ui.dp(activity, 22), Ui.dp(activity, 20),
                        Ui.dp(activity, 22), Ui.dp(activity, 14)
                    )
                }
                Ui.text(card, "Open terminal", 19f, p.text, bold = true)
                Ui.text(card, "Choose which terminal app to open.", 13.5f, p.textDim)
                val dlg = AlertDialog.Builder(activity).setView(card).create()
                dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                for (app in list) {
                    Ui.ghostButton(card, app.label) {
                        dlg.dismiss()
                        activity.startActivity(app.launchIntent)
                    }
                }
                val cancelRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                cancelRow.addView(Button(activity).apply {
                    text = "Cancel"
                    isAllCaps = false
                    setTextColor(p.textDim)
                    background = Ui.rounded(activity, Color.TRANSPARENT, 12, p.textDim)
                    minHeight = Ui.dp(activity, 42)
                    minimumHeight = Ui.dp(activity, 42)
                    setPadding(Ui.dp(activity, 14), Ui.dp(activity, 4), Ui.dp(activity, 14), Ui.dp(activity, 4))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, Ui.dp(activity, 8), 0, Ui.dp(activity, 4)) }
                    setOnClickListener { dlg.dismiss() }
                })
                card.addView(cancelRow)
                dlg.show()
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
