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
    private var pointer: View? = null
    private var pointerKey: String? = null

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
                    pointer?.let { wm.removeView(it) }
                    pointer = null
                    pointerKey = null
                }
            } catch (_: Exception) {
                if (!running) {
                    pill = null; pointer = null; pointerKey = null
                }
            }
        }
    }

    /** Non-touchable arrow label pointing at a manual-tap button
     *  (e.g. "Authorize access") so the user knows to tap it. */
    fun showPointer(svc: Service, tx: Int, ty: Int, label: String) {
        val key = "$tx,$ty,$label"
        main.post {
            try {
                if (pointer != null && pointerKey == key) return@post
                val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                pointer?.let { wm.removeView(it) }
                val dm = svc.resources.displayMetrics
                val tv = TextView(svc).apply {
                    text = "↑ $label"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(26, 12, 26, 12)
                    background = GradientDrawable().apply {
                        setColor(Color.argb(235, 217, 119, 6))
                        cornerRadius = 28f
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
                    gravity = Gravity.TOP or Gravity.START
                    x = if (tx > 0) (tx - (90 * dm.density).toInt())
                        .coerceIn(16, (dm.widthPixels - (220 * dm.density).toInt()).coerceAtLeast(16))
                        else (dm.widthPixels / 6)
                    y = if (ty > 0) (ty + (34 * dm.density).toInt())
                        .coerceIn(100, dm.heightPixels - (120 * dm.density).toInt())
                        else (dm.heightPixels / 2)
                }
                wm.addView(tv, lp)
                pointer = tv
                pointerKey = key
            } catch (_: Exception) {
                pointer = null; pointerKey = null
            }
        }
    }

    fun hidePointer(svc: Service) {
        main.post {
            try {
                val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                pointer?.let { wm.removeView(it) }
            } catch (_: Exception) { }
            pointer = null
            pointerKey = null
        }
    }
}
