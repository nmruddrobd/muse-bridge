package com.musebridge.muse_bridge

import android.app.Activity
import android.os.Bundle
import android.widget.Toast

/** Token list — one token per caller, each with a human label.
 *  TODO Step 3: read/write the Tokens tab of the owner's sheet;
 *  creating a token generates a secure random value, stores only its
 *  SHA-256 hash in the sheet, and shows the plain token exactly once. */
class TokensActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Tokens")
        Ui.text(root, "No tokens yet.\n\nEach caller (for example Muse) gets their own token with their name on it. Whoever uses a token appears in Usage under that name.")
        Ui.button(root, "+ New token") {
            Toast.makeText(this, "Token creation arrives with Step 3", Toast.LENGTH_LONG).show()
        }
    }
}
