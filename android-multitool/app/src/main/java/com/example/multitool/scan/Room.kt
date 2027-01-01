package com.example.multitool.scan

import kotlin.math.hypot

/**
 * A device that was in the room when it was mapped. [x]/[y] is null if too few corners
 * heard it to place it. [near] is its expected signal from 1 m. [fixed] devices are ones
 * the user says stay put, and are what the phone uses to work out its own spot.
 */
data class KnownDevice(
    val id: String, val label: String, val wifi: Boolean,
    val x: Double?, val y: Double?, val radius: Double, val near: Double,
    val fixed: Boolean = false
)

/** [frontHeading] is the compass heading when facing the top of the map, if known. */
data class Room(
    val name: String, val width: Double, val length: Double,
    val devices: List<KnownDevice> = emptyList(), val frontHeading: Double? = null
) {
    fun anchors() = devices.filter { it.fixed && it.x != null && it.y != null }
        .map { Anchor(it.id, it.label, it.wifi, it.x!!, it.y!!, it.near) }
}

/** A device being heard right now. */
data class Heard(val id: String, val label: String, val wifi: Boolean, val rssi: Double, val atMs: Long)

/** Everything heard while standing at one spot: device id to signal. */
class SpotSample(val x: Double, val y: Double, val signals: Map<String, Double>)

enum class Presence { NEW, UNSURE, MOVED, KNOWN, MISSING }

data class RoomEntry(
    val id: String, val label: String, val wifi: Boolean, val presence: Presence,
    val rssi: Double?, val known: KnownDevice?
)

object RoomLogic {
    /** Order they are walked in, as (x, y) fractions of the room. Front is y = 0. */
    val CORNERS = listOf(
        Triple("front left", 0.0, 0.0), Triple("front right", 1.0, 0.0),
        Triple("back right", 1.0, 1.0), Triple("back left", 0.0, 1.0)
    )

    fun realName(label: String): String? =
        label.takeIf { it.isNotBlank() && !it.startsWith("(") && it !in BRANDS }

    private val BRANDS = setOf("Apple Find My", "Samsung SmartTag", "Tile", "Google Find My")

    /**
     * Phones, earbuds and trackers swap their Bluetooth address every few minutes. Such
     * addresses start with the bits 01. Without a name, one of those can't be told apart
     * from a device that was here before.
     */
    fun changesAddress(id: String): Boolean =
        id.substringBefore(':').toIntOrNull(16)?.let { it shr 6 == 1 } ?: false

    fun estimate(id: String, wifi: Boolean, samples: List<SpotSample>, room: Room): Estimate? =
        PositionEstimator.estimate(
            samples.mapNotNull { s -> s.signals[id]?.let { Reading(s.x, s.y, it) } },
            room.width, room.length,
            power = if (wifi) PositionEstimator.WIFI_POWER_AT_1M else PositionEstimator.BLE_POWER_AT_1M
        )

    /** The saved list: every device heard on the corner walk, placed where possible. */
    fun baseline(heard: Collection<Heard>, corners: List<SpotSample>, room: Room): List<KnownDevice> =
        heard.filter { h -> corners.any { h.id in it.signals } }.map { h ->
            val e = estimate(h.id, h.wifi, corners, room)
            KnownDevice(h.id, h.label, h.wifi, e?.x, e?.y, e?.radius ?: 0.0, e?.power ?: h.rssi)
        }

    /**
     * Compare what's heard now with the saved list. [estimates] are positions worked out
     * from readings taken since; a known device counts as moved only if the old and new
     * likely areas don't overlap.
     */
    fun compare(room: Room, heard: Collection<Heard>, estimates: Map<String, Estimate>): List<RoomEntry> {
        val byId = room.devices.associateBy { it.id }
        val heardIds = heard.mapTo(HashSet()) { it.id }
        // A named device that swapped address is still the same device, if the old one went quiet.
        val byName = room.devices.filter { !it.wifi && it.id !in heardIds && realName(it.label) != null }
            .associateBy { it.label }
        val matched = HashSet<String>()
        val now = heard.map { h ->
            val k = byId[h.id] ?: if (h.wifi) null else byName[h.label]?.takeIf { it.id !in matched }
            if (k != null) matched.add(k.id)
            val presence = when {
                k != null -> if (moved(k, estimates[h.id])) Presence.MOVED else Presence.KNOWN
                !h.wifi && realName(h.label) == null && changesAddress(h.id) -> Presence.UNSURE
                else -> Presence.NEW
            }
            RoomEntry(h.id, k?.label ?: h.label, h.wifi, presence, h.rssi, k)
        }
        val missing = room.devices.filter { it.id !in matched }
            .map { RoomEntry(it.id, it.label, it.wifi, Presence.MISSING, null, it) }
        return (now + missing).sortedWith(compareBy({ it.presence.ordinal }, { it.label }, { it.id }))
    }

    private fun moved(k: KnownDevice, e: Estimate?): Boolean {
        if (e == null || k.x == null || k.y == null) return false
        return hypot(e.x - k.x, e.y - k.y) > e.radius + k.radius
    }
}
