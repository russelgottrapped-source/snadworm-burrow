package com.example.multitool.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.example.multitool.R
import com.example.multitool.Store
import com.example.multitool.hid.HidTool
import com.example.multitool.ir.IrRemote
import com.example.multitool.nfc.NfcReader
import com.example.multitool.scan.DeviceScanner
import com.example.multitool.scan.SeenDevice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), DeviceScanner.Listener {

    private lateinit var store: Store
    private lateinit var scanner: DeviceScanner
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var scanBtn: Button
    private lateinit var deviceListView: android.widget.LinearLayout
    private lateinit var walletListView: android.widget.LinearLayout
    private var newThisSession = 0
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = Store(this)
        scanner = DeviceScanner(this).also {
            it.setListener(this)
            it.seedKnown(store.loadDevices())
            it.seedIgnored(store.loadIgnored())
        }
        logView = findViewById(R.id.log)
        statusView = findViewById(R.id.status)
        scanBtn = findViewById(R.id.btnScan)
        deviceListView = findViewById(R.id.deviceList)
        walletListView = findViewById(R.id.walletList)

        findViewById<Button>(R.id.btnNfc).setOnClickListener {
            if (NfcReader.isAvailable(this)) log("Hold a tag/card to the back of the phone…")
            else log("NFC is off or unavailable — enable NFC in system settings.")
        }
        scanBtn.setOnClickListener { toggleScan() }
        findViewById<Button>(R.id.btnIr).setOnClickListener {
            val code = IrRemote.builtIn.first()
            val ok = IrRemote.transmit(this, code)
            log(if (ok) "IR sent: ${code.name}"
                else "No IR emitter on this phone — IR can't transmit here.")
        }
        findViewById<Button>(R.id.btnHid).setOnClickListener {
            log(HidTool.run("STRING hello\nENTER"))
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

        // NFC button reflects whether NFC is actually on.
        findViewById<Button>(R.id.btnNfc).text =
            if (NfcReader.isAvailable(this)) "Ready — tap a tag" else "NFC is off"

        refreshStatus()
        renderDevices()
        renderWallet()
        requestPerms()
    }

    // ---- Device list ----
    private fun renderDevices() {
        deviceListView.removeAllViews()
        val devices = scanner.snapshot()
        if (devices.isEmpty()) {
            deviceListView.addView(hint("No devices yet — tap Scan."))
            return
        }
        devices.forEach { d ->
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
                val flag = if (d.isNew) "⚠ " else ""
                text = "$flag${d.kind} · ${d.label}\n${d.id} · ${d.rssi} dBm · ${ago(d.lastSeen)}"
            }
            val ignoreBtn = Button(this).apply {
                text = "Ignore"
                setOnClickListener {
                    scanner.ignore(d.id); store.addIgnored(d.id)
                    log("Ignoring ${d.label} [${d.id}]")
                    renderDevices(); refreshStatus()
                }
            }
            row.addView(info); row.addView(ignoreBtn)
            deviceListView.addView(row)
        }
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
                text = "$title\n${c.tech.joinToString(",")} · ${dateFmt.format(Date(c.at))}"
            }
            val rename = Button(this).apply { text = "Rename"; setOnClickListener { renameDialog(c) } }
            val del = Button(this).apply {
                text = "Delete"
                setOnClickListener {
                    store.deleteCard(c.key); log("Deleted card ${c.uid}")
                    renderWallet(); refreshStatus()
                }
            }
            row.addView(info); row.addView(rename); row.addView(del)
            walletListView.addView(row)
        }
    }

    private fun renameDialog(c: com.example.multitool.StoredCard) {
        val input = android.widget.EditText(this).apply {
            setText(c.label); hint = "Label, e.g. Office badge"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Rename card")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                store.setCardLabel(c.key, input.text.toString().trim()); renderWallet()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hint(s: String) = TextView(this).apply { text = s; textSize = 13f }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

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
            scanner.stopBle(); scanner.stopWifi()
            store.saveDevices(scanner.snapshot())
            scanBtn.text = "Scan BT + Wi-Fi"
            log("Stopped scanning. $newThisSession new device(s) this session.")
            refreshStatus()
            renderDevices()
            return
        }
        // Report anything that will stop the scan from returning results, rather
        // than silently claiming to scan.
        val blocked = mutableListOf<String>()
        if (!hasScanPerms()) blocked += "nearby-devices/location permission (not granted)"
        if (!btEnabled()) blocked += "Bluetooth is off (needed to find BT devices)"
        if (!locationOn()) blocked += "Location is off (Android needs it to list Wi-Fi/BT)"
        if (blocked.isNotEmpty()) {
            log("Can't scan yet:\n  - " + blocked.joinToString("\n  - "))
            return
        }
        newThisSession = 0
        scanner.startBle()
        scanner.startWifi()
        scanBtn.text = "Stop scan"
        log("Scanning BT + Wi-Fi… tap Stop to end. New devices are flagged ⚠.")
        refreshStatus()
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
            if (device.isNew) {
                newThisSession++
                log("⚠ NEW ${device.kind} ${device.label} [${device.id}] ${device.rssi}dBm")
                refreshStatus()
                renderDevices()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        NfcReader.disableForeground(this)
        scanner.stopBle(); scanner.stopWifi()
        store.saveDevices(scanner.snapshot())
        scanBtn.text = "Scan BT + Wi-Fi"
    }

    override fun onResume() {
        super.onResume()
        NfcReader.enableForeground(this)
        refreshStatus()
        renderDevices()
        renderWallet()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        NfcReader.parse(intent)?.let { card ->
            store.saveCard(card)
            log("Card saved: UID ${card.uid}  tech=${card.techList}" +
                    (card.ndefText?.let { "\n  NDEF: $it" } ?: ""))
            refreshStatus()
            renderWallet()
        }
    }

    private fun log(msg: String) {
        logView.text = "[${fmt.format(Date())}] $msg\n\n${logView.text}"
    }
}
