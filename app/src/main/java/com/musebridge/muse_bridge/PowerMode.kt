package com.musebridge.muse_bridge

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/** Optional power tiers: Shizuku (shell/root via its app) and the
 *  app's own ADB client. Neither is required; Accessibility is the
 *  baseline. Root is never requested. */
object PowerMode {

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
            val out = process.inputStream.bufferedReader().readText()
            val err = process.errorStream.bufferedReader().readText()
            process.waitFor()
            BridgeLog.add(ctx, "Shizuku shell: ${command.take(60)}")
            (out + err).trim().ifEmpty { "OK" }
        } catch (e: Exception) {
            "ERROR ${e.message}"
        }
    }
}
