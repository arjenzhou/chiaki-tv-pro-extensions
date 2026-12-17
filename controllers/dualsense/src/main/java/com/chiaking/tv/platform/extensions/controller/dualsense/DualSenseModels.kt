// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.R
import com.chiaking.tv.platform.compat.ControllerBinding
import com.chiaking.tv.platform.compat.ControllerTargets
import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.platform.packs.DeviceProvider
import com.chiaking.tv.platform.packs.PackKey
import com.chiaking.tv.platform.packs.PackType

internal class DualSenseProvider : DeviceProvider {
    override val type = PackType.CONTROLLER
    override val recipe = "native-pad"
    override val fields = setOf("models")
    override val components = mapOf(recipe to emptySet<String>())
    override fun accepts(key: PackKey, id: String) = key == KEY && id == "controller.dualsense"
    override fun help(component: String) = R.string.pack_controller_help
    override fun parse(profile: DeviceProfile): ControllerTargets = Models(profile)

    companion object { val KEY = PackKey(PackType.CONTROLLER, "dualsense") }

    private class Models(profile: DeviceProfile) : ControllerTargets {
        private val rule = profile.rule
        private val models = profile.value("models").split(',').map { key ->
            requireNotNull(DualSenseDevices.Model.values().singleOrNull { it.key == key })
        }.also { require(it.size in 1..8 && it.distinct().size == it.size) }

        override val identities = models.map { listOf(it.key) }
        override fun bindings() = models.map { model ->
            ControllerBinding(
                DualSenseInputExtension(model, rule),
                DualSenseUsbExtension(model),
                DualSenseWirelessExtension(model),
                DualSenseDriver(model)
            )
        }
    }
}
