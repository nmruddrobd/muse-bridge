package com.musebridge.muse_bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/** UI tree phone control (v0.8.0): compact snapshot of the current
 *  screen, tap/set-text/scroll by node index. Tree is never logged
 *  or stored; Bridge OFF disables it (kill switch). */
class UiTreeService : AccessibilityService() {

    companion object {
        @Volatile var instance: UiTreeService? = null
        @Volatile var lastSnapshotId: String = ""
        @Volatile var lastNodes: List<Node> = emptyList()
        @Volatile var lastLines: Set<String> = emptySet()
        @Volatile var lastEventAt: Long = 0
    }

    data class Node(
        val index: Int, val text: String, val cls: String,
        val cx: Int, val cy: Int, val flags: String,
        val info: AccessibilityNodeInfo
    )

    override fun onServiceConnected() {
        instance = this
        apiHandler.post(apiPoll)
    }
    override fun onDestroy() {
        apiHandler.removeCallbacks(apiPoll)
        if (instance == this) instance = null
        super.onDestroy()
    }

    // Events alone can miss the On page: the scan may run while
    // it still loads, then no further event fires (live,
    // 2026-12-13). Poll every 3s, but only while step 2 is
    // actually pending — Gmail picked and API not yet ON.
    private val apiHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val apiPoll = object : Runnable {
        override fun run() {
            try {
                // Always watch while an email is picked: a
                // later switch to Off must be noticed too,
                // not only the first On (fix 2026-12-13).
                if (EmailPicker.current(this@UiTreeService) != null) {
                    detectApiOn(rootInActiveWindow
                        ?.packageName?.toString())
                    detectStep3(rootInActiveWindow
                        ?.packageName?.toString())
                }
                // Copy check expiry only: the Make-a-copy URL
                // opens solely from a fresh list check that
                // found no copy (openCopyLink), never on time
                // alone — a timer could duplicate a copy that
                // exists (plan 2026-12-13).
                val armedAt = Store.get(this@UiTreeService,
                    Store.K_COPY_CHECK)?.toLongOrNull()
                if (armedAt != null &&
                    System.currentTimeMillis() - armedAt >
                        5 * 60_000)
                    Store.remove(this@UiTreeService,
                        Store.K_COPY_CHECK)
                // Setup automation cycle (docs/AUTOMATION-LOGIC.md):
                // read screen, recognise state, one safe action.
                autoSetup()
            } catch (e: Exception) { /* keep polling */ }
            val fg = rootInActiveWindow?.packageName?.toString()
            val inBrowser = fg == "com.android.chrome" || fg == "com.chrome.beta" ||
                fg == "com.chrome.dev" || fg == "org.mozilla.firefox" ||
                fg == "com.microsoft.emmx" || fg == "com.brave.browser" ||
                fg == "com.sec.android.app.sbrowser"
            apiHandler.postDelayed(this, if (inBrowser) 1000L else 3000L)
        }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = System.currentTimeMillis()
        // A real user touch pauses setup automation; touches
        // the app itself just made are suppressed briefly.
        if (event?.eventType ==
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START &&
            System.currentTimeMillis() > suppressTouchUntil) {
            val now = System.currentTimeMillis()
            // Short pause for a stray touch; only repeated
            // touching (user really working) earns a longer
            // one, so automation still gets its turn.
            userTouchStreak =
                if (now - lastUserTouchAt < 3000)
                    userTouchStreak + 1 else 1
            touchPauseMs =
                if (userTouchStreak >= 3) 12_000 else 4_000
            lastUserTouchAt = now
        }
        detectAutostart(event?.packageName?.toString())
        detectApiOn(event?.packageName?.toString())
        detectStep3(event?.packageName?.toString())
        val et = event?.eventType
        if (et == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            et == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = System.currentTimeMillis()
            if (now - lastAutoEventAt > 600L) {
                lastAutoEventAt = now
                apiHandler.post { try { autoSetup() } catch (_: Exception) {} }
            }
        }
    }
    @Volatile private var lastAutoEventAt = 0L

    @Volatile private var lastApiScan = 0L

