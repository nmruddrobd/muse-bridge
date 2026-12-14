package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** Shared sidebar for every drawer page (owner's design): each
 *  page — Connect Muse, Usage, Settings, Termux SSH guide —
 *  carries the hamburger navigation button at the top, and
 *  tapping it opens this same sidebar, so moving between pages
 *  never means going back Home first. The current page is
 *  highlighted; tapping another page replaces this one. */
object AppDrawer {

    fun build(activity: Activity, side: LinearLayout,
              drawerLayout: androidx.drawerlayout.widget.DrawerLayout,
              selected: String) {
        val p = Ui.palette(activity)
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = TextView(activity).apply {
            text = "M"
            textSize = 18f
            setTextColor(p.bgTop)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.BOLD)
            background = Ui.rounded(activity, p.accent, 22)
        }
        head.addView(avatar, LinearLayout.LayoutParams(
            Ui.dp(activity, 44), Ui.dp(activity, 44)))
        val headTexts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(activity, 14), 0, 0, 0)
        }
        Ui.text(headTexts, "Muse Bridge", 18f, p.text, bold = true)
        Ui.text(headTexts,
            Store.get(activity, Store.K_EMAIL) ?: "No Gmail picked", 11.5f)
            .apply {
                maxLines = 2
                ellipsize = null
                breakStrategy =
                    android.text.Layout.BREAK_STRATEGY_SIMPLE
            }
        head.addView(headTexts)
        side.addView(head)

        fun divider() {
            val v = android.view.View(activity)
            v.setBackgroundColor(p.surfaceStroke)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(activity, 1))
            lp.setMargins(0, Ui.dp(activity, 10), 0, Ui.dp(activity, 10))
            side.addView(v, lp)
        }
        divider()

        fun item(label: String, iconRes: Int,
                 target: Class<out Activity>) {
            val isSel = label == selected
            val tv = Ui.text(side, label, 15.5f,
                if (isSel) p.bgTop else p.text, bold = isSel)
            tv.setPadding(Ui.dp(activity, 12), Ui.dp(activity, 9),
                Ui.dp(activity, 12), Ui.dp(activity, 9))
            if (isSel) tv.background = Ui.rounded(activity, p.accent, 16)
            val icon = activity.getDrawable(iconRes)?.mutate()
            icon?.setTint(if (isSel) p.bgTop else p.accent)
            icon?.setBounds(0, 0, Ui.dp(activity, 20), Ui.dp(activity, 20))
            tv.setCompoundDrawables(icon, null, null, null)
            tv.compoundDrawablePadding = Ui.dp(activity, 10)
            tv.setOnClickListener {
                drawerLayout.closeDrawers()
                if (!isSel) {
                    activity.startActivity(
                        Intent(activity, target).addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    if (target != MainActivity::class.java)
                        activity.finish()
                }
            }
        }
        item("Home", R.drawable.ic_home, MainActivity::class.java)
        item("Connect Muse", R.drawable.ic_key, TokensActivity::class.java)
        item("Usage", R.drawable.ic_chart, UsageActivity::class.java)
        item("Server", R.drawable.ic_terminal, ServerActivity::class.java)
        item("Settings", R.drawable.ic_settings, WizardActivity::class.java)
        item("Termux SSH guide", R.drawable.ic_terminal,
            GuideActivity::class.java)

        divider()
        Ui.label(side, "Status")
        val fb = SetupState.firebaseReady(activity)
        Ui.text(side, when {
            !Store.isSetUp(activity) -> "○ Bridge not set up"
            fb -> "● Bridge live · Firebase ready"
            else -> "◐ Bridge set up · Firebase not ready — step 6"
        }, 13.5f)
        Ui.text(side, (if (UiTreeService.instance != null) "●" else "○") +
            " UI control   " +
            (if (PowerMode.shizukuGranted()) "●" else "○") + " Shizuku   " +
            (if (Store.get(activity, Store.K_ADB_STATE) == "connected")
                "●" else "○") + " ADB", 13.5f)

        val spacer = android.view.View(activity)
        side.addView(spacer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        val foot = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ver = Ui.text(foot, "Muse Bridge v" + try {
            activity.packageManager
                .getPackageInfo(activity.packageName, 0).versionName
        } catch (e: Exception) { "" }, 12.5f)
        ver.layoutParams = LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        fun releaseIcon(pkgs: List<String>, letter: String,
                        url: String, desc: String) {
            val iv = android.widget.ImageView(activity).apply {
                contentDescription = desc
                background = Ui.rounded(activity,
                    android.graphics.Color.WHITE, 14,
                    p.accent)
                elevation = Ui.dp(activity, 6).toFloat()
                setPadding(Ui.dp(activity, 7), Ui.dp(activity, 7),
                    Ui.dp(activity, 7), Ui.dp(activity, 7))
                setOnClickListener {
                    try {
                        activity.startActivity(Intent(
                            Intent.ACTION_VIEW,
                            android.net.Uri.parse(url)))
                    } catch (e: Exception) { }
                }
            }
            var icon: android.graphics.drawable.Drawable? = null
            for (pkg in pkgs) {
                try {
                    icon = activity.packageManager
                        .getApplicationIcon(pkg)
                    break
                } catch (e: Exception) { }
            }
            if (icon != null) iv.setImageDrawable(icon)
            else iv.setImageDrawable(
                android.graphics.drawable.BitmapDrawable(
                    activity.resources,
                    android.graphics.Bitmap.createBitmap(1, 1,
                        android.graphics.Bitmap.Config.ARGB_8888)))
            foot.addView(iv, LinearLayout.LayoutParams(
                Ui.dp(activity, 42), Ui.dp(activity, 42)).apply {
                setMargins(Ui.dp(activity, 10), 0, 0, 0)
            })
        }
        releaseIcon(listOf("com.hamondev.shevery",
            "moe.shizuku.privileged.api"), "S",
            "https://github.com/HmnDev-Tech/shevery/releases",
            "Shevery releases")
        releaseIcon(listOf("com.termux", "ai.antigem"), "T",
            "https://github.com/termux/termux-app/releases",
            "Termux releases")
        side.addView(foot)
    }
}
