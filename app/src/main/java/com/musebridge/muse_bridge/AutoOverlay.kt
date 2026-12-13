package com.musebridge.muse_bridge

import android.app.Service
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/** Non-touchable top pill indicating live setup automation state. */
object AutoOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var pill: View? = null

    fun setRunning(svc: Service, running: Boolean) {
        main.post {
            try {
                val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                if (running) {
                    if (pill != null) return@post
                    val tv = TextView(svc).apply {
                        text = "● Automation running"
                        textSize = 12.5f
                        setTextColor(Color.WHITE)
                        setPadding(28, 10, 28, 10)
                        background = GradientDrawable().apply {
                            setColor(Color.argb(215, 13, 148, 136))
                            cornerRadius = 40f
                        }
                    }
                    val lp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = 14
                    }
                    wm.addView(tv, lp)
                    pill = tv
                } else {
                    pill?.let { wm.removeView(it) }
                    pill = null
                }
            } catch (_: Exception) {
                if (!running) pill = null
            }
        }
    }
}
