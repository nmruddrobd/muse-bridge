package com.musebridge.muse_bridge

import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.EditText
import android.widget.Toast

/** Identity only (docs/NEW-DESIGN-PLAN.md step 1).
 *
 *  The user picks their Gmail from accounts already on the phone via
 *  Android's account picker. The app receives ONLY the email address:
 *  no password, no token, no Google permission, no consent screen.
 *  The email exists so every setup link opens under that exact
 *  account (?authuser=<email>) — never the wrong one. */
object EmailPicker {

    const val REQ_PICK_EMAIL = 4243

    fun current(ctx: android.content.Context): String? =
        Store.get(ctx, Store.K_EMAIL)

    /** Open the system account picker (Google accounts only).
     *  Falls back to typing the email when the picker is unavailable. */
    fun pick(activity: Activity) {
        try {
            val intent = AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null)
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQ_PICK_EMAIL)
        } catch (e: Exception) {
            askManually(activity)
        }
    }

    /** Handle the picker result. Returns the picked email or null. */
    fun handleResult(activity: Activity, resultCode: Int, data: Intent?): String? {
        if (resultCode != Activity.RESULT_OK) return null
        val email = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            ?.trim()?.lowercase()
        if (email.isNullOrEmpty() || !email.contains("@")) return null
        save(activity, email)
        return email
    }

    fun askManually(activity: Activity) {
        val input = EditText(activity).apply {
            hint = "you@gmail.com"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        Ui.dialog(activity, "Your Gmail",
            "Type the Gmail you will build the bridge in. The app only " +
                "remembers the address so links open under that account — " +
                "no password, no permission.",
            "Save", {
                val email = input.text.toString().trim().lowercase()
                if (email.contains("@") && email.contains(".")) {
                    save(activity, email)
                    Toast.makeText(activity, "Email saved: $email",
                        Toast.LENGTH_SHORT).show()
                    activity.recreate()
                } else {
                    Toast.makeText(activity,
                        "That does not look like an email address.",
                        Toast.LENGTH_LONG).show()
                }
            }, "Cancel", null, input)
    }

    /** Save the email and restore that email's resource map (no-waste:
     *  switching back to an email reuses its bridge, never recreates). */
    fun save(ctx: android.content.Context, email: String) {
        val clean = email.trim().lowercase()
        // Switching identity stops the old bridge session: the
        // service must never keep serving the previous Gmail.
        if (current(ctx)?.lowercase() != clean) {
            Store.put(ctx, Store.K_BRIDGE_ON, "0")
            BridgeService.stop(ctx)
        }
        // Capture the outgoing email's state before switching.
        SetupState.captureAndClearMirror(ctx)
        Store.put(ctx, Store.K_EMAIL, clean)
        SetupState.restoreForEmail(ctx, clean)
    }

    /** Forget the picked email on this phone. The bridge in that
     *  Google account and its saved resource map stay untouched. */
    fun forget(ctx: android.content.Context) {
        Store.put(ctx, Store.K_BRIDGE_ON, "0")
        BridgeService.stop(ctx)
        SetupState.captureAndClearMirror(ctx)
        Store.remove(ctx, Store.K_EMAIL)
    }

    /** Append ?authuser=<email> so the link opens under the picked
     *  account in Chrome — no account choosing, no wrong account. */
    fun authUserUrl(ctx: android.content.Context, base: String): String {
        val email = current(ctx) ?: return base
        val sep = if (base.contains("?")) "&" else "?"
        return base + sep + "authuser=" + Uri.encode(email)
    }

    fun open(ctx: android.content.Context, base: String) {
        val intent = Intent(Intent.ACTION_VIEW,
            Uri.parse(authUserUrl(ctx, base)))
        // The accessibility service also opens links (post-
        // authorize rescue) — a service context needs NEW_TASK
        // or the launch silently fails.
        if (ctx !is Activity)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    /** Open in the user's web browser (never intercepted by native
     *  Drive/Sheets apps, which ignore ?authuser= and show an
     *  account picker dialog). */
    fun openInBrowser(ctx: android.content.Context, base: String) {
        val intent = Intent(Intent.ACTION_VIEW,
            Uri.parse(authUserUrl(ctx, base)))
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))
        val resolved = ctx.packageManager.resolveActivity(probe,
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = resolved?.activityInfo?.packageName
        if (!pkg.isNullOrBlank() && pkg != "android" && pkg != ctx.packageName) {
            intent.setPackage(pkg)
        }
        if (ctx !is Activity)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {
            open(ctx, base)
        }
    }
}
