package com.example.multitool.scan

/**
 * Anti-stalking helper: flags a device that keeps traveling *with you* across
 * genuinely separate places — even when it rotates its Bluetooth address.
 *
 * Address rotation: trackers (AirTag, SmartTag, Tile…) change their MAC every few
 * minutes, so keying a "follower" by address loses it. Instead we key by a
 * rotation-stable identity supplied by the caller: the advertised name if it has
 * one, else the tracker brand, else (fallback) the address. A stalker's tag of a
 * brand you don't own keeps one brand key across every rotation, so it still
 * accumulates places.
 *
 * Two guards keep this from crying wolf in a crowd:
 *  - Only sightings while the tag is physically CLOSE to you count toward "places"
 *    (a stranger's tag across the street once is not traveling with you).
 *  - It must appear CLOSE in 2+ places >=300 m apart over >=10 min.
 * If location is unavailable we never alert — better silent than wrong.
 *
 * We never mute a brand you own: a stalker's tag of a brand you also own must still be
 * caught, so owning a tag only softens the alert wording ("this may be your own"), it
 * never silences it — a missed follower is worse than an occasional false alarm on your
 * own tag. Honest limit (surfaced in the UI): we can't tell your tag from a stranger's of
 * the same brand once addresses rotate, so keep Android's built-in "Unknown tracker
 * alerts" on alongside this.
 */
class FollowDetector {

    private class Track(
        val firstSeen: Long,
        var lastSeen: Long,
        val places: MutableList<Pair<Double, Double>> = mutableListOf(),
        var alerted: Boolean = false
    )

    private val tracks = HashMap<String, Track>()

    companion object {
        private const val MIN_PLACES = 2            // seen close in 2+ genuinely separate places…
        private const val MIN_SPAN_MIN = 10L        // …over at least 10 minutes
        private const val PLACE_APART_M = 300f      // "separate" = >= 300 m apart
        private const val FORGET_MS = 30 * 60_000L  // drop a track not seen for 30 min
    }

    /**
     * Record a sighting under a rotation-stable [key].
     * [close] is whether the tag is physically near you right now (caller decides from RSSI);
     * only close sightings count toward "places", so a tag merely passing by doesn't qualify.
     * [lat]/[lon] are the current location or null if unknown.
     * Returns true the first time this key qualifies as a likely follower.
     */
    fun observe(key: String, now: Long, lat: Double?, lon: Double?, close: Boolean): Boolean {
        // Forget tracks we haven't seen in a while, so stale history can't alert later.
        tracks.entries.removeAll { now - it.value.lastSeen > FORGET_MS }

        val t = tracks.getOrPut(key) { Track(firstSeen = now, lastSeen = now) }
        t.lastSeen = now
        // Only a close sighting means "with you"; add it as a place when we have a fix.
        if (close && lat != null && lon != null) {
            val isNewPlace = t.places.none { distanceM(it.first, it.second, lat, lon) < PLACE_APART_M }
            if (isNewPlace) t.places.add(lat to lon)
        }
        if (t.alerted) return false
        val spanMin = (t.lastSeen - t.firstSeen) / 60_000L
        return if (t.places.size >= MIN_PLACES && spanMin >= MIN_SPAN_MIN) {
            t.alerted = true; true
        } else false
    }

    fun reason(key: String): String {
        val t = tracks[key] ?: return "stayed close across several places"
        return "stayed close across ${t.places.size} places over ${(t.lastSeen - t.firstSeen) / 60_000L}+ min"
    }

    /** Drop a key's history entirely (e.g. the user marked it as their own device). */
    fun forget(key: String) { tracks.remove(key) }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0]
    }
}
