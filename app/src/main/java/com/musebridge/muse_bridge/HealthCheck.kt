package com.musebridge.muse_bridge

import android.accounts.AccountManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock

/** One health list as the single source of truth (owner's design
 *  2026-12-13, docs/HEALTH-CHECK-PLAN.md): everything given today
 *  may be taken away days later — the app must notice by itself,
 *  show the error on the live map, and take the user back to redo
 *  that exact step. Map, legend, drawer, wizard ticks and pair
 *  gating all read this list; no surface invents its own truth.
 *
 *  Local items are computed live on every evaluate(). Network
 *  probes (script ping, Firebase self-test, Termux banner, ADB
 *  shell) record their result here via recordProbe(); evaluate()
 *  reads the last probe with its time, so stale is labelled stale,
 *  never dressed as live. */
object HealthCheck {

    enum class Status { OK, BROKEN, STALE, UNKNOWN, NOT_NEEDED }

    enum class Fix {
        NONE, GATE, POWER_ADB, POWER_SHIZUKU, NOTIF, BATTERY,
        AUTOSTART, EMAIL, SETUP_STEP2, SETUP, SETUP_STEP6,
        BRIDGE_SWITCH, TERMUX, CONNECT
    }

    data class Item(
        val id: String, val title: String, val status: Status,
        val reason: String, val checkedAt: Long, val fix: Fix
    ) {
        val broken get() = status == Status.BROKEN
        val needsAttention get() =
            status == Status.BROKEN || status == Status.STALE
    }

    // Item ids
    const val ACCESSIBILITY = "accessibility"
    const val ADB = "adb"
    const val SHIZUKU = "shizuku"
    const val NOTIF = "notifications"
    const val BATTERY = "battery"
    const val AUTOSTART = "autostart"
    const val GMAIL = "gmail"
    const val API = "apps_script_api"
    const val SCRIPT = "bridge_script"
    const val FIREBASE = "firebase"
    const val SERVICE = "bridge_service"
    const val TERMUX = "termux_ssh"
    const val TOKEN = "token"
    const val INTERNET = "internet"
    const val RECENTS = "recents_lock"
    const val SETUP_ZIP = "setup_zip"

    private const val STALE_MS = 7L * 24 * 3600 * 1000

    fun ageText(at: Long): String {
        if (at <= 0) return "never verified"
        val ms = System.currentTimeMillis() - at
        val d = ms / 86400000
        return when {
            d >= 1 -> "verified ${d}d ago"
            ms >= 3600000 -> "verified ${ms / 3600000}h ago"
            ms >= 60000 -> "verified ${ms / 60000}m ago"
            else -> "verified just now"
        }
    }

    /** Record a network probe result: ok / broken / unknown,
     *  with the time and a plain reason. */
    fun recordProbe(ctx: Context, id: String, ok: Boolean?,
                    reason: String) {
        val s = when (ok) { true -> "ok"; false -> "broken"
            else -> "unknown" }
        Store.put(ctx, "health_$id",
            "$s|${System.currentTimeMillis()}|$reason")
        cachedList = null; cachedAt = 0L
    }

    private fun probe(ctx: Context, id: String):
            Triple<Status, Long, String>? {
        val raw = Store.get(ctx, "health_$id") ?: return null
        val parts = raw.split("|", limit = 3)
        if (parts.size < 2) return null
        val st = when (parts[0]) {
            "ok" -> Status.OK; "broken" -> Status.BROKEN
            else -> Status.UNKNOWN }
        return Triple(st, parts[1].toLongOrNull() ?: 0L,
            parts.getOrElse(2) { "" })
    }

    fun probeStatus(ctx: Context, id: String): Status? =
        probe(ctx, id)?.first

    fun internetOn(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Exception) { true } // cannot tell: do not false-alarm

    // Speed (owner, 2026-12-13): item() used to run the
    // WHOLE evaluate() per call, and one settings tab
    // switch called item() six times on the UI thread.
    // Cache the list briefly; recordProbe clears it so a
    // fresh probe is never hidden by the cache.
    @Volatile private var cachedAt = 0L
    @Volatile private var cachedList: List<Item>? = null

    /** The whole list, computed now (2s cache). Cheap local
     *  checks live; probe items read their last probe. */
    fun evaluate(ctx: Context): List<Item> {
        val hit = cachedList
        if (hit != null &&
            System.currentTimeMillis() - cachedAt < 2000)
            return hit
        val fresh = evaluateFresh(ctx)
        cachedList = fresh
        cachedAt = System.currentTimeMillis()
        return fresh
    }

    private fun evaluateFresh(ctx: Context): List<Item> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<Item>()
        val setUp = Store.isSetUp(ctx)
        val email = EmailPicker.current(ctx)
        val chosen = Store.get(ctx, "control_path")
        val net = internetOn(ctx)

