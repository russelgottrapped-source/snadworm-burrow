package com.example.multitool

import android.content.Context
import com.example.multitool.scan.KnownDevice
import com.example.multitool.scan.Room
import org.json.JSONArray
import org.json.JSONObject

/** Saved room maps, kept on this phone. Room names are unique. */
class RoomStore(context: Context) {
    private val prefs = context.getSharedPreferences("rooms", Context.MODE_PRIVATE)

    var lastOpened: String?
        get() = prefs.getString("last", null)
        set(v) = prefs.edit().putString("last", v).apply()

    fun all(): List<Room> {
        val json = runCatching { JSONArray(prefs.getString("rooms", "[]")) }.getOrNull() ?: return emptyList()
        // One damaged entry shouldn't lose the rest.
        return (0 until json.length()).mapNotNull { i -> runCatching { read(json.getJSONObject(i)) }.getOrNull() }
    }

    fun save(room: Room) = write(all().filter { it.name != room.name } + room)

    fun delete(name: String) = write(all().filter { it.name != name })

    private fun write(rooms: List<Room>) {
        val json = JSONArray()
        rooms.forEach { r ->
            val devices = JSONArray()
            r.devices.forEach { d ->
                devices.put(JSONObject().put("id", d.id).put("label", d.label).put("wifi", d.wifi)
                    .putOpt("x", d.x).putOpt("y", d.y).put("radius", d.radius)
                    .put("near", d.near).put("fixed", d.fixed))
            }
            json.put(JSONObject().put("name", r.name).put("width", r.width).put("length", r.length)
                .putOpt("front", r.frontHeading).put("devices", devices))
        }
        prefs.edit().putString("rooms", json.toString()).apply()
    }

    private fun read(o: JSONObject): Room {
        val d = o.getJSONArray("devices")
        return Room(
            o.getString("name"), o.getDouble("width"), o.getDouble("length"),
            (0 until d.length()).map { i ->
                d.getJSONObject(i).let {
                    KnownDevice(it.getString("id"), it.getString("label"), it.getBoolean("wifi"),
                        it.doubleOrNull("x"), it.doubleOrNull("y"), it.getDouble("radius"),
                        it.getDouble("near"), it.getBoolean("fixed"))
                }
            }, o.doubleOrNull("front")
        )
    }

    private fun JSONObject.doubleOrNull(key: String) = if (has(key)) getDouble(key) else null
}
