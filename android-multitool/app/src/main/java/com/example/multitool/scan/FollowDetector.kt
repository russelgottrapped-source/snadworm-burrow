package com.example.multitool.scan

/**
 * Anti-stalking helper: flags an *unknown* device that keeps reappearing near you
 * and travels with you across genuinely separate places.
 *
 * This only ever looks at devices near *you*, to warn *you*; it never tracks
 * anyone else. Honest limits (surfaced in the UI): trackers like AirTag/SmartTag
 * rotate both their address and payload, so a determined one can slip past this.
 * For those, Android's built-in "Unknown tracker alerts" and apps like AirGuard
 * use the cooperative Find-My protocols and should be used alongside this.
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
        private const val MIN_PLACES = 2            // seen in 2+ genuinely separate places…
        private const val MIN_SPAN_MIN = 10L        // …over at least 10 minutes
        private const val PLACE_APART_M = 300f      // "separate" = >= 300 m apart
    }

    /**
     * Record a sighting. [lat]/[lon] are the current location or null if unknown.
     * Returns true the first time this device qualifies as a likely follower.
     *
     * Requires movement across 2+ places >=300 m apart over >=10 min. Pure "stayed
     * in range a long time" is deliberately NOT enough (a neighbour's TV shouldn't
     * alarm). If location is unavailable we never alert — better silent than wrong.
     */
    fun observe(id: String, now: Long, lat: Double?, lon: Double?): Boolean {
        val t = tracks.getOrPut(id) { Track(firstSeen = now, lastSeen = now) }
        t.lastSeen = now
        if (lat != null && lon != null) {
            val isNewPlace = t.places.none { distanceM(it.first, it.second, lat, lon) < PLACE_APART_M }
            if (isNewPlace) t.places.add(lat to lon)
        }
        if (t.alerted) return false
        val spanMin = (t.lastSeen - t.firstSeen) / 60_000L
        return if (t.places.size >= MIN_PLACES && spanMin >= MIN_SPAN_MIN) {
            t.alerted = true; true
        } else false
    }

    fun reason(id: String): String {
        val t = tracks[id] ?: return "seen in several places"
        return "seen in ${t.places.size} places over ${(t.lastSeen - t.firstSeen) / 60_000L}+ min"
    }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val out = FloatArray(1)
        android.location.Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0]
    }
}
