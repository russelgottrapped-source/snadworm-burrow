package com.example.multitool.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.example.multitool.R
import com.example.multitool.scan.Anchor
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.Estimate
import com.example.multitool.scan.Heading
import com.example.multitool.scan.Pointer
import com.example.multitool.scan.PositionEstimator
import com.example.multitool.scan.Reading
import com.example.multitool.scan.SeenDevice
import com.example.multitool.scan.whyCantSearch
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Walking finder for a lost Bluetooth device: take signal readings from several spots in
 * a room and see the area it is probably in, narrowing as you walk closer.
 *
 * GPS is too coarse indoors, so the phone learns where it is from fixed Bluetooth or
 * Wi-Fi devices you tag once; you can always tap your spot instead. Tagged devices are
 * saved with the room. Readings of the lost device are never saved.
 */
class FinderActivity : AppCompatActivity(), DeviceScanner.Listener {

    private lateinit var scanner: DeviceScanner
    private lateinit var map: RoomMapView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var take: MaterialButton
    private lateinit var compass: CompassView
    private lateinit var heading: HeadingSensor
    private var frontHeading: Double? = null       // phone heading when facing the room's front
    private var pointer: Pointer? = null
    private lateinit var undo: MaterialButton

    private val handler = Handler(Looper.getMainLooper())
    private var targetId = ""
    private var roomW = 60.0
    private var roomL = 120.0
    private var you: Pair<Double, Double>? = null      // tapped by the user; beats the guess
    private var youSinceMs = 0L
    private var guess: Estimate? = null                // from tagged devices
    private val anchors = mutableListOf<Anchor>()

    private class Heard(val label: String, val wifi: Boolean, var rssi: Double, var atMs: Long)
    private val heard = HashMap<String, Heard>()
    private var lastWifiPokeMs = 0L
    private val readings = mutableListOf<Reading>()
    private var estimate: Estimate? = null

    private var sampling = false
    private var sampleSpot: Pair<Double, Double>? = null
    private val samples = mutableListOf<Int>()
    private var lastHeardMs = 0L
    private var lastRearmMs = 0L

    private val finishSampling = Runnable { endReading() }
    private val ticker = object : Runnable {
        override fun run() { tick(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_finder)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val black = ContextCompat.getColor(this, R.color.bg_black)
        window.statusBarColor = black
        window.navigationBarColor = black
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        targetId = intent.getStringExtra(LocateActivity.EXTRA_ID).orEmpty()
        findViewById<TextView>(R.id.finderTarget).text =
            intent.getStringExtra(LocateActivity.EXTRA_LABEL) ?: "Selected device"
        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.finderToolbar)
            .setNavigationOnClickListener { finish() }

        map = findViewById(R.id.roomMap)
        status = findViewById(R.id.finderStatus)
        detail = findViewById(R.id.finderDetail)
        take = findViewById(R.id.btnTake)
        undo = findViewById(R.id.btnUndo)
        compass = findViewById(R.id.compass)
        heading = HeadingSensor(this) { showArrow() }
        compass.setOnClickListener { frontDialog() }

        val prefs = getSharedPreferences("finder", MODE_PRIVATE)
        roomW = prefs.getFloat("width", 60f).toDouble()
        roomL = prefs.getFloat("length", 120f).toDouble()
        map.setRoom(roomW, roomL)
        loadAnchors()
        map.onStand = { x, y ->
            you = x to y
            youSinceMs = SystemClock.elapsedRealtime()
            render()
        }

        take.setOnClickListener { startReading() }
        undo.setOnClickListener {
            readings.removeLastOrNull()
            recompute()
        }
        findViewById<MaterialButton>(R.id.btnRoom).setOnClickListener { if (!sampling) roomDialog() }

        findViewById<MaterialButton>(R.id.btnTag).setOnClickListener { if (!sampling) tagDialog() }

        scanner = DeviceScanner(this).also { it.setListener(this) }
        render()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
        heading.start()
    }

