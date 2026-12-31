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

    private val values = ArrayDeque<Float>()
    private val maxPoints = 120                 // ~2 min at 1 Hz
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
        values.addLast(dbm)
        while (values.size > maxPoints) values.removeFirst()
        invalidate()
    }

    fun clear() { values.clear(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        // baseline + mid gridlines
        canvas.drawLine(0f, h - 1, w, h - 1, gridPaint)
        canvas.drawLine(0f, h / 2, w, h / 2, gridPaint)
        if (values.size < 2) return

        val n = values.size
        val stepX = w / (maxPoints - 1)
        fun y(v: Float) = h - ((v.coerceIn(minDbm, maxDbm) - minDbm) / (maxDbm - minDbm)) * h
        // right-align the most recent reading
        val startX = w - (n - 1) * stepX
        var prevX = startX
        var prevY = y(values.first())
        var i = 1
        for (v in values.drop(1)) {
            val x = startX + i * stepX
            val yy = y(v)
            canvas.drawLine(prevX, prevY, x, yy, linePaint)
            prevX = x; prevY = yy; i++
        }
    }
}
