package com.example.multitool.scan

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build

/** What the user has to fix before [kind] devices can be heard, or null if nothing. */
fun Context.whyCantSearch(kind: SeenDevice.Kind): String? {
    if (kind == SeenDevice.Kind.BLE) {
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (mgr?.adapter?.isEnabled != true) return "Turn Bluetooth on to search"
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED)
            return "Grant the nearby-devices permission"
    }
    if (kind == SeenDevice.Kind.WIFI) {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm?.isWifiEnabled != true) return "Turn Wi-Fi on to search"
    }
    val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    val locOn = lm != null && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
    return if (locOn) null else "Turn Location on to search"
}
