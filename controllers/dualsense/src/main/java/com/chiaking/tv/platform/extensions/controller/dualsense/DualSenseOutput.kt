// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.controller.ControllerUsbExtension
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.controller.NativeFeedbackOutput
import com.chiaking.tv.platform.transport.UsbConnection
import com.chiaking.tv.platform.transport.UsbPcmFormat
import com.chiaking.tv.session.DiagnosticRoute
import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.FeedbackDelivery
import com.chiaking.tv.session.FeedbackMailbox
import com.chiaking.tv.session.HostFeedback
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class DualSenseUsbExtension(private val model: DualSenseDevices.Model) : ControllerUsbExtension {
    override val rule = HardwareRule("usb." + model.key, model.label)
    override fun matchesIds(vendor: Int, product: Int) = model.matchesIds(vendor, product)
    override fun conflictsWithUsb(vendor: Int, product: Int) = DualSenseDevices.matchesIds(vendor, product)
    override fun matchesAudioName(name: String) = model.compatibleAudioName(name)

    override val pcmFormat = UsbPcmFormat(rate = 48000, channels = 4)

    override fun output(connection: UsbConnection, fault: () -> Unit): NativeFeedbackOutput =
        DualSenseOutput(connection, fault)
}

/** Owns the controller protocol and scheduling. USB and audio I/O are provided by the host. */
internal class DualSenseOutput(
    private val opening: UsbConnection, private val fault: () -> Unit,
    private val now: () -> Long = opening.elapsedMillis
) : NativeFeedbackOutput {
    private val audio = opening.audio
    private val usb = opening.hid
    private val pcmLane = ScheduledThreadPoolExecutor(1)
    private val triggerLane = ScheduledThreadPoolExecutor(1)
    private val pcm = FeedbackMailbox<TimedPcm>(3)
    private val trigger = AtomicReference<TriggerWrite?>()
    private val pcmQueued = AtomicBoolean()
    private val triggerQueued = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val active = AtomicBoolean()
    private val epoch = AtomicLong()
    private val resampler = DualSensePcm()
    private val quad = ShortArray(480 * 4 * 4)
    private val silence = ShortArray(1920 * 4)
    private val faultSent = AtomicBoolean()
    private val audible = AtomicBoolean()
    private var currentPcm: TimedPcm? = null
    private var progress: QuadWrite? = null
    @Volatile private var lastAccepted = Long.MIN_VALUE / 2
    @Volatile private var routeVerified = false
    @Volatile private var pcmWrite = opening.pcmStatus
    @Volatile private var triggerWrite = opening.triggerStatus
    private val pcmDropped = AtomicInteger()
    private val pcmShortWrites = AtomicInteger()
    private val pcmFramesWritten = AtomicLong()
    private val pcmQueueDelayMs = AtomicInteger()
    private val triggerDropped = AtomicInteger()
    private val triggerWrites = AtomicInteger()
    private val routeListener: () -> Unit = {
        if(!routed()) {
            muteTrack()
            routeVerified = false
            if(active.get() && !closed.get()) enqueue(pcmLane) { routeLost() }
        }
    }

    private data class TimedPcm(val data: ByteArray, val time: Long, val epoch: Long)
    private data class TriggerWrite(val data: ByteArray, val time: Long, val epoch: Long)

    init {
        audio?.onRouteChanged(routeListener)
    }

    override val transport get() = "usb"
    override val hasTriggers get() = usb != null && active.get() && !closed.get() &&
        triggerWrite != DiagnosticRoute.WRITE_FAILED
    private val probePending = AtomicBoolean()
    @Volatile private var nextProbe = 0L
    @Volatile private var reading = "unknown"
    @Volatile private var sampledAt = -1L

    // Only diagnostics polls an already granted and non-forcibly owned HID interface.
    // Read the current Input report (not the interrupt queue). Never store buttons or motion.
    override fun requestReadback() {
        val connection = usb ?: return
        if(!hasTriggers || trigger.get() != null || now() < nextProbe ||
            !probePending.compareAndSet(false, true)) return
        val stamp = epoch.get()
        if(!enqueue(triggerLane) {
            try {
                if(!valid(stamp) || trigger.get() != null) return@enqueue
                val buffer = ByteArray(64)
                val bytes = runCatching {
                    connection.readInput(1, buffer, 12)
                }.getOrDefault(-1)
                val status = if(bytes == buffer.size) actuatorStatus(buffer) else null
                buffer.fill(0)
                if(!valid(stamp)) return@enqueue
                reading = status ?: "unavailable"
                sampledAt = now()
                nextProbe = if(status == null) Long.MAX_VALUE else sampledAt + 250
            } finally { probePending.set(false) }
        }) probePending.set(false)
    }

    override fun readback() = when {
        !hasTriggers -> "unknown"
        reading == "unavailable" -> reading
        sampledAt < 0L || now() - sampledAt > 1100L -> "unknown"
        else -> reading
    }

    override val pcmActive get() = routeVerified && active.get() && !closed.get() &&
        now() - lastAccepted < 90
    override val pcmStatus get() = pcmWrite
    override val triggerStatus get() = triggerWrite
    override val needsRebind get() = pcmWrite == DiagnosticRoute.ROUTE_MISSING ||
        pcmWrite == DiagnosticRoute.WRITE_FAILED || triggerWrite == DiagnosticRoute.WRITE_FAILED
    override fun delivery() = FeedbackDelivery(pcmDropped.get(), pcmShortWrites.get(), triggerDropped.get(),
        pcmFramesWritten.get(), pcmQueueDelayMs.get(), triggerWrites.get())
    private fun routed() = runCatching { audio?.routed() == true }.getOrDefault(false)
    private fun valid(stamp: Long) = active.get() && !closed.get() && epoch.get() == stamp

    override fun submitPcm(data: ByteArray) {
        if(audio == null || !active.get() || closed.get()) return
        if(pcm.offer(TimedPcm(data, now(), epoch.get()))) pcmDropped.incrementAndGet()
        pumpPcm()
    }

    override fun submitTriggers(pair: HostFeedback.Triggers, level: EffectLevel): Boolean {
        val data = pair.nativePair(level)
        return enqueueTriggers(data.copyOfRange(0, 11), data.copyOfRange(11, 22), level.triggerReduction())
    }

    override fun silencePcm() {
        val track = audio ?: return
        if(closed.get()) return
        val stamp = epoch.get()
        pcmDropped.addAndGet(pcm.clear())
        muteTrack()
        enqueue(pcmLane) {
            if(!valid(stamp)) return@enqueue
            currentPcm = null
            progress = null
            lastAccepted = Long.MIN_VALUE / 2
            resampler.reset()
            runCatching {
                track.pause()
                track.flush()
                track.play()
                track.write(silence, 0, silence.size)
            }.onFailure { markPcmFailure() }
        }
    }

    private fun enqueueTriggers(left: ByteArray, right: ByteArray, reduction: Int = 0): Boolean {
        if(usb == null || !active.get() || closed.get() || left.size != 11 || right.size != 11) return false
        if(trigger.getAndSet(TriggerWrite(dualSenseTriggerReport(left, right, reduction),
                now(), epoch.get())) != null) triggerDropped.incrementAndGet()
        pumpTrigger()
        return true
    }

    override fun releaseTriggers() {
        if(usb == null || !active.get() || closed.get()) return
        val off = neutralTrigger()
        enqueueTriggers(off, off)
    }

    override fun setActive(value: Boolean) {
        if(closed.get() || active.getAndSet(value) == value) return
        val stamp = epoch.incrementAndGet()
        pcmDropped.addAndGet(pcm.clear())
        trigger.set(null)
        if(value) enqueue(pcmLane) {
            if(valid(stamp)) {
                faultSent.set(false)
                lastAccepted = Long.MIN_VALUE / 2
                pcmWrite = opening.pcmStatus
                try {
                    muteTrack()
                    audio?.play()
                    // Route discovery uses only silence until the actual playing device is validated.
                    audio?.write(silence, 0, silence.size)
                } catch(_: IllegalStateException) { markPcmFailure() }
                if(audio != null) verifyRoute(stamp, 0)
            }
        } else {
            muteTrack()
            routeVerified = false
            enqueue(pcmLane) { stopPcm() }
            enqueue(triggerLane) { resetTriggers() }
        }
    }

    private fun verifyRoute(stamp: Long, retry: Int) {
        if(!valid(stamp) || pcmWrite == DiagnosticRoute.WRITE_FAILED) return
        if(routed()) {
            routeVerified = true
            pcmWrite = DiagnosticRoute.ROUTED
            pumpPcm()
        } else if(retry < 12) enqueue(pcmLane, 25) {
            if(valid(stamp)) {
                val result = runCatching { audio?.write(silence, 0, silence.size) ?: 0 }
                    .getOrDefault(-1)
                if(result < 0) markPcmFailure() else verifyRoute(stamp, retry + 1)
            }
        } else failRoute()
    }

    private fun routeLost() {
        if(!active.get() || closed.get()) return
        // A transient null route during initial play is still being verified with silent frames.
        if(pcmWrite == DiagnosticRoute.ROUTE_CHECKING || pcmWrite == DiagnosticRoute.ROUTE_MISSING) return
        failRoute()
    }

    private fun failRoute() {
        pcmWrite = DiagnosticRoute.ROUTE_MISSING
        routeVerified = false
        stopPcm()
        signalFault()
    }

    private fun markPcmFailure() {
        pcmWrite = DiagnosticRoute.WRITE_FAILED
        stopPcm()
        signalFault()
    }

    private fun signalFault() { if(faultSent.compareAndSet(false, true) && !closed.get() && active.get()) fault() }

    private fun pumpPcm(delayMs: Long = 0) {
        if(!pcmQueued.compareAndSet(false, true)) return
        if(!enqueue(pcmLane, delayMs) {
            var retry = false
            try { retry = writePcm() } finally {
                pcmQueued.set(false)
                if(active.get() && routeVerified && (currentPcm != null || pcm.hasItems())) pumpPcm(if(retry) 3 else 0)
            }
        }) pcmQueued.set(false)
    }

    private fun writePcm(): Boolean {
        val track = audio ?: return false
        if(!routeVerified) return false
        if(!routed()) { failRoute(); return false }
        val packet = currentPcm ?: pcm.poll() ?: return false
        if(!valid(packet.epoch) || now() - packet.time > 35) {
            pcmDropped.incrementAndGet()
            currentPcm = null
            progress = null
            resampler.reset()
            return false
        }
        val pending = progress ?: run {
            pcmQueueDelayMs.set((now() - packet.time).toInt())
            val count = resampler.convert(packet.data, quad)
            if(count == 0) { pcmDropped.incrementAndGet(); return false }
            QuadWrite(count).also { progress = it }
        }
        currentPcm = packet
        // Set gain only after the post-play route check, then sample again for every partial write.
        if(!valid(packet.epoch)) return false
        if(!routed()) { failRoute(); return false }
        val written = runCatching {
            if(audible.compareAndSet(false, true) && !track.audible(true)) {
                audible.set(false)
                return@runCatching -1
            }
            if(valid(packet.epoch) && routed())
                track.write(quad, pending.offset, pending.remaining) else -1
        }.getOrDefault(-1)
        if(!routed()) { failRoute(); return false }
        if(written > 0) pcmFramesWritten.addAndGet((written / 4).toLong())
        return when(pending.advance(written)) {
            WriteProgress.INVALID -> { markPcmFailure(); false }
            WriteProgress.DONE -> {
                lastAccepted = now()
                pcmWrite = DiagnosticRoute.WRITE_ACCEPTED
                currentPcm = null
                progress = null
                false
            }
            WriteProgress.RETRY -> {
                if(written > 0) lastAccepted = now()
                pcmShortWrites.incrementAndGet()
                pcmWrite = DiagnosticRoute.SHORT_WRITE
                true
            }
        }
    }

    private fun pumpTrigger(delayMs: Long = 0) {
        if(!triggerQueued.compareAndSet(false, true)) return
        if(!enqueue(triggerLane, delayMs) {
            var retry = false
            try {
                trigger.getAndSet(null)?.let {
                    if(!valid(it.epoch)) {
                        triggerDropped.incrementAndGet()
                    } else if(now() - it.time !in 0L..120L) {
                        triggerDropped.incrementAndGet()
                        // Expiring a release must not leave an earlier program latched.
                        if(trigger.get() == null) {
                            resetTriggers()
                            if(triggerWrite == DiagnosticRoute.WRITE_FAILED) signalFault()
                        }
                    } else if(writeTrigger(it.data)) {
                        triggerWrites.incrementAndGet()
                        triggerWrite = DiagnosticRoute.WRITE_ACCEPTED
                        if(!needsRebind) faultSent.set(false)
                    } else {
                        triggerWrite = DiagnosticRoute.WRITE_FAILED
                        // Retry a transient transport failure only while this effect is still fresh.
                        retry = trigger.compareAndSet(null, it)
                        signalFault()
                    }
                }
            } finally {
                triggerQueued.set(false)
                if(active.get() && trigger.get() != null) pumpTrigger(if(retry) 24 else 0)
            }
        }) triggerQueued.set(false)
    }

    private fun writeTrigger(report: ByteArray): Boolean {
        val connection = usb ?: return false
        return runCatching { connection.writeOutput(report, 45) }.getOrDefault(false)
    }

    private fun resetTriggers() {
        if(usb == null) return
        val off = neutralTrigger()
        val report = dualSenseTriggerReport(off, off, 0)
        if(!writeTrigger(report) && !writeTrigger(report)) triggerWrite = DiagnosticRoute.WRITE_FAILED
        else triggerWrite = DiagnosticRoute.RESET
    }

    private fun muteTrack() {
        audible.set(false)
        runCatching { audio?.audible(false) }
    }

    private fun stopPcm() {
        routeVerified = false
        lastAccepted = Long.MIN_VALUE / 2
        pcmDropped.addAndGet(pcm.clear() + if(currentPcm != null) 1 else 0)
        currentPcm = null
        progress = null
        resampler.reset()
        muteTrack()
        runCatching { audio?.pause(); audio?.flush() }
    }

    /** Invalidate immediately; worker cleanup is awaited before a replacement claims the interface. */
    override fun close() {
        if(!closed.compareAndSet(false, true)) return
        active.set(false)
        epoch.incrementAndGet()
        trigger.set(null)
        muteTrack()
        runCatching { audio?.onRouteChanged(null) }
        enqueue(pcmLane) { stopPcm(); runCatching { audio?.close() } }
        enqueue(triggerLane) {
            resetTriggers()
            runCatching { usb?.close() }
        }
        pcmLane.shutdown()
        triggerLane.shutdown()
    }

    override fun awaitClosed(): Boolean {
        val pcmDone = pcmLane.awaitTermination(400, TimeUnit.MILLISECONDS)
        val triggerDone = triggerLane.awaitTermination(400, TimeUnit.MILLISECONDS)
        return pcmDone && triggerDone
    }

    private fun enqueue(lane: ScheduledThreadPoolExecutor, delayMs: Long = 0, action: () -> Unit): Boolean =
        runCatching { lane.schedule(action, delayMs, TimeUnit.MILLISECONDS) }.isSuccess
}