        // Internet first: offline is its own honest state, so
        // script/Firebase failures are not false reds.
        out += Item(INTERNET, "Internet",
            if (net) Status.OK else Status.BROKEN,
            if (net) "online" else
                "no internet — bridge checks pause, nothing is broken",
            now, Fix.NONE)

        // Accessibility: mandatory baseline, live instance.
        val acc = PowerMode.accessibilityOn()
        out += Item(ACCESSIBILITY, "UI control (Accessibility)",
            if (acc) Status.OK else Status.BROKEN,
            if (acc) "on" else "off — choose a control path",
            now, Fix.GATE)

        // ADB: live probe result, never the stored flag alone.
        // Chosen-path death warns even if Accessibility covers.
        val adbProbe = probe(ctx, ADB)
        val adbStored = Store.get(ctx, Store.K_ADB_STATE)
        out += Item(ADB, "ADB", when {
            adbProbe?.first == Status.OK &&
                adbStored == "connected" -> Status.OK
            chosen == PowerMode.PATH_ADB -> Status.BROKEN
            adbStored == "connected" -> Status.STALE
            PowerMode.shizukuGranted() || acc -> Status.NOT_NEEDED
            else -> Status.UNKNOWN
        }, when {
            adbProbe?.first == Status.OK &&
                adbStored == "connected" -> "shell answered"
            chosen == PowerMode.PATH_ADB ->
                "your chosen path stopped answering — reconnect"
            adbStored == "connected" ->
                "stored connected, not live-checked yet"
            else -> "not connected"
        }, adbProbe?.second ?: 0L, Fix.POWER_ADB)

        // Shizuku: binder ping + permission, live.
        val shiz = PowerMode.shizukuGranted()
        out += Item(SHIZUKU, "Shizuku", when {
            shiz -> Status.OK
            chosen == PowerMode.PATH_SHIZUKU -> Status.BROKEN
            acc || adbStored == "connected" -> Status.NOT_NEEDED
            else -> Status.UNKNOWN
        }, when {
            shiz -> "connected"
            chosen == PowerMode.PATH_SHIZUKU ->
                "your chosen path is not connected — reconnect"
            else -> PowerMode.shizukuState(ctx)
        }, now, Fix.POWER_SHIZUKU)

        // Notifications + battery: live permission checks.
        val notif = android.os.Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        out += Item(NOTIF, "Notifications",
            if (notif) Status.OK else Status.BROKEN,
            if (notif) "on" else "permission taken away",
            now, Fix.NOTIF)
        val pm = ctx.getSystemService(PowerManager::class.java)
        val batt = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        out += Item(BATTERY, "Battery: No restrictions",
            if (batt) Status.OK else Status.BROKEN,
            if (batt) "unrestricted" else "restriction is back",
            now, Fix.BATTERY)

        // Autostart: only readable on the MIUI screen; carry the
        // date, go yellow when old, and suspect it when the
        // bridge did not come back after a reboot.
        val autoSeen = Store.get(ctx, Store.K_AUTOSTART_SEEN)
        val autoAt = Store.get(ctx, Store.K_AUTOSTART_SEEN_AT)
            ?.toLongOrNull() ?: 0L
        val bootAt = now - SystemClock.elapsedRealtime()
        val lastBootReturn = Store.get(ctx, "last_boot_return")
            ?.toLongOrNull() ?: 0L
        val bootSuspect = setUp &&
            Store.get(ctx, Store.K_BRIDGE_ON) == "1" &&
            !BridgeService.isRunning() &&
            SystemClock.elapsedRealtime() < 15 * 60 * 1000 &&
            lastBootReturn < bootAt
        val isMiui = android.os.Build.MANUFACTURER.equals("Xiaomi", true) ||
            android.os.Build.BRAND.equals("Redmi", true) ||
            android.os.Build.BRAND.equals("POCO", true)
        out += Item(AUTOSTART, "Autostart (MIUI)", when {
            !isMiui -> Status.UNKNOWN
            bootSuspect -> Status.BROKEN
            autoSeen == "off" -> Status.BROKEN
            autoSeen == "on" && now - autoAt > STALE_MS -> Status.STALE
            autoSeen == "on" -> Status.OK
            else -> Status.UNKNOWN
        }, when {
            !isMiui -> "non-MIUI device — check background autostart in phone settings"
            bootSuspect -> "bridge did not come back after reboot" +
                " — Autostart suspected, tap to check"
            autoSeen == "off" -> "last seen OFF — tap to fix"
            autoSeen == "on" -> "last seen ON (" + ageText(autoAt) +
                ") — tap to re-check"
            else -> "not verified yet — tap to open MIUI screen"
        }, autoAt, Fix.AUTOSTART)

