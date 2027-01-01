package com.example.multitool.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.example.multitool.R
import com.example.multitool.scan.Anchor
import com.example.multitool.scan.Estimate
import com.example.multitool.scan.Reading
import kotlin.math.min

/** Top-down room map: tap to say where you're standing; shows readings and the likely area. */
class RoomMapView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var onStand: ((Double, Double) -> Unit)? = null

    private var roomW = 60.0
    private var roomL = 120.0
    private var readings: List<Reading> = emptyList()
    private var estimate: Estimate? = null
    private var heat: Bitmap? = null
    private var you: Pair<Double, Double>? = null
    private var guess: Estimate? = null
    private var anchors: List<Anchor> = emptyList()

    private val room = RectF()
    private var scale = 1f
    private val dp = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.accent)

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.outline)
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
    }
    private val grid = Paint(outline).apply { strokeWidth = dp / 2 }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val youPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.warn)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
    }
    private val guessRing = Paint(ring).apply { color = youPaint.color; strokeWidth = dp }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        textSize = 12 * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }

    fun setRoom(width: Double, length: Double) {
        roomW = width
        roomL = length
        layoutRoom()
        invalidate()
    }

    /** [you] is a spot the user tapped; [guess] is the phone's own estimate from the anchors. */
    fun show(
        you: Pair<Double, Double>?, guess: Estimate?, anchors: List<Anchor>,
        readings: List<Reading>, estimate: Estimate?
    ) {
        this.you = you
        this.guess = guess
        this.anchors = anchors
        this.readings = readings
        if (estimate !== this.estimate) {
            this.estimate = estimate
            heat = estimate?.let(::heatBitmap)
        }
        invalidate()
    }

    private fun heatBitmap(e: Estimate): Bitmap {
        val rgb = accent and 0x00FFFFFF
        val px = IntArray(e.heat.size) { ((e.heat[it] * 170).toInt() shl 24) or rgb }
        return Bitmap.createBitmap(px, e.cols, e.rows, Bitmap.Config.ARGB_8888)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutRoom()

    private fun layoutRoom() {
        val top = 22 * dp              // room for the "Front" label
        val pad = 8 * dp
        val availW = width - 2 * pad
        val availH = height - top - pad
        if (availW <= 0 || availH <= 0) return
        scale = min(availW / roomW.toFloat(), availH / roomL.toFloat())
        val w = roomW.toFloat() * scale
        val h = roomL.toFloat() * scale
        room.set((width - w) / 2, top, (width + w) / 2, top + h)
    }

    private fun sx(x: Double) = room.left + x.toFloat() * scale
    private fun sy(y: Double) = room.top + y.toFloat() * scale

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText("Front", room.centerX(), room.top - 6 * dp, text)
        heat?.let { canvas.drawBitmap(it, null, room, bitmapPaint) }
        var m = 10.0
        while (m < roomL) { canvas.drawLine(room.left, sy(m), room.right, sy(m), grid); m += 10.0 }
        m = 10.0
        while (m < roomW) { canvas.drawLine(sx(m), room.top, sx(m), room.bottom, grid); m += 10.0 }
        canvas.drawRect(room, outline)
        for (r in readings) canvas.drawCircle(sx(r.x), sy(r.y), 4 * dp, dot)
        estimate?.let {
            canvas.save()
            canvas.clipRect(room)
            canvas.drawCircle(sx(it.x), sy(it.y), it.radius.toFloat() * scale, ring)
            canvas.restore()
            val a = 7 * dp
            canvas.drawLine(sx(it.x) - a, sy(it.y), sx(it.x) + a, sy(it.y), ring)
            canvas.drawLine(sx(it.x), sy(it.y) - a, sx(it.x), sy(it.y) + a, ring)
        }
        for (a in anchors) {
            val s = 5 * dp
            canvas.drawRect(sx(a.x) - s, sy(a.y) - s, sx(a.x) + s, sy(a.y) + s, guessRing)
            val label = if (a.label.length > 14) a.label.take(13) + "…" else a.label
            val half = text.measureText(label) / 2
            val cx = sx(a.x).coerceIn(half, maxOf(half, width - half))
            canvas.drawText(label, cx, sy(a.y) + s + 13 * dp, text)
        }
        if (you == null) guess?.let {
            canvas.save()
            canvas.clipRect(room)
            canvas.drawCircle(sx(it.x), sy(it.y), it.radius.toFloat() * scale, guessRing)
            canvas.restore()
            canvas.drawCircle(sx(it.x), sy(it.y), 5 * dp, youPaint)
        }
        you?.let { canvas.drawCircle(sx(it.first), sy(it.second), 7 * dp, youPaint) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP -> performClick()
            MotionEvent.ACTION_MOVE -> Unit
            else -> return super.onTouchEvent(event)
        }
        if (!isEnabled) return true
        onStand?.invoke(
            ((event.x - room.left) / scale).toDouble().coerceIn(0.0, roomW),
            ((event.y - room.top) / scale).toDouble().coerceIn(0.0, roomL)
        )
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
