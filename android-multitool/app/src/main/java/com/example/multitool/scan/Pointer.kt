package com.example.multitool.scan

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Which way and how far to walk. [bearing] is degrees clockwise from the front of the
 * room (top of the map), or null when the user is already inside the likely area and no
 * single direction would be honest. [spread] is how far off it could be, either side.
 */
class Pointer(val bearing: Double?, val spread: Double, val nearM: Double, val farM: Double) {
    companion object {
        /** [spotRadius] is how unsure we are of the user's own spot (0 if they tapped it). */
        fun from(x: Double, y: Double, spotRadius: Double, target: Estimate): Pointer {
            val dx = target.x - x
            val dy = target.y - y                       // y grows away from the front
            val distance = hypot(dx, dy)
            val unsure = hypot(target.radius, spotRadius)
            val near = max(0.0, distance - unsure)
            val known = unsure < distance
            return Pointer(
                if (known) norm360(Math.toDegrees(atan2(dx, -dy))) else null,
                if (known) Math.toDegrees(asin(unsure / distance)) else 180.0,
                near, distance + unsure
            )
        }
    }
}

object Heading {
    /**
     * Compass heading, degrees clockwise, of a phone with rotation matrix [r] (device to
     * world: x east, y north, z up). [quarterTurns] is the display rotation. Adds the
     * directions of the screen's top edge and of its back, so it holds steady whether the
     * phone lies flat or is held upright. Null if neither points sideways.
     */
    fun of(r: FloatArray, quarterTurns: Int): Double? {
        val (axis, sign) = when (quarterTurns) {
            1 -> 0 to 1f
            2 -> 1 to -1f
            3 -> 0 to -1f
            else -> 1 to 1f
        }
        val east = (sign * r[axis] - r[2]).toDouble()
        val north = (sign * r[3 + axis] - r[5]).toDouble()
        return if (hypot(east, north) < 0.2) null else norm360(Math.toDegrees(atan2(east, north)))
    }

    /** Smooth a heading without the jump between 359 and 0 degrees. */
    fun blend(old: Double, new: Double, weight: Double): Double {
        val a = Math.toRadians(old)
        val b = Math.toRadians(new)
        return norm360(Math.toDegrees(atan2(
            (1 - weight) * sin(a) + weight * sin(b),
            (1 - weight) * cos(a) + weight * cos(b)
        )))
    }

    /** "Ahead", "To your right"... for an [angle] clockwise from where the phone points. */
    fun words(angle: Double): String = when (norm360(angle)) {
        in 30.0..150.0 -> "To your right"
        in 150.0..210.0 -> "Behind you"
        in 210.0..330.0 -> "To your left"
        else -> "Straight ahead"
    }
}

fun norm360(d: Double): Double = ((d % 360) + 360) % 360
