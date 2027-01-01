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
        var lastAlertMs = 0L                // last warning time (to rate-limit)
        var lastPlaces = 0                  // places in the stretch at the last warning (for reason())
        var lastSpanMin = 0L
    }

    private val tracks = HashMap<String, Track>()

    companion object {
        private const val MIN_PLACES = 2            // close in 2+ genuinely separate places…
        private const val MIN_SPAN_MIN = 10L        // …over at least 10 minutes…
        private const val PLACE_APART_M = 300f      // "separate" = >= 300 m apart
        private const val MAX_GAP_MS = 6 * 60_000L  // a >6-min gap ends the current "with you" stretch
        private const val WARN_COOLDOWN_MS = 10 * 60_000L // at most one warning per key per 10 min
        private const val FORGET_MS = 30 * 60_000L  // drop a track (and old sightings) after 30 min idle
    }

    /**
     * Record a sighting under a rotation-stable [key]. [close] = physically near you now
     * (caller decides from RSSI). [lat]/[lon] = current location or null.
     * Returns true when this key qualifies as a likely follower (rate-limited to once / 10 min).
     *
     * We judge ONLY the latest unbroken stretch of close sightings (the current "with you" run),
     * not the whole retained window — otherwise an old stray sighting of the same brand poisons
     * the gap test and delays or drops a real follower's warning.
     */
    fun observe(key: String, now: Long, lat: Double?, lon: Double?, close: Boolean): Boolean {
        tracks.entries.removeAll { now - it.value.lastSeen > FORGET_MS }

        val t = tracks.getOrPut(key) { Track(now) }
        t.lastSeen = now
        t.close.removeAll { now - it.time > FORGET_MS }
        if (close) t.close.add(Sighting(now, lat, lon))
        if (t.close.size < 2) return false

        // Latest unbroken stretch: walk back from the end while consecutive gaps stay <= MAX_GAP.
        // A longer gap means the tag left and (maybe a different tag of the brand) returned — a new
        // stretch. We only judge this current run, so stale sightings can't poison continuity.
        var start = t.close.size - 1
        while (start > 0 && t.close[start].time - t.close[start - 1].time <= MAX_GAP_MS) start--
        val stretch = t.close.subList(start, t.close.size)

        // Distinct places (>=300 m apart) within this stretch.
        val places = ArrayList<Pair<Double, Double>>()
        for (s in stretch) {
            if (s.lat == null || s.lon == null) continue
            if (places.none { distanceM(it.first, it.second, s.lat, s.lon) < PLACE_APART_M })
                places.add(s.lat to s.lon)
        }
        if (places.size < MIN_PLACES) return false

        val spanMin = (stretch.last().time - stretch.first().time) / 60_000L
        if (spanMin < MIN_SPAN_MIN) return false

        // Qualifies. Rate-limit so a long drive doesn't fire a warning a minute; a still-present
        // follower re-warns every 10 min, which also surfaces a real follower that a slightly
        // earlier warning (e.g. on your own tag) might otherwise have masked.
        if (now - t.lastAlertMs < WARN_COOLDOWN_MS) return false
        t.lastAlertMs = now; t.lastPlaces = places.size; t.lastSpanMin = spanMin
        return true
    }

    fun reason(key: String): String {
        val t = tracks[key] ?: return "stayed close across several places"
        return "stayed close the whole way across ${t.lastPlaces} places over ${t.lastSpanMin}+ min"
    }

    /** Drop a key's history entirely (e.g. the user marked that exact tag as their own). */
    fun forget(key: String) { tracks.remove(key) }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0]
    }
}
