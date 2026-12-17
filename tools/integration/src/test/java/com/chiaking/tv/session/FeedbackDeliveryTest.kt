// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.chiaking.tv.session

import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.controller.ControllerUsbExtension
import com.chiaking.tv.platform.controller.ControllerOutputExtensions
import com.chiaking.tv.platform.controller.ControllerUsbResolver
import com.chiaking.tv.platform.controller.NativeFeedbackResolver
import com.chiaking.tv.platform.controller.WirelessFeedbackExtension
import com.chiaking.tv.platform.controller.exclusiveWirelessPad
import com.chiaking.tv.platform.transport.AndroidPadTransport
import com.chiaking.tv.platform.transport.AndroidUsbTransport
import com.chiaking.tv.platform.transport.UsbConnection
import com.chiaking.tv.platform.transport.WirelessFeatures
import com.chiaking.tv.platform.transport.WirelessConnection
import com.chiaking.tv.platform.extensions.controller.dualsense.QuadWrite
import com.chiaking.tv.platform.extensions.controller.dualsense.WriteProgress
import com.chiaking.tv.common.AudioFallback
import com.chiaking.tv.common.AudioRouteStatus
import com.chiaking.tv.common.audioRoutePlan
import org.junit.Assert.*
import org.junit.Test

class FeedbackDeliveryTest {
    @Test fun motorDiagnosticsDescribeOnlyTheEnabledFallbackPolicy() {
        val arbiter = FeedbackArbiter()
        val cues = FeedbackOptions(fallbackVibration = true)
        val waveform = cues.copy(motorMode = MotorMode.WAVEFORM)
        assertNull(arbiter.fallbackRule(FeedbackOptions(), true))
        assertNull(arbiter.fallbackRule(cues, false))
        assertNull(arbiter.fallbackRule(waveform, false))
        assertEquals("android.motor.trigger", arbiter.fallbackRule(cues, true))
        assertEquals("android.motor.pcm", arbiter.fallbackRule(waveform, true))
    }

    @Test fun hudSeparatesLastImpactFromMotorDeliveryAndStop() {
        val empty = FeedbackStatus()
        assertSame(empty, empty.observeSignal(PadRumble(0, 0)))
        val signal = empty.observeSignal(PadRumble(14, 54, fromPcm = true))
        assertEquals("PCM", signal.protocol)
        assertEquals(0, signal.requests)
        assertEquals(VibrationResult.NONE, signal.result)
        val requested = signal.copy(result = VibrationResult.REQUESTED, requests = 1)
        assertSame(requested, requested.observeSignal(PadRumble(0, 0, fromPcm = true)))
        assertEquals(54, requested.right)
        val next = requested.observeSignal(PadRumble(27, 0))
        assertEquals("RUMBLE", next.protocol)
        assertEquals(27, next.left)
        assertEquals(1, next.requests)
    }

    @Test fun wirelessDispatchPreservesNonMatchingAndAmbiguousGamepads() {
        val registered = ControllerOutputExtensions.native
        assertNotNull(registered.resolveWireless(0x054c,0x0ce6))
        assertNotNull(registered.resolveWireless(0x054c,0x0df2))
        assertNull(registered.resolveWireless(0x054c,0x09cc))
        assertNull(registered.resolveWireless(0x045e,0x0ce6))
        val empty = ControllerUsbResolver(emptyList(), AndroidUsbTransport)
        assertNull(NativeFeedbackResolver(empty, emptyList(), AndroidPadTransport).resolveWireless(0x054c,0x0ce6))
        val simulated = object : WirelessFeedbackExtension {
            override val rule = HardwareRule("bluetooth.test", "Test pad")
            override fun matchesIds(vendor: Int, product: Int) = vendor == 0x1234 && product == 0x5678
            override fun output(connection: WirelessConnection, features: WirelessFeatures, suppressIdle: Boolean, fault: () -> Unit) =
                error("No I/O in a resolver test")
        }
        val single = NativeFeedbackResolver(empty, listOf(simulated), AndroidPadTransport)
        assertSame(simulated,single.resolveWireless(0x1234,0x5678))
        assertNull(single.resolveWireless(0x054c,0x0ce6))
        val conflict = NativeFeedbackResolver(empty, listOf(simulated, simulated), AndroidPadTransport)
        assertNull(conflict.resolveWireless(0x1234,0x5678))
    }

