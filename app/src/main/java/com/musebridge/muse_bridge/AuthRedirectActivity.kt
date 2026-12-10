package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** The browser page after sign-in bounces back here via the app scheme.
 *  The token exchange already happened in the loopback listener; this
 *  just routes: setup if the bridge isn't built yet, home otherwise. */
class AuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val error = Store.get(this, Store.K_AUTH_ERROR)
        if (error != null) {
            Store.remove(this, Store.K_AUTH_ERROR)
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        }
        val next = if (Store.isSignedIn(this) && !Store.isSetUp(this))
            SetupActivity::class.java else MainActivity::class.java
        startActivity(Intent(this, next).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }
}
