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
        val local = BridgeLog.read(this)
        if (local.isNotEmpty()) {
            val card = Ui.card(body)
            Ui.label(card, "On this phone")
            local.take(30).forEach { Ui.text(card, it, 13f) }
        }
        if (!Store.isSetUp(this)) {
            val card = Ui.card(body)
            Ui.text(card, "Nothing here yet", 18f, p.text, bold = true)
                .apply { gravity = Gravity.CENTER }
            Ui.text(card, "When a token is used, the bridge script writes a line " +
                "in the log — the name on the token, the time, and the action. " +
                "Finish setup first.", 14.5f).apply { gravity = Gravity.CENTER }
            return
        }
        val loading = Ui.card(body)
        Ui.text(loading, "Loading usage from your bridge…", 14.5f)
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)!!
                val token = Store.get(this, Store.K_MUSE_TOKEN)!!
                val res = BridgeClient.call(url, token, "usage_log")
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
                }
            }
        }
    }

    private fun showRows(rows: List<List<String>>) {
        body.removeAllViews()
        val p = Ui.palette(this)
        val local = BridgeLog.read(this)
        if (local.isNotEmpty()) {
            val card = Ui.card(body)
            Ui.label(card, "On this phone")
            local.take(30).forEach { Ui.text(card, it, 13f) }
        }
        if (rows.isEmpty()) {
            val card = Ui.card(body)
            Ui.text(card, "No usage yet. When Muse (or any caller) uses a " +
                "token, it will appear here under that name.", 14.5f)
            return
        }
        for (row in rows.reversed().take(100)) {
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
