// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.input

import com.chiaking.tv.platform.packs.ProfileFixture
import android.view.InputDevice
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.compat.HostPlatform
import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class InputSeparationTest : com.chiaking.tv.platform.packs.WithInstalledProfiles() {
    private val pad = InputSnapshot(10, InputIdentity(0x054c, 0x0ce6, "Wireless Controller"), InputDevice.SOURCE_GAMEPAD)
    private val touch = InputSnapshot(20, pad.identity.copy(name = "Wireless Controller Touchpad"), InputDevice.SOURCE_MOUSE)
    private val builtIn = InputSnapshot(4, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)

    private fun pointerRule(identity: InputIdentity, filter: ((HostPlatform) -> Boolean)? = null) =
        object : TvPointerAdapter {
            override val rule = HardwareRule("host.test", "Test pointer")
            override val platformFilter = filter
            override fun isBuiltInPointer(pointer: InputSnapshot) = pointer.identity == identity
        }

    @Test fun remoteAndControllerFollowThePeripheralAcrossHosts() {
        val remote = InputCapabilities(0x0416, 0x0301, "BT_RC901A_B1 Keyboard",
            InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK,
            listOf(MotionEvent.AXIS_GENERIC_1), 0)
        val other = builtIn.copy(identity = InputIdentity(21, 3, "Other host pointer"))
        val hosts = listOf(ProfileFixture.hosts.current.pointers, TvPointerResolver(emptyList()),
            TvPointerResolver(listOf(pointerRule(other.identity))))
        val noRemotes = InputClassifier(emptyList())
        for(host in hosts) {
            for(catalog in listOf(noRemotes, RemoteInputExtensions.classifier)) {
                val classified = catalog.classify(remote)
                assertFalse(classified.isGamepad)
                assertEquals(if(catalog === noRemotes) null else LocalRemoteKey.BACK,
                    classified.adapter?.localKey(RemoteKey(0, 158, KeyEvent.ACTION_UP, 0)))
                assertEquals(pad.id, ControllerInputExtensions.resolver.pointerController(
                    touch, listOf(pad)) { listOf(touch, pad, builtIn, other) })
                assertEquals(host !== hosts[0], host.blocksCapture(builtIn, false, false))
                assertEquals(host !== hosts[2], host.blocksCapture(other, false, false))
            }
        }
    }

    @Test fun tvAndControllerRulesCanBeRemovedIndependently() {
        for(tv in listOf(TvPointerResolver(emptyList()), ProfileFixture.hosts.current.pointers)) {
            for(pads in listOf(ControllerInputResolver(emptyList()), ControllerInputExtensions.resolver)) {
                val supportsPad = pads === ControllerInputExtensions.resolver
                val owner = pads.pointerController(touch, listOf(pad)) { listOf(pad, touch, builtIn) }
                assertEquals(if(supportsPad) pad.id else null, owner)
                assertEquals(supportsPad, pads.prefersPrimary(pad.identity))
                assertEquals(!supportsPad, tv.blocksCapture(touch, external = true, assigned = owner != null))
                assertEquals(tv !== ProfileFixture.hosts.current.pointers, tv.blocksCapture(builtIn, false, false))
                assertTrue(tv.blocksCapture(builtIn, true, false))
                assertTrue(tv.blocksCapture(builtIn, null, false))
                assertNull(pads.pointerController(builtIn, listOf(pad)) { error("not a companion") })
            }
        }
    }

    @Test fun relativePointersRequireHostSupportWhileNormalMouseInputAlwaysWorks() {
        val relative = touch.copy(sources = InputDevice.SOURCE_MOUSE_RELATIVE)
        val capture = relative.copy(relativeMouseSource = InputDevice.SOURCE_MOUSE_RELATIVE)
        val controller = ControllerInputExtensions.resolver
        assertTrue(touch.hasMouse)
        assertFalse(relative.hasMouse)
        assertTrue(capture.hasMouse)
        assertNull(controller.pointerController(relative, listOf(pad)) { error("unsupported source") })
        assertEquals(pad.id, controller.pointerController(capture, listOf(pad)) { listOf(capture, pad) })
        assertTrue(ProfileFixture.hosts.current.pointers.blocksCapture(capture, external = true, assigned = false))
    }

    @Test fun anotherTvCanKeepTheSameControllerAndProtectRealMice() {
        val other = builtIn.copy(identity = InputIdentity(0x1234, 0x5678, "Test pointer"))
        val tv = TvPointerResolver(listOf(pointerRule(other.identity)))
        val owner = ControllerInputExtensions.resolver.pointerController(touch, listOf(pad)) { listOf(pad, touch, other) }
        assertEquals(pad.id, owner)
        assertFalse(tv.blocksCapture(other, false, false))
        assertTrue(tv.blocksCapture(other, true, false))
        assertTrue(tv.blocksCapture(builtIn, false, false))
        assertTrue(ProfileFixture.hosts.current.pointers.blocksCapture(other, false, false))
    }

    @Test fun platformFilterRequiresPositiveEvidenceInAdditionToThePointer() {
        val host = HostPlatform(34, brand = "Brand A", model = "Model A", device = "Board A",
            hardware = "board-v2", socModel = "Chip A", firmware = "rev3")
        val fix = pointerRule(builtIn.identity) { it.socModel == "Chip A" && it.firmware == "rev3" }
        val rules = listOf(fix)
        for(facts in listOf(null, host.copy(socModel = null), host.copy(socModel = "Chip B"),
            host.copy(socModel = null, device = "Chip A"), host.copy(firmware = "rev4"))) {
            assertTrue(TvPointerResolver(rules) { facts }.blocksCapture(builtIn, false, false))
        }
        for(facts in listOf(host, host.copy(brand = "Brand B"))) {
            val resolver = TvPointerResolver(rules) { facts }
            assertEquals(fix.rule, resolver.match(builtIn, false, false))
            assertFalse(resolver.blocksCapture(builtIn, false, false))
            assertTrue(resolver.blocksCapture(touch, false, false))
            assertNull(resolver.match(builtIn, true, false))
            assertNull(resolver.match(builtIn, null, false))
            assertNull(resolver.match(builtIn, false, true))
            assertNull(resolver.match(builtIn.copy(virtual = true), false, false))
            assertTrue(TvPointerResolver(rules + fix) { facts }.blocksCapture(builtIn, false, false))
        }
    }

    @Test fun coincidentIdsOrMisleadingRemoteNamesNeverSuppressARealPad() {
        val remote = InputCapabilities(0x0416, 0x0301, "BT_RC901A_B1 Keyboard",
            InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK or
                InputDevice.SOURCE_STYLUS, listOf(MotionEvent.AXIS_GENERIC_1), 0)
        val classify = RemoteInputExtensions.classifier
        val hit = requireNotNull(classify.classify(remote).adapter)
        assertEquals("remote.rc901a-b1", hit.rule.id)
        assertEquals(hit, classify.classify(remote.copy(name = "BT_RC901A_B1")).adapter)
        assertNull(InputClassifier(listOf(hit, hit)).classify(remote).adapter)
        val pad = remote.copy(sources = remote.sources or InputDevice.SOURCE_GAMEPAD,
            joystickAxes = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y), gameButtonCount = 4)
        for(candidate in listOf(pad, pad.copy(name = "Other pad"), pad.copy(productId = 0x0302))) {
            assertTrue(classify.classify(candidate).isGamepad)
            assertNull(classify.classify(candidate).adapter)
        }
        for(candidate in listOf(remote.copy(name = "BT_RC901A_B10 Keyboard"), remote.copy(name = "Keyboard"),
            remote.copy(virtual = true), remote.copy(vendorId = 0), remote.copy(productId = 0x0302),
            remote.copy(joystickAxes = listOf(MotionEvent.AXIS_X)), remote.copy(gameButtonCount = 1),
            remote.copy(sources = InputDevice.SOURCE_JOYSTICK), remote.copy(sources = remote.sources or InputDevice.SOURCE_GAMEPAD))) {
            assertNull(classify.classify(candidate).adapter)
        }
    }
}
