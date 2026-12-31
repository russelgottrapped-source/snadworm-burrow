package com.example.multitool.hid

import java.io.File

/**
 * USB HID keyboard automation — runs a short, user-written keystroke script
 * against a device the user owns or is explicitly authorized to test (e.g.
 * automating setup on your own PC).
 *
 * Requirements (why this is inert on a stock A32):
 *  - The phone must expose a USB HID gadget at /dev/hidg0, which requires ROOT
 *    and a kernel/configfs USB-gadget setup. A stock, unrooted Galaxy A32
 *    cannot present itself as a USB keyboard, so isSupported() is false there.
 *
 * This runs only scripts the user types in the app. It does not auto-run on
 * connect, hide itself, or exfiltrate data — it is a visible, manual tool.
 */
object HidTool {

    private const val HID_DEV = "/dev/hidg0"

    fun isSupported(): Boolean = File(HID_DEV).let { it.exists() && it.canWrite() }

    /**
     * Minimal script: one command per line.
     *   STRING <text>   -> type literal text
     *   ENTER            -> press Enter
     *   DELAY <ms>       -> wait
     * Returns a human-readable log of what ran (or why it couldn't).
     */
    fun run(script: String): String {
        if (!isSupported()) {
            return "HID keyboard not available on this device.\n" +
                    "Needs root + a /dev/hidg0 USB gadget. The Galaxy A32 (stock) can't do this."
        }
        val log = StringBuilder()
        File(HID_DEV).outputStream().use { out ->
            script.lineSequence().forEach { raw ->
                val line = raw.trim()
                when {
                    line.startsWith("STRING ", true) -> {
                        val text = line.substring(7)
                        text.forEach { c -> keyReports(c).forEach { out.write(it) } }
                        log.append("typed: $text\n")
                    }
                    line.equals("ENTER", true) -> {
                        out.write(report(0x28)); out.write(empty()); log.append("ENTER\n")
                    }
                    line.startsWith("DELAY ", true) -> {
                        val ms = line.substring(6).trim().toLongOrNull() ?: 0
                        Thread.sleep(ms); log.append("delay ${ms}ms\n")
                    }
                    line.isBlank() -> {}
                    else -> log.append("skipped (unknown): $line\n")
                }
            }
        }
        return log.toString()
    }

    // --- very small US-layout key mapping (letters/space only, enough to demo) ---
    private fun keyReports(c: Char): List<ByteArray> {
        val lower = c.lowercaseChar()
        val usage = when {
            lower in 'a'..'z' -> 0x04 + (lower - 'a')
            c == ' '          -> 0x2C
            else              -> return emptyList()
        }
        val shift = c.isUpperCase()
        return listOf(report(usage, shift), empty())
    }

    private fun report(usage: Int, shift: Boolean = false): ByteArray =
        byteArrayOf(if (shift) 0x02 else 0x00, 0x00, usage.toByte(), 0, 0, 0, 0, 0)

    private fun empty(): ByteArray = ByteArray(8)
}
