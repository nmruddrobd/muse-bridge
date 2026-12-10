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

    private lateinit var statusDotHolder: LinearLayout
    private lateinit var statusWord: TextView
    private lateinit var statusDetail: TextView
    private lateinit var serverLine: TextView
    private lateinit var primaryBtn: Button
    private lateinit var pasteBtn: Button
    private lateinit var signOutBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Muse Bridge", "Your private bridge")

        // — Hero —
        val hero = Ui.card(root)
        hero.addView(BridgeArtView(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 150)))
        Ui.text(hero, "Your phone. Your server.", 19f, p.text, bold = true).apply {
            gravity = Gravity.CENTER
        }
        Ui.text(hero, "No one else in between — no Tailscale server, no relay, no VPS. " +
            "Just this phone and the callers you name.", 14f).apply { gravity = Gravity.CENTER }

        // — Live status —
        val status = Ui.card(root)
        Ui.label(status, "Bridge status")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDotHolder = LinearLayout(this)
        row.addView(statusDotHolder)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@MainActivity, 10), 0, 0, 0)
        }
        statusWord = Ui.text(texts, "Checking Termux SSH…", 16f, p.text, bold = true)
        statusDetail = Ui.text(texts, "One moment — asking sshd on this phone.", 13.5f)
        row.addView(texts)
        status.addView(row)
        serverLine = Ui.text(status, "", 13.5f)
        setDot(p.textDim)

        // — Primary action (follows sign-in / setup state) —
        primaryBtn = Ui.primaryButton(root, "Sign in with Google") {
            when {
                !Store.isSignedIn(this) -> {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
                    }
                    Auth.startSignIn(this)
                }
                else -> startActivity(Intent(this, SetupActivity::class.java))
            }
        }
        pasteBtn = Ui.ghostButton(root, "Browser didn't come back? Paste the link") {
            askPasteLink()
        }
        signOutBtn = Ui.ghostButton(root, "Sign out") { confirmSignOut() }

        // — Rooms —
        Ui.navRow(root, "Tk", "Tokens", "One named key per caller — Muse gets its own") {
            startActivity(Intent(this, TokensActivity::class.java))
        }
        Ui.navRow(root, "Us", "Usage", "Who used the bridge, and when") {
            startActivity(Intent(this, UsageActivity::class.java))
        }
        Ui.navRow(root, "Sh", "Termux SSH guide", "Five steps, with a live sshd test") {
            startActivity(Intent(this, GuideActivity::class.java))
        }

        Ui.animateIn(root)
    }

    override fun onResume() {
        super.onResume()
        val p = Ui.palette(this)
        val signedIn = Store.isSignedIn(this)
        val setUp = Store.isSetUp(this)
        val email = Store.get(this, Store.K_EMAIL)
        primaryBtn.text = when {
            !signedIn -> "Sign in with Google"
            !setUp -> "Continue setup"
            else -> "Show my Muse token"
        }
        serverLine.text = when {
            !signedIn -> "Google bridge: not signed in yet."
            !setUp -> "Google bridge: signed in" +
                (if (email != null) " as $email" else "") + " — setup not finished."
            else -> "Google bridge: live in your account" +
                (if (email != null) " ($email)" else "") + "."
        }
        serverLine.setTextColor(if (setUp) p.success else p.textDim)
        // Rescue path: a sign-in was started but never landed.
        pasteBtn.visibility =
            if (!signedIn && Store.get(this, Store.K_OAUTH_STATE) != null)
                android.view.View.VISIBLE else android.view.View.GONE
        signOutBtn.visibility =
            if (signedIn) android.view.View.VISIBLE else android.view.View.GONE
        if (signedIn) {
            signOutBtn.text = "Sign out" +
                (if (email != null) " ($email)" else "")
        }

        thread {
            val banner = SshCheck.banner()
            runOnUiThread {
                if (banner != null) {
                    setDot(p.success)
                    statusWord.text = "SSH is awake on this phone"
                    statusWord.setTextColor(p.text)
                    statusDetail.text = banner
                    statusDetail.setTextColor(p.success)
                } else {
                    setDot(p.error)
                    statusWord.text = "SSH is asleep"
                    statusDetail.text = "Open Termux and run  sshd  — the guide walks you through it."
                    statusDetail.setTextColor(p.textDim)
                }
            }
        }
    }

    private fun confirmSignOut() {
        val email = Store.get(this, Store.K_EMAIL)
        android.app.AlertDialog.Builder(this)
            .setTitle("Sign out?")
            .setMessage(
                "This removes " + (email ?: "your account") + " from this phone " +
                "and revokes the app's Google permission.\n\n" +
                "The bridge Sheet and Script stay in that Google account. " +
                "Signing in again will run setup afresh and create a new bridge.")
            .setPositiveButton("Sign out") { _, _ ->
                thread {
                    Auth.signOut(this)
                    runOnUiThread {
                        android.widget.Toast.makeText(
                            this, "Signed out", android.widget.Toast.LENGTH_SHORT).show()
                        onResume()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askPasteLink() {
        val input = android.widget.EditText(this).apply {
            hint = "http://127.0.0.1:8765/oauth2redirect?code=…"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Paste the redirect link")
            .setMessage("In the browser, copy the whole 127.0.0.1 address " +
                "(it contains your sign-in code) and paste it here.")
            .setView(input)
            .setPositiveButton("Finish sign-in") { _, _ ->
                val pasted = input.text.toString()
                thread {
                    val error = Auth.exchangePasted(this, pasted)
                    runOnUiThread {
                        if (error != null) {
                            android.widget.Toast.makeText(
                                this, error, android.widget.Toast.LENGTH_LONG).show()
                        } else if (!Store.isSetUp(this)) {
                            startActivity(Intent(this, SetupActivity::class.java))
                        } else {
                            onResume()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setDot(color: Int) {
        statusDotHolder.removeAllViews()
        statusDotHolder.addView(PulseDotView(this, color),
            LinearLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26)))
    }
}
