package com.example.multitool.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.multitool.R
import com.example.multitool.RoomStore
import com.example.multitool.scan.CellTower
import com.example.multitool.scan.CellTowers
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.Estimate
import com.example.multitool.scan.Heard
import com.example.multitool.scan.KnownDevice
import com.example.multitool.scan.Pointer
import com.example.multitool.scan.PositionEstimator
import com.example.multitool.scan.Presence
import com.example.multitool.scan.Room
import com.example.multitool.scan.RoomEntry
import com.example.multitool.scan.RoomLogic
import com.example.multitool.scan.SeenDevice
import com.example.multitool.scan.SpotSample
import com.example.multitool.scan.norm360
import com.example.multitool.scan.whyCantSearch
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Saved room maps. Walking the four corners once records which devices belong in a room
 * and roughly where they are. After that, anything new or moved stands out, and any
 * Bluetooth or Wi-Fi device heard can be picked and walked toward.
 *
 * Only the saved devices are kept, on this phone. Readings and new devices are forgotten
 * when this screen closes.
 */
class RoomActivity : AppCompatActivity(), DeviceScanner.Listener {

    private enum class Tab { WIFI, BLUETOOTH, CELLULAR }

    /** A measurement in progress: everything heard while standing at ([x], [y]). */
    private class Capture(
        val x: Double, val y: Double, val startMs: Long, val minMs: Long, val needWifi: Boolean
    ) {
        val signals = HashMap<String, MutableList<Int>>()
        var wifiSeen = false
    }

    private lateinit var store: RoomStore
    private lateinit var scanner: DeviceScanner
    private lateinit var heading: HeadingSensor
    private lateinit var map: RoomMapView
    private lateinit var compass: CompassView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var measure: MaterialButton
    private lateinit var undo: MaterialButton
    private lateinit var sheet: BottomSheetBehavior<View>
    private lateinit var tabs: TabLayout
    private lateinit var adapter: RoomDeviceAdapter

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var room: Room? = null
    private var tab = Tab.BLUETOOTH
    private var targetId: String? = null
    private var targetWifi = false

    private val heard = HashMap<String, Heard>()
    private val spots = mutableListOf<SpotSample>()
    private var estimates: Map<String, Estimate> = emptyMap()
    private var estimateRun = 0
    private var entries: List<RoomEntry> = emptyList()
    private var towers: List<CellTower> = emptyList()

    private var you: Pair<Double, Double>? = null      // tapped; beats the guess
    private var youSinceMs = 0L
    private var guess: Estimate? = null                // from devices that stay put
    private var front: Double? = null

    // Corner walk. Null when not mapping.
    private var corners: MutableList<SpotSample>? = null
    private val cornerHeadings = mutableListOf<Double>()
    private val cornerHeard = HashMap<String, Heard>()

    private var capture: Capture? = null
    private var notice: String? = null
    private var noticeUntilMs = 0L
    private var lastWifiPokeMs = 0L
    private var lastBleMs = 0L
    private var lastRearmMs = 0L
    private var lastTowersMs = 0L

    private val ticker = object : Runnable {
        override fun run() { tick(); handler.postDelayed(this, 1000) }
    }

