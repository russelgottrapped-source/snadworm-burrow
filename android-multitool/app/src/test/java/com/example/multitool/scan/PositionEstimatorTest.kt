package com.example.multitool.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max

class PositionEstimatorTest {
    private val w = 60.0
    private val l = 120.0

    private fun signal(tx: Double, ty: Double, x: Double, y: Double, power: Double = -59.0) =
        power - 30 * log10(max(hypot(tx - x, ty - y), 0.5))

    private fun read(tx: Double, ty: Double, spots: List<Pair<Double, Double>>, power: Double = -59.0) =
        spots.map { (x, y) -> Reading(x, y, signal(tx, ty, x, y, power)) }

    private val spread = listOf(5.0 to 10.0, 55.0 to 30.0, 10.0 to 70.0, 50.0 to 110.0, 30.0 to 50.0)

    @Test fun cleanSignalFindsTheSpot() {
        val e = PositionEstimator.estimate(read(40.0, 65.0, spread), w, l)!!
        assertEquals(40.0, e.x, 1.5)
        assertEquals(65.0, e.y, 1.5)
    }

    @Test fun weakTransmitterDoesNotMoveTheSpotMuch() {
        val e = PositionEstimator.estimate(read(40.0, 65.0, spread, power = -67.0), w, l)!!
        assertTrue(hypot(e.x - 40.0, e.y - 65.0) < 5.0)
    }

    @Test fun needsThreeSeparateSpots() {
        assertNull(PositionEstimator.estimate(read(40.0, 65.0, spread.take(2)), w, l))
        val sameSpot = List(6) { 5.0 to 10.0 }
        assertNull(PositionEstimator.estimate(read(40.0, 65.0, sameSpot), w, l))
    }

    @Test fun repeatingASpotAddsNoCertainty() {
        val base = read(40.0, 65.0, spread)
        val a = PositionEstimator.estimate(base, w, l)!!
        val b = PositionEstimator.estimate(base + List(10) { base[0] }, w, l)!!
        assertEquals(a.radius, b.radius, 0.01)
    }

    @Test fun smallRoomWorks() {
        val spots = listOf(0.5 to 0.5, 4.5 to 0.5, 2.5 to 5.5)
        assertNotNull(PositionEstimator.estimate(read(3.0, 3.0, spots), 5.0, 6.0))
    }

    /** SIMULATED walk: 4 spread readings, then 4 near the estimate, then 4 nearer still. */
    @Test fun walkingCloserShrinksTheError() {
        val rnd = Random(7)
        val errors = List(3) { mutableListOf<Double>() }
        var covered = 0
        repeat(300) {
            val tx = rnd.nextDouble() * w
            val ty = rnd.nextDouble() * l
            fun take(x: Double, y: Double): Reading {
                val px = x.coerceIn(0.0, w)
                val py = y.coerceIn(0.0, l)
                return Reading(px, py, signal(tx, ty, px, py) + rnd.nextGaussian() * 6)
            }
            val got = mutableListOf(take(8.0, 15.0), take(52.0, 40.0), take(12.0, 80.0), take(48.0, 108.0))
            var e = PositionEstimator.estimate(got, w, l)!!
            errors[0].add(hypot(e.x - tx, e.y - ty))
            for ((stage, step) in listOf(1 to 10.0, 2 to 4.0)) {
                val (cx, cy) = e.x to e.y
                listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1).forEach { (a, b) ->
                    got.add(take(cx + a * step, cy + b * step))
                }
                e = PositionEstimator.estimate(got, w, l)!!
                errors[stage].add(hypot(e.x - tx, e.y - ty))
            }
            if (errors[2].last() <= e.radius) covered++
        }
        val med = errors.map { it.sorted()[it.size / 2] }
        println("SIMULATED median error m: start=%.1f, closer=%.1f, closest=%.1f; inside circle %d%%"
            .format(med[0], med[1], med[2], covered * 100 / 300))
        assertTrue(med[1] < med[0])
        assertTrue(med[2] < med[1])
        assertTrue("circle should usually contain the target", covered > 300 * 0.65)
    }

    /** SIMULATED lost headphones: the phone works out its own spots from tagged devices. */
    @Test fun taggedDevicesCanStandInForTapping() {
        for ((rw, rl) in listOf(10.0 to 12.0, 60.0 to 120.0)) for (count in listOf(3, 6)) {
            val rnd = Random(11)
            val places = listOf(0.1 to 0.1, 0.9 to 0.2, 0.3 to 0.9, 0.9 to 0.8, 0.1 to 0.55, 0.55 to 0.5)
            val self = mutableListOf<Double>()
            val target = mutableListOf<Double>()
            repeat(100) {
                val power = places.map { -50 + rnd.nextGaussian() * 8 }   // each transmits differently
                val anchors = places.take(count).mapIndexed { i, (fx, fy) ->
                    Anchor("$i", "$i", false, fx * rw, fy * rl, power[i] + rnd.nextGaussian() * 2)
                }
                val tx = rnd.nextDouble() * rw
                val ty = rnd.nextDouble() * rl
                fun measureFrom(x0: Double, y0: Double): Reading {
                    val x = x0.coerceIn(0.0, rw)
                    val y = y0.coerceIn(0.0, rl)
                    val heard = anchors.mapIndexed { i, a ->
                        a.id to signal(a.x, a.y, x, y, power[i]) + rnd.nextGaussian() * 6
                    }.toMap()
                    val me = PositionEstimator.locateSelf(anchors, heard, rw, rl)!!
                    self.add(hypot(me.x - x, me.y - y))
                    return Reading(me.x, me.y, signal(tx, ty, x, y) + rnd.nextGaussian() * 6)
                }
                val got = mutableListOf<Reading>()
                listOf(0.15 to 0.15, 0.85 to 0.35, 0.2 to 0.65, 0.8 to 0.9)
                    .forEach { (a, b) -> got.add(measureFrom(a * rw, b * rl)) }
                var e = PositionEstimator.estimate(got, rw, rl) ?: return@repeat
                for (step in listOf(rl / 12, rl / 30)) {
                    val (cx, cy) = e.x to e.y
                    listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)
                        .forEach { (a, b) -> got.add(measureFrom(cx + a * step, cy + b * step)) }
                    e = PositionEstimator.estimate(got, rw, rl) ?: e
                }
                target.add(hypot(e.x - tx, e.y - ty))
            }
            val selfMed = self.sorted()[self.size / 2]
            val targetMed = target.sorted()[target.size / 2]
            println("SIMULATED %.0fx%.0f m, %d tagged: own spot %.1f m, lost device %.1f m (median)"
                .format(rw, rl, count, selfMed, targetMed))
            assertTrue(selfMed < rl / 4)
            assertTrue(targetMed < rl / 4)
        }
    }
}
