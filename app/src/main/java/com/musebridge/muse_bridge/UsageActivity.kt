package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle

/** Usage list — who used a token, when, and what happened.
 *  TODO Step 3: rows come from the Log + Requests tabs of the sheet,
 *  e.g. "Muse — 13:58 — connection request". */
class UsageActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Usage")
        Ui.text(root, "Nothing here yet.\n\nWhen a token is used, the bridge script writes a line in the log — the name on the token, the time, and the action. Those lines will appear here.")
    }
}
