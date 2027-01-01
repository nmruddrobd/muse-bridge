package com.musebridge.muse_bridge

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/** Control paths (owner's design): at the very start the user
 *  sees all three together — Accessibility (the mandatory
 *  baseline), ADB, Shizuku — and must choose and set up ONE of
 *  them; without one the app does not proceed. ADB/Shizuku also
 *  switch Accessibility on by themselves, so the baseline ends
 *  up covered either way. Root is never requested. */
object PowerMode {

    const val PATH_ACCESSIBILITY = "accessibility"
    const val PATH_ADB = "adb"
    const val PATH_SHIZUKU = "shizuku"

    fun accessibilityOn(): Boolean = UiTreeService.instance != null

    /** Enabled in Settings, even if the service process has not
     *  (re)bound yet — the state right after an app update. The
     *  gate must not treat this as "never set up". */
    fun accessibilityEnabledInSettings(ctx: Context): Boolean = try {
        val enabled = android.provider.Settings.Secure.getString(
            ctx.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: ""
        enabled.split(':').any {
            it.equals("com.musebridge.muse_bridge/.UiTreeService", true) ||
            it.equals("com.musebridge.muse_bridge/" +
                "com.musebridge.muse_bridge.UiTreeService", true)
        }
    } catch (_: Exception) { false }

    /** Auto-enable UiTreeService via Shizuku or ADB if connected.
     *  Rescue mode (force=false, the background loop): only when
     *  the service is still listed as enabled in Settings but its
     *  process died — a user who deliberately turned it OFF in
     *  Settings is never overridden. Setup screens pass
     *  force=true from an explicit user tap. */
    fun autoEnableAccessibility(ctx: Context,
                                force: Boolean = false): Boolean {
        if (UiTreeService.instance != null) return true
        val useShizuku = shizukuGranted()
        val useAdb = !useShizuku && adbConnected(ctx)
        if (!useShizuku && !useAdb) return false
        fun run(cmd: String): String =
            if (useShizuku) shizukuShell(ctx, cmd) else AdbClient.shell(ctx, cmd)
        val current = run("settings get secure enabled_accessibility_services").trim()
        val mine = "com.musebridge.muse_bridge/.UiTreeService"
        if (!force && !current.contains(mine)) return false
        if (current.contains(mine)) {
            // Listed as enabled but the service is not running
            // (typical right after an update): toggle it off and
            // back on so Android rebinds it. Other services kept.
            val others = current.split(':')
                .filter { it.isNotBlank() && it != mine }
            run("settings put secure enabled_accessibility_services " +
                "'" + others.joinToString(":") + "'")
            Thread.sleep(600)
            run("settings put secure enabled_accessibility_services " +
                "'" + (others + mine).joinToString(":") + "'")
        } else {
            val next = if (current.isEmpty() || current == "null") mine
                else "$current:$mine"
            run("settings put secure enabled_accessibility_services '$next'")
        }
        run("settings put secure accessibility_enabled 1")
        BridgeLog.add(ctx, "UI control auto-enabled via ${if (useShizuku) "Shizuku" else "ADB"}")
        return true
    }

    fun adbConnected(ctx: Context): Boolean =
        Store.get(ctx, Store.K_ADB_STATE) == "connected"

    /** One control path is truly set up. */
    fun controlReady(ctx: Context): Boolean =
        accessibilityOn() || adbConnected(ctx) || shizukuGranted()

    /** Which path is live right now, for honest labels. */
    fun livePath(ctx: Context): String? = when {
        accessibilityOn() -> PATH_ACCESSIBILITY
        shizukuGranted() -> PATH_SHIZUKU
        adbConnected(ctx) -> PATH_ADB
        else -> null
    }

    fun shizukuInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0); true
    } catch (e: Exception) { false }

    fun shizukuRunning(): Boolean = try { Shizuku.pingBinder() } catch (e: Exception) { false }

    fun shizukuGranted(): Boolean = try {
        shizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) { false }

    fun shizukuUid(): Int = try { Shizuku.getUid() } catch (e: Exception) { -1 }

    fun shizukuState(ctx: Context): String = when {
        !shizukuInstalled(ctx) -> "off"
        !shizukuRunning() -> "installed-not-running"
        shizukuGranted() -> "granted"
        else -> "running"
    }

    fun requestShizuku() {
        try { Shizuku.requestPermission(4243) } catch (e: Exception) { /* not running */ }
    }

    /** Run a shell command through Shizuku's remote process. */
    fun shizukuShell(ctx: Context, command: String): String {
        if (!shizukuGranted()) return "ERROR shizuku not granted"
        return try {
            val m = Shizuku::class.java.getDeclaredMethod("newProcess",
                Array<String>::class.java, Array<String>::class.java, String::class.java)
            m.isAccessible = true
            val process = m.invoke(null, arrayOf("sh", "-c", command), null, null)
                as Process
            // 256 KB total cap across stdout+stderr (500 KB Drive
            // rule). Both streams are drained on their own threads
            // so a chatty stderr cannot deadlock the process; past
            // the cap the process is destroyed, never buffered.
            var outPair: Pair<String, Boolean> = "" to false
            var errPair: Pair<String, Boolean> = "" to false
            val outThread = Thread {
                outPair = AdbClient.readCapped(process.inputStream,
                    AdbClient.SHELL_OUTPUT_CAP)
            }
            val errThread = Thread {
                errPair = AdbClient.readCapped(process.errorStream,
                    AdbClient.SHELL_OUTPUT_CAP)
            }
            outThread.start(); errThread.start()
            outThread.join(120_000); errThread.join(5_000)
            if (outPair.second || errPair.second ||
                outPair.first.length + errPair.first.length >
                AdbClient.SHELL_OUTPUT_CAP) {
                try { process.destroy() } catch (_: Exception) { }
            }
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                try { process.destroyForcibly() } catch (_: Exception) { }
            }
            BridgeLog.add(ctx, "Shizuku shell (command not logged)")
            val combined = outPair.first + errPair.first
            val overCap = combined.length > AdbClient.SHELL_OUTPUT_CAP
            AdbClient.cappedText(
                if (overCap) combined.take(AdbClient.SHELL_OUTPUT_CAP)
                else combined,
                outPair.second || errPair.second || overCap)
        } catch (e: Exception) {
            "ERROR ${e.message}"
        }
    }
}
