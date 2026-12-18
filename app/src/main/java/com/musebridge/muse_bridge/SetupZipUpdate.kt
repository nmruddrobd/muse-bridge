package com.musebridge.muse_bridge

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Daily setup-zip update check (app half).
 *
 *  Once per 24 h (persisted last-check in Store) the app writes a
 *  tiny enc1 signal to s/<space>/vmfiles/update_check.json:
 *      { "zipSha256": "<sha256 of embedded setup zip>", "ts": <epoch s> }
 *  zipSha256 is the SHA-256 of the setup zip asset bundled in
 *  this APK (SetupPackage.ASSET_NAME), computed once per app
 *  version and cached in Store as "<versionCode>:<sha256>".
 *
 *  The VM watcher compares it with its own tools copy, self-
 *  updates from GitHub when they differ, and acks by putting
 *  "toolsSha256" in its vmfiles presence. On each daily signal
 *  the app also reads that presence once: a matching toolsSha256
 *  is recorded as the ack. Nothing is shown to the user unless
 *  the ack is stale by more than 7 days (see [staleStatusText]).
 *  Firebase payload is a few hundred bytes once a day. */
object SetupZipUpdate {

    private const val DAY_MS = 24L * 3600 * 1000
    private const val STALE_MS = 7L * DAY_MS
    private val running = AtomicBoolean(false)
    @Volatile private var lastAttemptMs = 0L
    @Volatile private var cachedSha: String? = null

    /** SHA-256 of the embedded setup zip asset, cached per app
     *  version (an app update re-computes it). Null if the asset
     *  cannot be read. Blocking; call off the UI thread. */
    fun zipSha256(ctx: Context): String? {
        cachedSha?.let { return it }
        val version = try {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (_: Exception) {
            -1L
        }
        val stored = Store.get(ctx, Store.K_SETUP_ZIP_SHA)
        if (stored != null && version >= 0) {
            val parts = stored.split(":", limit = 2)
            if (parts.size == 2 && parts[0].toLongOrNull() == version &&
                parts[1].length == 64) {
                cachedSha = parts[1]
                return parts[1]
            }
        }
        val sha = try {
            val digest = MessageDigest.getInstance("SHA-256")
            ctx.assets.open(SetupPackage.ASSET_NAME).use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            return null
        }
        if (version >= 0) {
            Store.put(ctx, Store.K_SETUP_ZIP_SHA, "$version:$sha")
        }
        cachedSha = sha
        return sha
    }

    /** Fire-and-forget daily check. No-op when the last successful
     *  signal is under 24 h old; failed attempts retry at most
     *  hourly in-process and never move the persisted last-check,
     *  so a dead network cannot fake a fresh check. */
    fun maybeCheckAsync(ctx: Context, fb: String, token: String) {
        val now = System.currentTimeMillis()
        val lastCheck = Store.get(ctx, Store.K_SETUP_ZIP_CHECK_AT)
            ?.toLongOrNull() ?: 0L
        if (now - lastCheck < DAY_MS) return
        if (now - lastAttemptMs < 3600_000L) return
        if (!running.compareAndSet(false, true)) return
        lastAttemptMs = now
        val appCtx = ctx.applicationContext
        thread(name = "setup-zip-check", isDaemon = true) {
            try {
                check(appCtx, fb.trimEnd('/'), token)
            } catch (_: Exception) {
                // Next hour / next day retries; nothing shown.
            } finally {
                running.set(false)
            }
        }
    }

    private fun check(ctx: Context, fb: String, token: String) {
        val sha = zipSha256(ctx) ?: return
        val space = BridgeClient.sha256Hex(token)
        val base = "$fb/s/$space/vmfiles"
        val signal = JSONObject()
            .put("zipSha256", sha)
            .put("ts", System.currentTimeMillis() / 1000)
        val body = JSONObject.quote(BridgeCrypto.encrypt(
            token, signal.toString().toByteArray(Charsets.UTF_8)))
        if (!httpPut("$base/update_check.json", body)) return
        // Persist only after the signal actually landed.
        Store.put(ctx, Store.K_SETUP_ZIP_CHECK_AT,
            System.currentTimeMillis().toString())
        // Opportunistic ack read: watcher presence toolsSha256.
        val raw = httpGet("$base/presence.json") ?: return
        if (raw == "null" || raw.isBlank()) return
        val plain = try {
            BridgeCrypto.decrypt(token,
                org.json.JSONTokener(raw).nextValue() as String)
        } catch (_: Exception) {
            return
        }
        val presence = JSONObject(String(plain, Charsets.UTF_8))
        val toolsSha = presence.optString("toolsSha256")
        if (toolsSha.isNotEmpty()) {
            Store.put(ctx, Store.K_SETUP_ZIP_ACK_SHA, toolsSha)
            if (toolsSha.equals(sha, ignoreCase = true)) {
                Store.put(ctx, Store.K_SETUP_ZIP_ACK_AT,
                    System.currentTimeMillis().toString())
            }
        }
    }

    /** Null in the normal case (show nothing). A plain status line
     *  only when the watcher ack is stale by more than 7 days:
     *  either no matching ack for 7+ days after signals started,
     *  or the last signal itself is 7+ days old (bridge/app not
     *  running). First-week installs stay silent. */
    fun staleStatusText(ctx: Context): String? {
        val now = System.currentTimeMillis()
        val lastCheck = Store.get(ctx, Store.K_SETUP_ZIP_CHECK_AT)
            ?.toLongOrNull() ?: 0L
        if (lastCheck <= 0L) return null
        val ackAt = Store.get(ctx, Store.K_SETUP_ZIP_ACK_AT)
            ?.toLongOrNull() ?: 0L
        val ackSha = Store.get(ctx, Store.K_SETUP_ZIP_ACK_SHA)
        val zipSha = Store.get(ctx, Store.K_SETUP_ZIP_SHA)
            ?.substringAfter(':', "")
        val ackMatches = ackSha != null && zipSha != null &&
            ackSha.equals(zipSha, ignoreCase = true)
        return when {
            now - lastCheck > STALE_MS ->
                "Setup tools update check is stale " +
                    "(${((now - lastCheck) / DAY_MS)}d) — " +
                    "open the app with the bridge on."
            ackMatches && now - ackAt > STALE_MS ->
                "Setup tools ack is stale " +
                    "(${((now - ackAt) / DAY_MS)}d) — the VM " +
                    "watcher may be offline."
            !ackMatches && now - lastCheck > STALE_MS ->
                "Setup tools on the VM have not acked the " +
                    "current zip for over 7 days."
            else -> null
        }
    }

    private fun httpPut(url: String, body: String): Boolean {
        return try {
            val conn = (URL(FirebaseRest.silentUrl("PUT", url))
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use {
                it.write(body.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun httpGet(url: String): String? {
        return try {
            val conn = (URL(url).openConnection()
                as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
            }
            val text = if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
            conn.disconnect()
            text?.trim()
        } catch (_: Exception) {
            null
        }
    }
}
