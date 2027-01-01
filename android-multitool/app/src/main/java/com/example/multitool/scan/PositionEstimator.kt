package com.example.multitool.scan

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max

/** One signal measurement, taken while standing at ([x], [y]) metres in the room. */
data class Reading(val x: Double, val y: Double, val rssi: Double)

/**
 * Where a transmitter probably is, given signal readings from several known spots.
 * [x]/[y] is the single most likely point; [radius] is how far around it you have to
 * look to cover 80% of the probability. [heat] is cols*rows, scaled 0..1 to the peak.
 */
class Estimate(
    val x: Double, val y: Double, val radius: Double,
    val cols: Int, val rows: Int, val heat: FloatArray
)

/**
 * Multi-point location from signal strength. Each reading gives a fuzzy distance, and
 * the fuzz is large (bodies, seats and reflections), so instead of intersecting exact
 * circles this scores every spot in the room and reports how sure it is.
 *
 * The transmitter's power is unknown, so it is solved for along with the position.
 * The path-loss exponent is fixed: in simulation, fitting it from noisy readings made
 * results worse. Pure Kotlin with no Android types, so it can be unit tested.
 */
object PositionEstimator {
    const val MIN_READINGS = 3

    private const val EXPONENT = 3.0
    private const val POWER_AT_1M = -59.0    // typical phone/tag level at 1 m
    private const val POWER_SD = 8.0         // ...which varies a lot by device
    private const val NOISE_SD = 6.0         // indoor scatter per spot
    private const val SAME_SPOT_M = 1.5      // closer than this is one spot, not new evidence

    fun estimate(readings: List<Reading>, width: Double, length: Double): Estimate? {
        val spots = merge(readings)
        if (spots.size < MIN_READINGS || width <= 0 || length <= 0) return null

        val cell = (max(width, length) / 120.0).coerceIn(0.25, 1.0)
        val cols = (width / cell).toInt().coerceAtLeast(1)
        val rows = (length / cell).toInt().coerceAtLeast(1)
        val cw = width / cols
        val ch = length / rows

        val n = spots.size
        val noiseVar = NOISE_SD * NOISE_SD
        // Weight of the shared (unknown power) error once it is integrated out.
        val shared = POWER_SD * POWER_SD / (noiseVar + n * POWER_SD * POWER_SD)
        val score = DoubleArray(cols * rows)
        var best = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            val px = (c + 0.5) * cw
            val py = (r + 0.5) * ch
            var sum = 0.0
            var sumSq = 0.0
            for (s in spots) {
                val d = max(hypot(px - s.x, py - s.y), 0.5)
                val residual = s.rssi - (POWER_AT_1M - 10 * EXPONENT * log10(d))
                sum += residual
                sumSq += residual * residual
            }
            val i = r * cols + c
            score[i] = -(sumSq - shared * sum * sum) / (2 * noiseVar)
            if (score[i] > score[best]) best = i
        }

        val peak = score[best]
        val heat = FloatArray(score.size) { exp(score[it] - peak).toFloat() }
        val bx = (best % cols + 0.5) * cw
        val by = (best / cols + 0.5) * ch
        return Estimate(bx, by, radius80(heat, cols, rows, cw, ch, bx, by), cols, rows, heat)
    }

    /** Average readings taken on the same spot, so lingering there doesn't inflate certainty. */
    private fun merge(readings: List<Reading>): List<Reading> {
        val groups = mutableListOf<MutableList<Reading>>()
        for (r in readings) {
            val g = groups.firstOrNull { hypot(it[0].x - r.x, it[0].y - r.y) < SAME_SPOT_M }
            if (g != null) g.add(r) else groups.add(mutableListOf(r))
        }
        return groups.map { g ->
            Reading(g.map { it.x }.average(), g.map { it.y }.average(), g.map { it.rssi }.average())
        }
    }

    private fun radius80(
        heat: FloatArray, cols: Int, rows: Int, cw: Double, ch: Double, x: Double, y: Double
    ): Double {
        val step = 0.5
        val bins = DoubleArray((hypot(cols * cw, rows * ch) / step).toInt() + 2)
        var total = 0.0
        for (i in heat.indices) {
            val d = hypot((i % cols + 0.5) * cw - x, (i / cols + 0.5) * ch - y)
            bins[(d / step).toInt()] += heat[i].toDouble()
            total += heat[i]
        }
        var acc = 0.0
        for (b in bins.indices) {
            acc += bins[b]
            if (acc >= 0.8 * total) return (b + 1) * step
        }
        return bins.size * step
    }
}
