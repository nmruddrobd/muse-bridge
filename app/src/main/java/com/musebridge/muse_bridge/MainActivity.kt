package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** Muse Bridge — home screen (Step 2 Kotlin skeleton).
 *  Real Google sign-in and the automatic sheet/script setup land in
 *  Step 3; the buttons below already lead to the real screens. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.screen(this, "Muse Bridge")
        Ui.text(root, "Your phone. Your server. No one else in between.", 16f)
        Ui.text(root, "Server status: not set up yet (Step 3).", 15f, Ui.TEAL)
        Ui.button(root, "Sign in with Google") {
            Toast.makeText(this, "Google sign-in arrives in Step 3", Toast.LENGTH_LONG).show()
        }
        Ui.button(root, "Tokens") { startActivity(Intent(this, TokensActivity::class.java)) }
        Ui.button(root, "Usage") { startActivity(Intent(this, UsageActivity::class.java)) }
        Ui.button(root, "Termux SSH guide") { startActivity(Intent(this, GuideActivity::class.java)) }
    }
}
