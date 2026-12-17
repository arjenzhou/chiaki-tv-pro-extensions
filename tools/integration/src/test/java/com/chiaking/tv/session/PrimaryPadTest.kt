// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.session

import com.chiaking.tv.platform.packs.ProfileFixture
import android.view.InputDevice
import android.view.MotionEvent
import com.chiaking.tv.platform.input.InputCapabilities
import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.input.InputSnapshot
import com.chiaking.tv.platform.input.ControllerInputExtension
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.input.ControllerInputResolver
import com.chiaking.tv.platform.input.ControllerInputExtensions
import com.chiaking.tv.platform.input.RemoteInputExtensions
import com.chiaking.tv.platform.input.TvPointerResolver
import org.junit.Assert.*
import org.junit.Test

class PrimaryPadTest : com.chiaking.tv.platform.packs.WithInstalledProfiles() {
    @Test fun builtInPointerStaysInternalWhenAndroidRewritesItsSourcesDuringCapture() {
        val pointer = InputSnapshot(4, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)
        val captured = pointer.copy(sources = InputDevice.SOURCE_MOUSE_RELATIVE or InputDevice.SOURCE_TOUCHPAD,
            relativeMouseSource = InputDevice.SOURCE_MOUSE_RELATIVE)
        val registry = ProfileFixture.hosts.current.pointers
        // The real device notifies InputDeviceListener again as soon as capture is granted.
        // Re-evaluating the new sources must not turn this into a release / re-request loop.
        for (device in listOf(pointer, captured, captured, pointer, captured)) {
            assertFalse(registry.blocksCapture(device, external = false, assigned = false))
            assertTrue(registry.blocksCapture(device, external = true, assigned = false))
            assertTrue(registry.blocksCapture(device, external = null, assigned = false))
            assertTrue(TvPointerResolver(emptyList()).blocksCapture(device, false, false))
        }
        assertNull(ControllerInputExtensions.resolver.pointerController(captured, emptyList()) { error("must not be routed to the game") })
        assertTrue(registry.blocksCapture(captured.copy(sources = captured.sources or InputDevice.SOURCE_GAMEPAD), false, false))
        assertTrue(registry.blocksCapture(captured.copy(identity = captured.identity.copy(name = "Mouse")), false, false))
    }

    @Test fun builtInTvPointerDoesNotPreemptAnAssignedGamepadTouchpad() {
        val ir = InputSnapshot(4, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)
        val pad = InputSnapshot(13, InputIdentity(0x054c, 0x0ce6, "DualSense Wireless Controller"),
            InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_TOUCHPAD or InputDevice.SOURCE_JOYSTICK)
        val registry = ProfileFixture.hosts.current.pointers
        assertTrue(TvPointerResolver(emptyList()).blocksCapture(ir, false, false))
        assertFalse(registry.blocksCapture(ir, false, false))
        assertFalse(registry.blocksCapture(ir.copy(sources = InputDevice.SOURCE_MOUSE_RELATIVE,
            relativeMouseSource = InputDevice.SOURCE_MOUSE_RELATIVE), false, false))
        assertFalse(registry.blocksCapture(pad, true, true))
        assertNull(ControllerInputExtensions.resolver.pointerController(ir, listOf(pad)) { error("IR pointer must never drive a player") })
    }

    @Test fun standaloneMouseAndUnknownPointersKeepTheirCursor() {
        val ir = InputSnapshot(4, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)
        val registry = ProfileFixture.hosts.current.pointers
        assertTrue(registry.blocksCapture(ir, true, false))
        assertTrue(registry.blocksCapture(ir, null, false))
        assertTrue(registry.blocksCapture(ir.copy(identity = ir.identity.copy(name = "Mouse")), false, false))
        assertTrue(registry.blocksCapture(ir.copy(identity = ir.identity.copy(productId = 1)), false, false))
        assertTrue(registry.blocksCapture(ir.copy(sources = ir.sources or InputDevice.SOURCE_GAMEPAD), false, false))
        assertFalse(registry.blocksCapture(ir.copy(virtual = true), null, false))
    }

    @Test fun joystickShapedRemoteCanRemainNavigationOnlyWithoutConsumingASlot() {
        val remote = pad(10, "TCL Remote", descriptor = "tcl")
        val dualSense = pad(20, "DualSense")
        val xbox = pad(30, "Xbox")
        val devices = listOf(remote, dualSense, xbox)
        assertTrue(remote.isGamepad)
        assertFalse(remote.isSessionGamepad("tcl"))
        val slots = PadSlots(7)
        slots.update(devices.filter { it.isSessionGamepad("tcl") }.map { it.id },
            preferredPrimaryPad(devices, "", -1, "tcl"))
        assertEquals(mapOf(0 to 20, 1 to 30), slots.assignments)
        assertNull(slots.slotOf(remote.id))
        val joins = CoopJoinRequests()
        slots.slotOf(dualSense.id)?.let { joins.request(it, 0) }
        slots.slotOf(remote.id)?.let { joins.request(it, 0) }
        assertNull(joins.next(slots.assignments.keys, 0))
        joins.request(slots.slotOf(xbox.id)!!, 0)
        assertEquals(1, joins.next(slots.assignments.keys, 0))
    }

