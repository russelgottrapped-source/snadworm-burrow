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
    private var searchStartMs = 0L
    private var lastRearmMs = 0L

    private lateinit var proximity: TextView
    private lateinit var rssiText: TextView
    private lateinit var trend: TextView
    private lateinit var meter: ProgressBar
    private lateinit var sparkline: Sparkline

    private val handler = Handler(Looper.getMainLooper())

    private val wifiPoke = object : Runnable {
        override fun run() {
            if (targetKind == SeenDevice.Kind.WIFI) scanner.pokeWifi()
            handler.postDelayed(this, 30_000)   // stay within Android's 4-scans/2-min limit
        }
    }

    /** Ticks once a second to age-out stale readings and surface "can't search". */
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 1000)
        }
    }

    // Wi-Fi scans get throttled/refused by Android, so allow for a couple of
    // missed refreshes (~100s) before declaring a network lost. BLE streams, so 6s.
    private val staleMs get() = if (targetKind == SeenDevice.Kind.WIFI) 100_000L else 6_000L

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
        findViewById<TextView>(R.id.target).text = label
        if (targetKind == SeenDevice.Kind.WIFI) {
            findViewById<TextView>(R.id.note).apply {
                visibility = android.view.View.VISIBLE
                text = "Wi-Fi refreshes about every 30s — pause at each spot."
            }
        }
        proximity = findViewById(R.id.proximity)
        rssiText = findViewById(R.id.rssi)
        trend = findViewById(R.id.trend)
        meter = findViewById(R.id.meter)
        sparkline = findViewById(R.id.sparkline)

        scanner = DeviceScanner(this).also { it.setListener(this) }
    }

    override fun onResume() {
        super.onResume()
        searchStartMs = System.currentTimeMillis()
        sparkline.clear()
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
        val first = !haveReading
        val prev = smoothed
        smoothed = if (first) rssi.toFloat() else smoothed + 0.4f * (rssi - smoothed)
        haveReading = true
        lastUpdateMs = System.currentTimeMillis()

        meter.progress = (((smoothed + 100f) / 70f) * 100f).roundToInt().coerceIn(0, 100)
        sparkline.push(smoothed)
        say(strengthLabel(smoothed), R.color.accent)   // live signal — green
        rssiText.text = "${signalBars(smoothed)} · just now"
        trend.text = if (first) "" else when {   // no trend until there's something to compare
            smoothed - prev > 1.5f -> "↑ warmer"
            prev - smoothed > 1.5f -> "↓ colder"
            else -> "· steady"
        }
    }

    /** Age-out and precondition messaging; also self-heals the scan. */
    private fun tick() {
        sparkline.invalidate()   // keep the time-based line scrolling even with no new reading
        val reason = whyCantSearch()
        if (reason != null) {
            scanner.stopBle()   // clear any stale scan so it restarts cleanly once fixed
            say(reason, R.color.warn)   // a precondition to fix, not a lost signal
            rssiText.text = ""
            trend.text = ""
            meter.progress = 0
            return
        }
        // Can search — (re)start scans. Idempotent, so this picks up the moment
        // Bluetooth/Location is switched back on.
        scanner.startBle(lowLatency = true)
        scanner.startWifi()
        if (!haveReading) {
            val waited = System.currentTimeMillis() - searchStartMs
            when {
                // In a tracker finder a false "all-clear" is dangerous, so only call it "not
                // found" after a long sustained silence — and keep it amber while we're still
                // re-arming a possibly-throttled scan, not a confident red.
                targetKind != SeenDevice.Kind.WIFI && waited > 60_000 -> {
                    say("Not found nearby", R.color.warn)
                    rssiText.text = "no signal yet — move around, or it may be out of range/off"
                    maybeRearm()   // keep retrying: a throttled BLE scan won't restart on its own
                    return
                }
                targetKind != SeenDevice.Kind.WIFI && waited > 20_000 -> {
                    say("Still searching…", R.color.warn)
                    rssiText.text = "Bluetooth may be busy — retrying"
                    maybeRearm()
                    return
                }
                targetKind == SeenDevice.Kind.WIFI && waited > 8_000 ->
                    say("Waiting for a Wi-Fi scan…", R.color.warn)
                else -> say("Searching…", R.color.warn)
            }
            rssiText.text = ""
            return
        }
        val age = (System.currentTimeMillis() - lastUpdateMs) / 1000
        if (System.currentTimeMillis() - lastUpdateMs > staleMs) {
            say("Signal lost", R.color.danger)   // had it, lost it — red
            trend.text = ""
            meter.progress = 0
            rssiText.text = "last seen ${age}s ago"
            maybeRearm()   // re-arm in case Android quietly throttled the scan, not the tag leaving
        } else {
            rssiText.text = "${signalBars(smoothed)} · ${age}s ago"
        }
    }

    /** A BLE scan that Android silently throttled (too many start/stops in 30s) won't recover
     *  from an idempotent startBle — force a fresh scan, but at most once per 25s so we don't
     *  trip the throttle ourselves. */
    private fun maybeRearm() {
        if (targetKind != SeenDevice.Kind.BLE) return
        val now = System.currentTimeMillis()
        if (now - lastRearmMs < 25_000) return
        lastRearmMs = now
        scanner.stopBle(); scanner.startBle(lowLatency = true)
    }

    /** Set the big proximity line with a colour that matches its meaning. */
    private fun say(text: String, colorRes: Int) {
        proximity.text = text
        proximity.setTextColor(androidx.core.content.ContextCompat.getColor(this, colorRes))
    }

    private fun strengthLabel(rssi: Float): String = when {
        rssi >= -55 -> "Very strong"
        rssi >= -70 -> "Strong"
        rssi >= -85 -> "Medium"
        else -> "Faint"
    }

    /** Plain signal bars instead of raw dBm, to match the device list. */
    private fun signalBars(rssi: Float): String = when {
        rssi >= -55 -> "●●●● strong"
        rssi >= -70 -> "●●●○ good"
        rssi >= -85 -> "●●○○ weak"
        else -> "●○○○ far"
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
        if (targetKind == SeenDevice.Kind.WIFI) {
            val wm = applicationContext.getSystemService(android.content.Context.WIFI_SERVICE)
                    as? android.net.wifi.WifiManager
            if (wm?.isWifiEnabled != true) return "Turn Wi-Fi on to search"
        }
        val lm = getSystemService(android.content.Context.LOCATION_SERVICE)
                as? android.location.LocationManager
        val locOn = lm != null && (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER))
        if (!locOn) return "Turn Location on to search"
        return null
    }

    private fun styleStatusBar() {
        val black = androidx.core.content.ContextCompat.getColor(this, R.color.bg_black)
        window.statusBarColor = black
        window.navigationBarColor = black
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = false
    }
}