    /** Step 2 must tick even if the wizard activity was killed
     *  in the background (MIUI does this) — its 3s handler dies
     *  with it, so the user sat on the "On" page and nothing
     *  brought them back (owner, 2026-12-13). This service is
     *  always alive while Accessibility is on: when the Apps
     *  Script API page shows On (list row "Google Apps Script
     *  API On", or the detail page with its own "On" label and
     *  blue toggle), mark step 2, tell the user, and bring the
     *  wizard back to the front on step 3. Only while setup
     *  actually needs it: Gmail picked, step not yet done. */
    private fun detectApiOn(pkg: String?) {
        if (pkg == packageName) return
        val allowedPkgs = setOf(
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev",
            "com.google.android.gms", "com.android.settings",
            "com.miui.securitycenter", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.brave.browser", "com.sec.android.app.sbrowser"
        )
        if (pkg !in allowedPkgs) return
        val now = System.currentTimeMillis()
        if (now - lastApiScan < 800) return
        lastApiScan = now
        try {
            if (EmailPicker.current(this) == null) return
            val st = SetupState.load(this)
            val nodes = setupScreenNodes()
            if (nodes.none {
                    it.first.contains("Google Apps Script API") })
                return
            val combinedOn = nodes.any {
                Regex("""(?i)Google Apps Script API\W+On\b""")
                    .containsMatchIn(it.first) }
            val combinedOff = nodes.any {
                Regex("""(?i)Google Apps Script API\W+Off\b""")
                    .containsMatchIn(it.first) }
            // Own row only (fix 2026-12-13): another row's
            // Off must not veto this API's On. Combined
            // "…API On/Off" text wins; else the lone On/Off
            // nearest the API label is this row's state.
            val labelCy = nodes.firstOrNull {
                it.first.contains("Google Apps Script API")
            }?.second ?: 0
            val loneOn = nodes.filter {
                it.first.equals("On", true) }
                .minByOrNull { kotlin.math.abs(it.second - labelCy) }
            val loneOff = nodes.filter {
                it.first.equals("Off", true) }
                .minByOrNull { kotlin.math.abs(it.second - labelCy) }
            val loneOnNear = loneOn != null &&
                (loneOff == null ||
                    kotlin.math.abs(loneOn.second - labelCy) <=
                        kotlin.math.abs(loneOff.second - labelCy))
            val loneOffNear = loneOff != null && !loneOnNear
            val on = combinedOn || (!combinedOff && loneOnNear)
            val off = combinedOff || (!combinedOn && loneOffNear)
            // Turned OFF later (owner's question 2026-12-13):
            // the app must know and say so — step 2 un-ticks,
            // the map stops claiming all-ready, and turning it
            // back ON re-ticks and returns here by itself.
            // No auto-return on OFF: the user is on the very
            // page where they fix it.
            if (off) {
                Store.put(this, Store.K_API_SEEN_AT,
                    System.currentTimeMillis().toString())
                // Arm the return: turning it back ON on this
                // very page must tick + bring the wizard back.
                Store.put(this, Store.K_API_AWAIT,
                    System.currentTimeMillis().toString())
                if (Store.get(this, Store.K_API_OFF) != "1") {
                    Store.put(this, Store.K_API_OFF, "1")
                    st.unmark(SetupState.STEP_SCRIPT_API)
                    SetupState.save(this, st)
                    StepNotify.show(this, "⚠ Apps Script API is OFF",
                        "Step 2 needs redoing — turn the toggle " +
                            "ON (blue) on this page and the app " +
                            "will tick it and bring you back.",
                        SetupActivity::class.java, autoCancel = true)
                }
                return
            }
            if (!on) return
            val wasOff = Store.get(this, Store.K_API_OFF) == "1"
            val awaiting = Store.get(this, Store.K_API_AWAIT) != null
            // Root cause of "On but nothing happened"
            // (2026-12-13): step 2 was already ticked from
            // before, so this returned silently — no tick
            // news, no return, no next. If the wizard sent
            // the user to this page (awaiting) or it was OFF,
            // On is fresh news and must act even if ticked.
            if (st.done(SetupState.STEP_SCRIPT_API) &&
                !wasOff && !awaiting) {
                // Already ticked and the return was missed once
                // (await consumed, launch blocked): while the
                // user sits on this On page with setup still
                // incomplete, keep offering the way back —
                // banner at most once a minute, never silence.
                if (!SetupState.firebaseReady(this) &&
                    System.currentTimeMillis() - lastReturnBannerAt
                        > 60000) {
                    lastReturnBannerAt = System.currentTimeMillis()
                    showReturnBanner("OK ✓ Apps Script API is ON")
                }
                return
            }
            Store.remove(this, Store.K_API_OFF)
            Store.remove(this, Store.K_API_AWAIT)
            Store.put(this, Store.K_API_SEEN_AT,
                System.currentTimeMillis().toString())
            st.mark(SetupState.STEP_SCRIPT_API)
            SetupState.save(this, st)
            // Banner first: background launch is blocked and
            // full-screen intent only heads-up in use — the
            // overlay tap is what actually returns the user.
            // (Banner was only wired to the wizard path, not
            // this service path — why nothing appeared.)
            lastReturnBannerAt = System.currentTimeMillis()
            showReturnBanner("OK ✓ Step 2 done")
            StepNotify.show(this, "OK ✓ Step 2 done",
                "OK — Apps Script API is ON. Back to setup, " +
                    "step 3 is ready.",
                SetupActivity::class.java, autoCancel = true,
                fullScreen = true, gotoStep = 2)
            startActivity(
                android.content.Intent(this, SetupActivity::class.java)
                    .putExtra("goto_step", 2)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
        } catch (e: Exception) { /* best-effort; wizard check remains */ }
    }

    @Volatile private var lastStep3Scan = 0L

    private fun resetCopyListWait() {
        copyListFirstSeenAt = 0L; copyListStableSince = 0L
        copyListHash = 0
    }

    /** The ONLY way the Make-a-copy URL opens: after a fresh
     *  list check found neither project, once per 30s, reason
     *  logged. A broken link never re-opens it. */
    private fun openCopyLink(reason: String): Boolean {
        val now = System.currentTimeMillis()
        if (!Step3Logic.copyLinkAllowed(lastCopyLinkAt, now)) {
            BridgeLog.add(this, "Setup auto-action: copy link " +
                "held ($reason, opened <30s ago)")
            return false
        }
        lastCopyLinkAt = now
        copyHomeCheck = false; resetCopyListWait()
        Store.remove(this, Store.K_COPY_CHECK)
        suppressTouchUntil = now + 2500
        BridgeLog.add(this, "Setup auto-action: opening " +
            "Make-a-copy link ($reason)")
        return try {
            EmailPicker.open(this, Config.TEMPLATE_COPY_URL)
            true
        } catch (e: Exception) {
            BridgeLog.add(this, "Setup auto-action failed: " +
                "copy link " + (e.message
                    ?: e.javaClass.simpleName))
            false
        }
    }

    /** Step-3 tick in the always-alive service, mirroring
     *  detectApiOn: wizard killed in background must not
     *  strand proof on screen without a tick. Same proof
     *  function as the wizard (Step3Logic.proof). */
    private fun detectStep3(pkg: String?) {
        if (pkg == packageName) return
        val allowedPkgs = setOf(
            "com.android.chrome", "com.chrome.beta",
            "com.chrome.dev", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.brave.browser",
            "com.sec.android.app.sbrowser")
        if (pkg !in allowedPkgs) return
        val now = System.currentTimeMillis()
        if (now - lastStep3Scan < 800) return
        lastStep3Scan = now
        try {
            if (EmailPicker.current(this) == null) return
            val st = SetupState.load(this)
            if (st.done(SetupState.STEP_SCRIPT)) return
            val texts = setupScreenNodes().map { it.first }
            if (!Step3Logic.proof(texts, st.scriptId)) return
            st.mark(SetupState.STEP_SCRIPT)
            SetupState.save(this, st)
            copyHomeCheck = false; resetCopyListWait()
            Store.remove(this, Store.K_COPY_CHECK)
            BridgeLog.add(this,
                "Setup auto-action: step 3 proof, ticked")
            showReturnBanner("OK ✓ Step 3 done")
            StepNotify.show(this, "OK ✓ Step 3 done",
                "OK — your Muse Bridge project is ready. " +
                    "Back to setup, step 4 (Deploy) is next.",
                SetupActivity::class.java, autoCancel = true,
                fullScreen = true, gotoStep = 3)
            startActivity(
                android.content.Intent(this,
                    SetupActivity::class.java)
                    .putExtra("goto_step", 3)
                    .addFlags(
                        android.content.Intent
                            .FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent
                            .FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent
                            .FLAG_ACTIVITY_CLEAR_TOP))
        } catch (e: Exception) { /* wizard check remains */ }
    }

    @Volatile private var lastAutostartScan = 0L

    /** MIUI has no API to read the Autostart toggle, but when the
     *  user opens that settings screen this service can see the
     *  toggle itself. Only the toggle state is kept ("on"/"off");
     *  nothing else from the screen is stored or logged. */
    private fun detectAutostart(pkg: String?) {
        if (pkg != "com.miui.securitycenter" &&
            pkg != "com.android.settings") return
        val now = System.currentTimeMillis()
        if (now - lastAutostartScan < 800) return
        lastAutostartScan = now
        try {
            data class Seen(val text: String, val cy: Int,
                            val checkable: Boolean, val checked: Boolean)
            val nodes = mutableListOf<Seen>()
            val rect = Rect()
            fun walk(n: AccessibilityNodeInfo?) {
                if (n == null || nodes.size >= 400) return
                val text = (n.text?.toString()
                    ?: n.contentDescription?.toString() ?: "")
                    .replace("\n", " ").trim()
                if (!n.isPassword &&
                    (text.isNotEmpty() || n.isCheckable)) {
                    n.getBoundsInScreen(rect)
                    nodes.add(Seen(text, rect.centerY(),
                        n.isCheckable, n.isChecked))
                }
                for (i in 0 until n.childCount) walk(n.getChild(i))
            }
            walk(rootInActiveWindow)
            for (w in windows) walk(w.root)
            val screenHasAutostart = nodes.any {
                it.text.contains("autostart", ignoreCase = true) }
            if (!screenHasAutostart) return
            // The toggle on the same row as the "Autostart" label
            // (app-info screen) or the "Muse Bridge" label
            // (autostart list screen).
            val labels = nodes.filter {
                it.text.equals("Autostart", ignoreCase = true) ||
                    it.text.equals("Muse Bridge", ignoreCase = true) }
            val toggles = nodes.filter { it.checkable }
            var best: Seen? = null
            var bestDist = Int.MAX_VALUE
            for (label in labels) for (t in toggles) {
                val d = kotlin.math.abs(t.cy - label.cy)
                if (d < bestDist) { bestDist = d; best = t }
            }
            val rowPx = (80 * resources.displayMetrics.density).toInt()
            if (best != null && bestDist <= rowPx) {
                Store.put(this, Store.K_AUTOSTART_SEEN,
                    if (best.checked) "on" else "off")
                Store.put(this, Store.K_AUTOSTART_SEEN_AT,
                    System.currentTimeMillis().toString())
            }
        } catch (e: Exception) { /* detection is best-effort */ }
    }
    override fun onInterrupt() {}

    private var banner: android.view.View? = null
    @Volatile private var lastReturnBannerAt = 0L

    /** Step done while the user is in the browser: background
     *  startActivity is blocked and a full-screen intent only
     *  heads-up while the screen is in use (both live-verified
     *  2026-12-13), so the user sat on the "On" page. An
     *  accessibility overlay needs no extra permission and is
     *  unmissable: big OK banner over the browser, one tap
     *  returns to the wizard (the tap itself permits the
     *  launch). Auto-dismisses so it never traps the screen. */
    fun showReturnBanner(title: String) {
        apiHandler.post {
            try {
                hideReturnBanner()
                val wm = getSystemService(WINDOW_SERVICE)
                    as android.view.WindowManager
                val tv = android.widget.TextView(this).apply {
                    text = "$title\nTap here to return to setup →"
                    textSize = 19f
                    setTextColor(android.graphics.Color.WHITE)
                    gravity = android.view.Gravity.CENTER
                    setPadding(48, 40, 48, 40)
                    background = android.graphics.drawable
                        .GradientDrawable(
                            android.graphics.drawable.GradientDrawable
                                .Orientation.LEFT_RIGHT,
                            intArrayOf(
                                android.graphics.Color.rgb(13, 148, 136),
                                android.graphics.Color.rgb(45, 212, 191))
                        ).apply { cornerRadius = 36f }
                    setOnClickListener {
                        hideReturnBanner()
                        try {
                            startActivity(android.content.Intent(
                                this@UiTreeService,
                                SetupActivity::class.java)
                                .putExtra("goto_step", 2)
                                .addFlags(
                                    android.content.Intent
                                        .FLAG_ACTIVITY_NEW_TASK or
                                    android.content.Intent
                                        .FLAG_ACTIVITY_SINGLE_TOP or
                                    android.content.Intent
                                        .FLAG_ACTIVITY_CLEAR_TOP))
                        } catch (e: Exception) { /* notification remains */ }
                    }
                }
                val lp = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    android.view.WindowManager.LayoutParams
                        .TYPE_ACCESSIBILITY_OVERLAY,
                    android.view.WindowManager.LayoutParams
                        .FLAG_NOT_FOCUSABLE,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = android.view.Gravity.TOP
                    y = 140
                }
                wm.addView(tv, lp)
                banner = tv
                // No auto-dismiss (owner's rule): it stays
                // until tapped. It sits at the top and never
                // traps the whole screen.
            } catch (e: Exception) { /* notification remains */ }
        }
    }

