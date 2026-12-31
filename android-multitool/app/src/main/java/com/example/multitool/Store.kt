package com.example.multitool

import android.content.Context
import com.example.multitool.nfc.ScannedCard
import com.example.multitool.scan.SeenDevice
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight persistence (SharedPreferences + JSON). Keeps the NFC wallet and
 * the set of previously-seen BT/Wi-Fi devices across app restarts so the
 * scanner can tell new devices from ones you've seen before.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("multitool", Context.MODE_PRIVATE)

    // ---- NFC wallet ----
    fun saveCard(card: ScannedCard) {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        arr.put(JSONObject().apply {
            put("uid", card.uid)
            put("tech", JSONArray(card.techList))
            put("ndef", card.ndefText ?: "")
            put("size", card.maxSizeBytes)
            put("at", card.scannedAt)
        })
        prefs.edit().putString("cards", arr.toString()).apply()
    }

    fun loadCards(): List<ScannedCard> {
        val arr = JSONArray(prefs.getString("cards", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val techs = o.getJSONArray("tech").let { t -> (0 until t.length()).map { t.getString(it) } }
            ScannedCard(o.getString("uid"), techs,
                o.getString("ndef").ifBlank { null }, o.getInt("size"), o.getLong("at"))
        }
    }

    // ---- Seen devices ----
    fun saveDevices(devices: List<SeenDevice>) {
        val arr = JSONArray()
        devices.forEach { d ->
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
