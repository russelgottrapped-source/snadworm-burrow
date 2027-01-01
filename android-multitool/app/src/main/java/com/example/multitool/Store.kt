package com.example.multitool

import android.content.Context
import com.example.multitool.nfc.ScannedCard
import com.example.multitool.scan.SeenDevice
import org.json.JSONArray
import org.json.JSONObject

/** One recorded scan session: when it ran, how many devices, how many new. */
data class ScanSession(val at: Long, val total: Int, val newCount: Int)

/** A saved NFC card with a stable key and a user-editable label. */
data class StoredCard(
    val key: String,
    val uid: String,
    val tech: List<String>,
    val ndef: String?,
    val size: Int,
    val at: Long,
    val label: String,
    val tagType: String = "",
    val writable: Boolean? = null
)

/**
 * Lightweight persistence (SharedPreferences + JSON). Keeps the NFC wallet and
 * the set of previously-seen BT/Wi-Fi devices across app restarts so the
 * scanner can tell new devices from ones you've seen before.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("multitool", Context.MODE_PRIVATE)

    // ---- NFC wallet ----
    fun saveCard(card: ScannedCard) {
        val existing = JSONArray(prefs.getString("cards", "[]"))
        // Don't pile up a new copy every time the same card is tapped — keep one per UID,
        // preserving any label the user gave it.
        val arr = JSONArray()
        var priorLabel = ""
        for (i in 0 until existing.length()) {
            val o = existing.getJSONObject(i)
            if (o.optString("uid") == card.uid) { priorLabel = o.optString("label", ""); continue }
            arr.put(o)
        }
        arr.put(JSONObject().apply {
            put("label", priorLabel)
            put("uid", card.uid)
            put("tech", JSONArray(card.techList))
            put("ndef", card.ndefText ?: "")
            put("size", card.maxSizeBytes)
            put("at", card.scannedAt)
            put("tagType", card.tagType)
            if (card.writable != null) put("writable", card.writable)
        })
        prefs.edit().putString("cards", arr.toString()).apply()
    }

    fun loadCards(): List<ScannedCard> {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val techs = o.getJSONArray("tech").let { t -> (0 until t.length()).map { t.getString(it) } }
            ScannedCard(
                uid = o.getString("uid"), techList = techs,
                ndefText = o.getString("ndef").ifBlank { null }, maxSizeBytes = o.getInt("size"),
                tagType = o.optString("tagType", ""),
                writable = if (o.has("writable")) o.getBoolean("writable") else null,
                scannedAt = o.getLong("at"))
        }
    }

    /** Cards with stable keys + labels, newest first, for the wallet UI. */
    fun loadStoredCards(): List<StoredCard> {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val techs = o.getJSONArray("tech").let { t -> (0 until t.length()).map { t.getString(it) } }
            val at = o.getLong("at")
            val uid = o.getString("uid")
            StoredCard(
                key = "$uid@$at", uid = uid, tech = techs,
                ndef = o.getString("ndef").ifBlank { null }, size = o.getInt("size"),
                at = at, label = o.optString("label", ""),
                tagType = o.optString("tagType", ""),
                writable = if (o.has("writable")) o.getBoolean("writable") else null
            )
        }.sortedByDescending { it.at }
    }

    fun deleteCard(key: String) = rewriteCards { o ->
        "${o.getString("uid")}@${o.getLong("at")}" != key
    }

    fun setCardLabel(key: String, label: String) {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if ("${o.getString("uid")}@${o.getLong("at")}" == key) o.put("label", label)
        }
        prefs.edit().putString("cards", arr.toString()).apply()
    }

    private fun rewriteCards(keep: (JSONObject) -> Boolean) {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (keep(o)) out.put(o)
        }
        prefs.edit().putString("cards", out.toString()).apply()
    }

    // ---- "My devices" allowlist (user-named, never flagged as unknown) ----
    fun loadNamed(): Map<String, String> {
        val o = JSONObject(prefs.getString("named", "{}"))
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    fun setName(id: String, name: String) {
        val o = JSONObject(prefs.getString("named", "{}"))
        if (name.isBlank()) o.remove(id) else o.put(id, name)
        prefs.edit().putString("named", o.toString()).apply()
    }

    // ---- Owned tracker brands ----
    // When you mark a tag of a given brand as your own, we remember the brand so the
    // follow-detector keys that brand by address (best effort) instead of by brand —
    // otherwise your own rotating tag of that brand would look like a follower.
    fun loadOwnedBrands(): Set<String> {
        val arr = JSONArray(prefs.getString("ownedBrands", "[]"))
        return (0 until arr.length()).map { arr.getString(it) }.toSet()
    }

    fun addOwnedBrand(brand: String) {
        val set = loadOwnedBrands().toMutableSet()
        if (set.add(brand)) prefs.edit().putString("ownedBrands", JSONArray(set.toList()).toString()).apply()
    }

    // ---- Ignored devices (user-hidden from the scanner) ----
    fun loadIgnored(): Set<String> {
        val arr = JSONArray(prefs.getString("ignored", "[]"))
        return (0 until arr.length()).map { arr.getString(it) }.toSet()
    }

    fun addIgnored(id: String, label: String = "") {
        val set = loadIgnored().toMutableSet()
        if (set.add(id)) prefs.edit().putString("ignored", JSONArray(set.toList()).toString()).apply()
        // Remember what it was called, so the ignored list can show a name, not a raw MAC
        // (an ignored device is dropped from the main device store, so its label would be lost).
        if (label.isNotBlank()) {
            val o = JSONObject(prefs.getString("ignoredLabels", "{}"))
            o.put(id, label)
            prefs.edit().putString("ignoredLabels", o.toString()).apply()
        }
    }

    fun ignoredLabel(id: String): String? {
        val o = JSONObject(prefs.getString("ignoredLabels", "{}"))
        return if (o.has(id)) o.getString(id) else null
    }

    fun removeIgnored(id: String) {
        val set = loadIgnored().toMutableSet()
        if (set.remove(id)) prefs.edit().putString("ignored", JSONArray(set.toList()).toString()).apply()
        val o = JSONObject(prefs.getString("ignoredLabels", "{}"))
        if (o.has(id)) { o.remove(id); prefs.edit().putString("ignoredLabels", o.toString()).apply() }
    }

    // ---- Scan session history ----
    fun appendScanSession(total: Int, newCount: Int) {
        val arr = JSONArray(prefs.getString("history", "[]"))
        arr.put(JSONObject().apply {
            put("at", System.currentTimeMillis()); put("total", total); put("new", newCount)
        })
        val start = maxOf(0, arr.length() - 50)   // keep the last 50 sessions
        val out = JSONArray()
        for (i in start until arr.length()) out.put(arr.getJSONObject(i))
        prefs.edit().putString("history", out.toString()).apply()
    }

    fun loadScanSessions(): List<ScanSession> {
        val arr = JSONArray(prefs.getString("history", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ScanSession(o.getLong("at"), o.getInt("total"), o.getInt("new"))
        }.sortedByDescending { it.at }
    }

    // ---- Seen devices ----
    /**
     * Merge [devices] into the saved set by id, keeping the most recent sighting of
     * each. The watch and the foreground scan each hold their own view, so a plain
     * overwrite from one would wipe what the other found — merging keeps both, and a
     * stale copy can never replace a fresher one.
     */
    fun saveDevices(devices: List<SeenDevice>) {
        val merged = LinkedHashMap<String, SeenDevice>()
        loadDevices().forEach { merged[it.id] = it }
        devices.forEach { d ->
            val ex = merged[d.id]
            // Keep the newer sighting; preserve the earliest firstSeen we know of.
            merged[d.id] = if (ex == null || d.lastSeen >= ex.lastSeen)
                d.copy(firstSeen = minOf(d.firstSeen, ex?.firstSeen ?: d.firstSeen)) else ex
        }
        // Keep your named devices forever; drop unnamed ones not seen in 30 days, so
        // the list can't grow without bound as real tags rotate their address.
        val named = loadNamed()
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val arr = JSONArray()
        merged.values.forEach { d ->
            if (!named.containsKey(d.id) && d.lastSeen < cutoff) return@forEach
            arr.put(JSONObject().apply {
                put("kind", d.kind.name)
                put("id", d.id)
                put("label", d.label)
                put("rssi", d.rssi)
                put("first", d.firstSeen)
                put("last", d.lastSeen)
            })
        }
        prefs.edit().putString("devices", arr.toString()).apply()
    }

    fun loadDevices(): List<SeenDevice> {
        val arr = JSONArray(prefs.getString("devices", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SeenDevice(
                SeenDevice.Kind.valueOf(o.getString("kind")),
                o.getString("id"), o.getString("label"), o.getInt("rssi"),
                o.getLong("first"), o.getLong("last"), isNew = false
            )
        }
    }
}
