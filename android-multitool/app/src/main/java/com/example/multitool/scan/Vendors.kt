package com.example.multitool.scan

/**
 * Best-effort hardware-vendor label from a MAC/BSSID's OUI (first 3 octets).
 *
 * Two honest caveats, surfaced in the UI:
 *  - Modern phones and BLE trackers (AirTag, SmartTag, many Tiles) rotate a
 *    *random* address, whose top octet has the locally-administered bit set.
 *    Those can't be traced to a vendor, so we label them "random address".
 *  - This is a small curated table, not the full IEEE registry, so an unknown
 *    OUI just shows the raw prefix.
 */
object Vendors {

    // A compact set of common vendors (incl. ones that ship BLE trackers / lots of gear).
    private val OUI: Map<String, String> = mapOf(
        "3C:5A:B4" to "Google", "D4:F5:47" to "Google", "F4:F5:E8" to "Google",
        "F8:0F:F9" to "Nest/Google",
        "00:03:93" to "Apple", "00:0A:95" to "Apple", "00:17:F2" to "Apple",
        "00:1E:C2" to "Apple", "00:25:00" to "Apple", "3C:07:54" to "Apple",
        "A4:83:E7" to "Apple", "AC:BC:32" to "Apple", "DC:A9:04" to "Apple",
        "F0:18:98" to "Apple", "F4:31:C3" to "Apple",
        "00:12:FB" to "Samsung", "00:15:99" to "Samsung", "34:BE:00" to "Samsung",
        "5C:0A:5B" to "Samsung", "8C:77:12" to "Samsung", "E8:50:8B" to "Samsung",
        "00:17:88" to "Philips Hue", "EC:B5:FA" to "Philips Hue",
        "B0:4A:39" to "Tile", "F4:B8:5E" to "Tile",
        "EC:FA:BC" to "Espressif", "A4:CF:12" to "Espressif", "24:0A:C4" to "Espressif",
        "DC:A6:32" to "Raspberry Pi", "B8:27:EB" to "Raspberry Pi", "E4:5F:01" to "Raspberry Pi",
        "FC:A6:67" to "Amazon", "44:65:0D" to "Amazon", "68:37:E9" to "Amazon",
        "00:1A:11" to "Google", "18:B4:30" to "Nest",
        "00:15:5D" to "Microsoft", "C8:3F:26" to "Microsoft",
        "B8:27:EC" to "Intel", "34:13:E8" to "Intel", "7C:7A:91" to "Intel",
        "00:1D:A5" to "Wireless (OUI)", "00:0C:29" to "VMware"
    )

    /** A short vendor/kind hint, or null when nothing useful can be said. */
    fun describe(id: String): String? {
        val mac = id.uppercase()
        val firstOctet = mac.substringBefore(':').toIntOrNull(16) ?: return null
        // Locally-administered bit (0x02) => randomized/private address: no real vendor.
        if (firstOctet and 0x02 != 0) return "random address"
        val oui = mac.take(8)                 // "XX:XX:XX"
        return OUI[oui] ?: "OUI $oui"
    }
}
