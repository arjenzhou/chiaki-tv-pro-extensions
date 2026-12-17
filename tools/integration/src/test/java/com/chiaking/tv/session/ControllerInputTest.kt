// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.session

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.metallic.chiaki.lib.ControllerState
import com.chiaking.tv.platform.input.InputCapabilities
import com.chiaking.tv.platform.input.LocalRemoteKey
import com.chiaking.tv.platform.input.RemoteKey
import com.chiaking.tv.platform.extensions.controller.dualsense.DualSensePcm
import com.chiaking.tv.platform.extensions.remote.profiles.KeyboardRemoteProfile
import com.chiaking.tv.platform.packs.ProfileFixture
import com.chiaking.tv.platform.packs.PackType
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.extensions.controller.dualsense.dualSenseTriggerReport
import com.chiaking.tv.platform.input.RemoteInputExtensions
import com.chiaking.tv.platform.input.RemoteAdapter
import com.chiaking.tv.platform.input.InputClassifier
import org.junit.Assert.*
import org.junit.Test

class ControllerInputTest : com.chiaking.tv.platform.packs.WithInstalledProfiles() {
    private val remoteProfile = KeyboardRemoteProfile(ProfileFixture.installed.active.single { it.key.type == PackType.PERIPHERAL })
    @Test fun tclRemotesAndVoiceInputAreNotAssignedToPadSlots() {
        val keyboardDpad = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD
        val tclBluetooth = keyboardDpad or InputDevice.SOURCE_STYLUS or InputDevice.SOURCE_JOYSTICK
        val tclVoice = keyboardDpad or InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_STYLUS
        val padSources = tclBluetooth or InputDevice.SOURCE_GAMEPAD
        val realAxes = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_RZ)
        val misleadingAxis = listOf(MotionEvent.AXIS_GENERIC_1)
        val resolver = RemoteInputExtensions.classifier
        val bluetooth = InputCapabilities(0x0416, 0x0301, "BT_RC901A_B1 Keyboard", tclBluetooth, misleadingAxis, 0)
        val voice = InputCapabilities(0, 0, "VOC_OWL_INPUT_DEV", tclVoice, emptyList(), 4)
        val infrared = InputCapabilities(0, 0, "MTK Smart TV IR Receiver", keyboardDpad, emptyList(), 0)
        val dualSense = InputCapabilities(0x054c, 0x0ce6, "DualSense", padSources, realAxes, 4)
        val digitalPad = InputCapabilities(0x045e, 0, "Digital controller", InputDevice.SOURCE_GAMEPAD, emptyList(), 2)
        val classified = listOf(bluetooth, voice, infrared, dualSense, digitalPad).mapIndexed { index, profile ->
            (index + 1) to resolver.classify(profile).isGamepad
        }
        val slots = PadSlots(7)
        slots.update(classified.filter { it.second }.map { it.first })
        assertEquals(mapOf(0 to 4, 1 to 5), slots.assignments)
        slots.update(listOf(5))
        assertEquals(mapOf(1 to 5), slots.assignments)
        slots.update(listOf(5, 6))
        assertEquals(mapOf(0 to 6, 1 to 5), slots.assignments)
        assertFalse(resolver.classify(bluetooth.copy(vendorId = 0x1416)).isGamepad)
        assertNull(resolver.classify(infrared).adapter)
        assertEquals(PadTarget.PS, PadKey.fromCode(KeyEvent.KEYCODE_BACK)?.defaultTarget)
    }

    @Test fun noAdapterAndUnmatchedRemoteUseAndroidCapabilities() {
        val sticks = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val device = InputCapabilities(0x0416, 0x0301, "USB keyboard", InputDevice.SOURCE_JOYSTICK, sticks, 0)
        val noAdapters = InputClassifier(emptyList())
        assertTrue(noAdapters.classify(device).isGamepad)
        assertNull(noAdapters.classify(device).adapter)
        assertTrue(RemoteInputExtensions.classifier.classify(device).isGamepad)
        assertNull(RemoteInputExtensions.classifier.classify(device).adapter)
        for(unmatched in listOf(device.copy(vendorId = 0x1416), device.copy(productId = 0x0302))) {
            assertTrue(RemoteInputExtensions.classifier.classify(unmatched).isGamepad)
            assertNull(RemoteInputExtensions.classifier.classify(unmatched).adapter)
        }
        val virtual = device.copy(virtual = true)
        assertFalse(RemoteInputExtensions.classifier.classify(virtual).isGamepad)
        assertNull(RemoteInputExtensions.classifier.classify(virtual).adapter)
    }

    @Test fun injectedRemoteRuleWinsAndDeviceIdReuseDoesNotKeepOldClassification() {
        val injected = object : RemoteAdapter {
            override val rule = HardwareRule("remote.test", "Second model")
            override fun matches(device: InputCapabilities) = device.name == "Second model"
            override fun localKey(key: RemoteKey) =
                if(key.scanCode == 99) LocalRemoteKey.BACK else null
        }
        val resolver = InputClassifier(listOf(injected, remoteProfile))
        val axes = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val extended = InputCapabilities(0x0416, 0x0301, "Second model",
            InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_DPAD, axes, 0)
        assertSame(injected, resolver.classify(extended).adapter)
        assertFalse(resolver.classify(extended).isGamepad)
        assertEquals(LocalRemoteKey.BACK,
            resolver.classify(extended).adapter?.localKey(RemoteKey(0, 99, KeyEvent.ACTION_DOWN, 0)))
        assertNull(resolver.classify(extended).adapter?.localKey(RemoteKey(KeyEvent.KEYCODE_VOLUME_UP, 0, KeyEvent.ACTION_UP, 0)))
        val tcl = extended.copy(name = "BT_RC901A_B1 Keyboard",
            sources = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK,
            joystickAxes = listOf(MotionEvent.AXIS_GENERIC_1))
        assertSame(remoteProfile, resolver.classify(tcl).adapter)
        assertEquals(LocalRemoteKey.BACK, remoteProfile.localKey(RemoteKey(0, 158, KeyEvent.ACTION_DOWN, 2)))
        assertEquals(LocalRemoteKey.MENU, remoteProfile.localKey(RemoteKey(0, 127, KeyEvent.ACTION_UP, 0)))
        assertEquals(LocalRemoteKey.CONFIRM, remoteProfile.localKey(RemoteKey(0, 28, KeyEvent.ACTION_UP, 0)))
        assertNull(remoteProfile.localKey(RemoteKey(KeyEvent.KEYCODE_VOLUME_DOWN, 114, KeyEvent.ACTION_DOWN, 0)))
        val reusedId = 17
        val pad = extended.copy(vendorId = 0x054c, productId = 0x0ce6, name = "DualSense")
        val slots = PadSlots(7)
        fun devices(first: InputCapabilities) = listOf(reusedId to first, 18 to pad)
            .filter { resolver.classify(it.second).isGamepad }.map { it.first }
        slots.update(devices(extended))
        assertEquals(mapOf(0 to 18), slots.assignments)
        slots.update(devices(pad))
        assertEquals(mapOf(0 to 18, 1 to reusedId), slots.assignments)
        slots.update(devices(tcl))
        assertEquals(mapOf(0 to 18), slots.assignments)
    }

    @Test fun remoteBackStaysLocalThroughRepeatFocusAndOverlayChanges() {
        val back = RemoteBackPress()
        val hud = RemoteBackTarget.HUD
        val dialog = RemoteBackTarget.DISCONNECT_DIALOG
        val coop = RemoteBackTarget.COOP
        val down = KeyEvent.ACTION_DOWN
        val up = KeyEvent.ACTION_UP
        assertNull(back.update(1, down, 0, false, hud))
        assertNull(back.update(1, down, 1, false, dialog))
        assertNull(back.update(2, up, 0, false, hud))
        assertEquals(hud, back.update(1, up, 0, false, hud))
        assertNull(back.update(1, up, 0, false, dialog))
        back.update(1, down, 0, false, coop)
        assertNull(back.update(1, up, 0, false, dialog))
        back.update(1, down, 0, false, dialog)
        back.reset()
        assertNull(back.update(1, up, 0, false, dialog))
        back.update(1, down, 0, false, dialog)
        assertNull(back.update(1, up, 0, true, dialog))
        back.update(1, down, 0, false, dialog)
        assertEquals(dialog, back.update(1, up, 0, false, dialog))
    }

    @Test fun padMappingRetainsIndependentKeysAndAnalogTriggers() {
        val map = mapOf(PadKey.CIRCLE to PadTarget.CROSS, PadKey.L2 to PadTarget.R2, PadKey.TOUCH to PadTarget.NONE)
        assertEquals(map, PadBindings.decode(PadBindings.encode(map) + ",unknown:value"))
        assertEquals(setOf(PadTarget.CROSS, PadTarget.R2), PadBindings.ambiguousTargets(map) { it.defaultTarget })
        val presses = PadPresses(map) { it.defaultTarget }
        val state = ControllerState()
        presses.key(PadKey.CROSS, true)
        presses.key(PadKey.CIRCLE, true)
        presses.key(PadKey.CROSS, false)
        presses.axis(PadKey.L2, 73)
        presses.apply(state, emptySet())
        assertEquals(ControllerState.BUTTON_CROSS, state.buttons)
        assertEquals(73, state.r2State.toInt())
        presses.apply(state, setOf(PadKey.CIRCLE, PadKey.L2))
        assertEquals(0u, state.buttons)
        assertEquals(0, state.r2State.toInt())
    }

    @Test fun touchpadLightTouchCannotPressTheButton() {
        val primary = MotionEvent.BUTTON_PRIMARY
        assertFalse(physicalTouchpadClick(MotionEvent.ACTION_DOWN, 0, 0, false))
        assertFalse(physicalTouchpadClick(MotionEvent.ACTION_MOVE, 0, 0, false))
        assertTrue(physicalTouchpadClick(MotionEvent.ACTION_BUTTON_PRESS, primary, primary, false))
        assertTrue(physicalTouchpadClick(MotionEvent.ACTION_MOVE, 0, primary, true))
        assertFalse(physicalTouchpadClick(MotionEvent.ACTION_BUTTON_RELEASE, primary, 0, true))
        assertFalse(physicalTouchpadClick(MotionEvent.ACTION_CANCEL, 0, 0, true))
    }

    @Test fun releasingEitherTouchSourceAndConsumingAChordKeepIndependentState() {
        val presses = PadPresses(emptyMap()) { it.defaultTarget }
        val state = ControllerState()
        presses.key(PadKey.TOUCH, true)
        presses.axis(PadKey.TOUCH, 255)
        presses.axis(PadKey.TOUCH, 0)
        presses.apply(state, emptySet())
        assertEquals(ControllerState.BUTTON_TOUCHPAD, state.buttons)
        val shortcut = HudShortcut(setOf(PadKey.TOUCH, PadKey.OPTIONS))
        assertFalse(shortcut.update(0, presses::active))
        presses.key(PadKey.OPTIONS, true)
        assertTrue(shortcut.update(0, presses::active))
        presses.apply(state, shortcut.suppressed())
        assertEquals(0u, state.buttons)
        presses.key(PadKey.OPTIONS, false)
        assertFalse(shortcut.update(0, presses::active))
        assertFalse(shortcut.update(0, presses::active))
        presses.key(PadKey.TOUCH, false)
        assertFalse(shortcut.update(0, presses::active))
        assertTrue(shortcut.suppressed().isEmpty())
    }

    @Test fun usbPacketPreservesTriggerSideAndPcmDoesNotUseSpeakerChannels() {
        val left = byteArrayOf(0x21, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        val right = ByteArray(11) { 0x33 }
        val report = dualSenseTriggerReport(left, right)
        assertEquals(48, report.size)
        assertEquals(2, report[0].toInt())
        assertEquals(12, report[1].toInt())
        assertArrayEquals(right, report.copyOfRange(11, 22))
        assertArrayEquals(left, report.copyOfRange(22, 33))
        val packet = byteArrayOf(0, -128, -1, 127)
        val quad = ShortArray(64)
        assertEquals(PadRumble(255, 254, fromPcm = true), pcmRumble(packet))
        assertEquals(64, DualSensePcm().convert(packet, quad))
        for(i in quad.indices step 4) {
            assertEquals(0, quad[i].toInt())
            assertEquals(0, quad[i + 1].toInt())
            assertEquals(Short.MIN_VALUE, quad[i + 2])
            assertEquals(Short.MAX_VALUE, quad[i + 3])
        }
    }
}

// Fixture only: construct a pair of preclassified motor magnitudes for arbitration tests.
internal fun pcmRumble(frame: ByteArray): PadRumble {
    var left = 0
    var right = 0
    for(i in 0 until (frame.size / 4) * 4 step 4) {
        fun sample(offset: Int): Int =
            kotlin.math.abs(((frame[offset].toInt() and 255) or (frame[offset + 1].toInt() shl 8)).toShort().toInt())
        left = maxOf(left, sample(i))
        right = maxOf(right, sample(i + 2))
    }
    return PadRumble(left * 255 / 32768, right * 255 / 32768, fromPcm = true)
}
