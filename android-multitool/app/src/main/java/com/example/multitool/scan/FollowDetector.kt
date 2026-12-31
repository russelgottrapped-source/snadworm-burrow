package com.example.multitool.scan

/**
 * Anti-stalking helper: flags an *unknown* device that keeps reappearing near you
 * over time and — when a coarse location is available — in more than one place,
 * which is the tell-tale of a tracker travelling with you.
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
        val windows: MutableSet<Long> = mutableSetOf(),
        val cells: MutableSet<String> = mutableSetOf(),
        var bestRssi: Int,
        var alerted: Boolean = false
    )

    private val tracks = HashMap<String, Track>()

    companion object {
        private const val WINDOW_MS = 5 * 60_000L   // 5-minute buckets (for bookkeeping)
        private const val MIN_PLACES = 2            // must be seen in 2+ well-apart places…
        private const val MIN_SPAN_MIN = 10L        // …over at least 10 minutes
    }

    /**
     * Record a sighting. [cell] is a coarse location tag (~100 m) or null if unknown.
     * Returns true the first time this device qualifies as a likely follower.
     *
     * We require movement across 2+ distinct locations over >=10 min. Pure "stayed
     * in range a long time" is deliberately NOT enough — otherwise a neighbour's TV
     * you sit near would false-alarm. If location is unavailable we never alert
     * (better silent than crying wolf).
     */
    fun observe(id: String, rssi: Int, now: Long, cell: String?): Boolean {
        val t = tracks.getOrPut(id) { Track(firstSeen = now, lastSeen = now, bestRssi = rssi) }
        t.lastSeen = now
        if (rssi > t.bestRssi) t.bestRssi = rssi
        t.windows.add(now / WINDOW_MS)
        if (cell != null) t.cells.add(cell)

        if (t.alerted) return false
        val spanMin = (t.lastSeen - t.firstSeen) / 60_000L
        val movedWithYou = t.cells.size >= MIN_PLACES && spanMin >= MIN_SPAN_MIN
        return if (movedWithYou) { t.alerted = true; true } else false
    }

    /** Why this device was flagged, for the alert text. */
    fun reason(id: String): String {
        val t = tracks[id] ?: return "seen in several places"
        return "seen in ${t.cells.size} places over ${(t.lastSeen - t.firstSeen) / 60_000L}+ min"
    }
}