    @Test fun navigationOnlyOverrideSurvivesReconnectAndExcludesManualPrimary() {
        val remote = pad(100, "TCL Remote", descriptor = "tcl")
        assertFalse(remote.isSessionGamepad("tcl"))
        assertTrue(remote.isSessionGamepad(""))
        assertNull(preferredPrimaryPad(listOf(remote), "tcl", -1, "tcl"))
    }

    private fun pad(id: Int, name: String = "Gamepad", vendor: Int = 0, product: Int = 0,
                    sources: Int = InputDevice.SOURCE_JOYSTICK, virtual: Boolean = false,
                    descriptor: String = "pad-$id"): PadDeviceInfo {
        val axes = if(sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
            listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y) else emptyList()
        val role = RemoteInputExtensions.classifier
            .classify(InputCapabilities(vendor, product, name, sources, axes, 0, virtual))
        return PadDeviceInfo(id, descriptor, role.isGamepad, ControllerInputExtensions.resolver.prefersPrimary(InputIdentity(vendor, product, name)))
    }

    @Test fun sonyIdsRecognizeGenericWirelessControllerAndEdge() {
        assertTrue(pad(1, "Wireless Controller", 0x054c, 0x0ce6).preferredByExtension)
        assertTrue(pad(2, "Wireless Controller", 0x054c, 0x0df2).preferredByExtension)
        assertFalse(pad(3, "Wireless Controller", 0x054c, 0x09cc).preferredByExtension)
        assertFalse(pad(4, vendor = 0x045e, product = 0x0ce6).preferredByExtension)
    }

    @Test fun dualSenseNameIsFallbackWhenAndroidOmitsUsbIds() {
        assertTrue(pad(1, "Sony DualSense Wireless Controller").preferredByExtension)
        assertTrue(pad(2, "dualsense edge").preferredByExtension)
        assertFalse(pad(3, "Wireless Controller").preferredByExtension)
        val resolver = ControllerInputExtensions.resolver
        val named = InputIdentity(0, 0, "Sony DualSense Wireless Controller")
        val hinted = requireNotNull(resolver.match(named))
        assertTrue(hinted.hintOnly)
        assertEquals("input.dualsense", hinted.rule.id)
        val normal = requireNotNull(resolver.match(InputIdentity(0x054c, 0x0ce6, "Wireless Controller")))
        val edge = requireNotNull(resolver.match(InputIdentity(0x054c, 0x0df2, "Wireless Controller")))
        assertFalse(normal.hintOnly)
        assertFalse(edge.hintOnly)
        assertEquals("input.dualsense-edge", edge.rule.id)
        assertNotEquals(normal.rule, edge.rule)
        for(bad in listOf(named.copy(vendorId = 0x045e), named.copy(productId = 0x0df2),
            named.copy(vendorId = 0x054c, productId = 0x09cc), named.copy(name = "DualSense adapter"),
            named.copy(name = "Fake DualSense Wireless Controller"), named.copy(name = "DualSense Edge Touchpad"))) {
            assertNull(resolver.match(bad))
        }
        assertNull(resolver.pointerController(InputSnapshot(2, named, InputDevice.SOURCE_TOUCHPAD),
            listOf(InputSnapshot(3, named, InputDevice.SOURCE_GAMEPAD))) { error("name hint cannot bind input") })
    }

    @Test fun noControllerExtensionKeepsTheGenericAssignmentAndANewModelCanOptIn() {
        val identity = InputIdentity(0x1234, 0x5678, "New controller")
        val ordinaryPad = PadDeviceInfo(10, "ordinary", true, false)
        val candidate = PadDeviceInfo(20, "new-model", true,
            ControllerInputResolver(emptyList()).prefersPrimary(identity))
        val slots = PadSlots(7)
        slots.update(listOf(ordinaryPad.id, candidate.id), preferredPrimaryPad(listOf(ordinaryPad, candidate), "", -1))
        assertEquals(ordinaryPad.id, slots.assignments[0])
        assertEquals(candidate.id, preferredPrimaryPad(listOf(ordinaryPad, candidate), "new-model", -1))
        assertFalse(ControllerInputExtensions.resolver.prefersPrimary(identity))

        val simulated = object : ControllerInputExtension {
            override val rule = HardwareRule("input.test", "Test model")
            override fun identifies(identity: InputIdentity): Boolean =
                identity.vendorId == 0x1234 && identity.productId == 0x5678
        }
        val selected = candidate.copy(preferredByExtension = ControllerInputResolver(listOf(simulated)).prefersPrimary(identity))
        assertEquals(candidate.id, preferredPrimaryPad(listOf(ordinaryPad, selected), "", ordinaryPad.id))
    }

