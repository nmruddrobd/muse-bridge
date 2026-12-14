package com.musebridge.muse_bridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Termux SSH guide — five step cards. Commands have Copy buttons so
 *  nobody has to type them, and the last card runs the live sshd test
 *  by itself when the screen opens (socket to 127.0.0.1:8022, reads
 *  the SSH banner). */
class GuideActivity : Activity() {

    private lateinit var resultChip: TextView
    // The Firebase live-test result must survive recreate():
    // as an instance field it reset to null on every recreate,
    // so the page re-checked and recreated forever (the page
    // visibly jumped again and again). Cached in the companion
    // for 5 minutes instead.
    private var fbLive: Boolean?
        get() = if (System.currentTimeMillis() - fbLiveAt < 300000)
            fbLiveCache else null
        set(v) { fbLiveCache = v; fbLiveAt = System.currentTimeMillis() }
    @Volatile private var fbChecking = false

    companion object {
        @Volatile private var fbLiveCache: Boolean? = null
        @Volatile private var fbLiveAt = 0L
    }
    private var dangerCard: LinearLayout? = null
    private lateinit var resultText: TextView
    private var pairBody: LinearLayout? = null
    private var keyBoxRef: android.widget.EditText? = null
    private var keyStatusRef: TextView? = null
    @Volatile private var pageVisible = false

