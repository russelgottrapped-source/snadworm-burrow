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
 * [power] is how strong the transmitter should sound from 1 m away.
 */
class Estimate(
    val x: Double, val y: Double, val radius: Double,
    val cols: Int, val rows: Int, val heat: FloatArray, val power: Double = -59.0
)

/**
 * A fixed device whose place on the map is known. [near] is its signal measured while
 * standing next to it, which cancels out how strong each device happens to transmit.
 */
data class Anchor(
    val id: String, val label: String, val wifi: Boolean,
    val x: Double, val y: Double, val near: Double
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
    const val BLE_POWER_AT_1M = -59.0        // typical phone/tag level at 1 m
    const val WIFI_POWER_AT_1M = -42.0       // access points are much louder
    private const val POWER_SD = 8.0         // ...which varies a lot by device
    private const val ANCHOR_POWER_SD = 3.0  // small: each anchor was measured up close
    private const val NOISE_SD = 6.0         // indoor scatter per spot
    private const val SAME_SPOT_M = 1.5      // closer than this is one spot, not new evidence

    /**
     * Where *this phone* is, from the live signal of tagged fixed devices: the same math
     * the other way round. [heard] maps anchor id to its current signal.
     */
    fun locateSelf(
        anchors: List<Anchor>, heard: Map<String, Double>, width: Double, length: Double
    ): Estimate? = estimate(
        anchors.mapNotNull { a ->
            heard[a.id]?.let { Reading(a.x, a.y, BLE_POWER_AT_1M + (it - a.near)) }
        }, width, length, ANCHOR_POWER_SD
    )

    fun estimate(
        readings: List<Reading>, width: Double, length: Double,
        powerSd: Double = POWER_SD, power: Double = BLE_POWER_AT_1M
    ): Estimate? {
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
        val shared = powerSd * powerSd / (noiseVar + n * powerSd * powerSd)
        val score = DoubleArray(cols * rows)
        val sums = DoubleArray(cols * rows)
        var best = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            val px = (c + 0.5) * cw
            val py = (r + 0.5) * ch
            var sum = 0.0
            var sumSq = 0.0
            for (s in spots) {
                val d = max(hypot(px - s.x, py - s.y), 0.5)
                val residual = s.rssi - (power - 10 * EXPONENT * log10(d))
                sum += residual
                sumSq += residual * residual
            }
            val i = r * cols + c
            sums[i] = sum
            score[i] = -(sumSq - shared * sum * sum) / (2 * noiseVar)
            if (score[i] > score[best]) best = i
        }

        val peak = score[best]
        val heat = FloatArray(score.size) { exp(score[it] - peak).toFloat() }
        val bx = (best % cols + 0.5) * cw
        val by = (best / cols + 0.5) * ch
        return Estimate(bx, by, radius80(heat, cols, rows, cw, ch, bx, by), cols, rows, heat,
            power + shared * sums[best])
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
