package com.example.multitool.scan

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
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
    private var cellAt = 0L
    private var cell: String? = null             // cached coarse location (~100 m)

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
            scanner.startBle()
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
        store.saveDevices(scanner.snapshot())
        super.onDestroy()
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
        if (follow.observe(device.id, device.rssi, System.currentTimeMillis(), coarseCell()))
            alertFollow(device)

        val strong = device.rssi >= STRONG_RSSI
        val persists = System.currentTimeMillis() - device.firstSeen >= PERSIST_MS
        if ((strong || persists) && promoted.add(device.id)) alertOne(device)
    }

    /** Cached coarse location (~100 m), or null if unavailable. Read at most once a minute. */
    @SuppressLint("MissingPermission")
    private fun coarseCell(): String? {
        val now = System.currentTimeMillis()
        if (now - cellAt < 60_000L) return cell
        cellAt = now
        cell = runCatching {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            val loc = lm?.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
                ?: lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
            loc?.let { "%.3f,%.3f".format(it.latitude, it.longitude) }   // ~110 m cells
        }.getOrNull()
        return cell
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
            .setContentTitle("Watching for unknown devices")
            .setContentText("Scanning Bluetooth in the background.")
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
