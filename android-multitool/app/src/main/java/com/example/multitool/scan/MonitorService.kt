package com.example.multitool.scan

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanFilter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.multitool.Store

/**
 * Optional background watch: keeps a BLE scan running in a foreground service
 * and raises a notification when a device it hasn't seen before (and that you
 * haven't ignored) shows up near you. This is the piece that turns a manual
 * scan into passive "monitoring" of your own surroundings. BLE only — Android
 * throttles background Wi-Fi scanning too hard to be useful here.
 */
class MonitorService : Service() {

    companion object {
        const val CHANNEL_ONGOING = "monitor_ongoing"
        const val CHANNEL_ALERTS = "monitor_alerts"
        const val ONGOING_ID = 1
        const val SUMMARY_ID = 2
        private const val STRONG_RSSI = -65          // physically very close
        private const val PERSIST_MS = 3 * 60_000L   // still around after a few minutes
        @Volatile var running = false
    }

    private lateinit var scanner: DeviceScanner
    private lateinit var store: Store
    private val unknownIds = HashSet<String>()   // distinct unknown devices seen this session
    private val promoted = HashSet<String>()     // ids we've already raised a single alert for
    private val follow = FollowDetector()
    private var loc: Location? = null            // freshest location (from our own updates)

    /** When Bluetooth or Location is toggled, restart the scan so it resumes once they return. */
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (running) restartScan() }
    }

    private val locListener = object : LocationListener {
        override fun onLocationChanged(l: Location) { loc = l }
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
        @Deprecated("deprecated API")
        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        scanner = DeviceScanner(this).also {
            it.seedKnown(store.loadDevices())
            it.seedIgnored(store.loadIgnored())
            it.seedNamed(store.loadNamed())
            it.setListener(object : DeviceScanner.Listener {
                override fun onUpdate(device: SeenDevice) { onSeen(device) }
            })
        }
        createChannels()
        runCatching {
            registerReceiver(stateReceiver, IntentFilter().apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
            })
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Declare location only when we actually hold it, so a user who granted
                // nearby-devices but not location still gets the BLE watch.
                var type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (hasFineLocation())
                    type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(ONGOING_ID, ongoingNotification(), type)
            } else {
                startForeground(ONGOING_ID, ongoingNotification())
            }
            // Filtered scan (common trackers) so Android keeps scanning with the screen off.
            scanner.startBle(filters = trackerFilters())
            startLocationUpdates()
            running = true
        } catch (t: Throwable) {
            // e.g. missing foreground-service permission — fail safe instead of crashing.
            running = false
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        scanner.stopBle()
        runCatching { (getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(locListener) }
        runCatching { unregisterReceiver(stateReceiver) }
        store.saveDevices(scanner.snapshot())
        super.onDestroy()
    }

    private fun restartScan() {
        scanner.stopBle()
        runCatching { scanner.startBle(filters = trackerFilters()) }
        startLocationUpdates()
    }

    /**
     * Filters for the actual tracker advertisements (signatures per AirGuard) — also
     * what lets the scan keep running with the screen off. Matched on service DATA
     * (not just the UUID), and Apple narrowed to Find My so ordinary iPhones/AirPods
     * don't trip it.
     */
    private fun trackerFilters(): List<ScanFilter> {
        fun uuid(s: String) = ParcelUuid.fromString(s)
        return listOf(
            // Apple Find My only: manufacturer 0x004C, data 0x12 0x19
            ScanFilter.Builder().setManufacturerData(0x004C,
                byteArrayOf(0x12, 0x19), byteArrayOf(0xFF.toByte(), 0xFF.toByte())).build(),
            // Samsung SmartTag: service FD5A, data 0x10 mask 0xF8
            ScanFilter.Builder().setServiceData(uuid("0000fd5a-0000-1000-8000-00805f9b34fb"),
                byteArrayOf(0x10), byteArrayOf(0xF8.toByte())).build(),
            // Google Find My Device: service FEAA, data 0x40 mask 0xFE (also matches 0x41)
            ScanFilter.Builder().setServiceData(uuid("0000feaa-0000-1000-8000-00805f9b34fb"),
                byteArrayOf(0x40), byteArrayOf(0xFE.toByte())).build(),
            // Tile: service FEED, data 0x02 0x00
            ScanFilter.Builder().setServiceData(uuid("0000feed-0000-1000-8000-00805f9b34fb"),
                byteArrayOf(0x02, 0x00)).build()
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!hasFineLocation()) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        runCatching { lm.removeUpdates(locListener) }   // avoid stacking listeners on restart
        runCatching {
            loc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val provider = if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                LocationManager.NETWORK_PROVIDER else LocationManager.GPS_PROVIDER
            lm.requestLocationUpdates(provider, 60_000L, 0f, locListener)
        }
    }

    /**
     * One quiet, updating summary for the running count of unknown devices (so a
     * phone cycling its Bluetooth address can't spam you), plus a single loud
     * alert only for a device that's physically close or sticks around a while.
     */
    private fun onSeen(device: SeenDevice) {
        if (!canNotify()) return
        if (device.isNew && unknownIds.add(device.id)) updateSummary()

        // Only an *unknown* device earns a loud alert — not your own/known gear.
        if (device.id !in unknownIds) return

        // Anti-stalking: flag an unknown device that keeps following you.
        val l = freshLoc()   // only a recent, decent-accuracy fix counts as a "place"
        if (follow.observe(device.id, System.currentTimeMillis(), l?.latitude, l?.longitude))
            alertFollow(device)

        val strong = device.rssi >= STRONG_RSSI
        val persists = System.currentTimeMillis() - device.firstSeen >= PERSIST_MS
        if ((strong || persists) && promoted.add(device.id)) alertOne(device)
    }

    /** The current location only if it's recent (<2 min) and reasonably accurate; else null,
     *  so a stale fix left over from somewhere else can't manufacture a false "2 places". */
    private fun freshLoc(): Location? {
        val l = loc ?: return null
        val ageOk = System.currentTimeMillis() - l.time < 2 * 60_000L
        val accOk = !l.hasAccuracy() || l.accuracy <= 100f
        return if (ageOk && accOk) l else null
    }

    private fun alertFollow(device: SeenDevice) {
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Possible tracker following you")
            .setContentText("${device.label} · ${follow.reason(device.id)}. Tap to review.")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(this).notify(("follow" + device.id).hashCode(), n)
    }

    private fun updateSummary() {
        val n = unknownIds.size
        val note = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(if (n == 1) "1 unknown device nearby" else "$n unknown devices nearby")
            .setContentText("Open the app to review them.")
            .setOnlyAlertOnce(true)   // update silently after the first
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        NotificationManagerCompat.from(this).notify(SUMMARY_ID, note)
    }

    private fun alertOne(device: SeenDevice) {
        val why = if (device.rssi >= STRONG_RSSI) "very close" else "nearby for a while"
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Unknown device $why")
            .setContentText("${device.label} · ${device.id} · ${device.rssi} dBm")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(this).notify(device.id.hashCode(), n)
    }

    private fun ongoingNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Watching for trackers")
            .setContentText("Scanning for nearby trackers, even with the screen off.")
            .setOngoing(true)
            .build()

    private fun hasFineLocation(): Boolean =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun canNotify(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ONGOING, "Monitoring", NotificationManager.IMPORTANCE_LOW)
        )
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Unknown-device alerts", NotificationManager.IMPORTANCE_HIGH)
        )
    }
}
