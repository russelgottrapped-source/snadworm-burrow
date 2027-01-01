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
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.Estimate
import com.example.multitool.scan.PositionEstimator
import com.example.multitool.scan.Reading
import com.example.multitool.scan.SeenDevice
import com.example.multitool.scan.whyCantSearch
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.roundToInt

/**
 * Walking finder: take Bluetooth signal readings from several spots in a room and see
 * the area the chosen device is probably in, narrowing as you walk closer.
 *
 * The phone can't know its own position indoors, so you tap where you're standing.
 * Readings live only in memory and are gone when this screen closes.
 */
class FinderActivity : AppCompatActivity(), DeviceScanner.Listener {

    private lateinit var scanner: DeviceScanner
    private lateinit var map: RoomMapView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var take: MaterialButton
    private lateinit var undo: MaterialButton

    private val handler = Handler(Looper.getMainLooper())
    private var targetId = ""
    private var roomW = 60.0
    private var roomL = 120.0
    private var you: Pair<Double, Double>? = null
    private val readings = mutableListOf<Reading>()
    private var estimate: Estimate? = null

    private var sampling = false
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

        val prefs = getSharedPreferences("finder", MODE_PRIVATE)
        roomW = prefs.getFloat("width", 60f).toDouble()
        roomL = prefs.getFloat("length", 120f).toDouble()
        map.setRoom(roomW, roomL)
        map.onStand = { x, y -> you = x to y; render() }

        take.setOnClickListener { startReading() }
        undo.setOnClickListener {
            readings.removeLastOrNull()
            recompute()
        }
        findViewById<MaterialButton>(R.id.btnRoom).setOnClickListener { if (!sampling) roomDialog() }

        scanner = DeviceScanner(this).also { it.setListener(this) }
        render()
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(finishSampling)
        if (sampling) {          // an interrupted reading would be half-measured: drop it
            sampling = false
            samples.clear()
        }
        scanner.stopBle()
        render()
    }

    override fun onUpdate(device: SeenDevice) {
        if (device.id != targetId) return
        val rssi = device.rssi
        runOnUiThread {
            lastHeardMs = SystemClock.elapsedRealtime()
            if (sampling) samples.add(rssi)
        }
    }

    /** Keep the scan alive, and say so when the device can't be heard. */
    private fun tick() {
        if (whyCantSearch(SeenDevice.Kind.BLE) != null) {
            scanner.stopBle()
        } else {
            scanner.startBle(lowLatency = true)   // does nothing if already running
            val now = SystemClock.elapsedRealtime()
            if (lastRearmMs == 0L) lastRearmMs = now
            // Android can silently throttle a scan; restart it, but rarely enough not to cause that.
            if (!sampling && now - lastHeardMs > 15_000 && now - lastRearmMs > 25_000) {
                lastRearmMs = now
                scanner.stopBle()
                scanner.startBle(lowLatency = true)
            }
        }
        if (!sampling) render()
    }

    private fun startReading() {
        if (sampling || you == null || whyCantSearch(SeenDevice.Kind.BLE) != null) return
        sampling = true
        samples.clear()
        render()
        handler.postDelayed(finishSampling, SAMPLE_MS)
    }

    private fun endReading() {
        sampling = false
        val spot = you
        if (spot == null || samples.size < MIN_SAMPLES) {
            render()
            detail.text = "Too little signal here to use. Hold still and try again, or try another spot."
            handler.removeCallbacks(ticker)            // leave that message up long enough to read
            handler.postDelayed(ticker, 4000)
            return
        }
        // Median: one reflected spike shouldn't move the result.
        readings.add(Reading(spot.first, spot.second, samples.sorted()[samples.size / 2].toDouble()))
        recompute()
    }

    private fun recompute() {
        estimate = PositionEstimator.estimate(readings, roomW, roomL)
        render()
    }

    private fun render() {
        map.isEnabled = !sampling
        map.show(you, readings.toList(), estimate)
        val blocked = whyCantSearch(SeenDevice.Kind.BLE)
        take.isEnabled = !sampling && you != null && blocked == null
        undo.isEnabled = !sampling && readings.isNotEmpty()
        take.text = if (sampling) "Hold still…" else "Take reading here"

        val e = estimate
        when {
            blocked != null -> say(blocked, R.color.warn)
            sampling -> say("Measuring…", R.color.accent)
            e != null -> say("Within about ${e.radius.roundToInt().coerceAtLeast(1)} m of the cross", R.color.accent)
            else -> say("${readings.size} of ${PositionEstimator.MIN_READINGS} readings", R.color.warn)
        }
        detail.text = when {
            blocked != null -> ""
            sampling -> "Stay where you are for 5 seconds."
            you == null -> "Tap the map where you're standing."
            !heardRecently() -> "Can't hear the device right now. Move, or go back and pick it again."
            e == null && readings.size >= PositionEstimator.MIN_READINGS ->
                "Those spots are too close together. Move at least a few steps and measure again."
            e == null -> "Measure from spread-out spots, not in one straight line."
            e.radius > 8 -> "Walk toward the cross, tap your new spot and measure again."
            else -> "Close. Take a few more readings around the cross, then look."
        }
    }

    private fun heardRecently() =
        lastHeardMs != 0L && SystemClock.elapsedRealtime() - lastHeardMs < 10_000

    private fun say(text: String, color: Int) {
        status.text = text
        status.setTextColor(ContextCompat.getColor(this, color))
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
                recompute()
            }
            dialog.dismiss()
        }
    }

    private companion object {
        const val SAMPLE_MS = 5_000L
        const val MIN_SAMPLES = 3
        val ROOM_M = 3..300
    }
}
