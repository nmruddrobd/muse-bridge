package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Step 4 deploy guide, Step 5 connect/recover, and Step 6 Firebase
 *  cards extracted from SetupActivity to keep both files well under
 *  the 2,000-line limit. */
/** Step-by-step deploy guide. Annotated screenshots slot in here
 *  (guide_deploy_* drawables) when captured on a real account. */
internal fun SetupActivity.deployGuide(card: LinearLayout) {
    val p = Ui.palette(this)
    Ui.text(card, "⚠ Already deployed before? Do NOT make a " +
        "new deployment — a new one means a new link and the " +
        "old pair dies. Reuse the same deployment: Deploy → " +
        "Manage deployments → pencil → New version → Deploy. " +
        "The link stays the same. The steps below are only " +
        "for the very first deployment.", 15f, p.error, bold = true)
    val steps = listOf(
        "Open your existing bridge script project (step 3, under your Gmail) — never a second project. Its name may still say “Untitled project” if it was never renamed: that IS your project, open that one. (A template copy arrives already named “Muse Bridge”.)",
        "First time only: Tap Deploy → New deployment.",
        "“Select type” gear icon → choose “Web app”.",
        "Configuration opens: Execute as: Me.  Who has access: Anyone.",
        "Tap Deploy. An “Authorize access” prompt is normal " +
            "the first time — tap it, pick your account, Allow. " +
            "It comes only once. No success dialog comes on " +
            "this first try — permission takes you away first.",
        "If a wrong link / “unable to open the file” appears after permission, do nothing — the app takes you back to your project and restarts Deploy by itself. No duplicate is created.",
        "After permission, if a wrong link appears, wait — the app brings you back and deploys again by itself. This time no permission is asked, the success dialog comes, and the app reads the Web app URL (ends in /exec) by itself. If a deployment was already made, it reads the link from Manage deployments instead — never a duplicate."
    )
    steps.forEachIndexed { i, s ->
        Ui.text(card, "${i + 1}.  $s", 14.5f, p.text)
    }
    guideImage(card, R.drawable.guide_project,
        "① Open your project row — it may say “Muse Bridge” " +
        "or still “Untitled project”; either way that row is " +
        "yours, tap it and the editor opens.")
    guideImage(card, R.drawable.guide_deploy,
        "② Tap the blue “Deploy” button (top right). " +
        "A menu opens — choose “New deployment” next. " +
        "If the menu does not appear, the app zooms out " +
        "and retries by itself (3 times), then asks for " +
        "your tap and continues from the menu.")
    guideImage(card, R.drawable.guide_deploy_menu,
        "③ In the menu, tap “New deployment”. " +
        "(Already deployed before? “Manage deployments” → " +
        "pencil → New version reuses the same link.)")
    guideImage(card, R.drawable.guide_deploy_type,
        "④ “Select type” — tap the gear icon, then tap " +
        "“Web app” in the small menu. Configuration opens next.")
    guideImage(card, R.drawable.guide_anyone,
        "⑤ Configuration: Execute as: Me. Who has access: " +
        "Anyone. Then tap the blue “Deploy” button.")
    guideImage(card, R.drawable.guide_authorize,
        "⑥ “Authorize access” is normal — it comes only " +
        "the first time. Tap it, pick your account, then " +
        "Allow. Nothing is wrong.")
    guideImage(card, R.drawable.guide_unverified,
        "⑥a “Google hasn't verified this app” is normal for " +
        "your own script. Tap the red-box link “Go to … " +
        "project (unsafe)” — not “Back to safety”.")
    guideImage(card, R.drawable.guide_select_access,
        "⑥b Tick “Select all” at the top, then tap " +
        "“Continue” at the bottom.")
    guideImage(card, R.drawable.guide_unable_open,
        "⑥c “Sorry, unable to open the file” / wrong link " +
        "after permission — nothing is wrong and nothing " +
        "is lost. Wait: the app takes you back to your " +
        "project and restarts Deploy by itself. Only if " +
        "permission is asked again, that one tap is yours.")
    guideImage(card, R.drawable.guide_url_copy,
        "⑦ The success dialog shows the Web app URL — the " +
        "app reads the link by itself (Copy is only a " +
        "backup) and moves to the next step. This dialog " +
        "comes on the second Deploy, after permission.")
    Ui.text(card, "Why “Anyone”? Callers reach the script with your " +
        "secret token; without the token it answers nothing. The " +
        "token is made in step 5 and lives only in the Sheet the " +
        "script creates for itself, " +
        "this app, and the pair you hand to Muse.", 13.5f)
    Ui.primaryButton(card, "Open Apps Script") {
        EmailPicker.open(this, "https://script.google.com/home")
    }
    Ui.ghostButton(card, "Check — I deployed ✓") {
        verifyManual(SetupState.STEP_DEPLOYED,
            "no deployment link (…/exec) has been seen yet. " +
                "Deploy, then copy the Web app URL.") {
            EmailPicker.open(this, "https://script.google.com/home")
        }
    }
}