    @Test fun wirelessOutputRequiresAnUnambiguousPhysicalAttachment() {
        val pad = FeedbackPad(10, "primary", 0x054c, 0x0ce6)
        val driver = requireNotNull(ControllerOutputExtensions.native.resolveWireless(pad.vendor, pad.product))
        val cable = FeedbackUsb("usb", pad.vendor, pad.product)
        val physical = listOf(pad)
        assertTrue(exclusiveWirelessPad(driver, pad, physical, emptyList()))
        assertTrue(exclusiveWirelessPad(driver, pad, physical, listOf(cable.copy(vendor = 0x1234))))
        assertFalse(exclusiveWirelessPad(driver, pad, physical, null))
        assertFalse(exclusiveWirelessPad(driver, pad, physical, listOf(cable)))
        assertFalse(exclusiveWirelessPad(driver, pad, physical, listOf(cable.copy(product = 0x0df2))))
        assertFalse(exclusiveWirelessPad(driver, pad, physical + pad.copy(id = 11), emptyList()))
        assertFalse(exclusiveWirelessPad(driver, pad, listOf(pad.copy(descriptor = "reused")), emptyList()))
        for(other in listOf(pad.copy(descriptor = ""), pad.copy(descriptor = "   "), pad.copy(product = 0x09cc)))
            assertFalse(exclusiveWirelessPad(driver, other, listOf(other), emptyList()))
    }

    @Test fun usbDispatchRequiresARegisteredExactMatch() {
        val registered = ControllerOutputExtensions.usb
        assertNotNull(registered.resolve(0x054c, 0x0ce6))
        assertNotNull(registered.resolve(0x054c, 0x0df2))
        assertNull(registered.resolve(0x054c, 0x09cc))
        assertNull(registered.resolve(0x045e, 0x0ce6))
        val radio = ControllerOutputExtensions.native
        val ids = setOf(0x0ce6, 0x0df2)
        val rules = mutableSetOf<String>()
        for(product in 0..0xffff) {
            val usb = registered.resolve(0x054c, product)
            val wireless = radio.resolveWireless(0x054c, product)
            if(product !in ids) {
                assertNull(usb)
                assertNull(wireless)
                continue
            }
            val key = if(product == 0x0ce6) "dualsense" else "dualsense-edge"
            assertEquals("usb.$key", requireNotNull(usb).rule.id)
            assertEquals("bluetooth.$key", requireNotNull(wireless).rule.id)
            assertTrue(rules.add(usb.rule.id))
            assertTrue(rules.add(wireless.rule.id))
            for(id in ids) {
                assertEquals(product == id, usb.matchesIds(0x054c, id))
                assertEquals(product == id, wireless.matchesIds(0x054c, id))
                assertTrue(usb.conflictsWithUsb(0x054c, id))
                assertTrue(wireless.conflictsWithUsb(0x054c, id))
            }
        }
        assertEquals(4, rules.size)
        assertNull(ControllerUsbResolver(emptyList(), AndroidUsbTransport).resolve(0x054c, 0x0ce6))

        val simulated = object : ControllerUsbExtension {
            override val rule = HardwareRule("usb.test", "Test pad")
            override fun matchesIds(vendor: Int, product: Int) = vendor == 0x1234 && product == 0x5678
            override fun output(connection: UsbConnection, fault: () -> Unit) =
                error("No I/O in a resolver test")
        }
        assertSame(simulated, ControllerUsbResolver(listOf(simulated), AndroidUsbTransport).resolve(0x1234, 0x5678))
        assertNull(ControllerUsbResolver(listOf(simulated), AndroidUsbTransport).resolve(0x1234, 0x5679))
        assertNull(ControllerUsbResolver(listOf(simulated, simulated), AndroidUsbTransport).resolve(0x1234, 0x5678))
    }