    @Test fun companionPointerRequiresAnExtensionAndAnUnambiguousSonyDevice() {
        val identity = InputIdentity(0x054c, 0x0ce6, "Wireless Controller")
        val pad = InputSnapshot(10, identity, InputDevice.SOURCE_GAMEPAD)
        val pointer = InputSnapshot(20, identity.copy(name = "Wireless Controller Touchpad"), InputDevice.SOURCE_MOUSE)
        val missing = pointer.copy(identity = pointer.identity.copy(vendorId = 0x045e))
        val registry = ControllerInputExtensions.resolver
        assertNull(ControllerInputResolver(emptyList()).pointerController(pointer, listOf(pad)) { error("unused") })
        assertNull(registry.pointerController(missing, listOf(pad)) { error("unused") })
        assertEquals(pad.id, registry.pointerController(pointer, listOf(pad)) { listOf(pad, pointer, missing) })
        assertNull(registry.pointerController(pointer, listOf(pad, pad.copy(id = 11))) { error("ambiguous") })
        assertNull(registry.pointerController(pointer, listOf(pad)) { listOf(pad, pointer, pointer.copy(id = 21)) })
        assertNull(registry.pointerController(pointer.copy(virtual = true), listOf(pad)) { error("virtual") })
    }

    @Test fun remotesKeyboardsAndVirtualDevicesAreNotPads() {
        assertFalse(pad(1, "TCL Remote", sources = InputDevice.SOURCE_DPAD or InputDevice.SOURCE_GAMEPAD).isGamepad)
        assertFalse(pad(2, sources = InputDevice.SOURCE_KEYBOARD).isGamepad)
        assertFalse(pad(3, virtual = true).isGamepad)
        assertFalse(pad(4, sources = InputDevice.SOURCE_CLASS_JOYSTICK).isGamepad)
        assertTrue(pad(5, sources = InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_GAMEPAD).isGamepad)
    }

    @Test fun dualSenseWinsOverEarlierGenericPad() {
        val pads = listOf(pad(10, "Generic pad"), pad(20, "Wireless Controller", 0x054c, 0x0ce6))
        assertEquals(20, preferredPrimaryPad(pads, "", 10))
        val slots = PadSlots(7)
        slots.update(pads.map { it.id }, preferredPrimaryPad(pads, "", -1))
        val joins = CoopJoinRequests()
        joins.request(slots.slotOf(20)!!, 0)
        assertEquals(0, slots.slotOf(20))
        assertNull(joins.next(slots.assignments.keys, 0))
    }

    @Test fun manualSelectionOverridesSonyPriorityAndSurvivesNewAndroidId() {
        val sony = pad(20, "DualSense")
        assertEquals(10, preferredPrimaryPad(listOf(pad(10), sony), "pad-10", 20))
        assertEquals(100, preferredPrimaryPad(listOf(pad(100, descriptor = "pad-10"), sony), "pad-10", 20))
    }

    @Test fun disconnectedManualSelectionFallsBackToDualSense() {
        assertEquals(20, preferredPrimaryPad(listOf(pad(10), pad(20, "DualSense")), "missing", 10))
        assertNull(preferredPrimaryPad(listOf(pad(10), pad(30)), "missing", 10))
        assertNull(preferredPrimaryPad(emptyList(), "", -1))
    }

    @Test fun twoDualSensePadsKeepCurrentPrimaryAcrossEnumerationChanges() {
        val first = pad(10, "DualSense")
        val second = pad(20, "DualSense")
        assertEquals(10, preferredPrimaryPad(listOf(second, first), "", 10))
        assertEquals(10, preferredPrimaryPad(listOf(second, first), "", -1))
    }

    @Test fun virtualSonyAndNonGamepadCollectionsNeverBecomePrimary() {
        val fake = pad(1, "DualSense", virtual = true)
        val touchpad = pad(2, "DualSense", sources = InputDevice.SOURCE_TOUCHPAD)
        assertNull(preferredPrimaryPad(listOf(fake, touchpad), "pad-1", -1))
    }

    @Test fun indistinguishableDescriptorsKeepCurrentPrimary() {
        val pads = listOf(pad(20, descriptor = "same"), pad(10, descriptor = "same"))
        assertEquals(10, preferredPrimaryPad(pads, "same", 10))
        assertEquals(10, preferredPrimaryPad(pads, "same", -1))
    }
}
