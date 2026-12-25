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
 *  package name or data path, and remembers the user's chosen app. */
object TerminalApps {

    private val KNOWN_PACKAGES = listOf(
        "com.termux",
        "ai.antigem",
        "com.termux.nix",
        "com.termux.fdroid",
        "com.termux.nightly",
        "com.android.virtualization.terminal",
        "in.sunilpaulmathew.ashell",
        "jackpal.androidterm",
        "com.offsec.nethunter"
    )

    private val EXCLUDED_SUFFIXES = listOf(
        ".x11", ".api", ".boot", ".styling", ".widget", ".float", ".tasker", ".window"
    )

    private fun isLikelyTerminalPackage(pkg: String): Boolean {
        val low = pkg.lowercase()
        if (low.contains("vpn") || low.contains("proxy")) return false
        if (EXCLUDED_SUFFIXES.any { low.endsWith(it) }) return false
        return low == "com.termux" ||
            low.startsWith("com.termux.") ||
            low == "ai.antigem" ||
            low.endsWith(".terminal") ||
            low.endsWith(".termux") ||
            low.contains("ashell") ||
            low.contains("nethunter")
    }

    data class TerminalApp(
        val packageName: String,
        val label: String,
        val launchIntent: Intent
    )

    fun installed(ctx: Context): List<TerminalApp> {
        val pm = ctx.packageManager
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<TerminalApp>()

        fun tryAdd(pkg: String) {
            if (pkg == ctx.packageName || !seen.add(pkg)) return
            val intent = pm.getLaunchIntentForPackage(pkg) ?: return
            val label = try {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString().ifEmpty { pkg }
            } catch (_: Exception) {
                pkg
            }
            out.add(TerminalApp(pkg, label, intent))
        }

        // Put remembered package first if still installed.
        CompanionWatch.rememberedTerminal(ctx)?.let { tryAdd(it) }
        for (pkg in KNOWN_PACKAGES) tryAdd(pkg)

        // Discover custom terminal/shell apps via MAIN/LAUNCHER query.
        try {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(mainIntent, 0)) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (isLikelyTerminalPackage(pkg)) {
                    tryAdd(pkg)
                }
            }
        } catch (_: Exception) { }

        return out
    }

    fun isAnyInstalled(ctx: Context): Boolean = installed(ctx).isNotEmpty()

    /** The user's remembered terminal app if set & installed, else the sole installed one. */
    fun preferred(ctx: Context): TerminalApp? {
        val list = installed(ctx)
        val remembered = CompanionWatch.rememberedTerminal(ctx)
        if (remembered != null) {
            list.firstOrNull { it.packageName == remembered }?.let { return it }
        }
        return if (list.size == 1) list[0] else null
    }

    fun primaryLabel(ctx: Context): String {
        preferred(ctx)?.let { return it.label }
        val list = installed(ctx)
        return if (list.size == 1) list[0].label else "your terminal"
    }

    fun open(activity: Activity) {
        preferred(activity)?.let {
            activity.startActivity(it.launchIntent)
            return
        }
        val list = installed(activity)
        when (list.size) {
            0 -> Toast.makeText(
                activity,
                "Open your terminal app",
                Toast.LENGTH_SHORT
            ).show()
            1 -> {
                CompanionWatch.rememberTerminal(activity, list[0].packageName)
                activity.startActivity(list[0].launchIntent)
            }
            else -> showChooserDialog(activity, launchOnPick = true, onPicked = null)
        }
    }

    fun showChooserDialog(
        activity: Activity,
        launchOnPick: Boolean = false,
        onPicked: ((TerminalApp?) -> Unit)? = null
    ) {
        val list = installed(activity)
        val p = Ui.palette(activity)
        val currentPkg = CompanionWatch.rememberedTerminal(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(activity, p.surface, 22, p.surfaceStroke)
            setPadding(
                Ui.dp(activity, 22), Ui.dp(activity, 20),
                Ui.dp(activity, 22), Ui.dp(activity, 14)
            )
        }
        Ui.text(card, "Choose terminal app", 19f, p.text, bold = true)
        Ui.text(card, "Muse Bridge remembers this app for SSH checks and silent auto-wake.",
            13.5f, p.textDim)
        val dlg = AlertDialog.Builder(activity).setView(card).create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        for (app in list) {
            val suffix = if (app.packageName == currentPkg) " ✓" else ""
            Ui.ghostButton(card, "${app.label}$suffix") {
                CompanionWatch.rememberTerminal(activity, app.packageName)
                dlg.dismiss()
                onPicked?.invoke(app)
                if (launchOnPick) activity.startActivity(app.launchIntent)
            }
        }
        if (!launchOnPick && currentPkg != null) {
            Ui.ghostButton(card, "Auto-detect from watcher") {
                CompanionWatch.rememberTerminal(activity, null)
                dlg.dismiss()
                onPicked?.invoke(null)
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

    fun showPasteCommandDialog(
        activity: Activity,
        command: String,
        tip: String? = null
    ) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("terminal command", command))
        val pref = preferred(activity)
        val apps = installed(activity)
        val appName = pref?.label ?: if (apps.size == 1) apps[0].label else "your terminal app"
        val msg = buildString {
            append("Command copied!\n\n")
            append("1. Open ").append(appName).append("\n")
            append("2. Paste and press Enter\n")
            append("3. Come back here — done!")
            if (!tip.isNullOrEmpty()) {
                append("\n\n").append(tip)
            }
        }
        val title = "Paste command in $appName"
        if (apps.isNotEmpty()) {
            val openLabel = if (pref != null) "Open ${pref.label}"
            else if (apps.size == 1) "Open ${apps[0].label}" else "Open terminal"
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
