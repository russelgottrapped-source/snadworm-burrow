package com.example.multitool.ir

import android.content.Context
import android.hardware.ConsumerIrManager

/**
 * Universal IR remote. Uses Android's ConsumerIrManager, which only works on
 * phones that have a physical IR emitter.
 *
 * NOTE: the Samsung Galaxy A32 has no IR emitter, so hasEmitter() returns false
 * on the test device and transmit() is a no-op there. The code is here so the
 * feature works unchanged on a phone that does have one.
 */
object IrRemote {

    /** A tiny starter set of common device codes. A real build would load a
     *  larger database (e.g. the open LIRC / Flipper-IR community sets). */
    data class IrCode(val name: String, val frequencyHz: Int, val pattern: IntArray)

    val builtIn: List<IrCode> = listOf(
        IrCode("TV Power (NEC generic)", 38000,
            intArrayOf(9000, 4500, 560, 560, 560, 1690, 560, 560, 560, 1690, 560, 1690,
                560, 560, 560, 1690, 560, 1690, 560, 560, 560, 40000)),
        IrCode("Volume Up (NEC generic)", 38000,
            intArrayOf(9000, 4500, 560, 560, 560, 1690, 560, 560, 560, 560, 560, 1690,
                560, 1690, 560, 560, 560, 1690, 560, 560, 560, 40000))
    )

    fun hasEmitter(context: Context): Boolean {
        val mgr = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        return mgr?.hasIrEmitter() == true
    }

    /** Returns true if it actually transmitted, false if the phone has no emitter. */
    fun transmit(context: Context, code: IrCode): Boolean {
        val mgr = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        if (mgr == null || !mgr.hasIrEmitter()) return false
        runCatching { mgr.transmit(code.frequencyHz, code.pattern) }
            .onFailure { return false }
        return true
    }
}