    private data class Step(val title: String, val body: String, val command: String? = null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Guide", "How it works",
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Termux SSH guide") })
        if (Store.get(this, Store.K_MUSE_TOKEN) == null) {
            val open = Ui.card(root)
            Ui.label(open, "First: your Muse account")
            Ui.text(open, "No Muse account is connected yet. " +
                "Open your Muse account first — it takes a " +
                "minute. When you are done, come back to this " +
                "page and continue with the Termux steps below.",
                15f, p.text, bold = true)
            Ui.primaryButton(open, "Open my Muse account") {
                try {
                    startActivity(android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://muse.ai")))
                } catch (e: Exception) {
                    Toast.makeText(this, "No browser found",
                        Toast.LENGTH_SHORT).show()
                }
            }
            Ui.text(open, "Already have Muse? Then skip this " +
                "card and start from step 1.", 13.5f, p.textDim)
        }
        val story = Ui.card(root)
        Ui.label(story, "The story in 10 seconds")
        Ui.text(story, "📱 Your phone  →  ☁️ your Google bridge  →  🤖 Muse", 16f, p.text, bold = true)
        Ui.text(story, "Termux is a small computer inside your phone. " +
            "Muse works there — so we wake it up once, give Muse " +
            "its key, and after that everything is automatic.")
        Ui.text(story, "Green tick = done. The app checks by itself.", 13.5f, p.success)
        val power = PowerMode.shizukuGranted() ||
            Store.get(this, Store.K_ADB_STATE) == "connected"
        if (power) {
            Ui.text(story, "⚡ Shizuku/ADB connected — auto setup is " +
                "available, you do not need the manual steps below.",
                14.5f, p.success)
            Ui.primaryButton(story, "Auto setup (recommended)") {
                autoSetup(story)
            }
        } else {
            Ui.text(story, "💡 Tip: connect Shizuku or ADB first " +
                "(Settings → Power) and your work becomes easy — " +
                "the app can then set up Termux by itself.",
                14f, p.accent)
        }

        val steps = listOf(
            Step(termuxTitle(),
                "Install Termux from a trusted source (F-Droid or the official GitHub releases)."),
            Step("Give Muse its key — one command does all",
                "1) Copy the message below and send it to Muse. " +
                    "2) Muse replies with its key in a code " +
                    "block — tap its copy button. 3) Come back " +
                    "here: the app reads the copied key by " +
                    "itself, checks it, and makes ONE command " +
                    "that installs OpenSSH, sets the key, " +
                    "starts sshd and the watcher. 4) Paste it " +
                    "in Termux, press Enter. With ADB/Shizuku " +
                    "connected, Auto setup above does it for you."),
        )
        steps.forEachIndexed { i, step ->
            val card = stepCard(root, i + 1, step)
            if (i == 1) {
                Ui.ghostButton(card, "Copy message to ask Muse for its key") {
                    copyText("Ask Muse for its public key",
                        "Give me your SSH public key. If you do " +
                        "not have one yet, generate it first " +
                        "with: ssh-keygen -t ed25519 -f " +
                        "~/.ssh/id_ed25519 -N '' — then reply " +
                        "with ONLY the contents of " +
                        "~/.ssh/id_ed25519.pub inside a code " +
                        "block, so I can copy it with one tap. " +
                        "The line starts with ssh-ed25519.")
                }
                val keyBox = android.widget.EditText(this).apply {
                    hint = "Paste Muse's key here (ssh-ed25519 ...)"
                    setTextColor(p.text)
                    setHintTextColor(p.textDim)
                    background = Ui.rounded(this@GuideActivity,
                        p.bgTop, 14, p.surfaceStroke)
                    setPadding(Ui.dp(this@GuideActivity, 16),
                        Ui.dp(this@GuideActivity, 14),
                        Ui.dp(this@GuideActivity, 16),
                        Ui.dp(this@GuideActivity, 14))
                }
                card.addView(keyBox)
                keyBoxRef = keyBox
                keyStatusRef = Ui.text(card,
                    "Waiting for Muse's key… copy it from " +
                        "Muse's reply and come back here.", 13.5f)
                Ui.primaryButton(card,
                    "Check key + copy one setup command") {
                    val key = keyBox.text.toString().trim()
                    val problem = keyProblem(key)
                    if (problem != null) {
                        keyStatusRef?.text = "⚠ " + problem
                        Toast.makeText(this, problem,
                            Toast.LENGTH_LONG).show()
                    } else {
                        Store.put(this, Store.K_CALLER_KEY, key)
                        copyText("Termux setup command",
                            oneCommand(key))
                        keyStatusRef?.text =
                            "✓ Key looks good. One command " +
                                "copied — paste it in Termux and " +
                                "press Enter. You should see " +
                                "BRIDGE-READY at the end."
                    }
                }
                Ui.text(card, "One-time, for auto account change: " +
                    "with ADB or Shizuku connected, run this once " +
                    "in Termux. After that, selecting a Muse " +
                    "account in the app changes the key in the " +
                    "background — no Termux setup again.", 14f)
                Ui.ghostButton(card, "Copy watcher command") {
                    copyText("key watcher",
                        "mkdir -p ~/.termux/boot ~/.local/bin && " +
                        "printf '%s\\n' \"#!\$PREFIX/bin/sh\" " +
                        "'while true; do if grep -q ^ssh- /data/local/tmp/muse-bridge-active-key 2>/dev/null; then " +
                        "cp /data/local/tmp/muse-bridge-active-key ~/.ssh/authorized_keys; " +
                        "chmod 600 ~/.ssh/authorized_keys; " +
                        ": > /data/local/tmp/muse-bridge-active-key; fi; sleep 2; done' " +
                        "> ~/.local/bin/muse-bridge-key-watch && " +
                        "chmod +x ~/.local/bin/muse-bridge-key-watch && " +
                        "nohup ~/.local/bin/muse-bridge-key-watch >/dev/null 2>&1 & echo WATCHER-ON")
                }
                val next = Ui.card(root)
                Ui.label(next, "Next: connect Muse")
                Ui.text(next, "Your pair (bridge URL + token) " +
                    "lives on the Connect Muse page — give it " +
                    "to Muse from there, with the setup zip.")
                Ui.primaryButton(next, "Open Connect Muse") {
                    startActivity(android.content.Intent(
                        this@GuideActivity,
                        TokensActivity::class.java))
                }
            }
        }

        // — Step 5: the live test —
        val test = Ui.card(root)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(numberBadge(5))
        Ui.text(head, "  Test the connection", 16.5f, p.text, bold = true)
        test.addView(head)
        Ui.text(test, "This asks the SSH server on this very phone to say hello.")
        resultChip = Ui.chip(test, "TESTING…", p.textDim)
        resultText = Ui.text(test, "", 14f)
        Ui.ghostButton(test, "Test again") { runTest() }

        // Danger zone: only visible while SSH is actually installed/up.
        val danger = Ui.card(root)
        danger.setBackgroundColor(android.graphics.Color.rgb(69, 10, 10))
        Ui.text(danger, "⚠ Danger zone — uninstall SSH", 16.5f,
            android.graphics.Color.rgb(248, 113, 113), bold = true)
        Ui.text(danger, "Removes the SSH server from Termux. " +
            "Muse will no longer be able to work on this phone.",
            14f, android.graphics.Color.rgb(254, 202, 202))
        Ui.ghostButton(danger, "How to uninstall SSH") {
            Ui.dialog(this, "Uninstall SSH from Termux",
                "This is not one tap — follow the steps:\n\n" +
                "1. Tap Copy command below\n" +
                "2. Open Termux, paste, press Enter\n" +
                "3. Termux asks to confirm — type y\n\n" +
                "Command: pkg uninstall openssh",
                "Copy command", {
                    copyText("uninstall ssh", "pkg uninstall openssh")
                    try {
                        startActivity(packageManager
                            .getLaunchIntentForPackage("ai.antigem")
                            ?: packageManager
                                .getLaunchIntentForPackage("com.termux"))
                    } catch (e: Exception) { }
                }, "Cancel", {})
        }
        danger.visibility = android.view.View.GONE
        dangerCard = danger

        Ui.animateIn(root)
    }

    /** Live tests run only while this page is open: every 3s,
     *  updating only the card that shows the result, never the
     *  whole page. Leaving the page stops them. */
    private fun keyProblem(key: String): String? {
        if (key.isEmpty())
            return "No key yet — copy Muse's key first."
        val parts = key.split(Regex("\\s+"))
        if (parts.size < 2 || !parts[0].startsWith("ssh-"))
            return "This does not look like a key. It must " +
                "start with ssh-ed25519 — copy the whole line."
        val blob = parts[1]
        if (blob.length < 60 ||
            !blob.all { it.isLetterOrDigit() || it in "+/=" })
            return "The key looks cut off or damaged — " +
                "copy the full line again."
        return try {
            android.util.Base64.decode(blob,
                android.util.Base64.DEFAULT)
            null
        } catch (e: Exception) {
            "The key is damaged (not valid base64) — " +
                "copy it again from Muse's reply."
        }
    }

    private fun oneCommand(key: String): String =
        "pkg update && pkg upgrade -y && pkg install -y openssh && mkdir -p ~/.ssh " +
            "~/.local/bin && printf '%s\n' '" + key +
            "' > ~/.ssh/authorized_keys && chmod 700 " +
            "~/.ssh && chmod 600 ~/.ssh/authorized_keys " +
            "&& printf '%s\n' \"#!\$PREFIX/bin/sh\" " +
            "'while true; do if grep -q ^ssh- " +
            "/data/local/tmp/muse-bridge-active-key " +
            "2>/dev/null; then cp " +
            "/data/local/tmp/muse-bridge-active-key " +
            "~/.ssh/authorized_keys; chmod 600 " +
            "~/.ssh/authorized_keys; : > " +
            "/data/local/tmp/muse-bridge-active-key; " +
            "fi; sleep 2; done' > " +
            "~/.local/bin/muse-bridge-key-watch && " +
            "chmod +x ~/.local/bin/muse-bridge-key-watch " +
            "&& (pgrep -f muse-bridge-key-watch " +
            ">/dev/null || nohup " +
            "~/.local/bin/muse-bridge-key-watch " +
            ">/dev/null 2>&1 &) && sshd && " +
            "echo BRIDGE-READY"

    override fun onResume() {
        super.onResume()
        pageVisible = true
        // Muse's key copied from its reply: pick it up
        // automatically, check it, show the verdict.
        try {
            val cm = getSystemService(
                android.content.ClipboardManager::class.java)
            val clip = cm.primaryClip?.getItemAt(0)
                ?.coerceToText(this)?.toString()?.trim()
            val box = keyBoxRef
            if (clip != null && box != null &&
                clip.startsWith("ssh-") &&
                box.text.toString().trim() != clip) {
                box.setText(clip)
                val problem = keyProblem(clip)
                keyStatusRef?.text = if (problem == null)
                    "✓ Key copied from Muse and checked — " +
                        "tap the button below to copy the " +
                        "one setup command."
                else "⚠ " + problem
            }
        } catch (e: Exception) { }
        thread {
            while (pageVisible) {
                runTest()
                checkFirebaseLive()
                try { Thread.sleep(3000) }
                catch (_: InterruptedException) { break }
            }
        }
    }

    override fun onPause() {
        pageVisible = false
        super.onPause()
    }

    private fun checkFirebaseLive() {
        if (fbChecking) return
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        if (url.isEmpty() || !SetupState.firebaseReady(this)) return
        fbChecking = true
        val before = fbLive
        val now = HealthCheck.firebaseSelfTest(this)
        fbLive = now
        fbChecking = false
        if (now != before) runOnUiThread { renderPairBody() }
    }

    /** The Muse pair lives here, at the step where it is needed. */
    private fun pairCard(root: LinearLayout) {
        val pair = Ui.card(root)
        Ui.label(pair, "Your Muse pair — always here")
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        pair.addView(body)
        pairBody = body
        renderPairBody()
    }

    /** Rebuilds only the pair card body, in place. */
    private fun renderPairBody() {
        val pair = pairBody ?: return
        pair.removeAllViews()
        val p = Ui.palette(this)
        val url = Store.get(this, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        if (url.isEmpty()) {
            Ui.text(pair, "Finish setup first — your pair appears here.")
            return
        }
        if (!SetupState.firebaseReady(this)) {
            Ui.text(pair, "⚠ Pair incomplete — Firebase is not " +
                "ready yet, so this pair cannot be used. Finish " +
                "setup step 6 (Firebase) first; then copy opens " +
                "here.", 15f, p.error, bold = true)
            Ui.primaryButton(pair, "Finish setup (step 6 · Firebase)") {
                startActivity(android.content.Intent(this,
                    SetupActivity::class.java))
            }
            return
        }
        // Live pair gating (plan step 7), same as Connect Muse.
        if (fbLive != true) {
            Ui.text(pair, when (fbLive) {
                false -> "⚠ Pair hidden — Firebase refused the " +
                    "live test. Fix setup step 6.5 (rules); this " +
                    "card re-checks every few seconds."
                else -> "◐ Checking Firebase live… the pair " +
                    "appears only when the test passes."
            }, 15f, p.error, bold = true)
            return
        }
        Ui.text(pair, "Bridge URL", 13f, p.text, bold = true)
        Ui.text(pair, url, 13f)
        Ui.ghostButton(pair, "Copy URL") { copyText("Bridge URL", url) }
        Ui.text(pair, "Muse token", 13f, p.text, bold = true)
        Ui.text(pair, token, 13f)
        Ui.ghostButton(pair, "Copy token") { copyText("Muse token", token) }
        Ui.text(pair, "Give Muse BOTH — one alone is not " +
            "enough: ① Download the setup package (zip) below " +
            "and send the file  ② Copy the message and paste " +
            "it with the zip  ③ Muse connects by itself.",
            14f, p.text)
        Ui.primaryButton(pair, "Copy message for Muse") {
            copyText("Muse Bridge pair",
                "Connect to my phone with Muse Bridge. First read the guide at " +
                "https://gist.github.com/nmruddrobd/475e1c95d347bf0c5c25f55670e39aaf and follow it. " +
                SetupPackage.MESSAGE_LINE + " " +
                "My pair:\nURL: $url\nToken: $token")
        }
        Ui.ghostButton(pair, "Download setup package for Muse") {
            SetupPackage.download(this)
        }
    }

    private fun copyText(label: String, value: String) {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
        android.widget.Toast.makeText(this, "Copied", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun autoSetup(card: LinearLayout) {
        val p = Ui.palette(this)
        val status = Ui.text(card, "Working…", 14f, p.accent)
        thread {
            val cmds = listOf(
                "am start -n ai.antigem/.app.TermuxActivity",
                "input text 'pkg update && pkg upgrade -y && pkg install openssh -y; sshd'",
                "input keyevent 66"
            )
            var ok = true
            for (c in cmds) {
                val r = PowerMode.shizukuShell(this, c)
                if (r.startsWith("ERROR")) { ok = false; break }
                Thread.sleep(1200)
            }
            runOnUiThread {
                status.text = if (ok)
                    "Auto setup sent to Termux — give it a minute, " +
                    "then tap Test again below."
                else "Auto setup could not run — use the manual " +
                    "steps below."
                runTest()
            }
        }
    }

    private fun termuxTitle(): String {
        val installed = try {
            packageManager.getPackageInfo("com.termux", 0); true
        } catch (e: Exception) {
            try { packageManager.getPackageInfo("ai.antigem", 0); true }
            catch (e2: Exception) { false }
        }
        return if (installed) "Termux ✓ installed" else "Install Termux"
    }

    private fun numberBadge(n: Int): TextView {
        val p = Ui.palette(this)
        return TextView(this).apply {
            text = n.toString()
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(p.onAccent)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            background = Ui.rounded(this@GuideActivity, p.accent, 20)
            layoutParams = LinearLayout.LayoutParams(Ui.dp(this@GuideActivity, 30), Ui.dp(this@GuideActivity, 30))
        }
    }

    private fun stepCard(root: LinearLayout, n: Int, step: Step): LinearLayout {
        val p = Ui.palette(this)
        val card = Ui.card(root)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(numberBadge(n))
        Ui.text(head, "  " + step.title, 16.5f, p.text, bold = true)
        card.addView(head)
        Ui.text(card, step.body)
        if (step.command != null) {
            val cmd = TextView(this).apply {
                text = step.command
                textSize = 15f
                typeface = Typeface.MONOSPACE
                setTextColor(p.accent)
                background = Ui.rounded(this@GuideActivity, p.bgTop, 10, p.surfaceStroke)
                setPadding(Ui.dp(this@GuideActivity, 12), Ui.dp(this@GuideActivity, 10),
                    Ui.dp(this@GuideActivity, 12), Ui.dp(this@GuideActivity, 10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, Ui.dp(this@GuideActivity, 8), 0, Ui.dp(this@GuideActivity, 4)) }
            }
            card.addView(cmd)
            Ui.ghostButton(card, "Copy command") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("command", step.command))
                Toast.makeText(this, "Copied — paste it in Termux", Toast.LENGTH_SHORT).show()
            }
        }
        return card
    }

    private fun runTest() {
        val p = Ui.palette(this)
        thread {
            val banner = SshCheck.banner()
            runOnUiThread {
                dangerCard?.visibility = if (banner != null)
                    android.view.View.VISIBLE else android.view.View.GONE
                if (banner != null) {
                    resultChip.text = "●  SSHD IS UP"
                    resultChip.setTextColor(p.success)
                    resultText.text = "Banner: $banner — this phone is ready to be bridged."
                    resultText.setTextColor(p.textDim)
                } else {
                    resultChip.text = "●  SSHD NOT REACHABLE"
                    resultChip.setTextColor(p.error)
                    resultText.text = "Check: is Termux open? Did you run  sshd  (step 4)? " +
                        "Then test again."
                    resultText.setTextColor(p.textDim)
                }
            }
        }
    }
}
