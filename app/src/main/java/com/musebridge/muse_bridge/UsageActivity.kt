package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout

/** Usage list — who used a token, when, and what happened.
 *  TODO Step 3: rows come from the Log + Requests tabs of the sheet,
 *  e.g. "Muse — 13:58 — connection request". */
class UsageActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Log", "Usage")

        val empty = Ui.card(root)
        empty.addView(BridgeArtView(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 110)))
        Ui.text(empty, "Nothing here yet", 18f, p.text, bold = true).apply { gravity = Gravity.CENTER }
        Ui.text(empty, "When a token is used, the bridge script writes a line in the log — " +
            "the name on the token, the time, and the action. Those lines will appear here, " +
            "newest first.", 14.5f).apply { gravity = Gravity.CENTER }

        Ui.animateIn(root)
    }
}
