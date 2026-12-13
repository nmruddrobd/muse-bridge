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

/** Guided setup (docs/NEW-DESIGN-PLAN.md).
 *
 *  Pick email -> turn ON Apps Script API -> standalone script
 *  project + paste bridge code -> deploy (picture guide) ->
 *  paste URL -> done. The app asks Google for no permission at all;
 *  every link opens under the picked email (?authuser=). State is
 *  saved per email (SetupState), so re-entering shows ticks and
 *  never creates anything twice. */
class SetupActivity : Activity() {

    companion object {
        // Pseudo-step in the per-email record: legacy manual
        // ticks have been audited once (see auditLegacyTicks).
        private const val TICK_AUDIT = "tick_audit_v2"
    }

    private lateinit var body: LinearLayout
    private var currentStep = -1 // -1 = first unfinished step
    @Volatile private var resumed = false

    // 3-second auto-check (owner's design): while the wizard is
    // alive the app itself watches every step 1-6 and Firebase sub-step 6.1-6.6 — direct state,
    // clipboard, bridge ping, fast-Firebase test, and on-screen markers
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var knownDone: BooleanArray? = null
    private var knownSubDone: BooleanArray? = null
    @Volatile private var netBusy = false
    private var lastNetAt = 0L
    // Step 5 (owner's design): a copied deployment link is captured
    // automatically only when it is exactly the /exec shape; any
    // claim/ping error is told to the user plainly — never silent.
    @Volatile private var lastConnectError: String? = null
    @Volatile private var lastFailedUrl: String? = null
    private var lastErrorNotified: String? = null
    private var lastHintNotified: String? = null
    private var waitStatus: TextView? = null
    private var waitStartedAt: Long = 0L
    private var lastCheckText: String =
        "waiting — watching the screen and clipboard for you"
    @Volatile private var recoverUrl: String? = null
    private var lastEnteredUrl: String? = null
    private var dupWarning: String? = null
    @Volatile private var lastFbError: String? = null
    @Volatile private var lastFbTestUrl: String? = null
    // Bounded auto-retry (fix 2026-12-13): a failed claim /
    // Firebase test retries by itself up to 3 times, 30s
    // apart, instead of stopping forever on first failure.
    @Volatile private var connectFailCount = 0
    @Volatile private var connectRetryAt = 0L
    @Volatile private var fbFailCount = 0
    @Volatile private var fbRetryAt = 0L
    private var pickerAutoOpened = false
    private var accessibilityBlocked = false
    private val autoCheck = object : Runnable {
        override fun run() {
            try { checkSteps() } catch (e: Exception) { /* keep watching */ }
            handler.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Control-path gate (owner's design): one of
        // Accessibility / ADB / Shizuku must be set up first —
        if (!PowerMode.controlReady(this)) {
            Toast.makeText(this,
                "Choose and set up a control path first — " +
                    "Accessibility, ADB or Shizuku.",
                Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        if (intent.hasExtra("goto_step"))
            currentStep = intent.getIntExtra("goto_step", -1)
        val root = Ui.screen(this, "Setup", "Your bridge, in your account")
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        // Accessibility is mandatory for setup automation
        // (owner, 2026-12-13): ADB/Shizuku satisfy the
        if (UiTreeService.instance == null) {
            if (PowerMode.shizukuGranted() || PowerMode.adbConnected(this)) {
                thread {
                    PowerMode.autoEnableAccessibility(this)
                }
            }
            accessibilityBlocked = true
            showAccessibilityGate()
            Ui.animateIn(root)
            return
        }
        show()
        Ui.animateIn(root)
        handler.post(autoCheck)
        // Step 1 (fix 2026-12-13): no Gmail picked yet —
        // open the picker ourselves, once. Cancelling it
        // does not reopen; the buttons stay for that.
        if (EmailPicker.current(this) == null &&
            !pickerAutoOpened) {
            pickerAutoOpened = true
            handler.postDelayed({
                if (EmailPicker.current(this) == null)
                    EmailPicker.pick(this)
            }, 800)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoCheck)
        super.onDestroy()
    }

    private fun clipboardText(): String = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim() ?: ""
    } catch (e: Exception) { "" }

    /** On-screen / clipboard evidence for every step, computed
     *  once and shared by the auto-check and the manual check
     *  buttons, so both judge by exactly the same proof. */
    private data class Evidence(
        val screen: String,
        val clipScriptUrl: String?,
        val clipFbUrl: String?,
        val anyFbUrl: String?,
        val apiSeenOn: Boolean,
        val apiOffSeen: Boolean,
        val codeSeen: Boolean,
        val deploySeen: Boolean,
        val fbConsoleSeen: Boolean,
        val fbProjectSeen: Boolean,
        val fbDatabaseSeen: Boolean,
        val fbRulesSeen: Boolean,
        val seenProjectId: String?,
        val noProjectsSeen: Boolean
    )

    private fun evidence(st: SetupState.State): Evidence {
        val clip = clipboardText()
        val clipScriptUrl = BridgeClient.cleanScriptUrl(clip)
        val clipFbUrl = BridgeClient.cleanFbUrl(clip)
        // Screen markers only count on someone else's screen
        // (the browser). Our own guide text names the same
        val svc = UiTreeService.instance
        val nodes = if (svc == null ||
            svc.foregroundPackage() == packageName) emptyList()
            else svc.setupScreenNodes()
        val screen = nodes.joinToString("\n") { it.first }

        // Step 2 marker: the API row on screen saying On / checked.
        // Live-verified 2026-12-13: Google renders the whole row as
        // ONE button node whose text is "Google Apps Script API On"
        val apiCombinedOn = nodes.any {
            Regex("""(?i)Google Apps Script API\W+On\b""")
                .containsMatchIn(it.first)
        }
        val apiRow = nodes.firstOrNull {
            it.first.contains("Google Apps Script API") &&
                !Regex("""(?i)Google Apps Script API\W+Off\b""")
                    .containsMatchIn(it.first) }
        // Detail page shape (owner's screenshot 2026-12-13):
        // header "Google Apps Script API", its own lone "On"
        // label far below the header, description paragraph
        val apiCombinedOff = nodes.any {
            Regex("""(?i)Google Apps Script API\W+Off\b""")
                .containsMatchIn(it.first) }
        val loneOnNode = nodes.filter {
            it.first.equals("On", true) }
            .minByOrNull {
                kotlin.math.abs(it.second - (apiRow?.second ?: it.second)) }
        val loneOffNode = nodes.filter {
            it.first.equals("Off", true) }
            .minByOrNull {
                kotlin.math.abs(it.second - (apiRow?.second ?: it.second)) }
        val offNearer = loneOffNode != null &&
            (loneOnNode == null ||
                kotlin.math.abs(loneOffNode.second -
                    (apiRow?.second ?: 0)) <
                    kotlin.math.abs(loneOnNode.second -
                        (apiRow?.second ?: 0)))
        val apiOffSeen = apiCombinedOff ||
            (!apiCombinedOn && apiRow != null && offNearer)
        val apiSeenOn = apiCombinedOn ||
            (!apiCombinedOff && apiRow != null &&
                ((loneOnNode != null && !offNearer) ||
                    nodes.any {
                        kotlin.math.abs(it.second - apiRow.second) < 160 &&
                            it.third }))
        // Step 3 marker (owner decision 2026-12-13, simple
        // proof): the user's OWN project named exactly
        // "Muse Bridge" in the picked account's file list /
        val nameNode = nodes.any {
            it.first.equals(Config.SCRIPT_PROJECT_NAME, true) ||
                it.first.startsWith(
                    "${Config.SCRIPT_PROJECT_NAME} - " +
                        "Apps Script project", true) }
        val noProjectsSeen =
            screen.contains("My Projects", true) &&
                screen.contains("No projects", true)
        val ownProject = screen.contains("Owned by Me", true) ||
            screen.contains("My Projects", true) ||
            (st.scriptId != null &&
                screen.contains(st.scriptId!!)) ||
            (screen.contains("Deploy") &&
                !screen.contains("Viewer", true))
        // No veto from "Copy of …" / "Make a copy" text
        // elsewhere on screen (fix 2026-12-13): real
        val codeSeen = nameNode && ownProject &&
            !noProjectsSeen &&
            !screen.contains(Config.TEMPLATE_SCRIPT_ID)
        // Step 4 marker: a deployment URL on screen or clipboard.
        // Only a real /exec URL proves deployment.
        val deploySeen = clipScriptUrl != null ||
            Regex("""script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec""")
                .containsMatchIn(screen)
        // Firebase sub-step markers 6.1-6.6 (owner's design):
        // before teaching a job, check whether it is already done
        // — console already open, project already there under our
        val screenFbUrl = Regex(
            """https://[a-z0-9-]+(-default-rtdb)?\.(firebaseio\.com|[a-z0-9-]+\.firebasedatabase\.app)""")
            .find(screen)?.value?.let { BridgeClient.cleanFbUrl(it) }
        // Only OUR project's database link is captured — an old
        // copied link from another project must not tick 6.1-6.4
        // or overwrite the saved URL.
        val anyFbUrl = (clipFbUrl ?: screenFbUrl)?.takeIf {
            val pid = BridgeClient.fbProjectId(it)
            pid?.startsWith(Config.FIREBASE_PROJECT_NAME) == true ||
                (st.fbUrl != null && it == st.fbUrl) ||
                st.fbProject == null ||
                pid == st.fbProject ||
                pid?.startsWith(st.fbProject ?: "\u0000") == true
        }
        val fbConsoleSeen = screen.contains("Firebase console") ||
            screen.contains("Get started by setting up a Firebase project") ||
            screen.contains("Create a project") ||
            screen.contains("console.firebase.google.com") ||
            (screen.contains("Firebase") &&
                screen.contains(Config.FIREBASE_PROJECT_NAME))
        val fbProjectSeen = screen.contains("Project overview") ||
            screen.contains("Your project is ready") ||
            (screen.contains(Config.FIREBASE_PROJECT_NAME) &&
                (screen.contains("Realtime Database") ||
                    screen.contains("Build") ||
                    screen.contains("Project shortcuts") ||
                    screen.contains("console.firebase.google.com")))
        val fbDatabaseSeen = anyFbUrl != null ||
            (screen.contains("Realtime Database") &&
                screen.contains("Rules") && screen.contains("Data"))
        val fbRulesSeen = screen.contains("Rules published") ||
            screen.contains("rules have been published", true) ||
            screen.contains("Your rules have been updated", true)
        // Remember the project ID the moment it is visible — in
        // the console address bar or inside the database URL —
        val screenProjectId = Regex(
            """console\.firebase\.google\.com/(?:u/\d+/)?project/([a-z][a-z0-9-]*)""")
            .find(screen)?.groupValues?.get(1)
            ?.takeIf { it != "_" }
        val seenProjectId = screenProjectId
            ?: BridgeClient.fbProjectId(anyFbUrl)
        return Evidence(screen, clipScriptUrl, clipFbUrl, anyFbUrl,
            apiSeenOn, apiOffSeen, codeSeen, deploySeen,
            fbConsoleSeen, fbProjectSeen, fbDatabaseSeen,
            fbRulesSeen, seenProjectId, noProjectsSeen)
    }

    /** One-time audit of ticks saved before the check buttons
     *  verified anything (owner-found bug 2026-12-13): a tick
     *  with no downstream proof is removed, so the step must be
     *  shown done on its page and re-ticks from evidence. A
     *  live bridge / saved deployment link / saved database
     *  link / passed Firebase test is proof enough — a real
     *  setup is never broken by this. Runs once per email. */
    private fun auditLegacyTicks(st: SetupState.State, live: Boolean) {
        // Runs every pass (fix 2026-12-13), not once: a
        // tick whose proof is gone comes off whenever that
        var dirty = false
        fun un(vararg steps: String) {
            for (s in steps) if (st.done(s)) {
                st.unmark(s); dirty = true
            }
        }
        if (!st.done(TICK_AUDIT)) {
            if (!live && st.scriptUrl == null) {
                un(SetupState.STEP_SCRIPT,
                    SetupState.STEP_DEPLOYED)
                if (Store.get(this, Store.K_API_SEEN_AT) == null)
                    un(SetupState.STEP_SCRIPT_API)
            }
            st.mark(TICK_AUDIT); dirty = true
        }
        // Deployed/ping ticks need their proof present.
        if (!live && st.scriptUrl == null)
            un(SetupState.STEP_DEPLOYED)
        if (!Store.isSetUp(this)) un(SetupState.STEP_PING)
        // Firebase ticks past the link need the link.
        if (st.fbUrl == null) {
            un(SetupState.STEP_FB_DATABASE,
                SetupState.STEP_FB_URL,
                SetupState.STEP_FB_RULES,
                SetupState.STEP_FIREBASE)
        }
        if (dirty) SetupState.save(this, st)
    }

    /** Manual check button (owner-found bug 2026-12-13): never
     *  tick on the user's word alone. With proof already in
     *  hand (live bridge, saved link, clipboard, marker) tick;
     *  without it, say what is missing and open the exact page
     *  so the auto-check can see the evidence and tick itself.
     *  No Accessibility = the app cannot see the page, and it
     *  says so instead of ticking blind. */
    private fun verifyManual(step: String, missing: String,
                             openPage: () -> Unit) {
        val st = SetupState.load(this)
        val live = Store.isSetUp(this) && st.done(SetupState.STEP_PING)
        val ev = evidence(st)
        val proof = when (step) {
            SetupState.STEP_SCRIPT_API ->
                live || ev.apiSeenOn || st.scriptUrl != null
            SetupState.STEP_SCRIPT ->
                // A saved scriptId alone is NOT proof: it can
                // name a trashed copy (live 2026-12-13).
                live || ev.codeSeen || ev.deploySeen ||
                    st.scriptUrl != null
            SetupState.STEP_DEPLOYED ->
                live || ev.deploySeen || st.scriptUrl != null
            SetupState.STEP_FB_CONSOLE ->
                ev.fbConsoleSeen || st.fbUrl != null ||
                    st.fbProject != null
            SetupState.STEP_FB_PROJECT ->
                ev.fbProjectSeen || st.fbUrl != null ||
                    st.fbProject != null
            SetupState.STEP_FB_DATABASE ->
                ev.fbDatabaseSeen || st.fbUrl != null
            SetupState.STEP_FB_RULES ->
                ev.fbRulesSeen || st.done(SetupState.STEP_FIREBASE)
            else -> false
        }
        if (proof) {
            val subKeys = listOf(SetupState.STEP_FB_CONSOLE,
                SetupState.STEP_FB_PROJECT, SetupState.STEP_FB_DATABASE,
                SetupState.STEP_FB_URL, SetupState.STEP_FB_RULES)
            if (step in subKeys) {
                for (k in subKeys) { st.mark(k); if (k == step) break }
            } else st.mark(step)
            SetupState.save(this, st)
            Toast.makeText(this, "✓ Verified — step done.",
                Toast.LENGTH_SHORT).show()
            show()
            return
        }
        val blind = if (UiTreeService.instance == null)
            " UI control (Accessibility) is off, so the app " +
                "cannot see the page to verify — turn it on in " +
                "Settings → Control. Until then this step cannot " +
                "be ticked."
        else " Opening the page now — do the job there and the " +
            "app ticks this step by itself when it sees it done."
        Toast.makeText(this, "Not verified yet — $missing$blind",
            Toast.LENGTH_LONG).show()
        lastCheckText = "not verified yet — $missing"
        openPage()
    }

    /** One auto-check pass over all six steps. */
    private fun checkSteps() {
        // Waiting row: real elapsed time + last real result.
        waitStatus?.let { tv ->
            if (waitStartedAt == 0L)
                waitStartedAt = System.currentTimeMillis()
            val secs = (System.currentTimeMillis() - waitStartedAt) / 1000
            tv.text = "Working — please wait. The app checks by " +
                "itself every few seconds (watching for ${secs}s). " +
                "Last check: $lastCheckText"
        }
        val st = SetupState.load(this)
        val email = EmailPicker.current(this)
        if (email != null && !st.done(SetupState.STEP_EMAIL)) {
            st.mark(SetupState.STEP_EMAIL)
            SetupState.save(this, st)
        }
        val live = Store.isSetUp(this) && st.done(SetupState.STEP_PING)
        auditLegacyTicks(st, live)
        val ev = evidence(st)
        val screen = ev.screen
        val clipScriptUrl = ev.clipScriptUrl
        val clipFbUrl = ev.clipFbUrl
        val anyFbUrl = ev.anyFbUrl
        val apiSeenOn = ev.apiSeenOn
        val apiOffSeen = ev.apiOffSeen
        val codeSeen = ev.codeSeen
        val deploySeen = ev.deploySeen
        val fbConsoleSeen = ev.fbConsoleSeen
        val fbProjectSeen = ev.fbProjectSeen
        val fbDatabaseSeen = ev.fbDatabaseSeen
        // Deploy detours a new user cannot guess: tell them the
        // next tap the moment the screen appears (once per screen).
        val deployHint = when {
            screen.contains("unable to open", true) ->
                "That wrong link is harmless — wait a moment: " +
                    "the app takes you back to your project and " +
                    "restarts Deploy by itself. No duplicate " +
                    "is created."
            screen.contains("hasn't verified this app", true) ||
                screen.contains("hasn’t verified this app", true) ->
                "Normal for your own script — tap the red-box link " +
                    "\"Go to … project (unsafe)\" to continue."
            screen.contains("Select what") &&
                screen.contains("can access") ->
                "Tick \"Select all\", then tap Continue."
            screen.contains("Authorize access") ->
                "Tap \"Authorize access\", pick your account, Allow."
            else -> null
        }
        if (deployHint != null && deployHint != lastHintNotified) {
            lastHintNotified = deployHint
            lastCheckText = deployHint
            StepNotify.show(this, "Next tap", deployHint,
                SetupActivity::class.java, autoCancel = true)
        } else if (deployHint == null) lastHintNotified = null

        // Post-authorize rescue lives in UiTreeService now:
        // this activity's handler sleeps while the user is in
        // Chrome, so a rescue here never fired (owner,

        val fbRulesSeen = ev.fbRulesSeen
        val seenProjectId = ev.seenProjectId

        var changed = false
        if (seenProjectId != null && st.fbProject != seenProjectId) {
            st.fbProject = seenProjectId; changed = true
        }
        fun mark(step: String) {
            if (!st.done(step)) { st.mark(step); changed = true }
        }
        if (apiOffSeen && screen.contains("Google Apps Script API") &&
            Store.get(this, Store.K_API_OFF) != "1") {
            Store.put(this, Store.K_API_OFF, "1")
            st.unmark(SetupState.STEP_SCRIPT_API); changed = true
            knownDone?.set(1, false) // re-ON must advance again
            lastCheckText = "Apps Script API is OFF — step 2 " +
                "needs redoing, turn the toggle ON"
            StepNotify.show(this, "⚠ Apps Script API is OFF",
                "Step 2 needs redoing — turn the toggle ON " +
                    "(blue) and the app ticks it by itself.",
                SetupActivity::class.java, autoCancel = true)
        }
        // Proof broken = tick off (owner-approved logic
        // 2026-12-13, every step): only definitive negative
        // evidence un-ticks — API seen OFF (above), Firebase
        if (apiSeenOn) {
            if (Store.get(this, Store.K_API_OFF) == "1") {
                Store.remove(this, Store.K_API_OFF)
                // Was OFF, now ON: fresh completion even if no
                // check pass saw the un-ticked state in between
                // (live 2026-12-13: OK/banner never fired).
                knownDone?.set(1, false)
            }
            // On seen while the wizard sent the user there is
            // fresh news even if step 2 was ticked before:
            if (Store.get(this, Store.K_API_AWAIT) != null) {
                Store.remove(this, Store.K_API_AWAIT)
                knownDone?.set(1, false)
            }
            Store.put(this, Store.K_API_SEEN_AT,
                System.currentTimeMillis().toString())
            mark(SetupState.STEP_SCRIPT_API)
        }
        // Definitive negative evidence (owner, 2026-12-13):
        // script home under the picked Gmail says "No
        // projects" — there is no own "Muse Bridge" project,
        if (ev.noProjectsSeen && !live && st.scriptUrl == null &&
            (st.done(SetupState.STEP_SCRIPT) ||
                st.done(SetupState.STEP_DEPLOYED) ||
                st.scriptId != null)) {
            st.unmark(SetupState.STEP_SCRIPT,
                SetupState.STEP_DEPLOYED)
            st.scriptId = null
            changed = true
            knownDone?.set(2, false)
            lastCheckText = "no Muse Bridge project in this " +
                "account yet — step 3 needs the copy"
        }
        if (codeSeen) mark(SetupState.STEP_SCRIPT)
        if (deploySeen) {
            mark(SetupState.STEP_SCRIPT_API)
            mark(SetupState.STEP_SCRIPT)
            mark(SetupState.STEP_DEPLOYED)
        }
        if (live && fbConsoleSeen) mark(SetupState.STEP_FB_CONSOLE)
        if (live && fbProjectSeen) {
            mark(SetupState.STEP_FB_CONSOLE)
            mark(SetupState.STEP_FB_PROJECT)
        }
        if (live && fbDatabaseSeen) {
            mark(SetupState.STEP_FB_CONSOLE)
            mark(SetupState.STEP_FB_PROJECT)
            mark(SetupState.STEP_FB_DATABASE)
        }
        if (live && anyFbUrl != null) {
            // The copied link proves console+project+database too.
            // Capture it immediately (record first), tick through
            if (st.fbUrl != anyFbUrl) { st.fbUrl = anyFbUrl; changed = true }
            mark(SetupState.STEP_FB_CONSOLE)
            mark(SetupState.STEP_FB_PROJECT)
            mark(SetupState.STEP_FB_DATABASE)
            mark(SetupState.STEP_FB_URL)
        }
        if (live && fbRulesSeen && st.done(SetupState.STEP_FB_URL))
            mark(SetupState.STEP_FB_RULES)
        if (changed) SetupState.save(this, st)

        // Main wizard stays 1-6. Firebase jobs are sub-steps
        // 6.1-6.6 inside step 6, one screen at a time.
        val subDone = booleanArrayOf(
            live && st.done(SetupState.STEP_FB_CONSOLE),
            live && st.done(SetupState.STEP_FB_PROJECT),
            live && st.done(SetupState.STEP_FB_DATABASE),
            live && st.done(SetupState.STEP_FB_URL),
            live && st.done(SetupState.STEP_FB_RULES),
            live && st.done(SetupState.STEP_FIREBASE))
        val done = booleanArrayOf(
            email != null,
            Store.get(this, Store.K_API_OFF) != "1" &&
                (st.done(SetupState.STEP_SCRIPT_API) || live),
            st.done(SetupState.STEP_SCRIPT) || live,
            st.done(SetupState.STEP_DEPLOYED) || live,
            live,
            subDone[5])

        val known = knownDone
        val knownSub = knownSubDone
        if (known == null || knownSub == null) {
            knownDone = done.copyOf() // baseline: no OK for old ticks
            knownSubDone = subDone.copyOf()
        } else {
            val names = listOf("Gmail picked", "Apps Script API ON",
                "Bridge script ready", "Bridge deployed",
                "Bridge live", "Firebase ready")
            val subNames = listOf("Firebase console open",
                "Firebase project ready", "Realtime Database ready",
                "Database link captured", "Database rules published",
                "Firebase tested and ready")
            var advanced = false
            // A step un-ticked elsewhere (service saw API OFF)
            // must re-arm: when it completes again that is a
            // fresh advance with OK + auto-return, not silence.
            for (i in 0..5) if (!done[i]) known[i] = false
            for (i in 0..5) if (!subDone[i]) knownSub[i] = false
            for (i in 0..4) {
                if (done[i] && !known[i]) {
                    known[i] = true
                    StepNotify.show(this, "OK ✓ Step ${i + 1} done",
                        "OK — ${names[i]}. Tap OK to return to setup, " +
                            "step ${i + 2} is ready.",
                        SetupActivity::class.java, autoCancel = true,
                        fullScreen = true)
                    advanced = true
                }
            }
            for (i in 0..5) {
                if (subDone[i] && !knownSub[i]) {
                    knownSub[i] = true
                    StepNotify.show(this, "OK ✓ Step 6.${i + 1} done",
                        "OK — ${subNames[i]}. Tap OK to return to setup" +
                            if (i < 5) ", step 6.${i + 2} is ready."
                            else ", all steps are done.",
                        SetupActivity::class.java, autoCancel = true,
                        fullScreen = true)
                    advanced = true
                }
            }
            if (done[5]) known[5] = true
            if (advanced) {
                val firstOpen = done.indexOfFirst { !it }
                if (firstOpen >= 0 && currentStep <= firstOpen)
                    currentStep = firstOpen
                else if (firstOpen < 0) currentStep = 5
                show()
                // The user is in the browser doing the step —
                // a notification alone left them sitting there
                if (!resumed) {
                    UiTreeService.instance?.showReturnBanner(
                        "OK ✓ Step done")
                    try {
                    startActivity(Intent(this, SetupActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    } catch (e: Exception) { /* notification remains */ }
                }
            }
        }

        // Network probes (ping / Firebase test) ride the same 3s loop
        // but at most every 9s, one at a time — quota/battery guard.
        val now = System.currentTimeMillis()
        if (netBusy || now - lastNetAt < 9000) return
        // Claim from the clipboard URL, or from the URL the
        // accessibility service read off the success dialog /
        val capturedUrl = clipScriptUrl ?: st.scriptUrl
        val connectRetryDue = capturedUrl != lastFailedUrl ||
            (connectFailCount < 3 && now >= connectRetryAt)
        if (!live && capturedUrl != null &&
            connectRetryDue &&
            done[3]) {
            lastNetAt = now
            connectUrl(capturedUrl, null, auto = true)
        } else if (live && subDone[3] && !subDone[5]) {
            // The moment the database link is captured, testing
            // starts by itself (owner's design) — no paste button,
            // no waiting for the rules sub-step. If the rules are
            val fb = clipFbUrl ?: st.fbUrl
            val fbRetryDue = subDone[4] || fb != lastFbTestUrl ||
                (fbFailCount < 3 && now >= fbRetryAt)
            if (fb != null && fbRetryDue) {
                lastNetAt = now
                testFirebase(fb, null)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("goto_step"))
            currentStep = intent.getIntExtra("goto_step", currentStep)
        show()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        StepNotify.clear(this) // tapped/arrived: OK has done its job
        if (!::body.isInitialized) return
        if (accessibilityBlocked) {
            if (UiTreeService.instance != null) recreate()
            else showAccessibilityGate()
            return
        }
        show()
    }

    /** Blocking gate: setup automation needs Accessibility. */
    private fun showAccessibilityGate() {
        body.removeAllViews()
        val p = Ui.palette(this)
        val card = Ui.card(body)
        stepHead(card, false, "Turn on UI control (Accessibility)")
        Ui.text(card, "Setup automation needs Accessibility — " +
            "it is mandatory. The app reads the browser pages " +
            "and does the safe taps itself; without " +
            "Accessibility it cannot see or tap anything, so " +
            "setup will not move and steps will not tick. " +
            "ADB or Shizuku alone cannot do this part.", 14.5f)
        Ui.primaryButton(card, "Turn on Accessibility") {
            try {
                startActivity(Intent(
                    android.provider.Settings
                        .ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) { }
        }
        Ui.ghostButton(card, "I turned it on — check again") {
            if (UiTreeService.instance != null) recreate()
            else Toast.makeText(this,
                "Accessibility is still off — turn on " +
                    "Muse Bridge in the list.",
                Toast.LENGTH_LONG).show()
        }
        Ui.text(card, "Find Muse Bridge in the Accessibility " +
            "list, turn it on, then come back here — setup " +
            "starts by itself.", 13.5f, p.textDim)
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == EmailPicker.REQ_PICK_EMAIL) {
            EmailPicker.handleResult(this, resultCode, data)
            show()
        }
    }

    private fun copy(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    /** Real cropped screenshot, marked, with a one-line caption.
     *  The picture teaches; the text only names the next screen. */
    private fun guideImage(card: LinearLayout, res: Int, caption: String) {
        val iv = ImageView(this).apply {
            setImageResource(res)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, Ui.dp(this@SetupActivity, 8), 0,
                    Ui.dp(this@SetupActivity, 4))
            }
        }
        card.addView(iv)
        Ui.text(card, caption, 13.5f, Ui.palette(this).text)
    }

    private fun stepHead(card: LinearLayout, done: Boolean, title: String) {
        val p = Ui.palette(this)
        Ui.text(card, (if (done) "●  " else "○  ") + title, 17f,
            if (done) p.success else p.text, bold = true)
    }

    private fun fmtDate(ms: Long): String =
        if (ms == 0L) "date not recorded (saved before dates were kept)"
        else java.text.SimpleDateFormat("dd MMM yyyy, h:mm a",
            java.util.Locale.US).format(java.util.Date(ms))

    /** Real waiting state (owner's design): spinning progress +
     *  "working, please wait" + how long checking has run + the
     *  last check's real result. No fake countdown. */
    private fun waitingRow(card: LinearLayout, what: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        row.addView(ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(64, 64)
        })
        if (waitStartedAt == 0L) waitStartedAt = System.currentTimeMillis()
        waitStatus = TextView(this).apply {
            textSize = 14.5f
            text = "Working — $what. Please wait…"
            setPadding(24, 0, 0, 0)
        }
        row.addView(waitStatus)
        card.addView(row)
    }

    private fun show() {
        body.removeAllViews()
        val p = Ui.palette(this)
        val email = EmailPicker.current(this)
        val st = SetupState.load(this)
        val live = Store.isSetUp(this) && st.done(SetupState.STEP_PING)
        auditLegacyTicks(st, live)

        val intro = Ui.card(body)
        Ui.text(intro, "Build your bridge in your own Google account. " +
            "The app asks for no Google permission — you do 6 small " +
            "steps in the browser — with UI control on, the " +
            "app does the safe taps itself and only stops where " +
            "your own consent is needed. Nothing is " +
            "created on anyone else's server, and re-running setup " +
            "never creates duplicates. Order: script first (steps " +
            "1-5), then Firebase (step 6). Your pair for Muse " +
            "appears only at the very end, when Firebase is ready " +
            "— before that it would be incomplete.", 14.5f)
        // Accessibility off = automation off, said plainly
        // here in setup (fix 2026-12-13), never silent.
        if (UiTreeService.instance == null) {
            Ui.text(intro, "⚠ UI control (Accessibility) is OFF — " +
                "automation will NOT run: the app cannot see " +
                "or tap the browser pages, so steps will not " +
                "tick by themselves. Turn it on to let the " +
                "app do the safe taps for you.", 14.5f, p.error,
                bold = true)
            Ui.primaryButton(intro, "Turn on UI control") {
                try {
                    startActivity(Intent(
                        android.provider.Settings
                            .ACTION_ACCESSIBILITY_SETTINGS))
                } catch (e: Exception) { }
            }
        }

        // ONE-NAME REUSE: the saved per-email record is checked
        // here and reused silently (see Config). Internal

        // ---- Step 1: pick email ----
        val c1 = Ui.card(body)
        stepHead(c1, email != null, "1 · Pick your Gmail")
        if (email == null) {
            Ui.text(c1, "Pick the Gmail you want the bridge to live " +
                "in — the same one every time. If several accounts " +
                "are listed, choose that one: every setup link then " +
                "opens under it, never another account. Only the " +
                "address is remembered. No password, no permission, " +
                "and no notification dialog yet — that is asked " +
                "later, when it means something.")
            Ui.primaryButton(c1, "Pick my Gmail") { EmailPicker.pick(this) }
            Ui.ghostButton(c1, "Type it instead") { EmailPicker.askManually(this) }
        } else {
            Ui.text(c1, email, 15f, p.text, bold = true)
            Ui.ghostButton(c1, "Use a different Gmail") { EmailPicker.pick(this) }
        }
        if (email == null) {
            finishShow(listOf(c1),
                listOf(false, false, false, false, false, false))
            return
        }

        // ---- Step 2: turn ON Apps Script API ----
        // Without this toggle Google refuses to create/open scripts
        // ("Sorry, unable to open the file at this time"), so
        val cApi = Ui.card(body)
        val apiOn = Store.get(this, Store.K_API_OFF) != "1" &&
            (st.done(SetupState.STEP_SCRIPT_API) || live)
        stepHead(cApi, apiOn, "2 · Turn ON Apps Script API")
        if (apiOn) {
            Ui.text(cApi, "Done — Google will let the bridge script " +
                "open and deploy under $email. (" +
                HealthCheck.item(this, HealthCheck.API).reason + ")")
            Ui.ghostButton(cApi, "Open the setting again") {
                Store.put(this, Store.K_API_AWAIT,
                    System.currentTimeMillis().toString())
                EmailPicker.open(this,
                    "https://script.google.com/home/usersettings")
            }
        } else {
            Ui.text(cApi, "Google keeps this OFF by default, and with " +
                "it OFF the bridge script cannot be created or opened " +
                "at all. Turn it ON once — it stays ON for your account:")
            val apiSteps = listOf(
                "Tap the button below — the settings page opens under $email.",
                "Find the toggle labelled “Google Apps Script API”.",
                "Tap the toggle so it turns ON (blue). Nothing else to save.",
                "The app watches by itself — when the page says " +
                    "On, step 2 ticks and the app brings you back " +
                    "here on step 3 by itself. The check button " +
                    "below only ticks after the app has seen On."
            )
            apiSteps.forEachIndexed { i, t ->
                Ui.text(cApi, "${i + 1}.  $t", 14.5f, p.text)
            }
            guideImage(cApi, R.drawable.guide_api,
                "① This row must say “On” — tap it if it says Off. " +
                "Then come back here.")
            Ui.primaryButton(cApi, "Open Apps Script settings") {
                Store.put(this, Store.K_API_AWAIT,
                    System.currentTimeMillis().toString())
                EmailPicker.open(this,
                    "https://script.google.com/home/usersettings")
            }
            if (UiTreeService.instance == null) Ui.text(cApi,
                "Note: checking needs UI control (Accessibility) " +
                    "on — without it the app cannot see the page, " +
                    "so this step cannot be ticked.", 13.5f, p.textDim)
            Ui.ghostButton(cApi, "Check — I turned it ON ✓") {
                verifyManual(SetupState.STEP_SCRIPT_API,
                    "the app has not seen “Google Apps Script " +
                        "API: On” yet.") {
                    Store.put(this, Store.K_API_AWAIT,
                        System.currentTimeMillis().toString())
                    EmailPicker.open(this,
                        "https://script.google.com/home/usersettings")
                }
            }
        }

        // ---- Step 3: standalone script project ----
        // Bound scripts (Extensions -> Apps Script) fail on phones
        // with several Google accounts, so the bridge is a standalone
        val cScript = Ui.card(body)
        val scriptDone = st.done(SetupState.STEP_SCRIPT) || live
        stepHead(cScript, scriptDone, "3 · Create the bridge script")
        if (scriptDone) {
            Ui.text(cScript, "Done — your bridge script project " +
                "exists under $email. Setup will not make another.")
            Ui.ghostButton(cScript, "Copy bridge code again") {
                copy("Muse Bridge script", ScriptSource.CODE_GS)
            }
        } else {
            if (st.scriptUrl != null) {
                Ui.text(cScript, "⚠ A deployment link is already " +
                    "saved for this Gmail, so your bridge project " +
                    "already exists. Open that existing " +
                    "\"Muse Bridge\" project — do NOT create a " +
                    "new one. Creating another would make a " +
                    "duplicate.", 15f, p.error, bold = true)
                guideImage(cScript, R.drawable.guide_project,
                    "① Open your existing \"Muse Bridge\" project " +
                    "row — never \"New project\" when this row " +
                    "is already there.")
            }
            Ui.text(cScript, "⚠ If a " +
                "\"${Config.SCRIPT_PROJECT_NAME}\" project already " +
                "exists in your account, do NOT tap the copy " +
                "button — a second copy is a duplicate. Open your " +
                "existing project instead (fallback below). Only " +
                "make a copy if there is none at all.",
                15f, p.error, bold = true)
            Ui.text(cScript, "One tap makes your own copy of the " +
                "bridge script in your account — the code comes " +
                "with it, nothing to paste:")
            val scriptSteps = listOf(
                "Tap “Make a copy in my account” below — " +
                "the app first checks your file list " +
                "under $email: if \"Muse Bridge\" is " +
                "already there it opens that instead of " +
                "copying again. If Google asks you to " +
                "sign in, sign in as $email.",
                "Google makes your copy. If a name box " +
                "appears, name it exactly " +
                "“${Config.SCRIPT_PROJECT_NAME}”. If " +
                "“unable to open the file” appears, do " +
                "nothing — your copy was still made, and " +
                "the app finds it by itself. Never tap " +
                "copy again; that would make a duplicate.",
                "Your own copy opens with the bridge code " +
                "already inside. Nothing to paste, nothing to save.",
                "Stay on your copy's editor a moment — once " +
                "its name is exactly \"Muse Bridge\", the " +
                "app ticks step 3 by " +
                "itself. The check button below only ticks " +
                "after the app has seen your copy."
            )
            scriptSteps.forEachIndexed { i, t ->
                Ui.text(cScript, "${i + 1}.  $t", 14.5f, p.text)
            }
            Ui.primaryButton(cScript, "Make a copy in my account") {
                // Before copying, check the file list
                // (owner, 2026-12-13): open script home
                // under the picked Gmail first. The
                Store.put(this, Store.K_COPY_CHECK,
                    System.currentTimeMillis().toString())
                EmailPicker.open(this,
                    "https://script.google.com/home")
            }
            Ui.ghostButton(cScript, "Check — I made my copy ✓") {
                verifyManual(SetupState.STEP_SCRIPT,
                    "the app has not seen your own \"Muse " +
                        "Bridge\" project yet. Open your " +
                        "\"${Config.SCRIPT_PROJECT_NAME}\" project " +
                        "so its name is on screen.") {
                    EmailPicker.open(this,
                        "https://script.google.com/home")
                }
            }
            // Fallback only: the old copy-paste path, with its
            // guide pictures (they show the paste screens, so
            Ui.text(cScript, "Only if the copy button fails: " +
                "copy the code and paste it yourself instead. " +
                "Tap “Copy bridge code”, then “Open Apps " +
                "Script”. If \"${Config.SCRIPT_PROJECT_NAME}\" " +
                "is already listed, open THAT one — never “New " +
                "project”. Only if there is none: tap “New " +
                "project”, rename it to exactly " +
                "“${Config.SCRIPT_PROJECT_NAME}”, delete the " +
                "sample code, paste the bridge code, tap save, " +
                "stay on the editor — the app sees the code " +
                "and ticks step 3 by itself.",
                13.5f, p.textDim)
            Ui.ghostButton(cScript, "Copy bridge code") {
                copy("Muse Bridge script", ScriptSource.CODE_GS)
            }
            Ui.ghostButton(cScript, "Open Apps Script") {
                EmailPicker.open(this, "https://script.google.com/home")
            }
            guideImage(cScript, R.drawable.guide_copy_code,
                "① Copy bridge code, then ② Open Apps Script — " +
                "the next screen looks like the picture below.")
            guideImage(cScript, R.drawable.guide_new_project,
                "① Tap “New project” (menu ☰ first if you do not " +
                "see it). The editor opens next.")
            guideImage(cScript, R.drawable.guide_editor,
                "⚠ Do NOT tap inside the code text — the writing " +
                "zooms big. Tap OUTSIDE the text (green ✓ area), " +
                "then select all + paste with the keyboard, so it " +
                "stays small. If it did zoom big: pinch with two " +
                "fingers just below the URL bar to zoom back out. " +
                "Save, then come back here.")
        }

        // ---- Step 4: deploy guide ----
        val c3 = Ui.card(body)
        val deployDone = st.done(SetupState.STEP_DEPLOYED) || live
        stepHead(c3, deployDone, "4 · Deploy the bridge (one manual step)")
        if (live) {
            Ui.text(c3, "Done — the bridge is deployed and answering.")
        } else {
            deployGuide(c3)
            waitingRow(c3, "watching for your deployment link")
        }

        // ---- Step 4: paste URL ----
        val c4 = Ui.card(body)
        stepHead(c4, live, "5 · Connect the bridge")
        if (live) {
            bridgeLiveCard(c4)
        } else {
            Ui.text(c4, "After Deploy, Google shows a Web app URL " +
                "ending in /exec. Copy it, come back, paste it here — " +
                "the app claims the bridge, makes your Muse token " +
                "and proves it answers.")
            val clipUrl = BridgeClient.cleanScriptUrl(clipboardText())
            if (clipUrl != null) {
                Ui.text(c4, "✓ Deployment link copied — captured " +
                    "automatically. Connecting…", 14.5f, p.success,
                    bold = true)
            }
            val input = EditText(this).apply {
                hint = "https://script.google.com/macros/s/…/exec"
                textSize = 13f
                // Never wipe what the user pasted, even after an
                // error — re-pasting is the trap we remove.
                val keep = lastEnteredUrl ?: clipUrl
                if (keep != null) setText(keep)
            }
            c4.addView(input)
            lastConnectError?.let { err ->
                Ui.text(c4, "✕ $err", 14.5f, p.error, bold = true)
            }
            Ui.ghostButton(c4, "Paste from clipboard") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                    as ClipboardManager
                val text = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                if (text.isEmpty()) Toast.makeText(this,
                    "Clipboard is empty — copy the URL in the browser first.",
                    Toast.LENGTH_LONG).show()
                else input.setText(text.trim())
            }
            if (recoverUrl != null) {
                Ui.primaryButton(c4, "Recover my existing setup") {
                    Ui.dialog(this, "Recover existing setup?",
                        "The same Sheet and the same link are " +
                            "reused, with a fresh token. The old " +
                            "pair stops working — hand Muse the " +
                            "new pair afterwards. Nothing new is " +
                            "created.",
                        "Recover", { recoverExisting() },
                        "Cancel", null)
                }
            }
            waitingRow(c4, "checking the link, claiming the " +
                "bridge and testing ping")
            val status = Ui.text(c4, "", 14.5f)
            val connectBtn = Ui.primaryButton(c4, "Connect & test") {
                connectUrl(input.text.toString(), status)
            }
            bindLinkButton(input, connectBtn) {
                BridgeClient.cleanScriptUrl(it) != null
            }
        }

        // ---- Step 6: Firebase, sub-steps 6.1-6.6 ----
        val cFast: LinearLayout
        if (live) {
            val before = body.childCount
            firebaseCard()
            cFast = body.getChildAt(before) as LinearLayout
        } else {
            cFast = Ui.card(body)
            stepHead(cFast, false, "6 · Firebase")
            Ui.text(cFast, "Locked until the bridge is live (step 5). " +
                "Then Firebase is taught one small sub-step at a time: " +
                "6.1 console, 6.2 project, 6.3 database, 6.4 link, " +
                "6.5 rules, 6.6 test.")
        }
        finishShow(listOf(c1, cApi, cScript, c3, c4, cFast),
            listOf(true, apiOn, scriptDone, deployDone, live,
                st.done(SetupState.STEP_FIREBASE)))
    }

    /** Wizard frame (owner's design): all step numbers on top, the
     *  current one highlighted, finished ones ticked; only the
     *  current step on screen; Back bottom-left, Next bottom-right;
     *  Next stays disabled until this step is complete, with the
     *  reason shown. Sequential: 1 -> 2 -> 3, no confusion. */
    private fun finishShow(cards: List<LinearLayout>, done: List<Boolean>) {
        val p = Ui.palette(this)
        val total = 6
        if (currentStep < 0)
            currentStep = done.indexOfFirst { !it }.let { if (it < 0) 5 else it }
        currentStep = currentStep.coerceIn(0, total - 1)
        // Never jump past an unfinished step.
        val firstOpen = done.indexOfFirst { !it }
        if (firstOpen >= 0 && currentStep > firstOpen) currentStep = firstOpen

        // Indicator row: 1 2 3 4 5 6, current highlighted.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(this@SetupActivity, 4), 0,
                Ui.dp(this@SetupActivity, 12))
        }
        for (i in 0 until total) {
            val tv = TextView(this).apply {
                text = if (done[i] && i != currentStep) "✓" else "${i + 1}"
                textSize = 16f
                gravity = Gravity.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                val size = Ui.dp(this@SetupActivity, 42)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    setMargins(Ui.dp(this@SetupActivity, 5), 0,
                        Ui.dp(this@SetupActivity, 5), 0)
                }
                background = Ui.rounded(this@SetupActivity,
                    when {
                        i == currentStep -> p.accent
                        done[i] -> p.success
                        else -> p.surface
                    }, 21,
                    if (i == currentStep || done[i]) null else p.surfaceStroke)
                setTextColor(
                    if (i == currentStep || done[i]) p.onAccent else p.textDim)
                if (done[i] && i < currentStep) setOnClickListener {
                    currentStep = i; show()
                }
            }
            row.addView(tv)
        }
        body.addView(row, 1) // after intro

        // Only the current step's card is visible.
        cards.forEachIndexed { i, c ->
            c.visibility = if (i == currentStep)
                android.view.View.VISIBLE else android.view.View.GONE
        }
        if (cards.size < total) { /* email not picked yet: step 1 only */ }

        val reasons = listOf(
            "Pick your Gmail first — then Next opens.",
            "Turn the API ON — the app sees “On” and Next opens by itself.",
            "Make your copy — the app sees it and Next opens by itself.",
            "Deploy and copy the /exec link — then Next opens.",
            "Paste the URL and connect — then Next opens.",
            "Finish the Firebase sub-steps 6.1-6.6 — then Finish opens.")
        val complete = done[currentStep]
        if (!complete) Ui.text(body, "🔒 " + reasons[currentStep], 14f, p.text)
            .apply { gravity = Gravity.CENTER }

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(this@SetupActivity, 10), 0,
                Ui.dp(this@SetupActivity, 16))
        }
        // Back/Next in the app's own button language (Ui.ghostButton /
        // Ui.primaryButton): same corner, type, colours. Next is the
        val back = android.widget.Button(this).apply {
            text = "← Back"
            isAllCaps = false
            textSize = 14f
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            isEnabled = currentStep > 0
            if (isEnabled) {
                setTextColor(p.accent)
                background = Ui.rounded(this@SetupActivity,
                    android.graphics.Color.TRANSPARENT, 14, p.accent)
            } else {
                setTextColor(p.textDim)
                background = Ui.rounded(this@SetupActivity,
                    p.surface, 14, p.surfaceStroke)
            }
            layoutParams = LinearLayout.LayoutParams(0,
                Ui.dp(this@SetupActivity, 54), 1f)
            setOnClickListener { currentStep--; show() }
        }
        val spacer = android.view.View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                Ui.dp(this@SetupActivity, 16), 1)
        }
        val next = android.widget.Button(this).apply {
            text = if (currentStep == total - 1) "Finish ✓"
                   else "Next →"
            isAllCaps = false
            textSize = 15f
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            isEnabled = complete
            if (complete) {
                setTextColor(p.onAccent)
                background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(p.accentDeep, p.accent)
                ).apply { cornerRadius = Ui.dp(this@SetupActivity, 14).toFloat() }
                elevation = Ui.dp(this@SetupActivity, 4).toFloat()
            } else {
                setTextColor(p.textDim)
                background = Ui.rounded(this@SetupActivity,
                    p.surface, 14, p.surfaceStroke)
            }
            layoutParams = LinearLayout.LayoutParams(0,
                Ui.dp(this@SetupActivity, 54), 1f)
            setOnClickListener {
                if (currentStep == total - 1) finish()
                else { currentStep++; show() }
            }
        }
        nav.addView(back); nav.addView(spacer); nav.addView(next)
        body.addView(nav)
        Ui.ghostButton(body, "Back to home") { finish() }
    }

    /** Step-by-step deploy guide. Annotated screenshots slot in here
     *  (guide_deploy_* drawables) when captured on a real account. */
    private fun deployGuide(card: LinearLayout) {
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

    private fun connectUrl(raw: String, status: TextView?,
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
        lastCheckText = "claim + ping running now"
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
            val result = BridgeClient.claimAndCheck(url, token)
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
                        connectFailCount = 0
                        val s2 = SetupState.load(this)
                        s2.mark(SetupState.STEP_SCRIPT)
                        s2.mark(SetupState.STEP_SCRIPT_API)
                        s2.mark(SetupState.STEP_DEPLOYED)
                        s2.mark(SetupState.STEP_PING)
                        SetupState.save(this, s2)
                        BridgeClient.touchToken(this)
                        BridgeLog.add(this, "Bridge live via guided setup")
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
    private fun recoverExisting() {
        val url = recoverUrl ?: lastEnteredUrl
            ?.let { BridgeClient.cleanScriptUrl(it) } ?: return
        if (netBusy) return
        netBusy = true
        lastCheckText = "recovering your existing setup…"
        thread {
            val st = SetupState.load(this)
            val token = st.museToken ?: BridgeClient.newToken().also {
                st.museToken = it; st.scriptUrl = url
                SetupState.save(this, st)
            }
            val result = try {
                val res = BridgeClient.claimRecover(url, token)
                if (res.optBoolean("ok"))
                    BridgeClient.checkBridge(url, token)
                else BridgeClient.PingResult(
                    BridgeClient.PingState.WRONG_URL,
                    "Recover refused: " +
                        res.optString("error", "unknown") +
                        ". If the script code is old, paste the " +
                        "new bridge code (step 3) and deploy a New " +
                        "version on the same deployment, then tap " +
                        "Recover again.")
            } catch (e: Exception) {
                BridgeClient.PingResult(
                    BridgeClient.PingState.UNREACHABLE,
                    e.message ?: "Network error.")
            }
            netBusy = false
            runOnUiThread {
                if (result.state == BridgeClient.PingState.LIVE) {
                    recoverUrl = null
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
                    show()
                } else reportConnectError(url, result.detail)
            }
        }
    }

    /** Step 5 error, told plainly: shown on the step card and as a
     *  notification (once per error), with what to do next. The
     *  same link is not retried automatically until it changes or
     *  the user taps Connect & test — no silent loop, no quota burn. */
    private fun reportConnectError(url: String, detail: String) {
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
    private fun bindLinkButton(input: EditText, button: Button,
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
    private fun bridgeLiveCard(card: LinearLayout) {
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
    private fun pairCard(card: LinearLayout) {
        val p = Ui.palette(this)
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        Ui.text(card, "Setup complete ✓", 17f, p.success, bold = true)
            .apply { gravity = Gravity.CENTER }
        Ui.text(card, "Bridge live and Firebase ready. Now hand " +
            "this pair to Muse — it is the only key to your " +
            "bridge. It also stays in Connect Muse, always.", 14f)
            .apply { gravity = Gravity.CENTER }
        Ui.label(card, "Bridge URL")
        Ui.text(card, url, 13f, p.text)
        Ui.ghostButton(card, "Copy URL") { copy("Bridge URL", url) }
        Ui.label(card, "Muse token")
        Ui.text(card, token, 13f, p.text)
        Ui.ghostButton(card, "Copy token") { copy("Muse token", token) }
        Ui.text(card, "Give Muse BOTH of these — one alone is " +
            "not enough, setup stays incomplete without the " +
            "other:", 15f, p.text, bold = true)
        Ui.text(card, "1 · Download the setup package (zip) and " +
            "send the file to Muse — it carries the rules, " +
            "skill and helpers Muse needs to set itself up.",
            14.5f, p.text)
        Ui.ghostButton(card, "Download setup package for Muse") {
            SetupPackage.download(this)
        }
        Ui.text(card, "2 · Copy the message below and paste it " +
            "to Muse with the zip.", 14.5f, p.text)
        Ui.primaryButton(card, "Copy message for Muse") {
            copy("Muse Bridge pair", BridgeClient.pairMessage(this))
        }
    }

    /** Step 6: Firebase, taught as sub-steps 6.1-6.6 inside the
     *  main wizard (owner's design). One job per screen, small
     *  progress numbers on top, 3s auto-check + OK notification +
     *  auto-advance per sub-step. One-Name Reuse: the project is
     *  always "muse-bridge"; an existing one is opened, never a
     *  second one created. Saved per email. */
    private fun firebaseCard() {
        val p = Ui.palette(this)
        val st = SetupState.load(this)
        val card = Ui.card(body)
        val subKeys = listOf(SetupState.STEP_FB_CONSOLE,
            SetupState.STEP_FB_PROJECT, SetupState.STEP_FB_DATABASE,
            SetupState.STEP_FB_URL, SetupState.STEP_FB_RULES,
            SetupState.STEP_FIREBASE)
        val subDone = subKeys.map { st.done(it) }
        val allDone = subDone[5]
        stepHead(card, allDone, "6 · Firebase")
        dupWarning?.let { Ui.text(card, "⚠ $it", 14.5f, p.error) }

        // Sub-step progress: 6.1 6.2 ... 6.6, current highlighted,
        // finished ticked — same language as the main wizard.
        val firstOpen = subDone.indexOfFirst { !it }
        val current = if (firstOpen < 0) 5 else firstOpen
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, Ui.dp(this@SetupActivity, 6), 0,
                Ui.dp(this@SetupActivity, 10))
        }
        for (i in 0..5) {
            val tv = TextView(this).apply {
                text = if (subDone[i] && i != current) "✓" else "6.${i + 1}"
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(
                    Ui.dp(this@SetupActivity, 52),
                    Ui.dp(this@SetupActivity, 36)).apply {
                    setMargins(Ui.dp(this@SetupActivity, 3), 0,
                        Ui.dp(this@SetupActivity, 3), 0)
                }
                background = Ui.rounded(this@SetupActivity,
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
                    Ui.primaryButton(card, "Open your project list") {
                        openConsole()
                    }
                    Ui.ghostButton(card,
                        "No project card? Create a new project") {
                        openConsole(BridgeClient.FB_CREATE_PROJECT)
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
    private fun testFirebase(fb: String, status: TextView?,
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
                    val u = java.net.URL("$fb/s/$space/selftest.json")
                    val c = u.openConnection() as java.net.HttpURLConnection
                    c.requestMethod = "PUT"; c.doOutput = true
                    c.connectTimeout = 8000; c.readTimeout = 8000
                    c.outputStream.use { it.write("\"ok\"".toByteArray()) }
                    httpCode = c.responseCode
                    val good = httpCode in 200..299
                    if (good) {
                        val d = java.net.URL("$fb/s/$space/selftest.json")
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
                                    Store.get(this, Store.K_SCRIPT_URL) ?: "",
                                    token, "set_info",
                                    org.json.JSONObject()
                                        .put("key", "fb_url").put("value", fb))
                            } catch (e: Exception) { /* retry on resume */ }
                        }
                        show()
                    } else {
                        // Definitive refusal (401/403) un-ticks
                        // 6.5/6.6 (plan step 6); a network failure
                        // does not — offline is not broken.
                        if (httpCode == 401 || httpCode == 403) {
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
}
