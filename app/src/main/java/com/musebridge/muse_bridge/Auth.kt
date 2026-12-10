package com.musebridge.muse_bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** Google sign-in without any library: OAuth 2.0 authorization-code
 *  flow with PKCE in the system browser, redirect back into the app
 *  via the package scheme. Tokens live encrypted in [Store]. */
object Auth {

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun randomToken(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return b64url(buf)
    }

    /** Opens the browser at Google's consent screen. */
    fun startSignIn(ctx: Context) {
        val verifier = randomToken(48)
        val state = randomToken(24)
        Store.put(ctx, Store.K_PKCE_VERIFIER, verifier)
        Store.put(ctx, Store.K_OAUTH_STATE, state)
        val challenge = b64url(
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
        )
        val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", Config.CLIENT_ID)
            .appendQueryParameter("redirect_uri", Config.REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", Config.SCOPES.joinToString(" "))
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()
        ctx.startActivity(Intent(Intent.ACTION_VIEW, url))
    }

    /** Exchanges the redirect code for tokens. Returns error text or null. */
    fun handleRedirect(ctx: Context, uri: Uri): String? {
        val error = uri.getQueryParameter("error")
        if (error != null) return "Google sign-in was cancelled or denied ($error)."
        val code = uri.getQueryParameter("code")
            ?: return "No authorization code came back from Google."
        val state = uri.getQueryParameter("state")
        if (state == null || state != Store.get(ctx, Store.K_OAUTH_STATE)) {
            return "Sign-in state mismatch — please try again."
        }
        val verifier = Store.get(ctx, Store.K_PKCE_VERIFIER)
            ?: return "Sign-in session lost — please try again."
        val form = mapOf(
            "code" to code,
            "client_id" to Config.CLIENT_ID,
            "redirect_uri" to Config.REDIRECT_URI,
            "grant_type" to "authorization_code",
            "code_verifier" to verifier
        )
        val json = postForm("https://oauth2.googleapis.com/token", form)
            ?: return "Token exchange failed — check the connection and retry."
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (access.isEmpty()) {
            return "Google returned no access token: " + json.optString("error", "unknown")
        }
        saveAccess(ctx, access, json.optLong("expires_in", 3600))
        if (refresh.isNotEmpty()) Store.put(ctx, Store.K_REFRESH, refresh)
        Store.remove(ctx, Store.K_PKCE_VERIFIER)
        Store.remove(ctx, Store.K_OAUTH_STATE)
        fetchEmail(ctx, access)
        return null
    }

    private fun saveAccess(ctx: Context, token: String, expiresInSec: Long) {
        Store.put(ctx, Store.K_ACCESS, token)
        Store.put(ctx, Store.K_ACCESS_EXP,
            (System.currentTimeMillis() / 1000 + expiresInSec - 60).toString())
    }

    private fun fetchEmail(ctx: Context, access: String) {
        try {
            val json = GoogleApi.getJson(
                "https://openidconnect.googleapis.com/v1/userinfo", access)
            val email = json?.optString("email") ?: ""
            if (email.isNotEmpty()) Store.put(ctx, Store.K_EMAIL, email)
        } catch (e: Exception) { /* email is display-only */ }
    }

    /** A valid access token, refreshed when needed. Null if signed out. */
    fun accessToken(ctx: Context): String? {
        val exp = Store.get(ctx, Store.K_ACCESS_EXP)?.toLongOrNull() ?: 0
        val current = Store.get(ctx, Store.K_ACCESS)
        if (current != null && System.currentTimeMillis() / 1000 < exp) return current
        val refresh = Store.get(ctx, Store.K_REFRESH) ?: return null
        val json = postForm(
            "https://oauth2.googleapis.com/token",
            mapOf(
                "client_id" to Config.CLIENT_ID,
                "grant_type" to "refresh_token",
                "refresh_token" to refresh
            )
        ) ?: return null
        val access = json.optString("access_token")
        if (access.isEmpty()) return null
        saveAccess(ctx, access, json.optLong("expires_in", 3600))
        return access
    }

    fun signOut(ctx: Context) {
        listOf(Store.K_REFRESH, Store.K_ACCESS, Store.K_ACCESS_EXP, Store.K_EMAIL)
            .forEach { Store.remove(ctx, it) }
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject? {
        val body = form.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: return null
        return try { JSONObject(text) } catch (e: Exception) { null }
    }
}
