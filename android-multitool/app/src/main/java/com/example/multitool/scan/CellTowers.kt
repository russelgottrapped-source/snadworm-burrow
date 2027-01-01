package com.example.multitool.scan

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager

/** One cell tower this phone can hear. [level] is 0 (none) to 4 (great). */
data class CellTower(val type: String, val level: Int, val dbm: Int, val inUse: Boolean)

/**
 * Cell towers around this phone. That is all Android exposes: a phone can't hear other
 * phones' mobile signal, so nothing here can find a device in a room.
 */
object CellTowers {
    @SuppressLint("MissingPermission") // returns empty without the location permission
    fun read(context: Context): List<CellTower> = runCatching {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        tm.allCellInfo.orEmpty().mapNotNull(::describe).sortedWith(
            compareByDescending<CellTower> { it.inUse }.thenByDescending { it.dbm })
    }.getOrDefault(emptyList())

    private fun describe(c: CellInfo): CellTower? {
        val (type, signal) = when {
            c is CellInfoLte -> "4G" to c.cellSignalStrength
            c is CellInfoWcdma -> "3G" to c.cellSignalStrength
            c is CellInfoGsm -> "2G" to c.cellSignalStrength
            c is CellInfoCdma -> "3G" to c.cellSignalStrength
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c is CellInfoNr -> "5G" to c.cellSignalStrength
            else -> return null
        }
        return CellTower(type, signal.level, signal.dbm, c.isRegistered).takeIf { it.dbm in -160..-20 }
    }
}
