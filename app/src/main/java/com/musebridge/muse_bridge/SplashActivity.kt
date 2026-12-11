package com.musebridge.muse_bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.animation.AlphaAnimation
import android.view.animation.ScaleAnimation
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** 1.5s splash: only the bridge animation, nothing else. */
class SplashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Ui.palette(this)
        window.statusBarColor = p.bgTop
        window.navigationBarColor = p.bgBottom
        val root = FrameLayout(this).apply { setBackgroundColor(p.bgTop) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
        }
        val art = BridgeArtView(this)
        col.addView(art, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 220)))
        col.addView(TextView(this).apply {
            text = "Muse Bridge"
            textSize = 30f
            setTextColor(p.text)
            typeface = android.graphics.Typeface.create(
                "sans-serif", android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
        })
        root.addView(col, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        col.startAnimation(ScaleAnimation(
            0.92f, 1f, 0.92f, 1f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f
        ).apply { duration = 900 })
        Handler(Looper.getMainLooper()).postDelayed({
            root.startAnimation(AlphaAnimation(1f, 0f).apply { duration = 300 })
            Handler(Looper.getMainLooper()).postDelayed({
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }, 300)
        }, 1200)
    }
}
