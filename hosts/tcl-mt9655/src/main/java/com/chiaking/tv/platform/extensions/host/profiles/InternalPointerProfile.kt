// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.host.profiles

import android.view.InputDevice
import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.platform.input.InputSnapshot
import com.chiaking.tv.platform.input.TvPointerAdapter

/** Internal IR pointer exposed even when no mouse is connected. It never owns a player slot. */
internal class InternalPointerProfile(private val profile: DeviceProfile) : TvPointerAdapter {
    override val rule = profile.rule

    // On capture the same internal pointer is re-announced as a relative mouse
    // with touchpad axes. Treating that change as hotplug releases capture,
    // which re-announces MOUSE and immediately starts another capture cycle.
    override fun isBuiltInPointer(pointer: InputSnapshot): Boolean {
        val device = pointer.identity
        if(device.name != profile.value("pointer.name") || device.vendorId != profile.number("pointer.vid") ||
            device.productId != profile.number("pointer.pid")) return false
        if(pointer.sources == InputDevice.SOURCE_MOUSE) return true
        val relative = pointer.relativeMouseSource ?: return false
        return pointer.sources == relative || pointer.sources == (relative or InputDevice.SOURCE_TOUCHPAD)
    }
}
