package com.musebridge.muse_bridge

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Checks GitHub Releases for Muse Bridge updates, notifies on new releases,
 *  and downloads + installs MuseBridge-release.apk via PackageInstaller. */
object UpdateChecker {
    private const val RELEASES_URL =
        "https://api.github.com/repos/nmruddrobd/muse-bridge/releases?per_page=10"
    private const val CHANNEL_ID = "updates"
    private const val NOTIF_ID = 4201
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    data class ReleaseInfo(
        val tag: String,
        val name: String,
        val notes: String,
        val prerelease: Boolean,
        val apkUrl: String,
        val htmlUrl: String,
        val sha256: String = ""
    )

    private const val LATEST_WEB_URL =
        "https://github.com/nmruddrobd/muse-bridge/releases/latest"

    private data class FetchResult(
        val release: ReleaseInfo?,
        val error: String?
    )

    @Volatile private var checking = false
    @Volatile private var dialogShowing = false

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
    } catch (_: Exception) { "0.0.0" }

    fun checkOnLaunch(activity: Activity) {
        val last = Store.get(activity, Store.K_UPDATE_LAST_CHECK)?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return
        check(activity, manual = false)
    }

    fun check(activity: Activity, manual: Boolean) {
        if (checking) return
        checking = true
        thread {
            val res = fetchLatest(activity)
            val found = res.release
            checking = false
            if (res.error == null) {
                Store.put(activity, Store.K_UPDATE_LAST_CHECK,
                    System.currentTimeMillis().toString())
            }
            if (found != null) {
                notifyIfNew(activity, found)
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (res.error != null) {
                    if (manual) {
                        Toast.makeText(activity,
                            "Could not check for updates (${res.error}).",
                            Toast.LENGTH_LONG).show()
                    }
                    return@runOnUiThread
                }
                if (found == null) {
                    if (manual) {
                        Toast.makeText(activity,
                            "You are on the latest version (v${currentVersion(activity)}).",
                            Toast.LENGTH_SHORT).show()
                    }
                    return@runOnUiThread
                }
                val dismissed = Store.get(activity, Store.K_DISMISSED_UPDATE)
                if (!manual && dismissed == found.tag) return@runOnUiThread
                showDialog(activity, found)
            }
        }
    }

    private fun fetchLatest(ctx: Context): FetchResult {
        val betaOn = Store.get(ctx, Store.K_BETA_UPDATES) == "1"
        val cur = currentVersion(ctx)
        if (cur == "0.0.0") return FetchResult(null, "unknown version")
        var apiErr: String? = null
        val json = try {
            val c = URL(RELEASES_URL).openConnection() as HttpURLConnection
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "MuseBridge/$cur")
            c.connectTimeout = 8000; c.readTimeout = 8000
            val code = c.responseCode
            if (code !in 200..299) {
                apiErr = "HTTP $code"
                null
            } else {
                c.inputStream.bufferedReader().readText()
            }
        } catch (e: Exception) {
            apiErr = e.message?.take(40) ?: "network"
            null
        }

        if (json == null) {
            // GitHub API is rate-limited (60/hr per IP on shared carrier NAT);
            // fall back to the rate-limit-free web /releases/latest redirect.
            return fetchLatestViaRedirect(cur, apiErr)
        }

        val arr = try { JSONArray(json) } catch (_: Exception) {
            return fetchLatestViaRedirect(cur, "bad response")
        }
        var best: ReleaseInfo? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("draft", false)) continue
            val pre = o.optBoolean("prerelease", false)
            if (pre && !betaOn) continue
            val tag = o.optString("tag_name", "").trim()
            if (tag.isEmpty() || compareVersions(tag, cur) <= 0) continue
            val assets = o.optJSONArray("assets")
            var apkUrl = ""
            var apkDigest = ""
            if (assets != null) {
                for (j in 0 until assets.length()) {
                    val a = assets.optJSONObject(j) ?: continue
                    val n = a.optString("name", "")
                    if (n.endsWith(".apk", true)) {
                        apkUrl = a.optString("browser_download_url", "")
                        apkDigest = a.optString("digest", "")
                            .removePrefix("sha256:")
                        if (n.contains("release", true)) break
                    }
                }
            }
            // Only ever download from GitHub itself over HTTPS.
            val host = try { URL(apkUrl).host } catch (e: Exception) { "" }
            if (!apkUrl.startsWith("https://") ||
                (host != "github.com" &&
                 !host.endsWith(".githubusercontent.com"))) continue
            if (apkUrl.isEmpty()) continue
            val cand = ReleaseInfo(
                tag = tag,
                name = o.optString("name", tag).ifBlank { tag },
                notes = o.optString("body", "").trim(),
                prerelease = pre,
                apkUrl = apkUrl,
                htmlUrl = o.optString("html_url",
                    "https://github.com/nmruddrobd/muse-bridge/releases"),
                sha256 = apkDigest
            )
            if (best == null || compareVersions(cand.tag, best.tag) > 0) {
                best = cand
            }
        }
        return FetchResult(best, null)
    }

    private fun fetchLatestViaRedirect(cur: String, apiErr: String?): FetchResult {
        return try {
            val c = URL(LATEST_WEB_URL).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "MuseBridge/$cur")
            c.connectTimeout = 8000; c.readTimeout = 8000
            val code = c.responseCode
            val loc = c.getHeaderField("Location")?.trim() ?: ""
            c.disconnect()
            val marker = "/releases/tag/"
            val idx = loc.indexOf(marker)
            if (code !in 300..399 || idx < 0) {
                return FetchResult(null, apiErr ?: "HTTP $code")
            }
            val tag = loc.substring(idx + marker.length)
                .substringBefore('?').substringBefore('#').trim()
            if (tag.isEmpty() || compareVersions(tag, cur) <= 0) {
                return FetchResult(null, null)
            }
            val apkUrl = "https://github.com/nmruddrobd/muse-bridge/releases/download/$tag/MuseBridge-release.apk"
            FetchResult(
                ReleaseInfo(
                    tag = tag,
                    name = "Muse Bridge $tag",
                    notes = "New release available on GitHub.",
                    prerelease = tag.contains("beta", true),
                    apkUrl = apkUrl,
                    htmlUrl = loc
                ),
                null
            )
        } catch (e: Exception) {
            FetchResult(null, apiErr ?: e.message?.take(40) ?: "network")
        }
    }

    internal fun compareVersions(a: String, b: String): Int {
        val pa = a.removePrefix("v").removePrefix("V")
            .split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .map { it.toIntOrNull() ?: 0 }
        val pb = b.removePrefix("v").removePrefix("V")
            .split(Regex("[^0-9]+")).filter { it.isNotEmpty() }
            .map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        // Same numbers: stable beats beta, so a beta install is
        // offered the stable build of the same number.
        val aBeta = a.contains("beta", true)
        val bBeta = b.contains("beta", true)
        return when {
            aBeta == bBeta -> 0
            aBeta -> -1
            else -> 1
        }
    }

    private fun notifyIfNew(ctx: Context, rel: ReleaseInfo) {
        if (Store.get(ctx, Store.K_UPDATE_NOTIFIED_TAG) == rel.tag) return
        Store.put(ctx, Store.K_UPDATE_NOTIFIED_TAG, rel.tag)
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(CHANNEL_ID, "App Updates",
                    NotificationManager.IMPORTANCE_DEFAULT)
                nm.createNotificationChannel(ch)
            }
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_update", true)
            }
            val pi = PendingIntent.getActivity(ctx, NOTIF_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val label = if (rel.prerelease) "${rel.tag} (Beta)" else rel.tag
            val b = if (Build.VERSION.SDK_INT >= 26)
                android.app.Notification.Builder(ctx, CHANNEL_ID)
            else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx)
            val n = b.setSmallIcon(R.drawable.ic_bridge_notif)
                .setColor(android.graphics.Color.rgb(45, 212, 191))
                .setContentTitle("Muse Bridge $label available")
                .setContentText("Tap to download and install the update.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (_: Exception) { }
    }

    private fun showDialog(activity: Activity, rel: ReleaseInfo) {
        if (dialogShowing) return
        dialogShowing = true
        val p = Ui.palette(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(activity, p.surface, 22, p.surfaceStroke)
            setPadding(Ui.dp(activity, 22), Ui.dp(activity, 20),
                Ui.dp(activity, 22), Ui.dp(activity, 18))
        }
        val titleText = if (rel.prerelease)
            "Beta update: ${rel.tag}" else "Update available: ${rel.tag}"
        Ui.text(card, titleText, 19f, p.text, bold = true)
        Ui.text(card, "Installed: v${currentVersion(activity)}", 13f, p.textDim)
        val noteSummary = rel.notes.lineSequence().take(8).joinToString("\n").take(360)
        if (noteSummary.isNotBlank()) {
            Ui.text(card, noteSummary, 14f, p.text).apply {
                setPadding(0, Ui.dp(activity, 10), 0, 0)
            }
        }
        val statusTv = Ui.text(card, "", 13.5f, p.accent).apply {
            setPadding(0, Ui.dp(activity, 8), 0, 0)
        }
        val dontRemind = CheckBox(activity).apply {
            text = "Don't remind me for ${rel.tag}"
            textSize = 13.5f
            setTextColor(p.textDim)
        }
        card.addView(dontRemind)

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, Ui.dp(activity, 12), 0, 0)
        }
        val dlg = AlertDialog.Builder(activity)
            .setView(card).setCancelable(true).create().apply {
                window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setOnDismissListener { dialogShowing = false }
            }
        val laterBtn = Button(activity).apply {
            text = "Later"; isAllCaps = false; textSize = 15f
            setTextColor(p.text)
            background = Ui.rounded(activity, p.bgTop, 14, p.surfaceStroke)
            setOnClickListener {
                if (dontRemind.isChecked) {
                    Store.put(activity, Store.K_DISMISSED_UPDATE, rel.tag)
                }
                dlg.dismiss()
            }
        }
        val updateBtn = Button(activity).apply {
            text = "Update now"; isAllCaps = false; textSize = 15f
            setTextColor(p.onAccent)
            background = Ui.rounded(activity, p.accent, 14)
        }
        updateBtn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !activity.packageManager.canRequestPackageInstalls()) {
                statusTv.text = "Allow 'Install unknown apps' first, then tap Update now."
                try {
                    activity.startActivity(Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")))
                } catch (_: Exception) { }
                return@setOnClickListener
            }
            updateBtn.isEnabled = false
            laterBtn.isEnabled = false
            statusTv.text = "Downloading ${rel.tag}…"
            downloadAndInstall(activity, rel, statusTv) { ok ->
                activity.runOnUiThread {
                    if (ok) {
                        dlg.dismiss()
                    } else {
                        updateBtn.isEnabled = true
                        laterBtn.isEnabled = true
                    }
                }
            }
        }
        listOf(laterBtn, updateBtn).forEach {
            it.minHeight = Ui.dp(activity, 48)
            it.minimumHeight = Ui.dp(activity, 48)
            it.setPadding(Ui.dp(activity, 10), Ui.dp(activity, 4), Ui.dp(activity, 10), Ui.dp(activity, 4))
        }
        row.addView(laterBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(0, 0, Ui.dp(activity, 6), 0) })
        row.addView(updateBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { setMargins(Ui.dp(activity, 6), 0, 0, 0) })
        card.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        dlg.show()
    }

    /** Silent self-update session params, as far as Android allows.
     *  USER_ACTION_NOT_REQUIRED (API 31+) asks for no confirm dialog;
     *  setRequestUpdateOwnership (API 34+) claims update ownership so
     *  this app becomes the installer of record and later updates are
     *  silent too. Android only honours the silent path when this app
     *  already is the installer of record (or holds ownership) — a
     *  copy first installed by ADB/sideload may still need one user
     *  confirm, surfaced by InstallReceiver as a fallback card. */
    fun silentSessionParams(ctx: Context, pkg: String):
            PackageInstaller.SessionParams {
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                params.setRequireUserAction(
                    PackageInstaller.SessionParams
                        .USER_ACTION_NOT_REQUIRED)
            } catch (_: Exception) { }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            try { params.setRequestUpdateOwnership(true) }
            catch (_: Exception) { }
        }
        try {
            val installer = if (Build.VERSION.SDK_INT >= 30) {
                ctx.packageManager.getInstallSourceInfo(pkg)
                    .installingPackageName
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getInstallerPackageName(pkg)
            }
            BridgeLog.add(ctx,
                "Silent update session for $pkg; " +
                    "installer of record: ${installer ?: "unknown"}" +
                    if (installer == ctx.packageName)
                        " (this app — silent expected)"
                    else " (not this app — one confirm may be needed)")
        } catch (_: Exception) { }
        return params
    }

    private fun downloadAndInstall(
        ctx: Context,
        rel: ReleaseInfo,
        statusTv: TextView,
        done: (Boolean) -> Unit
    ) {
        thread {
            try {
                val c = URL(rel.apkUrl).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 15000; c.readTimeout = 30000
                if (c.responseCode !in 200..299) {
                    (ctx as? Activity)?.runOnUiThread {
                        statusTv.text = "Download failed (HTTP ${c.responseCode})"
                    }
                    done(false); return@thread
                }
                val finalHost = try { c.url.host } catch (e: Exception) { "" }
                if (c.url.protocol != "https" ||
                    (finalHost != "github.com" &&
                     !finalHost.endsWith(".githubusercontent.com"))) {
                    (ctx as? Activity)?.runOnUiThread {
                        statusTv.text = "Update refused: unexpected download host"
                    }
                    done(false); return@thread
                }
                val pi = ctx.packageManager.packageInstaller
                val params = silentSessionParams(ctx, ctx.packageName)
                val sid = pi.createSession(params)
                val session = pi.openSession(sid)
                val total = c.contentLength
                var readTotal = 0L
                val digest = java.security.MessageDigest
                    .getInstance("SHA-256")
                session.openWrite("base.apk", 0, -1).use { out ->
                    c.inputStream.use { inp ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100) / total).toInt()
                                (ctx as? Activity)?.runOnUiThread {
                                    statusTv.text = "Downloading… $pct%"
                                }
                            }
                        }
                    }
                    session.fsync(out)
                }
                if (rel.sha256.isNotEmpty()) {
                    val got = digest.digest()
                        .joinToString("") { "%02x".format(it) }
                    if (!got.equals(rel.sha256, true)) {
                        try { session.abandon() } catch (e: Exception) { }
                        (ctx as? Activity)?.runOnUiThread {
                            statusTv.text =
                                "Update refused: download hash mismatch"
                        }
                        BridgeLog.add(ctx,
                            "Update refused: APK hash mismatch")
                        done(false); return@thread
                    }
                }
                val cb = Intent(ctx, InstallReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(ctx, sid, cb, flags)
                session.commit(pending.intentSender)
                done(true)
            } catch (e: Exception) {
                (ctx as? Activity)?.runOnUiThread {
                    statusTv.text = "Update failed: ${e.message ?: "network error"}"
                }
                done(false)
            }
        }
    }

    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(
                PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                // Root cause of stuck Drive-push installs: silent
                // self-update is only allowed for the installer of
                // record; otherwise the system asks the user. A
                // background startActivity of the confirm intent is
                // blocked (Android 10+ BAL, stricter on MIUI), so
                // the confirm screen never appeared and the session
                // hung. Surface it properly instead: high-priority
                // full-screen notification whose tap launches the
                // confirm intent, plus an accessibility-overlay card
                // with an Install button when that service is live.
                BridgeLog.add(context,
                    "Install needs user confirmation; showing prompt")
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    showInstallConfirm(context, confirm)
                }
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Toast.makeText(context,
                    "Install failed: ${msg ?: "error $status"}",
                    Toast.LENGTH_LONG).show()
            }
        }

        private fun showInstallConfirm(context: Context, confirm: Intent) {
            val quiet = Store.isQuietMode(context)
            // 1) Notification: tap = user action, so the confirm activity
            //    launch is allowed. Quiet mode avoids full-screen/overlay hijack.
            try {
                val nm = context.getSystemService(
                    NotificationManager::class.java)
                if (Build.VERSION.SDK_INT >= 26 &&
                    nm.getNotificationChannel("install_confirm") == null) {
                    nm.createNotificationChannel(NotificationChannel(
                        "install_confirm", "Install confirmation",
                        NotificationManager.IMPORTANCE_HIGH).apply {
                        enableVibration(true)
                    })
                }
                val pi = PendingIntent.getActivity(
                    context, 9911, confirm,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE)
                val nb = android.app.Notification.Builder(
                    context, "install_confirm")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Muse is sending you an app update")
                    .setContentText("Tap to confirm the install")
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                if (!quiet) {
                    nb.setCategory(android.app.Notification.CATEGORY_CALL)
                    nb.setPriority(android.app.Notification.PRIORITY_MAX)
                    nb.setFullScreenIntent(pi, true)
                }
                nm.notify(9911, nb.build())
            } catch (e: Exception) {
                BridgeLog.add(context,
                    "Install confirm notification failed: ${e.message}")
            }
            // 2) Always show the compact Install / Cancel overlay card when Accessibility is live
            //    so OS-mandated install confirmation never stalls invisibly.
            //    the tap is a user interaction, so launching the
            //    confirm intent from it is allowed even on MIUI.
            val svc = UiTreeService.instance ?: return
            try {
                val wm = svc.getSystemService(
                    Context.WINDOW_SERVICE) as android.view.WindowManager
                val d = svc.resources.displayMetrics.density
                fun dp(v: Int) = (v * d).toInt()
                val card = LinearLayout(svc).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    background = android.graphics.drawable
                        .GradientDrawable().apply {
                            setColor(Color.rgb(24, 34, 38))
                            cornerRadius = 16f * d
                        }
                    elevation = 16f * d
                }
                card.addView(TextView(svc).apply {
                    text = "Muse is sending you an app update"
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                })
                card.addView(TextView(svc).apply {
                    text = "Tap Install to confirm. " +
                        "Cancel: nothing is installed."
                    setTextColor(Color.LTGRAY)
                    textSize = 13f
                    setPadding(0, dp(4), 0, dp(12))
                })
                val row = LinearLayout(svc).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                lateinit var remove: () -> Unit
                row.addView(Button(svc).apply {
                    text = "Cancel"
                    setOnClickListener { remove() }
                })
                row.addView(Button(svc).apply {
                    text = "Install"
                    setOnClickListener {
                        remove()
                        try { svc.startActivity(confirm) }
                        catch (e: Exception) {
                            BridgeLog.add(context,
                                "Install confirm launch failed: " +
                                    "${e.message}")
                        }
                    }
                })
                card.addView(row)
                val lp = android.view.WindowManager.LayoutParams(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                    android.view.WindowManager.LayoutParams
                        .TYPE_ACCESSIBILITY_OVERLAY,
                    android.view.WindowManager.LayoutParams
                        .FLAG_NOT_FOCUSABLE,
                    android.graphics.PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP
                    y = dp(48)
                    horizontalMargin = 0.04f
                }
                remove = {
                    try { wm.removeView(card) } catch (_: Exception) { }
                }
                wm.addView(card, lp)
            } catch (e: Exception) {
                BridgeLog.add(context,
                    "Install confirm overlay failed: ${e.message}")
            }
        }
    }
}
