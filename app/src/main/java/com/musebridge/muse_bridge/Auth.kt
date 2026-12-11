package com.musebridge.muse_bridge

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import android.content.Intent
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** Google sign-in without any library: OAuth 2.0 authorization-code
 *  flow with PKCE in the system browser. Google redirects the browser
 *  to a tiny loopback server this app runs on 127.0.0.1 (the Desktop
 *  client flow), the app exchanges the code, then the page bounces
 *  back into the app via its scheme. Tokens live encrypted in [Store]. */
object Auth {

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun randomToken(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return b64url(buf)
    }

    /** Opens the browser at Google's consent screen. */
    const val REQ_AUTH = 4242

    private fun authRequest(account: android.accounts.Account? = null): AuthorizationRequest {
        val b = AuthorizationRequest.builder()
            .setRequestedScopes(Config.SCOPES.map { Scope(it) })
        if (account != null) b.setAccount(account)
        return b.build()
    }

    /** Native sign-in: account picker + consent in a system sheet.
     *  No browser, no 127.0.0.1 page ever reaches the screen. */
    fun startSignInNative(activity: android.app.Activity) {
        // Account picker first (Credential Manager), so the user can
        // CHANGE account after sign-out; then authorize that account.
        thread {
            val email = try {
                val option = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setAutoSelectEnabled(false)
                    .setServerClientId(Config.CLIENT_ID)
                    .build()
                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(option).build()
                val result = kotlinx.coroutines.runBlocking {
                    CredentialManager.create(activity)
                        .getCredential(activity, request)
                }
                GoogleIdTokenCredential.createFrom(result.credential.data).id
            } catch (e: GetCredentialException) {
                null
            } catch (e: Exception) {
                null
            }
            activity.runOnUiThread {
                val account = email?.let {
                    Store.put(activity, Store.K_EMAIL, it)
                    android.accounts.Account(it, "com.google")
                }
                authorize(activity, account)
            }
        }
    }

    private fun authorize(activity: android.app.Activity,
                          account: android.accounts.Account?) {
        Identity.getAuthorizationClient(activity)
            .authorize(authRequest(account))
            .addOnSuccessListener { result ->
                if (result.hasResolution()) {
                    activity.startIntentSenderForResult(
                        result.pendingIntent!!.intentSender, REQ_AUTH,
                        null, 0, 0, 0)
                } else {
                    saveResult(activity, result)
                    activity.recreate()
                }
            }
            .addOnFailureListener { e ->
                Store.put(activity, Store.K_AUTH_ERROR,
                    "Sign-in failed: ${e.message}")
                android.widget.Toast.makeText(activity,
                    "Sign-in failed: ${e.message}",
                    android.widget.Toast.LENGTH_LONG).show()
            }
    }

    fun handleAuthResult(activity: android.app.Activity, data: Intent?) {
        try {
            val result = Identity.getAuthorizationClient(activity)
                .getAuthorizationResultFromIntent(data)
            saveResult(activity, result)
        } catch (e: Exception) {
            Store.put(activity, Store.K_AUTH_ERROR,
                "Sign-in cancelled or failed (${e.message})")
        }
    }

    private fun saveResult(ctx: Context, result: AuthorizationResult) {
        val token = result.accessToken ?: return
        saveAccess(ctx, token, 3300)
        Store.remove(ctx, Store.K_OAUTH_STATE)
        Store.remove(ctx, Store.K_AUTH_ERROR)
        thread { fetchEmail(ctx, token) }
    }

    /** Silent token refresh through Play services (background thread). */
    private fun silentToken(ctx: Context): String? {
        return try {
            val result = Tasks.await(
                Identity.getAuthorizationClient(ctx).authorize(authRequest()),
                20, TimeUnit.SECONDS)
            if (result.hasResolution()) null
            else result.accessToken?.also { saveAccess(ctx, it, 3300) }
        } catch (e: Exception) { null }
    }

