package com.example.multitool.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.example.multitool.R
import com.example.multitool.scan.Estimate
import com.example.multitool.scan.KnownDevice
import kotlin.math.min

/**
 * Top-down room map. Blue is you, red is the device you're after, and the arrow beside
 * you points from one to the other. Tap to say where you're standing.
 */
class RoomMapView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** What to draw. [youRadius] is 0 when the user tapped their spot. */
    class Scene(
        val you: Pair<Double, Double>? = null, val youRadius: Double = 0.0,
        /** Way the phone faces, clockwise from the map's top; null if unknown. */
        val facing: Double? = null,
        /** Way to the device, clockwise from the map's top; null if unclear. */
        val arrow: Double? = null,
        val target: Estimate? = null,
        val known: List<KnownDevice> = emptyList(),
        val measured: List<Pair<Double, Double>> = emptyList(),
        val corner: Pair<Double, Double>? = null
    )

    var onStand: ((Double, Double) -> Unit)? = null

    private var scene = Scene()
    private var roomW = 10.0
    private var roomL = 10.0
    private var heat: Bitmap? = null
    private val room = RectF()
    private val arrowPath = Path()
    private var scale = 1f
    private val dp = resources.displayMetrics.density

    private fun color(id: Int) = ContextCompat.getColor(context, id)
    private fun paint(c: Int, width: Float? = null) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = c
        if (width != null) { style = Paint.Style.STROKE; strokeWidth = width }
    }

    private val outline = paint(color(R.color.outline), 2 * dp)
    private val grid = paint(color(R.color.outline), dp / 2)
    private val spot = paint(color(R.color.text_secondary), dp)
    private val knownDot = paint(color(R.color.text_secondary))
    private val youFill = paint(color(R.color.you))
    private val youRing = paint(color(R.color.you), dp)
    private val targetFill = paint(color(R.color.danger))
    private val targetRing = paint(color(R.color.danger), 2 * dp)
    private val cornerRing = paint(color(R.color.accent), 3 * dp)
    private val white = paint(Color.WHITE, 2 * dp)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = paint(color(R.color.text_secondary)).apply {
        textSize = resources.getDimension(R.dimen.map_label)
        textAlign = Paint.Align.CENTER
    }

    fun setRoom(width: Double, length: Double) {
        roomW = width
        roomL = length
        layoutRoom()
        invalidate()
    }

    fun show(next: Scene) {
        if (next.target !== scene.target) heat = next.target?.let(::heatBitmap)
        scene = next
        invalidate()
    }

    private fun heatBitmap(e: Estimate): Bitmap {
        val rgb = targetFill.color and 0x00FFFFFF
        val px = IntArray(e.heat.size) { ((e.heat[it] * 130).toInt() shl 24) or rgb }
        return Bitmap.createBitmap(px, e.cols, e.rows, Bitmap.Config.ARGB_8888)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutRoom()

    private fun layoutRoom() {
        val top = text.textSize + 10 * dp          // space for the "Front" label
        val pad = 14 * dp                          // so corner markers aren't cut off
        val availW = width - 2 * pad
        val availH = height - top - pad
        if (availW <= 0 || availH <= 0) return
        scale = min(availW / roomW.toFloat(), availH / roomL.toFloat())
        val w = roomW.toFloat() * scale
        room.set((width - w) / 2, top, (width + w) / 2, top + roomL.toFloat() * scale)
    }

    private fun sx(x: Double) = room.left + x.toFloat() * scale
    private fun sy(y: Double) = room.top + y.toFloat() * scale

    private inline fun inRoom(canvas: Canvas, draw: () -> Unit) {
        canvas.save()
        canvas.clipRect(room)
        draw()
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = scene
        canvas.drawText("Front", room.centerX(), room.top - 6 * dp, text)
        heat?.let { canvas.drawBitmap(it, null, room, bitmapPaint) }
        val step = if (maxOf(roomW, roomL) > 30) 10.0 else 1.0
        var m = step
        while (m < roomL) { canvas.drawLine(room.left, sy(m), room.right, sy(m), grid); m += step }
        m = step
        while (m < roomW) { canvas.drawLine(sx(m), room.top, sx(m), room.bottom, grid); m += step }
        canvas.drawRect(room, outline)

        for ((x, y) in s.measured) canvas.drawCircle(sx(x), sy(y), 4 * dp, spot)
        for (d in s.known) {
            if (d.x == null || d.y == null) continue
            val cx = sx(d.x)
            val cy = sy(d.y)
            if (!d.fixed) { canvas.drawCircle(cx, cy, 3 * dp, knownDot); continue }
            canvas.drawRect(cx - 4 * dp, cy - 4 * dp, cx + 4 * dp, cy + 4 * dp, knownDot)
            val label = if (d.label.length > 14) d.label.take(13) + "…" else d.label
            val half = text.measureText(label) / 2
            canvas.drawText(label, cx.coerceIn(half, maxOf(half, width - half)), cy + 5 * dp + text.textSize, text)
        }
        s.corner?.let { (x, y) -> canvas.drawCircle(sx(x), sy(y), 11 * dp, cornerRing) }

        s.target?.let {
            inRoom(canvas) { canvas.drawCircle(sx(it.x), sy(it.y), it.radius.toFloat() * scale, targetRing) }
            canvas.drawCircle(sx(it.x), sy(it.y), 8 * dp, targetFill)
        }
        s.you?.let { (x, y) ->
            val cx = sx(x)
            val cy = sy(y)
            if (s.youRadius > 0) inRoom(canvas) { canvas.drawCircle(cx, cy, s.youRadius.toFloat() * scale, youRing) }
            s.arrow?.let { drawArrow(canvas, cx, cy, it) }
            canvas.drawCircle(cx, cy, 8 * dp, youFill)
            s.facing?.let {
                canvas.save()
                canvas.rotate(it.toFloat(), cx, cy)
                canvas.drawLine(cx, cy, cx, cy - 8 * dp, white)
                canvas.restore()
            }
        }
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, angle: Double) {
        canvas.save()
        canvas.rotate(angle.toFloat(), cx, cy)
        arrowPath.rewind()
        arrowPath.moveTo(cx, cy - 30 * dp)
        arrowPath.lineTo(cx + 8 * dp, cy - 14 * dp)
        arrowPath.lineTo(cx - 8 * dp, cy - 14 * dp)
        arrowPath.close()
        canvas.drawPath(arrowPath, youFill)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return true
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            onStand?.invoke(
                ((event.x - room.left) / scale).toDouble().coerceIn(0.0, roomW),
                ((event.y - room.top) / scale).toDouble().coerceIn(0.0, roomL)
            )
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
