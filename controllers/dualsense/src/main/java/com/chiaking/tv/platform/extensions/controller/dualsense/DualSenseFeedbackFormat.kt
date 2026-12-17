// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

internal fun neutralTrigger() = ByteArray(11).also { it[0] = 0x05 }

/** USB HID output report 0x02. Only the two trigger effects are enabled in this packet. */
internal fun dualSenseTriggerReport(left: ByteArray, right: ByteArray, reduction: Int? = null): ByteArray {
    require(left.size == 11 && right.size == 11)
    return ByteArray(48).also {
        it[0] = 0x02
        it[1] = 0x0c
        if(reduction != null) {
            require(reduction in 0..15)
            it[2] = 0x40
            it[37] = (reduction shl 4).toByte()
        }
        right.copyInto(it, 11)
        left.copyInto(it, 22)
    }
}

/** PS5 sends signed LE 3 kHz stereo. DualSense USB plays the actuators on rear L/R at 48 kHz. */
internal class DualSensePcm {
    private var previousL = 0
    private var previousR = 0
    private var started = false

    fun reset() { started = false }

    fun convert(packet: ByteArray, out: ShortArray): Int {
        if(packet.isEmpty() || packet.size % 4 != 0 || packet.size * 16 > out.size) return 0
        var index = 0
        for(offset in packet.indices step 4) {
            fun pcm(position: Int) = ((packet[position].toInt() and 255) or
                (packet[position + 1].toInt() shl 8)).toShort().toInt()
            val left = pcm(offset)
            val right = pcm(offset + 2)
            if(!started) { previousL = left; previousR = right; started = true }
            for(step in 1..16) {
                out[index++] = 0
                out[index++] = 0
                out[index++] = (previousL + (left - previousL) * step / 16).toShort()
                out[index++] = (previousR + (right - previousR) * step / 16).toShort()
            }
            previousL = left
            previousR = right
        }
        return index
    }
}

internal enum class WriteProgress { DONE, RETRY, INVALID }

/** AudioTrack reports shorts. Only whole four-channel frames can be retained for the next write. */
internal class QuadWrite(val size: Int) {
    init { require(size > 0 && size % 4 == 0) }
    var offset = 0
        private set
    val remaining get() = size - offset

    fun advance(written: Int): WriteProgress {
        if(written < 0 || written > remaining || written % 4 != 0) return WriteProgress.INVALID
        offset += written
        return if(remaining == 0) WriteProgress.DONE else WriteProgress.RETRY
    }
}
