package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

/** Muse Bridge — home.
 *  Hero with the living bridge mark, a live status card (Termux SSH +
 *  Google bridge state), one primary action that follows the state,
 *  then the way into each room. */
class MainActivity : Activity() {

    private var drawerEmail: TextView? = null
    private var drawerStatus: TextView? = null
    private lateinit var mapView: BridgeMapView
    private lateinit var legendBox: LinearLayout
    private var sshAwake: Boolean? = null
    private lateinit var journeyViews: HomeJourneyCard.Views
    private var coachGuide: CoachGuide? = null
    private var callerAlive: Boolean? = null
    private var firebaseOk: Boolean? = null
    private var sheetOk: Boolean? = null
    private var tokenOk: Boolean? = null
    private var permPopupShown = false
    private lateinit var primaryBtn: Button
    private lateinit var pasteBtn: Button
    private lateinit var signOutBtn: Button
    private lateinit var bridgeToggle: BridgeToggleView
    private lateinit var bridgeToggleLabel: TextView
    private var drawerToggle: BridgeToggleView? = null
    private var drawerToggleLabel: TextView? = null
    private lateinit var updateBtn: Button
    private lateinit var fastBtn: Button
    private lateinit var reauthBtn: Button
    private var controlPopup: android.app.AlertDialog? = null
    private var termuxPopup: android.app.AlertDialog? = null
    private var termuxPopupShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A background check must never kill the app.
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            try { BridgeLog.add(this, "Caught: ${e.message?.take(80)}") }
            catch (x: Exception) { }
        }
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Muse Bridge", "Your private bridge", headerRight = { slot ->
            bridgeToggleLabel = TextView(this).apply {
                text = "OFF"
                textSize = 13f
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.BOLD)
                setPadding(0, 0, Ui.dp(this@MainActivity, 8), 0)
            }
            slot.addView(bridgeToggleLabel)
            bridgeToggle = BridgeToggleView(this)
            slot.addView(bridgeToggle, LinearLayout.LayoutParams(
                Ui.dp(this, 58), Ui.dp(this, 34)))
            val tap = android.view.View.OnClickListener { toggleBridge() }
            bridgeToggle.setOnClickListener(tap)
            bridgeToggleLabel.setOnClickListener(tap)
        }, drawer = { side, drawerLayout -> buildDrawer(side, drawerLayout) })

        // — 3-step journey bar + 1-tap diagnostic —
        journeyViews = HomeJourneyCard.build(this, root) { refreshMap() }
        coachGuide = CoachGuide(this, root, delayMs = 12_000L) {
            when {
                !Store.hasEmail(this) ->
                    primaryBtn to "Pick your Gmail first to start setup."
                !Store.isSetUp(this) || !SetupState.firebaseReady(this) ->
                    primaryBtn to "Continue setting up your Google + Firebase bridge."
                sshAwake != true ->
                    journeyViews.steps[0] to "Wake up Termux SSH so Muse can reach this phone."
                else -> null
            }
        }

        // — Hero —
        val hero = Ui.card(root)
        mapView = BridgeMapView(this)
        mapView.onNodeTap = { node -> onMapNode(node) }
        hero.addView(mapView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 300)))
        Ui.text(hero, "Your phone. Your server.", 19f, p.text, bold = true).apply {
            gravity = Gravity.CENTER
        }
        Ui.text(hero, "No one else in between — no relay, no VPS. " +
            "Just this phone and the callers you name.", 14f).apply { gravity = Gravity.CENTER }
        legendBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        hero.addView(legendBox)

        // — Primary action (follows sign-in / setup state) —
        primaryBtn = Ui.primaryButton(root, "Pick my Gmail") {
            when {
                !PowerMode.controlReady(this) ->
                    showControlGatePopup()
                !Store.hasEmail(this) -> {
                    // No permission dialog before the first job:
                    // notifications are asked later, when the
                    // bridge is turned on and they mean something.
                    EmailPicker.pick(this)
                }
                !Store.isSetUp(this) ||
                    !SetupState.firebaseReady(this) ->
                    showServerPopup()
                else -> showToken()
            }
        }
        pasteBtn = Ui.ghostButton(root, "Type my Gmail instead") {
            EmailPicker.askManually(this)
        }
        Ui.animateIn(root)
    }



    /** Continue setup first asks the server (owner's design):
     *  Own server (Firebase, private) or Other server (free
     *  public MQTT broker HiveMQ/EMQX, one click, encrypted).
     *  Choose, then setup proceeds following that choice. */
    private fun hasMuseKey(): Boolean =
        Store.get(this, Store.K_CALLER_KEY) != null ||
            (Store.get(this, Store.K_CALLER_KEYS)?.contains("ssh-") == true)

    private fun maybeShowTermuxPopup() {
        if (termuxPopupShown) return
        if (Store.get(this, "termux_prompt_done") == "1") return
        if (sshAwake == null || sshAwake == true || hasMuseKey()) return
        val termuxInstalled = TerminalApps.isAnyInstalled(this)
        if (termuxInstalled) return
        if (termuxPopup?.isShowing == true) return
        termuxPopupShown = true
        val p = Ui.palette(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.rounded(this@MainActivity, p.surface, 22,
                p.surfaceStroke)
            setPadding(Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 18))
        }
        val icon = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_termux)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        card.addView(icon, LinearLayout.LayoutParams(
            Ui.dp(this, 68), Ui.dp(this, 68)).apply {
            setMargins(0, 0, 0, Ui.dp(this@MainActivity, 12))
        })
        Ui.text(card, "Is Termux installed?", 19f, p.text, bold = true).apply {
            gravity = Gravity.CENTER
        }
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        Ui.text(card, "Muse Bridge uses Termux SSH on your phone. " +
            "Have you already installed Termux?\n" +
            "(If No: download the $abi or universal APK from GitHub Releases.)", 14.5f).apply {
            gravity = Gravity.CENTER
        }
        val dontAsk = android.widget.CheckBox(this).apply {
            text = "Don't ask again"
            textSize = 13.5f
            setTextColor(p.textDim)
            setPadding(Ui.dp(this@MainActivity, 4),
                Ui.dp(this@MainActivity, 10), 0, 0)
        }
        card.addView(dontAsk, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@MainActivity, 14), 0, 0)
        }
        fun saveIfChecked() {
            if (dontAsk.isChecked)
                Store.put(this@MainActivity, "termux_prompt_done", "1")
        }
        val noBtn = Button(this).apply {
            text = "No"; isAllCaps = false; textSize = 15f
            setTextColor(p.text)
            background = Ui.rounded(this@MainActivity, p.bgTop, 14,
                p.surfaceStroke)
            setOnClickListener {
                saveIfChecked()
                termuxPopup?.dismiss(); termuxPopup = null
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        android.net.Uri.parse(
                            "https://github.com/termux/termux-app/releases")))
                } catch (_: Exception) { }
            }
        }
        val yesBtn = Button(this).apply {
            text = "Yes"; isAllCaps = false; textSize = 15f
            setTextColor(p.onAccent)
            background = Ui.rounded(this@MainActivity, p.accent, 14)
            setOnClickListener {
                saveIfChecked()
                termuxPopup?.dismiss(); termuxPopup = null
                startActivity(Intent(this@MainActivity,
                    GuideActivity::class.java))
            }
        }
        listOf(noBtn, yesBtn).forEach {
            it.minHeight = Ui.dp(this, 48)
            it.minimumHeight = Ui.dp(this, 48)
            it.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4))
        }
        row.addView(noBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(0, 0, Ui.dp(this@MainActivity, 6), 0) })
        row.addView(yesBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(Ui.dp(this@MainActivity, 6), 0, 0, 0) })
        card.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        termuxPopup = android.app.AlertDialog.Builder(this)
            .setView(card).setCancelable(false).create().also { dlg ->
            dlg.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT))
            dlg.show()
        }
    }

    private fun showServerPopup() {
        val p = Ui.palette(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@MainActivity, p.surface, 22,
                p.surfaceStroke)
            setPadding(Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 20),
                Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 16))
        }
        Ui.text(card, "Choose your server", 19f, p.text, bold = true)
        Ui.text(card, "Where will your bridge data travel?", 14.5f)
        lateinit var dlg: android.app.AlertDialog
        fun option(title: String, body: String, choice: String) {
            val b = Button(this).apply {
                text = title; isAllCaps = false; textSize = 15f
                setTextColor(p.onAccent)
                background = Ui.rounded(this@MainActivity, p.accent, 14)
                setOnClickListener {
                    Store.put(this@MainActivity, "server_choice", choice)
                    dlg.dismiss()
                    startActivity(Intent(this@MainActivity,
                        SetupActivity::class.java))
                }
            }
            card.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Ui.dp(this, 52)).apply {
                setMargins(0, Ui.dp(this@MainActivity, 12), 0,
                    Ui.dp(this@MainActivity, 4)) })
            Ui.text(card, body, 13.5f)
        }
        option("Own server",
            "In your own Google account. Most private. " +
                "Setup step 6 builds it (free).", "own")
        option("Other server — not safe",
            "A free public server anyone can use. No " +
                "account, ready in one click — but it is NOT " +
                "safe like your own: other people share the " +
                "same server. Your data is encrypted, yet " +
                "Own server is the safe choice.", "other")
        dlg = android.app.AlertDialog.Builder(this)
            .setView(card).create()
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT))
        dlg.show()
    }

    /** Control-path gate as a popup (owner's design, replacing
     *  both the Home card and the old UI-control dialog): on
     *  opening the app, and whenever the user tries to proceed
     *  without a path, Accessibility | ADB | Shizuku appear
     *  together in a popup. One must be chosen and set up —
     *  the popup is not dismissible, choosing a path opens its
     *  setup, and returning without finishing brings it back. */
    private fun showControlGatePopup() {
        if (PowerMode.controlReady(this)) {
            controlPopup?.dismiss(); controlPopup = null; return
        }
        if (PowerMode.accessibilityEnabledInSettings(this)) {
            // Enabled in Settings but not yet rebound (app update):
            // rescue-toggle via Shizuku/ADB if available and give
            // Android a moment before blocking with the gate.
            autoEnableUiControl()
            android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed({
                    if (!isFinishing &&
                        !PowerMode.controlReady(this)) {
                        showControlGatePopupNow()
                    } else {
                        controlPopup?.dismiss(); controlPopup = null
                    }
                }, 3000)
            return
        }
        showControlGatePopupNow()
    }

    private fun showControlGatePopupNow() {
        if (PowerMode.controlReady(this)) {
            controlPopup?.dismiss(); controlPopup = null; return
        }
        if (controlPopup?.isShowing == true) return
        val p = Ui.palette(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@MainActivity, p.surface, 22,
                p.surfaceStroke)
            setPadding(Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 20),
                Ui.dp(this@MainActivity, 22),
                Ui.dp(this@MainActivity, 16))
        }
        Ui.text(card, "How Muse controls this phone", 19f, p.text,
            bold = true)
        Ui.text(card, "Choose ONE path and set it up — the app " +
            "cannot run without one. Accessibility is the " +
            "baseline every phone has; ADB or Shizuku also " +
            "switch it on for you.", 14.5f)
        val chosen = Store.get(this, "control_path")
        val live = PowerMode.livePath(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        card.addView(row)
        lateinit var dlg: android.app.AlertDialog
        fun pathBtn(label: String, path: String, open: () -> Unit) {
            val active = path == chosen || path == live
            val b = Button(this).apply {
                text = label; isAllCaps = false; textSize = 13.5f
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.BOLD)
                setTextColor(if (active) p.onAccent else p.accent)
                background = if (active)
                    android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable
                            .Orientation.LEFT_RIGHT,
                        intArrayOf(p.accentDeep, p.accent)).apply {
                        cornerRadius =
                            Ui.dp(this@MainActivity, 14).toFloat()
                    }
                else Ui.rounded(this@MainActivity,
                    android.graphics.Color.TRANSPARENT, 14, p.accent)
                setOnClickListener {
                    Store.put(this@MainActivity, "control_path", path)
                    dlg.dismiss(); controlPopup = null
                    open()
                }
            }
            b.minWidth = 0
            b.minimumWidth = 0
            b.minHeight = Ui.dp(this, 48)
            b.minimumHeight = Ui.dp(this, 48)
            b.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4))
            row.addView(b, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(Ui.dp(this@MainActivity, 3),
                    Ui.dp(this@MainActivity, 10),
                    Ui.dp(this@MainActivity, 3),
                    Ui.dp(this@MainActivity, 6)) })
        }
        pathBtn("Accessibility", PowerMode.PATH_ACCESSIBILITY) {
            try {
                startActivity(Intent(
                    android.provider.Settings
                        .ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) { /* settings manually */ }
        }
        pathBtn("ADB", PowerMode.PATH_ADB) {
            startActivity(Intent(this, WizardActivity::class.java)
                .putExtra("section", 2).putExtra("power", 1))
        }
        pathBtn("Shizuku", PowerMode.PATH_SHIZUKU) {
            startActivity(Intent(this, WizardActivity::class.java)
                .putExtra("section", 2).putExtra("power", 0))
        }
        Ui.text(card, when {
            chosen == null -> "○ None chosen yet — pick one above."
            else -> "○ ${chosen.replaceFirstChar { it.uppercase() }} " +
                "chosen — finish its setup to continue."
        }, 13.5f)
        dlg = android.app.AlertDialog.Builder(this)
            .setView(card).create()
        dlg.setCancelable(false)
        dlg.setCanceledOnTouchOutside(false)
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT))
        dlg.setOnDismissListener {
            if (controlPopup === dlg) controlPopup = null
        }
        controlPopup = dlg
        dlg.show()
    }

    /** With Shizuku/ADB power, turn our own Accessibility service
     *  on by itself (preserving other services) — no manual step. */
    private fun autoEnableUiControl() {
        if (UiTreeService.instance != null) return
        if (!PowerMode.shizukuGranted() && !PowerMode.adbConnected(this)) return
        thread {
            PowerMode.autoEnableAccessibility(this, force = true)
            runOnUiThread { refreshMap() }
        }
    }

    /** Map + legend read the ONE HealthCheck list (plan step
     *  1/6): every broken/stale item is listed, each line taps
     *  straight to its fix. No surface invents its own truth. */
    private fun refreshMap() {
        if (::journeyViews.isInitialized) {
            HomeJourneyCard.refresh(this, journeyViews, sshAwake, callerAlive)
        }
        val items = HealthCheck.evaluate(this)
        fun h(id: String) = items.first { it.id == id }
        fun stateOf(item: HealthCheck.Item) = when (item.status) {
            HealthCheck.Status.OK -> BridgeMapView.State.DONE
            HealthCheck.Status.BROKEN -> BridgeMapView.State.BROKEN
            HealthCheck.Status.STALE -> BridgeMapView.State.MISSING
            HealthCheck.Status.NOT_NEEDED ->
                BridgeMapView.State.NOT_NEEDED
            HealthCheck.Status.UNKNOWN -> BridgeMapView.State.OPTIONAL
        }
        val D = BridgeMapView.State.DONE
        val M = BridgeMapView.State.MISSING
        mapView.states = mapOf(
            BridgeMapView.Node.PHONE to when {
                h(HealthCheck.TERMUX).status ==
                    HealthCheck.Status.OK -> D
                Store.isSetUp(this) -> BridgeMapView.State.BROKEN
                else -> M
            },
            BridgeMapView.Node.BRIDGE to when {
                h(HealthCheck.API).broken ->
                    BridgeMapView.State.BROKEN
                !Store.isSetUp(this) -> M
                else -> stateOf(h(HealthCheck.SCRIPT)).let {
                    if (it == BridgeMapView.State.OPTIONAL) M else it }
            },
            BridgeMapView.Node.CALLER to when {
                h(HealthCheck.TOKEN).broken ->
                    BridgeMapView.State.BROKEN
                !Store.isSetUp(this) -> BridgeMapView.State.BROKEN
                !SetupState.firebaseReady(this) -> M
                h(HealthCheck.FIREBASE).broken ->
                    BridgeMapView.State.BROKEN
                !BridgeService.isRunning() ->
                    BridgeMapView.State.SLEEPING
                !hasMuseKey() -> M
                callerAlive == true -> D
                else -> BridgeMapView.State.SLEEPING
            },
            BridgeMapView.Node.FIREBASE to
                stateOf(h(HealthCheck.FIREBASE)).let {
                    if (it == BridgeMapView.State.OPTIONAL) M else it },
            BridgeMapView.Node.NOTIF to stateOf(h(HealthCheck.NOTIF)),
            BridgeMapView.Node.BATTERY to
                stateOf(h(HealthCheck.BATTERY)),
            BridgeMapView.Node.AUTOSTART to
                stateOf(h(HealthCheck.AUTOSTART)),
            BridgeMapView.Node.UICONTROL to
                stateOf(h(HealthCheck.ACCESSIBILITY)).let {
                    if (it == BridgeMapView.State.BROKEN &&
                        (h(HealthCheck.SHIZUKU).status ==
                            HealthCheck.Status.OK ||
                         h(HealthCheck.ADB).status ==
                            HealthCheck.Status.OK))
                        BridgeMapView.State.NOT_NEEDED else it },
            BridgeMapView.Node.SHIZUKU to
                stateOf(h(HealthCheck.SHIZUKU)),
            BridgeMapView.Node.ADB to stateOf(h(HealthCheck.ADB))
        )
        mapView.notes = mapOf(
            BridgeMapView.Node.BRIDGE to when {
                h(HealthCheck.API).broken -> h(HealthCheck.API).reason
                else -> h(HealthCheck.SCRIPT).reason
            },
            BridgeMapView.Node.FIREBASE to
                h(HealthCheck.FIREBASE).reason,
            BridgeMapView.Node.CALLER to when {
                h(HealthCheck.TOKEN).needsAttention ->
                    h(HealthCheck.TOKEN).reason
                !SetupState.firebaseReady(this) &&
                    Store.isSetUp(this) ->
                    "setup incomplete — step 6"
                h(HealthCheck.SERVICE).broken &&
                    Store.isSetUp(this) ->
                    h(HealthCheck.SERVICE).reason
                callerAlive == true -> "ping answered"
                Store.isSetUp(this) -> "sleeping"
                else -> "not set up"
            },
            BridgeMapView.Node.AUTOSTART to
                h(HealthCheck.AUTOSTART).reason,
            BridgeMapView.Node.PHONE to h(HealthCheck.TERMUX).reason
        )
        mapView.bridgeOn = BridgeService.isRunning()
        mapView.firebase = SetupState.firebaseReady(this) &&
            !h(HealthCheck.FIREBASE).broken
        mapView.invalidate()
        // Legend: ALL problems, not just the first (plan step 6).
        legendBox.removeAllViews()
        val p = Ui.palette(this)
        val problems = items.filter {
            it.needsAttention && it.id != HealthCheck.RECENTS &&
                // During first setup, unfinished is not an error
                // list — the wizard teaches it. Once set up, every
                // breakage is named.
                (Store.isSetUp(this) || it.id in listOf(
                    HealthCheck.INTERNET, HealthCheck.ACCESSIBILITY,
                    HealthCheck.NOTIF, HealthCheck.BATTERY,
                    HealthCheck.API))
        }
        if (!Store.hasEmail(this)) {
            Ui.text(legendBox,
                "Pick your Gmail and the map goes live", 13f)
                .apply { gravity = Gravity.CENTER }
        } else if (problems.isEmpty()) {
            Ui.text(legendBox, when {
                !Store.isSetUp(this) ->
                    "● Setup in progress — continue setup below"
                callerAlive != true ->
                    "● Muse is sleeping — send the pair from Connect Muse"
                else -> "● All ready"
            }, 13f).apply { gravity = Gravity.CENTER }
        } else {
            for (item in problems) {
                val line = Ui.text(legendBox,
                    (if (item.broken) "● " else "◐ ") +
                        "${item.title}: ${item.reason}" +
                        if (item.fix != HealthCheck.Fix.NONE)
                            "  — tap to fix" else "",
                    13f, if (item.broken) p.error else p.text)
                line.gravity = Gravity.CENTER
                line.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
                if (item.fix != HealthCheck.Fix.NONE)
                    line.setOnClickListener { openFix(item) }
            }
        }
        updateDrawerStatus()
    }

    /** Tap-to-fix: straight to the exact step/screen. */
    private fun openFix(item: HealthCheck.Item) {
        when (item.fix) {
            HealthCheck.Fix.GATE -> showControlGatePopup()
            HealthCheck.Fix.POWER_ADB -> startActivity(
                Intent(this, WizardActivity::class.java)
                    .putExtra("section", 2).putExtra("power", 1))
            HealthCheck.Fix.POWER_SHIZUKU -> startActivity(
                Intent(this, WizardActivity::class.java)
                    .putExtra("section", 2).putExtra("power", 0))
            HealthCheck.Fix.NOTIF ->
                if (android.os.Build.VERSION.SDK_INT >= 33)
                    requestPermissions(arrayOf(
                        android.Manifest.permission.POST_NOTIFICATIONS), 11)
            HealthCheck.Fix.BATTERY -> try {
                startActivity(Intent(
                    android.provider.Settings
                        .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")))
            } catch (e: Exception) { }
            HealthCheck.Fix.AUTOSTART -> startActivity(
                Intent(this, WizardActivity::class.java))
            HealthCheck.Fix.EMAIL -> EmailPicker.pick(this)
            HealthCheck.Fix.SETUP_STEP2 -> startActivity(
                Intent(this, SetupActivity::class.java)
                    .putExtra("goto_step", 1))
            HealthCheck.Fix.SETUP -> startActivity(
                Intent(this, SetupActivity::class.java))
            HealthCheck.Fix.SETUP_STEP6 -> startActivity(
                Intent(this, SetupActivity::class.java)
                    .putExtra("goto_step", 5))
            HealthCheck.Fix.BRIDGE_SWITCH -> toggleBridge()
            HealthCheck.Fix.TERMUX ->
                onMapNode(BridgeMapView.Node.PHONE)
            HealthCheck.Fix.CONNECT -> startActivity(
                Intent(this, TokensActivity::class.java))
            HealthCheck.Fix.NONE -> {}
        }
    }

    private fun onMapNode(node: BridgeMapView.Node) {
        val done = mapView.states[node] == BridgeMapView.State.DONE
        when (node) {
            BridgeMapView.Node.PHONE -> if (done)
                Ui.dialog(this, "Termux — SSH awake ✓",
                    "Termux sshd is running. Muse can run commands " +
                    "on this phone.", "OK", {})
            else Ui.dialog(this, "Termux SSH is off",
                "SSH stopped, so Muse cannot work on this phone. " +
                "Fix it in 3 steps:\n\n" +
                "1. Tap Copy command below\n" +
                "2. Open Termux, paste, press Enter\n" +
                "3. Come back — this box turns green by itself\n\n" +
                "Command: pkg install openssh -y; sshd",
                "Copy command", {
                    val cm = getSystemService(
                        android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData
                        .newPlainText("sshd", "pkg install openssh -y; sshd"))
                    android.widget.Toast.makeText(this,
                        "Copied — paste it in Termux",
                        android.widget.Toast.LENGTH_LONG).show()
                    if (TerminalApps.isAnyInstalled(this)) {
                        TerminalApps.open(this)
                    }
                }, "Open guide", {
                    startActivity(Intent(this, GuideActivity::class.java))
                })
            BridgeMapView.Node.BRIDGE -> if (done)
                Ui.dialog(this, "Google bridge live ✓",
                    "Sheet + Script live in your account. " +
                    (Store.get(this, Store.K_EMAIL) ?: ""), "OK", {})
            else if (sheetOk == false || tokenOk == false)
                Ui.dialog(this, "Bridge problem",
                    "The bridge is not answering. Open setup — it " +
                        "shows the exact state (waiting for approval, " +
                        "wrong URL, or unreachable) and the next step. " +
                        "Nothing is recreated.",
                    "Open setup", {
                        startActivity(Intent(this, SetupActivity::class.java))
                    }, "Later", {})
            else if (Store.hasEmail(this))
                startActivity(Intent(this, SetupActivity::class.java))
            else EmailPicker.pick(this)
            BridgeMapView.Node.CALLER -> when {
                Store.isSetUp(this) &&
                    !SetupState.firebaseReady(this) ->
                    Ui.dialog(this, "Setup incomplete",
                        "The bridge answers, but Firebase is not " +
                        "ready yet, so Muse cannot work through " +
                        "it and the pair is incomplete. Finish " +
                        "setup step 6 (Firebase) — then this box " +
                        "can turn green.", "Open setup",
                        { startActivity(Intent(this,
                            SetupActivity::class.java)) }, "Later", {})
                mapView.states[node] == BridgeMapView.State.MISSING &&
                    !hasMuseKey() ->
                    Ui.dialog(this, "Muse key missing",
                        "Setup is complete, but Muse has no SSH key yet. " +
                        "Add Muse's public key in Connect Muse so it can " +
                        "log in to Termux.", "Add key", { showToken() },
                        "OK", {})
                mapView.states[node] == BridgeMapView.State.SLEEPING ->
                    Ui.dialog(this, "Muse is sleeping",
                        "Setup is complete, but Muse has not answered " +
                        "the last ping. The pair is ready whenever " +
                        "Muse wakes.", "Show my pair", { showToken() },
                        "OK", {}, null, "Muse manager", {
                            startActivity(Intent(this,
                                FilesActivity::class.java))
                        })
                done -> Ui.dialog(this, "Muse connected ✓",
                    "Last session: " +
                        (Store.get(this, "last_session") ?: "none yet") +
                        "\nThe pair stays in Connect Muse, always.",
                    "Show my pair", { showToken() }, "OK", {}, null,
                    "Muse manager", {
                        startActivity(Intent(this,
                            FilesActivity::class.java))
                    })
                Store.hasEmail(this) ->
                    startActivity(Intent(this, SetupActivity::class.java))
                else -> EmailPicker.pick(this)
            }
            BridgeMapView.Node.FIREBASE -> if (done)
                Ui.dialog(this, "Firebase ready ✓",
                    "Data travels through your own Firebase.", "OK", {})
            else if (firebaseOk == false ||
                Store.get(this, Store.K_FB_ERROR) != null)
                Ui.dialog(this, "Firebase problem",
                    (Store.get(this, Store.K_FB_ERROR)
                        ?: "Your Firebase database refused the app's own test.") +
                        " There is no Sheet fallback — fix Firebase " +
                        "and this box turns green by itself. " +
                        "Open setup step 6.5 — copy the rules again, " +
                        "Publish in the console, then test.",
                    "Open setup", { setupFirebase() }, "Later", {})
            else setupFirebase()
            BridgeMapView.Node.NOTIF -> if (done)
                Ui.dialog(this, "Notifications on ✓",
                    "Bridge ON/OFF and live state live in the notification.", "OK", {})
            else if (android.os.Build.VERSION.SDK_INT >= 33)
                requestPermissions(arrayOf(
                    android.Manifest.permission.POST_NOTIFICATIONS), 11)
            BridgeMapView.Node.BATTERY -> if (done)
                Ui.dialog(this, "Battery: No restrictions ✓",
                    "MIUI will not put the bridge to sleep.", "OK", {})
            else try {
                startActivity(Intent(
                    android.provider.Settings
                        .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")))
            } catch (e: Exception) { }
            BridgeMapView.Node.AUTOSTART ->
                startActivity(Intent(this, WizardActivity::class.java))
            BridgeMapView.Node.UICONTROL -> if (done)
                Ui.dialog(this, "UI control ready ✓",
                    "Muse can read the screen as a list and tap.", "OK", {})
            else showControlGatePopup()
            BridgeMapView.Node.SHIZUKU -> if (done)
                Ui.dialog(this, "Shizuku connected ✓",
                    "Shell power ready.", "OK", {})
            else startActivity(Intent(this, WizardActivity::class.java))
            BridgeMapView.Node.ADB -> if (done)
                Ui.dialog(this, "ADB connected ✓",
                    "Shell power ready.", "OK", {})
            else startActivity(Intent(this, WizardActivity::class.java))
        }
    }

    private fun updateDrawerStatus() {
        val tv = drawerStatus ?: return
        val p = Ui.palette(this)
        val items = HealthCheck.evaluate(this)
        fun h(id: String) = items.first { it.id == id }
        val broken = items.count { it.broken }
        tv.text = when {
            !Store.isSetUp(this) -> "○ Bridge not set up"
            broken > 0 -> "● $broken problem(s) — see the map"
            else -> "● Bridge live · Firebase ready"
        } + " · " + h(HealthCheck.FIREBASE).reason
        tv.setTextColor(when {
            Store.isSetUp(this) && broken == 0 -> p.success
            broken > 0 && Store.isSetUp(this) -> p.error
            else -> p.textDim
        })
    }

    private fun buildDrawer(side: LinearLayout,
                            drawerLayout: androidx.drawerlayout.widget.DrawerLayout) {
        val p = Ui.palette(this)
        // Header: avatar + name + account
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = TextView(this).apply {
            text = "M"
            textSize = 18f
            setTextColor(p.bgTop)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            background = Ui.rounded(this@MainActivity, p.accent, 22)
        }
        head.addView(avatar, LinearLayout.LayoutParams(
            Ui.dp(this, 44), Ui.dp(this, 44)))
        val headTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, 14), 0, 0, 0)
        }
        Ui.text(headTexts, "Muse Bridge", 18f, p.text, bold = true)
        // Full email, never cut: smaller, wraps onto a second
        // line instead of ellipsising (owner's screenshot).
        drawerEmail = Ui.text(headTexts,
            Store.get(this, Store.K_EMAIL) ?: "No Gmail picked", 11.5f)
            .apply {
                maxLines = 2
                ellipsize = null
                breakStrategy =
                    android.text.Layout.BREAK_STRATEGY_SIMPLE
            }
        head.addView(headTexts)
        side.addView(head)
        fun divider() {
            val v = android.view.View(this)
            v.setBackgroundColor(p.surfaceStroke)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1))
            lp.setMargins(0, Ui.dp(this, 10), 0, Ui.dp(this, 10))
            side.addView(v, lp)
        }
        divider()
        fun item(label: String, iconRes: Int, selected: Boolean = false,
                 action: () -> Unit) {
            val tv = Ui.text(side, label, 15.5f,
                if (selected) p.bgTop else p.text, bold = selected)
            tv.setPadding(Ui.dp(this, 12), Ui.dp(this, 9),
                Ui.dp(this, 12), Ui.dp(this, 9))
            if (selected) tv.background = Ui.rounded(this, p.accent, 16)
            val icon = getDrawable(iconRes)?.mutate()
            icon?.setTint(if (selected) p.bgTop else p.accent)
            icon?.setBounds(0, 0, Ui.dp(this, 20), Ui.dp(this, 20))
            tv.setCompoundDrawables(icon, null, null, null)
            tv.compoundDrawablePadding = Ui.dp(this, 10)
            tv.setOnClickListener {
                drawerLayout.closeDrawers()
                action()
            }
        }
        item("Home", R.drawable.ic_home, selected = true) { }
        item("Connect Muse", R.drawable.ic_key) {
            startActivity(Intent(this, TokensActivity::class.java)) }
        item("Usage", R.drawable.ic_chart) {
            startActivity(Intent(this, UsageActivity::class.java)) }
        item("Server", R.drawable.ic_terminal) {
            startActivity(Intent(this, ServerActivity::class.java)) }
        item("Settings", R.drawable.ic_settings) {
            startActivity(Intent(this, SettingsActivity::class.java)) }
        item("Permissions", R.drawable.ic_key) {
            startActivity(Intent(this, WizardActivity::class.java)) }
        item("Termux SSH guide", R.drawable.ic_terminal) {
            startActivity(Intent(this, GuideActivity::class.java)) }
        divider()
        Ui.label(side, "Status")
        val fb = SetupState.firebaseReady(this)
        drawerStatus = Ui.text(side, "", 13.5f)
        updateDrawerStatus()
        Ui.text(side, (if (UiTreeService.instance != null) "●" else "○") +
            " UI control   " +
            (if (PowerMode.shizukuGranted()) "●" else "○") + " Shizuku   " +
            (if (Store.get(this, Store.K_ADB_STATE) == "connected") "●" else "○") +
            " ADB", 13.5f)
        // Bridge toggle row
        Ui.label(side, "Bridge tools")
        updateBtn = Ui.ghostButton(side,
            "Update bridge script (only if app asks)") {
            drawerLayout.closeDrawers(); updateBridge() }
        fastBtn = Ui.ghostButton(side, "Set up Firebase") {
            drawerLayout.closeDrawers(); setupFirebase() }
        reauthBtn = Ui.ghostButton(side, "Change Gmail") {
            drawerLayout.closeDrawers(); EmailPicker.pick(this) }
        reauthBtn.visibility = android.view.View.GONE
        listOf(updateBtn, fastBtn, reauthBtn).forEach { b ->
            b.textSize = 13.5f
            b.minHeight = Ui.dp(this, 42)
            b.minimumHeight = Ui.dp(this, 42)
            b.setPadding(Ui.dp(this, 10), Ui.dp(this, 2), Ui.dp(this, 10), Ui.dp(this, 2))
            b.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, Ui.dp(this@MainActivity, 3), 0,
                    Ui.dp(this@MainActivity, 3))
            }
        }
        val spacer = android.view.View(this)
        side.addView(spacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val signOutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        signOutBtn = Ui.ghostButton(signOutRow, "Forget Gmail ⏻") {
            drawerLayout.closeDrawers(); confirmSignOut() }
        // Danger button (owner's design): red and glowing, so it
        // can never be mistaken for an ordinary action. Full
        // width and wrapping text, so the email in its label is
        // shown whole, never cut.
        signOutBtn.apply {
            textSize = 12.5f
            maxLines = 2
            ellipsize = null
            setTextColor(0xFFFCA5A5.toInt())
            setShadowLayer(Ui.dp(this@MainActivity, 6).toFloat(),
                0f, 0f, 0xFFFF4444.toInt())
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable
                    .Orientation.LEFT_RIGHT,
                intArrayOf(0xFF450A0A.toInt(), 0xFF7F1D1D.toInt()))
                .apply {
                    cornerRadius = Ui.dp(this@MainActivity, 14).toFloat()
                    setStroke(Ui.dp(this@MainActivity, 2),
                        0xFFEF4444.toInt())
                }
            elevation = Ui.dp(this@MainActivity, 10).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        side.addView(signOutRow)
        Ui.text(side, "Muse Bridge v" + try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) { "" }, 12.5f)
    }


    /** One popup per missing permission, in order. Granted ones
     *  never show; if a permission is later taken away, its popup
     *  returns on next open. UI control itself is the
     *  control-path gate popup, not a permission popup. */
    private fun showMissingPermissions() {
        val missing = mutableListOf<Triple<String, String, () -> Unit>>()
        val notifOn = android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!notifOn) missing.add(Triple(
            "Notifications permission",
            "The bridge face and remote control: ON/OFF and live state " +
                "live in the notification.") {
            if (android.os.Build.VERSION.SDK_INT >= 33) requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 11)
        })
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) missing.add(Triple(
            "Battery: No restrictions",
            "So MIUI does not sleep the bridge to save battery.") {
            try {
                startActivity(Intent(
                    android.provider.Settings
                        .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")))
            } catch (e: Exception) { /* settings manually */ }
        })
        fun next(i: Int) {
            if (i >= missing.size) return
            val (title, why, open) = missing[i]
            // First two are mandatory gates: no Later, the bridge
            // cannot stay alive without them.
            val mandatory = i < 2
            Ui.dialog(this, title,
                why + if (mandatory) "\n\nThis one is required — " +
                    "without it the bridge stops later and you get stuck."
                else "",
                "Open settings", { open() },
                if (mandatory) "I understand" else "Later",
                { next(i + 1) })
        }
        next(0)
    }

    override fun onPause() {
        coachGuide?.stop()
        super.onPause()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == EmailPicker.REQ_PICK_EMAIL) {
            EmailPicker.handleResult(this, resultCode, data)
            drawerEmail?.text = Store.get(this, Store.K_EMAIL) ?: "No Gmail picked"
            if (!Store.isSetUp(this) && Store.hasEmail(this)) {
                startActivity(Intent(this, SetupActivity::class.java))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        autoFillPendingKeyFromClipboard()
        // Health first (plan step 2): detect what broke since
        // last time and notify, THEN self-heal below.
        try { HealthCheck.checkTransitions(this) }
        catch (e: Exception) { }
        // Self-heal: bridge ON but service dead (update/kill) -> restart.
        if (Store.get(this, Store.K_BRIDGE_ON) == "1" && Store.isSetUp(this)) {
            BridgeService.start(this)
        }
        // Firebase exists locally but Muse learns it from the
        // bridge — re-sync fb_url there through the script.
        val fbLocal = Store.get(this, Store.K_FB_URL)
        if (fbLocal != null && Store.isSetUp(this)) thread {
            try {
                BridgeClient.call(
                    this,
                    Store.get(this, Store.K_SCRIPT_URL) ?: "",
                    Store.get(this, Store.K_MUSE_TOKEN) ?: "",
                    "set_info", org.json.JSONObject()
                        .put("key", "fb_url").put("value", fbLocal))
            } catch (e: Exception) { /* retry next resume */ }
        }
        val p = Ui.palette(this)
        val signedIn = Store.hasEmail(this)
        val setUp = Store.isSetUp(this)
        val email = Store.get(this, Store.K_EMAIL)
        val bridgePingOk = SetupState.load(this).done(SetupState.STEP_PING)
        primaryBtn.text = when {
            !signedIn -> "Pick my Gmail"
            !setUp || !bridgePingOk -> "Continue setup"
            !SetupState.firebaseReady(this) ->
                "Continue setup — step 6 · Firebase"
            else -> "Show my Muse token"
        }
        pasteBtn.visibility =
            if (!signedIn) android.view.View.VISIBLE
            else android.view.View.GONE
        signOutBtn.visibility =
            if (signedIn) android.view.View.VISIBLE else android.view.View.GONE
        updateBtn.visibility =
            if (setUp) android.view.View.VISIBLE else android.view.View.GONE
        fastBtn.visibility =
            if (setUp) android.view.View.VISIBLE else android.view.View.GONE
        reauthBtn.visibility =
            if (signedIn) android.view.View.VISIBLE else android.view.View.GONE
        if (SetupState.firebaseReady(this)) {
            fastBtn.text = "Firebase ready ✓ — done"
            Ui.doneStyle(fastBtn)
        } else {
            fastBtn.text = "Set up Firebase (step 6)"
            fastBtn.isEnabled = true
            fastBtn.alpha = 1f
        }
        drawerEmail?.text = email ?: "No Gmail picked"
        refreshToggle(setUp)
        if (!PowerMode.controlReady(this)) {
            // Gate first: no control path, no proceeding.
            showControlGatePopup()
        } else {
            controlPopup?.dismiss(); controlPopup = null
            // Permission popup returns if a permission is
            // taken away later (plan step 6): re-arm whenever
            // both are granted, show again when one breaks.
            val permItems = HealthCheck.evaluate(this)
            val permBroken = permItems.any {
                (it.id == HealthCheck.NOTIF ||
                    it.id == HealthCheck.BATTERY) && it.broken }
            if (!permBroken) permPopupShown = false
            if (permBroken && !permPopupShown) {
                permPopupShown = true
                showMissingPermissions()
            } else if (!permBroken) {
                maybeShowTermuxPopup()
            }
        }
        // If it was ON, make sure the service is actually running
        // (e.g. after force-stop, opening the app restores it).
        if (setUp && BridgeService.isOn(this)) BridgeService.start(this)
        if (intent.getBooleanExtra("open_update", false)) {
            intent.removeExtra("open_update")
            UpdateChecker.check(this, manual = true)
        } else {
            UpdateChecker.checkOnLaunch(this)
        }
        if (signedIn) {
            signOutBtn.text = "Forget Gmail" +
                (if (email != null) " ($email)" else "")
        }
        coachGuide?.start()

        refreshMap()
        autoEnableUiControl()
        // ADB live probe (plan step 3): a stored "connected"
        // is never trusted — real shell echo on resume when
        // ADB was connected or is the chosen path; failure
        // downgrades the stored state, no false green.
        if (Store.get(this, Store.K_ADB_STATE) == "connected" ||
            Store.get(this, "control_path") == PowerMode.PATH_ADB) {
            thread {
                val out = AdbClient.shell(this,
                    "echo muse-bridge-adb-ok")
                val ok = out.contains("muse-bridge-adb-ok")
                HealthCheck.recordProbe(this, HealthCheck.ADB, ok,
                    if (ok) "shell answered"
                    else "shell did not answer")
                runOnUiThread {
                    try { HealthCheck.checkTransitions(this) }
                    catch (e: Exception) { }
                    refreshMap()
                }
            }
        }
        thread {
            // Sweep old Firebase session folders (>1 day marker file).
            try {
                val fb = Store.get(this, Store.K_FB_URL)
                val tok = Store.get(this, Store.K_MUSE_TOKEN)
                if (fb != null && tok != null) {
                    val space = BridgeClient.sha256Hex(tok)
                    val day = System.currentTimeMillis() / 86400000
                    val last = Store.get(this, "fb_sweep_day")?.toLongOrNull() ?: 0
                    if (day > last) {
                        val u = java.net.URL("$fb/s/$space.json?shallow=true")
                        val c = u.openConnection() as java.net.HttpURLConnection
                        val body = c.inputStream.bufferedReader().readText()
                        val keys = org.json.JSONObject(body).keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (k !in listOf("selftest", "request", "presence")) {
                                val d = java.net.URL("$fb/s/$space/$k.json?print=silent")
                                    .openConnection() as java.net.HttpURLConnection
                                d.requestMethod = "DELETE"; d.responseCode
                            }
                        }
                        Store.put(this, "fb_sweep_day", day.toString())
                    }
                }
            } catch (e: Exception) { /* best effort */ }
        }
        thread {
            val banner = SshCheck.banner()
            HealthCheck.recordProbe(this, HealthCheck.TERMUX,
                banner != null,
                if (banner != null) "sshd awake" else "sshd asleep")
            runOnUiThread {
                sshAwake = banner != null
                try { HealthCheck.checkTransitions(this) }
                catch (e: Exception) { }
                refreshMap()
                if (banner == null) maybeShowTermuxPopup()
            }
        }
        thread {
            // Firebase truth: write+read own database, never trust config.
            val fb = Store.get(this, Store.K_FB_URL)
            val tok = Store.get(this, Store.K_MUSE_TOKEN)
            firebaseOk = if (fb != null && tok != null) try {
                val space = BridgeClient.sha256Hex(tok)
                val u = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                val c = u.openConnection() as java.net.HttpURLConnection
                c.requestMethod = "PUT"; c.doOutput = true
                c.outputStream.use { it.write("\"ok\"".toByteArray()) }
                val ok = c.responseCode in 200..299
                val d = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                    .openConnection() as java.net.HttpURLConnection
                d.requestMethod = "DELETE"; d.responseCode
                ok
            } catch (e: Exception) { false } else null
            if (fb != null && tok != null) {
                if (!HealthCheck.internetOn(this))
                    HealthCheck.recordProbe(this,
                        HealthCheck.FIREBASE, null, "no internet")
                else HealthCheck.recordProbe(this,
                    HealthCheck.FIREBASE, firebaseOk == true,
                    if (firebaseOk == true) "database ok"
                    else "database refused the test — check rules (step 6.5)")
                if (firebaseOk == true)
                    Store.remove(this, Store.K_FB_ERROR)
            }
            runOnUiThread {
                try { HealthCheck.checkTransitions(this) }
                catch (e: Exception) { }
                refreshMap()
            }
        }
        thread {
            val url = Store.get(this, Store.K_SCRIPT_URL)
            val token = Store.get(this, Store.K_MUSE_TOKEN)
            val alive = if (url != null && token != null) try {
                tokenOk = true
                BridgeClient.ping(url, token).optBoolean("ok")
            } catch (e: Exception) {
                if ((e.message ?: "").contains("403")) tokenOk = false
                false
            } else false
            if (url != null && token != null) {
                if (!HealthCheck.internetOn(this))
                    HealthCheck.recordProbe(this,
                        HealthCheck.SCRIPT, null, "no internet")
                else HealthCheck.recordProbe(this,
                    HealthCheck.SCRIPT, alive, when {
                        alive -> "sheet + script ok"
                        tokenOk == false -> "token mismatch / approval pending"
                        else -> "not answering"
                    })
            }
            runOnUiThread {
                callerAlive = alive
                if (Store.isSetUp(this)) sheetOk = alive
                refreshMap()
                if (alive && SetupState.firebaseReady(this) &&
                    Store.get(this, "celebrated") == null) {
                    Store.put(this, "celebrated", "1")
                    if (sshAwake == true) {
                        Ui.dialog(this, "🎉 Muse is connected!",
                            "Muse answered the bridge and Termux is " +
                            "awake. Everything is ready — watch the " +
                            "map stay green.", "Great", {})
                    } else {
                        Ui.dialog(this, "🎉 Muse is connected!",
                            "One last step: wake up Termux so Muse " +
                            "can work on this phone. The guide walks " +
                            "you through it — with Shizuku/ADB it is " +
                            "one Auto setup button.",
                            "Set up Termux", {
                                startActivity(Intent(this,
                                    GuideActivity::class.java))
                            }, "Later", {})
                    }
                }
            }
        }
    }

    private fun toggleBridge() {
        if (!PowerMode.controlReady(this) &&
            !BridgeService.isOn(this)) {
            showControlGatePopup()
            return
        }
        if (!Store.isSetUp(this)) {
            android.widget.Toast.makeText(this,
                "Finish setup first, then the bridge can turn on.",
                android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (BridgeService.isOn(this)) {
            // Record OFF synchronously: onResume would otherwise see
            // the old ON state and restart the service, cancelling
            // the stop before it is processed.
            Store.put(this, Store.K_BRIDGE_ON, "0")
            BridgeService.stop(this)
        } else {
            Store.put(this, Store.K_BRIDGE_ON, "1")
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                requestPermissions(
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
            }
            BridgeService.start(this)
            if (Store.get(this, Store.K_WIZARD_DONE) == null) {
                startActivity(Intent(this, WizardActivity::class.java))
            }
        }
        onResume()
    }

    private fun refreshToggle(setUp: Boolean) {
        val p = Ui.palette(this)
        val on = setUp && BridgeService.isOn(this)
        // Header and drawer switches must always tell the same
        // truth — update both here, the one place state is read.
        bridgeToggle.setOn(on, animate = true)
        bridgeToggle.alpha = if (setUp) 1f else 0.4f
        bridgeToggleLabel.text = if (on) "ON" else "OFF"
        bridgeToggleLabel.setTextColor(if (on) p.success else p.textDim)
        drawerToggle?.setOn(on, animate = true)
        drawerToggle?.alpha = if (setUp) 1f else 0.4f
        drawerToggleLabel?.text = if (on) "ON" else "OFF"
        drawerToggleLabel?.setTextColor(if (on) p.success else p.textDim)
    }

    /** Firebase is guided manual: wizard step 6, sub-steps 6.1-6.6
     *  walks the console, saves per email, never creates twice. */
    private fun setupFirebase() {
        startActivity(Intent(this, SetupActivity::class.java))
    }

    /** Script updates are manual in the new design: copy the new
     *  code, paste over the old in Apps Script, Deploy -> Manage
     *  deployments -> Edit -> New version. Same URL, same token. */
    private fun updateBridge() {
        Ui.dialog(this, "Update bridge script",
            "What is this? Rarely, a new app version needs newer " +
                "bridge code in your Google account. The app " +
                "tells you when — if it has not asked, do " +
                "nothing here.\n\n" +
                "When the app asks:\n" +
                "1. Tap Copy code below.\n" +
                "2. Open Apps Script and open your existing " +
                "\"Muse Bridge\" project (never a new one).\n" +
                "3. Select all, paste, save. Do not tap inside " +
                "the code text (it zooms big).\n" +
                "4. Deploy -> Manage deployments -> Edit (pencil) -> " +
                "Version: New version -> Deploy.\n\n" +
                "Same URL, same token — nothing is recreated, " +
                "no duplicate.",
            "Copy code", {
                val cm = getSystemService(
                    android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData
                    .newPlainText("Muse Bridge script", ScriptSource.CODE_GS))
                android.widget.Toast.makeText(this, "Code copied",
                    android.widget.Toast.LENGTH_SHORT).show()
                EmailPicker.open(this, "https://script.google.com/home")
            }, "Cancel", null)
    }

    private fun showToken() {
        if (!SetupState.firebaseReady(this)) {
            Ui.dialog(this, "Pair incomplete",
                "Firebase is not ready yet, so the pair cannot " +
                    "be used. Finish setup step 6 (Firebase) " +
                    "first — then the pair opens here and in " +
                    "Connect Muse.",
                "Open setup", {
                    startActivity(android.content.Intent(this,
                        SetupActivity::class.java))
                }, "Close", null)
            return
        }
        if (firebaseOk != true) {
            Ui.dialog(this, "Pair hidden for now",
                "Firebase has not passed its live test yet, so " +
                    "the pair stays hidden. Open Connect Muse — " +
                    "it tests live and copy opens when it passes.",
                "Open Connect Muse", {
                    startActivity(Intent(this,
                        TokensActivity::class.java))
                }, "Close", null)
            return
        }
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        val pair = "$url\n$token"
        val activeKey = Store.get(this, Store.K_CALLER_KEY)
        val activeFp = activeKey?.let { KeyInventory.fingerprint(it) }
        val termuxSynced = BridgeService.isRunning() && WatcherSync.isSynced(this)
        val inTermux = if (termuxSynced && activeFp != null) {
            WatcherSync.termuxEntries(this).any {
                !it.malformed && it.fingerprint == activeFp
            }
        } else {
            hasMuseKey()
        }
        val keyReady = hasMuseKey() && inTermux
        val body = if (keyReady) {
            "Give this pair to Muse personally — never post it anywhere.\n\n$pair"
        } else {
            "Give this pair to Muse personally — never post it anywhere.\n\n" +
                "No SSH key is connected yet, so Copy will also ask Muse for its SSH key and wait for you to paste it here.\n\n$pair"
        }
        Ui.dialog(this, "Your Muse token",
            body,
            "Copy", {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                val clipText = if (keyReady) {
                    pair
                } else {
                    "Save this Muse Bridge pair (URL + token) for yourself and reply with your SSH public key (ssh-ed25519 ...) so I can authorize you in my terminal.\n" +
                        "Guide: ${Config.CONNECT_GUIDE_URL}\n\n$pair"
                }
                cm.setPrimaryClip(android.content.ClipData.newPlainText("bridge", clipText))
                if (keyReady) {
                    android.widget.Toast.makeText(this, "Copied",
                        android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    awaitMuseKeyDialog("")
                }
            }, "Close", null)
    }

    private var pendingKeyInput: android.widget.EditText? = null

    private fun autoFillPendingKeyFromClipboard() {
        val box = pendingKeyInput ?: return
        if (!box.text.isNullOrBlank()) return
        try {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            val clip = cm.primaryClip?.getItemAt(0)
                ?.coerceToText(this)?.toString()?.trim() ?: return
            if (KeyInventory.parseLine(clip) != null) {
                box.setText(clip)
            }
        } catch (_: Exception) {}
    }

    private fun awaitMuseKeyDialog(prefill: String) {
        val input = android.widget.EditText(this).apply {
            hint = "Paste Muse's ssh-ed25519 ... key"
            setText(prefill)
            maxLines = 4
        }
        pendingKeyInput = input
        autoFillPendingKeyFromClipboard()
        Ui.dialog(
            this,
            "Waiting for Muse's SSH key",
            "Pair copied! Send it to Muse, copy the SSH public key Muse replies with, then come back here and tap Save & continue.",
            "Save & continue",
            {
                pendingKeyInput = null
                val raw = input.text?.toString()?.trim() ?: ""
                val parsed = KeyInventory.parseStrictCallerKey(raw)
                if (parsed == null) {
                    android.widget.Toast.makeText(
                        this,
                        "Paste a valid SSH public key (no options or special characters)",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    awaitMuseKeyDialog(raw)
                    return@dialog
                }
                val key = parsed.canonicalPubkey
                val label = Store.get(this, Store.K_SELECTED_CALLER)
                    ?.takeIf { it.isNotEmpty() } ?: "Muse"
                val existing = Store.get(this, Store.K_CALLER_KEYS)
                val obj = try {
                    if (existing == null) org.json.JSONObject()
                    else org.json.JSONObject(existing)
                } catch (_: Exception) { org.json.JSONObject() }
                obj.put(label, key)
                Store.put(this, Store.K_CALLER_KEYS, obj.toString())
                Store.put(this, Store.K_CALLER_KEY, key)

                if (BridgeService.isRunning() && WatcherSync.isSynced(this)) {
                    WatcherSync.enqueueAdd(key)
                    android.widget.Toast.makeText(
                        this,
                        "Key saved & synced to terminal ✓",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    onResume()
                } else {
                    val cmd = if (sshAwake == true) {
                        WatcherScript.appendKeyAndWatchCommand(this, key)
                    } else {
                        WatcherScript.oneCommand(this, key)
                    }
                    TerminalApps.showPasteCommandDialog(
                        this,
                        cmd,
                        "This authorizes Muse in your terminal and turns on auto-sync."
                    )
                    onResume()
                }
            },
            "Cancel",
            { pendingKeyInput = null },
            input = input
        )
    }

    private fun confirmSignOut() {
        val email = Store.get(this, Store.K_EMAIL)
        Ui.dialog(this, "Forget this Gmail?",
            "This forgets " + (email ?: "the picked Gmail") + " on this " +
                "phone only.\n\nThe bridge Sheet and Script stay in " +
                "that Google account, and picking the same Gmail " +
                "again reuses them — nothing is recreated.",
            "Forget", {
                EmailPicker.forget(this)
                android.widget.Toast.makeText(
                    this, "Gmail forgotten", android.widget.Toast.LENGTH_SHORT).show()
                drawerEmail?.text = "No Gmail picked"
                onResume()
            }, "Cancel", null)
    }

}

/** Pill toggle switch for the bridge: glowing accent track + white
 *  knob when ON, quiet dim track when OFF, knob slides with a soft
 *  animation. */
class BridgeToggleView(ctx: android.content.Context) : android.view.View(ctx) {
    private var on = false
    private var knobX = 0f
    private val trackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    fun setOn(value: Boolean, animate: Boolean) {
        if (on == value && knobX != 0f) { invalidate(); return }
        on = value
        val target = if (on) 1f else 0f
        if (!animate || width == 0) {
            knobX = target
            invalidate()
            return
        }
        val start = knobX
        android.animation.ValueAnimator.ofFloat(start, target).apply {
            duration = 260
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                knobX = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val p = Ui.palette(context)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        // track: accent gradient feel via two-tone fill
        trackPaint.color = if (on) p.accent else p.surfaceStroke
        canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        if (on) {
            glowPaint.color = p.accent
            glowPaint.alpha = 70
            canvas.drawRoundRect(-3f, -3f, w + 3f, h + 3f, r + 3f, r + 3f, glowPaint)
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        }
        val knobR = r - Ui.dp(context, 3)
        val cx = r + knobX * (w - 2 * r)
        knobPaint.color = android.graphics.Color.WHITE
        knobPaint.setShadowLayer(6f, 0f, 2f, 0x55000000)
        canvas.drawCircle(cx, r, knobR, knobPaint)
        // tiny bridge dot on the knob
        knobPaint.setShadowLayer(0f, 0f, 0f, 0)
        knobPaint.color = if (on) p.accent else p.textDim
        canvas.drawCircle(cx, r, knobR * 0.32f, knobPaint)
    }
}
