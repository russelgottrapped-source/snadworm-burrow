package com.example.multitool.nfc

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Build

/**
 * Reads NFC tags/cards the user taps against the phone and turns them into a
 * catalog entry (a "card" in the wallet). Read-only: captures the UID, the
 * technologies the tag exposes, and any NDEF text/URI payload. It does not
 * attempt to emulate or clone cards.
 */
data class ScannedCard(
    val uid: String,
    val techList: List<String>,
    val ndefText: String?,
    val maxSizeBytes: Int,
    val tagType: String = "",          // human-readable family, e.g. "MIFARE Ultralight · NDEF type2"
    val writable: Boolean? = null,     // NDEF lock state: true=writable, false=locked, null=unknown/no NDEF
    val scannedAt: Long = System.currentTimeMillis()
)

object NfcReader {

    /** Call from Activity.onResume to catch taps while the app is in the foreground. */
    fun enableForeground(activity: Activity) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getActivity(
            activity, 0,
            Intent(activity, activity.javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        adapter.enableForegroundDispatch(activity, pi, null, null)
    }

    fun disableForeground(activity: Activity) {
        NfcAdapter.getDefaultAdapter(activity)?.disableForegroundDispatch(activity)
    }

    fun isAvailable(activity: Activity): Boolean =
        NfcAdapter.getDefaultAdapter(activity)?.isEnabled == true

    /** Parse a tag out of the dispatch intent. Returns null if the intent isn't an NFC tap. */
    fun parse(intent: Intent): ScannedCard? {
        val tag: Tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java) ?: return null
        else
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG) ?: return null

        val uid = tag.id.joinToString(":") { "%02X".format(it) }
        val techs = tag.techList.map { it.substringAfterLast('.') }

        var ndefText: String? = null
        var maxSize = 0
        var writable: Boolean? = null
        var ndefType: String? = null
        runCatching {
            Ndef.get(tag)?.use { ndef ->
                maxSize = ndef.maxSize
                writable = ndef.isWritable
                ndefType = ndef.type   // e.g. org.nfcforum.ndef.type2
                val msg: NdefMessage? = ndef.cachedNdefMessage
                ndefText = msg?.records?.joinToString("\n") { rec ->
                    String(rec.payload).filter { it.isLetterOrDigit() || it.isWhitespace() || it in ":/._-" }
                }
            }
        }
        return ScannedCard(uid, techs, ndefText, maxSize, tagType(techs, ndefType), writable)
    }

    /** Best-effort human-readable tag family from its tech list + NDEF type. */
    private fun tagType(techs: List<String>, ndefType: String?): String {
        val family = when {
            techs.contains("MifareClassic") -> "MIFARE Classic"
            techs.contains("MifareUltralight") -> "MIFARE Ultralight"
            techs.contains("IsoDep") -> "ISO-DEP (14443-4)"
            techs.contains("NfcA") -> "ISO 14443-3A"
            techs.contains("NfcB") -> "ISO 14443-3B"
            techs.contains("NfcF") -> "FeliCa"
            techs.contains("NfcV") -> "ISO 15693"
            else -> techs.firstOrNull() ?: "Unknown"
        }
        val ndef = ndefType?.substringAfterLast('.')?.let { " · NDEF $it" } ?: ""
        return family + ndef
    }
}
