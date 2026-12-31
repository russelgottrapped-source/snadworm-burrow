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
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = Store(this)
        scanner = DeviceScanner(this).also {
            it.setListener(this)
            it.seedKnown(store.loadDevices())
        }
        logView = findViewById(R.id.log)

        findViewById<Button>(R.id.btnNfc).setOnClickListener {
            if (NfcReader.isAvailable(this)) log("Tap a tag against the phone…")
            else log("NFC is off or unavailable.")
        }
        findViewById<Button>(R.id.btnScan).setOnClickListener { startScan() }
        findViewById<Button>(R.id.btnIr).setOnClickListener {
            val code = IrRemote.builtIn.first()
            val ok = IrRemote.transmit(this, code)
            log(if (ok) "IR sent: ${code.name}"
                else "No IR emitter on this phone (expected on Galaxy A32).")
        }
        findViewById<Button>(R.id.btnHid).setOnClickListener {
            log(HidTool.run("STRING hello\nENTER"))
        }

        requestPerms()
    }

    private fun requestPerms() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1)
    }

    private fun startScan() {
        log("Scanning BT + Wi-Fi…")
        scanner.startBle()
        scanner.startWifi()
    }

    override fun onUpdate(device: SeenDevice) {
        runOnUiThread {
            if (device.isNew) {
                log("⚠ NEW ${device.kind} ${device.label} [${device.id}] ${device.rssi}dBm")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        NfcReader.enableForeground(this)
    }

    override fun onPause() {
        super.onPause()
        NfcReader.disableForeground(this)
        scanner.stopBle(); scanner.stopWifi()
        store.saveDevices(scanner.snapshot())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        NfcReader.parse(intent)?.let { card ->
            store.saveCard(card)
            log("Card saved: UID ${card.uid}  tech=${card.techList}" +
                    (card.ndefText?.let { "\n  NDEF: $it" } ?: ""))
        }
    }

    private fun log(msg: String) {
        logView.text = "[${fmt.format(Date())}] $msg\n\n${logView.text}"
    }
}
