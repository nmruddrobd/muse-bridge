package com.musebridge.muse_bridge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator

/** The living bridge mark: two devices joined by glowing arcs, with a
 *  pulse that travels the bridge and rings out of the centre node.
 *  Drawn with plain Canvas — no images, no libraries. */
class BridgeArtView(ctx: Context) : View(ctx) {

    private val p = Ui.palette(ctx)
    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (!animator.isStarted) animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val baseY = h * 0.58f           // device tops sit here
        val devW = w * 0.15f
        val devH = h * 0.36f            // baseY + devH stays inside the view
        val left = cx - w * 0.34f
        val right = cx + w * 0.34f

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // Bridge arcs (concentric, brightest in the middle of the pulse cycle;
        // outer radius capped so the arc top never leaves the view)
        val rOut = minOf(w * 0.335f, baseY * 0.97f)
        val radii = floatArrayOf(rOut, rOut * 0.79f, rOut * 0.60f)
        radii.forEachIndexed { i, r ->
            val glow = 0.45f + 0.55f * kotlin.math.sin(
                (phase * 2 * Math.PI - i * 0.7).toFloat()
            ).coerceIn(0f, 1f)
            stroke.color = p.accent
            stroke.alpha = (90 + 150 * glow).toInt()
            stroke.strokeWidth = h * 0.028f
            canvas.drawArc(RectF(cx - r, baseY - r, cx + r, baseY + r), 180f, 180f, false, stroke)
        }

        // Travelling pulse dot along the outer arc
        val ang = Math.PI * (1.0 - phase)
        fill.color = p.accent
        canvas.drawCircle(
            cx + (rOut * kotlin.math.cos(ang)).toFloat(),
            baseY - (rOut * kotlin.math.sin(ang)).toFloat(),
            h * 0.035f, fill
        )

        // Devices
        for (dx in floatArrayOf(left, right)) {
            fill.color = p.surfaceStroke
            canvas.drawRoundRect(
                RectF(dx - devW / 2, baseY, dx + devW / 2, baseY + devH),
                h * 0.05f, h * 0.05f, fill
            )
            stroke.color = p.accent
            stroke.alpha = 230
            stroke.strokeWidth = h * 0.016f
            canvas.drawRoundRect(
                RectF(dx - devW / 2, baseY, dx + devW / 2, baseY + devH),
                h * 0.05f, h * 0.05f, stroke
            )
            fill.color = p.accent
            canvas.drawCircle(dx, baseY + devH * 0.86f, h * 0.02f, fill)
        }

        // Centre node: expanding rings + solid core (the keyhole of the icon)
        val ringR = h * (0.05f + 0.16f * phase)
        stroke.color = p.accent
        stroke.alpha = ((1f - phase) * 160).toInt()
        stroke.strokeWidth = h * 0.014f
        canvas.drawCircle(cx, baseY + devH * 0.34f, ringR, stroke)
        fill.color = p.accent
        canvas.drawCircle(cx, baseY + devH * 0.34f, h * 0.045f, fill)
        fill.color = p.bgBottom
        canvas.drawCircle(cx, baseY + devH * 0.34f, h * 0.018f, fill)
    }
}

/** A small breathing status dot with an expanding ring. */
class PulseDotView(ctx: Context, private val dotColor: Int) : View(ctx) {
    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (!animator.isStarted) animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = dotColor
            alpha = ((1f - phase) * 170).toInt()
            strokeWidth = height * 0.07f
        }
        canvas.drawCircle(cx, cy, height * (0.16f + 0.30f * phase), ring)
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = dotColor
        }
        canvas.drawCircle(cx, cy, height * 0.17f, dot)
    }
}
