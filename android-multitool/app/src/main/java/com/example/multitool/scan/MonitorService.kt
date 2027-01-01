package com.example.multitool.scan

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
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
        private const val FOLLOW_CLOSE_RSSI = -85    // close enough to be "traveling with you"
        private const val PERSIST_MS = 3 * 60_000L   // still around after a few minutes
        private const val ALERT_GROUP = "com.example.multitool.TRACKERS"
        const val ACTION_MARK_MINE = "com.example.multitool.MARK_MINE"
        const val ACTION_RESEED = "com.example.multitool.RESEED"
        const val EXTRA_ID = "id"
        @Volatile var running = false
    }

    private lateinit var scanner: DeviceScanner
    private lateinit var store: Store
    private val unknownIds = HashSet<String>()   // distinct unknown devices seen this session
    private val promoted = HashSet<String>()     // ids we've already raised a single alert for
    private val seenAtThisRun = HashMap<String, Long>() // when each tracker first turned up THIS run
    private val follow = FollowDetector()
    private var ownedBrands: Set<String> = emptySet()   // brands the user owns — softens follow wording, never mutes
    private var loc: Location? = null            // freshest location (from our own updates)

    // Save sightings roughly once a minute so "last seen" stays current while the watch
    // runs (a follow warning can take 10+ min, by which point a tag would otherwise look
    // long gone and sink below newer devices).
    private val saveHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val saveTick = object : Runnable {
        override fun run() {
            runCatching { store.saveDevices(scanner.snapshot()) }
            saveHandler.postDelayed(this, 60_000L)
        }
    }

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
            ownedBrands = store.loadOwnedBrands()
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
        if (intent?.action == ACTION_MARK_MINE) {
            intent.getStringExtra(EXTRA_ID)?.let { id -> markMine(id) }
            // Marking a tag as mine must never (re)start the watch. If it's off, just
            // save the tag and stay off.
            if (!running) { stopSelf(); return START_NOT_STICKY }
            return START_STICKY
        }
        if (intent?.action == ACTION_RESEED) {
            // The user named/ignored/forgot a device in the app — refresh our allowlist and
            // ignore-set from storage so we stop (or start) alarming on it right away.
            reseedFromStore()
            if (!running) { stopSelf(); return START_NOT_STICKY }
            return START_STICKY
        }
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
            saveHandler.removeCallbacks(saveTick)
            saveHandler.postDelayed(saveTick, 60_000L)
        } catch (t: Throwable) {
            // e.g. missing foreground-service permission — fail safe instead of crashing.
            running = false
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        seenAtThisRun.clear()
        saveHandler.removeCallbacks(saveTick)
        scanner.stopBle()
        runCatching { (getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(locListener) }
        runCatching { unregisterReceiver(stateReceiver) }
        store.saveDevices(scanner.snapshot())
        // Clear stale tracker alerts so a stopped watch doesn't leave warnings on screen.
        runCatching { NotificationManagerCompat.from(this).cancelAll() }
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
        // Skip only a tag you've named as your own (ignored devices never reach here).
        // Every other tracker is watched whether or not we've seen it before — a single
        // scan at home must not silence a tracker that's genuinely following you.
        if (scanner.nameOf(device.id) != null) return

        if (unknownIds.add(device.id)) {
            updateSummary()
            // Persist a newly-found tracker right away, so you can open the app from
            // the alert and find it in the Nearby list (was only saved on stop before).
            store.saveDevices(scanner.snapshot())
        }

        // Anti-stalking: flag a tracker that keeps following you (new or seen before). Keyed by a
        // rotation-stable identity so an address change doesn't shake it off, and only counted
        // while it's physically close ("traveling with you"), so a passing stranger's tag doesn't.
        val l = freshLoc()   // only a recent, decent-accuracy fix counts as a "place"
        val key = followKey(device)
        val close = device.rssi >= FOLLOW_CLOSE_RSSI
        if (follow.observe(key, System.currentTimeMillis(), l?.latitude, l?.longitude, close)) {
            runCatching { store.saveDevices(scanner.snapshot()) }   // fresh "last seen" before warning
            alertFollow(device, key)
        }

        // "Been around a while" must count from when this tracker turned up during THIS watch
        // run — not device.firstSeen, which is the all-time first save (so a tag you passed once
        // last week would otherwise alert the instant the watch restarts).
        val firstThisRun = seenAtThisRun.getOrPut(device.id) { System.currentTimeMillis() }
        val strong = device.rssi >= STRONG_RSSI
        val persists = System.currentTimeMillis() - firstThisRun >= PERSIST_MS
        if ((strong || persists) && promoted.add(device.id)) alertOne(device)
    }

    /** A rotation-stable identity for follow-detection. An advertised name is stable, so prefer
     *  it. Otherwise key by the recognised brand, which stays constant across address rotation.
     *  Unknown, unbranded tags fall back to the address.
     *
     *  Deliberately we do NOT mute a brand just because the user owns one tag of it: a stalker's
     *  Tile must still be caught even if you own a Tile. A brand you own only softens the alert
     *  WORDING (it might be your own tag) — never silences it. Missing a real follower is worse
     *  than an occasional false alarm on your own tracker. */
    private fun followKey(device: SeenDevice): String {
        val label = device.label
        val isBrand = label in DeviceScanner.BRAND_LABELS
        return when {
            !isBrand && label.isNotBlank() && label != "(unknown)" -> "n:$label"   // stable advertised name
            isBrand -> "b:$label"                                                   // brand survives rotation
            else -> "a:${device.id}"                                                // fallback: address
        }
    }

    /** The current location only if it's recent (<2 min) and reasonably accurate; else null,
     *  so a stale fix left over from somewhere else can't manufacture a false "2 places". */
    private fun freshLoc(): Location? {
        val l = loc ?: return null
        val ageOk = System.currentTimeMillis() - l.time < 2 * 60_000L
        val accOk = !l.hasAccuracy() || l.accuracy <= 100f
        return if (ageOk && accOk) l else null
    }

    /** Re-read the allowlist + ignore-set from storage and clear alerts for anything now
     *  named or ignored, so a change made in the app takes effect without restarting the watch. */
    private fun reseedFromStore() {
        scanner.resetNamed(store.loadNamed())
        scanner.resetIgnored(store.loadIgnored())
        ownedBrands = store.loadOwnedBrands()
        val nm = NotificationManagerCompat.from(this)
        val gone = unknownIds.filter { scanner.nameOf(it) != null || scanner.isIgnored(it) }
        gone.forEach { id ->
            unknownIds.remove(id); promoted.remove(id); seenAtThisRun.remove(id)
            nm.cancel(id.hashCode()); nm.cancel(("follow" + id).hashCode())
        }
        updateSummary()
    }

    /** Add this tag to your own-devices allowlist (from the "That's mine" notification
     *  action) so the watch stops alarming on it, and clear its live alerts. */
    private fun markMine(id: String) {
        scanner.setName(id, "My tracker")
        store.setName(id, "My tracker")
        // If it's a recognised brand, remember the brand as owned so the follow-detector keys it
        // by address (not brand) — otherwise your own tag of that brand, once it rotates its
        // address, would start looking like a follower.
        val brand = scanner.snapshot().firstOrNull { it.id == id }?.label
        if (brand != null && brand in DeviceScanner.BRAND_LABELS) {
            // Record the brand only to SOFTEN future wording — do NOT forget the brand's follow
            // track, or marking your own tag mine would also reset a stalker's accumulated places
            // for that brand.
            store.addOwnedBrand(brand); ownedBrands = store.loadOwnedBrands()
        }
        follow.forget("a:$id")
        unknownIds.remove(id)
        promoted.remove(id)
        seenAtThisRun.remove(id)
        val nm = NotificationManagerCompat.from(this)
        nm.cancel(id.hashCode())
        nm.cancel(("follow" + id).hashCode())
        updateSummary()
    }

    /** The summary notification opens the app on the Nearby-devices panel. */
    private fun openAppPending(): PendingIntent {
        val i = Intent(this, com.example.multitool.ui.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("open_nearby", true)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 101, i, flags)
    }

    /** A specific tracker's alert opens Locate for that tracker, so you can walk it down.
     *  Built with a synthesized back stack so Back returns to the app (the Nearby list),
     *  not the phone's home screen, even when the app was closed. */
    private fun openLocatePending(device: SeenDevice): PendingIntent {
        val i = Intent(this, com.example.multitool.ui.LocateActivity::class.java)
            .putExtra(com.example.multitool.ui.LocateActivity.EXTRA_ID, device.id)
            .putExtra(com.example.multitool.ui.LocateActivity.EXTRA_LABEL, device.label)
            .putExtra(com.example.multitool.ui.LocateActivity.EXTRA_KIND, device.kind.name)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        val tsb = androidx.core.app.TaskStackBuilder.create(this).addNextIntentWithParentStack(i)
        // Make the synthesized parent land on the Nearby list, not the bare tile home.
        tsb.editIntentAt(0)?.putExtra("open_nearby", true)
        return tsb.getPendingIntent(("loc" + device.id).hashCode(), flags)!!
    }

    private fun minePending(id: String): PendingIntent {
        val i = Intent(this, MonitorService::class.java)
            .setAction(ACTION_MARK_MINE).putExtra(EXTRA_ID, id)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, ("mine" + id).hashCode(), i, flags)
    }

    private fun alertFollow(device: SeenDevice, key: String) {
        // If this is a brand the user owns, it might be their own tag — say so, but still warn,
        // because we can't tell their tag from a stranger's of the same brand once addresses rotate.
        val ownBrandHint =
            if (device.label in DeviceScanner.BRAND_LABELS && device.label in ownedBrands)
                " (this may be your own ${device.label} — tap to check)" else ""
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Possible tracker following you")
            .setContentText("${device.label} · ${follow.reason(key)}.$ownBrandHint Tap to locate it.")
            .setContentIntent(openLocatePending(device))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup(ALERT_GROUP)   // so the collapsed bundle header is our own summary
            .addAction(0, "That's mine", minePending(device.id))
            .build()
        NotificationManagerCompat.from(this).notify(("follow" + device.id).hashCode(), n)
    }

    private fun updateSummary() {
        val n = unknownIds.size
        // The summary is the anchor for the notification GROUP. Cancelling it while children
        // still exist makes Android dismiss every alert in the group — so only cancel it when
        // there's nothing left. With a single child Android shows that child, not this summary,
        // so "1 tracker nearby" won't actually surface as a duplicate.
        if (n == 0) {
            NotificationManagerCompat.from(this).cancel(SUMMARY_ID)
            return
        }
        val note = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(if (n == 1) "Possible tracker nearby" else "$n trackers nearby")
            .setContentText("Open the app to review them.")
            .setContentIntent(openAppPending())
            .setOnlyAlertOnce(true)   // update silently after the first
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setGroup(ALERT_GROUP)
            .setGroupSummary(true)    // tapping the collapsed bundle opens the Nearby list, not home
            // Let only real per-device alerts pop (they fire only when a tracker is close or has
            // lingered). The summary itself stays silent, so a single weak/passing tag doesn't
            // heads-up "Possible tracker nearby" on its own.
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .build()
        NotificationManagerCompat.from(this).notify(SUMMARY_ID, note)
    }

    private fun alertOne(device: SeenDevice) {
        val why = if (device.rssi >= STRONG_RSSI) "very close" else "nearby for a while"
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Possible tracker $why")
            .setContentText("${device.label} · tap to locate it")
            .setContentIntent(openLocatePending(device))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup(ALERT_GROUP)   // so the collapsed bundle header is our own summary
            .addAction(0, "That's mine", minePending(device.id))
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
