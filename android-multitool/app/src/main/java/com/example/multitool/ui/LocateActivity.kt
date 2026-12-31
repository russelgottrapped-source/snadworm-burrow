package com.example.multitool.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.multitool.R
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.SeenDevice
import kotlin.math.roundToInt

/**
 * "Find the hidden device" proximity locator. Pick a device from the scan list
 * and this shows a live signal-strength meter from its Bluetooth/Wi-Fi RSSI, so
 * you can walk toward it to physically locate it — e.g. a hidden tracker near you.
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
    private var lastUpdateMs = 0L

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

    /** Ticks once a second to age-out stale readings and surface "can't search". */
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 1000)
        }
    }

    private val staleMs get() = if (targetKind == SeenDevice.Kind.WIFI) 45_000L else 6_000L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_locate)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        styleStatusBar()

        targetId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val label = intent.getStringExtra(EXTRA_LABEL) ?: targetId
        targetKind = runCatching {
            SeenDevice.Kind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: "BLE")
        }.getOrDefault(SeenDevice.Kind.BLE)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }
        findViewById<TextView>(R.id.target).text =
            if (targetKind == SeenDevice.Kind.WIFI) "$label  (Wi-Fi — refreshes ~30s)" else label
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
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(wifiPoke)
        handler.removeCallbacks(ticker)
        scanner.stopBle(); scanner.stopWifi()
    }

    override fun onUpdate(device: SeenDevice) {
        if (device.id != targetId) return
        runOnUiThread { update(device.rssi) }
    }

    private fun update(rssi: Int) {
        val prev = smoothed
        smoothed = if (!haveReading) rssi.toFloat() else smoothed + 0.4f * (rssi - smoothed)
        haveReading = true
        lastUpdateMs = System.currentTimeMillis()

        meter.progress = (((smoothed + 100f) / 70f) * 100f).roundToInt().coerceIn(0, 100)
        proximity.text = strengthLabel(smoothed)
        trend.text = when {
            smoothed - prev > 1.5f -> "↑ warmer"
            prev - smoothed > 1.5f -> "↓ colder"
            else -> "· steady"
        }
    }

    /** Age-out and precondition messaging. */
    private fun tick() {
        // Can we even search?
        val reason = whyCantSearch()
        if (reason != null) {
            proximity.text = reason
            rssiText.text = ""
            trend.text = ""
            meter.progress = 0
            return
        }
        if (!haveReading) {
            proximity.text = "Searching…"
            rssiText.text = ""
            return
        }
        val age = (System.currentTimeMillis() - lastUpdateMs) / 1000
        if (System.currentTimeMillis() - lastUpdateMs > staleMs) {
            proximity.text = "Signal lost"
            trend.text = ""
            meter.progress = 0
            rssiText.text = "last seen ${age}s ago"
        } else {
            rssiText.text = "${smoothed.roundToInt()} dBm · ${age}s ago"
        }
    }

    private fun strengthLabel(rssi: Float): String = when {
        rssi >= -55 -> "Very strong"
        rssi >= -70 -> "Strong"
        rssi >= -85 -> "Medium"
        else -> "Faint"
    }

    private fun whyCantSearch(): String? {
        if (targetKind == SeenDevice.Kind.BLE) {
            val mgr = getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager
            if (mgr?.adapter?.isEnabled != true) return "Turn Bluetooth on to search"
            val perm = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
                android.Manifest.permission.BLUETOOTH_SCAN else android.Manifest.permission.ACCESS_FINE_LOCATION
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return "Grant the nearby-devices permission"
        }
        val lm = getSystemService(android.content.Context.LOCATION_SERVICE)
                as? android.location.LocationManager
        val locOn = lm != null && (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER))
        if (!locOn) return "Turn Location on to search"
        return null
    }

    private fun styleStatusBar() {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, tv, true)
        window.statusBarColor = tv.data
        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = !night
    }
}
