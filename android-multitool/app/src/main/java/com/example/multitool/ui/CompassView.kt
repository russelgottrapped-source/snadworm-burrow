package com.example.multitool.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.example.multitool.R
import kotlin.math.min

/** Arrow toward the device, with a wedge showing how far off it could be. */
class CompassView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var angle: Double? = null
    private var spread = 0.0
    private var stale = false
    private val dp = resources.displayMetrics.density
    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val dim = ContextCompat.getColor(context, R.color.text_secondary)
    private val box = RectF()
    private val arrow = Path()

    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.outline)
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = dim
        textAlign = Paint.Align.CENTER
        textSize = 28 * dp
    }

    /** [angle] is clockwise from the top of the screen; null means direction unknown. */
    fun point(angle: Double?, spread: Double, stale: Boolean) {
        this.angle = angle
        this.spread = spread
        this.stale = stale
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 3 * dp
        canvas.drawCircle(cx, cy, r, rim)
        val a = angle
        if (a == null) {
            canvas.drawText("?", cx, cy - (mark.ascent() + mark.descent()) / 2, mark)
            return
        }
        fill.color = if (stale) dim else accent
        fill.alpha = 60
        box.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(box, (a - 90 - spread).toFloat(), (2 * spread).toFloat(), true, fill)
        fill.alpha = 255
        canvas.save()
        canvas.rotate(a.toFloat(), cx, cy)
        arrow.rewind()
        arrow.moveTo(cx, cy - r * 0.8f)
        arrow.lineTo(cx + r * 0.38f, cy + r * 0.5f)
        arrow.lineTo(cx, cy + r * 0.25f)
        arrow.lineTo(cx - r * 0.38f, cy + r * 0.5f)
        arrow.close()
        canvas.drawPath(arrow, fill)
        canvas.restore()
    }
}
