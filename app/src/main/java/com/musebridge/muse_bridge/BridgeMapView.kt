package com.musebridge.muse_bridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.hypot

/** Live map of the whole bridge: every node green = done,
 *  yellow pulsing = stuck/missing, grey = optional missing.
 *  Pinch/drag/double-tap zoom; single tap reports the node. */
class BridgeMapView(ctx: Context) : View(ctx) {

    enum class Node { PHONE, BRIDGE, CALLER, FIREBASE, NOTIF, BATTERY,
        AUTOSTART, UICONTROL, SHIZUKU, ADB }
    enum class State { DONE, MISSING, OPTIONAL, NOT_NEEDED, BROKEN, SLEEPING }

    var states: Map<Node, State> = emptyMap()
    var bridgeOn: Boolean = false
    var firebase: Boolean = false
    var notes: Map<Node, String> = emptyMap()
    var onNodeTap: ((Node) -> Unit)? = null

    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    object TrafficPulses {
        data class Pulse(val arc: Int, val startedAt: Long, val durationMs: Long)
        private val list = ArrayList<Pulse>()
        private var nextArc = 0

        @Synchronized
        fun record(latencyMs: Long) {
            val now = System.currentTimeMillis()
            list.removeAll { now - it.startedAt > it.durationMs }
            if (list.size >= 18) list.removeAt(0)
            val dur = latencyMs.coerceIn(320L, 3200L)
            val arc = (nextArc++) % 3
            list.add(Pulse(arc, now, dur))
        }

        @Synchronized
        fun active(now: Long): List<Pulse> {
            list.removeAll { now - it.startedAt > it.durationMs }
            return list.toList()
        }
    }