internal fun SetupActivity.connectUrl(raw: String, status: TextView?,
                       auto: Boolean = false) {
    val p = Ui.palette(this)
    if (raw.isNotBlank()) lastEnteredUrl = raw.trim()
    val url = BridgeClient.cleanScriptUrl(raw)
    if (url == null) {
        status?.text = "✕ That is not a Web app URL. It must look like " +
            "https://script.google.com/macros/s/…/exec — copy it from " +
            "Deploy → Manage deployments."
        status?.setTextColor(p.error)
        return
    }
    if (netBusy) {
        status?.text = "◐ Already checking this link — " +
            "wait a few seconds."
        status?.setTextColor(p.accent)
        return
    }
    netBusy = true
    recoverRefused = false
    lastCheckText = "claim + ping running now"
    show()
    if (!auto && url == lastFailedUrl) {
        // Manual retry resets the auto-retry budget.
        lastFailedUrl = null; connectFailCount = 0
    }
    status?.text = "◐ Claiming the bridge and testing…"
    status?.setTextColor(p.accent)
    thread {
        val st = SetupState.load(this)
        // Reuse the saved token on retry — never mint a second one
        // for the same bridge (no-waste).
        val token = st.museToken ?: BridgeClient.newToken().also {
            st.museToken = it
            st.scriptUrl = url
            SetupState.save(this, st) // record immediately
        }
        if (st.scriptUrl != url) {
            st.scriptUrl = url
            SetupState.save(this, st)
        }
        val result = BridgeClient.claimAndCheck(this, url, token)
        netBusy = false
        runOnUiThread {
            when (result.state) {
                BridgeClient.PingState.LIVE -> {
                    lastCheckText = "bridge live ✓"
                    dupWarning = result.dupWarning
                    result.dupWarning?.let { w ->
                        StepNotify.show(this, "Duplicate Sheets found",
                            w, SetupActivity::class.java,
                            autoCancel = true)
                    }
                    lastConnectError = null
                    lastFailedUrl = null
                    recoverUrl = null
                    recoverRefused = false
                    pendingAutoReconnect = false
                    connectFailCount = 0
                    val s2 = SetupState.load(this)
                    s2.mark(SetupState.STEP_SCRIPT)
                    s2.mark(SetupState.STEP_SCRIPT_API)
                    s2.mark(SetupState.STEP_DEPLOYED)
                    s2.mark(SetupState.STEP_PING)
                    SetupState.save(this, s2)
                    BridgeClient.touchToken(this)
                    BridgeLog.add(this, "Bridge live via guided setup")
                    if (s2.fbUrl != null && !s2.done(SetupState.STEP_FIREBASE)) {
                        currentStep = 5
                        focusFbSaveBtn = true
                    }
                    show()
                }
                BridgeClient.PingState.ALREADY_CLAIMED -> {
                    recoverUrl = url
                    reportConnectError(url, result.detail)
                }
                BridgeClient.PingState.WAITING_APPROVAL -> {
                    reportConnectError(url,
                        "Waiting for approval. " + result.detail +
                            " Then tap Connect & test again.")
                }
                else -> reportConnectError(url, result.detail)
            }
        }
    }
}

/** One-button claim-recover: existing bridge, lost app
 *  record. Same Sheet/deployment, fresh token, old pair dies.
 *  The user never edits the Sheet by hand. */
