package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import kotlin.concurrent.thread

/** Usage list — who used a token, when, and what happened.
 *  Rows come from the Log tab of the owner's sheet, newest first. */
class UsageActivity : Activity() {

    private lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Log", "Usage",
            drawer = { side, layout ->
                AppDrawer.build(this, side, layout, "Usage") })
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body)
        Ui.animateIn(root)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        body.removeAllViews()
        val p = Ui.palette(this)
        if (!Store.isSetUp(this)) {
            val card = Ui.card(body)
            Ui.text(card, "Nothing here yet", 18f, p.text, bold = true)
                .apply { gravity = Gravity.CENTER }
            Ui.text(card, "When a token is used, the bridge script writes a line " +
                "in the log — the name on the token, the time, and the action. " +
                "Finish setup first.", 14.5f).apply { gravity = Gravity.CENTER }
            addTechnicalLog(BridgeLog.read(this))
            return
        }
        val loading = Ui.card(body)
        Ui.text(loading, "Loading usage from your bridge…", 14.5f)
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val token = Store.get(this, Store.K_MUSE_TOKEN)!!
                val res = BridgeClient.call(this, url, token, "usage_log")
                val arr = res.optJSONArray("entries")
                val rows = mutableListOf<List<String>>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    rows.add(listOf(o.optString("time"),
                        o.optString("label"), o.optString("action"),
                        o.optString("result")))
                }
                runOnUiThread { showRows(rows) }
            } catch (e: Exception) {
                runOnUiThread {
                    body.removeAllViews()
                    val card = Ui.card(body)
                    Ui.text(card, "Could not load usage: ${e.message}", 14.5f, p.error)
                    addTechnicalLog(BridgeLog.read(this))
                }
            }
        }
    }

    private fun showRows(rows: List<List<String>>) {
        body.removeAllViews()
        val p = Ui.palette(this)
        val summary = Ui.card(body)
        Ui.label(summary, "Summary")
        val bridgeOn = Store.get(this, Store.K_BRIDGE_ON) == "1"
        Ui.text(summary, if (bridgeOn) "● Bridge is ON" else "○ Bridge is OFF",
            15f, if (bridgeOn) p.success else p.textDim, bold = true)
        val last = rows.lastOrNull()
        Ui.text(summary, if (last == null) "No remote calls recorded yet."
            else "Recent calls: ${rows.size} · Last: ${last.getOrElse(1) { "" }} (${last.getOrElse(2) { "" }})",
            13.5f, p.textDim)
        addTechnicalLog(BridgeLog.read(this))

        if (rows.isEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "No usage yet. When Muse (or any caller) uses a " +
                "token, it will appear here under that name.", 14.5f)
        } else {
            for (row in rows.reversed().take(50)) {
                val time = row.getOrElse(0) { "" }
                val label = row.getOrElse(1) { "" }
                val action = row.getOrElse(2) { "" }
                val result = row.getOrElse(3) { "" }
                val card = Ui.card(body, marginBottom = 10)
                val head = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                Ui.text(head, label, 16f, p.text, bold = true)
                Ui.chip(head, action, p.accent)
                card.addView(head)
                Ui.text(card, "$time  ·  $result", 13f)
            }
        }
    }

    private fun addTechnicalLog(local: List<String>) {
        if (local.isEmpty()) return
        val wrap = Ui.card(body)
        val logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        local.take(40).forEach { Ui.text(logBox, it, 12.5f) }
        lateinit var btn: android.widget.Button
        btn = Ui.ghostButton(wrap, "Show technical log (${local.size})") {
            val show = logBox.visibility != android.view.View.VISIBLE
            logBox.visibility = if (show) android.view.View.VISIBLE
                else android.view.View.GONE
            btn.text = if (show) "Hide technical log"
                else "Show technical log (${local.size})"
        }
        wrap.addView(logBox)
    }
}
