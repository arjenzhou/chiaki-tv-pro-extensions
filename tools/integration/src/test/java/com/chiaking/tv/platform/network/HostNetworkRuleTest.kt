// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.network

import android.view.InputDevice
import com.chiaking.tv.platform.compat.HostExtensions
import com.chiaking.tv.platform.compat.HostPlatform
import com.chiaking.tv.platform.input.InputIdentity
import com.chiaking.tv.platform.input.InputSnapshot
import com.chiaking.tv.platform.packs.ProfileFixture
import com.chiaking.tv.platform.packs.WithInstalledProfiles
import org.junit.Assert.*
import org.junit.Test

class HostNetworkRuleTest : WithInstalledProfiles() {
    private val tv = ProfileFixture.tv
    private val pointer = InputSnapshot(3, InputIdentity(0, 0, "gIrTouch_Mouse"), InputDevice.SOURCE_MOUSE)

    @Test fun bothComponentsRequireIndependentProductBoardFirmwareAndSocFacts() {
        val host = ProfileFixture.hosts.current
        assertNotNull(host.network)
        assertEquals(host.network!!.rule, host.pointers.match(pointer, false, false))
        for(other in listOf(tv.copy(api=33), tv.copy(api=35), tv.copy(brand="Xiaomi"),
            tv.copy(model="Other"), tv.copy(hardware=null), tv.copy(board=null),
            tv.copy(firmware=null), tv.copy(firmware="UTT2.250416.002"), tv.copy(socModel=null),
            tv.copy(device="MT9689"), tv.copy(socModel="MT9655"), HostPlatform(34))) {
            val unmatched = HostExtensions { other }.current
            assertNull(unmatched.network)
            assertNull(unmatched.pointers.match(pointer, false, false))
        }
    }

    @Test fun runtimeConditionsApplyIndependentlyOfPackageSelection() {
        val host = ProfileFixture.hosts.current
        val radio = requireNotNull(host.network)
        assertTrue(radio.pauseDirectListen(5200))
        for(f in listOf(-1,0,2412,2484,4900,5955,6000)) assertFalse(radio.pauseDirectListen(f))
        for(external in listOf(true, null)) assertNull(host.pointers.match(pointer, external, false))
        assertNull(host.pointers.match(pointer, false, true))
    }
}
