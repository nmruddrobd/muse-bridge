package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

/** Muse Bridge — home.
 *  Hero with the living bridge mark, a live Termux-SSH status card
 *  (the same banner check as the guide), then the way into each room.
 *  Real Google sign-in and the automatic sheet/script setup land in
 *  Step 3; until then the status card says so honestly. */
class MainActivity : Activity() {

    private lateinit var statusDotHolder: LinearLayout
    private lateinit var statusWord: TextView
    private lateinit var statusDetail: TextView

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
        Ui.text(status, "Server (sheet + script) arrives in Step 3 — the SSH half " +
            "of the bridge is already testable below.", 13.5f)
        setDot(p.textDim)

        // — Primary action —
        Ui.primaryButton(root, "Sign in with Google") {
            Toast.makeText(this, "Google sign-in arrives in Step 3", Toast.LENGTH_LONG).show()
        }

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

    private fun setDot(color: Int) {
        statusDotHolder.removeAllViews()
        statusDotHolder.addView(PulseDotView(this, color),
            LinearLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26)))
    }
}