    private fun hideReturnBanner() {
        try {
            banner?.let {
                (getSystemService(WINDOW_SERVICE)
                    as android.view.WindowManager).removeView(it)
            }
        } catch (e: Exception) { /* already gone */ }
        banner = null
    }

    private fun bridgeOn(): Boolean =
        Store.get(this, Store.K_BRIDGE_ON) == "1"

    /** Transient screen texts for the setup wizard's 3-second
     *  auto-check (step markers only: API toggle On, bridge code in
     *  the editor, deployment URL). Nothing is stored or logged;
     *  the wizard matches markers and discards the rest. */
    /** Package of the foreground window, or null. The setup
     *  wizard uses it to ignore markers on its own screens —
     *  its guide text names the same things it watches for. */
    fun foregroundPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (e: Exception) { null }

    fun setupScreenNodes(): List<Triple<String, Int, Boolean>> {
        val out = mutableListOf<Triple<String, Int, Boolean>>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 900) return
            val text = (n.text?.toString()
                ?: n.contentDescription?.toString() ?: "")
                .replace("\n", " ").trim()
            // Checkable nodes (the API toggle switch) often carry
            // no text at all — include them anyway, or the wizard
            // can never see the toggle is ON.
            if (!n.isPassword && (text.isNotEmpty() || n.isCheckable)) {
                n.getBoundsInScreen(rect)
                out.add(Triple(
                    if (text.isNotEmpty()) text
                    else (n.className?.toString() ?: "switch"),
                    rect.centerY(), n.isChecked))
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        try {
            // Foreground window only (fix 2026-12-13):
            // background-window text must not tick, un-tick
            // or trip gates for the screen in front.
            walk(rootInActiveWindow)
        } catch (e: Exception) { /* markers unavailable */ }
        return out
    }

