// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.compat

import com.chiaking.tv.platform.packs.ProfileFixture
import android.view.InputDevice
import android.view.MotionEvent
import com.chiaking.tv.platform.input.InputCapabilities
import com.chiaking.tv.platform.input.InputClassification
import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.input.InputSnapshot
import com.chiaking.tv.platform.input.RemoteInputExtensions
import com.chiaking.tv.session.FeedbackUsb
import org.junit.Assert.*
import org.junit.Test

class CompatibilityInspectorTest : com.chiaking.tv.platform.packs.WithInstalledProfiles() {
    private fun pad(product: Int, vendor: Int = 0x054c, name: String = "private pad", id: Int = 1) =
        ObservedInput(InputSnapshot(id, InputIdentity(vendor, product, name), InputDevice.SOURCE_GAMEPAD),
            true, InputClassification(true), "private descriptor")

    private val standard = pad(0x0ce6)
    private val edge = pad(0x0df2, id = 2)
    private val cable = FeedbackUsb("private path", 0x054c, 0x0ce6)

    @Test fun localInspectionUsesIndependentRulesWithoutDisclosingPeers() {
        val pointer = ObservedInput(InputSnapshot(3, InputIdentity(0, 0, "gIrTouch_Mouse"),
            InputDevice.SOURCE_MOUSE), false, InputClassification(false), "private pointer")
        val keys = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK
        val remote = InputCapabilities(0x0416, 0x0301, "BT_RC901A_B1 Keyboard", keys,
            listOf(MotionEvent.AXIS_GENERIC_1), 0)
        val keyboard = ObservedInput(InputSnapshot(4, InputIdentity(remote.vendorId, remote.productId,
            remote.name), keys), true, RemoteInputExtensions.classifier.classify(remote), "private remote")
        val found = CompatibilityInspector.resolve(listOf(standard, pointer, keyboard), emptyList(), ProfileFixture.hosts)
        assertEquals("host.tcl-mt9655", found.pointers.single().id)
        assertEquals("remote.rc901a-b1", found.remotes.single().id)
        assertEquals("input.dualsense", found.controllers.single().id)
        assertEquals("bluetooth.dualsense", found.wirelessCandidate?.id)
        assertEquals(0, found.genericPads)
        assertFalse(found.toString().contains("private"))
        for(external in listOf(true, null)) {
            val report = CompatibilityInspector.resolve(listOf(pointer.copy(external = external), edge), emptyList(), ProfileFixture.hosts)
            assertTrue(report.pointers.isEmpty())
            assertTrue(report.remotes.isEmpty())
            assertEquals("bluetooth.dualsense-edge", report.wirelessCandidate?.id)
        }
    }

    @Test fun hintsAndUnknownPadsStayGenericAndCannotClaimOutput() {
        val hint = pad(0, 0, "DualSense Edge")
        val unknown = pad(0x1111, 0x1111, "DualSense", 2)
        val virtual = edge.copy(snapshot = edge.snapshot.copy(virtual = true))
        val found = CompatibilityInspector.resolve(listOf(hint, unknown, virtual), emptyList())
        assertEquals("input.dualsense-edge", found.hints.single().id)
        assertTrue(found.controllers.isEmpty())
        assertEquals(2, found.genericPads)
        val joystick = edge.copy(snapshot = edge.snapshot.copy(sources = InputDevice.SOURCE_JOYSTICK))
        for(device in listOf(hint, unknown, virtual, joystick, edge.copy(descriptor = ""), edge.copy(descriptor = " ")))
            assertNull(CompatibilityInspector.resolve(listOf(device), emptyList()).wirelessCandidate)
    }

    @Test fun profilesDoNotProveAnAvailableOutputRoute() {
        val devices = listOf(edge)
        val wired = CompatibilityInspector.resolve(devices, listOf(cable))
        assertEquals("usb.dualsense", requireNotNull(wired.usbProfiles).single().id)
        assertNull(wired.wirelessCandidate)
        assertFalse(wired.toString().contains("private"))
        val restricted = CompatibilityInspector.resolve(devices, null)
        assertNull(restricted.usbProfiles)
        assertNull(restricted.wirelessCandidate)
        assertNull(CompatibilityInspector.resolve(devices + standard, emptyList()).wirelessCandidate)
        val both = CompatibilityInspector.resolve(devices, listOf(cable, cable.copy(product = 0x0df2)))
        assertEquals(2, both.usbProfiles?.size)
        assertNull(both.wirelessCandidate)
        val empty = CompatibilityInspector.resolve(emptyList(), emptyList())
        assertEquals(0, empty.genericPads)
        assertTrue(requireNotNull(empty.usbProfiles).isEmpty())
    }

    @Test fun ruleIdentifiersCannotContainPeerNamesOrUnboundedLabels() {
        for(id in listOf("", "Pad One", "/dev/input", "x".repeat(65)))
            assertThrows(IllegalArgumentException::class.java) { HardwareRule(id, "OK") }
        for(label in listOf(" ", "Bad\nvalue", "x".repeat(65)))
            assertThrows(IllegalArgumentException::class.java) { HardwareRule("test", label) }
    }
}
