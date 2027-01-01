package com.example.multitool.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class PointerTest {
    private fun target(x: Double, y: Double, radius: Double) =
        Estimate(x, y, radius, 1, 1, floatArrayOf(1f))

    @Test fun bearingIsClockwiseFromTheFront() {
        fun b(x: Double, y: Double) = Pointer.from(10.0, 10.0, 0.0, target(x, y, 1.0)).bearing!!
        assertEquals(0.0, b(10.0, 0.0), 0.01)
        assertEquals(90.0, b(20.0, 10.0), 0.01)
        assertEquals(180.0, b(10.0, 20.0), 0.01)
        assertEquals(270.0, b(0.0, 10.0), 0.01)
    }

    @Test fun distanceIsARangeThatIncludesBothUncertainties() {
        val p = Pointer.from(0.0, 0.0, 4.0, target(20.0, 0.0, 3.0))
        assertEquals(15.0, p.nearM, 0.01)
        assertEquals(25.0, p.farM, 0.01)
        assertTrue(p.spread in 14.0..15.0)
    }

    @Test fun noDirectionInsideTheLikelyArea() {
        val p = Pointer.from(0.0, 0.0, 0.0, target(3.0, 0.0, 5.0))
        assertNull(p.bearing)
        assertEquals(0.0, p.nearM, 0.0)
        assertEquals(8.0, p.farM, 0.01)
    }

    /** Phone facing [heading], tilted up by [pitch] (0 = flat, 90 = upright), portrait. */
    private fun matrix(heading: Double, pitch: Double): FloatArray {
        val h = Math.toRadians(heading)
        val p = Math.toRadians(pitch)
        val x = doubleArrayOf(cos(h), -sin(h), 0.0)
        val y = doubleArrayOf(sin(h) * cos(p), cos(h) * cos(p), sin(p))
        val z = doubleArrayOf(-sin(h) * sin(p), -cos(h) * sin(p), cos(p))
        return FloatArray(9) { i -> listOf(x, y, z)[i % 3][i / 3].toFloat() }
    }

    @Test fun headingHoldsFromFlatToUpright() {
        for (h in listOf(0.0, 45.0, 200.0, 350.0)) for (p in listOf(0.0, 30.0, 60.0, 90.0))
            assertEquals(h, Heading.of(matrix(h, p), 0)!!, 0.1)
    }

    @Test fun sidewaysScreenUsesItsOwnTopEdge() {
        // Flat, x edge pointing east: turned a quarter, the screen's top is that edge.
        assertEquals(90.0, Heading.of(matrix(0.0, 0.0), 1)!!, 0.1)
        assertEquals(270.0, Heading.of(matrix(0.0, 0.0), 3)!!, 0.1)
    }

    @Test fun blendCrossesNorth() {
        val b = Heading.blend(350.0, 10.0, 0.5)
        assertTrue(b < 0.01 || b > 359.99)
    }

    @Test fun words() {
        assertEquals("Straight ahead", Heading.words(-10.0))
        assertEquals("To your right", Heading.words(90.0))
        assertEquals("Behind you", Heading.words(180.0))
        assertEquals("To your left", Heading.words(-90.0))
    }
}