    override fun onPause() {
        super.onPause()
        heading.stop()
        if (heading.relative) frontHeading = null
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(finishSampling)
        if (sampling) {          // an interrupted reading would be half-measured: drop it
            sampling = false
            samples.clear()
        }
        scanner.stopBle()
        scanner.stopWifi()
        render()
    }

    override fun onUpdate(device: SeenDevice) {
        val rssi = device.rssi
        runOnUiThread {
            val now = SystemClock.elapsedRealtime()
            if (device.id == targetId) {
                lastHeardMs = now
                if (sampling) samples.add(rssi)
            } else {
                val wifi = device.kind == SeenDevice.Kind.WIFI
                val h = heard[device.id]
                // Smooth Bluetooth, which streams. Wi-Fi arrives every 30 s, so use it as is.
                if (h == null || wifi || now - h.atMs > BLE_FRESH_MS)
                    heard[device.id] = Heard(device.label, wifi, rssi.toDouble(), now)
                else { h.rssi += 0.3 * (rssi - h.rssi); h.atMs = now }
            }
        }
    }

    /** Keep the scan alive, and say so when the device can't be heard. */
    private fun tick() {
        if (whyCantSearch(SeenDevice.Kind.BLE) != null) {
            scanner.stopBle()
        } else {
            scanner.startBle(lowLatency = true)   // does nothing if already running
            val now = SystemClock.elapsedRealtime()
            if (whyCantSearch(SeenDevice.Kind.WIFI) == null) {
                scanner.startWifi()
                if (now - lastWifiPokeMs > 31_000) {      // Android allows 4 scans per 2 minutes
                    lastWifiPokeMs = now
                    scanner.pokeWifi()
                }
            }
            if (lastRearmMs == 0L) lastRearmMs = now
            // Android can silently throttle a scan; restart it, but rarely enough not to cause that.
            if (!sampling && now - lastHeardMs > 15_000 && now - lastRearmMs > 25_000) {
                lastRearmMs = now
                scanner.stopBle()
                scanner.startBle(lowLatency = true)
            }
        }
        if (!sampling) {
            guess = PositionEstimator.locateSelf(anchors, freshSignals(), roomW, roomL)
            render()
        }
    }

    private fun freshSignals(): Map<String, Double> {
        val now = SystemClock.elapsedRealtime()
        return heard.filterValues { now - it.atMs < if (it.wifi) WIFI_FRESH_MS else BLE_FRESH_MS }
            .mapValues { it.value.rssi }
    }

    /** Where the user is: their tap, else the tagged-device estimate if it's good enough. */
    private fun spot(): Pair<Double, Double>? =
        you ?: guess?.takeIf { it.radius <= MAX_GUESS_RADIUS_M }?.let { it.x to it.y }

    private fun startReading() {
        val here = spot()
        if (sampling || here == null || whyCantSearch(SeenDevice.Kind.BLE) != null) return
        sampling = true
        sampleSpot = here
        samples.clear()
        render()
        handler.postDelayed(finishSampling, SAMPLE_MS)
    }

    private fun endReading() {
        sampling = false
        val spot = sampleSpot
        if (spot == null || samples.size < MIN_SAMPLES) {
            render()
            detail.text = "Too little signal here to use. Hold still and try again, or try another spot."
            handler.removeCallbacks(ticker)            // leave that message up long enough to read
            handler.postDelayed(ticker, 4000)
            return
        }
        // Median: one reflected spike shouldn't move the result.
        readings.add(Reading(spot.first, spot.second, samples.sorted()[samples.size / 2].toDouble()))
        you = null          // they'll move next; an old tap must not label the next reading
        recompute()
    }

    private fun recompute() {
        estimate = PositionEstimator.estimate(readings, roomW, roomL)
        render()
    }

