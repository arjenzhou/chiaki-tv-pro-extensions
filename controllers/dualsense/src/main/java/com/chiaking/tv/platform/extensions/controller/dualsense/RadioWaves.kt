// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.transport.RadioSpec.*
import com.chiaking.tv.session.WaveReceipt

/**
 * Owned by the single wireless writer. Preserve the oldest input time through the 30 -> 32
 * conversion. The only look-ahead is one extra 32-frame block. A tail is flushed once.
 */
internal class RadioWaves(private val batch: Boolean) {
    // All bytes in a unit are immutable after submission. A full 32-frame block
    // always consumes the beginning of ONE new 30-frame unit, never its end
    // alone. Until the block is accepted, that whole new unit is still unsent.
    internal class Input(val sequence: Long, val received: Long, val data: ByteArray,
                         val receipt: WaveReceipt?)

    internal data class Write(
        val samples: ByteArray, val at: Long, val padding: Int = 0,
        val prefix: WaveReceipt? = null, val prefixFrames: Int = 0,
        val current: WaveReceipt? = null, val newer: Write? = null,
        val source: Input? = null
    ) {
        val frames get() = samples.size / 2
        val paired get() = samples.size == PAIRED_BYTES

        // Each block straddles at most two source units. Exclude synthetic padding.
        fun account(accepted: Boolean, now: Long = -1L) {
            prefix?.account(prefixFrames, accepted, now)
            val filled = if(newer == null) 32 - padding else 32
            current?.account(filled - prefixFrames, accepted, now)
            newer?.account(accepted, now)
        }
    }

    private val pcm = DualSenseWirelessPcm()
    private val clock = RadioClock(batch)
    private var carry: WaveReceipt? = null
    private var first: Write? = null
    private var second: Write? = null
    private var lastSequence = 0L
    private var lastUnit = -1L
    private var flush = false
    private var inFlight: Write? = null
    var rebuiltUnits = 0L
        private set
    private var expectedNs = -1L
    private var slowUntil = -1L

    val canOffer get() = first == null || (batch && second == null && !flush)

    /** Return the number of incomplete/complete blocks invalidated by a boundary. */
    fun clear(): Int {
        val lost = (if(first != null) 1 else 0) + (if(second != null) 1 else 0) +
            (if(pcm.size > 0) 1 else 0)
        first = null
        second = null
        lastUnit = -1L
        lastSequence = 0L
        flush = false
        slowUntil = -1L
        carry = null
        pcm.reset()
        rejected()
        return lost
    }

    fun offer(sequence: Long, at: Long, bytes: ByteArray, receipt: WaveReceipt? = null): Int {
        check(canOffer)
        inFlight = null
        if(bytes.size != 120) return clear() + 1
        val lost = if(lastUnit >= 0 && (sequence != lastSequence + 1 ||
            at - lastUnit !in 0L..WAVE_MAX_MS.toLong())) clear() else 0
        val oldest = if(pcm.size > 0) lastUnit else at
        lastUnit = at
        lastSequence = sequence
        val prefixFrames = pcm.size / 2
        pcm.packet(bytes, at)?.let {
            append(Write(it, oldest, 0, carry, prefixFrames, receipt,
                source = Input(sequence, at, bytes, receipt)))
        }
        carry = if(pcm.size > 0) receipt else null
        return lost
    }

    private fun append(value: Write) {
        if(first == null) {
            first = value
            // With no carried samples, another 32-frame block takes two 10 ms units.
            // Do not wait for another block. The sample clock still spaces this one.
            if(batch && pcm.size == 0) flush = true
        } else second = value
    }

    /** Count expired blocks, not the surviving part of a split source unit. */
    fun expire(nowMs: Long): Int {
        val head = first
        val next = second
        var lost = 0
        if(head != null && !fresh(head.at, nowMs)) {
            lost = if(next != null && !fresh(next.at, nowMs)) 2 else 1
            if(pcm.size > 0 && !fresh(lastUnit, nowMs)) lost++
            rebuild(head, next, nowMs)
        } else if(pcm.size > 0 && !fresh(lastUnit, nowMs)) {
            pcm.reset()
            carry = null
            lost++
        }
        if(lost > 0) rejected()
        return lost
    }

