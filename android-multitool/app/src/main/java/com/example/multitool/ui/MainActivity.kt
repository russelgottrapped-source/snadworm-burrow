package com.example.multitool.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import com.example.multitool.R
import com.example.multitool.Store
import com.example.multitool.hid.HidTool
import com.example.multitool.ir.IrRemote
import com.example.multitool.nfc.NfcReader
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.MonitorService
import com.example.multitool.scan.SeenDevice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), DeviceScanner.Listener {

    private lateinit var store: Store
    private lateinit var scanner: DeviceScanner
    private lateinit var statusView: TextView
    private lateinit var scanBtn: Button
    private lateinit var deviceListView: android.widget.LinearLayout
    private lateinit var walletListView: android.widget.LinearLayout
    private var newThisSession = 0
    private val newIds = HashSet<String>()      // stays ⚠ for the session even after re-seen
    private val seenThisScan = HashSet<String>() // ids seen during the current scan (for history)
    private var showAllDevices = false
    private var pendingWrite: android.nfc.NdefMessage? = null
    private var lastSeenAnyMs = 0L              // last time ANY device reported (to spot a dead scan)
    private var lastRearmMs = 0L                // last scan re-arm, to stay under Android's rate limit
    private var navigatingInApp = false         // hopping to Locate / a share sheet — not a scan end

    companion object {
        // Survives activity recreation (e.g. when a notification opens Locate on top and
        // Android rebuilds this activity): remember to resume the scan on return.
        @Volatile private var wantScanResume = false
    }

    // Re-draw the device list a couple of times a second while scanning, so "last seen"
    // and signal update live instead of freezing until the next new device.
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var tickCount = 0
    private val refreshTick = object : Runnable {
        override fun run() {
            if (scanner.isScanning()) {
                // Re-scan Wi-Fi roughly every 30s (Android throttles it) so networks keep a
                // fresh "last seen" instead of all going stale after the one startup scan.
                if (++tickCount % 20 == 0) scanner.pokeWifi()
                maybeRearm()
                renderDevices(); refreshStatus()
                uiHandler.postDelayed(this, 1500)
            }
        }
    }

    // After Stop there's no scan ticker, so the list used to freeze at "0s ago". This ages the
    // rows for a short window so they settle to "not seen now" honestly, then stops itself.
    private var ageTicks = 0
    private val ageTick = object : Runnable {
        override fun run() {
            if (scanner.isScanning()) return   // the scan ticker is aging it instead
            renderDevices(); refreshStatus()
            if (++ageTicks < 30) uiHandler.postDelayed(this, 2000)   // ~60s, covers Wi-Fi staleness
        }
    }

    // Re-register the BLE scan the instant Bluetooth comes back, so toggling it doesn't
    // leave the scan dead (saying "scanning…" but finding nothing).
    private var btReceiver: android.content.BroadcastReceiver? = null
    private fun registerBtStateReceiver() {
        if (btReceiver != null) return
        val rx = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: Intent?) {
                if (i?.action == android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED &&
                    i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1) ==
                    android.bluetooth.BluetoothAdapter.STATE_ON && scanner.isScanning()) {
                    scanner.stopBle(); scanner.startBle(lowLatency = true)
                    lastRearmMs = System.currentTimeMillis()
                    lastSeenAnyMs = System.currentTimeMillis()
                }
            }
        }
        btReceiver = rx
        registerReceiver(rx, android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED))
    }
    private fun unregisterBtStateReceiver() {
        btReceiver?.let { runCatching { unregisterReceiver(it) } }
        btReceiver = null
    }

    /** If the BLE scan has gone silent for a while — Android throttled us for restarting
     *  scans too often, or Bluetooth was toggled — re-arm it once (rate-limited so we don't
     *  trip the throttle again). This recovers without the user having to Stop then Scan. */
    private fun maybeRearm() {
        val now = System.currentTimeMillis()
        if (now - lastSeenAnyMs > 20_000 && now - lastRearmMs > 30_000 && btEnabled()) {
            lastRearmMs = now
            scanner.stopBle(); scanner.startBle(lowLatency = true)
            scanner.pokeWifi()
        }
    }
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.US)
    private val maxRows = 8

    private val tilePanels = listOf(
        R.id.tileNfc to R.id.panelNfc,
        R.id.tileNearby to R.id.panelNearby,
        R.id.tileIr to R.id.panelIr,
        R.id.tileHid to R.id.panelHid
    )

    /** Show the tapped tool's panel (toggle off if already open) and highlight its tile. */
    private fun togglePanel(panelId: Int) {
        val opening = findViewById<View>(panelId).visibility != View.VISIBLE
        tilePanels.forEach { (tileId, pId) ->
            val active = opening && pId == panelId
            findViewById<View>(pId).visibility = if (active) View.VISIBLE else View.GONE
            findViewById<MaterialCardView>(tileId).apply {
                setStrokeColor(ContextCompat.getColor(
                    this@MainActivity, if (active) R.color.accent else R.color.outline))
                strokeWidth = dp(if (active) 2 else 1)
            }
        }
        // Bring the opened panel to the top of the view so its content (e.g. the device
        // list) is right there, instead of buried below the tile grid.
        if (opening) {
            val panel = findViewById<View>(panelId)
            val scroll = findViewById<android.widget.ScrollView>(R.id.scroll)
            scroll.post { scroll.smoothScrollTo(0, panel.top) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        styleStatusBar()
        store = Store(this)
        scanner = DeviceScanner(this).also {
            it.setListener(this)
            it.seedKnown(store.loadDevices())
            it.seedIgnored(store.loadIgnored())
            it.seedNamed(store.loadNamed())
        }
        statusView = findViewById(R.id.status)
        scanBtn = findViewById(R.id.btnScan)
        deviceListView = findViewById(R.id.deviceList)
        walletListView = findViewById(R.id.walletList)

        findViewById<Button>(R.id.btnNfc).setOnClickListener {
            if (NfcReader.isAvailable(this)) log("Hold a tag/card to the back of the phone…")
            else {
                log("NFC is off — opening settings so you can turn it on.")
                navigatingInApp = true   // settings round-trip, not a scan end
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_NFC_SETTINGS)) }
                    .onFailure { runCatching { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) } }
            }
        }
        scanBtn.setOnClickListener { toggleScan() }
        findViewById<Button>(R.id.btnWrite).setOnClickListener {
            if (pendingWrite != null) cancelWrite() else writeTagDialog()
        }
        findViewById<Button>(R.id.btnIr).setOnClickListener {
            val code = IrRemote.builtIn.first()
            val ok = IrRemote.transmit(this, code)
            log(if (ok) "IR sent: ${code.name}"
                else "No IR emitter on this phone — IR can't transmit here.")
        }
        findViewById<Button>(R.id.btnHid).setOnClickListener {
            log(HidTool.run("STRING hello\nENTER"))
        }
        findViewById<Button>(R.id.btnMonitor).setOnClickListener { toggleMonitor() }
        findViewById<Button>(R.id.btnRooms).setOnClickListener {
            navigatingInApp = true
            startActivity(Intent(this, RoomActivity::class.java))
        }
        findViewById<Button>(R.id.btnHistory).setOnClickListener { scanHistoryDialog() }
        findViewById<Button>(R.id.btnExport).setOnClickListener { exportCsv() }

        // Tile home: tapping a tile reveals that tool's panel and hides the others.
        tilePanels.forEach { (tileId, panelId) ->
            findViewById<MaterialCardView>(tileId).setOnClickListener { togglePanel(panelId) }
        }

        // Reflect this device's real capabilities on the IR/HID cards.
        if (IrRemote.hasEmitter(this))
            findViewById<TextView>(R.id.irNote).text = "This phone has an IR emitter — ready to transmit."
        else
            findViewById<TextView>(R.id.irNote).text =
                "This phone has no IR emitter, so IR can't transmit here. Works on IR-capable phones."
        if (HidTool.isSupported())
            findViewById<TextView>(R.id.hidNote).text = "USB HID gadget detected — scripts can run."
        else
            findViewById<TextView>(R.id.hidNote).text =
                "No USB HID gadget on this phone (needs root + /dev/hidg0). Inert here."

        // Grey out tools this phone can't use.
        findViewById<Button>(R.id.btnIr).isEnabled = IrRemote.hasEmitter(this)
        findViewById<Button>(R.id.btnHid).isEnabled = HidTool.isSupported()

        // Don't show dead tiles. Hide IR / HID entirely when this phone can't use them,
        // so the home screen only offers what actually works here.
        val irOk = IrRemote.hasEmitter(this)
        val hidOk = HidTool.isSupported()
        findViewById<View>(R.id.tileIr).visibility = if (irOk) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tileHid).visibility = if (hidOk) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tileIrSub).text = "Universal codes"
        findViewById<TextView>(R.id.tileHidSub).text = "Keystroke script"

        updateNfcBtn()

        refreshStatus()
        renderDevices()
        renderWallet()
        // Don't demand Location the instant the app opens — ask when Scan is first tapped,
        // with a reason (see requestScanPerms).
        openNearbyIfRequested(intent)
    }

    /** A tracker alert taps into the app here — jump straight to the Nearby panel. */
    private fun openNearbyIfRequested(intent: Intent?) {
        if (intent?.getBooleanExtra("open_nearby", false) == true) openNearbyPanel()
    }

    /** Reveal the Nearby panel (where the Stop button lives). */
    private fun openNearbyPanel() {
        if (findViewById<View>(R.id.panelNearby).visibility != View.VISIBLE) {
            findViewById<View>(R.id.panelNearby).visibility = View.GONE  // force a clean open
            togglePanel(R.id.panelNearby)
        }
    }

    // ---- Device list ----
    private fun renderDevices() {
        deviceListView.removeAllViews()
        val snap = scanner.snapshot()
        if (snap.isEmpty()) {
            deviceListView.addView(hint("No devices yet — tap Scan."))
        } else {
            val rows = buildDeviceRows(snap)
            // Trackers are the reason to look, so always show all of them. Cap only the other
            // devices, so a crowd of trackers (e.g. several Tiles) can't push your own gear
            // behind "Show all".
            val trackers = rows.filter { it.isTracker }
            val others = rows.filter { !it.isTracker }
            val shownOthers = if (showAllDevices) others else others.take(maxRows)
            (trackers + shownOthers).forEach { r -> deviceListView.addView(deviceRowView(r)) }
            if (others.size > maxRows) {
                deviceListView.addView(listActionButton(
                    if (showAllDevices) "Show fewer" else "Show all (${others.size} devices)") {
                    showAllDevices = !showAllDevices; renderDevices()
                })
            }
        }
        // Let the user bring back ignored devices, one at a time.
        val ignored = store.loadIgnored()
        if (ignored.isNotEmpty()) {
            deviceListView.addView(listActionButton("Manage ignored (${ignored.size})") {
                manageIgnored()
            })
        }
    }

    /** A compact button for the list itself: left-aligned with a little top gap. */
    private fun listActionButton(label: String, onClick: () -> Unit) =
        compactButton(label, onClick).apply {
            (layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                marginStart = 0; topMargin = dp(8)
            }
        }

    private data class DevRow(
        val title: String, val sub: String, val isNew: Boolean,
        val ids: List<String>, val rssi: Int, val kind: SeenDevice.Kind,
        val lastSeen: Long, val isTracker: Boolean = false, val stale: Boolean = false
    )

    // BLE streams continuously, so 10s gone = gone for ordinary devices. But trackers (Tile,
    // SmartTag…) advertise slowly and intermittently, so 10s made a tag that's still right there
    // flip to "not seen now" and jump around the list — give trackers ~40s. Wi-Fi is re-scanned
    // only ~every 30s (Android throttles it), so give it ~45s.
    private fun staleMs(kind: SeenDevice.Kind, isTracker: Boolean = false) = when {
        kind == SeenDevice.Kind.WIFI -> 45_000L
        isTracker -> 40_000L
        else -> 10_000L
    }

    /** Signal strength in words, or "not seen now" once a device hasn't reported for a while
     *  (so a device you just switched off stops claiming to be "strong"). */
    private fun signalCell(rssi: Int, lastSeen: Long, kind: SeenDevice.Kind, isTracker: Boolean = false): String =
        if (isStale(lastSeen, kind, isTracker)) "not seen now" else signalWords(rssi)

    private fun isStale(lastSeen: Long, kind: SeenDevice.Kind, isTracker: Boolean = false) =
        System.currentTimeMillis() - lastSeen > staleMs(kind, isTracker)

    private fun buildDeviceRows(snap: List<SeenDevice>): List<DevRow> {
        val rows = ArrayList<DevRow>()
        snap.filter { it.kind == SeenDevice.Kind.BLE }.forEach { d ->
            val mine = scanner.nameOf(d.id)
            val tracker = mine == null && d.label in DeviceScanner.BRAND_LABELS
            // Trackers rotate their BLE address every few minutes; an address we haven't heard
            // from in 3 min is almost certainly a rotated-away ghost. Hide it so stale addresses
            // don't fill the list and push real devices behind "Show all". (Still kept in storage.)
            if (tracker && System.currentTimeMillis() - d.lastSeen > 180_000L) return@forEach
            val title = when {
                mine != null -> "★ $mine"
                tracker -> d.label           // e.g. "Apple Find My" — already meaningful
                else -> "BLE · ${d.label}"
            }
            val tag = com.example.multitool.scan.Vendors.describe(d.id) ?: "…${d.id.takeLast(8)}"
            rows += DevRow(
                title,
                "$tag · ${signalCell(d.rssi, d.lastSeen, SeenDevice.Kind.BLE, tracker)} · ${ago(d.lastSeen)}",
                mine == null && newIds.contains(d.id), listOf(d.id), d.rssi, SeenDevice.Kind.BLE,
                d.lastSeen, tracker, isStale(d.lastSeen, SeenDevice.Kind.BLE, tracker)
            )
        }
        val wifi = snap.filter { it.kind == SeenDevice.Kind.WIFI }
        // Named networks: group by SSID so one router doesn't take many rows.
        wifi.filter { it.label != "(hidden)" }
            .groupBy { it.label }
            .forEach { (ssid, aps) ->
                val strongest = aps.maxByOrNull { it.rssi } ?: return@forEach
                val extra = if (aps.size > 1) " · ${aps.size} APs" else ""
                val vendor = com.example.multitool.scan.Vendors.describe(strongest.id)?.let { "$it · " } ?: ""
                val mine = aps.firstNotNullOfOrNull { scanner.nameOf(it.id) }
                val title = if (mine != null) "★ $mine" else "Wi-Fi · $ssid"
                rows += DevRow(
                    title,
                    "$vendor${signalCell(strongest.rssi, strongest.lastSeen, SeenDevice.Kind.WIFI)}$extra · ${ago(strongest.lastSeen)}",
                    mine == null && aps.any { newIds.contains(it.id) }, aps.map { it.id }, strongest.rssi,
                    SeenDevice.Kind.WIFI, aps.maxOf { it.lastSeen },
                    stale = isStale(aps.maxOf { it.lastSeen }, SeenDevice.Kind.WIFI)
                )
            }
        // Hidden networks: one row each (different BSSIDs are different APs).
        wifi.filter { it.label == "(hidden)" }.forEach { ap ->
            val vendor = com.example.multitool.scan.Vendors.describe(ap.id)?.let { "$it · " } ?: ""
            val mine = scanner.nameOf(ap.id)
            val title = if (mine != null) "★ $mine" else "Wi-Fi · (hidden) …${ap.id.takeLast(8)}"
            rows += DevRow(
                title,
                "$vendor${signalCell(ap.rssi, ap.lastSeen, SeenDevice.Kind.WIFI)} · ${ago(ap.lastSeen)}",
                mine == null && newIds.contains(ap.id), listOf(ap.id), ap.rssi, SeenDevice.Kind.WIFI,
                ap.lastSeen, stale = isStale(ap.lastSeen, SeenDevice.Kind.WIFI)
            )
        }
        // Trackers first (the reason to look), then new, then present-now above gone. Within a
        // group, order by a STABLE key (id) rather than live signal/last-seen, so rows don't keep
        // swapping places while scanning (which made it easy to tap the wrong one). Trackers
        // ignore the stale key entirely: a tag that advertises slowly shouldn't sink down the
        // list for a few seconds and bob back up — keep it in one place by id.
        return rows.sortedWith(
            compareByDescending<DevRow> { it.isTracker }
                .thenByDescending { it.isNew }
                .thenByDescending { it.isTracker || !it.stale }
                .thenBy { it.ids.firstOrNull() ?: "" }
        )
    }

    private fun deviceRowView(r: DevRow): android.view.View {
        val row = android.widget.LinearLayout(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val info = TextView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            textSize = 13f
            // ⚠ (red) marks a possible tracker; a quiet "new" marks a first-time device.
            val mark = if (r.isTracker) "⚠ " else ""
            val tail = if (r.isNew && !r.isTracker) "  · new" else ""
            text = "$mark${r.title}$tail\n${r.sub}"
            val color = when {
                r.isTracker -> R.color.danger            // a possible tracker — always stands out
                r.stale -> R.color.text_secondary        // gone/old — dimmed
                else -> R.color.text_primary
            }
            setTextColor(ContextCompat.getColor(this@MainActivity, color))
        }
        row.addView(info)
        row.addView(compactButton("Locate") { startLocate(r) })
        val more = compactButton("⋯") {}
        more.setOnClickListener { rowMenu(more, r) }
        row.addView(more)
        return row
    }

    /** Per-row overflow: name a device as your own (allowlist) or ignore it. */
    private fun rowMenu(anchor: android.view.View, r: DevRow) {
        val named = r.ids.any { scanner.nameOf(it) != null }
        val menu = android.widget.PopupMenu(this, anchor)
        if (named) {
            menu.menu.add("Rename")
            menu.menu.add("Forget (not mine)")
        } else {
            menu.menu.add("Name as mine")
        }
        menu.menu.add("Ignore")
        menu.setOnMenuItemClickListener { item ->
            when (item.title) {
                "Name as mine", "Rename" -> nameDeviceDialog(r)
                "Forget (not mine)" -> {
                    r.ids.forEach { scanner.setName(it, ""); store.setName(it, "") }
                    nudgeWatch()
                    renderDevices()
                }
                "Ignore" -> ignoreDevices(r)
            }
            true
        }
        menu.show()
    }

    private fun nameDeviceDialog(r: DevRow) {
        val current = r.ids.firstNotNullOfOrNull { scanner.nameOf(it) } ?: ""
        val input = android.widget.EditText(this).apply {
            setText(current); hint = "e.g. My earbuds, My router"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Name this as your device")
            .setMessage("Your own devices are kept in an allowlist and never flagged as unknown.")
            .setView(padForDialog(input))
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                r.ids.forEach { scanner.setName(it, name); store.setName(it, name) }
                // Naming a recognised tracker as your own records its brand so a later "following
                // you" warning for that brand is softened ("may be your own") — it is NOT silenced,
                // so a stranger's tag of the same brand is still caught. (For a tracker row the
                // title is the brand label, e.g. "Tile".)
                if (name.isNotBlank() && r.isTracker && r.title in DeviceScanner.BRAND_LABELS)
                    store.addOwnedBrand(r.title)
                nudgeWatch()
                renderDevices(); refreshStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** List ignored devices so the user can bring back one at a time. */
    private fun manageIgnored() {
        val ids = store.loadIgnored().toList()
        if (ids.isEmpty()) return
        // Show a name or vendor, not a raw address, so you can tell what you ignored.
        val labels = ids.map { id ->
            scanner.nameOf(id)
                ?: store.ignoredLabel(id)   // the name it had when you ignored it
                ?: com.example.multitool.scan.Vendors.describe(id)?.let { "$it · …${id.takeLast(8)}" }
                ?: "…${id.takeLast(8)}"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            // Note: a list dialog can't also show a message, so the "silences alerts" note
            // lives on the Snackbar shown when you ignore a device (see ignoreDevices).
            .setTitle("Ignored — tap to restore")
            .setItems(labels) { _, which ->
                val id = ids[which]
                scanner.unignore(id); store.removeIgnored(id)
                nudgeWatch()
                renderDevices(); refreshStatus()
            }
            .setNeutralButton("Restore all") { _, _ ->
                ids.forEach { scanner.unignore(it); store.removeIgnored(it) }
                nudgeWatch()
                renderDevices(); refreshStatus()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun startLocate(r: DevRow) {
        navigatingInApp = true   // returning from Locate continues the same scan session
        startActivity(Intent(this, LocateActivity::class.java).apply {
            putExtra(LocateActivity.EXTRA_ID, r.ids.first())
            putExtra(LocateActivity.EXTRA_LABEL, r.title)
            putExtra(LocateActivity.EXTRA_KIND, r.kind.name)
        })
    }

    /** Wrap a dialog input in horizontal padding so it doesn't touch the dialog edges. */
    private fun padForDialog(v: android.view.View): android.view.View {
        val pad = (20 * resources.displayMetrics.density).toInt()
        return android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(v)
        }
    }

    /** Tell a running background watch to re-read the allowlist/ignore-set, so a Name/Ignore/
     *  Forget/Restore the user just made takes effect immediately (not only after a restart). */
    private fun nudgeWatch() {
        if (MonitorService.running) runCatching {
            startService(Intent(this, MonitorService::class.java)
                .setAction(MonitorService.ACTION_RESEED))
        }
    }

    private fun ignoreDevices(r: DevRow) {
        // Save the row's readable name so the ignored list can show it later.
        val friendly = r.title.removePrefix("★ ").removePrefix("BLE · ").removePrefix("Wi-Fi · ")
        r.ids.forEach { scanner.ignore(it); store.addIgnored(it, friendly) }
        nudgeWatch()
        renderDevices(); refreshStatus()
        com.google.android.material.snackbar.Snackbar.make(
            findViewById(android.R.id.content),
            "Ignored ${r.title} — its tracker alerts are now silenced",
            com.google.android.material.snackbar.Snackbar.LENGTH_LONG
        ).setAction("Undo") {
            r.ids.forEach { scanner.unignore(it); store.removeIgnored(it) }
            nudgeWatch()
            renderDevices(); refreshStatus()
        }.show()
    }

    private fun compactButton(label: String, onClick: () -> Unit) =
        com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = label
            textSize = 12f
            minWidth = 0; minimumWidth = 0
            insetTop = 0; insetBottom = 0
            cornerRadius = dp(6)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            // Keep the default ~48dp min height for a comfortable tap target.
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            setOnClickListener { onClick() }
        }

    // ---- NFC wallet ----
    private fun renderWallet() {
        walletListView.removeAllViews()
        val cards = store.loadStoredCards()
        if (cards.isEmpty()) {
            walletListView.addView(hint("No cards saved yet."))
            return
        }
        cards.forEach { c ->
            val row = android.widget.LinearLayout(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT)
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val info = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                textSize = 13f
                val title = if (c.label.isNotBlank()) c.label else c.uid
                val type = c.tagType.ifBlank { c.tech.joinToString(", ") }
                val size = if (c.size > 0) " · ${c.size} B" else ""
                text = "$title\n$type$size${lockLabel(c.writable)}\n${dateFmt.format(Date(c.at))}"
            }
            row.addView(info)
            row.addView(compactButton("Rename") { renameDialog(c) })
            row.addView(compactButton("Delete") { confirmDelete(c) })
            walletListView.addView(row)
        }
    }

    private fun renameDialog(c: com.example.multitool.StoredCard) {
        val input = android.widget.EditText(this).apply {
            setText(c.label); hint = "Label, e.g. Office badge"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Rename card")
            .setView(padForDialog(input))
            .setPositiveButton("Save") { _, _ ->
                store.setCardLabel(c.key, input.text.toString().trim()); renderWallet()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(c: com.example.multitool.StoredCard) {
        val name = if (c.label.isNotBlank()) c.label else c.uid
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete card?")
            .setMessage("Remove \"$name\" from your wallet? This can't be undone.")
            .setPositiveButton("Delete") { _, _ ->
                store.deleteCard(c.key); log("Deleted card ${c.uid}")
                renderWallet(); refreshStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleMonitor() {
        if (MonitorService.running) {
            stopService(Intent(this, MonitorService::class.java))
            MonitorService.running = false       // reflect immediately so the label is right
            log("Background watch stopped.")
            updateMonitorBtn()
            return
        }
        // Ask for notification permission first, and only start once we have the answer.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            return
        }
        startWatch()
    }

    private fun startWatch() {
        if (!btEnabled() || !hasScanPerms()) {
            log("Background watch needs Bluetooth on and the nearby-devices permission.")
            return
        }
        startForegroundService(Intent(this, MonitorService::class.java))
        MonitorService.running = true            // set now so the label doesn't race onResume
        val canNotify = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val msg = when {
            !locationOn() ->
                "Background watch started, but it can't see devices until you turn Location on."
            !canNotify ->
                "Background watch started, but alerts are off (notifications denied)."
            else ->
                "Background watch started — you'll be warned if a tracker follows you or keeps showing up close."
        }
        log(msg)
        updateMonitorBtn()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            1 -> {   // scan permissions answered
                refreshStatus()
                if (hasScanPerms()) toggleScan()          // granted → go straight into scanning
                else permissionDeniedDialog()             // denied → offer Settings, not a dead end
            }
            2 -> startWatch()      // notification answered (granted or not) — startWatch tailors the message
        }
    }

    /** Explain why Nearby needs the permissions, then ask. Called on the first Scan tap. */
    private fun requestScanPerms() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Allow scanning for nearby devices")
            .setMessage("To list the Bluetooth and Wi-Fi devices around you, Android needs the " +
                "nearby-devices and Location permissions. If you turn on the background watch, it " +
                "also compares your location between places to spot a tracker following you. " +
                "All of this stays on your phone — nothing is uploaded or shared.")
            .setPositiveButton("Continue") { _, _ -> requestPerms() }
            .setNegativeButton("Not now", null)
            .show()
    }

    /** If the user refused, don't just say "not granted" — offer to open app settings. */
    private fun permissionDeniedDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Permission needed to scan")
            .setMessage("Nearby scanning stays off until you allow the nearby-devices and Location " +
                "permissions — and Location must be set to Precise (not Approximate). You can set " +
                "these in Settings.")
            .setPositiveButton("Open settings") { _, _ ->
                navigatingInApp = true   // settings round-trip, not a scan end
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)))
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun updateMonitorBtn() {
        findViewById<Button>(R.id.btnMonitor).text =
            if (MonitorService.running) "Stop background watch" else "Start background watch"
    }

    private fun updateNfcBtn() {
        findViewById<Button>(R.id.btnNfc).text =
            if (NfcReader.isAvailable(this)) "Ready — tap a tag" else "NFC is off"
    }

    /** True-black status/nav bars with light icons (the app is always OLED dark). */
    private fun styleStatusBar() {
        val black = ContextCompat.getColor(this, R.color.bg_black)
        window.statusBarColor = black
        window.navigationBarColor = black
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = false
    }

    /** Lock state as a trailing " · …" fragment; empty when unknown (old cards). */
    // ---- NFC writing (your own tags) ----
    private fun writeTagDialog() {
        if (!NfcReader.isAvailable(this)) {
            log("Turn NFC on first (system settings) to write a tag.")
            return
        }
        val kinds = arrayOf("Text", "Link (URL)", "Wi-Fi network")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Write a tag — what to store?")
            .setItems(kinds) { _, which ->
                when (which) {
                    0 -> contentDialog("Text", "Any text") { armWrite(com.example.multitool.nfc.NfcWriter.textMessage(it)) }
                    1 -> contentDialog("Link", "https://example.com") {
                        val uri = if (it.contains("://")) it else "https://$it"
                        armWrite(com.example.multitool.nfc.NfcWriter.uriMessage(uri))
                    }
                    2 -> wifiDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun contentDialog(title: String, hintText: String, onOk: (String) -> Unit) {
        val input = android.widget.EditText(this).apply { hint = hintText }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("$title to write")
            .setView(padForDialog(input))
            .setPositiveButton("Next") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) onOk(v)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun wifiDialog() {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val ssid = android.widget.EditText(this).apply { hint = "Network name (SSID)" }
        val pass = android.widget.EditText(this).apply { hint = "Password (leave blank if open)" }
        box.addView(ssid); box.addView(pass)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Wi-Fi tag")
            .setView(box)
            .setPositiveButton("Next") { _, _ ->
                val s = ssid.text.toString().trim()
                if (s.isNotEmpty())
                    armWrite(com.example.multitool.nfc.NfcWriter.wifiMessage(s, pass.text.toString()))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun armWrite(msg: android.nfc.NdefMessage) {
        pendingWrite = msg
        findViewById<Button>(R.id.btnWrite).text = "Tap your tag now (cancel)"
        log("Ready to write — hold your own blank/rewritable tag to the back of the phone.")
    }

    private fun cancelWrite() {
        pendingWrite = null
        findViewById<Button>(R.id.btnWrite).text = "Write a tag"
        log("Write cancelled.")
    }

    private fun scanHistoryDialog() {
        val sessions = store.loadScanSessions()
        val items = if (sessions.isEmpty()) arrayOf("No scans yet.")
        else sessions.map { "${dateFmt.format(Date(it.at))} · ${it.total} devices (${it.newCount} new)" }
            .toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Scan history")
            .setItems(items, null)
            .setPositiveButton("Close", null)
            .show()
    }

    /** Write the current device list to a CSV in the app's files dir and offer to share it. */
    private fun exportCsv() {
        val devices = scanner.snapshot()
        if (devices.isEmpty()) { log("Nothing to export yet — run a scan first."); return }
        val sb = StringBuilder("kind,id,label,vendor,rssi_dBm,first_seen,last_seen,mine\n")
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        devices.forEach { d ->
            val vendor = com.example.multitool.scan.Vendors.describe(d.id) ?: ""
            val mine = scanner.nameOf(d.id) ?: ""
            sb.append(listOf(
                csv(d.kind.name), csv(d.id), csvSafe(d.label), csv(vendor), csv(d.rssi.toString()),
                csv(iso.format(Date(d.firstSeen))), csv(iso.format(Date(d.lastSeen))), csvSafe(mine)
            ).joinToString(",")).append("\n")
        }
        try {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = java.io.File(getExternalFilesDir(null), "scan-$stamp.csv")
            file.writeText(sb.toString())
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            navigatingInApp = true   // share sheet is a round-trip, not a scan end
            startActivity(Intent.createChooser(send, "Export ${devices.size} devices"))
            log("Exported ${devices.size} devices to ${file.name}")
        } catch (t: Throwable) {
            log("Export failed: ${t.message}")
        }
    }

    /** Plain CSV escaping (quotes/commas/newlines). Use for numbers, ids, timestamps. */
    private fun csv(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' }) "\"${s.replace("\"", "\"\"")}\"" else s

    /** For attacker-chosen text (device names): also neutralise spreadsheet formulas so a
     *  leading =,+,-,@ can't execute in Excel/Sheets. Numbers stay sortable. */
    private fun csvSafe(s: String): String =
        csv(if (s.isNotEmpty() && s[0] in "=+-@") "'$s" else s)

    private fun lockLabel(writable: Boolean?) = when (writable) {
        true -> " · Writable"
        false -> " · Locked (read-only)"
        null -> ""
    }

    private fun hint(s: String) = TextView(this).apply { text = s; textSize = 13f }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Plain-language signal strength instead of raw dBm. */
    private fun signalWords(rssi: Int): String = when {
        rssi >= -55 -> "●●●● strong"
        rssi >= -70 -> "●●●○ good"
        rssi >= -85 -> "●●○○ weak"
        else -> "●○○○ far"
    }

    private fun ago(ts: Long): String {
        val s = (System.currentTimeMillis() - ts) / 1000
        return when {
            s < 60 -> "${s}s ago"
            s < 3600 -> "${s / 60}m ago"
            s < 86400 -> "${s / 3600}h ago"
            else -> "${s / 86400}d ago"
        }
    }

    private fun refreshStatus() {
        val nfc = if (NfcReader.isAvailable(this)) "on" else "off/absent"
        statusView.text = buildString {
            append("NFC: $nfc   •   Wallet: ${store.loadCards().size} card(s)\n")
            append("Known devices: ${scanner.snapshot().size}")
            if (scanner.isScanning()) append("   •   scanning… ($newThisSession new)")
        }
    }

    private fun requestPerms() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1)
    }

    private fun toggleScan() {
        if (scanner.isScanning()) {
            wantScanResume = false   // user stopped on purpose — don't auto-resume
            uiHandler.removeCallbacks(refreshTick)
            unregisterBtStateReceiver()
            scanner.stopBle(); scanner.stopWifi()
            store.saveDevices(scanner.snapshot())
            store.appendScanSession(seenThisScan.size, newThisSession)
            scanBtn.text = "Scan BT + Wi-Fi"
            log("Stopped scanning. $newThisSession new device(s) this session.")
            refreshStatus()
            renderDevices()
            ageTicks = 0                       // keep the list aging instead of frozen at "0s ago"
            uiHandler.removeCallbacks(ageTick)
            uiHandler.postDelayed(ageTick, 2000)
            return
        }
        // First time (or after a refusal): explain and ask, instead of a bare error.
        if (!hasScanPerms()) { requestScanPerms(); return }
        // Report anything else that would stop the scan from returning results.
        val blocked = mutableListOf<String>()
        if (!btEnabled()) blocked += "Bluetooth is off (needed to find BT devices)"
        if (!locationOn()) blocked += "Location is off (Android needs it to list Wi-Fi/BT)"
        if (blocked.isNotEmpty()) {
            log("Can't scan yet:\n  - " + blocked.joinToString("\n  - "))
            return
        }
        startScanning(announce = true)
    }

    private fun canScanNow() = hasScanPerms() && btEnabled() && locationOn()

    /** Begin a fresh scan. Used by the Scan button and by auto-resume when returning to the app. */
    private fun startScanning(announce: Boolean, keepCounts: Boolean = false) {
        if (!keepCounts) {
            newThisSession = 0
            newIds.clear()
            seenThisScan.clear()
        }
        lastSeenAnyMs = System.currentTimeMillis()
        lastRearmMs = System.currentTimeMillis()
        uiHandler.removeCallbacks(ageTick)   // the scan ticker ages the list now
        reseedKnown()   // don't re-flag devices the background watch already logged
        // Low-latency while the list is open so slow-advertising trackers (Tile, SmartTag) are
        // heard every couple of seconds instead of dropping out for 40s+. The list is only open
        // briefly, so the extra battery is fine; the background watch stays low-power.
        scanner.startBle(lowLatency = true)
        scanner.startWifi()
        registerBtStateReceiver()
        scanBtn.text = "Stop scan"
        if (announce) log("Scanning BT + Wi-Fi… tap Stop to end. Possible trackers are flagged ⚠.")
        refreshStatus()
        uiHandler.removeCallbacks(refreshTick)
        uiHandler.postDelayed(refreshTick, 1500)   // keep the list live while scanning
    }

    private fun hasScanPerms(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(needed) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun btEnabled(): Boolean {
        val mgr = getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                as? android.bluetooth.BluetoothManager
        return mgr?.adapter?.isEnabled == true
    }

    private fun locationOn(): Boolean {
        val lm = getSystemService(android.content.Context.LOCATION_SERVICE)
                as? android.location.LocationManager ?: return false
        return lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
    }

    override fun onUpdate(device: SeenDevice) {
        runOnUiThread {
            lastSeenAnyMs = System.currentTimeMillis()   // scan is alive (for throttle recovery)
            seenThisScan.add(device.id)   // count everything seen this scan (for history)
            if (device.isNew) {
                newThisSession++
                newIds.add(device.id)   // keep it flagged for the session
                refreshStatus()
                renderDevices()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        NfcReader.disableForeground(this)
        uiHandler.removeCallbacks(ageTick)
        uiHandler.removeCallbacks(refreshTick)   // stop redrawing while not visible…
        // …but DON'T stop the scan here. A permission prompt or a settings screen only
        // pauses us; killing the scan on every pause is what made scans "die silently".
    }

    override fun onStop() {
        super.onStop()
        // Now we're actually leaving the app. Stop the scan, save it to History, and
        // remember to resume it when the user comes back (flag is static so it survives
        // this activity being recreated when a notification opens Locate on top).
        val wasScanning = scanner.isScanning()
        wantScanResume = wasScanning
        unregisterBtStateReceiver()
        if (wasScanning) {
            scanner.stopBle(); scanner.stopWifi()
            // Record a History line only when the user genuinely leaves (Home/recents/lock)
            // with something to show — not for a quick hop to Locate or the share sheet, and
            // never an empty "0 devices" line.
            if (!navigatingInApp && seenThisScan.isNotEmpty())
                store.appendScanSession(seenThisScan.size, newThisSession)
        }
        store.saveDevices(scanner.snapshot())
        scanBtn.text = "Scan BT + Wi-Fi"
    }

    /** Merge in devices saved by the background watch so they aren't re-flagged as
     *  new, and a later scan-save doesn't clobber what the watch found. */
    private fun reseedKnown() {
        scanner.seedKnown(store.loadDevices())
        scanner.seedIgnored(store.loadIgnored())
        scanner.seedNamed(store.loadNamed())
    }

    override fun onResume() {
        super.onResume()
        NfcReader.enableForeground(this)
        reseedKnown()
        // Pick the scan back up if we stopped it only because the user stepped away
        // (e.g. tapped a notification that opened Locate). Survives recreation.
        if (wantScanResume) {
            wantScanResume = false
            val keep = navigatingInApp   // a Locate/share/settings hop continues the same session
            if (canScanNow()) {
                startScanning(announce = false, keepCounts = keep)
                // On a genuine background return (Home/Back) land on the Nearby panel so the Stop
                // button is visible — otherwise the scan looks like it started itself on the bare
                // home screen. On an in-app hop (e.g. from the NFC panel to settings) leave the
                // user on whatever panel they had open.
                if (!keep) openNearbyPanel()
            } else log("Scan stopped — turn Bluetooth and Location back on to resume.")
        } else if (scanner.isScanning()) {
            uiHandler.postDelayed(refreshTick, 1500)
        } else {
            // Not scanning (e.g. returned after Stop): keep aging the list so it doesn't freeze
            // at "… 2s ago".
            ageTicks = 0
            uiHandler.removeCallbacks(ageTick)
            if (scanner.snapshot().isNotEmpty()) uiHandler.postDelayed(ageTick, 2000)
        }
        navigatingInApp = false
        refreshStatus()
        renderDevices()
        renderWallet()
        updateMonitorBtn()
        updateNfcBtn()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openNearbyIfRequested(intent)
        // Armed to write? Write to the tapped tag instead of reading it into the wallet.
        pendingWrite?.let { msg ->
            val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                intent.getParcelableExtra(android.nfc.NfcAdapter.EXTRA_TAG, android.nfc.Tag::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(android.nfc.NfcAdapter.EXTRA_TAG)
            if (tag != null) {
                val result = com.example.multitool.nfc.NfcWriter.write(tag, msg)
                pendingWrite = null
                findViewById<Button>(R.id.btnWrite).text = "Write a tag"
                log(result)   // log AFTER resetting so the result is the message shown
                return
            }
        }
        NfcReader.parse(intent)?.let { card ->
            store.saveCard(card)
            val type = card.tagType.ifBlank { card.techList.joinToString(", ") }
            val size = if (card.maxSizeBytes > 0) ", ${card.maxSizeBytes} B" else ""
            log("Card saved: UID ${card.uid}\n  $type$size${lockLabel(card.writable)}" +
                    (card.ndefText?.let { "\n  NDEF: $it" } ?: ""))
            refreshStatus()
            renderWallet()
        }
    }

    /** Transient feedback as a bottom pop-up, right where the user is looking, instead of
     *  a log box that's usually scrolled off-screen and keeps stale messages. */
    private fun log(msg: String) {
        val bar = com.google.android.material.snackbar.Snackbar.make(
            findViewById(android.R.id.content), msg,
            com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
        (bar.view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text))?.maxLines = 4
        bar.show()
    }
}
