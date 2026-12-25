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
    private lateinit var section: LinearLayout
    private val sections = mutableListOf<LinearLayout>()
    private val tabViews = mutableListOf<android.widget.TextView>()
    private val stateViews =
        mutableListOf<Pair<TextView, () -> String>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = Ui.screen(this, "Permissions", "Bridge permissions",
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Permissions") })
        // Category tabs: Always-on / Control / Power
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        body.addView(tabBar)
        val names = listOf("Always-on", "Control", "Power")
        for ((i, name) in names.withIndex()) {
            val tab = Ui.text(tabBar, name, 15f, bold = true)
            tab.setPadding(Ui.dp(this, 18), Ui.dp(this, 10),
                Ui.dp(this, 18), Ui.dp(this, 10))
            tab.setOnClickListener { showSection(i) }
            tabViews.add(tab)
        }
        section = newSection()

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
            "Lets the bridge come back after a reboot or a kill. " +
                "Tap to open the MIUI screen and turn it ON — " +
                "the app reads the toggle there and verifies it.",
            { when (HealthCheck.item(this,
                    HealthCheck.AUTOSTART).status) {
                HealthCheck.Status.OK -> true
                HealthCheck.Status.BROKEN -> false
                HealthCheck.Status.STALE -> "check"
                else -> "check"
            } },
            { "Autostart: " +
                HealthCheck.item(this, HealthCheck.AUTOSTART).reason }) {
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
            "Open Recents, long-press Muse Bridge, tap the lock. " +
                "Extra safety. The app cannot verify the lock, " +
                "so it never claims Done for this.",
            { "check" }) {
            refreshStates()
        }

        section = newSection()
        row("5 · Control path: Accessibility (baseline)",
            "Lets Muse read the screen as a list and tap for you. " +
                "If blocked: App info → ⋮ → Allow restricted settings, then here.",
            { UiTreeService.instance != null }) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                openAppDetails()
            }
        }

        // Per-tool toggles: shell is OFF until the user turns it on.
        fun toolRow(title: String, desc: String, key: String, defaultOn: Boolean) {
            val p = Ui.palette(this)
            val card = Ui.card(section, marginBottom = 14)
            val h = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            Ui.text(left, title, 16f, p.text, bold = true)
            Ui.text(left, desc, 13f, p.textDim)
            val sw = android.widget.Switch(this).apply {
                isChecked = (Store.get(this@WizardActivity, key)
                    ?: if (defaultOn) "1" else "0") == "1"
                setOnCheckedChangeListener { _, checked ->
                    Store.put(this@WizardActivity, key,
                        if (checked) "1" else "0")
                    refreshStates()
                }
            }
            h.addView(left)
            h.addView(sw)
            card.addView(h)
            card.setOnClickListener { sw.toggle() }
        }
        toolRow("Tool · Tap & swipe", "Allow tapping and scrolling on screen.", "tool_tap", true)
        toolRow("Tool · Type text", "Allow typing text into fields.", "tool_type", true)
        toolRow("Tool · Shell commands (power)", "Allow shell access via Shizuku or ADB.", "tool_shell", false)

        section = newSection()
        // Power tabs (owner's design): Shizuku | ADB side by
        // side on top, active one coloured, one test at a time.
        val powerTabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        section.addView(powerTabs)
        val shizukuBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        val adbBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        val tabShizuku = android.widget.Button(this).apply {
            text = "6 · Shizuku"; isAllCaps = false; textSize = 15f
            minHeight = Ui.dp(this@WizardActivity, 46)
            minimumHeight = Ui.dp(this@WizardActivity, 46)
            setPadding(Ui.dp(this@WizardActivity, 10), Ui.dp(this@WizardActivity, 4),
                Ui.dp(this@WizardActivity, 10), Ui.dp(this@WizardActivity, 4))
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabAdb = android.widget.Button(this).apply {
            text = "7 · ADB"; isAllCaps = false; textSize = 15f
            minHeight = Ui.dp(this@WizardActivity, 46)
            minimumHeight = Ui.dp(this@WizardActivity, 46)
            setPadding(Ui.dp(this@WizardActivity, 10), Ui.dp(this@WizardActivity, 4),
                Ui.dp(this@WizardActivity, 10), Ui.dp(this@WizardActivity, 4))
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun showPower(which: Int) {
            val p = Ui.palette(this)
            shizukuBox.visibility = if (which == 0)
                android.view.View.VISIBLE else android.view.View.GONE
            adbBox.visibility = if (which == 1)
                android.view.View.VISIBLE else android.view.View.GONE
            listOf(tabShizuku, tabAdb).forEachIndexed { i, b ->
                if (i == which) {
                    b.setTextColor(p.onAccent)
                    b.background = Ui.rounded(this, p.accent, 14)
                } else {
                    b.setTextColor(p.textDim)
                    b.background = Ui.rounded(this, p.surface, 14,
                        p.surfaceStroke)
                }
            }
            refreshStates()
        }
        tabShizuku.setOnClickListener { showPower(0) }
        tabAdb.setOnClickListener { showPower(1) }
        powerTabs.addView(tabShizuku); powerTabs.addView(tabAdb)
        section.addView(shizukuBox); section.addView(adbBox)
        section = shizukuBox
        row("6 · Control path: Shizuku",
            "Shell-level help if you use Shizuku. State: " +
                PowerMode.shizukuState(this) +
                ". Tap to connect — Allow puts Muse Bridge in Shizuku's list.",
            { PowerMode.shizukuGranted() },
            { if (PowerMode.shizukuGranted()) "Shizuku: ● Connected (shell ready)"
              else "Shizuku: " + when (PowerMode.shizukuState(this)) {
                "granted" -> "● Connected (shell ready)"
                "running" -> "○ Running, not connected — tap to Allow"
                "installed-not-running" -> "○ Installed, not running — tap to open"
                else -> "○ Not installed — tap to get it" } }) {
            when {
                PowerMode.shizukuGranted() -> {
                    CompanionWatch.rememberControlPath(
                        this, PowerMode.PATH_SHIZUKU, "moe.shizuku.privileged.api")
                }
                !PowerMode.shizukuInstalled(this) -> {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://shizuku.rikka.app/download/")))
                    } catch (e: Exception) { openAppDetails() }
                }
                !PowerMode.shizukuRunning() -> {
                    CompanionWatch.rememberControlPath(
                        this, PowerMode.PATH_SHIZUKU, "moe.shizuku.privileged.api")
                    try {
                        startActivity(packageManager.getLaunchIntentForPackage(
                            "moe.shizuku.privileged.api"))
                    } catch (e: Exception) { openAppDetails() }
                }
                else -> {
                    CompanionWatch.rememberControlPath(
                        this, PowerMode.PATH_SHIZUKU, "moe.shizuku.privileged.api")
                    PowerMode.requestShizuku()
                }
            }
        }
        section = adbBox
        row("7 · Control path: ADB",
            "Pair with this phone's wireless debugging inside the app — " +
                "no PC, no Shizuku. Developer options → Wireless debugging → " +
                "Pair device with pairing code, then tap here and enter " +
                "the pairing port and 6-digit code (port,code).",
            { HealthCheck.item(this, HealthCheck.ADB).status ==
                HealthCheck.Status.OK },
            { "ADB: " +
                HealthCheck.item(this, HealthCheck.ADB).reason +
                " (" + HealthCheck.ageText(
                    HealthCheck.item(this, HealthCheck.ADB)
                        .checkedAt) + ")" }) {
            val input = android.widget.EditText(this).apply {
                hint = "pairing port,code  e.g. 37123,123456"
                inputType = android.text.InputType.TYPE_CLASS_TEXT
            }
            Ui.dialog(this, "ADB pairing",
                "Start pairing and a notification appears. Open " +
                    "Wireless debugging → Pair device with pairing " +
                    "code, put the 6-digit code in the notification " +
                    "— pairing and connecting happen by themselves. " +
                    "Manual: type port,code or connect,port, then " +
                    "tap Manual.",
                "Start pairing (notification)", {
                    AdbPairing.start(this)
                }, "Manual port,code", {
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
                }, input)
        }

        // One test at a time, inside its own tab.
        section = shizukuBox
        Ui.ghostButton(section, "Test Shizuku") {
            if (PowerMode.shizukuGranted()) {
                CompanionWatch.rememberControlPath(
                    this, PowerMode.PATH_SHIZUKU, "moe.shizuku.privileged.api")
            }
            refreshStates()
            val msg = "Shizuku: ${PowerMode.shizukuState(this)}" +
                (if (PowerMode.shizukuGranted())
                    " — connected, shell ready (uid " +
                        "${PowerMode.shizukuUid()})"
                 else " — not connected yet")
            Ui.dialog(this, "Shizuku test", msg, "OK", null)
        }
        section = adbBox
        Ui.ghostButton(section, "Test ADB") {
            kotlin.concurrent.thread {
                val msg = AdbClient.test(this)
                val ok = msg.contains("✓")
                if (ok) {
                    CompanionWatch.rememberControlPath(this, PowerMode.PATH_ADB)
                }
                HealthCheck.recordProbe(this, HealthCheck.ADB, ok, msg)
                runOnUiThread {
                    refreshStates()
                    Ui.dialog(this, "ADB test", msg, "OK", null)
                }
            }
        }
        showPower(intent.getIntExtra("power",
            if (PowerMode.shizukuGranted() ||
                Store.get(this, Store.K_ADB_STATE) != "connected") 0 else 1))
        Ui.primaryButton(body, "Done — back to Home") {
            Store.put(this, Store.K_WIZARD_DONE, "1")
            finish()
        }
        Ui.animateIn(body)
    }

    override fun onResume() {
        super.onResume()
        // Gate card sends the user straight to the chosen path.
        showSection(intent.getIntExtra("section", 0))
        refreshStates()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int,
                                  data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == EmailPicker.REQ_PICK_EMAIL) {
            EmailPicker.handleResult(this, resultCode, data)
            recreate()
        }
    }

    private fun newSection(): LinearLayout {
        val sec = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(sec)
        sections.add(sec)
        return sec
    }

    private fun showSection(index: Int) {
        val p = Ui.palette(this)
        for ((i, sec) in sections.withIndex()) {
            sec.visibility = if (i == index)
                android.view.View.VISIBLE else android.view.View.GONE
        }
        for ((i, tab) in tabViews.withIndex()) {
            tab.setTextColor(if (i == index) p.accent else p.textDim)
            tab.background = if (i == index)
                Ui.rounded(this, p.surface, 14, p.accent) else null
        }
        refreshStates()
    }

    private val statusViews = mutableListOf<Pair<android.widget.TextView, () -> String>>()

    private fun row(title: String, sub: String, done: () -> Any,
                    status: (() -> String)? = null, onTap: () -> Unit) {
        val card = Ui.card(section)
        Ui.text(card, title, 16f, Ui.palette(this).text, bold = true)
        Ui.text(card, sub, 13.5f)
        if (status != null) {
            val st = Ui.text(card, status(), 14f,
                Ui.palette(this).accent, bold = true)
            statusViews.add(st to status)
        }
        val state = Ui.text(card, "", 13.5f)
        stateViews.add(state to {
            when (val v = done()) {
                is String -> v
                true -> "done"
                else -> "todo"
            }
        })
        card.setOnClickListener { onTap() }
    }

    private fun refreshStates() {
        // Tab switch speed (owner, 2026-12-13): only the
        // visible section's rows re-check. Hidden tabs keep
        // their last state and refresh when shown — a tab
        // tap no longer runs every check in the screen.
        val p = Ui.palette(this)
        for ((view, done) in stateViews) {
            if (!view.isShown) continue
            val state = try { done() } catch (e: Exception) { "todo" }
            view.text = when (state) {
                "done" -> "● Done — verified"
                "check" -> "◐ Check it yourself — app cannot verify"
                else -> "○ Tap to open settings"
            }
            view.setTextColor(when (state) {
                "done" -> p.success
                "check" -> p.error
                else -> p.accent
            })
        }
        for ((view, status) in statusViews) {
            if (!view.isShown) continue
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
