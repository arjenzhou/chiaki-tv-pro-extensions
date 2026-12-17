// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.transport.RadioPort
import com.chiaking.tv.platform.transport.RadioSpec.PAIRED_BYTES

internal enum class OutputEvent { EFFECT, SAMPLES, PAIRED_SAMPLES, SILENCE, RENEW }

/** Observe semantic calls at the same typed interface as the in-app Bluetooth client. */
internal abstract class RecordingPort : RadioPort {
    abstract fun record(code: OutputEvent, at: Long, payload: ByteArray?, reduction: Int): Int
    override fun triggers(at: Long, program: ByteArray, reduction: Int) =
        record(OutputEvent.EFFECT, at, program, reduction)
    override fun grip(at: Long, samples: ByteArray) =
        record(if(samples.size == PAIRED_BYTES) OutputEvent.PAIRED_SAMPLES else OutputEvent.SAMPLES, at, samples, 0)
    override fun silence() = record(OutputEvent.SILENCE, 0, null, 0)
    override fun renew() = record(OutputEvent.RENEW, 0, null, 0)
}
