// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.compat.ControllerPackages
import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.platform.packs.DeviceProfiles
import org.junit.Assert.*
import org.junit.Test

class ControllerBindingsTest {
    private val library = DeviceProfiles.defaults
    private val bundled = library.active.single { it.key == DualSenseProvider.KEY }
    private val standard = DualSenseDevices.Model.STANDARD
    private val edge = DualSenseDevices.Model.EDGE

    private fun profile(models: String, id: String = bundled.rule.id) = DeviceProfile(
        bundled.info, mapOf("id" to id, "recipe" to "native-pad", "models" to models)
    )

    @Test fun inputUsbAndWirelessFollowTheSameModelSelection() {
        for(model in listOf(standard, edge)) {
            val selected = profile(model.key)
            val binding = ControllerPackages.bindings(listOf(selected)).single()
            assertEquals(selected.rule, binding.input.packageRule)
            for(candidate in listOf(standard, edge)) {
                val pad = InputIdentity(0x054c, candidate.product, candidate.label)
                assertEquals(model == candidate, binding.input.identifies(pad))
                assertEquals(model == candidate, binding.driver!!.matchesIds(pad.vendorId, pad.productId))
                assertEquals(model == candidate, binding.usb!!.matchesIds(pad.vendorId, pad.productId))
                assertEquals(model == candidate, binding.wireless!!.matchesIds(pad.vendorId, pad.productId))
            }
        }
    }

    @Test fun disabledAmbiguousAndUnknownRulesProduceNoBindings() {
        assertEquals(2, ControllerPackages.bindings(library.active).size)
        assertTrue(ControllerPackages.bindings(library.withEnabled(bundled.key, false).active).isEmpty())
        assertTrue(ControllerPackages.bindings(listOf(bundled, bundled)).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { profile(standard.key, "controller.other") }
        assertThrows(IllegalArgumentException::class.java) { profile(standard.key + ",unknown") }
    }
}