    private fun render() {
        map.isEnabled = !sampling
        map.show(if (sampling) sampleSpot else you, guess, anchors.toList(), readings.toList(), estimate)
        val blocked = whyCantSearch(SeenDevice.Kind.BLE)
        take.isEnabled = !sampling && spot() != null && blocked == null
        undo.isEnabled = !sampling && readings.isNotEmpty()
        take.text = if (sampling) "Hold still…" else "Take reading here"

        val e = estimate
        val here = spot() ?: readings.lastOrNull()?.let { it.x to it.y }
        pointer = if (e == null || here == null) null else Pointer.from(
            here.first, here.second,
            if (you == null && spot() != null) guess?.radius ?: 0.0 else 0.0, e
        )
        showArrow()
        when {
            blocked != null -> say(blocked, R.color.warn)
            sampling -> say("Measuring…", R.color.accent)
            pointer != null -> say(distanceText(pointer!!), R.color.accent)
            else -> say("${readings.size} of ${PositionEstimator.MIN_READINGS} readings", R.color.warn)
        }
        detail.text = when {
            blocked != null -> ""
            sampling -> "Stay where you are for 5 seconds."
            spot() == null -> when {
                anchors.size < PositionEstimator.MIN_READINGS ->
                    "Tap the map where you're standing. Tag 3 fixed devices and it can do this for you."
                else -> "Not sure where you are. Pause for 30 seconds, or tap your spot on the map."
            }
            !heardRecently() -> "Can't hear the device right now. Move, or go back and pick it again."
            e == null && readings.size >= PositionEstimator.MIN_READINGS ->
                "Those spots are too close together. Move at least a few steps and measure again."
            e == null -> "Measure from spread-out spots, not in one straight line."
            e.radius > 8 -> if (anchors.size >= PositionEstimator.MIN_READINGS)
                "Walk toward the cross, pause, check your dot and measure again."
            else "Walk toward the cross, tap your new spot and measure again."
            else -> "Close. Take a few more readings around the cross, then look."
        }
    }

    private fun distanceText(p: Pointer): String {
        val far = p.farM.roundToInt().coerceAtLeast(1)
        val near = p.nearM.roundToInt()
        return if (near < 1) "Within about $far m" else "About $near to $far m away"
    }

    /** Runs on every heading change, so it only touches the arrow and its caption. */
    private fun showArrow() {
        val caption = findViewById<TextView>(R.id.compassText)
        val p = pointer
        val now = heading.degrees
        val front = frontHeading
        val angle = if (p?.bearing != null && now != null && front != null)
            p.bearing - (now - front) else null
        compass.point(angle, p?.spread ?: 0.0, stale = spot() == null)
        val words = when {
            !heading.available -> "No compass on this phone. Use the map."
            front == null -> "Tap the circle to set up the arrow"
            p == null -> "Arrow needs 3 readings"
            p.bearing == null -> "You may be close, so there's no clear direction"
            angle == null -> "Waiting for the compass"
            spot() == null -> "From your last reading. Update your spot"
            heading.needsCalibration -> "Compass unsure. Move the phone in a figure 8"
            else -> Heading.words(angle)
        }
        if (caption.text.toString() != words) caption.text = words
    }