    fun snapshot(): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val root = rootInActiveWindow ?: return "ERROR no active window"
        val pkg = root.packageName?.toString() ?: "?"
        val out = mutableListOf<Node>()
        val seen = mutableSetOf<String>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 240) return
            n.getBoundsInScreen(rect)
            val visible = n.isVisibleToUser && rect.width() > 0 && rect.height() > 0
            var text = (n.text?.toString() ?: n.contentDescription?.toString() ?: "")
                .replace("\n", " ").trim()
            if (n.isPassword && text.isNotEmpty()) text = "•••"
            // Privacy masking: emails, long numbers, OTP-like codes.
            text = text.replace(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+"),
                "•••@•••")
            text = text.replace(Regex("\\b\\d{6,}\\b"), "•••")
            text = text.replace(Regex("\\b\\d{4}[ -]\\d{4}[ -]\\d{4}.*"),
                "••• card")
            if (text.length > 80) text = text.substring(0, 80)
            val clickable = n.isClickable || n.isLongClickable
            if (visible && (text.isNotEmpty() || clickable || n.isEditable || n.isScrollable)) {
                val key = "$text|${rect.left},${rect.top},${rect.right},${rect.bottom}"
                if (seen.add(key)) {
                    val flags = buildString {
                        if (clickable) append("tap ")
                        if (n.isEditable) append("edit ")
                        if (n.isScrollable) append("scroll ")
                        if (n.isCheckable) append(if (n.isChecked) "checked " else "check ")
                    }.trim()
                    out.add(Node(out.size, text,
                        (n.className?.toString() ?: "").substringAfterLast('.'),
                        rect.centerX(), rect.centerY(), flags, n))
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        // All windows: dialogs, popups, keyboards live in other
        // windows — walk them too so nothing hides.
        try {
            for (w in windows) {
                val wr = w.root ?: continue
                if (wr == root) continue
                walk(wr)
            }
        } catch (e: Exception) { /* active window only */ }
        // Cap 120, clickable first if over.
        val nodes = if (out.size > 120)
            (out.filter { it.flags.contains("tap") } + out.filter { !it.flags.contains("tap") })
                .take(120).mapIndexed { i, nd -> nd.copy(index = i) }
        else out
        val body = nodes.joinToString("\n") {
            "${it.index}|${it.text}|${it.cls}|${it.cx},${it.cy}|${it.flags}"
        }
        val id = MessageDigest.getInstance("SHA-256")
            .digest(body.toByteArray()).take(3)
            .joinToString("") { "%02x".format(it) }
        lastSnapshotId = id
        lastNodes = nodes
        lastLines = body.lines().toSet()
        return "snapshot: $id  app: $pkg  nodes: ${nodes.size}\n$body"
    }

    /** Wait until accessibility events go quiet (max 1.5s), then
     *  return only changed lines vs the previous snapshot. */
    fun diffAfterSettle(): String {
        val deadline = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < deadline) {
            if (System.currentTimeMillis() - lastEventAt > 350) break
            Thread.sleep(60)
        }
        val before = lastLines
        val full = snapshot()
        if (full.startsWith("ERROR")) return full
        val header = full.lineSequence().first()
        val now = lastLines
        val added = now - before
        val removed = before - now
        val sb = StringBuilder(header)
        sb.append("\ndiff: +${added.size} -${removed.size}")
        added.forEach { sb.append("\n+ $it") }
        removed.forEach { sb.append("\n- $it") }
        return sb.toString()
    }

    /** Semantic selector: exact → partial → desc/id → fuzzy. */
    fun tapText(query: String): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        snapshot()
        val q = query.lowercase()
        val scored = lastNodes.map { nd ->
            val t = nd.text.lowercase()
            val score = when {
                t == q -> 100
                t.startsWith(q) -> 80
                t.contains(q) -> 60
                q.split(" ").all { t.contains(it) } -> 40
                else -> 0
            }
            nd to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }
        val best = scored.firstOrNull()?.first
            ?: return "ERROR not found: $query"
        if (guarded(best.text)) {
            BridgeLog.add(this, "Approval guard blocked tap_text: ${best.text}")
            return requestApproval(best.text)
        }
        var target: AccessibilityNodeInfo? = best.info
        while (target != null && !target.isClickable) target = target.parent
        val ok = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true ||
            gesture(best.cx, best.cy, 60)
        return if (ok) "OK tap_text ${best.index}|${best.text}\n" +
            diffAfterSettle() else "ERROR tap_text failed"
    }

    private fun node(index: Int, snapshotId: String): Node? {
        if (!bridgeOn()) return null
        if (snapshotId.isNotEmpty() && snapshotId != lastSnapshotId) return null
        return lastNodes.getOrNull(index)
    }

    private val guardWords = listOf(
        "pay", "send", "delete", "install", "buy", "confirm payment",
        "পাঠাও", "মুছ", "ডিলিট", "ইনস্টল", "কিন", "পেমেন্ট")
    @Volatile var guardApprovedFor: String = ""
    @Volatile var guardCode: String = ""

    /** Number-match: a 2-digit code is shown to the USER in a
     *  notification; the caller must ask the user for it. The model
     *  cannot approve itself — it never sees the code. */
    fun requestApproval(text: String): String {
        guardCode = (10..99).random().toString()
        StepNotify.show(this, "Approve this tap?",
            "\"$text\" — tell Muse this code: $guardCode")
        BridgeLog.add(this, "Approval code shown for: $text")
        return "NEEDS_APPROVAL $text — ask the user for the " +
            "2-digit code in the notification, then " +
            "approve_tap <code> $text"
    }

    fun approveWithCode(code: String, text: String): Boolean {
        if (code != guardCode || guardCode.isEmpty()) return false
        guardCode = ""
        guardApprovedFor = text
        StepNotify.clear(this)
        return true
    }

    private fun guarded(text: String): Boolean {
        val t = text.lowercase()
        if (guardWords.none { t.contains(it) }) return false
        if (guardApprovedFor == text) { guardApprovedFor = ""; return false }
        return true
    }

    fun tapNode(index: Int, snapshotId: String, longPress: Boolean): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        if (guarded(nd.text)) {
            BridgeLog.add(this, "Approval guard blocked tap: ${nd.text}")
            return requestApproval(nd.text)
        }
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK
                     else AccessibilityNodeInfo.ACTION_CLICK
        val ok = nd.info.performAction(action) ||
            gesture(nd.cx, nd.cy, if (longPress) 600 else 60)
        return if (ok) "OK ${if (longPress) "long" else "tap"} $index\n" +
            diffAfterSettle() else "ERROR tap failed"
    }

    fun setText(index: Int, snapshotId: String, text: String): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        if (nd.info.isPassword)
            return "ERROR password field — secret typing only, " +
                "plain text refused"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (nd.info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            "OK set_text $index" else "ERROR set_text failed"
    }

    fun scrollNode(index: Int, snapshotId: String, forward: Boolean): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                     else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return if (nd.info.performAction(action)) "OK scroll $index"
               else "ERROR scroll failed"
    }

    fun global(name: String): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return "ERROR unknown global"
        }
        return if (performGlobalAction(action)) "OK $name" else "ERROR $name failed"
    }

    fun gesture(x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        return if (ok) "OK swipe" else "ERROR swipe failed"
    }

    /** Two-finger pinch around (cx,cy): fingers start [from] px apart
     *  and end [to] px apart (to < from = zoom out). Owner's tip:
     *  pinch just below the URL bar to shrink a zoomed editor. */
    fun pinch(cx: Int, cy: Int, from: Int, to: Int): String {
        if (!bridgeOn()) return "ERROR bridge is OFF"
        return pinchInternal(cx, cy, from, to)
    }

    /** Pinch without the bridge-ON gate: setup automation runs
     *  before the bridge exists, so it cannot go through the
     *  gated command path. Same gesture, internal use only. */
    private fun pinchInternal(cx: Int, cy: Int, from: Int,
        to: Int): String {
        val p1 = Path().apply {
            moveTo((cx - from / 2).toFloat(), cy.toFloat())
            lineTo((cx - to / 2).toFloat(), cy.toFloat())
        }
        val p2 = Path().apply {
            moveTo((cx + from / 2).toFloat(), cy.toFloat())
            lineTo((cx + to / 2).toFloat(), cy.toFloat())
        }
        val b = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 350))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 350))
        val ok = dispatchGesture(b.build(), null, null)
        return if (ok) "OK pinch" else "ERROR pinch failed"
    }

    /* ---------------- setup automation (owner's logic,
     * 2026-12-13, docs/AUTOMATION-LOGIC.md) ----------------
     * Every 3s: read the screen, recognise the state, do at
     * most ONE safe action, then let the next cycle verify
     * the result from evidence before any tick. Consent /
     * authorize / password / Pay-Send-Delete taps are never
     * done by the app — it stops and shows the user exactly
     * where to tap. A user touch pauses automation. The
     * same action failing 3 times stops with a notice. */

    private data class ANode(val text: String, val cx: Int,
        val cy: Int, val info: AccessibilityNodeInfo,
        val className: String = "")

    /** A real switch/toggle node. Chrome web switches report
     *  checkable=false with empty text and only a content
     *  description ("Toggle allow Google Apps Script API",
     *  live 2026-12-13) — judging by isCheckable alone misses
     *  the switch and the tap lands on the "Off" label at the
     *  far side of the row, changing nothing. */
    private fun ANode.isSwitch(): Boolean =
        info.isCheckable ||
            className.contains("Switch", true) ||
            text.startsWith("Toggle", true)

    @Volatile private var lastUserTouchAt = 0L
    @Volatile private var suppressTouchUntil = 0L
    @Volatile private var userTouchStreak = 0
    @Volatile private var touchPauseMs = 4_000L
    private val autoAttempts = mutableMapOf<String, Int>()
    private val autoCooldownUntil = mutableMapOf<String, Long>()
    private val autoNotifiedAt = mutableMapOf<String, Long>()
    // Result verification for autoClick (live bug 2026-12-13):
    // Chrome web rows answer ACTION_CLICK with true yet do
    // nothing, so "click returned true" is NOT success. The
    // proof is the next cycle: if the caller still wants the
    // same action on the same node, the last tap had no
    // effect — count it as a failure and escalate to a real
    // gesture tap at the node's centre.
    private data class AutoPending(val nodeText: String,
        val screenHash: Int, val method: String, val at: Long)
    private val autoPending = mutableMapOf<String, AutoPending>()
    // Step 4 zoom-out (owner, 2026-12-13): the editor zooms
    // big during Deploy, so pinch zoom-out 3 times first.
    // Counted across cycles (one action per cycle), remembered
    // for the whole step-4 attempt, so one editor session gets
    // exactly 3 pinches, never a repeat loop.
    private var deployZoomOuts = 0
    // Step 3 (owner sequence, plan 2026-12-13): home check
    // first, Make-a-copy URL only (button never tapped),
    // broken link back home, rename, tick. State below is
    // the time-based list wait + one-URL-open guard.
    private var copyHomeCheck = false
    private var copyListFirstSeenAt = 0L
    private var copyListStableSince = 0L
    private var copyListHash = 0
    private var lastCopyLinkAt = 0L
    private var renameSetAt = 0L
    private var renameFailures = 0
    // Post-authorize rescue (owner, 2026-12-13): after the
    // permission screens Google sometimes lands on a wrong
    // link ("unable to open the file" etc.). The old rescue
    // lived in SetupActivity, whose handler sleeps while the
    // user is in Chrome — so it never fired. It lives here
    // now, in the always-alive service. Cooldown + cap stop
    // any loop; a saved /exec URL means deploy already
    // succeeded and rescue must never fire again.
    private var lastRescueAt = 0L
    private var lastRescueWaitLogAt = 0L
    private var rescueCount = 0
    // After a rescue, check Manage deployments FIRST: the
    // first attempt may already have created the deployment
    // before Google detoured to the wrong link. Its /exec
    // URL is read from there — never a duplicate deployment.
    private var checkManageFirst = false
    private var manageCycles = 0
    // Deploy menu fallback (owner case, 2026-12-13): Deploy
    // tapped but the New deployment menu did not appear.
    // Wait/re-read, pinch zoom-out once more (menu may be
    // off-screen from zoom), retry — max 3 taps, then stop
    // and tell the user exactly where it is stuck. No blind
    // taps beyond that.
    private var deployMenuTries = 0
    private var deployMenuZoomStage = false
    private var deployUnknownCycles = 0

    private fun autoNodes(): List<ANode> {
        val out = mutableListOf<ANode>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 900) return
            val text = (n.text?.toString()
                ?: n.contentDescription?.toString() ?: "")
                .replace("\n", " ").trim()
            n.getBoundsInScreen(rect)
            // Web-editor nodes (Apps Script Overview, Make a
            // copy, Deploy…) report zero bounds in Chrome —
            // live 2026-12-13 they were filtered out here, so
            // automation never saw them. Keep text nodes even
            // with zero bounds; autoClick uses ACTION_CLICK on
            // the node itself and never gestures at 0,0.
            if (!n.isPassword &&
                (text.isNotEmpty() || n.isCheckable || n.isEditable ||
                    (n.className?.toString() ?: "")
                        .contains("Switch", true)))
                out.add(ANode(text, rect.centerX(), rect.centerY(), n,
                    n.className?.toString() ?: ""))
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        try {
            // Foreground window only (fix 2026-12-13): the
            // consent gate and every marker judge the screen
            // in front, never a background window.
            walk(rootInActiveWindow)
        } catch (e: Exception) { /* markers unavailable */ }
        return out
    }

    private val consentWords = listOf("authorize", "allow",
        "consent", "agree", "accept", "unsafe", "pay", "send",
        "delete", "buy", "install", "password", "sign in",
        "পাঠাও", "মুছ", "ডিলিট", "পেমেন্ট")

    /** One safe tap. Refuses consent/guard labels outright.
     *  A tap is only counted a success when the next cycle no
     *  longer asks for the same action on the same node —
     *  ACTION_CLICK returning true proves nothing on Chrome
     *  web rows (live 2026-12-13: "api-toggle-on" logged every
     *  3s, page never changed). Same ask again within 15s =
     *  the last tap was ineffective: count a failure and
     *  escalate ACTION_CLICK -> real gesture at the centre
     *  (never at zero bounds). Three ineffective taps =
     *  60s cooldown + notice, then it retries. A different
     *  node, or the same ask after 15s, is a fresh attempt
     *  and resets the failure count. */
    private fun autoClick(key: String, node: ANode,
                          gestureFirst: Boolean = false): Boolean {
        val t = node.text.lowercase()
        if (consentWords.any { t.contains(it) }) return false
        val now = System.currentTimeMillis()
        if (now < (autoCooldownUntil[key] ?: 0L)) return false
        // Screen fingerprint: same ask on a changed screen
        // is progress (e.g. Continue on the next page), same
        // ask on the identical screen is an ineffective tap.
        val screenHash = autoNodes()
            .joinToString("|") { it.text }.hashCode()
        val pending = autoPending[key]
        val repeat = pending != null &&
            pending.nodeText.equals(node.text, true) &&
            pending.screenHash == screenHash &&
            now - pending.at < 15_000
        if (repeat) {
            // Last tap changed nothing: it was a failure,
            // however true ACTION_CLICK claimed to be.
            if (!autoFail(key, now)) return false
        } else if (pending != null) {
            // State moved on (or long ago): last tap worked.
            autoAttempts.remove(key)
            autoCooldownUntil.remove(key)
            autoNotifiedAt.remove("stuck:$key")
        }
        suppressTouchUntil = now + 2500
        // Bounds rescue: a zero-bounds web node gestures at
        // its nearest real-bounds ancestor (the row), never
        // 0,0. Gesture-first for Chrome web rows/rename taps,
        // whose ACTION_CLICK lies (step-2 lesson).
        var gx = node.cx; var gy = node.cy
        if (gx <= 0 || gy <= 0) {
            val r = Rect(); var anc = node.info.parent
            while (anc != null && (gx <= 0 || gy <= 0)) {
                anc.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    gx = r.centerX(); gy = r.centerY()
                }
                anc = anc.parent
            }
        }
        val canGesture = gx > 0 && gy > 0
        var method: String? = null
        if ((gestureFirst || repeat) && canGesture) {
            if (gesture(gx, gy, 60)) method = "gesture"
        }
        if (method == null) {
            var target: AccessibilityNodeInfo? = node.info
            while (target != null && !target.isClickable)
                target = target.parent
            if (target?.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK) == true)
                method = "click"
            else if (canGesture &&
                gesture(gx, gy, 60))
                method = "gesture"
        }
        if (method != null) {
            autoPending[key] =
                AutoPending(node.text, screenHash, method, now)
            BridgeLog.add(this,
                "Setup auto-action: $key ($method)")
            return true
        }
        autoPending.remove(key)
        autoFail(key, now)
        return false
    }

    /** Count one ineffective/failed tap. Returns false when
     *  the cooldown starts, so the caller stops this cycle. */
    private fun autoFail(key: String, now: Long): Boolean {
        val tries = (autoAttempts[key] ?: 0) + 1
        autoAttempts[key] = tries
        BridgeLog.add(this,
            "Setup auto-action ineffective: $key ($tries/3)")
        if (tries >= 3) {
            // Short cooldown, then it tries again and tells
            // the user again — never silent minutes.
            autoCooldownUntil[key] = now + 60_000
            autoAttempts[key] = 0
            autoPending.remove(key)
            autoNotify("stuck:$key", "Setup needs your hand",
                "The app could not tap \"$key\" — please tap " +
                    "it yourself. The app keeps watching, " +
                    "retries in a minute, and ticks the step " +
                    "when it sees the result.")
            return false
        }
        return true
    }

    private fun autoNotify(key: String, title: String, body: String) {
        // Throttled, not once-ever (fix 2026-12-13): a
        // second stall must tell the user again.
        val now = System.currentTimeMillis()
        if (now - (autoNotifiedAt[key] ?: 0L) < 60_000) return
        autoNotifiedAt[key] = now
        StepNotify.show(this, title, body,
            SetupActivity::class.java, autoCancel = true)
    }

    private fun autoSetup() {
        val pkg = foregroundPackage() ?: return
        if (pkg == packageName) return
        val allowedPkgs = setOf(
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev",
            "com.google.android.gms", "com.android.settings",
            "com.miui.securitycenter", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.brave.browser", "com.sec.android.app.sbrowser"
        )
        if (pkg !in allowedPkgs) return
        // User is touching the screen: automation pauses,
        // their work is never fought. Exception: the step-3
        // copy check the user just started by tapping "Make
        // a copy in my account" — that very tap must not
        // freeze the check for 20s and strand them on script
        // home (owner screenshot 2026-12-13, "No projects").
        if (System.currentTimeMillis() - lastUserTouchAt < touchPauseMs &&
            Store.get(this, Store.K_COPY_CHECK) == null)
            return
        val email = EmailPicker.current(this) ?: return
        val st = SetupState.load(this)
        val live = Store.isSetUp(this) &&
            st.done(SetupState.STEP_PING)
        // Deployment exists: step 4 is over, forget the
        // zoom-out count so a future fresh setup starts at 0.
        if (live || st.done(SetupState.STEP_DEPLOYED) ||
            st.scriptUrl != null) deployZoomOuts = 0
        if (live || st.done(SetupState.STEP_SCRIPT))
        if (live && SetupState.firebaseReady(this)) return
        val nodes = autoNodes()
        if (nodes.isEmpty()) return
        val screen = nodes.joinToString("\n") { it.text }
        // Tolerant match (fix 2026-12-13): trim/collapse
        // spaces, case-insensitive, and allow trailing
        // words/punctuation after the label — but never a
        // bare substring, so "Copy" cannot match
        // "Copy of Muse Bridge".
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

        // Definitive negative evidence (owner, 2026-12-13):
        // script home says "My Projects — No projects", so
        // the picked account has no own "Muse Bridge"
        // project. A step-3 tick then is false: take it off
        // (and forget a scriptId naming a trashed copy) so
        // the step-3 cycle below opens the copy link instead
        // of step 4 stranding the user on this page. A live
        // bridge / saved /exec URL is never broken by this.
        if (screen.contains("My Projects", true) &&
            screen.contains("No projects", true) &&
            !live && st.scriptUrl == null &&
            (st.done(SetupState.STEP_SCRIPT) ||
                st.done(SetupState.STEP_DEPLOYED) ||
                st.scriptId != null)) {
            st.unmark(SetupState.STEP_SCRIPT,
                SetupState.STEP_DEPLOYED)
            st.scriptId = null
            SetupState.save(this, st)
            copyHomeCheck = true; resetCopyListWait()
            BridgeLog.add(this,
                "Setup auto-action: No projects — false " +
                    "step-3 tick removed")
        }
        // Explicit copy check on the empty list: "No
        // projects" is the loaded, empty list — open the
        // Make-a-copy URL now, before any other gate.
        if (Store.get(this, Store.K_COPY_CHECK) != null &&
            Step3Logic.isNoProjects(screen) &&
            !live && st.scriptUrl == null &&
            !st.done(SetupState.STEP_SCRIPT)) {
            openCopyLink("empty-list")
            return
        }

        // Wrong account / account chooser: stop, user picks.
        if (screen.contains("Choose an account", true) ||
            screen.contains("Choose account", true)) {
            autoNotify("account", "Pick your Gmail",
                "Choose $email — the account picked in setup. " +
                    "The app will not choose an account for you.")
            return
        }
        // Consent screens: stop and show the exact tap.
        val consent = when {
            screen.contains("Authorize access", true) ->
                "Tap \"Authorize access\", pick $email, then Allow."
            screen.contains("hasn't verified this app", true) ||
                screen.contains("hasn’t verified this app", true) ->
                "Normal for your own script — tap " +
                    "\"Go to … project (unsafe)\"."
            screen.contains("Select what", true) &&
                screen.contains("can access", true) ->
                "Tick \"Select all\", then tap Continue."
            screen.contains("terms", true) &&
                (screen.contains("Firebase", true) ||
                    screen.contains("Google", true)) &&
                (contains("Accept") != null ||
                    contains("Agree") != null) ->
                "Read and accept the terms yourself — the app " +
                    "never accepts terms for you."
            else -> null
        }
        if (consent != null) {
            autoNotify("consent:${consent.hashCode()}",
                "Your tap is needed", consent)
            return
        }

        // Remember the user's own script ID whenever the
        // editor address bar shows it (never the template's):
        // the rescue below deep-links straight back to this
        // editor instead of stranding the user on script home.
        // Live 2026-12-13: tapping Make a copy DID create
        // the copy, but Google then opened it as
        // /accounts?authuser=2&continueUrl=...%2Fd%2F<new
        // id>%2Fedit — the /d/ shape dies "unable to open"
        // for a non-primary account, so it looked like the
        // copy icon did nothing. The new copy's ID is in
        // that encoded URL: decode %2F etc. and remember
        // it, so the rescue opens THIS copy's editor in
        // the /home/projects/ shape instead of reopening
        // the template and making a duplicate copy.
        val decodedScreen = screen
            .replace("%2F", "/", true)
            .replace("%3A", ":", true)
            .replace("%3F", "?", true)
            .replace("%3D", "=", true)
            .replace("%26", "&", true)
        (Regex("""script\.google\.com/d/([A-Za-z0-9_-]{20,})/""")
            .find(decodedScreen)?.groupValues?.get(1)
            ?: Regex(
                """script\.google\.com/(?:u/\d+/)?home/projects/([A-Za-z0-9_-]{20,})""")
                .find(decodedScreen)?.groupValues?.get(1))
            ?.takeIf { it != Config.TEMPLATE_SCRIPT_ID }
            ?.let { id ->
                if (st.scriptId != id) {
                    st.scriptId = id; SetupState.save(this, st)
                }
            }

        // Post-authorize rescue: permission done, then Google
        // lands on a wrong link. Recognise those screens and
        // take the user back ourselves — to their editor under
        // the picked Gmail (authuser), or script home if the
        // script ID is not known yet. Then the step-4 cycle
        // below restarts Deploy by itself (zoom-out x3, Deploy
        // selections); only a returning permission screen
        // stops for the user's tap. A saved /exec URL is proof
        // deploy already succeeded: never rescue, never
        // re-deploy (no duplicate deployment).
        val deployPending = !live &&
            st.done(SetupState.STEP_SCRIPT) &&
            !st.done(SetupState.STEP_DEPLOYED) &&
            st.scriptUrl == null
        // Explicit copy check (user tapped the step-3
        // button) runs even if the step-2 tick is missing:
        // gating on it stranded the user on "No projects"
        // when the API tick had been removed (2026-12-13).
        val copyCheckArmed =
            Store.get(this, Store.K_COPY_CHECK) != null
        val copyPending = !live &&
            (st.done(SetupState.STEP_SCRIPT_API) ||
                copyCheckArmed) &&
            !st.done(SetupState.STEP_SCRIPT) &&
            st.scriptUrl == null
        if (deployPending || copyPending) {
            val wrongLink = listOf(
                "unable to open the file",
                "unable to open file",
                "sorry, unable to open",
                "can't open this file",
                "cannot open this file",
                "you need access",
                "request access",
                "this file does not exist",
                "file not found").any {
                screen.contains(it, true) }
            if (wrongLink) {
                val now = System.currentTimeMillis()
                if (now - lastRescueAt < 20_000) {
                    if (now - lastRescueWaitLogAt > 20_000) {
                        lastRescueWaitLogAt = now
                        BridgeLog.add(this, "Setup auto-action: " +
                            "wrong link, waiting out rescue " +
                            "cooldown before returning home")
                    }
                    return
                }
                if (rescueCount >= 3) {
                    autoNotify("rescue-stuck",
                        "Setup needs your hand",
                        "Google keeps landing on the wrong " +
                            "link. Open your \\\"Muse Bridge\\\" " +
                            "project under $email and tap " +
                            "Deploy — the app keeps watching " +
                            "and takes over from there.")
                    return
                }
                lastRescueAt = now; rescueCount++
                deployZoomOuts = 0 // fresh editor: zoom again
                checkManageFirst = true; manageCycles = 0
                deployMenuTries = 0; deployMenuZoomStage = false
                deployUnknownCycles = 0
                suppressTouchUntil = now + 2500
                autoNotify("rescue:$rescueCount",
                    "Taking you back",
                    if (copyPending)
                        "That wrong link is harmless — your " +
                            "copy may already be made. The " +
                            "app checks for it under $email " +
                            "instead of copying again."
                    else
                        "That wrong link is harmless — opening " +
                            "your bridge project under $email. " +
                            "The app restarts Deploy by itself; " +
                            "no duplicate is created.")
                BridgeLog.add(this,
                    "Setup auto-action: post-authorize " +
                        "rescue $rescueCount")
                try {
                    if (copyPending && st.scriptId == null) {
                        // Step 3 wrong link: the copy may
                        // already exist (owner, 2026-12-13 —
                        // live, it did). Do NOT copy again.
                        // Check script home under the picked
                        // Gmail for "Copy of Muse Bridge" /
                        // "Muse Bridge" first; step 3 below
                        // opens it, or only then retries the
                        // direct copy link.
                        copyHomeCheck = true; resetCopyListWait()
                        EmailPicker.open(this,
                            "https://script.google.com/home")
                    } else {
                        // A copy ID is known (Make a copy made
                        // it, then Google's /d/ redirect died):
                        // open THAT copy's editor — never the
                        // template again, or every rescue would
                        // create another duplicate copy.
                        val target = st.scriptId?.let {
                            "https://script.google.com/home/" +
                                "projects/$it/edit"
                        } ?: "https://script.google.com/home"
                        EmailPicker.open(this, target)
                    }
                } catch (e: Exception) {
                    /* notification still tells them */
                }
                return
            }
        } else {
            rescueCount = 0
        }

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

        // Step 3 — owner sequence (plan 2026-12-13): home
        // check first; neither project there -> Make-a-copy
        // URL only (button never searched/tapped, no
        // Overview/icon); broken link -> back home (rescue
        // above); rename in list/editor; tick on name proof
        // (service detectStep3 + wizard, same function).
        if (!live &&
            (st.done(SetupState.STEP_SCRIPT_API) ||
                copyCheckArmed) &&
            !st.done(SetupState.STEP_SCRIPT) &&
            st.scriptUrl == null) {
            val onTemplate =
                screen.contains(Config.TEMPLATE_SCRIPT_ID)
            // Signed-in popup: dismiss only when it names the
            // picked Gmail. Web dialog -> gesture-first.
            if (screen.contains("currently signed in as", true) &&
                screen.contains(email, true)) {
                exact("OK")?.let {
                    autoClick("signed-in-ok", it,
                        gestureFirst = true); return
                }
            }
            // Rename: field recognised by its dialog, set-text
            // verified next cycle before confirm. Never on
            // the template; "Copy of ..." never ticks.
            val confirm = exact("Rename") ?: exact("OK")
            val nameField = nodes.firstOrNull {
                Step3Logic.isRenameField(it.text,
                    it.info.isEditable && !it.info.isPassword,
                    confirm != null) }
            if (!onTemplate && nameField != null) {
                if (nameField.text.equals(
                        Config.SCRIPT_PROJECT_NAME, true)) {
                    renameSetAt = 0L; renameFailures = 0
                    if (confirm != null) {
                        autoClick("rename-confirm", confirm,
                            gestureFirst = true); return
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
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo
                                    .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                Config.SCRIPT_PROJECT_NAME)
                        }
                        if (nameField.info.performAction(
                                AccessibilityNodeInfo
                                    .ACTION_SET_TEXT, args)) {
                            renameSetAt = now
                            BridgeLog.add(this,
                                "Setup auto-action: rename " +
                                    "set-text, verifying")
                            return
                        }
                        renameFailures++
                        autoClick("rename-field", nameField,
                            gestureFirst = true); return
                    }
                    return // verifying: wait for next cycle
                }
            }
            // No dialog yet: tap the copy's name to open
            // rename (gesture-first web row). Stuck rename
            // never freezes the list check below.
            if (!onTemplate && nameField == null &&
                screen.contains(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}") &&
                !screen.contains("My Projects", true)) {
                val nameNode = exact(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}")
                    ?: nodes.firstOrNull {
                        it.text.contains(
                            "Copy of " +
                                Config.SCRIPT_PROJECT_NAME,
                            true) && it.text.length < 60 }
                if (nameNode != null) {
                    autoClick("rename-copy", nameNode,
                        gestureFirst = true); return
                }
                autoNotify("rename-stuck",
                    "Rename needs your hand",
                    "Your copy is still named \"Copy of " +
                        "Muse Bridge\". Tap the project " +
                        "name in the editor and rename it " +
                        "to exactly \"Muse Bridge\" — " +
                        "step 3 ticks only after that.")
            }
            // Home list check (owner sequence step 1/4):
            // real project first, copy second — both listed
            // must not stall. Opening a row is gesture-first.
            if ((screen.contains("New project", true) ||
                    screen.contains("My Projects", true)) &&
                !screen.contains("doPost")) {
                val row = exact(Config.SCRIPT_PROJECT_NAME)
                    ?: nodes.firstOrNull {
                        it.text.startsWith(
                            "${Config.SCRIPT_PROJECT_NAME} -",
                            true) }
                    ?: nodes.firstOrNull {
                        it.text.startsWith(
                            "Copy of " +
                                Config.SCRIPT_PROJECT_NAME,
                            true) }
                if (row != null) {
                    copyHomeCheck = false; resetCopyListWait()
                    Store.remove(this, Store.K_COPY_CHECK)
                    autoClick("open-existing-project", row,
                        gestureFirst = true); return
                }
                if (copyHomeCheck || copyCheckArmed) {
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
            // Hold the cycle only on step-3 screens; other
            // screens fall through to later steps. A
            // "Make a copy" button on screen is ignored.
            if (onTemplate ||
                screen.contains("My Projects", true) ||
                screen.contains("New project", true) ||
                screen.contains(
                    "Copy of ${Config.SCRIPT_PROJECT_NAME}"))
                return
        }

        // Step 4: deploy selections. Consent stops above.
        if (!live && st.done(SetupState.STEP_SCRIPT) &&
            !st.done(SetupState.STEP_DEPLOYED) &&
            st.scriptUrl == null) {
            // Owner's rule (2026-12-13): entering the editor
            // for Deploy zooms the text big, so zoom OUT
            // first — two-finger pinch just below the URL bar,
            // 3 times, before looking for the Deploy button.
            // One pinch per cycle; the count is remembered
            // for the whole step-4 attempt (deploy dialog and
            // back included), so the same editor session is
            // never pinched again. It resets only once the
            // deployment exists (below, outside this block).
            // Editor = project name + Deploy button (or
            // code/Overview markers). Code markers alone
            // must not gate Deploy (fix 2026-12-13: zoom
            // hides code nodes, name+Deploy still show).
            val inEditor = screen.contains(
                Config.SCRIPT_PROJECT_NAME) &&
                (exact("Deploy") != null ||
                    screen.contains("doPost") ||
                    screen.contains("BRIDGE_VERSION") ||
                    screen.contains("Project Details", true)) &&
                exact("New deployment") == null &&
                !screen.contains("Select type", true) &&
                !screen.contains("Who has access", true)
            if (inEditor && deployZoomOuts < 3) {
                val dm = resources.displayMetrics
                suppressTouchUntil =
                    System.currentTimeMillis() + 2500
                val r = pinchInternal(dm.widthPixels / 2,
                    (110 * dm.density).toInt(),
                    (230 * dm.density).toInt(),
                    (70 * dm.density).toInt())
                if (r.startsWith("OK")) {
                    deployZoomOuts++
                    BridgeLog.add(this,
                        "Setup auto-action: deploy zoom-out " +
                            "$deployZoomOuts/3")
                } else {
                    // Pinch refused: do not loop on it —
                    // count it done and move on to Deploy.
                    deployZoomOuts = 3
                }
                return
            }
            // Web link, path 1+2: read the /exec URL straight
            // from the screen (success dialog on the second
            // Deploy, or the Manage deployments list) and save
            // it ourselves — clipboard is only a backup, since
            // it can be read only while the app is foreground.
            // Shape-validated; a saved URL is proof deploy
            // succeeded, so we never deploy again.
            val execFound = Regex(
                """script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec""")
                .find(screen.replace(Regex("\\s+"), ""))?.value
                ?.let { BridgeClient.cleanScriptUrl("https://$it") }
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
                screen.contains("New project", true) &&
                !screen.contains("doPost")) {
                val row = exact(Config.SCRIPT_PROJECT_NAME)
                if (row != null) {
                    autoClick("deploy-open-project", row); return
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
                    autoClick("manage-deployments", manage)
                    return
                }
                if (screen.contains("Manage deployments", true) &&
                    !menuOpen) {
                    manageCycles++
                    val empty = screen.contains(
                        "No deployments", true) ||
                        screen.contains("no deployment", true)
                    // A deployment row (name or Web app) with
                    // no URL showing yet: open it to reveal
                    // the /exec link / Copy button.
                    val row = exact(Config.SCRIPT_PROJECT_NAME)
                        ?: exact("Web app")
                    if (!empty && row != null &&
                        manageCycles <= 4) {
                        autoClick("manage-open-row", row)
                        return
                    }
                    if (empty || manageCycles > 4) {
                        // Nothing there: permission is already
                        // granted, so a fresh Deploy now reaches
                        // the success dialog. Go back and let
                        // the normal deploy cycle run.
                        checkManageFirst = false
                        manageCycles = 0
                        suppressTouchUntil =
                            System.currentTimeMillis() + 2500
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        return
                    }
                    return
                }
            }
            if (exact("New deployment") != null) {
                deployMenuTries = 0; deployMenuZoomStage = false
                deployUnknownCycles = 0
            }
            exact("New deployment")?.let {
                autoClick("new-deployment", it); return }
            // Deployment description (name): fill it when the
            // configuration dialog shows an empty editable
            // field, so the deployment is recognisable later.
            if (screen.contains("Who has access", true) ||
                screen.contains("Execute as", true)) {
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
            if (screen.contains("Select type", true)) {
                exact("Web app")?.let {
                    autoClick("type-web-app", it); return }
                (contains("Select type") ?: exact("settings"))
                    ?.let { autoClick("select-type", it); return }
            }
            // Execute as: Me (fix 2026-12-13 — was never
            // selected). Dropdown showing another choice:
            // open it; "Me" option showing: pick it.
            if (screen.contains("Execute as", true)) {
                val meOpt = nodes.firstOrNull {
                    it.text.trim().equals("Me", true) ||
                        it.text.trim().startsWith("Me (", true) }
                val otherOpt = nodes.firstOrNull {
                    it.text.contains("User accessing", true) ||
                        it.text.contains("Anyone with Google", true) }
                if (meOpt != null && otherOpt != null) {
                    autoClick("execute-as-me", meOpt); return
                }
                if (meOpt == null && otherOpt != null) {
                    autoClick("execute-as-dropdown", otherOpt)
                    return
                }
            }
            if (screen.contains("Who has access", true)) {
                val anyone = exact("Anyone")
                    ?: nodes.firstOrNull {
                        it.text.startsWith("Anyone", true) &&
                            !it.text.contains("Google account", true) &&
                            it.text.length < 40 }
                val onlyMe = nodes.firstOrNull {
                    it.text.contains("Only myself", true) ||
                        it.text.contains("Only me", true) }
                if (anyone != null && onlyMe != null) {
                    // Dropdown open: choose Anyone.
                    autoClick("access-anyone", anyone); return
                }
                if (anyone == null && onlyMe != null) {
                    autoClick("access-dropdown", onlyMe); return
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
                // Same lesson as autoClick: ACTION_CLICK can
                // return true and do nothing on a web button,
                // so retries after the first go straight to
                // a real gesture at the centre (never 0,0).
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
        // 6.2 existing project card; creation only once the
        // user is already on the create screens (duplicate
        // safety: never start creating from the list).
        if (!st.done(SetupState.STEP_FB_PROJECT) &&
            screen.contains("Firebase", true) &&
            !screen.contains("Project overview", true) &&
            !screen.contains("Realtime Database", true)) {
            val createScreen =
                screen.contains("Create a project", true) ||
                    screen.contains("project name", true)
            val card = nodes.filter {
                it.text.contains(
                    Config.FIREBASE_PROJECT_NAME, true) &&
                    !it.text.contains("console", true) &&
                    !it.text.contains("http", true) &&
                    it.text.length < 80 }
                .minByOrNull { it.text.length }
            if (card != null && !createScreen) {
                autoClick("fb-open-project", card); return
            }
            if (createScreen) {
                val nameField = nodes.firstOrNull {
                    it.info.isEditable && !it.info.isPassword }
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
                val analytics = contains("Google Analytics")
                val toggle = nodes.filter {
                    it.isSwitch() && it.info.isChecked &&
                        !it.text.contains("terms", true) &&
                        !it.text.contains("agree", true) }
                    .minByOrNull {
                        kotlin.math.abs(
                            it.cy - (analytics?.cy ?: it.cy)) }
                if (analytics != null && toggle != null &&
                    kotlin.math.abs(toggle.cy - analytics.cy) < 250) {
                    autoClick("fb-analytics-off", toggle); return
                }
                exact("Create project")?.let {
                    if (screen.contains(
                            Config.FIREBASE_PROJECT_NAME)) {
                        autoClick("fb-create-project", it); return
                    } }
                exact("Continue")?.let {
                    if (screen.contains(
                            Config.FIREBASE_PROJECT_NAME)) {
                        autoClick("fb-create-continue", it); return
                    } }
            }
        }
        if (screen.contains("Project overview", true) &&
            !st.done(SetupState.STEP_FB_PROJECT)) {
            st.mark(SetupState.STEP_FB_CONSOLE)
            st.mark(SetupState.STEP_FB_PROJECT)
            SetupState.save(this, st)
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
            screen.contains("Realtime Database", true)) {
            exact("Create database")?.let {
                autoClick("fb-create-database", it); return }
            if (screen.contains("locked mode", true)) {
                val locked = nodes.firstOrNull {
                    it.text.contains("Start in locked mode", true) }
                if (locked != null && !locked.info.isChecked &&
                    locked.info.isCheckable) {
                    autoClick("fb-locked-mode", locked); return
                }
                exact("Enable")?.let {
                    autoClick("fb-database-enable", it); return }
            }
            // Next only inside the creation dialog, never
            // as a stray button on another screen.
            if (screen.contains("Create database", true) ||
                screen.contains("locked mode", true) ||
                screen.contains("database location", true))
                exact("Next")?.let {
                    autoClick("fb-database-next", it); return }
        }
        // 6.4 link on screen: wizard captures it; Copy helps.
        if (!st.done(SetupState.STEP_FB_URL) && fbUrl == null &&
            Regex("""firebaseio\.com|firebasedatabase\.app""")
                .containsMatchIn(screen)) {
            exact("Copy")?.let {
                autoClick("fb-copy-url", it); return }
        }
        // 6.5 rules: fill the editor first — Publish may
        // only appear after editing (fix 2026-12-13).
        if (!st.done(SetupState.STEP_FB_RULES) &&
            screen.contains("Rules", true)) {
            val publish = exact("Publish")
            val editor = nodes.firstOrNull {
                it.info.isEditable && !it.info.isPassword &&
                    (it.text.contains("rules", true) ||
                        it.text.contains(".read", true) ||
                        it.text.contains("auth", true)) }
            if (editor != null &&
                !screen.contains("\$hash.length")) {
                suppressTouchUntil =
                    System.currentTimeMillis() + 2500
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo
                            .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        BridgeClient.fbRules())
                }
                if (editor.info.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        args)) {
                    BridgeLog.add(this,
                        "Setup auto-action: fb rules fill")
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
            if (editor == null && publish == null &&
                !screen.contains("\$hash.length")) {
                // Rules page but no editor yet: open Edit.
                exact("Edit rules")?.let {
                    autoClick("fb-rules-edit", it); return }
                exact("Edit")?.let {
                    autoClick("fb-rules-edit", it); return }
            }
            if (publish != null &&
                screen.contains("\$hash.length")) {
                autoClick("fb-rules-publish", publish); return
            }
        }
    }
}