    private val scaler = ScaleGestureDetector(ctx,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                scale = (scale * d.scaleFactor).coerceIn(0.7f, 3.2f)
                invalidate()
                return true
            }
        })
    private val gestures = GestureDetector(ctx,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                scale = if (scale < 1.6f) 2.2f else 1f
                if (scale == 1f) { tx = 0f; ty = 0f }
                invalidate()
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val node = nodeAt(e.x, e.y)
                if (node != null) onNodeTap?.invoke(node)
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent,
                                  dx: Float, dy: Float): Boolean {
                if (scale > 1f) { tx -= dx; ty -= dy; invalidate() }
                return true
            }
        })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    /** Node centres in view coords (before zoom transform). */
    private fun centres(): Map<Node, Pair<Float, Float>> {
        val w = width.toFloat(); val h = height.toFloat()
        return mapOf(
            Node.PHONE to (w * 0.17f to h * 0.60f),
            Node.BRIDGE to (w * 0.50f to h * 0.60f),
            Node.CALLER to (w * 0.83f to h * 0.60f),
            Node.FIREBASE to (w * 0.50f to h * 0.18f),
            Node.NOTIF to (w * 0.14f to h * 0.24f),
            Node.BATTERY to (w * 0.28f to h * 0.14f),
            Node.AUTOSTART to (w * 0.72f to h * 0.14f),
            Node.UICONTROL to (w * 0.86f to h * 0.24f),
            Node.SHIZUKU to (w * 0.30f to h * 0.82f),
            Node.ADB to (w * 0.70f to h * 0.82f)
        )
    }

    private fun nodeAt(x: Float, y: Float): Node? {
        val lx = (x - tx) / scale + width * (1 - 1 / scale) / 2
        val ly = (y - ty) / scale + height * (1 - 1 / scale) / 2
        var best: Node? = null; var bestD = Ui.dp(context, 44).toFloat()
        for ((node, c) in centres()) {
            val d = hypot(lx - c.first, ly - c.second)
            if (d < bestD) { bestD = d; best = node }
        }
        return best
    }

    private fun colour(state: State?): Int {
        val p = Ui.palette(context)
        return when (state) {
            State.DONE -> p.success
            State.MISSING -> 0xFFFBBF24.toInt()
            State.NOT_NEEDED -> p.surfaceStroke
            State.BROKEN -> 0xFFF87171.toInt()
            State.SLEEPING -> 0xFF38BDF8.toInt()
            else -> p.textDim
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = Ui.palette(context)
        val now = System.currentTimeMillis()
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(scale, scale, width / 2f, height / 2f)
        val c = centres()
        val dim = if (bridgeOn) 255 else 110

        // Roads: three arcs phone -> bridge -> caller
        val arcPaths = ArrayList<Path>(3)
        for (i in 0..2) {
            val lift = height * (0.30f + i * 0.09f)
            val path = Path().apply {
                moveTo(c[Node.PHONE]!!.first, c[Node.PHONE]!!.second)
                quadTo(width / 2f, c[Node.PHONE]!!.second - lift * 2,
                    c[Node.CALLER]!!.first, c[Node.CALLER]!!.second)
            }
            arcPaths.add(path)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Ui.dp(context, 3).toFloat()
            paint.color = p.accent
            paint.alpha = when {
                !bridgeOn -> 60
                firebase -> 255
                i == 0 -> 200
                else -> 70
            }
            canvas.drawPath(path, paint)
        }
        // Real Muse -> Termux request pulses: count + speed reflect actual traffic
        val pulses = TrafficPulses.active(now)
        if (bridgeOn && pulses.isNotEmpty()) {
            paint.style = Paint.Style.FILL
            paint.color = if (states[Node.CALLER] == State.DONE)
                0xFF38BDF8.toInt() else p.accent
            paint.alpha = 255
            val pos = FloatArray(2)
            for (pl in pulses) {
                val path = arcPaths[pl.arc % arcPaths.size]
                val pm = android.graphics.PathMeasure(path, false)
                val progress = ((now - pl.startedAt).toFloat() / pl.durationMs).coerceIn(0f, 1f)
                pm.getPosTan(pm.length * (1f - progress), pos, null)
                canvas.drawCircle(pos[0], pos[1], Ui.dp(context, 5).toFloat(), paint)
            }
        }
        paint.alpha = dim

        fun box(node: Node, label: String) {
            val (x, y) = c[node]!!
            val r = Ui.dp(context, 34).toFloat()
            paint.style = Paint.Style.FILL
            paint.color = p.surface
            paint.alpha = dim
            canvas.drawRoundRect(RectF(x - r, y - r, x + r, y + r),
                Ui.dp(context, 14).toFloat(), Ui.dp(context, 14).toFloat(), paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Ui.dp(context, 3).toFloat()
            paint.color = colour(states[node])
            canvas.drawRoundRect(RectF(x - r, y - r, x + r, y + r),
                Ui.dp(context, 14).toFloat(), Ui.dp(context, 14).toFloat(), paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(x, y + r * 0.55f, Ui.dp(context, 4).toFloat(), paint)
            label(x, y + r + Ui.dp(context, 18), label)
            if (states[node] == State.BROKEN) {
                val wave = (kotlin.math.sin(
                    System.currentTimeMillis() / 280.0) * 0.5 + 0.5).toFloat()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = Ui.dp(context, 3).toFloat()
                paint.color = 0xFFF87171.toInt()
                paint.alpha = (90 + wave * 165).toInt()
                val wr = r + Ui.dp(context, 6) + wave * Ui.dp(context, 10)
                canvas.drawRoundRect(RectF(x - wr, y - wr, x + wr, y + wr),
                    Ui.dp(context, 18).toFloat(),
                    Ui.dp(context, 18).toFloat(), paint)
                paint.alpha = 255
                label(x, y - r - Ui.dp(context, 14), "👇 Tap here")
            }
            if (scale > 1.6f) notes[node]?.let {
                label(x, y + r + Ui.dp(context, 36), it)
            }
        }
        fun dot(node: Node, label: String) {
            val (x, y) = c[node]!!
            val pulse = if (states[node] == State.MISSING)
                (kotlin.math.sin(System.currentTimeMillis() / 300.0) * 0.5 + 0.5)
                    .toFloat() else 0f
            paint.style = Paint.Style.FILL
            paint.color = colour(states[node])
            paint.alpha = if (states[node] == State.NOT_NEEDED) 90 else dim
            canvas.drawCircle(x, y, Ui.dp(context, 11).toFloat() +
                pulse * Ui.dp(context, 4), paint)
            if (states[node] == State.NOT_NEEDED) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = Ui.dp(context, 2).toFloat()
                val r = Ui.dp(context, 13).toFloat()
                canvas.drawLine(x - r, y + r, x + r, y - r, paint)
            }
            label(x, y + Ui.dp(context, 30),
                if (states[node] == State.NOT_NEEDED) "$label · not needed" else label)
            if (scale > 1.6f) notes[node]?.let {
                label(x, y + Ui.dp(context, 48), it)
            }
        }
        box(Node.PHONE, "Termux")
        // Bridge centre circle
        run {
            val (x, y) = c[Node.BRIDGE]!!
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = Ui.dp(context, 3).toFloat()
            paint.color = colour(states[Node.BRIDGE])
            paint.alpha = dim
            canvas.drawCircle(x, y, Ui.dp(context, 20).toFloat(), paint)
            paint.style = Paint.Style.FILL
            canvas.drawCircle(x, y, Ui.dp(context, 7).toFloat(), paint)
            label(x, y + Ui.dp(context, 44), "Google bridge")
        }
        box(Node.CALLER, "Muse")
        dot(Node.FIREBASE, "Firebase")
        dot(Node.NOTIF, "Notif")
        dot(Node.BATTERY, "Battery")
        dot(Node.AUTOSTART, "Autostart")
        dot(Node.UICONTROL, "UI control")
        dot(Node.SHIZUKU, "Shizuku")
        dot(Node.ADB, "ADB")
        canvas.restore()
        if (isShown) postInvalidateDelayed(if (pulses.isNotEmpty()) 25 else 50)
    }

    private fun label(x: Float, y: Float, text: String) {
        val p = Ui.palette(context)
        paint.style = Paint.Style.FILL
        paint.color = p.textDim
        paint.alpha = 255
        paint.textSize = Ui.dp(context, if (scale > 1.6f) 15 else 12).toFloat()
        paint.textAlign = Paint.Align.CENTER
        val pad = Ui.dp(context, 6).toFloat()
        val halfW = paint.measureText(text) / 2f
        val drawX = if (scale <= 1.05f && width > (pad + halfW) * 2) {
            x.coerceIn(pad + halfW, width - pad - halfW)
        } else x
        canvasLabel?.drawText(text, drawX, y, paint)
    }
    private var canvasLabel: Canvas? = null
    override fun draw(canvas: Canvas) {
        canvasLabel = canvas
        super.draw(canvas)
        canvasLabel = null
    }
}
