// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.transport.UsbAudioPort
import com.chiaking.tv.platform.transport.UsbConnection
import com.chiaking.tv.platform.transport.UsbHidPort
import com.chiaking.tv.platform.transport.UsbPcmFormat
import com.chiaking.tv.session.DiagnosticRoute
import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.HostFeedback
import com.chiaking.tv.session.RemoteFeedbackDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real queues and codecs with replaceable ports. No Android classes or TV quirks. */
class UsbSeparationTest {
    private class Hid : UsbHidPort {
        val sent = LinkedBlockingQueue<ByteArray>()
        @Volatile var closed = false
        override fun readInput(reportId: Int, buffer: ByteArray, timeoutMs: Int): Int = error("no probe requested")
        override fun writeOutput(report: ByteArray, timeoutMs: Int): Boolean {
            check(!closed && timeoutMs > 0)
            sent.add(report.copyOf())
            return true
        }
        override fun close() { closed = true }
    }

    private class Audio : UsbAudioPort {
        @Volatile var attached = true
        @Volatile var enabled = false
        @Volatile var closed = false
        var changed: (() -> Unit)? = null
        val data = LinkedBlockingQueue<ShortArray>()
        val silence = CountDownLatch(1)
        override fun onRouteChanged(listener: (() -> Unit)?) { changed = listener }
        override fun routed() = attached
        override fun audible(enabled: Boolean): Boolean {
            this.enabled = enabled
            return true
        }
        override fun play() {}
        override fun pause() {}
        override fun flush() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if(samples.all { it == 0.toShort() }) silence.countDown()
            else {
                check(attached && enabled && !closed)
                data.add(samples.copyOfRange(offset, offset + count))
            }
            return count
        }
        override fun close() { closed = true }
    }

    @Test fun driverUsesHidAloneAndResetsItBeforeClose() {
        val hid = Hid()
        val out = DualSenseOutput(UsbConnection(null, hid, DiagnosticRoute.OFF, DiagnosticRoute.READY), {}) { 1000L }
        val left = byteArrayOf(0x26, -32, 3, 0, -128, -1, 63, 0, 0, 45, 0)
        val right = neutralTrigger()
        val pair = RemoteFeedbackDecoder.triggers(left + right) as HostFeedback.Triggers
        try {
            out.setActive(true)
            assertTrue(out.hasTriggers)
            assertTrue(out.submitTriggers(pair, EffectLevel.STRONG))
            assertArrayEquals(dualSenseTriggerReport(left, right, 0), hid.sent.poll(3, TimeUnit.SECONDS))
        } finally {
            out.close()
            assertTrue(out.awaitClosed())
        }
        assertTrue(hid.closed)
        assertArrayEquals(dualSenseTriggerReport(right, right, 0), hid.sent.poll())
        assertFalse(out.submitTriggers(pair, EffectLevel.STRONG))
        assertTrue(hid.sent.isEmpty())
    }

    @Test fun audioLossMutesAndDoesNotRerouteHapticsToSpeakers() {
        val audio = Audio()
        val lost = CountDownLatch(1)
        val out = DualSenseOutput(UsbConnection(audio, null, DiagnosticRoute.ROUTE_CHECKING,
            DiagnosticRoute.NO_PERMISSION), { lost.countDown() }) { 1000L }
        try {
            out.setActive(true)
            assertFalse(out.hasTriggers)
            assertTrue(audio.silence.await(3, TimeUnit.SECONDS))
            val input = ByteArray(120) { if(it % 4 == 1) 5 else 0 }
            out.submitPcm(input)
            val data = checkNotNull(audio.data.poll(3, TimeUnit.SECONDS))
            assertEquals(480 * 4, data.size)
            for(i in data.indices step 4) {
                assertEquals(0, data[i].toInt())
                assertEquals(0, data[i + 1].toInt())
                assertEquals(1280, data[i + 2].toInt())
                assertEquals(0, data[i + 3].toInt())
            }
            audio.attached = false
            checkNotNull(audio.changed).invoke()
            assertTrue(lost.await(3, TimeUnit.SECONDS))
            assertFalse(audio.enabled)
            assertFalse(out.pcmActive)
            assertEquals(DiagnosticRoute.ROUTE_MISSING, out.pcmStatus)
            out.submitPcm(input)
        } finally {
            out.close()
            assertTrue(out.awaitClosed())
        }
        assertTrue(audio.data.isEmpty())
        assertNull(audio.changed)
        assertTrue(audio.closed)
    }

    @Test fun controllerDescribesItsOwnEndpointsAndDoesNotInventMissingPorts() {
        val driver = DualSenseUsbExtension(DualSenseDevices.Model.STANDARD)
        val edge = DualSenseUsbExtension(DualSenseDevices.Model.EDGE)
        assertTrue(driver.matchesAudioName("DualSense Wireless Controller"))
        assertTrue(driver.matchesAudioName("Wireless Controller"))
        assertTrue(edge.matchesAudioName("DualSense Edge Wireless Controller"))
        assertTrue(edge.matchesAudioName("Wireless Controller"))
        assertFalse(edge.matchesAudioName("DualSense Wireless Controller"))
        assertFalse(driver.matchesAudioName("DualSense Edge Wireless Controller"))
        assertFalse(driver.matchesAudioName("USB DualSense Adapter"))
        assertFalse(driver.matchesAudioName("DualSense Wireless Controller extra"))
        assertFalse(driver.matchesAudioName("USB speaker"))
        assertEquals(UsbPcmFormat(48000, 4), driver.pcmFormat)
        val out = driver.output(UsbConnection(null, null, DiagnosticRoute.FORMAT_MISSING,
            DiagnosticRoute.NO_PERMISSION)) {}
        try {
            out.setActive(true)
            assertFalse(out.hasTriggers)
            assertFalse(out.pcmActive)
            assertEquals(DiagnosticRoute.NO_PERMISSION, out.triggerStatus)
            assertEquals(DiagnosticRoute.FORMAT_MISSING, out.pcmStatus)
        } finally {
            out.close()
            assertTrue(out.awaitClosed())
        }
    }
}