internal fun SetupActivity.recoverExisting() {
    val url = recoverUrl ?: lastEnteredUrl
        ?.let { BridgeClient.cleanScriptUrl(it) } ?: return
    if (netBusy) return
    netBusy = true
    recoverRefused = false
    lastCheckText = "recovering your existing setup…"
    show()
    thread {
        val st = SetupState.load(this)
        val existingToken = Store.get(this, Store.K_MUSE_TOKEN) ?: st.museToken
        val token = existingToken ?: BridgeClient.newToken().also {
            st.museToken = it; st.scriptUrl = url
            SetupState.save(this, st)
        }
        val result = try {
            val direct = if (existingToken != null) {
                BridgeClient.checkBridge(url, existingToken)
            } else null
            if (existingToken != null && direct?.state == BridgeClient.PingState.LIVE) {
                st.museToken = existingToken; st.scriptUrl = url
                SetupState.save(this, st)
                Store.put(this, Store.K_MUSE_TOKEN, existingToken)
                Store.put(this, Store.K_SCRIPT_URL, url)
                try {
                    BridgeClient.recoverySecret(this)?.let { sec ->
                        BridgeClient.call(
                            this, url, existingToken, "set_recovery",
                            org.json.JSONObject().put(
                                "recovery_hash",
                                BridgeClient.sha256Hex(sec)
                            )
                        )
                    }
                } catch (_: Exception) {}
                direct
            } else {
                val res = BridgeClient.claimRecover(url, token,
                    BridgeClient.recoverySecret(this))
                if (res.optBoolean("ok"))
                    BridgeClient.checkBridge(url, token)
                else {
                    val err = res.optString("error", "unknown")
                    val msg = if (err == "bad_recovery_secret") {
                        recoverRefused = true
                        "This Google account already has an old \"Muse Bridge\" " +
                            "Sheet with a previous token, so this new script cannot " +
                            "recover it automatically.\n\n" +
                            "Tap \"Auto-fix: open old Sheet in Drive\" below, open " +
                            "the old \"Muse Bridge\" Sheet and delete Row 2 in its " +
                            "\"Tokens\" tab (keeps your logs), then come back — the app " +
                            "will reconnect automatically."
                    } else {
                        recoverRefused = false
                        "Recover refused: $err. If the script code " +
                            "is old, paste the new bridge code (step 3) and " +
                            "deploy a New version on the same deployment, then " +
                            "tap Recover again."
                    }
                    BridgeClient.PingResult(BridgeClient.PingState.WRONG_URL, msg)
                }
            }
        } catch (e: Exception) {
            BridgeClient.PingResult(
                BridgeClient.PingState.UNREACHABLE,
                e.message ?: "Network error.")
        }
        netBusy = false
        runOnUiThread {
            if (result.state == BridgeClient.PingState.LIVE) {
                recoverUrl = null
                recoverRefused = false
                pendingAutoReconnect = false
                lastConnectError = null
                lastFailedUrl = null
                lastCheckText = "recovered — bridge live ✓"
                val s2 = SetupState.load(this)
                s2.scriptUrl = url
                s2.mark(SetupState.STEP_SCRIPT)
                s2.mark(SetupState.STEP_SCRIPT_API)
                s2.mark(SetupState.STEP_DEPLOYED)
                s2.mark(SetupState.STEP_PING)
                SetupState.save(this, s2)
                BridgeClient.touchToken(this)
                BridgeLog.add(this,
                    "Existing setup recovered (claim-recover)")
                StepNotify.show(this, "OK ✓ Setup recovered",
                    "Your existing bridge is live again with a " +
                        "fresh token. Finish Firebase (step 6), then hand Muse the new pair.",
                    SetupActivity::class.java, autoCancel = true)
                if (s2.fbUrl != null && !s2.done(SetupState.STEP_FIREBASE)) {
                    currentStep = 5
                    focusFbSaveBtn = true
                }
                show()
            } else reportConnectError(url, result.detail)
        }
    }
}

/** Step 5 error, told plainly: shown on the step card and as a
 *  notification (once per error), with what to do next. The
 *  same link is not retried automatically until it changes or
 *  the user taps Connect & test — no silent loop, no quota burn. */
internal fun SetupActivity.reportConnectError(url: String, detail: String) {
    lastCheckText = "failed — the error is on this card; " +
        "fix it and tap Connect & test again (your link " +
        "stays in the box)"
    lastConnectError = detail
    lastFailedUrl = url
    connectFailCount++
    connectRetryAt =
        System.currentTimeMillis() + 30_000
    val key = url + "|" + detail
    if (lastErrorNotified != key) {
        lastErrorNotified = key
        StepNotify.show(this, "✕ Bridge link problem",
            detail, SetupActivity::class.java, autoCancel = true)
    }
    show()
}

