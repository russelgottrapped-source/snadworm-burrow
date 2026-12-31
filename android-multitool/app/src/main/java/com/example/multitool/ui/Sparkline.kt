package com.example.multitool.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.multitool.R
import androidx.core.content.ContextCompat

/** A tiny live line chart of recent RSSI readings (dBm), for the Locate screen. */
class Sparkline @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val points = ArrayDeque<Pair<Long, Float>>()   // (timestamp, dBm)
    private val windowMs = 120_000L             // show the last 2 minutes
    private val minDbm = -100f
    private val maxDbm = -40f

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent)
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.outline)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    fun push(dbm: Float) {
        val now = System.currentTimeMillis()
        points.addLast(now to dbm)
        while (points.isNotEmpty() && now - points.first().first > windowMs) points.removeFirst()
        invalidate()
    }

    fun clear() { points.clear(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawLine(0f, h - 1, w, h - 1, gridPaint)   // baseline
        canvas.drawLine(0f, h / 2, w, h / 2, gridPaint)   // mid
        if (points.isEmpty()) return

        val now = System.currentTimeMillis()
        // x by TIME (now at the right edge), not by sample count — so sparse Wi-Fi
        // readings spread out correctly instead of bunching into a dash.
        fun x(t: Long) = w - ((now - t).toFloat() / windowMs) * w
        fun y(v: Float) = h - ((v.coerceIn(minDbm, maxDbm) - minDbm) / (maxDbm - minDbm)) * h

        var prev: Pair<Float, Float>? = null
        for ((t, v) in points) {
            val px = x(t); val py = y(v)
            prev?.let { canvas.drawLine(it.first, it.second, px, py, linePaint) }
            canvas.drawCircle(px, py, 4f, linePaint)   // show single/sparse points
            prev = px to py
        }
    }
}
