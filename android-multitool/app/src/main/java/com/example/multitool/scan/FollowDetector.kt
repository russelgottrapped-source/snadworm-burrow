package com.example.multitool.scan

/**
 * Anti-stalking helper: flags a device that keeps traveling *with you* across
 * genuinely separate places — even when it rotates its Bluetooth address.
 *
 * Identity: keyed by a rotation-stable id supplied by the caller (advertised name,
 * else tracker brand, else address), so a rotating tag isn't lost.
 *
 * Three guards separate a real follower from the many trackers you merely pass:
 *  - Only sightings while the tag is physically CLOSE to you count ("with you").
 *  - It must be close in 2+ places >=300 m apart over >=10 min.
 *  - CONTINUITY: it must stay close *the whole way between* those places, with no
 *    gap longer than MAX_GAP. This is what tells one tag traveling with you apart
 *    from two different strangers' tags of the same brand seen only at each end.
 * If location is unavailable we never alert — better silent than wrong.
 *
 * Re-arming: after a warning, a fresh one is allowed once the tag is still close at
 * a NEW place, so an early warning (e.g. on your own tag) can't mask a later one.
 *
 * We never mute a brand you own: a stalker's tag of a brand you also own must still
 * be caught, so owning a tag only softens the alert wording ("this may be your own"),
 * never silences it. Honest limit (surfaced in the UI): we can't tell your tag from a
 * stranger's of the same brand once addresses rotate, so keep Android's built-in
 * "Unknown tracker alerts" on alongside this.
 */
class FollowDetector {

    private class Sighting(val time: Long, val lat: Double?, val lon: Double?)

    private class Track(var lastSeen: Long) {
        val close = ArrayList<Sighting>()   // close sightings only, in time order
        var alertedPlaces = 0               // distinct places at the last warning (for re-arming)
    }

    private val tracks = HashMap<String, Track>()

    companion object {
        private const val MIN_PLACES = 2            // close in 2+ genuinely separate places…
        private const val MIN_SPAN_MIN = 10L        // …over at least 10 minutes…
        private const val PLACE_APART_M = 300f      // "separate" = >= 300 m apart
        private const val MAX_GAP_MS = 6 * 60_000L  // …with no >6-min gap in close sightings between
        private const val FORGET_MS = 30 * 60_000L  // drop a track (and old sightings) after 30 min idle
    }

    /**
     * Record a sighting under a rotation-stable [key]. [close] = physically near you now
     * (caller decides from RSSI). [lat]/[lon] = current location or null.
     * Returns true when this key newly qualifies as a likely follower (re-armed per new place).
     */
    fun observe(key: String, now: Long, lat: Double?, lon: Double?, close: Boolean): Boolean {
        tracks.entries.removeAll { now - it.value.lastSeen > FORGET_MS }

        val t = tracks.getOrPut(key) { Track(now) }
        t.lastSeen = now
        t.close.removeAll { now - it.time > FORGET_MS }
        if (close) t.close.add(Sighting(now, lat, lon))
        if (t.close.size < 2) return false

        // Distinct places (>=300 m apart) where it was close.
        val places = ArrayList<Pair<Double, Double>>()
        for (s in t.close) {
            if (s.lat == null || s.lon == null) continue
            if (places.none { distanceM(it.first, it.second, s.lat, s.lon) < PLACE_APART_M })
                places.add(s.lat to s.lon)
        }
        if (places.size < MIN_PLACES) return false

        // Span and continuity: close sightings are time-ordered; the longest gap between
        // consecutive ones must stay under MAX_GAP, or the tag wasn't *with* you the whole way.
        val spanMin = (t.close.last().time - t.close.first().time) / 60_000L
        if (spanMin < MIN_SPAN_MIN) return false
        var maxGap = 0L
        for (i in 1 until t.close.size) maxGap = maxOf(maxGap, t.close[i].time - t.close[i - 1].time)
        if (maxGap > MAX_GAP_MS) return false

        // Qualifies. Warn once per new place reached, so a later follower isn't masked by an
        // earlier warning on the same key.
        return if (places.size > t.alertedPlaces) { t.alertedPlaces = places.size; true } else false
    }

    fun reason(key: String): String {
        val t = tracks[key] ?: return "stayed close across several places"
        val span = if (t.close.isEmpty()) 0 else (t.close.last().time - t.close.first().time) / 60_000L
        return "stayed close the whole way across ${t.alertedPlaces} places over ${span}+ min"
    }

    /** Drop a key's history entirely (e.g. the user marked that exact tag as their own). */
    fun forget(key: String) { tracks.remove(key) }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0]
    }
}