    private fun frontDialog() {
        if (!heading.available) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Set up the arrow")
            .setMessage("Face the front of the room, which is the top of the map. Point the top of the phone that way, then tap Set.")
            .setPositiveButton("Set") { _, _ ->
                frontHeading = heading.degrees
                showArrow()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun heardRecently() =
        lastHeardMs != 0L && SystemClock.elapsedRealtime() - lastHeardMs < 10_000

    private fun say(text: String, color: Int) {
        status.text = text
        status.setTextColor(ContextCompat.getColor(this, color))
    }

    /** Tag a fixed device the user is standing next to, at the spot they tapped. */
    private fun tagDialog() {
        val here = you
        val builder = MaterialAlertDialogBuilder(this).setTitle("Tag a fixed device")
        if (anchors.isNotEmpty()) builder.setNeutralButton("Clear tags") { _, _ ->
            anchors.clear()
            saveAnchors()
            guess = null
            render()
        }
        // Only signals measured since they tapped: older ones came from somewhere else.
        val near = heard.entries
            .filter { e -> here != null && e.value.atMs > youSinceMs && anchors.none { it.id == e.key } }
            .sortedByDescending { it.value.rssi }
            .take(8)
        if (here == null || near.isEmpty()) {
            builder.setMessage(
                if (here == null)
                    "Stand next to something that stays put, like a router, TV or speaker. " +
                        "Tap your spot on the map, then tap Tag again."
                else "Nothing heard at this spot yet. Wait here and tap Tag again. Wi-Fi can take 30 seconds."
            ).setPositiveButton("OK", null).show()
            return
        }
        val names = near.map { (id, h) ->
            val name = if (h.label.startsWith("(")) "Unnamed …${id.takeLast(5)}" else h.label
            "$name · ${if (h.wifi) "Wi-Fi" else "Bluetooth"}"
        }
        builder.setTitle("Which one are you next to? Strongest first")
            .setItems(names.toTypedArray()) { _, i ->
                val (id, h) = near[i]
                anchors.add(Anchor(id, names[i].substringBeforeLast(" · "), h.wifi, here.first, here.second, h.rssi))
                saveAnchors()
                you = null
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveAnchors() {
        val json = JSONArray()
        anchors.forEach {
            json.put(JSONObject().put("id", it.id).put("label", it.label).put("wifi", it.wifi)
                .put("x", it.x).put("y", it.y).put("near", it.near))
        }
        getSharedPreferences("finder", MODE_PRIVATE).edit().putString("anchors", json.toString()).apply()
    }

    private fun loadAnchors() {
        val saved = getSharedPreferences("finder", MODE_PRIVATE).getString("anchors", null) ?: return
        runCatching {
            val json = JSONArray(saved)
            for (i in 0 until json.length()) json.getJSONObject(i).let {
                anchors.add(Anchor(it.getString("id"), it.getString("label"), it.getBoolean("wifi"),
                    it.getDouble("x"), it.getDouble("y"), it.getDouble("near")))
            }
        }
    }

    private fun roomDialog() {
        fun field(hint: String, value: Double) = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            this.hint = hint
            contentDescription = hint
            setText(value.roundToInt().toString())
        }
        val length = field("Front to back, metres", roomL)
        val width = field("Side to side, metres", roomW)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(context).apply { text = "Front to back (metres)" })
            addView(length)
            addView(TextView(context).apply { text = "Side to side (metres)" })
            addView(width)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Room size")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        // Set here, not in the builder, so a bad number keeps the dialog open.
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val l = length.text.toString().toIntOrNull()
            val w = width.text.toString().toIntOrNull()
            if (l == null || l !in ROOM_M) { length.error = "Enter 3 to 300"; return@setOnClickListener }
            if (w == null || w !in ROOM_M) { width.error = "Enter 3 to 300"; return@setOnClickListener }
            if (l.toDouble() != roomL || w.toDouble() != roomW) {
                roomL = l.toDouble()
                roomW = w.toDouble()
                getSharedPreferences("finder", MODE_PRIVATE).edit()
                    .putFloat("length", l.toFloat()).putFloat("width", w.toFloat()).apply()
                map.setRoom(roomW, roomL)
                you = null               // old spots don't mean anything in a different room
                readings.clear()
                anchors.clear()
                saveAnchors()
                guess = null
                frontHeading = null
                recompute()
            }
            dialog.dismiss()
        }
    }

    private companion object {
        const val SAMPLE_MS = 5_000L
        const val MIN_SAMPLES = 3
        const val BLE_FRESH_MS = 6_000L
        const val WIFI_FRESH_MS = 35_000L
        const val MAX_GUESS_RADIUS_M = 15.0
        val ROOM_M = 3..300
    }
}
