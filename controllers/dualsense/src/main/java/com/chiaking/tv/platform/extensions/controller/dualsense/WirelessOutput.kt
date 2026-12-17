// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.controller.NativeFeedbackOutput
import com.chiaking.tv.platform.transport.RadioSpec.*
import com.chiaking.tv.platform.transport.RadioPort
import com.chiaking.tv.platform.transport.radioStatus
import com.chiaking.tv.session.DiagnosticRoute
import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.FeedbackDelivery
import com.chiaking.tv.session.FeedbackMailbox
import com.chiaking.tv.session.FeedbackPacing
import com.chiaking.tv.session.FeedbackPacking
import com.chiaking.tv.session.HostFeedback
import com.chiaking.tv.session.WaveReceipt
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One bounded writer. No Android service calls occur on JNI, audio, or UI threads. */
internal class WirelessOutput @JvmOverloads constructor(
    private val port: RadioPort?, private val triggers: Boolean, private val tactile: Boolean,
    initial: DiagnosticRoute, private val fault: () -> Unit,
    private val nano: () -> Long,
    private val packing: FeedbackPacking = FeedbackPacking.SINGLE,
    suppressIdle: Boolean = false
) : NativeFeedbackOutput {
    private class Control(val data: ByteArray, val level: Int, val at: Long, val generation: Int)
    private class UnitFrame(val data: ByteArray, val sequence: Long, val at: Long, val generation: Int,
        val receipt: WaveReceipt?)
    private val wake = ArrayBlockingQueue<Boolean>(1)
    private val controls = FeedbackMailbox<Control>(5)
    // A synchronous write can span four arrivals in the existing 35 ms freshness window.
    private val units = FeedbackMailbox<UnitFrame>(if(packing == FeedbackPacking.PAIRED) 4 else 3)
    private val controlGeneration = AtomicInteger()
    private val waveGeneration = AtomicInteger()
    private val seq = AtomicLong()
    private val idle = if(tactile && suppressIdle) GripIdleFilter() else null
    private val idleBlocks = AtomicLong()
    private val evictedUnits = AtomicLong()
    @Volatile private var rebuiltUnits = 0L
    private val idleStops = AtomicLong()
    private val quietStops = AtomicLong()
    private val dropped = AtomicInteger()
    private val droppedControls = AtomicInteger()
    private val sent = AtomicInteger()
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val retired = CountDownLatch(1)
    @Volatile private var delay = 0
    @Volatile private var failure: DiagnosticRoute? = if(port == null) initial else null
    @Volatile private var controlStatus = initial
    @Volatile private var streamStatus = initial
    @Volatile private var lastMedia = -1000L

    override val transport = "bluetooth"
    private val running get() = started.get() && !closed.get() && failure == null
    override val hasTriggers get() = triggers && running
    override val pcmActive get() = tactile && running && millis() - lastMedia in 0L until QUIET_MS
    override val pcmStatus get() = if(!tactile) DiagnosticRoute.OFF else failure ?: streamStatus
    override val triggerStatus get() = if(!triggers) DiagnosticRoute.OFF else failure ?: controlStatus
    // Re-open only after a fresh, unambiguous attachment or a new foreground session.
    override val needsRebind = false
    // Totals apply only to this binding. Never log individual samples, addresses or button times.
    private var singles = 0L
    private var pairs = 0L
    private var padding = 0L
    private var late = 0L
    private var retained = 0L
    private var totalNs = 0L
    private var peakNs = 0L
    private var intervals = 0L
    private var gaps = 0L
    private var maxLateUs = 0L
    @Volatile private var triggerWait = 0L

    @Synchronized private fun expired(count: Int) {
        late += count
        dropped.addAndGet(count)
    }

    private fun onStale(waves: RadioWaves, write: RadioWaves.Write) {
        val now = millis()
        val kept = waves.retainFreshSuffix(write, now)
        rebuiltUnits = waves.rebuiltUnits
        val intact = kept && write.newer?.let { now - it.at in 0L..WAVE_MAX_MS.toLong() } == true
        if(intact) synchronized(this) { retained++ }
        expired(write.frames / 32 - if(intact) 1 else 0)
        waves.rejected()
    }

    @Synchronized private fun record(write: RadioWaves.Write, elapsed: Long, overrunUs: Long?) {
        if(write.paired) pairs++ else singles++
        padding += write.padding
        totalNs += elapsed
        peakNs = maxOf(peakNs, elapsed)
        if(overrunUs != null) {
            intervals++
            if(overrunUs > 4000L) gaps++
            maxLateUs = maxOf(maxLateUs, overrunUs)
        }
    }

    @Synchronized override fun delivery() = FeedbackDelivery(dropped.get(), 0, droppedControls.get(),
        (singles + pairs * 2) * 32, delay, sent.get(),
        if(tactile && port != null) FeedbackPacing(packing, singles, pairs, late, padding,
            totalNs / maxOf(1L, singles + pairs) / 1000, peakNs / 1000, triggerWait,
            idle?.let { idleBlocks.get() }, idleStops.get(), intervals, gaps, maxLateUs, retained, quietStops.get(),
            evictedUnits.get(), rebuiltUnits) else null)

    private companion object {
        const val NS = 1_000_000L
        // Use the existing active horizon. A pair spans at most 21.34 ms.
        const val QUIET_MS = 90L
    }
    private fun millis() = nano() / 1_000_000L

    override fun submitTriggers(pair: HostFeedback.Triggers, level: EffectLevel): Boolean {
        if(!hasTriggers) return false
        val data = pair.nativePair(level)
        val stop = data[0] == 5.toByte() && data[11] == 5.toByte()
        return queueControl(data, if(stop) 0 else level.triggerReduction(), stop)
    }

    private fun queueControl(data: ByteArray, reduction: Int, stop: Boolean): Boolean {
        if(!hasTriggers) return false
        if(stop) {
            controlGeneration.incrementAndGet()
            droppedControls.addAndGet(controls.clear())
        }
        if(controls.offer(Control(data, reduction, millis(), controlGeneration.get())))
            droppedControls.incrementAndGet()
        wake.offer(true)
        return true
    }

    override fun releaseTriggers() {
        queueControl(neutralTrigger() + neutralTrigger(), 0, true)
    }

    override fun submitPcm(data: ByteArray) = submitPcm(data, null)

    override fun submitPcm(data: ByteArray, receipt: WaveReceipt?) {
        if(!tactile || !running) return
        val sequence = seq.incrementAndGet()
        if(data.size != 120) { dropped.incrementAndGet(); return }
        receipt?.routed = true
        if(units.offer(UnitFrame(data.copyOf(), sequence, millis(), waveGeneration.get(), receipt))) {
            evictedUnits.incrementAndGet()
            dropped.incrementAndGet()
        }
        wake.offer(true)
    }

    override fun silencePcm() {
        if(!tactile || !running) return
        waveGeneration.incrementAndGet()
        dropped.addAndGet(units.clear())
        wake.offer(true)
    }

    override fun setActive(value: Boolean) {
        if(!value) { close(); return }
        startWriter()
    }

    private fun startWriter() {
        if(!started.compareAndSet(false, true)) return
        val channel = port ?: run { retired.countDown(); return }
        Thread({
            try {
                runLoop(channel)
            } catch(_: Exception) {
                failure = DiagnosticRoute.LINK_LOST
            } finally {
                dropped.addAndGet(units.clear())
                droppedControls.addAndGet(controls.clear())
                runCatching { channel.close() }
                retired.countDown()
                if(failure != null && !closed.get()) fault()
            }
        }, "pad-output").start()
    }

    private fun accepted(code: Int): Boolean {
        if(code == OK) return true
        if(code != STALE) failure = radioStatus(code)
        return false
    }

    private fun writeEffect(channel: RadioPort, control: Control) {
        if(control.generation != controlGeneration.get() || !running) {
            droppedControls.incrementAndGet()
            return
        }
        val age = millis() - control.at
        triggerWait = maxOf(triggerWait, age)
        val expired = age !in 0L..EFFECT_MAX_MS.toLong()
        val status = if(expired) STALE else channel.triggers(control.at, control.data, control.level)
        if(accepted(status)) {
            sent.incrementAndGet()
            controlStatus = if(control.data[0] == 5.toByte() && control.data[11] == 5.toByte())
                DiagnosticRoute.RESET else DiagnosticRoute.WRITE_ACCEPTED
        } else {
            droppedControls.incrementAndGet()
            if(status == STALE && !controls.hasItems() && running) {
                val result = channel.triggers(millis(), neutralTrigger() + neutralTrigger())
                controlStatus = if(accepted(result)) DiagnosticRoute.RESET else DiagnosticRoute.WRITE_FAILED
            }
        }
    }

    private fun runLoop(channel: RadioPort) {
        val waves = RadioWaves(packing == FeedbackPacking.PAIRED)
        var waveStamp = 0
        var keepAt = millis() + 800
        try {
            while(running) {
                if(waveGeneration.get() != waveStamp) {
                    waveStamp = waveGeneration.get()
                    idle?.reset()
                    dropped.addAndGet(waves.clear())
                    lastMedia = -1000
                    streamStatus = DiagnosticRoute.READY
                    if(!accepted(channel.silence())) break
                }
                // No effect is held until a second media block arrives. A reset also invalidates
                // queued programs from the previous generation.
                val control = controls.poll()
                if(control != null) writeEffect(channel, control)
                if(!running) break
                if(millis() >= keepAt) {
                    if(!accepted(channel.renew())) break
                    keepAt = millis() + 800
                }
                if(waveStamp != waveGeneration.get()) continue
                if(tactile) {
                    while(waves.canOffer && running && waveGeneration.get() == waveStamp) {
                        val input = units.poll() ?: break
                        if(input.generation != waveStamp || millis() - input.at !in 0L..WAVE_MAX_MS.toLong()) {
                            dropped.addAndGet(1 + waves.clear())
                            continue
                        }
                        val lost = waves.offer(input.sequence, input.at, input.data, input.receipt)
                        if(lost > 0) dropped.addAndGet(lost)
                    }
                }
                if(!running) break
                if(waveStamp != waveGeneration.get()) continue
                val now = nano()
                val expiredBlocks = waves.expire(now / NS)
                if(expiredBlocks > 0) {
                    rebuiltUnits = waves.rebuiltUnits
                    expired(expiredBlocks)
                }
                // An expired block may have freed a slot. Drain it before deciding the
                // source has gone idle, otherwise a busy link periodically inserts zeros.
                val backlog = units.hasItems()
                if(waves.canOffer && backlog) continue
                val wait = waves.waitNanos(now, backlog)
                if(wait == 0L) {
                    // A blocking control or keep-alive can outlast an incoming reset. Check
                    // again before consuming the wave. Consecutive same-generation effects
                    // still yield to ready media so a sustained trigger cannot starve the grip.
                    if(controls.hasItems() &&
                        (control == null || control.generation != controlGeneration.get())) continue
                    val write = waves.take()
                    val start = nano()
                    val blocks = write.frames / 32
                    val age = start / NS - write.at
                    delay = age.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                    if(waveStamp != waveGeneration.get() || !running) {
                        dropped.addAndGet(blocks)
                        waves.rejected()
                    } else if(age !in 0L..WAVE_MAX_MS.toLong()) {
                        onStale(waves, write)
                    } else {
                        val decision = idle?.decide(write.samples, start / NS)
                        if(decision != null && decision != GripIdleFilter.Decision.FORWARD) {
                            write.account(false)
                            idleBlocks.addAndGet(blocks.toLong())
                            waves.rejected() // No radio interval to reserve.
                            if(decision == GripIdleFilter.Decision.SILENCE) {
                                if(!accepted(channel.silence())) break
                                idleStops.incrementAndGet()
                                lastMedia = -1000
                                streamStatus = DiagnosticRoute.READY
                            }
                            continue
                        }
                        val result = channel.grip(write.at, write.samples)
                        val elapsed = (nano() - start).coerceAtLeast(0)
                        if(accepted(result)) {
                            streamStatus = DiagnosticRoute.WRITE_ACCEPTED
                            lastMedia = millis()
                            write.account(true, lastMedia)
                            record(write, elapsed, waves.accepted(write, start, elapsed))
                        } else if(result == STALE) {
                            onStale(waves, write)
                        } else {
                            dropped.addAndGet(blocks)
                            waves.rejected()
                        }
                    }
                    continue
                }
                if(controls.hasItems() || (waves.canOffer && units.hasItems())) continue
                // A stopped source need not send quiet PCM. Only arm after a successful
                // media write, and let real samples (including a padded tail) go first.
                val quietIn = if(wait == Long.MAX_VALUE && lastMedia >= 0L)
                    (lastMedia + QUIET_MS) * NS - now else Long.MAX_VALUE
                if(quietIn <= 0L) {
                    if(!running || waveGeneration.get() != waveStamp ||
                        controls.hasItems() || units.hasItems()) continue
                    if(!accepted(channel.silence())) break
                    lastMedia = -1000L
                    quietStops.incrementAndGet()
                    idle?.reset()
                    waves.clear()
                    streamStatus = DiagnosticRoute.READY
                    continue
                }
                val sleep = minOf(wait, quietIn, keepAt * NS - now)
                if(sleep > 0L) wake.poll(sleep, TimeUnit.NANOSECONDS)
            }
        } finally {
            dropped.addAndGet(waves.clear())
        }
    }

    override fun close() {
        if(closed.compareAndSet(false, true)) {
            wake.offer(true)
            startWriter() // An open completed after the foreground session had already ended.
        }
    }

    override fun awaitClosed(): Boolean = retired.await(400, TimeUnit.MILLISECONDS)
}
