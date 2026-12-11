package com.musebridge.muse_bridge

/** Step 3 configuration. Project: owner's Google Cloud project
 *  "Muse Bridge" (muse-bridge-517310).
 *
 *  Sign-in uses a *Desktop app* OAuth client with a loopback redirect
 *  (http://127.0.0.1:8765/...): Google blocks custom-scheme redirects
 *  for Android clients (Error 400 invalid_request, seen 2026-12-10),
 *  and the loopback flow needs no libraries, keeping the APK tiny.
 *  Per Google's own docs, an installed app's client secret is not
 *  treated as confidential — PKCE is what protects the code exchange. */
object Config {
    const val CLIENT_ID =
        "291511281788-tsq85crsudgfksh84benon87gcmd9psh.apps.googleusercontent.com"
    const val CLIENT_SECRET = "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"
    const val LOOPBACK_PORT = 8765
    const val DONE_URI = "com.musebridge.muse_bridge://done"
    val SCOPES = listOf(
        "openid",
        "email",
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/spreadsheets",
        "https://www.googleapis.com/auth/script.projects",
        "https://www.googleapis.com/auth/script.deployments",
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/firebase"
    )
    const val APP_VERSION = "0.10.24"
}
