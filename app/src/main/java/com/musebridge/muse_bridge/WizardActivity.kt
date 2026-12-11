package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView

/**
 * First-run permission wizard for always-on operation. Each row shows
 * its live state and opens the exact settings screen. Re-checked on
 * every resume; reachable again from Home.
 */
class WizardActivity : Activity() {

    private lateinit var body: LinearLayout
    private val stateViews = mutableListOf<Pair<TextView, () -> Boolean>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = Ui.screen(this, "Always on", "Keep the bridge awake")
        Ui.text(body, "Android and MIUI both try to put background apps to sleep. " +
            "These four switches are the strongest legal combination to keep " +
            "your bridge reachable. Tap each row, turn it on, come back — " +
            "the row turns green when it is done.", 14.5f)

        row("1 · Notifications",
            "The bridge's face and remote control: ON/OFF and live state.",
            { notificationsOn() }) {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 11)
            }
        }
        row("2 · Battery: No restrictions",
            "Stops MIUI from killing the bridge to save power.",
            { batteryUnrestricted() }) {
            try {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                openAppDetails()
            }
        }
        row("3 · Autostart (MIUI)",
            "Lets the bridge come back after a reboot or a kill.",
            { Store.get(this, Store.K_AUTOSTART_SEEN) == "1" }) {
            Store.put(this, Store.K_AUTOSTART_SEEN, "1")
            val intents = listOf(
                Intent().setComponent(ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
            )
            var opened = false
            for (i in intents) {
                try {
                    i.putExtra("package_name", packageName)
                    startActivity(i); opened = true; break
                } catch (e: Exception) { /* try next */ }
            }
            if (!opened) openAppDetails()
        }
        row("4 · Lock in Recents (optional)",
            "Open Recents, long-press Muse Bridge, tap the lock. Extra safety.",
            { Store.get(this, Store.K_RECENTS_SEEN) == "1" }) {
            Store.put(this, Store.K_RECENTS_SEEN, "1")
            refreshStates()
        }

        row("5 · UI control (Accessibility)",
            "Lets Muse read the screen as a list and tap for you. " +
                "If blocked: App info → ⋮ → Allow restricted settings, then here.",
            { UiTreeService.instance != null }) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                openAppDetails()
            }
        }

        row("6 · Power mode: Shizuku (optional)",
            "Shell-level help if you use Shizuku. State: " +
                PowerMode.shizukuState(this) +
                ". Tap to connect — Allow puts Muse Bridge in Shizuku's list.",
            { PowerMode.shizukuGranted() },
            { "Shizuku: " + when (PowerMode.shizukuState()) {
                "granted" -> "● Connected (shell ready)"
                "running" -> "○ Running, not connected — tap to Allow"
                "installed-not-running" -> "○ Installed, not running — tap to open"
                else -> "○ Not installed — tap to get it" } }) {
            when {
                !PowerMode.shizukuInstalled(this) -> {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://shizuku.rikka.app/download/")))
                    } catch (e: Exception) { openAppDetails() }
                }
                !PowerMode.shizukuRunning() -> {
                    try {
                        startActivity(packageManager.getLaunchIntentForPackage(
                            "moe.shizuku.privileged.api"))
                    } catch (e: Exception) { openAppDetails() }
                }
                else -> PowerMode.requestShizuku()
            }
        }
        row("7 · Power mode: ADB (optional)",
            "Pair with this phone's wireless debugging inside the app — " +
                "no PC, no Shizuku. Developer options → Wireless debugging → " +
                "Pair device with pairing code, then tap here and enter " +
                "the pairing port and 6-digit code (port,code).",
            { Store.get(this, Store.K_ADB_STATE) == "connected" },
            { "ADB: " + when (Store.get(this, Store.K_ADB_STATE)) {
                "connected" -> "● Connected (shell ready)"
                "paired" -> "○ Paired, not connected — connect port দাও"
                else -> "○ Not connected — tap to pair" } }) {
            val input = android.widget.EditText(this).apply {
                hint = "pairing port,code  e.g. 37123,123456"
                inputType = android.text.InputType.TYPE_CLASS_TEXT
            }
            Ui.dialog(this, "ADB pairing",
                "Enter pairing port and code from Wireless debugging. " +
                    "After pairing, connect with the connect port shown " +
                    "on the Wireless debugging screen: connect,port",
                "Pair / Connect", {
                    val value = input.text.toString().trim()
                    kotlin.concurrent.thread {
                        val result = if (value.startsWith("connect")) {
                            val port = value.substringAfter(",").trim().toIntOrNull() ?: 0
                            AdbClient.connect(this, port)
                        } else {
                            val parts = value.split(",")
                            val port = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                            val code = parts.getOrNull(1)?.trim() ?: ""
                            AdbClient.pair(this, port, code)
                        }
                        runOnUiThread {
                            android.widget.Toast.makeText(this, result,
                                android.widget.Toast.LENGTH_LONG).show()
                            refreshStates()
                        }
                    }
                }, "Developer options", {
                    try {
                        startActivity(Intent(
                            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    } catch (e: Exception) { openAppDetails() }
                }, input)
        }

        Ui.primaryButton(body, "Check Shizuku / ADB status") {
            refreshStates()
            val msg = "Shizuku: ${PowerMode.shizukuState()}" +
                (if (PowerMode.shizukuGranted())
                    " (uid ${PowerMode.shizukuUid()})" else "") +
                "\nADB: ${Store.get(this, Store.K_ADB_STATE) ?: "not connected"}"
            Ui.dialog(this, "Power mode status", msg, "OK", null)
        }
        Ui.primaryButton(body, "Done — back to Home") {
            Store.put(this, Store.K_WIZARD_DONE, "1")
            finish()
        }
        Ui.animateIn(body)
    }

    override fun onResume() {
        super.onResume()
        refreshStates()
    }

    private val statusViews = mutableListOf<Pair<android.widget.TextView, () -> String>>()

    private fun row(title: String, sub: String, done: () -> Boolean,
                    status: (() -> String)? = null, onTap: () -> Unit) {
        val card = Ui.card(body)
        Ui.text(card, title, 16f, Ui.palette(this).text, bold = true)
        Ui.text(card, sub, 13.5f)
        if (status != null) {
            val st = Ui.text(card, status(), 14f,
                Ui.palette(this).accent, bold = true)
            statusViews.add(st to status)
        }
        val state = Ui.text(card, "", 13.5f)
        stateViews.add(state to done)
        card.setOnClickListener { onTap() }
    }

    private fun refreshStates() {
        val p = Ui.palette(this)
        for ((view, done) in stateViews) {
            val ok = try { done() } catch (e: Exception) { false }
            view.text = if (ok) "● Done" else "○ Tap to open settings"
            view.setTextColor(if (ok) p.success else p.accent)
        }
        for ((view, status) in statusViews) {
            view.text = try { status() } catch (e: Exception) { "" }
        }
    }

    private fun notificationsOn(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 33) return true
        return checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun batteryUnrestricted(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun openAppDetails() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")))
    }
}
