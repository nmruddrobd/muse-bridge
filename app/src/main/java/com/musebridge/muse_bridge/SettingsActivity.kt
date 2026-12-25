package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.Toast

/** App Settings: auto-update preferences, beta channel toggle,
 *  permissions shortcut, and setup reset. */
class SettingsActivity : Activity() {

    private var emailView: android.widget.TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Settings", "Updates & preferences",
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Settings")
            })

        val acctCard = Ui.card(root)
        Ui.label(acctCard, "Account")
        Ui.text(acctCard, "Gmail (identity only)", 15.5f, p.text, bold = true)
        Ui.text(acctCard, "Links open under this account. No password, " +
            "no Google permission. Each Gmail keeps its own bridge.",
            13.5f, p.textDim)
        emailView = Ui.text(acctCard,
            Store.get(this, Store.K_EMAIL) ?: "Not picked yet",
            14.5f, p.accent, bold = true)
        Ui.ghostButton(acctCard, "Change Gmail") {
            EmailPicker.pick(this)
        }

        val compCard = Ui.card(root)
        Ui.label(compCard, "Companion apps & Headless")
        Ui.text(compCard, "Remembered companion apps & background behavior",
            15.5f, p.text, bold = true)
        Ui.text(compCard, "Muse Bridge remembers which terminal and power path " +
            "you use, wakes them silently in the background when possible, and " +
            "stays out of your screen in Quiet / Headless mode.",
            13.5f, p.textDim)
        fun terminalSummary(): String {
            val saved = CompanionWatch.rememberedTerminal(this)
            val pref = TerminalApps.preferred(this)
            return when {
                saved != null && pref != null -> "Terminal app: ${pref.label} ($saved)"
                pref != null -> "Terminal app: ${pref.label} (auto-detected)"
                else -> "Terminal app: Auto-detect from watcher"
            }
        }
        val termView = Ui.text(compCard, terminalSummary(), 14f, p.accent, bold = true)
        val powerPath = Store.get(this, "control_path")
            ?: PowerMode.livePath(this) ?: "accessibility"
        Ui.text(compCard, "Control / power path: $powerPath", 13.5f, p.textDim)
        Ui.ghostButton(compCard, "Choose terminal app") {
            TerminalApps.showChooserDialog(this, launchOnPick = false) {
                termView.text = terminalSummary()
            }
        }

        fun addSettingSwitch(
            parent: LinearLayout,
            title: String,
            subtitle: String,
            initial: Boolean,
            onToggle: (Boolean) -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, Ui.dp(this@SettingsActivity, 10),
                    0, Ui.dp(this@SettingsActivity, 10))
            }
            val labelCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            Ui.text(labelCol, title, 15.5f, p.text, bold = true)
            Ui.text(labelCol, subtitle, 13f, p.textDim)
            val sw = Switch(this).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, checked -> onToggle(checked) }
            }
            row.addView(labelCol)
            row.addView(sw)
            parent.addView(row)
        }

        addSettingSwitch(
            compCard,
            "Auto-wake companion apps",
            "Silently wake sshd / Shizuku in the background without opening them on screen",
            Store.isAutoWakeOn(this)
        ) { checked ->
            Store.put(this, Store.K_AUTO_WAKE, if (checked) "1" else "0")
        }

        addSettingSwitch(
            compCard,
            "Quiet / headless mode",
            "Never pop Muse Bridge or floating cards over your screen uninvited",
            Store.isQuietMode(this)
        ) { checked ->
            Store.put(this, Store.K_QUIET_MODE, if (checked) "1" else "0")
        }

        addSettingSwitch(
            compCard,
            "Pause UI taps while I touch screen",
            "Hold automated taps for 5s whenever you are actively touching the phone",
            Store.get(this, Store.K_PAUSE_ON_TOUCH) == "1"
        ) { checked ->
            Store.put(this, Store.K_PAUSE_ON_TOUCH, if (checked) "1" else "0")
        }

        val updCard = Ui.card(root)
        Ui.label(updCard, "App updates")
        Ui.text(updCard, "Installed version: v${UpdateChecker.currentVersion(this)}",
            15f, p.text, bold = true)
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "universal"
        Ui.text(updCard, "Device architecture: $abi (Universal APK)",
            13f, p.textDim)
        Ui.text(updCard, "Stable releases always notify you when a new version " +
            "is published. Turn on Beta updates below if you also want early test builds.",
            13.5f, p.textDim)

        val betaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(this@SettingsActivity, 12),
                0, Ui.dp(this@SettingsActivity, 12))
        }
        val betaLabel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        Ui.text(betaLabel, "Receive beta updates", 15.5f, p.text, bold = true)
        Ui.text(betaLabel, "Include pre-release builds when checking",
            13f, p.textDim)
        val betaSwitch = Switch(this).apply {
            isChecked = Store.get(this@SettingsActivity, Store.K_BETA_UPDATES) == "1"
            setOnCheckedChangeListener { _, isChecked ->
                Store.put(this@SettingsActivity, Store.K_BETA_UPDATES,
                    if (isChecked) "1" else "0")
                Store.remove(this@SettingsActivity, Store.K_UPDATE_LAST_CHECK)
            }
        }
        betaRow.addView(betaLabel)
        betaRow.addView(betaSwitch)
        updCard.addView(betaRow)

        Ui.primaryButton(updCard, "Check for updates now") {
            UpdateChecker.check(this, manual = true)
        }

        val permCard = Ui.card(root)
        Ui.label(permCard, "Device & permissions")
        Ui.text(permCard, "Autostart, battery optimization, Shizuku, and ADB.",
            14f, p.textDim)
        val bulkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Ui.dp(this@SettingsActivity, 10),
                0, Ui.dp(this@SettingsActivity, 10))
        }
        val bulkLabel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        Ui.text(bulkLabel, "Ask before bulk Drive uploads", 15.5f, p.text, bold = true)
        Ui.text(bulkLabel, "Turn off to allow paired Muse to pull large files without asking",
            13f, p.textDim)
        val bulkSwitch = Switch(this).apply {
            isChecked = Store.get(this@SettingsActivity, "bulk_auto_approve") != "1"
            setOnCheckedChangeListener { _, isChecked ->
                Store.put(this@SettingsActivity, "bulk_auto_approve",
                    if (isChecked) "0" else "1")
            }
        }
        bulkRow.addView(bulkLabel)
        bulkRow.addView(bulkSwitch)
        permCard.addView(bulkRow)
        Ui.ghostButton(permCard, "Open Power & Permissions") {
            startActivity(Intent(this, WizardActivity::class.java))
        }

        val fbCard = Ui.card(root)
        Ui.label(fbCard, "Firebase usage")
        Ui.text(fbCard, "How much of your Firebase quota is used",
            15.5f, p.text, bold = true)
        Ui.text(fbCard, "The app cannot read your quota directly — " +
            "Firebase only shows it in its console (or billing API). " +
            "This opens your own project's usage page in the browser, " +
            "signed in with the Gmail set in this app.",
            13.5f, p.textDim)
        val fbProjectId = (Store.get(this, Store.K_FB_PROJECT)
            ?: BridgeClient.fbProjectId(Store.get(this, Store.K_FB_URL)))
            ?.trim()?.lowercase()
            ?.takeIf { it.matches(Regex("[a-z0-9][a-z0-9-]*")) }
        if (fbProjectId != null) {
            Ui.text(fbCard, "Project: $fbProjectId", 13.5f, p.accent,
                bold = true)
        }
        val fbUsageBtn = Ui.ghostButton(fbCard,
            "Open Firebase usage in browser") {
            val consoleUrl = if (fbProjectId != null)
                "https://console.firebase.google.com/project/" +
                    "$fbProjectId/usage"
            else "https://console.firebase.google.com/"
            // Open signed in as the Gmail set in the app: route through
            // Google's account chooser with that email preselected, so
            // the browser does not land on another/no account. Falls
            // back to the plain console URL when no email is stored.
            val email = Store.get(this, Store.K_EMAIL)?.trim()
                ?.takeIf { it.contains("@") }
            val url = if (email != null) {
                val target = android.net.Uri.parse(consoleUrl)
                    .buildUpon()
                    .appendQueryParameter("authuser", email)
                    .build().toString()
                android.net.Uri.parse(
                    "https://accounts.google.com/AccountChooser")
                    .buildUpon()
                    .appendQueryParameter("continue", target)
                    .appendQueryParameter("Email", email)
                    .build().toString()
            } else consoleUrl
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse(url)))
            } catch (e: Exception) {
                Toast.makeText(this, "No browser found to open the link",
                    Toast.LENGTH_SHORT).show()
            }
        }
        // Chart SVG icon on the button, tinted to the app accent.
        try {
            val icon = getDrawable(R.drawable.ic_chart)?.mutate()
            icon?.setTint(p.accent)
            val size = Ui.dp(this, 20)
            icon?.setBounds(0, 0, size, size)
            fbUsageBtn.setCompoundDrawables(icon, null, null, null)
            fbUsageBtn.compoundDrawablePadding = Ui.dp(this, 8)
        } catch (e: Exception) { }

        val resetCard = Ui.card(root)
        Ui.label(resetCard, "Bridge setup")
        Ui.text(resetCard, "Re-run setup steps from the beginning without " +
            "deleting your Google or Firebase projects.", 14f, p.textDim)
        Ui.ghostButton(resetCard, "Reset setup progress") {
            Ui.dialog(this, "Reset setup progress?",
                "This clears local setup ticks on this phone so you can " +
                    "re-verify or rebuild from step 1.",
                "Reset", {
                    val st = SetupState.load(this)
                    SetupState.resetFromScript(this, st)
                    SetupState.resetFirebase(this, SetupState.load(this))
                    Toast.makeText(this, "Setup progress reset",
                        Toast.LENGTH_SHORT).show()
                }, "Cancel", {})
        }
    }

    override fun onResume() {
        super.onResume()
        emailView?.text = Store.get(this, Store.K_EMAIL) ?: "Not picked yet"
    }
}
