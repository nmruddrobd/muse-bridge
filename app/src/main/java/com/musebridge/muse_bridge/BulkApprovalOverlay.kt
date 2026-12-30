package com.musebridge.muse_bridge

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Floating in-app/system-wide approval card shown via UiTreeService
 *  (TYPE_ACCESSIBILITY_OVERLAY) when Accessibility is ON, so bulk
 *  transfers never depend on heads-up notification settings. */
object BulkApprovalOverlay {

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var view: View? = null
    private var activeId: String? = null
    private var tapWm: WindowManager? = null
    private var tapView: View? = null
    private var tapAutoHide: Runnable? = null

    private data class Request(
        val service: UiTreeService, val transferId: String,
        val fileName: String, val sizeLabel: String, val shaShort: String,
        val metered: Boolean, val actionLabel: String,
        val titleLabel: String, val denyLabel: String
    )
    private val queue = ArrayDeque<Request>()

    fun show(
        service: UiTreeService,
        transferId: String,
        fileName: String,
        sizeLabel: String,
        shaShort: String,
        metered: Boolean,
        actionLabel: String = "encrypted Drive upload",
        titleLabel: String = "Muse is requesting a file from your phone",
        denyLabel: String = "Deny: nothing leaves your phone."
    ) {
        main.post {
            if (transferId == activeId || queue.any { it.transferId == transferId }) return@post
            val req = Request(service, transferId, fileName, sizeLabel, shaShort,
                metered, actionLabel, titleLabel, denyLabel)
            if (view != null) { queue.addLast(req); return@post }
            showLocked(req)
        }
    }

    private fun showLocked(req: Request) {
        val service = req.service
        val transferId = req.transferId
        val fileName = req.fileName
        val sizeLabel = req.sizeLabel
        val shaShort = req.shaShort
        val metered = req.metered
        val titleLabel = req.titleLabel
        val denyLabel = req.denyLabel
        run {
            val p = Ui.palette(service)
            val d = service.resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()

            val card = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(p.surface)
                    cornerRadius = 14f * d
                    setStroke(dp(1), p.accent)
                }
                elevation = 12f * d
            }

            val title = TextView(service).apply {
                text = titleLabel
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, dp(2))
            }
            val sub = TextView(service).apply {
                val net = if (metered) " · Mobile data" else ""
                text = "$fileName · $sizeLabel · SHA $shaShort…$net"
                setTextColor(p.textDim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(2))
            }
            val deny = TextView(service).apply {
                text = denyLabel
                setTextColor(p.textDim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, 0, 0, dp(8))
            }
            card.addView(title)
            card.addView(sub)
            card.addView(deny)

            val row = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            fun makeBtn(label: String, bg: Int, fg: Int, weight: Float, onClick: () -> Unit): Button {
                return Button(service).apply {
                    text = label
                    isAllCaps = false
                    setTextColor(fg)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    background = GradientDrawable().apply {
                        setColor(bg)
                        cornerRadius = 10f * d
                        if (bg == Color.TRANSPARENT) setStroke(dp(1), p.surfaceStroke)
                    }
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    minHeight = dp(40)
                    minimumHeight = dp(40)
                    layoutParams = LinearLayout.LayoutParams(0, dp(40), weight).apply {
                        marginEnd = dp(4)
                    }
                    setOnClickListener { onClick() }
                }
            }

            row.addView(makeBtn("Allow 15m", p.accent, p.onAccent, 1.3f) {
                BulkTransfer.allowSession(15)
                BulkTransfer.resolveApproval(service, transferId, true)
                dismiss(transferId)
            })
            row.addView(makeBtn("Once", Color.TRANSPARENT, p.text, 0.9f) {
                BulkTransfer.resolveApproval(service, transferId, true)
                dismiss(transferId)
            })
            row.addView(makeBtn("Deny", Color.TRANSPARENT, p.error, 0.8f) {
                BulkTransfer.clearSession()
                BulkTransfer.resolveApproval(service, transferId, false)
                dismiss(transferId)
            }.apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            })
            card.addView(row)

            val wrap = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(10), 0)
                addView(card, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ))
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(36)
            }

            try {
                val mgr = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                mgr.addView(wrap, lp)
                wm = mgr
                view = wrap
                activeId = transferId
            } catch (_: Exception) {
                wm = null
                view = null
                activeId = null
                showNextLocked()
            }
        }
    }

    fun dismiss(transferId: String? = null) {
        main.post {
            if (transferId == null) {
                queue.clear()
                dismissLocked()
            } else if (transferId == activeId) {
                dismissLocked()
                showNextLocked()
            } else {
                queue.removeAll { it.transferId == transferId }
            }
        }
    }

    private fun showNextLocked() {
        if (view != null) return
        val next = queue.removeFirstOrNull() ?: return
        showLocked(next)
    }

    private fun dismissLocked() {
        val v = view ?: return
        try { wm?.removeViewImmediate(v) } catch (_: Exception) {}
        view = null
        wm = null
        activeId = null
    }

    /** Compact non-focusable top card showing the 6-digit approval code for
     *  sensitive UI taps (login, confirm, delete, pay, send). */
    fun showTapCode(service: UiTreeService, label: String, code: String) {
        main.post {
            dismissTapCodeLocked()
            val p = Ui.palette(service)
            val d = service.resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()

            val card = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = GradientDrawable().apply {
                    setColor(p.surface)
                    cornerRadius = 14f * d
                    setStroke(dp(1), p.accent)
                }
                elevation = 12f * d
            }
            card.addView(TextView(service).apply {
                text = "Approve this tap?  \"$label\""
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val row = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(TextView(service).apply {
                text = "Code: $code"
                setTextColor(p.accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(service).apply {
                text = "Dismiss"
                isAllCaps = false
                setTextColor(p.textDim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = 10f * d
                    setStroke(dp(1), p.surfaceStroke)
                }
                minHeight = dp(36)
                minimumHeight = dp(36)
                setPadding(dp(10), dp(2), dp(10), dp(2))
                setOnClickListener { dismissTapCode() }
            })
            card.addView(row)

            val wrap = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(10), 0)
                addView(card, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ))
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(36)
            }
            try {
                val mgr = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                mgr.addView(wrap, lp)
                tapWm = mgr
                tapView = wrap
                val hide = Runnable { dismissTapCodeLocked() }
                tapAutoHide = hide
                main.postDelayed(hide, 120_000L)
            } catch (_: Exception) {
                tapWm = null
                tapView = null
            }
        }
    }

    fun dismissTapCode() {
        main.post { dismissTapCodeLocked() }
    }

    private fun dismissTapCodeLocked() {
        tapAutoHide?.let { main.removeCallbacks(it) }
        tapAutoHide = null
        val v = tapView ?: return
        try { tapWm?.removeViewImmediate(v) } catch (_: Exception) {}
        tapView = null
        tapWm = null
    }
}
