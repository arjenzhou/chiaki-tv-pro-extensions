// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.HostFeedback
import com.chiaking.tv.session.TriggerKind
import com.chiaking.tv.session.TriggerProgram

/** Always sanitize each side independently. Do not synthesize forces from position or audio. */
internal fun TriggerProgram.actuatorProgram() =
    if(kind == TriggerKind.OFF) neutralTrigger() else payloadOrNull() ?: neutralTrigger()

/** High nibble of the motor reduction byte, following chiaki-ng. OFF is handled by sending 05. */
internal fun EffectLevel.triggerReduction() = when(this) {
    EffectLevel.MEDIUM -> 6
    EffectLevel.WEAK -> 9
    else -> 0
}

internal fun HostFeedback.Triggers.nativePair(level: EffectLevel): ByteArray {
    if(level.percent == 0) return neutralTrigger() + neutralTrigger()
    return left.actuatorProgram() + right.actuatorProgram()
}

/** One known 64-byte USB report, including report id. Do not retain the other input fields. */
internal fun actuatorStatus(report: ByteArray): String? {
    if(report.size != 64 || report[0] != 1.toByte()) return null
    fun side(index: Int, family: Int): String {
        val value = report[index].toInt() and 255
        val stage = value ushr 4
        return when(family) {
            1 -> when(stage) { 0 -> "resist_ready"; 1 -> "resist_active"; else -> "unknown" }
            2 -> when(stage) { 0 -> "detent_ready"; 1 -> "detent_pulling"; 2 -> "detent_passed"; else -> "unknown" }
            3 -> when(stage) { 0 -> "vibration_ready"; 1 -> "vibration_active"; else -> "unknown" }
            else -> "unknown"
        }
    }
    val codes = report[48].toInt() and 255
    return side(43, codes ushr 4) + "/" + side(42, codes and 15)
}

/** Extract battery percentage from a 64-byte USB Input report 0x01 (status[0] at byte 53). */
internal fun usbBatteryPercent(report: ByteArray): Int? {
    if(report.size != 64 || report[0] != 1.toByte()) return null
    val status = report[53].toInt() and 255
    val level = status and 15
    val state = status ushr 4
    return when(state) {
        0, 1 -> if(level <= 10) minOf(level * 10 + 5, 100) else null
        2 -> 100
        else -> null
    }
}

internal data class DualSenseImuCalibration(
    val gyroPitchBias: Int, val gyroYawBias: Int, val gyroRollBias: Int,
    val gyroPitchScale: Float, val gyroYawScale: Float, val gyroRollScale: Float,
    val accelXBias: Int, val accelYBias: Int, val accelZBias: Int,
    val accelXScale: Float, val accelYScale: Float, val accelZScale: Float
)

/** Parse 41-byte USB Feature Report 0x05 factory IMU calibration (hid-playstation layout). */
internal fun parseImuCalibration(feature: ByteArray): DualSenseImuCalibration? {
    if(feature.size < 35 || feature[0] != 5.toByte()) return null
    fun s16(i: Int) = ((feature[i].toInt() and 255) or (feature[i + 1].toInt() shl 8)).toShort().toInt()
    val pitchBias = s16(1)
    val yawBias = s16(3)
    val rollBias = s16(5)
    val pitchPlus = s16(7); val pitchMinus = s16(9)
    val yawPlus = s16(11); val yawMinus = s16(13)
    val rollPlus = s16(15); val rollMinus = s16(17)
    val speedPlus = s16(19); val speedMinus = s16(21)
    val accXPlus = s16(23); val accXMinus = s16(25)
    val accYPlus = s16(27); val accYMinus = s16(29)
    val accZPlus = s16(31); val accZMinus = s16(33)
    val speed2x = speedPlus + speedMinus
    val pitchDen = pitchPlus - pitchMinus
    val yawDen = yawPlus - yawMinus
    val rollDen = rollPlus - rollMinus
    val accXRange = accXPlus - accXMinus
    val accYRange = accYPlus - accYMinus
    val accZRange = accZPlus - accZMinus
    if(speed2x == 0 || pitchDen == 0 || yawDen == 0 || rollDen == 0 ||
        accXRange == 0 || accYRange == 0 || accZRange == 0) return null
    return DualSenseImuCalibration(
        gyroPitchBias = pitchBias, gyroYawBias = yawBias, gyroRollBias = rollBias,
        gyroPitchScale = speed2x.toFloat() / pitchDen.toFloat(),
        gyroYawScale = speed2x.toFloat() / yawDen.toFloat(),
        gyroRollScale = speed2x.toFloat() / rollDen.toFloat(),
        accelXBias = accXPlus - accXRange / 2,
        accelYBias = accYPlus - accYRange / 2,
        accelZBias = accZPlus - accZRange / 2,
        accelXScale = 2f / accXRange.toFloat(),
        accelYScale = 2f / accYRange.toFloat(),
        accelZScale = 2f / accZRange.toFloat()
    )
}

/** 30 incoming frames per 10 ms vs 32 frames per radio report. Preserve order and channel sign.
 * At most one complete report per input unit. An idle flush pads just the last report once. */
internal class DualSenseWirelessPcm {
    private val pending = ByteArray(64)
    var size = 0
        private set
    private var lastTime = -1L
    var discontinuities = 0
        private set

    fun reset() {
        size = 0
        lastTime = -1L
        pending.fill(0)
    }

    fun packet(data: ByteArray, timeMs: Long): ByteArray? {
        if(data.size != 120) {
            discontinuities++
            reset()
            return null
        }
        if(lastTime >= 0 && timeMs - lastTime !in 0..35L) {
            discontinuities++
            reset()
        }
        lastTime = timeMs
        var complete: ByteArray? = null
        for(i in data.indices step 2) {
            val x = (data[i].toInt() and 255) or (data[i+1].toInt() shl 8)
            val rounded = (x + if(x >= 0) 128 else -128) / 256
            pending[size++] = rounded.coerceIn(-128, 127).toByte()
            if(size == 64) {
                complete = pending.copyOf()
                size = 0
            }
        }
        return complete
    }

    fun tail(): ByteArray? {
        if(size == 0) return null
        val padded = ByteArray(64)
        pending.copyInto(padded, endIndex = size)
        reset()
        return padded
    }
}

/**
 * Use the 3 kHz sample clock for both modes. Sending the last single block in a
 * batch as soon as it arrives leaves an avoidable gap before the next pair.
 * Respect the oldest sample's deadline and the minimum interval after a stall.
 */
internal class RadioClock(private val batch: Boolean = false) {
    private var origin = -1L
    private var frames = 0L
    private var earliest = 0L
    private var scheduled = 0L

    fun clear(keepLastWrite: Boolean = false) {
        origin = -1L
        frames = 0
        // Discarding queued samples cannot free time already used by a radio write.
        if(!keepLastWrite) earliest = 0L
    }

    fun due(now: Long, deadline: Long = Long.MAX_VALUE): Long {
        val next = origin + frames * 1_000_000L / 3L
        if(origin < 0 || now - next > 10_666_667L) {
            origin = now
            frames = 0
        }
        val target = origin + frames * 1_000_000L / 3L
        scheduled = maxOf(now, earliest, if(batch) minOf(target, deadline) else target)
        return scheduled
    }

    fun sent(count: Int = 32, at: Long = scheduled) {
        frames += count
        earliest = at + count * (if(batch) 750_000L else 875_000L) / 3L
    }
}
