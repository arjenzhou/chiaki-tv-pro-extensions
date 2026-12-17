// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.transport.RadioSpec.*
import com.chiaking.tv.platform.extensions.controller.dualsense.OutputEvent.*
import com.chiaking.tv.platform.transport.WirelessConnection
import com.chiaking.tv.platform.transport.WirelessFeatures
import com.chiaking.tv.platform.transport.radioStatus
import com.chiaking.tv.session.DiagnosticRoute
import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.HostFeedback
import com.chiaking.tv.session.RemoteFeedbackDecoder
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class NativeOutputTest {
    private val off = byteArrayOf(5) + ByteArray(10)
    private val vibration = byteArrayOf(38, -32, 3, 0, -128, -1, 63, 0, 0, 45, 0)
    private val varying = byteArrayOf(0x27, 4, 2, 61, 33, 40, 0, 0, 0, 0, 0)
    private val unknown = byteArrayOf(-1) + ByteArray(10)
    private val full = EffectLevel.STRONG
    private fun pair(l: ByteArray = vibration, r: ByteArray = varying) =
        RemoteFeedbackDecoder.triggers(l + r) as HostFeedback.Triggers

    @Test fun sideOrderStrengthAndMixedInvalidEffects() {
        for((level, reduction) in listOf(full to 0, EffectLevel.MEDIUM to 6, EffectLevel.WEAK to 9)) {
            assertEquals(reduction, level.triggerReduction())
            val p = pair().nativePair(level)
            assertArrayEquals(vibration+varying,p)
            val usb = dualSenseTriggerReport(p.copyOfRange(0,11),p.copyOfRange(11,22),reduction)
            assertArrayEquals(byteArrayOf(2,12,64),usb.copyOfRange(0,3))
            assertArrayEquals(varying + vibration, usb.copyOfRange(11,33))
            assertEquals(reduction shl 4, usb[37].toInt() and 255)
        }
        for(mute in listOf(EffectLevel.OFF, EffectLevel.UNKNOWN))
            assertArrayEquals(off+off, pair().nativePair(mute))
        for(silent in listOf(unknown, ByteArray(11), vibration.copyOf().apply { this[9] = 0 },
            vibration.copyOf().apply { this[2] = 8 }, off.copyOf().apply { this[10] = -1 })) {
            assertArrayEquals(off+varying, pair(silent).nativePair(full))
            assertArrayEquals(vibration+off, pair(r=silent).nativePair(full))
        }
    }

    @Test fun readbackRequiresTheCorrectInputReportAndAnObservedStage() {
        val b = ByteArray(64)
        assertNull(actuatorStatus(b))
        b[0] = 1
        for(size in listOf(0,1,48,63,65,78)) assertNull(actuatorStatus(b.copyOf(size)))
        assertEquals("unknown/unknown", actuatorStatus(b))
        b[48] = 0x32
        b[43] = 0x0f
        b[42] = 0x02
        assertEquals("vibration_ready/detent_ready", actuatorStatus(b))
        b[43] = 0x13
        b[42] = 0x2d
        assertEquals("vibration_active/detent_passed", actuatorStatus(b))
        b[48] = 0x12
        b[42] = 0x10
        assertEquals("resist_active/detent_pulling", actuatorStatus(b))
        b[43] = 0x70
        b[42] = 0x30
        assertEquals("unknown/unknown", actuatorStatus(b))
    }

    private fun bytes(vararg values: Int) =
        ByteArray(120) { i -> (values[(i/2) % values.size] shr (8 * (i % 2))).toByte() }

    @Test fun streamingConservesSamplesAndBothSignsWithoutPeriodicPadding() {
        val p = DualSenseWirelessPcm()
        val collected = mutableListOf<Byte>()
        var expected = byteArrayOf()
        repeat(160) { frame ->
            val encoded = ByteArray(60) { ((frame*60+it)%256 - 128).toByte() }
            expected += encoded
            p.packet(ByteArray(120) { if(it % 2 == 0) 0 else encoded[it/2] }, 10L * frame)
                ?.let { collected.addAll(it.toList()) }
        }
        assertNull(p.tail())
        assertEquals(150*64, collected.size)
        assertArrayEquals(expected,collected.toByteArray())
        assertEquals(0,p.discontinuities)
        assertNull(p.packet(bytes(-32768,32767,0,127,-127,128,-128),1600))
        val last = p.tail()!!
        assertArrayEquals(byteArrayOf(-128,127,0,0,0,1,-1),last.copyOfRange(0,7))
        assertArrayEquals(ByteArray(4),last.copyOfRange(60,64))
        assertNull(p.tail())
    }

    @Test fun gapsAndTruncationNeverMixOldSamplesIntoTheNextBlock() {
        val p = DualSenseWirelessPcm()
        p.packet(bytes(9000),0)
        assertNull(p.packet(bytes(-256),36))
        assertArrayEquals(ByteArray(60) { -1 }, p.tail()!!.copyOfRange(0,60))
        p.packet(bytes(256),40)
        p.packet(ByteArray(119),50)
        assertNull(p.tail())
        p.packet(bytes(-256),55)
        p.packet(bytes(0),54)
        assertArrayEquals(ByteArray(64),p.tail())
        assertEquals(3,p.discontinuities)
    }

    @Test fun radioCadenceUsesThreeThousandFramesPerSecondWithoutRoundedDrift() {
        val clock = RadioClock()
        repeat(3000) {
            assertEquals(100L+it*32_000_000L/3,clock.due(100L))
            clock.sent()
        }
        assertEquals(32_000_000_100L,clock.due(101))
        assertEquals(32_016_000_100L,clock.due(32_016_000_100L))
        clock.sent()
        assertEquals(32_026_666_766L,clock.due(32_016_000_101L))
        clock.clear()
        assertEquals(4L,clock.due(4))
    }

    private data class Write(val code: OutputEvent, val data: ByteArray?, val power: Int)
    private class Sink(private val result: Int = OK): RecordingPort() {
        val messages = LinkedBlockingQueue<Write>()
        val closed = CountDownLatch(1)
        override fun record(code: OutputEvent, at: Long, payload: ByteArray?, reduction: Int): Int {
            messages.add(Write(code, payload?.copyOf(), reduction))
            return result
        }
        fun take(): Write = checkNotNull(messages.poll(2,TimeUnit.SECONDS))
        override fun close() { closed.countDown() }
    }

    @Test fun acceptedWirelessReportsAreNotHardwareConfirmationAndAlwaysRetire() {
        val sink = Sink()
        val time = AtomicLong(1_000_000)
        val out = DualSenseWirelessExtension(DualSenseDevices.Model.STANDARD).output(
            WirelessConnection(DiagnosticRoute.READY, sink, elapsedNanos = time::get),
            WirelessFeatures(triggers = true, pcm = true, batch = false)
        ) {}
        try {
            assertFalse(out.submitTriggers(pair(),full))
            out.setActive(true)
            assertTrue(out.submitTriggers(pair(),EffectLevel.MEDIUM))
            val effect = sink.take()
            assertEquals(EFFECT,effect.code)
            assertEquals(6,effect.power)
            assertArrayEquals(vibration + varying,effect.data)
            val leftRight = bytes(256,-256)
            out.submitPcm(leftRight)
            out.submitPcm(leftRight)
            leftRight.fill(0)
            val frame = sink.take()
            assertEquals(SAMPLES,frame.code)
            assertArrayEquals(ByteArray(64) { if(it%2==0) 1 else -1 },frame.data)
            out.silencePcm()
            assertEquals(SILENCE,sink.take().code)
            assertEquals(DiagnosticRoute.WRITE_ACCEPTED,out.triggerStatus)
            assertEquals(32L,out.delivery().writtenFrames)
            assertFalse(out.pcmActive)
            assertEquals("unknown",out.readback())
            out.releaseTriggers()
            assertArrayEquals(off+off,sink.take().data)
        } finally {
            out.close()
            assertTrue(sink.closed.await(2,TimeUnit.SECONDS))
            assertTrue(out.awaitClosed())
        }
        assertFalse(out.submitTriggers(pair(),full))
    }

    @Test fun refusedTransportCannotMasqueradeAsAWriteOrEnableRetryLoops() {
        val sink = Sink(DENIED)
        val faults = CountDownLatch(1)
        val out = WirelessOutput(sink,true,false,DiagnosticRoute.READY,{faults.countDown()},{1_000_000})
        out.setActive(true)
        try {
            out.submitTriggers(pair(),full)
            assertTrue(faults.await(2,TimeUnit.SECONDS))
            assertFalse(out.hasTriggers)
            assertEquals(0,out.delivery().triggerWrites)
            assertEquals(1,out.delivery().droppedTriggers)
            assertEquals(DiagnosticRoute.OFF,out.pcmStatus)
            assertEquals(radioStatus(DENIED),out.triggerStatus)
            assertFalse(out.needsRebind)
        } finally { out.close(); assertTrue(out.awaitClosed()) }
        val unavailable = DualSenseWirelessExtension(DualSenseDevices.Model.EDGE).output(
            WirelessConnection(DiagnosticRoute.UNAVAILABLE, elapsedNanos = { 0L }),
            WirelessFeatures(triggers = true, pcm = true, batch = false)
        ) {}
        unavailable.close()
        assertTrue(unavailable.awaitClosed())
        assertFalse(unavailable.hasTriggers)
    }
}
