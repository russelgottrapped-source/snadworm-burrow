package com.example.multitool.nfc

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * Writes an NDEF message to a tag the user taps. Intended for the user's own
 * blank/rewritable tags — the app only writes when the user has explicitly armed
 * a write and then taps a tag. It refuses locked (read-only) tags and never makes
 * a tag permanently read-only.
 */
object NfcWriter {

    fun textMessage(text: String): NdefMessage =
        NdefMessage(NdefRecord.createTextRecord("en", text))

    fun uriMessage(uri: String): NdefMessage =
        NdefMessage(NdefRecord.createUri(uri))

    /** Wi-Fi Simple Config credential record so a phone can tap-to-join. Open network if [pass] blank. */
    fun wifiMessage(ssid: String, pass: String): NdefMessage {
        val open = pass.isBlank()
        val cred = ByteArrayOutputStream().apply {
            tlv(this, 0x1026, byteArrayOf(0x01))                              // network index
            tlv(this, 0x1045, ssid.toByteArray(Charset.forName("UTF-8")))    // SSID
            tlv(this, 0x1003, shortBytes(if (open) 0x0001 else 0x0020))      // auth: Open / WPA2PSK
            tlv(this, 0x100F, shortBytes(if (open) 0x0001 else 0x0008))      // encr: None / AES
            tlv(this, 0x1027, if (open) ByteArray(0) else pass.toByteArray(Charset.forName("UTF-8")))
            tlv(this, 0x1020, ByteArray(6))                                  // MAC (zeros)
        }.toByteArray()
        val payload = ByteArrayOutputStream().apply { tlv(this, 0x100E, cred) }.toByteArray()
        return NdefMessage(NdefRecord.createMime("application/vnd.wfa.wsc", payload))
    }

    /** Write [msg] to [tag]; returns a human-readable result. */
    fun write(tag: Tag, msg: NdefMessage): String {
        val size = msg.toByteArray().size
        Ndef.get(tag)?.let { ndef ->
            return try {
                ndef.connect()
                when {
                    !ndef.isWritable -> "That tag is locked (read-only)."
                    ndef.maxSize < size -> "Tag too small: needs $size B, holds ${ndef.maxSize} B."
                    else -> { ndef.writeNdefMessage(msg); "Wrote $size B to the tag." }
                }
            } catch (e: Exception) {
                "Write failed: ${e.message}"
            } finally {
                runCatching { ndef.close() }
            }
        }
        NdefFormatable.get(tag)?.let { fmt ->
            return try {
                fmt.connect(); fmt.format(msg); "Formatted and wrote $size B to the tag."
            } catch (e: Exception) {
                "Format failed: ${e.message}"
            } finally {
                runCatching { fmt.close() }
            }
        }
        return "This tag can't store NDEF data."
    }

    private fun shortBytes(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun tlv(out: ByteArrayOutputStream, type: Int, value: ByteArray) {
        out.write(type ushr 8); out.write(type and 0xFF)
        out.write(value.size ushr 8); out.write(value.size and 0xFF)
        out.write(value)
    }
}
