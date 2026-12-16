package com.musebridge.muse_bridge

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Talks to the user's deployed Apps Script bridge.
 *
 *  New design: the app holds no Google permission at all. Everything
 *  goes through the script URL + the Muse token — ping, first-run
 *  claim, phone-side poll/answer, token list, usage log. The script
 *  runs as the user, inside the user's own account. */
object BridgeClient {

    class BridgeException(val code: Int, val body: String) :
        Exception(when (code) {
            404 -> "Bridge not found (404) — the deployment may have " +
                "been deleted. Open setup and paste a fresh URL."
            401, 403 -> "Bridge approval pending ($code) — open setup " +
                "and finish the script approval."
            else -> "Bridge answered with an error ($code). " +
                "Open setup to see the exact state."
        })

    /* ---------------- tokens ---------------- */

    fun newToken(): String {
        val buf = ByteArray(32)
        SecureRandom().nextBytes(buf)
        return Base64.encodeToString(buf,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /* Token expiry (owner's design): 30 days, sliding — every
     * real use pushes the expiry forward. Unused for 30 days the
     * token goes to recover state: Firebase space closed, app
     * shows it plainly, "New token" recovers via the script. */
    const val TOKEN_TTL_MS = 30L * 24 * 60 * 60 * 1000
    const val TOKEN_WARN_MS = 7L * 24 * 60 * 60 * 1000

    fun tokenLastUsed(ctx: Context): Long =
        Store.get(ctx, Store.K_TOKEN_LAST_USED)?.toLongOrNull() ?: 0L

    fun tokenExpiresAt(ctx: Context): Long {
        val last = tokenLastUsed(ctx)
        return if (last == 0L) 0L else last + TOKEN_TTL_MS
    }

    fun tokenExpired(ctx: Context): Boolean {
        val exp = tokenExpiresAt(ctx)
        return exp != 0L && System.currentTimeMillis() > exp
    }

    fun tokenDaysLeft(ctx: Context): Long {
        val exp = tokenExpiresAt(ctx)
        if (exp == 0L) return 30L
        return maxOf(0L, (exp - System.currentTimeMillis() +
            86399999L) / 86400000L)
    }

    fun tokenExpiringSoon(ctx: Context): Boolean {
        val exp = tokenExpiresAt(ctx)
        return exp != 0L && !tokenExpired(ctx) &&
            exp - System.currentTimeMillis() < TOKEN_WARN_MS
    }

    /** Record real use (throttled to one write per hour). */
    fun touchToken(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - tokenLastUsed(ctx) > 3600000L)
            Store.put(ctx, Store.K_TOKEN_LAST_USED, now.toString())
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    /* ---------------- URL shapes ---------------- */

    private val SCRIPT_URL = Regex(
        """^https://script\.google\.com/macros/s/[A-Za-z0-9_-]+/exec$""")

    /** Accepts the pasted deployment URL (with or without query
     *  noise); returns the clean /exec URL or null if it is not one. */
    fun cleanScriptUrl(raw: String): String? {
        val s = raw.trim().substringBefore("?").trimEnd('/')
        return if (SCRIPT_URL.matches(s)) s else null
    }

    private val FB_URL = Regex(
        """^https://[a-z0-9-]+(-default-rtdb)?\.(firebaseio\.com|[a-z0-9-]+\.firebasedatabase\.app)$""")

    fun cleanFbUrl(raw: String): String? {
        val s = raw.trim().trimEnd('/').substringBefore("?")
        return if (FB_URL.matches(s)) s else null
    }

    /* Firebase console deep links (owner's observation,
     * 2026-12-12: a link that lands on the console home makes a
     * new user hunt for the edit option — every setup button
     * must open the exact screen where its job is done).
     * Project ID and database instance are read out of the
     * database URL itself: muse-bridge-x1-default-rtdb is the
     * instance, muse-bridge-x1 is the project. */

    const val FB_CONSOLE_HOME = "https://console.firebase.google.com/"
    const val FB_CREATE_PROJECT =
        "https://console.firebase.google.com/projectcreate"

    /** Database instance name from a database URL, or null. */
    fun fbInstance(fbUrl: String?): String? =
        fbUrl?.let { cleanFbUrl(it) }
            ?.removePrefix("https://")?.substringBefore(".")

    /** Project ID from a database URL, or null. */
    fun fbProjectId(fbUrl: String?): String? =
        fbInstance(fbUrl)?.removeSuffix("-default-rtdb")

    /** Project overview; "_" lets the console ask which project. */
    fun fbProjectLink(projectId: String?): String =
        "https://console.firebase.google.com/project/" +
            (projectId?.ifEmpty { null } ?: "_") + "/overview"

    /** Realtime Database page of the project — the Create
     *  database screen before one exists, the data page with
     *  the URL at the top after. */
    fun fbDatabaseLink(projectId: String?): String =
        "https://console.firebase.google.com/project/" +
            (projectId?.ifEmpty { null } ?: "_") + "/database"

    /** The database's Data tab, link shown at the top. */
    fun fbDataLink(fbUrl: String?): String {
        val pid = fbProjectId(fbUrl) ?: return fbDatabaseLink(null)
        return "https://console.firebase.google.com/project/$pid" +
            "/database/${fbInstance(fbUrl)}/data"
    }

    /** Straight to the Rules tab editor — no hunting for the
     *  edit option (step 6.5). */
    fun fbRulesLink(fbUrl: String?): String {
        val pid = fbProjectId(fbUrl) ?: return fbDatabaseLink(null)
        return "https://console.firebase.google.com/project/$pid" +
            "/database/${fbInstance(fbUrl)}/rules"
    }

    /** One-time Firebase rules. They intentionally contain no token
     *  or token hash: each token's SHA-256 is its secret space name,
     *  so Recover/New token changes the space without another rules
     *  edit. Root and s grant nothing, therefore spaces cannot be
     *  listed; a caller must already know the exact 64-hex address. */
    fun fbRules(): String =
        "{\n  \"rules\": {\n" +
            "    \".read\": false,\n    \".write\": false,\n" +
            "    \"s\": {\n" +
            "      \".read\": false,\n      \".write\": false,\n" +
            "      \"\$hash\": {\n" +
            "        \".read\": \"\$hash.length === 64 && " +
            "\$hash.matches(/^[0-9a-f]{64}$/)\",\n" +
            "        \".write\": \"\$hash.length === 64 && " +
            "\$hash.matches(/^[0-9a-f]{64}$/)\"\n" +
            "      }\n    }\n  }\n}"

    /* ---------------- calls ---------------- */

    fun call(ctx: Context, scriptUrl: String, token: String, action: String,
             extra: JSONObject = JSONObject()): JSONObject {
        val body = JSONObject(extra.toString())
        recoverySecret(ctx)?.let { body.put("recovery_secret", it) }
        return call(scriptUrl, token, action, body)
    }

    fun call(scriptUrl: String, token: String, action: String,
             extra: JSONObject = JSONObject()): JSONObject {
        val body = JSONObject(extra.toString())
            .put("token", token).put("action", action)
        val conn = URL(scriptUrl).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream
            else conn.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) throw BridgeException(code, text)
        return try { JSONObject(text) }
        catch (e: Exception) { throw BridgeException(code, text) }
    }

    fun ping(scriptUrl: String, token: String): JSONObject =
        call(scriptUrl, token, "ping")

    /** First-run claim: writes the Muse token hash into a fresh
     *  bridge. The script accepts exactly one claim, then locks;
     *  claiming again with the same hash is a no-op (idempotent). */
    fun claim(scriptUrl: String, token: String,
              recoveryHash: String? = null): JSONObject =
        call(scriptUrl, "", "claim", JSONObject()
            .put("token_hash", sha256Hex(token))
            .put("label", "Muse")
            .apply { if (recoveryHash != null) put("recovery_hash", recoveryHash) })

    /** Recover an expired (or any) own token: proof is holding
     *  the old token; script swaps the hash in the same Sheet. */
    /** Claim-recover: app record lost, bridge already exists.
     *  One button replaces the active token hash in the same
     *  Sheet; the old pair dies. No Sheet editing by the user. */
    fun claimRecover(scriptUrl: String, token: String,
                     recoverySecret: String? = null): JSONObject =
        call(scriptUrl, "", "claim_recover", JSONObject()
            .put("token_hash", sha256Hex(token))
            .put("label", "Muse")
            .apply { if (recoverySecret != null) put("recovery_secret", recoverySecret) })

    fun recoverToken(scriptUrl: String, oldToken: String,
                     freshToken: String,
                     recoverySecret: String? = null): JSONObject =
        call(scriptUrl, oldToken, "recover_token", JSONObject()
            .put("old_token", oldToken)
            .put("token_hash", sha256Hex(freshToken))
            .apply { if (recoverySecret != null)
                put("recovery_secret", recoverySecret) })

    /** Recovery secret: generated on the phone, kept encrypted in
     *  Store, only its hash is registered with the script. It is
     *  what proves ownership for claim-recover / token recovery,
     *  so knowing the deployment URL alone is never enough.
     *  Registered once per script URL; safe to call repeatedly. */
    fun ensureRecoverySecret(ctx: Context, scriptUrl: String,
                             token: String) {
        var secret = Store.get(ctx, Store.K_RECOVERY_SECRET)
        if (secret == null) {
            secret = newToken()
            Store.put(ctx, Store.K_RECOVERY_SECRET, secret)
        }
        if (Store.get(ctx, Store.K_RECOVERY_SET) == scriptUrl) return
        val res = call(scriptUrl, token, "set_recovery", JSONObject()
            .put("recovery_hash", sha256Hex(secret)))
        if (res.optBoolean("ok"))
            Store.put(ctx, Store.K_RECOVERY_SET, scriptUrl)
    }

    fun recoverySecret(ctx: Context): String? =
        Store.get(ctx, Store.K_RECOVERY_SECRET)

    enum class PingState { LIVE, WAITING_APPROVAL, BAD_TOKEN,
        ALREADY_CLAIMED, WRONG_URL, UNREACHABLE }

    data class PingResult(val state: PingState, val detail: String,
        val dupWarning: String? = null)

    /** Truthful ping classification — never a false green. */
    fun checkBridge(scriptUrl: String, token: String): PingResult {
        return try {
            val res = ping(scriptUrl, token)
            when {
                res.optBoolean("ok") -> PingResult(PingState.LIVE,
                    "Bridge answered as “${res.optString("label", "Muse")}”.",
                    dupWarning(res))
                res.optString("error") == "bad_token" ||
                    res.optString("error") == "missing_token" ||
                    res.optString("error") == "not_claimed" ->
                    PingResult(PingState.BAD_TOKEN,
                        "The bridge answered but does not know this token yet.")
                res.optString("error") == "token_revoked" ->
                    PingResult(PingState.BAD_TOKEN,
                        "This token was revoked in the sheet.")
                res.optString("error") == "token_expired" ->
                    PingResult(PingState.BAD_TOKEN,
                        "Token expired (unused for 30 days). " +
                            "Open Connect Muse and tap New token " +
                            "to recover — same Sheet, same project.")
                else -> PingResult(PingState.WRONG_URL,
                    "Unexpected answer: ${res.optString("error", "unknown")}")
            }
        } catch (e: BridgeException) {
            when (e.code) {
                401, 403 -> PingResult(PingState.WAITING_APPROVAL,
                    "Google is blocking callers — the script approval " +
                        "(Deploy → Authorize → Allow) is not finished.")
                404 -> PingResult(PingState.WRONG_URL,
                    "Nothing at this URL (404). Copy the Web app URL " +
                        "from Deploy → Manage deployments.")
                else -> PingResult(PingState.UNREACHABLE,
                    "HTTP ${e.code} — check the URL and your connection.")
            }
        } catch (e: Exception) {
            PingResult(PingState.UNREACHABLE,
                e.message ?: "Network error.")
        }
    }

    /** Simple duplicate-Sheet warning from the script's Drive
     *  check (One-Name Reuse): same name, marker-matched. The app
     *  only tells the user; it never deletes anything. */
    private fun dupWarning(res: JSONObject): String? {
        val dup = res.optJSONObject("duplicate_sheets") ?: return null
        val n = dup.optInt("count", 0)
        if (n <= 0) return null
        return "Heads-up: $n extra “Muse Bridge” Sheet(s) with the " +
            "same name exist in your Drive. The bridge uses the " +
            "right one; nothing was deleted. If you want, open " +
            "Drive, check the dates, and remove the extras yourself."
    }

    /** Claim-then-ping, the paste-URL finish line. */
    fun claimAndCheck(ctx: Context, scriptUrl: String,
                      token: String): PingResult {
        val first = checkBridge(scriptUrl, token)
        if (first.state == PingState.LIVE) {
            try { ensureRecoverySecret(ctx, scriptUrl, token) }
            catch (e: Exception) { /* old script; health probe retries */ }
            return first
        }
        if (first.state != PingState.BAD_TOKEN) return first
        // Bridge is up but unclaimed (or claimed by someone else).
        return try {
            var secret = Store.get(ctx, Store.K_RECOVERY_SECRET)
            if (secret == null) {
                secret = newToken()
                Store.put(ctx, Store.K_RECOVERY_SECRET, secret)
            }
            val res = claim(scriptUrl, token, sha256Hex(secret))
            when {
                res.optBoolean("ok") -> {
                    Store.put(ctx, Store.K_RECOVERY_SET, scriptUrl)
                    checkBridge(scriptUrl, token)
                }
                res.optString("error") == "already_claimed" ->
                    PingResult(PingState.ALREADY_CLAIMED,
                        "Existing setup found — this bridge already " +
                            "has a token (the app's saved record was " +
                            "lost, e.g. reinstall). Tap \"Recover my " +
                            "existing setup\" below: one tap, same " +
                            "Sheet, same link, a fresh token. The old " +
                            "pair stops working, so hand Muse the new " +
                            "pair afterwards.")
                else -> PingResult(PingState.WRONG_URL,
                    "Claim refused: ${res.optString("error", "unknown")}")
            }
        } catch (e: BridgeException) {
            if (e.code == 401 || e.code == 403)
                PingResult(PingState.WAITING_APPROVAL,
                    "Google is blocking callers — finish Deploy → " +
                        "Authorize → Allow, then test again.")
            else PingResult(PingState.UNREACHABLE, "HTTP ${e.code}.")
        } catch (e: Exception) {
            PingResult(PingState.UNREACHABLE, e.message ?: "Network error.")
        }
    }

    fun pairMessage(ctx: Context): String {
        val url = Store.get(ctx, Store.K_SCRIPT_URL) ?: ""
        val token = Store.get(ctx, Store.K_MUSE_TOKEN) ?: ""
        return "Connect to my phone with Muse Bridge. First read the " +
            "guide at ${Config.CONNECT_GUIDE_URL} and follow it. " +
            SetupPackage.MESSAGE_LINE + " " +
            "My pair:\nURL: $url\nToken: $token"
    }
}