    @Test fun usbMatchingDoesNotGuessBetweenSameModelControllersAndTracksReplug() {
        val primary = FeedbackPad(10, "one", 0x54c, 0xce6)
        val other = FeedbackPad(11, "two", 0x54c, 0xce6)
        val usb = FeedbackUsb("usb-path-1", 0x54c, 0xce6)
        assertEquals(usb, matchFeedbackUsb(primary, listOf(primary), listOf(usb)))
        assertNull(matchFeedbackUsb(primary, listOf(primary, other), listOf(usb)))
        assertNull(matchFeedbackUsb(primary, listOf(primary), listOf(usb, usb.copy(path = "usb-path-2"))))
        assertNull(matchFeedbackUsb(other, listOf(primary), listOf(usb)))
        assertNull(matchFeedbackUsb(primary, listOf(primary), emptyList()))
        val replug = usb.copy(path = "usb-path-3")
        val newPrimary = primary.copy(id = 15)
        assertEquals(replug, matchFeedbackUsb(newPrimary, listOf(newPrimary), listOf(replug)))
        assertNull(matchFeedbackUsb(primary, listOf(newPrimary), listOf(replug)))
    }

    @Test fun pcmFallbackRequiresConsentAndYieldsToNativeAndRealRumble() {
        val arbitration = FeedbackArbiter()
        val hit = byteArrayOf(0, -128, 0, 0)
        assertNull(arbitration.motorWindow(0, false, false, pcmRumble(hit)))
        assertEquals(pcmRumble(hit), arbitration.motorWindow(1, false, true, pcmRumble(hit)))
        assertNull(arbitration.motorWindow(30, false, true, pcmRumble(hit)))
        assertFalse(arbitration.ordinary(31, 0, 0, false))
        assertEquals(PadRumble(0, 0, true), arbitration.motorWindow(32, true, true, pcmRumble(hit)))
        assertNull(arbitration.motorWindow(90, true, true, pcmRumble(hit)))
        assertFalse(arbitration.ordinary(100, 150, 70, true))
        assertTrue(arbitration.ordinary(110, 150, 70, false))
        assertFalse(arbitration.ordinary(130, 150, 70, false))
        assertTrue(arbitration.ordinary(135, 70, 150, false))
        assertNull(arbitration.motorWindow(200, false, true, pcmRumble(hit)))
        assertTrue(arbitration.ordinary(210, 0, 0, false))
        assertEquals(pcmRumble(hit), arbitration.motorWindow(220, false, true, pcmRumble(hit)))
        arbitration.reset()
        assertNull(arbitration.motorWindow(221, true, true, pcmRumble(hit)))
    }

    @Test fun silentFramesNeverHideAnIsolatedImpactOrIssueRepeatedStops() {
        val silence = ByteArray(120)
        val hit = ByteArray(120).apply { this[117] = 0x40 }
        for(phase in 0..60 step 10) {
            val output = FeedbackArbiter()
            val sent = (0..200 step 10).mapNotNull { t ->
                output.motorWindow(t.toLong(), false, true, pcmRumble(if(t == phase) hit else silence))?.let { t to it }
            }
            assertEquals(listOf(phase to PadRumble(127, 0, true), phase + 70 to PadRumble(0, 0, true)), sent)
        }
    }

    @Test fun peaksBetweenMotorCommandsAreKeptIndependentlyOnBothChannels() {
        val output = FeedbackArbiter()
        val silence = ByteArray(4)
        val left = byteArrayOf(0, -128, 0, 0)
        val right = byteArrayOf(0, 0, 0, -64)
        assertEquals(pcmRumble(right), output.motorWindow(100, false, true, pcmRumble(right)))
        assertNull(output.motorWindow(110, false, true, pcmRumble(left)))
        assertNull(output.motorWindow(120, false, true, pcmRumble(right)))
        assertNull(output.motorWindow(164, false, true, pcmRumble(silence)))
        assertEquals(PadRumble(255, 127, true), output.motorWindow(165, false, true, pcmRumble(silence)))
        assertEquals(PadRumble(0, 0, true), output.motorWindow(230, false, true, pcmRumble(silence)))
        assertEquals(pcmRumble(left), output.motorWindow(231, false, true, pcmRumble(left)))
    }

