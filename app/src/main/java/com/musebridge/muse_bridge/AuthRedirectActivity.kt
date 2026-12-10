package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

/** Receives the OAuth redirect from the browser, exchanges the code
 *  for tokens, then continues into setup (or home if already set up). */
class AuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri == null) {
            goHome("Sign-in link was empty — please try again.")
            return
        }
        thread {
            val error = Auth.handleRedirect(this, uri)
            runOnUiThread {
                if (error != null) {
                    goHome(error)
                } else {
                    val next = if (Store.isSetUp(this)) MainActivity::class.java
                               else SetupActivity::class.java
                    startActivity(Intent(this, next).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    })
                    finish()
                }
            }
        }
    }

    private fun goHome(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        startActivity(Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        finish()
    }
}
