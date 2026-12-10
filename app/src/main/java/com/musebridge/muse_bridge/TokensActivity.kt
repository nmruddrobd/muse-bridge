package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Toast

/** Token list — one token per caller, each with a human label.
 *  TODO Step 3: read/write the Tokens tab of the owner's sheet;
 *  creating a token generates a secure random value, stores only its
 *  SHA-256 hash in the sheet, and shows the plain token exactly once. */
class TokensActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        val root = Ui.screen(this, "Keys", "Tokens")

        val empty = Ui.card(root)
        empty.addView(BridgeArtView(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 110)))
        Ui.text(empty, "No tokens yet", 18f, p.text, bold = true).apply { gravity = Gravity.CENTER }
        Ui.text(empty, "Each caller — for example Muse — gets their own token with their " +
            "name on it. Whoever uses a token appears in Usage under that name, and any " +
            "single token can be revoked without touching the others.",
            14.5f).apply { gravity = Gravity.CENTER }

        Ui.primaryButton(root, "+  New token") {
            Toast.makeText(this, "Token creation arrives with Step 3", Toast.LENGTH_LONG).show()
        }
        Ui.animateIn(root)
    }
}