    fun startSignIn(ctx: Context) {
        val appCtx = ctx.applicationContext
        val verifier = randomToken(48)
        val state = randomToken(24)
        Store.put(appCtx, Store.K_PKCE_VERIFIER, verifier)
        Store.put(appCtx, Store.K_OAUTH_STATE, state)
        Store.remove(appCtx, Store.K_AUTH_ERROR)

        val redirectUri = "http://127.0.0.1:${Config.LOOPBACK_PORT}/oauth2redirect"
        // Foreground service holds the process (and the listener) alive
        // while the browser is in front; MIUI kills plain background apps.
        ctx.startForegroundService(Intent(ctx, BridgeService::class.java)
            .setAction(BridgeService.ACTION_SIGNIN_LISTEN))
        val challenge = b64url(
            MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
        )
        val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", Config.CLIENT_ID)
            .appendQueryParameter("redirect_uri", redirectUri)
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

    /** Waits for the browser redirect, exchanges the code, answers with
     *  a page that returns the user to the app. Runs inside
     *  [SignInService]'s thread. */
    fun runLoopbackServer(ctx: Context, redirectUri: String) {
        var server: ServerSocket? = null
        try {
            server = ServerSocket()
            server.reuseAddress = true
            server.bind(java.net.InetSocketAddress(
                InetAddress.getByName("127.0.0.1"), Config.LOOPBACK_PORT), 1)
            server.soTimeout = 30 * 60 * 1000 // consent can take a while
            BridgeLog.add(ctx, "Sign-in listener ON :${Config.LOOPBACK_PORT}")
            var donePage: String? = null
            var doneAt = 0L
            while (true) {
                val socket = server.accept()
                val requestLine = BufferedReader(
                    InputStreamReader(socket.getInputStream())).readLine() ?: ""
                val path = requestLine.split(" ").getOrElse(1) { "" }
                if (!path.startsWith("/oauth2redirect")) {
                    respond(socket, 404, "Not found")
                    socket.close()
                    continue
                }
                if (donePage != null) {
                    // Chrome often re-requests / reloads after the code
                    // exchange; keep answering instead of refusing.
                    respond(socket, 200, donePage)
                    socket.close()
                    if (System.currentTimeMillis() - doneAt > 120000) break
                    continue
                }
                val uri = Uri.parse("http://127.0.0.1$path")
                val error = exchangeCode(ctx, uri, redirectUri)
                donePage = if (error == null) {
                    page("Signed in ✓", "Returning to Muse Bridge…",
                        autoReturn = true)
                } else {
                    Store.put(ctx, Store.K_AUTH_ERROR, error)
                    page("Sign-in failed", error, autoReturn = false)
                }
                doneAt = System.currentTimeMillis()
                respond(socket, 200, donePage)
                socket.close()
                // Stay up 2 more minutes for reloads, then stop.
                server.soTimeout = 120000
            }
        } catch (e: java.net.SocketTimeoutException) {
            BridgeLog.add(ctx, "Sign-in listener done (timeout)")
        } catch (e: Exception) {
            BridgeLog.add(ctx, "Sign-in listener error: ${e.message}")
            Store.put(ctx, Store.K_AUTH_ERROR,
                "Sign-in listener stopped (${e.message}). Please try again.")
        } finally {
            try { server?.close() } catch (e: Exception) { }
        }
    }

    /** Fallback if the redirect page could not reach the app: the user
     *  pastes the full 127.0.0.1 link from the browser address bar and
     *  we exchange its code the same way. Runs on a background thread. */
    fun exchangePasted(ctx: Context, pasted: String): String? {
        val uri = Uri.parse(pasted.trim())
        if (uri.getQueryParameter("code") == null && uri.getQueryParameter("error") == null) {
            return "That link has no sign-in code in it — copy the whole " +
                "127.0.0.1 address from the browser and paste it here."
        }
        val redirectUri = "http://127.0.0.1:${Config.LOOPBACK_PORT}/oauth2redirect"
        return exchangeCode(ctx, uri, redirectUri)
    }

    private fun page(title: String, body: String, autoReturn: Boolean): String {
        val refresh = if (autoReturn)
            "<script>setTimeout(function(){location.href='" +
                "intent://done#Intent;scheme=com.musebridge.muse_bridge;" +
                "package=com.musebridge.muse_bridge;end'},800)</script>" else ""
        return "<!doctype html><html><head><meta charset=\"utf-8\">$refresh" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Muse Bridge</title></head>" +
            "<body style=\"font-family:sans-serif;background:#0b1220;color:#e8eef7;" +
            "display:flex;flex-direction:column;align-items:center;justify-content:center;" +
            "min-height:90vh;text-align:center;padding:24px\">" +
            "<h2>$title</h2><p>$body</p>" +
            "<p><a style=\"color:#7cc4ff;font-size:18px\" href=\"${Config.DONE_URI}\">" +
            "Open Muse Bridge</a></p></body></html>"
    }

    private fun respond(socket: java.net.Socket, code: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    /** Exchanges the redirect code for tokens. Returns error text or null. */
    private fun exchangeCode(ctx: Context, uri: Uri, redirectUri: String): String? {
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
        val json = postForm("https://oauth2.googleapis.com/token", mapOf(
            "code" to code,
            "client_id" to Config.CLIENT_ID,
            "client_secret" to Config.CLIENT_SECRET,
            "redirect_uri" to redirectUri,
            "grant_type" to "authorization_code",
            "code_verifier" to verifier
        )) ?: return "Token exchange failed — check the connection and retry."
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token")
        if (access.isEmpty()) {
            return "Google returned no access token: " +
                json.optString("error_description", json.optString("error", "unknown"))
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
        Store.get(ctx, Store.K_EMAIL)?.let { email ->
            try {
                Tasks.await(Identity.getAuthorizationClient(ctx).revokeAccess(
                    RevokeAccessRequest.builder()
                        .setAccount(android.accounts.Account(email, "com.google"))
                        .setScopes(Config.SCOPES.map { Scope(it) })
                        .build()), 15, TimeUnit.SECONDS)
            } catch (e: Exception) { /* best effort */ }
        }
        val refresh = Store.get(ctx, Store.K_REFRESH) ?: return silentToken(ctx)
        val json = postForm("https://oauth2.googleapis.com/token", mapOf(
            "client_id" to Config.CLIENT_ID,
            "client_secret" to Config.CLIENT_SECRET,
            "grant_type" to "refresh_token",
            "refresh_token" to refresh
        )) ?: return null
        val access = json.optString("access_token")
        if (access.isEmpty()) return null
        saveAccess(ctx, access, json.optLong("expires_in", 3600))
        return access
    }

    /** Full sign-out: revoke the refresh token at Google (best effort),
     *  then wipe auth + setup state from this phone. The Sheet/Script
     *  stay in the Google account; signing in again runs setup afresh. */
    fun signOut(ctx: Context) {
        thread {
            try {
                kotlinx.coroutines.runBlocking {
                    androidx.credentials.CredentialManager.create(ctx)
                        .clearCredentialState(
                            androidx.credentials.ClearCredentialStateRequest())
                }
            } catch (e: Exception) { /* ignore */ }
        }
        // Forget the default account so the next sign-in shows the
        // account picker again (account change must work).
        try {
            val cm = ctx.getSystemService("credential")
            if (cm != null) {
                val req = Class.forName("android.credentials.ClearCredentialStateRequest")
                    .getDeclaredConstructor().newInstance()
                val receiver = java.lang.reflect.Proxy.newProxyInstance(
                    ctx.classLoader,
                    arrayOf(Class.forName("android.os.OutcomeReceiver"))) { _, _, _ -> null }
                cm.javaClass.getMethod("clearCredentialState",
                    req.javaClass, android.os.CancellationSignal::class.java,
                    java.util.concurrent.Executor::class.java,
                    Class.forName("android.os.OutcomeReceiver"))
                    .invoke(cm, req, null,
                        java.util.concurrent.Executor { it.run() }, receiver)
            }
        } catch (e: Exception) { /* older Android: skip */ }
        Store.get(ctx, Store.K_ACCESS)?.let { token ->
            try {
                Tasks.await(Identity.getAuthorizationClient(ctx)
                    .clearToken(ClearTokenRequest.builder().setToken(token).build()),
                    10, TimeUnit.SECONDS)
            } catch (e: Exception) { /* best effort */ }
        }
        val refresh = Store.get(ctx, Store.K_REFRESH)
        if (refresh != null) {
            try {
                postForm("https://oauth2.googleapis.com/revoke",
                    mapOf("token" to refresh))
            } catch (e: Exception) { /* local wipe still proceeds */ }
        }
        listOf(
            Store.K_REFRESH, Store.K_ACCESS, Store.K_ACCESS_EXP, Store.K_EMAIL,
            Store.K_SHEET_ID, Store.K_SCRIPT_ID, Store.K_SCRIPT_URL,
            Store.K_MUSE_TOKEN, Store.K_PKCE_VERIFIER, Store.K_OAUTH_STATE,
            Store.K_AUTH_ERROR
        ).forEach { Store.remove(ctx, it) }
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