    private fun fresh(at: Long, nowMs: Long) = nowMs - at in 0L..WAVE_MAX_MS.toLong()

    // The previous carry may already have a prefix on the wire. Never replay
    // that unit. Each new input below started inside the unsubmitted packet.
    // A padded tail has no source of its own. Repacking also replaces all carry,
    // so bytes spanning two blocks are neither lost nor counted twice.
    private fun rebuild(head: Write, next: Write?, nowMs: Long): Boolean {
        first = null
        second = null
        pcm.reset()
        carry = null
        flush = false
        lastSequence = 0
        lastUnit = -1L
        fun retain(unit: Input?) {
            if(unit != null && fresh(unit.received, nowMs)) {
                offer(unit.sequence, unit.received, unit.data, unit.receipt)
                rebuiltUnits++
            }
        }
        retain(head.source)
        retain(next?.source)
        flush = first != null
        return lastUnit >= 0L
    }

    /** Call after draining available input. A zero wait permits exactly one take. */
    fun waitNanos(now: Long, backlog: Boolean = false): Long {
        val idleAt = (lastUnit + TAIL_MS) * NS
        // A rebuilt block must leave promptly (flush). When already idle, attach its
        // remaining unsent samples in the same write. A second call can miss their
        // deadline. Never insert padding ahead of queued inputs or a complete pair.
        val roomForTail = first == null || (batch && second == null)
        if(!backlog && roomForTail && pcm.size > 0 && now >= idleAt) {
            val padding = (WAVE_BYTES - pcm.size) / 2
            append(Write(checkNotNull(pcm.tail()), lastUnit, padding, current = carry))
            carry = null
            flush = true
        }
        val head = first ?: return if(pcm.size > 0) idleAt - now else Long.MAX_VALUE
        if(batch && second == null && !flush) {
            // Preserve a margin for Binder. A single block beats waiting past its deadline.
            val cutoff = minOf(idleAt, (head.at + WAVE_MAX_MS - SERVICE_MARGIN_MS) * NS)
            if(now < cutoff) return cutoff - now
            flush = true
        }
        // A slow radio call can outlast a whole pair. Temporarily give back the
        // extra wait for phase alignment, leaving the existing age limit intact.
        val budget = if(now < slowUntil) BUSY_PAIR_MS else WAVE_MAX_MS - SERVICE_MARGIN_MS
        return clock.due(now, (head.at + budget) * NS) - now
    }

    fun take(): Write {
        val a = checkNotNull(first)
        val b = second
        first = null
        second = null
        flush = false
        val write = if(b == null) a else a.copy(samples = a.samples + b.samples, padding = b.padding, newer = b)
        inFlight = write
        return write
    }

    /**
     * Only for a local timeout or an explicit STALE before the driver wrote anything.
     * Accepted, ambiguous and failed writes are never retried. Keep timestamps,
     * sequence checks, silence/reset boundaries and the original sample levels.
     */
    fun retainFreshSuffix(write: Write, nowMs: Long): Boolean {
        if(inFlight !== write || first != null || second != null) return false
        inFlight = null
        if(nowMs - write.at <= WAVE_MAX_MS) return false
        return rebuild(write, write.newer, nowMs)
    }

    /** Positive start-time overrun in microseconds, never measured across silence or loss. */
    fun accepted(write: Write, startedNs: Long, callNs: Long = 0L): Long? {
        inFlight = null
        val late = if(expectedNs < 0) null else (startedNs - expectedNs).coerceAtLeast(0L) / 1000L
        if(batch && callNs > 64 * NS / 3) slowUntil = startedNs + callNs + 1500 * NS
        expectedNs = if(write.padding > 0) -1L else startedNs + write.frames * NS / 3
        clock.sent(write.frames, startedNs)
        return late
    }

    fun rejected() {
        inFlight = null
        expectedNs = -1L
        // A rejected block reserves nothing. An earlier accepted pair still does.
        clock.clear(keepLastWrite = batch)
    }

    private companion object {
        // The 64-frame radio floor (64 * 0.75 / 3 ms) applies to ready pairs.
        // It is independent of TAIL_MS, which waits for the very last input.
        const val BUSY_PAIR_MS = 16L
        const val TAIL_MS = 19L
        const val SERVICE_MARGIN_MS = 4L
        const val NS = 1_000_000L
    }
}