/** Link-format-bound button (owner's design): while the pasted
 *  text is not exactly the right link shape the button stays
 *  dim and disabled; the moment a correct link is pasted or
 *  typed it becomes the real, clear, active button — live, on
 *  every keystroke/paste. A wrong link keeps it dim. */
internal fun SetupActivity.bindLinkButton(input: EditText, button: Button,
                           valid: (String) -> Boolean) {
    fun refresh() {
        val ok = valid(input.text.toString())
        button.isEnabled = ok
        button.alpha = if (ok) 1f else 0.35f
    }
    input.addTextChangedListener(object : TextWatcher {
        override fun afterTextChanged(s: Editable?) = refresh()
        override fun beforeTextChanged(s: CharSequence?,
            a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?,
            a: Int, b: Int, c: Int) {}
    })
    refresh()
}

/** Step 5 done: the bridge answers, but Firebase (step 6)
 *  is not ready yet, so NO pair is shown here — handing it
 *  to Muse now would be useless (owner's observation).
 *  The pair appears once, at the end of step 6. */
internal fun SetupActivity.bridgeLiveCard(card: LinearLayout) {
    val p = Ui.palette(this)
    Ui.text(card, "Bridge live ✓", 17f, p.success, bold = true)
        .apply { gravity = Gravity.CENTER }
    if (SetupState.firebaseReady(this)) {
        Ui.text(card, "Firebase is ready too — your pair for " +
            "Muse is on the next step, at the very end.",
            14.5f).apply { gravity = Gravity.CENTER }
    } else {
        Ui.text(card, "One step left: Firebase (step 6). " +
            "Your pair for Muse appears only after Firebase " +
            "is ready — before that it is incomplete, so " +
            "there is nothing to hand over yet. Tap Next →",
            14.5f).apply { gravity = Gravity.CENTER }
    }
}

/** The pair, shown ONLY when setup is fully complete
 *  (bridge live + Firebase ready): end of step 6. */
internal fun SetupActivity.pairCard(card: LinearLayout) {
    val p = Ui.palette(this)
    Ui.text(card, "Setup complete ✓", 17f, p.success, bold = true)
        .apply { gravity = Gravity.CENTER }
    Ui.text(card, "Bridge live and Firebase ready. Hand your " +
        "pair message to Muse from Connect Muse.", 14f)
        .apply { gravity = Gravity.CENTER }
    Ui.primaryButton(card, "Continue to Connect Muse →") {
        Store.remove(this, Store.K_SETUP_ACTIVE_AT)
        UiTreeService.instance?.let { AutoOverlay.setRunning(it, false) }
        startActivity(Intent(this, TokensActivity::class.java))
        finish()
    }
}

/** Step 6: Firebase, taught as sub-steps 6.1-6.6 inside the
 *  main wizard (owner's design). One job per screen, small
 *  progress numbers on top, 3s auto-check + OK notification +
 *  auto-advance per sub-step. One-Name Reuse: the project is
 *  always "muse-bridge"; an existing one is opened, never a
 *  second one created. Saved per email. */