    // ---- Lifecycle ----

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_room)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false

        store = RoomStore(this)
        map = findViewById(R.id.roomMap)
        compass = findViewById(R.id.compass)
        status = findViewById(R.id.roomStatus)
        detail = findViewById(R.id.roomDetail)
        measure = findViewById(R.id.btnMeasure)
        undo = findViewById(R.id.btnUndo)
        tabs = findViewById(R.id.signalTabs)
        heading = HeadingSensor(this) { renderMap() }
        scanner = DeviceScanner(this).also { it.setListener(this) }

        setUpToolbar()
        setUpSheet()
        map.onStand = { x, y ->
            if (corners == null && capture == null && room != null) {
                you = x to y
                youSinceMs = SystemClock.elapsedRealtime()
                render()
            }
        }
        measure.setOnClickListener { onMeasure() }
        undo.setOnClickListener { onUndo() }
        compass.setOnClickListener { frontDialog() }

        intent.getStringExtra(LocateActivity.EXTRA_ID)?.let {
            targetId = it
            targetWifi = intent.getStringExtra(LocateActivity.EXTRA_KIND) == SeenDevice.Kind.WIFI.name
        }
        tabs.getTabAt(if (targetWifi) Tab.WIFI.ordinal else Tab.BLUETOOTH.ordinal)?.select()

        val rooms = store.all()
        val last = rooms.firstOrNull { it.name == store.lastOpened } ?: rooms.lastOrNull()
        if (last != null) open(last) else { render(); newRoomDialog() }
    }

    override fun onResume() {
        super.onResume()
        heading.start()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        heading.stop()
        if (heading.relative) front = null
        capture = null              // a half-finished measurement would be wrong: drop it
        scanner.stopBle()
        scanner.stopWifi()
        render()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
    }

    private fun setUpToolbar() {
        val bar = findViewById<MaterialToolbar>(R.id.roomToolbar)
        bar.setNavigationOnClickListener { finish() }
        bar.menu.apply {
            add("Switch room").setOnMenuItemClickListener { switchDialog(); true }
            add("New room").setOnMenuItemClickListener { newRoomDialog(); true }
            add("Walk the corners again").setOnMenuItemClickListener { startCorners(); true }
            add("Clear readings").setOnMenuItemClickListener { clearReadings(); true }
            add("Delete this room").setOnMenuItemClickListener { deleteDialog(); true }
        }
    }

    private fun setUpSheet() {
        adapter = RoomDeviceAdapter(::pick, ::rowMenu)
        findViewById<RecyclerView>(R.id.deviceList).let {
            it.layoutManager = LinearLayoutManager(this)
            it.adapter = adapter
        }
        sheet = BottomSheetBehavior.from(findViewById(R.id.sheet))
        sheet.peekHeight = (PEEK_DP * resources.displayMetrics.density).toInt()
        sheet.isHideable = false
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) { tab = Tab.values()[t.position]; renderList() }
            override fun onTabUnselected(t: TabLayout.Tab) = Unit
            override fun onTabReselected(t: TabLayout.Tab) {
                sheet.state = BottomSheetBehavior.STATE_HALF_EXPANDED
            }
        })
    }

    // ---- Scanning ----

    override fun onUpdate(device: SeenDevice) {
        val wifi = device.kind == SeenDevice.Kind.WIFI
        val id = device.id
        val label = device.label
        val rssi = device.rssi
        runOnUiThread {
            val now = SystemClock.elapsedRealtime()
            if (!wifi) lastBleMs = now
            capture?.let {
                if (wifi) it.wifiSeen = true
                it.signals.getOrPut(id) { mutableListOf() }.add(rssi)
            }
            val old = heard[id]
            // Smooth Bluetooth, which streams. Wi-Fi arrives about every 30 s, so use it as is.
            val level = if (old == null || wifi || now - old.atMs > BLE_FRESH_MS) rssi.toDouble()
                        else old.rssi + 0.3 * (rssi - old.rssi)
            heard[id] = Heard(id, label, wifi, level, now)
            if (capture != null && corners != null) cornerHeard[id] = heard.getValue(id)
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val wifiOk = whyCantSearch(SeenDevice.Kind.WIFI) == null
        if (whyCantSearch(SeenDevice.Kind.BLE) == null) {
            scanner.startBle(lowLatency = true)          // does nothing if already running
            if (lastRearmMs == 0L) lastRearmMs = now
            // Android can silently stop a scan. Restart it, but rarely enough not to cause that.
            if (capture == null && now - lastBleMs > 15_000 && now - lastRearmMs > 25_000) {
                lastRearmMs = now
                scanner.stopBle()
                scanner.startBle(lowLatency = true)
            }
        } else scanner.stopBle()
        if (wifiOk) {
            scanner.startWifi()
            if (now - lastWifiPokeMs > 31_000) {         // Android allows 4 scans per 2 minutes
                lastWifiPokeMs = now
                scanner.pokeWifi()
            }
        }
        if (now - lastTowersMs > 10_000) {
            lastTowersMs = now
            towers = CellTowers.read(this)
        }
        capture?.let {
            val waited = now - it.startMs
            val waitingForWifi = it.needWifi && wifiOk && !it.wifiSeen && waited < WIFI_WAIT_MS
            if (waited >= it.minMs && !waitingForWifi) finishCapture(it)
        }
        heard.values.removeAll { now - it.atMs > if (it.wifi) WIFI_KEEP_MS else BLE_KEEP_MS }
        room?.takeIf { corners == null }?.let { r ->
            entries = RoomLogic.compare(r, heard.values, estimates)
            if (capture == null) guess =
                PositionEstimator.locateSelf(r.anchors(), freshSignals(now), r.width, r.length)
        }
        render()
    }

    private fun freshSignals(now: Long) = heard.values
        .filter { now - it.atMs < if (it.wifi) WIFI_FRESH_MS else BLE_FRESH_MS }
        .associate { it.id to it.rssi }

    private fun blocked(): String? = whyCantSearch(SeenDevice.Kind.BLE)

    // ---- Measuring ----

    /** Where the user is: their tap, else the estimate if it's good enough. */
    private fun spot(): Pair<Double, Double>? =
        you ?: guess?.takeIf { it.radius <= MAX_GUESS_RADIUS_M }?.let { it.x to it.y }

    private fun onMeasure() {
        val r = room ?: return newRoomDialog()
        if (capture != null || blocked() != null) return
        notice = null
        val now = SystemClock.elapsedRealtime()
        val done = corners
        if (done != null) {
            val (_, fx, fy) = RoomLogic.CORNERS[done.size]
            capture = Capture(fx * r.width, fy * r.length, now, CORNER_MS, needWifi = true)
        } else {
            val here = spot() ?: return
            capture = Capture(here.first, here.second, now, READING_MS, needWifi = targetWifi)
        }
        render()
    }

    private fun finishCapture(c: Capture) {
        capture = null
        // Median: one reflected spike shouldn't move the result.
        val sample = SpotSample(c.x, c.y, c.signals.mapValues { (_, v) -> v.sorted()[v.size / 2].toDouble() })
        if (sample.signals.isEmpty()) return say("Nothing heard here. Hold still and try again.")
        val walk = corners
        if (walk == null) {
            spots.add(sample)
            you = null           // they'll move next; an old tap must not label the next reading
            if (targetId != null && targetId !in sample.signals)
                say("Your device wasn't heard at that spot. Try somewhere else.")
            recompute()
            return
        }
        walk.add(sample)
        heading.degrees?.let(cornerHeadings::add)
        if (walk.size == RoomLogic.CORNERS.size) finishCorners(walk)
    }

    private fun onUndo() {
        if (capture != null) return
        val walk = corners
        if (walk != null) {
            if (walk.isEmpty()) cancelCorners()
            else {
                walk.removeAt(walk.lastIndex)
                cornerHeadings.removeLastOrNull()
            }
        } else if (spots.isNotEmpty()) {
            spots.removeAt(spots.lastIndex)
            recompute()
        }
        render()
    }

    private fun clearReadings() {
        spots.clear()
        you = null
        recompute()
    }

    /** Place every device heard at 3+ spots, off the main thread: there can be a hundred. */
    private fun recompute() {
        val r = room ?: return
        val run = ++estimateRun
        val samples = spots.toList()
        if (samples.size < PositionEstimator.MIN_READINGS) {
            estimates = emptyMap()
            return render()
        }
        val wifi = heard.values.filter { it.wifi }.mapTo(HashSet()) { it.id }
        r.devices.filter { it.wifi }.mapTo(wifi) { it.id }
        runOnWorker {
            val found = samples.flatMapTo(HashSet()) { it.signals.keys }.mapNotNull { id ->
                RoomLogic.estimate(id, id in wifi, samples, r)?.let { id to it }
            }.toMap()
            runOnUiThread { if (run == estimateRun && !isDestroyed) { estimates = found; render() } }
        }
    }

    private fun runOnWorker(work: () -> Unit) { if (!worker.isShutdown) worker.execute(work) }

    // ---- Corner walk ----

    private fun startCorners() {
        if (room == null) return newRoomDialog()
        corners = mutableListOf()
        cornerHeadings.clear()
        cornerHeard.clear()
        capture = null
        you = null
        guess = null
        spots.clear()
        estimates = emptyMap()
        estimateRun++
        render()
    }

    private fun cancelCorners() {
        corners = null
        say("Corner walk cancelled. Start it again from the menu.")
    }

    private fun finishCorners(walk: List<SpotSample>) {
        val before = room ?: return
        val all = cornerHeard.values.toList()
        corners = null
        // Averaging four headings evens out metal in the walls near any one corner.
        if (cornerHeadings.isNotEmpty()) front = norm360(Math.toDegrees(atan2(
            cornerHeadings.sumOf { sin(Math.toRadians(it)) }, cornerHeadings.sumOf { cos(Math.toRadians(it)) })))
        val savedFront = if (heading.relative) null else front
        say("Placing ${all.size} devices…")
        runOnWorker {
            val found = RoomLogic.baseline(all, walk, before)
            val old = before.devices.associateBy { it.id }
            val kept = before.devices.filter { it.fixed }        // the user placed these on purpose
            val merged = kept + found.filter { f -> kept.none { it.id == f.id } }
                .map { f -> old[f.id]?.let { f.copy(label = it.label) } ?: f }
            runOnUiThread {
                // Skip if they've since switched room or started over.
                if (!isDestroyed && room?.name == before.name && corners == null) {
                    update(before.copy(devices = merged, frontHeading = savedFront ?: before.frontHeading))
                    say("Saved ${merged.size} devices. New ones will stand out from now on.")
                }
            }
        }
    }

    // ---- Rooms ----

    private fun open(r: Room) {
        room = r
        store.lastOpened = r.name
        front = r.frontHeading
        corners = null
        capture = null
        you = null
        guess = null
        spots.clear()
        estimates = emptyMap()
        estimateRun++
        entries = RoomLogic.compare(r, heard.values, estimates)
        findViewById<MaterialToolbar>(R.id.roomToolbar).title = r.name
        map.setRoom(r.width, r.length)
        render()
    }

    private fun update(r: Room) {
        room = r
        store.save(r)
        entries = RoomLogic.compare(r, heard.values, estimates)
        render()
    }

    private fun switchDialog() {
        val rooms = store.all()
        if (rooms.isEmpty()) return newRoomDialog()
        MaterialAlertDialogBuilder(this).setTitle("Switch room")
            .setItems(rooms.map { it.name }.toTypedArray()) { _, i -> open(rooms[i]) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun deleteDialog() {
        val r = room ?: return
        MaterialAlertDialogBuilder(this).setTitle("Delete ${r.name}?")
            .setMessage("This removes the map and its saved devices.")
            .setPositiveButton("Delete") { _, _ ->
                store.delete(r.name)
                room = null
                entries = emptyList()
                corners = null
                capture = null
                findViewById<MaterialToolbar>(R.id.roomToolbar).title = "Room map"
                store.all().lastOrNull()?.let(::open) ?: run { render(); newRoomDialog() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun newRoomDialog() {
        fun field(label: String, type: Int, box: LinearLayout) = EditText(this).apply {
            inputType = type
            contentDescription = label
            box.addView(TextView(context).apply { text = label })
            box.addView(this)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val name = field("Name", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, box)
        val length = field("Front to back, in metres", InputType.TYPE_CLASS_NUMBER, box)
        val width = field("Side to side, in metres", InputType.TYPE_CLASS_NUMBER, box)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("New room map")
            .setMessage("For a whole home, use its outside size. Pick any wall as the front.")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Next", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        // Set here, not in the builder, so a bad value keeps the dialog open.
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString().trim()
            val l = length.text.toString().toIntOrNull()
            val w = width.text.toString().toIntOrNull()
            when {
                n.isEmpty() -> name.error = "Enter a name"
                store.all().any { it.name.equals(n, ignoreCase = true) } -> name.error = "You already have a room with this name"
                l == null || l !in ROOM_M -> length.error = "Enter 2 to 300"
                w == null || w !in ROOM_M -> width.error = "Enter 2 to 300"
                else -> {
                    val r = Room(n, w.toDouble(), l.toDouble())
                    store.save(r)
                    open(r)
                    startCorners()
                    dialog.dismiss()
                }
            }
        }
    }

    private fun frontDialog() {
        val r = room
        if (!heading.available || r == null || corners != null) return
        MaterialAlertDialogBuilder(this).setTitle("Set the front")
            .setMessage("Face the front of the room, which is the top of the map. Point the top of the phone that way, then tap Set.")
            .setPositiveButton("Set") { _, _ ->
                front = heading.degrees
                if (!heading.relative) update(r.copy(frontHeading = front)) else render()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---- Device list ----

    private fun pick(id: String) {
        val e = entries.firstOrNull { it.id == id } ?: return
        targetId = id
        targetWifi = e.wifi
        sheet.state = BottomSheetBehavior.STATE_COLLAPSED
        render()
    }

    private fun rowMenu(anchor: View, id: String) {
        val r = room ?: return
        val e = entries.firstOrNull { it.id == id } ?: return
        val k = e.known
        fun replace(d: KnownDevice) = update(r.copy(devices = r.devices.filter { it.id != (k?.id ?: d.id) } + d))
        PopupMenu(this, anchor).apply {
            if (k == null) menu.add("Mark as known").setOnMenuItemClickListener {
                val at = estimates[id]
                replace(KnownDevice(id, e.label, e.wifi, at?.x, at?.y, at?.radius ?: 0.0, at?.power ?: e.rssi ?: -60.0))
                true
            }
            menu.add("I'm standing next to it").setOnMenuItemClickListener {
                placeHere(id, e, ::replace)
                true
            }
            if (k != null) {
                if (k.x != null) menu.add(if (k.fixed) "Doesn't stay put" else "Stays put")
                    .setOnMenuItemClickListener {
                        if (!k.fixed && unstable(k)) say(UNSTABLE) else replace(k.copy(fixed = !k.fixed))
                        true
                    }
                menu.add("Rename").setOnMenuItemClickListener { renameDialog(k, ::replace); true }
                menu.add("Remove from room").setOnMenuItemClickListener {
                    update(r.copy(devices = r.devices.filter { it.id != k.id }))
                    true
                }
            }
            show()
        }
    }

    private fun unstable(d: KnownDevice) = !d.wifi && RoomLogic.changesAddress(d.id) && RoomLogic.realName(d.label) == null

    /** The most accurate way to place a device: the user is beside it and tapped their spot. */
    private fun placeHere(id: String, e: RoomEntry, replace: (KnownDevice) -> Unit) {
        val here = you
        val h = heard[id]
        when {
            here == null -> say("Tap your spot on the map first, then choose this again.")
            // An older signal was measured somewhere else.
            h == null || h.atMs < youSinceMs -> say("Not heard at this spot yet. Wait here and try again. Wi-Fi can take 30 seconds.")
            else -> {
                val d = KnownDevice(id, e.label, e.wifi, here.first, here.second, 1.0, h.rssi, fixed = true)
                if (unstable(d)) say(UNSTABLE) else replace(d)
            }
        }
    }

    private fun renameDialog(k: KnownDevice, replace: (KnownDevice) -> Unit) {
        val input = EditText(this).apply { setText(k.label); setSingleLine() }
        val pad = (20 * resources.displayMetrics.density).toInt()
        MaterialAlertDialogBuilder(this).setTitle("Rename")
            .setView(LinearLayout(this).apply {
                setPadding(pad, pad / 2, pad, 0)
                addView(input, LinearLayout.LayoutParams(-1, -2))
            })
            .setPositiveButton("Save") { _, _ ->
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { replace(k.copy(label = it)) }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---- Drawing ----

    private fun say(text: String) {
        notice = text
        noticeUntilMs = SystemClock.elapsedRealtime() + 5_000
        render()
    }

    private fun render() {
        val walking = corners != null
        tabs.visibility = if (walking) View.GONE else View.VISIBLE
        findViewById<View>(R.id.sheet).visibility = if (walking) View.GONE else View.VISIBLE
        findViewById<View>(R.id.roomContent).setPadding(
            0, 0, 0, if (walking) 0 else (PEEK_DP * resources.displayMetrics.density).toInt())
        renderMap()
        renderText()
        renderList()
    }

    /** The picked device's place: from today's readings if possible, else where it was saved. */
    private var savedPlace: Pair<KnownDevice, Estimate>? = null
    private fun target(): Estimate? {
        val id = targetId ?: return null
        estimates[id]?.let { return it }
        val k = entries.firstOrNull { it.id == id }?.known ?: return null
        if (k.x == null || k.y == null) return null
        savedPlace?.takeIf { it.first == k }?.let { return it.second }
        return Estimate(k.x, k.y, k.radius, 1, 1, floatArrayOf(0f)).also { savedPlace = k to it }
    }

    private fun pointer(): Pointer? {
        val t = target() ?: return null
        val (x, y) = spot() ?: return null
        return Pointer.from(x, y, if (you == null) guess?.radius ?: 0.0 else 0.0, t)
    }

    /** Runs on every compass change, so it only redraws the map and the arrow. */
    private fun renderMap() {
        val r = room
        map.visibility = if (r == null) View.INVISIBLE else View.VISIBLE
        if (r == null) return compass.point(null, 0.0, false)
        val walk = corners
        val facing = front?.let { f -> heading.degrees?.let { norm360(it - f) } }
        if (walk != null) {
            val c = RoomLogic.CORNERS.getOrNull(walk.size)
            compass.point(null, 0.0, false)
            return map.show(RoomMapView.Scene(
                corner = c?.let { it.second * r.width to it.third * r.length },
                measured = walk.map { it.x to it.y }))
        }
        val p = pointer()
        val here = capture?.let { it.x to it.y } ?: spot()
        val bearing = p?.bearing
        compass.point(if (bearing != null && facing != null) bearing - facing else null, p?.spread ?: 0.0, false)
        map.show(RoomMapView.Scene(
            you = here, youRadius = if (you == null && here != null) guess?.radius ?: 0.0 else 0.0,
            facing = facing, arrow = bearing, target = target(),
            known = r.devices.filter { it.wifi == (tab == Tab.WIFI) && tab != Tab.CELLULAR || it.fixed },
            measured = spots.map { it.x to it.y }))
    }

    private fun renderText() {
        val walk = corners
        val block = blocked()
        val c = capture
        val p = pointer()
        val title = entries.firstOrNull { it.id == targetId }?.label?.let(::nice)
        undo.text = if (walk != null && walk.isEmpty()) "Cancel" else "Undo"
        undo.isEnabled = c == null && (walk != null || spots.isNotEmpty())
        measure.text = when {
            c != null -> "Hold still…"
            room == null -> "New room map"
            walk != null -> "Measure this corner"
            else -> "Measure here"
        }
        measure.isEnabled = room == null || c == null && block == null && (walk != null || spot() != null)

        status.setTextColor(ContextCompat.getColor(this, if (block != null) R.color.warn else R.color.text_primary))
        status.text = when {
            block != null -> block
            room == null -> "No room mapped yet"
            walk != null -> RoomLogic.CORNERS.getOrNull(walk.size)
                ?.let { "Corner ${walk.size + 1} of 4: ${it.first}" } ?: ""
            p != null -> distanceText(p)
            title != null -> title
            else -> changesText()
        }
        val message = notice?.takeIf { SystemClock.elapsedRealtime() < noticeUntilMs }
        detail.text = when {
            block != null -> "Scanning needs Bluetooth, Location and the nearby-devices permission."
            message != null -> message
            room == null -> "Set up a room to see what's in it and what's new."
            c != null && c.needWifi && !c.wifiSeen && SystemClock.elapsedRealtime() - c.startMs > c.minMs ->
                "Waiting for Wi-Fi. This can take 30 seconds."
            c != null -> "Measuring. Stay where you are."
            walk != null -> "Stand in that corner, face the front of the room and tap Measure."
            targetId == null -> "Pick a device from the list to find it."
            p == null && spot() == null && target() != null -> "Tap the map where you're standing to see the way there."
            p == null -> "${spotsHearingTarget()} of 3 readings. Tap your spot, measure, then do it again somewhere else."
            p.bearing == null -> "$title may be close, so there's no clear direction. Look around here."
            estimates[targetId] == null -> "$title was here when you mapped the room. Measure from 3 spots to check."
            else -> "To $title. Tap your new spot as you walk."
        }
    }

    private fun spotsHearingTarget() = spots.count { targetId in it.signals }

    private fun distanceText(p: Pointer): String {
        val far = p.farM.roundToInt().coerceAtLeast(1)
        val near = p.nearM.roundToInt()
        return if (near < 1) "Within about $far m" else "About $near to $far m away"
    }

    private fun changesText(): String {
        val new = entries.count { it.presence == Presence.NEW }
        val moved = entries.count { it.presence == Presence.MOVED }
        return if (new + moved == 0) "Nothing new heard" else
            listOfNotNull("$new new".takeIf { new > 0 }, "$moved may have moved".takeIf { moved > 0 }).joinToString(", ")
    }

    private fun renderList() {
        for (t in listOf(Tab.WIFI, Tab.BLUETOOTH)) {
            val n = entries.count { it.wifi == (t == Tab.WIFI) &&
                    (it.presence == Presence.NEW || it.presence == Presence.MOVED) }
            val item = tabs.getTabAt(t.ordinal) ?: continue
            if (n == 0) item.removeBadge() else item.orCreateBadge.number = n
        }
        val title = findViewById<TextView>(R.id.sheetTitle)
        if (tab == Tab.CELLULAR) {
            title.text = "Cell towers this phone can hear. Phones can't detect or place other phones by their mobile signal, so there's nothing to track here."
            adapter.submitList(towers.mapIndexed { i, t ->
                RoomRow("cell$i", "${t.type} tower" + if (t.inUse) " (in use)" else "",
                    "${bars(t.level)} · ${t.dbm} dBm", R.color.text_secondary, selected = false, selectable = false)
            })
            return
        }
        val rows = entries.filter { it.wifi == (tab == Tab.WIFI) }
        title.text = if (rows.isEmpty()) "Nothing heard yet. Wi-Fi can take 30 seconds." else "Tap a device to find it"
        adapter.submitList(rows.map { e ->
            val words = when (e.presence) {
                Presence.NEW -> "New"
                Presence.UNSURE -> "Can't tell if it's new: it keeps changing its address"
                Presence.MOVED -> "May have moved"
                Presence.KNOWN -> if (e.known?.fixed == true) "Known, stays put" else "Known"
                Presence.MISSING -> "Known, not heard now"
            }
            val signal = e.rssi?.let { " · " + bars(level(it)) } ?: ""
            val tail = if (nice(e.label) != e.label || e.wifi) " · …${e.id.takeLast(5)}" else ""
            RoomRow(e.id, nice(e.label), words + signal + tail,
                if (e.presence == Presence.NEW || e.presence == Presence.MOVED) R.color.warn else R.color.text_secondary,
                selected = e.id == targetId, selectable = true)
        })
    }

    private fun nice(label: String) = when (label) {
        "(hidden)" -> "Hidden network"
        "(unknown)", "" -> "Unnamed device"
        else -> label
    }

    private fun level(rssi: Double) = when {
        rssi >= -55 -> 4
        rssi >= -70 -> 3
        rssi >= -85 -> 2
        else -> 1
    }

    private fun bars(level: Int) = "●".repeat(level.coerceIn(0, 4)) + "○".repeat(4 - level.coerceIn(0, 4))

    private companion object {
        const val PEEK_DP = 150
        const val READING_MS = 5_000L
        const val CORNER_MS = 10_000L
        const val WIFI_WAIT_MS = 40_000L
        const val BLE_FRESH_MS = 6_000L
        const val WIFI_FRESH_MS = 35_000L
        const val BLE_KEEP_MS = 60_000L
        const val WIFI_KEEP_MS = 100_000L
        const val MAX_GUESS_RADIUS_M = 15.0
        const val UNSTABLE = "This device keeps changing its address, so it can't be a fixed point."
        val ROOM_M = 2..300
    }
}
