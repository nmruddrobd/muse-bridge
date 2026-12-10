package com.musebridge.muse_bridge

/** Step 3 configuration. The Client ID belongs to the owner's Google
 *  Cloud project "Muse Bridge" (muse-bridge-517310), created
 *  2026-12-10. An Android OAuth client ID is not a secret — it is
 *  bound to this package name + signing certificate. */
object Config {
    const val CLIENT_ID =
        "291511281788-hi6lj5ddoh831se3oi6v4dua2kob40q9.apps.googleusercontent.com"
    const val REDIRECT_URI = "com.musebridge.muse_bridge:/oauth2redirect"
    val SCOPES = listOf(
        "openid",
        "email",
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/spreadsheets",
        "https://www.googleapis.com/auth/script.projects",
        "https://www.googleapis.com/auth/script.deployments"
    )
    const val APP_VERSION = "0.3.0"
}