internal fun SetupActivity.firebaseCard() {
    val p = Ui.palette(this)
    val st = SetupState.load(this)
    val card = Ui.card(body)
    val subKeys = listOf(SetupState.STEP_FB_CONSOLE,
        SetupState.STEP_FB_PROJECT, SetupState.STEP_FB_DATABASE,
        SetupState.STEP_FB_URL, SetupState.STEP_FB_RULES,
        SetupState.STEP_FIREBASE)
    val subDone = subKeys.map { st.done(it) }
    val allDone = subDone[5]
    val headRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val headLeft = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    stepHead(headLeft, allDone, "6 · Firebase")
    headRow.addView(headLeft)
    val fbResetBtn = TextView(this).apply {
        text = "Check again"
        textSize = 12.5f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(p.accent)
        setPadding(Ui.dp(this@firebaseCard, 12), Ui.dp(this@firebaseCard, 6),
            Ui.dp(this@firebaseCard, 12), Ui.dp(this@firebaseCard, 6))
        background = Ui.rounded(this@firebaseCard, p.surface, 14, p.surfaceStroke)
        setOnClickListener {
            val s2 = SetupState.load(this@firebaseCard)
            SetupState.resetFirebase(this@firebaseCard, s2)
            lastFbError = null
            lastFbTestUrl = null
            fbFailCount = 0
            fbConsoleAutoOpened = false
            currentStep = 5
            show()
        }
    }
    headRow.addView(fbResetBtn)
    card.addView(headRow)
    dupWarning?.let { Ui.text(card, "⚠ $it", 14.5f, p.error) }

    // Sub-step progress: 6.1 6.2 ... 6.6, current highlighted,
    // finished ticked — same language as the main wizard.
    val firstOpen = subDone.indexOfFirst { !it }
    val current = if (firstOpen < 0) 5 else firstOpen
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(0, Ui.dp(this@firebaseCard, 6), 0,
            Ui.dp(this@firebaseCard, 10))
    }
    for (i in 0..5) {
        val tv = TextView(this).apply {
            text = if (subDone[i] && (allDone || i != current)) "✓" else "6.${i + 1}"
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                0,
                Ui.dp(this@firebaseCard, 34),
                1f).apply {
                setMargins(Ui.dp(this@firebaseCard, 2), 0,
                    Ui.dp(this@firebaseCard, 2), 0)
            }
            background = Ui.rounded(this@firebaseCard,
                when {
                    i == current && !allDone -> p.accent
                    subDone[i] -> p.success
                    else -> p.surface
                }, 18,
                if (i == current || subDone[i]) null
                else p.surfaceStroke)
            setTextColor(if (i == current || subDone[i])
                p.onAccent else p.textDim)
        }
        subStepBadges[i] = tv
        row.addView(tv)
    }
    card.addView(row)

    // No blind ticks here either (owner-found bug
    // 2026-12-13): every sub-step button verifies its own
    fun markAndShow(key: String, missing: String,
                    openPage: () -> Unit) =
        verifyManual(key, missing, openPage)
    fun subHead(title: String) {
        Ui.text(card, "6.${current + 1} · $title", 16f, p.text,
            bold = true)
    }
    // Every button opens the exact screen its job is done
    // on (owner's observation, 2026-12-12) — never the
    // console home with "now find it yourself".
    fun openConsole(url: String = BridgeClient.FB_CONSOLE_HOME) {
        EmailPicker.open(this, url)
    }
    val fbPid = st.fbProject ?: BridgeClient.fbProjectId(st.fbUrl)

    if (allDone) {
        Ui.text(card, "Firebase ready ✓", 16f, p.success, bold = true)
        Ui.text(card, "Ready: ${st.fbUrl}")
        Ui.text(card, "Data travels through your own Firebase. " +
            "Setup will not create another project.")
        pairCard(card)
        return
    }
    lastFbError?.let {
        if (current >= 4) Ui.text(card, "✕ $it", 14.5f, p.error,
            bold = true)
    }

    when (current) {
        0 -> {
            subHead("Open the Firebase console")
            Ui.text(card, "One small job: tap the button — it " +
                "opens the console under your picked Gmail. " +
                "Accept the Firebase terms if Google asks " +
                "(one time only), then come back here.")
            guideImage(card, R.drawable.guide_fb_console,
                "The Firebase console home. If it is already " +
                "open, the app notices by itself and moves on.")
            Ui.primaryButton(card, "Open Firebase console") {
                openConsole()
            }
            if (SetupAutoToggle.sync(this) && !fbConsoleAutoOpened) {
                fbConsoleAutoOpened = true
                body.post { openConsole() }
            }
            waitingRow(card, "watching for the Firebase console")
            Ui.ghostButton(card, "Check — console is open ✓") {
                markAndShow(SetupState.STEP_FB_CONSOLE,
                    "the Firebase console has not been seen " +
                        "open yet.") { openConsole() }
            }
        }
        1 -> {
            subHead("Open or create the project")
            Ui.text(card, "⚠ Look first: if a " +
                "${Config.FIREBASE_PROJECT_NAME} project card is " +
                "already there, tap it — never create a second. " +
                "Only if there is no project at all, create one.",
                15f, p.error, bold = true)
            Ui.text(card, "Creating: tap “Get started by setting " +
                "up a Firebase project”, name it exactly " +
                "${Config.FIREBASE_PROJECT_NAME} → Continue → " +
                "turn OFF Google Analytics (not needed) → " +
                "Create project → wait for “Your project is " +
                "ready” → Continue.")
            guideImage(card, R.drawable.guide_fb_project,
                "The button below opens your project list. If " +
                "the muse-bridge card is there, tap it — the " +
                "app notices and moves on by itself.")
            if (fbPid != null) {
                Ui.primaryButton(card,
                    "Open your ${Config.FIREBASE_PROJECT_NAME} project") {
                    openConsole(BridgeClient.fbProjectLink(fbPid))
                }
            } else {
                Ui.primaryButton(card,
                    "Open project list (auto-create if missing)") {
                    openConsole()
                }
            }
            waitingRow(card, "watching for your project")
            Ui.ghostButton(card, "Check — project is open ✓") {
                markAndShow(SetupState.STEP_FB_PROJECT,
                    "your ${Config.FIREBASE_PROJECT_NAME} " +
                        "project has not been seen open yet.") {
                    openConsole(if (fbPid != null)
                        BridgeClient.fbProjectLink(fbPid)
                    else BridgeClient.FB_CONSOLE_HOME)
                }
            }
        }
        2 -> {
            subHead("Create the Realtime Database")
            Ui.text(card, "Tap the button — it opens the " +
                "Realtime Database page of your " +
                "${Config.FIREBASE_PROJECT_NAME} project " +
                "directly, no menu hunting. There: Create " +
                "database → choose the location Google " +
                "suggests → Next → Start in locked mode → Enable.")
            Ui.text(card, "Already see a database page with a URL " +
                "at the top? Then this job is already done — " +
                "tap the button below.")
            guideImage(card, R.drawable.guide_fb_database,
                "This button, on the page the link opens. " +
                "Locked mode, then Enable.")
            Ui.primaryButton(card, "Open Realtime Database page") {
                openConsole(BridgeClient.fbDatabaseLink(fbPid))
            }
            waitingRow(card, "watching for the database page")
            Ui.ghostButton(card, "Check — database is created ✓") {
                markAndShow(SetupState.STEP_FB_DATABASE,
                    "the Realtime Database page has not been " +
                        "seen yet.") {
                    openConsole(BridgeClient.fbDatabaseLink(fbPid))
                }
            }
        }
        3 -> {
            subHead("Copy the database link")
            Ui.text(card, "The database page shows its URL at " +
                "the top (https://…-default-rtdb.firebaseio.com). " +
                "Just copy it — the app recognises this project's " +
                "link by its shape, saves it by itself, starts " +
                "testing, and moves to the next sub-step. You " +
                "do not need to paste anything. A wrong link is " +
                "never taken.")
            guideImage(card, R.drawable.guide_fb_url,
                "Copy this link at the top of the database page. " +
                "The app catches it by itself.")
            Ui.primaryButton(card,
                "Open database page — link is at the top") {
                openConsole(if (st.fbUrl != null)
                    BridgeClient.fbDataLink(st.fbUrl)
                else BridgeClient.fbDatabaseLink(fbPid))
            }
            if (BridgeClient.cleanFbUrl(clipboardText()) != null) {
                Ui.text(card, "✓ Database link copied — captured " +
                    "automatically.", 14.5f, p.success, bold = true)
            }
            val input = EditText(this).apply {
                hint = "https://…-default-rtdb.firebaseio.com"
                textSize = 13f
                (BridgeClient.cleanFbUrl(clipboardText())
                    ?: st.fbUrl)?.let { setText(it) }
            }
            card.addView(input)
            val status = Ui.text(card, "", 14.5f)
            Ui.ghostButton(card, "Paste from clipboard") {
                val cm = getSystemService(
                    Context.CLIPBOARD_SERVICE) as ClipboardManager
                input.setText(cm.primaryClip?.getItemAt(0)?.text
                    ?.toString()?.trim() ?: "")
            }
            val saveBtn = Ui.primaryButton(card, "Save this link") {
                val fb = BridgeClient.cleanFbUrl(
                    input.text.toString())
                if (fb == null) {
                    status.text =
                        "✕ That is not a Realtime Database URL."
                    status.setTextColor(p.error)
                    return@primaryButton
                }
                // Only THIS project's link counts — a link
                // from another project proves nothing here.
                val pid = BridgeClient.fbProjectId(fb)
                // Relaxed (fix 2026-12-13): reject only
                // a link from a different KNOWN project.
                if (st.fbProject != null &&
                    pid != null &&
                    !pid.startsWith(st.fbProject!!) &&
                    pid?.startsWith(
                        Config.FIREBASE_PROJECT_NAME) != true &&
                    fb != st.fbUrl) {
                    status.text = "✕ That link is not from " +
                        "your ${st.fbProject} " +
                        "project — copy the link at the top " +
                        "of its database page."
                    status.setTextColor(p.error)
                    return@primaryButton
                }
                val s2 = SetupState.load(this)
                s2.fbUrl = fb
                s2.fbProject = pid
                // The saved link itself is the evidence for
                // 6.1-6.4 (console, project, database, link).
                for (k in subKeys) {
                    s2.mark(k)
                    if (k == SetupState.STEP_FB_URL) break
                }
                SetupState.save(this, s2)
                show()
            }
            bindLinkButton(input, saveBtn) {
                BridgeClient.cleanFbUrl(it) != null
            }
            if (focusFbSaveBtn) {
                focusFbSaveBtn = false
                saveBtn.text = "Tap to save this link →"
                saveBtn.background = Ui.rounded(this, p.accent, 14, p.text)
                saveBtn.isFocusableInTouchMode = true
                saveBtn.post {
                    (body.parent as? android.widget.ScrollView)?.let { sv ->
                        val r = android.graphics.Rect()
                        saveBtn.getDrawingRect(r)
                        sv.offsetDescendantRectToMyCoords(saveBtn, r)
                        sv.smoothScrollTo(0, (r.top - Ui.dp(this, 80)).coerceAtLeast(0))
                    }
                    saveBtn.requestFocus()
                }
            }
            waitingRow(card, "watching for your database link")
        }
        4 -> {
            subHead("Paste the database rules")
            Ui.text(card, "Your database link is saved ✓. One " +
                "tap below does both jobs: it copies the rules " +
                "and opens your database's Rules edit page " +
                "directly — nothing to hunt for. On that page: " +
                "tap inside the rules box, select all, delete, " +
                "paste, then tap Publish. Publish these " +
                "rules only once: they contain no token, so " +
                "Recover or New token later never needs " +
                "another rules edit. Without this the " +
                "database refuses everyone, including you. " +
                "The app tests again by itself after this.")
            guideImage(card, R.drawable.guide_fb_rules,
                "The link opens this exact page. Paste in the " +
                "box, then tap Publish — the red-circled button.")
            Ui.primaryButton(card,
                "Copy rules + open Rules edit page") {
                copy("Firebase rules", BridgeClient.fbRules())
                openConsole(BridgeClient.fbRulesLink(st.fbUrl))
            }
            Ui.ghostButton(card, "Open Rules edit page only") {
                openConsole(BridgeClient.fbRulesLink(st.fbUrl))
            }
            waitingRow(card, "watching for the rules to publish")
            Ui.ghostButton(card, "Check — rules are published ✓") {
                val ev = evidence(SetupState.load(this))
                val fb = st.fbUrl
                when {
                    ev.fbRulesSeen ||
                        st.done(SetupState.STEP_FIREBASE) ->
                        verifyManual(SetupState.STEP_FB_RULES,
                            "the rules have not been seen " +
                                "published yet.") {
                            openConsole(
                                BridgeClient.fbRulesLink(st.fbUrl))
                        }
                    fb != null -> {
                        // The test itself is the proof: it
                        // only passes with published rules.
                        lastFbTestUrl = null
                        Toast.makeText(this,
                            "Checking by testing Firebase — " +
                                "this step ticks only if the " +
                                "test passes.",
                            Toast.LENGTH_LONG).show()
                        testFirebase(fb, null) {
                            openConsole(
                                BridgeClient.fbRulesLink(st.fbUrl))
                        }
                    }
                    else -> Toast.makeText(this,
                        "Not verified yet — no database link " +
                            "is saved, so the rules cannot " +
                            "be tested. Finish step 6.4 first.",
                        Toast.LENGTH_LONG).show()
                }
            }
        }
        else -> {
            subHead("Test Firebase")
            Ui.text(card, "Last job: the app tests Firebase by " +
                "itself. When it answers you get the " +
                "“OK ✓ Step 6.6 done” notification. If it " +
                "refuses, the exact error and the fix are " +
                "shown here.")
            guideImage(card, R.drawable.guide_fb_test,
                "Nothing to tap here — wait for the OK notification.")
            val status = Ui.text(card, "", 14.5f)
            val fb = st.fbUrl
                ?: BridgeClient.cleanFbUrl(clipboardText())
            if (fb != null) {
                Ui.text(card, "Testing: $fb", 13.5f)
                Ui.primaryButton(card, "Test Firebase now") {
                    lastFbTestUrl = null
                    testFirebase(fb, status)
                }
            } else {
                Ui.text(card, "✕ No database link saved yet — " +
                    "go back to step 6.4 and copy it.",
                    14.5f, p.error, bold = true)
            }
            waitingRow(card, "testing Firebase")
        }
    }
}

