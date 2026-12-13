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
                if (EmailPicker.current(this@UiTreeService) != null &&
                    (!SetupState.load(this@UiTreeService)
                        .done(SetupState.STEP_SCRIPT_API) ||
                        Store.get(this@UiTreeService,
                            Store.K_API_OFF) == "1" ||
                        Store.get(this@UiTreeService,
                            Store.K_API_AWAIT) != null))
                    detectApiOn(rootInActiveWindow
                        ?.packageName?.toString())
            } catch (e: Exception) { /* keep polling */ }
            apiHandler.postDelayed(this, 3000)
        }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = System.currentTimeMillis()
        detectAutostart(event?.packageName?.toString())
        detectApiOn(event?.packageName?.toString())
    }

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
            val loneOn = nodes.any { it.first.equals("On", true) }
            val loneOff = nodes.any { it.first.equals("Off", true) }
            val on = (combinedOn && !combinedOff) ||
                (loneOn && !loneOff && !combinedOff)
            val off = (combinedOff && !combinedOn) ||
                (loneOff && !loneOn && !combinedOn)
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
            if (n == null || out.size >= 300) return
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
            walk(rootInActiveWindow)
            for (w in windows) walk(w.root)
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
}
