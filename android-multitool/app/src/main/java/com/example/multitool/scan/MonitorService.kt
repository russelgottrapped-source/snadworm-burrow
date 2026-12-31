package com.example.multitool.scan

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
        @Volatile var running = false
    }

    private lateinit var scanner: DeviceScanner
    private lateinit var store: Store

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        scanner = DeviceScanner(this).also {
            it.seedKnown(store.loadDevices())
            it.seedIgnored(store.loadIgnored())
            it.setListener(object : DeviceScanner.Listener {
                override fun onUpdate(device: SeenDevice) {
                    if (device.isNew) alert(device)
                }
            })
        }
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(ONGOING_ID, ongoingNotification())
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

    private fun alert(device: SeenDevice) {
        if (!canNotify()) return
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Unknown device nearby")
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
