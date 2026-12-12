package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Step 3 setup wizard: creates the Sheet, the Apps Script bridge and
 *  the first ("Muse") token inside the owner's own Google account,
 *  then proves the bridge answers with a real ping. */
class SetupActivity : Activity() {

    private lateinit var body: LinearLayout

    // (label, how) — how = AUTO (app does it) or MANUAL (user tap)
    private val stepLabels = listOf(
        "Create the Muse Bridge sheet in your Drive" to "AUTO",
        "Write tabs, headers and the Muse token hash" to "AUTO",
        "Create the Apps Script bridge project" to "AUTO",
        "Upload the bridge code" to "AUTO",
        "Deploy it as a web app" to "AUTO",
        "Ping the bridge with the Muse token" to "AUTO",
        "Approve the script once in the browser" to "MANUAL · 1 tap",
        "Set up the fast lane (your own Firebase)" to "AUTO"
    )
    private val stepViews = mutableListOf<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Setup", "Your bridge, in your account")
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        if (Store.isSetUp(this)) showDone() else showIntro()
        Ui.animateIn(root)
    }

    private fun clearBody() {
        body.removeAllViews()
        stepViews.clear()
    }

    private fun showIntro() {
        clearBody()
        val p = Ui.palette(this)
        val card = Ui.card(body)
        Ui.label(card, "One-time setup")
        val email = Store.get(this, Store.K_EMAIL)
        Ui.text(card, "Signed in" + (if (email != null) " as $email" else "") + ".", 15f, p.text, bold = true)
        Ui.text(card, "Setup creates, inside your own Google account: a Sheet " +
            "(the bridge's notice board), an Apps Script web app (the bridge " +
            "itself), and a token labelled “Muse” to hand to your assistant. " +
            "Nothing is created on anyone else's server. If a previous " +
            "setup already exists in this account, it is found and " +
            "reused — setup never creates duplicates.")
        Ui.primaryButton(body, "Start setup") { runSetup() }
    }

    private fun showSteps() {
        clearBody()
        val card = Ui.card(body)
        Ui.label(card, "Setting up — 7 auto · 1 manual")
        for ((label, how) in stepLabels) {
            stepViews.add(Ui.text(card, "○  $label  [$how]", 15f))
        }
    }

    private fun setStep(index: Int, mark: String, color: Int) {
        runOnUiThread {
            if (index in stepViews.indices) {
                val (label, how) = stepLabels[index]
                stepViews[index].text = "$mark  $label  [$how]"
                stepViews[index].setTextColor(color)
            }
        }
    }

    /** Resume-capable setup (docs/NO-WASTE-FIX-PLAN.md): every ID is
     *  saved the moment it exists, existing resources are searched
     *  for and reused, and a retry continues from the first
     *  unfinished step. Tapping setup any number of times creates
     *  nothing twice. */
    private fun runSetup() {
        val p = Ui.palette(this)
        showSteps()
        thread {
            var step = 0
            try {
                val access = Auth.accessToken(this)
                    ?: throw IllegalStateException("Sign-in expired — go back and sign in again.")
                val st = SetupState.load(this)

                // 1) Sheet: saved -> Drive search -> create.
                setStep(step, "◐", p.accent)
                var sheetId = st.sheetId
                if (sheetId != null && !GoogleApi.sheetExists(access, sheetId)) {
                    BridgeLog.add(this, "Saved sheet is gone; searching Drive before creating")
                    sheetId = null
                    st.sheetId = null; st.scriptId = null; st.scriptUrl = null
                    st.unmark(SetupState.STEP_SHEET, SetupState.STEP_SEEDED,
                        SetupState.STEP_SCRIPT, SetupState.STEP_UPLOADED,
                        SetupState.STEP_DEPLOYED, SetupState.STEP_PING)
                    SetupState.save(this, st)
                }
                if (sheetId == null) {
                    sheetId = GoogleApi.findBridgeSheet(access)
                    if (sheetId != null) {
                        BridgeLog.add(this, "Found existing Muse Bridge sheet — reusing it")
                        GoogleApi.ensureSheetTabs(access, sheetId)
                    } else {
                        sheetId = GoogleApi.createSheet(access)
                    }
                    st.sheetId = sheetId
                    st.mark(SetupState.STEP_SHEET)
                    SetupState.save(this, st) // record immediately
                }
                setStep(step++, "●", p.success)

                // 2) Token + seed (skip when already seeded).
                setStep(step, "◐", p.accent)
                var museToken = st.museToken
                if (museToken == null) {
                    museToken = GoogleApi.newToken()
                    st.museToken = museToken
                    SetupState.save(this, st) // before seeding, not after
                    st.unmark(SetupState.STEP_SEEDED)
                }
                if (!st.done(SetupState.STEP_SEEDED)) {
                    GoogleApi.ensureSheetTabs(access, sheetId)
                    GoogleApi.seedSheet(access, sheetId, GoogleApi.sha256Hex(museToken))
                    st.mark(SetupState.STEP_SEEDED)
                    SetupState.save(this, st)
                }
                setStep(step++, "●", p.success)

                // 3) Script: saved -> bound-script search -> create.
                setStep(step, "◐", p.accent)
                var scriptId = st.scriptId
                if (scriptId != null && !GoogleApi.scriptExists(access, scriptId)) {
                    BridgeLog.add(this, "Saved script is gone; searching before creating")
                    scriptId = null
                    st.scriptId = null; st.scriptUrl = null; st.scriptHash = null
                    st.unmark(SetupState.STEP_SCRIPT, SetupState.STEP_UPLOADED,
                        SetupState.STEP_DEPLOYED, SetupState.STEP_PING)
                    SetupState.save(this, st)
                }
                if (scriptId == null) {
                    scriptId = GoogleApi.findBoundScript(access, sheetId)
                        ?: GoogleApi.createScriptProject(access, sheetId)
                    st.scriptId = scriptId
                    st.mark(SetupState.STEP_SCRIPT)
                    SetupState.save(this, st) // record immediately
                }
                setStep(step++, "●", p.success)

                // 4) Upload only when the code actually changed.
                setStep(step, "◐", p.accent)
                if (st.scriptHash != GoogleApi.scriptSourceHash()) {
                    GoogleApi.uploadScript(access, scriptId)
                    st.scriptHash = GoogleApi.scriptSourceHash()
                    st.mark(SetupState.STEP_UPLOADED)
                    SetupState.save(this, st)
                }
                setStep(step++, "●", p.success)

                // 5) Deploy: reuses the live deployment when present.
                setStep(step, "◐", p.accent)
                var scriptUrl = st.scriptUrl
                if (scriptUrl == null) {
                    scriptUrl = GoogleApi.deployScript(access, scriptId)
                    st.scriptUrl = scriptUrl
                    st.mark(SetupState.STEP_DEPLOYED)
                    SetupState.save(this, st) // record immediately
                }
                setStep(step++, "●", p.success)

                // 6) Ping the same bridge (never a new one).
                setStep(step, "◐", p.accent)
                val pingError = pingWithRetries(scriptUrl, museToken)
                if (pingError != null) {
                    setStep(step, "✕", p.error)
                    runOnUiThread { showPingHelp(pingError) }
                    return@thread
                }
                st.mark(SetupState.STEP_PING)
                SetupState.save(this, st)
                setStep(step++, "●", p.success)
                setStep(step++, "●", p.success) // manual approve: ping answered

                // 7) Fast lane through the one guarded entry point.
                setStep(step, "◐", p.accent)
                if (runFastLane(access, museToken)) setStep(step, "●", p.success)
                else setStep(step, "○", p.accent)
                runOnUiThread { showDone() }
            } catch (e: Exception) {
                setStep(step, "✕", p.error)
                val msg = e.message ?: "Setup failed."
                val needsToggle = msg.contains("Apps Script API", ignoreCase = true) ||
                    msg.contains("script.googleapis.com", ignoreCase = true) && msg.contains("403")
                runOnUiThread { showError(msg, needsToggle) }
            }
        }
    }

    /** Fast lane via the guarded entry point; false = pending, the
     *  bridge itself still works and a retry resumes the same project. */
    private fun runFastLane(access: String, token: String): Boolean {
        return try {
            FirebaseSetup.ensureFastLane(this, access,
                GoogleApi.sha256Hex(token)) { }
            true
        } catch (e: Exception) {
            BridgeLog.add(this, "Fast lane pending (will resume): ${e.message}")
            false
        }
    }

    /** Returns null on success, else a human-readable error. */
    private fun pingWithRetries(scriptUrl: String, token: String): String? {
        var lastError = "unknown"
        for (attempt in 1..6) {
            try {
                val res = GoogleApi.bridgePing(scriptUrl, token)
                if (res.optBoolean("ok")) return null
                lastError = res.optString("error", "unknown")
            } catch (e: GoogleApi.ApiException) {
                lastError = if (e.code == 403) "HTTP 403 (authorization needed)"
                            else "HTTP ${e.code}"
            } catch (e: Exception) {
                lastError = e.message ?: "network"
            }
            Thread.sleep(4000)
        }
        return lastError
    }

    /** The deployed script needs its owner's one-time authorization
     *  before anonymous token calls work. Guide the user through it,
     *  then re-test the same bridge (no re-setup). */
    private fun showPingHelp(error: String) {
        val p = Ui.palette(this)
        val card = Ui.card(body)
        Ui.label(card, "One Google approval needed")
        Ui.text(card, "Your bridge is built and deployed, but Google wants " +
            "you to approve the script once before it answers callers " +
            "($error). Tap below, choose the same account, approve, " +
            "come back and test again.", 14.5f)
        val guide = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.approve_guide)
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        card.addView(guide, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        Ui.text(card, "1. Click the ▶ Run button at the top.\n" +
            "2. Review permissions → choose your account → Allow.\n" +
            "3. When the Execution log says \"Execution completed\", " +
            "you are done — come back to this app. It checks by itself " +
            "every few seconds and will tell you when the bridge answers.",
            14.5f, p.text, bold = true)
        Ui.primaryButton(card, "Approve bridge in browser") {
            val scriptId = Store.get(this, Store.K_SCRIPT_ID) ?: ""
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                "https://accounts.google.com/AccountChooser?Email=" +
                    Uri.encode(Store.get(this, Store.K_EMAIL) ?: "") +
                    "&continue=" + Uri.encode(
                        "https://script.google.com/home/projects/$scriptId/edit"))))
        }
        // Auto-check: the moment approval lands, say so — the user
        // should not have to guess whether Run worked.
        thread {
            val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
            val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
            repeat(60) {
                Thread.sleep(5000)
                if (isFinishing) return@thread
                if (try { GoogleApi.bridgePing(url, token); true } catch (e: Exception) { false }) {
                    StepNotify.show(this, "Bridge approved ✓",
                        "Tap OK to continue setup — the app finishes " +
                            "the rest by itself.")
                    runOnUiThread { autoAdvance() }
                    return@thread
                }
            }
        }
        Ui.ghostButton(card, "Test ping again") {
            val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
            val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
            // Same page: steps stay, marks update live, copy pair
            // appears below when done — no separate copy page.
            showSteps()
            for (i in 0..4) setStep(i, "●", p.success)
            setStep(5, "◐", p.accent)
            thread {
                val err = pingWithRetries(url, token)
                if (err != null) {
                    setStep(5, "✕", p.error)
                    runOnUiThread { showPingHelp(err) }
                    return@thread
                }
                setStep(5, "●", p.success)
                setStep(6, "●", p.success)
                if (Store.get(this, Store.K_FB_URL) == null) {
                    setStep(7, "◐", p.accent)
                    try {
                        val access = Auth.accessToken(this)
                        if (access != null) {
                            if (!runFastLane(access, token)) throw IllegalStateException("fast lane pending")
                            setStep(7, "●", p.success)
                        } else setStep(7, "○", p.accent)
                    } catch (e: Exception) {
                        setStep(7, "○", p.accent)
                        BridgeLog.add(this,
                            "Fast lane after approval failed: ${e.message}")
                    }
                } else setStep(7, "●", p.success)
                runOnUiThread { appendPairAndFinish() }
            }
        }
        Ui.ghostButton(body, "Back to home") { finish() }
    }

    /** Approval landed by itself: mark steps, run fast lane, show pair. */
    private fun autoAdvance() {
        val p = Ui.palette(this)
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        showSteps()
        for (i in 0..6) setStep(i, "\u25CF", p.success)
        thread {
            if (Store.get(this, Store.K_FB_URL) == null) {
                setStep(7, "\u25D0", p.accent)
                try {
                    val access = Auth.accessToken(this)
                    if (access != null) {
                        if (!runFastLane(access, token)) throw IllegalStateException("fast lane pending")
                        setStep(7, "\u25CF", p.success)
                        StepNotify.show(this, "Fast lane ready ✓",
                            "Tap OK — your bridge is fully live.")
                    } else setStep(7, "\u25CB", p.accent)
                } catch (e: Exception) {
                    setStep(7, "\u25CB", p.accent)
                    BridgeLog.add(this, "Fast lane auto failed: ${e.message}")
                }
            } else setStep(7, "\u25CF", p.success)
            runOnUiThread { appendPairAndFinish() }
        }
    }

    private fun showError(message: String, needsToggle: Boolean) {
        val p = Ui.palette(this)
        val card = Ui.card(body)
        Ui.label(card, "Setup stopped")
        val scopeMissing = message.contains("insufficient", true) ||
            message.contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT", true)
        if (scopeMissing) {
            Ui.text(card, "Some Google permissions were not ticked. " +
                "Sign in again and tick Select all on the consent " +
                "screen — the bridge needs every box.", 14.5f, p.error)
            Ui.primaryButton(card, "Sign in again") {
                Auth.signOut(this)
                finish()
            }
        } else {
            Ui.text(card, message, 14.5f, p.error)
        }
        if (needsToggle) {
            Ui.text(card, "One switch is needed in your Google account: " +
                "“Google Apps Script API” must be ON. The link opens in " +
                "your signed-in account — tap the switch in the picture, " +
                "come back and retry.")
            val guide = android.widget.ImageView(this).apply {
                setImageResource(R.drawable.guide_script_api)
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            card.addView(guide, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            Ui.ghostButton(card, "Open Apps Script settings") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://accounts.google.com/AccountChooser?Email=" +
                        Uri.encode(Store.get(this, Store.K_EMAIL) ?: "") +
                        "&continue=" + Uri.encode(
                            "https://script.google.com/home/usersettings"))))
            }
        }
        // Confess half-finished state: it is saved and Retry resumes
        // it; deleting it is the user's explicit choice, never silent.
        val st = SetupState.load(this)
        if (st.sheetId != null && !st.done(SetupState.STEP_PING)) {
            Ui.text(card, "Your half-finished setup is saved — Retry " +
                "resumes the same Sheet and Script, it does not create " +
                "new ones.", 14.5f, p.accent)
            Ui.ghostButton(card, "Delete incomplete setup & start fresh") {
                thread {
                    try {
                        val access = Auth.accessToken(this)
                        if (access != null) {
                            st.sheetId?.let { GoogleApi.trashDriveFile(access, it) }
                            st.scriptId?.let { GoogleApi.trashDriveFile(access, it) }
                            st.fbProject?.let {
                                if (!st.done(SetupState.STEP_FAST_LANE))
                                    FirebaseSetup.deleteProject(access, it)
                            }
                        }
                    } catch (e: Exception) {
                        BridgeLog.add(this, "Incomplete-setup delete failed: ${e.message}")
                    }
                    SetupState.forget(this, st.email)
                    runOnUiThread { showIntro() }
                }
            }
        }
        Ui.primaryButton(body, "Retry setup (resumes)") { runSetup() }
    }

    private fun appendPairAndFinish() {
        val p = Ui.palette(this)
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        val card = Ui.card(body)
        Ui.text(card, "Your bridge is live", 19f, p.text, bold = true)
            .apply { gravity = Gravity.CENTER }
        Ui.text(card, "Hand this pair to Muse — it is the only key to " +
            "your bridge. It also stays in Tokens, always.", 14f)
            .apply { gravity = Gravity.CENTER }
        Ui.label(card, "Bridge URL")
        Ui.text(card, url, 13f, p.text)
        Ui.ghostButton(card, "Copy URL") { copy("Bridge URL", url) }
        Ui.label(card, "Muse token")
        Ui.text(card, token, 13f, p.text)
        Ui.ghostButton(card, "Copy token") { copy("Muse token", token) }
        Ui.text(card, "Connect Muse in 3 steps: ① Copy the message " +
            "below  ② Paste it in your Muse  ③ Muse connects " +
            "by itself.", 14f, p.text)
        Ui.primaryButton(card, "Copy message for Muse") {
            copy("Muse Bridge pair", "Connect to my phone with Muse Bridge. First read the guide at https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf and follow it. My pair:\nURL: $url\nToken: $token")
        }
        if (Store.get(this, Store.K_FB_URL) == null) {
            Ui.text(card, "Fast lane pending — one Firebase terms tick " +
                "is needed. You do not build a project; the app does. " +
                "Tap the box in the picture, accept the terms, then " +
                "retry from Home.", 14f, p.accent)
            val fbGuide = android.widget.ImageView(this).apply {
                setImageResource(R.drawable.guide_firebase)
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            card.addView(fbGuide, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT))
            Ui.ghostButton(card, "Open Firebase console") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://accounts.google.com/AccountChooser?Email=" +
                        Uri.encode(Store.get(this, Store.K_EMAIL) ?: "") +
                        "&continue=" + Uri.encode(
                            "https://console.firebase.google.com/"))))
            }
        }
        Ui.ghostButton(body, "Back to home") { finish() }
    }

    private fun showDone() {
        clearBody()
        val p = Ui.palette(this)
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""

        val summary = Ui.card(body)
        Ui.label(summary, "Setup steps — 7 auto · 1 manual")
        val fbDone = Store.get(this, Store.K_FB_URL) != null
        for ((i, pairLabel) in stepLabels.withIndex()) {
            val (label, how) = pairLabel
            val done = i < 7 || fbDone
            Ui.text(summary,
                (if (done) "●  " else "○  ") + label + "  [$how]" +
                    (if (!done) " — pending, retry below" else ""),
                14.5f, if (done) p.success else p.accent)
        }
        val card = Ui.card(body)
        card.addView(BridgeArtView(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 110)))
        Ui.text(card, "Your bridge is live", 19f, p.text, bold = true)
            .apply { gravity = Gravity.CENTER }
        Ui.text(card, "Hand this pair to Muse — it is the only key to your " +
            "bridge, and every use will appear in Usage under the name “Muse”.",
            14f).apply { gravity = Gravity.CENTER }

        val pair = Ui.card(body)
        Ui.label(pair, "Bridge URL")
        Ui.text(pair, url, 13f, p.text)
        Ui.ghostButton(pair, "Copy URL") { copy("Bridge URL", url) }
        Ui.label(pair, "Muse token")
        Ui.text(pair, token, 13f, p.text)
        Ui.ghostButton(pair, "Copy token") { copy("Muse token", token) }
        Ui.text(pair, "Connect Muse in 3 steps: ① Copy the message " +
            "below  ② Paste it in your Muse  ③ Muse connects " +
            "by itself.", 14f, p.text)
        Ui.primaryButton(pair, "Copy message for Muse") {
            copy("Muse Bridge pair", "Connect to my phone with Muse Bridge. First read the guide at https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf and follow it. My pair:\nURL: $url\nToken: $token")
        }

        if (Store.get(this, Store.K_FB_URL) == null) {
            val fb = Ui.card(body)
            Ui.label(fb, "Fast lane — one approval may be needed")
            Ui.text(fb, "The bridge works already. For the fast lane, " +
                "Google may ask you to accept the Firebase Terms once " +
                "in your account. Open the console, accept, come back " +
                "and retry — everything else is automatic.")
            Ui.primaryButton(fb, "Open Firebase console (accept terms)") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://accounts.google.com/AccountChooser?Email=" +
                        Uri.encode(Store.get(this, Store.K_EMAIL) ?: "") +
                        "&continue=" + Uri.encode(
                            "https://console.firebase.google.com/"))))
            }
            Ui.ghostButton(fb, "Retry fast lane setup") {
                Toast.makeText(this, "Setting up fast lane…",
                    Toast.LENGTH_SHORT).show()
                thread {
                    val ok = try {
                        val access = Auth.accessToken(this)
                        if (access == null) false else {
                            if (!runFastLane(access, token)) throw IllegalStateException("fast lane pending")
                            true
                        }
                    } catch (e: Exception) {
                        BridgeLog.add(this, "Fast lane retry failed: ${e.message}")
                        false
                    }
                    runOnUiThread {
                        Toast.makeText(this,
                            if (ok) "Fast lane ready ✓"
                            else "Still blocked — accept Firebase terms first",
                            Toast.LENGTH_LONG).show()
                        if (ok) showDone()
                    }
                }
            }
        }

        Ui.ghostButton(body, "Back to home") { finish() }
    }

    private fun copy(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }
}