/** Firebase self-test; also driven by the 3s auto-check the
 *  moment a database URL is captured from the clipboard. */
internal fun SetupActivity.testFirebase(fb: String, status: TextView?,
                         onFail: (() -> Unit)? = null) {
    val p = Ui.palette(this)
    if (netBusy) return
    netBusy = true
    lastCheckText = "Firebase test running now"
    status?.text = "◐ Testing Firebase…"
    status?.setTextColor(p.accent)
    thread {
            val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
            val space = BridgeClient.sha256Hex(token)
            var httpCode = 0
            val ok = try {
                val u = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                val c = u.openConnection() as java.net.HttpURLConnection
                c.requestMethod = "PUT"; c.doOutput = true
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.outputStream.use { it.write("\"ok\"".toByteArray()) }
                httpCode = c.responseCode
                val good = httpCode in 200..299
                if (good) {
                    val d = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                        .openConnection() as java.net.HttpURLConnection
                    d.requestMethod = "DELETE"; d.responseCode
                }
                good
            } catch (e: Exception) { false }
            netBusy = false
            runOnUiThread {
                if (ok) {
                    BridgeClient.touchToken(this)
                    lastCheckText = "Firebase live ✓"
                    lastFbError = null
                    fbFailCount = 0
                    lastFbTestUrl = null
                    val s2 = SetupState.load(this)
                    s2.fbUrl = fb
                    s2.fbProject = BridgeClient.fbProjectId(fb)
                    // A passing test proves every sub-step.
                    s2.mark(SetupState.STEP_FB_CONSOLE)
                    s2.mark(SetupState.STEP_FB_PROJECT)
                    s2.mark(SetupState.STEP_FB_DATABASE)
                    s2.mark(SetupState.STEP_FB_URL)
                    s2.mark(SetupState.STEP_FB_RULES)
                    s2.mark(SetupState.STEP_FIREBASE)
                    SetupState.save(this, s2)
                    // Tell the bridge so Muse learns the database.
                    thread {
                        try {
                            BridgeClient.call(
                                this,
                                Store.get(this, Store.K_SCRIPT_URL) ?: "",
                                token, "set_info",
                                org.json.JSONObject()
                                    .put("key", "fb_url").put("value", fb))
                        } catch (e: Exception) { /* retry on resume */ }
                    }
                    show()
                } else {
                    // Definitive refusal (401/403) un-ticks 6.5/6.6;
                    // 404 (deleted project/RTDB) resets 6.1-6.6.
                    // A network failure does not — offline is not broken.
                    if (httpCode == 404) {
                        val s2 = SetupState.load(this)
                        SetupState.resetFirebase(this, s2)
                        HealthCheck.recordProbe(this,
                            HealthCheck.FIREBASE, false,
                            "database not found (HTTP 404)")
                    } else if (httpCode == 401 || httpCode == 403) {
                        val s2 = SetupState.load(this)
                        s2.unmark(SetupState.STEP_FB_RULES,
                            SetupState.STEP_FIREBASE)
                        SetupState.save(this, s2)
                        HealthCheck.recordProbe(this,
                            HealthCheck.FIREBASE, false,
                            "database refused the test " +
                                "(HTTP $httpCode)")
                    } else if (!HealthCheck.internetOn(this)) {
                        HealthCheck.recordProbe(this,
                            HealthCheck.FIREBASE, null,
                            "no internet")
                    }
                    lastCheckText = "Firebase refused — the " +
                        "error and the fix are on this card"
                    lastFbTestUrl = fb
                    fbFailCount++
                    fbRetryAt =
                        System.currentTimeMillis() + 30_000
                    val err = "Firebase refused the test. This " +
                        "usually means the database rules are " +
                        "not published yet — finish step 6.5 " +
                        "(copy rules, paste in the Rules tab, " +
                        "Publish), then the app tests again."
                    if (lastFbError != err) {
                        lastFbError = err
                        StepNotify.show(this,
                            "✕ Firebase test failed", err,
                            SetupActivity::class.java,
                            autoCancel = true)
                    }
                    status?.text = "✕ $err"
                    status?.setTextColor(p.error)
                    show()
                    onFail?.invoke()
                }
            }
    }
}
