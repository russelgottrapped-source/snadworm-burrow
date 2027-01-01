package com.example.multitool.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max

class RoomLogicTest {
    private val room = Room("Home", 10.0, 12.0)
    private fun heard(id: String, label: String, wifi: Boolean = false) = Heard(id, label, wifi, -60.0, 0)
    private fun known(id: String, label: String, x: Double? = 2.0, y: Double? = 2.0) =
        KnownDevice(id, label, false, x, y, 1.0, -59.0)
    private fun signal(tx: Double, ty: Double, x: Double, y: Double, power: Double) =
        power - 30 * log10(max(hypot(tx - x, ty - y), 0.5))
    private fun walk(tx: Double, ty: Double, power: Double, r: Room, noise: () -> Double = { 0.0 }) =
        RoomLogic.CORNERS.map { (_, fx, fy) ->
            val x = fx * r.width
            val y = fy * r.length
            SpotSample(x, y, mapOf("10:00:00:00:00:01" to signal(tx, ty, x, y, power) + noise()))
        }
    private fun presence(r: Room, vararg h: Heard, e: Map<String, Estimate> = emptyMap()) =
        RoomLogic.compare(r, h.toList(), e).associate { it.id to it.presence }

    @Test fun cornerWalkPlacesADeviceAndItsPower() {
        val all = RoomLogic.baseline(listOf(heard("10:00:00:00:00:01", "TV")), walk(7.0, 4.0, -59.0, room), room)
        assertEquals(7.0, all[0].x!!, 0.5)
        assertEquals(4.0, all[0].y!!, 0.5)
        assertEquals(-59.0, all[0].near, 1.0)
    }

    @Test fun heardAtTooFewCornersIsSavedWithoutAPlace() {
        val two = walk(7.0, 4.0, -59.0, room).take(2)
        val d = RoomLogic.baseline(listOf(heard("10:00:00:00:00:01", "TV"), heard("x", "Elsewhere")), two, room)
        assertEquals(1, d.size)
        assertNull(d[0].x)
    }

    @Test fun newKnownAndMissing() {
        val r = room.copy(devices = listOf(known("10:AA", "TV"), known("10:BB", "Speaker")))
        val p = presence(r, heard("10:AA", "TV"), heard("10:CC", "Mystery"))
        assertEquals(mapOf("10:CC" to Presence.NEW, "10:AA" to Presence.KNOWN, "10:BB" to Presence.MISSING), p)
    }

    @Test fun namedDeviceThatSwappedAddressIsStillKnown() {
        val r = room.copy(devices = listOf(known("5A:01", "My buds")))
        assertEquals(mapOf("6B:02" to Presence.KNOWN), presence(r, heard("6B:02", "My buds")))
        // The old address is still heard, so a second one with that name is a different device.
        assertEquals(Presence.NEW, presence(r, heard("5A:01", "My buds"), heard("6B:02", "My buds"))["6B:02"])
    }

    @Test fun unnamedChangingAddressIsNotCalledNew() {
        assertEquals(Presence.UNSURE, presence(room, heard("5A:01", "(unknown)"))["5A:01"])
        assertEquals(Presence.UNSURE, presence(room, heard("7F:01", "Tile"))["7F:01"])
        assertEquals(Presence.NEW, presence(room, heard("C4:01", "(unknown)"))["C4:01"])
        assertFalse(RoomLogic.changesAddress("3C:01"))
    }

    @Test fun movedOnlyWhenTheAreasDoNotOverlap() {
        val r = room.copy(devices = listOf(known("10:AA", "TV")))
        fun at(x: Double) = mapOf("10:AA" to Estimate(x, 2.0, 2.0, 1, 1, floatArrayOf(1f)))
        assertEquals(Presence.KNOWN, presence(r, heard("10:AA", "TV"), e = at(4.5))["10:AA"])
        assertEquals(Presence.MOVED, presence(r, heard("10:AA", "TV"), e = at(6.0))["10:AA"])
    }

    /** SIMULATED: how well four corners alone place things, and how often that cries wolf. */
    @Test fun cornerAccuracy() {
        for (r in listOf(room, Room("Hall", 60.0, 120.0))) {
            val rnd = Random(3)
            val errors = mutableListOf<Double>()
            var falseMoves = 0
            repeat(200) {
                val tx = rnd.nextDouble() * r.width
                val ty = rnd.nextDouble() * r.length
                val power = -59 + rnd.nextGaussian() * 8
                fun place() = RoomLogic.estimate("10:00:00:00:00:01", false,
                    walk(tx, ty, power, r) { rnd.nextGaussian() * 6 }, r)!!
                val a = place()
                val b = place()
                errors.add(hypot(a.x - tx, a.y - ty))
                if (hypot(a.x - b.x, a.y - b.y) > a.radius + b.radius) falseMoves++
            }
            println("SIMULATED %.0fx%.0f m, four corners: %.1f m median error, %d%% false 'moved'"
                .format(r.width, r.length, errors.sorted()[100], falseMoves / 2))
            assertTrue(errors.sorted()[100] < r.length / 3)
            assertTrue(falseMoves < 20)
        }
        assertNotNull(room)
    }
}
