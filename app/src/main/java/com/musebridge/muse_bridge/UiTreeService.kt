package com.musebridge.muse_bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest
import java.security.SecureRandom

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
        val info: AccessibilityNodeInfo, val pkg: String = ""
    )

    override fun onServiceConnected() {
        instance = this
        apiHandler.post(apiPoll)
    }
    override fun onDestroy() {
        apiHandler.removeCallbacks(apiPoll)
        AutoOverlay.setRunning(this, false)
        if (instance == this) instance = null
        super.onDestroy()
    }

    // Events alone can miss the On page: the scan may run while
    // it still loads, then no further event fires (live,
    // 2026-12-13). Poll every 3s, but only while step 2 is
    // actually pending — Gmail picked and API not yet ON.
    internal fun isSetupSessionLive(): Boolean {
        val activeAt = Store.get(this, Store.K_SETUP_ACTIVE_AT)
            ?.toLongOrNull() ?: 0L
        return activeAt > 0L &&
            System.currentTimeMillis() - activeAt <= 30 * 60_000L
    }

    fun lastUserTouchAgeMs(): Long {
        val t = lastUserTouchAt
        return if (t <= 0L) -1L else (System.currentTimeMillis() - t).coerceAtLeast(0L)
    }

    internal val apiHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val apiPoll = object : Runnable {
        override fun run() {
            val liveSession = isSetupSessionLive()
            try {
                // Only inspect browser pages and pop SetupActivity
                // while a setup session is actively open — never
                // hijack the user's screen during everyday browsing.
                if (liveSession && EmailPicker.current(this@UiTreeService) != null) {
                    detectApiOn(rootInActiveWindow
                        ?.packageName?.toString())
                    detectStep3(rootInActiveWindow
                        ?.packageName?.toString())
                }
                val armedAt = Store.get(this@UiTreeService,
                    Store.K_COPY_CHECK)?.toLongOrNull()
                if (armedAt != null &&
                    System.currentTimeMillis() - armedAt >
                        5 * 60_000)
                    Store.remove(this@UiTreeService,
                        Store.K_COPY_CHECK)
                if (liveSession) autoSetup()
                else AutoOverlay.setRunning(this@UiTreeService, false)
            } catch (e: Exception) { /* keep polling */ }
            val fg = if (liveSession) rootInActiveWindow?.packageName?.toString() else null
            val inBrowser = fg == "com.android.chrome" || fg == "com.chrome.beta" ||
                fg == "com.chrome.dev" || fg == "org.mozilla.firefox" ||
                fg == "com.microsoft.emmx" || fg == "com.brave.browser" ||
                fg == "com.sec.android.app.sbrowser"
            apiHandler.postDelayed(this, when {
                !liveSession -> 10_000L
                inBrowser -> 1000L
                else -> 3000L
            })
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
            userTouchStreak =
                if (now - lastUserTouchAt < 3000)
                    userTouchStreak + 1 else 1
            touchPauseMs =
                if (userTouchStreak >= 3) 12_000 else 4_000
            lastUserTouchAt = now
        }
        detectAutostart(event?.packageName?.toString())
        if (!isSetupSessionLive()) return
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
                    BridgeLog.add(this, "Apps Script API seen OFF")
                }
                return
            }
            if (!on) return
            val wasOff = Store.get(this, Store.K_API_OFF) == "1"
            val awaiting = Store.get(this, Store.K_API_AWAIT) != null
            // Root cause of "On but nothing happened"
            // (2026-12-13): step 2 was already ticked from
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
            if (!st.done(SetupState.STEP_SCRIPT) &&
                st.scriptUrl == null &&
                SetupAutoToggle.sync(this)) {
                Store.put(this, Store.K_COPY_CHECK,
                    System.currentTimeMillis().toString())
                copyHomeCheck = true; resetCopyListWait()
                BridgeLog.add(this,
                    "Setup auto-action: Step 2 done -> auto-start Step 3")
                openUrlFromService("https://script.google.com/home")
            } else {
                bringSetupToFront(2)
            }
        } catch (e: Exception) { /* best-effort; wizard check remains */ }
    }

    @Volatile private var lastStep3Scan = 0L

    internal fun resetCopyListWait() {
        copyListFirstSeenAt = 0L; copyListStableSince = 0L
        copyListHash = 0
    }

    /** The ONLY way the Make-a-copy URL opens: after a fresh
     *  list check found neither project, once per 30s, reason
     *  logged. A broken link never re-opens it. */
    /** Open a URL under the picked Gmail from the background
     *  service. Xiaomi/Android 16 silently drops service
     *  startActivity(), so prefer Shizuku am start first. */
    internal fun openUrlFromService(base: String) {
        val full = EmailPicker.authUserUrl(this, base)
        val safe = full.replace("'", "'\\''")
        val cmd = "am start -a android.intent.action.VIEW -d '$safe'"
        if (PowerMode.shizukuGranted()) {
            val out = PowerMode.shizukuShell(this, cmd)
            if (!out.contains("Error", true)) return
        } else if (PowerMode.adbConnected(this)) {
            Thread {
                val out = AdbClient.shell(this, cmd)
                if (out.contains("Error", true))
                    apiHandler.post { EmailPicker.open(this, base) }
            }.start()
            return
        }
        EmailPicker.open(this, base)
    }

    /** Bring SetupActivity to front from the service (Shizuku or ADB
     *  bypasses background-launch restrictions). */
    internal fun bringSetupToFront(gotoStep: Int) {
        val cmd = "am start -n $packageName/.SetupActivity " +
            "--ei goto_step $gotoStep -f 0x34000000"
        val fallback = {
            startActivity(
                android.content.Intent(this, SetupActivity::class.java)
                    .putExtra("goto_step", gotoStep)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        if (PowerMode.shizukuGranted()) {
            val out = PowerMode.shizukuShell(this, cmd)
            if (!out.contains("Error", true)) return
        } else if (PowerMode.adbConnected(this)) {
            Thread {
                val out = AdbClient.shell(this, cmd)
                if (out.contains("Error", true))
                    apiHandler.post { fallback() }
            }.start()
            return
        }
        fallback()
    }

    internal fun openCopyLink(reason: String): Boolean {
        val now = System.currentTimeMillis()
        if (!Step3Logic.copyLinkAllowed(lastCopyLinkAt, now)) {
            BridgeLog.add(this, "Setup auto-action: copy link " +
                "held ($reason, opened <30s ago)")
            return false
        }
        lastCopyLinkAt = now
        copyHomeCheck = false; resetCopyListWait()
        suppressTouchUntil = now + 2500
        BridgeLog.add(this, "Setup auto-action: opening " +
            "Make-a-copy link ($reason)")
        return try {
            openUrlFromService(Config.TEMPLATE_COPY_URL)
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
            val screen = texts.joinToString("\n")
            val renameDlgOpen = screen.contains("Rename Project", true) ||
                (texts.any { it.equals("Cancel", true) } &&
                    texts.any { it.equals("Rename", true) })
            val ownEditorAfterRename = renameConfirmedAt > 0L &&
                System.currentTimeMillis() - renameConfirmedAt < 120_000L &&
                !renameDlgOpen &&
                !screen.contains(Config.TEMPLATE_SCRIPT_ID) &&
                !Step3Logic.isNoProjects(screen) &&
                (screen.contains("Code.gs") || screen.contains("Deploy") ||
                    (st.scriptId != null && screen.contains(st.scriptId!!)))
            if (!Step3Logic.proof(texts, st.scriptId) &&
                !ownEditorAfterRename) return
            renameConfirmedAt = 0L
            st.mark(SetupState.STEP_SCRIPT)
            SetupState.save(this, st)
            copyHomeCheck = false; resetCopyListWait()
            Store.remove(this, Store.K_COPY_CHECK)
            BridgeLog.add(this,
                "Setup auto-action: step 3 proof, ticked")
            showReturnBanner("OK ✓ Step 3 done")
            bringSetupToFront(3)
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
        // Owner rule (2026-12-15): no full-width return banner over
        // Chrome during automation; it hides page elements and causes
        // misclicks. Return happens via bringSetupToFront() instead.
        apiHandler.post { hideReturnBanner() }
        BridgeLog.add(this, "Return banner suppressed: $title")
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
            val rawText = n.text?.toString()?.trim()
            val text = (if (!rawText.isNullOrEmpty()) rawText
                else n.contentDescription?.toString() ?: "")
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
            if (Regex("(?i)otp|one.time|verification|verify|\\bpin\\b|\\bcode\\b")
                    .containsMatchIn(text))
                text = text.replace(Regex("\\b\\d{4,8}\\b"), "•••")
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
                        rect.centerX(), rect.centerY(), flags, n,
                        n.packageName?.toString() ?: pkg))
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
        val guardLabel = guardedLabel(best.info)
        if (guardLabel != null &&
            !consumeApproval(guardLabel, best.pkg, best.cx, best.cy)) {
            BridgeLog.add(this, "Approval guard blocked tap_text: $guardLabel")
            return requestApproval(guardLabel, best.pkg, best.cx, best.cy)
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
        if (snapshotId.isEmpty() || snapshotId != lastSnapshotId) return null
        return lastNodes.getOrNull(index)
    }

    private val guardWords = listOf(
        "pay", "send", "delete", "install", "buy", "confirm",
        "allow", "authorize", "authorise", "approve", "grant",
        "transfer", "withdraw", "submit", "checkout", "place order",
        "uninstall", "erase", "reset", "remove", "continue",
        "sign in", "signin", "log in", "login", "password",
        "পাঠাও", "মুছ", "ডিলিট", "ইনস্টল", "কিন", "পেমেন্ট",
        "নিশ্চিত", "অনুমতি", "টাকা পাঠা", "লগইন")
    private data class PendingApproval(
        val label: String, val pkg: String, val cx: Int, val cy: Int,
        val expiresAt: Long)
    @Volatile private var pendingApproval: PendingApproval? = null
    @Volatile private var guardCode: String = ""
    @Volatile private var guardAttempts: Int = 0
    @Volatile private var approvedTap: PendingApproval? = null
    @Volatile private var approvedUntil: Long = 0

    private fun isGuardedLabel(text: String): Boolean {
        val t = text.lowercase()
        return t.isNotEmpty() && guardWords.any { t.contains(it) }
    }

    /** First guarded label on the node or any clickable ancestor:
     *  the click lands on the ancestor, so its label counts too. */
    private fun guardedLabel(info: AccessibilityNodeInfo?): String? {
        var n = info
        var depth = 0
        while (n != null && depth < 8) {
            val label = (n.text?.toString()
                ?: n.contentDescription?.toString() ?: "").trim()
            if (isGuardedLabel(label)) return label
            if (n.isClickable && depth > 0) break
            n = n.parent; depth++
        }
        return null
    }

    /** Number-match: a 6-digit code is shown to the USER in a
     *  secret-visibility notification; the caller must ask the
     *  user for it. The approval is bound to this exact pending
     *  tap (label + package + place) — a caller-supplied label
     *  can never redirect it, guessing is capped at 3 tries,
     *  and both code and approval expire. */
    fun requestApproval(text: String, pkg: String = "",
                        cx: Int = 0, cy: Int = 0): String {
        val code = (100000 + SecureRandom().nextInt(900000)).toString()
        guardCode = code
        guardAttempts = 0
        pendingApproval = PendingApproval(text, pkg, cx, cy,
            System.currentTimeMillis() + 120_000)
        StepNotify.showTapApproval(this, text, code)
        BulkApprovalOverlay.showTapCode(this, text, code)
        BridgeLog.add(this, "Approval code shown for: $text")
        return "NEEDS_APPROVAL $text — ask the user for the " +
            "6-digit code in the notification, then " +
            "approve_tap <code> $text"
    }

    fun approveWithCode(code: String, text: String): Boolean {
        // `text` is caller-supplied and deliberately ignored for
        // binding: approval applies only to the pending tap the
        // user was actually shown.
        val pending = pendingApproval ?: return false
        if (System.currentTimeMillis() > pending.expiresAt) {
            pendingApproval = null; guardCode = ""
            StepNotify.clearTapApproval(this)
            BulkApprovalOverlay.dismissTapCode()
            return false
        }
        guardAttempts++
        val ok = MessageDigest.isEqual(
            code.toByteArray(Charsets.UTF_8),
            guardCode.toByteArray(Charsets.UTF_8))
        if (!ok) {
            if (guardAttempts >= 3) {
                pendingApproval = null; guardCode = ""
                StepNotify.clearTapApproval(this)
                BulkApprovalOverlay.dismissTapCode()
                BridgeLog.add(this, "Approval code locked after 3 wrong tries")
            }
            return false
        }
        pendingApproval = null; guardCode = ""
        approvedTap = pending
        approvedUntil = System.currentTimeMillis() + 60_000
        StepNotify.clearTapApproval(this)
        BulkApprovalOverlay.dismissTapCode()
        return true
    }

    private fun consumeApproval(label: String, pkg: String,
                                cx: Int, cy: Int): Boolean {
        val a = approvedTap ?: return false
        if (System.currentTimeMillis() > approvedUntil) {
            approvedTap = null; return false
        }
        val near = kotlin.math.abs(a.cx - cx) <= 160 &&
            kotlin.math.abs(a.cy - cy) <= 160
        if (a.label == label && a.pkg == pkg && near) {
            approvedTap = null; return true
        }
        return false
    }

    fun tapNode(index: Int, snapshotId: String, longPress: Boolean): String {
        val nd = node(index, snapshotId) ?: return "ERROR stale snapshot or bad index"
        val guardLabel = guardedLabel(nd.info)
        if (guardLabel != null &&
            !consumeApproval(guardLabel, nd.pkg, nd.cx, nd.cy)) {
            BridgeLog.add(this, "Approval guard blocked tap: $guardLabel")
            return requestApproval(guardLabel, nd.pkg, nd.cx, nd.cy)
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
        // A near-zero-distance swipe is a coordinate tap: it must
        // pass the same approval guard as a labelled tap.
        if (kotlin.math.abs(x2 - x1) <= 24 &&
            kotlin.math.abs(y2 - y1) <= 24) {
            snapshot()
            val rect = Rect()
            val hit = lastNodes.filter { nd ->
                nd.info.getBoundsInScreen(rect)
                x1 in rect.left..rect.right && y1 in rect.top..rect.bottom
            }.minByOrNull { nd ->
                nd.info.getBoundsInScreen(rect)
                rect.width().toLong() * rect.height()
            }
            val guardLabel = hit?.let { guardedLabel(it.info) }
            if (hit != null && guardLabel != null &&
                !consumeApproval(guardLabel, hit.pkg, hit.cx, hit.cy)) {
                BridgeLog.add(this,
                    "Approval guard blocked coordinate tap: $guardLabel")
                return requestApproval(guardLabel, hit.pkg, hit.cx, hit.cy)
            }
        }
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
        if (from == to) return "ERROR pinch needs from != to"
        return pinchInternal(cx, cy, from, to)
    }

    /** Pinch without the bridge-ON gate: setup automation runs
     *  before the bridge exists, so it cannot go through the
     *  gated command path. Same gesture, internal use only. */
    internal fun pinchInternal(cx: Int, cy: Int, from: Int,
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

    internal data class ANode(val text: String, val cx: Int,
        val cy: Int, val info: AccessibilityNodeInfo,
        val className: String = "")

    /** A real switch/toggle node. Chrome web switches report
     *  checkable=false with empty text and only a content
     *  description ("Toggle allow Google Apps Script API",
     *  live 2026-12-13) — judging by isCheckable alone misses
     *  the switch and the tap lands on the "Off" label at the
     *  far side of the row, changing nothing. */
    internal fun ANode.isSwitch(): Boolean =
        info.isCheckable ||
            className.contains("Switch", true) ||
            text.startsWith("Toggle", true)

    @Volatile private var lastUserTouchAt = 0L
    @Volatile internal var suppressTouchUntil = 0L
    @Volatile private var userTouchStreak = 0
    @Volatile private var touchPauseMs = 4_000L
    private val autoAttempts = mutableMapOf<String, Int>()
    private val autoCooldownUntil = mutableMapOf<String, Long>()
    private val autoNotifiedAt = mutableMapOf<String, Long>()
    // Result verification for autoClick (live bug 2026-12-13):
    // Chrome web rows answer ACTION_CLICK with true yet do
    private data class AutoPending(val nodeText: String,
        val screenHash: Int, val method: String, val at: Long)
    private val autoPending = mutableMapOf<String, AutoPending>()
    // Step 4 zoom-out x3, once per editor session.
    internal var deployZoomOuts = 0
    internal val zoomGate = ZoomGate()
    // Step 3 state: list wait + one-URL-open guard.
    internal var copyHomeCheck = false
    internal var copyListFirstSeenAt = 0L
    internal var copyListStableSince = 0L
    internal var copyListHash = 0
    private var lastCopyLinkAt = 0L
    private var lastCopyGateLogAt = 0L
    internal var renameSetAt = 0L
    internal var renameFailures = 0
    internal var renameConfirmedAt = 0L
    internal var copyNameSeenAt = 0L
    internal var fbListEmptySince = 0L
    internal var makeCopyTappedAt = 0L
    internal var signedInOkAt = 0L
    internal var lastHomeForRenameAt = 0L
    internal var fbPublishReturnAt = 0L
    internal var fbCreateWaitUntil = 0L
    internal var fbDbNavAt = 0L
    internal var fbLockedTappedAt = 0L
    internal var fbRulesFillAt = 0L
    private var lastZoomAt = 0L
    private var dialogWaitKey: String? = null
    private var dialogWaitAt = 0L
    private var settledAfterZoomAt = 0L
    private var lastAutoGestureAt = 0L
    private var lastImeCloseAt = 0L
    // Post-authorize rescue (owner, 2026-12-13): after the
    // permission screens Google sometimes lands on a wrong
    private var lastRescueAt = 0L
    private var lastRescueWaitLogAt = 0L
    private var rescueCount = 0
    // After a rescue, check Manage deployments FIRST: the
    // first attempt may already have created the deployment
    // before Google detoured to the wrong link. Its /exec
    // URL is read from there — never a duplicate deployment.
    internal var checkManageFirst = false
    internal var manageCycles = 0
    // Deploy menu fallback (owner case, 2026-12-13): Deploy
    // tapped but the New deployment menu did not appear.
    internal var deployMenuTries = 0
    internal var deployMenuZoomStage = false
    internal var deployUnknownCycles = 0

    /** Zoom-out x3 gate per page/popup (owner 2026-12-13):
     *  signed-in popup zoomed big; OK re-zooms, so the count
     *  restarts after OK and on every new page key. True =
     *  still zooming, caller returns this cycle. */
    /** Diagonal two-finger pinch-out strictly in the top white
     *  Apps Script header/toolbar (130..165dp, 82% -> 22% width)
     *  so it never touches Code.gs and triggers Chrome focus-zoom. */
    internal fun zoomOutBelowBar(): String {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val yTop = (130 * dm.density).toInt()
            .coerceAtMost(dm.heightPixels / 4)
        val yBot = (165 * dm.density).toInt()
            .coerceAtMost(dm.heightPixels / 3)
        val yMid = (yTop + yBot) / 2
        val p1 = Path().apply {
            moveTo(w * 0.09f, yTop.toFloat())
            lineTo(w * 0.39f, yMid.toFloat())
        }
        val p2 = Path().apply {
            moveTo(w * 0.91f, yBot.toFloat())
            lineTo(w * 0.61f, yMid.toFloat())
        }
        val b = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 320))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 320))
        val ok = dispatchGesture(b.build(), null, null)
        return if (ok) "OK pinch" else "ERROR pinch failed"
    }

    internal fun zoomGate(key: String): Boolean =
        zoomGateMax(key, 3)

    /** Zoom out up to [max] times per [key] with a 1.2s
     *  render pause between pinches. Returns true while
     *  still zooming/waiting so the caller pauses this cycle. */
    internal fun zoomGateMax(key: String, max: Int): Boolean {
        if (!zoomGate.needsMax(key, max)) return false
        val now = System.currentTimeMillis()
        if (now - lastZoomAt < 1_200L) return true
        lastZoomAt = now
        suppressTouchUntil = now + 2500
        val r = zoomOutBelowBar()
        zoomGate.done(r.startsWith("OK"))
        BridgeLog.add(this, "Setup auto-action: zoom-out " +
            "${zoomGate.count}/$max ($key)")
        return true
    }

    /** Wait 1s for [targetVisible] on [key]; if still missing
     *  (e.g. zoomed in), zoom out up to 3 times. */
    internal fun waitOrZoomOut(key: String,
                               targetVisible: Boolean): Boolean {
        if (targetVisible) {
            if (dialogWaitKey == key) {
                dialogWaitKey = null; dialogWaitAt = 0L
            }
            if (zoomGate.key == key) zoomGate.reset("$key-ok")
            return false
        }
        val now = System.currentTimeMillis()
        if (dialogWaitKey != key) {
            dialogWaitKey = key
            dialogWaitAt = now
            return true
        }
        if (now - dialogWaitAt < 1_000L) return true
        return zoomGateMax(key, 3)
    }

    /** 3-signal indirect zoom-in detection from Accessibility bounds:
     *  checks exact single-line buttons & toolbar icons (never
     *  prefix-matching prose) for >75dp blown-up height/icon width
     *  or horizontal clipping off the left/right screen edges. */
    private fun looksZoomedIn(nodes: List<ANode>): Boolean {
        val dm = resources.displayMetrics
        val maxDim = (75 * dm.density).toInt()
        val rect = Rect()
        val exactButtons = setOf(
            "deploy", "muse bridge", "copy of muse bridge",
            "new deployment", "select type", "web app",
            "execute as", "who has access", "anyone",
            "rename", "cancel", "edit", "done", "ok",
            "allow", "continue", "manage deployments",
            "run", "debug", "execution log"
        )
        val exactIcons = setOf(
            "save project to drive", "save project", "save",
            "undo", "redo"
        )
        for (n in nodes) {
            val t = n.text.trim().replace(Regex("\\s+"), " ").lowercase()
            if (t.isEmpty() || t.length > 36) continue
            val isIcon = t in exactIcons
            val isBtn = isIcon || t in exactButtons ||
                (t.startsWith("copy of muse bridge") && t.length <= 28)
            if (!isBtn) continue
            n.info.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue
            if (rect.left < -8 || rect.right > dm.widthPixels + 8 ||
                rect.height() > maxDim ||
                (isIcon && rect.width() > maxDim)) {
                return true
            }
        }
        return false
    }

    private fun autoNodes(): List<ANode> {
        val out = mutableListOf<ANode>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 900) return
            val rawText = n.text?.toString()?.trim()
            val text = (if (!rawText.isNullOrEmpty()) rawText
                else n.contentDescription?.toString() ?: "")
                .replace("\n", " ").trim()
            n.getBoundsInScreen(rect)
            // Web-editor nodes (Apps Script Overview, Make a
            // copy, Deploy…) report zero bounds in Chrome —
            if (!n.isPassword &&
                (text.isNotEmpty() || n.isCheckable || n.isEditable ||
                    (n.className?.toString() ?: "")
                        .contains("Switch", true) ||
                    (n.isClickable && (n.className?.toString() ?: "")
                        .contains("Button", true))))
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
    @Volatile private var gestureBusyUntil = 0L

    internal fun autoClick(key: String, node: ANode,
                          gestureFirst: Boolean = false,
                          durationMs: Long = 250L): Boolean {
        val pressMs = durationMs.coerceAtLeast(250L)
        val t = node.text.lowercase()
        // Chrome's Apps Script API detail switch is labelled
        // "Toggle allow Google Apps Script API", which trips
        // the generic "allow" consent guard (live 2026-12-15).
        val isApiToggle = key == "api-toggle-on" &&
            t == "toggle allow google apps script api"
        if (!isApiToggle && consentWords.any { t.contains(it) })
            return false
        val now = System.currentTimeMillis()
        if (now < gestureBusyUntil) return false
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
        // its nearest real-bounds ancestor — but NEVER at a
        // full-screen WebView container (that taps the middle
        // of Code.gs!).
        val dm = resources.displayMetrics
        var gx = node.cx; var gy = node.cy
        if (gx <= 0 || gy <= 0) {
            val r = Rect(); var anc = node.info.parent
            while (anc != null && (gx <= 0 || gy <= 0)) {
                anc.getBoundsInScreen(r)
                val tooBig = r.width() > (dm.widthPixels * 0.85).toInt() &&
                    r.height() > (dm.heightPixels * 0.45).toInt()
                if (r.width() > 0 && r.height() > 0 && !tooBig) {
                    gx = r.centerX(); gy = r.centerY()
                }
                anc = anc.parent
            }
        }
        val canGesture = gx in 1 until dm.widthPixels &&
            gy in 1 until dm.heightPixels &&
            now - lastAutoGestureAt >= 700L
        // Owner rule (2026-12-15): wait at least 0.35s before every
        // click (non-blocking via apiHandler), and press >= 0.25s.
        apiHandler.postDelayed({
            val fireAt = System.currentTimeMillis()
            var method: String? = null
            if ((gestureFirst || repeat) && canGesture) {
                if (gesture(gx, gy, pressMs)) {
                    lastAutoGestureAt = fireAt
                    gestureBusyUntil = fireAt + pressMs + 150L
                    method = "gesture"
                }
            }
            if (method == null) {
                var target: AccessibilityNodeInfo? = node.info
                while (target != null && !target.isClickable)
                    target = target.parent
                if (target?.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK) == true)
                    method = "click"
                else if (canGesture &&
                    gesture(gx, gy, pressMs)) {
                    lastAutoGestureAt = fireAt
                    gestureBusyUntil = fireAt + pressMs + 150L
                    method = "gesture"
                }
            }
            if (method != null) {
                autoPending[key] =
                    AutoPending(node.text, screenHash, method, fireAt)
                BridgeLog.add(this,
                    "Setup auto-action: $key ($method, ${pressMs}ms)")
            } else {
                autoPending.remove(key)
                autoFail(key, fireAt)
            }
        }, 350L)
        return true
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

    internal fun autoNotify(key: String, title: String, body: String) {
        // Throttled, not once-ever (fix 2026-12-13): a
        // second stall must tell the user again.
        val now = System.currentTimeMillis()
        if (now - (autoNotifiedAt[key] ?: 0L) < 60_000) return
        autoNotifiedAt[key] = now
        BridgeLog.add(this, "Setup auto-notice ($key): $title — $body")
    }

    private fun autoSetup() {
        val pkg = foregroundPackage() ?: run {
            AutoOverlay.setRunning(this, false); return }
        if (pkg == packageName) {
            AutoOverlay.setRunning(this, false); return }
        val allowedPkgs = setOf(
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev",
            "com.google.android.gms", "com.android.settings",
            "com.miui.securitycenter", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.brave.browser", "com.sec.android.app.sbrowser"
        )
        if (pkg !in allowedPkgs) {
            AutoOverlay.setRunning(this, false); return }
        if (System.currentTimeMillis() - lastUserTouchAt < touchPauseMs &&
            Store.get(this, Store.K_COPY_CHECK) == null) {
            AutoOverlay.setRunning(this, false); return }
        val email = EmailPicker.current(this) ?: run {
            AutoOverlay.setRunning(this, false); return }
        val st = SetupState.load(this)
        val live = Store.isSetUp(this) &&
            st.done(SetupState.STEP_PING)
        if (live || st.done(SetupState.STEP_DEPLOYED) ||
            st.scriptUrl != null) deployZoomOuts = 0
        val copyCheckAt = Store.get(this, Store.K_COPY_CHECK)?.toLongOrNull() ?: 0L
        val copyCheck = copyCheckAt > 0L &&
            System.currentTimeMillis() - copyCheckAt < 2 * 60_000L
        if (copyCheckAt > 0L && !copyCheck) Store.remove(this, Store.K_COPY_CHECK)
        if (!SetupAutoToggle.sync(this)) {
            AutoOverlay.setRunning(this, false); return }
        // Pill/automation only while a setup session is live:
        // setup page opened recently (owner 2026-12-14) —
        // never in random apps just because a step is open.
        val activeAt = Store.get(this, Store.K_SETUP_ACTIVE_AT)
            ?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - activeAt > 30 * 60_000) {
            AutoOverlay.setRunning(this, false); return }
        val apiPending = !st.done(SetupState.STEP_SCRIPT_API) ||
            Store.get(this, Store.K_API_OFF) == "1" ||
            Store.get(this, Store.K_API_AWAIT) != null
        if (live && SetupState.firebaseReady(this) &&
            !apiPending && !copyCheck) {
            AutoOverlay.setRunning(this, false); return }
        AutoOverlay.setRunning(this, true)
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
        // script home says "My Projects — No projects" (never
        // Trash), so even if a stale scriptUrl was saved, the
        // project is gone — clear Step 3 + Step 4 ticks.
        if (screen.contains("My Projects", true) &&
            Step3Logic.isNoProjects(screen) &&
            (st.done(SetupState.STEP_SCRIPT) ||
                st.done(SetupState.STEP_DEPLOYED) ||
                st.done(SetupState.STEP_PING) ||
                st.scriptId != null ||
                st.scriptUrl != null ||
                st.museToken != null)) {
            SetupState.resetFromScript(this, st)
            copyHomeCheck = true; resetCopyListWait()
            BridgeLog.add(this,
                "Setup auto-action: No projects — reset " +
                    "steps 3-6 and all saved script/bridge settings")
        }
        // Explicit copy check on the empty list: "No
        // projects" is the loaded, empty list — open the
        // Make-a-copy URL now, before any other gate.
        if (Step3Logic.isNoProjects(screen) &&
            (st.done(SetupState.STEP_SCRIPT_API) ||
                Store.get(this, Store.K_COPY_CHECK) != null) &&
            !live && st.scriptUrl == null &&
            !st.done(SetupState.STEP_SCRIPT)) {
            openCopyLink("empty-list")
            return
        }
        // Explicit "Check again" with non-empty My Projects (e.g. user's
        // unrelated projects like Mtuse Bridtge): wait 4s + 1s stable for
        // the list to finish loading; if neither Muse Bridge nor Copy of
        // Muse Bridge is present, reset stale steps 3-6 and open copy link.
        if (copyCheck &&
            screen.contains("My Projects", true) &&
            !screen.contains("doPost") &&
            !Step3Logic.isNoProjects(screen)) {
            val hasOwnProject = nodes.any {
                val t = norm(it.text)
                t.equals(Config.SCRIPT_PROJECT_NAME, true) ||
                    t.startsWith("${Config.SCRIPT_PROJECT_NAME} -", true) ||
                    t.equals("Copy of ${Config.SCRIPT_PROJECT_NAME}", true) ||
                    t.startsWith("Copy of ${Config.SCRIPT_PROJECT_NAME}", true)
            }
            if (hasOwnProject) {
                resetCopyListWait()
                if (live) {
                    Store.remove(this, Store.K_COPY_CHECK)
                    AutoOverlay.setRunning(this, false)
                    return
                }
            } else {
                val now = System.currentTimeMillis()
                val hash = nodes.joinToString("|") { it.text }.hashCode()
                if (copyListFirstSeenAt == 0L) {
                    copyListFirstSeenAt = now
                    copyListStableSince = now
                    copyListHash = hash
                } else if (hash != copyListHash) {
                    copyListHash = hash
                    copyListStableSince = now
                }
                if (Step3Logic.listWaitReady(
                        copyListFirstSeenAt, copyListStableSince, now, false)) {
                    if (live || st.done(SetupState.STEP_SCRIPT) ||
                        st.done(SetupState.STEP_DEPLOYED) ||
                        st.done(SetupState.STEP_PING) ||
                        st.scriptId != null ||
                        st.scriptUrl != null ||
                        st.museToken != null) {
                        SetupState.resetFromScript(this, st)
                        BridgeLog.add(this,
                            "Setup auto-action: Check again — no Muse Bridge " +
                                "in My Projects — reset steps 3-6")
                    }
                    Store.remove(this, Store.K_COPY_CHECK)
                    openCopyLink("check-again-missing")
                }
                return
            }
        }
        if (Store.get(this, Store.K_COPY_CHECK) != null &&
            System.currentTimeMillis() - lastCopyGateLogAt > 15_000) {
            lastCopyGateLogAt = System.currentTimeMillis()
            BridgeLog.add(this, "Setup auto-action: copy " +
                "check waiting (noProjects=" +
                "${Step3Logic.isNoProjects(screen)}, done=" +
                "${st.done(SetupState.STEP_SCRIPT)}, url=" +
                "${st.scriptUrl != null}, live=$live)")
        }

        // Wrong account / account chooser: stop, user picks.
        // Never tap; zoom out max 3 if email isn't visible.
        if (screen.contains("Choose an account", true) ||
            screen.contains("Choose account", true)) {
            waitOrZoomOut("dialog-account",
                screen.contains(email, true))
            val emailNode = contains(email)
            AutoOverlay.showPointer(this,
                emailNode?.cx ?: 0, emailNode?.cy ?: 0,
                "Next steps in your finger — pick Gmail")
            autoNotify("account", "Pick your Gmail",
                "Choose $email — the account picked in setup. " +
                    "The app will not choose an account for you.")
            return
        }
        // Create a project step 1 shows "I accept the Firebase
        // terms" before the name is typed. Let SetupAutomation
        // fill "muse-bridge" first; once filled, point directly
        // at the CheckBox (never auto-accept legal terms).
        val isFbCreateTerms =
            screen.contains("Create a project", true) &&
                screen.contains("Project name", true) &&
                screen.contains("Firebase terms", true)
        val fbNameNeedsFill = isFbCreateTerms &&
            !screen.contains(Config.FIREBASE_PROJECT_NAME, true)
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
            !fbNameNeedsFill &&
                screen.contains("terms", true) &&
                (screen.contains("Firebase", true) ||
                    screen.contains("Google", true)) &&
                (contains("Accept") != null ||
                    contains("Agree") != null) ->
                if (isFbCreateTerms)
                    "Tick \"I accept the Firebase terms\", then tap Continue."
                else
                    "Read and accept the terms yourself — the app " +
                        "never accepts terms for you."
            else -> null
        }
        if (consent != null) {
            val fbTermsBox = if (isFbCreateTerms) {
                nodes.firstOrNull {
                    it.className.contains("CheckBox", true) ||
                        it.info.className?.toString()
                            ?.contains("CheckBox", true) == true
                }
            } else null
            val isSelectWhat = screen.contains("Select what", true) &&
                screen.contains("can access", true)
            val selectAllLabel = if (isSelectWhat) contains("Select all")
                else null
            val selectAllBox = if (selectAllLabel != null) {
                nodes.filter {
                    it.className.contains("CheckBox", true) &&
                        !it.info.isChecked
                }.minByOrNull {
                    kotlin.math.abs(it.cy - selectAllLabel.cy) }
            } else null
            val targetBtn = fbTermsBox
                ?: selectAllBox
                ?: contains("Authorize access")
                ?: contains("unsafe")
                ?: contains("Allow")
                ?: contains("Continue")
                ?: contains("Accept")
                ?: contains("Agree")
            val pointerLabel = when {
                isFbCreateTerms -> "Tick terms & tap Continue"
                selectAllBox != null -> "Tick Select all"
                isSelectWhat -> "Tap Continue"
                contains("Authorize access") != null -> "Tap Authorize access"
                contains("unsafe") != null -> "Tap Go to … (unsafe)"
                else -> "Tap here to continue"
            }
            waitOrZoomOut("dialog-consent", targetBtn != null)
            AutoOverlay.showPointer(this,
                targetBtn?.cx ?: 0, targetBtn?.cy ?: 0, pointerLabel)
            autoNotify("consent:${consent.hashCode()}",
                "Your tap is needed", consent)
            return
        }
        AutoOverlay.hidePointer(this)

        // Remember the user's own script ID whenever the
        // editor address bar shows it (never the template's):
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
                "file not found",
                "page not found",
                "oauthcallback",
                "script.google.com/accounts?").any {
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
                        copyHomeCheck = true; resetCopyListWait()
                        openUrlFromService("https://script.google.com/home")
                    } else {
                        val target = st.scriptId?.let {
                            "https://script.google.com/home/" +
                                "projects/$it/executions"
                        } ?: "https://script.google.com/home"
                        openUrlFromService(target)
                    }
                } catch (e: Exception) {
                    /* notification still tells them */
                }
                return
            }
        } else {
            rescueCount = 0
        }

        // Dismiss soft keyboard in Code.gs editor when no
        // Rename/Deploy dialog is open, so Chrome stops
        // auto-zooming back to the Code.gs cursor.
        val imeOpen = try {
            windows?.any {
                it.type == android.view.accessibility
                    .AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } == true
        } catch (_: Exception) { false }
        val inDialogForIme = screen.contains("Rename", true) ||
            screen.contains("New deployment", true) ||
            screen.contains("Select type", true) ||
            screen.contains("Who has access", true) ||
            screen.contains("Execute as", true)
        if (imeOpen && !inDialogForIme &&
            (screen.contains("Code.gs") ||
                screen.contains("Files") ||
                screen.contains(Config.SCRIPT_PROJECT_NAME))) {
            val now = System.currentTimeMillis()
            if (now - lastImeCloseAt >= 2_500L) {
                lastImeCloseAt = now
                suppressTouchUntil = now + 1500
                performGlobalAction(GLOBAL_ACTION_BACK)
                BridgeLog.add(this,
                    "Setup auto-action: close editor keyboard")
                return
            }
        }

        // Global zoom-in guard (owner 2026-12-13):
        // whenever zoomed in, pause all actions and zoom out
        // first; once settled, wait 1s before acting.
        if (looksZoomedIn(nodes)) {
            settledAfterZoomAt = 0L
            if (zoomGateMax("auto-zoomin", 10)) return
        } else if (zoomGate.key == "auto-zoomin") {
            val now = System.currentTimeMillis()
            if (settledAfterZoomAt == 0L) {
                settledAfterZoomAt = now
                return
            }
            if (now - settledAfterZoomAt < 1_000L) return
            zoomGate.reset("zoom-settled")
            settledAfterZoomAt = 0L
        }

        runSetupSteps(nodes, screen, email, st, live, copyCheckArmed)
    }
}
