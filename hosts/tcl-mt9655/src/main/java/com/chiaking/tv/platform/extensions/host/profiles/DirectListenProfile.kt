// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.host.profiles

import com.chiaking.tv.platform.packs.DeviceProfile
import com.chiaking.tv.platform.network.HostNetworkRule

/** A radio change also requires opt-in, a live route check, and an idle Direct instance. */
internal class DirectListenProfile(profile: DeviceProfile, private val band: IntRange) : HostNetworkRule {
    override val rule = profile.rule
    override fun pauseDirectListen(frequencyMHz: Int) = frequencyMHz in band
}
