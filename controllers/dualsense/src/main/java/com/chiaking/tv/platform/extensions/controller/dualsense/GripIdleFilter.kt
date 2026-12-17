// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

/**
 * Optional, writer-owned gate on complete signed 8-bit stereo blocks. Never inspect
 * controls or infer an effect from them. An active block passes through byte for byte.
 */
internal class GripIdleFilter {
    enum class Decision { FORWARD, SKIP, SILENCE }
    private var lastActive = -1L

    fun reset() { lastActive = -1L }

    fun decide(samples: ByteArray, nowMs: Long): Decision {
        require(samples.size == 64 || samples.size == 128)
        if(nowMs < lastActive) reset()
        // Check each 32-frame block and side separately. A one-sided onset in the
        // second half of a pair should not be averaged away by the first half.
        for(base in samples.indices step 64) for(side in 0..1) {
            if(active(samples, base + side)) {
                lastActive = nowMs
                return Decision.FORWARD
            }
        }
        if(lastActive < 0L) return Decision.SKIP
        if(nowMs - lastActive <= 300L) return Decision.FORWARD
        reset()
        return Decision.SILENCE
    }

    private fun active(samples: ByteArray, offset: Int): Boolean {
        var sum = 0
        var squares = 0
        var min = 127
        var max = -128
        for(i in offset until offset + 64 step 2) {
            val x = samples[i].toInt()
            min = minOf(x, min)
            max = maxOf(x, max)
            sum += x
            squares += x * x
        }
        // Experimental S8 thresholds, not controller specifications. Measure AC
        // independently per channel and preserve short edges as well as textures.
        return max - min >= 6 || 32 * squares - sum * sum >= 4 * 32 * 32
    }
}