        // Recents lock: cannot verify, stays honest (plan step 8).
        out += Item(RECENTS, "Lock in Recents", Status.UNKNOWN,
            "app cannot verify — check it yourself", 0L, Fix.NONE)

        // Gmail: picked account still on the phone? Without a
        // contacts/accounts permission the list may be empty —
        // then say unknown, never invent a removal.
        val accounts = try {
            AccountManager.get(ctx)
                .getAccountsByType("com.google")
                .map { it.name.lowercase() }
        } catch (e: Exception) { emptyList() }
        out += Item(GMAIL, "Gmail", when {
            email == null -> Status.BROKEN
            accounts.isNotEmpty() &&
                email.lowercase() !in accounts -> Status.BROKEN
            accounts.isNotEmpty() -> Status.OK
            else -> Status.UNKNOWN
        }, when {
            email == null -> "no Gmail picked"
            accounts.isNotEmpty() &&
                email.lowercase() !in accounts ->
                "picked Gmail is no longer on this phone"
            accounts.isNotEmpty() -> email
            else -> "$email (account list not visible to verify)"
        }, now, Fix.EMAIL)

        // Apps Script API: read on its page; date-carried.
        val apiOff = Store.get(ctx, Store.K_API_OFF) == "1"
        val apiAt = Store.get(ctx, Store.K_API_SEEN_AT)
            ?.toLongOrNull() ?: 0L
        val apiDone = SetupState.load(ctx)
            .done(SetupState.STEP_SCRIPT_API)
        out += Item(API, "Apps Script API", when {
            apiOff -> Status.BROKEN
            apiDone && apiAt > 0 && now - apiAt > STALE_MS ->
                Status.STALE
            apiDone -> Status.OK
            email == null -> Status.UNKNOWN
            else -> Status.BROKEN
        }, when {
            apiOff -> "OFF — redo setup step 2"
            apiDone && apiAt > 0 -> "ON — " + ageText(apiAt) +
                if (now - apiAt > STALE_MS) ", tap to re-check" else ""
            apiDone -> "ON (date not recorded)"
            else -> "not turned ON yet — setup step 2"
        }, apiAt, Fix.SETUP_STEP2)

        // Bridge script/Sheet/token: last ping probe. Offline
        // pauses judgement instead of false red.
        val scriptProbe = probe(ctx, SCRIPT)
        out += Item(SCRIPT, "Google bridge (script + Sheet)", when {
            !setUp -> Status.UNKNOWN
            !net -> Status.UNKNOWN
            scriptProbe == null -> Status.UNKNOWN
            else -> scriptProbe.first
        }, when {
            !setUp -> "setup not finished"
            !net -> "no internet — not checked"
            scriptProbe == null -> "not checked yet"
            else -> scriptProbe.third + " (" +
                ageText(scriptProbe.second) + ")"
        }, scriptProbe?.second ?: 0L, Fix.SETUP)

        // Firebase: last self-test probe + stored error.
        val fbProbe = probe(ctx, FIREBASE)
        val fbUrl = Store.get(ctx, Store.K_FB_URL)
        val fbErr = Store.get(ctx, Store.K_FB_ERROR)
        out += Item(FIREBASE, "Firebase", when {
            fbUrl == null -> if (setUp) Status.BROKEN
                else Status.UNKNOWN
            !net -> Status.UNKNOWN
            fbProbe?.first == Status.BROKEN -> Status.BROKEN
            fbProbe?.first == Status.OK -> Status.OK
            fbErr != null -> Status.BROKEN
            else -> Status.UNKNOWN
        }, when {
            fbUrl == null -> "not set up — setup step 6"
            !net -> "no internet — not checked"
            fbProbe?.first == Status.BROKEN -> fbProbe.third
            fbProbe?.first == Status.OK ->
                "database ok (" + ageText(fbProbe.second) + ")"
            fbErr != null -> fbErr
            else -> "not checked yet"
        }, fbProbe?.second ?: 0L, Fix.SETUP_STEP6)

        // Bridge service: actual running instance, not the
        // stored ON flag. Stored ON + not running = broken
        // (force-stop/kill), self-heal on app open.
        val storedOn = Store.get(ctx, Store.K_BRIDGE_ON) == "1"
        val running = BridgeService.isRunning()
        out += Item(SERVICE, "Bridge service", when {
            !setUp -> Status.UNKNOWN
            running -> Status.OK
            storedOn -> Status.BROKEN
            else -> Status.BROKEN
        }, when {
            !setUp -> "setup not finished"
            running -> "running"
            storedOn -> "was ON but stopped (force-stop/kill?)"
            else -> "bridge is OFF — turn the switch on"
        }, now, Fix.BRIDGE_SWITCH)

