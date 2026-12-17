// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.controller.WirelessFeedbackExtension
import com.chiaking.tv.platform.compat.HardwareRule
import com.chiaking.tv.platform.transport.WirelessConnection
import com.chiaking.tv.platform.transport.WirelessFeatures

/** Controller-side encoding and timing, independent of host services and TV quirks. */
internal class DualSenseWirelessExtension(private val model: DualSenseDevices.Model) : WirelessFeedbackExtension {
    override val rule = HardwareRule("bluetooth." + model.key, model.label)
    override fun matchesIds(vendor: Int, product: Int) = model.matchesIds(vendor, product)
    override fun conflictsWithUsb(vendor: Int, product: Int) = DualSenseDevices.matchesIds(vendor, product)

    override fun output(connection: WirelessConnection, features: WirelessFeatures, suppressIdle: Boolean, fault: () -> Unit) =
        WirelessOutput(connection.port, features.triggers, features.pcm, connection.status, fault,
            nano = connection.elapsedNanos, packing = connection.packing, suppressIdle = suppressIdle)
}
