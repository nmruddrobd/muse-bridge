package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Token list — one token per caller, each with a human label.
 *  Rows live in the Tokens tab of the owner's sheet; only SHA-256
 *  hashes are stored there. A plain token is shown exactly once,
 *  at creation (the Muse token also stays in encrypted on-device
 *  storage so the owner can hand it over again). */
class TokensActivity : Activity() {

    private lateinit var body: LinearLayout
    @Volatile private var lastRows: List<List<String>> = emptyList()
    private var accountChip: TextView? = null
    @Volatile private var fbLive: Boolean? = null
    @Volatile private var fbChecking = false
    @Volatile private var sshAwake: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Connect", "Connect Muse",
            headerRight = { slot ->
                // Account dropdown, top-right of the header:
                // pick which Muse account this page shows.
                val p = Ui.palette(this)
                val chip = TextView(this).apply {
                    textSize = 14f
                    setTextColor(p.accent)
                    typeface = android.graphics.Typeface.create(
                        "sans-serif-medium",
                        android.graphics.Typeface.BOLD)
                    background = Ui.rounded(this@TokensActivity,
                        p.surface, 18, p.surfaceStroke)
                    setPadding(Ui.dp(this@TokensActivity, 14),
                        Ui.dp(this@TokensActivity, 8),
                        Ui.dp(this@TokensActivity, 14),
                        Ui.dp(this@TokensActivity, 8))
                    setOnClickListener { accountDropdown() }
                }
                accountChip = chip
                slot.addView(chip)
                refreshAccountChip()
            },
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Connect Muse") })
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        Ui.animateIn(root)
    }

    override fun onResume() {
        super.onResume()
        // Pair gating on live health (plan step 7): test
        // Firebase now, copy opens only if it passes.
        if (SetupState.firebaseReady(this) && !fbChecking) {
            fbChecking = true; fbLive = null
            thread {
                fbLive = HealthCheck.firebaseSelfTest(this)
                fbChecking = false
                runOnUiThread { load() }
            }
        }
        thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
    }

    /** Owner-saved display name per account, kept on-device. */
    private fun displayName(label: String): String {
        val raw = Store.get(this, Store.K_CALLER_NAMES) ?: return label
        return try {
            org.json.JSONObject(raw).optString(label, label)
                .ifEmpty { label }
        } catch (e: Exception) { label }
    }

    private fun renameAccount(label: String) {
        val input = EditText(this).apply {
            hint = "Account name, e.g. Muse 1"
            setText(displayName(label))
        }
        Ui.dialog(this, "Name this Muse account",
            "Saved on this phone and shown in the account " +
                "dropdown above.", "Save", {
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val raw = Store.get(this, Store.K_CALLER_NAMES)
                    val obj = try {
                        if (raw == null) org.json.JSONObject()
                        else org.json.JSONObject(raw)
                    } catch (e: Exception) { org.json.JSONObject() }
                    obj.put(label, name)
                    Store.put(this, Store.K_CALLER_NAMES, obj.toString())
                    refreshAccountChip()
                    thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                }
            }, "Cancel", null, input)
    }

    /** The app keeps every account's public key, so selecting
     *  an account can put exactly that key into Termux. */
    private fun saveCallerKey(label: String, key: String) {
        val raw = Store.get(this, Store.K_CALLER_KEYS)
        val obj = try {
            if (raw == null) org.json.JSONObject()
            else org.json.JSONObject(raw)
        } catch (e: Exception) { org.json.JSONObject() }
        obj.put(label, key)
        Store.put(this, Store.K_CALLER_KEYS, obj.toString())
        Store.put(this, Store.K_CALLER_KEY, key)
    }

    private fun callerKey(label: String): String? {
        val raw = Store.get(this, Store.K_CALLER_KEYS) ?: return null
        return try {
            org.json.JSONObject(raw).optString(label)
                .ifEmpty { null }
        } catch (e: Exception) { null }
    }

    /** Selecting an account: offer to make its key the only
     *  active one in Termux authorized_keys. */
    private fun activateAccount(label: String) {
        val key = callerKey(label)
        if (key == null) {
            Ui.dialog(this, displayName(label),
                "No public key saved for this account yet. " +
                    "Add it with “Add a caller's public key” " +
                    "below — the app then keeps it for this " +
                    "account.", "OK", null)
            return
        }
        Ui.dialog(this, displayName(label),
            "Activate ${displayName(label)}'s key in Termux? Other saved keys stay safe in the app.",
            "Activate now", {
                val safeKey = key.replace("'", "'\"'\"'")
                val cmd = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && " +
                    "touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys && " +
                    "(grep -qxF '$safeKey' ~/.ssh/authorized_keys || " +
                    "printf '%s\\n' '$safeKey' >> ~/.ssh/authorized_keys) && echo KEY-ACTIVE"
                Store.put(this, Store.K_CALLER_KEY, key)
                if (BridgeService.isRunning() && WatcherSync.isSynced(this)) {
                    WatcherSync.enqueueAdd(key)
                    Toast.makeText(
                        this,
                        displayName(label) + " activated in Termux ✓",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@dialog
                }
                if (autoRunInTermux(cmd,
                        displayName(label) + " is now active ✓"))
                    return@dialog
                val cm = getSystemService(
                    Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(
                    ClipData.newPlainText("termux command", cmd))
                val termuxIntent = packageManager.getLaunchIntentForPackage("com.termux")
                val msg = "Command copied!\n\n" +
                    "1. Open Termux\n" +
                    "2. Paste and press Enter\n" +
                    "3. Come back here — done!\n\n" +
                    "Tip: Run Guide step 3 once so future switches happen automatically."
                if (termuxIntent != null) {
                    Ui.dialog(this, "Paste command in Termux", msg,
                        "Open Termux", { startActivity(termuxIntent) }, "Close", null)
                } else {
                    Ui.dialog(this, "Paste command in Termux", msg, "OK", null)
                }
            }, "Just view", null)
    }

    /** Background key change, no Termux screen: with Shizuku
     *  the app writes the selected key to a shared drop file;
     *  a tiny watcher inside Termux (installed once from the
     *  Guide) picks it up and installs it as authorized_keys.
     *  Without Shizuku/ADB the caller shows the setup path. */
    private fun autoRunInTermux(cmd: String, done: String): Boolean {
        if (!PowerMode.shizukuGranted()) return false
        val key = Store.get(this, Store.K_CALLER_KEY) ?: return false
        thread {
            val r = PowerMode.shizukuShell(this,
                "printf '%s\n' '" + key +
                    "' > /data/local/tmp/muse-bridge-active-key" +
                    " && chmod 644 /data/local/tmp/muse-bridge-active-key" +
                    " && echo DROPPED")
            runOnUiThread {
                Toast.makeText(this,
                    if (r.contains("DROPPED")) done
                    else "Auto change failed: $r",
                    Toast.LENGTH_LONG).show()
                thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
            }
        }
        return true
    }

    private fun selectedCaller(): String =
        Store.get(this, Store.K_SELECTED_CALLER) ?: ""

    private fun refreshAccountChip() {
        val sel = selectedCaller()
        accountChip?.text = (if (sel.isEmpty()) "All accounts"
            else displayName(sel)) + "  ▾"
    }

    private fun accountDropdown() {
        val labels = lastRows.map { it.getOrElse(0) { "" } }
            .filter { it.isNotEmpty() }.distinct()
        val pal = Ui.palette(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(this@TokensActivity,
                pal.surface, 22, pal.surfaceStroke)
            setPadding(Ui.dp(this@TokensActivity, 22),
                Ui.dp(this@TokensActivity, 20),
                Ui.dp(this@TokensActivity, 22),
                Ui.dp(this@TokensActivity, 14))
        }
        Ui.text(card, "Muse accounts", 19f, pal.text, bold = true)
        val dlg = android.app.AlertDialog.Builder(this)
            .setView(card).create()
        dlg.window?.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT))
        fun row(title: String, sub: String, selected: Boolean,
                onEdit: (() -> Unit)? = null,
                action: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.rounded(this@TokensActivity,
                    if (selected) pal.accentDeep else pal.bgTop,
                    14, pal.surfaceStroke)
                setPadding(Ui.dp(this@TokensActivity, 16),
                    Ui.dp(this@TokensActivity, 12),
                    Ui.dp(this@TokensActivity, 16),
                    Ui.dp(this@TokensActivity, 12))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, Ui.dp(this@TokensActivity, 8), 0, 0) }
                setOnClickListener { dlg.dismiss(); action() }
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val t = Ui.text(head,
                (if (selected) "✓  " else "") + title,
                16f, pal.text, bold = true)
            t.layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (onEdit != null) {
                val pencil = Ui.text(head, "✎", 18f, pal.accent,
                    bold = true)
                pencil.setPadding(Ui.dp(this@TokensActivity, 14),
                    0, Ui.dp(this@TokensActivity, 4), 0)
                pencil.setOnClickListener {
                    dlg.dismiss(); onEdit()
                }
            }
            r.addView(head)
            Ui.text(r, sub, 13f, pal.textDim)
            card.addView(r)
        }
        val sel = selectedCaller()
        row("All accounts", "Show every Muse account",
            sel.isEmpty()) {
            Store.put(this, Store.K_SELECTED_CALLER, "")
            refreshAccountChip(); load()
        }
        for (label in labels) {
            row(displayName(label),
                "Use this account — its key becomes active",
                sel == label,
                onEdit = { renameAccount(label) }) {
                Store.put(this, Store.K_SELECTED_CALLER, label)
                refreshAccountChip(); load()
                activateAccount(label)
            }
        }
        row("+ Add Muse account",
            "Connect one more Muse, keep the others", false) {
            askLabel()
        }
        row("Change Muse account",
            "Replace the old Muse with a new one", false) {
            changeAccount()
        }
        dlg.show()
    }

    private fun copyText(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }


    /** Pair card on top, but copyable ONLY when setup is fully
     *  complete (Firebase ready). Before that the pair is
     *  incomplete and handing it to Muse is useless — say so
     *  plainly and show no copy buttons (owner's design). */
    private fun pairCard() {
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: return
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return
        val p = Ui.palette(this)
        if (sshAwake == false) {
            val sshWarn = Ui.card(body)
            Ui.label(sshWarn, "Termux SSH not ready")
            Ui.text(sshWarn, "Termux SSH is not awake yet — Muse needs it " +
                "to log in and control this phone.", 14.5f, p.error, bold = true)
            Ui.primaryButton(sshWarn, "Open Termux SSH setup →") {
                startActivity(android.content.Intent(this, GuideActivity::class.java))
            }
        }
        val outer = Ui.card(body)
        val museConnected = Store.get(this, "celebrated") == "1" &&
            SetupState.firebaseReady(this) && !BridgeClient.tokenExpired(this)
        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val headLbl = android.widget.TextView(this).apply {
            text = if (museConnected) "SETUP & PAIR (MUSE CONNECTED ✓)"
                   else "CONNECT YOUR MUSE — 2 STEPS"
            textSize = 11.5f
            letterSpacing = 0.16f
            setTextColor(p.accent)
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggleBtn = android.widget.TextView(this).apply {
            text = if (museConnected) "Show ▾" else "Hide ▴"
            textSize = 12.5f
            setTextColor(p.accent)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(Ui.dp(this@TokensActivity, 10), Ui.dp(this@TokensActivity, 4),
                Ui.dp(this@TokensActivity, 10), Ui.dp(this@TokensActivity, 4))
            background = Ui.rounded(this@TokensActivity, p.surface, 12, p.surfaceStroke)
        }
        headRow.addView(headLbl)
        headRow.addView(toggleBtn)
        outer.addView(headRow)

        if (!SetupState.firebaseReady(this)) {
            Ui.text(outer, "⚠ Pair incomplete — Firebase is not " +
                "ready yet, so this pair cannot be used. Finish " +
                "setup step 6 (Firebase) first; then copy opens " +
                "here.", 15f, p.error, bold = true)
            Ui.primaryButton(outer, "Finish setup (step 6 · Firebase)") {
                startActivity(android.content.Intent(this,
                    SetupActivity::class.java))
            }
        }
        if (fbLive != true) {
            Ui.text(outer, when (fbLive) {
                false -> "⚠ Pair hidden — Firebase refused the " +
                    "live test just now. Fix step 6.5 (rules), " +
                    "then come back; copy opens when the test " +
                    "passes."
                else -> "◐ Checking Firebase live… the steps below stay " +
                    "visible; copy works once the test passes."
            }, 15f, p.error, bold = true)
            if (fbLive == false)
                Ui.primaryButton(outer,
                    "Fix Firebase (setup step 6)") {
                    startActivity(android.content.Intent(this,
                        SetupActivity::class.java)
                        .putExtra("goto_step", 5))
                }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (museConnected) android.view.View.GONE
                         else android.view.View.VISIBLE
        }
        outer.addView(card)
        headRow.setOnClickListener {
            val show = card.visibility != android.view.View.VISIBLE
            card.visibility = if (show) android.view.View.VISIBLE
                              else android.view.View.GONE
            toggleBtn.text = if (show) "Hide ▴" else "Show ▾"
        }
        Ui.text(card, "✓ Setup complete — bridge live, " +
            "Firebase ready. Hand Muse over in " +
            "2 steps (keep this pair private).", 14.5f)
        Ui.text(card, "1 · Download the setup zip", 16f,
            p.text, bold = true)
        Ui.text(card, "Teaches Muse how to " +
            "connect and control this phone by itself.", 13.5f)
        Ui.ghostButton(card, "Download setup package") {
            SetupPackage.download(this)
        }
        Ui.text(card, "2 · Copy the message for Muse", 16f,
            p.text, bold = true)
        Ui.text(card, "Carries your pair (bridge URL + token) " +
            "and the guide link. Send Muse BOTH the zip file " +
            "and this message.", 13.5f)
        lateinit var msgBtn: android.widget.Button
        msgBtn = Ui.primaryButton(card, "Copy message for Muse") {
            Store.put(this, "muse_pair_copied", "1")
            copyText("Muse Bridge pair",
                "Connect to my Muse Bridge. Guide: " +
                "https://gist.github.com/nmruddrobd/" +
                "475e1c95d347bf0c5c25f55670e39aaf\n" +
                SetupPackage.MESSAGE_LINE + "\n$url\n$token")
            msgBtn.text = "✓ Copied!"
            msgBtn.postDelayed({ msgBtn.text = "Copy message for Muse" }, 1800)
        }
        val cells = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        fun cell(colors: IntArray, stroke: Int, title: String,
                 desc: String, btn: String, go: (android.widget.Button) -> Unit) {
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable
                    .GradientDrawable(
                        android.graphics.drawable
                            .GradientDrawable.Orientation.TL_BR,
                        colors).apply {
                            cornerRadius = Ui.dp(this@TokensActivity, 18).toFloat()
                            setStroke(Ui.dp(this@TokensActivity, 1), stroke)
                        }
                setPadding(Ui.dp(this@TokensActivity, 14),
                    Ui.dp(this@TokensActivity, 14),
                    Ui.dp(this@TokensActivity, 14),
                    Ui.dp(this@TokensActivity, 14))
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(
                        Ui.dp(this@TokensActivity, 4), 0,
                        Ui.dp(this@TokensActivity, 4), 0) }
            }
            Ui.text(c, title, 14.5f, p.text, bold = true)
            Ui.text(c, desc, 12.5f, p.textDim).apply {
                setPadding(0, Ui.dp(this@TokensActivity, 4), 0,
                    Ui.dp(this@TokensActivity, 10))
            }
            lateinit var cBtn: android.widget.Button
            cBtn = Ui.ghostButton(c, btn) { go(cBtn) }
            cells.addView(c)
        }
        cell(intArrayOf(p.surface, p.bgTop), p.surfaceStroke,
            "Pair only",
            "Advanced: copy just the bridge URL + token, " +
                "without the message.",
            "Copy pair") { b ->
            Store.put(this, "muse_pair_copied", "1")
            copyText("Muse Bridge pair", "$url\n$token")
            b.text = "✓ Copied!"
            b.postDelayed({ b.text = "Copy pair" }, 1800)
        }
        cell(intArrayOf(0xFF3A1B1E.toInt(), 0xFF281214.toInt()),
            0xFF7F1D1D.toInt(),
            "Rotate token",
            "Only if the pair may have leaked, or to cut " +
                "off an old Muse.",
            "Rotate") { _ -> confirmRotate() }
        card.addView(cells)
        // Token expiry (30 days, sliding): shown plainly. The
        // "New token" recover button appears ONLY when the token
        // has expired (owner's design) — hidden in normal use.
        when {
            BridgeClient.tokenExpired(this) -> {
                Ui.text(card, "✕ Token expired — unused for 30 days. " +
                    "Firebase is closed until you recover. Same " +
                    "Sheet, same project, no duplicates.",
                    15f, p.error, bold = true)
                Ui.primaryButton(card, "New token") { confirmRecover() }
            }
            BridgeClient.tokenExpiringSoon(this) -> {
                Ui.text(card, "⚠ Token expires in " +
                    "${BridgeClient.tokenDaysLeft(this)} day(s) if " +
                    "unused. Using the bridge extends it by 30 days.",
                    14.5f, p.error, bold = true)
            }
            else -> {
                Ui.text(card, "Token valid — " +
                    "${BridgeClient.tokenDaysLeft(this)} day(s) left; " +
                    "every use extends it to 30 days.", 13.5f)
            }
        }
    }

    private fun confirmRotate() {
        Ui.dialog(this, "Rotate token?",
            "Only do this if the pair may have leaked, or to " +
                "cut off an old Muse. A new token is made and " +
                "the old one stops working immediately. You " +
                "must hand Muse the new pair (with the setup " +
                "zip) afterwards. Rules do not change.",
            "Rotate", { rotate() }, "Cancel", null)
    }

    private fun rotate() {
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
                val old = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
                val fresh = BridgeClient.newToken()
                val res = BridgeClient.call(url, old, "rotate_token",
                    org.json.JSONObject().put("token_hash",
                        BridgeClient.sha256Hex(fresh)))
                if (!res.optBoolean("ok")) throw IllegalStateException(
                    res.optString("error", "rotate refused"))
                val st = SetupState.load(this)
                st.museToken = fresh
                SetupState.save(this, st)
                Store.put(this, Store.K_TOKEN_LAST_USED,
                    System.currentTimeMillis().toString())
                BridgeLog.add(this, "Token rotated")
                runOnUiThread {
                    Toast.makeText(this,
                        "Token rotated ✓ Copy the new pair for Muse",
                        Toast.LENGTH_LONG).show()
                    thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this,
                        "Rotate failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Recover: script swaps the hash in the same Sheet (proof is
     *  holding the old token), Firebase space follows the new
     *  token, pair card updates with Copy-for-Muse. */
    private fun confirmRecover() {
        Ui.dialog(this, "New token?",
            "A fresh Muse token is made in the same Sheet and " +
                "project — no duplicates. The old token stops " +
                "working at once; hand Muse the new pair after.",
            "New token", { recover() }, "Cancel", null)
    }

    private fun recover() {
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val old = Store.get(this, Store.K_MUSE_TOKEN)!!
                val fresh = BridgeClient.newToken()
                val res = BridgeClient.recoverToken(url, old, fresh,
                        BridgeClient.recoverySecret(this))
                if (!res.optBoolean("ok")) throw IllegalStateException(
                    res.optString("error", "recover refused"))
                val st = SetupState.load(this)
                st.museToken = fresh
                SetupState.save(this, st)
                Store.put(this, Store.K_TOKEN_LAST_USED,
                    System.currentTimeMillis().toString())
                Store.remove(this, Store.K_FB_ERROR)
                BridgeLog.add(this, "Token recovered (new token)")
                runOnUiThread {
                    Toast.makeText(this,
                        "New token ready ✓ Copy the new pair for Muse",
                        Toast.LENGTH_LONG).show()
                    thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this,
                        "Recover failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                    thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                }
            }
        }
    }

    private fun load() {
        body.removeAllViews()
        val p = Ui.palette(this)
        if (!Store.isSetUp(this)) {
            val card = Ui.card(body)
            Ui.text(card, "No tokens yet", 18f, p.text, bold = true)
                .apply { gravity = Gravity.CENTER }
            Ui.text(card, "Finish setup first — it creates your bridge and the " +
                "first token, labelled “Muse”.", 14.5f)
                .apply { gravity = Gravity.CENTER }
            return
        }
        pairCard()
        val loading = Ui.card(body)
        Ui.text(loading, "Loading tokens from your bridge…", 14.5f)
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val token = Store.get(this, Store.K_MUSE_TOKEN)!!
                val res = BridgeClient.call(url, token, "tokens_list")
                val arr = res.optJSONArray("tokens")
                val rows = mutableListOf<List<String>>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    rows.add(listOf(o.optString("label"), "",
                        o.optString("created"),
                        if (o.optBoolean("revoked")) "TRUE" else "FALSE",
                        o.optString("expires"),
                        if (o.optBoolean("expired")) "EXPIRED"
                        else o.optInt("days_left", 30).toString()))
                }
                runOnUiThread { showRows(rows) }
            } catch (e: Exception) {
                runOnUiThread {
                    body.removeAllViews()
                    pairCard()
                    val card = Ui.card(body)
                    val msg = e.message ?: ""
                    Ui.text(card, if (msg.contains("token_expired"))
                        "Token expired — tap New token above to recover."
                        else "Could not load the token list: $msg",
                        14.5f, p.error)
                }
            }
        }
    }

    private fun showRows(rows: List<List<String>>) {
        lastRows = rows
        body.removeAllViews()
        pairCard()
        val p = Ui.palette(this)
        if (rows.isEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "No tokens in the bridge.", 15f, p.text, bold = true)
        }
        val sel = selectedCaller()
        val shown = if (sel.isEmpty()) rows
            else rows.filter { it.getOrElse(0) { "" } == sel }
        if (shown.isEmpty() && rows.isNotEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "“$sel” is no longer in the list. " +
                "Pick All accounts above.", 15f, p.text, bold = true)
        }
        val heading = Ui.text(body,
            "👥  Your Muse accounts", 17f, p.text, bold = true)
        heading.gravity = android.view.Gravity.CENTER
        heading.setPadding(0, Ui.dp(this, 14), 0,
            Ui.dp(this, 4))
        val sub = Ui.text(body,
            "Tap an account to open its token + key controls",
            12.5f, p.textDim)
        sub.gravity = android.view.Gravity.CENTER
        val detailViews = mutableListOf<LinearLayout>()
        shown.forEachIndexed { i, row ->
            val label = row.getOrElse(0) { "" }
            val created = row.getOrElse(2) { "" }
            val revoked = row.getOrElse(3) { "" }.uppercase() == "TRUE"
            val expires = row.getOrElse(4) { "" }
            val expiryState = row.getOrElse(5) { "" }
            val expired = expiryState == "EXPIRED"
            val isActive = !revoked && !expired
            val card = Ui.card(body)
            if (isActive) card.background = Ui.rounded(this,
                p.accentDeep, 22, p.accent)
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = Ui.text(head,
                (if (isActive) "🟢 " else "⚪ ") +
                    displayName(label), 16f, p.text, bold = true)
            name.layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            Ui.chip(head, when {
                    revoked -> "REVOKED"
                    expired -> "EXPIRED"
                    else -> "● RUNNING"
                }, if (revoked || expired) p.error else p.success)
            card.addView(head)
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (isActive)
                    android.view.View.VISIBLE
                else android.view.View.GONE
            }
            card.addView(details)
            detailViews.add(details)
            head.setOnClickListener {
                val opening = details.visibility !=
                    android.view.View.VISIBLE
                detailViews.forEach {
                    it.visibility = android.view.View.GONE
                }
                if (opening) details.visibility =
                    android.view.View.VISIBLE
            }
            Ui.text(details, (if (isActive)
                "This account is connected and working. " else "") +
                "Expires $expires ($expiryState day(s) left)",
                12.5f, if (expired) p.error else p.textDim)
            val hasKey = callerKey(label) != null ||
                (isActive && Store.get(this, Store.K_CALLER_KEY) != null)
            Ui.text(details, if (hasKey)
                "🎫 Token ✓   🔑 Key saved ✓"
            else "🎫 Token ✓   🔑 No key yet — add it " +
                "so this Muse can log in to Termux",
                12.5f, if (hasKey) p.success else p.error)
            val btns = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            if (!hasKey && !revoked) {
                val addKey = Ui.ghostButton(btns, "🔑 Add key") {
                    askPublicKey(label)
                }
                addKey.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0,
                    Ui.dp(this@TokensActivity, 8), 0) }
            }
            if (hasKey && !revoked) {
                val mk = Ui.ghostButton(btns, "▶ Make active") {
                    activateAccount(label)
                }
                mk.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0,
                    Ui.dp(this@TokensActivity, 8), 0) }
            }
            val rename = Ui.ghostButton(btns, "✎ Rename") {
                renameAccount(label)
            }
            rename.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT)
            val act = Ui.ghostButton(btns,
                if (!revoked) "Revoke" else "Remove") {
                if (!revoked) confirmRevoke(label, i + 2)
                else confirmRemove(label, created)
            }
            act.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(Ui.dp(this@TokensActivity, 8), 0, 0, 0) }
            details.addView(btns)
        }
        Ui.label(body, "More actions")
        fun actionRow(title: String,
                      desc: String, btn: String,
                      primary: Boolean = false,
                      go: () -> Unit) {
            val card = Ui.card(body)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            Ui.text(left, title, 15.5f, p.text,
                bold = true)
            Ui.text(left, desc, 12.5f, p.textDim)
            row.addView(left)
            val b = if (primary)
                Ui.primaryButton(row, btn) { go() }
            else Ui.ghostButton(row, btn) { go() }
            b.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(Ui.dp(this@TokensActivity, 12), 0, 0, 0) }
            card.addView(row)
        }
        actionRow("Change Muse account",
            "Old Muse out, new Muse in — guided 3 steps.",
            "Start", primary = true) { changeAccount() }
        actionRow("Add another Muse",
            "Connect one more Muse; the others keep working.",
            "Add") { askLabel() }
        actionRow("SSH keys",
            "Saved + Termux authorized_keys in one list.", "Open") {
            startActivity(android.content.Intent(this, KeyListActivity::class.java))
        }
        actionRow("Remove a Muse key",
            "Cut off one Muse's Termux login.", "Remove") {
            askRemovePublicKey()
        }
        Ui.text(body, "Each Muse needs two things: a " +
            "token (its account above) and its key in " +
            "Termux. Remove any one Muse any time — " +
            "revoke its token and remove its key; the " +
            "others keep working.", 13f, p.textDim)
    }

    private fun confirmRevoke(label: String, sheetRow: Int) {
        Ui.dialog(this, "Revoke “$label”?",
            "This caller will no longer be able to use the bridge. " +
                "Other tokens keep working.", "Revoke", {
                thread {
                    try {
                        val url = Store.get(this, Store.K_SCRIPT_URL) ?: return@thread
                        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return@thread
                        BridgeClient.call(url, token, "token_revoke",
                            org.json.JSONObject().put("label", label))
                        runOnUiThread { load() }
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(this, "Revoke failed: ${e.message}",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }, "Cancel", null)
    }

    private fun confirmRemove(label: String, created: String) {
        Ui.dialog(this, "Remove “$label”?",
            "This revoked token is deleted from the list and " +
                "from your Sheet. It already cannot be used; " +
                "removing only cleans up. This cannot be undone.",
            "Remove", {
                thread {
                    try {
                        val url = Store.get(this, Store.K_SCRIPT_URL)
                            ?: return@thread
                        val token = Store.get(this, Store.K_MUSE_TOKEN)
                            ?: return@thread
                        val res = BridgeClient.call(url, token,
                            "token_remove",
                            org.json.JSONObject().put("label", label)
                                .put("created", created))
                        if (!res.optBoolean("ok")) {
                            val err = res.optString("error")
                            throw IllegalStateException(
                                if (err == "unknown_action")
                                    "your bridge script is older than " +
                                    "this button — use “Update bridge " +
                                    "script” on Home, then try again"
                                else err.ifEmpty { "remove refused" })
                        }
                        BridgeLog.add(this, "Revoked token removed: $label")
                        runOnUiThread {
                            Toast.makeText(this,
                                "Removed ✓", Toast.LENGTH_SHORT).show()
                            thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            Toast.makeText(this,
                                "Remove failed: ${e.message}",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }, "Cancel", null)
    }

    private fun askPublicKey(forLabel: String? = null) {
        val input = EditText(this).apply {
            hint = "ssh-ed25519 AAAA… caller-name"
            minLines = 3
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this@TokensActivity)?.toString()?.trim()
                if (clip != null && clip.startsWith("ssh-")) setText(clip)
            } catch (_: Exception) { }
        }
        Ui.dialog(this, "Caller's public key",
            "Paste the public key the caller gave you. " +
                "It is safe to share — the private key never leaves the caller.",
            "Prepare command", {
                val key = input.text.toString().trim()
                if (!key.startsWith("ssh-") || key.length < 60) {
                    Toast.makeText(this, "That does not look like a public key.",
                        Toast.LENGTH_LONG).show()
                } else {
                    val cmd = "mkdir -p ~/.ssh && echo '" + key +
                        "' >> ~/.ssh/authorized_keys && chmod 700 ~/.ssh && " +
                        "chmod 600 ~/.ssh/authorized_keys && echo KEY-ADDED"
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("termux command", cmd))
                    saveCallerKey(forLabel
                        ?: selectedCaller().ifEmpty { "Muse" }, key)
                    BridgeLog.add(this, "Public key prepared for Termux install")
                    Ui.dialog(this, "Command copied",
                        "Open Termux, paste, press Enter. " +
                            "When you see KEY-ADDED, this caller can log in " +
                            "through the bridge.", "OK", null)
                }
            }, "Cancel", null, input)
    }

    /** Removing a caller = revoke their token (above) AND take
     *  their public key out of Termux authorized_keys. Without
     *  this, an old Muse account's key would keep working. */
    private fun askRemovePublicKey() {
        val input = EditText(this).apply {
            hint = "ssh-ed25519 AAAA… caller-name"
            minLines = 3
        }
        Ui.dialog(this, "Remove caller's public key",
            "Paste the OLD caller's public key (the one to remove). " +
                "Also revoke their token above — both together " +
                "cut the old caller off completely.",
            "Prepare command", {
                val key = input.text.toString().trim()
                if (!key.startsWith("ssh-") || key.length < 60) {
                    Toast.makeText(this, "That does not look like a public key.",
                        Toast.LENGTH_LONG).show()
                } else {
                    val blob = key.split(" ").getOrNull(1) ?: key
                    val cmd = "grep -vF '" + blob +
                        "' ~/.ssh/authorized_keys > ~/.ssh/authorized_keys.tmp" +
                        " && mv ~/.ssh/authorized_keys.tmp ~/.ssh/authorized_keys" +
                        " && chmod 600 ~/.ssh/authorized_keys && echo KEY-REMOVED"
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("termux command", cmd))
                    BridgeLog.add(this, "Public key removal prepared for Termux")
                    Ui.dialog(this, "Command copied",
                        "Open Termux, paste, press Enter. " +
                            "When you see KEY-REMOVED, that caller can " +
                            "no longer log in.",
                        "OK", null)
                }
            }, "Cancel", null, input)
    }

    /** Change Muse account in one guided flow: ask the new
     *  Muse for its key, one Termux command swaps old key for
     *  new, a fresh token is created, old tokens are revoked,
     *  and the pair card now shows the new pair. */
    private fun changeAccount() {
        Ui.dialog(this, "Change Muse account",
            "Step 1 of 3: send the new Muse this message and " +
                "wait for its public key.\n\n" +
                "Give me your SSH public key (the one line " +
                "starting with ssh-ed25519). If you do not have " +
                "one yet, generate it first with: ssh-keygen " +
                "-t ed25519 -f ~/.ssh/id_ed25519 -N '' then " +
                "send me ~/.ssh/id_ed25519.pub",
            "Copy message", {
                copyText("Ask Muse for its public key",
                    "Give me your SSH public key (the one line " +
                    "starting with ssh-ed25519). If you do not " +
                    "have one yet, generate it first with: " +
                    "ssh-keygen -t ed25519 -f ~/.ssh/id_ed25519 -N '' " +
                    "then send me the contents of ~/.ssh/id_ed25519.pub")
                changeAccountKey()
            }, "I have the key", { changeAccountKey() })
    }

    private fun changeAccountKey() {
        val input = EditText(this).apply {
            hint = "ssh-ed25519 AAAA… new-muse"
            minLines = 3
        }
        Ui.dialog(this, "Step 2 of 3 — new public key",
            "Paste the NEW Muse's public key. One Termux " +
                "command will add it and remove the old key.",
            "Prepare command", {
                val key = input.text.toString().trim()
                if (!key.startsWith("ssh-") || key.length < 60) {
                    Toast.makeText(this,
                        "That does not look like a public key.",
                        Toast.LENGTH_LONG).show()
                } else {
                    val old = Store.get(this, Store.K_CALLER_KEY)
                    val oldBlob = old?.split(" ")?.getOrNull(1)
                    val newBlob = key.split(" ").getOrNull(1)
                    var cmd = "mkdir -p ~/.ssh && echo '" + key +
                        "' >> ~/.ssh/authorized_keys"
                    if (oldBlob != null && oldBlob != newBlob) {
                        cmd += " && grep -vF '" + oldBlob +
                            "' ~/.ssh/authorized_keys > ~/.ssh/ak.tmp" +
                            " && mv ~/.ssh/ak.tmp ~/.ssh/authorized_keys"
                    }
                    cmd += " && chmod 700 ~/.ssh && chmod 600 " +
                        "~/.ssh/authorized_keys && echo KEY-CHANGED"
                    val cm = getSystemService(
                        Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(
                        ClipData.newPlainText("termux command", cmd))
                    saveCallerKey("Muse", key)

                    BridgeLog.add(this, "Account change: key swap prepared")
                    Ui.dialog(this, "Command copied",
                        "Open Termux, paste, press Enter. When " +
                            "you see KEY-CHANGED, come back and " +
                            "tap Done — a fresh token is created " +
                            "and the old ones are revoked.",
                        "Done — KEY-CHANGED seen",
                        { changeAccountToken() }, "Later", null)
                }
            }, "Cancel", null, input)
    }

    private fun changeAccountToken() {
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val mine = Store.get(this, Store.K_MUSE_TOKEN)!!
                val label = "Muse " + java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date())
                val token = BridgeClient.newToken()
                val res = BridgeClient.call(url, mine, "token_add",
                    org.json.JSONObject().put("label", label)
                        .put("token_hash", BridgeClient.sha256Hex(token)))
                if (!res.optBoolean("ok")) throw IllegalStateException(
                    res.optString("error", "token_add refused"))
                // Revoke every other active token: the old
                // account is cut off in the same flow.
                for (row in lastRows) {
                    val oldLabel = row.getOrElse(0) { "" }
                    val revoked = row.getOrElse(3) { "" }
                        .uppercase() == "TRUE"
                    if (!revoked && oldLabel.isNotEmpty() &&
                        oldLabel != label) {
                        try {
                            BridgeClient.call(url, token,
                                "token_revoke",
                                org.json.JSONObject()
                                    .put("label", oldLabel))
                        } catch (e: Exception) { }
                    }
                }
                Store.put(this, Store.K_MUSE_TOKEN, token)
                BridgeLog.add(this, "Account changed: new token $label")
                runOnUiThread {
                    Ui.dialog(this, "Step 3 of 3 — new pair",
                        "Account changed. Send the new Muse the " +
                            "setup zip plus this message:\n\n" +
                            "Connect to my phone with Muse Bridge. " +
                            "First read the guide at https://" +
                            "gist.github.com/nmruddrobd/" +
                            "475e1c95d347bf0c5c25f55670e39aaf and " +
                            "follow it. " + SetupPackage.MESSAGE_LINE +
                            " My pair:\nURL: $url\nToken: $token",
                        "Copy message", {
                            copyText("Muse Bridge pair",
                                "Connect to my phone with Muse " +
                                "Bridge. First read the guide at " +
                                "https://gist.github.com/nmruddrobd/" +
                                "475e1c95d347bf0c5c25f55670e39aaf " +
                                "and follow it. " +
                                SetupPackage.MESSAGE_LINE +
                                " My pair:\nURL: $url\nToken: $token")
                            thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                        }, "Download setup zip", {
                            SetupPackage.download(this)
                            thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                        })
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this,
                        "Account change failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun askLabel() {
        val input = EditText(this).apply { hint = "Caller name, e.g. Muse" }
        Ui.dialog(this, "New token",
            "Name the caller. Whoever uses this token appears in " +
                "Usage under this name.", "Create", {
                val label = input.text.toString().trim()
                if (label.isEmpty()) {
                    Toast.makeText(this, "Give the caller a name first.",
                        Toast.LENGTH_SHORT).show()
                } else {
                    createToken(label)
                }
            }, "Cancel", null, input)
    }

    private fun createToken(label: String) {
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val mine = Store.get(this, Store.K_MUSE_TOKEN)!!
                val token = BridgeClient.newToken()
                val res = BridgeClient.call(url, mine, "token_add",
                    org.json.JSONObject().put("label", label)
                        .put("token_hash", BridgeClient.sha256Hex(token)))
                if (!res.optBoolean("ok")) throw IllegalStateException(
                    res.optString("error", "token_add refused"))
                runOnUiThread {
                    Ui.dialog(this, "New Muse account — “$label”",
                        "Send the new Muse BOTH: the setup zip " +
                            "and this message. The pair is shown " +
                            "only once:\n\nConnect to my phone " +
                            "with Muse Bridge. First read the " +
                            "guide at https://gist.github.com/" +
                            "nmruddrobd/475e1c95d347bf0c5c25f5567" +
                            "0e39aaf and follow it. " +
                            SetupPackage.MESSAGE_LINE +
                            " My pair:\nURL: $url\nToken: $token",
                        "Copy message", {
                            copyText("Muse Bridge pair",
                                "Connect to my phone with Muse " +
                                "Bridge. First read the guide at " +
                                "https://gist.github.com/nmruddrobd/" +
                                "475e1c95d347bf0c5c25f55670e39aaf " +
                                "and follow it. " +
                                SetupPackage.MESSAGE_LINE +
                                " My pair:\nURL: $url\nToken: $token")
                            thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                        }, "Download setup zip", {
                            SetupPackage.download(this)
                            thread {
            sshAwake = SshCheck.banner() != null
            runOnUiThread { load() }
        }
        load()
                        })
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Create failed: ${e.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
