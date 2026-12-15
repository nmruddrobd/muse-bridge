package com.musebridge.muse_bridge

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Joyful balloon + firework/confetti burst overlay on Finish ✓. */
object CelebrationView {

    private data class Balloon(
        val xFrac: Float, val speed: Float, val radius: Float,
        val color: Int, val phase: Float, val delay: Float
    )

    private data class Spark(
        val cxFrac: Float, val cyFrac: Float, val startT: Float,
        val angle: Float, val speed: Float, val color: Int, val size: Float
    )

    fun launch(activity: Activity, onDone: () -> Unit) {
        val root = activity.window?.decorView as? ViewGroup ?: run {
            onDone(); return
        }
        val colors = intArrayOf(
            0xFF2DD4BF.toInt(), 0xFF38BDF8.toInt(), 0xFFF472B6.toInt(),
            0xFFFBBF24.toInt(), 0xFFA78BFA.toInt(), 0xFF34D399.toInt()
        )
        val rng = Random(System.currentTimeMillis())
        val balloons = List(14) { i ->
            Balloon(
                xFrac = 0.08f + (i / 13f) * 0.84f + rng.nextFloat() * 0.05f - 0.025f,
                speed = 1.0f + rng.nextFloat() * 0.45f,
                radius = 22f + rng.nextFloat() * 14f,
                color = colors[i % colors.size],
                phase = rng.nextFloat() * (2f * PI.toFloat()),
                delay = (i % 5) * 0.07f
            )
        }
        val burstCenters = listOf(
            Triple(0.28f, 0.34f, 0.03f),
            Triple(0.72f, 0.28f, 0.22f),
            Triple(0.50f, 0.22f, 0.44f),
            Triple(0.32f, 0.48f, 0.62f)
        )
        val sparks = burstCenters.flatMap { (bx, by, st) ->
            List(20) { j ->
                Spark(
                    cxFrac = bx, cyFrac = by, startT = st,
                    angle = (j / 20f) * (2f * PI.toFloat()) + rng.nextFloat() * 0.2f,
                    speed = 140f + rng.nextFloat() * 180f,
                    color = colors[(j + rng.nextInt(colors.size)) % colors.size],
                    size = 4f + rng.nextFloat() * 4f
                )
            }
        }

        var prog = 0f
        val d = activity.resources.displayMetrics.density
        val overlay = object : View(activity) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val stringPath = Path()

            override fun onDraw(canvas: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return

                // Fireworks / potka bursts
                for (s in sparks) {
                    val lt = ((prog - s.startT) / 0.42f).coerceIn(0f, 1f)
                    if (lt <= 0f || lt >= 1f) continue
                    val dist = s.speed * d * lt * (1f - 0.35f * lt)
                    val sx = s.cxFrac * w + cos(s.angle) * dist
                    val sy = s.cyFrac * h + sin(s.angle) * dist + (90f * d * lt * lt)
                    paint.style = Paint.Style.FILL
                    paint.color = s.color
                    paint.alpha = ((1f - lt) * 255).toInt().coerceIn(0, 255)
                    canvas.drawCircle(sx, sy, s.size * d * (1f - 0.4f * lt), paint)
                }

                // Rising balloons
                for (b in balloons) {
                    val lt = ((prog - b.delay) / 0.85f).coerceIn(0f, 1f)
                    if (lt <= 0f) continue
                    val r = b.radius * d
                    val cx = b.xFrac * w + sin(lt * 5f + b.phase) * 18f * d
                    val cy = (h + r * 2f) - lt * b.speed * (h + r * 5f)
                    val alpha = if (lt > 0.85f) ((1f - lt) / 0.15f * 255).toInt() else 240

                    // String
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.6f * d
                    paint.color = Color.argb(alpha.coerceIn(0, 200), 220, 240, 236)
                    stringPath.reset()
                    stringPath.moveTo(cx, cy + r * 1.18f)
                    stringPath.quadTo(
                        cx + 8f * d * sin(lt * 8f + b.phase),
                        cy + r * 1.6f,
                        cx - 4f * d * cos(lt * 6f + b.phase),
                        cy + r * 2.1f
                    )
                    canvas.drawPath(stringPath, paint)

                    // Balloon body
                    paint.style = Paint.Style.FILL
                    paint.color = b.color
                    paint.alpha = alpha.coerceIn(0, 255)
                    canvas.drawOval(cx - r, cy - r * 1.18f, cx + r, cy + r * 1.18f, paint)

                    // Glossy highlight
                    paint.color = Color.WHITE
                    paint.alpha = (alpha * 0.35f).toInt().coerceIn(0, 255)
                    canvas.drawOval(
                        cx - r * 0.52f, cy - r * 0.72f,
                        cx - r * 0.14f, cy - r * 0.22f, paint
                    )
                }
            }
        }
        overlay.isClickable = false
        overlay.isFocusable = false
        root.addView(overlay, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1900L
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                prog = anim.animatedValue as Float
                overlay.invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    root.removeView(overlay)
                    if (!activity.isFinishing && !activity.isDestroyed) onDone()
                }
            })
            start()
        }
    }
}
