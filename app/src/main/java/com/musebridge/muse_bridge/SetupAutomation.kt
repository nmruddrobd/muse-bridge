package com.musebridge.muse_bridge

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo

/** Steps 2, 3, 4, and 6 decision logic split from UiTreeService.kt
 *  so both files stay well under the 2,000-line limit. */
internal fun UiTreeService.runSetupSteps(
    nodes: List<UiTreeService.ANode>,
    screen: String,
    email: String,
    st: SetupState.State,
    live: Boolean,
    copyCheckArmed: Boolean
) {
    fun norm(s: String) =
        s.trim().replace(Regex("\\s+"), " ")
    fun exact(text: String) = nodes.firstOrNull {
        val t = norm(it.text); val w = norm(text)
        t.equals(w, true) ||
            (t.startsWith(w, true) &&
                t.length > w.length &&
                !t[w.length].isLetterOrDigit()) }
    fun contains(text: String) = nodes.firstOrNull {
        it.text.contains(text, ignoreCase = true) }
    val onTemplate = screen.contains(Config.TEMPLATE_SCRIPT_ID)
    val dm = resources.displayMetrics
    // Require real positive in-viewport bounds so off-screen
    // 0x0 nodes never stop zooming out early.
    fun onScreen(n: UiTreeService.ANode): Boolean {
        val r = android.graphics.Rect()
        n.info.getBoundsInScreen(r)
        return r.width() > 0 && r.height() > 0 &&
            r.left >= -8 && r.right <= dm.widthPixels + 8 &&
            r.top >= 0 && r.bottom <= dm.heightPixels
    }
    val titleVisible = nodes.any {
        val t = it.text
        ((t.contains("Copy of ${Config.SCRIPT_PROJECT_NAME}", true) ||
            norm(t).equals(Config.SCRIPT_PROJECT_NAME, true) ||
            (norm(t).equals("Rename", true) &&
                it.cy in 1..(240 * dm.density).toInt())) &&
            t.length < 60 &&
            !t.contains("script.google.com", true) &&
            onScreen(it))
    }
    val deployBtn = exact("Deploy")
    val deployVisible = deployBtn != null && onScreen(deployBtn)
    val inAppsScriptEditor = !onTemplate &&
        !screen.contains("My Projects", true) &&
        !screen.contains("New project", true) &&
        (screen.contains("Code.gs") ||
            screen.contains("Files") ||
            screen.contains("Overview") ||
            screen.contains("Unsaved changes", true) ||
            screen.contains("doPost") ||
            screen.contains("BRIDGE_VERSION") ||
            deployBtn != null)

    // Step 2: API toggle Off -> turn it On. Already On is
    // detectApiOn's job; never touch an On toggle.
    val apiPending = !st.done(SetupState.STEP_SCRIPT_API) ||
        Store.get(this, Store.K_API_OFF) == "1" ||
        Store.get(this, Store.K_API_AWAIT) != null
    if (apiPending &&
        screen.contains("Google Apps Script API")) {
        // Own row only: combined text wins, else the
        // lone On/Off nearest the API label. Another
        // row's Off never vetoes (fix 2026-12-13).
        val combinedOff = nodes.any {
            Regex("""(?i)Google Apps Script API\W+Off\b""")
                .containsMatchIn(it.text) }
        val combinedOn = nodes.any {
            Regex("""(?i)Google Apps Script API\W+On\b""")
                .containsMatchIn(it.text) }
        val labelNode = contains("Google Apps Script API")
        val loneOn = nodes.filter {
            it.text.equals("On", true) }
            .minByOrNull {
                kotlin.math.abs(it.cy - (labelNode?.cy ?: it.cy)) }
        val loneOff = nodes.filter {
            it.text.equals("Off", true) }
            .minByOrNull {
                kotlin.math.abs(it.cy - (labelNode?.cy ?: it.cy)) }
        val offNear = loneOff != null &&
            (loneOn == null ||
                kotlin.math.abs(loneOff.cy - (labelNode?.cy ?: 0)) <
                    kotlin.math.abs(loneOn.cy - (labelNode?.cy ?: 0)))
        val off = combinedOff || (!combinedOn && offNear)
        val on = combinedOn || (!combinedOff && loneOn != null &&
            !offNear)
        if (off && !on) {
            // Detail page switch first, else the list row
            // (opens the detail page; next cycle flips it).
            val label = contains("Google Apps Script API")
            // The switch itself first (isSwitch: Chrome
            // web switches are not isCheckable — tapping
            // the "Off" label instead changed nothing,
            // live 2026-12-13), nearest the API label.
            val toggle = nodes.filter {
                it.isSwitch() && !it.info.isChecked }
                .minByOrNull {
                    kotlin.math.abs(it.cy - (label?.cy ?: it.cy)) }
            val row = nodes.firstOrNull {
                Regex("""(?i)Google Apps Script API\W+Off\b""")
                    .containsMatchIn(it.text) }
            val target = toggle ?: row ?: exact("Off")
            if (target != null) {
                autoClick("api-toggle-on", target); return
            }
        }
        if (on) return // detectApiOn ticks + brings back
        // Ambiguous/loading: do not block step 3 below.
    }

    // After tapping signed-in OK, wait 2s so the page settles.
    if (System.currentTimeMillis() - signedInOkAt < 2_000L) return

    // Signed-in popup can appear in Step 2-6:
    // dismiss only when it names the picked Gmail.
    if ((!live || apiPending || copyCheckArmed) &&
        screen.contains("currently signed in as", true) &&
        screen.contains(email, true)) {
        if (zoomGate("signed-in")) return
        exact("OK")?.let {
            zoomGate.reset("after-signed-in")
            if (autoClick("signed-in-ok", it, gestureFirst = true))
                signedInOkAt = System.currentTimeMillis()
            return
        }
    }

    // Strict phase lock: only ONE phase runs per cycle so a change in
    // one step cannot accidentally trigger another step's actions.
    val step3Active = !live &&
        (st.done(SetupState.STEP_SCRIPT_API) || copyCheckArmed) &&
        !st.done(SetupState.STEP_SCRIPT) &&
        st.scriptUrl == null
    val step4Active = !live &&
        st.done(SetupState.STEP_SCRIPT) &&
        !st.done(SetupState.STEP_DEPLOYED) &&
        st.scriptUrl == null

    // Step 3 — owner sequence (plan 2026-12-13): home
    // check first; neither project there -> Make-a-copy
    if (step3Active) {
        if (renameConfirmedAt > 0L &&
            System.currentTimeMillis() - renameConfirmedAt < 1_000L) return
        // Zoom-out rule (owner 2026-12-13):
        // - after signed-in OK / template overview: max 3
        // - copy editor (no dialog): zoom out until BOTH
        //   ("Copy of Muse Bridge" / "Muse Bridge") AND
        //   "Deploy" are visible on screen (cap 6 per bout).
        val renameDlgVisible = screen.contains("Rename", true) &&
            nodes.any {
                val t = norm(it.text)
                t.equals("Cancel", true)
            }
        val zoomKey = when {
            zoomGate.key == "after-signed-in" ->
                "after-signed-in"
            onTemplate -> "template-overview"
            else -> null
        }
        if (zoomKey != null && zoomGate(zoomKey)) return
        if (!renameDlgVisible && inAppsScriptEditor &&
            screen.contains("Copy of " +
                Config.SCRIPT_PROJECT_NAME)) {
            if (!(titleVisible && deployVisible)) {
                if (zoomGateMax("editor-missing-btns", 10)) return
            } else if (zoomGate.key == "editor-missing-btns") {
                zoomGate.reset("editor-ready")
            }
        }
        // Copy URL opened but copy not made (live
        // 2026-12-13): Google's Make-a-copy dialog/page
        // still needs its own button tapped.
        if (Step3Logic.isMakeCopyPage(screen)) {
            val now = System.currentTimeMillis()
            // Tap copy only ONCE per 60s: Google takes
            // several seconds to create the copy and
            // navigate. Repeating creates duplicates.
            if (makeCopyTappedAt > 0L &&
                now - makeCopyTappedAt < 60_000L) {
                return
            }
            val star = nodes.firstOrNull {
                it.text.contains("star", true) ||
                    it.text.contains("favorite", true) }
            val leftOfStar = if (star != null &&
                screen.contains("Project Details", true) &&
                screen.contains("Viewer", true)) {
                nodes.filter {
                    it.cx in 1 until star.cx &&
                        kotlin.math.abs(it.cy - star.cy) < 60 &&
                        !it.text.contains("Muse Bridge", true) &&
                        !it.text.contains("Project Details", true)
                }.maxByOrNull { it.cx }
            } else null
            (exact("Make a copy")
                ?: contains("Make a copy")
                ?: contains("Copy project")
                ?: leftOfStar)?.let {
                if (autoClick("make-a-copy-dialog", it,
                        gestureFirst = true)) {
                    makeCopyTappedAt = now
                }
                return
            }
        } else {
            makeCopyTappedAt = 0L
        }
        // Rename: field recognised by its dialog, set-text
        // verified next cycle before confirm. Never on
        // the template; "Copy of ..." never ticks.
        val hasCancelBtn = nodes.any {
            val t = norm(it.text)
            val cls = it.info.className?.toString() ?: ""
            (it.info.isClickable || cls.contains("Button", true)) &&
                t.equals("Cancel", true)
        }
        val confirm = nodes.firstOrNull {
            val t = norm(it.text)
            val cls = it.info.className?.toString() ?: ""
            (it.info.isClickable || cls.contains("Button", true)) &&
                (t.equals("Rename", true) || t.equals("OK", true))
        }
        val hasCancelAndRename = hasCancelBtn && confirm != null &&
            norm(confirm.text).equals("Rename", true)
        val renameDialogOpen = confirm != null &&
            (hasCancelAndRename ||
                nodes.any {
                    it.info.isEditable &&
                        it.text.startsWith("Copy of", true)
                })
        val nameField = nodes.firstOrNull {
            Step3Logic.isRenameField(it.text,
                it.info.isEditable && !it.info.isPassword,
                renameDialogOpen,
                hasCancelAndRename) }
        if (!onTemplate && nameField != null) {
            if (waitOrZoomOut("dialog-rename",
                    confirm != null && onScreen(confirm))) return
            if (nameField.text.equals(
                    Config.SCRIPT_PROJECT_NAME, true)) {
                renameSetAt = 0L; renameFailures = 0
                if (confirm != null) {
                    if (autoClick("rename-confirm", confirm,
                            gestureFirst = true, durationMs = 250L)) {
                        renameConfirmedAt = System.currentTimeMillis()
                    }
                    return
                }
            } else {
                val now = System.currentTimeMillis()
                if (renameSetAt > 0 &&
                    now - renameSetAt >= 1_000) {
                    // Set-text claimed success but the
                    // field still reads "Copy of ...":
                    // failure — touch the field, retry.
                    renameSetAt = 0L; renameFailures++
                    BridgeLog.add(this, "Setup auto-action " +
                        "ineffective: rename set-text " +
                        "($renameFailures/3)")
                    if (renameFailures >= 3) {
                        renameFailures = 0
                        autoNotify("rename-stuck",
                            "Rename needs your hand",
                            "The rename box still says " +
                                "\"Copy of Muse Bridge\". " +
                                "Rename it to exactly " +
                                "\"Muse Bridge\" — step 3 " +
                                "ticks only after that.")
                    } else {
                        autoClick("rename-field", nameField,
                            gestureFirst = true)
                    }
                    return
                }
                if (renameSetAt == 0L) {
                    suppressTouchUntil = now + 2500
                    // Select all & clear old text without unneeded
                    // ACTION_FOCUS first (avoids Chrome focus-zoom).
                    if (nameField.text.isNotEmpty()) {
                        val sel = Bundle().apply {
                            putInt(
                                AccessibilityNodeInfo
                                    .ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(
                                AccessibilityNodeInfo
                                    .ACTION_ARGUMENT_SELECTION_END_INT,
                                nameField.text.length)
                        }
                        nameField.info.performAction(
                            AccessibilityNodeInfo
                                .ACTION_SET_SELECTION, sel)
                        val clearArgs = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo
                                    .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                        }
                        nameField.info.performAction(
                            AccessibilityNodeInfo
                                .ACTION_SET_TEXT, clearArgs)
                    }
                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo
                                .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            Config.SCRIPT_PROJECT_NAME)
                    }
                    val setOk = nameField.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT, args) ||
                        (nameField.info.performAction(
                            AccessibilityNodeInfo.ACTION_FOCUS) &&
                            nameField.info.performAction(
                                AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                    if (setOk) {
                        renameSetAt = now
                        BridgeLog.add(this,
                            "Setup auto-action: rename " +
                                "cleared + set-text, verifying")
                        return
                    }
                    renameFailures++
                    autoClick("rename-field", nameField,
                        gestureFirst = true); return
                }
                return // verifying: wait for next cycle
            }
        }
        // No dialog yet: tap the copy's name (or header "Rename"
        // button, which Chrome uses as contentDescription for
        // the project title!) to open the rename dialog.
        val dm2 = resources.displayMetrics
        val minHeaderY = (110 * dm2.density).toInt()
        val maxHeaderY = (240 * dm2.density).toInt()
        val headerRenameBtn = nodes.firstOrNull {
            norm(it.text).equals("Rename", true) &&
                it.cy in minHeaderY..maxHeaderY
        }
        // New Step 3 Rename flow (owner 2026-12-15):
        // After copying, open the file list (script.google.com/home)
        // instead of renaming from the editor header.
        if (!onTemplate && nameField == null &&
            (screen.contains(
                "Copy of ${Config.SCRIPT_PROJECT_NAME}") ||
                (inAppsScriptEditor && headerRenameBtn != null)) &&
            !screen.contains("My Projects", true)) {
            val now = System.currentTimeMillis()
            if (copyNameSeenAt == 0L) {
                copyNameSeenAt = now
                return
            }
            if (now - copyNameSeenAt < 1_000L) return
            if (now - lastHomeForRenameAt >= 15_000L) {
                lastHomeForRenameAt = now
                BridgeLog.add(this,
                    "Setup auto-action: copy seen -> open file list for rename")
                openUrlFromService("https://script.google.com/home")
            }
            return
        } else {
            copyNameSeenAt = 0L
        }
        // Home list check (owner sequence 2026-12-15):
        // - "Executions" menu open -> tap "Executions"
        // - real "Muse Bridge" exists -> long-press 1.5s for menu
        // - "Rename" menu open (with icon prefix) -> tap "Rename"
        // - "Copy of Muse Bridge" exists -> long-press 1.5s for menu
        if ((screen.contains("New project", true) ||
                screen.contains("My Projects", true)) &&
            !screen.contains("doPost")) {
            val copyRow = nodes.firstOrNull {
                it.cx > 0 && norm(it.text).equals(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}", true)
            } ?: nodes.firstOrNull {
                it.cx > 0 && it.text.startsWith(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}", true)
            } ?: nodes.firstOrNull {
                norm(it.text).equals(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}", true)
            } ?: nodes.firstOrNull {
                it.text.startsWith(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}", true) }
            val execMenu = if (nameField == null && !hasCancelBtn && copyRow == null)
                nodes.firstOrNull {
                    norm(it.text).equals("Executions", true) &&
                        it.cy !in minHeaderY..maxHeaderY
                } else null
            if (execMenu != null) {
                copyHomeCheck = false; resetCopyListWait()
                Store.remove(this, Store.K_COPY_CHECK)
                autoClick("list-executions-menu", execMenu,
                    gestureFirst = true); return
            }
            val realRow = nodes.firstOrNull {
                it.cx > 0 && norm(it.text).equals(
                    Config.SCRIPT_PROJECT_NAME, true)
            } ?: nodes.firstOrNull {
                it.cx > 0 && it.text.startsWith(
                    "${Config.SCRIPT_PROJECT_NAME} -", true)
            } ?: nodes.firstOrNull {
                norm(it.text).equals(Config.SCRIPT_PROJECT_NAME, true)
            } ?: nodes.firstOrNull {
                it.text.startsWith(
                    "${Config.SCRIPT_PROJECT_NAME} -", true) }
            if (realRow != null) {
                autoClick("list-real-longpress", realRow,
                    gestureFirst = true, durationMs = 1000L); return
            }
            val renameMenu = if (nameField == null && !hasCancelBtn)
                nodes.firstOrNull {
                    val t = norm(it.text)
                    (t.equals("Rename", true) ||
                        (t.endsWith("Rename", true) && t.length <= 12)) &&
                        it.cy !in minHeaderY..maxHeaderY
                } else null
            if (renameMenu != null) {
                autoClick("list-rename-menu", renameMenu,
                    gestureFirst = true); return
            }
            if (copyRow != null) {
                copyHomeCheck = false; resetCopyListWait()
                Store.remove(this, Store.K_COPY_CHECK)
                autoClick("list-copy-longpress", copyRow,
                    gestureFirst = true, durationMs = 1000L); return
            }
            if (copyHomeCheck || copyCheckArmed ||
                st.done(SetupState.STEP_SCRIPT_API)) {
                // Time-based wait (not cycles): list
                // first seen at T, URL only if no row by
                // T+4s and fingerprint stable >=1s.
                val now = System.currentTimeMillis()
                val hash = nodes.joinToString("|") {
                    it.text }.hashCode()
                if (copyListFirstSeenAt == 0L) {
                    copyListFirstSeenAt = now
                    copyListStableSince = now
                    copyListHash = hash
                } else if (hash != copyListHash) {
                    copyListHash = hash
                    copyListStableSince = now
                }
                if (Step3Logic.listWaitReady(
                        copyListFirstSeenAt,
                        copyListStableSince, now,
                        Step3Logic.isNoProjects(screen)))
                    openCopyLink("list-check-empty")
                return
            }
        }
        return
    }

    // Step 4: deploy selections. Consent stops above.
    if (step4Active) {
        val onExecutions = screen.contains("/executions", true) ||
            (screen.contains("Executions", true) &&
                !screen.contains("My Projects", true))
        if (onExecutions && zoomGateMax("executions-page", 2)) return
        // Zoom out x3 first (owner): code markers must
        // not gate Deploy; name+Deploy still show.
        val inEditor = inAppsScriptEditor &&
            exact("New deployment") == null &&
            !screen.contains("Select type", true) &&
            !screen.contains("Who has access", true) &&
            !screen.contains("Execute as", true) &&
            !screen.contains("Manage deployments", true)
        // Owner zoom-out rule (2026-12-13): keep zooming out
        // whenever "Deploy" (or both title + Deploy) is missing
        // on the editor until STEP_DEPLOYED is done.
        if (inEditor) {
            if (!deployVisible || !titleVisible) {
                if (zoomGateMax("deploy-missing-btn", 10)) return
            } else if (zoomGate.key == "deploy-missing-btn") {
                zoomGate.reset("deploy-ready")
            }
        }
        // Web link, path 1+2: read the /exec URL straight
        // from the screen (success dialog on the second
        val execFound = Regex(
            """script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec""")
            .find(screen.replace(Regex("\\s+"), ""))?.value
            ?.let { BridgeClient.cleanScriptUrl("https://$it") }
        val inSuccessPopup = screen.contains("Deployment successfully", true) ||
            (screen.contains("Web app", true) &&
                screen.contains("URL", true) &&
                exact("Done") != null)
        if (inSuccessPopup && execFound == null) {
            if (waitOrZoomOut("dialog-exec", false)) return
        }
        if (execFound != null) {
            st.scriptUrl = execFound
            st.mark(SetupState.STEP_DEPLOYED)
            SetupState.save(this, st)
            checkManageFirst = false; manageCycles = 0
            BridgeLog.add(this,
                "Setup auto-action: exec URL captured")
            autoNotify("exec-captured", "Deployment link found",
                "The app read your Web app link by itself " +
                    "and is connecting the bridge now.")
            exact("Copy")?.let {
                autoClick("copy-exec-url", it) }
            return
        }
        // Back on script home (e.g. after a rescue):
        // open the existing project row ourselves so the
        // deploy cycle restarts without the user's hand.
        // Never "New project" — that would duplicate.
        if (!inEditor &&
            (screen.contains("New project", true) ||
                screen.contains("My Projects", true)) &&
            !screen.contains("doPost")) {
            val dmList = resources.displayMetrics
            val minHy = (110 * dmList.density).toInt()
            val maxHy = (240 * dmList.density).toInt()
            val execMenu = nodes.firstOrNull {
                norm(it.text).equals("Executions", true) &&
                    it.cy !in minHy..maxHy
            }
            if (execMenu != null) {
                autoClick("deploy-executions-menu", execMenu,
                    gestureFirst = true); return
            }
            val row = nodes.firstOrNull {
                norm(it.text).equals(Config.SCRIPT_PROJECT_NAME, true)
            } ?: nodes.firstOrNull {
                it.text.startsWith(
                    "${Config.SCRIPT_PROJECT_NAME} -", true) }
            if (row != null) {
                autoClick("deploy-real-longpress", row,
                    gestureFirst = true, durationMs = 1000L); return
            }
            // Script home without our project: wrong
            // account, or the copy is not here. Stop and
            // say so — never create a duplicate project.
            autoNotify("deploy-wrong-account",
                "Setup needs your hand",
                "This script home has no \"Muse Bridge\" " +
                    "project — it may be the wrong account. " +
                    "Open it under $email (the Gmail picked " +
                    "in setup). The app will not create a " +
                    "duplicate project.")
            return
        }
        // Web link, path 2: after a rescue, look in
        // Manage deployments before any New deployment —
        // the first attempt may already have created it.
        if (checkManageFirst) {
            val manage = exact("Manage deployments")
            val menuOpen = exact("New deployment") != null
            if (manage != null && menuOpen) {
                autoClick("manage-deployments", manage,
                    gestureFirst = true,
                    durationMs = 250L)
                return
            }
            if (screen.contains("Manage deployments", true) &&
                !menuOpen) {
                manageCycles++
                val empty = screen.contains(
                    "No deployments", true) ||
                    screen.contains("No active deployment", true) ||
                    screen.contains("Please create a deployment", true) ||
                    screen.contains("no deployment", true)
                // A deployment row (name or Web app) with
                // no URL showing yet: open it to reveal
                // the /exec link / Copy button.
                val row = exact(Config.SCRIPT_PROJECT_NAME)
                    ?: exact("Web app")
                if (!empty && row != null &&
                    manageCycles <= 4) {
                    autoClick("manage-open-row", row,
                        gestureFirst = true)
                    return
                }
                if (empty || manageCycles > 4) {
                    // Nothing there: close the modal with Cancel/Done
                    // (NOT GLOBAL_ACTION_BACK, which navigates Chrome
                    // back to Page Not Found!), and run fresh Deploy.
                    checkManageFirst = false
                    manageCycles = 0
                    val closeBtn = exact("Cancel") ?: exact("Done")
                    if (closeBtn != null) {
                        autoClick("manage-close", closeBtn,
                            gestureFirst = true)
                    } else {
                        suppressTouchUntil =
                            System.currentTimeMillis() + 2500
                        performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    }
                    return
                }
                return
            }
        }
        if (exact("New deployment") != null) {
            deployMenuTries = 0; deployMenuZoomStage = false
            deployUnknownCycles = 0
        }
        val deployDialogOpen = screen.contains("Select type", true) ||
            screen.contains("Please select a deployment type", true) ||
            screen.contains("Configuration", true)
        if (!deployDialogOpen) {
            exact("New deployment")?.let {
                autoClick("new-deployment", it,
                    gestureFirst = true,
                    durationMs = 250L); return }
        }
        // Deployment description (name): fill it when the
        // configuration dialog shows an empty editable
        // field, so the deployment is recognisable later.
        val inWebAppConfig = screen.contains("Configuration", true) &&
            (screen.contains("New description", true) ||
                screen.contains("Only myself", true) ||
                screen.contains("Anyone", true) ||
                screen.contains("Who has access", true) ||
                screen.contains("Execute as", true))
        if (inWebAppConfig) {
            val desc = nodes.firstOrNull {
                it.info.isEditable && !it.info.isPassword &&
                    it.text.isBlank() }
            if (desc != null) {
                suppressTouchUntil =
                    System.currentTimeMillis() + 2500
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        Config.SCRIPT_PROJECT_NAME)
                }
                if (desc.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        args)) {
                    BridgeLog.add(this,
                        "Setup auto-action: deploy name")
                    return
                }
            }
        }
        // Dialog zoom-out fallback (wait 1s, then max 3):
        // if a Deploy/Manage dialog is open but its expected
        // button isn't on screen yet.
        val inDeployDialog = deployDialogOpen ||
            screen.contains("Who has access", true) ||
            screen.contains("Execute as", true) ||
            screen.contains("Manage deployments", true)
        if (inDeployDialog) {
            val expectedOk = (exact("Web app") ?: exact("Anyone")
                ?: exact("Select type") ?: exact("Deploy")
                ?: exact("Edit") ?: exact("Done"))
                ?.let { onScreen(it) } == true
            if (waitOrZoomOut("dialog-deploy", expectedOk))
                return
        }
        if (screen.contains("Select type", true)) {
            val webAppMenu = nodes.firstOrNull {
                norm(it.text).equals("Web app", true) &&
                    (it.info.isClickable ||
                        it.className.contains("MenuItem", true))
            }
            if (webAppMenu != null) {
                autoClick("type-web-app", webAppMenu,
                    gestureFirst = true); return
            }
            if (screen.contains("Please select a deployment type", true) ||
                !inWebAppConfig) {
                val label = contains("Select type")
                val gearBtn = if (label != null && label.cx > 0) {
                    nodes.filter {
                        it.info.isClickable &&
                            it.className.contains("Button", true) &&
                            it.cx > label.cx &&
                            kotlin.math.abs(it.cy - label.cy) < 60
                    }.minByOrNull { it.cx }
                } else null
                val labelIdx = if (label != null) nodes.indexOf(label) else -1
                val adjacentGear = if (labelIdx >= 0)
                    nodes.drop(labelIdx + 1).take(3).firstOrNull {
                        it.info.isClickable &&
                            it.className.contains("Button", true) &&
                            it.text.isBlank()
                    } else null
                (gearBtn ?: adjacentGear ?: exact("settings") ?: label)?.let {
                    autoClick("select-type", it,
                        gestureFirst = true); return
                }
            }
        }
        // Execute as: Me (Spinner omits "Execute as" text on
        // Chrome; match by Spinner value instead).
        if (inWebAppConfig || screen.contains("Execute as", true)) {
            val meOpt = nodes.firstOrNull {
                it.text.trim().equals("Me", true) ||
                    it.text.trim().startsWith("Me (", true) }
            val otherOpt = nodes.firstOrNull {
                it.text.contains("User accessing", true) }
            if (meOpt != null && otherOpt != null) {
                autoClick("execute-as-me", meOpt,
                    gestureFirst = true); return
            }
            if (meOpt == null && otherOpt != null) {
                autoClick("execute-as-dropdown", otherOpt,
                    gestureFirst = true); return
            }
        }
        // Who has access: Anyone (Chrome omits "Who has access"
        // label and only exposes Spinner "Only myself").
        if (inWebAppConfig || screen.contains("Who has access", true)) {
            val anyone = nodes.firstOrNull {
                norm(it.text).equals("Anyone", true) }
            val wrongAccess = nodes.firstOrNull {
                it.text.contains("Only myself", true) ||
                    it.text.contains("Only me", true) ||
                    it.text.contains("Anyone with Google", true) }
            if (anyone != null && wrongAccess != null) {
                // Dropdown open: choose exact "Anyone" (never
                // "Anyone with Google account").
                autoClick("access-anyone", anyone,
                    gestureFirst = true); return
            }
            if (anyone == null && wrongAccess != null) {
                autoClick("access-dropdown", wrongAccess,
                    gestureFirst = true); return
            }
            if (anyone != null) {
                // Anyone selected: final Deploy tap.
                exact("Deploy")?.let {
                    autoClick("deploy-final", it); return }
            }
            return
        }
        if (inEditor) {
            deployUnknownCycles = 0
            val deployBtn = exact("Deploy")
            if (deployBtn == null) {
                // Editor loaded but no Deploy button in
                // the tree (zoom pushed it off-screen):
                // one more pinch, then stop and tell.
                if (!deployMenuZoomStage) {
                    deployMenuZoomStage = true
                    val dm = resources.displayMetrics
                    suppressTouchUntil =
                        System.currentTimeMillis() + 2500
                    pinchInternal(dm.widthPixels / 2,
                        (110 * dm.density).toInt(),
                        (230 * dm.density).toInt(),
                        (70 * dm.density).toInt())
                    BridgeLog.add(this,
                        "Setup auto-action: deploy " +
                            "button search zoom-out")
                    return
                }
                autoNotify("deploy-no-button",
                    "Setup needs your hand",
                    "Your editor is open but the app " +
                        "cannot see the blue \"Deploy\" " +
                        "button (top right) — zoom may " +
                        "have pushed it off-screen. Pinch " +
                        "out below the address bar, then " +
                        "tap Deploy; the app takes over " +
                        "from the menu.")
                return
            }
            if (deployMenuZoomStage) {
                // Last tap brought no menu: zoom out once
                // more (menu may open off-screen), then
                // the next cycle taps Deploy again.
                deployMenuZoomStage = false
                val dm = resources.displayMetrics
                suppressTouchUntil =
                    System.currentTimeMillis() + 2500
                pinchInternal(dm.widthPixels / 2,
                    (110 * dm.density).toInt(),
                    (230 * dm.density).toInt(),
                    (70 * dm.density).toInt())
                BridgeLog.add(this,
                    "Setup auto-action: deploy menu " +
                        "search zoom-out")
                return
            }
            if (deployMenuTries >= 3) {
                autoNotify("deploy-menu-stuck",
                    "Setup needs your hand",
                    "The app tapped \"Deploy\" 3 times " +
                        "but the \"New deployment\" menu " +
                        "did not appear. Please tap the " +
                        "blue Deploy button (top right of " +
                        "the editor) yourself — the app " +
                        "keeps watching and continues " +
                        "from the menu.")
                return
            }
            deployMenuTries++
            deployMenuZoomStage = true
            // Direct click, not autoClick: the 3-try
            // limit and zoom-between-tries live here.
            suppressTouchUntil =
                System.currentTimeMillis() + 2500
            val canGesture =
                deployBtn.cx > 0 && deployBtn.cy > 0
            var ok = false
            if (deployMenuTries >= 2 && canGesture)
                ok = gesture(deployBtn.cx, deployBtn.cy, 60)
            if (!ok) {
                var target: AccessibilityNodeInfo? =
                    deployBtn.info
                while (target != null && !target.isClickable)
                    target = target.parent
                ok = target?.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK) == true ||
                    (canGesture &&
                        gesture(deployBtn.cx, deployBtn.cy, 60))
            }
            if (ok) BridgeLog.add(this,
                "Setup auto-action: deploy-menu " +
                    "$deployMenuTries/3")
            return
        }
        // Step 4 pending but this screen is none of
        // editor / home / dialog: editor still loading,
        // or a wrong page. Wait and re-read for a while,
        // then stop and say where it is stuck.
        deployUnknownCycles++
        if (deployUnknownCycles > 10) {
            autoNotify("deploy-unknown-screen",
                "Setup needs your hand",
                "The app cannot recognise this screen " +
                    "as your bridge editor — it may still " +
                    "be loading, or it is the wrong " +
                    "account/page. Open your \"Muse " +
                    "Bridge\" project under $email; " +
                    "the app continues from there.")
        }
        return
    }

    // Step 6: Firebase sub-steps (live bridge only).
    // Fix 2026-12-13: sub-steps no longer return
    // unconditionally — one missed sub-tick must not
    // close everything after it. Each block acts only
    // on its own screen and otherwise falls through.
    if (!live) return
    val fbUrl = st.fbUrl
    // 6.1 console open: marker on the foreground screen
    // is proof; tick it here too, not only in wizard.
    if (!st.done(SetupState.STEP_FB_CONSOLE) &&
        (screen.contains("console.firebase.google.com", true) ||
            screen.contains("Firebase console", true) ||
            screen.contains("Create a project", true) ||
            screen.contains("Project overview", true))) {
        st.mark(SetupState.STEP_FB_CONSOLE)
        SetupState.save(this, st)
    }
    // 6.2 existing project card, OR start creating via the
    // blank "Get started" button (Chrome exposes NAF=true with
    // empty text/desc, live-verified 2026-12-14).
    val overviewMatch = Regex(
        """console\.firebase\.google\.com/(?:u/\d+/)?project/([a-z0-9-]+)/overview""",
        RegexOption.IGNORE_CASE
    ).find(screen)
    if (overviewMatch != null &&
        !st.done(SetupState.STEP_FB_PROJECT)) {
        val pid = overviewMatch.groupValues[1]
        if (pid != "_") st.fbProject = pid
        st.mark(SetupState.STEP_FB_CONSOLE)
        st.mark(SetupState.STEP_FB_PROJECT)
        SetupState.save(this, st)
    }
    // Even if STEP_FB_PROJECT was ticked early, still tap Continue on
    // "Your Firebase project is ready" so we reach Project overview.
    if (!st.done(SetupState.STEP_FB_DATABASE) &&
        (screen.contains("Your Firebase project is ready", true) ||
            screen.contains("Your project is ready", true))) {
        exact("Continue")?.takeIf { it.info.isEnabled }?.let {
            autoClick("fb-ready-continue", it,
                gestureFirst = true, durationMs = 250L); return
        }
    }
    // If 6.2 is already marked but Database link landed on the
    // project picker ("Create or select a project to continue"),
    // still tap the muse-bridge card to enter the project.
    if (!st.done(SetupState.STEP_FB_DATABASE) &&
        (screen.contains("Create or select a project", true) ||
            screen.contains("Your Firebase projects", true) ||
            screen.contains("All Firebase projects", true)) &&
        !screen.contains("Create a project", true)) {
        val card = nodes.filter {
            it.text.contains(Config.FIREBASE_PROJECT_NAME, true) &&
                !it.text.contains("console", true) &&
                !it.text.contains("http", true) &&
                it.text.length < 80
        }.minByOrNull { it.text.length }
        if (card != null) {
            autoClick("fb-open-project", card,
                gestureFirst = true, durationMs = 250L); return
        }
    }
    if (!st.done(SetupState.STEP_FB_PROJECT) &&
        screen.contains("Firebase", true) &&
        !screen.contains("Project overview", true) &&
        !screen.contains("Realtime Database", true)) {
        if (screen.contains("Preparing your project", true) ||
            screen.contains("Finishing up", true)) {
            return
        }
        val readyScreen =
            screen.contains("Your Firebase project is ready", true) ||
                screen.contains("Your project is ready", true)
        val aiScreen =
            screen.contains("AI assistance for your Firebase project", true) ||
                screen.contains("Gemini in Firebase", true)
        val analyticsScreen =
            screen.contains("Google Analytics", true) &&
                screen.contains("Create a project", true)
        val createScreen =
            screen.contains("Create a project", true) ||
                screen.contains("project name", true) ||
                readyScreen || aiScreen
        val card = nodes.filter {
            it.text.contains(
                Config.FIREBASE_PROJECT_NAME, true) &&
                !it.text.contains("console", true) &&
                !it.text.contains("http", true) &&
                it.text.length < 80 }
            .minByOrNull { it.text.length }
        if (card != null && !createScreen) {
            fbListEmptySince = 0L
            autoClick("fb-open-project", card,
                gestureFirst = true, durationMs = 250L); return
        }
        val onWelcomeHome = !createScreen &&
            screen.contains("Welcome to Firebase", true) &&
            screen.contains("Get started", true)
        val onProjectList = !createScreen &&
            (screen.contains("Your Firebase projects", true) ||
                screen.contains("All Firebase projects", true) ||
                screen.contains("Recent projects", true))
        if (onWelcomeHome || onProjectList) {
            val now = System.currentTimeMillis()
            if (fbListEmptySince == 0L) {
                fbListEmptySince = now
                return
            }
            if (now - fbListEmptySince < 2_000L) return
            if (onWelcomeHome) {
                val gsLabel = contains("Get started")
                val gsBtn = if (gsLabel != null) {
                    nodes.filter {
                        (it.className.contains("Button", true) ||
                            it.info.className?.toString()
                                ?.contains("Button", true) == true) &&
                            it.info.isClickable &&
                            it.text.isBlank() &&
                            it.cy > gsLabel.cy &&
                            it.cy - gsLabel.cy < 700
                    }.minByOrNull { it.cy - gsLabel.cy }
                } else null
                if (gsBtn != null) {
                    fbListEmptySince = 0L
                    autoClick("fb-get-started", gsBtn,
                        gestureFirst = true, durationMs = 250L); return
                }
            }
            val addBtn = exact("Add project")
                ?: exact("Create a Firebase project")
                ?: exact("Create a project")
            if (addBtn != null) {
                fbListEmptySince = 0L
                autoClick("fb-add-project", addBtn,
                    gestureFirst = true, durationMs = 250L); return
            }
            fbListEmptySince = 0L
            try {
                openUrlFromService(BridgeClient.FB_CREATE_PROJECT)
                BridgeLog.add(this,
                    "Setup auto-action: open fb create page")
            } catch (_: Exception) { }
            return
        }
        if (createScreen) {
            fbListEmptySince = 0L
        }
        if (readyScreen) {
            exact("Continue")?.takeIf { it.info.isEnabled }?.let {
                autoClick("fb-ready-continue", it,
                    gestureFirst = true, durationMs = 250L); return
            }
        }
        if (analyticsScreen) {
            // Live-verified 2026-12-14: Chrome always reports
            // Switch checked=false. When Analytics is ON the
            // button reads "Continue"; after a 250ms tap on the
            // Switch it changes to "Create project".
            exact("Create project")?.takeIf { it.info.isEnabled }?.let {
                autoClick("fb-create-project", it,
                    gestureFirst = true, durationMs = 250L); return
            }
            if (exact("Continue") != null) {
                val analytics = contains("Google Analytics")
                val toggle = nodes.filter { it.isSwitch() }
                    .minByOrNull {
                        kotlin.math.abs(
                            it.cy - (analytics?.cy ?: it.cy))
                    }
                if (toggle != null) {
                    autoClick("fb-analytics-off", toggle,
                        gestureFirst = true, durationMs = 250L); return
                }
            }
            return
        }
        if (aiScreen) {
            exact("Continue")?.takeIf { it.info.isEnabled }?.let {
                autoClick("fb-ai-continue", it,
                    gestureFirst = true, durationMs = 250L); return
            }
            return
        }
        if (createScreen) {
            if (System.currentTimeMillis() < fbCreateWaitUntil) return
            val nameField = nodes.firstOrNull {
                (it.info.isEditable ||
                    it.className.contains("EditText", true) ||
                    it.info.className?.toString()
                        ?.contains("EditText", true) == true) &&
                    !it.info.isPassword &&
                    it.cy > 350 &&
                    !it.text.contains("console.firebase.google.com", true) &&
                    !it.text.contains("http", true)
            }
            if (nameField != null &&
                !nameField.text.equals(
                    Config.FIREBASE_PROJECT_NAME, true) &&
                nameField.text.isNotBlank() &&
                !nameField.text.contains("project", true)) {
                return // user typed something else: their call
            }
            if (nameField != null && nameField.text.isBlank()) {
                suppressTouchUntil =
                    System.currentTimeMillis() + 2500
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        Config.FIREBASE_PROJECT_NAME)
                }
                if (nameField.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        args)) {
                    BridgeLog.add(this,
                        "Setup auto-action: fb name")
                    return
                }
            }
            exact("Create project")?.takeIf { it.info.isEnabled }?.let {
                if (screen.contains(
                        Config.FIREBASE_PROJECT_NAME, true)) {
                    if (autoClick("fb-create-project", it,
                            gestureFirst = true, durationMs = 250L)) {
                        // 350ms pre-click + 250ms press + 1000ms wait
                        fbCreateWaitUntil =
                            System.currentTimeMillis() + 1600L
                    }
                    return
                } }
            exact("Continue")?.takeIf { it.info.isEnabled }?.let {
                if (screen.contains(
                        Config.FIREBASE_PROJECT_NAME, true)) {
                    autoClick("fb-create-continue", it,
                        gestureFirst = true, durationMs = 250L); return
                } }
        }
    }
    if (screen.contains("Project overview", true) &&
        !st.done(SetupState.STEP_FB_PROJECT)) {
        st.mark(SetupState.STEP_FB_CONSOLE)
        st.mark(SetupState.STEP_FB_PROJECT)
        SetupState.save(this, st)
    }
    // 6.2 -> 6.3 auto-navigate: once on Project overview, open
    // Realtime Database directly instead of sitting idle.
    if (st.done(SetupState.STEP_FB_PROJECT) &&
        !st.done(SetupState.STEP_FB_DATABASE) &&
        screen.contains("Project overview", true) &&
        !screen.contains("Realtime Database", true) &&
        !screen.contains("Set up database", true)) {
        val pid = st.fbProject ?: BridgeClient.fbProjectId(st.fbUrl)
        val now = System.currentTimeMillis()
        if (pid != null && now - fbDbNavAt >= 15_000L) {
            fbDbNavAt = now
            BridgeLog.add(this, "Setup auto-action: open Realtime Database ($pid)")
            openUrlFromService(BridgeClient.fbDatabaseLink(pid))
            return
        }
    }
    // 6.3 database creation sequence; Data+Rules tabs
    // on the database page are proof it exists.
    if (screen.contains("Realtime Database", true) &&
        screen.contains("Data", true) &&
        screen.contains("Rules", true) &&
        !st.done(SetupState.STEP_FB_DATABASE)) {
        st.mark(SetupState.STEP_FB_CONSOLE)
        st.mark(SetupState.STEP_FB_PROJECT)
        st.mark(SetupState.STEP_FB_DATABASE)
        SetupState.save(this, st)
    }
    if (!st.done(SetupState.STEP_FB_DATABASE) &&
        (screen.contains("Realtime Database", true) ||
            screen.contains("Set up database", true) ||
            (screen.contains("Security rules", true) &&
                screen.contains("locked mode", true)))) {
        if (screen.contains("Gemini in Firebase", true)) {
            exact("Dismiss")?.let {
                autoClick("fb-dismiss-gemini", it,
                    gestureFirst = true, durationMs = 250L); return
            }
        }
        exact("Create database")?.let {
            autoClick("fb-create-database", it,
                gestureFirst = true, durationMs = 250L); return }
        if (screen.contains("locked mode", true)) {
            val locked = nodes.firstOrNull {
                (it.className.contains("RadioButton", true) ||
                    it.info.className?.toString()
                        ?.contains("RadioButton", true) == true) &&
                    it.text.contains("locked mode", true)
            } ?: nodes.firstOrNull {
                it.text.contains("Start in locked mode", true) ||
                    it.text.contains("Start security rules in locked mode", true)
            }
            val now = System.currentTimeMillis()
            if (locked != null && !locked.info.isChecked &&
                now - fbLockedTappedAt > 15_000L &&
                (locked.info.isCheckable ||
                    locked.className.contains("RadioButton", true) ||
                    locked.info.className?.toString()
                        ?.contains("RadioButton", true) == true)) {
                if (autoClick("fb-locked-mode", locked,
                        gestureFirst = true, durationMs = 250L)) {
                    fbLockedTappedAt = now
                }
                return
            }
            exact("Enable")?.let {
                autoClick("fb-database-enable", it,
                    gestureFirst = true, durationMs = 250L); return }
        }
        // Next only inside the creation dialog, never
        // as a stray button on another screen.
        if (screen.contains("Create database", true) ||
            screen.contains("Set up database", true) ||
            screen.contains("locked mode", true) ||
            screen.contains("database location", true))
            exact("Next")?.let {
                autoClick("fb-database-next", it,
                    gestureFirst = true, durationMs = 250L); return }
    }
    // 6.4 link on screen: wizard captures it; Copy helps.
    if (!st.done(SetupState.STEP_FB_URL) && fbUrl == null &&
        Regex("""firebaseio\.com|firebasedatabase\.app""")
            .containsMatchIn(screen)) {
        (exact("Copy") ?: contains("Copy reference url"))?.let {
            autoClick("fb-copy-url", it); return }
    }
    // 6.5 rules: NEVER match Chrome's address bar (cy < 350,
    // which contains "/rules" and falsely matched in v0.13.33!).
    // Check editor.text (not screen) for "$hash.length".
    if (!st.done(SetupState.STEP_FB_RULES) &&
        screen.contains("Rules", true)) {
        val publish = exact("Publish")
        val hasRulesCode = screen.contains("\".read\"", true) ||
            screen.contains("\".write\"", true) ||
            screen.contains("\"rules\"", true)
        val editor = nodes.firstOrNull {
            it.cy > 350 &&
                (it.info.isEditable ||
                    it.className.contains("EditText", true) ||
                    it.info.className?.toString()
                        ?.contains("EditText", true) == true) &&
                !it.info.isPassword &&
                !it.text.contains("console.firebase.google.com", true) &&
                (hasRulesCode ||
                    it.text.contains(".read", true) ||
                    it.text.contains(".write", true) ||
                    it.text.contains("\"rules\"", true))
        }
        val editorHasOurRules = screen.contains("\$hash.length")
        if (!editorHasOurRules) {
            if (editor != null) {
                val now = System.currentTimeMillis()
                if (now - fbRulesFillAt < 3_000L) return
                fbRulesFillAt = now
                suppressTouchUntil = now + 2500
                try {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(
                        "Firebase rules", BridgeClient.fbRules()))
                } catch (_: Exception) { }
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        BridgeClient.fbRules())
                }
                if (editor.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    BridgeLog.add(this, "Setup auto-action: fb rules fill")
                    return
                }
                editor.info.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                if (editor.text.isNotEmpty()) {
                    val sel = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                            editor.text.length)
                    }
                    editor.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
                }
                if (editor.info.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    BridgeLog.add(this, "Setup auto-action: fb rules paste")
                    return
                }
                autoNotify("fb-rules-paste",
                    "Paste the rules",
                    "The app could not fill the rules box. " +
                        "The rules are on your clipboard — " +
                        "tap inside the box, select all, " +
                        "paste, then Publish.")
                return
            }
            if (publish == null) {
                exact("Edit rules")?.let {
                    autoClick("fb-rules-edit", it,
                        gestureFirst = true, durationMs = 250L); return }
                exact("Edit")?.let {
                    autoClick("fb-rules-edit", it,
                        gestureFirst = true, durationMs = 250L); return }
                if (hasRulesCode) {
                    val lineNode = nodes.firstOrNull {
                        it.cy > 350 &&
                            (it.text.contains("\".read\"", true) ||
                                it.text.contains("\"rules\"", true))
                    }
                    if (lineNode != null) {
                        autoClick("fb-rules-focus", lineNode,
                            gestureFirst = true, durationMs = 250L)
                        return
                    }
                }
            }
        }
        if (publish != null && editorHasOurRules) {
            if (autoClick("fb-rules-publish", publish,
                    gestureFirst = true, durationMs = 250L)) {
                val now = System.currentTimeMillis()
                if (now - fbPublishReturnAt > 10_000L) {
                    fbPublishReturnAt = now
                    // 350ms pre-click + 250ms press + 1000ms wait after Publish
                    apiHandler.postDelayed({ bringSetupToFront(5) }, 1600L)
                }
            }
            return
        }
    }
}
