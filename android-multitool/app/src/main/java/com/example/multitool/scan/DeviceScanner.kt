package com.example.multitool.scan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Passive environment scanner. Listens for Bluetooth-LE advertisements and
 * Wi-Fi access points around the phone, remembers what it has seen before,
 * and flags anything new/unknown. This is awareness of your own surroundings
 * and network — it only reads broadcast beacons; it never connects to,
 * impersonates, or interferes with any device.
 */
data class SeenDevice(
    val kind: Kind,
    val id: String,           // BLE MAC or Wi-Fi BSSID
    var label: String,        // device/AP name if advertised (upgraded when a better one arrives)
    var rssi: Int,
    val firstSeen: Long,
    var lastSeen: Long,
    var isNew: Boolean
) {
    enum class Kind { BLE, WIFI }
}

class DeviceScanner(private val context: Context) {

    interface Listener {
        fun onUpdate(device: SeenDevice)
    }

    private val known = HashMap<String, SeenDevice>()
    private val knownNames = HashSet<String>()   // names seen before, to tame MAC randomization
    private val ignored = HashSet<String>()       // ids the user hid
    private val named = HashMap<String, String>() // user's own devices (allowlist): id -> name
    private var listener: Listener? = null

    fun seedNamed(m: Map<String, String>) { named.putAll(m) }
    fun setName(id: String, name: String) { if (name.isBlank()) named.remove(id) else named[id] = name }
    fun nameOf(id: String): String? = named[id]

    /** Replace the whole allowlist / ignore-set from storage — so a running watch can pick up
     *  a Name/Forget/Ignore/Restore the user just made, including removals. */
    fun resetNamed(m: Map<String, String>) { named.clear(); named.putAll(m) }
    fun resetIgnored(ids: Set<String>) { ignored.clear(); ignored.addAll(ids) }

    fun setListener(l: Listener) { listener = l }

    private fun meaningful(label: String) =
        label.isNotBlank() && label != "(unknown)" && label != "(hidden)"

    // Synthetic tracker-brand tags (from trackerBrand) are shared across many distinct
    // tags, so they must NOT act as a device's own name for MAC-rotation dedup — otherwise
    // the second AirTag/SmartTag of the same brand looks "already seen" and never alerts.
    private fun realName(label: String): String? =
        if (meaningful(label) && label !in BRAND_LABELS) label else null

    // How good a label is: a genuine advertised name beats a recognised brand tag, which beats
    // a placeholder. Used to UPGRADE (never downgrade) a saved label when a better one arrives —
    // e.g. an old build saved a Tile as "(unknown)"; once we recognise the brand, show it + ⚠.
    private fun labelRank(l: String) = when {
        meaningful(l) && l !in BRAND_LABELS -> 2
        l in BRAND_LABELS -> 1
        else -> 0
    }

    /** Seed the known-set from storage so previously-seen devices aren't flagged as new. */
    fun seedKnown(devices: List<SeenDevice>) {
        devices.forEach {
            // Don't let an older saved entry replace a fresher one we already hold.
            val ex = known[it.id]
            if (ex == null || it.lastSeen >= ex.lastSeen) known[it.id] = it.copy(isNew = false)
            realName(it.label)?.let { n -> knownNames.add(n) }
        }
    }

    fun seedIgnored(ids: Set<String>) { ignored.addAll(ids) }

    /** Hide a device from results and never alarm on it again. Kept in memory so
     *  an Undo can restore it immediately (snapshot filters out ignored ids). */
    fun ignore(id: String) { ignored.add(id) }

    fun isIgnored(id: String) = ignored.contains(id)

    fun unignore(id: String) { ignored.remove(id) }

    private fun record(kind: SeenDevice.Kind, id: String, label: String, rssi: Int) {
        if (ignored.contains(id)) return
        val now = System.currentTimeMillis()
        val real = realName(label)   // genuine advertised name, not a synthetic brand tag
        val existing = known[id]
        val dev = if (existing == null) {
            // Bluetooth only: if we've seen this exact name before, don't cry wolf —
            // phones rotate their BT address for privacy. For Wi-Fi a new BSSID is
            // always flagged, so a rogue AP reusing a known SSID still shows up.
            val isNew = when {
                named.containsKey(id) -> false                      // your own device, never "unknown"
                kind == SeenDevice.Kind.BLE -> !(real != null && knownNames.contains(real))
                else -> true
            }
            SeenDevice(kind, id, label, rssi, now, now, isNew).also { known[id] = it }
        } else {
            existing.rssi = rssi
            existing.lastSeen = now
            existing.isNew = false
            if (labelRank(label) > labelRank(existing.label)) existing.label = label
            existing
        }
        if (real != null && kind == SeenDevice.Kind.BLE) knownNames.add(real)
        listener?.onUpdate(dev)
    }

