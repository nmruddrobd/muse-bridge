package com.musebridge.muse_bridge

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/** Game-style coach mark: waits 12s without a button tap (scrolling does
 *  not reset the timer), then highlights the next target button with a
 *  pulsing outline and a 1-line guide bubble. */
class CoachGuide(
    private val activity: Activity,
    private val root: ViewGroup,
    private val delayMs: Long = 12_000L,
    private val targetProvider: () -> Pair<View, String>?
) {
    private val handler = Handler(Looper.getMainLooper())
    private var popup: PopupWindow? = null
    private var pulseAnim: ObjectAnimator? = null
    private var active = false

    private val showRunnable = Runnable {
        if (!active || activity.isFinishing || activity.isDestroyed) return@Runnable
        val target = targetProvider() ?: return@Runnable
        showFor(target.first, target.second)
    }

    fun start() {
        active = true
        hookButtons(root)
        schedule()
    }

    fun stop() {
        active = false
        handler.removeCallbacks(showRunnable)
        dismiss()
    }

    fun reset() {
        dismiss()
        if (active) {
            hookButtons(root)
            schedule()
        }
    }

    private fun schedule() {
        handler.removeCallbacks(showRunnable)
        handler.postDelayed(showRunnable, delayMs)
    }

    private fun hookButtons(v: View) {
        if (v is Button) {
            if (v.getTag(TAG_HOOKED) != true) {
                v.setTag(TAG_HOOKED, true)
                v.setOnTouchListener { _, ev ->
                    if (ev.action == MotionEvent.ACTION_UP) reset()
                    false
                }
            }
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) hookButtons(v.getChildAt(i))
        }
    }

    private fun showFor(target: View, hint: String) {
        if (!target.isShown) return
        dismiss()
        scrollToTarget(target)
        target.post {
            if (!active || activity.isFinishing || activity.isDestroyed) return@post
            val p = Ui.palette(activity)
            val loc = IntArray(2)
            target.getLocationInWindow(loc)
            if (loc[1] <= 0) return@post

            pulseAnim = ObjectAnimator.ofFloat(target, "alpha", 1f, 0.55f, 1f).apply {
                duration = 950L
                repeatCount = ValueAnimator.INFINITE
                start()
            }

            val dm = activity.resources.displayMetrics
            val showBelow = loc[1] < dm.heightPixels / 3
            val bubble = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.rounded(activity, p.surface, 16, p.accent)
                elevation = Ui.dp(activity, 8).toFloat()
                setPadding(Ui.dp(activity, 14), Ui.dp(activity, 10),
                    Ui.dp(activity, 14), Ui.dp(activity, 10))
                setOnClickListener { dismiss() }
            }
            val arrow = if (showBelow) "▲  Tap here next" else "▼  Tap here next"
            Ui.text(bubble, arrow, 12.5f, p.accent, bold = true)
            Ui.text(bubble, hint, 14f, p.text, bold = true).apply {
                maxWidth = (dm.widthPixels * 0.78).toInt()
            }

            bubble.measure(
                View.MeasureSpec.makeMeasureSpec((dm.widthPixels * 0.84).toInt(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val bw = bubble.measuredWidth
            val bh = bubble.measuredHeight
            val px = (loc[0] + target.width / 2 - bw / 2)
                .coerceIn(Ui.dp(activity, 12), (dm.widthPixels - bw - Ui.dp(activity, 12)).coerceAtLeast(12))
            val py = if (showBelow) {
                loc[1] + target.height + Ui.dp(activity, 8)
            } else {
                (loc[1] - bh - Ui.dp(activity, 8)).coerceAtLeast(Ui.dp(activity, 36))
            }

            popup = PopupWindow(bubble,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, false).apply {
                isOutsideTouchable = true
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                showAtLocation(activity.window.decorView, Gravity.NO_GRAVITY, px, py)
            }
        }
    }

    private fun scrollToTarget(target: View) {
        var cur: View? = target
        while (cur != null) {
            val parent = cur.parent as? View ?: break
            if (parent is ScrollView) {
                val r = Rect()
                target.getDrawingRect(r)
                parent.offsetDescendantRectToMyCoords(target, r)
                parent.smoothScrollTo(0, (r.top - Ui.dp(activity, 120)).coerceAtLeast(0))
                break
            }
            cur = parent
        }
    }

    fun dismiss() {
        pulseAnim?.cancel()
        pulseAnim = null
        try {
            popup?.dismiss()
        } catch (_: Exception) { }
        popup = null
    }

    companion object {
        private const val TAG_HOOKED = 0x4D424347
    }
}
