// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package android.view

import com.chiaking.tv.platform.extensions.controller.dualsense.DualSenseDevices.Model

/** Identity for the host-only replay of analog/digital input arbitration. */
internal object ReplayPad {
    const val vendor = 0x054c
    val product = Model.STANDARD.product
    val name = Model.STANDARD.label
    val alternateProduct = Model.EDGE.product
}
