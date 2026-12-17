// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.input.InputSnapshot
import com.chiaking.tv.platform.input.ControllerInputExtension
import com.chiaking.tv.platform.input.AnalogTriggers
import com.chiaking.tv.platform.compat.HardwareRule
import java.util.Locale

internal class DualSenseInputExtension(
    private val model: DualSenseDevices.Model,
    override val packageRule: HardwareRule? = null
) : ControllerInputExtension {
    override val rule = HardwareRule("input." + model.key, model.label)
    override fun identifies(identity: InputIdentity) = model.matchesIds(identity.vendorId, identity.productId)
    override fun nameHint(identity: InputIdentity) =
        model.inputHint(identity.vendorId, identity.productId, identity.name)

    // The standard controller sends a digital edge for its analog squeeze; a full-scale digital
    // value before the first axis sample looks like a second grab. DualSense Edge hardware trigger
    // stops can legitimately report digital-only travel, so leave Edge on the standard path.
    override fun analogTriggers(available: AnalogTriggers) =
        if(model == DualSenseDevices.Model.STANDARD) available else AnalogTriggers.NONE

    /** Android may expose the physical touchpad as a separate pointer device. */
    override fun pointerController(
        pointer: InputSnapshot,
        controllers: List<InputSnapshot>,
        devices: () -> List<InputSnapshot>
    ): Int? {
        val identity = pointer.identity
        if(pointer.virtual || !identifies(identity)) return null
        fun sameHardware(other: InputSnapshot): Boolean =
            identity.vendorId == other.identity.vendorId && identity.productId == other.identity.productId

        val controller = controllers.singleOrNull { !it.virtual && sameHardware(it) } ?: return null
        fun isCompanion(device: InputSnapshot): Boolean {
            if(device.id == controller.id || device.virtual || !sameHardware(device)) return false
            if(device.hasTouchpad) return true
            if(!device.hasMouse) return false
            val name = device.identity.name.lowercase(Locale.ROOT)
            val original = controller.identity.name.lowercase(Locale.ROOT)
            return name == original || name == "$original touchpad" || name == "$original mouse"
        }
        if(!isCompanion(pointer)) return null
        return controller.id.takeIf { devices().count(::isCompanion) == 1 }
    }
}
