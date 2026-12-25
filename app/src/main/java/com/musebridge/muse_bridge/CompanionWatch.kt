package com.musebridge.muse_bridge

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers the user's paired companion apps (Terminal: Termux / AntiGem /
 * custom; Power helper: Shizuku / Wireless ADB), wakes them SILENTLY in the
 * background without ever hijacking the foreground screen, and serves the
 * headless management commands on 127.0.0.1:8766.
 */
object CompanionWatch {

    @Volatile private var sshFailCount = 0
    @Volatile private var lastSshWakeElapsed = 0L
    @Volatile private var shizukuFailCount = 0
    @Volatile private var lastShizukuWakeElapsed = 0L

    fun rememberTerminal(ctx: Context, pkg: String?) {
        if (pkg.isNullOrBlank()) {
            Store.remove(ctx, Store.K_TERMINAL_PKG)
        } else {
            Store.put(ctx, Store.K_TERMINAL_PKG, pkg.trim())
        }
    }

    fun rememberedTerminal(ctx: Context): String? {
        val saved = Store.get(ctx, Store.K_TERMINAL_PKG)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            ctx.packageManager.getPackageInfo(saved, 0)
            saved
        } catch (_: Exception) {
            null
        }
    }

    /** Learn the active terminal package automatically from Watcher v2's
     *  $HOME path (e.g. /data/user/0/ai.antigem/files/home or
     *  /data/data/com.termux/files/home) whenever none is pinned yet or the
     *  pinned package is uninstalled. */
    fun autoDetectTerminalFromHome(ctx: Context, homePath: String?) {
        if (homePath.isNullOrBlank()) return
        val m = Regex("""/data/(?:user/\d+|data)/([a-zA-Z0-9_.]+)/""").find(homePath)
            ?: return
        val pkg = m.groupValues[1]
        if (pkg == ctx.packageName) return
        val current = rememberedTerminal(ctx)
        if (current == null) {
            try {
                ctx.packageManager.getPackageInfo(pkg, 0)
                Store.put(ctx, Store.K_TERMINAL_PKG, pkg)
                BridgeLog.add(ctx, "Companion remembered: terminal=$pkg")
            } catch (_: Exception) { }
        }
    }

    fun rememberControlPath(ctx: Context, path: String, helperPkg: String? = null) {
        Store.put(ctx, "control_path", path)
        if (!helperPkg.isNullOrBlank()) {
            Store.put(ctx, Store.K_HELPER_PKG, helperPkg)
        }
    }

    fun resetSshBackoff() {
        sshFailCount = 0
    }

    fun resetShizukuBackoff() {
        shizukuFailCount = 0
    }

    /** Periodic background health check: silently wakes remembered companions
     *  (never opens any foreground UI) with strict anti-loop backoff. */
    fun tryWakeAll(ctx: Context, reason: String) {
        if (!Store.isAutoWakeOn(ctx)) return

        // 1. Shizuku: if user chose Shizuku, it died, and wireless AdbClient is live,
        //    run Shizuku's starter script headlessly in the background.
        val chosen = Store.get(ctx, "control_path")
        if (PowerMode.shizukuGranted()) {
            shizukuFailCount = 0
        } else if (chosen == PowerMode.PATH_SHIZUKU &&
            PowerMode.shizukuInstalled(ctx) &&
            !PowerMode.shizukuRunning() &&
            PowerMode.adbConnected(ctx)) {
            val now = SystemClock.elapsedRealtime()
            val cooldown = if (shizukuFailCount == 0) 60_000L else 10 * 60_000L
            if (shizukuFailCount < 2 && now - lastShizukuWakeElapsed >= cooldown) {
                lastShizukuWakeElapsed = now
                try {
                    AdbClient.shell(ctx,
                        "sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh >/dev/null 2>&1 || " +
                            "sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh >/dev/null 2>&1")
                    Thread.sleep(800)
                } catch (_: Exception) { }
                if (PowerMode.shizukuRunning()) {
                    shizukuFailCount = 0
                    BridgeLog.add(ctx, "Companion auto-wake: Shizuku started silently ($reason)")
                } else {
                    shizukuFailCount++
                }
            }
        }

        // 2. Accessibility UI tree service: silent rebind via Shizuku or ADB.
        if (UiTreeService.instance == null &&
            (PowerMode.shizukuGranted() || PowerMode.adbConnected(ctx))) {
            try { PowerMode.autoEnableAccessibility(ctx, force = false) }
            catch (_: Exception) { }
        }

        // 3. Terminal sshd (port 8022): silent background wake if asleep.
        if (SshCheck.banner() != null) {
            sshFailCount = 0
            return
        }
        val now = SystemClock.elapsedRealtime()
        val cooldown = when (sshFailCount) {
            0 -> 45_000L
            1 -> 3 * 60_000L
            else -> 15 * 60_000L
        }
        if (sshFailCount >= 2 && reason != "connect-demand" && reason != "manual") return
        if (reason != "connect-demand" && reason != "manual" &&
            now - lastSshWakeElapsed < cooldown) return
        silentWakeTerminalOnce(ctx, reason)
    }

    /** On-demand blocking wake right when Muse connects and port 8022 is asleep:
     *  tries silent background wake once and waits up to [maxWaitMs] for sshd. */
    fun tryWakeSshBlocking(ctx: Context, maxWaitMs: Long = 2600L): Boolean {
        if (SshCheck.banner() != null) {
            sshFailCount = 0
            return true
        }
        if (!Store.isAutoWakeOn(ctx)) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastSshWakeElapsed < 15_000L) return false
        silentWakeTerminalOnce(ctx, "connect-demand")
        val deadline = SystemClock.elapsedRealtime() + maxWaitMs
        while (SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(350) } catch (_: InterruptedException) { break }
            if (SshCheck.banner() != null) {
                sshFailCount = 0
                BridgeLog.add(ctx, "Companion auto-wake: sshd woke on demand")
                return true
            }
        }
        return SshCheck.banner() != null
    }

    private fun silentWakeTerminalOnce(ctx: Context, reason: String): Boolean {
        lastSshWakeElapsed = SystemClock.elapsedRealtime()
        val targetPkg = rememberedTerminal(ctx)
            ?: TerminalApps.installed(ctx).firstOrNull()?.packageName
            ?: return false

        var dispatched = false

        // Path A: Termux RUN_COMMAND background service (100% headless, works
        // even without Shizuku/ADB when allow-external-apps=true).
        if (targetPkg.startsWith("com.termux")) {
            try {
                val prefix = "/data/data/$targetPkg/files/usr"
                val home = "/data/data/$targetPkg/files/home"
                val intent = Intent("com.termux.RUN_COMMAND").apply {
                    setClassName(targetPkg, "com.termux.app.RunCommandService")
                    putExtra("com.termux.RUN_COMMAND_PATH", "$prefix/bin/sh")
                    putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf(
                        "-c",
                        "(pgrep -x sshd >/dev/null 2>&1 || $prefix/bin/sshd >/dev/null 2>&1); " +
                            "(pgrep -f muse-bridge-key-watch >/dev/null 2>&1 || " +
                            "nohup $home/.local/bin/muse-bridge-key-watch >/dev/null 2>&1 &)"
                    ))
                    putExtra("com.termux.RUN_COMMAND_WORKDIR", home)
                    putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                }
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
                else ctx.startService(intent)
                dispatched = true
            } catch (_: Throwable) { }
        }

        // Path B: Privileged shell (Shizuku or Wireless ADB) — wake background
        // services ONLY, NEVER `am start` an Activity onto the user's screen!
        val canShizuku = PowerMode.shizukuGranted()
        val canAdb = !canShizuku && PowerMode.adbConnected(ctx)
        if (canShizuku || canAdb) {
            val runShell: (String) -> String = { cmd ->
                if (canShizuku) PowerMode.shizukuShell(ctx, cmd)
                else AdbClient.shell(ctx, cmd)
            }
            try {
                if (targetPkg.startsWith("com.termux")) {
                    val prefix = "/data/data/$targetPkg/files/usr"
                    val home = "/data/data/$targetPkg/files/home"
                    runShell(
                        "am start-foreground-service -n $targetPkg/com.termux.app.TermuxService >/dev/null 2>&1 || " +
                            "am startservice -n $targetPkg/com.termux.app.TermuxService >/dev/null 2>&1; " +
                            "am start-foreground-service -a com.termux.RUN_COMMAND " +
                            "-n $targetPkg/com.termux.app.RunCommandService " +
                            "--es com.termux.RUN_COMMAND_PATH '$prefix/bin/sh' " +
                            "--esa com.termux.RUN_COMMAND_ARGUMENTS '-c,(pgrep -x sshd || $prefix/bin/sshd); (pgrep -f muse-bridge-key-watch || nohup $home/.local/bin/muse-bridge-key-watch >/dev/null 2>&1 &)' " +
                            "--ez com.termux.RUN_COMMAND_BACKGROUND true >/dev/null 2>&1 || true"
                    )
                    dispatched = true
                } else {
                    // AntiGem or custom terminal app: wake any declared service/receiver
                    // silently without launching a MAIN UI activity.
                    runShell(
                        "cmd package resolve-intent --brief -a android.intent.action.BOOT_COMPLETED $targetPkg >/dev/null 2>&1; " +
                            "am broadcast -a com.musebridge.WAKE_TERMINAL -p $targetPkg >/dev/null 2>&1 || true"
                    )
                    dispatched = true
                }
            } catch (_: Throwable) { }
        }

        if (!dispatched) {
            sshFailCount++
            return false
        }
        try { Thread.sleep(500) } catch (_: InterruptedException) { }
        val ok = SshCheck.banner() != null
        if (ok) {
            sshFailCount = 0
            BridgeLog.add(ctx, "Companion auto-wake: $targetPkg sshd awake ($reason)")
        } else {
            sshFailCount++
        }
        return ok
    }

    /** Headless control & diagnostics over 127.0.0.1:8766 (token-authenticated).
     *  Returns null when [cmd] is not a headless-management command. */
    fun handleHeadlessCommand(
        ctx: Context,
        service: BridgeService,
        cmd: String
    ): String? {
        val parts = cmd.trim().split(Regex("\\s+"), limit = 2)
        val verb = parts[0]
        val arg = parts.getOrNull(1)?.trim() ?: ""
        return when (verb) {
            "reconnect" -> {
                service.forceReconnect("headless-api")
                JSONObject()
                    .put("ok", true)
                    .put("state", service.currentStateText())
                    .put("internet", HealthCheck.internetOn(ctx))
                    .toString()
            }
            "screen_state" -> {
                val pm = ctx.getSystemService(PowerManager::class.java)
                val km = ctx.getSystemService(KeyguardManager::class.java)
                val svc = UiTreeService.instance
                val touchAge = svc?.lastUserTouchAgeMs() ?: -1L
                JSONObject()
                    .put("interactive", pm?.isInteractive == true)
                    .put("locked", km?.isKeyguardLocked == true)
                    .put("foreground_pkg", svc?.foregroundPackage() ?: "")
                    .put("user_active", touchAge in 0..15_000L)
                    .put("last_user_touch_age_ms", touchAge)
                    .put("quiet_mode", Store.isQuietMode(ctx))
                    .put("pause_on_touch", Store.get(ctx, Store.K_PAUSE_ON_TOUCH) == "1")
                    .toString()
            }
            "companions" -> {
                val installedArr = JSONArray()
                for (app in TerminalApps.installed(ctx)) {
                    installedArr.put(JSONObject()
                        .put("pkg", app.packageName)
                        .put("label", app.label))
                }
                JSONObject()
                    .put("terminal_pkg", rememberedTerminal(ctx) ?: "")
                    .put("terminal_label", TerminalApps.primaryLabel(ctx))
                    .put("installed_terminals", installedArr)
                    .put("control_path", Store.get(ctx, "control_path") ?: "")
                    .put("helper_pkg", Store.get(ctx, Store.K_HELPER_PKG) ?: "")
                    .put("auto_wake", Store.isAutoWakeOn(ctx))
                    .put("quiet_mode", Store.isQuietMode(ctx))
                    .put("pause_on_touch", Store.get(ctx, Store.K_PAUSE_ON_TOUCH) == "1")
                    .put("sshd_awake", SshCheck.banner() != null)
                    .put("watcher_synced", WatcherSync.isSynced(ctx))
                    .put("shizuku", PowerMode.shizukuState(ctx))
                    .put("adb", Store.get(ctx, Store.K_ADB_STATE) ?: "off")
                    .toString()
            }
            "wake", "wake_companions" -> {
                tryWakeAll(ctx, "manual")
                val sshOk = tryWakeSshBlocking(ctx, 2500L)
                JSONObject()
                    .put("ok", sshOk)
                    .put("sshd_awake", sshOk)
                    .put("shizuku", PowerMode.shizukuState(ctx))
                    .put("ui_control", UiTreeService.instance != null)
                    .toString()
            }
            "logs" -> {
                val n = arg.toIntOrNull()?.coerceIn(1, 200) ?: 40
                BridgeLog.read(ctx).take(n).joinToString("\n")
                    .ifEmpty { "(no log entries)" }
            }
            "health_probe" -> {
                val fbOk = HealthCheck.firebaseSelfTest(ctx)
                val banner = SshCheck.banner()
                HealthCheck.recordProbe(ctx, HealthCheck.TERMUX,
                    banner != null, if (banner != null) "sshd awake" else "sshd asleep")
                val arr = JSONArray()
                for (item in HealthCheck.evaluate(ctx)) {
                    arr.put(JSONObject()
                        .put("id", item.id)
                        .put("title", item.title)
                        .put("status", item.status.name)
                        .put("reason", item.reason))
                }
                JSONObject()
                    .put("firebase_selftest", fbOk ?: JSONObject.NULL)
                    .put("sshd_awake", banner != null)
                    .put("items", arr)
                    .toString()
            }
            "quiet_mode" -> {
                when (arg.lowercase()) {
                    "on", "1", "true" -> Store.put(ctx, Store.K_QUIET_MODE, "1")
                    "off", "0", "false" -> Store.put(ctx, Store.K_QUIET_MODE, "0")
                }
                "quiet_mode=${Store.isQuietMode(ctx)}"
            }
            "auto_wake" -> {
                when (arg.lowercase()) {
                    "on", "1", "true" -> Store.put(ctx, Store.K_AUTO_WAKE, "1")
                    "off", "0", "false" -> Store.put(ctx, Store.K_AUTO_WAKE, "0")
                }
                "auto_wake=${Store.isAutoWakeOn(ctx)}"
            }
            "pause_on_touch" -> {
                when (arg.lowercase()) {
                    "on", "1", "true" -> Store.put(ctx, Store.K_PAUSE_ON_TOUCH, "1")
                    "off", "0", "false" -> Store.put(ctx, Store.K_PAUSE_ON_TOUCH, "0")
                }
                "pause_on_touch=${Store.get(ctx, Store.K_PAUSE_ON_TOUCH) == "1"}"
            }
            "set_terminal" -> {
                if (arg.isEmpty() || arg.equals("auto", true)) {
                    rememberTerminal(ctx, null)
                    "OK terminal=auto"
                } else {
                    try {
                        ctx.packageManager.getPackageInfo(arg, 0)
                        rememberTerminal(ctx, arg)
                        "OK terminal=$arg"
                    } catch (_: Exception) {
                        "ERROR package not installed: $arg"
                    }
                }
            }
            "keys" -> {
                val entries = WatcherSync.termuxEntries(ctx)
                JSONObject()
                    .put("watcher_synced", WatcherSync.isSynced(ctx))
                    .put("termux_key_count", entries.count { !it.malformed })
                    .toString()
            }
            else -> null
        }
    }
}
