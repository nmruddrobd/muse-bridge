package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout

/** Server option system (owner's design 2026-12-13): drawer
 *  "Server" tab with two sub-tabs —
 *  Own server: Firebase in the user's own Google account,
 *  private, nobody else in between (the current transport).
 *  Other server: a borrowed free public MQTT broker
 *  (HiveMQ / EMQX) — no account, ready in one click, the
 *  secret topic name is the private space. Public broker
 *  means other people share the server, so payloads must be
 *  encrypted with the token before this transport is used;
 *  the choice is recorded here and in the Continue-setup
 *  popup, and setup follows the chosen server. */
class ServerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Server", "Where your data travels",
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Server") })

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL }
        root.addView(tabBar)
        val ownBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        val otherBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }
        val tabOwn = Button(this).apply {
            text = "Own server"; isAllCaps = false; textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0,
                Ui.dp(this@ServerActivity, 48), 1f)
        }
        val tabOther = Button(this).apply {
            text = "Other server"; isAllCaps = false; textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0,
                Ui.dp(this@ServerActivity, 48), 1f)
        }
        tabBar.addView(tabOwn); tabBar.addView(tabOther)
        root.addView(ownBox); root.addView(otherBox)

        fun chosen() = Store.get(this, "server_choice") ?: "own"
        fun show(which: Int) {
            ownBox.visibility = if (which == 0)
                android.view.View.VISIBLE else android.view.View.GONE
            otherBox.visibility = if (which == 1)
                android.view.View.VISIBLE else android.view.View.GONE
            listOf(tabOwn, tabOther).forEachIndexed { i, b ->
                if (i == which) {
                    b.setTextColor(p.onAccent)
                    b.background = Ui.rounded(this, p.accent, 14)
                } else {
                    b.setTextColor(p.textDim)
                    b.background = Ui.rounded(this, p.surface, 14,
                        p.surfaceStroke)
                }
            }
        }
        tabOwn.setOnClickListener { show(0) }
        tabOther.setOnClickListener { show(1) }

        // ---- Own server: Firebase ----
        val own = Ui.card(ownBox)
        Ui.text(own, "Own server — Firebase", 17f, p.text, bold = true)
        Ui.text(own, "Your own Firebase Realtime Database, inside " +
            "your own Google account. Nobody else is in between — " +
            "the safest choice, and the one setup step 6 builds. " +
            "Free Spark plan is plenty for one bridge.")
        Ui.text(own, if (SetupState.firebaseReady(this))
            "● Firebase ready — this server is live."
            else "○ Firebase not ready yet — finish setup step 6.",
            14.5f, p.accent, bold = true)
        Ui.primaryButton(own,
            if (chosen() == "own") "✓ Own server chosen"
            else "Use Own server") {
            Store.put(this, "server_choice", "own")
            recreate()
        }
        Ui.ghostButton(own, "Open setup step 6 · Firebase") {
            startActivity(Intent(this, SetupActivity::class.java)
                .putExtra("goto_step", 5))
        }

        // ---- Other server: free public MQTT broker ----
        val other = Ui.card(otherBox)
        Ui.text(other, "Other server — free MQTT broker", 17f,
            p.text, bold = true)
        Ui.text(other, "A borrowed free server: the public MQTT " +
            "brokers of HiveMQ (broker.hivemq.com) and EMQX " +
            "(broker.emqx.io). No account, no signup — ready in " +
            "one click. Your private space is a secret topic " +
            "name made from your token; nobody can guess it.")
        Ui.text(other, "⚠ Honest warning: it is a public server " +
            "other people also use, so everything must travel " +
            "encrypted with your token. Own server (Firebase) " +
            "is more private; Other server is easier.", 14.5f,
            p.error, bold = true)
        Ui.primaryButton(other,
            if (chosen() == "other") "✓ Other server chosen"
            else "Use Other server (one click)") {
            Store.put(this, "server_choice", "other")
            recreate()
        }
        Ui.text(other, "Choosing here records your server; " +
            "Continue setup then follows this choice.", 13.5f)

        show(if (chosen() == "other") 1 else 0)
        Ui.animateIn(root)
    }
}