    @Test fun pendingPcmCannotCrossAStallOrChangeOfOutput() {
        val hit = byteArrayOf(0, -128, 0, 0)
        val silence = ByteArray(4)
        val stop = PadRumble(0, 0, true)
        fun primed() = FeedbackArbiter().apply {
            assertEquals(pcmRumble(hit), motorWindow(0, false, true, pcmRumble(hit)))
            assertNull(motorWindow(20, false, true, pcmRumble(hit)))
        }
        assertEquals(stop, primed().motorWindow(500, false, true, pcmRumble(silence)))
        for(native in listOf(true, false)) {
            val output = primed()
            assertEquals(stop, output.motorWindow(25, nativePcm = native, enabled = native, sample = pcmRumble(hit)))
            assertNull(output.motorWindow(80, false, true, pcmRumble(silence)))
        }
        val rerouted = primed()
        rerouted.reset(1)
        assertNull(rerouted.motorWindow(75, false, true, pcmRumble(hit), 0))
        assertNull(rerouted.motorWindow(80, false, true, pcmRumble(silence), 1))
        val ordinary = primed()
        assertTrue(ordinary.ordinary(30, 64, 80, false))
        assertNull(ordinary.motorWindow(40, false, false, pcmRumble(hit)))
        assertTrue(ordinary.ordinary(50, 0, 0, false))
        assertNull(ordinary.motorWindow(80, false, true, pcmRumble(silence)))
    }

    @Test fun quadWritesRetainAlignedRemaindersAndRejectBrokenFrames() {
        val chunk = QuadWrite(1920)
        assertEquals(WriteProgress.RETRY, chunk.advance(0))
        assertEquals(0, chunk.offset)
        assertEquals(WriteProgress.RETRY, chunk.advance(768))
        assertEquals(1152, chunk.remaining)
        assertEquals(WriteProgress.INVALID, chunk.advance(1))
        assertEquals(WriteProgress.INVALID, chunk.advance(-6))
        assertEquals(WriteProgress.INVALID, chunk.advance(1156))
        assertEquals(768, chunk.offset)
        assertEquals(WriteProgress.DONE, chunk.advance(1152))
    }

    @Test fun boundedMailboxDropsOldestAndCanDiscardDuringRebind() {
        val mailbox = FeedbackMailbox<Int>(3)
        assertFalse(mailbox.offer(1))
        assertFalse(mailbox.offer(2))
        assertFalse(mailbox.offer(3))
        assertTrue(mailbox.offer(4))
        assertEquals(2, mailbox.poll())
        assertEquals(2, mailbox.clear())
        assertNull(mailbox.poll())
        assertFalse(mailbox.hasItems())
    }

    @Test fun requestedGameOutputAndActualFallbackAreDistinguished() {
        val preferred = audioRoutePlan(23, true, AudioFallback.HDMI, 4, 5)
        assertEquals(23, preferred.preferred)
        assertEquals(5, preferred.fallback)
        assertEquals(AudioRouteStatus.UNCONFIRMED, preferred.status(0))
        assertEquals(AudioRouteStatus.SELECTED, preferred.status(23))
        assertEquals(AudioRouteStatus.FALLBACK, preferred.status(5))
        val unplugged = audioRoutePlan(null, true, AudioFallback.TELEVISION, null, 5)
        assertEquals(5, unplugged.preferred)
        assertEquals(AudioRouteStatus.FALLBACK, unplugged.status(5))
        val automatic = audioRoutePlan(null, false, AudioFallback.HDMI, 4, 5)
        assertEquals(0, automatic.preferred)
        assertEquals(AudioRouteStatus.SYSTEM, automatic.status(4))
    }

    @Test fun microphoneOnlyApprovesActualExplicitOrFirstDefaultRoute() {
        val required = MicRouteLock(15)
        assertFalse(required.approve(null))
        assertFalse(required.approve(3))
        assertTrue(required.approve(15))
        assertTrue(required.accepts(15))
        assertFalse(required.accepts(null))
        assertFalse(required.accepts(3))
        val automatic = MicRouteLock(null)
        assertTrue(automatic.approve(3))
        assertFalse(automatic.approve(15))
        assertFalse(automatic.accepts(15))
    }

    @Test fun microphoneProbeRejectsSilenceAndUsesOnlyReadSamplesBeforeDeadline() {
        val probe = MicProbe(2200)
        probe.sample(shortArrayOf(0, 0, 11), 2)
        assertFalse(probe.ready())
        probe.sample(shortArrayOf(0, 10), 2)
        assertFalse(probe.ready())
        probe.sample(shortArrayOf(9, 0), 2)
        assertTrue(probe.ready())
        assertFalse(probe.expired(2199))
        assertTrue(probe.expired(2200))
    }
}