    // ---- BLE ----
    private var bleCallback: ScanCallback? = null

    /**
     * [filters] non-null (even empty) makes Android keep scanning while the screen is
     * off — unfiltered scans are paused when the screen sleeps. The background watch
     * passes tracker filters so it keeps working in a pocket.
     */
    @SuppressLint("MissingPermission") // caller must hold BLUETOOTH_SCAN / location
    fun startBle(lowLatency: Boolean = false, filters: List<android.bluetooth.le.ScanFilter>? = null) {
        if (bleCallback != null) return          // already scanning — don't leak a second scan
        if (!hasBlePermission()) return
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        if (mgr.adapter?.isEnabled != true) return
        val scanner = mgr.adapter?.bluetoothLeScanner ?: return
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val raw = result.scanRecord?.deviceName ?: result.device.name
                // Prefer the advertised name; else a recognised tracker brand; else unknown.
                val name = raw?.trim()?.ifBlank { null }
                    ?: trackerBrand(result.scanRecord) ?: "(unknown)"
                record(SeenDevice.Kind.BLE, result.device.address, name, result.rssi)
            }
        }
        bleCallback = cb
        val mode = if (lowLatency) android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY
                   else android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_POWER
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(mode).setReportDelay(0).build()
        scanner.startScan(filters, settings, cb)
    }

    /** Re-trigger a Wi-Fi scan so the locator's RSSI refreshes (Wi-Fi doesn't stream like BLE). */
    @SuppressLint("MissingPermission")
    fun pokeWifi() {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        @Suppress("DEPRECATION") wifi.startScan()
    }

    @SuppressLint("MissingPermission")
    fun stopBle() {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        bleCallback?.let { mgr.adapter?.bluetoothLeScanner?.stopScan(it) }
        bleCallback = null
    }

    // ---- Wi-Fi ----
    private var wifiReceiver: android.content.BroadcastReceiver? = null

    @SuppressLint("MissingPermission")
    fun startWifi() {
        if (wifiReceiver != null) return         // already scanning
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                // Only act on a genuinely fresh scan; a refused/throttled scan
                // re-broadcasts stale cached results (EXTRA_RESULTS_UPDATED=false).
                val fresh = i?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, true) ?: true
                if (!fresh) return
                runCatching {
                    wifi.scanResults.forEach { ap ->
                        val label = ap.SSID.ifBlank { "(hidden)" }
                        record(SeenDevice.Kind.WIFI, ap.BSSID, label, ap.level)
                    }
                }
            }
        }
        wifiReceiver = rx
        context.registerReceiver(rx, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        @Suppress("DEPRECATION")
        wifi.startScan()
    }

    fun stopWifi() {
        wifiReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        wifiReceiver = null
    }

    /** Recognise common tracker advertisements (same signatures AirGuard uses). */
    private fun trackerBrand(rec: android.bluetooth.le.ScanRecord?): String? {
        if (rec == null) return null
        rec.getManufacturerSpecificData(0x004C)?.let { d ->
            if (d.size >= 2 && d[0] == 0x12.toByte() && d[1] == 0x19.toByte()) return "Apple Find My"
        }
        rec.serviceData?.forEach { (uuid, data) ->
            val u = uuid.uuid.toString().lowercase()
            when {
                u.startsWith("0000fd5a") -> return "Samsung SmartTag"
                u.startsWith("0000feaa") && data.isNotEmpty() &&
                    (data[0].toInt() and 0xFE) == 0x40 -> return "Google Find My"
                u.startsWith("0000feed") -> return "Tile"
            }
        }
        return null
    }

    private fun hasBlePermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        return context.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun isScanning(): Boolean = bleCallback != null || wifiReceiver != null

    fun snapshot(): List<SeenDevice> =
        known.values.filter { it.id !in ignored }.sortedByDescending { it.rssi }

    companion object {
        // Labels produced by trackerBrand(); treated as brands, never as a device's own name.
        val BRAND_LABELS = setOf("Apple Find My", "Samsung SmartTag", "Tile", "Google Find My")
    }
}
