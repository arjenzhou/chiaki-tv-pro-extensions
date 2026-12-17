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

private val PLAYER_LEDS = byteArrayOf(0x04, 0x0a, 0x15, 0x1b, 0x1f)

/** USB HID output report 0x02 for compatible rumble motors, lightbar RGB, player LEDs, and mic mute LED. */
internal fun dualSensePadStateReport(
    motorLeft: Int = 0, motorRight: Int = 0, setMotors: Boolean = false,
    rgb: Int? = null, playerSlot: Int? = null, muteLed: Int? = null
): ByteArray {
    var f0 = 0
    var f1 = 0
    var f2 = 0
    return ByteArray(48).also {
        it[0] = 0x02
        if(setMotors) {
            require(motorLeft in 0..255 && motorRight in 0..255)
            f0 = f0 or 0x03
            f2 = f2 or 0x04
            it[3] = motorRight.toByte()
            it[4] = motorLeft.toByte()
        }
        if(muteLed != null) {
            require(muteLed in 0..2)
            f1 = f1 or 0x01
            it[9] = muteLed.toByte()
        }
        if(playerSlot != null) {
            require(playerSlot in 0..4)
            f1 = f1 or 0x10
            f2 = f2 or 0x01
            it[43] = 0
            it[44] = (PLAYER_LEDS[playerSlot].toInt() or 0x20).toByte()
        }
        if(rgb != null) {
            f1 = f1 or 0x04
            it[45] = ((rgb ushr 16) and 255).toByte()
            it[46] = ((rgb ushr 8) and 255).toByte()
            it[47] = (rgb and 255).toByte()
        }
        it[1] = f0.toByte()
        it[2] = f1.toByte()
        it[39] = f2.toByte()
    }
}

/** USB HID output report 0x02 releasing LED control and turning off mute LED; only silence compatible motors when requested. */
internal fun dualSenseReleaseStateReport(stopMotors: Boolean = false): ByteArray = ByteArray(48).also {
    it[0] = 0x02
    if(stopMotors) {
        it[1] = 0x03
        it[39] = 0x04
    }
    it[2] = 0x09
}

/** USB HID output report 0x02 audio routing, volume, and power-save control helper. */
internal fun dualSenseAudioControlReport(
    headphoneVolume: Int? = null, speakerVolume: Int? = null, micVolume: Int? = null,
    audioControl: Int? = null, audioControl2: Int? = null, powerSave: Int? = null
): ByteArray {
    var f0 = 0
    var f1 = 0
    return ByteArray(48).also {
        it[0] = 0x02
        if(headphoneVolume != null) {
            f0 = f0 or 0x10
            it[5] = headphoneVolume.coerceIn(0, 127).toByte()
        }
        if(speakerVolume != null) {
            f0 = f0 or 0x20
            it[6] = speakerVolume.coerceIn(0, 255).toByte()
        }
        if(micVolume != null) {
            f0 = f0 or 0x40
            it[7] = micVolume.coerceIn(0, 64).toByte()
        }
        if(audioControl != null) {
            f0 = f0 or 0x80
            it[8] = (audioControl and 255).toByte()
        }
        if(powerSave != null) {
            f1 = f1 or 0x02
            it[10] = (powerSave and 255).toByte()
        }
        if(audioControl2 != null) {
            f1 = f1 or 0x80
            it[38] = (audioControl2 and 255).toByte()
        }
        it[1] = f0.toByte()
        it[2] = f1.toByte()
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
