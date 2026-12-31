package com.example.multitool.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.multitool.R
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.SeenDevice
import kotlin.math.roundToInt

/**
 * "Find the hidden device" proximity locator. Pick a device from the scan list
 * and this shows a live hotter/colder meter from its Bluetooth/Wi-Fi signal
 * strength (RSSI), so you can walk toward it to physically locate it — e.g. a
 * hidden tracker or phone near you.
 *
 * It only reads the live signal of a device you chose; it keeps no history and
 * tracks nobody's movements. RSSI is coarse (reflections, 2.4 GHz interference),
 * so it narrows down an area rather than pinpointing.
 */
class LocateActivity : AppCompatActivity(), DeviceScanner.Listener {

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_LABEL = "label"
        const val EXTRA_KIND = "kind"
    }

    private lateinit var scanner: DeviceScanner
    private var targetId = ""
    private var targetKind = SeenDevice.Kind.BLE

    private var smoothed = -100f
    private var haveReading = false

    private lateinit var proximity: TextView
    private lateinit var rssiText: TextView
    private lateinit var trend: TextView
    private lateinit var meter: ProgressBar

    private val handler = Handler(Looper.getMainLooper())
    private val wifiPoke = object : Runnable {
        override fun run() {
            if (targetKind == SeenDevice.Kind.WIFI) scanner.pokeWifi()
            handler.postDelayed(this, 4000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_locate)
        targetId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val label = intent.getStringExtra(EXTRA_LABEL) ?: targetId
        targetKind = runCatching {
            SeenDevice.Kind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: "BLE")
        }.getOrDefault(SeenDevice.Kind.BLE)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }
        findViewById<TextView>(R.id.target).text = label
        proximity = findViewById(R.id.proximity)
        rssiText = findViewById(R.id.rssi)
        trend = findViewById(R.id.trend)
        meter = findViewById(R.id.meter)

        scanner = DeviceScanner(this).also { it.setListener(this) }
    }

    override fun onResume() {
        super.onResume()
        scanner.startBle(lowLatency = true)
        scanner.startWifi()
        handler.postDelayed(wifiPoke, 2000)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(wifiPoke)
        scanner.stopBle(); scanner.stopWifi()
    }

    override fun onUpdate(device: SeenDevice) {
        if (device.id != targetId) return
        runOnUiThread { update(device.rssi) }
    }

    private fun update(rssi: Int) {
        val prev = smoothed
        // Exponential moving average to steady the jittery readings.
        smoothed = if (!haveReading) rssi.toFloat() else smoothed + 0.4f * (rssi - smoothed)

        rssiText.text = "$rssi dBm"
        val pct = (((rssi + 100f) / 70f) * 100f).roundToInt().coerceIn(0, 100)
        meter.progress = pct
        proximity.text = when {
            rssi >= -55 -> "Very close"
            rssi >= -70 -> "Close"
            rssi >= -85 -> "Nearby"
            else -> "Faint"
        }
        if (haveReading) {
            trend.text = when {
                smoothed - prev > 1.5f -> "↑ warmer"
                prev - smoothed > 1.5f -> "↓ colder"
                else -> "· steady"
            }
        }
        haveReading = true
    }
}