        // Termux SSH: last banner probe.
        val sshProbe = probe(ctx, TERMUX)
        out += Item(TERMUX, "Termux SSH", when {
            sshProbe == null -> Status.UNKNOWN
            else -> sshProbe.first
        }, when {
            sshProbe == null -> "not checked yet"
            sshProbe.first == Status.OK -> "sshd awake"
            else -> "sshd asleep — tap for the command"
        }, sshProbe?.second ?: 0L, Fix.TERMUX)

        // Token expiry: computed from last use.
        out += Item(TOKEN, "Token", when {
            !setUp -> Status.UNKNOWN
            BridgeClient.tokenExpired(ctx) -> Status.BROKEN
            BridgeClient.tokenExpiringSoon(ctx) -> Status.STALE
            else -> Status.OK
        }, when {
            !setUp -> "no token yet"
            BridgeClient.tokenExpired(ctx) ->
                "expired — New token in Connect Muse"
            BridgeClient.tokenExpiringSoon(ctx) ->
                "expires in ${BridgeClient.tokenDaysLeft(ctx)}d " +
                    "if unused"
            else -> "valid, ${BridgeClient.tokenDaysLeft(ctx)}d left"
        }, now, Fix.CONNECT)

        // Setup-zip daily update check: silent unless the watcher
        // ack is stale by more than 7 days.
        SetupZipUpdate.staleStatusText(ctx)?.let { stale ->
            out += Item(SETUP_ZIP, "Setup tools update",
                Status.STALE, stale, now, Fix.NONE)
        }

        return out
    }

    /** Live Firebase self-test (plan step 7): pair/zip are
     *  shown only when this currently passes. Returns true /
     *  false (refused) / null (cannot tell: offline/no setup).
     *  Records the probe either way. Call off the UI thread. */
    fun firebaseSelfTest(ctx: Context): Boolean? {
        val fb = Store.get(ctx, Store.K_FB_URL)
        val tok = Store.get(ctx, Store.K_MUSE_TOKEN)
        if (fb == null || tok == null) return null
        if (!internetOn(ctx)) {
            recordProbe(ctx, FIREBASE, null, "no internet")
            return null
        }
        return try {
            val space = BridgeClient.sha256Hex(tok)
            val u = java.net.URL("$fb/s/$space/selftest.json?print=silent")
            val c = u.openConnection() as java.net.HttpURLConnection
            c.requestMethod = "PUT"; c.doOutput = true
            c.connectTimeout = 8000; c.readTimeout = 8000
            c.outputStream.use { it.write("\"ok\"".toByteArray()) }
            val code = c.responseCode
            if (code in 200..299) {
                val d = java.net.URL("$fb/s/$space/selftest.json?print=silent")
                    .openConnection() as java.net.HttpURLConnection
                d.requestMethod = "DELETE"; d.responseCode
                Store.remove(ctx, Store.K_FB_ERROR)
                recordProbe(ctx, FIREBASE, true, "database ok")
                true
            } else {
                recordProbe(ctx, FIREBASE, false,
                    "database refused the test (HTTP $code) — " +
                        "check rules (step 6.5)")
                false
            }
        } catch (e: Exception) {
            recordProbe(ctx, FIREBASE, null,
                "unreachable: ${e.message?.take(50)}")
            null
        }
    }

    fun item(ctx: Context, id: String): Item =
        evaluate(ctx).first { it.id == id }

    /** Transition watch (plan step 2): compare with the last
     *  recorded statuses; ok→broken fires ONE notification
     *  naming the step, fixing it clears that notification.
     *  First ever evaluate is baseline only — no spam for a
     *  setup that was never finished. Returns broken items. */
    fun checkTransitions(ctx: Context, notify: Boolean = true):
            List<Item> {
        val items = evaluate(ctx)
        val prevRaw = Store.get(ctx, "health_prev")
        val prev = mutableMapOf<String, String>()
        prevRaw?.split(";")?.forEach {
            val kv = it.split("=", limit = 2)
            if (kv.size == 2) prev[kv[0]] = kv[1]
        }
        if (prevRaw != null && notify) {
            for (item in items) {
                val was = prev[item.id]
                if (was == "OK" && item.broken) {
                    StepNotify.showHealth(ctx, item)
                    BridgeLog.add(ctx,
                        "Health: ${item.title} broke — ${item.reason}")
                } else if (was == "BROKEN" && !item.broken) {
                    StepNotify.clearHealth(ctx, item)
                    BridgeLog.add(ctx, "Health: ${item.title} fixed")
                }
            }
        }
        Store.put(ctx, "health_prev",
            items.joinToString(";") { "${it.id}=${it.status}" })
        return items.filter { it.broken }
    }
}
